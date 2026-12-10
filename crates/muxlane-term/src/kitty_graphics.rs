//! Kitty graphics protocol：从 PTY 字节流里摘出 APC 图片传输序列（`ESC _G ... ESC \`）。
//!
//! vte 0.13 的 `Perform` 没有 `apc_dispatch`，APC 内容会被直接吞掉、不回调任何方法，
//! 所以图片数据必须在喂给 alacritty 的 `Processor` 之前，自己在字节层拦下来。
//!
//! 本模块只负责“传图片数据”（`a=t`/`a=T`，可能 `m=1` 分片）。图片在网格里的落点
//! 用的是 Kitty 的 Unicode Placeholder 协议（`U+10EEEE` + 变音符号 + 前景色编码 id），
//! 那部分是普通可打印字符 + 标准 SGR，天然会走 vte 正常路径，不需要在这里处理。
//!
//! ponytail: 只支持 `f=24/32/100`、单地址空间 image id（`i=`），不处理 `I=`（image number）、
//! 动画帧；这些用得少，真需要再加。
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::Arc;

/// 单个会话最多保留的缓存图片数与总原始字节上限（防长时间运行内存膨胀）。
const MAX_CACHED_IMAGES: usize = 24;
const MAX_CACHED_IMAGE_BYTES: usize = 8 * 1024 * 1024;
const MAX_TRACKER_HEADER_BYTES: usize = 4096;

/// 已完整接收并解码的一张图片。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StoredImage {
    /// Kitty `f=` 格式：24=RGB，32=RGBA，100=PNG。
    pub format: u32,
    /// `s=` 像素宽（仅 24/32 格式有意义）。
    pub width: Option<u32>,
    /// `v=` 像素高（仅 24/32 格式有意义）。
    pub height: Option<u32>,
    /// 解码后的原始字节（PNG 编码，或 RGB/RGBA 像素数据）。
    pub bytes: Vec<u8>,
}

/// 单个订阅者已补发的图片与虚拟占位尺寸；新订阅或客户端丢失缓存时重建。
#[derive(Debug, Default)]
pub struct KittyReplayState {
    sent: HashMap<u32, (Arc<StoredImage>, Option<(u32, u32)>)>,
    /// Some：订阅边界前尚未补发的版本；之后的新版本由连续 raw 流送达。
    initial: Option<HashMap<u32, Arc<StoredImage>>>,
}

#[derive(Debug, Default)]
struct PendingImage {
    b64: String,
    format: u32,
    width: Option<u32>,
    height: Option<u32>,
    /// `o=z`：payload 是 zlib 压缩过的（kitten icat 传 f=24/32 原始像素时默认开）。
    zlib: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ScanState {
    Normal,
    Esc,
    Apc,
    ApcEsc,
    /// APC 中间插进来了一段其他转义序列（CSI/OSC/DCS），收完原样透传，再回到 Apc。
    ApcInterleaved(u8),
    /// APC 中间插进来了 3 字节字符集指定（如 `ESC ( B`），收完最后 1 字节原样透传。
    ApcInterleavedCharset(u8),
}

/// 有状态的扫描器：字节可以跨多次 `process()` 调用被截断（PTY 读取粒度不可控），
/// 状态机必须能在调用之间保留“正处于 APC 中间”这件事。
pub struct KittyGraphicsScanner {
    state: ScanState,
    tracker_mode: bool,
    tracker_payload: bool,
    /// 超长 header 无法可靠判定分片边界，直到重置 tracker 前保守地保持 pending。
    tracker_overflow: bool,
    apc_buf: Vec<u8>,
    interleave_buf: Vec<u8>,
    pending: HashMap<u32, PendingImage>,
    /// 分片传输（`m=1`）时，后续分片可能不带 `i=`，要记住“当前在传哪张图”。
    current_id: Option<u32>,
    images: HashMap<u32, Arc<StoredImage>>,
    image_order: VecDeque<u32>,
    total_image_bytes: usize,
    /// image id -> 虚拟占位的总列数/总行数（`U=1,c=,r=`）。渲染时把整张图按这个网格切块。
    placements: HashMap<u32, (u32, u32)>,
    /// 建过直接占位的图片；没有坐标信息，供订阅者回退到旧的有界回放。
    direct_placements: HashSet<u32>,
    /// 最近一次建虚拟占位的 image id：tmux copy-mode 选区会改掉占位符 cell 的前景色，
    /// 渲染端解不出 id 时用它兜底（同一屏幕通常只有一张图）。
    last_placement: Option<u32>,
}

impl Default for KittyGraphicsScanner {
    fn default() -> Self {
        Self::new()
    }
}

impl KittyGraphicsScanner {
    pub fn new() -> Self {
        Self {
            state: ScanState::Normal,
            tracker_mode: false,
            tracker_payload: false,
            tracker_overflow: false,
            apc_buf: Vec::new(),
            interleave_buf: Vec::new(),
            pending: HashMap::new(),
            current_id: None,
            images: HashMap::new(),
            image_order: VecDeque::new(),
            total_image_bytes: 0,
            placements: HashMap::new(),
            direct_placements: HashSet::new(),
            last_placement: None,
        }
    }

    /// 仅用 observe/has_pending_transfer 跟踪已发送字节的边界，不保留或解码像素。
    pub fn new_tracker() -> Self {
        Self {
            tracker_mode: true,
            ..Self::new()
        }
    }

