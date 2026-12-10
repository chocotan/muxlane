//! PtySession：本地 PTY 包装，唯一输出分叉点（tap broadcast + replay 环形缓冲）
use crate::ReplayBuffer;
use anyhow::{Context as _, Result};
use muxlane_core::model::{AgentId, AgentType};
use muxlane_core::protocol::b64_encode;
use portable_pty::{native_pty_system, CommandBuilder};
use std::io::{BufReader, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use tokio::sync::{broadcast, mpsc, Mutex};

/// 回放缓冲 4MB。一张 Kitty 图片 base64 后 ~600KB，512KB 会把图片数据截断，
/// 重连/新 tab 时只剩占位符没像素。4MB 够放几张图；再大的历史让 tmux 自己兜底。
const REPLAY_CAP: usize = 4 * 1024 * 1024;
/// broadcast channel 容量（慢订阅者丢最旧帧）
const BROADCAST_CAP: usize = 256;

/// 解析用户 shell：优先显式配置，再尝试常用 shell、$SHELL 和登录 shell。
pub fn default_shell_program() -> String {
    // 显式配置优先。
    if let Ok(s) = std::env::var("MUXLANE_SHELL") {
        let s = s.trim();
        if !s.is_empty() && std::path::Path::new(s).exists() {
            return s.to_string();
        }
    }
    // 用户有 zsh 配置且 zsh 已安装：按其真实日常环境启动 zsh。
    // （本机桌面登录 shell 可能是 bash，但终端应用配置实际使用 zsh。）
    let home = std::env::var("HOME").unwrap_or_default();
    for zsh in ["/usr/bin/zsh", "/bin/zsh"] {
        if std::path::Path::new(zsh).exists() && std::path::Path::new(&home).join(".zshrc").exists()
        {
            return zsh.to_string();
        }
    }
    if let Ok(s) = std::env::var("SHELL") {
        let s = s.trim();
        if !s.is_empty() && std::path::Path::new(s).exists() {
            return s.to_string();
        }
    }
    #[cfg(unix)]
    {
        // /etc/passwd 登录 shell
        if let Ok(passwd) = std::fs::read_to_string("/etc/passwd") {
            let uid = unsafe { libc_getuid() };
            for line in passwd.lines() {
                let fields: Vec<&str> = line.split(':').collect();
                if fields.len() >= 7 && fields[2].parse::<u32>().ok() == Some(uid) {
                    let sh = fields[6];
                    if std::path::Path::new(sh).exists() {
                        return sh.to_string();
                    }
                }
            }
        }
        "/bin/bash".into()
    }
    #[cfg(not(unix))]
    {
        "sh".into()
    }
}

#[cfg(unix)]
extern "C" {
    #[link_name = "getuid"]
    fn libc_getuid() -> u32;
}

#[derive(Debug, Clone)]
pub struct LaunchCfg {
    pub agent: AgentId,
    pub agent_type: AgentType,
    pub cwd: PathBuf,
    pub env: Vec<(String, String)>,
    /// 默认按 agent_type 取程序；override 优先
    pub program_override: Option<String>,
    pub args: Vec<String>,
    pub cols: u16,
    pub rows: u16,
    /// tmux session：Some 时 `new-session -A`，GUI 关闭只 detach，进程继续运行。
    pub tmux_session: Option<String>,
}

impl LaunchCfg {
    pub fn shell(agent: AgentId, cwd: PathBuf) -> Self {
        let tmux_session = Some(format!("muxlane-{}", sanitize_tmux_name(&agent)));
        LaunchCfg {
            agent,
            agent_type: AgentType::Shell,
            cwd,
            env: vec![],
            program_override: None,
            args: vec![],
            cols: 120,
            rows: 32,
            tmux_session,
        }
    }
}

#[derive(Debug, Clone)]
pub enum SessionEvent {
    Exit { code: Option<u32> },
}

struct Shared {
    replay: std::sync::Mutex<ReplayBuffer>,
    child: std::sync::Mutex<Box<dyn portable_pty::Child + Send + Sync>>,
    /// 独立 killer：read thread 可在 child.wait() 阻塞，kill 也不争 child 锁。
    killer: std::sync::Mutex<Box<dyn portable_pty::ChildKiller + Send + Sync>>,
    stream_gate: std::sync::Mutex<()>,
    /// 最近一次收到 PTY 输出的时刻（毫秒）；0 = 尚无输出。
    /// 读线程在每个 chunk 上更新，供状态检测做静默兜底。
    last_output_ms: AtomicU64,
    /// 读线程跟踪的 alt-screen 状态；回放尾部可能不含进入序列，
    /// 屏差镜像需要它才能知道“当前是全屏应用，不会产生 scrollback”。
    alt_screen: AtomicBool,
    /// 读线程跟踪的终端模式（鼠标 / bracketed paste / 光标）。
    /// tmux 只在客户端 attach 时发一次，之后早被回放环挤掉；后加入的
    /// 订阅者（远端日志刷新、lag resync）因此会退化成 X10 鼠标、丢掉粘贴模式。
    input_modes: std::sync::Mutex<InputModes>,
    /// 读线程缓存的 Kitty 图片与虚拟占位，避免回放环滚动或 resync 截断 64KB 后
    /// 屏幕上只剩 U+10EEEE 占位符变成乱码。
    kitty_cache: std::sync::Mutex<crate::kitty_graphics::KittyGraphicsScanner>,
    /// Viewport metadata only: image pixels stay in kitty_cache, history stays in tmux.
    screen: crate::VTerm,
}

/// PTY 流里出现过的终端模式。回放只有屏幕内容，这些状态须随回放补上。
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
struct InputModes {
    /// DECSET 1000：只报点击。
    click: bool,
    /// DECSET 1002：按住拖动时也报。
    drag: bool,
    /// DECSET 1003：任何移动都报。
    motion: bool,
    /// DECSET 1006：SGR 编码。应用开了它就只认 SGR，发 X10 会被当成乱码。
    sgr_mouse: bool,
    /// DECSET 2004。
    bracketed_paste: bool,
    /// DECSET 1。
    app_cursor: bool,
    /// DECTCEM；None 表示尚未观察到光标可见性指令。
    cursor_hidden: Option<bool>,
    /// DECSCUSR cursor shape/blink mode.
    cursor_style: Option<u16>,
}

impl InputModes {
    /// 重放用的终端模式序列，按依赖顺序拼好。
    fn prefix(&self) -> Vec<u8> {
        let mut out = Vec::new();
        for (enabled, code) in [
            (self.app_cursor, "1"),
            (self.click, "1000"),
            (self.drag, "1002"),
            (self.motion, "1003"),
            (self.sgr_mouse, "1006"),
            (self.bracketed_paste, "2004"),
        ] {
            if enabled {
                out.extend_from_slice(format!("\x1b[?{code}h").as_bytes());
            }
        }
        if let Some(hidden) = self.cursor_hidden {
            out.extend_from_slice(if hidden { b"\x1b[?25l" } else { b"\x1b[?25h" });
        }
        if let Some(style) = self.cursor_style {
            out.extend_from_slice(format!("\x1b[{style} q").as_bytes());
        }
        out
    }
}

impl vte::Perform for InputModes {
    fn csi_dispatch(
        &mut self,
        params: &vte::Params,
        intermediates: &[u8],
        ignore: bool,
        action: char,
    ) {
        if !ignore && intermediates == b" " && action == 'q' {
            self.cursor_style = params
                .iter()
                .next()
                .and_then(|param| param.first())
                .copied();
            return;
        }
        if ignore || intermediates != b"?" {
            return;
        }
        let on = match action {
            'h' => true,
            'l' => false,
            _ => return,
        };
        for param in params {
            match param {
                [1] => self.app_cursor = on,
                [25] => self.cursor_hidden = Some(!on),
                [1000] => self.click = on,
                [1002] => self.drag = on,
                [1003] => self.motion = on,
                [1006] => self.sgr_mouse = on,
                [2004] => self.bracketed_paste = on,
                _ => {}
            }
        }
    }

    fn esc_dispatch(&mut self, intermediates: &[u8], ignore: bool, byte: u8) {
        if !ignore && intermediates.is_empty() && byte == b'c' {
            *self = Self {
                cursor_hidden: Some(false),
                ..Self::default()
            };
        }
    }
}

fn scan_input_modes(mut modes: InputModes, parser: &mut vte::Parser, bytes: &[u8]) -> InputModes {
    for &byte in bytes {
        parser.advance(&mut modes, byte);
    }
    modes
}

pub struct PtySession {
    pub agent: AgentId,
    cwd: PathBuf,
    pty_master: std::sync::Mutex<Box<dyn portable_pty::MasterPty + Send>>,
    writer: std::sync::Mutex<Box<dyn Write + Send>>,
    tap_tx: broadcast::Sender<bytes::Bytes>,
    shared: Arc<Shared>,
    exit_rx: Mutex<mpsc::Receiver<SessionEvent>>,
    last_input_ms: AtomicU64,
    focused: AtomicBool,
    /// Current terminal size, packed as cols | rows << 32.
    size: AtomicU64,
    tmux_server_name: Option<String>,
    tmux_session_name: Option<String>,
}

impl PtySession {
    /// 启动 PTY 子进程；读线程自动开始泵数据到 tap/replay
    pub fn spawn(cfg: LaunchCfg) -> Result<Arc<PtySession>> {
        Self::spawn_with_tmux_socket(cfg, "muxlane")
    }

    fn spawn_with_tmux_socket(cfg: LaunchCfg, tmux_server_name: &str) -> Result<Arc<PtySession>> {
        #[cfg(target_os = "macos")]
        let cfg = {
            let mut cfg = cfg;
            // Existing tmux servers retain the environment from their first launch.
            // Pass the recovered GUI PATH to each new session as well as the client.
            if !cfg.env.iter().any(|(key, _)| key == "PATH") {
                if let Ok(path) = std::env::var("PATH") {
                    cfg.env.push(("PATH".into(), path));
                }
            }
            cfg
        };
        // 告诉 muxlane 自带的 pi 扩展：这个 pane 由 muxlane 渲染，走 Kitty Unicode Placeholder
        // 发图（tmux passthrough 已由 configure_tmux_server 打开）。必须进 cfg.env 才能穿过
        // tmux 到达 pane 里的进程（`new-session -e` + `set-environment`）。
        let mut cfg = cfg;
        if !cfg.env.iter().any(|(k, _)| k == "MUXLANE_KITTY_GRAPHICS") {
            cfg.env.push(("MUXLANE_KITTY_GRAPHICS".into(), "1".into()));
        }
        let pty_system = native_pty_system();
        let pair = pty_system
            .openpty(portable_pty::PtySize {
                rows: cfg.rows,
                cols: cfg.cols,
                pixel_width: 0,
                pixel_height: 0,
            })
            .context("openpty")?;

        let (program, args) = match (&cfg.agent_type, &cfg.program_override) {
            (AgentType::Shell, None) => (default_shell_program(), cfg.args.clone()),
            (_, Some(program)) => (program.clone(), cfg.args.clone()),
            (t, None) => (t.program().to_string(), cfg.args.clone()),
        };
        let mut cmd = if let Some(session) = &cfg.tmux_session {
            let tmux_config = tmux_config_path();
            configure_tmux_server(tmux_server_name, &tmux_config);
            update_tmux_environment(tmux_server_name, session, &cfg.env);
            let mut c = CommandBuilder::new("tmux");
            c.arg("-L");
            c.arg(tmux_server_name);
            c.arg("-f");
            c.arg(tmux_config);
            c.arg("new-session");
            c.arg("-A");
            c.arg("-s");
            c.arg(session);
            c.arg("-c");
            c.arg(&cfg.cwd);
            for (k, v) in &cfg.env {
                c.arg("-e");
                c.arg(format!("{k}={v}"));
            }
            c.arg(&program);
            for arg in &args {
                c.arg(arg);
            }
            c
        } else {
            let mut c = CommandBuilder::new(&program);
            for arg in &args {
                c.arg(arg);
            }
            c
        };
        cmd.cwd(&cfg.cwd);
        // portable-pty 默认环境近乎为空，必须显式补齐终端基础环境，否则无颜色
        cmd.env("TERM", "xterm-256color");
        cmd.env("COLORTERM", "truecolor");
        cmd.env(
            "LANG",
            std::env::var("LANG").unwrap_or_else(|_| "en_US.UTF-8".into()),
        );
        // 继承关键会话环境（SSH_AUTH_SOCK 等由调用方通过 cfg.env 追加）
        for k in [
            "HOME",
            "USER",
            "PATH",
            "SSH_AUTH_SOCK",
            "GPG_TTY",
            "DISPLAY",
            "XDG_RUNTIME_DIR",
        ] {
            if let Ok(v) = std::env::var(k) {
                cmd.env(k, v);
            }
        }
        for (k, v) in &cfg.env {
            cmd.env(k, v);
        }
        // Never leak the parent Pi process's session identity into a new pane.
        // When muxlane itself is launched from Pi, its long-lived tmux server can
        // otherwise make every child Pi reuse the parent's session file/id.
        cmd.env_remove("PI_SESSION_FILE");
        cmd.env_remove("PI_SESSION_ID");
        cmd.env("MUXLANE_AGENT_ID", &cfg.agent);

        let child = pair.slave.spawn_command(cmd).context("spawn command")?;
        drop(pair.slave); // 父进程不再需要 slave

        let reader = pair.master.try_clone_reader().context("clone reader")?;
        let writer = pair.master.take_writer().context("take writer")?;

        let (tap_tx, _) = broadcast::channel(BROADCAST_CAP);
        let (exit_tx, exit_rx) = mpsc::channel(8);

        let killer = child.clone_killer();
        // A restored tmux pane may already be on the alternate screen, and the
        // entering sequence is long gone from the live stream. Ask tmux once so
        // the screen-diff mirror starts with the right mode.
        let initial_alt_screen = cfg
            .tmux_session
            .as_deref()
            .and_then(|session| tmux_alternate_on(tmux_server_name, session))
            .unwrap_or(false);
        let shared = Arc::new(Shared {
            replay: std::sync::Mutex::new(ReplayBuffer::new(REPLAY_CAP)),
            child: std::sync::Mutex::new(child),
            killer: std::sync::Mutex::new(killer),
            stream_gate: std::sync::Mutex::new(()),
            last_output_ms: AtomicU64::new(0),
            alt_screen: AtomicBool::new(initial_alt_screen),
            input_modes: std::sync::Mutex::new(InputModes::default()),
            kitty_cache: std::sync::Mutex::new(crate::kitty_graphics::KittyGraphicsScanner::new()),
            screen: crate::VTerm::new_screen(cfg.cols, cfg.rows),
        });

        let session = Arc::new(PtySession {
            agent: cfg.agent.clone(),
            cwd: cfg.cwd.clone(),
            pty_master: std::sync::Mutex::new(pair.master),
            writer: std::sync::Mutex::new(writer),
            tap_tx: tap_tx.clone(),
            exit_rx: Mutex::new(exit_rx),
            shared: Arc::clone(&shared),
            last_input_ms: AtomicU64::new(0),
            focused: AtomicBool::new(false),
            size: AtomicU64::new(pack_size(cfg.cols, cfg.rows)),
            tmux_server_name: cfg
                .tmux_session
                .as_ref()
                .map(|_| tmux_server_name.to_string()),
            tmux_session_name: cfg.tmux_session.clone(),
        });

        // ── 读线程：PTY → tap broadcast + replay；只持有 shared（不含 MasterPty）
        let agent_id = cfg.agent.clone();
        let tap_tx_reader = tap_tx.clone();
        let shared_ref = Arc::clone(&shared);
        std::thread::Builder::new()
            .name(format!("pty-read-{agent_id}"))
            .spawn(move || {
                let mut reader = BufReader::with_capacity(16 * 1024, reader);
                let mut chunk = vec![0u8; 8192];
                let mut mode_parser = vte::Parser::new();
                // 读到即发：8KB read 粒度即天然批量，避免小输出滞留聚合缓冲（延迟优先）
                loop {
                    match reader.read(&mut chunk) {
                        Ok(0) => break, // EOF
                        Ok(n) => {
                            shared_ref
                                .last_output_ms
                                .store(now_millis(), Ordering::Relaxed);
                            let bytes = bytes::Bytes::copy_from_slice(&chunk[..n]);
                            // replay push + broadcast send 与 subscribe 原子交接，消除首帧丢字节窗口。
                            if let Ok(_gate) = shared_ref.stream_gate.lock() {
                                let prev = shared_ref.alt_screen.load(Ordering::Relaxed);
                                let next = scan_alt_screen(prev, &bytes);
                                if next != prev {
                                    shared_ref.alt_screen.store(next, Ordering::Relaxed);
                                }
                                let (clean, fallback) = shared_ref
                                    .kitty_cache
                                    .lock()
                                    .map(|mut kitty| {
                                        let clean = kitty.process(&bytes);
                                        (clean, kitty.latest_placement_id())
                                    })
                                    .unwrap_or_else(|_| (bytes.to_vec(), None));
                                shared_ref.screen.set_kitty_fallback(fallback);
                                shared_ref.screen.feed_silent(&clean);
                                if let Ok(mut modes) = shared_ref.input_modes.lock() {
                                    *modes = scan_input_modes(*modes, &mut mode_parser, &clean);
                                }
                                if let Ok(mut r) = shared_ref.replay.lock() {
                                    r.push(&bytes[..]);
                                }
                                let _ = tap_tx_reader.send(bytes);
                            }
                        }
                        Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                        Err(_) => break,
                    }
                }
                let code = shared_ref
                    .child
                    .lock()
                    .ok()
                    .and_then(|mut c| c.wait().ok())
                    .map(|st| st.exit_code());
                let _ = exit_tx.try_send(SessionEvent::Exit { code });
            })
            .context("spawn reader thread")?;

        Ok(session)
    }

    /// 回放前补上读线程记下的输入模式与可选 Kitty 图片缓存：
    /// 回放环滚动或 resync 截断后，屏幕占位符仍需要对应的图片像素才能正常渲染。
    fn with_replay_prefixes(&self, snapshot: bytes::Bytes, include_kitty: bool) -> bytes::Bytes {
        let mode_prefix = self
            .shared
            .input_modes
            .lock()
            .map(|modes| modes.prefix())
            .unwrap_or_default();
        let kitty_prefix = if include_kitty {
            self.shared
                .kitty_cache
                .lock()
                .map(|kitty| kitty.replay_prefix())
                .unwrap_or_default()
        } else {
            Vec::new()
        };
        if mode_prefix.is_empty() && kitty_prefix.is_empty() {
            return snapshot;
        }
        let mut out =
            bytes::BytesMut::with_capacity(mode_prefix.len() + kitty_prefix.len() + snapshot.len());
        out.extend_from_slice(&mode_prefix);
        out.extend_from_slice(&kitty_prefix);
        out.extend_from_slice(&snapshot);
        out.freeze()
    }

    /// 新订阅者：返回（回放快照, 增量流接收端）
    pub fn subscribe(&self) -> (bytes::Bytes, broadcast::Receiver<bytes::Bytes>) {
        let _gate = self.shared.stream_gate.lock().ok();
        // gate 持有期间 reader 不能 publish：receiver 游标与 snapshot 边界完全一致。
        let rx = self.tap_tx.subscribe();
        let snap = self
            .shared
            .replay
            .lock()
            .map(|r| r.snapshot())
            .unwrap_or_default();
        (self.with_replay_prefixes(snap, true), rx)
    }

    /// Stream a fresh native viewport redraw; no terminal history is copied or sent.
    pub fn subscribe_screen(
        &self,
        allow_redraw: bool,
    ) -> (
        bytes::Bytes,
        broadcast::Receiver<bytes::Bytes>,
        crate::KittyReplayState,
    ) {
        let _gate = self.shared.stream_gate.lock().ok();
        let rx = self.tap_tx.subscribe();
        let needs_replay = self
            .shared
            .kitty_cache
            .lock()
            .map(|kitty| kitty.has_direct_placements() || kitty.has_pending_transfer())
            .unwrap_or(true);
        if allow_redraw && !needs_replay && self.redraw_tmux_client() {
            let mut prefix = b"\x1b(B\x1b[0m".to_vec();
            if self.shared.screen.modes().alt_screen {
                prefix.extend_from_slice(b"\x1b[?1049h");
            }
            prefix.extend_from_slice(&self.with_replay_prefixes(bytes::Bytes::new(), false));
            let images = self.kitty_replay_state(false);
            return (prefix.into(), rx, images);
        }
        // shortcut: legacy/direct/non-tmux viewers keep bounded replay until native redraw is safe.
        (self.resync_snapshot(), rx, self.kitty_replay_state(true))
    }

    fn kitty_replay_state(&self, replay_included_images: bool) -> crate::KittyReplayState {
        self.shared
            .kitty_cache
            .lock()
            .map(|kitty| kitty.replay_state(replay_included_images))
            .unwrap_or_default()
    }

    fn redraw_tmux_client(&self) -> bool {
        let Some(server) = self.tmux_server_name.as_deref() else {
            return false;
        };
        #[cfg(unix)]
        let tty = self
            .pty_master
            .lock()
            .ok()
            .and_then(|master| master.tty_name());
        #[cfg(not(unix))]
        let tty: Option<PathBuf> = None;
        let Some(tty) = tty else {
            return false;
        };
        std::process::Command::new("tmux")
            .args(["-L", server, "refresh-client", "-t"])
            .arg(tty)
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status()
            .is_ok_and(|status| status.success())
    }

    pub fn has_graphics(&self) -> bool {
        self.shared
            .kitty_cache
            .lock()
            .map(|kitty| kitty.image_count() != 0 || kitty.has_pending_transfer())
            .unwrap_or(true)
    }

    /// Supply pixels only when their placeholders become visible to this subscriber.
    pub fn visible_image_prefix(
        &self,
        sent: &mut crate::kitty_graphics::KittyReplayState,
    ) -> Vec<u8> {
        let _gate = self.shared.stream_gate.lock().ok();
        let Ok(kitty) = self.shared.kitty_cache.lock() else {
            return Vec::new();
        };
        let visible = if kitty.image_count() == 0 {
            std::collections::HashSet::new()
        } else {
            self.shared.screen.visible_image_ids()
        };
        kitty.replay_missing(&visible, sent)
    }

    pub fn replay_snapshot(&self) -> bytes::Bytes {
        let snap = self
            .shared
            .replay
            .lock()
            .map(|r| r.snapshot())
            .unwrap_or_default();
        self.with_replay_prefixes(snap, true)
    }

    /// Compatibility tail for viewers or PTYs that cannot consume a native viewport redraw.
    pub fn resync_snapshot(&self) -> bytes::Bytes {
        let tail = self
            .shared
            .replay
            .lock()
            .map(|r| r.tail(64 * 1024))
            .unwrap_or_default();
        self.with_replay_prefixes(tail, true)
    }

    /// 回放尾部 n 字节：锁内只拷尾部，供屏幕采样等热路径使用
    pub fn replay_tail(&self, n: usize) -> bytes::Bytes {
        let tail = self
            .shared
            .replay
            .lock()
            .map(|r| r.tail(n))
            .unwrap_or_default();
        self.with_replay_prefixes(tail, false)
    }

    /// 回放快照的 base64（wire 协议直发）
    pub fn replay_b64(&self) -> String {
        b64_encode(&self.replay_snapshot())
    }

    /// 低延迟同步写输入：一个 mutex 临界区完成 write+flush，
    /// 不为每个按键创建异步任务。
    pub fn write_input(&self, input: &[u8]) {
        if input.is_empty() {
            return;
        }
        self.last_input_ms.store(now_millis(), Ordering::Relaxed);
        if let Ok(mut w) = self.writer.lock() {
            let _ = w.write_all(input);
            let _ = w.flush();
        }
    }

    /// Seed tmux's cached terminal defaults after attaching a renderer. Its startup
    /// OSC queries may already be in replay, where query replies are suppressed.
    /// tmux consumes these reports itself; never send them to a direct PTY process.
    pub fn set_terminal_colors(&self, foreground: u32, background: u32) {
        if self.tmux_session_name.is_none() {
            return;
        }
        let mut reports = String::new();
        for (code, color) in [(10, foreground), (11, background)] {
            let (r, g, b) = ((color >> 24) as u8, (color >> 16) as u8, (color >> 8) as u8);
            reports.push_str(&format!(
                "\x1b]{code};rgb:{r:02x}{r:02x}/{g:02x}{g:02x}/{b:02x}{b:02x}\x1b\\"
            ));
        }
        self.write_input(reports.as_bytes());
    }

    pub fn interaction_recent(&self) -> bool {
        now_millis().saturating_sub(self.last_input_ms.load(Ordering::Relaxed)) <= 75
    }

    /// 距最近一次 PTY 输出的秒数；尚无输出时返回 None。
    pub fn secs_since_output(&self) -> Option<f64> {
        let ms = self.shared.last_output_ms.load(Ordering::Relaxed);
        if ms == 0 {
            return None;
        }
        Some(now_millis().saturating_sub(ms) as f64 / 1000.0)
    }
    pub fn set_focused(&self, focused: bool) {
        self.focused.store(focused, Ordering::Relaxed);
    }
    pub fn is_focused(&self) -> bool {
        self.focused.load(Ordering::Relaxed)
    }

    /// `pixel_width`/`pixel_height`：整个终端区域的像素尺寸（cols*cell_width, rows*line_height）。
    /// TIOCGWINSZ 不填这两个字段的话，Kitty 图形协议的客户端（如 `kitten icat`）会直接拒绝发图，
    /// 因为它无法把像素尺寸换算成格子。
    pub fn resize(&self, cols: u16, rows: u16, pixel_width: u16, pixel_height: u16) -> Result<()> {
        let _gate = self.shared.stream_gate.lock().ok();
        self.pty_master
            .lock()
            .map_err(|_| anyhow::anyhow!("pty master lock poisoned"))?
            .resize(portable_pty::PtySize {
                rows,
                cols,
                pixel_width,
                pixel_height,
            })?;
        self.shared.screen.resize(cols, rows);
        self.size.store(pack_size(cols, rows), Ordering::Relaxed);
        Ok(())
    }

    /// Current terminal size `(cols, rows)`, kept in sync with `resize`.
    pub fn size(&self) -> (u16, u16) {
        unpack_size(self.size.load(Ordering::Relaxed))
    }

    /// Whether the pane is currently on the alternate screen (full-screen app).
    pub fn alt_screen(&self) -> bool {
        self.shared.alt_screen.load(Ordering::Relaxed)
    }

    /// 等待退出事件
    pub async fn next_event(&self) -> Option<SessionEvent> {
        let mut rx = self.exit_rx.lock().await;
        rx.recv().await
    }

    /// 非阻塞尝试取退出事件（轮询泵用）
    pub fn try_take_exit(&self) -> Option<SessionEvent> {
        let mut rx = match self.exit_rx.try_lock() {
            Ok(rx) => rx,
            Err(_) => return None,
        };
        rx.try_recv().ok()
    }

    pub fn tmux_session_name(&self) -> Option<&str> {
        self.tmux_session_name.as_deref()
    }

    pub fn initial_directory(&self) -> &Path {
        &self.cwd
    }

    pub fn kill_persistent(&self) -> bool {
        // 先杀 tmux server-side session，再终止本地 attach client。
        let destroyed =
            if let (Some(server), Some(name)) = (&self.tmux_server_name, &self.tmux_session_name) {
                let target = format!("={name}");
                let _ = std::process::Command::new("tmux")
                    .args(["-L", server, "kill-session", "-t"])
                    .arg(&target)
                    .status();
                std::process::Command::new("tmux")
                    .args(["-L", server, "has-session", "-t"])
                    .arg(&target)
                    .status()
                    .is_ok_and(|status| !status.success())
            } else {
                true
            };
        if destroyed {
            self.kill();
        }
        destroyed
    }

    pub fn kill(&self) {
        if let Ok(mut killer) = self.shared.killer.lock() {
            let _ = killer.kill();
        }
    }

    /// 从后台 tmux 会话捕获历史缓冲区（解决首次/重连 attach 时历史缺失）。
    pub fn capture_history(&self) -> Option<Vec<u8>> {
        let name = self.tmux_session_name.as_deref()?;
        let server = self.tmux_server_name.as_deref()?;
        let target = format!("={name}");
        let output = std::process::Command::new("tmux")
            .args([
                "-L",
                server,
                "capture-pane",
                "-p",
                "-e",
                "-S",
                "-50000",
                "-t",
                &target,
            ])
            .output()
            .ok()?;
        if output.status.success() && !output.stdout.is_empty() {
            Some(output.stdout)
        } else {
            None
        }
    }
}

fn update_tmux_environment(server: &str, session: &str, env: &[(String, String)]) {
    // 单次 tmux 调用批量设置（`\;` 分隔多条命令），避免每变量一次 fork+exec。
    if env.is_empty() {
        return;
    }
    let mut args: Vec<String> = vec!["-L".into(), server.into()];
    for (index, (key, value)) in env.iter().enumerate() {
        if index > 0 {
            args.push(";".into());
        }
        args.push("set-environment".into());
        args.push("-t".into());
        args.push(session.into());
        args.push(key.clone());
        args.push(value.clone());
    }
    let _ = std::process::Command::new("tmux")
        .args(&args)
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .status();
}

/// tmux server 全局配置是幂等的且与会话无关：每个 tmux server 每进程只配置一次，
/// 避免每次 spawn/attach 都 fork 8+ 个子进程（启动恢复 N 个会话时放大为 N×13 次）。
/// 仅在全部命令成功后才缓存；首次 spawn 时 server 尚未启动属预期失败，
/// 不缓存、下次 spawn 重试（此时 server 已由 new-session -f 拉起并读取配置）。
fn configure_tmux_server(server: &str, config_path: &Path) {
    use std::sync::{Mutex, OnceLock};
    static CONFIGURED: OnceLock<Mutex<std::collections::HashSet<String>>> = OnceLock::new();
    let configured = CONFIGURED.get_or_init(|| Mutex::new(std::collections::HashSet::new()));
    {
        let done = configured.lock().unwrap_or_else(|e| e.into_inner());
        if done.contains(server) {
            return;
        }
    }
    if configure_tmux_server_inner(server, config_path) {
        let mut done = configured.lock().unwrap_or_else(|e| e.into_inner());
        done.insert(server.to_string());
    }
}

/// 返回全部命令是否成功。
fn configure_tmux_server_inner(server: &str, config_path: &Path) -> bool {
    // tmux 接管鼠标：滚轮可浏览历史，并在全屏应用中透传；
    // 按住 Shift 时仍可在前端直接划词复制。
    let mut all_ok = true;
    for (option, value) in [
        ("status", "off"),
        ("mouse", "on"),
        ("extended-keys", "on"),
        ("extended-keys-format", "csi-u"),
        ("history-limit", "50000"),
        ("set-clipboard", "on"),
        ("set-titles", "off"),
        // Kitty 图形协议的 APC 序列靠 tmux passthrough 才能穿过 tmux 到达 muxlane；
        // 关着的话 tmux 会把图片数据整个吞掉，只剩占位符。
        ("allow-passthrough", "on"),
    ] {
        // Older tmux lacks some key/graphics options; skip unknown options quietly.
        let ok = std::process::Command::new("tmux")
            .args(["-L", server, "set-option", "-gq", option, value])
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status()
            .is_ok_and(|status| status.success());
        all_ok &= ok;
    }

    // `-f` 只在 server 首次启动时读取；常驻 server 需要主动刷新按键绑定。
    let sourced = std::process::Command::new("tmux")
        .args(["-L", server, "source-file"])
        .arg(config_path)
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .status()
        .is_ok_and(|status| status.success());
    // The tmux server inherits the environment of the process that first starts
    // it. Clear Pi's identity there too, otherwise `new-session -A` can re-inject
    // the stale values into panes even after the client environment is sanitized.
    for name in ["PI_SESSION_FILE", "PI_SESSION_ID"] {
        let ok = std::process::Command::new("tmux")
            .args(["-L", server, "set-environment", "-gu", name])
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status()
            .is_ok_and(|status| status.success());
        all_ok &= ok;
    }
    all_ok && sourced
}

fn tmux_config_path() -> PathBuf {
    let base = std::env::var_os("XDG_RUNTIME_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(std::env::temp_dir)
        .join("muxlane");
    let _ = std::fs::create_dir_all(&base);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(&base, std::fs::Permissions::from_mode(0o700));
    }
    let path = base.join("tmux.conf");
    const CONFIG: &str = "\
set-option -g status off
# tmux persists sessions; keyboard shortcuts belong to the foreground application.
set-option -g prefix None
set-option -g prefix2 None
set-option -g set-titles off
set-option -g default-terminal \"xterm-256color\"
set-option -g terminal-overrides \",xterm-256color:RGB,tmux-256color:RGB,*-256color:RGB\"
set-option -gu terminal-features
set-option -ga terminal-features \",xterm-256color:RGB:clipboard:hyperlinks,tmux-256color:RGB:clipboard:hyperlinks,*-256color:RGB:clipboard:hyperlinks,*:clipboard:hyperlinks\"
set-option -g xterm-keys on
set-option -g history-limit 50000
set-option -g window-size latest
set-option -g mouse on
set-option -gq allow-passthrough on
set-option -g set-clipboard on
set-option -g copy-command \"if command -v pbcopy >/dev/null 2>&1; then pbcopy; elif command -v wl-copy >/dev/null 2>&1; then wl-copy; elif command -v xclip >/dev/null 2>&1; then xclip -selection clipboard; elif command -v xsel >/dev/null 2>&1; then xsel --clipboard --input; else cat >/dev/null; fi\"
set-option -sg escape-time 10
set-environment -gu NO_COLOR
set-environment -gu PI_SESSION_FILE
set-environment -gu PI_SESSION_ID
set-environment -g COLORTERM truecolor
set-environment -g CLICOLOR 1
set-environment -g CLICOLOR_FORCE 1
set-environment -g FORCE_COLOR 1
set-window-option -g allow-rename on
set-window-option -g automatic-rename off
set-window-option -g mode-keys vi
bind-key v copy-mode
bind-key -T copy-mode-vi v send-keys -X begin-selection
bind-key -T copy-mode-vi y send-keys -X copy-selection-and-cancel
bind-key -T copy-mode-vi Enter send-keys -X copy-selection-and-cancel
bind-key -T copy-mode-vi Escape send-keys -X cancel
bind-key -n MouseDrag1Pane if-shell -F \"#{||:#{pane_in_mode},#{mouse_any_flag}}\" { send-keys -M } { copy-mode -M }
bind-key -T copy-mode-vi MouseDragEnd1Pane send-keys -X copy-selection-and-cancel
bind-key -T copy-mode MouseDragEnd1Pane send-keys -X copy-selection-and-cancel
bind-key -T copy-mode-vi MouseUp1Pane send-keys -X copy-selection-and-cancel
bind-key -T copy-mode MouseUp1Pane send-keys -X copy-selection-and-cancel
bind-key -T copy-mode-vi WheelDownPane select-pane \\; send-keys -X -N 5 scroll-down-and-cancel
bind-key -T copy-mode WheelDownPane select-pane \\; send-keys -X -N 5 scroll-down-and-cancel
bind-key -T copy-mode-vi DoubleClick1Pane send-keys -X select-word \\; send-keys -X copy-pipe
bind-key -n DoubleClick1Pane if-shell -F \"#{||:#{pane_in_mode},#{mouse_any_flag}}\" { send-keys -M } { select-pane ; copy-mode -H ; send-keys -X select-word ; send-keys -X copy-pipe }
bind-key -T copy-mode-vi TripleClick1Pane send-keys -X select-line \\; send-keys -X copy-pipe
bind-key -n TripleClick1Pane if-shell -F \"#{||:#{pane_in_mode},#{mouse_any_flag}}\" { send-keys -M } { select-pane ; copy-mode -H ; send-keys -X select-line ; send-keys -X copy-pipe }
";
    if std::fs::read_to_string(&path).ok().as_deref() != Some(CONFIG) {
        let _ = std::fs::write(&path, CONFIG);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));
        }
    }
    path
}

