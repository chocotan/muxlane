//! 订阅注册表：term.data 无损边界；lag/backpressure 后显式 term.resync。
//! 每个订阅一个独立转发任务，无数据时完全挂起零唤醒
//! （替代原 250Hz 轮询泵：空闲时每秒 250 次唤醒 + 锁竞争）。
use bytes::Bytes;
use muxlane_core::model::AgentId;
use muxlane_core::protocol::{EventMsg, TermDataEvent, TermReplayChunkEvent, TermResyncEvent};
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Weak};
use std::time::{Duration, Instant};
use tokio::sync::{broadcast, mpsc, Mutex, Notify};

const RESYNC_MIN_INTERVAL: Duration = Duration::from_secs(1);
/// Upper bound on how often the focused subscription forwards terminal output. A TUI
/// can repaint far faster than a human needs; coalescing frames cuts message overhead.
const MIN_FRAME_INTERVAL: Duration = Duration::from_millis(66);

struct SubHandle {
    agent: AgentId,
    ending: Arc<AtomicBool>,
    wake: Arc<Notify>,
    task: tokio::task::JoinHandle<()>,
}

#[derive(Default)]
pub struct SubRegistry {
    subs: HashMap<String, SubHandle>,
    /// 注册表自身的 Weak，供转发任务退出时自行清理条目。
    me: Option<Weak<Mutex<SubRegistry>>>,
}

impl SubRegistry {
    /// 绑定注册表自身的 Arc（构造后调用一次），转发任务结束时可自行摘除条目。
    pub fn bind_self(&mut self, me: &Arc<Mutex<SubRegistry>>) {
        self.me = Some(Arc::downgrade(me));
    }

    #[allow(clippy::too_many_arguments)]
    pub fn add(
        &mut self,
        sub_id: &str,
        agent: &AgentId,
        sink: mpsc::Sender<EventMsg>,
        rx: broadcast::Receiver<Bytes>,
        session: Arc<muxlane_term::PtySession>,
        replay: Bytes,
        replay_chunks: bool,
        replay_gzip: bool,
        data_gzip: bool,
        data_stream: bool,
        accept_term_diff: bool,
        images: muxlane_term::KittyReplayState,
    ) {
        let ending = Arc::new(AtomicBool::new(false));
        let wake = Arc::new(Notify::new());
        let task = tokio::spawn(forward(
            sub_id.to_string(),
            agent.clone(),
            session,
            sink,
            rx,
            replay,
            replay_chunks,
            replay_gzip,
            data_gzip,
            data_stream,
            accept_term_diff,
            images,
            Arc::clone(&ending),
            Arc::clone(&wake),
            self.me.clone(),
        ));
        self.subs.insert(
            sub_id.to_string(),
            SubHandle {
                agent: agent.clone(),
                ending,
                wake,
                task,
            },
        );
    }

    pub fn remove(&mut self, sub_id: &str) {
        if let Some(handle) = self.subs.remove(sub_id) {
            handle.task.abort();
        }
    }

    pub fn remove_agent(&mut self, agent: &AgentId) {
        let ids: Vec<String> = self
            .subs
            .iter()
            .filter(|(_, handle)| &handle.agent == agent)
            .map(|(id, _)| id.clone())
            .collect();
        for id in ids {
            self.remove(&id);
        }
    }

    /// 标记 agent 结束；转发任务会在 sink 可写时先发 term.exit，再自行摘除订阅。
    pub fn mark_agent_exit(&mut self, agent: &AgentId) {
        for handle in self.subs.values().filter(|handle| &handle.agent == agent) {
            handle.ending.store(true, Ordering::Relaxed);
            handle.wake.notify_one();
        }
    }

    pub fn len(&self) -> usize {
        self.subs.len()
    }
    pub fn is_empty(&self) -> bool {
        self.subs.is_empty()
    }
}

