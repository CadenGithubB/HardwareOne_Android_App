package com.hardwareone.console.pipe

import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock

/** A live v2 console stream (in memory only; toString without address). */
interface ConsoleStreamHandle {
    /** The engine session token the stream belongs to. */
    val session: Long
    /** The stream's id on the wire: a fresh one for every OPEN, never reused within the session. */
    val streamId: Int

    /**
     * INFO, the stream's first record, has been handed to a listener. HardwareOne writes it once,
     * at OPEN_OK, so a listener set after this never gets it.
     */
    val started: Boolean get() = false

    /** Encodes one COMMAND record (1..511 bytes, no newline; else IllegalArgumentException); never blocks. */
    fun sendCommand(line: ByteArray): SendResult

    /** Encodes one BINARY record (13..489 bytes starting `00 'HW1OTA' 01`; else IllegalArgumentException); never blocks. */
    fun sendBinary(frame: ByteArray): SendResult

    /**
     * Events delivered inline on the engine thread, in stream order, the close last: the listener
     * must not block. Anything that arrived before a listener was set (the INFO record follows
     * OPEN_OK at once) is delivered first, on the calling thread; null stops delivery.
     */
    fun setListener(listener: ConsoleStreamListener?)

    /** Phone CLOSE (reason 0), after which the P4 may re-OPEN per firmware-009 §5.3. Idempotent. */
    fun close()
}

enum class SendResult {
    /** The whole record is queued; it goes out as the P4's credit allows. */
    OK,
    /** It does not fit now: [ConsoleStreamListener.onCreditAvailable] follows once room frees. */
    NO_CREDIT,
    /** The stream is gone (closed, reset, or its session ended). */
    CLOSED,
}

interface ConsoleStreamListener {
    fun onEvent(event: ConsoleEvent)

    /** A send refused with [SendResult.NO_CREDIT] may be tried again. */
    fun onCreditAvailable()

    /** P4 CLOSE reason 1..5, or null for link loss / RESET / session end / the phone's own close. */
    fun onClosed(reason: Int?)
}

/**
 * The phone's end of one v2 console stream (firmware-009 §5.2, phone-link design §7). It is not a
 * socket: the engine hands it each DATA body inline, under the engine lock, and it decodes the
 * P4's records with [ConsoleReceiver]; outbound records go straight into the session's stream
 * buffer through [Link], so a send never waits on Bluetooth and the RX path never waits on a send
 * (§6.2 #5). The stream is independent of relay forwarding: a destination change, relay off or a
 * VPN loss never touches it.
 *
 * Delivery. Decoded events, credit notices and the one close notice go into one FIFO and are
 * handed to the listener after the engine lock is released ([flush], called by the engine on the
 * thread that made the change: the engine thread for everything the P4 sent), so a close always
 * follows the last record before it. Until a listener is set, up to [BACKLOG] events wait (INFO
 * first); more are dropped and counted in [dropped].
 *
 * The endpoint holds console content only while it is in transit; nothing is logged, and [toString]
 * names the session and stream only.
 */
