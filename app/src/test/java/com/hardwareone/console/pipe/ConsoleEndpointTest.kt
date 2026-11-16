package com.hardwareone.console.pipe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * [ConsoleEndpoint] alone, with a recording [ConsoleEndpoint.Link] standing in for the engine: what
 * the engine hands it under its lock comes out of [ConsoleEndpoint.flush] in stream order with the
 * close last; events wait for a listener (within the backlog); a listener's failure or a nested
 * flush never breaks the order; sends are encoded records and stop at the end; and
 * [DispatchingConnector] routes by address type and refuses crossing.
 */
class ConsoleEndpointTest {
    private class Link : ConsoleEndpoint.Link {
        val writes = ArrayList<ByteArray>()
        val closes = ArrayList<Pair<Long, Int>>()
        var result = SendResult.OK

        override fun write(session: Long, id: Int, record: ByteArray): SendResult {
            writes += record.copyOf()
            return result
        }

        override fun close(session: Long, id: Int) {
            closes += session to id
        }
    }

    private class Listener : ConsoleStreamListener {
        val events = ArrayList<String>()
        var onEventHook: (ConsoleEvent) -> Unit = {}

        override fun onEvent(event: ConsoleEvent) {
            events += V2Phone.describe(event)
            onEventHook(event)
        }

        override fun onCreditAvailable() {
            events += "credit"
        }

        override fun onClosed(reason: Int?) {
            events += "closed:$reason"
        }
    }

    private fun record(type: Int, flags: Int, payload: ByteArray) = byteArrayOf(type.toByte(), flags.toByte()) + le16(payload.size) + payload
    private val info = record(0x01, 0, ascii("{\"v\":1}"))

    @Test
    fun recordsComeOutInStreamOrderAndTheCloseLast() {
        val link = Link()
        val ep = ConsoleEndpoint(7L, 3, link)
        val l = Listener()
        ep.setListener(l)
        assertTrue(ep.receiveLocked(info + record(0x02, 1, ascii("ab")), 0, info.size + 6))
        assertTrue(ep.receiveLocked(record(0x02, 0, ascii("c")), 0, 5))
        ep.endLocked(2)
        assertEquals("nothing until the engine flushes", emptyList<String>(), l.events)
        ep.flush()
        assertEquals(listOf("INFO 7", "TEXT 3", "closed:2"), l.events)
        ep.endLocked(5)
        ep.flush()
        assertEquals("closed once", 1, l.events.count { it.startsWith("closed") })
        assertEquals(SendResult.CLOSED, ep.sendCommand(ascii("status")))
        assertTrue("an ended stream sends nothing", link.writes.isEmpty())
        ep.close()
        assertTrue("an ended stream is not closed again", link.closes.isEmpty())
        assertEquals("ConsoleEndpoint(session=7, stream=3)", ep.toString())
    }

    @Test
    fun eventsWaitForTheListenerWithinTheBacklog() {
        val ep = ConsoleEndpoint(1L, 1, Link())
        assertTrue(ep.receiveLocked(info, 0, info.size))
        for (i in 1..ConsoleEndpoint.BACKLOG + 5) {
            val text = record(0x02, 0, ascii("t$i"))
            assertTrue(ep.receiveLocked(text, 0, text.size))
        }
        ep.endLocked(null)
        ep.flush()
        assertEquals(5 + 1, ep.dropped)
        val l = Listener()
        ep.setListener(l)
        assertEquals("INFO first, then the backlog, then the close", ConsoleEndpoint.BACKLOG + 1, l.events.size)
        assertEquals("INFO 7", l.events.first())
        assertEquals("closed:null", l.events.last())
    }

    /** [ConsoleStreamHandle.started]: only once INFO went to a listener; waiting in the backlog is not started. */
    @Test
    fun theStreamHasStartedOnlyOnceItsInfoReachedAListener() {
        val ep = ConsoleEndpoint(1L, 1, Link())
        assertEquals(false, ep.started)
        assertTrue(ep.receiveLocked(info, 0, info.size))
        ep.flush()
        assertEquals("queued for a listener not set yet", false, ep.started)
        val first = Listener()
        ep.setListener(first)
        assertEquals(listOf("INFO 7"), first.events)
        assertEquals(true, ep.started)
        // A listener set later never gets it again: INFO is written once.
        val second = Listener()
        ep.setListener(second)
        val text = record(0x02, 0, ascii("ok"))
        assertTrue(ep.receiveLocked(text, 0, text.size))
        ep.flush()
        assertEquals(listOf("TEXT 2"), second.events)
        assertEquals(true, ep.started)
    }

    @Test
    fun aMalformedRecordReturnsFalseAfterHandingOnWhatItCompleted() {
        val ep = ConsoleEndpoint(1L, 1, Link())
        val l = Listener()
        ep.setListener(l)
        val bytes = info + record(0x02, 0, ascii("x")) + info
        assertEquals(false, ep.receiveLocked(bytes, 0, bytes.size))
        ep.endLocked(null)
        ep.flush()
        assertEquals(listOf("INFO 7", "TEXT 1", "closed:null"), l.events)
    }