/// 单订阅转发循环：事件驱动，无数据时挂起在 rx.recv()/wake 上，零空转。
#[allow(clippy::too_many_arguments)]
async fn forward(
    sub_id: String,
    agent: AgentId,
    session: Arc<muxlane_term::PtySession>,
    sink: mpsc::Sender<EventMsg>,
    mut rx: broadcast::Receiver<Bytes>,
    replay: Bytes,
    replay_chunks: bool,
    replay_gzip: bool,
    data_gzip: bool,
    data_stream: bool,
    accept_term_diff: bool,
    mut images: muxlane_term::KittyReplayState,
    ending: Arc<AtomicBool>,
    wake: Arc<Notify>,
    registry: Option<Weak<Mutex<SubRegistry>>>,
) {
    let mut last_resync: Option<Instant> = None;
    let mut needs_resync = false;
    let mut last_sent: Option<Instant> = None;
    let mut replay_id = 0u64;
    let mut stream = data_stream.then(muxlane_core::protocol::DataStreamEncoder::new);
    let mut transfer = muxlane_term::KittyGraphicsScanner::new_tracker();
    transfer.observe(&replay);
    // Keyframe + patch frames: only full-screen apps are safe to re-encode, which
    // `TermDiff` decides per chunk. The mirror is seeded from the same replay the
    // viewer gets, so both start from one screen.
    let mut diff = accept_term_diff.then(|| {
        let (cols, rows) = session.size();
        muxlane_term::TermDiff::new(cols, rows)
    });
    if let Some(diff) = diff.as_mut() {
        diff.reset_and_feed(&replay, session.alt_screen());
    }
    if replay_chunks
        && !send_replay_chunks(&sink, &agent, &sub_id, replay_id, &replay, replay_gzip).await
    {
        cleanup(&sub_id, registry).await;
        return;
    }
    loop {
        if ending.load(Ordering::Relaxed) {
            // 等 sink 可写再发 term.exit（await 容量，等同原泵的重试语义），然后结束。
            let msg = EventMsg::new(
                muxlane_core::protocol::events::TERM_EXIT,
                serde_json::to_value(muxlane_core::protocol::TermExitEvent {
                    agent: agent.clone(),
                })
                .unwrap_or_default(),
            );
            let _ = sink.send(msg).await;
            break;
        }
        tokio::select! {
            _ = wake.notified() => {}
            result = async {
                if needs_resync {
                    Err(broadcast::error::RecvError::Lagged(0))
                } else {
                    rx.recv().await
                }
            } => match result {
                Ok(bytes) => {
                    let mut batch = bytes.to_vec();
                    // A burst is one frame. Waiting would add latency to keystrokes and prompts.
                    if !drain_ready(&mut rx, &mut batch) {
                        needs_resync = true;
                        continue;
                    }
                    // Cap the redraw rate at MIN_FRAME_INTERVAL. Only successive frames
                    // wait; the first frame after idle still goes out immediately.
                    if let Some(last) = last_sent {
                        let elapsed = last.elapsed();
                        if elapsed < MIN_FRAME_INTERVAL {
                            tokio::time::sleep(MIN_FRAME_INTERVAL - elapsed).await;
                            if !drain_ready(&mut rx, &mut batch) {
                                needs_resync = true;
                                continue;
                            }
                        }
                    }
                    last_sent = Some(Instant::now());
                    let safe_start = !transfer.has_pending_transfer();
                    if safe_start {
                        let mut prefix = session.visible_image_prefix(&mut images);
                        if !prefix.is_empty() {
                            prefix.extend_from_slice(&batch);
                            batch = prefix;
                        }
                    }
                    if let Some(diff) = diff.as_mut() {
                        let (cols, rows) = session.size();
                        diff.resize(cols, rows);
                        let frame = diff.feed(&batch);
                        // Picture payloads and placeholders cannot be serialized as text patches.
                        if safe_start && !session.has_graphics() {
                            batch = frame.into_bytes();
                        }
                    }
                    transfer.observe(&batch);
                    if !safe_start && !transfer.has_pending_transfer() {
                        let prefix = session.visible_image_prefix(&mut images);
                        if !prefix.is_empty() {
                            if let Some(diff) = diff.as_mut() {
                                let _ = diff.feed(&prefix);
                            }
                            transfer.observe(&prefix);
                            batch.extend_from_slice(&prefix);
                        }
                    }
                    // A patch can be empty when the repaint changed nothing visible.
                    if batch.is_empty() {
                        continue;
                    }
                    let payload = if let Some(encoder) = stream.as_mut() {
                        let Some(payload) = encoder.push(&batch) else {
                            break;
                        };
                        payload
                    } else if data_gzip {
                        muxlane_core::protocol::gzip_encode(&batch)
                    } else {
                        batch
                    };
                    let msg = EventMsg::new(
                        muxlane_core::protocol::events::TERM_DATA,
                        serde_json::to_value(TermDataEvent {
                            agent: agent.clone(),
                            data_b64: muxlane_core::protocol::b64_encode(&payload),
                        })
                        .unwrap_or_default(),
                    );
                    // 背压：等待 sink 容量；等得太久导致 Lagged 时由下方 resync 兜底。
                    if sink.send(msg).await.is_err() {
                        break;
                    }
                }
                Err(broadcast::error::RecvError::Lagged(_)) => {
                    needs_resync = true;
                    if let Some(last) = last_resync {
                        let elapsed = last.elapsed();
                        if elapsed < RESYNC_MIN_INTERVAL {
                            // 重 lag 合并：节流窗口内不立即重发（睡眠可被 exit 唤醒打断）。
                            // 注意：睡醒后必须 fall through 发 resync——节流期间被覆盖
                            // 丢弃的字节已形成空洞，继续发增量会损坏对端终端状态。
                            tokio::select! {
                                _ = tokio::time::sleep(RESYNC_MIN_INTERVAL - elapsed) => {}
                                _ = wake.notified() => continue
                            }
                        }
                    }
                    // Reset and the fresh viewport share the new receiver's boundary.
                    let (snapshot, new_rx, new_images) = session.subscribe_screen(true);
                    images = new_images;
                    transfer = muxlane_term::KittyGraphicsScanner::new_tracker();
                    transfer.observe(&snapshot);
                    if let Some(diff) = diff.as_mut() {
                        diff.reset_and_feed(&snapshot, session.alt_screen());
                    }
                    rx = new_rx;
                    needs_resync = false;
                    replay_id = replay_id.wrapping_add(1);
                    let sent = if replay_chunks {
                        send_replay_chunks(
                            &sink,
                            &agent,
                            &sub_id,
                            replay_id,
                            &snapshot,
                            replay_gzip,
                        )
                        .await
                    } else {
                        let payload = if replay_gzip {
                            muxlane_core::protocol::gzip_encode(&snapshot)
                        } else {
                            snapshot.to_vec()
                        };
                        let msg = EventMsg::new(
                            muxlane_core::protocol::events::TERM_RESYNC,
                            serde_json::to_value(TermResyncEvent {
                                agent: agent.clone(),
                                replay_b64: muxlane_core::protocol::b64_encode(&payload),
                            })
                            .unwrap_or_default(),
                        );
                        sink.send(msg).await.is_ok()
                    };
                    if !sent {
                        break;
                    }
                    last_resync = Some(Instant::now());
                }
                Err(broadcast::error::RecvError::Closed) => break,
            }
        }
    }
    cleanup(&sub_id, registry).await;
}

