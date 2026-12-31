package cokacremote.host

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress

class HostRoutesTest {
    @get:Rule val folder = TemporaryFolder()

    /** Knows one session, "good", as grant 7. The real rules are tested with the native code. */
    private val auth = object : Auth {
        val asked = mutableListOf<String>()
        var next: AuthReply? = null
        override fun route(peer: String, method: String, path: String, session: String?, body: ByteArray): AuthReply {
            asked += "$peer $method $path ${String(body)}"
            next?.let { return it }
            return when {
                path == "/api/device" || path == "/api/wake" || path == "/api/control-state" -> AuthReply(0, 0, 0, "")
                session == "good" -> AuthReply(0, 7, 0, "")
                else -> AuthReply(401, 0, 0, """{"authRequired":true,"code":"password-required"}""")
            }
        }
        override fun live(grant: Long) = grant == 7L
    }

    private val screen = object : Screen {
        val asked = mutableListOf<String>()
        override fun status() = JSONObject().put("name", "Tablet")
        override fun offer(grant: Long, peer: String, request: JSONObject): JSONObject {
            asked += "offer $grant $peer ${request.optString("sdp")}"
            if (request.has("late")) throw Refusal(409, "The screen is not shared.", "not-shared")
            return JSONObject().put("sessionID", "s1").put("sdp", "answer")
        }
        override fun end(grant: Long, id: String) { asked += "end $grant $id" }
        override fun stats(grant: Long, id: String): JSONObject = JSONObject().put("framesEncoded", 3)
        override fun stream(grant: Long, id: String, request: JSONObject): JSONObject = throw Refusal(404, "Session closed.")
        override fun sound(grant: Long, id: String, request: JSONObject): JSONObject = JSONObject().put("sdp", "answer")
    }

    private lateinit var log: File
    private lateinit var routes: HostRoutes

    @Before fun make() {
        log = File(folder.root, "access.log")
        routes = HostRoutes({ setOf(OWN, "https://mac.tailnet.ts.net:8443") }, auth, AccessLog(log), screen) {
            when (it) {
                "index.html" -> "<html>".toByteArray()
                "app.js", "i18n/ko.json", "secret.txt" -> "x".toByteArray()
                else -> null
            }
        }
    }

    private fun ask(
        method: String = "GET", path: String = "/api/status", host: String? = "tablet.tailnet.ts.net:7443",
        origin: String? = if (method == "GET") null else OWN, session: String? = "good", body: String = "{}",
        peer: String = "100.64.0.9", length: Int = body.length, vararg more: Pair<String, String>,
    ): Response {
        val headers = mutableMapOf(*more)
        host?.let { headers["host"] = it }
        origin?.let { headers["origin"] = it }
        session?.let { headers["x-cokacremote-session"] = it }
        return routes.answer(Request(method, path, headers, InetAddress.getByName(peer), if (method == "GET") 0 else length) { body.toByteArray() })
    }

    private fun Response.json() = JSONObject(String(body))

    @Test fun `only an address that was allowed is answered`() {
        assertEquals(200, ask().status)
        assertEquals(200, ask(host = "MAC.tailnet.ts.net:8443").status)
        for (other in listOf(null, "evil.example", "tablet.tailnet.ts.net", "tablet.tailnet.ts.net:7444", "mac.tailnet.ts.net:7443", "")) {
            assertEquals(other, 403, ask(host = other).status)
            assertEquals(other, 403, ask(host = other, path = "/").status)
        }
    }

    @Test fun `only devices of the tailnet are answered`() {
        for (peer in listOf("192.168.0.7", "10.0.2.2", "127.0.0.1", "fe80::1"))
            for (path in listOf("/", "/api/status")) assertEquals(peer, 403, ask(peer = peer, path = path).status)
        assertEquals(403, ask(more = arrayOf("tailscale-funnel-request" to "?1")).status)
        assertEquals(emptyList<String>(), auth.asked)
    }

    @Test fun `an address told by the client does not count as its own`() {
        ask(more = arrayOf("x-forwarded-for" to "100.64.0.1"))
        assertTrue(auth.asked.single().startsWith("100.64.0.9 "))
    }

    @Test fun `another page cannot act through the browser`() {
        for (origin in listOf(null, "null", "https://evil.example", "https://mac.tailnet.ts.net:8443", "http://tablet.tailnet.ts.net:7443"))
            assertEquals(origin, 403, ask("POST", "/api/offer", origin = origin).status)
        assertEquals(403, ask("DELETE", "/api/sessions/s1", origin = null).status)
        assertEquals(403, ask("POST", "/api/auth/password", origin = null, session = null).status)
        assertEquals(emptyList<String>(), auth.asked)
        assertEquals(emptyList<String>(), screen.asked)
        assertEquals(200, ask("POST", "/api/offer", origin = OWN.uppercase()).status)
    }

