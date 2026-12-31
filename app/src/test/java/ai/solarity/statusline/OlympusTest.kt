package ai.solarity.statusline

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class OlympusTest {
    private val push = Olympus.Push(
        observedAt = 1_797_368_000_000, name = "Phone", osVersion = "Android 17 (API 37)", arch = "arm64-v8a",
        cpuCount = 8, memTotalBytes = 11_652_833_280, memUsedBytes = 7_000_000_000, uptimeSeconds = 885_371,
        cpuPercent = 12.345, diskUsedBytes = 100, diskTotalBytes = 1000, onAc = false, batteryPercent = 79
    )

    @Test fun theTokenOnlyGoesOverHttpsOrToThisDevice() {
        assertEquals("https://olympus.example.com/api/collect/c_1/machines", Olympus.endpoint("https://olympus.example.com/", "c_1"))
        assertEquals("http://127.0.0.1:8080/api/collect/c_1/machines", Olympus.endpoint("http://127.0.0.1:8080", "c_1"))
        assertNull(Olympus.endpoint("http://olympus.example.com", "c_1"))
        assertNull(Olympus.endpoint("https://user:pw@olympus.example.com", "c_1"))
        assertNull(Olympus.endpoint("https://olympus.example.com", "../x"))
        assertNull(Olympus.endpoint(null, "c_1"))
        assertNull(Olympus.endpoint("https://olympus.example.com", ""))
    }

    @Test fun thePushHasOnlyFieldsTheMachinesCollectorSends() {
        val body = Olympus.json(push)
        val known = setOf("collectorVersion", "observedAt", "hostname", "os", "osVersion", "arch", "cpuCount", "memTotalBytes",
            "uptimeSeconds", "cpuPercent", "memUsedBytes", "disks", "power", "rebootPending", "wsl", "docker", "runners", "pool")
        val top = Regex("\"(\\w+)\":").findAll(body.replace(Regex("\\[[^\\]]*\\]|\\{[^{}]*\\}(?=,|\\}$)"), "0"))
            .map { it.groupValues[1] }.toSet()
        assertTrue("unknown fields ${top - known}", known.containsAll(top))
        assertTrue(body.contains("\"os\":\"linux\""))
        assertTrue(body.contains("\"observedAt\":\"2026-12-15T"))
        assertTrue(body.contains("\"cpuPercent\":12.3"))
        assertTrue(body.contains("\"disks\":[{\"mount\":\"/data\",\"usedBytes\":100,\"totalBytes\":1000}]"))
        assertTrue(body.contains("\"power\":{\"onAc\":false,\"batteryPercent\":79}"))
    }

    @Test fun aValueNotReadIsNullNeverZero() {
        val body = Olympus.json(push.copy(cpuPercent = null, memUsedBytes = null, diskTotalBytes = null, onAc = null, batteryPercent = null))
        assertTrue(body.contains("\"cpuPercent\":null"))
        assertTrue(body.contains("\"memUsedBytes\":null"))
        assertTrue(body.contains("\"disks\":null"))
        assertTrue(body.contains("\"power\":null"))
        assertFalse(body.contains("\"cpuPercent\":0"))
        // Used memory above the total would make the server refuse the whole push.
        assertTrue(Olympus.json(push.copy(memUsedBytes = push.memTotalBytes!! + 1)).contains("\"memUsedBytes\":null"))
    }

    @Test fun aNameCannotBreakTheJson() {
        val body = Olympus.json(push.copy(name = "My \"phone\" <b>\n"))
        assertTrue(body.contains("\"hostname\":\"My \\\"phone\\\" b\""))
    }

    @Test fun aLocalFakeOlympusReceivesTheHeartbeatWithTheBearerToken() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var path = ""; var auth = ""; var type = ""; var body = ""
        server.createContext("/") { x ->
            path = x.requestURI.path; auth = x.requestHeaders.getFirst("Authorization") ?: ""
            type = x.requestHeaders.getFirst("Content-Type") ?: ""
            body = x.requestBody.readBytes().decodeToString()
            val reply = "{\"ok\":true}".toByteArray()
            x.sendResponseHeaders(if (auth == "Bearer t0k3n") 200 else 401, reply.size.toLong())
            x.responseBody.use { it.write(reply) }
        }
        server.start()
        try {
            val url = Olympus.endpoint("http://127.0.0.1:${server.address.port}", "c_1")!!
            assertEquals(200, Olympus.post(url, "t0k3n", Olympus.json(push)))
            assertEquals("/api/collect/c_1/machines", path)
            assertEquals("application/json", type)
            assertEquals(Olympus.json(push), body)
            assertEquals(401, Olympus.post(url, "wrong", Olympus.json(push)))
        } finally {
            server.stop(0)
        }
        // Nothing listening: -1, and no exception reaches the recorder.
        assertEquals(-1, Olympus.post("http://127.0.0.1:${server.address.port}/api/collect/c_1/machines", "t", "{}"))
    }

    @Test fun aRestartKeepsMonitoringForAPhoneThatReports() {
        assertTrue(Restore.returns(boot = false, heartbeat = true))
        assertTrue(Restore.returns(boot = true, heartbeat = false))
        assertFalse(Restore.returns(boot = false, heartbeat = false))
    }

    @Test fun anOldSampleIsNeverSentAsNew() {
        assertTrue(Recorder.recent(at = 1_000_000, now = 1_060_000))
        assertFalse(Recorder.recent(at = 1_000_000, now = 1_060_001))
        assertFalse(Recorder.recent(at = 1_000_001, now = 1_000_000))
    }
}