fn sanitize_tmux_name(input: &str) -> String {
    input
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || "_-".contains(c) {
                c
            } else {
                '_'
            }
        })
        .collect()
}

fn pack_size(cols: u16, rows: u16) -> u64 {
    (cols as u64) | ((rows as u64) << 32)
}

fn unpack_size(packed: u64) -> (u16, u16) {
    ((packed & 0xffff) as u16, ((packed >> 32) & 0xffff) as u16)
}

/// Ask tmux whether the pane is on the alternate screen right now.
fn tmux_alternate_on(server: &str, session: &str) -> Option<bool> {
    let output = std::process::Command::new("tmux")
        .args([
            "-L",
            server,
            "display-message",
            "-p",
            "-t",
            session,
            "#{alternate_on}",
        ])
        .output()
        .ok()?;
    output
        .status
        .success()
        .then(|| String::from_utf8_lossy(&output.stdout).trim() == "1")
}

/// Track `DECSET/DECRST ?1049/?1047/?47` across chunks. Good enough for the
/// screen-diff gate, which only needs to know whether scrolling is possible.
fn scan_alt_screen(mut state: bool, bytes: &[u8]) -> bool {
    let mut i = 0;
    while i + 5 < bytes.len() {
        if bytes[i] != 0x1b || bytes[i + 1] != b'[' || bytes[i + 2] != b'?' {
            i += 1;
            continue;
        }
        let start = i + 3;
        let mut j = start;
        while j < bytes.len() && bytes[j].is_ascii_digit() {
            j += 1;
        }
        if j < bytes.len() {
            let alt = matches!(&bytes[start..j], b"1049" | b"1047" | b"47");
            match bytes[j] {
                b'h' if alt => state = true,
                b'l' if alt => state = false,
                _ => {}
            }
        }
        i = j;
    }
    state
}

