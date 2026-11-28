package com.hardwareone.console.ble

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The app console's logic that does not depend on which Bluetooth link carries it: the request
 * layer (every command gets an id; replies complete exactly their request), `#NOTIF` card
 * interception, the signed-in account, the silent-device watchdog, the raw-binary body of
 * `fileread … bin`, and the traffic counters.
 *
 * Two links feed it ([BleManager] picks one at a time):
 *  - the direct console (the phone as GATT client of the device's command service, plaintext or
 *    Secure Channel v1): every notification is one [beginFrame]; a plaintext value goes to
 *    [onPlainReply], a reassembled secure text message to [onMessage], a binary one (fragment
 *    ver 0x02) to [onBinaryMessage];
 *  - the phone link's console stream ([PhoneLinkConsole]): a TEXT chain is [onMessage], a BLOB
 *    chain [onBinaryMessage], a CARD [onCard], a MIRROR [onMirror], an ABORT of a TEXT chain
 *    [onCutReply].
 *
 * The only platform pieces it needs (a main-thread Handler, SystemClock, Log) come in as
 * [Timers], [clock] and [debug], so it runs on the JVM.
 *
 * Threading: inbound calls arrive on whatever thread the link delivers on (a binder thread, the
 * link's collector); timers run on the [Timers] thread (the main thread in the app), and so do
 * reply deliveries (captures, verdict callbacks). The request table is guarded by [reqLock] and
 * the mirror buffer by [rxLock]; flows are only touched through the thread-safe `value` /
 * `tryEmit`. No lock is held while calling the link.
 */
class ConsoleCore(
    private val timers: Timers,
    private val link: Link,
    private val clock: () -> Long,
    private val debug: (String) -> Unit = {},
) {
    /** A timer queue on one thread (a main-thread Handler in the app, a manual clock in tests). */
    interface Timers {
        fun post(r: Runnable)
        fun postDelayed(r: Runnable, delayMs: Long)
        fun remove(r: Runnable)
    }

    /** What the shared logic needs from the link in use. */
    interface Link {
        /** A console session is up: commands may be sent. */
        val ready: Boolean
        /** Write one request line. false = not sent; the link has already said why on [messages]. */
        fun write(command: String): Boolean
        /** The sentence the silent-device alert adds for this link. */
        fun silenceHint(): String
        /** The longest request line, `@<id> ` prefix included, that this link and the device take. */
        val lineCapacity: Int get() = BleConstants.MAX_COMMAND_BYTES
    }

    // --- Public state ---------------------------------------------------------------

    private val _authenticated = MutableStateFlow(false)
    val authenticated: StateFlow<Boolean> = _authenticated.asStateFlow()

    /** The signed-in account's role as the login reply named it ("admin" or "user"); null when signed out. */
    private val _sessionRole = MutableStateFlow<String?>(null)
    val sessionRole: StateFlow<String?> = _sessionRole.asStateFlow()

    /** The last sign-in problem the device reported (failed, locked out, session expired). */
    private val _authNotice = MutableStateFlow<AuthNotice?>(null)
    val authNotice: StateFlow<AuthNotice?> = _authNotice.asStateFlow()

    /** Plain-text reply lines for the console. */
    private val _incoming = MutableSharedFlow<String>(extraBufferCapacity = 256)
    val incoming: SharedFlow<String> = _incoming.asSharedFlow()

    /** Connection lifecycle / info / error lines for the console. */
    private val _messages = MutableSharedFlow<BleMessage>(extraBufferCapacity = 128)
    val messages: SharedFlow<BleMessage> = _messages.asSharedFlow()

    /** Off-console captured command replies (e.g. `status json`), keyed by [Capture.tag]. */
    // Room for every request this layer can hold at once: a reset() delivers each waiting and
    // outstanding capture as timed out in one burst, and a dropped emission would leave its page
    // waiting forever (tryEmit drops when the buffer is full).
    private val _captures = MutableSharedFlow<Capture>(extraBufferCapacity = CAPTURE_BUFFER)
    val captures: SharedFlow<Capture> = _captures.asSharedFlow()

    /** Unsolicited notification cards pushed by the device — see [DeviceNotification]. */
    private val _notifications = MutableSharedFlow<DeviceNotification>(extraBufferCapacity = 32)
    val notifications: SharedFlow<DeviceNotification> = _notifications.asSharedFlow()

    /**
     * Verbs this firmware does not have: a request answered `err unknown_command` whose body
     * names the request's own verb (`Unknown command: <verb>`). A forwarded command's peer
     * answering so names another verb and is not reported.
     */
    private val _unsupportedVerbs = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val unsupportedVerbs: SharedFlow<String> = _unsupportedVerbs.asSharedFlow()

    // Per-session raw byte counters (reset on each connect / attach).
    private val _traffic = MutableStateFlow(BleTraffic(0, 0))
    val traffic: StateFlow<BleTraffic> = _traffic.asStateFlow()
    fun addRx(n: Int) { _traffic.value = _traffic.value.let { it.copy(rxBytes = it.rxBytes + n) } }
    fun addTx(n: Int) { _traffic.value = _traffic.value.let { it.copy(txBytes = it.txBytes + n) } }
    fun resetTraffic() { _traffic.value = BleTraffic(0, 0) }

    fun emitInfo(text: String) = _messages.tryEmit(BleMessage(text, BleMessage.Kind.INFO)).let {}
    fun emitError(text: String) = _messages.tryEmit(BleMessage(text, BleMessage.Kind.ERROR)).let {}

    /** The session ended or was renewed: nobody is signed in on it any more. */
    fun signOut() {
        _authenticated.value = false
        _sessionRole.value = null
    }

    /** Forget the last sign-in notice once the UI has shown it. */
    fun clearAuthNotice() { _authNotice.value = null }

    // --- The request layer ----------------------------------------------------------
    //
    // Every outbound command — a capture ([sendCaptured]), a checked command ([sendForVerdict]),
    // a line the person typed or a fire-and-forget verb ([sendCommand]), login, polls, the
    // `otawrite …` checkpoints — is a request: it gets an id and goes out as `@<id> <line>`
    // (BLE_ConsoleReply.h). The device answers each framed request with exactly one
    // `@<id> ok|err …` message, optionally preceded by `@<id> out …` messages (printed lines, or
    // the raw body of `fileread … bin`). A message is a reply only when its header parses, its id
    // is outstanding and its `<len>` matches the bytes that follow; anything unframed is
    // unsolicited (cards, notices, the few printed lines the firmware still sends without an id)
    // and goes to the console, never to a request.
    //
    // Concurrency (the firmware's limits): commands run one at a time on the device's single
    // cmd_exec task, behind a 24-deep queue shared with every other transport (and with a 16-frame
    // OTA burst); the phone link holds at most 16 records in its outbox. A second page request in
    // flight would only save one radio round trip — and since a request's timeout runs from its
    // write, it would also spend its own timeout waiting behind the first one's execution. So:
    //  - page requests (captures and checked commands) keep a window of [PAGE_WINDOW] = 1, in
    //    order, as before;
    //  - lines the person types go out at once, as they always did (up to [CONSOLE_WINDOW]
    //    outstanding), and interleave with a page request freely: ids keep them apart.
    // Every request has a timeout (a dropped Secure Channel frame is never answered).
    //
    // Invariants:
    //  1. A request completes once: removing it from [outstanding] (under [reqLock]) is the claim.
    //  2. Unframed input never completes a request, with one exception that is the device's own
    //     answer without an id: the unsolicited session expiry (the requests in flight were fenced
    //     off with the old session and are never answered). The plaintext refusal of a device
    //     that requires the Secure Channel is framed like any other reply
    //     (`@<id> err secure_channel_required`).
    //  3. A session change the app caused (a framed login or logout that succeeded) ends every
    //     request written BEFORE it that is still outstanding: the device drops replies of
    //     commands admitted under the old session, and every earlier command it did answer was
    //     answered before this reply (one ordered channel). A request written after the login is
    //     left to its own timeout: the device admits it under the old or the new session
    //     depending on its own queue, and in the second case it still answers it.
    //  4. A capture identical (command and tag) to one already waiting is not queued again;
    //     checked commands are never merged.
    //  5. Bounded: [PENDING_MAX] waiting requests, a window of outstanding ones, [EXPIRED_MAX]
    //     remembered expired ids, [PRINTED_MAX_BYTES] of printed lines kept per checked command.

    private enum class Kind { CAPTURE, VERDICT, CONSOLE }

    private class VerdictWait(val json: Boolean, val onReply: (CommandVerdict) -> Unit)

    private class Req(
        val command: String,
        val kind: Kind,
        val tag: String,
        val timeoutMs: Long,
        val verdict: VerdictWait? = null,
    ) {
        var id = ""
        /** Write order (reqLock): lower = written earlier on this link. */
        var seq = 0L
        var busyRetried = false
        /** The start of a line an `out` piece cut (a plaintext batch is split to fit one notification). */
        val partial = StringBuilder()       // reqLock
        val printed = ArrayList<String>() // VERDICT: the lines it printed, for CommandVerdict.lines
        var printedBytes = 0
        var binary: ByteArray? = null     // CAPTURE: a `fileread … bin` body for this request
        var timeout: Runnable? = null
        val verb: String get() = command.trimStart().substringBefore(' ')
    }

    private val reqLock = Any()
    private val pending = ArrayDeque<Req>()                 // reqLock
    private val outstanding = LinkedHashMap<String, Req>()  // reqLock: id -> request
    /** Ids that timed out or were ended: true = a late reply still belongs on the console. */
    private val expired = LinkedHashMap<String, Boolean>()  // reqLock
    private var nextId = 0                                  // reqLock
    private var nextSeq = 0L                                // reqLock
    /** `busy` answers waiting out [BUSY_RETRY_MS]; [reset] unwinds them like the rest. */
    private val retrying = LinkedHashSet<Req>()             // reqLock

    /**
     * Send [command] and capture its reply off-console under [tag]; the reply body is delivered
     * once on [captures] (on the timer thread), or a timed-out capture after [timeoutMs].
     */
    fun sendCaptured(command: String, tag: String, timeoutMs: Long = CAPTURE_TIMEOUT_MS) =
        enqueue(Req(command, Kind.CAPTURE, tag, timeoutMs.coerceIn(CAPTURE_TIMEOUT_MS, MAX_CAPTURE_TIMEOUT_MS)))

    /**
     * Send a checked command: a plain command whose verdict the caller needs. Its printed lines
     * and its reply body still reach the console. [json]: the reply body is a JSON object the
     * caller reads (`llmload`, `llmunload`, …) and becomes [CommandVerdict.line] whole.
     * [onReply] runs once, on the timer thread — also when the link is down, no reply comes
     * within [timeoutMs] of the write, or the session ends.
     */
    fun sendForVerdict(
        command: String,
        timeoutMs: Long = VERDICT_TIMEOUT_MS,
        json: Boolean = false,
        onReply: (CommandVerdict) -> Unit,
    ) = enqueue(
        Req(command, Kind.VERDICT, VERDICT_TAG, timeoutMs.coerceIn(MIN_VERDICT_TIMEOUT_MS, MAX_CAPTURE_TIMEOUT_MS),
            VerdictWait(json, onReply)),
    )

    /** A command the person typed, or a fire-and-forget verb: its output and reply go to the console. */
    fun sendCommand(command: String) = enqueue(Req(command, Kind.CONSOLE, CONSOLE_TAG, CONSOLE_TIMEOUT_MS))

    private fun enqueue(req: Req) {
        if (!link.ready) {
            if (req.kind == Kind.CONSOLE) emitError("Not connected.")
            // On the timer thread, never inside the caller's own call (see [sendForVerdict]).
            timers.post { deliverUnanswered(req) }
            return
        }
        val accepted = synchronized(reqLock) {
            when {
                // A poll already waiting with the same command and tag is not queued twice: while
                // a slow request (a checked `openespnow`, a map window) holds the window, a page
                // polling every few seconds would otherwise pile up copies that all run later.
                // Its one reply serves both asks (captures are delivered by tag).
                req.kind == Kind.CAPTURE &&
                    pending.any { it.kind == Kind.CAPTURE && it.tag == req.tag && it.command == req.command } -> null
                pending.size >= PENDING_MAX -> false
                else -> { pending.addLast(req); true }
            }
        }
        when (accepted) {
            null -> return
            false -> {
                debug("queue full kind=${req.kind}")
                if (req.kind == Kind.CONSOLE) emitError("Too many commands are waiting; try again in a moment.")
                timers.post { deliverUnanswered(req) }
                return
            }
            true -> pump()
        }
    }

    /** Send what the windows allow, in order. */
    private fun pump() {
        while (true) {
            val req = synchronized(reqLock) {
                nextSendableLocked()?.also {
                    pending.remove(it)
                    it.id = allocIdLocked()
                    it.seq = ++nextSeq
                    outstanding[it.id] = it
                }
            } ?: return
            send(req)
        }
    }

    /** The first waiting request its window has room for. MUST be called holding [reqLock]. */
    private fun nextSendableLocked(): Req? {
        var console = 0
        var page = 0
        for (r in outstanding.values) if (r.kind == Kind.CONSOLE) console++ else page++
        for (r in pending) {
            if (r.kind == Kind.CONSOLE) { if (console < CONSOLE_WINDOW) return r }
            else if (page < PAGE_WINDOW) return r
            else if (console >= CONSOLE_WINDOW) return null
        }
        return null
    }

    /** A fresh id: lowercase hex below [ID_LIMIT], never one outstanding or recently expired. */
    private fun allocIdLocked(): String {
        while (true) {
            nextId = if (nextId >= ID_LIMIT) 1 else nextId + 1
            val id = nextId.toString(16)
            if (id !in outstanding && id !in expired) return id
        }
    }

    private fun send(req: Req) {
        val line = ConsoleReply.request(req.id, req.command)
        val size = line.toByteArray(Charsets.UTF_8).size
        val cap = link.lineCapacity
        if (size > cap) {
            val prefix = size - req.command.toByteArray(Charsets.UTF_8).size
            emitError("Command too long (${size - prefix} > ${cap - prefix} bytes).")
            if (take(req)) timers.post { deliverUnanswered(req) }
            return // the caller's pump loop moves on to the next request
        }
        val timeout = Runnable { onTimeout(req) }
        req.timeout = timeout
        timers.postDelayed(timeout, req.timeoutMs)
        // Any line can carry a secret (a typed passphrase or Wi-Fi key, a peer's password in an
        // ESP-NOW relay line, `blesecret`, `phone secret`, `wifiadd`): the log names the verb only.
        debug("send id=${req.id} tag=${req.tag} verb='${ConsoleSecrets.verbOf(req.command)}'")
        if (!link.ready || !link.write(line)) {
            if (!link.ready) emitError("Not connected.")
            if (take(req)) {
                timers.remove(timeout)
                timers.post { deliverUnanswered(req) }
            }
            return
        }
        // Captures do their own no-response handling; every other request arms the watchdog.
        if (req.kind != Kind.CAPTURE) armCommandWatchdog(req.command)
    }

    /** Claim [req] out of [outstanding]: true for the one caller that ends it. */
    private fun take(req: Req, console: Boolean = req.kind == Kind.CONSOLE): Boolean = synchronized(reqLock) {
        if (outstanding[req.id] !== req) return false
        outstanding.remove(req.id)
        expired[req.id] = console
        while (expired.size > EXPIRED_MAX) expired.remove(expired.keys.first())
        true
    }

    private fun onTimeout(req: Req) {
        if (!take(req)) return
        debug("timeout id=${req.id} tag=${req.tag}")
        deliverUnanswered(req)
        pump()
    }

    /** A request that never got an answer: a timed-out capture, a checked command with no verdict. */
    private fun deliverUnanswered(req: Req) {
        flushPartial(req)
        when (req.kind) {
            Kind.CAPTURE -> _captures.tryEmit(Capture(req.tag, "", timedOut = true))
            Kind.VERDICT -> deliverVerdict(req.verdict!!, CommandVerdict(null, req.printed.toList(), timedOut = true))
            Kind.CONSOLE -> Unit // the watchdog speaks for silence; a late reply still shows
        }
    }

    private fun deliverVerdict(v: VerdictWait, verdict: CommandVerdict) {
        try {
            v.onReply(verdict)
        } catch (e: Exception) {
            debug("verdict callback failed: ${e.javaClass.simpleName}")
        }
    }

    /**
     * End outstanding requests unanswered (their session ended under them): every one written
     * before [before] (a login or logout), or all of them when [before] is null (a session expiry).
     */
    private fun endOutstanding(before: Req?) {
        val ended = synchronized(reqLock) {
            outstanding.values.filter { before == null || (it !== before && it.seq < before.seq) }
        }
        for (r in ended) {
            if (!take(r)) continue
            r.timeout?.let { timers.remove(it) }
            timers.post { deliverUnanswered(r) }
        }
        if (ended.isNotEmpty()) schedulePump()
    }

    /**
     * Inbound paths (binder threads, the phone link's collector) never write: the next requests go
     * out from the timer thread, in order with every other write of the app (the direct link's
     * Secure Channel counter is taken at the write, so two writers would race it).
     */
    private val pumpTask = Runnable { pump() }
    private fun schedulePump() = timers.post(pumpTask)

    // --- Inbound ----------------------------------------------------------------------

    private val rxLock = Any()
    private val mirrorBuffer = StringBuilder() // rxLock

    /** Any inbound frame proves the device is responding — clear the watchdog (see [onAnyReply]). */
    fun beginFrame() = onAnyReply()

    /** Plaintext mode: one notification is one message (framed, or an unframed reply/notice). */
    fun onPlainReply(value: ByteArray) = onText(value, plain = true)
    fun onPlainReply(value: String) = onPlainReply(value.toByteArray(Charsets.UTF_8))

    /** One whole device→app text message: a reassembled Secure Channel message, or a TEXT chain. */
    fun onMessage(bytes: ByteArray) = onText(bytes, plain = false)
    fun onMessage(s: String) = onMessage(s.toByteArray(Charsets.UTF_8))

    private fun onText(bytes: ByteArray, plain: Boolean) {
        val f = ConsoleReply.parse(bytes)
        if (f == null) {
            onUnframed(String(bytes, Charsets.UTF_8), plain)
            return
        }
        val text = String(bytes, f.bodyOffset, bytes.size - f.bodyOffset, Charsets.UTF_8)
        if (!f.lengthMatches) {
            // Not a reply: the device never cuts a message (a reply too long for one plaintext
            // notification comes as `err reply_lost`), so this is a damaged one. Show what came;
            // its request runs into its timeout.
            debug("len mismatch id=${f.id} have=${bytes.size - f.bodyOffset} want=${f.len}")
            emitLines(text)
            emitError("⚠ A reply arrived incomplete (${bytes.size - f.bodyOffset} of ${f.len} bytes).")
            return
        }
        val req = synchronized(reqLock) { outstanding[f.id] }
        if (req == null) {
            onLate(f.id, text)
            return
        }
        when (f.kind) {
            ConsoleReply.Kind.OUT -> onPrinted(req, text)
            ConsoleReply.Kind.OK -> complete(req, ok = true, code = null, body = text)
            ConsoleReply.Kind.ERR -> complete(req, ok = false, code = ConsoleReply.Codes.normalize(f.code), body = text)
        }
    }

    /** A framed message for an id that is not outstanding: a late reply, or nobody's. */
    private fun onLate(id: String, text: String) {
        val console = synchronized(reqLock) { expired[id] } == true
        // Lengths only: replies can echo device data (file contents, peer names).
        debug("late id=$id len=${text.length} console=$console")
        if (console) emitLines(text)
    }

    /**
     * `@<id> out`: lines the command printed. They reach the console; a checked command keeps them.
     * A plaintext session gets a batch in pieces that each fit one notification, cut at a line end
     * where one falls in the piece: a piece that ends inside a line keeps that line's start for
     * the next piece (or the reply), so a line is never shown in two halves.
     */
    private fun onPrinted(req: Req, text: String) {
        val lines = synchronized(reqLock) {
            req.partial.append(text)
            val end = req.partial.lastIndexOf("\n")
            if (end < 0) {
                // Bounded: a line that never ends is shown as it grows.
                if (req.partial.length <= PARTIAL_MAX) return
                val whole = req.partial.toString().also { req.partial.clear() }
                listOf(whole.trimEnd('\r'))
            } else {
                val whole = req.partial.substring(0, end + 1)
                req.partial.delete(0, end + 1)
                lines(whole)
            }
        }
        printed(req, lines)
    }

    /** Printed lines of [req]: to the console, and kept by a checked command. */
    private fun printed(req: Req, lines: List<String>) {
        if (req.kind == Kind.VERDICT) {
            synchronized(reqLock) {
                for (l in lines) {
                    if (req.printedBytes + l.length > PRINTED_MAX_BYTES) break
                    req.printed += l
                    req.printedBytes += l.length
                }
            }
        }
        lines.forEach { _incoming.tryEmit(it) }
    }

    /** The reply (or the end) came: a printed line still waiting for its end is shown as it is. */
    private fun flushPartial(req: Req) {
        val rest = synchronized(reqLock) {
            if (req.partial.isEmpty()) null else req.partial.toString().also { req.partial.clear() }
        } ?: return
        printed(req, listOf(rest.trimEnd('\r')))
    }

    /**
     * A binary message (a Secure Channel binary message, or a BLOB chain): `@<id> out <len>\n`
     * and the raw body of a `fileread … bin` window, held for that request's reply. Opaque bytes
     * are never UTF-8-decoded or echoed; one that is not a well-formed `out` for an outstanding
     * capture is dropped (its read re-asks on the reply or the timeout).
     */
    fun onBinaryMessage(bytes: ByteArray) {
        val f = ConsoleReply.parse(bytes)
        if (f == null || f.kind != ConsoleReply.Kind.OUT || !f.lengthMatches) {
            debug("binary dropped len=${bytes.size}")
            return
        }
        val body = bytes.copyOfRange(f.bodyOffset, bytes.size)
        val held = synchronized(reqLock) {
            outstanding[f.id]?.takeIf { it.kind == Kind.CAPTURE }?.also { it.binary = body } != null
        }
        if (!held) debug("binary for id=${f.id} not outstanding len=${body.size}")
    }

    /** The framed `ok` / `err` reply of [req]. */
    private fun complete(req: Req, ok: Boolean, code: String?, body: String, echo: Boolean = true) {
        if (!take(req)) return
        req.timeout?.let { timers.remove(it) }
        flushPartial(req)
        // `busy` always means the command did not run (queue full, no memory): one bounded retry
        // after a short pause. Never for a line the person typed (they see the reason). A command
        // that ran but whose reply could not be delivered answers `reply_lost` instead, which is
        // never retried: running it twice is not safe.
        if (code == ConsoleReply.Codes.BUSY && req.kind != Kind.CONSOLE && !req.busyRetried) {
            req.busyRetried = true
            debug("busy id=${req.id}: retrying once")
            synchronized(reqLock) { retrying += req }
            timers.postDelayed({ requeue(req) }, BUSY_RETRY_MS)
            schedulePump()
            return
        }
        debug("reply id=${req.id} tag=${req.tag} ok=$ok code=$code len=${body.length}")
        applySession(req, ok, code, body)
        if (code == ConsoleReply.Codes.UNKNOWN_COMMAND) {
            CommandReply.unknownVerb(body)?.takeIf { it.equals(req.verb, ignoreCase = true) }
                ?.let { _unsupportedVerbs.tryEmit(it) }
        }
        val bodyLines = lines(body)
        val lost = code == ConsoleReply.Codes.REPLY_LOST
        when (req.kind) {
            Kind.CAPTURE -> {
                val json = body.trimStart().let { it.startsWith("{") || it.startsWith("[") }
                // A lost reply is a failure with its own words (a pure-read page simply asks again
                // on its next poll; anything else does not repeat the command).
                val failure = if (lost) ConsoleReply.replyLostLine(body)
                else if (!ok && !json) CommandReply.firstLine(body).ifEmpty { code } else null
                val c = Capture(req.tag, if (failure == null) body.trim() else "", timedOut = false,
                    failure = failure, code = code, binary = req.binary)
                timers.post { _captures.tryEmit(c) }
            }
            Kind.VERDICT -> {
                val v = req.verdict!!
                if (echo) bodyLines.forEach { _incoming.tryEmit(it) }
                val json = body.trimStart().startsWith("{")
                val line = when {
                    lost -> ConsoleReply.replyLostLine(body)
                    v.json && json -> body.trim()
                    else -> CommandReply.firstLine(body)
                }
                val verdict = CommandVerdict(line, synchronized(reqLock) { req.printed.toList() } + bodyLines,
                    timedOut = false, ok = ok, code = code)
                timers.post { deliverVerdict(v, verdict) }
            }
            Kind.CONSOLE -> {
                if (echo) bodyLines.forEach { _incoming.tryEmit(it) }
                if (lost) emitError("⚠ ${ConsoleReply.REPLY_LOST_TEXT}: do not simply run it again.")
            }
        }
        schedulePump()
    }

    /** The busy pause is over: the request goes first in line again, unless [reset] took it. */
    private fun requeue(req: Req) {
        val ready = link.ready
        val mine = synchronized(reqLock) {
            retrying.remove(req).also { if (it && ready) pending.addFirst(req) }
        }
        if (!mine) return
        if (!ready) { deliverUnanswered(req); return }
        pump()
    }

    /**
     * The sign-in state from a framed result (BLE_Server.cpp): `login` answers `ok` with
     * `[ble] Login successful. User: <u>[ (admin)]`, or `err auth_failed` / `err locked_out`
     * (`… Retry in N seconds.`) / `err failed` (its user store was busy); `logout` answers
     * `ok [ble] Logged out.`; any command on a session that needs a login answers
     * `err auth_required`. A login or logout that succeeded starts a new session on the device,
     * which drops the replies of commands admitted under the old one: they are ended here.
     */
    private fun applySession(req: Req, ok: Boolean, code: String?, body: String) {
        val first = CommandReply.firstLine(body)
        if (code == ConsoleReply.Codes.AUTH_REQUIRED) signOut()
        when (req.verb.lowercase()) {
            "login" -> when {
                ok -> {
                    // The role first: the UI reads it when `authenticated` flips.
                    _sessionRole.value = CommandReply.loginRole(first)
                    _authenticated.value = true
                    _authNotice.value = null
                    endOutstanding(before = req)
                }
                code == ConsoleReply.Codes.AUTH_FAILED ->
                    _authNotice.value = AuthNotice(CommandReply.AuthEvent.AUTH_FAILED, first)
                code == ConsoleReply.Codes.LOCKED_OUT ->
                    _authNotice.value = AuthNotice(CommandReply.AuthEvent.LOCKED_OUT, first)
                // `err failed` (the account store could not be read, or the connection changed
                // during the login) and any other refusal (`bad_request`, `busy`, ...): not a
                // wrong password; the device's own line says why.
                else -> _authNotice.value = AuthNotice(CommandReply.AuthEvent.LOGIN_UNAVAILABLE, first)
            }
            "logout" -> if (ok) {
                signOut()
                endOutstanding(before = req)
            }
        }
    }

    /**
     * An unframed message: a `#NOTIF` card, a session notice, the plaintext secure-channel
     * refusal, or printed lines the firmware still sends without an id. It goes to the console
     * (plaintext: as one emission, as it always has; otherwise line by line).
     */
    private fun onUnframed(raw: String, plain: Boolean) {
        val text = interceptNotifications(if (plain) raw else raw.removeSuffix("\n")) ?: return
        val lines = lines(text)
        // Line-anchored, with the server's own wording: printed output can contain anything.
        lines.firstOrNull { CommandReply.authEvent(it) == CommandReply.AuthEvent.SESSION_EXPIRED }?.let { line ->
            signOut()
            _authNotice.value = AuthNotice(CommandReply.AuthEvent.SESSION_EXPIRED, line.trim())
            // The session's epoch moved on: the device answers nothing admitted under it.
            endOutstanding(before = null)
        }
        if (plain) _incoming.tryEmit(text) else lines.forEach { _incoming.tryEmit(it) }
    }

    /**
     * A CARD record of the phone link: the bare card JSON, without the `#NOTIF ` prefix the
     * direct link carries in-band. It is unsolicited, so it never touches the watchdog (the link
     * does not call [beginFrame] for it). A card the app cannot read reaches the console as the
     * line the direct link would have shown, as [interceptNotifications] does.
     */
    fun onCard(json: String) {
        val line = DeviceNotification.PREFIX + json.trim()
        val card = DeviceNotification.parse(line)
        if (card != null) _notifications.tryEmit(card) else _incoming.tryEmit(line)
    }

    /**
     * A MIRROR record of the phone link: the device's console mirror (`outble`) and `blesend`
     * output — broadcast text, never the answer to a request (it carries no id) and never the
     * sign-in state (it carries other sessions' output, e.g. someone else's `Login successful`).
     * A longer buffer arrives as several records of at most 512 B, so lines are reassembled here
     * and a trailing partial line is flushed when the mirror goes quiet.
     */
    fun onMirror(text: String) {
        val lines = ArrayList<String>()
        synchronized(rxLock) {
            mirrorBuffer.append(text)
            while (true) {
                val idx = mirrorBuffer.indexOf("\n")
                if (idx < 0) break
                lines += mirrorBuffer.substring(0, idx).trimEnd('\r')
                mirrorBuffer.delete(0, idx + 1)
            }
            // Bounded: a mirror that never sends a newline is flushed as it grows.
            if (mirrorBuffer.length > MIRROR_MAX) {
                lines += mirrorBuffer.toString()
                mirrorBuffer.clear()
            }
        }
        lines.forEach { _incoming.tryEmit(it) }
        timers.remove(mirrorFlush)
        timers.postDelayed(mirrorFlush, IDLE_FLUSH_MS)
    }

    private val mirrorFlush = Runnable {
        val s = synchronized(rxLock) {
            if (mirrorBuffer.isEmpty()) null else mirrorBuffer.toString().also { mirrorBuffer.clear() }
        }
        if (s != null) _incoming.tryEmit(s.trimEnd('\r'))
    }

    /**
     * The device cut a TEXT message short (an ABORT of the phone link: its record stalled past
     * the device's bound, or the session changed under it). Its header, when enough arrived to
     * hold it, names the request:
     *  - a cut `out` batch: its lines are lost, the reply still comes;
     *  - a cut `ok`/`err` reply never comes whole, so its request ends now rather than burning
     *    its timeout: a capture as timed out (its page unwinds as for silence and asks again;
     *    the partial is dropped, it may hold file data), a checked command without a verdict, a
     *    typed line with what arrived, marked as cut.
     * A partial too short for its header cannot be attributed: its request runs into its timeout.
     */
    fun onCutReply(partial: ByteArray) {
        val f = ConsoleReply.parse(partial)
        val req = f?.let { synchronized(reqLock) { outstanding[it.id] } }
        if (f == null || req == null) {
            // An unframed message (a notice) shows what came; a framed one nobody waits for, or
            // one cut inside its header, may be data and is not shown.
            if (f == null && (partial.isEmpty() || partial[0] != '@'.code.toByte())) {
                emitLines(String(partial, Charsets.UTF_8))
            } else if (f != null && synchronized(reqLock) { expired[f.id] } == true) {
                emitLines(String(partial, f.bodyOffset, partial.size - f.bodyOffset, Charsets.UTF_8))
            }
            emitError("⚠ The device cut a reply short; the rest did not arrive.")
            return
        }
        val text = String(partial, f.bodyOffset, partial.size - f.bodyOffset, Charsets.UTF_8)
        if (f.kind == ConsoleReply.Kind.OUT) {
            onPrinted(req, text)
            flushPartial(req) // what came of a cut line is shown as cut, not held for its end
            emitError("⚠ The device cut part of a command's output short.")
            return
        }
        if (!take(req)) return
        req.timeout?.let { timers.remove(it) }
        debug("cut id=${req.id} tag=${req.tag} len=${text.length}")
        if (req.kind == Kind.CAPTURE) {
            emitError("⚠ The device cut a reply short (${text.length} characters arrived); asking again.")
        } else {
            emitLines(text)
            emitError("⚠ The device cut that reply short; the rest did not arrive.")
        }
        timers.post { deliverUnanswered(req) }
        schedulePump()
    }

    fun onCutReply(partial: String) = onCutReply(partial.toByteArray(Charsets.UTF_8))

    private fun emitLines(text: String) = lines(text).forEach { _incoming.tryEmit(it) }

    /** A message's lines, without the trailing newline batches end in; empty for an empty body. */
    private fun lines(text: String): List<String> {
        val t = text.removeSuffix("\n")
        if (t.isEmpty()) return emptyList()
        return t.split('\n').map { it.trimEnd('\r') }
    }

    // --- Unsolicited notification cards ----------------------------------------------

    /**
     * Divert `#NOTIF` cards out of an unframed message. Returns the text that remains for the
     * console, or null if the payload was nothing but cards. A framed message never carries a
     * card (cards are unsolicited and never framed), so this runs on unframed messages only —
     * and before the session-notice match: a card body carries device-supplied text (peer
     * names, SSIDs, file names), and a card saying "[ble] Session expired" must not sign out.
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
        // frame's onAnyReply() just cleared; if the frame also carried other text, the clear stands.
        if (split.remainder.isBlank()) {
            restoreWatchdogAfterCard()
            return null
        }
        return split.remainder
    }

    // --- Silent-device watchdog -----------------------------------------------------
    //
    // The firmware replies to every command. A *successful* write that gets no reply is
    // therefore a strong sign the device couldn't act on it — most often a secure-channel
    // mismatch (its secret unset / different, or it requires a channel and we're plaintext).
    // At the link layer nothing failed, so without this the app just sits there silently.
    // (Per-request timeouts end the requests; this is the person-facing diagnosis.)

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
        timers.remove(commandWatchdog)
        timers.postDelayed(commandWatchdog, COMMAND_SILENCE_MS)
    }

    /** Any inbound notification proves the device is responding — clear the watchdog. */
    private fun onAnyReply() {
        preFrameWatchdog = WatchdogState(watchdogArmed, silentStrikes, silenceAlerted)
        timers.remove(commandWatchdog)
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
        timers.remove(commandWatchdog)
        timers.postDelayed(commandWatchdog, COMMAND_SILENCE_MS)
    }

    private fun onCommandSilence() {
        // Login always replies, so one silent login is enough; other commands need two.
        val strikesNeeded = if (lastSentWasLogin) 1 else 2
        silentStrikes++
        if (silentStrikes >= strikesNeeded && !silenceAlerted) {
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
        emitError("⚠ $base${link.silenceHint()}")
    }

    // --- Teardown -------------------------------------------------------------------

    /**
     * The session ended (link closed, stream ended or renewed): unwind everything that belonged to
     * it. Outstanding and waiting requests are delivered as unanswered (timed-out captures,
     * verdict-less checked commands) at once, so multi-step consumers (the windowed fileread
     * loops, busy flags, a waiting checked command) unwind through their timeout paths; partial
     * lines never survive into the next session.
     */
    fun reset() {
        val all = synchronized(reqLock) {
            val list = outstanding.values.toList() + pending.toList() + retrying.toList()
            outstanding.clear()
            pending.clear()
            retrying.clear()
            expired.clear()
            list
        }
        timers.remove(pumpTask)
        for (r in all) {
            r.timeout?.let { timers.remove(it) }
            // On the timer thread: reset() runs on the link's thread (a binder thread, the phone
            // link's collector), and verdict callbacks touch the UI's state.
            timers.post { deliverUnanswered(r) }
        }
        timers.remove(commandWatchdog)
        watchdogArmed = false
        preFrameWatchdog = WatchdogState(false, 0, false)
        silentStrikes = 0
        silenceAlerted = false
        timers.remove(mirrorFlush)
        synchronized(rxLock) { mirrorBuffer.clear() }
    }

    companion object {
        private const val IDLE_FLUSH_MS = 250L
        private const val MIRROR_MAX = 4096
        const val CAPTURE_TIMEOUT_MS = 5_000L
        private const val MAX_CAPTURE_TIMEOUT_MS = 60_000L
        /** How long a checked command waits on the wire for its verdict by default. */
        const val VERDICT_TIMEOUT_MS = 4_000L
        private const val MIN_VERDICT_TIMEOUT_MS = 1_000L
        /** A typed line's request ends after this; a later reply still reaches the console. */
        const val CONSOLE_TIMEOUT_MS = 30_000L
        /** Page requests (captures, checked commands) outstanding at once: see the section comment. */
        const val PAGE_WINDOW = 1
        /** Typed lines outstanding at once (they go out as they are typed). */
        const val CONSOLE_WINDOW = 8
        private const val PENDING_MAX = 64
        /** Every capture [reset] can deliver at once (waiting + outstanding + retrying), with room. */
        private const val CAPTURE_BUFFER = 2 * PENDING_MAX + 2 * (PAGE_WINDOW + CONSOLE_WINDOW)
        private const val EXPIRED_MAX = 32
        private const val PRINTED_MAX_BYTES = 8 * 1024
        private const val BUSY_RETRY_MS = 300L
        /** Ids are 1..ffff: at most four hex digits, so the prefix is at most [REQUEST_PREFIX_MAX] bytes. */
        private const val ID_LIMIT = 0xffff
        /** The longest `@<id> ` prefix this layer writes ('@', four digits, a space). */
        const val REQUEST_PREFIX_MAX = 6
        private const val VERDICT_TAG = "#verdict"
        private const val CONSOLE_TAG = "#console"
        /** A printed line longer than this without its end is shown as it is. */
        private const val PARTIAL_MAX = 4 * 1024
        private const val COMMAND_SILENCE_MS = 3_500L
    }
}
