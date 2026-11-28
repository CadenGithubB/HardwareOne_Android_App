package com.hardwareone.console.pipe

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PipeConsole.events] under a burst a slow collector cannot keep up with: data events beyond the
 * buffer drop the oldest data event, but a stream's [PipeConsole.Event.Opened] and
 * [PipeConsole.Event.Ended] are never lost, and order is kept.
 */
class PipeConsoleLifecycleTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined + Job())

    @After
    fun tearDown() = scope.cancel()

    private val info = """{"v":1,"fw":"1.0.0","model":"HardwareOne","line":511,"bin":489,"auth":true,"resume":false}"""

    private fun feed(console: PipeConsole, bytes: ByteArray) {
        assertTrue(console.onConsoleBytes(bytes, 0, bytes.size))
    }

    @Test
    fun lifecycleEventsSurviveABurstNobodyCollected() {
        val console = PipeConsole()
        val burst = PipeConsole.EVENT_BUFFER + 50
        // Stream 1: opened, a burst of replies, ended. Stream 2: opened. Nobody collects meanwhile.
        console.onConsoleOpen(1)
        feed(console, PipeRecords.encode(PipeRecords.INFO, 0, info.toByteArray()))
        for (i in 0 until burst) feed(console, PipeRecords.encode(PipeRecords.TEXT, 0, "line $i".toByteArray()))
        console.onConsoleEnd(1, PipeSession.EndHow.PEER_CLOSE, PipeConsoleClose.RENEWED)
        console.onConsoleOpen(2)
        feed(console, PipeRecords.encode(PipeRecords.INFO, 0, info.toByteArray()))

        val out = java.util.Collections.synchronizedList(ArrayList<PipeConsole.Event>())
        scope.launch { console.events.collect { out += it } }

        val kinds = out.map { it.javaClass.simpleName }
        assertEquals("Opened", kinds.first())
        assertEquals(listOf("Opened", "Ended", "Opened"), kinds.filter { it != "Text" })
        val texts = out.filterIsInstance<PipeConsole.Event.Text>().map { it.text }
        assertEquals("only data events were dropped", PipeConsole.EVENT_BUFFER, texts.size)
        assertEquals("the newest are kept", "line ${burst - 1}", texts.last())
        assertEquals("line ${burst - PipeConsole.EVENT_BUFFER}", texts.first())
        val ended = out.indexOfFirst { it is PipeConsole.Event.Ended }
        assertTrue("Ended follows the stream's text", out.subList(0, ended).count { it is PipeConsole.Event.Text } == PipeConsole.EVENT_BUFFER)
        // A live collector still gets later events at once.
        feed(console, PipeRecords.encode(PipeRecords.TEXT, 0, "after".toByteArray()))
        assertEquals("after", (out.last() as PipeConsole.Event.Text).text)
    }
}
