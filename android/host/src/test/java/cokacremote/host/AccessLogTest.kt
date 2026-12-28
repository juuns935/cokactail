package cokacremote.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AccessLogTest {
    @get:Rule val folder = TemporaryFolder()
    private var now = 1_800_000_000_000L
    private val file by lazy { File(folder.root, "access.log") }
    private val log by lazy { AccessLog(file) { now } }

    private fun events() = file.readLines().map { it.substringAfter(' ') }

    @Test fun `a line has the time, the event and its fields`() {
        log.add("session-start", "peer" to "100.64.0.9", "name" to "a \"b\"=c\nd")
        val line = Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d([+-]\d\d:\d\d|Z) session-start peer=100.64.0.9 name="a 'b'=c\?d"\n""")
        assertTrue(file.readText(), line.matches(file.readText()))
    }

    @Test fun `repeated failures cannot fill the log`() {
        repeat(1000) { log.addSparsely("login-failed", "peer" to "100.64.0.9") }
        log.addSparsely("login-failed", "peer" to "100.64.0.10")
        assertEquals(listOf("login-failed peer=100.64.0.9", "login-failed peer=100.64.0.10"), events())
        now += 61_000
        log.flush()
        assertEquals(listOf("login-failed peer=100.64.0.9 repeated=999"), events().drop(2))
        log.addSparsely("login-failed", "peer" to "100.64.0.9")
        assertEquals("still within a minute of that line", 3, events().size)
        now += 61_000
        log.add("host-started")
        assertEquals(listOf("login-failed peer=100.64.0.9 repeated=1", "host-started"), events().drop(3))
        now += 61_000
        log.addSparsely("login-failed", "peer" to "100.64.0.9")
        assertEquals("after a quiet minute it is new again", "login-failed peer=100.64.0.9", events().last())
    }

    @Test fun `the log keeps one earlier file`() {
        repeat(30_000) { log.add("login-ok", "peer" to "100.64.0.9", "n" to it) }
        assertTrue(File(folder.root, "access.log.1").length() in 1_000_000..1_100_000)
        assertTrue(file.length() < 1_100_000)
        assertEquals(listOf("access.log", "access.log.1"), folder.root.list()!!.sorted())
        assertTrue(events().last().endsWith("n=29999"))
        assertEquals(5, log.last(5).size)
        assertTrue(log.last(5).last().endsWith("n=29999"))
    }
}
