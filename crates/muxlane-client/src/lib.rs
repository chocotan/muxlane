//! muxlane-client：连接远端 muxlane 实例（本地 socket 直连、SSH 隧道或自建中继）
mod host;
mod tunnel;
mod ws;

pub use host::{
    parse_target, BootstrapPhase, BootstrapProgress, ClientEvent, HostCfg, MissingPassword,
    RemoteHost, RemoteStage, RemoteState, SshAuth, Target, UploadProgress,
};
pub use tunnel::TunnelError;
pub use ws::{connect_relay, pair_relay};

pub async fn release_remote_tunnel(host: &str) {
    tunnel::release_tunnel(host).await;
}

/// 小文件直传（剪贴板图片粘贴到远端）
pub async fn upload_bytes_to_remote(
    cfg: &HostCfg,
    bytes: &[u8],
    remote_path: &str,
) -> Result<(), crate::tunnel::TunnelError> {
    tunnel::upload_bytes(cfg, bytes, remote_path).await
}

use anyhow::Result;
use muxlane_core::model::Snapshot;
use muxlane_core::protocol::{
    b64_decode, b64_encode, gzip_decode, read_frame, write_frame, EventMsg, Request, Response,
    TermSubscribeParams, TermSubscribeResult,
};
use tokio::io::{AsyncRead, AsyncWrite, BufReader};
use tokio::net::UnixStream;
use tokio::sync::mpsc;

type BoxRead = Box<dyn AsyncRead + Send + Unpin>;
type BoxWrite = Box<dyn AsyncWrite + Send + Unpin>;

const CALL_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(30);

#[derive(Debug, thiserror::Error)]
pub enum RemoteCompatError {
    #[error(
        "远端 Muxlane 版本过旧：请求创建 {expected}，远端实际创建了 {actual}，请先更新远端 Muxlane"
    )]
    VersionSkew { expected: String, actual: String },
    #[error("{method} failed: unknown_method: unknown method: {method}")]
    MethodUnsupported { method: String },
    #[error("remote does not support capability {feature}")]
    FeatureUnsupported { feature: String },
}

#[derive(Debug, thiserror::Error)]
#[error("{method} failed: {code}: {message}")]
pub struct RpcCallError {
    pub method: String,
    pub code: String,
    pub message: String,
}

/// 到单个对端的连接抽象（newline-JSON RPC）
pub struct Connection {
    reader: BufReader<BoxRead>,
    writer: BoxWrite,
    next_id: u64,
    events: Option<mpsc::UnboundedSender<EventMsg>>,
}

impl Connection {
    pub fn new<S>(stream: S) -> Self
    where
        S: AsyncRead + AsyncWrite + Send + Unpin + 'static,
    {
        let (reader, writer) = tokio::io::split(stream);
        Connection {
            reader: BufReader::new(Box::new(reader) as BoxRead),
            writer: Box::new(writer) as BoxWrite,
            next_id: 1,
            events: None,
        }
    }

    pub fn set_event_handler(&mut self, events: mpsc::UnboundedSender<EventMsg>) {
        self.events = Some(events);
    }

    pub fn into_split(self) -> (RequestWriter, ResponseReader) {
        (
            RequestWriter {
                writer: self.writer,
                next_id: self.next_id,
            },
            ResponseReader {
                reader: self.reader,
            },
        )
    }

    pub async fn call(
        &mut self,
        method: &str,
        params: serde_json::Value,
    ) -> Result<serde_json::Value> {
        let id = self.next_id;
        self.next_id += 1;
        let request = async {
            write_frame(
                &mut self.writer,
                &Request {
                    id,
                    method: method.into(),
                    params,
                },
            )
            .await?;
            loop {
                let v = read_frame(&mut self.reader).await?;
                if v.get("event").is_some() {
                    let event: EventMsg = serde_json::from_value(v)?;
                    if let Some(events) = &self.events {
                        let _ = events.send(event);
                    }
                    continue;
                }
                let resp: Response = serde_json::from_value(v)?;
                if resp.id != id {
                    tracing::warn!(
                        expected_id = id,
                        response_id = resp.id,
                        "discarding unmatched RPC response"
                    );
                    continue;
                }
                return match resp.result {
                    Some(v) => Ok(v),
                    None => {
                        let err = resp.error.unwrap_or(muxlane_core::protocol::RpcError {
                            code: "unknown".into(),
                            message: "no error detail".into(),
                            method: None,
                        });
                        if err.code == "unknown_method" {
                            if let Some(method) = err.method {
                                return Err(RemoteCompatError::MethodUnsupported { method }.into());
                            }
                        }
                        return Err(RpcCallError {
                            method: method.to_string(),
                            code: err.code,
                            message: err.message,
                        }
                        .into());
                    }
                };
            }
        };
        tokio::time::timeout(CALL_TIMEOUT, request)
            .await
            .map_err(|_| {
                anyhow::anyhow!("{} timed out after {}s", method, CALL_TIMEOUT.as_secs())
            })?
    }
}

