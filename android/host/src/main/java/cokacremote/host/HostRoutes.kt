package cokacremote.host

import org.json.JSONException
import org.json.JSONObject

private const val MAX_PASSWORD = 1024
private const val MAX_BODY = 512 * 1024

/** What the shared password code says to a request. Status 0 lets it through, for the sign-in `grant`. */
internal class AuthReply(val status: Int, val grant: Long, val retryAfter: Int, val json: String)

internal interface Auth {
    fun route(peer: String, method: String, path: String, session: String?, body: ByteArray): AuthReply
    fun live(grant: Long): Boolean
}

/** What a signed-in viewer can ask for. */
internal interface Screen {
    fun status(): JSONObject
    fun offer(grant: Long, peer: String, request: JSONObject): JSONObject
    fun end(grant: Long, id: String)
    fun stats(grant: Long, id: String): JSONObject
    fun stream(grant: Long, id: String, request: JSONObject): JSONObject
    fun sound(grant: Long, id: String, request: JSONObject): JSONObject
}

/** Answers with this status and says why. With a [code] the page says it in the language of the user. */
internal class Refusal(val status: Int, message: String, val code: String? = null) : RuntimeException(message)

/**
 * Decides who gets what. The order matters: first where the request came from, then the password,
 * and only then what it asks for.
 */
internal class HostRoutes(
    private val origins: () -> Set<String>,
    private val auth: Auth,
    private val log: AccessLog,
    private val screen: Screen,
    private val page: (String) -> ByteArray?,
) {
    fun answer(request: Request): Response = try {
        checked(request)
    } catch (e: Refusal) {
        json(e.status, JSONObject().put("error", e.message).putOpt("code", e.code))
    }

    private fun checked(request: Request): Response {
        val origin = "https://" + request.headers["host"]?.lowercase()
        // The header is how Tailscale marks what came in from the public internet.
        if (!isTailscale(request.peer) || origin !in origins() || "tailscale-funnel-request" in request.headers) {
            throw Refusal(403, "Unknown host.")
        }
        val reads = request.method == "GET" || request.method == "HEAD"
        if (!reads && request.headers["origin"]?.lowercase() != origin) throw Refusal(403, "Open this action from CokacRemote.")
        if (!request.path.startsWith("/api/")) {
            if (!reads) throw Refusal(405, "Method not supported.")
            return file(request.path)
        }

        val peer = request.peer.hostAddress!!
        val signsIn = request.method == "POST" && request.path == "/api/auth/password"
        if (signsIn && request.length > MAX_PASSWORD) throw Refusal(400, "Invalid password body.")
        val reply = auth.route(
            peer, request.method, request.path, request.headers["x-cokacremote-session"],
            if (signsIn) request.body() else ByteArray(0),
        )
        if (signsIn || request.path == "/api/auth/logout") record(peer, reply, signsIn)
        if (reply.status != 0) {
            val wait = if (reply.retryAfter > 0) mapOf("retry-after" to "${reply.retryAfter}") else emptyMap()
            return Response(reply.status, JSON, reply.json.toByteArray(), wait)
        }
        // No grant: a route that other computers may call without the password. This host has none.
        if (reply.grant == 0L) throw Refusal(404, "Unknown endpoint.")
        if (request.length > MAX_BODY) throw Refusal(413, "Request body too large.")
        return json(200, dispatch(request, reply.grant, peer))
    }

    private fun dispatch(request: Request, grant: Long, peer: String): JSONObject {
        val (id, action) = Regex("/api/sessions/([^/]+)(?:/([a-z]+))?").matchEntire(request.path)?.destructured
            ?: return when ("${request.method} ${request.path}") {
                "GET /api/status" -> screen.status()
                "POST /api/offer" -> screen.offer(grant, peer, request.json())
                else -> throw Refusal(404, "Unknown endpoint.")
            }
        return when ("${request.method} $action") {
            "DELETE " -> JSONObject().also { screen.end(grant, id) }
            "GET stats" -> screen.stats(grant, id)
            "POST stream" -> screen.stream(grant, id, request.json())
            "POST audio" -> screen.sound(grant, id, request.json())
            else -> throw Refusal(404, "Unknown endpoint.")
        }
    }

    private fun Request.json() = try {
        JSONObject(String(body()))
    } catch (_: JSONException) {
        throw Refusal(400, "Invalid request body.")
    }

    private fun record(peer: String, reply: AuthReply, signsIn: Boolean) {
        val from = "peer" to peer
        when {
            !signsIn -> if (reply.status == 200) log.add("logout", from)
            reply.status == 200 -> log.add("login-ok", from)
            reply.status == 401 -> log.addSparsely("login-failed", from)
            reply.status == 429 -> log.addSparsely("login-blocked", from)
            else -> log.addSparsely("login-error", from, "status" to reply.status)
        }
    }

    private fun file(path: String): Response {
        val name = if (path == "/" || path.startsWith("/display/")) "index.html" else path.drop(1)
        val type = when {
            name.startsWith("i18n/") -> if (Regex("i18n/[A-Za-z-]{1,16}\\.json").matches(name)) "$JSON; charset=utf-8" else null
            '/' in name -> null
            else -> TYPES[name.substringAfterLast('.')]
        }
        return Response(200, type ?: throw Refusal(404, "Not found."), page(name) ?: throw Refusal(404, "Not found."))
    }

    private fun json(status: Int, body: JSONObject) = Response(status, JSON, body.toString().toByteArray())

    private companion object {
        const val JSON = "application/json"
        val TYPES = mapOf(
            "html" to "text/html; charset=utf-8", "js" to "text/javascript", "css" to "text/css",
            "svg" to "image/svg+xml", "png" to "image/png", "webmanifest" to "application/manifest+json",
        )
    }
}
