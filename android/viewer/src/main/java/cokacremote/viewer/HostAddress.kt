package cokacremote.viewer

import java.net.URI

private const val HOST_PORT = 7443
private const val REMEMBERED_HOSTS = 5

/**
 * The address to open for what was typed, or null if it is not one. Only https: the host's
 * password must not travel in the clear.
 */
internal fun normalizeHost(raw: String): String? {
    val text = raw.trim()
    val uri = runCatching { URI(if ("://" in text) text else "https://$text") }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.host == null || uri.userInfo != null) return null
    // The page's own origin leaves the default port out.
    val port = when (uri.port) {
        -1 -> ":$HOST_PORT"
        443 -> ""
        else -> ":${uri.port}"
    }
    return "https://${uri.host.lowercase()}$port${uri.rawPath.ifEmpty { "/" }}"
}

/** Scheme, host and port of a web address; empty for any other kind of address. */
internal fun originOf(url: String): String = Regex("^https?://[^/?#]+").find(url)?.value.orEmpty()

internal fun withRecent(hosts: List<String>, url: String): List<String> =
    (listOf(url) + (hosts - url)).take(REMEMBERED_HOSTS)
