//! 服务端集成测试：真 UnixListener + 真 PTY + 裸 TCP 客户端模拟
use muxlane_core::model::{AgentId, AgentInstance, AgentStatus, AgentType, MachineInfo, Project};
use muxlane_core::protocol::{
    events, methods, read_frame, write_frame, EventMsg, ProjectAddParams, Request, Response,
};
use muxlane_server::{DirtyFlag, MuxlaneServer, ProjectAddError, ServerState};
use std::ops::Deref;
use std::path::PathBuf;
use std::sync::Arc;
use tokio::io::BufReader;
use tokio::net::UnixStream;
use tokio::sync::RwLock;
use tokio::task::JoinHandle;

struct AbortOnDrop(JoinHandle<()>);

impl Drop for AbortOnDrop {
    fn drop(&mut self) {
        self.0.abort();
    }
}

struct TestServer {
    server: Arc<MuxlaneServer>,
    _task: AbortOnDrop,
}

impl Deref for TestServer {
    type Target = Arc<MuxlaneServer>;

    fn deref(&self) -> &Self::Target {
        &self.server
    }
}

async fn spawn_server() -> (
    TestServer,
    PathBuf,
    Arc<RwLock<ServerState>>,
    DirtyFlag,
    tempfile::TempDir,
) {
    let dir = tempfile::tempdir().unwrap();
    let sock = dir.path().join("muxlane.sock");
    let state = Arc::new(RwLock::new(ServerState::new(MachineInfo {
        machine_id: "m_test".into(),
        name: "test-box".into(),
        os: "linux".into(),
        version: "0.1.0".into(),
    })));
    let dirty = DirtyFlag::new();
    let server = MuxlaneServer::new(sock.clone(), Arc::clone(&state), dirty.clone());
    let srv = Arc::clone(&server);
    let task = AbortOnDrop(tokio::spawn(async move { srv.serve().await.unwrap() }));
    // 等 socket 就绪
    for _ in 0..50 {
        if UnixStream::connect(&sock).await.is_ok() {
            // 占位连接已建立了一个（无害，server 支持多连接）
            return (
                TestServer {
                    server,
                    _task: task,
                },
                sock,
                state,
                dirty,
                dir,
            );
        }
        tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    }
    panic!("server socket never became ready");
}

async fn rpc_call(sock: &PathBuf, method: &str, params: serde_json::Value) -> Response {
    let mut conn = BufReader::new(UnixStream::connect(sock).await.unwrap());
    write_frame(
        &mut conn,
        &Request {
            id: 1,
            method: method.into(),
            params,
        },
    )
    .await
    .unwrap();
    loop {
        let value = read_frame(&mut conn).await.unwrap();
        if value.get("event").is_none() {
            return serde_json::from_value(value).unwrap();
        }
    }
}

fn project_params(path: impl Into<String>, create_if_missing: bool) -> ProjectAddParams {
    ProjectAddParams {
        path: path.into(),
        name: None,
        create_if_missing,
    }
}

async fn launch_agent(
    server: &Arc<MuxlaneServer>,
    _state: &Arc<RwLock<ServerState>>,
    script: &str,
) -> AgentId {
    let agent_id = muxlane_core::model::new_id("shell");
    let cfg = muxlane_term::LaunchCfg {
        agent: agent_id.clone(),
        agent_type: AgentType::Shell,
        cwd: std::env::temp_dir(),
        env: vec![],
        program_override: Some("bash".into()),
        args: vec!["-c".into(), script.into()],
        cols: 80,
        rows: 24,
        tmux_session: None,
    };
    let sess = muxlane_term::PtySession::spawn(cfg).unwrap();
    let project = Project {
        id: "p_test".into(),
        name: "testproj".into(),
        path: "/tmp/testproj".into(),
        branch: Some("main".into()),
        agents: vec![],
    };
    let instance = AgentInstance {
        id: agent_id.clone(),
        project: "p_test".into(),
        agent_type: AgentType::Shell,
        title: "test".into(),
        title_is_custom: false,
        status: AgentStatus::Idle,
        status_since: muxlane_core::model::now_secs(),
        seen: true,
        tmux_session: None,
        worktree: None,
        workdir: None,
    };
    server.restore_agent(project, instance, sess).await;
    agent_id
}

#[tokio::test]
async fn local_state_changes_wake_dirty_subscribers() {
    let (server, _sock, state, _dirty, _dir) = spawn_server().await;
    let mut changes = server.subscribe_dirty();

    launch_agent(&server, &state, "sleep 5").await;

    tokio::time::timeout(std::time::Duration::from_secs(1), changes.changed())
        .await
        .expect("state change notification timed out")
        .expect("state change channel closed");
    assert_eq!(server.snapshot().await.agents.len(), 1);
}

#[tokio::test]
async fn project_add_api_creates_validates_and_deduplicates_paths() {
    let (server, _sock, state, _dirty, dir) = spawn_server().await;
    let store_path = dir.path().join("state.json");
    server.set_persistence_path(store_path.clone());

    let existing = dir.path().join("existing");
    std::fs::create_dir(&existing).unwrap();
    let first = server
        .add_project(project_params(existing.display().to_string(), false))
        .await
        .unwrap();
    assert_eq!(first.path, existing.canonicalize().unwrap());

    let missing = dir.path().join("missing");
    let error = server
        .add_project(project_params(missing.display().to_string(), false))
        .await
        .unwrap_err();
    let error = error.downcast_ref::<ProjectAddError>().unwrap();
    assert_eq!(
        error.code(),
        muxlane_core::protocol::error_codes::PATH_NOT_FOUND
    );
    assert!(error.to_string().contains("No such file or directory"));
    assert!(!missing.exists());
    assert_eq!(state.read().await.snapshot().projects.len(), 1);

    let nested = dir.path().join("new/parent/project");
    let created = server
        .add_project(project_params(nested.display().to_string(), true))
        .await
        .unwrap();
    assert!(nested.is_dir());
    assert_eq!(created.path, nested.canonicalize().unwrap());

    let file = dir.path().join("project-file");
    std::fs::write(&file, "not a directory").unwrap();
    let error = server
        .add_project(project_params(file.display().to_string(), false))
        .await
        .unwrap_err();
    assert_eq!(
        error.downcast_ref::<ProjectAddError>().unwrap().code(),
        muxlane_core::protocol::error_codes::NOT_A_DIRECTORY
    );

    let child_of_file = file.join("child");
    let error = server
        .add_project(project_params(child_of_file.display().to_string(), true))
        .await
        .unwrap_err();
    let error = error.downcast_ref::<ProjectAddError>().unwrap();
    assert_eq!(
        error.code(),
        muxlane_core::protocol::error_codes::CREATE_DIRECTORY_FAILED
    );
    assert!(error.to_string().contains("Not a directory"));
    assert!(!child_of_file.exists());

    let error = server
        .add_project(project_params("~another-user/project", false))
        .await
        .unwrap_err();
    assert_eq!(
        error.downcast_ref::<ProjectAddError>().unwrap().code(),
        muxlane_core::protocol::error_codes::INVALID_PATH
    );

    let canonical = dir.path().join("concurrent");
    std::fs::create_dir(&canonical).unwrap();
    let alias = canonical.join(".");
    let (left, right) = tokio::join!(
        server.add_project(project_params(canonical.display().to_string(), false)),
        server.add_project(project_params(alias.display().to_string(), false)),
    );
    let left = left.unwrap();
    let right = right.unwrap();
    assert_eq!(left.id, right.id);
    assert_eq!(
        state
            .read()
            .await
            .snapshot()
            .projects
            .iter()
            .filter(|project| project.path == canonical.canonicalize().unwrap())
            .count(),
        1
    );
    let expected = vec![first, created, left];
    assert_eq!(server.snapshot().await.projects, expected);
    assert_eq!(muxlane_store::load(&store_path).unwrap().projects, expected);
}

