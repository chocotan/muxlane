//! muxlane wire 协议 v1：newline-JSON 帧
use crate::model::{AgentId, AgentStatus, ProjectId};
use crate::{Error, Result};
use base64::Engine;
use serde::{Deserialize, Serialize};
use serde_json::Value;

// 单个 JSON 帧上限。旧值 1 MiB 太容易被单个聊天历史/终端快照/巨量输出撑破，
// 而一帧超限会拖死整条连接（客户端只会看到连接断开）。8 MiB 能盖住 4 MiB 回放缓冲
// 的 base64 峰值，同时不至于让单连接缓冲区失控。
pub const MAX_FRAME: usize = 8 * 1024 * 1024;
/// Raw PTY bytes per replay event. Base64 and JSON overhead remain below MAX_FRAME.
pub const TERM_REPLAY_CHUNK_SIZE: usize = 256 * 1024;
pub const PROTOCOL_VERSION: u32 = 2;

/// base64 编解码快捷方式（wire 协议用）
pub fn b64_encode(data: &[u8]) -> String {
    base64::engine::general_purpose::STANDARD.encode(data)
}

pub fn b64_decode(s: &str) -> std::result::Result<Vec<u8>, base64::DecodeError> {
    base64::engine::general_purpose::STANDARD.decode(s)
}

/// 从原始字节流提取 OSC 标题（终端标题变化序列 `ESC ]0;title BEL`）
pub fn extract_osc_title(buf: &[u8]) -> Option<String> {
    const OSC_START: &[u8] = b"\x1b]";
    const BEL: u8 = 0x07;
    const ST: &[u8] = b"\x1b\\";
    let mut rest = buf;
    let mut last = None;
    while let Some(i) = find(rest, OSC_START) {
        let after = &rest[i + OSC_START.len()..];
        let Some(semi) = after.iter().position(|&b| b == b';') else {
            break;
        };
        let valid = matches!(after.first(), Some(b'0' | b'2'));
        let end_bel = after.iter().position(|&b| b == BEL);
        let end_st = find(after, ST);
        let Some(end) = (match (end_bel, end_st) {
            (Some(a), Some(b)) => Some(a.min(b)),
            (Some(a), None) => Some(a),
            (None, Some(b)) => Some(b),
            (None, None) => None,
        }) else {
            break;
        };
        if valid && semi < end {
            last = Some(String::from_utf8_lossy(&after[semi + 1..end]).into_owned());
        }
        let terminator_len = if end_bel == Some(end) { 1 } else { ST.len() };
        rest = &after[(end + terminator_len).min(after.len())..];
    }
    last
}

fn find(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || haystack.len() < needle.len() {
        return None;
    }
    haystack.windows(needle.len()).position(|w| w == needle)
}

