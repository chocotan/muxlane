//! TermView 在 GPUI task 内 drain PTY 输出，chunk 到达即 process + notify。
use crate::theme::Theme;
use crate::ui_scale::px as ui_px;
use gpui::{
    canvas, div, fill, point, prelude::*, rgba, size, App, Bounds, ClipboardEntry, ClipboardItem,
    Context, EventEmitter, FocusHandle, Focusable, Font, FontFallbacks, FontFeatures, FontStyle,
    FontWeight, Hsla, ImageFormat, InputHandler, MouseButton, ParentElement, Pixels, Point, Render,
    RenderImage, ScrollDelta, ScrollWheelEvent, ShapedLine, Styled, Subscription, Task, TextAlign,
    TextRun, UTF16Selection, UnderlineStyle, Window,
};
use muxlane_core::model::AgentId;
use muxlane_term::{PtySession, RenderSnapshot, VTerm};
use std::collections::HashMap;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

#[cfg(unix)]
use std::os::unix::fs::OpenOptionsExt;

const FONT_SIZE: f32 = 13.0;
const TERM_PADDING_X: f32 = 12.0;
const TERM_PADDING_Y: f32 = 8.0;
/// PTY/远端 resize 防抖窗口：拖拽期间每帧都发 resize 会让 tmux/TUI 每帧全屏重绘，
/// 输出洪泛又触发 lag→resync（全量 replay 重传）。合并成最后一帧。
const PTY_RESIZE_DEBOUNCE: std::time::Duration = std::time::Duration::from_millis(150);
const FALLBACK_CELL_W: f32 = 8.2;
const FALLBACK_CELL_H: f32 = 17.0;
const SCROLLBAR_WIDTH: f32 = 10.0;
const SCROLLBAR_RIGHT: f32 = 2.0;
const MIN_SCROLLBAR_THUMB: f32 = 24.0;
const MAX_OSC52_CLIPBOARD_BYTES: usize = 64 * 1024;

#[derive(Clone, Debug, PartialEq, Eq)]
enum LinkTarget {
    Web(String),
    Directory(PathBuf),
}

fn resolve_link(text: &str, directory: Option<&Path>, home: Option<&Path>) -> Option<LinkTarget> {
    if text.chars().any(char::is_control) {
        return None;
    }
    if text.starts_with("http://") || text.starts_with("https://") {
        let url = gpui::http_client::Url::parse(text).ok()?;
        return url
            .host_str()
            .is_some()
            .then(|| LinkTarget::Web(text.into()));
    }
    // A remote path must not accidentally open a matching path on the local host.
    let directory = directory?;
    let path = if text.starts_with("file://") {
        gpui::http_client::Url::parse(text)
            .ok()?
            .to_file_path()
            .ok()?
    } else if text == "~" {
        home?.to_path_buf()
    } else if let Some(relative) = text.strip_prefix("~/") {
        home?.join(relative)
    } else {
        directory.join(text)
    };
    if path.is_dir() {
        return Some(LinkTarget::Directory(path));
    }
    // Strip a prose full stop only after checking the actual directory name.
    let filename = path.file_name()?.to_str()?.trim_end_matches(['.', ')']);
    let path = path.with_file_name(filename);
    path.is_dir().then_some(LinkTarget::Directory(path))
}

fn link_click_moved(start: Point<Pixels>, end: Point<Pixels>) -> bool {
    f32::from(start.x - end.x).abs() > 4.0 || f32::from(start.y - end.y).abs() > 4.0
}

fn open_directory(path: PathBuf, cx: &mut App) {
    #[cfg(target_os = "linux")]
    cx.background_spawn(async move {
        let Ok(uri) = gpui::http_client::Url::from_directory_path(&path) else {
            return;
        };
        let folders = format!("['{}']", uri.as_str().replace('\'', "%27"));
        if std::process::Command::new("gdbus")
            .args([
                "call",
                "--session",
                "--dest",
                "org.freedesktop.FileManager1",
                "--object-path",
                "/org/freedesktop/FileManager1",
                "--method",
                "org.freedesktop.FileManager1.ShowFolders",
                &folders,
                "",
            ])
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status()
            .is_ok_and(|status| status.success())
        {
            return;
        }
        // Directory MIME handlers may be terminals; fall back to an actual file manager.
        for program in ["nautilus", "dolphin", "thunar", "nemo", "caja", "pcmanfm"] {
            match std::process::Command::new(program).arg(&path).spawn() {
                Ok(mut child) => {
                    let _ = child.wait();
                    return;
                }
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
                Err(error) => {
                    tracing::warn!(%error, program, "failed to open directory");
                    return;
                }
            }
        }
        tracing::warn!(?path, "no file manager available to open directory");
    })
    .detach();
    #[cfg(not(target_os = "linux"))]
    cx.open_with_system(&path);
}

fn inner_extent(outer_width: f32, outer_height: f32, padding_x: f32, padding_y: f32) -> (f32, f32) {
    (
        (outer_width - padding_x * 2.0).max(1.0),
        (outer_height - padding_y * 2.0).max(1.0),
    )
}

fn invalidate_cached_geometry(dims: &mut (u16, u16), bounds: &mut Option<Bounds<Pixels>>) {
    *dims = (0, 0);
    *bounds = None;
}

fn refresh_snapshot_after_resize(vterm: &VTerm, snapshot: &mut Arc<RenderSnapshot>) {
    *snapshot = vterm.render_snapshot();
}

/// 取出待应用的 PTY resize（必须先清 scheduled 再 take：窗口期内新到的尺寸
/// 会重新调度定时器，不会被本次吞掉）。
type PendingResize = (u16, u16, u16, u16);
fn take_pending_resize(
    pending: &std::sync::Mutex<Option<PendingResize>>,
    scheduled: &AtomicBool,
) -> Option<PendingResize> {
    scheduled.store(false, Ordering::SeqCst);
    pending.lock().ok().and_then(|mut slot| slot.take())
}

/// 解码尺寸上限：超过 8192×8192 的图不再解码（几十 MB 的巨图解码
/// 会耗尽内存并长时间占用后台线程，终端里显示没有意义）。
const KITTY_MAX_IMAGE_PIXELS: u32 = 8192;
const KITTY_MAX_IMAGE_BYTES: usize = 256 * 1024 * 1024;

/// 后台线程解码 Kitty 图片成 GPUI 可 paint 的 BGRA RenderImage。
/// 不依赖任何 UI 上下文（gpui 的 to_image_data 需要 svg_renderer，只能主线程用）。
fn decode_kitty_image_bytes(stored: &muxlane_term::StoredImage) -> anyhow::Result<RenderImage> {
    anyhow::ensure!(
        stored.bytes.len() <= KITTY_MAX_IMAGE_BYTES,
        "image payload too large: {} bytes",
        stored.bytes.len()
    );
    match stored.format {
        // f=100 名义上是 PNG，但 muxlane 自带的 pi 扩展会把 JPEG/WebP/GIF 原样发过来；
        // 按 magic bytes 分辨后交给 image crate 同步解码（GIF 动图只取首帧）。
        100 => {
            let format = sniff_image_format(&stored.bytes).unwrap_or(ImageFormat::Png);
            let image_format = match format {
                ImageFormat::Png => image::ImageFormat::Png,
                ImageFormat::Jpeg => image::ImageFormat::Jpeg,
                ImageFormat::Webp => image::ImageFormat::WebP,
                ImageFormat::Gif => image::ImageFormat::Gif,
                ImageFormat::Bmp => image::ImageFormat::Bmp,
                _ => anyhow::bail!("unsupported image format {format:?}"),
            };
            let decoder =
                image::ImageReader::with_format(std::io::Cursor::new(&stored.bytes), image_format);
            let (width, height) = decoder.into_dimensions()?;
            anyhow::ensure!(width > 0 && height > 0, "image dimensions must be non-zero");
            anyhow::ensure!(
                width <= KITTY_MAX_IMAGE_PIXELS && height <= KITTY_MAX_IMAGE_PIXELS,
                "image {width}x{height} exceeds {KITTY_MAX_IMAGE_PIXELS}px limit"
            );
            let decoded =
                image::ImageReader::with_format(std::io::Cursor::new(&stored.bytes), image_format)
                    .decode()?;
            let mut rgba = decoded.into_rgba8();
            for pixel in rgba.as_chunks_mut::<4>().0 {
                pixel.swap(0, 2);
            }
            Ok(RenderImage::new(smallvec::SmallVec::from_elem(
                image::Frame::new(rgba),
                1,
            )))
        }
        24 | 32 => {
            let (Some(width), Some(height)) = (stored.width, stored.height) else {
                anyhow::bail!("raw pixel image without s=/v= size");
            };
            anyhow::ensure!(width > 0 && height > 0, "image dimensions must be non-zero");
            anyhow::ensure!(
                width <= KITTY_MAX_IMAGE_PIXELS && height <= KITTY_MAX_IMAGE_PIXELS,
                "image {width}x{height} exceeds {KITTY_MAX_IMAGE_PIXELS}px limit"
            );
            let channels = if stored.format == 24 { 3 } else { 4 };
            let expected = (width as usize) * (height as usize) * channels;
            anyhow::ensure!(
                stored.bytes.len() >= expected,
                "raw pixel payload too short: {} < {expected}",
                stored.bytes.len()
            );
            // RenderImage 要 BGRA；这里一次性转好，不走 image crate 的重采样。
            let mut bgra = Vec::with_capacity((width as usize) * (height as usize) * 4);
            for px in stored.bytes[..expected].chunks_exact(channels) {
                let a = if channels == 4 { px[3] } else { 255 };
                bgra.extend_from_slice(&[px[2], px[1], px[0], a]);
            }
            let buffer = image::RgbaImage::from_raw(width, height, bgra)
                .ok_or_else(|| anyhow::anyhow!("RgbaImage::from_raw failed"))?;
            Ok(RenderImage::new(smallvec::SmallVec::from_elem(
                image::Frame::new(buffer),
                1,
            )))
        }
        other => anyhow::bail!("unsupported kitty image format f={other}"),
    }
}

fn kitty_image_bounds(
    cell_origin: Point<Pixels>,
    img_col: u32,
    img_row: u32,
    cell_size: gpui::Size<Pixels>,
    placement_size: (u32, u32),
    image_size: gpui::Size<gpui::DevicePixels>,
) -> Bounds<Pixels> {
    let width = f32::from(cell_size.width) * placement_size.0.max(1) as f32;
    let height = f32::from(cell_size.height) * placement_size.1.max(1) as f32;
    let scale = (width / image_size.width.0 as f32).min(height / image_size.height.0 as f32);
    Bounds {
        origin: point(
            cell_origin.x - cell_size.width * img_col as f32,
            cell_origin.y - cell_size.height * img_row as f32,
        ),
        size: size(
            gpui::px(image_size.width.0 as f32 * scale),
            gpui::px(image_size.height.0 as f32 * scale),
        ),
    }
}

fn sniff_image_format(bytes: &[u8]) -> Option<ImageFormat> {
    if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        Some(ImageFormat::Png)
    } else if bytes.starts_with(b"\xff\xd8\xff") {
        Some(ImageFormat::Jpeg)
    } else if bytes.len() >= 12 && &bytes[..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        Some(ImageFormat::Webp)
    } else if bytes.starts_with(b"GIF8") {
        Some(ImageFormat::Gif)
    } else if bytes.starts_with(b"BM") {
        Some(ImageFormat::Bmp)
    } else {
        None
    }
}

fn osc52_clipboard_allowed(enabled: bool, text: &str) -> bool {
    if text.len() > MAX_OSC52_CLIPBOARD_BYTES {
        tracing::warn!(
            size = text.len(),
            max = MAX_OSC52_CLIPBOARD_BYTES,
            "discarding oversized OSC52 clipboard payload"
        );
        return false;
    }
    enabled
}

#[derive(Clone, Copy, Debug, PartialEq)]
struct ScrollbarGeometry {
    track_height: f32,
    thumb_top: f32,
    thumb_height: f32,
}

fn scrollbar_geom(
    track_height: f32,
    visible_lines: usize,
    history: usize,
    display_offset: usize,
) -> Option<ScrollbarGeometry> {
    if history == 0 || track_height <= 0.0 {
        return None;
    }

    let visible_lines = visible_lines.max(1);
    let total_lines = history.saturating_add(visible_lines);
    let proportional = track_height * visible_lines as f32 / total_lines as f32;
    let thumb_height = proportional
        .max(MIN_SCROLLBAR_THUMB.min(track_height))
        .min(track_height);
    let travel = (track_height - thumb_height).max(0.0);
    let offset = display_offset.min(history);
    let thumb_top = travel * (history - offset) as f32 / history as f32;

    Some(ScrollbarGeometry {
        track_height,
        thumb_top,
        thumb_height,
    })
}

fn scrollbar_drag_offset(
    geometry: ScrollbarGeometry,
    pointer_y: f32,
    grab_offset: f32,
    history: usize,
    display_offset: usize,
) -> usize {
    let travel = (geometry.track_height - geometry.thumb_height).max(0.0);
    if travel == 0.0 {
        return display_offset.min(history);
    }
    let thumb_top = (pointer_y - grab_offset).clamp(0.0, travel);
    ((1.0 - thumb_top / travel) * history as f32).round() as usize
}

struct PaintRun {
    shaped: ShapedLine,
    start_col: usize,
    row: usize,
    cells: usize,
    bg: Hsla,
    selected: bool,
    /// cell 带 INVERSE（tmux copy-mode 选区就是这么表示的）。普通文字已经在 vterm 里换过 fg/bg，
    /// 图片格子没有字形可换，靠这个标志叠一层选区色。
    inverse: bool,
    /// 非空时这个 run 是一个图片占位符单元格：(已解码的整张图, 整张图摆放范围)。
    /// image_bounds 比单元格大，用位置偏移标记这个单元格是整张图的哪一块；
    /// paint_image 会自动根据 bounds∩image_bounds 裁出对应的 UV 子区域。
    image: Option<(Arc<RenderImage>, Bounds<Pixels>)>,
}

