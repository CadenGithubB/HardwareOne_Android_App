package com.hardwareone.console.ble

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The timers and clock [ConsoleCore] runs on: the main-thread Handler and elapsedRealtime in the
 * app, a fake in JVM tests. [cancel] removes every pending post of that exact [Runnable].
 */
interface ConsoleTimers {
    fun post(task: Runnable)
    fun postDelayed(task: Runnable, delayMs: Long)
    fun cancel(task: Runnable)

    /** Monotonic milliseconds (elapsedRealtime in the app). */
    fun now(): Long
}

/**
 * The transport-neutral console, between the bytes a [ConsoleTransport] delivers and the flows
 * [BleManager] publishes. Moved out of BleManager as it was, so it runs on the JVM in tests:
 * - line assembly of reply text into console lines ([incoming]);
 * - `#NOTIF` cards diverted to [notifications] before anything else reads the text;
 * - the off-console capture engine ([sendCaptured], [captures]);
 * - auth sniffing ([authenticated], [notices], who is logged in);
 * - the silent-device watchdog;
 * - the attach path's resend after a renewed session ([ConsoleResend]);
 * - the raw binary body of a `fileread … bin` chunk ([consumeBinaryBody]).
 *
 * Threading, as before: inbound calls arrive on the transport's thread (a GATT binder thread), timers
 * run on [timers]' thread (the main thread), and what both touch is volatile, atomic or locked.
 * [debugLog], when set (debug builds), gets the capture trace: tags, verbs and lengths, never the
 * arguments or the reply.
 */