/// 去除 ANSI 转义序列（粗略），返回纯文本行（屏幕检测用）
pub fn strip_ansi(buf: &[u8]) -> Vec<String> {
    let text = String::from_utf8_lossy(buf);
    let mut out = String::with_capacity(text.len());
    let mut chars = text.chars().peekable();
    while let Some(c) = chars.next() {
        if c == '\x1b' {
            if chars.peek() == Some(&'[') {
                chars.next();
                for c2 in chars.by_ref() {
                    if c2.is_ascii_alphabetic() {
                        break;
                    }
                }
            } else if chars.peek() == Some(&'(') || chars.peek() == Some(&')') {
                // ISO-2022 字符集切换，例如 \x1b(B；跳过 ESC + 括号 + 一个字符。
                chars.next();
                chars.next();
            } else if chars.peek() == Some(&']') {
                chars.next();
                // OSC: 直到 BEL 或 ESC \\
                while let Some(&c2) = chars.peek() {
                    if c2 == '\x07' {
                        chars.next();
                        break;
                    }
                    if c2 == '\x1b' {
                        chars.next();
                        chars.next();
                        break;
                    }
                    chars.next();
                }
            }
            continue;
        }
        out.push(c);
    }
    out.lines()
        .map(|l| l.trim_end().to_string())
        .filter(|l| !l.trim().is_empty())
        .collect()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Request {
    pub id: u64,
    pub method: String,
    #[serde(default)]
    pub params: Value,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Response {
    pub id: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub result: Option<Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<RpcError>,
}

impl Response {
    pub fn ok(id: u64, result: Value) -> Self {
        Response {
            id,
            result: Some(result),
            error: None,
        }
    }
    pub fn err(id: u64, code: &str, message: impl Into<String>) -> Self {
        Response {
            id,
            result: None,
            error: Some(RpcError {
                code: code.into(),
                message: message.into(),
                method: None,
            }),
        }
    }

    pub fn method_not_found(id: u64, method: &str) -> Self {
        Response {
            id,
            result: None,
            error: Some(RpcError {
                code: "unknown_method".into(),
                message: format!("unknown method: {method}"),
                method: Some(method.into()),
            }),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RpcError {
    pub code: String,
    pub message: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub method: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct EventMsg {
    pub event: String,
    pub params: Value,
}

impl EventMsg {
    pub fn new(event: &str, params: Value) -> Self {
        EventMsg {
            event: event.into(),
            params,
        }
    }
}

/// 稳定的 RPC 错误码。客户端可据此分支处理，不能依赖错误文案。
pub mod error_codes {
    pub const PATH_NOT_FOUND: &str = "path_not_found";
    pub const NOT_A_DIRECTORY: &str = "not_a_directory";
    pub const CREATE_DIRECTORY_FAILED: &str = "create_directory_failed";
    pub const INVALID_PATH: &str = "invalid_path";
    pub const PERSISTENCE_FAILED: &str = "persistence_failed";
    pub const WORKTREE_FAILED: &str = "worktree_failed";
}

/// 事件名常量
pub mod events {
    pub const STATE_CHANGED: &str = "state.changed";
    pub const AGENT_STATUS: &str = "agent.status_changed";
    pub const TERM_DATA: &str = "term.data";
    pub const TERM_RESYNC: &str = "term.resync";
    pub const TERM_REPLAY_CHUNK: &str = "term.replay_chunk";
    pub const TERM_EXIT: &str = "term.exit";
    pub const CHAT_DELTA: &str = "chat.delta";
    pub const CHAT_APPROVAL: &str = "chat.approval";
    pub const BOT_UPDATED: &str = "bot.updated";
    pub const BOT_RUN_UPDATED: &str = "bot.run_updated";
}

/// 特性名常量
pub mod features {
    pub const PROJECT_ADD: &str = "project.add";
    pub const PROJECT_CREATE: &str = "project.create_missing";
    pub const AGENT_SPAWN: &str = "agent.spawn";
    pub const AGENT_RENAME: &str = "agent.rename";
    pub const TERM_INPUT: &str = "term.input";
    pub const TERM_RESIZE: &str = "term.resize";
    /// 远端支持 agent.mark_seen：已读状态真正写回服务端（Done/Failed→Idle），
    /// 与本地终端同一语义，不依赖客户端会话内存。旧版本远端不会广播此特性，
    /// 客户端应在调用前先检查 supports()。
    pub const AGENT_MARK_SEEN: &str = "agent.mark_seen";
    /// Client asks the server to stream large terminal replays as bounded events.
    pub const TERM_REPLAY_CHUNKS: &str = "term.replay_chunks";
    /// Server can send only the runs that changed (keyframe + patches).
    pub const TERM_DIFF: &str = "term.diff";
    pub const PAIR: &str = "pair.begin";
    pub const PRESET_LIST: &str = "preset.list";
    pub const CHAT_TIMELINE: &str = "chat.timeline";
    pub const CHAT_SEND: &str = "chat.send";
    pub const CHAT_APPROVAL: &str = "chat.approval";
    pub const E2EE: &str = "e2ee";
    pub const BOTS: &str = "bots";
    pub const WORKTREE: &str = "worktree";
}
/// 方法名常量
pub mod methods {
    pub const STATE_LIST: &str = "state.list";
    pub const SYSTEM_HELLO: &str = "system.hello";
    pub const TERM_SUBSCRIBE: &str = "term.subscribe";
    pub const TERM_UNSUBSCRIBE: &str = "term.unsubscribe";
    pub const TERM_INPUT: &str = "term.input";
    pub const TERM_RESIZE: &str = "term.resize";
    pub const EVENTS_SUBSCRIBE: &str = "events.subscribe";
    pub const AGENT_REPORT: &str = "agent.report";
    pub const AGENT_SPAWN: &str = "agent.spawn";
    pub const AGENT_DELETE: &str = "agent.delete";
    pub const AGENT_RENAME: &str = "agent.rename";
    pub const AGENT_MARK_SEEN: &str = "agent.mark_seen";
    pub const PROJECT_ADD: &str = "project.add";
    pub const PROJECT_DELETE: &str = "project.delete";
    pub const PAIR_BEGIN: &str = "pair.begin";
    pub const E2EE_UPGRADE: &str = "e2ee.upgrade";
    pub const PRESET_LIST: &str = "preset.list";
    pub const WORKTREE_LIST: &str = "worktree.list";
    pub const CHAT_SPAWN: &str = "chat.spawn";
    pub const CHAT_LIST: &str = "chat.list";
    pub const CHAT_HISTORY: &str = "chat.history";
    pub const CHAT_SUBSCRIBE: &str = "chat.subscribe";
    pub const CHAT_UNSUBSCRIBE: &str = "chat.unsubscribe";
    pub const CHAT_SEND: &str = "chat.send";
    pub const CHAT_ABORT: &str = "chat.abort";
    pub const CHAT_QUEUE_DELETE: &str = "chat.queue.delete";
    pub const CHAT_APPROVE: &str = "chat.approve";
    pub const CHAT_CONFIGURE: &str = "chat.configure";
    pub const CHAT_SWITCH_MODE: &str = "chat.switch_mode";
    pub const BOT_LIST: &str = "bot.list";
    pub const BOT_SAVE: &str = "bot.save";
    pub const BOT_DELETE: &str = "bot.delete";
    pub const BOT_TRIGGER: &str = "bot.trigger";
    pub const BOT_RUNS: &str = "bot.runs";
}

// ── 方法参数/结果 ─────────────────────────────

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HelloResult {
    pub version: String,
    pub protocol: u32,
    pub features: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub lan_ws_url: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TermSubscribeParams {
    pub agent: AgentId,
    /// New clients opt in; old clients keep the single-frame response behavior.
    #[serde(default)]
    pub accept_replay_chunks: bool,
    /// Replay/resync payloads (chunks and legacy replay_b64) are gzip-compressed.
    /// Old servers ignore this and send plain bytes; clients must handle both.
    #[serde(default)]
    pub accept_replay_gzip: bool,
    /// Live term.data payloads are also gzip-compressed. Old servers ignore this.
    #[serde(default)]
    pub accept_data_gzip: bool,
    /// Live term.data is one raw-deflate stream. Repeated screen redraws stay small.
    #[serde(default)]
    pub accept_data_stream: bool,
    /// Opt in to keyframe + patch frames instead of every raw repaint.
    #[serde(default)]
    pub accept_term_diff: bool,
}

/// gzip 压缩 replay 字节（flate2 已在 workspace 依赖里；TUI 输出典型压缩比 5-10×）。
pub fn gzip_encode(data: &[u8]) -> Vec<u8> {
    use std::io::Write;
    let mut encoder = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::fast());
    let _ = encoder.write_all(data);
    encoder.finish().unwrap_or_else(|_| Vec::new())
}

/// Raw deflate stream shared by every live frame of one subscription.
pub struct DataStreamEncoder {
    encoder: flate2::write::DeflateEncoder<Vec<u8>>,
}

impl DataStreamEncoder {
    pub fn new() -> Self {
        Self {
            encoder: flate2::write::DeflateEncoder::new(Vec::new(), flate2::Compression::fast()),
        }
    }

    /// Compress one batch and return only the new bytes, prefixed by a stream marker.
    pub fn push(&mut self, data: &[u8]) -> Option<Vec<u8>> {
        use std::io::Write;
        let start = self.encoder.get_ref().len();
        self.encoder.write_all(data).ok()?;
        std::io::Write::flush(&mut self.encoder).ok()?;
        let mut payload = vec![0];
        let sink = self.encoder.get_mut();
        payload.extend_from_slice(&sink[start..]);
        // The dictionary lives in the compressor, so the emitted bytes can go.
        // Keeping them would grow the buffer for the whole subscription.
        sink.clear();
        Some(payload)
    }

    /// Emitted bytes still held by the sink; a memory bound check.
    pub fn buffered_len(&self) -> usize {
        self.encoder.get_ref().len()
    }
}

impl Default for DataStreamEncoder {
    fn default() -> Self {
        Self::new()
    }
}

/// Decodes the frames `DataStreamEncoder` produces. One instance per subscription.
pub struct DataStreamDecoder {
    decoder: flate2::Decompress,
}

impl DataStreamDecoder {
    pub fn new() -> Self {
        Self {
            decoder: flate2::Decompress::new(false),
        }
    }

    /// Plain bytes carried by one frame. Frames vary from 1 byte to thousands of
    /// times their size, so keep consuming input until it is drained.
    pub fn push(&mut self, frame: &[u8]) -> Option<Vec<u8>> {
        let mut out = Vec::new();
        let mut input = frame;
        let mut chunk = vec![0u8; 16 * 1024];
        loop {
            let before_in = self.decoder.total_in();
            let before_out = self.decoder.total_out();
            let status = self
                .decoder
                .decompress(input, &mut chunk, flate2::FlushDecompress::Sync)
                .ok()?;
            let used = (self.decoder.total_in() - before_in) as usize;
            let made = (self.decoder.total_out() - before_out) as usize;
            out.extend_from_slice(&chunk[..made]);
            input = &input[used..];
            let drained = input.is_empty() && made < chunk.len();
            if drained || (used == 0 && made == 0) {
                return Some(out);
            }
            if status == flate2::Status::StreamEnd {
                return Some(out);
            }
        }
    }
}

impl Default for DataStreamDecoder {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod data_stream_tests {
    use super::{DataStreamDecoder, DataStreamEncoder};

    /// One frame can decode to far more than its own size; a fixed output buffer
    /// silently truncated such frames and the terminal showed garbage.
    #[test]
    fn a_highly_compressed_frame_round_trips_exactly() {
        let line = b"/tmp/muxlane-paste-image_01M5K83FSNB2E2JK44SZ4XJ6PE.png\n";
        let burst: Vec<u8> = line
            .iter()
            .copied()
            .cycle()
            .take(line.len() * 8000)
            .collect();
        let mut encoder = DataStreamEncoder::new();
        let mut decoder = DataStreamDecoder::new();
        let payload = encoder.push(&burst).unwrap();
        assert_eq!(payload[0], 0);
        assert!(payload.len() * 100 < burst.len(), "burst must be extreme");
        assert_eq!(decoder.push(&payload[1..]).unwrap(), burst);
    }

    #[test]
    fn repeated_frames_shrink_and_each_one_decodes() {
        let frame = b"\x1b[2J\x1b[Hstatus: compiling the same screen again\n";
        let mut encoder = DataStreamEncoder::new();
        let mut decoder = DataStreamDecoder::new();
        let mut first = 0;
        for index in 0..8 {
            let payload = encoder.push(frame).unwrap();
            assert_eq!(payload[0], 0);
            assert_eq!(decoder.push(&payload[1..]).unwrap(), frame);
            if index == 0 {
                first = payload.len();
            } else {
                assert!(
                    payload.len() < first,
                    "repeat {index}: {} >= {first}",
                    payload.len()
                );
            }
        }
    }

    #[test]
    fn encoder_does_not_keep_emitted_bytes() {
        let mut encoder = DataStreamEncoder::new();
        for _ in 0..200 {
            encoder.push(&[b'x'; 4096]).unwrap();
        }
        assert!(
            encoder.buffered_len() < 64 * 1024,
            "{}",
            encoder.buffered_len()
        );
    }
}

/// 解压 replay 字节；输入不是 gzip 时原样返回（老服务端回退路径）。
pub fn gzip_decode(data: &[u8]) -> Vec<u8> {
    if data.len() >= 2 && data[0] == 0x1f && data[1] == 0x8b {
        use std::io::Read;
        let mut decoder = flate2::read::GzDecoder::new(data);
        let mut out = Vec::new();
        if decoder.read_to_end(&mut out).is_ok() {
            return out;
        }
    }
    data.to_vec()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TermSubscribeResult {
    pub sub_id: String,
    /// base64 的回放快照（历史字节，客户端喂入 Term 快进）
    pub replay_b64: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TermInputParams {
    pub agent: AgentId,
    pub data_b64: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TermResizeParams {
    pub agent: AgentId,
    pub cols: u16,
    pub rows: u16,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TermDataEvent {
    pub agent: AgentId,
    /// base64 PTY 字节增量
    pub data_b64: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TermResyncEvent {
    pub agent: AgentId,
    pub replay_b64: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TermReplayChunkEvent {
    pub agent: AgentId,
    pub sub_id: String,
    /// Increments for each replay/resync. Chunk zero starts a fresh terminal image.
    pub replay_id: u64,
    pub chunk_index: u32,
    pub data_b64: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AgentStatusEvent {
    pub agent: AgentId,
    /// Identity at emission time; older peers may omit it.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub agent_type: Option<crate::model::AgentType>,
    pub from: AgentStatus,
    pub to: AgentStatus,
    #[serde(default)]
    pub message: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AgentDeleteParams {
    pub agent: AgentId,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AgentRenameParams {
    pub agent: AgentId,
    pub title: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AgentMarkSeenParams {
    pub agent: AgentId,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AgentSpawnParams {
    pub project: ProjectId,
    #[serde(default)]
    pub agent_type: Option<crate::model::AgentType>,
    #[serde(default)]
    pub program: Option<String>,
    #[serde(default)]
    pub args: Option<Vec<String>>,
    #[serde(default)]
    pub env: Option<Vec<(String, String)>>,
    #[serde(default)]
    pub preset_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub worktree: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProjectAddParams {
    pub path: String,
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub create_if_missing: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProjectDeleteParams {
    pub project: ProjectId,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeleteScopeResult {
    pub destroyed_agents: Vec<AgentId>,
    #[serde(default)]
    pub failed_agents: Vec<AgentId>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct AgentReportParams {
    pub token: String,
    pub agent: AgentId,
    /// "done" | "failed" | "error" | "blocked" | "working" | "idle" | "meta" | "preview"
    pub event: String,
    #[serde(default)]
    pub message: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session_file: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub model: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub streaming_preview: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TermExitEvent {
    pub agent: AgentId,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairBeginParams {
    #[serde(default)]
    pub host_id: Option<String>,
    #[serde(default)]
    pub token: Option<String>,
    #[serde(default)]
    pub device: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairBeginResult {
    pub token: String,
    pub machine: crate::model::MachineInfo,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub lan_ws_url: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PresetListParams {
    pub project: ProjectId,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WorktreeListParams {
    pub project: ProjectId,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct WorktreeInfo {
    pub path: std::path::PathBuf,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub branch: Option<String>,
    pub name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub head: Option<String>,
    #[serde(default)]
    pub is_main: bool,
    #[serde(default)]
    pub managed: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default, PartialEq, Eq)]
pub struct WorktreeListResult {
    #[serde(default)]
    pub is_git_repo: bool,
    #[serde(default)]
    pub worktrees: Vec<WorktreeInfo>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatSpawnParams {
    pub project: ProjectId,
    #[serde(default)]
    pub agent_type: Option<crate::model::AgentType>,
    #[serde(default)]
    pub program: Option<String>,
    #[serde(default)]
    pub args: Option<Vec<String>>,
    #[serde(default)]
    pub env: Option<Vec<(String, String)>>,
    #[serde(default)]
    pub preset_name: Option<String>,
    #[serde(default)]
    pub driver: Option<crate::chat::ChatDriverKind>,
    #[serde(default)]
    pub provider_session: Option<String>,
    #[serde(default)]
    pub initial_prompt: Option<String>,
    #[serde(default)]
    pub model: Option<String>,
    #[serde(default)]
    pub thinking_level: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub worktree: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatSessionSummary {
    pub agent: AgentId,
    pub meta: crate::chat::ChatSessionMeta,
    #[serde(default)]
    pub pending_approvals: usize,
    pub seq: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ChatListResult {
    #[serde(default)]
    pub sessions: Vec<ChatSessionSummary>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatHistoryParams {
    pub agent: AgentId,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatHistoryResult {
    pub agent: AgentId,
    pub seq: u64,
    pub meta: crate::chat::ChatSessionMeta,
    #[serde(default)]
    pub entries: Vec<crate::chat::TimelineEntry>,
    #[serde(default)]
    pub pending_approvals: Vec<crate::chat::PendingApproval>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatSubscribeParams {
    pub agent: AgentId,
    #[serde(default)]
    pub from_seq: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatSubscribeResult {
    pub sub_id: String,
    pub history: ChatHistoryResult,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatUnsubscribeParams {
    pub sub_id: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatSendParams {
    pub agent: AgentId,
    pub text: String,
    #[serde(default)]
    pub attachments: Vec<crate::chat::ChatAttachment>,
    #[serde(default)]
    pub streaming_behavior: Option<crate::chat::StreamingBehavior>,
    #[serde(default)]
    pub client_msg_id: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatAbortParams {
    pub agent: AgentId,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatQueueDeleteParams {
    pub agent: AgentId,
    #[serde(default)]
    pub message_id: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatApproveParams {
    pub agent: AgentId,
    pub approval_id: String,
    pub reply: crate::chat::ApprovalReply,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatConfigureParams {
    pub agent: AgentId,
    #[serde(default)]
    pub provider: Option<String>,
    #[serde(default)]
    pub model_id: Option<String>,
    #[serde(default)]
    pub thinking_level: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatSwitchModeParams {
    pub agent: AgentId,
    pub target: crate::chat::SessionDriverMode,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct E2eeUpgradeParams {
    pub client_pubkey_b64: String,
    pub client_nonce_b64: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct E2eeUpgradeResult {
    pub server_pubkey_b64: String,
    pub server_nonce_b64: String,
    pub cipher: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatApprovalNoticeEvent {
    pub agent: AgentId,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub approval: Option<crate::chat::PendingApproval>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub resolved_id: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BotListResult {
    pub bots: Vec<crate::bot::BotDefinition>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BotSaveParams {
    pub bot: crate::bot::BotDefinition,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BotDeleteParams {
    pub bot_id: crate::bot::BotId,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BotTriggerParams {
    pub bot_id: crate::bot::BotId,
    #[serde(default)]
    pub source: Option<String>,
    #[serde(default)]
    pub payload: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BotRunsParams {
    #[serde(default)]
    pub bot_id: Option<crate::bot::BotId>,
    #[serde(default)]
    pub limit: Option<usize>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BotRunsResult {
    pub runs: Vec<crate::bot::BotRunRecord>,
}

// ── newline-JSON 帧编解码 ─────────────────────

/// 从 AsyncBufRead 读一行 JSON 帧。
pub async fn read_frame<R>(reader: &mut R) -> Result<Value>
where
    R: tokio::io::AsyncBufRead + Unpin,
{
    use tokio::io::{AsyncBufReadExt, AsyncReadExt};
    let mut line = Vec::with_capacity(256);
    let read = reader
        .take((MAX_FRAME + 2) as u64)
        .read_until(b'\n', &mut line)
        .await?;
    if read == 0 {
        return Err(Error::Eof);
    }
    let terminated = line.last() == Some(&b'\n');
    if terminated {
        line.pop();
    }
    if line.len() > MAX_FRAME {
        return Err(Error::FrameTooLarge {
            size: line.len(),
            max: MAX_FRAME,
        });
    }
    if !terminated {
        return Err(Error::Eof);
    }
    if line.is_empty() {
        // 空行跳过由 caller 处理；这里视为协议错误
        return Err(Error::Json(serde_json::Error::io(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "empty frame",
        ))));
    }
    Ok(serde_json::from_slice(&line)?)
}

/// 写一行 JSON 帧（自动追加 \n）
pub async fn write_frame<W>(writer: &mut W, value: &impl Serialize) -> Result<()>
where
    W: tokio::io::AsyncWrite + Unpin,
{
    use tokio::io::AsyncWriteExt;
    let mut buf = serde_json::to_vec(value)?;
    if buf.len() > MAX_FRAME {
        return Err(Error::FrameTooLarge {
            size: buf.len(),
            max: MAX_FRAME,
        });
    }
    buf.push(b'\n');
    writer.write_all(&buf).await?;
    writer.flush().await?;
    Ok(())
}

/// 同步版本（供 hook 脚本协议测试等）
pub fn encode_line(value: &impl Serialize) -> Result<Vec<u8>> {
    let mut buf = serde_json::to_vec(value)?;
    buf.push(b'\n');
    Ok(buf)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::Snapshot;

    #[test]
    fn project_add_defaults_create_if_missing_to_false() {
        let params: ProjectAddParams =
            serde_json::from_value(serde_json::json!({"path": "/tmp/project"})).unwrap();
        assert!(!params.create_if_missing);
    }

    #[test]
    fn pair_begin_accepts_host_or_token() {
        let by_host: PairBeginParams =
            serde_json::from_value(serde_json::json!({"host_id": "machine_a", "device": "d1"}))
                .unwrap();
        assert_eq!(by_host.host_id.as_deref(), Some("machine_a"));
        assert!(by_host.token.is_none());
        let by_token: PairBeginParams =
            serde_json::from_value(serde_json::json!({"token": "v1:1:x", "device": "d1"})).unwrap();
        assert_eq!(by_token.token.as_deref(), Some("v1:1:x"));
    }

    #[test]
    fn osc_title_extraction() {
        let data = b"\x1b]0;my title\x07some output\x1b]2;second\x1b\\more";
        assert_eq!(extract_osc_title(data).as_deref(), Some("second"));
    }

    #[test]
    fn strip_ansi_basic() {
        let data =
            b"\x1b[31mHello\x1b[0m world\r\n\x1b(B$ \r\n\x1b]0;title\x07\x1b[1;32mnext line\x1b[0m";
        let lines = strip_ansi(data);
        assert_eq!(lines, vec!["Hello world", "$", "next line"]);
    }

    #[test]
    fn b64_roundtrip() {
        let s = b"hello \xe4\xbd\xa0\xe5\xa5\xbd";
        assert_eq!(b64_decode(&b64_encode(s)).unwrap(), s);
    }
    #[tokio::test]
    async fn frame_roundtrip() {
        let mut cursor =
            tokio::io::BufReader::new(std::io::Cursor::new(b"{\"a\":1}\n{\"b\":[2,3]}\n".to_vec()));
        let v1 = read_frame(&mut cursor).await.unwrap();
        assert_eq!(v1["a"], 1);
        let v2 = read_frame(&mut cursor).await.unwrap();
        assert_eq!(v2["b"][1], 3);
        let eof = read_frame(&mut cursor).await;
        assert!(matches!(eof, Err(Error::Eof)));
    }

    #[tokio::test]
    async fn request_response_roundtrip() {
        let req = Request {
            id: 7,
            method: methods::STATE_LIST.into(),
            params: Value::Null,
        };
        let mut buf = Vec::new();
        {
            let mut w = tokio::io::BufWriter::new(&mut buf);
            write_frame(&mut w, &req).await.unwrap();
        }
        let mut r = tokio::io::BufReader::new(std::io::Cursor::new(buf));
        let v = read_frame(&mut r).await.unwrap();
        let back: Request = serde_json::from_value(v).unwrap();
        assert_eq!(back.id, 7);
        assert_eq!(back.method, "state.list");
    }

    #[tokio::test]
    async fn snapshot_in_response() {
        let snap = Snapshot::default();
        let resp = Response::ok(1, serde_json::to_value(&snap).unwrap());
        let line = encode_line(&resp).unwrap();
        let mut r = tokio::io::BufReader::new(std::io::Cursor::new(line));
        let v = read_frame(&mut r).await.unwrap();
        let back: Response = serde_json::from_value(v).unwrap();
        let snap2: Snapshot = serde_json::from_value(back.result.unwrap()).unwrap();
        assert_eq!(snap2, Snapshot::default());
    }

    #[tokio::test]
    async fn oversized_write_rejected() {
        let mut output = Vec::new();
        let error = write_frame(&mut output, &"x".repeat(MAX_FRAME))
            .await
            .unwrap_err();
        assert!(matches!(
            error,
            Error::FrameTooLarge { size, max } if size > max && max == MAX_FRAME
        ));
    }

    #[tokio::test]
    async fn oversized_frame_rejected() {
        let big = "x".repeat(MAX_FRAME + 10);
        let data = format!("\"{}\"\n", big);
        let mut r = tokio::io::BufReader::new(std::io::Cursor::new(data.into_bytes()));
        let err = read_frame(&mut r).await.unwrap_err();
        assert!(matches!(err, Error::FrameTooLarge { .. }));
    }
}
