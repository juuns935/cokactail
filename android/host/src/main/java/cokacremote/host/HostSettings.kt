package cokacremote.host

import android.content.Context

/** What the user has set. The password itself is not in here, only what it is checked with. */
internal class HostSettings(context: Context) {
    private val stored = context.getSharedPreferences("host", Context.MODE_PRIVATE)

    var password: String?
        get() = stored.getString("password", null)
        set(value) = stored.edit().putString("password", value).apply()

    /** Whether viewers may do more than watch. The user has to say so, also after an update. */
    var control: Boolean
        get() = stored.getBoolean("control", false)
        set(value) = stored.edit().putBoolean("control", value).apply()

    /** The addresses, besides the device's own, under which a browser may open this host. */
    var origins: List<String>
        get() = stored.getString("origins", "")!!.lines().filter { it.isNotEmpty() }
        set(value) = stored.edit().putString("origins", value.joinToString("\n")).apply()
}