    @Test
    fun aFailingListenerOrANestedCallNeverBreaksTheOrder() {
        val link = Link()
        val ep = ConsoleEndpoint(1L, 1, link)
        val l = Listener()
        l.onEventHook = { e ->
            if (e is ConsoleEvent.Info) {
                // The app answers inside the callback: its close is delivered after, not inside.
                ep.close()
                ep.flush()
                throw IllegalStateException("listener failure")
            }
        }
        ep.setListener(l)
        assertTrue(ep.receiveLocked(info + record(0x04, 0, ascii("{}")), 0, info.size + 6))
        ep.flush()
        assertEquals(listOf("INFO 7", "CARD 2"), l.events)
        assertEquals(listOf(1L to 1), link.closes)
    }

    @Test
    fun aRefusedSendHearsOnceWhenRoomFrees() {
        val link = Link()
        val ep = ConsoleEndpoint(1L, 1, link)
        val l = Listener()
        ep.setListener(l)
        link.result = SendResult.NO_CREDIT
        assertEquals(SendResult.NO_CREDIT, ep.sendCommand(ascii("status")))
        ep.noCreditLocked() // the engine marks it under its lock when it refuses
        ep.roomLocked()
        ep.roomLocked()
        ep.flush()
        assertEquals(listOf("credit"), l.events)
        assertArrayEquals(hex("81000600") + ascii("status"), link.writes.single())
    }

    @Test
    fun sendsAreEncodedRecordsAndInvalidOnesAreRefusedBeforeTheLink() {
        val link = Link()
        val ep = ConsoleEndpoint(1L, 1, link)
        assertEquals(SendResult.OK, ep.sendBinary(hex("004857314f544101") + ByteArray(5)))
        assertEquals("82000d00004857314f5441010000000000", toHex(link.writes.single()))
        assertThrows(IllegalArgumentException::class.java) { ep.sendCommand(ByteArray(0)) }
        assertThrows(IllegalArgumentException::class.java) { ep.sendCommand(ascii("a\nb")) }
        assertThrows(IllegalArgumentException::class.java) { ep.sendBinary(ByteArray(13)) }
        assertEquals(1, link.writes.size)
    }

    @Test
    fun deliveryFromTwoThreadsKeepsOneOrder() {
        val ep = ConsoleEndpoint(1L, 1, Link())
        val seen = ArrayList<String>()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        ep.setListener(object : ConsoleStreamListener {
            override fun onEvent(event: ConsoleEvent) {
                synchronized(seen) { seen += V2Phone.describe(event) }
                if (event is ConsoleEvent.Info) {
                    inside.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
            override fun onCreditAvailable() {}
            override fun onClosed(reason: Int?) {
                synchronized(seen) { seen += "closed:$reason" }
            }
        })
        assertTrue(ep.receiveLocked(info, 0, info.size))
        val first = thread { ep.flush() }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        // Another thread queues the close and flushes while the first delivery is still running.
        ep.endLocked(4)
        ep.flush()
        release.countDown()
        first.join(5_000)
        assertEquals(listOf("INFO 7", "closed:4"), synchronized(seen) { seen.toList() })
    }

    @Test
    fun theDispatcherRoutesByAddressTypeAndRefusesCrossing() {
        val connected = ArrayList<PipeTarget>()
        val d = DispatchingConnector { target, _ ->
            connected += target
            object : PipeSocket {
                override fun read(b: ByteArray, off: Int, len: Int) = -1
                override fun write(b: ByteArray, off: Int, len: Int) = len
                override fun shutdownOutput() {}
                override fun close() {}
            }
        }
        val v4 = PipeTarget.fromWire(PipeTarget.IPV4, TEST_IPV4, 0, 4, 443)!!
        val dns = PipeTarget.fromWire(PipeTarget.DNS, ascii("relay.example"), 0, 13, 8443)!!
        assertNotNull(d.connect(v4, 100))
        assertNotNull(d.connect(dns, 100))
        assertEquals(listOf(v4, dns), connected)
        // Type 4 is wire-only: no PipeTarget can carry it, and the console never reaches connect().
        assertNull(PipeTarget.fromWire(PipeWire.CONSOLE_TYPE, ByteArray(0), 0, 0, 1))
        val link = Link()
        assertNotNull(d.console(PipeWire.CONSOLE_TYPE, PipeWire.CONSOLE_PORT, 9L, 5, link))
        for ((type, port) in listOf(1 to 1, 2 to 1, 3 to 1, 4 to 2, 4 to 0)) {
            assertNull("type $type port $port", d.console(type, port, 9L, 5, link))
        }
        assertNull("stream 0 is the link", d.console(PipeWire.CONSOLE_TYPE, PipeWire.CONSOLE_PORT, 9L, 0, link))
        assertTrue(DispatchingConnector.isRelay(PipeTarget.IPV6))
        assertEquals(false, DispatchingConnector.isRelay(PipeWire.CONSOLE_TYPE))
    }
}
