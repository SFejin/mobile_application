package com.example.safetymonitor.network

import com.example.safetymonitor.sos.SosServer
import com.example.safetymonitor.sos.SosSession
import com.example.safetymonitor.watch.WatchSnapshot
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class MasterContractTest {
    private fun profile() = JSONObject("""{"workerId":7,"workerName":"작업자","sex":null,"age":null,"enabled":true}""")
    @Test fun accountFlagsAreParsedWithoutBreakingOlderServers() {
        assertTrue(WorkerInfo.fromJson(profile()).available)
        assertFalse(WorkerInfo.fromJson(profile().put("loginLocked", true).put("deleted", false)).available)
        assertFalse(WorkerInfo.fromJson(profile().put("loginLocked", false).put("deleted", true)).available)
        assertThrows(IllegalArgumentException::class.java) { WorkerInfo.fromJson(profile().put("deleted", "false")) }
    }
    @Test fun onlyKnownHttpServersMigrateToVerifiedHttpsHost() {
        val expected = "https://safety-work.duckdns.org"
        listOf(null, "", " http://34.158.208.112:8081/ ", "http://34.22.75.168:8081", "http://safety-work.duckdns.org/").forEach {
            assertEquals(expected, SosServer.configuredAddress(it))
        }
        assertEquals("http://192.168.0.3:8081", SosServer.configuredAddress("http://192.168.0.3:8081"))
    }
    @Test fun unsupportedStatusSkipsQueuedReportsButNewLoginCanRetry() = runBlocking {
        for (status in listOf(404, 405)) {
            val owner = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                var session = SosSession("https://example.invalid", 7, "token", Instant.MAX)
                var attempts = 0
                val gate = CompletableDeferred<Unit>()
                val sender = WorkerStatusSender(owner, { session }) { _, _ ->
                    attempts++
                    gate.await()
                    throw WorkerApiException(status, null, "unsupported")
                }
                sender.start(session)
                sender.sample(session, WatchSnapshot(receivedAt = 1), null)
                val done = sender.stop(session)
                gate.complete(Unit)
                done.await()
                assertEquals(1, attempts)
                assertTrue(session.valid())
                assertTrue(sender.state.value.contains("미지원"))
                session = SosSession("https://example.invalid", 7, "new-token", Instant.MAX)
                sender.start(session)
                sender.stop(session).await()
                assertEquals(2, attempts)
            } finally { owner.cancel() }
        }
    }
}
