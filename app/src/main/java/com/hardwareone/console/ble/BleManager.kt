package com.hardwareone.console.ble

import android.Manifest
import android.app.Activity
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.hardwareone.console.BuildConfig
import com.hardwareone.console.pipe.ConsoleStreamHandle
import com.hardwareone.console.pipe.PhonePipe
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The console's Bluetooth facade: everything the UI needs, as flows and calls, over three parts.
 *
 * - [ConsoleCore] is the transport-neutral console: reply lines ([incoming]), notification cards,
 *   captures, auth sniffing, the silent-device watchdog, the attach path's resend and binary bodies.
 * - [LegacyGattTransport] is the GATT client: the direct path ([connect], `openble`) and the
 *   design-A attach over the relay pipe's link ([attach]), with Secure Channel v1 framing.
 * - [PhoneLinkTransport] is the console stream inside the phone link session (v2): HardwareOne
 *   opens it while it offers the console and this phone wants it.
 *
 * One console at a time. The core is bound to one transport ([active]); the other's console
 * callbacks are dropped, its lifecycle lines still reach the console. The phone link's stream is
 * preferred whenever HardwareOne offers it; the design-A attach is the fallback when it does not
 * (a relay-only secret with `blesecret` set: the attach finds the command service, or says there is
 * none). While the GATT client holds the console, CONSOLE_WANTED is 0.
 *
 * CONSOLE_WANTED = ("Open console when the phone link is up" on a pipe session no direct console
 * used, or an attach the user asked for on this pipe session) && this facade is live (its ViewModel
 * not cleared) && the GATT client idle && no detach on this pipe session && (the app visible, or
 * hidden or idle for at most 30 min: result traffic counts). The facade maps the stream's phases onto [ConnectionState]: none expected →
 * Disconnected; expected or opening → Securing; INFO → Ready; closed → Disconnected, or Failed
 * when HardwareOne never opened it.
 *
 * Security is **app-layer** on the GATT paths (HardwareOne Secure Channel v1, no BLE bonding) and
 * the phone link's own on the stream. Neither path ever shows or logs the device's address.
 *
 * Threading: GATT callbacks arrive on a binder thread and the stream's on the pipe's engine thread;
 * timeouts, flushing and the arbitration run on a main-thread [Handler] shared by all parts. Flows
 * are safe to read from any thread.
 */