    /// 扫描输入字节，摘掉 Kitty 图片 APC 序列，返回剩余字节（原样顺序，交给 vte 处理）。
    pub fn process(&mut self, input: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(if self.tracker_mode { 0 } else { input.len() });
        for &b in input {
            match self.state {
                ScanState::Normal => {
                    if b == 0x1b {
                        self.state = ScanState::Esc;
                    } else {
                        out.push(b);
                    }
                }
                ScanState::Esc => {
                    if b == b'_' {
                        self.apc_buf.clear();
                        self.tracker_payload = false;
                        self.state = ScanState::Apc;
                    } else if b == 0x1b {
                        // 连续两个 ESC：前一个不是 APC 引导符，原样吐出，留在 Esc 状态重新判断。
                        out.push(0x1b);
                    } else {
                        out.push(0x1b);
                        out.push(b);
                        self.state = ScanState::Normal;
                    }
                }
                ScanState::Apc => {
                    if b == 0x1b {
                        self.state = ScanState::ApcEsc;
                    } else {
                        self.push_apc_byte(b);
                    }
                }
                ScanState::ApcEsc => {
                    if b == b'\\' {
                        self.handle_apc();
                        self.state = ScanState::Normal;
                    } else {
                        // 不是 ST 终止符：APC 里突然出现另一个转义序列。这在 tmux 里会发生：
                        // 上层应用（pi TUI）的光标移动/SGR/字符集切换被 tmux 与 passthrough 交错输出。
                        // 把这段非 APC 内容原样透传给 vte（否则它进 base64 会把整张图弄坏），
                        // APC 本身继续收集。
                        if b == b'[' || b == b']' || b == b'P' {
                            self.state = ScanState::ApcInterleaved(b);
                            self.interleave_buf.clear();
                            self.interleave_buf.push(0x1b);
                            self.interleave_buf.push(b);
                        } else if matches!(b, b'(' | b')' | b'*' | b'+') {
                            self.state = ScanState::ApcInterleavedCharset(b);
                        } else if matches!(b, b'7' | b'8' | b'=' | b'>' | b'D' | b'E' | b'M') {
                            out.push(0x1b);
                            out.push(b);
                            self.state = ScanState::Apc;
                        } else {
                            self.push_apc_byte(0x1b);
                            self.push_apc_byte(b);
                            self.state = ScanState::Apc;
                        }
                    }
                }
                ScanState::ApcInterleavedCharset(designator) => {
                    out.push(0x1b);
                    out.push(designator);
                    out.push(b);
                    self.state = ScanState::Apc;
                }
                ScanState::ApcInterleaved(kind) => {
                    if self.tracker_mode && self.interleave_buf.len() == 2 {
                        self.interleave_buf.remove(0);
                    }
                    self.interleave_buf.push(b);
                    let done = match kind {
                        // CSI：参数/中间字节 0x20..=0x3F，终止字节 0x40..=0x7E。
                        b'[' => (0x40..=0x7e).contains(&b),
                        // OSC / DCS：BEL 或 ST（ESC \）终止。ESC 先记下，下一字节再判。
                        _ => {
                            b == 0x07
                                || (b == b'\\'
                                    && self.interleave_buf.len() >= 2
                                    && self.interleave_buf[self.interleave_buf.len() - 2] == 0x1b)
                        }
                    };
                    if done {
                        out.extend_from_slice(&self.interleave_buf);
                        self.interleave_buf.clear();
                        self.state = ScanState::Apc;
                    }
                }
            }
        }
        out
    }

    fn push_apc_byte(&mut self, byte: u8) {
        if self.tracker_mode {
            if self.tracker_payload {
                return;
            }
            if self.apc_buf.len() == MAX_TRACKER_HEADER_BYTES {
                self.tracker_overflow = true;
                return;
            }
            self.tracker_payload = byte == b';';
        }
        self.apc_buf.push(byte);
    }

    pub fn image_count(&self) -> usize {
        self.images.len()
    }

    /// 取出一张已完整解码的图片（便宜克隆，每帧渲染都会调）。
    pub fn image(&self, id: u32) -> Option<Arc<StoredImage>> {
        self.images.get(&id).cloned()
    }

    /// 取出一张图的虚拟占位网格尺寸（cols, rows），没看到 `U=1,c=,r=` 就返回 None。
    pub fn placement_size(&self, id: u32) -> Option<(u32, u32)> {
        self.placements.get(&id).copied()
    }

    /// 最近建过虚拟占位的 image id，供渲染端在前景色被改时兜底。
    pub fn latest_placement_id(&self) -> Option<u32> {
        self.last_placement
    }

    /// 缓存图片曾有直接占位，无法仅凭 Unicode 占位符判断可见性。
    pub fn has_direct_placements(&self) -> bool {
        self.direct_placements
            .iter()
            .any(|id| self.images.contains_key(id))
    }

    /// 不在 APC 或分片传输中间切换订阅，否则新订阅者会缺少图片前半段。
    pub fn has_pending_transfer(&self) -> bool {
        self.state != ScanState::Normal || !self.pending.is_empty() || self.tracker_overflow
    }

    /// 在订阅原子边界捕获缓存；此后所有 raw 输出须连续送达该订阅者。
    /// true 表示首屏前缀已包含整个图片缓存，false 则按可见性补发旧图片。
    pub fn replay_state(&self, replay_included_images: bool) -> KittyReplayState {
        if replay_included_images {
            KittyReplayState {
                sent: self
                    .images
                    .iter()
                    .map(|(&id, img)| (id, (Arc::clone(img), self.placement_size(id))))
                    .collect(),
                initial: Some(HashMap::new()),
            }
        } else {
            KittyReplayState {
                sent: HashMap::new(),
                initial: Some(self.images.clone()),
            }
        }
    }

    /// 旁路观察 PTY 输出流，记录图片与虚拟占位供回放/重连补发。
    pub fn observe(&mut self, input: &[u8]) {
        let _ = self.process(input);
    }

    /// 把当前缓存的 Kitty 图片与虚拟占位尺寸重新编码成纯净的 APC 前缀序列，
    /// 供晚到的订阅者（切换标签页、重连、resync）在收到屏幕占位符前恢复像素。
    pub fn replay_prefix(&self) -> Vec<u8> {
        let mut out = Vec::new();
        for &id in &self.image_order {
            let Some(img) = self.images.get(&id) else {
                continue;
            };
            self.append_replay_image(id, img, &mut out);
        }
        out
    }

    /// 只补发当前可见且尚未发送、像素 Arc 已替换或虚拟占位尺寸已变化的图片。
    /// replay_state 创建的订阅状态会跳过已由后续 raw 流送达的版本。
    pub fn replay_missing(&self, visible: &HashSet<u32>, state: &mut KittyReplayState) -> Vec<u8> {
        state.sent.retain(|id, (sent, _)| {
            self.images
                .get(id)
                .is_some_and(|img| Arc::ptr_eq(sent, img))
        });
        if let Some(initial) = state.initial.as_mut() {
            initial.retain(|id, img| {
                self.images
                    .get(id)
                    .is_some_and(|current| Arc::ptr_eq(img, current))
            });
            for (&id, img) in &self.images {
                if !initial.contains_key(&id) {
                    state
                        .sent
                        .insert(id, (Arc::clone(img), self.placement_size(id)));
                }
            }
        }
        let mut out = Vec::new();
        for &id in &self.image_order {
            if !visible.contains(&id) {
                continue;
            }
            let Some(img) = self.images.get(&id) else {
                continue;
            };
            let placement = self.placement_size(id);
            if state
                .sent
                .get(&id)
                .is_some_and(|(_, sent_placement)| *sent_placement == placement)
            {
                continue;
            }
            self.append_replay_image(id, img, &mut out);
            state.sent.insert(id, (Arc::clone(img), placement));
            if let Some(initial) = state.initial.as_mut() {
                initial.remove(&id);
            }
        }
        out
    }