fn now_millis() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[test]
    fn input_mode_scan_tracks_mouse_paste_and_cursor_keys() {
        let mut parser = vte::Parser::new();
        let modes = scan_input_modes(
            InputModes::default(),
            &mut parser,
            b"\x1b[?1002h\x1b[?1006h",
        );
        assert!(modes.drag && modes.sgr_mouse && !modes.motion);
        assert_eq!(modes.prefix(), b"\x1b[?1002h\x1b[?1006h");
        // 1003 是全覆盖档；2004 / 1 各自独立。
        let modes = scan_input_modes(modes, &mut parser, b"\x1b[?1003h\x1b[?2004h\x1b[?1h");
        assert!(modes.motion && modes.bracketed_paste && modes.app_cursor);
        assert_eq!(
            modes.prefix(),
            b"\x1b[?1h\x1b[?1002h\x1b[?1003h\x1b[?1006h\x1b[?2004h"
        );
        // 关掉 1003 不影响仍在生效的 1002。
        let modes = scan_input_modes(modes, &mut parser, b"\x1b[?1003l");
        assert!(!modes.motion && modes.drag);
        // 应用退出时整组关闭，前缀归空。
        let modes = scan_input_modes(
            modes,
            &mut parser,
            b"\x1b[?1000l\x1b[?1002l\x1b[?1006l\x1b[?2004l\x1b[?1l",
        );
        assert_eq!(modes, InputModes::default());
        assert!(modes.prefix().is_empty());
    }

    /// 回放本身只有屏幕内容；没有模式前缀时，后加入的查看器会退化发 X10 鼠标。
    #[test]
    fn replay_prefix_restores_mouse_modes_for_late_viewers() {
        let mut parser = vte::Parser::new();
        let modes = scan_input_modes(
            InputModes::default(),
            &mut parser,
            b"\x1b[?1002h\x1b[?1006h",
        );
        let viewer = crate::VTerm::new(80, 24);
        assert!(!viewer.modes().mouse);
        viewer.feed_silent(&modes.prefix());
        assert!(viewer.modes().mouse, "viewer must learn mouse tracking");
        assert!(viewer.modes().sgr_mouse, "viewer must send SGR, not X10");
    }

    #[test]
    fn replay_prefix_preserves_hidden_cursor_after_the_hide_sequence_is_truncated() {
        let mut output = b"\x1b[?25l".to_vec();
        for _ in 0..5000 {
            output.extend_from_slice(b"\x1b[2;3HWorking on a long task");
        }
        let modes = scan_input_modes(InputModes::default(), &mut vte::Parser::new(), &output);
        let mut replay = ReplayBuffer::new(REPLAY_CAP);
        replay.push(&output);
        let tail = replay.tail(64 * 1024);
        assert!(!tail.windows(6).any(|bytes| bytes == b"\x1b[?25l"));

        let viewer = crate::VTerm::new(80, 24);
        viewer.feed_silent(&modes.prefix());
        viewer.feed_silent(&tail);
        let snapshot = viewer.render_snapshot();
        assert!(
            snapshot.cursor.is_none(),
            "a late remote viewer must not blink a cursor over task output"
        );
        assert!(
            snapshot.logical_cursor.is_some(),
            "IME still needs a logical position"
        );
    }

    #[test]
    fn replay_prefix_restores_a_shown_cursor_when_the_viewer_was_hidden() {
        let modes = scan_input_modes(InputModes::default(), &mut vte::Parser::new(), b"\x1b[?25h");
        let viewer = crate::VTerm::new(80, 24);
        viewer.feed_silent(b"\x1b[?25l");
        viewer.feed_silent(&modes.prefix());
        viewer.feed_silent(b"\x1b[2;3HReady for input");
        assert!(
            viewer.render_snapshot().cursor.is_some(),
            "replay must restore visible cursors as well as hidden cursors"
        );
    }

    #[test]
    fn cursor_modes_survive_every_control_sequence_split_and_reset() {
        let hide = b"\x1b[?25l";
        let show = b"\x1b[?25h";
        for split in 0..=hide.len() {
            let mut parser = vte::Parser::new();
            let modes = scan_input_modes(InputModes::default(), &mut parser, &hide[..split]);
            let modes = scan_input_modes(modes, &mut parser, &hide[split..]);
            assert_eq!(modes.prefix(), hide, "hide split at {split}");
            let modes = scan_input_modes(modes, &mut parser, &show[..split]);
            let modes = scan_input_modes(modes, &mut parser, &show[split..]);
            assert_eq!(modes.prefix(), show, "show split at {split}");
            let modes = scan_input_modes(modes, &mut parser, hide);
            let modes = scan_input_modes(modes, &mut parser, b"\x1bc");
            assert_eq!(modes.prefix(), show, "reset must restore a visible cursor");
        }
    }

    #[test]
    fn cursor_mode_scan_keeps_controls_interleaved_with_kitty_images() {
        let mut kitty = crate::kitty_graphics::KittyGraphicsScanner::new();
        let clean = kitty.process(b"\x1b_Ga=t,f=32,s=1,v=1,i=1;AAAA\x1b[?25lAA==\x1b\\");
        let modes = scan_input_modes(InputModes::default(), &mut vte::Parser::new(), &clean);
        assert_eq!(modes.prefix(), b"\x1b[?25l");
        assert_eq!(kitty.image_count(), 1);
    }

    #[test]
    fn alt_screen_scan_tracks_enter_and_exit() {
        assert!(scan_alt_screen(false, b"\x1b[?1049h"));
        assert!(!scan_alt_screen(true, b"\x1b[?1049l"));
        assert!(scan_alt_screen(false, b"\x1b[?47h"));
        assert!(!scan_alt_screen(true, b"\x1b[?47l"));
        assert!(scan_alt_screen(false, b"\x1b[?1047h"));
        assert!(!scan_alt_screen(false, b"\x1b[?25l"));
    }

    struct TmuxServerCleanup {
        name: String,
        socket_path: PathBuf,
    }

    impl TmuxServerCleanup {
        fn new(name: String) -> Self {
            let socket_path = std::env::var_os("TMUX_TMPDIR")
                .map(PathBuf::from)
                .unwrap_or_else(|| PathBuf::from("/tmp"))
                .join(format!("tmux-{}", unsafe { libc_getuid() }))
                .join(&name);
            Self { name, socket_path }
        }
    }

    impl Drop for TmuxServerCleanup {
        fn drop(&mut self) {
            let _ = std::process::Command::new("tmux")
                .args(["-L", &self.name, "kill-server"])
                .stdout(std::process::Stdio::null())
                .stderr(std::process::Stdio::null())
                .status();
            let _ = std::fs::remove_file(&self.socket_path);
        }
    }

    #[test]
    fn muxlane_tmux_config_enables_scrollback_without_status_bar() {
        let config = std::fs::read_to_string(tmux_config_path()).unwrap();
        assert!(config.contains("set-option -g mouse on"));
        assert!(config.contains("set-option -g prefix None"));
        assert!(config.contains("set-option -g prefix2 None"));
        assert!(config.contains("set-option -gq allow-passthrough on"));
        assert!(config.contains("set-option -g set-titles off"));
        assert!(config.contains("set-option -g status off"));
        assert!(config.contains("set-option -g copy-command"));
        assert!(config.contains("set-option -g xterm-keys on"));
        assert!(config.contains("set-option -g history-limit 50000"));
        assert!(config.contains("set-environment -gu PI_SESSION_FILE"));
        assert!(config.contains("set-environment -gu PI_SESSION_ID"));
        assert!(config.contains("copy-mode -M"));
        assert!(config.contains("bind-key -T copy-mode-vi WheelDownPane"));
        assert!(config.contains("bind-key -T copy-mode WheelDownPane"));
        assert_eq!(config.matches("scroll-down-and-cancel").count(), 2);
        assert!(config.contains("MouseDragEnd1Pane"));
        assert!(config.contains("MouseUp1Pane"));
        // 应用自己抓鼠标（pie 就是）时双击/三击也要给应用，不能又被 tmux 抢去选词。
        for click in ["DoubleClick1Pane", "TripleClick1Pane"] {
            assert!(
                config
                    .lines()
                    .any(|line| line.starts_with(&format!("bind-key -n {click} "))
                        && line.contains("mouse_any_flag")
                        && line.contains("copy-mode -H")),
                "{click} must yield to mouse-aware apps"
            );
        }
        assert!(config.contains("bind-key -T copy-mode-vi DoubleClick1Pane"));
        assert!(config.contains("bind-key -T copy-mode-vi TripleClick1Pane"));
    }

    #[test]
    fn tmux_config_reloads_idempotently_and_copy_mode_exits_at_bottom() {
        let socket = format!(
            "muxlane-config-test-{}-{}",
            std::process::id(),
            now_millis()
        );
        let config = tmux_config_path();
        let pane = "probe:0.0";

        let started = std::process::Command::new("tmux")
            .args([
                "-L",
                &socket,
                "-f",
                "/dev/null",
                "new-session",
                "-d",
                "-x",
                "80",
                "-y",
                "24",
                "-s",
                "probe",
                "bash --noprofile --norc",
            ])
            .status()
            .unwrap();
        assert!(started.success());
        let _cleanup = TmuxServerCleanup::new(socket.clone());

        for _ in 0..2 {
            configure_tmux_server(&socket, &config);
        }

        for option in ["prefix", "prefix2"] {
            let output = std::process::Command::new("tmux")
                .args(["-L", &socket, "show-options", "-gqv", option])
                .output()
                .unwrap();
            assert_eq!(
                String::from_utf8_lossy(&output.stdout).trim(),
                "None",
                "{option} must not intercept foreground application keys"
            );
        }

        for (event, selection) in [
            ("DoubleClick1Pane", "select-word"),
            ("TripleClick1Pane", "select-line"),
        ] {
            let output = std::process::Command::new("tmux")
                .args(["-L", &socket, "list-keys", "-T", "root"])
                .output()
                .unwrap();
            let bindings = String::from_utf8_lossy(&output.stdout);
            assert!(
                bindings.lines().any(|line| {
                    line.contains(event)
                        && line.contains("mouse_any_flag")
                        && line.contains(selection)
                        && line.contains("copy-pipe")
                }),
                "{event} must forward to mouse-aware apps and only copy-mode otherwise: {bindings}"
            );
        }

        for table in ["copy-mode-vi", "copy-mode"] {
            let output = std::process::Command::new("tmux")
                .args(["-L", &socket, "list-keys", "-T", table])
                .output()
                .unwrap();
            let bindings = String::from_utf8_lossy(&output.stdout);
            assert!(
                bindings.lines().any(|line| line.contains("WheelDownPane")
                    && line.contains("scroll-down-and-cancel")),
                "missing WheelDownPane cancel binding in {table}: {bindings}"
            );
        }

        let output = std::process::Command::new("tmux")
            .args(["-L", &socket, "show-options", "-gqv", "terminal-features"])
            .output()
            .unwrap();
        let features = String::from_utf8_lossy(&output.stdout);
        assert_eq!(
            features.matches("xterm-256color:RGB:clipboard").count(),
            1,
            "terminal-features should stay idempotent: {features}"
        );

        std::process::Command::new("tmux")
            .args(["-L", &socket, "send-keys", "-t", pane, "seq 1 200", "Enter"])
            .status()
            .unwrap();
        let deadline = std::time::Instant::now() + Duration::from_secs(3);
        loop {
            let output = std::process::Command::new("tmux")
                .args([
                    "-L",
                    &socket,
                    "display-message",
                    "-p",
                    "-t",
                    pane,
                    "#{history_size}",
                ])
                .output()
                .unwrap();
            let history_size = String::from_utf8_lossy(&output.stdout)
                .trim()
                .parse::<usize>()
                .unwrap_or(0);
            if history_size >= 10 {
                break;
            }
            assert!(
                std::time::Instant::now() < deadline,
                "timed out waiting for tmux history, size={history_size}"
            );
            std::thread::sleep(Duration::from_millis(10));
        }
        assert!(std::process::Command::new("tmux")
            .args(["-L", &socket, "copy-mode", "-t", pane, "-H"])
            .status()
            .unwrap()
            .success());
        assert!(std::process::Command::new("tmux")
            .args([
                "-L",
                &socket,
                "send-keys",
                "-t",
                pane,
                "-X",
                "-N",
                "10",
                "scroll-up",
            ])
            .status()
            .unwrap()
            .success());

        for expected_mode in ["1", "0"] {
            assert!(std::process::Command::new("tmux")
                .args([
                    "-L",
                    &socket,
                    "send-keys",
                    "-t",
                    pane,
                    "-X",
                    "-N",
                    "5",
                    "scroll-down-and-cancel",
                ])
                .status()
                .unwrap()
                .success());
            let output = std::process::Command::new("tmux")
                .args([
                    "-L",
                    &socket,
                    "display-message",
                    "-p",
                    "-t",
                    pane,
                    "#{pane_in_mode}",
                ])
                .output()
                .unwrap();
            assert_eq!(
                String::from_utf8_lossy(&output.stdout).trim(),
                expected_mode
            );
        }
    }

    #[tokio::test]
    async fn spawn_echo_and_tap() {
        let cfg = LaunchCfg {
            agent: "shell_t1".into(),
            agent_type: AgentType::Shell,
            cwd: std::env::temp_dir(),
            env: vec![],
            program_override: Some("bash".into()),
            args: vec!["-c".into(), "echo hello-muxlane; sleep 0.2".into()],
            cols: 80,
            rows: 24,
            tmux_session: None,
        };
        let s = PtySession::spawn(cfg).unwrap();
        let (snap, mut rx) = s.subscribe();
        assert!(snap.is_empty()); // 起步无历史

        let marker = b"hello-muxlane";
        let mut got = Vec::new();
        for _ in 0..50 {
            match tokio::time::timeout(Duration::from_millis(100), rx.recv()).await {
                Ok(Ok(bytes)) => {
                    got.extend_from_slice(&bytes);
                    if got.windows(marker.len()).any(|window| window == marker) {
                        break;
                    }
                }
                _ => break,
            }
        }
        assert!(
            got.windows(marker.len()).any(|window| window == marker),
            "tap should receive program output"
        );

        let ev = tokio::time::timeout(Duration::from_secs(3), s.next_event()).await;
        assert!(matches!(ev, Ok(Some(SessionEvent::Exit { .. }))));

        let replay = s.replay_b64();
        assert!(!replay.is_empty());
    }

    #[tokio::test]
    async fn multiple_subscribers_same_stream() {
        let cfg = LaunchCfg {
            agent: "shell_t2".into(),
            agent_type: AgentType::Shell,
            cwd: std::env::temp_dir(),
            env: vec![],
            program_override: Some("bash".into()),
            args: vec![
                "-c".into(),
                "for i in 1 2 3; do echo tick-$i; sleep 0.15; done".into(),
            ],
            cols: 80,
            rows: 24,
            tmux_session: None,
        };
        let s = PtySession::spawn(cfg).unwrap();
        let (_s1, mut rx1) = s.subscribe();
        let (_s2, mut rx2) = s.subscribe();

        let mut got1 = Vec::new();
        let mut got2 = Vec::new();
        let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
        while tokio::time::Instant::now() < deadline {
            tokio::select! {
                r = rx1.recv() => if let Ok(b) = r { got1.extend_from_slice(&b); },
                r = rx2.recv() => if let Ok(b) = r { got2.extend_from_slice(&b); },
                _ = tokio::time::sleep(Duration::from_millis(50)) => {}
            }
            if got1.windows(6).any(|w| w == b"tick-3") && got2.windows(6).any(|w| w == b"tick-3") {
                break;
            }
        }
        assert!(
            got1.windows(6).any(|w| w == b"tick-3"),
            "sub1 got all (PTY 输出为 tick-3\r\n)"
        );
        assert!(got2.windows(6).any(|w| w == b"tick-3"), "sub2 got all");
        s.kill();
    }

    #[tokio::test]
    async fn write_input_reaches_program() {
        let cfg = LaunchCfg {
            agent: "shell_t3".into(),
            agent_type: AgentType::Shell,
            cwd: std::env::temp_dir(),
            env: vec![],
            program_override: Some("bash".into()),
            args: vec!["-c".into(), "read line; echo GOT:$line".into()],
            cols: 80,
            rows: 24,
            tmux_session: None,
        };
        let s = PtySession::spawn(cfg).unwrap();
        let (_snap, mut rx) = s.subscribe();
        tokio::time::sleep(Duration::from_millis(200)).await;
        // Color reports belong to tmux and must never become direct-process input.
        s.set_terminal_colors(0x242831ff, 0xfaf9f6ff);
        s.write_input(b"ping\r\n");
        let mut got = Vec::new();
        for _ in 0..50 {
            match tokio::time::timeout(Duration::from_millis(100), rx.recv()).await {
                Ok(Ok(b)) => {
                    got.extend_from_slice(&b);
                    if got.windows(5).any(|w| w == b"GOT:p") {
                        break;
                    }
                }
                _ => break,
            }
        }
        assert!(
            got.windows(5).any(|w| w == b"GOT:p"),
            "input echoed through program"
        );
        s.kill();
    }

    #[tokio::test]
    async fn replay_covers_late_subscriber() {
        let cfg = LaunchCfg {
            agent: "shell_t4".into(),
            agent_type: AgentType::Shell,
            cwd: std::env::temp_dir(),
            env: vec![],
            program_override: Some("bash".into()),
            args: vec!["-c".into(), "echo early-output; sleep 0.5".into()],
            cols: 80,
            rows: 24,
            tmux_session: None,
        };
        let s = PtySession::spawn(cfg).unwrap();
        // 等第一个程序输出完成
        tokio::time::sleep(Duration::from_millis(400)).await;
        // 晚到的订阅者通过 replay 拿到历史
        let (snap, _rx) = s.subscribe();
        assert!(
            snap.windows(12).any(|w| w == b"early-output"),
            "late subscriber sees replay"
        );
        s.kill();
    }
    #[test]
    fn replay_prefix_preserves_cursor_style_across_input_chunks() {
        let mut parser = vte::Parser::new();
        let modes = scan_input_modes(InputModes::default(), &mut parser, b"\x1b[6");
        let modes = scan_input_modes(modes, &mut parser, b" q");
        assert_eq!(modes.cursor_style, Some(6));
        assert!(modes.prefix().windows(5).any(|bytes| bytes == b"\x1b[6 q"));
        let modes = scan_input_modes(modes, &mut parser, b"\x1b[0 q");
        assert_eq!(modes.cursor_style, Some(0));
    }

    #[tokio::test]
    async fn remote_subscription_redraws_only_the_current_tmux_screen() {
        let socket = format!(
            "muxlane-screen-test-{}-{}",
            std::process::id(),
            now_millis()
        );
        let _cleanup = TmuxServerCleanup::new(socket.clone());
        let session = PtySession::spawn_with_tmux_socket(
            LaunchCfg {
                agent: "screen-test".into(),
                agent_type: AgentType::Shell,
                cwd: std::env::temp_dir(),
                env: vec![],
                program_override: Some("bash".into()),
                args: vec![
                    "-c".into(),
                    "stty -echo; printf '\\033[2J\\033[H\\033[31mFIXED-HEADER中文é\\033[0m\\033[8;4HCURRENT-SCREEN-READY\\033[?25l\\033[6 q\\033[9;7H'; read -r line; printf 'LIVE-CONTINUATION'; sleep 10".into(),
                ],
                cols: 80,
                rows: 12,
                tmux_session: Some("screen".into()),
            },
            &socket,
        )
        .unwrap();
        tokio::time::timeout(Duration::from_secs(5), async {
            while !session
                .shared
                .screen
                .text_lines()
                .join("\n")
                .contains("CURRENT-SCREEN-READY")
                || session.shared.input_modes.lock().unwrap().cursor_hidden != Some(true)
            {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .expect("fixture screen ready");
        // Detect accidental replay even when tmux coalesces the producer's old output.
        session
            .shared
            .replay
            .lock()
            .unwrap()
            .push(&b"HISTORY-ONLY-DO-NOT-SEND\r\n".repeat(10000));
        let legacy_bytes = session.resync_snapshot().len();
        let (legacy, _, _) = session.subscribe_screen(false);
        assert!(legacy.windows(12).any(|bytes| bytes == b"HISTORY-ONLY"));
        let mut total_sent = 0;
        for attempt in 0..2 {
            let (prefix, mut output, _) = session.subscribe_screen(true);
            assert!(prefix.len() < 128, "initial frame is modes, not history");
            let viewer = crate::VTerm::new(80, 12);
            viewer.feed_silent(&prefix);
            let mut received = prefix.to_vec();
            tokio::time::timeout(Duration::from_secs(5), async {
                while !viewer
                    .text_lines()
                    .join("\n")
                    .contains("CURRENT-SCREEN-READY")
                {
                    let chunk = output.recv().await.unwrap();
                    received.extend_from_slice(&chunk);
                    viewer.feed_silent(&chunk);
                }
            })
            .await
            .expect("native current screen redraw");
            assert!(!received.windows(12).any(|bytes| bytes == b"HISTORY-ONLY"));
            assert!(
                received.len() < 8192,
                "one 80x12 viewport: {} bytes",
                received.len()
            );
            let expected = session.shared.screen.render_snapshot();
            let actual = viewer.render_snapshot();
            assert_eq!(actual.rows, expected.rows);
            let cursor = |snapshot: &crate::vterm::RenderSnapshot| {
                snapshot
                    .logical_cursor
                    .as_ref()
                    .map(|cursor| (cursor.col, cursor.row))
            };
            assert_eq!(cursor(&actual), cursor(&expected));
            assert!(
                viewer.render_snapshot().cursor.is_none(),
                "hidden cursor remains hidden"
            );
            assert!(
                viewer.modes().alt_screen,
                "restore outer tmux client alternate screen"
            );
            total_sent += received.len();
            if attempt == 0 {
                session.write_input(b"continue\n");
                tokio::time::timeout(Duration::from_secs(5), async {
                    while !viewer.text_lines().join("\n").contains("LIVE-CONTINUATION") {
                        viewer.feed_silent(&output.recv().await.unwrap());
                    }
                })
                .await
                .expect("live output after snapshot");
            }
        }
        eprintln!("remote screen: old tail {legacy_bytes} bytes; two current-screen opens {total_sent} bytes");
        session.kill_persistent();
    }

    #[tokio::test]
    async fn remote_screen_redraw_completes_during_continuous_output() {
        let socket = format!(
            "muxlane-screen-burst-{}-{}",
            std::process::id(),
            now_millis()
        );
        let _cleanup = TmuxServerCleanup::new(socket.clone());
        let session = PtySession::spawn_with_tmux_socket(
            LaunchCfg {
                agent: "screen-burst".into(),
                agent_type: AgentType::Shell,
                cwd: std::env::temp_dir(),
                env: vec![],
                program_override: Some("bash".into()),
                args: vec![
                    "-c".into(),
                    "while :; do printf '\\rBUSY-CURRENT-VIEW'; done".into(),
                ],
                cols: 80,
                rows: 12,
                tmux_session: Some("burst".into()),
            },
            &socket,
        )
        .unwrap();
        tokio::time::timeout(Duration::from_secs(5), async {
            while !session
                .shared
                .screen
                .text_lines()
                .join("\n")
                .contains("BUSY-CURRENT-VIEW")
            {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .expect("continuous output ready");
        let producer = Arc::clone(&session);
        let (prefix, _, _) = tokio::time::timeout(
            Duration::from_secs(3),
            tokio::task::spawn_blocking(move || producer.subscribe_screen(true)),
        )
        .await
        .expect("redraw command cannot wait for the gated PTY reader")
        .unwrap();
        assert!(prefix.len() < 128);
        session.kill_persistent();
    }

    #[tokio::test]
    async fn tmux_forwards_ctrl_b_and_following_alt_m_to_foreground() {
        let socket = format!("muxlane-keys-test-{}-{}", std::process::id(), now_millis());
        let _cleanup = TmuxServerCleanup::new(socket.clone());
        let cfg = LaunchCfg {
            agent: "keys-test".into(),
            agent_type: AgentType::Shell,
            cwd: std::env::temp_dir(),
            env: vec![],
            program_override: Some("bash".into()),
            args: vec![
                "-c".into(),
                r#"
stty raw -echo
printf 'KEYS-READY\r\n'
keys=""
IFS= read -r -N 3 -t 3 keys || true
printf '\r\nKEYS-HEX:%s\r\n' "$(printf '%s' "$keys" | od -An -tx1 | tr -d ' \n')"
sleep 1
"#
                .into(),
            ],
            cols: 80,
            rows: 24,
            tmux_session: Some("keys".into()),
        };
        let session = PtySession::spawn_with_tmux_socket(cfg, &socket).unwrap();
        let (replay, mut output) = session.subscribe();
        let mut received = replay.to_vec();
        for (marker, input) in [
            (b"KEYS-READY".as_slice(), b"\x02\x1bm".as_slice()),
            (b"KEYS-HEX:021b6d".as_slice(), b"".as_slice()),
        ] {
            tokio::time::timeout(Duration::from_secs(5), async {
                while !received.windows(marker.len()).any(|bytes| bytes == marker) {
                    received.extend_from_slice(&output.recv().await.unwrap());
                }
            })
            .await
            .unwrap_or_else(|_| {
                panic!(
                    "tmux intercepted foreground keys: {}",
                    String::from_utf8_lossy(&received)
                )
            });
            session.write_input(input);
        }
        session.kill_persistent();
    }

    #[tokio::test]
    async fn tmux_forwards_default_color_queries_to_renderer() {
        let socket = format!(
            "muxlane-colors-test-{}-{}",
            std::process::id(),
            now_millis()
        );
        let cfg = LaunchCfg {
            agent: "colors-a".into(),
            agent_type: AgentType::Shell,
            cwd: std::env::temp_dir(),
            env: vec![],
            program_override: Some("bash".into()),
            args: vec![
                "-c".into(),
                r#"
read -r start
stty -echo -icanon
printf '\033]11;?\007'
reply=""
while IFS= read -r -n 1 -t 3 byte; do
    reply+="$byte"
    if [[ "$byte" == $'\a' || "$byte" == '\' ]]; then break; fi
done
if [[ "$reply" == *"rgb:fafa/f9f9/f6f6"* ]]; then
    printf '\r\nCOLOR-QUERY-OK\r\n'
else
    printf '\r\nCOLOR-QUERY-FAILED: %q\r\n' "$reply"
fi
sleep 1
"#
                .into(),
            ],
            cols: 80,
            rows: 24,
            tmux_session: Some("colors".into()),
        };
        let session = PtySession::spawn_with_tmux_socket(cfg, &socket).unwrap();
        let _cleanup = TmuxServerCleanup::new(socket);
        let (vterm, mut effects) = crate::VTerm::new_with_clipboard(80, 24);
        vterm.set_default_colors(0x242831ff, 0xfaf9f6ff, 0x3d6cd8ff);
        tokio::time::sleep(Duration::from_millis(100)).await;
        let (replay, mut output) = session.subscribe();
        // Match a view attaching after tmux has already queried colors: replay
        // remains silent, then the renderer seeds tmux's cached defaults.
        vterm.feed_silent(&replay);
        session.set_terminal_colors(0x242831ff, 0xfaf9f6ff);
        session.write_input(b"start\n");
        let mut received = Vec::new();
        let deadline = tokio::time::sleep(Duration::from_secs(5));
        tokio::pin!(deadline);
        loop {
            tokio::select! {
                Ok(bytes) = output.recv() => {
                    received.extend_from_slice(&bytes);
                    vterm.feed(&bytes);
                    if received.windows(14).any(|w| w == b"COLOR-QUERY-OK") {
                        break;
                    }
                }
                Some(crate::TermSideEffect::PtyWrite(bytes) | crate::TermSideEffect::ColorReply(bytes)) = effects.recv() => {
                    session.write_input(&bytes);
                }
                _ = &mut deadline => {
                    panic!("tmux color query failed: {}", String::from_utf8_lossy(&received));
                }
            }
        }
        session.kill_persistent();
    }

    #[test]
    fn tmux_preserves_osc8_links_when_attaching_and_reattaching() {
        let socket = format!("muxlane-links-test-{}-{}", std::process::id(), now_millis());
        let cfg = LaunchCfg {
            agent: "links-test".into(),
            agent_type: AgentType::Shell,
            cwd: std::env::temp_dir(),
            env: vec![],
            program_override: Some("/bin/sh".into()),
            args: vec![
                "-c".into(),
                r"printf '\033]8;;https://example.com/docs\033\\Read docs\033]8;;\033\\'; exec sleep 10".into(),
            ],
            cols: 80,
            rows: 24,
            tmux_session: Some("links".into()),
        };
        let _cleanup = TmuxServerCleanup::new(socket.clone());
        for _ in 0..2 {
            let session = PtySession::spawn_with_tmux_socket(cfg.clone(), &socket).unwrap();
            let deadline = std::time::Instant::now() + Duration::from_secs(2);
            loop {
                let terminal = crate::VTerm::new(80, 24);
                terminal.feed_silent(&session.replay_snapshot());
                if terminal.link_at(0, 3).as_deref() == Some("https://example.com/docs") {
                    break;
                }
                assert!(
                    std::time::Instant::now() < deadline,
                    "tmux discarded OSC8 hyperlink metadata"
                );
                std::thread::sleep(Duration::from_millis(20));
            }
            session.kill();
        }
    }

    #[test]
    fn tmux_session_survives_client_detach_and_reattaches() {
        let socket = format!(
            "muxlane-persist-test-{}-{}",
            std::process::id(),
            now_millis()
        );
        let name = "persist".to_string();
        let cfg = LaunchCfg {
            agent: "persist-a".into(),
            agent_type: AgentType::Shell,
            cwd: std::env::current_dir().unwrap(),
            env: vec![],
            program_override: Some("/bin/sh".into()),
            args: vec![
                "-c".into(),
                "printf 'phase-one\n'; sleep 0.4; printf 'phase-two\n'; exec sleep 5".into(),
            ],
            cols: 80,
            rows: 24,
            tmux_session: Some(name.clone()),
        };
        let first = PtySession::spawn_with_tmux_socket(cfg.clone(), &socket).unwrap();
        let _cleanup = TmuxServerCleanup::new(socket.clone());
        std::thread::sleep(Duration::from_millis(180));
        assert!(String::from_utf8_lossy(&first.replay_snapshot()).contains("phase-one"));
        first.kill();
        std::thread::sleep(Duration::from_millis(500));
        assert!(std::process::Command::new("tmux")
            .args(["-L", &socket, "has-session", "-t", &name])
            .status()
            .unwrap()
            .success());

        let second = PtySession::spawn_with_tmux_socket(cfg, &socket).unwrap();
        std::thread::sleep(Duration::from_millis(180));
        let replay = String::from_utf8_lossy(&second.replay_snapshot()).into_owned();
        second.kill_persistent();
        assert!(replay.contains("phase-two"), "reattached replay={replay:?}");
    }
}