pub struct RequestWriter {
    writer: BoxWrite,
    next_id: u64,
}

impl RequestWriter {
    pub async fn call(&mut self, method: &str, params: serde_json::Value) -> Result<u64> {
        let id = self.next_id;
        self.next_id += 1;
        write_frame(
            &mut self.writer,
            &Request {
                id,
                method: method.into(),
                params,
            },
        )
        .await?;
        Ok(id)
    }
}

pub struct ResponseReader {
    reader: BufReader<BoxRead>,
}

impl ResponseReader {
    /// 读下一帧（Response 或 EventMsg）
    pub async fn next(&mut self) -> Result<Frame> {
        let v = read_frame(&mut self.reader).await?;
        if v.get("event").is_some() {
            Ok(Frame::Event(serde_json::from_value(v)?))
        } else {
            Ok(Frame::Response(serde_json::from_value(v)?))
        }
    }
}

pub enum Frame {
    Response(Response),
    Event(EventMsg),
}

#[derive(Debug, Clone)]
pub enum TermUpdate {
    /// 首帧或 lag/backpressure 后重同步；消费者必须 reset 后重放。
    Resync(Vec<u8>),
    /// A continuation of a chunked replay; append without resetting the terminal.
    ResyncChunk(Vec<u8>),
    Data(Vec<u8>),
}

pub async fn open(path_or_target: &str) -> Result<Connection> {
    let stream = UnixStream::connect(path_or_target).await?;
    Ok(Connection::new(stream))
}

/// 运行一次终端订阅，直到断线/TermExit。无隐藏后台任务；调用方负责重连循环。
pub async fn stream_term(
    socket: &str,
    agent: &muxlane_core::model::AgentId,
    mut on_update: impl FnMut(TermUpdate) + Send,
) -> Result<()> {
    let mut conn = open(socket).await?;
    let result: TermSubscribeResult = serde_json::from_value(
        conn.call(
            muxlane_core::protocol::methods::TERM_SUBSCRIBE,
            serde_json::to_value(TermSubscribeParams {
                agent: agent.clone(),
                accept_replay_chunks: true,
                accept_replay_gzip: true,
                accept_data_gzip: true,
                accept_data_stream: true,
                accept_term_diff: true,
            })?,
        )
        .await?,
    )?;
    // Old servers ignore accept_replay_chunks/gzip and return the legacy single frame.
    if !result.replay_b64.is_empty() {
        let bytes = b64_decode(&result.replay_b64)?;
        on_update(TermUpdate::Resync(gzip_decode(&bytes)));
    }
    let sub_id = result.sub_id;
    let (mut writer, mut reader) = conn.into_split();
    let mut active_replay_id = None;
    let mut next_chunk = 0u32;
    let mut data_decoder = muxlane_core::protocol::DataStreamDecoder::new();
    let outcome = loop {
        match reader.next().await? {
            Frame::Event(ev) if ev.event == muxlane_core::protocol::events::TERM_DATA => {
                let d: muxlane_core::protocol::TermDataEvent = serde_json::from_value(ev.params)?;
                if d.agent == *agent {
                    let bytes = b64_decode(&d.data_b64)?;
                    let plain = if bytes.first() == Some(&0) {
                        data_decoder
                            .push(&bytes[1..])
                            .ok_or_else(|| anyhow::anyhow!("terminal stream decode failed"))?
                    } else {
                        gzip_decode(&bytes)
                    };
                    on_update(TermUpdate::Data(plain));
                }
            }
            Frame::Event(ev) if ev.event == muxlane_core::protocol::events::TERM_REPLAY_CHUNK => {
                let d: muxlane_core::protocol::TermReplayChunkEvent =
                    serde_json::from_value(ev.params)?;
                if d.agent == *agent && d.sub_id == sub_id {
                    let bytes = b64_decode(&d.data_b64)?;
                    // 服务端 gzip 可选：老服务端发的是明文，gzip_decode 自动透传。
                    let bytes = gzip_decode(&bytes);
                    if active_replay_id != Some(d.replay_id) {
                        if d.chunk_index != 0 {
                            break Err(anyhow::anyhow!(
                                "replay chunk sequence started at {}",
                                d.chunk_index
                            ));
                        }
                        active_replay_id = Some(d.replay_id);
                        next_chunk = 1;
                        on_update(TermUpdate::Resync(bytes));
                    } else {
                        if d.chunk_index != next_chunk {
                            break Err(anyhow::anyhow!(
                                "replay chunk sequence gap: expected {}, got {}",
                                next_chunk,
                                d.chunk_index
                            ));
                        }
                        next_chunk = next_chunk.wrapping_add(1);
                        on_update(TermUpdate::ResyncChunk(bytes));
                    }
                }
            }
            Frame::Event(ev) if ev.event == muxlane_core::protocol::events::TERM_RESYNC => {
                let d: muxlane_core::protocol::TermResyncEvent = serde_json::from_value(ev.params)?;
                if d.agent == *agent {
                    let bytes = b64_decode(&d.replay_b64)?;
                    on_update(TermUpdate::Resync(gzip_decode(&bytes)));
                }
            }
            Frame::Event(ev) if ev.event == muxlane_core::protocol::events::TERM_EXIT => {
                break Ok(())
            }
            Frame::Event(_) | Frame::Response(_) => {}
        }
    };
    let _ = writer
        .call(
            muxlane_core::protocol::methods::TERM_UNSUBSCRIBE,
            serde_json::json!({ "sub_id": sub_id }),
        )
        .await;
    outcome
}