    fn append_replay_image(&self, id: u32, img: &StoredImage, out: &mut Vec<u8>) {
        use base64::Engine;
        let b64 = base64::engine::general_purpose::STANDARD.encode(&img.bytes);
        let mut header = format!("a=t,f={},i={},q=2", img.format, id);
        if let Some(w) = img.width {
            header.push_str(&format!(",s={w}"));
        }
        if let Some(h) = img.height {
            header.push_str(&format!(",v={h}"));
        }
        let bytes_b64 = b64.as_bytes();
        let chunk_size = 4096;
        if bytes_b64.is_empty() {
            out.extend_from_slice(format!("\x1b_G{header},m=0;\x1b\\").as_bytes());
        } else {
            let mut offset = 0;
            let mut first = true;
            while offset < bytes_b64.len() {
                let end = (offset + chunk_size).min(bytes_b64.len());
                let more = if end < bytes_b64.len() { 1 } else { 0 };
                if first {
                    out.extend_from_slice(format!("\x1b_G{header},m={more};").as_bytes());
                    first = false;
                } else {
                    out.extend_from_slice(format!("\x1b_Gm={more};").as_bytes());
                }
                out.extend_from_slice(&bytes_b64[offset..end]);
                out.extend_from_slice(b"\x1b\\");
                offset = end;
            }
        }
        if let Some(&(cols, rows)) = self.placements.get(&id) {
            out.extend_from_slice(
                format!("\x1b_Ga=p,i={id},U=1,c={cols},r={rows},q=2;\x1b\\").as_bytes(),
            );
        }
    }

    fn insert_cached_image(&mut self, id: u32, image: StoredImage) {
        if let Some(prev) = self.images.remove(&id) {
            self.total_image_bytes = self.total_image_bytes.saturating_sub(prev.bytes.len());
            self.image_order.retain(|&existing| existing != id);
        }
        let byte_len = image.bytes.len();
        self.total_image_bytes = self.total_image_bytes.saturating_add(byte_len);
        self.images.insert(id, Arc::new(image));
        self.image_order.push_back(id);
        while self.image_order.len() > MAX_CACHED_IMAGES
            || (self.total_image_bytes > MAX_CACHED_IMAGE_BYTES && self.image_order.len() > 1)
        {
            let Some(evict_id) = self.image_order.pop_front() else {
                break;
            };
            if let Some(evicted) = self.images.remove(&evict_id) {
                self.total_image_bytes = self.total_image_bytes.saturating_sub(evicted.bytes.len());
            }
            self.placements.remove(&evict_id);
            self.direct_placements.remove(&evict_id);
            if self.last_placement == Some(evict_id) {
                self.last_placement = None;
            }
        }
    }

    fn handle_apc(&mut self) {
        let buf = std::mem::take(&mut self.apc_buf);
        // 只关心 Kitty 图形协议：`_G...`。其余 APC（少见）直接丢弃，等价于 vte 原本的行为。
        if buf.first() != Some(&b'G') {
            return;
        }
        let rest = &buf[1..];
        let semi = rest.iter().position(|&b| b == b';');
        let (control_bytes, payload_bytes) = match semi {
            Some(idx) => (&rest[..idx], &rest[idx + 1..]),
            None => (rest, &rest[rest.len()..]),
        };
        let control = String::from_utf8_lossy(control_bytes);
        let mut fields: HashMap<&str, &str> = HashMap::new();
        for pair in control.split(',') {
            if let Some((k, v)) = pair.split_once('=') {
                fields.insert(k, v);
            }
        }

        let explicit_id: Option<u32> = fields.get("i").and_then(|v| v.parse().ok());
        let action = fields.get("a").copied().unwrap_or("t");

        if self.tracker_mode {
            if matches!(action, "t" | "T") {
                if let Some(id) = explicit_id.or(self.current_id) {
                    let more = fields.get("m") == Some(&"1");
                    self.current_id = if more { Some(id) } else { None };
                    if more {
                        self.pending.entry(id).or_default();
                    } else {
                        self.pending.remove(&id);
                    }
                }
            }
            return;
        }

        if action == "d" {
            let del = fields.get("d").copied().unwrap_or("a");
            match del {
                "a" | "A" => {
                    self.images.clear();
                    self.image_order.clear();
                    self.total_image_bytes = 0;
                    self.placements.clear();
                    self.direct_placements.clear();
                    self.last_placement = None;
                }
                "i" | "I" => {
                    if let Some(id) = explicit_id {
                        if let Some(removed) = self.images.remove(&id) {
                            self.total_image_bytes =
                                self.total_image_bytes.saturating_sub(removed.bytes.len());
                        }
                        self.image_order.retain(|&existing| existing != id);
                        self.placements.remove(&id);
                        self.direct_placements.remove(&id);
                        if self.last_placement == Some(id) {
                            self.last_placement = None;
                        }
                    }
                }
                _ => {}
            }
            return;
        }

        let target_id = explicit_id.or(self.current_id);

        if matches!(action, "T" | "p") && fields.get("U") != Some(&"1") {
            if let Some(id) = target_id {
                self.direct_placements.insert(id);
            }
        }

        // 建虚拟占位（U=1）时带的 c=/r= 是这张图在网格里的总列数/总行数，渲染时用它
        // 把整张图切成 cols*rows 个格子。可以和传输合并成一条命令，也可以单独发（a=p）。
        if fields.get("U") == Some(&"1") {
            if let (Some(id), Some(cols), Some(rows)) = (
                target_id,
                fields.get("c").and_then(|v| v.parse().ok()),
                fields.get("r").and_then(|v| v.parse().ok()),
            ) {
                self.placements.insert(id, (cols, rows));
                self.last_placement = Some(id);
            }
        }

        // 单独的占位命令（a=p 等）没有 payload，不走下面的传输累加/完成逻辑，
        // 否则会用空 payload 覆盖掉已经解码好的图片。
        if !matches!(action, "t" | "T") {
            return;
        }
        let Some(target_id) = target_id else {
            return;
        };

        let more = fields.get("m").map(|v| *v == "1").unwrap_or(false);
        self.current_id = if more { Some(target_id) } else { None };

        let entry = self.pending.entry(target_id).or_default();
        if let Some(f) = fields.get("f").and_then(|v| v.parse().ok()) {
            entry.format = f;
        } else if entry.format == 0 {
            entry.format = 32; // Kitty 默认 f=32（RGBA）
        }
        if let Some(w) = fields.get("s").and_then(|v| v.parse().ok()) {
            entry.width = Some(w);
        }
        if let Some(h) = fields.get("v").and_then(|v| v.parse().ok()) {
            entry.height = Some(h);
        }
        if fields.get("o") == Some(&"z") {
            entry.zlib = true;
        }
        entry.b64.push_str(&String::from_utf8_lossy(payload_bytes));

        if !more {
            if let Some(pending) = self.pending.remove(&target_id) {
                match decode_payload(&pending.b64, pending.zlib) {
                    Ok(bytes) => {
                        self.insert_cached_image(
                            target_id,
                            StoredImage {
                                format: pending.format,
                                width: pending.width,
                                height: pending.height,
                                bytes,
                            },
                        );
                    }
                    Err(error) => {
                        tracing::warn!(%error, image_id = target_id, "kitty graphics: 无法解码载荷");
                    }
                }
            }
        }
    }
}

/// base64 解码 + 可选 zlib 解压。
/// kitten icat 分片时每片各自是 4 字节对齐的，但拼接后可能出现尾部 `=` 不在末尾的情况，
/// 或者整体长度不是 4 的倍数；先把所有 `=` 剔掉再用 "无 padding" 引擎解，容忍这两种情况。
fn decode_payload(b64: &str, zlib: bool) -> anyhow::Result<Vec<u8>> {
    use base64::Engine;
    let mut raw = Vec::new();
    // Independently padded segments must not share their partial Base64 groups.
    for segment in b64.split('=').filter(|segment| !segment.is_empty()) {
        raw.extend(base64::engine::general_purpose::STANDARD_NO_PAD.decode(segment)?);
    }
    if !zlib {
        return Ok(raw);
    }
    use std::io::Read;
    let mut out = Vec::new();
    flate2::read::ZlibDecoder::new(raw.as_slice()).read_to_end(&mut out)?;
    Ok(out)
}
#[cfg(test)]
mod tests {
    use super::*;