class BleManager(context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    // The capture trace (tags, verbs, lengths) goes to logcat in debug builds only.
    private val core = ConsoleCore(HandlerTimers(handler), debugLog = if (BuildConfig.DEBUG) captureTrace else null)
    private val gatt = LegacyGattTransport(context, handler)
    private val phoneLink = PhoneLinkTransport(now = { SystemClock.elapsedRealtime() })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app = context.applicationContext as? Application

    /** The transport the core is bound to: the GATT client unless the phone link's stream holds the console. */
    private val active = MutableStateFlow<ConsoleTransport>(gatt)

    private val gattRoute = Route(gatt)
    private val linkRoute = Route(phoneLink)

    init {
        bindCore(gatt)
        phoneLink.bind(linkRoute)
        // Newest wins, as for the GATT client's release hook: an older facade released after this
        // one started must not take CONSOLE_WANTED down, or the stream, with it.
        owner.set(this)
    }

    // --- Public state ---------------------------------------------------------------

    val state: StateFlow<ConnectionState> = derived(gatt.state, phoneLink.state) {
        val g = gatt.state.value
        val l = phoneLink.state.value
        when {
            active.value !== phoneLink -> g
            // A scan while the stream is idle or closed is what the page should show.
            g is ConnectionState.Scanning && l !is ConnectionState.Ready && l !is ConnectionState.Securing -> g
            else -> l
        }
    }

    val scanResults: StateFlow<List<DiscoveredDevice>> get() = gatt.scanResults

    val authenticated: StateFlow<Boolean> get() = core.authenticated

    /** Counts console sessions (each starts signed out): see [ConsoleCore.consoleSession]. */
    val consoleSession: StateFlow<Long> get() = core.consoleSession

    val deviceInfo: StateFlow<DeviceInfo?> = derived(gatt.deviceInfo, phoneLink.deviceInfo) {
        if (active.value === phoneLink) phoneLink.deviceInfo.value else gatt.deviceInfo.value
    }

    /** Plain-text reply lines for the console. */
    val incoming: SharedFlow<String> get() = core.incoming

    /** Connection lifecycle / info / error lines for the console. */
    val messages: SharedFlow<BleMessage> get() = core.messages

    /** Off-console captured command replies (e.g. `status json`), keyed by [Capture.tag]. */
    val captures: SharedFlow<Capture> get() = core.captures

    /** Unsolicited notification cards pushed by the device — see [DeviceNotification]. */
    val notifications: SharedFlow<DeviceNotification> get() = core.notifications

    /** Device notices parsed from replies (lockout, expiry, session ended…) — see [ConsoleNotices]. */
    val notices: SharedFlow<ConsoleNotice> get() = core.notices

    /**
     * The console rides the phone link: from [attach] until the GATT client closes, or while the
     * link's console stream is expected, opening or open.
     */
    val attachedViaPipe: StateFlow<Boolean> = derived(gatt.attachedViaPipe, phoneLink.state) {
        gatt.attachedViaPipe.value ||
            (active.value === phoneLink && phoneLink.state.value.let { it is ConnectionState.Securing || it is ConnectionState.Ready })
    }

    /**
     * Sticky attach-path failure text for the UI (null = none). Like [secureFailure], it outlives
     * the connection card; cleared by [clearAttachFailure] or the next connect attempt.
     */
    val attachFailure: StateFlow<String?> get() = gatt.attachFailure

    fun clearAttachFailure() = gatt.clearAttachFailure()

    /**
     * Why the last attach ended before Ready (null = none, or a new attempt started). Unlike
     * [attachFailure] it is set for automatic attaches too, which show no dialog.
     */
    val attachProblem: StateFlow<AttachProblem?> get() = gatt.attachProblem

    /** The pipe session the latest attach ran on, and so the one [attachProblem] describes (0 = none). */
    val attachProblemSession: Long get() = gatt.attachProblemSession

    val isBluetoothSupported: Boolean get() = gatt.isBluetoothSupported
    val isBluetoothEnabled: Boolean get() = gatt.isBluetoothEnabled

    /** Per-session raw byte counters (reset on each connect, or each stream on the phone link). */
    val traffic: StateFlow<BleTraffic> = derived(gatt.traffic, phoneLink.traffic) {
        if (active.value === phoneLink) phoneLink.traffic.value else gatt.traffic.value
    }

    /** The console runs on the phone link's console stream (v2), Ready or on its way. */
    val consoleOnPhoneLink: Boolean get() = active.value === phoneLink

    /**
     * Counts the phone link stream's CREDIT grants. A frame refused for want of credit
     * ([sendOtaChunk] false while [consoleOnPhoneLink]) can be tried again once this changes.
     */
    val consoleCredit: StateFlow<Long> get() = phoneLink.credit

    // --- Secure channel -------------------------------------------------------------

    /** Configure (or clear) the pre-shared key. Takes effect on the next connect. */
    fun setPsk(newPsk: ByteArray?) = gatt.setPsk(newPsk)

    /** Mark whether a secure channel is configured (a passphrase exists), key or not. */
    fun setSecureExpected(expected: Boolean) = gatt.setSecureExpected(expected)

    /** Mark that the stored passphrase cannot be unlocked (the ViewModel found it unreadable). */
    fun setSecureLocked(locked: Boolean) = gatt.setSecureLocked(locked)

    val secureChannelLocked: Boolean get() = gatt.secureChannelLocked

    val secureModeConfigured: Boolean get() = gatt.secureModeConfigured

    /** A direct connection was made before (its device is kept in memory for [reconnect]). Main thread. */
    val hasLastDevice: Boolean get() = gatt.hasLastDevice

    /**
     * Terminal secure-handshake failure for the Devices page's dialog: sticky until the user
     * dismisses it or a new connect attempt starts.
     */
    val secureFailure: StateFlow<String?> get() = gatt.secureFailure

    /** Devices-page failure dialog dismissed. */
    fun dismissSecureFailure() = gatt.dismissSecureFailure()

    // --- The phone link's console stream: arbitration ------------------------------------
    //
    // Main thread unless noted. Per pipe session (PhonePipe.ConsoleLink.session, never 0): what the
    // user asked for there, what ended there. A new session starts clean.

    @Volatile private var released = false
    private var openOnLink = false // "Open console when the phone link is up"
    private var linkSession = 0L // the pipe session the latches below describe
    private var requestedSession = 0L // the user attached on this session (the setting aside)
    private var detachedSession = 0L // the user detached on this session: CONSOLE_WANTED stays 0
    private var openFailedSession = 0L // HardwareOne did not open the stream in time on this session
    // A direct console ran on this session: the setting opens the stream only on a session no direct
    // console used (as the old ready-edge attach did), so a direct session that ends (an OTA reboot,
    // a disconnect) never moves the console to the phone link's board by itself.
    private var directSession = 0L
    private var offWait = false // CLOSE 3 (console off) while still offered: wait for it to go 0 and back
    private var gattClaim = false // a GATT connect or attach is being started: one console at a time
    private var wantedHoldUntil = 0L // CONSOLE_WANTED forced to 0 until then (a deliberate flag change)
    private var pendingAttach: Pair<PhonePipe.ConsoleLink, Boolean>? = null // offer not known yet
    private var lastOffered: Boolean? = null

    private val evaluateTask = Runnable { evaluate() }
    private val stopScanTask = Runnable { if (linkHoldsConsole()) gatt.stopScan() }

    /**
     * Expected, but HardwareOne has not opened the stream: after a CLOSE 1 it retries after 2, 5 and
     * 10 s, then only on a flag change, so this gives up shortly after the longest step.
     */
    private val openTimeout = Runnable {
        if (!phoneLink.expectingStream || active.value !== phoneLink) return@Runnable
        openFailedSession = linkSession
        phoneLink.stopExpecting(OPEN_FAILED)
        core.onMessage(BleMessage(OPEN_FAILED_HINT, BleMessage.Kind.INFO))
    }

    /** "Open console when the phone link is up". Turning it off leaves a console in use open. */
    fun setOpenConsoleOnLink(on: Boolean) {
        handler.post {
            if (!on && phoneLink.busy && linkSession != 0L) requestedSession = linkSession
            openOnLink = on
            evaluate()
        }
    }

    /**
     * Main thread, on every change that bears on the console stream (the pipe's link, its offer, a
     * stream, the GATT client, visibility, the user's choices, a periodic check): sets
     * CONSOLE_WANTED and moves the console to the stream, or off it.
     */
    private fun evaluate() {
        handler.removeCallbacks(evaluateTask)
        if (released) return
        val pipeLink = PhonePipe.consoleLink.value
        val session = pipeLink?.session ?: 0L
        if (session != linkSession) {
            linkSession = session
            offWait = false
            handler.removeCallbacks(openTimeout)
        }
        val offered = PhonePipe.state.value.consoleOffered
        if (offered != true) offWait = false
        if (offered != lastOffered) {
            lastOffered = offered
            if (offered == true && openFailedSession == session) openFailedSession = 0L // a real change: try again
        }
        pendingAttach?.let { (l, user) ->
            if (pipeLink == null || pipeLink.session != l.session) pendingAttach = null
            else if (offered != null) {
                pendingAttach = null
                resolveAttach(l, user, offered)
                return // resolveAttach evaluates again
            }
        }
        val now = SystemClock.elapsedRealtime()
        val g = gatt.state.value
        val gattIdle = g is ConnectionState.Disconnected || g is ConnectionState.Scanning || g is ConnectionState.Failed
        val gattBusy = gattClaim || gatt.attachedViaPipe.value || !gattIdle
        // A direct console to another board, up or on its way (retries included), latches this pipe
        // session. One to the pipe's own device is not: the pipe closes it and the console moves here.
        if (pipeLink != null && !gattIdle && !gatt.attachedViaPipe.value &&
            gatt.kind == ConsoleTransport.Kind.DIRECT_GATT && !gatt.lastDeviceIs(pipeLink.device)
        ) {
            directSession = session
        }
        val owned = owner.get() === this
        val wanted = owned && pipeLink != null && !gattBusy && now >= wantedHoldUntil && session != detachedSession &&
            ((openOnLink && session != directSession) || session == requestedSession) && inUse(now)
        // Only the newest facade speaks for the console (an older one would hold it down).
        if (owned) PhonePipe.setConsoleWanted(wanted)
        when {
            // A re-OPEN that crossed the user's detach: not this session's console any more.
            phoneLink.hasStream && session != 0L && session == detachedSession -> phoneLink.closeStream(null)
            // HardwareOne closes it (CLOSE 4) once it sees CONSOLE_WANTED fall; until then it stays bound.
            phoneLink.hasStream -> if (wanted || !gattBusy) switchTo(phoneLink)
            wanted && offered == true && !offWait && openFailedSession != session -> {
                phoneLink.linkMtu = pipeLink?.mtu ?: 0
                switchTo(phoneLink)
                if (!phoneLink.expectingStream) {
                    phoneLink.expect()
                    handler.removeCallbacks(openTimeout)
                    handler.postDelayed(openTimeout, OPEN_TIMEOUT_MS)
                }
            }
            else -> {
                handler.removeCallbacks(openTimeout)
                phoneLink.stopExpecting()
            }
        }
        // No scan beside the stream's console: its state hides the scan's STOP. Posted, as the
        // scan's own state change comes back here.
        if (gatt.state.value is ConnectionState.Scanning && linkHoldsConsole()) handler.post(stopScanTask)
        // Again when CONSOLE_WANTED may rise after a hold, and now and then for the idle window.
        val hold = wantedHoldUntil - now
        if (hold > 0) handler.postDelayed(evaluateTask, hold.coerceAtMost(RECHECK_MS))
        else if (pipeLink != null) handler.postDelayed(evaluateTask, RECHECK_MS)
    }

    /** The app is visible, or was within the idle window, or the console carried results within it. */
    private fun inUse(now: Long): Boolean {
        if (PhonePipe.hiddenForMs(now) <= CONSOLE_IDLE_MS) return true
        val last = phoneLink.lastTrafficAt
        return last != 0L && now - last <= CONSOLE_IDLE_MS
    }

    /** Main thread. The core moves to [t]: what the old connection left (captures, login, text) ends first. */
    private fun switchTo(t: ConsoleTransport) {
        if (active.value === t) return
        core.onTransportState(ConsoleTransport.Change.SIGNED_OUT)
        core.onTransportState(ConsoleTransport.Change.CLOSED)
        bindCore(t)
    }

    private fun bindCore(t: ConsoleTransport) {
        active.value = t // first, so its route forwards from now on
        core.bind(t) // the core sends on t; it also makes itself t's listener…
        t.bind(if (t === phoneLink) linkRoute else gattRoute) // …which the route replaces again
    }

    /**
     * Engine thread (or wherever the pipe publishes it), synchronously: the stream's first record
     * comes right after. Binding is all that happens here; the arbitration runs on the main thread.
     */
    private fun onStreamPublished(stream: ConsoleStreamHandle?) {
        if (stream == null) {
            // The pipe clears the handle under its lock, before the stream's own end (with the
            // P4's CLOSE reason) is handed to its listener, and nothing orders that hand-over
            // against this thread's post. So this is only a backstop, well after it: it ends what
            // is still bound of that stream, and only that one (a stream its listener already
            // ended, or one a re-OPEN replaced, is left alone).
            val gone = lastPublished.getAndSet(null) ?: return
            handler.postDelayed({ phoneLink.release(gone) }, RELEASE_BACKSTOP_MS)
        } else {
            lastPublished.set(stream)
            if (released || owner.get() !== this) return
            PhonePipe.consoleLink.value?.let { phoneLink.linkMtu = it.mtu }
            if (phoneLink.closeIfStarted(stream, REOPEN_INFO)) {
                // Started under an older console (its INFO went there): closed, and CONSOLE_WANTED
                // dips so HardwareOne reopens a fresh, signed-out stream for this one on its rise.
                handler.post {
                    wantedHoldUntil = SystemClock.elapsedRealtime() + WANTED_FLAP_MS
                    evaluate()
                }
                return
            }
            phoneLink.adopt(stream)
            // INFO is HardwareOne's first write at OPEN_OK; a stream that never starts is closed so it reopens.
            handler.postDelayed({ if (phoneLink.closeIfNotReady(stream, INFO_MISSING)) evaluate() }, INFO_TIMEOUT_MS)
        }
        handler.post(evaluateTask)
    }

    /** The stream the pipe published last (null once cleared), for [onStreamPublished]. */
    private val lastPublished = AtomicReference<ConsoleStreamHandle?>(null)

    /** Any thread: HardwareOne ended the stream with [reason] (its CLOSE 1..5, or null). */
    private fun onLinkStreamEnded(reason: Int?) {
        handler.post {
            if (reason == PhoneLinkTransport.CLOSE_CONSOLE_OFF && PhonePipe.state.value.consoleOffered == true) offWait = true
            evaluate()
        }
    }

    /** The console is on the stream, or on its way there. */
    private fun linkHoldsConsole(): Boolean = active.value === phoneLink && phoneLink.busy

    /**
     * Main thread: [start] a GATT connect or attach. CONSOLE_WANTED falls first (one console at a
     * time). [direct]: a direct connect, which latches the current pipe session (see [directSession]).
     */
    private fun claimForGatt(direct: Boolean = false, start: () -> Unit) {
        if (direct) PhonePipe.consoleLink.value?.let { directSession = it.session }
        switchTo(gatt)
        gattClaim = true
        evaluate()
        start()
        // After the attach's own post: by then the client is busy, or it gave up and stays idle.
        handler.post {
            gattClaim = false
            evaluate()
        }
    }

    // --- Lifecycle --------------------------------------------------------------------

    /**
     * Unregister/teardown. Call from ViewModel.onCleared(). An attached console logs out first, as a
     * detach does: the pipe's foreground service keeps the process and the link alive past the
     * ViewModel, so the device's session would otherwise stay signed in for the next attach. The
     * console stream closes at once (its login ends with it) and CONSOLE_WANTED falls.
     */
    fun release() {
        released = true
        handler.removeCallbacks(evaluateTask)
        handler.removeCallbacks(openTimeout)
        app?.unregisterActivityLifecycleCallbacks(visibility)
        if (owner.compareAndSet(this, null)) {
            PhonePipe.setConsoleWanted(false)
            phoneLink.closeStream(null)
        } else {
            phoneLink.abandon() // a newer console took the stream over: leave it open
        }
        scope.cancel()
        gatt.release()
    }

    /**
     * The pipe published [link]; the ViewModel calls this on every publish, before it decides
     * whether to attach. A direct client to that same device is closed and the console routed to
     * the attach path. Attaching stays the ViewModel's call (its setting and the detach latch apply).
     */
    fun onPipeLinkPublished(link: PhonePipe.ConsoleLink) {
        gatt.onPipeLinkPublished(link)
        handler.post(evaluateTask)
    }

    // --- Scanning and connecting --------------------------------------------------------

    fun startScan() = gatt.startScan()

    fun stopScan() = gatt.stopScan()

    fun connect(address: String) {
        val pipeLink = PhonePipe.consoleLink.value
        // The pipe's own device rides its link: the console goes there (in memory only, never logged).
        if (pipeLink != null && runCatching { pipeLink.device.address == address }.getOrDefault(false)) {
            attach(pipeLink)
            return
        }
        claimForGatt(direct = true) { gatt.connect(address) }
    }

    fun connect(device: BluetoothDevice) {
        val pipeLink = PhonePipe.consoleLink.value
        if (pipeLink != null && runCatching { pipeLink.device.address == device.address }.getOrDefault(false)) {
            attach(pipeLink)
            return
        }
        claimForGatt(direct = true) { gatt.connect(device) }
    }

    /**
     * Puts the console on the pipe's link (posts to the main handler): the console stream when
     * HardwareOne offers it, else the design-A attach (whose service discovery finds out whether
     * there is a command service). No-op if a console connection is already up or connecting, or if
     * [link] is no longer the pipe's current link. [userInitiated] false (the pipe's ready edge)
     * reports a failure in the console and through [attachProblem] only, without the sticky
     * [attachFailure] dialog that would return every edge. A user's attach lifts a detach on this
     * pipe session.
     */
    fun attach(link: PhonePipe.ConsoleLink, userInitiated: Boolean = true) {
        handler.post {
            if (released || PhonePipe.consoleLink.value?.session != link.session) return@post
            val offered = PhonePipe.state.value.consoleOffered
            if (offered == null) {
                pendingAttach = link to userInitiated // decided once the HELLO's offer is known
                evaluate()
            } else {
                resolveAttach(link, userInitiated, offered)
            }
        }
    }

    private fun resolveAttach(pipeLink: PhonePipe.ConsoleLink, userInitiated: Boolean, offered: Boolean) {
        if (!offered) {
            // D7: no stream on offer, so the design-A attach, when the link has the command service.
            if (phoneLink.busy) {
                evaluate()
                return
            }
            claimForGatt { gatt.attach(pipeLink, userInitiated) }
            return
        }
        if (userInitiated) {
            requestedSession = pipeLink.session
            if (detachedSession == pipeLink.session) detachedSession = 0L
            if (directSession == pipeLink.session) directSession = 0L
            if (openFailedSession == pipeLink.session) {
                // HardwareOne may have stopped retrying: drop CONSOLE_WANTED for a moment so it sees a rise.
                openFailedSession = 0L
                wantedHoldUntil = SystemClock.elapsedRealtime() + WANTED_FLAP_MS
            }
        }
        evaluate()
    }

    fun reconnect() {
        handler.post {
            val pipeLink = PhonePipe.consoleLink.value
            when {
                // The console last ran over the pipe's link: back there, never a direct connect.
                gatt.kind == ConsoleTransport.Kind.PIPE_ATTACH_GATT && pipeLink != null -> attach(pipeLink)
                gatt.kind == ConsoleTransport.Kind.PIPE_ATTACH_GATT -> gatt.reconnect() // says what to wait for
                // The last direct device now rides the pipe's link: the stream or the attach, as connect() routes it.
                pipeLink != null && gatt.lastDeviceIs(pipeLink.device) -> attach(pipeLink)
                else -> claimForGatt(direct = true) { gatt.reconnect() }
            }
        }
    }

    /** User detach: on the stream, the phone's CLOSE; on the attach path, a best-effort encrypted logout (≤1 s), then close the client only. */
    fun detach() {
        handler.post {
            if (!linkHoldsConsole()) {
                gatt.detach()
                return@post
            }
            detachedSession = linkSession
            requestedSession = 0L
            // Before the CLOSE, so a re-OPEN crossing it is refused.
            if (owner.get() === this) PhonePipe.setConsoleWanted(false)
            handler.removeCallbacks(openTimeout)
            phoneLink.closeStream(DETACHED_INFO)
            evaluate()
        }
    }

    fun disconnect() {
        // The phone link keeps its link either way: on the stream a disconnect is a detach.
        if (linkHoldsConsole()) detach() else gatt.disconnect()
    }

    // --- Console I/O ------------------------------------------------------------------

    /** Take and clear the most recent raw-binary Secure-Channel body (a `fileread … bin` chunk). */
    fun consumeBinaryBody(): ByteArray? = core.consumeBinaryBody()

    /** Drop any held raw-binary body (the map loop calls this before each window request). */
    fun clearBinaryBody() = core.clearBinaryBody()

    /**
     * Send [command] and capture its reply off-console under [tag]; the assembled text is
     * delivered once on [captures]. Captures are serialised — if one is in flight, this one
     * queues behind it so each reply maps to the right tag.
     */
    fun sendCaptured(command: String, tag: String, timeoutMs: Long = ConsoleCore.CAPTURE_TIMEOUT_MS) =
        core.sendCaptured(command, tag, timeoutMs)

    /**
     * Max plaintext bytes a single command may occupy in one frame (a secure GATT write, or one
     * COMMAND record on the phone link). File-write base64 chunks must be sized so the whole
     * `filewrite …` line stays under this (no reassembly on the REQUEST side).
     */
    fun secureCommandCapacity(): Int = active.value.lineCapacity

    /** Maximum raw OTA bytes that fit beside the OTA binary header in one binary frame. */
    fun otaChunkCapacity(): Int = core.otaChunkCapacity()

    /** Queue one byte-exact OTA payload frame. No command watchdog/reply is
     * armed; the caller batches frames and follows them with `otawrite status`,
     * whose explicit offset is the durable checkpoint. False when refused (on the
     * phone link also for want of credit: see [consoleCredit]). */
    fun sendOtaChunk(offset: Long, payload: ByteArray): Boolean = core.sendOtaChunk(offset, payload)

    /**
     * Send a free-text CLI command. [resendOnRenewal] is for what the user typed in the console (only
     * ConsoleViewModel.send passes true): on the attach path such a command goes out once more after
     * the next login when HardwareOne renewed its console session before running it (see
     * [ConsoleResend]). Page actions have their own timeouts and refreshes and are never resent.
     */
    fun sendCommand(command: String, resendOnRenewal: Boolean = false) = core.sendCommand(command, resendOnRenewal)

    /** Read the STATUS characteristic (JSON snapshot — plaintext, outside the channel). */
    fun readStatus() = gatt.readStatus()

    fun hasScanPermission(): Boolean = gatt.hasScanPermission()

    fun hasConnectPermission(): Boolean = gatt.hasConnectPermission()

    // --- Plumbing -----------------------------------------------------------------------

    /**
     * Forwards one transport's callbacks to the core while that transport is [active]. Lifecycle
     * and error lines always go through (a scan while the stream holds the console says so).
     */
    private inner class Route(private val t: ConsoleTransport) : ConsoleTransport.Listener {
        private val live: Boolean get() = active.value === t

        override fun onFrame() { if (live) core.onFrame() }
        override fun onText(text: String, whole: Boolean) { if (live) core.onText(text, whole) }
        override fun onBinary(bytes: ByteArray) { if (live) core.onBinary(bytes) }
        override fun onCard(json: String) { if (live) core.onCard(json) }
        override fun onNotice(notice: ConsoleNotice) { if (live) core.onNotice(notice) }
        override fun onMessage(message: BleMessage) = core.onMessage(message)
        override fun onTransportState(change: ConsoleTransport.Change) { if (live) core.onTransportState(change) }
        override fun onSessionRenewed(lastSeq: Long) { if (live) core.onSessionRenewed(lastSeq) }
        override fun onConsoleOnAfterProbe(alert: Boolean, login: Boolean, since: Long) {
            if (live) core.onConsoleOnAfterProbe(alert, login, since)
        }
    }

    /**
     * A flow that follows [pick] over [sources] and [active]. Recomputed on the main thread only (at
     * once for a change made there, one turn later for a binder or engine thread's): every change
     * is followed by a pick that sees it, so the last one always wins, and no lock is held while
     * the UI's collectors run.
     */
    private fun <T> derived(vararg sources: StateFlow<*>, pick: () -> T): StateFlow<T> {
        val out = MutableStateFlow(pick())
        for (source in sources.toList() + active) {
            scope.launch { source.collect { out.value = pick() } }
        }
        return out.asStateFlow()
    }

    /** Started and stopped activities re-run the arbitration (posted: the pipe's own tracking updates first). */
    private val visibility = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) { handler.post(evaluateTask) }
        override fun onActivityStopped(activity: Activity) { handler.post(evaluateTask) }
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    // Last in the class on purpose: the collectors and callbacks below may run at once, so every
    // field they touch must already be initialised.
    init {
        phoneLink.onStreamEnded = ::onLinkStreamEnded
        // A direct connect or retry that finds the pipe's own device goes through the arbitration
        // (the stream when offered), never straight to the design-A attach.
        gatt.onPipeDevice = { link -> attach(link) }
        app?.registerActivityLifecycleCallbacks(visibility)
        // Synchronously where the pipe publishes it, so the stream is bound before its first record.
        scope.launch(Dispatchers.Unconfined) { PhonePipe.consoleStream.collect { onStreamPublished(it) } }
        scope.launch { PhonePipe.consoleLink.collect { evaluate() } }
        scope.launch { PhonePipe.state.map { it.consoleOffered }.distinctUntilChanged().collect { evaluate() } }
        scope.launch { gatt.state.collect { evaluate() } }
        scope.launch { gatt.attachedViaPipe.collect { evaluate() } }
    }

    /** [ConsoleTimers] on the main-thread [handler], with elapsedRealtime as the clock. */
    private class HandlerTimers(private val handler: Handler) : ConsoleTimers {
        override fun post(task: Runnable) { handler.post(task) }
        override fun postDelayed(task: Runnable, delayMs: Long) { handler.postDelayed(task, delayMs) }
        override fun cancel(task: Runnable) = handler.removeCallbacks(task)
        override fun now(): Long = SystemClock.elapsedRealtime()
    }

    companion object {
        /** How the console names the device on the attach path (it never shows its address). */
        const val PIPE_DEVICE_NAME = LegacyGattTransport.PIPE_DEVICE_NAME

        private val captureTrace: (String) -> Unit = { msg -> Log.d("HW1CAP", msg) }

        /** The newest live facade: it alone sets CONSOLE_WANTED and binds new streams. */
        private val owner = AtomicReference<BleManager?>(null)

        /** Hidden, or without result traffic, for longer than this: the console stream is let go. */
        private const val CONSOLE_IDLE_MS = 30 * 60 * 1000L
        /** How often the arbitration re-checks itself while the pipe has a link (the idle window). */
        private const val RECHECK_MS = 60_000L
        /** HardwareOne's longest reopen step is 10 s (firmware-009 §5.3), plus the LINK_STATE spacing. */
        private const val OPEN_TIMEOUT_MS = 15_000L
        /** CONSOLE_WANTED held at 0 this long before rising again: more than the 1 s LINK_STATE spacing. */
        private const val WANTED_FLAP_MS = 2_000L
        /**
         * An open stream without its INFO record this long is closed (HardwareOne then reopens it).
         * Generous: HardwareOne holds console DATA while its lens and ring transmissions are busy.
         */
        private const val INFO_TIMEOUT_MS = 20_000L
        private const val INFO_MISSING = "The console stream did not start; HardwareOne opens it again."
        private const val REOPEN_INFO = "The console stream started on an earlier screen; HardwareOne opens a new one."
        /**
         * How long after the pipe cleared a stream its still-bound end is forced: the stream's own
         * end (with HardwareOne's CLOSE reason) is handed over as soon as the engine lets go of its
         * lock, far sooner than this.
         */
        private const val RELEASE_BACKSTOP_MS = 1_000L

        private const val OPEN_FAILED = "Console did not open on the phone link"
        private const val OPEN_FAILED_HINT =
            "HardwareOne did not open the console on the phone link. Check `bleconsole status` on it, then tap " +
                "HardwareOne (via phone link) on the Devices page to try again."
        private const val DETACHED_INFO = "Console detached. The phone link stays up."

        fun requiredPermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
    }
}