/// 拉取一次快照
pub async fn fetch_snapshot(conn: &mut Connection) -> Result<Snapshot> {
    let v = conn
        .call(
            muxlane_core::protocol::methods::STATE_LIST,
            serde_json::json!(null),
        )
        .await?;
    Ok(serde_json::from_value(v)?)
}

pub async fn spawn_agent(
    conn: &mut Connection,
    project: &muxlane_core::model::ProjectId,
    preset: Option<&muxlane_core::AgentPreset>,
) -> anyhow::Result<muxlane_core::model::AgentInstance> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::AGENT_SPAWN,
            serde_json::to_value(muxlane_core::protocol::AgentSpawnParams {
                project: project.clone(),
                agent_type: preset.map(|p| p.agent_type),
                // Shell 预设的 program 来自本机 default_shell_program；远程应
                // 使用远端自己的默认 shell，不能把本机路径（或 basename）当作
                // 远程 override 传过去。
                program: preset.and_then(|p| {
                    (p.agent_type != muxlane_core::model::AgentType::Shell)
                        .then(|| p.program.clone())
                }),
                args: preset.map(|p| p.args.clone()),
                env: preset.map(|p| p.env.clone().into_iter().collect()),
                preset_name: preset.map(|p| p.label.clone()),
                worktree: None,
            })?,
        )
        .await?;
    let agent: muxlane_core::model::AgentInstance = serde_json::from_value(value)?;
    if let Some(expected) = preset.map(|p| p.agent_type) {
        if agent.agent_type != expected {
            // 旧版远端会忽略 agent_type，表面返回成功但实际创建 Shell；
            // 清理误创建的会话，并把版本不兼容明确反馈给 UI。
            let _ = delete_agent(conn, &agent.id).await;
            return Err(RemoteCompatError::VersionSkew {
                expected: expected.as_str().into(),
                actual: agent.agent_type.as_str().into(),
            }
            .into());
        }
    }
    Ok(agent)
}

pub async fn spawn_shell_agent(
    conn: &mut Connection,
    project: &muxlane_core::model::ProjectId,
) -> anyhow::Result<muxlane_core::model::AgentInstance> {
    spawn_agent(conn, project, None).await
}

pub async fn send_term_input(
    conn: &mut Connection,
    agent: &muxlane_core::model::AgentId,
    data: &[u8],
) -> anyhow::Result<()> {
    conn.call(
        muxlane_core::protocol::methods::TERM_INPUT,
        serde_json::to_value(muxlane_core::protocol::TermInputParams {
            agent: agent.clone(),
            data_b64: b64_encode(data),
        })?,
    )
    .await?;
    Ok(())
}