/// A lag discovered during coalescing invalidates the whole partial batch.
fn drain_ready(rx: &mut broadcast::Receiver<Bytes>, batch: &mut Vec<u8>) -> bool {
    while batch.len() < 64 * 1024 {
        match rx.try_recv() {
            Ok(more) => batch.extend_from_slice(&more),
            Err(broadcast::error::TryRecvError::Lagged(_)) => return false,
            Err(_) => break,
        }
    }
    true
}

async fn send_replay_chunks(
    sink: &mpsc::Sender<EventMsg>,
    agent: &AgentId,
    sub_id: &str,
    replay_id: u64,
    replay: &[u8],
    replay_gzip: bool,
) -> bool {
    // An empty replay still gets a start marker so the client resets stale output.
    if replay.is_empty() {
        return send_replay_chunk(sink, agent, sub_id, replay_id, 0, &[], replay_gzip).await;
    }
    for (chunk_index, chunk) in replay
        .chunks(muxlane_core::protocol::TERM_REPLAY_CHUNK_SIZE)
        .enumerate()
    {
        if !send_replay_chunk(
            sink,
            agent,
            sub_id,
            replay_id,
            chunk_index as u32,
            chunk,
            replay_gzip,
        )
        .await
        {
            return false;
        }
    }
    true
}

