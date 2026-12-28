package cokacremote.host

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

private const val MAX_BYTES = 1L shl 20
private const val SPARSE_MS = 60_000L

/** Who signed in and watched, one line each. The file before this one is kept as well. */
internal class AccessLog(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {
    private class Repeated(val at: Long, val event: String, val fields: Array<out Pair<String, Any>>, var more: Int = 0)

    // Bounded, as each address of the tailnet can have its own entry.
    private val sparse = object : LinkedHashMap<String, Repeated>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Repeated>) = size > 64
    }

    @Synchronized fun add(event: String, vararg fields: Pair<String, Any>) {
        flush()
        write(event, *fields)
    }

    private fun write(event: String, vararg fields: Pair<String, Any>) {
        val time = Instant.ofEpochMilli(clock()).truncatedTo(ChronoUnit.SECONDS).atZone(ZoneId.systemDefault())
        val line = "${DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time)} $event" + fields.joinToString("") { (name, value) -> " $name=${quoted("$value")}" }
        if (file.length() + line.length >= MAX_BYTES) file.renameTo(File(file.path + ".1"))
        file.appendText(line + "\n")
    }

    /** For what a stranger can cause at will: after the first, one line a minute with their number. */
    @Synchronized fun addSparsely(event: String, vararg fields: Pair<String, Any>) {
        flush()
        val key = event + fields.contentToString()
        val last = sparse[key]
        if (last != null) {
            last.more++
        } else {
            sparse[key] = Repeated(clock(), event, fields)
            write(event, *fields)
        }
    }

    /** Writes the counts whose minute is over. */
    @Synchronized fun flush() {
        for (key in sparse.filterValues { clock() - it.at >= SPARSE_MS }.keys) {
            val over = sparse.remove(key)!!
            if (over.more == 0) continue
            sparse[key] = Repeated(clock(), over.event, over.fields)
            write(over.event, *over.fields, "repeated" to over.more)
        }
    }

    @Synchronized fun last(count: Int): List<String> =
        listOf(File(file.path + ".1"), file).filter { it.exists() }.flatMap { it.readLines() }.takeLast(count)

    private fun quoted(value: String): String {
        val plain = value.map { if (it.isISOControl()) '?' else if (it == '"') '\'' else it }.joinToString("")
        return if (plain.isEmpty() || plain.any { it == ' ' || it == '=' }) "\"$plain\"" else plain
    }
}