    fn kitty_seq(control: &str, payload: &str) -> Vec<u8> {
        format!("\x1b_G{control};{payload}\x1b\\").into_bytes()
    }

    fn cache_test_image(scanner: &mut KittyGraphicsScanner, id: u32, bytes: &[u8]) {
        let payload = base64::Engine::encode(&base64::engine::general_purpose::STANDARD, bytes);
        scanner.observe(&kitty_seq(&format!("a=t,f=100,i={id}"), &payload));
    }

    #[test]
    fn single_chunk_png_is_decoded() {
        let mut scanner = KittyGraphicsScanner::new();
        let payload = base64::Engine::encode(
            &base64::engine::general_purpose::STANDARD,
            b"fake-png-bytes",
        );
        let seq = kitty_seq("a=T,f=100,i=7", &payload);
        let passthrough = scanner.process(&seq);
        assert!(passthrough.is_empty(), "APC 序列不应残留在透传字节里");

        let image = scanner.image(7).expect("image 7 decoded");
        assert_eq!(image.format, 100);
        assert_eq!(image.bytes, b"fake-png-bytes");
    }

    #[test]
    fn chunked_transmission_reassembles_across_calls() {
        let mut scanner = KittyGraphicsScanner::new();
        let full = base64::Engine::encode(
            &base64::engine::general_purpose::STANDARD,
            b"0123456789ABCDEF",
        );
        let (first_half, second_half) = full.split_at(full.len() / 2);

        // 第一片带 i=/m=1，后续片按协议规则可以只带 m。
        scanner.process(&kitty_seq("a=t,f=32,i=42,s=4,v=1,m=1", first_half));
        assert!(
            scanner.image(42).is_none(),
            "分片未结束前不应该产出完整图片"
        );
        scanner.process(&kitty_seq("m=0", second_half));

        let image = scanner
            .image(42)
            .expect("image 42 decoded after final chunk");
        assert_eq!(image.format, 32);
        assert_eq!(image.width, Some(4));
        assert_eq!(image.height, Some(1));
        assert_eq!(image.bytes, b"0123456789ABCDEF");
    }

    #[test]
    fn apc_sequence_split_across_process_calls_still_parses() {
        let mut scanner = KittyGraphicsScanner::new();
        let payload =
            base64::Engine::encode(&base64::engine::general_purpose::STANDARD, b"split-me");
        let seq = kitty_seq("a=T,f=100,i=9", &payload);
        let mid = seq.len() / 2;

        scanner.process(&seq[..mid]);
        assert!(scanner.image(9).is_none());
        scanner.process(&seq[mid..]);

        let image = scanner
            .image(9)
            .expect("image 9 decoded once sequence completes");
        assert_eq!(image.bytes, b"split-me");
    }

    #[test]
    fn non_apc_bytes_pass_through_untouched() {
        let mut scanner = KittyGraphicsScanner::new();
        let mut input = b"hello \x1b[31mred\x1b[0m world\r\n".to_vec();
        let out = scanner.process(&input);
        assert_eq!(out, input.split_off(0));
    }

    #[test]
    fn apc_sequence_mixed_with_regular_text_only_strips_the_apc() {
        let mut scanner = KittyGraphicsScanner::new();
        let payload = base64::Engine::encode(&base64::engine::general_purpose::STANDARD, b"x");
        let mut input = b"before-".to_vec();
        input.extend(kitty_seq("a=T,f=100,i=1", &payload));
        input.extend(b"-after");

        let out = scanner.process(&input);
        assert_eq!(out, b"before--after");
        assert!(scanner.image(1).is_some());
    }

    #[test]
    fn lone_escape_at_buffer_boundary_is_preserved() {
        let mut scanner = KittyGraphicsScanner::new();
        // ESC 出现在 chunk 末尾，下一个 chunk 才决定它是不是 APC 引导符。
        let mut out = scanner.process(b"abc\x1b");
        out.extend(scanner.process(b"[1mdef"));
        assert_eq!(out, b"abc\x1b[1mdef");
    }

    #[test]
    fn zlib_compressed_rgb_payload_is_inflated() {
        use std::io::Write;
        let pixels: Vec<u8> = (0..12).collect(); // 2x2 RGB
        let mut enc = flate2::write::ZlibEncoder::new(Vec::new(), flate2::Compression::default());
        enc.write_all(&pixels).unwrap();
        let compressed = enc.finish().unwrap();
        let payload =
            base64::Engine::encode(&base64::engine::general_purpose::STANDARD, &compressed);

        let mut scanner = KittyGraphicsScanner::new();
        scanner.process(&kitty_seq("a=T,f=24,o=z,s=2,v=2,i=11", &payload));
        let image = scanner.image(11).expect("zlib image decoded");
        assert_eq!(image.format, 24);
        assert_eq!((image.width, image.height), (Some(2), Some(2)));
        assert_eq!(image.bytes, pixels);
    }

    #[test]
    fn base64_padding_in_middle_of_chunks_is_tolerated() {
        // kitten icat 分片时每片单独 base64，拼起来可能中间出现 `=`。
        let mut scanner = KittyGraphicsScanner::new();
        let a = base64::Engine::encode(&base64::engine::general_purpose::STANDARD, b"hello"); // aGVsbG8=
        let b = base64::Engine::encode(&base64::engine::general_purpose::STANDARD, b" world"); // IHdvcmxk
        scanner.process(&kitty_seq("a=T,f=100,i=12,m=1", &a));
        scanner.process(&kitty_seq("m=0", &b));
        let image = scanner
            .image(12)
            .expect("decoded despite mid-stream padding");
        assert_eq!(image.bytes, b"hello world");
    }