#[tokio::test]
async fn immediate_persistence_tracks_project_agent_and_supervisor_removal() {
    let (server, _sock, _state, _dirty, dir) = spawn_server().await;
    let store_path = dir.path().join("state.json");
    server.set_persistence_path(store_path.clone());

    let project_dir = dir.path().join("persisted-project");
    std::fs::create_dir(&project_dir).unwrap();
    let project = server
        .add_project(project_params(project_dir.display().to_string(), false))
        .await
        .unwrap();
    assert_eq!(muxlane_store::load(&store_path).unwrap().projects.len(), 1);

    let live = server
        .spawn_agent(muxlane_core::protocol::AgentSpawnParams {
            project: project.id.clone(),
            agent_type: Some(AgentType::Shell),
            program: Some("bash".into()),
            args: Some(vec!["-c".into(), "sleep 30".into()]),
            env: None,
            preset_name: None,
            worktree: None,
        })
        .await
        .unwrap();
    let live_tmux = live.tmux_session.clone().unwrap();
    let _live_cleanup = KillTmuxSessionOnDrop(live_tmux.clone());
    for _ in 0..100 {
        if tmux_session_exists(&live_tmux) {
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    }
    assert_eq!(muxlane_store::load(&store_path).unwrap().sessions.len(), 1);

    let deleted = server.delete_agent(&live.id).await.unwrap();
    assert!(deleted.failed_agents.is_empty());
    assert!(muxlane_store::load(&store_path)
        .unwrap()
        .sessions
        .is_empty());

    let exited = server
        .spawn_agent(muxlane_core::protocol::AgentSpawnParams {
            project: project.id.clone(),
            agent_type: Some(AgentType::Shell),
            program: Some("bash".into()),
            args: Some(vec!["-c".into(), "exit 0".into()]),
            env: None,
            preset_name: None,
            worktree: None,
        })
        .await
        .unwrap();
    assert_eq!(muxlane_store::load(&store_path).unwrap().sessions.len(), 1);
    for _ in 0..100 {
        server.maintain_sessions().await;
        if !server
            .snapshot()
            .await
            .agents
            .iter()
            .any(|agent| agent.id == exited.id)
        {
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    }
    assert!(
        !server
            .snapshot()
            .await
            .agents
            .iter()
            .any(|agent| agent.id == exited.id),
        "supervisor did not remove the exited session"
    );
    assert!(muxlane_store::load(&store_path)
        .unwrap()
        .sessions
        .is_empty());

    let deleted = server.delete_project(&project.id).await.unwrap();
    assert!(deleted.failed_agents.is_empty());
    assert!(muxlane_store::load(&store_path)
        .unwrap()
        .projects
        .is_empty());
}

#[tokio::test]
async fn project_add_rpc_advertises_and_enforces_create_capability() {
    let (_server, sock, state, _dirty, dir) = spawn_server().await;

    let hello = rpc_call(&sock, methods::SYSTEM_HELLO, serde_json::json!({})).await;
    let hello: muxlane_core::protocol::HelloResult =
        serde_json::from_value(hello.result.unwrap()).unwrap();
    assert!(hello
        .features
        .iter()
        .any(|feature| feature == muxlane_core::protocol::features::PROJECT_CREATE));

    let missing = dir.path().join("rpc-missing");
    let response = rpc_call(
        &sock,
        methods::PROJECT_ADD,
        serde_json::json!({"path": missing}),
    )
    .await;
    assert_eq!(
        response.error.unwrap().code,
        muxlane_core::protocol::error_codes::PATH_NOT_FOUND
    );
    assert!(!missing.exists());
    assert!(state.read().await.snapshot().projects.is_empty());

    let nested = dir.path().join("rpc/new/nested");
    let response = rpc_call(
        &sock,
        methods::PROJECT_ADD,
        serde_json::json!({"path": nested, "create_if_missing": true}),
    )
    .await;
    let project: Project = serde_json::from_value(response.result.unwrap()).unwrap();
    assert_eq!(project.path, nested.canonicalize().unwrap());
    assert!(nested.is_dir());

    let file = dir.path().join("rpc-file");
    std::fs::write(&file, "not a directory").unwrap();
    let response = rpc_call(
        &sock,
        methods::PROJECT_ADD,
        serde_json::json!({"path": file, "create_if_missing": true}),
    )
    .await;
    assert_eq!(
        response.error.unwrap().code,
        muxlane_core::protocol::error_codes::NOT_A_DIRECTORY
    );

    let duplicate = rpc_call(
        &sock,
        methods::PROJECT_ADD,
        serde_json::json!({"path": nested, "create_if_missing": false}),
    )
    .await;
    let duplicate: Project = serde_json::from_value(duplicate.result.unwrap()).unwrap();
    assert_eq!(project.id, duplicate.id);
    assert_eq!(state.read().await.snapshot().projects.len(), 1);
}

#[tokio::test]
async fn unix_socket_skips_pair_and_lists_installed_presets() {
    let (_server, sock, _state, _dirty, dir) = spawn_server().await;
    let project_dir = dir.path().join("listed");
    std::fs::create_dir_all(&project_dir).unwrap();
    let added = rpc_call(
        &sock,
        methods::PROJECT_ADD,
        serde_json::json!({"path": project_dir, "create_if_missing": false}),
    )
    .await;
    let project: Project = serde_json::from_value(added.result.unwrap()).unwrap();

    let hello = rpc_call(&sock, methods::SYSTEM_HELLO, serde_json::json!({})).await;
    let hello: muxlane_core::protocol::HelloResult =
        serde_json::from_value(hello.result.unwrap()).unwrap();
    assert!(hello
        .features
        .iter()
        .any(|feature| feature == muxlane_core::protocol::features::PAIR));
    assert!(hello
        .features
        .iter()
        .any(|feature| feature == muxlane_core::protocol::features::PRESET_LIST));

    let listed = rpc_call(
        &sock,
        methods::PRESET_LIST,
        serde_json::json!({"project": project.id}),
    )
    .await;
    let presets: Vec<muxlane_core::AgentPreset> =
        serde_json::from_value(listed.result.unwrap()).unwrap();
    assert!(presets.iter().any(|preset| preset.id == "shell"));

    let unpaired = rpc_call(
        &sock,
        methods::PAIR_BEGIN,
        serde_json::json!({"host_id": "other-machine", "device": "phone"}),
    )
    .await;
    assert_eq!(unpaired.error.unwrap().code, "unauthorized");

    let still_works = rpc_call(&sock, methods::STATE_LIST, serde_json::json!(null)).await;
    assert!(still_works.error.is_none());
}

#[tokio::test]
async fn remote_term_input_reaches_pty_and_project_add_validates_path() {
    let (server, sock, state, _dirty, dir) = spawn_server().await;
    let agent = launch_agent(&server, &state, "read line; echo REMOTE:$line; sleep 5").await;
    let mut conn = BufReader::new(UnixStream::connect(&sock).await.unwrap());
    write_frame(
        &mut conn,
        &Request {
            id: 50,
            method: methods::TERM_INPUT.into(),
            params: serde_json::to_value(muxlane_core::protocol::TermInputParams {
                agent: agent.clone(),
                data_b64: muxlane_core::protocol::b64_encode(b"hello\n"),
            })
            .unwrap(),
        },
    )
    .await
    .unwrap();
    let _: Response = serde_json::from_value(read_frame(&mut conn).await.unwrap()).unwrap();
    tokio::time::sleep(std::time::Duration::from_millis(200)).await;
    let replay = server.session(&agent).await.unwrap().replay_snapshot();
    assert!(String::from_utf8_lossy(&replay).contains("REMOTE:hello"));

    let project_dir = dir.path().join("remote-project");
    std::fs::create_dir_all(&project_dir).unwrap();
    write_frame(
        &mut conn,
        &Request {
            id: 51,
            method: methods::PROJECT_ADD.into(),
            params: serde_json::json!({ "path": project_dir }),
        },
    )
    .await
    .unwrap();
    // 提交型输入会先广播 agent.status_changed（working）事件，读响应时跳过事件帧。
    let response: Response = loop {
        let value = read_frame(&mut conn).await.unwrap();
        if value.get("event").is_some() {
            continue;
        }
        break serde_json::from_value(value).unwrap();
    };
    let project: Project = serde_json::from_value(response.result.unwrap()).unwrap();
    assert_eq!(project.name, "remote-project");
    assert!(state
        .read()
        .await
        .snapshot()
        .projects
        .iter()
        .any(|item| item.id == project.id));
}

#[tokio::test]
async fn project_delete_destroys_scoped_sessions_and_state() {
    let (server, sock, state, _dirty, _dir) = spawn_server().await;
    let agent = launch_agent(&server, &state, "sleep 30").await;
    let mut conn = BufReader::new(UnixStream::connect(&sock).await.unwrap());
    write_frame(
        &mut conn,
        &Request {
            id: 40,
            method: methods::PROJECT_DELETE.into(),
            params: serde_json::json!({ "project": "p_test" }),
        },
    )
    .await
    .unwrap();
    let response: Response = serde_json::from_value(read_frame(&mut conn).await.unwrap()).unwrap();
    let result: muxlane_core::protocol::DeleteScopeResult =
        serde_json::from_value(response.result.unwrap()).unwrap();
    assert_eq!(result.destroyed_agents, vec![agent]);
    assert!(state.read().await.snapshot().projects.is_empty());
    assert!(state.read().await.snapshot().agents.is_empty());
    assert_eq!(server.session_count().await, 0);
}

#[tokio::test]
async fn state_list_returns_snapshot() {
    let (srv, sock, state, _dirty, _dir) = spawn_server().await;
    let _agent = launch_agent(&srv, &state, "sleep 5").await;

    let conn = BufReader::new(UnixStream::connect(&sock).await.unwrap());
    let mut conn = conn;
    write_frame(
        &mut conn,
        &Request {
            id: 1,
            method: methods::STATE_LIST.into(),
            params: serde_json::json!(null),
        },
    )
    .await
    .unwrap();
    let resp: Response = serde_json::from_value(read_frame(&mut conn).await.unwrap()).unwrap();
    assert_eq!(resp.id, 1);
    let snap: muxlane_core::model::Snapshot = serde_json::from_value(resp.result.unwrap()).unwrap();
    assert_eq!(snap.machine.as_ref().unwrap().name, "test-box");
    assert_eq!(snap.projects.len(), 1);
    assert_eq!(snap.agents.len(), 1);
}

#[tokio::test]
async fn term_subscribe_replay_and_incremental() {
    let (srv, sock, state, _dirty, _dir) = spawn_server().await;
    let agent = launch_agent(
        &srv,
        &state,
        "echo first-out; sleep 1; echo second-out; sleep 5",
    )
    .await;

    // 等 first-out 出现（回放缓冲里）
    tokio::time::sleep(std::time::Duration::from_millis(300)).await;

    let conn = BufReader::new(UnixStream::connect(&sock).await.unwrap());
    let mut conn = conn;
    write_frame(
        &mut conn,
        &Request {
            id: 2,
            method: methods::TERM_SUBSCRIBE.into(),
            params: serde_json::json!({ "agent": agent }),
        },
    )
    .await
    .unwrap();
    let resp: Response = serde_json::from_value(read_frame(&mut conn).await.unwrap()).unwrap();
    let result: muxlane_core::protocol::TermSubscribeResult =
        serde_json::from_value(resp.result.unwrap()).unwrap();
    let replay = muxlane_core::protocol::b64_decode(&result.replay_b64).unwrap();
    assert!(
        replay.windows(9).any(|w| w == b"first-out"),
        "replay covers history"
    );

    // 增量：等 second-out 通过订阅流到达
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
    let mut got_incremental = false;
    while std::time::Instant::now() < deadline {
        let frame =
            tokio::time::timeout(std::time::Duration::from_millis(500), read_frame(&mut conn))
                .await;
        match frame {
            Ok(Ok(v)) => {
                if v["event"] == events::TERM_DATA {
                    let data = muxlane_core::protocol::b64_decode(
                        v["params"]["data_b64"].as_str().unwrap(),
                    )
                    .unwrap();
                    if data.windows(10).any(|w| w == b"second-out") {
                        got_incremental = true;
                        break;
                    }
                }
            }
            Ok(Err(e)) => {
                eprintln!("DEBUG frame err: {e:?}");
                break;
            }
            Err(_) => {
                continue;
            } // timeout：继续等下一个事件
        }
    }
    assert!(
        got_incremental,
        "incremental term.data delivers later output"
    );
}

#[tokio::test]
async fn events_subscribe_receives_status_change() {
    let (srv, sock, state, _dirty, _dir) = spawn_server().await;
    let agent = launch_agent(&srv, &state, "sleep 10").await;

    let conn = BufReader::new(UnixStream::connect(&sock).await.unwrap());
    let mut conn = conn;
    write_frame(
        &mut conn,
        &Request {
            id: 3,
            method: methods::EVENTS_SUBSCRIBE.into(),
            params: serde_json::json!(null),
        },
    )
    .await
    .unwrap();
    let resp: Response = serde_json::from_value(read_frame(&mut conn).await.unwrap()).unwrap();
    assert!(resp.result.is_some());

    // 从另一连接上报 hook → 本连接应收到状态事件
    let token = srv.hook_token(&agent);
    let conn2 = BufReader::new(UnixStream::connect(&sock).await.unwrap());
    let mut conn2 = conn2;
    write_frame(&mut conn2, &Request {
        id: 9,
        method: methods::AGENT_REPORT.into(),
        params: serde_json::json!({ "token": token, "agent": agent, "event": "done", "message": "unit-test done" }),
    }).await.unwrap();
    let resp2: Response = serde_json::from_value(read_frame(&mut conn2).await.unwrap()).unwrap();
    assert!(resp2.result.is_some());

    // conn 收事件：先是订阅确认时的 state.changed，然后 agent.status_changed
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(3);
    let mut got = None;
    while std::time::Instant::now() < deadline {
        match tokio::time::timeout(std::time::Duration::from_millis(500), read_frame(&mut conn))
            .await
        {
            Ok(Ok(v)) => {
                if v["event"] == events::AGENT_STATUS {
                    got = Some(v);
                    break;
                }
            }
            Ok(Err(e)) => {
                eprintln!("DEBUG frame err: {e:?}");
                break;
            }
            Err(_) => {
                continue;
            }
        }
    }
    let ev: EventMsg =
        serde_json::from_value(got.expect("should receive agent.status_changed")).unwrap();
    assert_eq!(ev.params["to"], "done");
}

#[tokio::test]
async fn unknown_agent_subscribe_errors() {
    let (_srv, sock, _state, _dirty, _dir) = spawn_server().await;
    let conn = BufReader::new(UnixStream::connect(&sock).await.unwrap());
    let mut conn = conn;
    write_frame(
        &mut conn,
        &Request {
            id: 4,
            method: methods::TERM_SUBSCRIBE.into(),
            params: serde_json::json!({ "agent": "shell_nope" }),
        },
    )
    .await
    .unwrap();
    let resp: Response = serde_json::from_value(read_frame(&mut conn).await.unwrap()).unwrap();
    assert_eq!(resp.error.unwrap().code, "no_such_agent");
}

#[tokio::test]
async fn hook_rejects_invalid_token() {
    let (srv, sock, state, _dirty, _dir) = spawn_server().await;
    let agent = launch_agent(&srv, &state, "sleep 10").await;
    let mut conn = BufReader::new(UnixStream::connect(&sock).await.unwrap());
    write_frame(
        &mut conn,
        &Request {
            id: 10,
            method: methods::AGENT_REPORT.into(),
            params: serde_json::json!({
                "token": "v1:9999999999:invalid",
                "agent": agent,
                "event": "done"
            }),
        },
    )
    .await
    .unwrap();
    let resp: Response = serde_json::from_value(read_frame(&mut conn).await.unwrap()).unwrap();
    assert_eq!(resp.error.unwrap().code, "unauthorized");
}

#[tokio::test]
async fn node_hook_script_reports_with_env_identity() {
    if std::process::Command::new("node")
        .arg("--version")
        .output()
        .is_err()
    {
        return;
    }
    let (srv, sock, state, _dirty, dir) = spawn_server().await;
    let agent = launch_agent(&srv, &state, "sleep 10").await;
    let script = dir.path().join("report.mjs");
    std::fs::write(&script, muxlane_core::hook::REPORT_SCRIPT).unwrap();
    let token = srv.hook_token(&agent);
    let mut child = tokio::process::Command::new("node")
        .arg(&script)
        .arg("done")
        .env("MUXLANE_SOCKET", &sock)
        .env("MUXLANE_AGENT_ID", &agent)
        .env("MUXLANE_HOOK_TOKEN", token)
        .stdin(std::process::Stdio::piped())
        .spawn()
        .unwrap();
    use tokio::io::AsyncWriteExt;
    child
        .stdin
        .as_mut()
        .unwrap()
        .write_all(b"{}\n")
        .await
        .unwrap();
    child.stdin.take();
    let status = tokio::time::timeout(std::time::Duration::from_secs(3), child.wait())
        .await
        .expect("hook exits")
        .unwrap();
    assert!(status.success());
    for _ in 0..20 {
        if state.read().await.snapshot().agents[0].status == AgentStatus::Done {
            return;
        }
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
    panic!("node hook did not update agent state");
}

#[tokio::test]
async fn partial_request_survives_interleaved_event() {
    use tokio::io::AsyncWriteExt;
    let (srv, sock, _state, dirty, _dir) = spawn_server().await;
    let mut conn = BufReader::new(UnixStream::connect(&sock).await.unwrap());
    // 开事件订阅。
    write_frame(
        &mut conn,
        &Request {
            id: 1,
            method: methods::EVENTS_SUBSCRIBE.into(),
            params: serde_json::json!(null),
        },
    )
    .await
    .unwrap();
    let _resp: Response = serde_json::from_value(read_frame(&mut conn).await.unwrap()).unwrap();
    // 消耗初始 state.changed。
    let _ = read_frame(&mut conn).await.unwrap();

    // 分两段写 state.list，在中间触发 dirty event；半帧必须留在 reader task 的缓冲中。
    conn.write_all(b"{\"id\":42,\"method\":\"state.")
        .await
        .unwrap();
    dirty.bump();
    tokio::time::sleep(std::time::Duration::from_millis(30)).await;
    conn.write_all(b"list\"}\n").await.unwrap();

    let mut got_response = false;
    for _ in 0..4 {
        let v = tokio::time::timeout(std::time::Duration::from_secs(1), read_frame(&mut conn))
            .await
            .unwrap()
            .unwrap();
        if v.get("id").and_then(|v| v.as_u64()) == Some(42) {
            let resp: Response = serde_json::from_value(v).unwrap();
            assert!(resp.result.is_some());
            got_response = true;
            break;
        }
    }
    assert!(
        got_response,
        "partial state.list response arrives after interleaved event"
    );
    drop(srv);
}

#[tokio::test]
async fn second_server_cannot_unlink_active_socket() {
    let dir = tempfile::tempdir().unwrap();
    let sock = dir.path().join("same.sock");
    let mk_state = || {
        Arc::new(RwLock::new(ServerState::new(MachineInfo {
            machine_id: muxlane_core::model::new_id("m"),
            name: "box".into(),
            os: "linux".into(),
            version: "0.1".into(),
        })))
    };
    let first = MuxlaneServer::new(sock.clone(), mk_state(), DirtyFlag::new());
    let _first_task = AbortOnDrop(tokio::spawn(async move {
        let _ = first.serve().await;
    }));
    for _ in 0..50 {
        if UnixStream::connect(&sock).await.is_ok() {
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    }
    let second = MuxlaneServer::new(sock.clone(), mk_state(), DirtyFlag::new());
    let result = tokio::time::timeout(std::time::Duration::from_secs(1), second.serve())
        .await
        .expect("second returns promptly");
    assert!(result.is_err());
    // 第一台仍可连接。
    assert!(UnixStream::connect(&sock).await.is_ok());
}

#[tokio::test]
async fn connection_drop_cleans_terminal_subscriptions() {
    let (srv, sock, state, _dirty, _dir) = spawn_server().await;
    let agent = launch_agent(&srv, &state, "sleep 10").await;
    let mut conn = BufReader::new(UnixStream::connect(&sock).await.unwrap());
    write_frame(
        &mut conn,
        &Request {
            id: 77,
            method: methods::TERM_SUBSCRIBE.into(),
            params: serde_json::json!({"agent": agent}),
        },
    )
    .await
    .unwrap();
    let _ = read_frame(&mut conn).await.unwrap();
    assert_eq!(srv.subscription_count().await, 1);
    drop(conn);
    for _ in 0..20 {
        if srv.subscription_count().await == 0 {
            return;
        }
        tokio::time::sleep(std::time::Duration::from_millis(25)).await;
    }
    panic!("subscription leaked after connection close");
}

#[tokio::test]
async fn agent_delete_kills_and_cleans_state() {
    let (srv, sock, state, _dirty, _dir) = spawn_server().await;
    let agent = launch_agent(&srv, &state, "sleep 60").await;
    let mut events = BufReader::new(UnixStream::connect(&sock).await.unwrap());
    write_frame(
        &mut events,
        &Request {
            id: 1,
            method: methods::EVENTS_SUBSCRIBE.into(),
            params: serde_json::json!(null),
        },
    )
    .await
    .unwrap();
    let _ = read_frame(&mut events).await.unwrap(); // response
    let _ = read_frame(&mut events).await.unwrap(); // initial dirty

    let mut rpc = BufReader::new(UnixStream::connect(&sock).await.unwrap());
    write_frame(
        &mut rpc,
        &Request {
            id: 2,
            method: methods::AGENT_DELETE.into(),
            params: serde_json::json!({"agent": agent}),
        },
    )
    .await
    .unwrap();
    let resp: Response = serde_json::from_value(read_frame(&mut rpc).await.unwrap()).unwrap();
    assert!(resp.result.is_some());
    assert!(srv.session(&agent).await.is_none());
    assert!(!state
        .read()
        .await
        .snapshot()
        .agents
        .iter()
        .any(|a| a.id == agent));
    assert!(!state.read().await.snapshot().projects[0]
        .agents
        .contains(&agent));
    let ev = tokio::time::timeout(std::time::Duration::from_secs(1), read_frame(&mut events))
        .await
        .unwrap()
        .unwrap();
    assert_eq!(ev["event"], muxlane_core::protocol::events::STATE_CHANGED);
}

/// 无 Tokio 上下文的极简 block_on（noop waker + 有界轮询）。
/// 模拟 app 侧 GPUI background executor 线程：future 可正常驱动，
/// 但线程本地没有 Tokio runtime（Handle::current() 会 panic）。
fn block_on_detached<F: std::future::Future>(fut: F) -> F::Output {
    use std::task::{Context, Poll, Waker};
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(10);
    let mut cx = Context::from_waker(Waker::noop());
    let mut fut = std::pin::pin!(fut);
    loop {
        match fut.as_mut().poll(&mut cx) {
            Poll::Ready(value) => return value,
            Poll::Pending => {
                assert!(
                    std::time::Instant::now() < deadline,
                    "detached future timed out"
                );
                std::thread::sleep(std::time::Duration::from_millis(1));
            }
        }
    }
}

fn tmux_session_exists(name: &str) -> bool {
    std::process::Command::new("tmux")
        .args(["-L", "muxlane", "has-session", "-t", &format!("={name}")])
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .status()
        .is_ok_and(|status| status.success())
}

struct KillTmuxSessionOnDrop(String);

impl Drop for KillTmuxSessionOnDrop {
    fn drop(&mut self) {
        let _ = std::process::Command::new("tmux")
            .args(["-L", "muxlane", "kill-session", "-t"])
            .arg(format!("={}", self.0))
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status();
    }
}

/// 回归：app 在 GPUI background executor（非 Tokio 线程）里直接调用
/// spawn_agent / delete_agent，内部必须用 server 持有的 runtime handle，
/// 不能 tokio::task::spawn_blocking（依赖 Handle::current()，进程直接 abort）。
#[test]
fn spawn_and_delete_agent_from_non_tokio_thread() {
    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .unwrap();
    let dir = tempfile::tempdir().unwrap();
    let (server, state) = rt.block_on(async {
        let state = Arc::new(RwLock::new(ServerState::new(MachineInfo {
            machine_id: "m_test".into(),
            name: "test-box".into(),
            os: "linux".into(),
            version: "0.1.0".into(),
        })));
        state.write().await.add_project(Project {
            id: "p_test".into(),
            name: "testproj".into(),
            path: "/tmp/testproj".into(),
            branch: None,
            agents: vec![],
        });
        (
            MuxlaneServer::new(
                dir.path().join("muxlane.sock"),
                Arc::clone(&state),
                DirtyFlag::new(),
            ),
            state,
        )
    });

    // 在全新的 std 线程（保证无线程本地 runtime）上驱动 spawn_agent
    let srv = Arc::clone(&server);
    let spawned = std::thread::spawn(move || {
        block_on_detached(async move {
            srv.spawn_agent(muxlane_core::protocol::AgentSpawnParams {
                project: "p_test".into(),
                agent_type: Some(AgentType::Shell),
                program: Some("bash".into()),
                args: Some(vec!["-c".into(), "sleep 30".into()]),
                env: None,
                preset_name: None,
                worktree: None,
            })
            .await
        })
    })
    .join()
    .expect("caller thread panicked")
    .expect("spawn_agent failed");
    let agent = spawned.id.clone();
    let tmux_name = spawned.tmux_session.clone().expect("tmux session name");
    assert!(!tmux_name.is_empty());
    let _tmux_cleanup = KillTmuxSessionOnDrop(tmux_name.clone());

    // `new-session -A` 客户端是异步建立的：等 tmux server 真正建好 session，
    // 否则 kill-session 会抢在创建之前（真实 app 里用户不可能这么快删除）。
    rt.block_on(async {
        for _ in 0..100 {
            if tmux_session_exists(&tmux_name) {
                return;
            }
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
        }
        panic!("tmux session never appeared");
    });

    // 同一线程模型驱动 delete_agent（destroy_sessions 内部也走 spawn_blocking）
    let srv = Arc::clone(&server);
    let id = agent.clone();
    let deleted =
        std::thread::spawn(move || block_on_detached(async move { srv.delete_agent(&id).await }))
            .join()
            .expect("caller thread panicked")
            .expect("delete_agent failed");
    assert!(deleted.failed_agents.is_empty());

    rt.block_on(async {
        assert!(server.session(&agent).await.is_none());
        assert!(!state
            .read()
            .await
            .snapshot()
            .agents
            .iter()
            .any(|a| a.id == agent));
    });
    assert!(!tmux_session_exists(&tmux_name));
}

/// Startup restore must publish exactly one state change for the whole batch, and the
/// resulting snapshot must already contain every restored session. The GUI relies on this
/// to reconcile its provisional layout against a complete set (not a half-restored one).
#[tokio::test]
async fn restore_sessions_publishes_one_batched_notification_with_all_sessions() {
    let (server, _sock, _state, _dirty, dir) = spawn_server().await;
    let project_dir = dir.path().join("restore-project");
    std::fs::create_dir(&project_dir).unwrap();
    let project = server
        .add_project(project_params(project_dir.display().to_string(), false))
        .await
        .unwrap();

    // Two live tmux sessions to restore from.
    let mut cleanups = Vec::new();
    let mut saved = Vec::new();
    for i in 0..2 {
        let spawned = server
            .spawn_agent(muxlane_core::protocol::AgentSpawnParams {
                project: project.id.clone(),
                agent_type: Some(AgentType::Shell),
                program: Some("bash".into()),
                args: Some(vec!["-c".into(), "sleep 30".into()]),
                env: None,
                preset_name: None,
                worktree: None,
            })
            .await
            .unwrap();
        let tmux = spawned.tmux_session.clone().unwrap();
        for _ in 0..100 {
            if tmux_session_exists(&tmux) {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
        }
        cleanups.push(KillTmuxSessionOnDrop(tmux.clone()));
        saved.push(muxlane_store::PersistedAgent {
            agent_id: format!("restored_{i}"),
            project_id: project.id.clone(),
            agent_type: AgentType::Shell,
            title: format!("restored {i}"),
            title_is_custom: i == 0,
            tmux_session: tmux,
            worktree: None,
            workdir: None,
        });
    }
    // Forget them from this server so restore has to re-attach.
    for spawned in server.snapshot().await.agents {
        server.sessions_forget_for_test(&spawned.id).await;
    }
    assert!(server.snapshot().await.agents.is_empty());

    let persisted = muxlane_store::PersistedApp {
        projects: vec![project.clone()],
        sessions: saved,
        ..Default::default()
    };
    let mut changes = server.subscribe_dirty();
    changes.borrow_and_update();
    server.restore_sessions(&persisted).await;

    tokio::time::timeout(std::time::Duration::from_secs(2), changes.changed())
        .await
        .expect("restore did not notify")
        .unwrap();
    // The very first notification already carries every restored session.
    let snapshot = server.snapshot().await;
    assert!(
        snapshot
            .agent(&"restored_0".into())
            .unwrap()
            .title_is_custom
    );
    assert!(
        !snapshot
            .agent(&"restored_1".into())
            .unwrap()
            .title_is_custom
    );
    let ids: std::collections::BTreeSet<_> = snapshot.agents.iter().map(|a| a.id.clone()).collect();
    assert_eq!(
        ids,
        ["restored_0".to_string(), "restored_1".to_string()]
            .into_iter()
            .collect()
    );
    // …and there is no second notification queued behind it.
    changes.borrow_and_update();
    assert!(
        tokio::time::timeout(std::time::Duration::from_millis(200), changes.changed())
            .await
            .is_err(),
        "restore must not notify once per session"
    );
}

#[tokio::test]
async fn restore_sessions_respawns_terminal_sessions_missing_after_reboot() {
    let (server, _sock, _state, _dirty, dir) = spawn_server().await;
    let project_dir = dir.path().join("reboot-project");
    std::fs::create_dir(&project_dir).unwrap();
    let project = server
        .add_project(project_params(project_dir.display().to_string(), false))
        .await
        .unwrap();
    let agent_id = muxlane_core::model::new_id("shell");
    let tmux = format!("muxlane-{agent_id}");
    assert!(!tmux_session_exists(&tmux));
    let persisted = muxlane_store::PersistedApp {
        projects: vec![project.clone()],
        sessions: vec![muxlane_store::PersistedAgent {
            agent_id: agent_id.clone(),
            project_id: project.id.clone(),
            agent_type: AgentType::Shell,
            title: "after reboot".into(),
            title_is_custom: true,
            tmux_session: tmux.clone(),
            worktree: None,
            workdir: None,
        }],
        ..Default::default()
    };
    server.restore_sessions(&persisted).await;
    let _cleanup = KillTmuxSessionOnDrop(tmux.clone());

    let snapshot = server.snapshot().await;
    let restored = snapshot
        .agent(&agent_id)
        .expect("dead terminal session must be respawned after reboot");
    assert_eq!(restored.title, "after reboot");
    assert!(restored.title_is_custom);
    assert_eq!(restored.agent_type, AgentType::Shell);
    assert_eq!(restored.tmux_session.as_deref(), Some(tmux.as_str()));
    assert!(server.session(&agent_id).await.is_some());
    for _ in 0..100 {
        if tmux_session_exists(&tmux) {
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    }
    assert!(
        tmux_session_exists(&tmux),
        "respawned tmux session never appeared"
    );
}

#[tokio::test]
async fn shell_foreground_agent_identity_tracks_process_entry_exit_and_reentry() {
    let (server, _socket, _state, _dirty, directory) = spawn_server().await;
    let project = server
        .add_project(project_params(
            directory.path().display().to_string(),
            false,
        ))
        .await
        .unwrap();
    let agent = server
        .spawn_agent(muxlane_core::protocol::AgentSpawnParams {
            project: project.id,
            agent_type: Some(AgentType::Shell),
            program: Some("/bin/bash".into()),
            args: Some(vec!["--noprofile".into(), "--norc".into(), "-i".into()]),
            env: Some(vec![("PS1".into(), "MUXLANE_TEST_READY> ".into())]),
            preset_name: Some("Shell".into()),
            worktree: None,
        })
        .await
        .unwrap();
    struct Cleanup(String);
    impl Drop for Cleanup {
        fn drop(&mut self) {
            let _ = std::process::Command::new("tmux")
                .args([
                    "-L",
                    "muxlane",
                    "kill-session",
                    "-t",
                    &format!("={}", self.0),
                ])
                .stdout(std::process::Stdio::null())
                .stderr(std::process::Stdio::null())
                .status();
        }
    }
    let _cleanup = Cleanup(agent.tmux_session.clone().unwrap());
    let session = server.session(&agent.id).await.unwrap();
    // Wait for the real interactive shell, then run synthetic foreground processes
    // with Agent argv[0] names. No installed Agent, API request, or credentials needed.
    tokio::time::timeout(std::time::Duration::from_secs(5), async {
        loop {
            if String::from_utf8_lossy(&session.replay_tail(4096)).contains("MUXLANE_TEST_READY>") {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
        }
    })
    .await
    .unwrap();
    for (command, kind, title) in [
        (
            "/bin/bash -c 'exec -a pi /bin/sleep 30'\r",
            AgentType::Pi,
            "Pi",
        ),
        (
            "/bin/bash -c 'exec -a pie /bin/sleep 30'\r",
            AgentType::Pie,
            "Pie",
        ),
        (
            "/bin/bash -c 'exec -a codex /bin/sleep 30'\r",
            AgentType::Codex,
            "Codex",
        ),
    ] {
        session.write_input(command.as_bytes());
        tokio::time::timeout(std::time::Duration::from_secs(20), async {
            loop {
                server.maintain_sessions().await;
                let snapshot = server.snapshot().await;
                if snapshot.agent(&agent.id).unwrap().agent_type == kind {
                    assert_eq!(snapshot.agent(&agent.id).unwrap().title, title);
                    break;
                }
                tokio::time::sleep(std::time::Duration::from_millis(200)).await;
            }
        })
        .await
        .expect("foreground Agent was not recognized");
        session.write_input(b"\x03");
        tokio::time::timeout(std::time::Duration::from_secs(20), async {
            loop {
                server.maintain_sessions().await;
                let snapshot = server.snapshot().await;
                let instance = snapshot.agent(&agent.id).unwrap();
                if instance.agent_type == AgentType::Shell {
                    assert_eq!(instance.title, "Shell");
                    assert_eq!(instance.status, AgentStatus::Idle);
                    assert!(instance.seen);
                    break;
                }
                tokio::time::sleep(std::time::Duration::from_millis(200)).await;
            }
        })
        .await
        .expect("exited Agent did not return to Shell");
    }
    assert!(server
        .delete_agent(&agent.id)
        .await
        .unwrap()
        .failed_agents
        .is_empty());
}

#[tokio::test]
async fn lan_ws_pair_e2ee_upgrade_and_rejects_plaintext_downgrade() {
    use futures_util::{SinkExt, StreamExt};
    use muxlane_core::e2ee::{random_nonce16, E2eeEnvelope, E2eeKeyPair, E2eeRole, E2eeSession};
    use muxlane_core::protocol::{
        b64_decode, b64_encode, features, E2eeUpgradeParams, E2eeUpgradeResult, HelloResult,
        PairBeginResult,
    };
    use tokio_tungstenite::tungstenite::Message;

    let (server, _sock, _state, _dirty, _dir) = spawn_server().await;
    let lan_url = server
        .start_lan_ws_on("127.0.0.1:0", true)
        .await
        .unwrap()
        .expect("loopback-allowed lan url should exist");
    assert!(lan_url.starts_with("ws://127.0.0.1:"));
    assert_eq!(server.lan_ws_url().as_deref(), Some(lan_url.as_str()));

    let (ws, _) = tokio_tungstenite::connect_async(&lan_url)
        .await
        .expect("connect lan ws");
    let (mut sink, mut stream) = ws.split();

    let pair_req = Request {
        id: 1,
        method: methods::PAIR_BEGIN.into(),
        params: serde_json::json!({
            "host_id": "m_test",
            "device": "android_test",
        }),
    };
    sink.send(Message::Text(
        serde_json::to_string(&pair_req).unwrap().into(),
    ))
    .await
    .unwrap();
    let pair_frame = stream.next().await.unwrap().unwrap();
    let pair_resp: Response = serde_json::from_str(pair_frame.to_text().unwrap()).unwrap();
    assert!(pair_resp.error.is_none(), "{:?}", pair_resp.error);
    let pair_res: PairBeginResult = serde_json::from_value(pair_resp.result.unwrap()).unwrap();
    assert_eq!(pair_res.lan_ws_url.as_deref(), Some(lan_url.as_str()));
    assert!(!pair_res.token.is_empty());

    let client_kp = E2eeKeyPair::generate();
    let client_nonce = random_nonce16();
    let up_req = Request {
        id: 2,
        method: methods::E2EE_UPGRADE.into(),
        params: serde_json::to_value(E2eeUpgradeParams {
            client_pubkey_b64: b64_encode(client_kp.public_bytes()),
            client_nonce_b64: b64_encode(&client_nonce),
        })
        .unwrap(),
    };
    sink.send(Message::Text(
        serde_json::to_string(&up_req).unwrap().into(),
    ))
    .await
    .unwrap();
    let up_frame = stream.next().await.unwrap().unwrap();
    let up_resp: Response = serde_json::from_str(up_frame.to_text().unwrap()).unwrap();
    assert!(up_resp.error.is_none(), "{:?}", up_resp.error);
    let up_res: E2eeUpgradeResult = serde_json::from_value(up_resp.result.unwrap()).unwrap();
    assert_eq!(up_res.cipher, "aes-256-gcm");

    let mut client_e2ee = E2eeSession::derive(
        E2eeRole::Client,
        client_kp,
        &b64_decode(&up_res.server_pubkey_b64).unwrap(),
        &pair_res.token,
        &client_nonce,
        &b64_decode(&up_res.server_nonce_b64).unwrap(),
    )
    .unwrap();

    let hello_req = Request {
        id: 3,
        method: methods::SYSTEM_HELLO.into(),
        params: serde_json::json!({}),
    };
    let hello_env = client_e2ee.seal_json(&hello_req).unwrap();
    sink.send(Message::Text(
        serde_json::to_string(&hello_env).unwrap().into(),
    ))
    .await
    .unwrap();
    let enc_frame = stream.next().await.unwrap().unwrap();
    let env: E2eeEnvelope = serde_json::from_str(enc_frame.to_text().unwrap()).unwrap();
    let pt = client_e2ee.open(&env).unwrap();
    let hello_resp: Response = serde_json::from_slice(&pt).unwrap();
    assert!(hello_resp.error.is_none(), "{:?}", hello_resp.error);
    let hello: HelloResult = serde_json::from_value(hello_resp.result.unwrap()).unwrap();
    assert_eq!(hello.lan_ws_url.as_deref(), Some(lan_url.as_str()));
    assert!(hello.features.iter().any(|f| f == features::E2EE));

    // Plaintext downgrade after e2ee.upgrade must be rejected.
    let plain_req = Request {
        id: 4,
        method: methods::STATE_LIST.into(),
        params: serde_json::json!({}),
    };
    sink.send(Message::Text(
        serde_json::to_string(&plain_req).unwrap().into(),
    ))
    .await
    .unwrap();
    let err_frame = stream.next().await.unwrap().unwrap();
    let err_env: E2eeEnvelope = serde_json::from_str(err_frame.to_text().unwrap()).unwrap();
    let err_pt = client_e2ee.open(&err_env).unwrap();
    let err_resp: Response = serde_json::from_slice(&err_pt).unwrap();
    assert_eq!(
        err_resp.error.as_ref().map(|e| e.code.as_str()),
        Some("e2ee_required")
    );
}

#[tokio::test]
async fn bot_rpc_lifecycle_save_trigger_runs_and_persists() {
    if std::process::Command::new("node")
        .arg("--version")
        .output()
        .is_err()
    {
        return;
    }
    let (server, sock, _state, _dirty, dir) = spawn_server().await;
    let state_path = dir.path().join("state.json");
    server.set_persistence_path(state_path.clone());

    let repo = dir.path().join("proj");
    std::fs::create_dir_all(&repo).unwrap();
    let script = dir.path().join("bot_mock_pi.mjs");
    std::fs::write(
        &script,
        r#"
let buf = "";
process.stdin.setEncoding("utf8");
const send = (o) => process.stdout.write(JSON.stringify(o) + "\n");
process.stdin.on("data", (chunk) => {
  buf += chunk;
  let idx;
  while ((idx = buf.indexOf("\n")) !== -1) {
    const line = buf.slice(0, idx).trim();
    buf = buf.slice(idx + 1);
    if (!line) continue;
    const msg = JSON.parse(line);
    if (msg.type === "get_state") {
      send({ id: msg.id, type: "response", command: "get_state", success: true, data: { sessionId: "b-rpc", isStreaming: false } });
    } else if (msg.type === "get_available_models") {
      send({ id: msg.id, type: "response", command: "get_available_models", success: true, data: { models: [] } });
    } else if (msg.type === "get_available_thinking_levels") {
      send({ id: msg.id, type: "response", command: "get_available_thinking_levels", success: true, data: { levels: [] } });
    } else if (msg.type === "prompt") {
      send({ id: msg.id, type: "response", command: "prompt", success: true, data: { disposition: "started" } });
      send({ type: "agent_start" });
      send({ type: "turn_start" });
      send({ type: "message_start", message: { role: "assistant", content: [] } });
      send({ type: "message_update", assistantMessageEvent: { type: "text_delta", contentIndex: 0, delta: "Integration bot done." } });
      send({ type: "message_end", message: { role: "assistant", content: [{ type: "text", text: "Integration bot done." }] } });
      send({ type: "agent_settled", aborted: false });
    }
  }
});
"#,
    )
    .unwrap();

    let add_resp = rpc_call(
        &sock,
        methods::PROJECT_ADD,
        serde_json::json!({ "path": repo.to_string_lossy(), "create_if_missing": false }),
    )
    .await;
    let project: Project = serde_json::from_value(add_resp.result.unwrap()).unwrap();

    let mut bot = muxlane_core::BotDefinition::new(
        "bot_int".into(),
        "Integration Bot".into(),
        project.id.clone(),
    );
    bot.program = Some("node".into());
    bot.args = vec![script.to_string_lossy().into_owned()];
    bot.permission = muxlane_core::BotPermissionProfile::FullAuto;
    bot.isolated_worktree = false;
    bot.triggers = vec![
        muxlane_core::BotTrigger::Cron {
            expr: "*/15 * * * *".into(),
        },
        muxlane_core::BotTrigger::Webhook {
            secret: Some("sec".into()),
        },
    ];

    let save_resp = rpc_call(
        &sock,
        methods::BOT_SAVE,
        serde_json::to_value(muxlane_core::protocol::BotSaveParams { bot }).unwrap(),
    )
    .await;
    assert!(save_resp.error.is_none(), "{:?}", save_resp.error);

    let list_resp = rpc_call(&sock, methods::BOT_LIST, serde_json::json!({})).await;
    let list: muxlane_core::protocol::BotListResult =
        serde_json::from_value(list_resp.result.unwrap()).unwrap();
    assert_eq!(list.bots.len(), 1);
    assert_eq!(list.bots[0].id, "bot_int");

    let trig_resp = rpc_call(
        &sock,
        methods::BOT_TRIGGER,
        serde_json::to_value(muxlane_core::protocol::BotTriggerParams {
            bot_id: "bot_int".into(),
            source: Some("manual".into()),
            payload: Some("run smoke".into()),
        })
        .unwrap(),
    )
    .await;
    assert!(trig_resp.error.is_none(), "{:?}", trig_resp.error);

    tokio::time::timeout(std::time::Duration::from_secs(10), async {
        loop {
            let runs_resp = rpc_call(
                &sock,
                methods::BOT_RUNS,
                serde_json::json!({ "bot_id": "bot_int", "limit": 10 }),
            )
            .await;
            let runs: muxlane_core::protocol::BotRunsResult =
                serde_json::from_value(runs_resp.result.unwrap()).unwrap();
            if runs
                .runs
                .first()
                .is_some_and(|r| r.status == muxlane_core::BotRunStatus::Succeeded)
            {
                assert_eq!(
                    runs.runs[0].summary.as_deref(),
                    Some("Integration bot done.")
                );
                assert!(runs.runs[0].agent_id.is_some());
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
        }
    })
    .await
    .expect("bot run did not complete");

    let del_resp = rpc_call(
        &sock,
        methods::BOT_DELETE,
        serde_json::json!({ "bot_id": "bot_int" }),
    )
    .await;
    assert_eq!(del_resp.result.unwrap()["ok"].as_bool(), Some(true));
}

#[tokio::test]
async fn pty_bridge_syncs_live_terminal_and_chat_two_way_via_rpc() {
    use std::io::Write;

    let (srv, sock, _state, _dirty, dir) = spawn_server().await;
    let project = srv
        .add_project(project_params(dir.path().display().to_string(), false))
        .await
        .unwrap();

    // Spawn an interactive PTY labeled as Pi that simply echoes stdin lines so we can verify
    // Chat -> PTY injection without invoking an external LLM binary.
    let agent = srv
        .spawn_agent(muxlane_core::protocol::AgentSpawnParams {
            project: project.id.clone(),
            agent_type: Some(AgentType::Pi),
            program: Some("/bin/sh".into()),
            args: Some(vec![
                "-c".into(),
                "echo PTY_BRIDGE_READY; while IFS= read -r line; do printf 'GOT:%s\\n' \"$line\"; done".into(),
            ]),
            env: None,
            preset_name: Some("Pi".into()),
            worktree: None,
        })
        .await
        .unwrap();
    let _cleanup = agent.tmux_session.clone().map(KillTmuxSessionOnDrop);

    let session = srv.session(&agent.id).await.unwrap();
    tokio::time::timeout(std::time::Duration::from_secs(5), async {
        loop {
            if String::from_utf8_lossy(&session.replay_tail(4096)).contains("PTY_BRIDGE_READY") {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(25)).await;
        }
    })
    .await
    .expect("PTY bridge echo loop did not start");

    // 1. chat.list exposes the live PTY agent as an interactive Bridge session.
    let list_resp = rpc_call(&sock, methods::CHAT_LIST, serde_json::json!({})).await;
    let list: muxlane_core::protocol::ChatListResult =
        serde_json::from_value(list_resp.result.unwrap()).unwrap();
    let summary = list
        .sessions
        .iter()
        .find(|s| s.agent == agent.id)
        .expect("live Pi PTY must appear in chat.list");
    assert_eq!(
        summary.meta.driver,
        muxlane_core::SessionDriverMode::TerminalPty
    );
    assert!(summary.meta.supports_chat_input);
    assert!(summary.meta.has_pty);

    // 2. Subscribe to chat timeline over RPC.
    let mut sub_conn = BufReader::new(UnixStream::connect(&sock).await.unwrap());
    write_frame(
        &mut sub_conn,
        &Request {
            id: 10,
            method: methods::CHAT_SUBSCRIBE.into(),
            params: serde_json::json!({ "agent": agent.id }),
        },
    )
    .await
    .unwrap();
    let sub_resp: Response =
        serde_json::from_value(read_frame(&mut sub_conn).await.unwrap()).unwrap();
    assert!(sub_resp.error.is_none(), "{:?}", sub_resp.error);

    // 3. Report session_file via agent.report (same side-channel Pi extension uses).
    let jsonl = dir.path().join("bridge-session.jsonl");
    std::fs::write(
        &jsonl,
        concat!(r#"{"type":"session","version":3,"id":"bridge-s1"}"#, "\n"),
    )
    .unwrap();
    let hook_token = srv.hook_token(&agent.id);
    let hook_resp = rpc_call(
        &sock,
        methods::AGENT_REPORT,
        serde_json::json!({
            "token": hook_token,
            "agent": agent.id,
            "event": "meta",
            "message": "",
            "session_id": "bridge-s1",
            "session_file": jsonl.display().to_string(),
            "model": "anthropic/sonnet"
        }),
    )
    .await;
    assert!(hook_resp.error.is_none(), "{:?}", hook_resp.error);

    // 4. Send a chat prompt via chat.send -> verify bytes land inside the live PTY!
    let send_resp = rpc_call(
        &sock,
        methods::CHAT_SEND,
        serde_json::json!({
            "agent": agent.id,
            "text": "hello_from_chat_bridge"
        }),
    )
    .await;
    assert!(send_resp.error.is_none(), "{:?}", send_resp.error);

    tokio::time::timeout(std::time::Duration::from_secs(5), async {
        loop {
            if String::from_utf8_lossy(&session.replay_tail(8192))
                .contains("GOT:hello_from_chat_bridge")
            {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(25)).await;
        }
    })
    .await
    .expect("chat.send prompt did not arrive in live PTY");

    // 5. Append assistant output into the reported JSONL file -> subscriber receives live CHAT_DELTA.
    {
        let mut f = std::fs::OpenOptions::new()
            .append(true)
            .open(&jsonl)
            .unwrap();
        writeln!(
            f,
            r#"{{"type":"message","id":"a_live","message":{{"role":"assistant","content":[{{"type":"text","text":"Synced back to Chat UI"}}],"timestamp":2000}}}}"#
        )
        .unwrap();
    }

    let got_assistant_delta = tokio::time::timeout(std::time::Duration::from_secs(5), async {
        loop {
            let frame = read_frame(&mut sub_conn).await.unwrap();
            if frame.get("event").and_then(|v| v.as_str())
                == Some(muxlane_core::protocol::events::CHAT_DELTA)
            {
                if let Ok(delta) =
                    serde_json::from_value::<muxlane_core::ChatDeltaEvent>(frame["params"].clone())
                {
                    if let muxlane_core::ChatDeltaOp::UpsertEntry {
                        entry: muxlane_core::TimelineEntry::AssistantText { text, .. },
                    } = delta.delta
                    {
                        if text == "Synced back to Chat UI" {
                            return true;
                        }
                    }
                }
            }
        }
    })
    .await
    .expect("timed out waiting for live CHAT_DELTA from JSONL append");
    assert!(got_assistant_delta);
}

#[tokio::test]
async fn worktree_rpc_lists_creates_reuses_persists_and_preserves_on_delete() {
    let (srv, sock, _state, _dirty, dir) = spawn_server().await;
    let store_path = dir.path().join("state.json");
    srv.set_persistence_path(store_path.clone());

    let repo_dir = dir.path().join("wt-repo");
    std::fs::create_dir(&repo_dir).unwrap();
    let run_git = |args: &[&str]| {
        let status = std::process::Command::new("git")
            .args(args)
            .current_dir(&repo_dir)
            .status()
            .expect("git");
        assert!(status.success(), "git {:?} failed", args);
    };
    run_git(&["init", "-b", "main"]);
    run_git(&["config", "user.email", "test@muxlane.dev"]);
    run_git(&["config", "user.name", "Test"]);
    std::fs::write(repo_dir.join("README.md"), "wt test\n").unwrap();
    run_git(&["add", "."]);
    run_git(&["-c", "commit.gpgsign=false", "commit", "-m", "init"]);

    let project = srv
        .add_project(project_params(repo_dir.display().to_string(), false))
        .await
        .unwrap();

    // 1. system.hello advertises worktree feature
    let hello = rpc_call(&sock, methods::SYSTEM_HELLO, serde_json::json!({})).await;
    let hello: muxlane_core::protocol::HelloResult =
        serde_json::from_value(hello.result.unwrap()).unwrap();
    assert!(hello
        .features
        .iter()
        .any(|f| f == muxlane_core::protocol::features::WORKTREE));

    // 2. worktree.list initially returns only main
    let list_resp = rpc_call(
        &sock,
        methods::WORKTREE_LIST,
        serde_json::json!({ "project": project.id }),
    )
    .await;
    let initial_list: muxlane_core::protocol::WorktreeListResult =
        serde_json::from_value(list_resp.result.unwrap()).unwrap();
    assert!(initial_list.is_git_repo);
    assert_eq!(initial_list.worktrees.len(), 1);
    assert!(initial_list.worktrees[0].is_main);

    // 3. agent.spawn with invalid worktree name returns WORKTREE_FAILED
    let bad_resp = rpc_call(
        &sock,
        methods::AGENT_SPAWN,
        serde_json::json!({
            "project": project.id,
            "agent_type": "shell",
            "worktree": "-invalid-name",
        }),
    )
    .await;
    assert_eq!(
        bad_resp.error.unwrap().code,
        muxlane_core::protocol::error_codes::WORKTREE_FAILED
    );

    // 4. agent.spawn with worktree creates managed worktree & launches inside it
    let spawn_resp = rpc_call(
        &sock,
        methods::AGENT_SPAWN,
        serde_json::json!({
            "project": project.id,
            "agent_type": "shell",
            "program": "/bin/sh",
            "args": ["-c", "pwd; sleep 30"],
            "worktree": "feat/rpc-wt",
        }),
    )
    .await;
    assert!(spawn_resp.error.is_none(), "{:?}", spawn_resp.error);
    let spawned: AgentInstance = serde_json::from_value(spawn_resp.result.unwrap()).unwrap();
    let _cleanup1 = spawned
        .tmux_session
        .clone()
        .map(KillTmuxSessionOnDrop);
    assert_eq!(spawned.worktree.as_deref(), Some("feat/rpc-wt"));
    let wt_dir = spawned.workdir.clone().expect("workdir should be set");
    assert!(wt_dir.is_dir());
    assert!(wt_dir.ends_with(".muxlane-worktrees/feat/rpc-wt"));

    // Verify PTY actually started in the worktree directory
    let session = srv.session(&spawned.id).await.unwrap();
    let expected_pwd = wt_dir.display().to_string();
    tokio::time::timeout(std::time::Duration::from_secs(5), async {
        loop {
            if String::from_utf8_lossy(&session.replay_tail(4096)).contains(&expected_pwd) {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(25)).await;
        }
    })
    .await
    .expect("spawned session did not run inside worktree cwd");

    // Verify persisted state saves worktree & workdir
    let saved = muxlane_store::load(&store_path).unwrap();
    assert_eq!(saved.sessions.len(), 1);
    assert_eq!(saved.sessions[0].worktree.as_deref(), Some("feat/rpc-wt"));
    assert_eq!(saved.sessions[0].workdir.as_ref(), Some(&wt_dir));

    // 5. worktree.list now shows main + feat/rpc-wt
    let list_resp2 = rpc_call(
        &sock,
        methods::WORKTREE_LIST,
        serde_json::json!({ "project": project.id }),
    )
    .await;
    let after_list: muxlane_core::protocol::WorktreeListResult =
        serde_json::from_value(list_resp2.result.unwrap()).unwrap();
    assert_eq!(after_list.worktrees.len(), 2);
    assert!(after_list
        .worktrees
        .iter()
        .any(|wt| !wt.is_main && wt.managed && wt.branch.as_deref() == Some("feat/rpc-wt")));

    // 6. Deleting session preserves the worktree directory and branch
    let del = srv.delete_agent(&spawned.id).await.unwrap();
    assert!(del.failed_agents.is_empty());
    assert!(wt_dir.is_dir(), "worktree must be preserved when session is deleted");

    // 7. Spawning again with the same worktree name reuses the existing worktree
    let reuse_resp = rpc_call(
        &sock,
        methods::AGENT_SPAWN,
        serde_json::json!({
            "project": project.id,
            "agent_type": "shell",
            "program": "/bin/sh",
            "args": ["-c", "sleep 30"],
            "worktree": "feat/rpc-wt",
        }),
    )
    .await;
    assert!(reuse_resp.error.is_none(), "{:?}", reuse_resp.error);
    let reused: AgentInstance = serde_json::from_value(reuse_resp.result.unwrap()).unwrap();
    let _cleanup2 = reused
        .tmux_session
        .clone()
        .map(KillTmuxSessionOnDrop);
    assert_eq!(reused.worktree.as_deref(), Some("feat/rpc-wt"));
    assert_eq!(reused.workdir.as_ref(), Some(&wt_dir));
    let _ = srv.delete_agent(&reused.id).await;
}