struct TerminalPaintState {
    inner: Bounds<Pixels>,
    cell_width: Pixels,
    line_height: Pixels,
    base_half: Pixels,
    runs: Vec<PaintRun>,
    visible_cursor: Option<Bounds<Pixels>>,
    logical_cursor: Option<Bounds<Pixels>>,
}

/// 行级 shaping 缓存：shape_line (harfbuzz) 是每帧最贵的一步。
/// 只缓存影响 shaping 的输入；bg/selected 在 paint 阶段以 quad 绘制，不进 key。
/// 注：muxlane_term 未导出 RenderRun，比较/构进一律在使用点内联（靠类型推断）。
struct CachedRunKey {
    text: String,
    start_col: usize,
    cells: usize,
    fg: u32,
    bold: bool,
    italic: bool,
    underline: bool,
    dim: bool,
    /// (image_id, row, col)；图片占位符 cell 的身份。变了就不能命中缓存（新图可能复用同一个 cell）。
    image: Option<(u32, u32, u32)>,
}

struct CachedShapedRow {
    keys: Vec<CachedRunKey>,
    /// 与 keys 一一对应；ShapedLine clone 廉价（Arc<LineLayout> + SharedString）。
    shaped: Vec<ShapedLine>,
}

/// (font_family, ui_scale_percent, window scale_factor bits) —— 任何一项变化都会
/// 改变 shaping 结果，整个缓存重建。主题变化由 set_theme 显式 clear。
#[derive(Default)]
struct ShapeCache {
    config_key: Option<(String, u32, u32)>,
    base_font: Option<Font>,
    cell_width: Option<Pixels>,
    line_height: Option<Pixels>,
    base_half: Option<Pixels>,
    rows: Vec<Option<CachedShapedRow>>,
}

impl ShapeCache {
    fn clear(&mut self) {
        self.config_key = None;
        self.base_font = None;
        self.cell_width = None;
        self.line_height = None;
        self.base_half = None;
        self.rows.clear();
    }

    /// 返回 (base_font, cell_width, line_height, base_half)；config 变化时重建度量。
    fn metrics(
        &mut self,
        font_family: &str,
        font_size: Pixels,
        scale_factor: f32,
        text_system: &gpui::WindowTextSystem,
        theme: Theme,
    ) -> (Font, Pixels, Pixels, Pixels) {
        let key = (
            font_family.to_string(),
            crate::ui_scale::percent(),
            scale_factor.to_bits(),
        );
        if self.config_key.as_ref() != Some(&key) {
            self.clear();
            self.config_key = Some(key);
        }
        if let (Some(base_font), Some(cell_width), Some(line_height), Some(base_half)) = (
            self.base_font.clone(),
            self.cell_width,
            self.line_height,
            self.base_half,
        ) {
            return (base_font, cell_width, line_height, base_half);
        }
        let base_font = Font {
            family: font_family.to_string().into(),
            features: FontFeatures::disable_ligatures(),
            fallbacks: Some(FontFallbacks::from_fonts(vec![
                "Adwaita Mono".into(),
                "DejaVu Sans".into(),
                "DejaVu Sans Mono".into(),
                "Noto Sans Mono".into(),
                "Noto Sans CJK SC".into(),
                "Liberation Mono".into(),
            ])),
            weight: FontWeight::NORMAL,
            style: FontStyle::Normal,
        };
        let font_id = text_system.resolve_font(&base_font);
        let cell_width = text_system
            .advance(font_id, font_size, 'm')
            .map(|advance| advance.width)
            .unwrap_or(ui_px(FALLBACK_CELL_W));
        let line_height = font_size * 1.3;
        let base_shape = text_system.shape_line(
            "m".into(),
            font_size,
            &[TextRun {
                len: 1,
                font: base_font.clone(),
                color: rgba(theme.fg0).into(),
                background_color: None,
                underline: None,
                strikethrough: None,
            }],
            Some(cell_width),
        );
        let base_half = (base_shape.ascent - base_shape.descent) * 0.5;
        self.base_font = Some(base_font.clone());
        self.cell_width = Some(cell_width);
        self.line_height = Some(line_height);
        self.base_half = Some(base_half);
        (base_font, cell_width, line_height, base_half)
    }
}

#[derive(Debug)]
pub enum RemoteTermCommand {
    Input(Vec<u8>),
    /// Terminal color reply. Must not be merged into a keyboard/paste batch.
    Report(Vec<u8>),
    Resize(u16, u16),
    /// 剪贴板图片：先经 SSH 落到远端 /tmp，再粘贴远端路径
    PasteImage {
        bytes: Vec<u8>,
        ext: String,
    },
}

#[derive(Clone)]
enum InputSink {
    Local(Arc<PtySession>),
    Remote(tokio::sync::mpsc::UnboundedSender<RemoteTermCommand>),
}

impl InputSink {
    fn write(&self, bytes: &[u8]) {
        match self {
            InputSink::Local(session) => session.write_input(bytes),
            InputSink::Remote(sender) => {
                let _ = sender.send(RemoteTermCommand::Input(bytes.to_vec()));
            }
        }
    }

    fn report(&self, bytes: &[u8]) {
        match self {
            InputSink::Local(session) => session.write_input(bytes),
            InputSink::Remote(sender) => {
                let _ = sender.send(RemoteTermCommand::Report(bytes.to_vec()));
            }
        }
    }
}

struct TerminalInputHandler {
    sink: InputSink,
    marked_text: Arc<std::sync::Mutex<Option<String>>>,
    cursor_bounds: Option<Bounds<Pixels>>,
}

fn set_terminal_preedit(marked: &std::sync::Mutex<Option<String>>, text: &str) {
    if let Ok(mut current) = marked.lock() {
        *current = (!text.is_empty()).then(|| text.to_string());
    }
}

fn take_terminal_preedit(marked: &std::sync::Mutex<Option<String>>) -> Option<String> {
    marked.lock().ok().and_then(|mut current| current.take())
}

fn commit_terminal_text(marked: &std::sync::Mutex<Option<String>>, text: &str) -> Vec<u8> {
    if let Ok(mut current) = marked.lock() {
        *current = None;
    }
    text.as_bytes().to_vec()
}

impl InputHandler for TerminalInputHandler {
    fn selected_text_range(
        &mut self,
        _ignore_disabled_input: bool,
        _window: &mut Window,
        _cx: &mut App,
    ) -> Option<UTF16Selection> {
        Some(UTF16Selection {
            range: 0..0,
            reversed: false,
        })
    }

    fn marked_text_range(
        &mut self,
        _window: &mut Window,
        _cx: &mut App,
    ) -> Option<std::ops::Range<usize>> {
        self.marked_text
            .lock()
            .ok()
            .and_then(|marked| marked.as_ref().map(|text| 0..text.encode_utf16().count()))
    }

    fn text_for_range(
        &mut self,
        _range: std::ops::Range<usize>,
        _adjusted: &mut Option<std::ops::Range<usize>>,
        _window: &mut Window,
        _cx: &mut App,
    ) -> Option<String> {
        None
    }

    fn replace_text_in_range(
        &mut self,
        _replacement_range: Option<std::ops::Range<usize>>,
        text: &str,
        window: &mut Window,
        _cx: &mut App,
    ) {
        let bytes = commit_terminal_text(&self.marked_text, text);
        if !bytes.is_empty() {
            self.sink.write(&bytes);
        }
        window.invalidate_character_coordinates();
    }

    fn replace_and_mark_text_in_range(
        &mut self,
        _range_utf16: Option<std::ops::Range<usize>>,
        new_text: &str,
        _new_selected_range: Option<std::ops::Range<usize>>,
        window: &mut Window,
        _cx: &mut App,
    ) {
        // Preedit 是可替换的组合态，不能提前写入 PTY；最终 commit 走 replace_text。
        set_terminal_preedit(&self.marked_text, new_text);
        window.invalidate_character_coordinates();
    }

    fn unmark_text(&mut self, window: &mut Window, _cx: &mut App) {
        if let Some(text) = take_terminal_preedit(&self.marked_text) {
            self.sink.write(text.as_bytes());
        }
        window.invalidate_character_coordinates();
    }

    fn bounds_for_range(
        &mut self,
        _range_utf16: std::ops::Range<usize>,
        _window: &mut Window,
        _cx: &mut App,
    ) -> Option<Bounds<Pixels>> {
        self.cursor_bounds
    }

    fn character_index_for_point(
        &mut self,
        _point: Point<Pixels>,
        _window: &mut Window,
        _cx: &mut App,
    ) -> Option<usize> {
        None
    }

    fn accepts_text_input(&mut self, _window: &mut Window, _cx: &mut App) -> bool {
        true
    }
}

#[derive(Debug, Clone)]
pub struct TermEnterEvent(pub AgentId);

#[derive(Debug, Clone)]
pub struct TermFocusEvent {
    pub agent: AgentId,
    pub window: gpui::WindowId,
    pub focused: bool,
}

pub struct TermView {
    pub agent: AgentId,
    font_family: String,
    theme: Theme,
    pub vterm: VTerm,
    pub focus: FocusHandle,
    writer: Option<Arc<PtySession>>,
    remote_input: Option<tokio::sync::mpsc::UnboundedSender<RemoteTermCommand>>,
    last_dims: Arc<std::sync::Mutex<(u16, u16)>>,
    /// 强制下一帧 paint 重发终端几何。不能靠把 last_dims 清零实现：
    /// 焦点/激活事件每次都会触发 request_resize，清零后到重绘前那几毫秒里
    /// grid_point 全部失效，点击/拖选被静默吞掉（pie 里点不动就是这个）。
    resize_forced: Arc<AtomicBool>,
    last_bounds: Arc<std::sync::Mutex<Option<Bounds<Pixels>>>>,
    cell_size: Arc<std::sync::Mutex<(f32, f32)>>,
    scroll_accum: Arc<std::sync::Mutex<f32>>,
    scrollbar_drag: Option<f32>,
    selecting: bool,
    forwarding_mouse: bool,
    /// Last cell already reported as hovered, so motion is sent once per cell.
    hover_cell: Option<(i32, usize)>,
    pending_link: Option<(Point<Pixels>, LinkTarget)>,
    link_hovered: bool,
    marked_text: Arc<std::sync::Mutex<Option<String>>>,
    pub(crate) bound_window: Option<gpui::WindowId>,
    focus_subscriptions: Option<(Subscription, Subscription, Subscription)>,
    osc52_clipboard_enabled: Arc<AtomicBool>,
    shape_cache: Arc<std::sync::Mutex<ShapeCache>>,
    /// Kitty 图片解码缓存：image id -> 已解码的 RenderImage，避免每帧重新 decode PNG。
    kitty_image_cache: Arc<std::sync::Mutex<HashMap<u32, Arc<RenderImage>>>>,
    /// 正在后台解码的 image id，防止同帧重复 spawn 解码任务。
    kitty_decode_inflight: Arc<std::sync::Mutex<std::collections::HashSet<u32>>>,
    pending_selection: Option<(i32, usize, bool)>,
    /// 防抖：待应用的 PTY/远端 resize（拖拽期间只留最终帧）。
    pty_resize_pending: Arc<std::sync::Mutex<Option<PendingResize>>>,
    pty_resize_scheduled: Arc<AtomicBool>,
    /// 焦点/激活事件实时刷新；resize 防抖到期时读它判定本窗口是否 PTY 尺寸属主。
    /// 不能在调度时快照焦点：首次开窗时激活晚于第一帧，属主会一直是 false，
    /// 初始 resize 被静默丢弃（PTY 卡在 80 列，直到手动改一次窗口大小）。
    pty_resize_owner: Arc<AtomicBool>,
    #[cfg(test)]
    renders: std::cell::Cell<usize>,
    selection_flush_scheduled: bool,
    _drain: Task<()>,
    _clipboard: Task<()>,
}

#[cfg(test)]
impl TermView {
    pub(crate) fn render_count(&self) -> usize {
        self.renders.get()
    }
}

impl EventEmitter<TermEnterEvent> for TermView {}
impl EventEmitter<TermFocusEvent> for TermView {}

impl Focusable for TermView {
    fn focus_handle(&self, _cx: &gpui::App) -> FocusHandle {
        self.focus.clone()
    }
}

fn paste_image_path(format: ImageFormat) -> std::path::PathBuf {
    #[cfg(unix)]
    {
        std::path::PathBuf::from(format!(
            "/tmp/muxlane-paste-{}.{}",
            muxlane_core::model::new_id("image"),
            format.extension()
        ))
    }

    #[cfg(not(unix))]
    {
        std::env::temp_dir().join(format!(
            "muxlane-paste-{}.{}",
            muxlane_core::model::new_id("image"),
            format.extension()
        ))
    }
}

fn write_paste_image(image: &gpui::Image) -> Option<std::path::PathBuf> {
    let path = paste_image_path(image.format());
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    options.mode(0o600);
    let mut file = options.open(&path).ok()?;
    if file.write_all(image.bytes()).is_err() {
        let _ = std::fs::remove_file(&path);
        return None;
    }
    Some(path)
}

impl TermView {
    /// Make the next layout pass resend this terminal's size after it gains focus.
    /// The focused terminal is the active PTY-size owner when multiple clients are open.
    /// 只置脏标记，不动 last_dims（清零会吞掉重绘前的鼠标事件）。
    pub fn request_resize(&mut self) {
        self.resize_forced.store(true, Ordering::Relaxed);
    }

    #[cfg(any(target_os = "linux", target_os = "freebsd"))]
    fn write_primary(cx: &mut Context<Self>, text: String) {
        cx.write_to_primary(ClipboardItem::new_string(text));
    }