    #[test]
    fn csi_interleaved_inside_apc_is_passed_through_not_swallowed() {
        // tmux 会把上层 TUI 的光标移动/SGR 插到 passthrough 的图片数据中间。
        let mut scanner = KittyGraphicsScanner::new();
        let payload =
            base64::Engine::encode(&base64::engine::general_purpose::STANDARD, b"hello world!");
        let (a, b) = payload.split_at(6);
        let mut input = format!("\x1b_Ga=T,f=100,i=3;{a}").into_bytes();
        input.extend_from_slice(b"\x1b[12;5H\x1b[0m"); // 插进来的 CSI
        input.extend_from_slice(format!("{b}\x1b\\tail").as_bytes());
        let out = scanner.process(&input);
        assert_eq!(
            out, b"\x1b[12;5H\x1b[0mtail",
            "CSI 必须透传，APC 必须被摘掉"
        );
        assert_eq!(scanner.image(3).unwrap().bytes, b"hello world!");
    }

    #[test]
    fn unknown_apc_kind_is_dropped_like_vte_would_drop_it() {
        let mut scanner = KittyGraphicsScanner::new();
        let out = scanner.process(b"\x1b_Xsomething-else\x1b\\tail");
        assert_eq!(out, b"tail");
        assert!(scanner.image(0).is_none());
    }

    #[test]
    fn combined_transmit_and_placement_records_grid_size() {
        let mut scanner = KittyGraphicsScanner::new();
        let payload =
            base64::Engine::encode(&base64::engine::general_purpose::STANDARD, b"png-bytes");
        scanner.process(&kitty_seq("a=T,U=1,i=5,c=20,r=10,f=100", &payload));
        assert_eq!(scanner.placement_size(5), Some((20, 10)));
        assert!(scanner.image(5).is_some());
    }

    #[test]
    fn standalone_placement_command_does_not_clobber_already_decoded_image() {
        let mut scanner = KittyGraphicsScanner::new();
        let payload =
            base64::Engine::encode(&base64::engine::general_purpose::STANDARD, b"real-bytes");
        scanner.process(&kitty_seq("a=T,i=6,f=100", &payload));
        assert_eq!(scanner.image(6).unwrap().bytes, b"real-bytes");

        // 后续单独的 a=p 建虚拟占位命令（无 payload）不应该把已解码的图覆盖掉。
        scanner.process(&kitty_seq("a=p,U=1,i=6,c=8,r=4", ""));
        assert_eq!(scanner.placement_size(6), Some((8, 4)));
        assert_eq!(scanner.image(6).unwrap().bytes, b"real-bytes");
    }

    #[test]
    fn charset_esc_interleaved_inside_apc_is_passed_through() {
        let mut scanner = KittyGraphicsScanner::new();
        let payload =
            base64::Engine::encode(&base64::engine::general_purpose::STANDARD, b"charset-ok");
        let (a, b) = payload.split_at(5);
        let mut input = format!("\x1b_Ga=T,f=100,i=15;{a}").into_bytes();
        input.extend_from_slice(b"\x1b(B\x1b7");
        input.extend_from_slice(format!("{b}\x1b\\done").as_bytes());
        let out = scanner.process(&input);
        assert_eq!(out, b"\x1b(B\x1b7done");
        assert_eq!(scanner.image(15).unwrap().bytes, b"charset-ok");
    }

    #[test]
    fn replay_missing_sends_only_visible_images_in_cache_order() {
        let mut server = KittyGraphicsScanner::new();
        for id in [30, 10, 20] {
            cache_test_image(&mut server, id, b"private-test-pixels");
        }
        server.observe(&kitty_seq("a=p,U=1,i=30,c=2,r=3", ""));
        let visible = HashSet::from([20, 999, 30]);
        let mut state = KittyReplayState::default();
        let prefix = server.replay_missing(&visible, &mut state);
        let mut client = KittyGraphicsScanner::new();
        assert!(client.process(&prefix).is_empty());
        assert_eq!(client.image_order, VecDeque::from([30, 20]));
        assert_eq!(client.placement_size(30), Some((2, 3)));
        assert!(client.image(10).is_none());
        assert_eq!(state.sent.len(), 2);
        assert!(server.replay_missing(&visible, &mut state).is_empty());
        assert_eq!(
            server.replay_missing(&visible, &mut KittyReplayState::default()),
            prefix,
            "each subscriber needs its own replay state"
        );
    }

    #[test]
    fn replay_missing_defers_offscreen_images_and_keeps_sent_images_on_scroll() {
        let mut server = KittyGraphicsScanner::new();
        cache_test_image(&mut server, 1, b"first");
        cache_test_image(&mut server, 2, b"scrollback");
        let mut state = KittyReplayState::default();
        assert!(server
            .replay_missing(&HashSet::new(), &mut state)
            .is_empty());
        assert!(state.sent.is_empty());

        let mut client = KittyGraphicsScanner::new();
        client.observe(&server.replay_missing(&HashSet::from([1]), &mut state));
        assert_eq!(client.image(1).unwrap().bytes, b"first");
        assert!(client.image(2).is_none());
        assert!(!state.sent.contains_key(&2));
        assert!(server
            .replay_missing(&HashSet::new(), &mut state)
            .is_empty());
        client.observe(&server.replay_missing(&HashSet::from([2]), &mut state));
        assert_eq!(client.image(2).unwrap().bytes, b"scrollback");
        assert!(server
            .replay_missing(&HashSet::from([1, 2]), &mut state)
            .is_empty());
    }

    #[test]
    fn replay_missing_resends_replaced_arcs_and_releases_old_offscreen_pixels() {
        let mut server = KittyGraphicsScanner::new();
        cache_test_image(&mut server, 1, b"same-pixels");
        let visible = HashSet::from([1]);
        let mut state = KittyReplayState::default();
        let first = server.replay_missing(&visible, &mut state);
        cache_test_image(&mut server, 1, b"same-pixels");
        assert_eq!(server.replay_missing(&visible, &mut state), first);
        assert!(server.replay_missing(&visible, &mut state).is_empty());

        let previous = Arc::downgrade(&server.image(1).unwrap());
        cache_test_image(&mut server, 1, b"updated-pixels");
        assert!(server
            .replay_missing(&HashSet::new(), &mut state)
            .is_empty());
        assert!(previous.upgrade().is_none());
        assert!(state.sent.is_empty());
        let mut client = KittyGraphicsScanner::new();
        client.observe(&server.replay_missing(&visible, &mut state));
        assert_eq!(client.image(1).unwrap().bytes, b"updated-pixels");
        assert!(server.replay_missing(&visible, &mut state).is_empty());
    }

