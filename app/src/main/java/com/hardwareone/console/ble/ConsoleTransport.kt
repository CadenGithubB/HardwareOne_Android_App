package com.hardwareone.console.ble

import kotlinx.coroutines.flow.StateFlow

/**
 * One way the console reaches HardwareOne: the seam between [ConsoleCore] (line assembly, cards,
 * captures, auth, the watchdog) and the bytes. [LegacyGattTransport] is the GATT client, for the
 * direct path and the attach over the relay pipe's link; the phone link's console stream will be
 * another.
 *
 * Outbound, the core calls [sendLine] and [sendBinary], only while [state] is Ready. Inbound, the
 * transport calls its bound [Listener] with what the device sent, already decrypted and reassembled
 * as its framing requires, on whatever thread it receives on.
 */
interface ConsoleTransport {

    enum class Kind {
        /** `openble`: the phone connects to the advertising device, Secure Channel v1 or plaintext. */
        DIRECT_GATT,
        /** The GATT client on the relay pipe's link (glasses mode), Secure Channel v1 only. */
        PIPE_ATTACH_GATT,
        /** The console stream inside the phone link session. */
        PHONE_LINK,
    }

    /** What happened to the connection, for the per-connection state the core keeps. */
    enum class Change {
        /** A new channel is being set up: reply text left from the old one is void. */
        CHANNEL_STARTED,
        /** The device's login no longer applies: the connection, or its console session, ended. */
        SIGNED_OUT,
        /** The connection closed: captures, notes, the watchdog and buffered text end with it. */
        CLOSED,
    }

    /** The current connection's kind, or the last one's once it closed. */
    val kind: Kind

    /** The connection's lifecycle, as the UI shows it. */
    val state: StateFlow<ConnectionState>

    /** The session's traffic is encrypted (Secure Channel established, or the link's own). */
    val secure: Boolean

    /** Maximum UTF-8 bytes of one command line in one frame. */
    val lineCapacity: Int

    /** Maximum bytes of one binary frame given to [sendBinary] (an OTA chunk with its header). */
    val binaryCapacity: Int

    /** Inbound goes to [listener] from now on (null: nowhere). [ConsoleCore.bind] calls it. */
    fun bind(listener: Listener?)

    /**
     * Queue one command line. Returns the frame's send counter (never 0), or 0 when it was refused,
     * in which case the transport has already said why through [Listener.onMessage].
     */
    fun sendLine(bytes: ByteArray): Long

    /** Queue one binary frame (e.g. an OTA chunk) on the secure session. False when refused. */
    fun sendBinary(frame: ByteArray): Boolean

    /** End the console connection, as the user's disconnect does. */
    fun close()

    /**
     * Ready, commands unanswered: check whether the console was turned off on the device under the
     * live link, which it does not signal. True when a check is running (or already was); its
     * answer comes back through [Listener.onConsoleOnAfterProbe] when the console is still on.
     * False when nothing was started, and the caller alerts as it would have.
     */
    fun probeConsoleOff(alert: Boolean, login: Boolean): Boolean = false

    /**
     * The core read a session-level notice in reply text ([ConsoleNotice.SecureRequired] or
     * [ConsoleNotice.ConsoleSessionEnded]), after publishing it. A transport whose console session
     * the device can end under a live link reacts here.
     */
    fun onConsoleNotice(notice: ConsoleNotice) {}

    /** What a transport delivers to the console. [ConsoleCore] implements it. */
    interface Listener {
        /** Any inbound frame arrived (before decoding, handshake frames too): the device is responding. */
        fun onFrame()

        /**
         * Reply text. [whole]: one complete reply, handled as a unit and not split into lines (a
         * plaintext notification). Otherwise text of the line stream: complete lines go out one by
         * one, and a trailing partial line waits for more, or for a short quiet.
         */
        fun onText(text: String, whole: Boolean)

        /** A raw binary body (a `fileread … bin` chunk), held for the `enc:"raw"` header that follows it. */
        fun onBinary(bytes: ByteArray)

        /** One notification card's JSON, without the `#NOTIF ` prefix. */
        fun onCard(json: String)

        /** A notice the transport recognised outside reply text: published as is, with no auth change. */
        fun onNotice(notice: ConsoleNotice)

        /** A connection lifecycle, info or error line for the console. */
        fun onMessage(message: BleMessage)

        fun onTransportState(change: Change)

        /**
         * The device renewed its console session under the live link and dropped the frames sent
         * since. [lastSeq] is the send counter of the last frame written ([sendLine]'s return).
         * The new session is not logged in; captures and the watchdog end.
         */
        fun onSessionRenewed(lastSeq: Long)

        /**
         * The check [probeConsoleOff] started found the console on. [alert] and [login] are what
         * the probe was asked (combined over the calls it covered); [since] is when it started, on
         * the core's clock. The due silent-device alert follows unless a reply came after [since].
         */
        fun onConsoleOnAfterProbe(alert: Boolean, login: Boolean, since: Long)
    }
}