class ConsoleCore(
    private val timers: ConsoleTimers,
    private val debugLog: ((String) -> Unit)? = null,
) : ConsoleTransport.Listener {

    // --- Public state ---------------------------------------------------------------

    private val _authenticated = MutableStateFlow(false)
    val authenticated: StateFlow<Boolean> = _authenticated.asStateFlow()

    /** Plain-text reply lines for the console. */
    private val _incoming = MutableSharedFlow<String>(extraBufferCapacity = 256)
    val incoming: SharedFlow<String> = _incoming.asSharedFlow()

    /** Connection lifecycle / info / error lines for the console. */
    private val _messages = MutableSharedFlow<BleMessage>(extraBufferCapacity = 128)
    val messages: SharedFlow<BleMessage> = _messages.asSharedFlow()

    /** Off-console captured command replies (e.g. `status json`), keyed by [Capture.tag]. */
    private val _captures = MutableSharedFlow<Capture>(extraBufferCapacity = 8)
    val captures: SharedFlow<Capture> = _captures.asSharedFlow()

    /** Unsolicited notification cards pushed by the device — see [DeviceNotification]. */
    private val _notifications = MutableSharedFlow<DeviceNotification>(extraBufferCapacity = 32)
    val notifications: SharedFlow<DeviceNotification> = _notifications.asSharedFlow()

    /** Device notices parsed from replies (lockout, expiry, session ended…) — see [ConsoleNotices]. */
    private val _notices = MutableSharedFlow<ConsoleNotice>(extraBufferCapacity = 16)
    val notices: SharedFlow<ConsoleNotice> = _notices.asSharedFlow()

    private val _consoleSession = MutableStateFlow(0L)

    /**
     * Counts console sessions: a new channel on the bound transport (a Secure Channel handshake, or
     * a console stream adopted on the phone link) or another transport bound. Each one starts
     * signed out, so auto-login runs once per value; the user's own `logout` starts none.
     */
    val consoleSession: StateFlow<Long> = _consoleSession.asStateFlow()

    @Volatile private var transport: ConsoleTransport? = null

    /** Sends on [t] and hears from it from now on. */
    fun bind(t: ConsoleTransport) {
        transport = t
        t.bind(this)
        _consoleSession.update { it + 1 }
    }

    private val rxLock = Any()
    private val rxBuffer = StringBuilder()

    // When reply text (not only notification cards) last arrived, on the timers' clock.
    @Volatile private var lastReplyAt = 0L

    // --- Inbound (ConsoleTransport.Listener) -------------------------------------------

    override fun onFrame() = onAnyReply()

    override fun onText(text: String, whole: Boolean) {
        if (!whole) {
            appendSecureRx(text)
            return
        }
        // Plaintext mode: one notification == one reply (may contain '\n').
        val reply = interceptNotifications(text) ?: return
        onReplyText()
        if (captureConsume(reply)) return
        updateAuthFromReply(reply)
        _incoming.tryEmit(reply)
    }

    override fun onBinary(bytes: ByteArray) {
        // Raw binary blob (a `fileread … bin` chunk). Hold it for the JSON header (enc:"raw") that
        // follows — never UTF-8-decode or console-echo opaque bytes.
        onReplyText()
        pendingBinaryBody.set(bytes)
    }

    /** A card carried on its own, as one reply: exactly what a `#NOTIF` line gets. */
    override fun onCard(json: String) = onText(DeviceNotification.PREFIX + json, whole = true)

    override fun onNotice(notice: ConsoleNotice) {
        _notices.tryEmit(notice)
    }

    override fun onMessage(message: BleMessage) {
        _messages.tryEmit(message)
    }

    override fun onTransportState(change: ConsoleTransport.Change) {
        when (change) {
            ConsoleTransport.Change.CHANNEL_STARTED -> {
                synchronized(rxLock) { rxBuffer.clear() }
                _consoleSession.update { it + 1 }
            }
            ConsoleTransport.Change.SIGNED_OUT -> _authenticated.value = false
            ConsoleTransport.Change.CLOSED -> onClosed()
        }
    }

    /** The connection closed: nothing per connection outlives it. */
    private fun onClosed() {
        synchronized(noteLock) { note = null; notePrev = null }
        currentUser = null
        dropPendingResend("the console closed")
        cancelCapture()
        timers.cancel(commandWatchdog)
        watchdogArmed = false
        preFrameWatchdog = WatchdogState(false, 0, false)
        silentStrikes = 0
        silenceAlerted = false
        timers.cancel(idleFlush)
        clearBinaryBody() // don't let a half-received binary body survive into the next connection
        synchronized(rxLock) { rxBuffer.clear() }
    }

    override fun onSessionRenewed(lastSeq: Long) {
        // The REJECT answered the first DATA frame the renewed session saw, and that frame and every
        // one after it were dropped unrun. ConsoleResend decides what that says about the last
        // tracked command, and whether it goes out once more after the next login (the contract's
        // resend).
        val now = timers.now()
        val last = synchronized(noteLock) { note.also { note = null } }
        val decision = ConsoleResend.decide(last, lastSeq, now)
        // An earlier renewal's command still waiting for its login has not run either: keep it.
        val kept = decision.resend == null && pendingResend != null
        if (decision.resend != null && decision.user != null && last != null) {
            holdResend(decision.resend, decision.user, last.sentAt)
        }
        emitInfo(
            when {
                decision.resend != null ->
                    "HardwareOne renewed the console session, so the last command did not run. Securing the " +
                        "channel again; it is sent again once the same account has logged in."
                kept ->
                    "HardwareOne renewed the console session again. Securing the channel again; the command " +
                        "that did not run earlier is sent once the same account has logged in."
                decision.claim == ConsoleResend.Claim.DID_NOT_RUN ->
                    "HardwareOne renewed the console session, so the last command did not run. Securing the " +
                        "channel again; log in again once it is up, then send it again if you still need it."
                decision.claim == ConsoleResend.Claim.MAY_HAVE_RUN ->
                    "HardwareOne renewed the console session; the last command may not have run. Securing " +
                        "the channel again; log in again once it is up, and check before sending it again."
                else ->
                    "HardwareOne renewed the console session. Securing the channel again; log in again once " +
                        "it is up."
            },
        )
        cancelCapture() // their replies will never come; pages unwind through their timeout paths
        timers.cancel(commandWatchdog) // the silence that follows is not a passphrase problem
        watchdogArmed = false
        preFrameWatchdog = WatchdogState(false, 0, false)
        silentStrikes = 0
        silenceAlerted = false
        timers.cancel(idleFlush)
        clearBinaryBody()
        _authenticated.value = false // the new session is not logged in
        currentUser = null
    }

    override fun onConsoleOnAfterProbe(alert: Boolean, login: Boolean, since: Long) {
        if (alert && lastReplyAt < since && !silenceAlerted) {
            silenceAlerted = true
            emitSilenceAlert(login)
        }
    }

    // Raw-binary reply plumbing (a `fileread … bin` chunk). The firmware sends the file bytes as a
    // ver=0x02 binary frame IMMEDIATELY BEFORE the JSON header (enc:"raw") that describes them, so we
    // stash the blob here and the consumer pairs it with that header. Written on the BLE callback
    // thread, read once from the (main-confined) capture consumer — atomic for cross-thread
    // visibility. Only one `bin` read is ever in flight (transfers are strictly sequential).
    private val pendingBinaryBody = AtomicReference<ByteArray?>(null)

    /** Take and clear the most recent raw-binary Secure-Channel body (see [pendingBinaryBody]).
     *  getAndSet makes the read-and-clear atomic so a concurrent write can't be silently dropped. */
    fun consumeBinaryBody(): ByteArray? = pendingBinaryBody.getAndSet(null)

    /** Drop any held raw-binary body. The map loop calls this before each window request so an
     *  orphan left by a timed-out/mismatched prior window can never be mis-paired with a later
     *  header; also called on disconnect. */
    fun clearBinaryBody() { pendingBinaryBody.set(null) }

    // --- Line assembly ----------------------------------------------------------------

    /** Reassemble the device's chunked, unframed reply stream into console lines. */
    private fun appendSecureRx(text: String) {
        synchronized(rxLock) { rxBuffer.append(text) }
        while (true) {
            val line = synchronized(rxLock) {
                val idx = rxBuffer.indexOf("\n")
                if (idx < 0) return@synchronized null
                rxBuffer.substring(0, idx).also { rxBuffer.delete(0, idx + 1) }
            } ?: break
            emitSecureLine(line)
        }
        // Flush a trailing partial line shortly after the stream goes quiet.
        timers.cancel(idleFlush)
        timers.postDelayed(idleFlush, IDLE_FLUSH_MS)
    }

    private val idleFlush = Runnable {
        val s = synchronized(rxLock) {
            if (rxBuffer.isEmpty()) null else rxBuffer.toString().also { rxBuffer.clear() }
        }
        if (s != null) emitSecureLine(s)
    }

    private fun emitSecureLine(line: String) {
        val l = interceptNotifications(line.trimEnd('\r')) ?: return
        onReplyText()
        if (captureConsume(l)) return
        updateAuthFromReply(l)
        _incoming.tryEmit(l)
    }

    /** Reply text arrived (not only notification cards): the device answered since the last command went out. */
    private fun onReplyText() {
        lastReplyAt = timers.now()
        synchronized(noteLock) { note = null }
    }

    // --- Unsolicited notification cards ----------------------------------------------

    /**
     * Divert `#NOTIF` cards out of the reply stream. Returns the text that remains for the
     * console/capture, or null if the payload was nothing but cards.
     *
     * This MUST run before [captureConsume] and before [updateAuthFromReply]:
     *
     *  1. **Before the capture.** A capture only *starts* on a fragment beginning with '{',
     *     so a card can never hijack a pending reply — but once a capture buffer is non-empty
     *     it appends whatever arrives. Note the real exposure is *between* messages, not
     *     within one: the device holds its tx mutex for a whole framed message and sends
     *     cards non-blocking, so a card arriving mid-message is dropped rather than spliced
     *     in. But a large reply is emitted as several separate sends and the capture buffer
     *     spans all of them, so a card landing in that gap would corrupt the reply. Do not
     *     "optimise away" this check on the reasoning that the device's mutex already covers
     *     it — it does not.
     *  2. **Before the auth sniffer.** [updateAuthFromReply] matches lines that start with
     *     "[ble] Login successful" or a [ConsoleNotice], and a card body carries device-supplied
     *     text (peer names, SSIDs, file names). A card line saying so must not flip our auth state.
     *
     * The classification itself lives in [DeviceNotification.split] so it can be unit-tested
     * without a BLE stack; this method is only its side effects.
     */
    private fun interceptNotifications(text: String): String? {
        val split = DeviceNotification.split(text)
        // A `#NOTIF` line we couldn't parse stays in the remainder on purpose: it reaches the
        // console as raw text, so a card the app can't read is visible in a saved log rather
        // than vanishing into a counter nobody looks at.
        if (split.cards.isEmpty()) return text
        split.cards.forEach { _notifications.tryEmit(it) }

        // A frame carrying only cards did not answer a command. Put back the watchdog that this
        // frame's onAnyReply() just cleared; if the frame also carried reply text, that text
        // *is* an answer and the clear stands.
        if (split.remainder.isBlank()) {
            restoreWatchdogAfterCard()
            return null
        }
        return split.remainder
    }

    // --- Off-console capture (Status / Device pages) --------------------------------
    //
    // Some commands (e.g. `status json`) return a machine-readable reply that should NOT
    // spam the console. While a capture is armed, inbound reply text is diverted into a
    // buffer instead of the console. The firmware has no end-of-reply marker, so the buffer
    // is delivered the moment it forms a complete, balanced top-level JSON object — or, if a
    // reply stalls/never arrives, after [CAPTURE_TIMEOUT_MS]. (We deliberately do NOT flush a
    // partial object on a short idle window: a fragment gap under BLE congestion would then
    // truncate a valid reply and free the slot for the next capture to mis-claim its tail.)
    //
    // A command resent after a renewed session (resendAfterLogin) takes the slot too, as
    // [RESEND_TAG]: no capture is armed while its reply is due, so none can claim it. A JSON reply
    // is held like any capture's and then goes to the console; a text reply passes straight through,
    // and the slot frees once it has been quiet for [RESEND_QUIET_MS].

    @Volatile private var captureTag: String? = null
    private val captureLock = Any()
    private val captureBuf = StringBuilder()
    private val pendingCaptures = ArrayDeque<CaptureReq>() // guarded by captureLock

    private data class CaptureReq(val command: String, val tag: String, val timeoutMs: Long)

    @Volatile private var captureStartedAt = 0L

    private val captureQuietFlush = Runnable { finishCapture(timedOut = false) }
    private val captureTimeout = Runnable { finishCapture(timedOut = true) }

    /**
     * Send [command] and capture its reply off-console under [tag]; the assembled text is
     * delivered once on [captures]. Captures are serialised — if one is in flight, this one
     * queues behind it so each reply maps to the right tag (e.g. a `status json` poll and a
     * `devices json` request can't clobber each other's buffer).
     */
    fun sendCaptured(command: String, tag: String, timeoutMs: Long = CAPTURE_TIMEOUT_MS) {
        if (!isReady()) {
            _captures.tryEmit(Capture(tag, "", timedOut = true))
            return
        }
        submitCapture(CaptureReq(command, tag, timeoutMs))
    }

    /** Start [req] now if the capture slot is free, else queue it behind the armed one. */
    private fun submitCapture(req: CaptureReq) {
        val tag = req.tag
        val startNow = synchronized(captureLock) {
            if (captureTag != null) {
                pendingCaptures.addLast(req); false
            } else {
                // Claim the slot HERE, under the same lock as the check that
                // decided it was free. Assigning captureTag after the block --
                // even @Volatile -- is check-then-act, not mutual exclusion:
                // two threads both read null, both start, and the second
                // overwrites the first's tag. The first command's reply is then
                // delivered under the second's tag and the first caller waits
                // forever. Observed 2026-08-30: an `otastatus json` from the OTA
                // screen re-entering composition started in the SAME millisecond
                // as the transfer loop's `otawrite status`, and the write reply
                // was handed to the status handler, stalling a 4 MB upload.
                claimCaptureLocked(tag)
                true
            }
        }
        if (startNow) startCapture(req.command, tag, req.timeoutMs)
    }

    /** Arm [tag] as the active capture. MUST be called while holding [captureLock]. */
    private fun claimCaptureLocked(tag: String) {
        captureTag = tag
        captureBuf.setLength(0)
    }

    /** Sends a command whose slot the caller has ALREADY claimed via [claimCaptureLocked]. */
    private fun startCapture(command: String, tag: String, timeoutMs: Long) {
        timers.cancel(captureTimeout)
        timers.postDelayed(captureTimeout, timeoutMs.coerceIn(CAPTURE_TIMEOUT_MS, MAX_CAPTURE_TIMEOUT_MS))
        captureStartedAt = timers.now()
        // The verb only: arguments can carry credentials (espnowremote/espnowfetch <peer> <user> <pass>).
        debugLog?.let { log ->
            val verb = command.trimStart().takeWhile { !it.isWhitespace() }
            log("start tag=$tag verb=$verb len=${command.length}")
        }
        val sent = if (tag == RESEND_TAG) {
            emitInfo("Sending the command that did not run again.")
            sendTracked(command, typed = true)
        } else {
            writeCommand(command, watch = false) != 0L
        }
        // Refused (too long for one frame, or no link): finish as timed out now rather than
        // holding the slot, and every capture queued behind it, until the timeout.
        if (!sent) {
            timers.cancel(captureTimeout)
            timers.post(captureTimeout)
        }
    }

    /**
     * Divert reply text into the active capture. Returns true if it was consumed (and so must
     * NOT reach the console).
     *
     * A capture only claims the JSON document it's waiting for: the first claimed fragment must
     * start with '{'. Any other line arriving while a capture is armed — a `Login successful`,
     * an `Authentication required`, an unsolicited broadcast — is NOT swallowed; it falls
     * through to the console and normal auth handling. This keeps the off-console capture from
     * ever eating a reply that isn't its target (notably the login reply).
     */
    private fun captureConsume(text: String): Boolean {
        if (captureTag == null) return false
        val claimed = synchronized(captureLock) {
            if (captureBuf.isEmpty() && !text.trimStart().startsWith("{")) {
                return@synchronized false // not the JSON we're waiting for — let it through
            }
            captureBuf.append(text)
            if (!text.endsWith("\n")) captureBuf.append('\n')
            true
        }
        if (!claimed) {
            debugLog?.invoke("noclaim tag=$captureTag len=${text.length}")
            // The resent command answered with text, not JSON: free the slot once that goes quiet.
            if (captureTag == RESEND_TAG) {
                timers.cancel(captureQuietFlush)
                timers.postDelayed(captureQuietFlush, RESEND_QUIET_MS)
            }
            return false
        }
        debugLog?.invoke("claim tag=$captureTag len=${text.length}")
        // Flush ONLY when the captured buffer is a COMPLETE top-level JSON object (balanced braces).
        // A capture is only ever started by a fragment beginning with '{' (see above), so every
        // capture is JSON — there is no non-JSON reply that needs a quiet-window flush. We therefore
        // do NOT flush a partial object on a short quiet timer: a large reply (e.g. a multi-record
        // `espnowmessages` page) arrives as many fragments, and on a busy link the gap between two of
        // them routinely exceeds any short window. Flushing then delivered a TRUNCATED page (dropping
        // records / advancing the cursor wrong → inconsistent loading) AND freed the capture slot
        // early, so the late fragments got cross-claimed by the next capture. Instead we hold the slot
        // until the object balances here, or until the hard CAPTURE_TIMEOUT_MS fires (genuine stall).
        timers.cancel(captureQuietFlush)
        val complete = synchronized(captureLock) { jsonComplete(captureBuf) }
        if (complete) timers.post(captureQuietFlush)
        return true
    }

    private fun finishCapture(timedOut: Boolean) {
        timers.cancel(captureQuietFlush)
        timers.cancel(captureTimeout)
        val tag = captureTag ?: return
        val text = synchronized(captureLock) {
            captureTag = null
            captureBuf.toString().also { captureBuf.setLength(0) }
        }.trim()
        debugLog?.invoke("finish tag=$tag timedOut=$timedOut len=${text.length}")
        if (tag == RESEND_TAG) {
            // The resent command's JSON reply, held here so no capture could claim it: to the console.
            if (text.isNotEmpty()) text.lines().forEach { _incoming.tryEmit(it) }
        } else {
            _captures.tryEmit(Capture(tag, text, timedOut = timedOut && text.isEmpty()))
            // Nothing at all came back while it waited: on the phone link, the console may be off.
            val waited = timers.now() - captureStartedAt
            if (timedOut && text.isEmpty() && waited >= CAPTURE_TIMEOUT_MS && lastReplyAt < captureStartedAt) {
                transport?.probeConsoleOff(alert = false, login = false)
            }
        }
        // Kick off the next queued capture, if any. Popping and claiming must be
        // ONE critical section: releasing above and claiming here in two steps
        // reopens the same race against a concurrent sendCaptured.
        val next = synchronized(captureLock) {
            pendingCaptures.removeFirstOrNull()?.also { claimCaptureLocked(it.tag) }
        }
        if (next != null) startCapture(next.command, next.tag, next.timeoutMs)
    }

    private fun cancelCapture() {
        timers.cancel(captureQuietFlush)
        timers.cancel(captureTimeout)
        val armed = captureTag
        val queued = synchronized(captureLock) {
            captureTag = null
            captureBuf.setLength(0)
            pendingCaptures.toList().also { pendingCaptures.clear() }
        }
        // Deliver a timed-out Capture for the armed tag and every queued request instead of
        // dropping them silently — multi-step consumers (the windowed fileread loops, busy
        // flags) unwind through their existing timeout paths rather than wedging until app kill.
        armed?.takeIf { it != RESEND_TAG }?.let { _captures.tryEmit(Capture(it, "", timedOut = true)) }
        queued.forEach { if (it.tag != RESEND_TAG) _captures.tryEmit(Capture(it.tag, "", timedOut = true)) }
        // A resend still queued was never written (one already written is in the note).
        if (queued.any { it.tag == RESEND_TAG }) {
            emitInfo("The command that did not run was not sent again (the console session changed). " +
                "Send it again if you still need it.")
        }
    }

    // --- Auth sniffing ----------------------------------------------------------------

    /**
     * Auth state and [notices] from reply text, line by line (a plaintext reply may carry several).
     * Only a line that STARTS with the device's text counts, so mirrored console output that
     * mentions a login (`[login] Login successful for user: …`) cannot flip the state.
     */
    private fun updateAuthFromReply(text: String) {
        for (line in text.split('\n')) {
            if (ConsoleResend.isLoginOk(line)) {
                val user = ConsoleResend.loginUser(line)
                currentUser = user
                _authenticated.value = true
                if (pendingResend != null) timers.post { resendAfterLogin(user) }
                continue
            }
            val notice = ConsoleNotices.parse(line) ?: continue
            _notices.tryEmit(notice)
            when (notice) {
                is ConsoleNotice.SessionExpired, ConsoleNotice.LoggedOut,
                ConsoleNotice.AuthRequired -> {
                    currentUser = null
                    _authenticated.value = false
                }
                // A wrong `login` while logged in leaves the device's existing login bound, and a
                // lockout refuses a login without unbinding one: neither changes what is true.
                ConsoleNotice.AuthFailed, is ConsoleNotice.LockedOut -> Unit
                // Encrypted, so the channel is up, yet the device saw a non-channel write: on the
                // phone link its console session is gone. (Direct path: shown, nothing else.)
                ConsoleNotice.SecureRequired -> transport?.onConsoleNotice(notice)
                // `bledisconnect`: the device ended this session and keeps the link. The ViewModel
                // latches "detached" on this notice so the console does not attach straight back.
                ConsoleNotice.ConsoleSessionEnded -> transport?.onConsoleNotice(notice)
            }
        }
    }

    // --- Outbound ---------------------------------------------------------------------

    /** The transport is up for commands. */
    private fun isReady(): Boolean = transport?.state?.value is ConnectionState.Ready

    /** Maximum raw OTA bytes that fit beside the OTA binary header in one binary frame. */
    fun otaChunkCapacity(): Int =
        ((transport?.binaryCapacity ?: 0) - OtaBleWire.HEADER_SIZE).coerceAtLeast(1)

    /** Queue one byte-exact OTA payload frame. No command watchdog/reply is
     * armed; the caller batches frames and follows them with `otawrite status`,
     * whose explicit offset is the durable checkpoint. */
    fun sendOtaChunk(offset: Long, payload: ByteArray): Boolean {
        val t = transport ?: return false
        if (t.state.value !is ConnectionState.Ready || !t.secure) return false
        if (payload.isEmpty() || payload.size > otaChunkCapacity()) return false
        return t.sendBinary(OtaBleWire.encodeChunk(offset, payload))
    }

    /**
     * Send a free-text CLI command. [resendOnRenewal] is for what the user typed in the console (only
     * ConsoleViewModel.send passes true): on the attach path such a command goes out once more after
     * the next login when HardwareOne renewed its console session before running it (see
     * [ConsoleResend]). Page actions have their own timeouts and refreshes and are never resent.
     */
    fun sendCommand(command: String, resendOnRenewal: Boolean = false) {
        sendTracked(command, typed = resendOnRenewal)
    }

    /** [sendCommand], with the attach path's note of what is still unanswered. False when refused. */
    private fun sendTracked(command: String, typed: Boolean): Boolean {
        // Typed while one that did not run waits for a login: the user has moved on. (Without a login
        // requirement on the device the retyped command runs now, and a later login would run it twice.)
        if (typed && pendingResend != null && !ConsoleResend.isLogin(command)) {
            clearPendingResend()
            emitInfo("The earlier command that did not run will not be sent again.")
        }
        if (!tracksRenewal()) return writeCommand(command, watch = true) != 0L
        // Noted before the write, so a fast reply always clears it (a stale note could count an
        // answered command against the next one).
        val id = noteBeforeWrite(command, typed)
        val seq = writeCommand(command, watch = true)
        noteAfterWrite(id, seq)
        return seq != 0L
    }

    /** The attach path's renewal applies: a secure session on the relay pipe's link. */
    private fun tracksRenewal(): Boolean {
        val t = transport ?: return false
        return t.kind == ConsoleTransport.Kind.PIPE_ATTACH_GATT && t.secure
    }

    // --- Resend after a renewed session (attach path) -------------------------------------
    //
    // SC_REJECT "no channel" answers the first DATA frame of a console session the device renewed
    // under the live link, and every frame since that renewal was dropped unrun. [note] keeps what
    // ConsoleResend.decide needs to tell whether the last command sent with [sendCommand] ran, and
    // whether it is sent once more after the next login (typed, no credentials, the same account).
    // Captured requests are not noted: their pages re-ask through their own timeout paths. Held in
    // memory only, and only for ConsoleResend.WINDOW_MS from the send.

    private val noteLock = Any()
    private var note: ConsoleResend.Note? = null // guarded by noteLock
    private var notePrev: ConsoleResend.Note? = null // guarded by noteLock; restored when the write is refused
    private var noteId = 0L // guarded by noteLock
    // Who the device last said was logged in (its login reply), null once that login ended.
    @Volatile private var currentUser: String? = null

    @Volatile private var pendingResend: String? = null
    @Volatile private var pendingResendUser: String? = null
    @Volatile private var pendingResendSentAt = 0L

    private fun noteBeforeWrite(command: String, typed: Boolean): Long = synchronized(noteLock) {
        val now = timers.now()
        // One unanswered for longer than the window has long been run or dropped by the old session.
        val prev = note?.takeIf { now - it.sentAt <= ConsoleResend.WINDOW_MS }
        notePrev = note
        note = ConsoleResend.Note(
            // Always replaced, so neither a credential nor an older command outlives a newer send.
            command = command.takeIf { typed && ConsoleResend.resendable(it) },
            user = currentUser,
            seq = 0L,
            count = (prev?.count ?: 0) + 1,
            sentAt = now,
        )
        ++noteId
    }

    /** [seq] is the write's send counter, 0 when it was refused (nothing went out). */
    private fun noteAfterWrite(id: Long, seq: Long) = synchronized(noteLock) {
        if (noteId != id) return@synchronized // a newer send took over
        val n = note ?: return@synchronized // answered meanwhile
        note = if (seq == 0L) notePrev else n.copy(seq = seq)
        notePrev = null
    }

    /** Hold [command] for the next login of [user], until [ConsoleResend.WINDOW_MS] after [sentAt]. */
    private fun holdResend(command: String, user: String, sentAt: Long) {
        pendingResend = command
        pendingResendUser = user
        pendingResendSentAt = sentAt
        timers.cancel(resendExpiry)
        val left = sentAt + ConsoleResend.WINDOW_MS - timers.now()
        timers.postDelayed(resendExpiry, left.coerceAtLeast(0L))
    }

    private fun clearPendingResend() {
        pendingResend = null
        pendingResendUser = null
        timers.cancel(resendExpiry)
    }

    /** Drop a held command and say so; [why] completes "…was not sent again (…)". */
    private fun dropPendingResend(why: String) {
        if (pendingResend == null) return
        clearPendingResend()
        emitInfo("The command that did not run was not sent again ($why). Send it again if you still need it.")
    }

    private val resendExpiry = Runnable { dropPendingResend("no login within $RESEND_WINDOW_LABEL of sending it") }

    /**
     * Timers' thread, after a login reply naming [user]. The held command goes out only for the
     * account that sent it. It goes through the capture queue ([RESEND_TAG]), so no capture is armed
     * while its reply is due: the post-login captures would otherwise claim a JSON reply.
     */
    private fun resendAfterLogin(user: String?) {
        if (pendingResend == null) return
        val why = when {
            timers.now() - pendingResendSentAt > ConsoleResend.WINDOW_MS ->
                "more than $RESEND_WINDOW_LABEL passed"
            user == null || user != pendingResendUser -> "a different account logged in"
            !tracksRenewal() || !isReady() -> "the console is not ready"
            else -> null
        }
        if (why != null) {
            dropPendingResend(why)
            return
        }
        val command = pendingResend ?: return
        clearPendingResend()
        submitCapture(CaptureReq(command, RESEND_TAG, CAPTURE_TIMEOUT_MS))
    }

    /**
     * Write one command line on the transport.
     * @param watch when true, arm the silent-device watchdog for this command (see
     * [armCommandWatchdog]). Captured requests pass false — the page that issued them does
     * its own no-response handling.
     * @return the frame's send counter, or 0 when the command was refused (and an error line shown)
     * instead of queued.
     */
    private fun writeCommand(command: String, watch: Boolean): Long {
        val t = transport
        if (t == null || t.state.value !is ConnectionState.Ready) {
            emitError("Not connected.")
            return 0L
        }
        val seq = t.sendLine(command.toByteArray(Charsets.UTF_8))
        if (seq == 0L) return 0L
        if (watch) armCommandWatchdog(command)
        return seq
    }

    // --- Silent-device watchdog -----------------------------------------------------
    //
    // The firmware replies to every command. A *successful* BLE write that gets no reply is
    // therefore a strong sign the device couldn't act on it — most often a secure-channel
    // mismatch (its secret unset / different, or it requires a channel and we're plaintext).
    // At the BLE layer nothing failed, so without this the app just sits there silently.

    private var lastSentWasLogin = false
    private var silentStrikes = 0
    private var silenceAlerted = false
    private var watchdogArmed = false
    private val commandWatchdog = Runnable { watchdogArmed = false; onCommandSilence() }

    /** Watchdog state as it stood just before the current inbound frame cleared it, so a
     *  frame that turns out to be nothing but notification cards can put it back. */
    private data class WatchdogState(val armed: Boolean, val strikes: Int, val alerted: Boolean)
    private var preFrameWatchdog = WatchdogState(false, 0, false)

    private fun armCommandWatchdog(command: String) {
        lastSentWasLogin = command.trimStart().startsWith("login ", ignoreCase = true)
        watchdogArmed = true
        timers.cancel(commandWatchdog)
        timers.postDelayed(commandWatchdog, COMMAND_SILENCE_MS)
    }

    /** Any inbound notification proves the device is responding — clear the watchdog. */
    private fun onAnyReply() {
        preFrameWatchdog = WatchdogState(watchdogArmed, silentStrikes, silenceAlerted)
        timers.cancel(commandWatchdog)
        watchdogArmed = false
        silentStrikes = 0
        silenceAlerted = false
    }

    /**
     * Undo [onAnyReply] for a frame that carried only notification cards.
     *
     * A card is unsolicited — it is not an answer to anything. But [onAnyReply] runs per
     * inbound *frame*, and in secure mode that is before decryption, so a card cannot be
     * excluded upstream. Without this, a device that accepts commands, stops replying, but
     * keeps pushing cards would never trip the silent-device alert.
     *
     * The restored deadline is a full [COMMAND_SILENCE_MS] from now rather than the original
     * one (the pending post is already cancelled by the time we get here), so a steady card
     * stream can still stretch the alert out. That is a far smaller hole than cancelling it.
     */
    private fun restoreWatchdogAfterCard() {
        val prev = preFrameWatchdog
        silentStrikes = prev.strikes
        silenceAlerted = prev.alerted
        if (!prev.armed) return
        watchdogArmed = true
        timers.cancel(commandWatchdog)
        timers.postDelayed(commandWatchdog, COMMAND_SILENCE_MS)
    }

    private fun onCommandSilence() {
        // Login always replies, so one silent login is enough; other commands need two.
        val strikesNeeded = if (lastSentWasLogin) 1 else 2
        silentStrikes++
        val alert = silentStrikes >= strikesNeeded && !silenceAlerted
        // On the phone link, ask de03 first: the console may have been turned off under the live
        // link, which the device does not signal. The alert, if due, follows the answer.
        if (transport?.probeConsoleOff(alert, lastSentWasLogin) == true) return
        if (alert) {
            silenceAlerted = true
            emitSilenceAlert(lastSentWasLogin)
        }
    }

    private fun emitSilenceAlert(login: Boolean) {
        val base = if (login) {
            "No response to login — the device received it but didn't reply."
        } else {
            "The device isn't responding — it received your command but didn't reply."
        }
        val t = transport
        val hint = when {
            // The handshake on this link proved the secret: on the attach, de03 says the console is
            // on; on the phone link, the open stream does.
            t?.kind == ConsoleTransport.Kind.PIPE_ATTACH_GATT || t?.kind == ConsoleTransport.Kind.PHONE_LINK ->
                " HardwareOne may be busy; `bleconsole status` on it shows the console's state."
            t?.secure == true ->
                " The secure channel is on; the device's secret may not match this phone's " +
                    "passphrase (Settings → Secure channel)."
            else ->
                " If the device requires a secure channel, set its passphrase in " +
                    "Settings → Secure channel."
        }
        emitError("⚠ $base$hint")
    }

    private fun emitInfo(text: String) = _messages.tryEmit(BleMessage(text, BleMessage.Kind.INFO)).let {}
    private fun emitError(text: String) = _messages.tryEmit(BleMessage(text, BleMessage.Kind.ERROR)).let {}

    companion object {
        const val CAPTURE_TIMEOUT_MS = 5_000L
        private const val MAX_CAPTURE_TIMEOUT_MS = 60_000L
        private const val IDLE_FLUSH_MS = 250L
        private const val COMMAND_SILENCE_MS = 3_500L
        private const val RESEND_WINDOW_LABEL = "${ConsoleResend.WINDOW_MS / 60_000} minutes"
        /** The resent command's slot in the capture queue (see resendAfterLogin); never a page's tag. */
        private const val RESEND_TAG = "ble:resend"
        /** A resent command answered with text: the capture slot frees once the reply is this quiet. */
        private const val RESEND_QUIET_MS = 500L

        /** True once [sb] holds a complete, balanced top-level JSON value (braces/brackets matched,
         *  not inside a string). Tolerates `{`/`}` appearing inside string values. */
        internal fun jsonComplete(sb: CharSequence): Boolean {
            var depth = 0
            var opened = false
            var inStr = false
            var esc = false
            for (c in sb) {
                if (inStr) {
                    when {
                        esc -> esc = false
                        c == '\\' -> esc = true
                        c == '"' -> inStr = false
                    }
                } else {
                    when (c) {
                        '"' -> inStr = true
                        '{', '[' -> { depth++; opened = true }
                        '}', ']' -> depth--
                    }
                }
            }
            return opened && depth == 0 && !inStr
        }
    }
}