    #[test]
    fn replay_missing_resends_when_placement_is_added_or_resized() {
        let mut server = KittyGraphicsScanner::new();
        cache_test_image(&mut server, 1, b"pixels");
        let image = server.image(1).unwrap();
        let visible = HashSet::from([1]);
        let mut state = KittyReplayState::default();
        assert!(!server.replay_missing(&visible, &mut state).is_empty());
        for (cols, rows) in [(2, 3), (4, 3), (4, 5)] {
            let placement = kitty_seq(&format!("a=p,U=1,i=1,c={cols},r={rows}"), "");
            server.observe(&placement);
            let prefix = server.replay_missing(&visible, &mut state);
            assert!(!prefix.is_empty());
            assert_eq!(prefix, server.replay_prefix());
            assert!(Arc::ptr_eq(&image, &server.image(1).unwrap()));
            let mut client = KittyGraphicsScanner::new();
            client.observe(&prefix);
            assert_eq!(client.placement_size(1), Some((cols, rows)));
            server.observe(&placement);
            assert!(server.replay_missing(&visible, &mut state).is_empty());
        }
    }

    #[test]
    fn replay_missing_discards_deleted_ids_and_replays_reused_ids() {
        let mut server = KittyGraphicsScanner::new();
        cache_test_image(&mut server, 1, b"one");
        cache_test_image(&mut server, 2, b"two");
        let old_one = Arc::downgrade(&server.image(1).unwrap());
        let old_two = Arc::downgrade(&server.image(2).unwrap());
        let mut state = KittyReplayState::default();
        server.replay_missing(&HashSet::from([1, 2]), &mut state);
        server.observe(&kitty_seq("a=d,d=I,i=1", ""));
        assert!(server
            .replay_missing(&HashSet::new(), &mut state)
            .is_empty());
        assert!(old_one.upgrade().is_none());
        assert!(!state.sent.contains_key(&1));
        assert!(state.sent.contains_key(&2));
        cache_test_image(&mut server, 1, b"one");
        assert!(!server
            .replay_missing(&HashSet::from([1]), &mut state)
            .is_empty());
        server.observe(&kitty_seq("a=d,d=a", ""));
        assert!(server
            .replay_missing(&HashSet::new(), &mut state)
            .is_empty());
        assert!(state.sent.is_empty());
        assert!(old_two.upgrade().is_none());
    }

    #[test]
    fn replay_missing_discards_count_evictions() {
        let mut server = KittyGraphicsScanner::new();
        cache_test_image(&mut server, 1, b"evicted");
        let old_image = Arc::downgrade(&server.image(1).unwrap());
        let mut state = KittyReplayState::default();
        server.replay_missing(&HashSet::from([1]), &mut state);
        for id in 2..=MAX_CACHED_IMAGES as u32 + 1 {
            cache_test_image(&mut server, id, b"new");
        }
        assert!(server.image(1).is_none());
        assert!(server
            .replay_missing(&HashSet::from([1]), &mut state)
            .is_empty());
        assert!(state.sent.is_empty());
        assert!(old_image.upgrade().is_none());
        cache_test_image(&mut server, 1, b"evicted");
        assert!(!server
            .replay_missing(&HashSet::from([1]), &mut state)
            .is_empty());
    }

    #[test]
    fn replay_missing_and_direct_tracking_discard_byte_evictions() {
        let mut server = KittyGraphicsScanner::new();
        cache_test_image(&mut server, 1, b"evicted");
        server.observe(&kitty_seq("a=p,i=1", ""));
        let old_image = Arc::downgrade(&server.image(1).unwrap());
        let mut state = KittyReplayState::default();
        server.replay_missing(&HashSet::from([1]), &mut state);
        server.insert_cached_image(
            2,
            StoredImage {
                format: 100,
                width: None,
                height: None,
                bytes: vec![0; MAX_CACHED_IMAGE_BYTES + 1],
            },
        );
        assert!(server.image(1).is_none());
        assert!(!server.has_direct_placements());
        assert!(!server.direct_placements.contains(&1));
        assert!(server
            .replay_missing(&HashSet::new(), &mut state)
            .is_empty());
        assert!(state.sent.is_empty());
        assert!(old_image.upgrade().is_none());
    }

    #[test]
    fn replay_missing_uses_prefix_encoding_for_rgb_empty_and_chunked_images() {
        let mut server = KittyGraphicsScanner::new();
        server.observe(&kitty_seq("a=t,f=24,i=1,s=1,v=1", "AAEC"));
        cache_test_image(&mut server, 2, b"");
        cache_test_image(&mut server, 3, &vec![0xab; 9000]);
        let visible = HashSet::from([1, 2, 3]);
        let prefix = server.replay_prefix();
        assert!(prefix.starts_with(
            b"\x1b_Ga=t,f=24,i=1,q=2,s=1,v=1,m=0;AAEC\x1b\\\x1b_Ga=t,f=100,i=2,q=2,m=0;\x1b\\"
        ));
        assert_eq!(
            server.replay_missing(&visible, &mut KittyReplayState::default()),
            prefix
        );
        let mut client = KittyGraphicsScanner::new();
        assert!(client.process(&prefix).is_empty());
        for id in visible {
            assert_eq!(client.image(id), server.image(id));
        }
    }

    #[test]
    fn stream_replay_skips_new_raw_images_and_replaced_versions() {
        for included in [false, true] {
            let mut server = KittyGraphicsScanner::new();
            cache_test_image(&mut server, 1, b"old");
            let mut state = server.replay_state(included);
            cache_test_image(&mut server, 2, b"new-raw-image");
            cache_test_image(&mut server, 1, b"old");
            let visible = HashSet::from([1, 2]);
            assert!(server.replay_missing(&visible, &mut state).is_empty());
            for id in &visible {
                assert!(Arc::ptr_eq(
                    &state.sent.get(id).unwrap().0,
                    &server.image(*id).unwrap()
                ));
            }
            cache_test_image(&mut server, 1, b"new-raw-version");
            server.observe(&kitty_seq("a=p,U=1,i=1,c=4,r=2", ""));
            assert!(server.replay_missing(&visible, &mut state).is_empty());
            assert_eq!(state.sent.get(&1).unwrap().1, Some((4, 2)));
            assert!(state.initial.as_ref().unwrap().is_empty());
        }
    }