pub async fn resize_term(
    conn: &mut Connection,
    agent: &muxlane_core::model::AgentId,
    cols: u16,
    rows: u16,
) -> anyhow::Result<()> {
    conn.call(
        muxlane_core::protocol::methods::TERM_RESIZE,
        serde_json::to_value(muxlane_core::protocol::TermResizeParams {
            agent: agent.clone(),
            cols,
            rows,
        })?,
    )
    .await?;
    Ok(())
}

pub async fn add_project(
    conn: &mut Connection,
    path: &str,
    create_if_missing: bool,
) -> anyhow::Result<muxlane_core::model::Project> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::PROJECT_ADD,
            serde_json::to_value(muxlane_core::protocol::ProjectAddParams {
                path: path.into(),
                name: None,
                create_if_missing,
            })?,
        )
        .await?;
    Ok(serde_json::from_value(value)?)
}

pub async fn delete_project(
    conn: &mut Connection,
    project: &muxlane_core::model::ProjectId,
) -> anyhow::Result<muxlane_core::protocol::DeleteScopeResult> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::PROJECT_DELETE,
            serde_json::to_value(muxlane_core::protocol::ProjectDeleteParams {
                project: project.clone(),
            })?,
        )
        .await?;
    Ok(serde_json::from_value(value)?)
}

/// 删除远端 agent 会话（server 同时 kill PTY + 更新 state.list）
pub async fn delete_agent(
    conn: &mut Connection,
    agent: &muxlane_core::model::AgentId,
) -> anyhow::Result<()> {
    conn.call(
        muxlane_core::protocol::methods::AGENT_DELETE,
        serde_json::to_value(muxlane_core::protocol::AgentDeleteParams {
            agent: agent.clone(),
        })?,
    )
    .await?;
    Ok(())
}

pub async fn rename_agent(
    conn: &mut Connection,
    agent: &muxlane_core::model::AgentId,
    title: String,
) -> anyhow::Result<muxlane_core::model::AgentInstance> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::AGENT_RENAME,
            serde_json::to_value(muxlane_core::protocol::AgentRenameParams {
                agent: agent.clone(),
                title,
            })?,
        )
        .await?;
    Ok(serde_json::from_value(value)?)
}

pub async fn mark_agent_seen(
    conn: &mut Connection,
    agent: &muxlane_core::model::AgentId,
) -> anyhow::Result<()> {
    conn.call(
        muxlane_core::protocol::methods::AGENT_MARK_SEEN,
        serde_json::to_value(muxlane_core::protocol::AgentMarkSeenParams {
            agent: agent.clone(),
        })?,
    )
    .await?;
    Ok(())
}

pub async fn spawn_chat(
    conn: &mut Connection,
    params: muxlane_core::protocol::ChatSpawnParams,
) -> anyhow::Result<muxlane_core::model::AgentInstance> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::CHAT_SPAWN,
            serde_json::to_value(params)?,
        )
        .await?;
    Ok(serde_json::from_value(value)?)
}

pub async fn list_chat_sessions(
    conn: &mut Connection,
) -> anyhow::Result<muxlane_core::protocol::ChatListResult> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::CHAT_LIST,
            serde_json::json!(null),
        )
        .await?;
    Ok(serde_json::from_value(value)?)
}

pub async fn chat_history(
    conn: &mut Connection,
    agent: &muxlane_core::model::AgentId,
) -> anyhow::Result<muxlane_core::protocol::ChatHistoryResult> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::CHAT_HISTORY,
            serde_json::to_value(muxlane_core::protocol::ChatHistoryParams {
                agent: agent.clone(),
            })?,
        )
        .await?;
    Ok(serde_json::from_value(value)?)
}

pub async fn chat_send(
    conn: &mut Connection,
    params: muxlane_core::protocol::ChatSendParams,
) -> anyhow::Result<()> {
    conn.call(
        muxlane_core::protocol::methods::CHAT_SEND,
        serde_json::to_value(params)?,
    )
    .await?;
    Ok(())
}

pub async fn chat_abort(
    conn: &mut Connection,
    agent: &muxlane_core::model::AgentId,
) -> anyhow::Result<()> {
    conn.call(
        muxlane_core::protocol::methods::CHAT_ABORT,
        serde_json::to_value(muxlane_core::protocol::ChatAbortParams {
            agent: agent.clone(),
        })?,
    )
    .await?;
    Ok(())
}

