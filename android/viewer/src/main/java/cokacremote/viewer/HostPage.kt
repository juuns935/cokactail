package cokacremote.viewer

internal data class Key(val code: Int, val scanCode: Int)

internal fun replacementKey(keyCode: Int, platform: String?): Key? = Key(keyCode, platform?.length ?: 0)

internal fun desktopUserAgent(userAgent: String): String = userAgent