    @Test fun `a refusal says why, and in a word for the page where it has one`() {
        val late = ask("POST", "/api/offer", body = """{"late":true}""")
        assertEquals(409, late.status)
        assertEquals(listOf("The screen is not shared.", "not-shared"), late.json().run { listOf(getString("error"), getString("code")) })
        assertEquals("""{"error":"Session closed."}""", String(ask("POST", "/api/sessions/s1/stream").body))
    }

    @Test fun `without a sign-in there is nothing but the page`() {
        for ((method, path) in listOf("GET" to "/api/status", "POST" to "/api/offer", "DELETE" to "/api/sessions/s1",
            "GET" to "/api/sessions/s1/stats", "POST" to "/api/sessions/s1/stream", "POST" to "/api/sessions/s1/audio", "GET" to "/api/nothing")) {
            val reply = ask(method, path, session = null)
            assertEquals(path, 401, reply.status)
            assertEquals(path, "password-required", reply.json().getString("code"))
        }
        assertEquals(emptyList<String>(), screen.asked)
        assertEquals(200, ask(path = "/", session = null).status)
    }

    @Test fun `what other hosts may call without a password is not here`() {
        for ((method, path) in listOf("GET" to "/api/device", "POST" to "/api/wake", "GET" to "/api/control-state", "POST" to "/api/control-state"))
            assertEquals(path, 404, ask(method, path, session = null).status)
        auth.next = AuthReply(0, 0, 0, "")
        assertEquals("let through without a sign-in", 404, ask().status)
    }

    @Test fun `there is no input, clipboard or file route`() {
        for (path in listOf("/api/clipboard", "/api/files/upload", "/api/sessions/s1/clipboard", "/api/password", "/api/displays/1/mode", "/api/x"))
            assertEquals(path, 404, ask("POST", path).status)
    }

    @Test fun `a signed-in viewer opens and ends its session`() {
        assertEquals("s1", ask("POST", "/api/offer", body = """{"sdp":"v=0"}""").json().getString("sessionID"))
        assertEquals(200, ask("DELETE", "/api/sessions/s1").status)
        assertEquals(3, ask(path = "/api/sessions/s1/stats").json().getInt("framesEncoded"))
        assertEquals("answer", ask("POST", "/api/sessions/s1/audio").json().getString("sdp"))
        assertEquals(listOf("offer 7 100.64.0.9 v=0", "end 7 s1"), screen.asked)
        val closed = ask("POST", "/api/sessions/s1/stream")
        assertEquals(404, closed.status)
        assertEquals("Session closed.", closed.json().getString("error"))
    }

    @Test fun `a body that is no JSON or too large is refused`() {
        assertEquals(400, ask("POST", "/api/offer", body = "nonsense").status)
        assertEquals(413, ask("POST", "/api/offer", length = 512 * 1024 + 1).status)
        assertEquals(400, ask("POST", "/api/auth/password", length = 1025).status)
        assertEquals(emptyList<String>(), screen.asked)
    }

    @Test fun `the body of a stranger is not read`() {
        val headers = mapOf("host" to "tablet.tailnet.ts.net:7443", "origin" to OWN)
        val request = Request("POST", "/api/offer", headers, InetAddress.getByName("100.64.0.9"), 9) { error("read") }
        assertEquals(401, routes.answer(request).status)
    }

    @Test fun `sign-ins are logged, passwords are not`() {
        fun login(status: Int, wait: Int = 0): Response {
            auth.next = AuthReply(status, 0, wait, "{}")
            return ask("POST", "/api/auth/password", session = null, body = "hunter2 hunter2").also { assertEquals(status, it.status) }
        }
        login(401)
        login(401)
        assertEquals("8", login(429, 8).headers["retry-after"])
        login(200)
        auth.next = AuthReply(200, 7, 0, "{}")
        ask("POST", "/api/auth/ping")
        ask("POST", "/api/auth/logout")
        assertEquals(
            listOf("login-failed peer=100.64.0.9", "login-blocked peer=100.64.0.9", "login-ok peer=100.64.0.9", "logout peer=100.64.0.9"),
            log.readLines().map { it.substringAfter(' ') },
        )
        assertFalse(log.readText().contains("hunter2"))
    }

    @Test fun `the page is served and nothing beside it`() {
        assertEquals("text/html; charset=utf-8", ask(path = "/").type)
        assertEquals("<html>", String(ask(path = "/display/main").body))
        assertEquals("text/javascript", ask(path = "/app.js").type)
        assertEquals("application/json; charset=utf-8", ask(path = "/i18n/ko.json").type)
        for (path in listOf("/secret.txt", "/../app.js", "/i18n/../app.js", "/i18n/ko.js", "/x/app.js", "/missing.js", "//app.js", "/index.html/"))
            assertEquals(path, 404, ask(path = path).status)
        assertEquals(405, ask("POST", "/").status)
    }

    private companion object {
        const val OWN = "https://tablet.tailnet.ts.net:7443"
    }
}