    #[cfg(not(any(target_os = "linux", target_os = "freebsd")))]
    fn write_primary(_cx: &mut Context<Self>, _text: String) {}

    #[cfg(any(target_os = "linux", target_os = "freebsd"))]
    fn read_primary(cx: &mut Context<Self>) -> Option<String> {
        cx.read_from_primary().and_then(|item| item.text())
    }

    #[cfg(not(any(target_os = "linux", target_os = "freebsd")))]
    fn read_primary(_cx: &mut Context<Self>) -> Option<String> {
        None
    }

    fn clipboard_task(
        mut effects_rx: tokio::sync::mpsc::UnboundedReceiver<muxlane_term::TermSideEffect>,
        enabled: Arc<AtomicBool>,
        cx: &mut Context<Self>,
    ) -> Task<()> {
        cx.spawn(async move |view, cx| {
            while let Some(effect) = effects_rx.recv().await {
                let stop = match effect {
                    muxlane_term::TermSideEffect::ClipboardStore(text) => {
                        if !osc52_clipboard_allowed(enabled.load(Ordering::Relaxed), &text) {
                            continue;
                        }
                        view.update(cx, move |_view, cx| {
                            cx.write_to_clipboard(ClipboardItem::new_string(text.clone()));
                            Self::write_primary(cx, text);
                        })
                        .is_err()
                    }
                    // 终端对标准查询（光标位置、窗口像素尺寸…）的应答，写回 PTY 给发起查询的程序。
                    muxlane_term::TermSideEffect::PtyWrite(bytes) => view
                        .update(cx, move |view, _cx| {
                            // tmux treats XTWINOPS replies as geometry changes even without term.resize.
                            if view.remote_input.is_some()
                                && !view.pty_resize_owner.load(Ordering::Relaxed)
                                && (bytes.starts_with(b"\x1b[8;") || bytes.starts_with(b"\x1b[4;"))
                                && bytes.ends_with(b"t")
                            {
                                return;
                            }
                            if let Some(sink) = view.input_sink() {
                                sink.write(&bytes);
                            }
                        })
                        .is_err(),
                    muxlane_term::TermSideEffect::ColorReply(bytes) => view
                        .update(cx, move |view, _cx| {
                            if let Some(sink) = view.input_sink() {
                                sink.report(&bytes);
                            }
                        })
                        .is_err(),
                };
                if stop {
                    break;
                }
            }
        })
    }

    /// 本地 PTY：订阅 replay+增量，输出到达即 `cx.notify()`，无 1 秒轮询。
    pub fn new_local(
        agent: AgentId,
        session: Arc<PtySession>,
        font_family: String,
        theme: Theme,
        osc52_clipboard_enabled: bool,
        cx: &mut Context<Self>,
    ) -> Self {
        let (vterm, clipboard_rx) = VTerm::new_with_clipboard(120, 32);
        vterm.set_default_colors(theme.fg0, theme.bg0, theme.cursor());
        let osc52_clipboard_enabled = Arc::new(AtomicBool::new(osc52_clipboard_enabled));
        let clipboard =
            Self::clipboard_task(clipboard_rx, Arc::clone(&osc52_clipboard_enabled), cx);
        let (replay, mut rx) = session.subscribe();
        // replay 是历史字节，里面的终端查询（CSI 6n / 14t / DA…）当时已经回答过了；重新喂一遍时
        // 必须静默，否则会第二次把应答写进 PTY，当成键盘输入落到前台程序的输入框里。
        vterm.feed_silent(&replay);
        session.set_terminal_colors(theme.fg0, theme.bg0);
        let vterm_for_task = vterm.clone();
        let session_for_task = Arc::clone(&session);
        let drain = cx.spawn(async move |view, cx| {
            // 上次 feed 时间；初始化为很久以前，保证第一个 chunk 立即上屏。
            let mut last_feed = std::time::Instant::now()
                .checked_sub(std::time::Duration::from_secs(60))
                .unwrap_or_else(std::time::Instant::now);
            // 持续刷屏计数：见下方输出调度注释。
            let mut saturated_streak = 0u32;
            loop {
                let first = match rx.recv().await {
                    Ok(b) => b,
                    Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => {
                        let (snapshot, synced_rx) = session_for_task.subscribe();
                        rx = synced_rx;
                        let vterm = vterm_for_task.clone();
                        cx.background_executor()
                            .spawn(async move {
                                vterm.feed(b"\x1bc");
                                vterm.feed_silent(&snapshot);
                            })
                            .await;
                        last_feed = std::time::Instant::now();
                        let stop = view.update(cx, move |_view, cx| cx.notify()).is_err();
                        if stop {
                            break;
                        }
                        continue;
                    }
                    Err(_) => break,
                };
                // 输出调度：首个 chunk 立即上屏（0ms）；窗口只约束同批后续
                // chunk 的合并节奏（交互 4ms / 聚焦 16ms / 后台 100ms）。
                // 持续刷屏（每批都收集到多个 chunk）时聚焦档自适应降到 30fps：
                // 滚动流人眼无感，但渲染 CPU 近似减半；按键回显走交互档不受影响。
                let window = if session_for_task.interaction_recent() {
                    std::time::Duration::from_millis(4)
                } else if session_for_task.is_focused() {
                    std::time::Duration::from_millis(33)
                } else {
                    std::time::Duration::from_millis(100)
                };
                let since_last = last_feed.elapsed();
                if since_last < window {
                    cx.background_executor().timer(window - since_last).await;
                }
                let mut output = first.to_vec();
                let mut chunks = 1usize;
                let mut lagged = false;
                while output.len() < 256 * 1024 {
                    match rx.try_recv() {
                        Ok(b) => {
                            output.extend_from_slice(&b);
                            chunks += 1;
                        }
                        Err(tokio::sync::broadcast::error::TryRecvError::Lagged(_)) => {
                            lagged = true;
                            break;
                        }
                        Err(_) => break,
                    }
                }
                // 本批收集到 ≥2 个 chunk 说明上游仍在灌水；空批（1 chunk）重置。
                saturated_streak = if chunks > 1 {
                    saturated_streak.saturating_add(1)
                } else {
                    0
                };
                if lagged {
                    let (snapshot, synced_rx) = session_for_task.subscribe();
                    rx = synced_rx;
                    let vterm = vterm_for_task.clone();
                    cx.background_executor()
                        .spawn(async move {
                            vterm.feed(b"\x1bc");
                            vterm.feed_silent(&snapshot);
                        })
                        .await;
                    last_feed = std::time::Instant::now();
                    let stop = view.update(cx, move |_view, cx| cx.notify()).is_err();
                    if stop {
                        break;
                    }
                    continue;
                }
                let vterm = vterm_for_task.clone();
                // VT 逐字节解析可能很慢（单批最大 256KB）：放到后台线程执行，
                // drain 循环本身按序 await，同一终端的 chunk 顺序不变。
                cx.background_executor()
                    .spawn(async move {
                        vterm.feed(&output);
                    })
                    .await;
                last_feed = std::time::Instant::now();
                if !vterm_for_task.has_pending_damage() {
                    continue;
                }
                let stop = view.update(cx, move |_view, cx| cx.notify()).is_err();
                if stop {
                    break;
                }
            }
        });
        Self {
            agent,
            font_family,
            theme,
            vterm,
            focus: cx.focus_handle(),
            writer: Some(session),
            remote_input: None,
            last_dims: Arc::new(std::sync::Mutex::new((120, 32))),
            resize_forced: Arc::new(AtomicBool::new(false)),
            last_bounds: Arc::new(std::sync::Mutex::new(None)),
            cell_size: Arc::new(std::sync::Mutex::new((FALLBACK_CELL_W, FALLBACK_CELL_H))),
            scroll_accum: Arc::new(std::sync::Mutex::new(0.0)),
            scrollbar_drag: None,
            selecting: false,
            forwarding_mouse: false,
            hover_cell: None,
            pending_link: None,
            link_hovered: false,
            marked_text: Arc::new(std::sync::Mutex::new(None)),
            bound_window: None,
            focus_subscriptions: None,
            osc52_clipboard_enabled,
            shape_cache: Arc::new(std::sync::Mutex::new(ShapeCache::default())),
            kitty_image_cache: Arc::new(std::sync::Mutex::new(HashMap::new())),
            kitty_decode_inflight: Arc::new(
                std::sync::Mutex::new(std::collections::HashSet::new()),
            ),
            pending_selection: None,
            pty_resize_pending: Arc::new(std::sync::Mutex::new(None)),
            pty_resize_scheduled: Arc::new(AtomicBool::new(false)),
            pty_resize_owner: Arc::new(AtomicBool::new(false)),
            #[cfg(test)]
            renders: std::cell::Cell::new(0),
            selection_flush_scheduled: false,
            _drain: drain,
            _clipboard: clipboard,
        }
    }

    /// 远程镜像：P2 客户端把 TermData 喂入同一个 VTerm；输入保持 None（v1 只读）。
    pub fn new_remote(
        agent: AgentId,
        terminal: (
            VTerm,
            tokio::sync::mpsc::UnboundedReceiver<muxlane_term::TermSideEffect>,
        ),
        remote_input: tokio::sync::mpsc::UnboundedSender<RemoteTermCommand>,
        font_family: String,
        theme: Theme,
        osc52_clipboard_enabled: bool,
        cx: &mut Context<Self>,
    ) -> Self {
        let (vterm, clipboard_rx) = terminal;
        vterm.set_default_colors(theme.fg0, theme.bg0, theme.cursor());
        let osc52_clipboard_enabled = Arc::new(AtomicBool::new(osc52_clipboard_enabled));
        let clipboard =
            Self::clipboard_task(clipboard_rx, Arc::clone(&osc52_clipboard_enabled), cx);
        let idle = cx.spawn(async move |_view, _cx| {
            std::future::pending::<()>().await;
        });
        Self {
            agent,
            font_family,
            theme,
            vterm,
            focus: cx.focus_handle(),
            writer: None,
            remote_input: Some(remote_input),
            last_dims: Arc::new(std::sync::Mutex::new((120, 32))),
            resize_forced: Arc::new(AtomicBool::new(false)),
            last_bounds: Arc::new(std::sync::Mutex::new(None)),
            cell_size: Arc::new(std::sync::Mutex::new((FALLBACK_CELL_W, FALLBACK_CELL_H))),
            scroll_accum: Arc::new(std::sync::Mutex::new(0.0)),
            scrollbar_drag: None,
            selecting: false,
            forwarding_mouse: false,
            hover_cell: None,
            pending_link: None,
            link_hovered: false,
            marked_text: Arc::new(std::sync::Mutex::new(None)),
            bound_window: None,
            focus_subscriptions: None,
            osc52_clipboard_enabled,
            shape_cache: Arc::new(std::sync::Mutex::new(ShapeCache::default())),
            kitty_image_cache: Arc::new(std::sync::Mutex::new(HashMap::new())),
            kitty_decode_inflight: Arc::new(
                std::sync::Mutex::new(std::collections::HashSet::new()),
            ),
            pending_selection: None,
            pty_resize_pending: Arc::new(std::sync::Mutex::new(None)),
            pty_resize_scheduled: Arc::new(AtomicBool::new(false)),
            pty_resize_owner: Arc::new(AtomicBool::new(false)),
            #[cfg(test)]
            renders: std::cell::Cell::new(0),
            selection_flush_scheduled: false,
            _drain: idle,
            _clipboard: clipboard,
        }
    }

    pub fn set_osc52_clipboard_enabled(&mut self, enabled: bool) {
        self.osc52_clipboard_enabled
            .store(enabled, Ordering::Relaxed);
    }

    pub fn set_theme(&mut self, theme: Theme, cx: &mut Context<Self>) {
        self.theme = theme;
        self.vterm
            .set_default_colors(theme.fg0, theme.bg0, theme.cursor());
        if let Some(session) = &self.writer {
            session.set_terminal_colors(theme.fg0, theme.bg0);
        }
        // 主题颜色烘进 ShapedLine 的 TextRun，必须重建 shaping 缓存。
        if let Ok(mut cache) = self.shape_cache.lock() {
            cache.rows.clear();
        }
        cx.notify();
    }

    pub fn set_font_family(&mut self, font_family: String, cx: &mut Context<Self>) {
        self.font_family = font_family;
        if let Ok(mut cache) = self.shape_cache.lock() {
            cache.clear();
        }
        cx.notify();
    }

    pub(crate) fn refresh_ui_scale(&mut self, cx: &mut Context<Self>) {
        if let (Ok(mut dims), Ok(mut bounds)) = (self.last_dims.lock(), self.last_bounds.lock()) {
            invalidate_cached_geometry(&mut dims, &mut bounds);
        }
        if let Ok(mut cache) = self.shape_cache.lock() {
            cache.clear();
        }
        cx.notify();
    }

    fn input_sink(&self) -> Option<InputSink> {
        self.writer
            .as_ref()
            .map(|session| InputSink::Local(Arc::clone(session)))
            .or_else(|| self.remote_input.clone().map(InputSink::Remote))
    }

    fn link_target(&self, position: Point<Pixels>) -> Option<LinkTarget> {
        let bounds = self.last_bounds.lock().ok().and_then(|bounds| *bounds)?;
        if !bounds.contains(&position) {
            return None;
        }
        let (line, col, _) = self.grid_point(position)?;
        let (_, offset) = self.vterm.scroll_metrics();
        let text = self.vterm.link_at((line + offset as i32) as usize, col)?;
        let home = std::env::var_os("HOME").map(PathBuf::from);
        resolve_link(
            &text,
            self.writer
                .as_ref()
                .map(|writer| writer.initial_directory()),
            home.as_deref(),
        )
    }