class ConsoleEndpoint internal constructor(
    override val session: Long,
    override val streamId: Int,
    private val link: Link,
) : ConsoleStreamHandle {

    /** What the endpoint needs from the engine. Both calls are short and never block on Bluetooth. */
    interface Link {
        /** Queues one whole encoded record on stream [id] of session [session]. */
        fun write(session: Long, id: Int, record: ByteArray): SendResult

        /** The phone's CLOSE of stream [id] of session [session]. */
        fun close(session: Long, id: Int)
    }

    private sealed class Delivery {
        class Event(val event: ConsoleEvent) : Delivery()
        data object Credit : Delivery()
        class Closed(val reason: Int?) : Delivery()
    }

    // Engine lock only.
    private val receiver = ConsoleReceiver()
    private var creditWanted = false
    private var endedLocked = false

    private val queueLock = Any()
    private val queue = ArrayDeque<Delivery>() // queueLock
    private var listener: ConsoleStreamListener? = null // queueLock
    private var events = 0 // queueLock: Event entries in [queue]
    private val delivering = ReentrantLock()

    /** Events dropped because no listener took them within [BACKLOG]. */
    @Volatile var dropped = 0
        private set

    /** The stream ended (either side, or its session); every send now returns [SendResult.CLOSED]. */
    @Volatile var ended = false
        private set

    @Volatile override var started = false
        private set

    override fun sendCommand(line: ByteArray): SendResult = send(ConsoleRecords.encodeCommand(line))

    override fun sendBinary(frame: ByteArray): SendResult = send(ConsoleRecords.encodeBinary(frame))

    private fun send(record: ByteArray): SendResult {
        try {
            if (ended) return SendResult.CLOSED
            return link.write(session, streamId, record)
        } finally {
            record.fill(0)
        }
    }

    override fun setListener(listener: ConsoleStreamListener?) {
        synchronized(queueLock) { this.listener = listener }
        flush()
    }

    override fun close() {
        if (ended) return
        link.close(session, streamId)
    }

    override fun toString(): String = "ConsoleEndpoint(session=$session, stream=$streamId)"

    // ---- The engine, under its lock -------------------------------------------------------

    /** One DATA body of this stream. false = a malformed record: the caller answers RESET 1. */
    internal fun receiveLocked(b: ByteArray, off: Int, n: Int): Boolean {
        if (endedLocked) return true
        return try {
            receiver.feed(b, off, n).forEach { enqueue(Delivery.Event(it)) }
            true
        } catch (e: ConsoleMalformed) {
            // What the same bytes completed before the fault is as valid as any other record.
            e.delivered.forEach { enqueue(Delivery.Event(it)) }
            false
        }
    }

    /** A send of ours was refused with NO_CREDIT: say so once room frees. */
    internal fun noCreditLocked() {
        creditWanted = true
    }

    /** The stream's outbound room grew (DATA went out, or the P4 granted credit). */
    internal fun roomLocked() {
        if (!creditWanted || endedLocked) return
        creditWanted = false
        enqueue(Delivery.Credit)
    }

    /** The stream is over: [reason] is the P4's CLOSE reason, or null. Once; wipes the receiver. */
    internal fun endLocked(reason: Int?) {
        if (endedLocked) return
        endedLocked = true
        ended = true
        receiver.reset()
        enqueue(Delivery.Closed(reason))
    }

    // ---- Delivery, outside the engine lock --------------------------------------------------

    private fun enqueue(d: Delivery) {
        synchronized(queueLock) {
            if (d is Delivery.Event) {
                if (listener == null && events >= BACKLOG) {
                    dropped++
                    return
                }
                events++
            }
            queue.addLast(d)
        }
    }

    /**
     * Hands every queued item to the listener, in order, on the calling thread. The engine calls it
     * after releasing its lock; a nested call (from inside a listener) or one racing another
     * thread's delivery returns at once, and the running delivery picks the new items up.
     */
    internal fun flush() {
        while (true) {
            if (delivering.isHeldByCurrentThread || !delivering.tryLock()) return
            try {
                while (true) {
                    val (l, d) = synchronized(queueLock) {
                        val l = listener ?: return@synchronized null
                        val d = queue.pollFirst() ?: return@synchronized null
                        if (d is Delivery.Event) {
                            events--
                            if (d.event is ConsoleEvent.Info) started = true
                        }
                        l to d
                    } ?: break
                    try {
                        when (d) {
                            is Delivery.Event -> l.onEvent(d.event)
                            Delivery.Credit -> l.onCreditAvailable()
                            is Delivery.Closed -> l.onClosed(d.reason)
                        }
                    } catch (e: RuntimeException) {
                        // A listener's failure never reaches the engine or stops later items.
                    }
                }
            } finally {
                delivering.unlock()
            }
            // An item queued while we were finishing would otherwise wait for the next change.
            val more = synchronized(queueLock) { listener != null && queue.isNotEmpty() }
            if (!more) return
        }
    }

    companion object {
        /** Events kept for a listener that is not set yet (the INFO record arrives right after OPEN_OK). */
        const val BACKLOG = 64
    }
}