    #[test]
    fn stream_replay_defers_initial_offscreen_images_until_first_visible() {
        let mut server = KittyGraphicsScanner::new();
        cache_test_image(&mut server, 1, b"first");
        cache_test_image(&mut server, 2, b"scrollback");
        let mut state = server.replay_state(false);
        assert!(server
            .replay_missing(&HashSet::new(), &mut state)
            .is_empty());
        assert!(state.sent.is_empty());
        cache_test_image(&mut server, 3, b"raw");
        assert!(server
            .replay_missing(&HashSet::from([3]), &mut state)
            .is_empty());
        let mut client = KittyGraphicsScanner::new();
        client.observe(&server.replay_missing(&HashSet::from([1]), &mut state));
        assert_eq!(client.image(1).unwrap().bytes, b"first");
        assert!(client.image(2).is_none());
        assert!(state.initial.as_ref().unwrap().contains_key(&2));
        assert!(!state.initial.as_ref().unwrap().contains_key(&1));
        assert!(server
            .replay_missing(&HashSet::new(), &mut state)
            .is_empty());
        client.observe(&server.replay_missing(&HashSet::from([2]), &mut state));
        assert_eq!(client.image(2).unwrap().bytes, b"scrollback");
        assert!(state.initial.as_ref().unwrap().is_empty());
        assert!(server
            .replay_missing(&HashSet::from([1, 2, 3]), &mut state)
            .is_empty());
        server.observe(&kitty_seq("a=p,U=1,i=1,c=4,r=2", ""));
        assert!(
            server
                .replay_missing(&HashSet::from([1]), &mut state)
                .is_empty(),
            "raw placement updates must not retransmit pixels"
        );
    }

    #[test]
    fn stream_replay_seeds_images_already_in_compatibility_prefix() {
        let mut server = KittyGraphicsScanner::new();
        cache_test_image(&mut server, 1, b"one");
        cache_test_image(&mut server, 2, b"two");
        server.observe(&kitty_seq("a=p,U=1,i=1,c=3,r=2", ""));
        let mut client = KittyGraphicsScanner::new();
        client.observe(&server.replay_prefix());
        let mut state = server.replay_state(true);
        assert_eq!(state.sent.len(), 2);
        assert_eq!(state.sent.get(&1).unwrap().1, Some((3, 2)));
        assert!(state.initial.as_ref().unwrap().is_empty());
        assert!(server
            .replay_missing(&HashSet::from([1, 2]), &mut state)
            .is_empty());
        assert_eq!(client.image(1), server.image(1));
        assert_eq!(client.image(2), server.image(2));
    }

    #[test]
    fn stream_replay_releases_replaced_deleted_and_evicted_initial_arcs() {
        for included in [false, true] {
            for removal in ["replace", "delete", "evict"] {
                let mut server = KittyGraphicsScanner::new();
                cache_test_image(&mut server, 1, b"old");
                let old_image = Arc::downgrade(&server.image(1).unwrap());
                let mut state = server.replay_state(included);
                match removal {
                    "replace" => cache_test_image(&mut server, 1, b"new"),
                    "delete" => server.observe(&kitty_seq("a=d,d=I,i=1", "")),
                    _ => {
                        for id in 2..=MAX_CACHED_IMAGES as u32 + 1 {
                            cache_test_image(&mut server, id, b"new");
                        }
                    }
                }
                assert!(server
                    .replay_missing(&HashSet::new(), &mut state)
                    .is_empty());
                assert!(old_image.upgrade().is_none(), "{included}: {removal}");
                assert!(!state.initial.as_ref().unwrap().contains_key(&1));
            }
        }
    }

    #[test]
    fn pending_transfer_covers_split_apc_and_multipart_boundaries() {
        let multipart = [
            kitty_seq("a=t,f=100,i=1,m=1", "aGU="),
            kitty_seq("m=0", "bGxv"),
        ]
        .concat();
        for stream in [
            kitty_seq("a=t,f=100,i=1", "aGVsbG8="),
            kitty_seq("a=t,f=100,i=1", "aG\x1b[2;3HVsbG8="),
            multipart,
        ] {
            let mut server = KittyGraphicsScanner::new();
            assert!(!server.has_pending_transfer());
            for (offset, byte) in stream.iter().enumerate() {
                server.observe(std::slice::from_ref(byte));
                assert_eq!(
                    server.has_pending_transfer(),
                    offset + 1 < stream.len(),
                    "offset {offset}"
                );
            }
            assert_eq!(server.image(1).unwrap().bytes, b"hello");
            server.observe(b"text\x1b[2;3H");
            assert!(!server.has_pending_transfer());
        }
    }

    #[test]
    fn tracker_keeps_idless_continuations_pending_until_final_chunk() {
        let mut tracker = KittyGraphicsScanner::new_tracker();
        let mut client = KittyGraphicsScanner::new();
        for seq in [
            kitty_seq("a=t,f=100,i=7,m=1", "aGVs"),
            kitty_seq("m=1", "bG8g"),
        ] {
            tracker.observe(&seq);
            client.observe(&seq);
            assert!(tracker.has_pending_transfer());
            assert_eq!(tracker.current_id, Some(7));
            assert!(tracker.pending.get(&7).unwrap().b64.is_empty());
        }
        let final_chunk = kitty_seq("m=0", "a2l0dHk=");
        tracker.observe(&final_chunk);
        client.observe(&final_chunk);
        assert!(!tracker.has_pending_transfer());
        assert!(tracker.pending.is_empty());
        assert_eq!(client.image(7).unwrap().bytes, b"hello kitty");
        assert_eq!(tracker.image_count(), 0);
    }

    #[test]
    fn tracker_handles_split_apc_and_interleaved_csi_before_safe_replay() {
        let mut tracker = KittyGraphicsScanner::new_tracker();
        let mut client = KittyGraphicsScanner::new();
        let stream = [
            kitty_seq("a=t,f=100,i=7,m=1", "aG\x1b[2;3HVs"),
            kitty_seq("m=0", "bG8="),
        ]
        .concat();
        assert!(!tracker.has_pending_transfer());
        for (offset, byte) in stream.iter().enumerate() {
            tracker.observe(std::slice::from_ref(byte));
            client.observe(std::slice::from_ref(byte));
            assert_eq!(tracker.has_pending_transfer(), offset + 1 < stream.len());
        }
        assert_eq!(client.image(7).unwrap().bytes, b"hello");
        assert_eq!(tracker.image_count(), 0);
        let replay = kitty_seq("a=t,f=100,i=99,m=0", "eA==");
        assert!(!tracker.has_pending_transfer());
        tracker.observe(&replay);
        client.observe(&replay);
        assert_eq!(client.image(7).unwrap().bytes, b"hello");
        assert_eq!(client.image(99).unwrap().bytes, b"x");
        assert!(!tracker.has_pending_transfer());
    }