    fn grid_point(&self, position: Point<Pixels>) -> Option<(i32, usize, bool)> {
        let bounds = self.last_bounds.lock().ok().and_then(|bounds| *bounds)?;
        let (cell_w, cell_h) = self
            .cell_size
            .lock()
            .map(|size| *size)
            .unwrap_or((FALLBACK_CELL_W, FALLBACK_CELL_H));
        let (cols, rows) = self.last_dims.lock().map(|dims| *dims).unwrap_or((0, 0));
        if cols == 0 || rows == 0 {
            return None;
        }
        let local = position - bounds.origin;
        let col = (f32::from(local.x).max(0.0) / cell_w) as usize;
        let visual_row = (f32::from(local.y).max(0.0) / cell_h) as usize;
        let (_, offset) = self.vterm.scroll_metrics();
        let row = visual_row.min(rows.saturating_sub(1) as usize) as i32 - offset as i32;
        Some((
            row,
            col.min(cols.saturating_sub(1) as usize),
            f32::from(local.x) >= cell_w * (col as f32 + 0.5),
        ))
    }

    fn finish_mouse(&mut self, event: &gpui::MouseUpEvent, cx: &mut Context<Self>) {
        if let Some((start, target)) = self.pending_link.take() {
            if !link_click_moved(start, event.position) {
                self.selecting = false;
                self.pending_selection = None;
                self.vterm.stop_selection();
                match target {
                    LinkTarget::Web(url) => cx.open_url(&url),
                    LinkTarget::Directory(path) => open_directory(path, cx),
                }
                cx.stop_propagation();
                cx.notify();
                return;
            }
        }
        let mut handled = false;
        if self.forwarding_mouse {
            if let (Some(sink), Some((line, col, _))) =
                (self.input_sink(), self.grid_point(event.position))
            {
                let sgr = self.vterm.modes().mouse && self.vterm.modes().sgr_mouse;
                sink.write(&mouse_report(
                    0,
                    col,
                    line.max(0) as usize,
                    sgr,
                    false,
                    event.modifiers.shift,
                    event.modifiers.alt,
                    event.modifiers.control,
                    false,
                ));
            }
            self.forwarding_mouse = false;
            handled = true;
        }
        if event.button == MouseButton::Left && self.selecting {
            self.selecting = false;
            // 帧节流的 pending selection 在复制前先落盘，保证终点准确。
            if let Some((line, col, right)) = self.pending_selection.take() {
                self.vterm.update_selection(line, col, right);
            }
            if let Some(text) = self
                .vterm
                .selection_to_string()
                .filter(|text| !text.is_empty())
            {
                cx.write_to_clipboard(ClipboardItem::new_string(text.clone()));
                Self::write_primary(cx, text);
            }
            handled = true;
        }
        if handled {
            cx.stop_propagation();
            cx.notify();
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn report_mouse(
        &self,
        button: u8,
        col: usize,
        line: i32,
        pressed: bool,
        motion: bool,
        shift: bool,
        alt: bool,
        control: bool,
    ) {
        let Some(sink) = self.input_sink() else {
            return;
        };
        // tmux 作为外层终端默认认 X10 鼠标协议；应用自开 SGR 时再切 SGR。
        let sgr = self.vterm.modes().mouse && self.vterm.modes().sgr_mouse;
        sink.write(&mouse_report(
            button,
            col,
            line.max(0) as usize,
            sgr,
            pressed,
            shift,
            alt,
            control,
            motion,
        ));
    }

    fn paste_clipboard(&self, cx: &mut Context<Self>) {
        let clipboard = cx.read_from_clipboard();
        // 远端会话粘贴图片：不能把本地临时路径发给远端（远端上不存在），
        // 改经 SSH 上传到远端 /tmp 后粘贴远端路径。
        if let Some(item) = &clipboard {
            if item.text().is_none_or(|text| text.is_empty()) {
                if let Some(sender) = self.remote_input.clone() {
                    if let Some(entry) = item.entries().iter().find_map(|entry| match entry {
                        ClipboardEntry::Image(image) => Some(image),
                        _ => None,
                    }) {
                        let _ = sender.send(RemoteTermCommand::PasteImage {
                            bytes: entry.bytes().to_vec(),
                            ext: entry.format().extension().to_string(),
                        });
                        return;
                    }
                }
            }
        }
        let text = match clipboard {
            Some(item) => {
                if let Some(text) = item.text().filter(|text| !text.is_empty()) {
                    Some(text)
                } else {
                    item.entries().iter().find_map(|entry| match entry {
                        ClipboardEntry::Image(image) => {
                            write_paste_image(image).map(|path| path.to_string_lossy().into_owned())
                        }
                        _ => None,
                    })
                }
            }
            None => {
                // pbpaste/wl-paste/xclip 是同步子进程，放后台跑，避免卡 UI 线程；
                // 回来后再走 primary 兜底。
                cx.spawn(async move |this, cx| {
                    let text = cx
                        .background_spawn(async move { read_system_clipboard_text() })
                        .await;
                    let _ = this.update(cx, |this, cx| {
                        let text = text
                            .filter(|text| !text.is_empty())
                            .or_else(|| Self::read_primary(cx))
                            .filter(|text| !text.is_empty());
                        if let Some(text) = text {
                            this.write_paste_text(text);
                        }
                    });
                })
                .detach();
                return;
            }
        };
        if let Some(text) = text {
            self.write_paste_text(text);
        }
    }

    fn write_paste_text(&self, text: String) {
        let Some(sink) = self.input_sink() else {
            return;
        };
        if self.vterm.modes().bracketed_paste {
            sink.write(b"\x1b[200~");
            sink.write(text.as_bytes());
            sink.write(b"\x1b[201~");
        } else {
            sink.write(text.as_bytes());
        }
    }

    fn scroll_wheel(&self, event: &ScrollWheelEvent, cx: &mut Context<Self>) {
        let bounds = self.last_bounds.lock().ok().and_then(|bounds| *bounds);
        let Some(bounds) = bounds else { return };
        let (cell_w, cell_h) = self
            .cell_size
            .lock()
            .map(|size| *size)
            .unwrap_or((FALLBACK_CELL_W, FALLBACK_CELL_H));
        let (cols, rows) = self.last_dims.lock().map(|dims| *dims).unwrap_or((0, 0));
        if cols == 0 || rows == 0 {
            return;
        }
        let local = event.position - bounds.origin;
        let col =
            ((f32::from(local.x).max(0.0) / cell_w) as usize).min(cols.saturating_sub(1) as usize);
        let row =
            ((f32::from(local.y).max(0.0) / cell_h) as usize).min(rows.saturating_sub(1) as usize);
        let delta = match event.delta {
            ScrollDelta::Pixels(pixels) => f32::from(pixels.y) / cell_h,
            ScrollDelta::Lines(lines) => lines.y,
        };
        let lines = {
            let Ok(mut accumulated) = self.scroll_accum.lock() else {
                return;
            };
            *accumulated += delta;
            let lines = accumulated.trunc() as i32;
            *accumulated -= lines as f32;
            lines
        };
        if lines == 0 {
            cx.stop_propagation();
            return;
        }

        let modes = self.vterm.modes();
        let count = lines.unsigned_abs().min(100) as usize;
        // tmux mouse on 时，主屏滚轮也发给 PTY，由 tmux 进 copy-mode 滚完整 history。
        // 应用自开 mouse tracking（vim/htop）时同样转发。
        if modes.mouse || !modes.alt_screen {
            let Some(sink) = self.input_sink() else {
                return;
            };
            let report = wheel_report(
                lines > 0,
                col,
                row,
                modes.mouse && modes.sgr_mouse,
                event.modifiers.shift,
                event.modifiers.alt,
                event.modifiers.control,
            );
            // 合并 count 个 report 为一次 write（原实现每次 write 都 mutex+write_all+flush）。
            let mut buf = Vec::with_capacity(report.len() * count);
            for _ in 0..count {
                buf.extend_from_slice(&report);
            }
            sink.write(&buf);
        } else if modes.alternate_scroll || modes.alt_screen {
            let Some(sink) = self.input_sink() else {
                return;
            };
            let seq: &[u8] = match (lines > 0, modes.app_cursor) {
                (true, true) => b"\x1bOA",
                (true, false) => b"\x1b[A",
                (false, true) => b"\x1bOB",
                (false, false) => b"\x1b[B",
            };
            let mut buf = Vec::with_capacity(seq.len() * count);
            for _ in 0..count {
                buf.extend_from_slice(seq);
            }
            sink.write(&buf);
        } else if self.vterm.scroll_display(lines) {
            cx.notify();
        }
        cx.stop_propagation();
    }

    fn scrollbar_geometry(&self) -> Option<(f32, ScrollbarGeometry)> {
        let bounds = self.last_bounds.lock().ok().and_then(|bounds| *bounds)?;
        let visible_lines = self
            .last_dims
            .lock()
            .map(|dims| dims.1 as usize)
            .unwrap_or(1);
        let (history, display_offset) = self.vterm.scroll_metrics();
        scrollbar_geom(
            f32::from(bounds.size.height),
            visible_lines,
            history,
            display_offset,
        )
        .map(|geometry| (f32::from(bounds.origin.y), geometry))
    }

    fn apply_scrollbar_drag(&self, pointer_y: Pixels, grab_offset: f32) -> bool {
        let Some((track_top, geometry)) = self.scrollbar_geometry() else {
            return false;
        };
        let (history, display_offset) = self.vterm.scroll_metrics();
        let desired_offset = scrollbar_drag_offset(
            geometry,
            f32::from(pointer_y) - track_top,
            grab_offset,
            history,
            display_offset,
        );
        let delta = desired_offset as i64 - display_offset as i64;
        self.vterm
            .scroll_display(delta.clamp(i32::MIN as i64, i32::MAX as i64) as i32)
    }
}

fn read_system_clipboard_text() -> Option<String> {
    #[cfg(target_os = "macos")]
    {
        return clipboard_command("pbpaste", &[]);
    }

    #[cfg(target_os = "linux")]
    {
        if std::env::var_os("WAYLAND_DISPLAY").is_some() {
            if let Some(text) =
                clipboard_command("wl-paste", &["--no-newline", "--type", "text/plain"])
            {
                return Some(text);
            }
        }
        return clipboard_command(
            "xclip",
            &["-selection", "clipboard", "-o", "-t", "text/plain"],
        )
        .or_else(|| clipboard_command("xsel", &["--clipboard", "--output"]));
    }

    #[cfg(target_os = "windows")]
    {
        return clipboard_command("powershell", &["-NoProfile", "-Command", "Get-Clipboard"]);
    }

    #[allow(unreachable_code)]
    None
}

fn clipboard_command(program: &str, args: &[&str]) -> Option<String> {
    let output = std::process::Command::new(program)
        .args(args)
        .output()
        .ok()?;
    if !output.status.success() {
        return None;
    }
    let text = String::from_utf8(output.stdout).ok()?;
    (!text.is_empty()).then_some(text)
}

fn wheel_report(
    up: bool,
    col: usize,
    row: usize,
    sgr: bool,
    shift: bool,
    alt: bool,
    control: bool,
) -> Vec<u8> {
    let mut button = if up { 64 } else { 65 };
    if shift {
        button += 4;
    }
    if alt {
        button += 8;
    }
    if control {
        button += 16;
    }
    if sgr {
        format!("\x1b[<{button};{};{}M", col + 1, row + 1).into_bytes()
    } else {
        vec![
            0x1b,
            b'[',
            b'M',
            32 + button,
            (33 + col.min(222)) as u8,
            (33 + row.min(222)) as u8,
        ]
    }
}

#[allow(clippy::too_many_arguments)]
fn mouse_report(
    button: u8,
    col: usize,
    row: usize,
    sgr: bool,
    pressed: bool,
    shift: bool,
    alt: bool,
    control: bool,
    motion: bool,
) -> Vec<u8> {
    let mut code = if motion {
        32 + button
    } else if sgr || pressed {
        button
    } else {
        3
    };
    if shift {
        code += 4;
    }
    if alt {
        code += 8;
    }
    if control {
        code += 16;
    }
    if sgr {
        let suffix = if pressed { 'M' } else { 'm' };
        format!("\x1b[<{code};{};{}{}", col + 1, row + 1, suffix).into_bytes()
    } else {
        vec![
            0x1b,
            b'[',
            b'M',
            32 + code,
            (33 + col.min(222)) as u8,
            (33 + row.min(222)) as u8,
        ]
    }
}

impl Render for TermView {
    fn render(&mut self, window: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        #[cfg(test)]
        self.renders.set(self.renders.get() + 1);
        let mut snapshot = self.vterm.render_snapshot();
        let focused = window.is_window_active() && self.focus.is_focused(window);
        if self.bound_window != Some(window.window_handle().window_id()) {
            // The terminal may already have focus before the listeners below are registered.
            self.pty_resize_owner.store(focused, Ordering::Relaxed);
            if focused {
                self.request_resize();
            }
            self.bound_window = Some(window.window_handle().window_id());
            self.focus_subscriptions = None;
            self.selecting = false;
            self.forwarding_mouse = false;
            self.pending_link = None;
            self.link_hovered = false;
            self.scrollbar_drag = None;
            self.pending_selection = None;
            if let Ok(mut bounds) = self.last_bounds.lock() {
                *bounds = None;
            }
            // IME state (preedit, caret position) belongs to the platform. On a window change
            // the OS re-delivers focus and re-queries the caret itself; touching it here made
            // the first XIM handshake race on X11/fcitx.
            let focus = self.focus.clone();
            let focus_in = cx.on_focus_in(&focus, window, |this, window, cx| {
                let focused = window.is_window_active() && this.focus.is_focused(window);
                this.pty_resize_owner.store(focused, Ordering::Relaxed);
                // 失活/失焦期间的窗口缩放只会更新本地网格，PTY 尺寸因不属主被丢弃；
                // 重新拿到尺寸属主时必须重发一遍，否则 tmux 会停在旧尺寸。
                if focused {
                    this.request_resize();
                }
                cx.emit(TermFocusEvent {
                    agent: this.agent.clone(),
                    window: window.window_handle().window_id(),
                    focused,
                });
                // 只在元素自己得到焦点时挪候选框。窗口激活时 GPUI 已经重建了
                // XIM context，这里再 focus/invalidate 会再换一次，fcitx 状态被清掉。
                if window.is_window_active() {
                    window.invalidate_character_coordinates();
                }
                cx.notify();
            });
            let focus_out = cx.on_focus_out(&focus, window, |this, _event, window, cx| {
                this.pty_resize_owner.store(false, Ordering::Relaxed);
                cx.emit(TermFocusEvent {
                    agent: this.agent.clone(),
                    window: window.window_handle().window_id(),
                    focused: false,
                });
                cx.notify();
            });
            let activation = cx.observe_window_activation(window, |this, window, cx| {
                let focused = window.is_window_active() && this.focus.is_focused(window);
                this.pty_resize_owner.store(focused, Ordering::Relaxed);
                if focused {
                    this.request_resize();
                }
                cx.emit(TermFocusEvent {
                    agent: this.agent.clone(),
                    window: window.window_handle().window_id(),
                    focused,
                });
                cx.notify();
            });
            self.focus_subscriptions = Some((focus_in, focus_out, activation));
        }
        let font_family = self.font_family.clone();
        let term_theme = self.theme;
        if let Some(writer) = &self.writer {
            writer.set_focused(focused);
        }

        let term = cx.entity().downgrade();
        let vt_resize = self.vterm.clone();
        let writer_resize = self.writer.clone();
        let remote_resize = self.remote_input.clone();
        let pty_resize_pending = Arc::clone(&self.pty_resize_pending);
        let pty_resize_scheduled = Arc::clone(&self.pty_resize_scheduled);
        let pty_resize_owner = Arc::clone(&self.pty_resize_owner);
        let input_sink = self.input_sink();
        let input_focus = self.focus.clone();
        let input_marked = Arc::clone(&self.marked_text);
        let dims = Arc::clone(&self.last_dims);
        let resize_forced = Arc::clone(&self.resize_forced);
        let pane_bounds = Arc::clone(&self.last_bounds);
        let cell_size = Arc::clone(&self.cell_size);
        let shape_cache = Arc::clone(&self.shape_cache);
        let kitty_image_cache = Arc::clone(&self.kitty_image_cache);
        let kitty_decode_inflight = Arc::clone(&self.kitty_decode_inflight);
        let kitty_vterm = self.vterm.clone();
        let scrollbar = self.scrollbar_geometry().map(|(_, geometry)| geometry);

        div()
            .id("term-pane")
            .relative()
            .track_focus(&self.focus)
            .on_key_down(cx.listener(|this, ev: &gpui::KeyDownEvent, _window, cx| {
                let ks = &ev.keystroke;
                let copy_or_paste = (ks.modifiers.control || ks.modifiers.platform)
                    && !ks.modifiers.alt
                    && matches!(ks.key.as_str(), "c" | "v");
                if copy_or_paste && ks.key.as_str() == "c" {
                    if let Some(text) = this
                        .vterm
                        .selection_to_string()
                        .filter(|text| !text.is_empty())
                    {
                        cx.write_to_clipboard(ClipboardItem::new_string(text.clone()));
                        Self::write_primary(cx, text);
                        cx.stop_propagation();
                        return;
                    }
                    if ks.modifiers.shift || ks.modifiers.platform {
                        cx.stop_propagation();
                        return;
                    }
                    // Ctrl+C 且没有选区：继续当 SIGINT 发给 PTY。
                }
                if copy_or_paste && ks.key.as_str() == "v" {
                    this.paste_clipboard(cx);
                    cx.stop_propagation();
                    return;
                }
                if let Some(sink) = this.input_sink() {
                    if let Some(bytes) =
                        crate::terminal_keys::encode_event(ev, this.vterm.modes().app_cursor)
                    {
                        let is_enter = bytes.contains(&b'\r') || bytes.contains(&b'\n');
                        sink.write(&bytes);
                        if is_enter {
                            cx.emit(TermEnterEvent(this.agent.clone()));
                        }
                        cx.stop_propagation();
                    }
                }
            }))
            .on_click(cx.listener(|this, _ev: &gpui::ClickEvent, window, cx| {
                this.focus.focus(window, cx);
                window.invalidate_character_coordinates();
                cx.notify();
            }))
            .cursor_text()
            .size_full()
            .overflow_hidden()
            .bg(rgba(term_theme.bg0))
            .child(
                canvas(
                    move |bounds, window, cx| {
                        let padding_x = ui_px(TERM_PADDING_X);
                        let padding_y = ui_px(TERM_PADDING_Y);
                        let (inner_width, inner_height) = inner_extent(
                            f32::from(bounds.size.width),
                            f32::from(bounds.size.height),
                            f32::from(padding_x),
                            f32::from(padding_y),
                        );
                        let inner = Bounds {
                            origin: point(bounds.origin.x + padding_x, bounds.origin.y + padding_y),
                            size: size(gpui::px(inner_width), gpui::px(inner_height)),
                        };

                        let text_system = window.text_system();
                        let font_size = ui_px(FONT_SIZE);
                        let mut temp_cache = ShapeCache::default();
                        let mut cache_guard = shape_cache.lock().ok();
                        let cache: &mut ShapeCache = match cache_guard.as_mut() {
                            Some(guard) => guard,
                            None => &mut temp_cache,
                        };
                        // 字体度量缓存：resolve_font/advance('m')/shape_line("m")
                        // 只在字体/缩放变化时重算。
                        let (base_font, measured_cell, line_height, base_half) = cache.metrics(
                            &font_family,
                            font_size,
                            window.scale_factor(),
                            text_system,
                            term_theme,
                        );

                        let cols = (((f32::from(inner.size.width) - 0.5)
                            / f32::from(measured_cell))
                        .floor()
                        .max(2.0)) as u16;
                        let rows = (((f32::from(inner.size.height) - 0.5) / f32::from(line_height))
                            .floor()
                            .max(2.0)) as u16;
                        if let Ok(mut last) = pane_bounds.lock() {
                            *last = Some(inner);
                        }
                        if let Ok(mut size) = cell_size.lock() {
                            *size = (f32::from(measured_cell), f32::from(line_height));
                        }
                        if let Ok(mut last) = dims.lock() {
                            // 焦点事件置脏：几何没变也要重发（多客户端尺寸属主切换）。
                            if resize_forced.swap(false, Ordering::Relaxed) || *last != (cols, rows)
                            {
                                *last = (cols, rows);
                                vt_resize.resize(cols, rows);
                                let px_w = (f32::from(measured_cell) * cols as f32) as u16;
                                let px_h = (f32::from(line_height) * rows as f32) as u16;
                                // 给 CSI 14t 等窗口像素尺寸查询用的现押几何。
                                vt_resize.set_window_pixel_geometry(
                                    cols,
                                    rows,
                                    f32::from(measured_cell) as u16,
                                    f32::from(line_height) as u16,
                                );
                                // PTY/远端 resize 防抖：拖拽期间每帧只更新本地网格（即时预览），
                                // 真正的 PTY resize 和远端 RPC 合并到停止拖拽 150ms 后执行，
                                // 避免 tmux/TUI 每帧全屏重绘造成输出洪泛（lag→resync 全量重传）。
                                if let Ok(mut slot) = pty_resize_pending.lock() {
                                    *slot = Some((cols, rows, px_w, px_h));
                                }
                                if !pty_resize_scheduled.swap(true, Ordering::SeqCst) {
                                    let pending = Arc::clone(&pty_resize_pending);
                                    let scheduled = Arc::clone(&pty_resize_scheduled);
                                    let writer = writer_resize.clone();
                                    let remote = remote_resize.clone();
                                    let resize_owner = Arc::clone(&pty_resize_owner);
                                    let executor = cx.background_executor().clone();
                                    let timer = executor.clone();
                                    executor
                                        .spawn(async move {
                                            timer.timer(PTY_RESIZE_DEBOUNCE).await;
                                            let Some((cols, rows, px_w, px_h)) =
                                                take_pending_resize(&pending, &scheduled)
                                            else {
                                                return;
                                            };
                                            if resize_owner.load(Ordering::Relaxed) {
                                                if let Some(writer) = &writer {
                                                    // pixel_width/height 不填就只有 rows/cols，Kitty 图形协议的
                                                    // 客户端（如 kitten icat）会因为拿不到像素尺寸直接拒绝发图。
                                                    let _ = writer.resize(cols, rows, px_w, px_h);
                                                }
                                                if let Some(remote) = &remote {
                                                    let _ = remote.send(RemoteTermCommand::Resize(
                                                        cols, rows,
                                                    ));
                                                }
                                            }
                                        })
                                        .detach();
                                }
                                refresh_snapshot_after_resize(&vt_resize, &mut snapshot);
                                let term = term.clone();
                                window.on_next_frame(move |_window, cx| {
                                    term.update(cx, |_term, cx| cx.notify()).ok();
                                });
                            }
                        }

                        // 行级 shaping 缓存：命中（runs 内容+影响 shaping 的样式未变）
                        // 时 clone ShapedLine（廉价），未命中才 shape_line 并写入。
                        if cache.rows.len() != snapshot.rows.len() {
                            cache.rows.clear();
                            cache.rows.resize_with(snapshot.rows.len(), || None);
                        }
                        let resolve_image_run = |image_id: u32,
                                                       img_row: u32,
                                                       img_col: u32,
                                                       cell_origin: Point<Pixels>|
         -> Option<(Arc<RenderImage>, Bounds<Pixels>)> {
                            let image = {
                                let guard = kitty_image_cache.lock().ok()?;
                                match guard.get(&image_id) {
                                    Some(cached) => cached.clone(),
                                    None => {
                                        // 图片数据可能还没传完（分片中）或者根本没发；先不画，等下一帧。
                                        let stored = kitty_vterm.kitty_image(image_id)?;
                                        // 解码放后台：几十 MB 的图在主线程同步解码会冻结整个 UI。
                                        // in-flight 去重；首帧先不画，解码完成后 notify 重绘。
                                        if kitty_decode_inflight.lock().ok()?.insert(image_id) {
                                            let cache = Arc::clone(&kitty_image_cache);
                                            let inflight = Arc::clone(&kitty_decode_inflight);
                                            let term = term.clone();
                                            cx.spawn(async move |cx| {
                                                // 解码跑后台线程池；完成后再回主线程插缓存并重绘
                                                let decoded =
                                                    cx.background_spawn(async move {
                                                        decode_kitty_image_bytes(&stored)
                                                    })
                                                    .await;
                                                if let Ok(decoded) = decoded {
                                                    if let Ok(mut guard) = cache.lock() {
                                                        guard.insert(image_id, Arc::new(decoded));
                                                    }
                                                }
                                                if let Ok(mut guard) = inflight.lock() {
                                                    guard.remove(&image_id);
                                                }
                                                let _ = term
                                                    .update(cx, |_, cx| cx.notify());
                                            })
                                            .detach();
                                        }
                                        return None;
                                    }
                                }
                            };
                            let (total_cols, total_rows) = kitty_vterm
                                .kitty_placement_size(image_id)
                                .unwrap_or((1, 1));
                            let image_bounds = kitty_image_bounds(
                                cell_origin,
                                img_col,
                                img_row,
                                size(measured_cell, line_height),
                                (total_cols, total_rows),
                                image.size(0),
                            );
                            Some((image, image_bounds))
                        };

                        let mut runs = Vec::new();
                        for (row, render_row) in snapshot.rows.iter().enumerate() {
                            let hit = cache.rows[row].as_ref().is_some_and(|cached| {
                                cached.keys.len() == render_row.runs.len()
                                    && cached.keys.iter().zip(render_row.runs.iter()).all(
                                        |(key, run)| {
                                            key.text == run.text
                                                && key.start_col == run.start_col
                                                && key.cells == run.cells
                                                && key.fg
                                                    == terminal_run_colors(
                                                        term_theme,
                                                        run.style.fg,
                                                        run.style.bg,
                                                        run.style.inverse,
                                                    )
                                                    .0
                                                && key.bold == run.style.bold
                                                && key.italic == run.style.italic
                                                && key.underline == run.style.underline
                                                && key.dim == run.style.dim
                                                && key.image
                                                    == run.image.map(|i| (i.image_id, i.row, i.col))
                                        },
                                    )
                            });
                            if !hit {
                                let keys = render_row
                                    .runs
                                    .iter()
                                    .map(|run| CachedRunKey {
                                        text: run.text.clone(),
                                        start_col: run.start_col,
                                        cells: run.cells,
                                        fg: terminal_run_colors(
                                            term_theme,
                                            run.style.fg,
                                            run.style.bg,
                                            run.style.inverse,
                                        )
                                        .0,
                                        bold: run.style.bold,
                                        italic: run.style.italic,
                                        underline: run.style.underline,
                                        dim: run.style.dim,
                                        image: run.image.map(|i| (i.image_id, i.row, i.col)),
                                    })
                                    .collect();
                                let shaped = render_row
                                    .runs
                                    .iter()
                                    .map(|run| {
                                        let (fg, _) = terminal_run_colors(
                                            term_theme,
                                            run.style.fg,
                                            run.style.bg,
                                            run.style.inverse,
                                        );
                                        let fg = if run.style.dim { dim_u32(fg) } else { fg };
                                        let font = Font {
                                            weight: if run.style.bold {
                                                FontWeight::BOLD
                                            } else {
                                                FontWeight::NORMAL
                                            },
                                            style: if run.style.italic {
                                                FontStyle::Italic
                                            } else {
                                                FontStyle::Normal
                                            },
                                            ..base_font.clone()
                                        };
                                        let color: Hsla = rgba(fg).into();
                                        text_system.shape_line(
                                            run.text.clone().into(),
                                            font_size,
                                            &[TextRun {
                                                len: run.text.len(),
                                                font,
                                                color,
                                                background_color: None,
                                                underline: run.style.underline.then_some(
                                                    UnderlineStyle {
                                                        color: Some(color),
                                                        thickness: ui_px(1.0),
                                                        wavy: false,
                                                    },
                                                ),
                                                strikethrough: None,
                                            }],
                                            Some(measured_cell),
                                        )
                                    })
                                    .collect();
                                cache.rows[row] = Some(CachedShapedRow { keys, shaped });
                            }
                            let cached = cache.rows[row].as_ref().expect("row shaped above");
                            for (run, shaped) in render_row.runs.iter().zip(cached.shaped.iter()) {
                                let (_, bg) = terminal_run_colors(
                                    term_theme,
                                    run.style.fg,
                                    run.style.bg,
                                    run.style.inverse,
                                );
                                let image = run.image.and_then(|img| {
                                    let cell_origin = point(
                                        inner.origin.x + measured_cell * run.start_col as f32,
                                        inner.origin.y + line_height * row as f32,
                                    );
                                    resolve_image_run(img.image_id, img.row, img.col, cell_origin)
                                });
                                runs.push(PaintRun {
                                    shaped: shaped.clone(),
                                    start_col: run.start_col,
                                    row,
                                    cells: run.cells,
                                    bg: rgba(bg).into(),
                                    selected: run.style.selected,
                                    inverse: run.style.inverse,
                                    image,
                                });
                            }
                        }

                        let cursor_bounds = |cursor: &muxlane_term::RenderCursor| Bounds {
                            origin: point(
                                inner.origin.x + measured_cell * cursor.col as f32,
                                inner.origin.y + line_height * cursor.row as f32,
                            ),
                            size: size(measured_cell, line_height),
                        };
                        TerminalPaintState {
                            inner,
                            cell_width: measured_cell,
                            line_height,
                            base_half,
                            runs,
                            visible_cursor: snapshot.cursor.as_ref().map(cursor_bounds).or_else(
                                || {
                                    (focused && snapshot.cursor.is_none())
                                        .then(|| {
                                            snapshot.logical_cursor.as_ref().map(cursor_bounds)
                                        })
                                        .flatten()
                                },
                            ),
                            logical_cursor: snapshot.logical_cursor.as_ref().map(cursor_bounds),
                        }
                    },
                    move |_bounds, state, window, cx| {
                        if let Some(sink) = &input_sink {
                            window.handle_input(
                                &input_focus,
                                TerminalInputHandler {
                                    sink: sink.clone(),
                                    marked_text: Arc::clone(&input_marked),
                                    cursor_bounds: state.logical_cursor,
                                },
                                cx,
                            );
                        }
                        window.with_content_mask(
                            Some(gpui::ContentMask {
                                bounds: state.inner,
                            }),
                            |window| {
                                // 同一张图的占位 cell 每帧可能有几百个，paint_image 每个都调一次会很卡；
                                // 整张图每帧只画一次（image_bounds 已覆盖整图），cell 级只留选区高亮。
                                let mut painted_images = std::collections::HashSet::new();
                                for run in &state.runs {
                                    let origin = point(
                                        state.inner.origin.x
                                            + state.cell_width * run.start_col as f32,
                                        state.inner.origin.y + state.line_height * run.row as f32,
                                    );
                                    if let Some((image, image_bounds)) = &run.image {
                                        let cell_bounds = Bounds {
                                            origin,
                                            size: size(
                                                state.cell_width * run.cells as f32,
                                                state.line_height,
                                            ),
                                        };
                                        if painted_images.insert(Arc::as_ptr(image)) {
                                            let _ = window.paint_image(
                                                *image_bounds,
                                                *image_bounds,
                                                gpui::Corners::default(),
                                                image.clone(),
                                                0,
                                                false,
                                            );
                                        }
                                        // 选中的图片格子：在图上盖一层半透明选区色，而不是退化成画字形。
                                        if run.selected || run.inverse {
                                            let mut tint = rgba(term_theme.selection());
                                            tint.a = 0.45;
                                            window.paint_quad(fill(cell_bounds, tint));
                                        }
                                        continue;
                                    }
                                    let bg = if run.selected {
                                        rgba(term_theme.selection()).into()
                                    } else {
                                        run.bg
                                    };
                                    if bg != rgba(term_theme.bg0).into() {
                                        window.paint_quad(fill(
                                            Bounds {
                                                origin,
                                                size: size(
                                                    state.cell_width * run.cells as f32,
                                                    state.line_height,
                                                ),
                                            },
                                            bg,
                                        ));
                                    }
                                    let run_half = (run.shaped.ascent - run.shaped.descent) * 0.5;
                                    let text_origin =
                                        point(origin.x, origin.y + (state.base_half - run_half));
                                    let _ = run.shaped.paint(
                                        text_origin,
                                        state.line_height,
                                        TextAlign::Left,
                                        None,
                                        window,
                                        cx,
                                    );
                                }
                                if let Some(mut cursor) = state.visible_cursor {
                                    let mut color = rgba(term_theme.cursor());
                                    if !focused {
                                        color.a = 0.35;
                                    }
                                    // Pi toggles SHOW_CURSOR between input and working states.
                                    // Keep the caret shape stable instead of alternating block/line.
                                    cursor.size.width = ui_px(1.5);
                                    window.paint_quad(fill(cursor, color));
                                }
                            },
                        );
                    },
                )
                .absolute()
                .size_full(),
            )
            .child(
                div()
                    .id("term-selection-layer")
                    .absolute()
                    .size_full()
                    .when(self.link_hovered, |layer| layer.cursor_pointer())
                    .on_mouse_down(
                        MouseButton::Left,
                        cx.listener(|this, event: &gpui::MouseDownEvent, window, cx| {
                            this.focus.focus(window, cx);
                            window.invalidate_character_coordinates();
                            let Some((line, col, right)) = this.grid_point(event.position) else {
                                return;
                            };
                            this.pending_link = None;
                            // 鼠标只能有一个主人：除 Shift 外全交给 tmux，由它决定是给应用
                            // 还是进 copy-mode。muxlane 自己只在 Shift 时划选——否则会和
                            // pie 这类自开鼠标跟踪的应用形成三层选区（本地 / tmux / 应用）
                            // 互相抢事件，双击、拖动都变得时灵时不灵。
                            if event.modifiers.shift {
                                match event.click_count {
                                    2 => this.vterm.select_word_at(line, col),
                                    3.. => this.vterm.select_lines_at(line, col),
                                    _ => this.vterm.begin_selection(line, col, right),
                                }
                                // 保持 selecting，拖动可按词/行扩展选区（alacritty 语义）。
                                this.selecting = true;
                                this.forwarding_mouse = false;
                                if event.click_count >= 2 {
                                    if let Some(text) = this
                                        .vterm
                                        .selection_to_string()
                                        .filter(|text| !text.is_empty())
                                    {
                                        cx.write_to_clipboard(ClipboardItem::new_string(
                                            text.clone(),
                                        ));
                                        Self::write_primary(cx, text);
                                    }
                                }
                                cx.stop_propagation();
                                return;
                            }
                            // 单击链接（不拖动）仍然由 muxlane 自己打开；一旦拖动就取消链接、
                            // 改把这次按下转给 tmux（见 on_mouse_move），不当成本地选区。
                            if event.click_count == 1 && !event.modifiers.alt {
                                if let Some(target) = this.link_target(event.position) {
                                    this.pending_link = Some((event.position, target));
                                    cx.stop_propagation();
                                    return;
                                }
                            }
                            this.vterm.stop_selection();
                            this.selecting = false;
                            this.forwarding_mouse = true;
                            this.report_mouse(
                                0,
                                col,
                                line,
                                true,
                                false,
                                false,
                                event.modifiers.alt,
                                event.modifiers.control,
                            );
                            cx.stop_propagation();
                        }),
                    )
                    .on_scroll_wheel(cx.listener(|this, event: &ScrollWheelEvent, _window, cx| {
                        this.scroll_wheel(event, cx)
                    }))
                    .on_mouse_move(
                        cx.listener(|this, event: &gpui::MouseMoveEvent, window, cx| {
                            if let Some(start) = this.pending_link.as_ref().map(|(start, _)| *start)
                            {
                                if link_click_moved(start, event.position) {
                                    // 按下在链接上、手却拖走了：不当点击看，把那次按下补报给
                                    // tmux，后面的移动就按普通拖拽继续。
                                    this.pending_link = None;
                                    if let Some((line, col, _)) = this.grid_point(start) {
                                        this.forwarding_mouse = true;
                                        this.report_mouse(
                                            0, col, line, true, false, false, false, false,
                                        );
                                    }
                                }
                            }
                            if this.selecting {
                                if let Some((line, col, right)) = this.grid_point(event.position) {
                                    // 帧节流：mousemove 60-120Hz，每帧最多应用一次选区更新。
                                    this.pending_selection = Some((line, col, right));
                                    if !this.selection_flush_scheduled {
                                        this.selection_flush_scheduled = true;
                                        let weak = cx.weak_entity();
                                        window.on_next_frame(move |_window, cx| {
                                            weak.update(cx, |this, cx| {
                                                this.selection_flush_scheduled = false;
                                                if let Some((line, col, right)) =
                                                    this.pending_selection.take()
                                                {
                                                    this.vterm.update_selection(line, col, right);
                                                    cx.notify();
                                                }
                                            })
                                            .ok();
                                        });
                                    }
                                }
                                cx.stop_propagation();
                                return;
                            }
                            if this.forwarding_mouse {
                                if let Some((line, col, _)) = this.grid_point(event.position) {
                                    this.report_mouse(
                                        0,
                                        col,
                                        line,
                                        true,
                                        true,
                                        event.modifiers.shift,
                                        event.modifiers.alt,
                                        event.modifiers.control,
                                    );
                                }
                                cx.stop_propagation();
                                return;
                            }
                            // Hover: only apps that enabled any-motion tracking (1003)
                            // ask for motion without a button. Report once per cell.
                            if event.pressed_button.is_none()
                                && this.vterm.mouse_any_motion_reporting()
                            {
                                if let Some((line, col, _)) = this.grid_point(event.position) {
                                    if this.hover_cell != Some((line, col)) {
                                        this.hover_cell = Some((line, col));
                                        this.report_mouse(
                                            3,
                                            col,
                                            line,
                                            true,
                                            true,
                                            event.modifiers.shift,
                                            event.modifiers.alt,
                                            event.modifiers.control,
                                        );
                                    }
                                }
                            } else {
                                this.hover_cell = None;
                            }
                            let link_hovered = !event.modifiers.shift
                                && this.link_target(event.position).is_some();
                            if this.link_hovered != link_hovered {
                                this.link_hovered = link_hovered;
                                cx.notify();
                            }
                            let Some(grab_offset) = this.scrollbar_drag else {
                                return;
                            };
                            if event.pressed_button != Some(MouseButton::Left) {
                                this.scrollbar_drag = None;
                                cx.notify();
                                return;
                            }
                            if this.apply_scrollbar_drag(event.position.y, grab_offset) {
                                cx.notify();
                            }
                            cx.stop_propagation();
                        }),
                    )
                    .on_mouse_up(
                        MouseButton::Left,
                        cx.listener(|this, event, _window, cx| {
                            this.finish_mouse(event, cx);
                            if this.scrollbar_drag.take().is_some() {
                                cx.stop_propagation();
                                cx.notify();
                            }
                        }),
                    )
                    .on_mouse_up_out(
                        MouseButton::Left,
                        cx.listener(|this, event, _window, cx| {
                            this.pending_link = None;
                            this.finish_mouse(event, cx);
                            if this.scrollbar_drag.take().is_some() {
                                cx.stop_propagation();
                                cx.notify();
                            }
                        }),
                    )
                    .when_some(scrollbar, |layer, geometry| {
                        layer.child(
                            div()
                                .absolute()
                                .right(ui_px(SCROLLBAR_RIGHT))
                                .top(ui_px(TERM_PADDING_Y))
                                .w(ui_px(SCROLLBAR_WIDTH))
                                .h(gpui::px(geometry.track_height))
                                .bg(rgba(term_theme.scrollbar_track()))
                                .on_mouse_down(
                                    MouseButton::Left,
                                    cx.listener(
                                        |this, event: &gpui::MouseDownEvent, window, cx| {
                                            let Some((track_top, geometry)) =
                                                this.scrollbar_geometry()
                                            else {
                                                return;
                                            };
                                            let pointer_y = f32::from(event.position.y) - track_top;
                                            let on_thumb = pointer_y >= geometry.thumb_top
                                                && pointer_y
                                                    <= geometry.thumb_top + geometry.thumb_height;
                                            let grab_offset = if on_thumb {
                                                pointer_y - geometry.thumb_top
                                            } else {
                                                geometry.thumb_height * 0.5
                                            };
                                            this.scrollbar_drag = Some(grab_offset);
                                            this.focus.focus(window, cx);
                                            if this
                                                .apply_scrollbar_drag(event.position.y, grab_offset)
                                            {
                                                cx.notify();
                                            }
                                            cx.stop_propagation();
                                        },
                                    ),
                                )
                                .child(
                                    div()
                                        .absolute()
                                        .top(gpui::px(geometry.thumb_top))
                                        .w_full()
                                        .h(gpui::px(geometry.thumb_height))
                                        .bg(rgba(term_theme.scrollbar_thumb())),
                                ),
                        )
                    }),
            )
    }
}

fn terminal_run_colors(theme: Theme, fg: u32, bg: u32, inverse: bool) -> (u32, u32) {
    let bg = if bg == muxlane_term::DEFAULT_COLOR {
        if inverse {
            default_terminal_fg(theme, theme.bg0)
        } else {
            theme.bg0
        }
    } else {
        bg
    };
    let fg = if fg == muxlane_term::DEFAULT_COLOR {
        if inverse {
            theme.bg0
        } else {
            default_terminal_fg(theme, bg)
        }
    } else {
        fg
    };
    (fg, bg)
}

fn default_terminal_fg(theme: Theme, background: u32) -> u32 {
    let theme_fg = contrast_ratio(theme.fg0, background);
    let theme_surface = contrast_ratio(theme.bg0, background);
    if theme_surface > theme_fg {
        theme.bg0
    } else {
        theme.fg0
    }
}

fn contrast_ratio(foreground: u32, background: u32) -> f64 {
    let luminance = |color: u32| {
        let channel = |shift: u32| {
            let value = f64::from((color >> shift) & 0xff) / 255.0;
            if value <= 0.04045 {
                value / 12.92
            } else {
                ((value + 0.055) / 1.055).powf(2.4)
            }
        };
        0.2126 * channel(24) + 0.7152 * channel(16) + 0.0722 * channel(8)
    };
    let foreground = luminance(foreground);
    let background = luminance(background);
    (foreground.max(background) + 0.05) / (foreground.min(background) + 0.05)
}

fn dim_u32(c: u32) -> u32 {
    let r = ((c >> 24) & 0xff) as f32 * 0.66;
    let g = ((c >> 16) & 0xff) as f32 * 0.66;
    let b = ((c >> 8) & 0xff) as f32 * 0.66;
    ((r as u32) << 24) | ((g as u32) << 16) | ((b as u32) << 8) | 0xff
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn kitty_images_preserve_aspect_ratio_across_cell_sizes() {
        for (cell_width, cell_height) in [(8.0, 17.0), (7.8, 16.9), (12.0, 24.0)] {
            for (width, height) in [(1080, 1080), (1600, 900), (900, 1600)] {
                let bounds = kitty_image_bounds(
                    point(gpui::px(12.0), gpui::px(8.0)),
                    0,
                    0,
                    size(gpui::px(cell_width), gpui::px(cell_height)),
                    (28, 14),
                    size(gpui::DevicePixels(width), gpui::DevicePixels(height)),
                );
                let drawn_width = f32::from(bounds.size.width);
                let drawn_height = f32::from(bounds.size.height);
                assert!((drawn_width / drawn_height - width as f32 / height as f32).abs() < 0.0001);
                assert!(drawn_width <= cell_width * 28.0 + 0.001);
                assert!(drawn_height <= cell_height * 14.0 + 0.001);
                assert!(
                    (drawn_width - cell_width * 28.0).abs() < 0.001
                        || (drawn_height - cell_height * 14.0).abs() < 0.001
                );
                assert_eq!(bounds.origin, point(gpui::px(12.0), gpui::px(8.0)));
            }
        }
    }

    #[test]
    fn kitty_images_keep_the_placeholder_source_origin_when_scrolled() {
        let bounds_at = |x, y, col, row| {
            kitty_image_bounds(
                point(gpui::px(x), gpui::px(y)),
                col,
                row,
                size(gpui::px(8.0), gpui::px(17.0)),
                (28, 14),
                size(gpui::DevicePixels(1080), gpui::DevicePixels(1080)),
            )
        };
        let bounds = bounds_at(104.0, 30.0, 3, 5);
        assert_eq!(bounds.origin, point(gpui::px(80.0), gpui::px(-55.0)));
        assert!((f32::from(bounds.size.width) - 224.0).abs() < 0.001);
        assert!((f32::from(bounds.size.height) - 224.0).abs() < 0.001);
        assert_eq!(bounds_at(112.0, 64.0, 4, 7), bounds);
        let scrolled = bounds_at(104.0, 30.0, 3, 6);
        assert_eq!(scrolled.size, bounds.size);
        assert_eq!(scrolled.origin, point(gpui::px(80.0), gpui::px(-72.0)));
    }

    #[test]
    fn kitty_image_decode_rejects_zero_dimensions() {
        for format in [24, 32] {
            for (width, height) in [(0, 1), (1, 0), (0, 0)] {
                let stored = muxlane_term::StoredImage {
                    format,
                    width: Some(width),
                    height: Some(height),
                    bytes: Vec::new(),
                };
                assert!(decode_kitty_image_bytes(&stored).is_err());
            }
        }
    }

    #[test]
    fn link_targets_open_only_web_urls_and_existing_local_directories() {
        let root = tempfile::tempdir().unwrap();
        let folder = root.path().join("目录 with spaces");
        std::fs::create_dir(&folder).unwrap();
        std::fs::write(root.path().join("file.txt"), "text").unwrap();
        let cwd = Some(root.path());
        let home = Some(root.path());
        for text in [
            folder.to_str().unwrap().to_string(),
            "目录 with spaces".into(),
            "./目录 with spaces".into(),
            "~/目录 with spaces".into(),
            gpui::http_client::Url::from_directory_path(&folder)
                .unwrap()
                .to_string(),
        ] {
            let Some(LinkTarget::Directory(path)) = resolve_link(&text, cwd, home) else {
                panic!("directory not recognized: {text}");
            };
            assert_eq!(path.canonicalize().unwrap(), folder.canonicalize().unwrap());
            assert_eq!(resolve_link(&text, None, home), None, "remote path: {text}");
        }
        for text in [".", "./目录 with spaces/.."] {
            let Some(LinkTarget::Directory(path)) = resolve_link(text, cwd, home) else {
                panic!("directory not recognized: {text}");
            };
            assert_eq!(
                path.canonicalize().unwrap(),
                root.path().canonicalize().unwrap()
            );
        }
        let dotted = root.path().join("folder.");
        std::fs::create_dir(&dotted).unwrap();
        assert_eq!(
            resolve_link("folder.", cwd, home),
            Some(LinkTarget::Directory(dotted.clone()))
        );
        assert_eq!(resolve_link("folder..", cwd, home), None);
        for text in [
            "https://example.com/a?x=1#section",
            "http://localhost:3000",
            "http://[::1]:8080/docs",
        ] {
            assert_eq!(
                resolve_link(text, None, None),
                Some(LinkTarget::Web(text.into()))
            );
        }
        for text in [
            "missing",
            "file.txt",
            "javascript:alert(1)",
            "file://other-host/tmp",
            "https://example.com/\n",
        ] {
            assert_eq!(resolve_link(text, cwd, home), None, "{text}");
        }
        assert!(!link_click_moved(
            point(gpui::px(10.), gpui::px(10.)),
            point(gpui::px(12.), gpui::px(12.))
        ));
        assert!(link_click_moved(
            point(gpui::px(10.), gpui::px(10.)),
            point(gpui::px(20.), gpui::px(10.))
        ));
    }

    struct TestTermRoot {
        term: Option<gpui::Entity<TermView>>,
        inset: Pixels,
    }

    impl Render for TestTermRoot {
        fn render(&mut self, _: &mut Window, _: &mut Context<Self>) -> impl IntoElement {
            div().size_full().p(self.inset).children(self.term.clone())
        }
    }

    #[test]
    fn clicking_links_opens_the_browser_and_only_shift_selects_locally() {
        use gpui::{TestAppContext, VisualTestContext};

        let mut cx = TestAppContext::single();
        let (sender, mut receiver) = tokio::sync::mpsc::unbounded_channel();
        let term = cx.new(|cx| {
            TermView::new_remote(
                "link-test".into(),
                VTerm::new_with_clipboard(80, 24),
                sender,
                "monospace".into(),
                Theme::for_mode(Default::default()),
                false,
                cx,
            )
        });
        let handle = cx.add_window(|_, _| TestTermRoot {
            term: Some(term.clone()),
            inset: gpui::px(0.),
        });
        let mut visual = VisualTestContext::from_window(handle.into(), &cx);
        visual.simulate_resize(size(gpui::px(800.), gpui::px(400.)));
        visual.update(|window, cx| window.draw(cx).clear(cx));
        let (start, end) = visual.update(|_, cx| {
            let view = term.read(cx);
            view.vterm.feed(b"https://example.com/docs");
            let bounds = view.last_bounds.lock().unwrap().unwrap();
            let (width, height) = *view.cell_size.lock().unwrap();
            (
                bounds.origin + point(gpui::px(width * 2.5), gpui::px(height * 0.5)),
                bounds.origin + point(gpui::px(width * 10.5), gpui::px(height * 0.5)),
            )
        });
        visual.update(|window, cx| window.draw(cx).clear(cx));
        while receiver.try_recv().is_ok() {}

        // 普通拖动：交给终端（tmux 再决定给应用还是进 copy-mode），muxlane 不自己选。
        visual.simulate_mouse_down(start, MouseButton::Left, Default::default());
        visual.simulate_mouse_move(end, Some(MouseButton::Left), Default::default());
        visual.update(|window, cx| window.simulate_next_frame(cx));
        visual.simulate_mouse_up(end, MouseButton::Left, Default::default());
        assert_eq!(visual.opened_url(), None);
        visual.update(|_, cx| assert!(term.read(cx).vterm.selection_to_string().is_none()));
        let forwarded = std::iter::from_fn(|| receiver.try_recv().ok()).count();
        assert!(
            forwarded >= 3,
            "press/drag/release must reach the terminal, got {forwarded}"
        );

        // Shift 拖动：muxlane 本地划选（覆盖应用的鼠标跟踪）。
        let shift = gpui::Modifiers {
            shift: true,
            ..Default::default()
        };
        visual.update(|_, cx| cx.write_to_clipboard(ClipboardItem::new_string("old".into())));
        visual.simulate_mouse_down(start, MouseButton::Left, shift);
        visual.simulate_mouse_move(end, Some(MouseButton::Left), shift);
        // 下一帧前松开，复制也必须包含最后一次移动。
        visual.simulate_mouse_up(end, MouseButton::Left, shift);
        let selected = visual.update(|_, cx| term.read(cx).vterm.selection_to_string().unwrap());
        assert!(!selected.is_empty());
        let check_clipboards = |_: &mut Window, cx: &mut gpui::App| {
            assert_eq!(
                cx.read_from_clipboard().unwrap().text().as_ref(),
                Some(&selected)
            );
            #[cfg(any(target_os = "linux", target_os = "freebsd"))]
            assert_eq!(
                cx.read_from_primary().unwrap().text().as_ref(),
                Some(&selected)
            );
        };
        visual.update(check_clipboards);
        visual.simulate_click(start, shift);
        visual.update(check_clipboards);
        assert_eq!(visual.opened_url(), None);

        visual.simulate_click(start, Default::default());
        assert_eq!(
            visual.opened_url().as_deref(),
            Some("https://example.com/docs")
        );
        assert!(
            receiver.try_recv().is_err(),
            "link clicks must not reach the PTY"
        );
        visual.update(|_, cx| assert!(!term.read(cx).selecting));
    }

    #[test]
    fn already_focused_remote_terminal_sends_its_initial_size() {
        use gpui::{TestAppContext, VisualTestContext};

        let mut cx = TestAppContext::single();
        let (sender, mut receiver) = tokio::sync::mpsc::unbounded_channel();
        let term = cx.new(|cx| {
            TermView::new_remote(
                "initial-size".into(),
                VTerm::new_with_clipboard(120, 32),
                sender,
                "monospace".into(),
                Theme::for_mode(Default::default()),
                false,
                cx,
            )
        });
        let handle = cx.add_window(|_, _| TestTermRoot {
            term: None,
            inset: gpui::px(0.),
        });
        let mut visual = VisualTestContext::from_window(handle.into(), &cx);
        visual.simulate_resize(size(gpui::px(1000.), gpui::px(700.)));
        visual.update(|window, cx| {
            window.activate_window();
            window.focus(&term.read(cx).focus.clone(), cx);
            window.draw(cx).clear(cx);
        });
        handle
            .update(&mut cx, |root, _, cx| {
                root.term = Some(term.clone());
                cx.notify();
            })
            .unwrap();
        visual.update(|window, cx| window.draw(cx).clear(cx));
        cx.run_until_parked();
        cx.executor().advance_clock(PTY_RESIZE_DEBOUNCE * 4);
        cx.run_until_parked();
        let dims = visual.update(|_, cx| *term.read(cx).last_dims.lock().unwrap());
        assert!(
            matches!(receiver.try_recv(), Ok(RemoteTermCommand::Resize(c, r)) if (c, r) == dims)
        );
    }

    #[test]
    fn regaining_focus_resends_the_size_dropped_while_unfocused() {
        use gpui::{TestAppContext, VisualTestContext};

        let mut cx = TestAppContext::single();
        let (sender, mut receiver) = tokio::sync::mpsc::unbounded_channel();
        let term = cx.new(|cx| {
            TermView::new_remote(
                "resize-owner".into(),
                VTerm::new_with_clipboard(80, 24),
                sender,
                "monospace".into(),
                Theme::for_mode(Default::default()),
                false,
                cx,
            )
        });
        let handle = cx.add_window(|_, _| TestTermRoot {
            term: Some(term.clone()),
            inset: gpui::px(0.),
        });
        let mut visual = VisualTestContext::from_window(handle.into(), &cx);

        // 未聚焦时缩窗：本地网格跟着变，但 PTY 尺寸因不属主而丢弃。
        visual.simulate_resize(size(gpui::px(1000.), gpui::px(700.)));
        visual.update(|window, cx| window.draw(cx).clear(cx));
        cx.executor().advance_clock(PTY_RESIZE_DEBOUNCE * 4);
        cx.run_until_parked();
        visual.update(|window, cx| window.draw(cx).clear(cx));
        while receiver.try_recv().is_ok() {}
        cx.executor().advance_clock(PTY_RESIZE_DEBOUNCE * 4);
        cx.run_until_parked();
        assert!(
            receiver.try_recv().is_err(),
            "an unfocused terminal must not drive the shared PTY size"
        );

        // tmux accepts a CSI 18t reply as a resize even without a PTY resize.
        visual.update(|_, cx| term.read(cx).vterm.feed(b"\x1b[18t\x1b[14t\x1b[6n"));
        cx.run_until_parked();
        assert!(
            matches!(receiver.try_recv(), Ok(RemoteTermCommand::Input(bytes)) if bytes.ends_with(b"R"))
        );
        assert!(receiver.try_recv().is_err());

        // 拿到尺寸属主（聚焦）后必须补发当前尺寸，否则 tmux 停在旧尺寸。
        let focus = visual.update(|_, cx| term.read(cx).focus.clone());
        visual.update(|window, cx| {
            window.activate_window();
            window.focus(&focus, cx);
            window.draw(cx).clear(cx);
        });
        let dims = visual.update(|_, cx| *term.read(cx).last_dims.as_ref().lock().unwrap());
        visual.update(|window, cx| window.draw(cx).clear(cx));
        cx.executor().advance_clock(PTY_RESIZE_DEBOUNCE * 4);
        cx.run_until_parked();
        visual.update(|window, cx| window.draw(cx).clear(cx));
        let resized =
            std::iter::from_fn(|| receiver.try_recv().ok()).find_map(|command| match command {
                RemoteTermCommand::Resize(cols, rows) => Some((cols, rows)),
                _ => None,
            });
        assert_eq!(
            resized,
            Some(dims),
            "focus must resend the size that was dropped while unfocused (dims={dims:?})"
        );
    }

    #[test]
    fn click_right_after_focus_event_is_not_swallowed() {
        use gpui::{TestAppContext, VisualTestContext};

        let mut cx = TestAppContext::single();
        let (sender, mut receiver) = tokio::sync::mpsc::unbounded_channel();
        let term = cx.new(|cx| {
            TermView::new_remote(
                "click-race".into(),
                VTerm::new_with_clipboard(80, 24),
                sender,
                "monospace".into(),
                Theme::for_mode(Default::default()),
                false,
                cx,
            )
        });
        let handle = cx.add_window(|_, _| TestTermRoot {
            term: Some(term.clone()),
            inset: gpui::px(0.),
        });
        let mut visual = VisualTestContext::from_window(handle.into(), &cx);
        visual.simulate_resize(size(gpui::px(800.), gpui::px(400.)));
        visual.update(|window, cx| window.draw(cx).clear(cx));
        while receiver.try_recv().is_ok() {}

        // 每次焦点/激活事件都会触发 request_resize；点击若落在重绘前的那几毫秒里，
        // 旧实现把 last_dims 清零导致 grid_point 失效，点击被静默吞掉。
        term.update(&mut cx, |term, _cx| term.request_resize());
        let at = visual.update(|_, cx| {
            let view = term.read(cx);
            let bounds = view.last_bounds.lock().unwrap().unwrap();
            bounds.origin + point(gpui::px(30.), gpui::px(20.))
        });
        visual.simulate_click(at, Default::default());

        let forwarded = receiver.try_recv();
        assert!(
            forwarded.is_ok(),
            "click between request_resize and repaint must still reach the PTY"
        );
    }

    #[test]
    fn default_terminal_text_switches_to_light_on_dark_backgrounds() {
        let theme = Theme::for_mode(crate::theme::ThemeMode::Paper);
        assert_eq!(default_terminal_fg(theme, 0x20312aff), theme.bg0);
        assert_eq!(default_terminal_fg(theme, theme.bg0), theme.fg0);
    }

    #[test]
    fn inverse_default_cell_uses_terminal_foreground_as_background() {
        let theme = Theme::for_mode(crate::theme::ThemeMode::Paper);
        let vterm = VTerm::new(10, 2);
        vterm.feed(b"\x1b[7m \x1b[0m");
        let snapshot = vterm.render_snapshot();
        let style = &snapshot.rows[0].runs[0].style;

        assert_eq!(
            terminal_run_colors(theme, style.fg, style.bg, style.inverse),
            (theme.bg0, default_terminal_fg(theme, theme.bg0))
        );
        assert_eq!(
            terminal_run_colors(theme, muxlane_term::DEFAULT_COLOR, 0x20312aff, false).0,
            theme.bg0
        );
    }

    #[test]
    fn window_migration_refreshes_rendered_bounds_and_leaves_ime_state_alone() {
        use gpui::{AnyWindowHandle, TestAppContext, VisualTestContext};

        fn draw(cx: &mut TestAppContext, handle: AnyWindowHandle) {
            cx.update_window(handle, |_, window, cx| window.draw(cx).clear(cx))
                .unwrap();
            cx.update_window(handle, |_, window, cx| window.simulate_next_frame(cx))
                .unwrap();
            cx.run_until_parked();
        }

        let mut cx = TestAppContext::single();
        let (sender, _receiver) = tokio::sync::mpsc::unbounded_channel();
        let term = cx.new(|cx| {
            TermView::new_remote(
                "migration-test".into(),
                VTerm::new_with_clipboard(80, 24),
                sender,
                "monospace".into(),
                Theme::for_mode(Default::default()),
                false,
                cx,
            )
        });
        let a = cx.add_window(|_, _| TestTermRoot {
            term: Some(term.clone()),
            inset: gpui::px(0.),
        });
        let b = cx.add_window(|_, _| TestTermRoot {
            term: None,
            inset: gpui::px(40.),
        });
        for handle in [a.into(), b.into()] {
            VisualTestContext::from_window(handle, &cx)
                .simulate_resize(size(gpui::px(800.), gpui::px(600.)));
        }
        draw(&mut cx, a.into());
        let old_bounds = cx.update(|cx| {
            let view = term.read(cx);
            assert_eq!(view.bound_window, Some(a.window_id()));
            // A live preedit is platform-owned and must survive a window change untouched.
            *view.marked_text.lock().unwrap() = Some("preedit".into());
            view.last_bounds.lock().unwrap().unwrap()
        });
        draw(&mut cx, a.into());
        cx.update(|cx| {
            assert_eq!(
                term.read(cx).marked_text.lock().unwrap().as_deref(),
                Some("preedit")
            );
        });

        a.update(&mut cx, |root, _, cx| {
            root.term = None;
            cx.notify();
        })
        .unwrap();
        draw(&mut cx, a.into());
        b.update(&mut cx, |root, _, cx| {
            root.term = Some(term.clone());
            cx.notify();
        })
        .unwrap();
        draw(&mut cx, b.into());
        cx.update(|cx| {
            let view = term.read(cx);
            assert_eq!(
                view.marked_text.lock().unwrap().as_deref(),
                Some("preedit"),
                "IME preedit must not be cleared by the app"
            );
            assert_eq!(view.bound_window, Some(b.window_id()));
            let bounds = view.last_bounds.lock().unwrap().unwrap();
            // GPUI 布局经过 scale_factor 换算，比较 f32 会差到 ulp 量级；用容差而不是精确相等。
            let close =
                |a: gpui::Pixels, b: gpui::Pixels| (f32::from(a) - f32::from(b)).abs() < 0.01;
            let expected_origin = old_bounds.origin + point(gpui::px(40.), gpui::px(40.));
            let expected_size = old_bounds.size - size(gpui::px(80.), gpui::px(80.));
            assert!(
                close(bounds.origin.x, expected_origin.x)
                    && close(bounds.origin.y, expected_origin.y),
                "origin {:?} != {:?}",
                bounds.origin,
                expected_origin
            );
            assert!(
                close(bounds.size.width, expected_size.width)
                    && close(bounds.size.height, expected_size.height),
                "size {:?} != {:?}",
                bounds.size,
                expected_size
            );
            assert!(bounds.size.width > gpui::px(0.));
            assert!(bounds.size.height > gpui::px(0.));
        });
    }

    #[test]
    fn ui_scale_invalidates_cached_terminal_geometry() {
        let mut dims = (80, 24);
        let mut bounds = Some(Bounds {
            origin: point(gpui::px(1.0), gpui::px(2.0)),
            size: size(gpui::px(3.0), gpui::px(4.0)),
        });

        invalidate_cached_geometry(&mut dims, &mut bounds);

        assert_eq!(dims, (0, 0));
        assert!(bounds.is_none());
    }

    #[test]
    fn resize_refreshes_snapshot_dimensions_before_paint() {
        let vterm = VTerm::new(8, 2);
        let mut snapshot = vterm.render_snapshot();
        assert_eq!(snapshot.lines, 2);

        vterm.resize(8, 5);
        refresh_snapshot_after_resize(&vterm, &mut snapshot);

        assert_eq!(snapshot.cols, 8);
        assert_eq!(snapshot.lines, 5);
        assert_eq!(snapshot.rows.len(), 5);
    }
    #[test]
    fn inner_extent_scales_physical_bounds_once() {
        for scale in [1.0, 1.5, 2.0] {
            let (width, height) =
                inner_extent(100.0 * scale, 80.0 * scale, 12.0 * scale, 8.0 * scale);
            assert!((width - 76.0 * scale).abs() < f32::EPSILON);
            assert!((height - 64.0 * scale).abs() < f32::EPSILON);
        }
    }

    #[test]
    fn osc52_clipboard_is_opt_in_and_size_limited() {
        assert!(!osc52_clipboard_allowed(false, "copy me"));
        assert!(osc52_clipboard_allowed(true, "copy me"));
        assert!(!osc52_clipboard_allowed(
            true,
            &"x".repeat(MAX_OSC52_CLIPBOARD_BYTES + 1)
        ));
    }

    #[test]
    fn paste_image_paths_use_format_extensions_and_unique_names() {
        let png = paste_image_path(ImageFormat::Png);
        let jpeg = paste_image_path(ImageFormat::Jpeg);
        let webp = paste_image_path(ImageFormat::Webp);
        assert!(png.to_string_lossy().ends_with(".png"));
        assert!(jpeg.to_string_lossy().ends_with(".jpg"));
        assert!(webp.to_string_lossy().ends_with(".webp"));
        assert_ne!(png, jpeg);
        assert_ne!(png, paste_image_path(ImageFormat::Png));
    }

    #[test]
    fn terminal_preedit_is_not_committed_until_final_text() {
        let marked = std::sync::Mutex::new(None);
        set_terminal_preedit(&marked, "n");
        set_terminal_preedit(&marked, "ni");
        assert_eq!(marked.lock().unwrap().as_deref(), Some("ni"));
        assert_eq!(commit_terminal_text(&marked, "你"), "你".as_bytes());
        assert!(marked.lock().unwrap().is_none());
        set_terminal_preedit(&marked, "好");
        assert_eq!(take_terminal_preedit(&marked).as_deref(), Some("好"));
    }

    #[test]
    fn wheel_reports_use_terminal_mouse_protocol() {
        assert_eq!(
            wheel_report(true, 4, 2, true, false, false, false),
            b"\x1b[<64;5;3M"
        );
        assert_eq!(
            wheel_report(false, 0, 0, false, false, false, false),
            vec![0x1b, b'[', b'M', 97, 33, 33]
        );
    }

    #[test]
    fn scrollbar_geometry_tracks_display_offset() {
        let bottom = scrollbar_geom(200.0, 25, 75, 0).unwrap();
        assert_eq!(bottom.thumb_height, 50.0);
        assert_eq!(bottom.thumb_top, 150.0);

        let middle = scrollbar_geom(200.0, 25, 75, 38).unwrap();
        assert!((middle.thumb_top - 74.0).abs() < 0.01);

        let top = scrollbar_geom(200.0, 25, 75, 75).unwrap();
        assert_eq!(top.thumb_top, 0.0);
        assert!(scrollbar_geom(200.0, 25, 0, 0).is_none());
    }

    #[test]
    fn scrollbar_thumb_has_minimum_height_and_drag_clamps() {
        let geometry = scrollbar_geom(100.0, 10, 990, 0).unwrap();
        assert_eq!(geometry.thumb_height, MIN_SCROLLBAR_THUMB);
        assert_eq!(scrollbar_drag_offset(geometry, -20.0, 12.0, 990, 0), 990);
        assert_eq!(scrollbar_drag_offset(geometry, 120.0, 12.0, 990, 0), 0);
        assert_eq!(scrollbar_drag_offset(geometry, 50.0, 12.0, 990, 0), 495);

        let immovable = scrollbar_geom(20.0, 10, 10, 7).unwrap();
        assert_eq!(scrollbar_drag_offset(immovable, 10.0, 10.0, 10, 7), 7);
    }

    #[test]
    fn mouse_reports_encode_press_release_and_motion() {
        assert_eq!(
            mouse_report(0, 1, 2, true, true, false, false, false, false),
            b"\x1b[<0;2;3M"
        );
        assert_eq!(
            mouse_report(0, 1, 2, true, false, false, false, false, false),
            b"\x1b[<0;2;3m"
        );
        assert_eq!(
            mouse_report(0, 1, 2, false, true, false, false, false, true),
            vec![0x1b, b'[', b'M', 64, 34, 35]
        );
        assert_eq!(
            mouse_report(0, 1, 2, false, true, false, false, false, false),
            vec![0x1b, b'[', b'M', 32, 34, 35]
        );
        assert_eq!(
            mouse_report(0, 1, 2, false, false, false, false, false, false),
            vec![0x1b, b'[', b'M', 35, 34, 35]
        );
        // Hover (no button) motion uses button 3 + the motion bit.
        assert_eq!(
            mouse_report(3, 1, 2, true, true, false, false, false, true),
            b"\x1b[<35;2;3M"
        );
    }

    #[test]
    fn repeated_click_reports_include_press_release_pairs() {
        let first = mouse_report(0, 3, 1, false, true, false, false, false, false);
        let release = mouse_report(0, 3, 1, false, false, false, false, false, false);
        let second = mouse_report(0, 3, 1, false, true, false, false, false, false);
        let mut double = first.clone();
        double.extend_from_slice(&release);
        double.extend_from_slice(&second);
        assert_eq!(double.len(), first.len() * 3);
        assert_eq!(&double[..first.len()], first.as_slice());
        assert_eq!(&double[first.len()..first.len() * 2], release.as_slice());
    }
}