pub async fn chat_approve(
    conn: &mut Connection,
    params: muxlane_core::protocol::ChatApproveParams,
) -> anyhow::Result<()> {
    conn.call(
        muxlane_core::protocol::methods::CHAT_APPROVE,
        serde_json::to_value(params)?,
    )
    .await?;
    Ok(())
}

pub async fn chat_configure(
    conn: &mut Connection,
    params: muxlane_core::protocol::ChatConfigureParams,
) -> anyhow::Result<()> {
    conn.call(
        muxlane_core::protocol::methods::CHAT_CONFIGURE,
        serde_json::to_value(params)?,
    )
    .await?;
    Ok(())
}

pub async fn chat_switch_mode(
    conn: &mut Connection,
    agent: &muxlane_core::model::AgentId,
    target: muxlane_core::SessionDriverMode,
) -> anyhow::Result<muxlane_core::ChatSessionMeta> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::CHAT_SWITCH_MODE,
            serde_json::to_value(muxlane_core::protocol::ChatSwitchModeParams {
                agent: agent.clone(),
                target,
            })?,
        )
        .await?;
    Ok(serde_json::from_value(value)?)
}

pub async fn bot_list(conn: &mut Connection) -> anyhow::Result<Vec<muxlane_core::BotDefinition>> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::BOT_LIST,
            serde_json::json!({}),
        )
        .await?;
    let res: muxlane_core::protocol::BotListResult = serde_json::from_value(value)?;
    Ok(res.bots)
}

pub async fn bot_save(
    conn: &mut Connection,
    bot: muxlane_core::BotDefinition,
) -> anyhow::Result<muxlane_core::BotDefinition> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::BOT_SAVE,
            serde_json::to_value(muxlane_core::protocol::BotSaveParams { bot })?,
        )
        .await?;
    Ok(serde_json::from_value(value)?)
}

pub async fn bot_delete(
    conn: &mut Connection,
    bot_id: &muxlane_core::BotId,
) -> anyhow::Result<bool> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::BOT_DELETE,
            serde_json::to_value(muxlane_core::protocol::BotDeleteParams {
                bot_id: bot_id.clone(),
            })?,
        )
        .await?;
    Ok(value["ok"].as_bool().unwrap_or(false))
}

pub async fn bot_trigger(
    conn: &mut Connection,
    params: muxlane_core::protocol::BotTriggerParams,
) -> anyhow::Result<muxlane_core::BotRunRecord> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::BOT_TRIGGER,
            serde_json::to_value(params)?,
        )
        .await?;
    Ok(serde_json::from_value(value)?)
}

pub async fn bot_runs(
    conn: &mut Connection,
    bot_id: Option<muxlane_core::BotId>,
    limit: Option<usize>,
) -> anyhow::Result<Vec<muxlane_core::BotRunRecord>> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::BOT_RUNS,
            serde_json::to_value(muxlane_core::protocol::BotRunsParams { bot_id, limit })?,
        )
        .await?;
    let res: muxlane_core::protocol::BotRunsResult = serde_json::from_value(value)?;
    Ok(res.runs)
}

pub async fn list_worktrees(
    conn: &mut Connection,
    project: &muxlane_core::model::ProjectId,
) -> anyhow::Result<muxlane_core::protocol::WorktreeListResult> {
    let value = conn
        .call(
            muxlane_core::protocol::methods::WORKTREE_LIST,
            serde_json::to_value(muxlane_core::protocol::WorktreeListParams {
                project: project.clone(),
            })?,
        )
        .await?;
    Ok(serde_json::from_value(value)?)
}

#[derive(Debug, Clone)]
pub enum ChatStreamUpdate {
    History(muxlane_core::protocol::ChatHistoryResult),
    Delta(muxlane_core::ChatDeltaEvent),
}