    #[test]
    fn tracker_discards_payload_and_never_populates_image_cache() {
        let mut tracker = KittyGraphicsScanner::new_tracker();
        let header = b"\x1b_Ga=T,f=100,o=z,U=1,c=2,r=1,i=7,m=1;";
        tracker.observe(header);
        let header_len = tracker.apc_buf.len();
        tracker.observe(&vec![b'A'; 256 * 1024]);
        assert_eq!(tracker.apc_buf.len(), header_len);
        tracker.observe(b"\x1b[");
        tracker.observe(&vec![b'1'; 16 * 1024]);
        assert!(tracker.interleave_buf.len() <= 2);
        assert!(tracker.has_pending_transfer());
        tracker.observe(b"H\x1b\\");
        assert!(tracker.has_pending_transfer());
        assert!(tracker.pending.get(&7).unwrap().b64.is_empty());
        tracker.observe(&kitty_seq("m=0", "invalid-base64!"));
        assert!(!tracker.has_pending_transfer());
        assert!(tracker.images.is_empty());
        assert!(tracker.image_order.is_empty());
        assert_eq!(tracker.total_image_bytes, 0);
        assert!(tracker.placements.is_empty());
        assert!(tracker.direct_placements.is_empty());
        assert!(tracker.replay_prefix().is_empty());
    }

    #[test]
    fn tracker_bounds_headers_without_limiting_normal_scanner() {
        let mut tracker = KittyGraphicsScanner::new_tracker();
        let mut scanner = KittyGraphicsScanner::new();
        let header = format!(
            "\x1b_Ga=t,f=100,i=7,q={},m=1;",
            "0".repeat(MAX_TRACKER_HEADER_BYTES)
        );
        tracker.observe(header.as_bytes());
        scanner.observe(header.as_bytes());
        assert_eq!(tracker.apc_buf.len(), MAX_TRACKER_HEADER_BYTES);
        assert!(scanner.apc_buf.len() > MAX_TRACKER_HEADER_BYTES);
        for seq in [b"aGVs\x1b\\".to_vec(), kitty_seq("m=0", "bG8=")] {
            tracker.observe(&seq);
            scanner.observe(&seq);
        }
        assert_eq!(scanner.image(7).unwrap().bytes, b"hello");
        assert!(!scanner.has_pending_transfer());
        assert!(
            tracker.has_pending_transfer(),
            "overflow must stay conservative"
        );
        tracker = KittyGraphicsScanner::new_tracker();
        assert!(!tracker.has_pending_transfer());
    }

    #[test]
    fn direct_placement_detection_distinguishes_actions_and_unicode_placements() {
        for (control, expected) in [
            ("a=t,f=100,i=1", false),
            ("a=t,U=1,f=100,i=1,c=2,r=1", false),
            ("a=T,U=1,f=100,i=1,c=2,r=1", false),
            ("a=T,f=100,i=1", true),
            ("a=T,U=0,f=100,i=1", true),
            ("a=p,U=1,i=1,c=2,r=1", false),
            ("a=p,i=1", true),
            ("a=p,U=0,i=1", true),
            ("a=p,i=999", false),
            ("a=q,i=1", false),
        ] {
            let mut server = KittyGraphicsScanner::new();
            cache_test_image(&mut server, 1, b"x");
            server.observe(&kitty_seq(control, "eA=="));
            assert_eq!(server.has_direct_placements(), expected, "{control}");
        }
    }

    #[test]
    fn direct_placement_detection_survives_chunked_transmission() {
        for (control, expected) in [
            ("a=T,f=100,i=7,m=1", true),
            ("a=T,U=1,f=100,i=7,c=2,r=1,m=1", false),
        ] {
            let mut server = KittyGraphicsScanner::new();
            server.observe(&kitty_seq(control, "aGU="));
            assert!(!server.has_direct_placements());
            server.observe(&kitty_seq("m=0", "bGxv"));
            assert_eq!(server.image(7).unwrap().bytes, b"hello");
            assert_eq!(server.has_direct_placements(), expected, "{control}");
        }
    }

    #[test]
    fn direct_placement_tracking_clears_on_delete_and_count_eviction() {
        for removal in ["i", "I", "a", "A", "evict"] {
            let mut server = KittyGraphicsScanner::new();
            cache_test_image(&mut server, 1, b"pixels");
            server.observe(&kitty_seq("a=p,i=1", ""));
            assert!(server.has_direct_placements());
            server.observe(&kitty_seq("a=p,U=1,i=1,c=2,r=1", ""));
            cache_test_image(&mut server, 1, b"updated");
            assert!(server.has_direct_placements());
            if removal == "evict" {
                for id in 2..=MAX_CACHED_IMAGES as u32 + 1 {
                    cache_test_image(&mut server, id, b"new");
                }
            } else {
                server.observe(&kitty_seq(&format!("a=d,d={removal},i=1"), ""));
            }
            assert!(!server.has_direct_placements(), "{removal}");
            assert!(!server.direct_placements.contains(&1), "{removal}");
            cache_test_image(&mut server, 1, b"reused");
            assert!(!server.has_direct_placements(), "{removal}");
        }
    }

    #[test]
    fn replay_prefix_roundtrips_images_and_placements_and_respects_delete() {
        let mut server = KittyGraphicsScanner::new();
        let img1 = vec![0x89, b'P', b'N', b'G', 1, 2, 3, 4];
        let img2 = vec![0xFF, 0xD8, 0xFF, 0xE0, 9, 8, 7, 6];
        let b64_1 = base64::Engine::encode(&base64::engine::general_purpose::STANDARD, &img1);
        let b64_2 = base64::Engine::encode(&base64::engine::general_purpose::STANDARD, &img2);

        server.observe(&kitty_seq("a=t,f=100,i=10", &b64_1));
        server.observe(&kitty_seq("a=p,U=1,i=10,c=38,r=14", ""));
        server.observe(&kitty_seq("a=t,f=100,i=20", &b64_2));
        server.observe(&kitty_seq("a=p,U=1,i=20,c=12,r=6", ""));

        let prefix = server.replay_prefix();
        assert!(!prefix.is_empty());

        let mut client = KittyGraphicsScanner::new();
        let passthrough = client.process(&prefix);
        assert!(passthrough.is_empty());
        assert_eq!(client.image(10).unwrap().bytes, img1);
        assert_eq!(client.placement_size(10), Some((38, 14)));
        assert_eq!(client.image(20).unwrap().bytes, img2);
        assert_eq!(client.placement_size(20), Some((12, 6)));

        // Deleting image 10 should remove it from subsequent replay_prefix
        server.observe(&kitty_seq("a=d,d=I,i=10", ""));
        let prefix2 = server.replay_prefix();
        let mut client2 = KittyGraphicsScanner::new();
        client2.process(&prefix2);
        assert!(client2.image(10).is_none());
        assert_eq!(client2.image(20).unwrap().bytes, img2);

        // Deleting all images clears replay_prefix completely
        server.observe(&kitty_seq("a=d,d=a", ""));
        assert!(server.replay_prefix().is_empty());
    }
}