async fn send_replay_chunk(
    sink: &mpsc::Sender<EventMsg>,
    agent: &AgentId,
    sub_id: &str,
    replay_id: u64,
    chunk_index: u32,
    chunk: &[u8],
    replay_gzip: bool,
) -> bool {
    let payload = if replay_gzip {
        muxlane_core::protocol::gzip_encode(chunk)
    } else {
        chunk.to_vec()
    };
    let msg = EventMsg::new(
        muxlane_core::protocol::events::TERM_REPLAY_CHUNK,
        serde_json::to_value(TermReplayChunkEvent {
            agent: agent.clone(),
            sub_id: sub_id.to_string(),
            replay_id,
            chunk_index,
            data_b64: muxlane_core::protocol::b64_encode(&payload),
        })
        .unwrap_or_default(),
    );
    sink.send(msg).await.is_ok()
}

async fn cleanup(sub_id: &str, registry: Option<Weak<Mutex<SubRegistry>>>) {
    // 自行摘除条目（remove()/remove_agent() 先行移除时为 no-op）。
    if let Some(registry) = registry.and_then(|weak| weak.upgrade()) {
        registry.lock().await.remove(sub_id);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use muxlane_core::model::AgentType;
    use std::time::Duration;

    fn spawn_session(agent: &str, script: &str) -> Arc<muxlane_term::PtySession> {
        muxlane_term::PtySession::spawn(muxlane_term::LaunchCfg {
            agent: agent.into(),
            agent_type: AgentType::Shell,
            cwd: std::env::temp_dir(),
            env: vec![],
            program_override: Some("bash".into()),
            args: vec!["-c".into(), script.into()],
            cols: 80,
            rows: 24,
            tmux_session: None,
        })
        .unwrap()
    }

    fn bound_registry() -> Arc<Mutex<SubRegistry>> {
        let registry = Arc::new(Mutex::new(SubRegistry::default()));
        registry
            .try_lock()
            .expect("fresh registry")
            .bind_self(&registry);
        registry
    }

    #[tokio::test]
    async fn chunked_replay_stays_within_frame_limit_and_preserves_bytes() {
        let replay = Bytes::from(vec![
            0x5a;
            muxlane_core::protocol::TERM_REPLAY_CHUNK_SIZE * 2 + 17
        ]);
        let (sink, mut sink_rx) = mpsc::channel(16);
        assert!(
            send_replay_chunks(&sink, &"chunked".into(), "sub1", 7, &replay, false).await,
            "chunk delivery"
        );

        let mut received = Vec::new();
        let mut indices = Vec::new();
        while let Ok(message) = sink_rx.try_recv() {
            assert!(
                serde_json::to_vec(&message).unwrap().len() <= muxlane_core::protocol::MAX_FRAME,
                "replay chunk exceeds wire frame limit"
            );
            let event: TermReplayChunkEvent = serde_json::from_value(message.params).unwrap();
            indices.push(event.chunk_index);
            received.extend(muxlane_core::protocol::b64_decode(&event.data_b64).unwrap());
        }
        assert_eq!(indices, vec![0, 1, 2]);
        assert_eq!(received, replay);
    }

    #[tokio::test]
    async fn gzip_chunked_replay_round_trips_and_shrinks() {
        // TUI 式重复文本：gzip 必须显著小于原始字节，且解压后逐字节一致。
        let line = b"claude> thinking step 12345 ... token usage report\r\n";
        let mut replay = Vec::new();
        for i in 0..20_000 {
            replay.extend_from_slice(line);
            replay.extend_from_slice(format!("row {i}\r\n").as_bytes());
        }
        let (sink, mut sink_rx) = mpsc::channel(64);
        assert!(
            send_replay_chunks(&sink, &"gzip".into(), "sub1", 0, &replay, true).await,
            "chunk delivery"
        );
        let mut received = Vec::new();
        let mut compressed = 0usize;
        while let Ok(message) = sink_rx.try_recv() {
            let event: TermReplayChunkEvent = serde_json::from_value(message.params).unwrap();
            let payload = muxlane_core::protocol::b64_decode(&event.data_b64).unwrap();
            compressed += payload.len();
            received.extend(muxlane_core::protocol::gzip_decode(&payload));
        }
        assert_eq!(received, replay, "gzip replay round-trips byte-exact");
        assert!(
            compressed * 4 < replay.len(),
            "repetitive TUI output compresses >4x: {} -> {}",
            replay.len(),
            compressed
        );
    }

    #[test]
    fn gzip_decode_passes_through_plain_bytes() {
        // 老服务端不发 gzip：非 gzip 输入必须原样返回。
        let plain = b"hello terminal".to_vec();
        assert_eq!(muxlane_core::protocol::gzip_decode(&plain), plain);
        let round = muxlane_core::protocol::gzip_encode(&plain);
        assert_eq!(muxlane_core::protocol::gzip_decode(&round), plain);
        assert!(round.len() < plain.len() + 64);
    }

    #[tokio::test]
    async fn coalescing_reports_lag_instead_of_silently_skipping_output() {
        let (tx, mut rx) = broadcast::channel(2);
        for value in 0..3 {
            tx.send(Bytes::from(vec![value])).unwrap();
        }
        let mut partial = b"earlier frame".to_vec();
        assert!(
            !drain_ready(&mut rx, &mut partial),
            "caller must discard and resync"
        );
        assert_eq!(partial, b"earlier frame");
    }

    #[tokio::test]
    async fn lazy_old_image_replay_waits_until_new_image_transfer_finishes() {
        let agent = "lazy_image_boundary".to_string();
        let session = spawn_session(
            &agent,
            r#"stty -echo
printf '\033_Ga=t,f=100,i=1,m=0;b2xk\033\\\033_Ga=p,i=1,U=1,c=1,r=1;\033\\READY\r\n'
sleep .2
printf '\033_Ga=t,f=100,i=2,m=1;aGVs\033\\'
sleep .2
printf '\033[38;2;0;0;1m\U0010eeee\u0305\u0305\033[0m'
sleep .2
printf '\033_Gm=0;bG8=\033\\'
sleep 2"#,
        );
        tokio::time::timeout(Duration::from_secs(2), async {
            while !session
                .replay_tail(256)
                .windows(5)
                .any(|bytes| bytes == b"READY")
            {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .expect("cached old image ready");
        let (_, rx) = session.subscribe();
        let (tx, mut output) = mpsc::channel(32);
        let registry = bound_registry();
        registry.lock().await.add(
            "lazy-images",
            &agent,
            tx,
            rx,
            Arc::clone(&session),
            Bytes::new(),
            false,
            false,
            false,
            false,
            true,
            muxlane_term::KittyReplayState::default(),
        );
        let mut viewer = muxlane_term::KittyGraphicsScanner::new();
        tokio::time::timeout(Duration::from_secs(4), async {
            while viewer.image(1).is_none() || viewer.image(2).is_none() {
                let message = output.recv().await.unwrap();
                assert_eq!(message.event, muxlane_core::protocol::events::TERM_DATA);
                let event: TermDataEvent = serde_json::from_value(message.params).unwrap();
                viewer.observe(&muxlane_core::protocol::b64_decode(&event.data_b64).unwrap());
            }
        })
        .await
        .expect("both images survive lazy replay with diff negotiation enabled");
        assert_eq!(viewer.image(1).unwrap().bytes, b"old");
        assert_eq!(viewer.image(2).unwrap().bytes, b"hello");
        session.kill();
    }

    #[tokio::test]
    async fn forwarder_delivers_all_frames_in_order() {
        let agent = "shell_burst".to_string();
        let session = spawn_session(&agent, "sleep 2");
        let (tap_tx, rx) = broadcast::channel(128);
        let (sink, mut sink_rx) = mpsc::channel(256);
        let registry = bound_registry();
        registry.lock().await.add(
            "burst",
            &agent,
            sink,
            rx,
            Arc::clone(&session),
            Bytes::new(),
            false,
            false,
            false,
            false,
            false,
            muxlane_term::KittyReplayState::default(),
        );

        for byte in 0..64u32 {
            tap_tx.send(Bytes::from(vec![byte as u8])).unwrap();
        }
        let mut received = Vec::new();
        while received.len() < 64 {
            let message = tokio::time::timeout(Duration::from_secs(2), sink_rx.recv())
                .await
                .expect("frame within deadline")
                .expect("frame");
            assert_eq!(message.event, muxlane_core::protocol::events::TERM_DATA);
            let event: TermDataEvent = serde_json::from_value(message.params).unwrap();
            received.extend(muxlane_core::protocol::b64_decode(&event.data_b64).unwrap());
        }
        assert_eq!(received, (0..64).map(|byte| byte as u8).collect::<Vec<_>>());
        session.kill();
    }

    #[tokio::test]
    async fn lagged_receiver_recovers_with_explicit_resync() {
        let agent = "shell_resync".to_string();
        let session = spawn_session(&agent, "sleep .1; echo RESYNC-MARK; sleep 1");
        let (tap_tx, rx) = broadcast::channel(8);
        let (tx, mut sink_rx) = mpsc::channel(1);
        // 预填满 connection queue，逼转发任务阻塞在 sink.send 上。
        tx.try_send(EventMsg::new("dummy", serde_json::json!({})))
            .unwrap();
        let registry = bound_registry();
        registry.lock().await.add(
            "s1",
            &agent,
            tx,
            rx,
            Arc::clone(&session),
            Bytes::new(),
            false,
            false,
            false,
            false,
            false,
            muxlane_term::KittyReplayState::default(),
        );

        // 等 replay 包含 RESYNC-MARK，然后灌 20 条（容量 8 → 必 Lagged）。
        tokio::time::sleep(Duration::from_millis(250)).await;
        for index in 0..20u8 {
            tap_tx.send(Bytes::from(vec![index])).unwrap();
        }

        // dummy 出队 → 被阻的 term.data 完成 → Lagged 分支发 resync。
        assert_eq!(sink_rx.recv().await.unwrap().event, "dummy");
        let mut resync = None;
        for _ in 0..4 {
            let msg = tokio::time::timeout(Duration::from_secs(2), sink_rx.recv())
                .await
                .expect("frame within deadline")
                .expect("frame");
            if msg.event == muxlane_core::protocol::events::TERM_RESYNC {
                resync = Some(msg);
                break;
            }
        }
        let resync = resync.expect("resync after lag");
        let event: TermResyncEvent = serde_json::from_value(resync.params).unwrap();
        let replay = muxlane_core::protocol::b64_decode(&event.replay_b64).unwrap();
        assert!(replay.windows(11).any(|w| w == b"RESYNC-MARK"));
        session.kill();
    }

    #[tokio::test]
    async fn repeated_lag_within_throttle_window_still_resyncs() {
        // 交互式 bash：按需产生输出，逼出节流窗口内的第二次 Lagged。
        let agent = "shell_double_lag".to_string();
        let session = muxlane_term::PtySession::spawn(muxlane_term::LaunchCfg {
            agent: agent.clone(),
            agent_type: AgentType::Shell,
            cwd: std::env::temp_dir(),
            env: vec![],
            program_override: Some("bash".into()),
            args: vec!["-i".into()],
            cols: 80,
            rows: 24,
            tmux_session: None,
        })
        .unwrap();
        let (tap_tx, rx) = broadcast::channel(8);
        let (tx, mut sink_rx) = mpsc::channel(8);
        let registry = bound_registry();
        registry.lock().await.add(
            "dl",
            &agent,
            tx,
            rx,
            Arc::clone(&session),
            Bytes::new(),
            false,
            false,
            false,
            false,
            false,
            muxlane_term::KittyReplayState::default(),
        );

        // Lagged #1：本地 tap 溢出（sink 容量 8，不读 → 转发阻住 → tap 溢出）。
        tokio::time::sleep(Duration::from_millis(300)).await;
        for index in 0..20u8 {
            tap_tx.send(Bytes::from(vec![index])).unwrap();
        }
        // 边读边推进，直到 resync #1。
        let deadline = Instant::now() + Duration::from_secs(3);
        loop {
            let msg = tokio::time::timeout(Duration::from_millis(500), sink_rx.recv())
                .await
                .expect("frame within deadline")
                .expect("frame");
            if msg.event == muxlane_core::protocol::events::TERM_RESYNC {
                break;
            }
            assert!(Instant::now() < deadline, "resync #1 not seen");
        }
        // Lagged #2：seq 输出 ~7MB（~850 个 8KB 帧）；不再读 sink → 转发阻住 →
        // session tap（256）溢出，距 resync #1 不到 1s，进入节流分支。
        session.write_input(b"seq 1 1000000\n");
        tokio::time::sleep(Duration::from_millis(1200)).await;

        // 节流醒来后必须 fall through 发第二个 resync；若继续发增量则有洞。
        let deadline = Instant::now() + Duration::from_secs(8);
        let mut second = None;
        while Instant::now() < deadline {
            let msg = tokio::time::timeout(Duration::from_millis(500), sink_rx.recv())
                .await
                .expect("frame within deadline")
                .expect("frame");
            if msg.event == muxlane_core::protocol::events::TERM_RESYNC {
                second = Some(msg);
                break;
            }
        }
        let second = second.expect("throttled second lag must still resync after the wait");
        let event: TermResyncEvent = serde_json::from_value(second.params).unwrap();
        let replay = muxlane_core::protocol::b64_decode(&event.replay_b64).unwrap();
        assert!(
            replay.windows(5).any(|w| w == b"99999"),
            "second resync carries flooded replay tail"
        );
        session.kill();
    }

    #[tokio::test]
    async fn ending_agent_emits_term_exit_before_subscription_cleanup() {
        let agent = "shell_exit_notice".to_string();
        let session = spawn_session(&agent, "sleep 1");
        let (_, rx) = session.subscribe();
        let (tx, mut sink_rx) = mpsc::channel(2);
        let registry = bound_registry();
        registry.lock().await.add(
            "ending",
            &agent,
            tx,
            rx,
            Arc::clone(&session),
            Bytes::new(),
            false,
            false,
            false,
            false,
            false,
            muxlane_term::KittyReplayState::default(),
        );

        registry.lock().await.mark_agent_exit(&agent);

        let msg = tokio::time::timeout(Duration::from_secs(2), sink_rx.recv())
            .await
            .expect("exit within deadline")
            .expect("exit frame");
        assert_eq!(msg.event, muxlane_core::protocol::events::TERM_EXIT);
        let event: muxlane_core::protocol::TermExitEvent =
            serde_json::from_value(msg.params).unwrap();
        assert_eq!(event.agent, agent);
        // 清理是异步的：轮询等待转发任务自行摘除。
        let deadline = Instant::now() + Duration::from_secs(2);
        while !registry.lock().await.is_empty() && Instant::now() < deadline {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(registry.lock().await.is_empty());
        session.kill();
    }
}