/// 订阅单个远端 Chat 时间线，直到连接关闭或取消。
pub async fn stream_chat(
    socket: &str,
    agent: &muxlane_core::model::AgentId,
    mut on_update: impl FnMut(ChatStreamUpdate) + Send,
) -> Result<()> {
    let mut conn = open(socket).await?;
    let sub: muxlane_core::protocol::ChatSubscribeResult = serde_json::from_value(
        conn.call(
            muxlane_core::protocol::methods::CHAT_SUBSCRIBE,
            serde_json::to_value(muxlane_core::protocol::ChatSubscribeParams {
                agent: agent.clone(),
                from_seq: None,
            })?,
        )
        .await?,
    )?;
    let sub_id = sub.sub_id;
    on_update(ChatStreamUpdate::History(sub.history));
    let (mut writer, mut reader) = conn.into_split();
    let outcome = loop {
        match reader.next().await? {
            Frame::Event(ev) if ev.event == muxlane_core::protocol::events::CHAT_DELTA => {
                let d: muxlane_core::ChatDeltaEvent = serde_json::from_value(ev.params)?;
                if d.agent == *agent {
                    on_update(ChatStreamUpdate::Delta(d));
                }
            }
            Frame::Event(ev) if ev.event == muxlane_core::protocol::events::TERM_EXIT => {
                break Ok(());
            }
            Frame::Event(_) | Frame::Response(_) => {}
        }
    };
    let _ = writer
        .call(
            muxlane_core::protocol::methods::CHAT_UNSUBSCRIBE,
            serde_json::json!({ "sub_id": sub_id }),
        )
        .await;
    outcome
}

#[cfg(test)]
mod tests {
    use super::*;
    use muxlane_core::model::{AgentInstance, AgentStatus, AgentType};

    #[tokio::test]
    async fn rpc_failures_preserve_the_server_error_code() {
        let (client, peer) = UnixStream::pair().unwrap();
        let peer = tokio::spawn(async move {
            let (read, mut write) = tokio::io::split(peer);
            let mut read = BufReader::new(read);
            let request: Request =
                serde_json::from_value(read_frame(&mut read).await.unwrap()).unwrap();
            write_frame(
                &mut write,
                &Response::err(
                    request.id,
                    muxlane_core::protocol::error_codes::PATH_NOT_FOUND,
                    "missing directory",
                ),
            )
            .await
            .unwrap();
        });

        let mut connection = Connection::new(client);
        let error = connection
            .call("project.add", serde_json::json!({"path": "/missing"}))
            .await
            .unwrap_err();
        let error = error.downcast_ref::<RpcCallError>().unwrap();
        assert_eq!(error.method, "project.add");
        assert_eq!(
            error.code,
            muxlane_core::protocol::error_codes::PATH_NOT_FOUND
        );
        assert_eq!(error.message, "missing directory");
        peer.await.unwrap();
    }

    #[tokio::test]
    async fn compatibility_failures_are_typed() {
        let (client, peer) = UnixStream::pair().unwrap();
        let peer = tokio::spawn(async move {
            let (read, mut write) = tokio::io::split(peer);
            let mut read = BufReader::new(read);

            let request: Request = serde_json::from_value(read_frame(&mut read).await.unwrap())
                .expect("unknown method request");
            write_frame(
                &mut write,
                &Response::method_not_found(request.id, &request.method),
            )
            .await
            .unwrap();

            let request: Request = serde_json::from_value(read_frame(&mut read).await.unwrap())
                .expect("spawn request");
            let agent = AgentInstance {
                id: "shell_old".into(),
                project: "p1".into(),
                agent_type: AgentType::Shell,
                title: "old remote".into(),
                title_is_custom: false,
                status: AgentStatus::Idle,
                status_since: 0,
                seen: true,
                tmux_session: None,
                worktree: None,
                workdir: None,
            };
            write_frame(
                &mut write,
                &Response::ok(request.id, serde_json::to_value(agent).unwrap()),
            )
            .await
            .unwrap();

            let request: Request = serde_json::from_value(read_frame(&mut read).await.unwrap())
                .expect("cleanup request");
            write_frame(
                &mut write,
                &Response::ok(request.id, serde_json::json!({"ok": true})),
            )
            .await
            .unwrap();
        });

        let mut connection = Connection::new(client);
        let error = connection
            .call("project.add", serde_json::Value::Null)
            .await
            .unwrap_err();
        assert!(matches!(
            error.downcast_ref::<RemoteCompatError>(),
            Some(RemoteCompatError::MethodUnsupported { method }) if method == "project.add"
        ));

        let preset = muxlane_core::builtin_presets("bash")
            .into_iter()
            .find(|preset| preset.agent_type == AgentType::Codex)
            .unwrap();
        let error = spawn_agent(&mut connection, &"p1".into(), Some(&preset))
            .await
            .unwrap_err();
        assert!(matches!(
            error.downcast_ref::<RemoteCompatError>(),
            Some(RemoteCompatError::VersionSkew { expected, actual })
                if expected == "codex" && actual == "shell"
        ));
        peer.await.unwrap();
    }
}
