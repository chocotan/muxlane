package muxlane.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProtocolTest {
    @Test
    fun pairParamsEncodeHost() {
        val json = encodeFrame(
            Request(
                7,
                Methods.PAIR_BEGIN,
                encodeParams(PairBeginParams.serializer(), PairBeginParams(hostId = "machine_a")),
            ),
        )
        assertTrue(json.contains("\"method\":\"pair.begin\""))
        assertTrue(json.contains("machine_a"))
    }

    @Test
    fun eventAndResponseDecode() {
        val event = decodeIncoming(
            """{"event":"agent.status_changed","params":{"agent":"a","from":"working","to":"done"}}""",
        )
        val ev = (event as IncomingFrame.Event).value
        assertEquals(Events.AGENT_STATUS, ev.event)
        val status = muxlaneJson.decodeFromJsonElement(AgentStatusEvent.serializer(), ev.params)
        assertEquals(AgentStatus.DONE, status.to)
        assertTrue(status.to.isAlert())

        val response = decodeIncoming("""{"id":1,"result":{"ok":true}}""")
        assertEquals(1, (response as IncomingFrame.Response).value.id)
    }

    @Test
    fun pieAndUnknownAgentTypesStillLoadTheSnapshot() {
        val snapshot = muxlaneJson.decodeFromString(
            Snapshot.serializer(),
            """{"agents":[{"id":"a","project":"p","agent_type":"pie","title":"Pie"},{"id":"b","project":"p","agent_type":"future","title":"Future"}]}""",
        )
        assertEquals(AgentType.PIE, snapshot.agents[0].agentType)
        assertEquals(AgentType.UNKNOWN, snapshot.agents[1].agentType)
    }

    @Test
    fun b64RoundTrip() {
        val src = "你好".toByteArray(Charsets.UTF_8)
        assertTrue(b64Decode(b64Encode(src)).contentEquals(src))
    }

    @Test
    fun worktreeProtocolModelsRoundTrip() {
        val list = muxlaneJson.decodeFromString(
            WorktreeListResult.serializer(),
            """{"is_git_repo":true,"worktrees":[{"path":"/repo","branch":"main","name":"main","head":"abc1234","is_main":true,"managed":false},{"path":"/repo/.muxlane-worktrees/feat/wt","branch":"feat/wt","name":"feat/wt","head":"def5678","is_main":false,"managed":true}]}""",
        )
        assertTrue(list.isGitRepo)
        assertEquals(2, list.worktrees.size)
        assertTrue(list.worktrees[0].isMain)
        assertTrue(list.worktrees[1].managed)
        assertEquals("feat/wt", list.worktrees[1].branch)

        val snap = muxlaneJson.decodeFromString(
            Snapshot.serializer(),
            """{"agents":[{"id":"a1","project":"p1","agent_type":"pi","title":"Pi","worktree":"feat/wt","workdir":"/repo/.muxlane-worktrees/feat/wt"}]}""",
        )
        assertEquals("feat/wt", snap.agents[0].worktree)
        assertEquals("/repo/.muxlane-worktrees/feat/wt", snap.agents[0].workdir)

        val spawnJson = encodeFrame(
            Request(
                9,
                Methods.AGENT_SPAWN,
                encodeParams(
                    AgentSpawnParams.serializer(),
                    AgentSpawnParams(project = "p1", agentType = AgentType.SHELL, worktree = "feat/wt"),
                ),
            ),
        )
        assertTrue(spawnJson.contains("\"worktree\":\"feat/wt\""))
    }

    @Test
    fun renameProjectAndGzipProtocolHelpersWork() {
        val renameJson = encodeFrame(
            Request(
                10,
                Methods.AGENT_RENAME,
                encodeParams(AgentRenameParams.serializer(), AgentRenameParams("a1", "Auth refactor")),
            ),
        )
        assertTrue(renameJson.contains("\"method\":\"agent.rename\""))
        assertTrue(renameJson.contains("Auth refactor"))

        val projectJson = encodeFrame(
            Request(
                11,
                Methods.PROJECT_ADD,
                encodeParams(
                    ProjectAddParams.serializer(),
                    ProjectAddParams(path = "~/work/demo", name = "demo", createIfMissing = true),
                ),
            ),
        )
        assertTrue(projectJson.contains("\"method\":\"project.add\""))
        assertTrue(projectJson.contains("\"create_if_missing\":true"))

        val subJson = encodeFrame(
            Request(
                12,
                Methods.TERM_SUBSCRIBE,
                encodeParams(
                    TermSubscribeParams.serializer(),
                    TermSubscribeParams("a1", acceptReplayChunks = true, acceptReplayGzip = true, acceptDataGzip = true),
                ),
            ),
        )
        assertTrue(subJson.contains("\"accept_replay_gzip\":true"))
        assertTrue(subJson.contains("\"accept_data_gzip\":true"))

        val plain = "hello terminal\r\n".toByteArray(Charsets.UTF_8)
        assertTrue(gzipDecode(plain).contentEquals(plain))

        val baos = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(baos).use { it.write(plain) }
        val compressed = baos.toByteArray()
        assertTrue(gzipDecode(compressed).contentEquals(plain))
    }
}
