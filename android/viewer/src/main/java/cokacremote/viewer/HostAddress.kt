package cokacremote.viewer

internal fun normalizeHost(raw: String): String? = raw

internal fun originOf(url: String): String = url

internal fun withRecent(hosts: List<String>, url: String): List<String> = hosts
