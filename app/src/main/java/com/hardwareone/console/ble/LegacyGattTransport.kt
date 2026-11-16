package com.hardwareone.console.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import androidx.core.os.HandlerCompat
import com.hardwareone.console.pipe.PhonePipe
import com.hardwareone.console.security.SecureChannel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The console's GATT client: a small wrapper around the raw `android.bluetooth` GATT API that
 * drives the firmware-mandated connect sequence. Moved out of [BleManager] as it was; the
 * transport-neutral console (lines, cards, captures, auth, the watchdog) is [ConsoleCore], bound
 * as this transport's [ConsoleTransport.Listener].
 *
 * Security is **app-layer** (HardwareOne Secure Channel v1): no BLE pairing/bonding. When a
 * PSK is configured ([setPsk]) the transport runs the X25519/ChaCha20-Poly1305 handshake
 * after subscribing and before "Ready", then frames all REQUEST/RESPONSE traffic through
 * [SecureChannel]. With no PSK it talks plaintext, exactly as the firmware's plaintext mode.
 *
 * Two ways in. [connect] is the direct path: scan, connectGatt to the advertising device
 * (server mode, `openble`), MTU 517, auto-reconnect. [attach] opens the console over the link the
 * relay pipe already holds (glasses mode, `blemode client`): connectGatt on the pipe's own
 * [PhonePipe.ConsoleLink.device], with no scan, no connection-priority or PHY request (the P4
 * manages that link), ~3 s step timeouts, the pipe's MTU as the fallback, and Secure Channel
 * required. Teardown on that path is close() only, never disconnect(): the pipe keeps the link,
 * and when it lets go of it, its release hook closes our client first. No reconnect, no idle
 * disconnect, and the device's address is never shown or logged there.
 *
 * Threading: GATT callbacks arrive on a binder thread; we only touch thread-safe
 * [MutableStateFlow.value] and the listener, whose inbound calls are thread-safe. GATT operations
 * are serialised through a tiny queue. Timeouts run on the main-thread [handler]. Every callback
 * first checks that its gatt is still the current one, so a late callback from a replaced
 * connection cannot act on the next.
 */
@SuppressLint("MissingPermission") // every BLE call site is guarded by a runtime check.
internal class LegacyGattTransport(context: Context, private val handler: Handler) : ConsoleTransport {

    private val appContext = context.applicationContext

    private val bluetoothManager: BluetoothManager? =
        ContextCompat.getSystemService(appContext, BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? = bluetoothManager?.adapter
    private val scanner: BluetoothLeScanner?
        get() = adapter?.bluetoothLeScanner

    // --- ConsoleTransport -------------------------------------------------------------

    @Volatile private var listener: ConsoleTransport.Listener? = null

    override fun bind(listener: ConsoleTransport.Listener?) {
        this.listener = listener
    }

    override val kind: ConsoleTransport.Kind
        get() = if (viaPipe) ConsoleTransport.Kind.PIPE_ATTACH_GATT else ConsoleTransport.Kind.DIRECT_GATT

    override val secure: Boolean get() = secureEstablished

    /**
     * Max plaintext bytes a single command may occupy in one secure frame. File-write base64
     * chunks must be sized so the whole `filewrite …` line stays under this (no reassembly on
     * the REQUEST side). Mirrors the cap enforced in [sendLine].
     */
    override val lineCapacity: Int get() = (negotiatedMtu - 28).coerceIn(40, 480)

    /** One encrypted GATT write's plaintext at the negotiated MTU, as for a command. */
    override val binaryCapacity: Int get() = lineCapacity

    override fun close() = disconnect()

    // --- Public state ---------------------------------------------------------------

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _scanResults = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val scanResults: StateFlow<List<DiscoveredDevice>> = _scanResults.asStateFlow()

    private val _deviceInfo = MutableStateFlow<DeviceInfo?>(null)
    val deviceInfo: StateFlow<DeviceInfo?> = _deviceInfo.asStateFlow()

    /** True from [attach] until the console client is closed. */
    private val _attachedViaPipe = MutableStateFlow(false)
    val attachedViaPipe: StateFlow<Boolean> = _attachedViaPipe.asStateFlow()

    /**
     * Sticky attach-path failure text for the UI (null = none). Like [secureFailure], it outlives
     * the connection card; cleared by [clearAttachFailure] or the next connect attempt.
     */
    private val _attachFailure = MutableStateFlow<String?>(null)
    val attachFailure: StateFlow<String?> = _attachFailure.asStateFlow()

    fun clearAttachFailure() { _attachFailure.value = null }

    /**
     * Why the last attach ended before Ready (null = none, or a new attempt started). Unlike
     * [attachFailure] it is set for automatic attaches too, which show no dialog.
     */
    private val _attachProblem = MutableStateFlow<AttachProblem?>(null)
    val attachProblem: StateFlow<AttachProblem?> = _attachProblem.asStateFlow()

    /** The pipe session the latest attach ran on, and so the one [attachProblem] describes (0 = none). */
    val attachProblemSession: Long get() = attachSession

    val isBluetoothSupported: Boolean get() = adapter != null
    val isBluetoothEnabled: Boolean get() = adapter?.isEnabled == true

    // --- Secure channel -------------------------------------------------------------

    @Volatile private var psk: ByteArray? = null
    @Volatile private var channel: SecureChannel? = null
    @Volatile private var secureEstablished = false

    // Secure mode is *expected* as soon as we know a passphrase is configured — which the
    // ViewModel knows synchronously at startup, before the PSK has been derived on a background
    // thread. This lets a connection wait for the key instead of racing it to plaintext.
    @Volatile private var secureExpected = false
    @Volatile private var awaitingPsk = false

    /** Configure (or clear) the pre-shared key. Takes effect on the next connect. */
    fun setPsk(newPsk: ByteArray?) {
        psk = newPsk
        // If a connection is parked waiting for the key, kick off the handshake now.
        if (newPsk != null) handler.post { startPendingHandshake() }
    }

    /** Mark whether a secure channel is configured (a passphrase exists), key or not. */
    fun setSecureExpected(expected: Boolean) {
        secureExpected = expected
    }

    // A passphrase is stored but cannot be decrypted on this phone, so its key never arrives.
    @Volatile private var secureLocked = false

    /** Mark that the stored passphrase cannot be unlocked (the ViewModel found it unreadable). */
    fun setSecureLocked(locked: Boolean) {
        secureLocked = locked
    }

    val secureChannelLocked: Boolean get() = secureLocked

    val secureModeConfigured: Boolean get() = psk != null

    /** A direct connection was made before (its device is kept in memory for [reconnect]). Main thread. */
    val hasLastDevice: Boolean get() = lastDevice != null

    /** The last direct device is [device]. Compared in memory only, never logged. Main thread. */
    fun lastDeviceIs(device: BluetoothDevice): Boolean = lastDevice?.let { isSameDevice(it, device) } ?: false

    /**
     * Where a direct connect (or an auto-reconnect retry) that finds the pipe's own device hands
     * the console: the facade's arbitration, which prefers the phone link's console stream. Unset,
     * the design-A [attach]. Main thread.
     */
    var onPipeDevice: ((PhonePipe.ConsoleLink) -> Unit)? = null

    // --- Internal connection state --------------------------------------------------

    // An AtomicReference because the pipe's release hook closes the client from its own thread.
    private val gattRef = AtomicReference<BluetoothGatt?>(null)
    private val gatt: BluetoothGatt? get() = gattRef.get()
    // The current connection attempt: each openClient passes connectGatt a fresh callback object, and
    // only that object's callbacks may act (see isCurrentAttempt). Null once the client is closed.
    private val attemptRef = AtomicReference<GattCallback?>(null)
    @Volatile private var requestChar: BluetoothGattCharacteristic? = null
    @Volatile private var responseChar: BluetoothGattCharacteristic? = null
    @Volatile private var statusChar: BluetoothGattCharacteristic? = null

    private var lastDevice: BluetoothDevice? = null
    @Volatile private var currentName: String = "HardwareOne"
    @Volatile private var negotiatedMtu: Int = 23
    // The first MTU result (callback, failure or the attach-path timeout) wins; see applyMtu.
    private val mtuApplied = AtomicBoolean(false)
    // After onServiceChanged on a ready session: re-subscribe and carry on, without a new handshake.
    @Volatile private var resuming = false

    // --- Attach path (the relay pipe's link) ----------------------------------------
    //
    // viaPipe is the kind of the current, or last, connection. It stays set after the client
    // closes so that reconnect() never direct-connects to a device the pipe may hold.
    @Volatile private var viaPipe = false
    @Volatile private var pipeLinkMtu = 0
    @Volatile private var helloBytes: ByteArray? = null
    @Volatile private var helloResent = false
    @Volatile private var detaching = false
    // release() is waiting for the detach logout; the hook stays registered until the client closes.
    @Volatile private var releasing = false
    // Set by attach(); an automatic attach (the pipe's ready edge) raises no attachFailure dialog.
    @Volatile private var attachUserInitiated = true
    // Attach path: no handshake reply, so de03 is being read to tell "console off" from a fault.
    @Volatile private var statusProbe = false
    private var pipeWaitNoted = false // main thread; see reconnect()
    // The pipe session the latest attach ran on (0 = none): attachProblem describes that session.
    @Volatile private var attachSession = 0L
    // The device answered both HELLOs, so the CONFIRM sent cannot match: its AUTH_FAILED REJECT is
    // no passphrase verdict. Cleared by that REJECT or the retry's HELLO_ACK. See handleHandshakeMessage.
    @Volatile private var staleConfirm = false
    @Volatile private var handshakeRetried = false // one fresh handshake per handshake cycle
    @Volatile private var retryPending = false
    // Ready on the attach path, commands unanswered: de03 is being read to tell "console off" (the
    // device sends no signal for that) from a busy device. See probeConsoleOff.
    @Volatile private var readyProbe = false
    @Volatile private var readyProbeRead = false // its de03 read has not completed yet
    @Volatile private var readyProbeGatt: BluetoothGatt? = null
    @Volatile private var readyProbeAt = 0L
    @Volatile private var readyProbeAlert = false
    @Volatile private var readyProbeLogin = false

    // Per-session raw byte counters (reset on each connect).
    private val _traffic = MutableStateFlow(BleTraffic(0, 0))
    val traffic: StateFlow<BleTraffic> = _traffic.asStateFlow()
    private fun addRx(n: Int) { _traffic.value = _traffic.value.let { it.copy(rxBytes = it.rxBytes + n) } }
    private fun addTx(n: Int) { _traffic.value = _traffic.value.let { it.copy(txBytes = it.txBytes + n) } }
    @Volatile private var userInitiatedDisconnect = false
    // Auto-reconnect: only after a session was established, only on an *unexpected* drop, bounded.
    @Volatile private var sessionEstablished = false
    private var autoReconnectAttempt = 0
    private val autoReconnectRunnable = Runnable { if (!viaPipe) lastDevice?.let { doConnect(it) } }

    /**
     * Unregister/teardown. Call from ViewModel.onCleared(). An attached console logs out first, as a
     * detach does: the pipe's foreground service keeps the process and the link alive past the
     * ViewModel, so the device's session would otherwise stay signed in for the next attach. The
     * release hook stays registered until that deferred close has run.
     */
    fun release() {
        releasing = true
        if (viaPipe && gatt != null && (detaching || startDetachLogout())) return // closeGatt finishes it
        finishRelease()
    }

    private fun finishRelease() {
        releasing = false
        PhonePipe.unregisterConsoleRelease(consoleRelease)
        closeGatt()
    }

    /**
     * Registered with [PhonePipe.registerConsoleRelease]. The pipe calls it synchronously, on its
     * own thread, with the link it cleared and before it releases that link, so the console's client
     * never holds the link past the pipe. It only closes the client (atomically) and posts the state
     * change; it must not block. It closes a client opened by [attach], or a direct one that reached
     * the same device (and so rides the same link).
     */
    private val consoleRelease: (PhonePipe.ConsoleLink) -> Unit = { link ->
        // Read the gatt before viaPipe: a direct connect clears viaPipe before it sets its gatt, so
        // this never mistakes a new direct client for an attached one.
        val g = gattRef.get()
        val direct = !viaPipe
        var closed: BluetoothGatt? = null
        if (g != null && (!direct || isSameDevice(g.device, link.device)) && gattRef.compareAndSet(g, null)) {
            // End the attempt too, so none of its late callbacks can adopt the closed gatt again.
            attemptRef.get()?.let { cb -> if (cb.ownGatt === g) attemptRef.compareAndSet(cb, null) }
            if (hasConnectPermission()) runCatching { g.close() }
            closed = g
        }
        val closedDirect = closed.takeIf { direct }
        handler.post { onPipeLinkReleased(closedDirect) }
    }

    /** Handler thread, after [consoleRelease]: tidy up if the console was attached (or a direct client was closed). */
    private fun onPipeLinkReleased(closedDirect: BluetoothGatt?) {
        clearStaleAttachProblem(null)
        if (closedDirect != null) {
            // Unless a newer connection took over meanwhile: settle without a retry, which could
            // join the pipe's next link the same way.
            if (gatt != null && gatt !== closedDirect) return
            sessionEstablished = false
            autoReconnectAttempt = 0
            closeGatt()
            signedOut()
            _state.value = ConnectionState.Disconnected
            emitInfo("Console closed: the phone link let go of HardwareOne.")
            return
        }
        if (!viaPipe || !_attachedViaPipe.value) return
        closeAttached("Console detached: the phone link ended")
    }

    /**
     * The pipe published [link]; the ViewModel calls this on every publish, before it decides
     * whether to attach. A direct client to that same device, open or still pending (a connect
     * started, or an auto-reconnect retry, while the pipe was not ready yet), would ride the pipe's
     * link as a direct session, with its priority/PHY requests and retries, and hold that link past
     * the pipe's release. Close it (close only), stop its retries, and route the console to the
     * attach path. Attaching stays the ViewModel's call (its setting and the detach latch apply).
     */
    fun onPipeLinkPublished(link: PhonePipe.ConsoleLink) {
        handler.post {
            clearStaleAttachProblem(link.session)
            rerouteToPipe(link)
        }
    }

    /**
     * Handler thread. A problem an attach found on another pipe session, or on one whose link is
     * gone ([session] null), no longer describes the link: the pipe page must not show it for a new
     * session no attach has tried yet. NO_PASSPHRASE is the app's own state and stays until a new
     * attempt.
     */
    private fun clearStaleAttachProblem(session: Long?) {
        val problem = _attachProblem.value ?: return
        if (problem == AttachProblem.NO_PASSPHRASE || consoleBusy()) return
        if (session == null || session != attachSession) _attachProblem.value = null
    }

    private fun rerouteToPipe(link: PhonePipe.ConsoleLink) {
        if (viaPipe || PhonePipe.consoleLink.value?.session != link.session) return
        val g = gatt
        if (g == null && !consoleBusy()) return // nothing open or pending
        // Compared in memory only; the address is never logged.
        val device = g?.device ?: lastDevice ?: return
        if (!isSameDevice(device, link.device)) return
        handler.removeCallbacks(autoReconnectRunnable)
        sessionEstablished = false
        autoReconnectAttempt = 0
        closeGatt()
        viaPipe = true // reconnect() and the retry runnable never direct-connect to that device now
        _secureFailure.value = null // a handshake on the not-yet-ready link may have raised it
        signedOut()
        _state.value = ConnectionState.Disconnected
        emitInfo("HardwareOne is on the phone link now; the console uses it.")
    }

    /** Same remote device. In memory only: the address is never logged or shown. */
    private fun isSameDevice(a: BluetoothDevice, b: BluetoothDevice): Boolean =
        runCatching { a.address == b.address }.getOrDefault(false)

    // --- Scanning -------------------------------------------------------------------

    private var scanning = false

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = addScanResult(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::addScanResult)
        override fun onScanFailed(errorCode: Int) {
            scanning = false
            emitError("Scan failed (code $errorCode).")
            _state.value = ConnectionState.Disconnected
        }
    }

    private fun addScanResult(result: ScanResult) {
        val device = DiscoveredDevice(
            address = result.device.address,
            name = result.scanRecord?.deviceName ?: "HardwareOne",
            rssi = result.rssi,
        )
        val current = _scanResults.value
        val idx = current.indexOfFirst { it.address == device.address }
        _scanResults.value =
            if (idx >= 0) current.toMutableList().also { it[idx] = device } else current + device
    }

    fun startScan() {
        if (scanning) return
        val scanner = scanner
        if (adapter == null || scanner == null) {
            emitError("Bluetooth is not available on this device.")
            return
        }
        if (!isBluetoothEnabled) {
            emitError("Bluetooth is off — turn it on and scan again.")
            return
        }
        if (!hasScanPermission()) {
            emitError("BLUETOOTH_SCAN permission not granted.")
            return
        }
        _scanResults.value = emptyList()
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(BleConstants.COMMAND_SERVICE))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanning = true
        _state.value = ConnectionState.Scanning
        emitInfo("Scanning for HardwareOne…")
        scanner.startScan(listOf(filter), settings, scanCallback)
    }

    fun stopScan() {
        if (!scanning) return
        scanning = false
        if (hasScanPermission()) scanner?.stopScan(scanCallback)
        if (_state.value is ConnectionState.Scanning) _state.value = ConnectionState.Disconnected
    }

    // --- Connect sequence -----------------------------------------------------------

    fun connect(address: String) {
        val device = adapter?.getRemoteDevice(address)
        if (device == null) {
            emitError("Unknown device: $address")
            return
        }
        connect(device)
    }

    fun connect(device: BluetoothDevice) {
        // A fresh user-initiated connect: reset the auto-reconnect budget and cancel any pending
        // retry. sessionEstablished stays false until we actually reach Ready, so an initial
        // connect that fails does NOT auto-retry.
        autoReconnectAttempt = 0
        sessionEstablished = false
        handler.removeCallbacks(autoReconnectRunnable)
        doConnect(device)
    }

    private fun doConnect(device: BluetoothDevice) {
        if (!hasConnectPermission()) {
            emitError("BLUETOOTH_CONNECT permission not granted.")
            return
        }
        // A direct connect to the device whose link the pipe holds would join that link with this
        // path's priority/PHY requests and retries: the console goes onto that link instead (if not
        // already), through the facade's arbitration when it set [onPipeDevice].
        val pipeLink = PhonePipe.consoleLink.value
        if (pipeLink != null && isSameDevice(pipeLink.device, device)) {
            if (viaPipe && consoleBusy()) return
            stopScan()
            closeGatt()
            _state.value = ConnectionState.Disconnected
            val handOff = onPipeDevice
            if (handOff != null) handOff(pipeLink) else attach(pipeLink)
            return
        }
        stopScan()
        closeGatt()
        viaPipe = false // before the new gatt exists; see consoleRelease

        lastDevice = device
        val name = runCatching { device.name }.getOrNull() ?: "HardwareOne"
        openClient(device, name, address = device.address)
    }

    /**
     * Attaches the console to the pipe's link (posts to the main handler). No-op if a console
     * connection is already up or connecting, or if [link] is no longer the pipe's current link.
     * [userInitiated] false (the pipe's ready edge) reports a failure in the console and through
     * [attachProblem] only, without the sticky [attachFailure] dialog that would return every edge.
     */
    fun attach(link: PhonePipe.ConsoleLink, userInitiated: Boolean = true) {
        handler.post { doAttach(link, userInitiated) }
    }

    private fun doAttach(link: PhonePipe.ConsoleLink, userInitiated: Boolean) {
        if (consoleBusy()) return
        // Posted a moment ago: the pipe may have let go of this link (or moved on) since.
        if (PhonePipe.consoleLink.value?.session != link.session) return
        if (!hasConnectPermission()) {
            emitError("BLUETOOTH_CONNECT permission not granted.")
            return
        }
        pipeWaitNoted = false
        attachUserInitiated = userInitiated
        attachSession = link.session
        // The phone link only takes Secure Channel. A passphrase whose key is still loading is
        // fine: decideSecurity waits for it. One that cannot be unlocked never loads.
        if (psk == null && (secureLocked || !secureExpected)) {
            val text = if (secureLocked) ATTACH_PASSPHRASE_LOCKED else ATTACH_NO_PASSPHRASE
            _attachProblem.value = AttachProblem.NO_PASSPHRASE
            if (userInitiated) _attachFailure.value = text
            emitError(text)
            return
        }
        stopScan()
        closeGatt()
        autoReconnectAttempt = 0
        sessionEstablished = false
        viaPipe = true
        pipeLinkMtu = link.mtu
        _attachedViaPipe.value = true
        // The exact BluetoothDevice the pipe admitted (never getRemoteDevice(address)), and no
        // address anywhere: not in DeviceInfo, not in the console.
        openClient(link.device, PIPE_DEVICE_NAME, address = "", session = link.session)
    }

    /** A console connection is up or on its way (scanning or a settled state is not). */
    private fun consoleBusy(): Boolean = when (_state.value) {
        ConnectionState.Disconnected, ConnectionState.Scanning, is ConnectionState.Failed -> false
        else -> true
    }

    /**
     * Shared by both paths, after [closeGatt]: reset the per-connection state and connectGatt.
     * [session] is the pipe session being attached to (null on the direct path).
     */
    private fun openClient(device: BluetoothDevice, name: String, address: String, session: Long? = null) {
        _traffic.value = BleTraffic(0, 0)
        currentName = name
        userInitiatedDisconnect = false
        _secureFailure.value = null // stale failure dialog must not outlive a fresh attempt
        _attachFailure.value = null
        _attachProblem.value = null
        signedOut()
        _deviceInfo.value = DeviceInfo(name = name, address = address, viaPipe = viaPipe)

        _state.value = ConnectionState.Connecting(name)
        emitInfo(if (viaPipe) "Attaching to $name…" else "Connecting to $name ($address)…")
        armSetupStep(SetupStep.CONNECT)
        val cb = GattCallback()
        attemptRef.set(cb)
        val g = device.connectGatt(appContext, false, cb, BluetoothDevice.TRANSPORT_LE)
        if (attemptRef.get() !== cb) {
            // Closed while connectGatt ran (its first callback failed the setup, or the pipe's hook
            // closed it); whoever closed it set the state. This client is nobody's now.
            if (g != null) {
                gattRef.compareAndSet(g, null)
                if (hasConnectPermission()) runCatching { g.close() }
            }
            return
        }
        if (g == null) {
            failSetup("Could not start the connection.")
            return
        }
        cb.ownGatt = g
        // Normally null -> g; already g when its first callback adopted it (see isCurrentAttempt).
        // Anything else would be a closed attempt's gatt: close it rather than leak this one.
        val prev = gattRef.getAndSet(g)
        if (prev != null && prev !== g && hasConnectPermission()) runCatching { prev.close() }
        // The pipe may have let go of its link while connectGatt ran, when its release hook found
        // no client to close. The hook reads gattRef after clearing the link and this reads the
        // link after setting gattRef, so one of the two always sees the other.
        if (session != null && PhonePipe.consoleLink.value?.session != session) {
            closeAttached("Console detached: the phone link ended")
        }
    }

    fun reconnect() {
        if (viaPipe) {
            // The console last ran over the pipe's link: never direct-connect to that device.
            val link = PhonePipe.consoleLink.value
            if (link != null) {
                attach(link)
            } else if (!pipeWaitNoted) {
                // Once per wait: the OTA return loop calls this every few seconds.
                pipeWaitNoted = true
                emitInfo(
                    if (PhonePipe.state.value.running) {
                        "The console attaches once the phone link is ready."
                    } else {
                        "The console last ran over the phone link. Start the phone link to attach " +
                            "it again, or tap SCAN for a direct connection."
                    },
                )
            }
            return
        }
        val device = lastDevice
        if (device == null) {
            emitError("No previous device to reconnect to.")
            return
        }
        connect(device)
    }

    /** User detach: best-effort encrypted logout (≤1 s), then close the client only. */
    fun detach() {
        handler.post { doDetach() }
    }

    private fun doDetach() {
        if (!viaPipe || gatt == null || detaching) return
        if (!startDetachLogout()) closeAttached(DETACHED_INFO)
    }

    /**
     * Attach path: send the encrypted `logout` before closing. The device's session (and its login)
     * would otherwise outlive the client while the pipe stays ready, and the next HELLO on this link
     * would inherit it. [finishDetach] closes once the write completed or after
     * [DETACH_LOGOUT_WAIT_MS]. False (nothing sent) when no logout can be sent.
     */
    private fun startDetachLogout(): Boolean {
        userInitiatedDisconnect = true
        val logout = channel
            ?.takeIf { _state.value is ConnectionState.Ready && secureEstablished && hasConnectPermission() }
            ?.let { ch -> runCatching { ch.encrypt("logout".toByteArray(Charsets.UTF_8)) }.getOrNull() }
            ?: return false
        detaching = true
        emitInfo("Logging out…")
        // Drop what is queued but not started (the in-flight op stays), so the wait is for the
        // logout alone. The device takes the logout's higher counter after the dropped frames.
        synchronized(opLock) { opQueue.clear() }
        enqueueData(logout) { handler.post(finishDetach) }
        handler.postDelayed(finishDetach, DETACH_LOGOUT_WAIT_MS)
        return true
    }

    // Runs once the logout write completed or after DETACH_LOGOUT_WAIT_MS, whichever is first.
    // Anything that closes the client meanwhile (closeGatt) clears `detaching` and cancels it.
    private val finishDetach = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            if (!detaching) return
            detaching = false
            closeAttached(DETACHED_INFO)
        }
    }

    /** Attach-path teardown: close the client only (the pipe keeps the link), then Disconnected. */
    private fun closeAttached(info: String) {
        closeGatt()
        signedOut()
        _state.value = ConnectionState.Disconnected
        emitInfo(info)
    }

    fun disconnect() {
        if (viaPipe) {
            // Close only: the pipe owns this link and a client disconnect() is not ours to send.
            detach()
            return
        }
        userInitiatedDisconnect = true
        sessionEstablished = false
        autoReconnectAttempt = 0
        handler.removeCallbacks(autoReconnectRunnable)
        val g = gatt
        if (g != null && hasConnectPermission()) {
            emitInfo("Disconnecting…")
            g.disconnect()
        } else {
            closeGatt()
            _state.value = ConnectionState.Disconnected
        }
    }

    /**
     * True when [cb] is the current attempt's callback and [g] its current gatt. A callback from a
     * replaced or closed attempt is stale and must not act on the current connection. While the
     * attempt's gatt is not stored yet (connectGatt is still running) its callback adopts it: on a
     * link that is already up (the attach path) the first callback can beat connectGatt's return.
     */
    private fun isCurrentAttempt(cb: GattCallback, g: BluetoothGatt): Boolean {
        cb.ownGatt = g // each callback object serves exactly one connectGatt, so this is always its own
        if (attemptRef.get() !== cb) return false
        val cur = gattRef.get()
        if (cur != null) return cur === g
        val adopted = gattRef.compareAndSet(null, g)
        if (attemptRef.get() !== cb) {
            // Closed meanwhile: leave no dead gatt current.
            if (adopted) gattRef.compareAndSet(g, null)
            return false
        }
        return gattRef.get() === g // also true when openClient stored it just now
    }

    /** One per [openClient]: its identity is the attempt (see [isCurrentAttempt]). */
    private inner class GattCallback : BluetoothGattCallback() {

        /** This attempt's gatt, once known (a callback or connectGatt's return), for the release hook. */
        @Volatile var ownGatt: BluetoothGatt? = null

        private fun isCurrent(g: BluetoothGatt): Boolean = isCurrentAttempt(this, g)

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (!isCurrent(g)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onLinkLost("Connection error (status $status).")
                return
            }
            when (newState) {
                BluetoothGatt.STATE_CONNECTED -> {
                    if (viaPipe) {
                        // The P4 sets this link's parameters for the pipe: no priority or PHY request.
                        emitInfo("Connected over the phone link. Discovering services…")
                    } else {
                        emitInfo("Connected. Requesting high priority + discovering services…")
                        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                        requestFastPhy(g)
                    }
                    _state.value = ConnectionState.DiscoveringServices(currentName)
                    armSetupStep(SetupStep.DISCOVER)
                    if (!g.discoverServices()) failSetup("Service discovery could not be started.")
                }
                BluetoothGatt.STATE_DISCONNECTED -> {
                    if (userInitiatedDisconnect) {
                        closeGatt()
                        signedOut()
                        _state.value = ConnectionState.Disconnected
                        emitInfo("Disconnected.")
                    } else {
                        onLinkLost("Device disconnected.")
                    }
                }
            }
        }

        /**
         * Ask for the Bluetooth 5 LE 2M PHY, which halves the air time per
         * packet relative to the 1M PHY every BLE link starts on.
         *
         * Board-independent by construction rather than by a device table. The
         * PHY update is *negotiated*: this is a preference, and a peer that
         * cannot do 2M simply stays at 1M with no error and no reconnect. That
         * matters because it IS chip-dependent on the device side -- ESP32-S3 /
         * C3 / C6 / H2 are Bluetooth 5 and support it, while the classic ESP32
         * is Bluetooth 4.2 and has no 2M PHY at all. The local check below is
         * only to skip a pointless request on a phone that cannot do it either.
         *
         * Tempering expectations: with write-with-response (which OTA staging
         * deliberately uses, see sendOtaChunk) throughput is bounded by one
         * write per connection interval, not by air time, so this is headroom
         * rather than a speed-up. It costs nothing to ask.
         *
         * Direct path only: on the attach path the link belongs to the pipe.
         */
        private fun requestFastPhy(g: BluetoothGatt) {
            if (adapter?.isLe2MPhySupported != true) return
            runCatching {
                g.setPreferredPhy(
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_OPTION_NO_PREFERRED,
                )
            }
        }

        override fun onPhyUpdate(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (!isCurrent(g)) return
            if (status != BluetoothGatt.GATT_SUCCESS) return
            // Not an error path: a 4.2 peer such as the classic ESP32 stays on
            // PHY_LE_1M and everything works exactly as before.
            val name = { p: Int ->
                when (p) {
                    BluetoothDevice.PHY_LE_2M -> "2M"
                    BluetoothDevice.PHY_LE_CODED -> "Coded"
                    else -> "1M"
                }
            }
            emitInfo("Radio PHY: tx ${name(txPhy)}, rx ${name(rxPhy)}.")
        }

        /**
         * The device's attribute table changed, so the old handles are void (the device sends no
         * Service Changed on the phone link; this is for the direct path). Drop them and every op
         * queued against them, then rediscover. A ready session keeps its MTU and secure channel
         * and only subscribes again ([resuming]); one still setting up starts over at discovery.
         */
        override fun onServiceChanged(g: BluetoothGatt) {
            if (!isCurrent(g)) return
            requestChar = null
            responseChar = null
            statusChar = null
            synchronized(opLock) { opQueue.clear(); opInFlight = false; inFlightOp = null }
            resuming = _state.value is ConnectionState.Ready
            if (!resuming) {
                cancelHandshakeTimeout()
                awaitingPsk = false
                handler.removeCallbacks(pskWaitTimeout)
                channel = null
                secureEstablished = false
                mtuApplied.set(false)
                _state.value = ConnectionState.DiscoveringServices(currentName)
            }
            emitInfo("The device's services changed. Rediscovering…")
            armSetupStep(SetupStep.DISCOVER)
            if (!g.discoverServices()) failSetup("Service discovery could not be started.")
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (!isCurrent(g)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failSetup("Service discovery failed (status $status).")
                return
            }
            val service = g.getService(BleConstants.COMMAND_SERVICE)
            if (service == null) {
                if (viaPipe) failSetup(ATTACH_NO_CONSOLE, ATTACH_NO_CONSOLE, AttachProblem.NO_CONSOLE)
                else fail("Command service not found — is this a HardwareOne device?")
                return
            }
            requestChar = service.getCharacteristic(BleConstants.REQUEST_CHAR)
            responseChar = service.getCharacteristic(BleConstants.RESPONSE_CHAR)
            statusChar = service.getCharacteristic(BleConstants.STATUS_CHAR)
            if (requestChar == null || responseChar == null) {
                failSetup("Required characteristics missing on device.")
                return
            }
            if (resuming) {
                armSetupStep(SetupStep.CCCD)
                enableResponseNotifications(g)
                return
            }
            _state.value = ConnectionState.NegotiatingMtu(currentName)
            emitInfo("Services found. Negotiating MTU…")
            armSetupStep(SetupStep.MTU)
            // 517 on both paths. The phone link answers min(request, 244) and applies it to the
            // whole link, the pipe's traffic included, so never ask for less than 244 there.
            if (!g.requestMtu(BleConstants.TARGET_MTU)) {
                applyMtu(g, mtuFallback(), "the MTU request could not be sent")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (!isCurrent(g)) return
            if (status == BluetoothGatt.GATT_SUCCESS) applyMtu(g, mtu, fallbackReason = null)
            else applyMtu(g, mtuFallback(), "the MTU exchange failed (status $status)")
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (!isCurrent(g)) return
            if (descriptor.uuid != BleConstants.CCCD) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failSetup("Failed to enable notifications (status $status).")
                return
            }
            clearSetupStep()
            if (resuming) {
                resuming = false
                emitInfo("Services rediscovered. The session carries on.")
                synchronized(opLock) { runNextLocked() }
                return
            }
            // Subscribed. Decide secure vs plaintext on the handler thread so this can't race
            // the background PSK load (setPsk also runs through the handler).
            handler.post { decideSecurity() }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (!isCurrent(g)) return
            if (status != BluetoothGatt.GATT_SUCCESS) emitError("Write failed (status $status).")
            onOpComplete()
        }

        // Android 13+ delivers the value; older devices use the deprecated overload.
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (!isCurrent(g)) return
            handleNotification(characteristic, value)
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (!isCurrent(g)) return
            handleNotification(characteristic, characteristic.value ?: ByteArray(0))
        }

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if (!isCurrent(g)) return
            handleRead(characteristic, value, status)
            onOpComplete()
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (!isCurrent(g)) return
            handleRead(characteristic, characteristic.value ?: ByteArray(0), status)
            onOpComplete()
        }
    }

    /** The MTU to use when the exchange gives none: the pipe's on the attach path, else the ATT default. */
    private fun mtuFallback(): Int =
        if (viaPipe) (pipeLinkMtu.takeIf { it > 23 } ?: PIPE_FALLBACK_MTU) else 23

    /**
     * Records the link MTU and moves on to the CCCD write. Idempotent: the first result wins (the
     * callback, a failure, or the attach path's timeout fallback). A later callback only corrects
     * the recorded MTU; it never runs the CCCD write twice.
     */
    private fun applyMtu(g: BluetoothGatt, mtu: Int, fallbackReason: String?) {
        if (!mtuApplied.compareAndSet(false, true)) {
            if (fallbackReason == null && mtu != negotiatedMtu) {
                negotiatedMtu = mtu
                _deviceInfo.value?.takeIf { it.mtu != 0 }?.let { _deviceInfo.value = it.copy(mtu = mtu) }
                emitInfo("MTU = $mtu (reported late).")
            }
            return
        }
        negotiatedMtu = mtu
        if (fallbackReason != null) emitInfo("MTU: $fallbackReason; using $mtu.")
        emitInfo("MTU = $negotiatedMtu (max ${negotiatedMtu - 3} bytes/notification).")
        _state.value = ConnectionState.EnablingNotifications(currentName)
        armSetupStep(SetupStep.CCCD)
        enableResponseNotifications(g)
    }

    private fun enableResponseNotifications(g: BluetoothGatt) {
        val char = responseChar ?: return failSetup("Response characteristic missing.")
        if (!g.setCharacteristicNotification(char, true)) {
            failSetup("setCharacteristicNotification returned false.")
            return
        }
        val cccd = char.getDescriptor(BleConstants.CCCD) ?: return failSetup("Response CCCD (0x2902) not found.")
        writeDescriptorCompat(g, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
    }

    // An unexpected link loss (GATT error or device-initiated disconnect). Auto-reconnect only if
    // we had a working session, the user didn't ask to disconnect, and we're under the retry cap.
    // Each retry re-runs the full secure handshake (fresh ephemeral keys, same stored PSK) and
    // leaves login gated exactly as a fresh connect — so it's security-neutral.
    // On the attach path there is no retry: the console attaches again on the pipe's next ready.
    private fun onLinkLost(reason: String) {
        if (viaPipe) {
            closeAttached("$reason The console can attach again once the phone link is ready.")
            return
        }
        closeGatt()
        signedOut()
        val canRetry = sessionEstablished && !userInitiatedDisconnect &&
            autoReconnectAttempt < MAX_AUTO_RECONNECT && lastDevice != null && hasConnectPermission()
        if (canRetry) {
            autoReconnectAttempt++
            val delay = AUTO_RECONNECT_BASE_MS shl (autoReconnectAttempt - 1) // 1.5s, 3s, 6s
            _state.value = ConnectionState.Connecting(currentName)
            emitInfo("$reason Reconnecting (attempt $autoReconnectAttempt/$MAX_AUTO_RECONNECT)…")
            handler.postDelayed(autoReconnectRunnable, delay)
        } else {
            autoReconnectAttempt = 0
            _state.value = ConnectionState.Failed(reason)
            emitError(reason)
        }
    }

    private fun becomeReady(secure: Boolean) {
        if (viaPipe && !secure) {
            // Never plaintext on the phone link: the device refuses everything but Secure Channel there.
            failSetup("The phone link only takes the secure channel.", ATTACH_NO_PASSPHRASE, AttachProblem.NO_PASSPHRASE)
            return
        }
        clearSetupStep()
        sessionEstablished = true
        autoReconnectAttempt = 0
        _deviceInfo.value = _deviceInfo.value?.copy(mtu = negotiatedMtu, secure = secure)
        _state.value = ConnectionState.Ready(currentName, negotiatedMtu)
        if (secure) emitInfo("Secure channel established. Log in with:  login <username> <password>")
        else emitInfo("Ready. Log in with:  login <username> <password>")
        requestDeviceInfo()
        noteActivity() // arm the idle-disconnect timer for this session
    }

    // --- Secure handshake -----------------------------------------------------------

    /** Runs on the handler thread: pick secure vs plaintext, or park waiting for the key. */
    private fun decideSecurity() {
        if (gatt == null) return
        when {
            psk != null -> startSecureHandshake()
            // A passphrase is configured but the PSK hasn't loaded yet — wait for it rather
            // than silently going plaintext (the device would ignore plaintext and the user
            // would see a baffling "no response").
            secureExpected -> beginAwaitPsk()
            // The phone link only takes Secure Channel (doAttach checks this too, but the
            // passphrase can be cleared while the attach is setting up).
            viaPipe -> failSetup(ATTACH_NO_PASSPHRASE, ATTACH_NO_PASSPHRASE, AttachProblem.NO_PASSPHRASE)
            else -> becomeReady(secure = false)
        }
    }

    private fun beginAwaitPsk() {
        // Re-check: the key may have arrived between the dispatch and here.
        if (psk != null) { startSecureHandshake(); return }
        awaitingPsk = true
        _state.value = ConnectionState.Securing(currentName)
        emitInfo("Waiting for the secure key to load…")
        handler.removeCallbacks(pskWaitTimeout)
        handler.postDelayed(pskWaitTimeout, PSK_WAIT_TIMEOUT_MS)
    }

    /** Called (on the handler thread) when setPsk arrives; start the parked handshake. */
    private fun startPendingHandshake() {
        if (!awaitingPsk || psk == null || gatt == null) return
        awaitingPsk = false
        handler.removeCallbacks(pskWaitTimeout)
        startSecureHandshake()
    }

    private val pskWaitTimeout = Runnable {
        if (awaitingPsk) {
            awaitingPsk = false
            // A passphrase that cannot be unlocked never loads: say so, not "try again".
            if (secureLocked) {
                failSetup(ATTACH_PASSPHRASE_LOCKED, ATTACH_PASSPHRASE_LOCKED, AttachProblem.NO_PASSPHRASE)
            } else {
                failSetup("Secure key didn't load in time — reopen the app or re-enter the passphrase.")
            }
        }
    }

    /** [resendHello] false: no HELLO resend halfway (the one fresh retry after a double HELLO_ACK). */
    private fun startSecureHandshake(resendHello: Boolean = true) {
        val key = psk ?: return becomeReady(secure = false)
        val ch = SecureChannel(key)
        channel = ch
        secureEstablished = false
        listener?.onTransportState(ConsoleTransport.Change.CHANNEL_STARTED)
        _state.value = ConnectionState.Securing(currentName)
        emitInfo("Securing channel…")
        val hello = ch.hello()
        helloBytes = hello
        helloResent = false
        scheduleHandshakeTimeout(resendHello)
        enqueue(GattOp.WriteRequest(hello))
    }

    /**
     * Attach path, handler thread: the one fresh handshake after the device answered both HELLOs.
     * Runs on the device's REJECT for the stale CONFIRM, or after [ATTACH_STEP_TIMEOUT_MS] without
     * it (the device drops its channel on that CONFIRM either way). A new SecureChannel and HELLO,
     * the full handshake timeout, and no HELLO resend, so it cannot loop.
     */
    private val retryHandshake = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            if (!retryPending) return
            retryPending = false
            if (!viaPipe || gatt == null || secureEstablished) return
            startSecureHandshake(resendHello = false)
        }
    }

    /**
     * Attach path: no HELLO_ACK yet, so send the same HELLO bytes once more on the same channel.
     * The phone sees the pipe as ready a few ms before the device publishes it, and a HELLO that
     * lands in that window is dropped without a reply. A new HELLO (fresh keys) is not used: a
     * late answer to the first one would then not match.
     */
    private val helloResend = Runnable {
        val ch = channel
        val hello = helloBytes
        if (!viaPipe || ch == null || hello == null || ch.state != SecureChannel.State.AWAIT_HELLO_ACK) {
            return@Runnable
        }
        helloResent = true
        emitInfo("No answer yet on the phone link. Sending the handshake again…")
        enqueue(GattOp.WriteRequest(hello))
    }

    private fun handleHandshakeMessage(ch: SecureChannel, msg: ByteArray) {
        if (msg.isEmpty()) return
        when (msg[0]) {
            SecureChannel.T_HELLO_ACK -> {
                handler.removeCallbacks(helloResend)
                if (viaPipe && helloResent && ch.state == SecureChannel.State.AWAIT_CONFIRM_ACK) {
                    // Both HELLOs reached the device (it was slow to answer the first) and it
                    // re-keyed for the second, so the CONFIRM already sent cannot match: the device
                    // answers it with REJECT AUTH_FAILED and drops its channel. Start one fresh
                    // handshake on this client then, without the wrong-passphrase dialog that
                    // REJECT would otherwise raise. The current channel stays until then, so the
                    // REJECT is still read as a handshake frame.
                    cancelHandshakeTimeout()
                    if (handshakeRetried) {
                        channel = null
                        failSetup("The device answered both handshake attempts; the keys no longer match.")
                        return
                    }
                    handshakeRetried = true
                    staleConfirm = true
                    retryPending = true
                    emitInfo("HardwareOne answered both handshake attempts. Starting the handshake again…")
                    handler.postDelayed(retryHandshake, ATTACH_STEP_TIMEOUT_MS)
                    return
                }
                // A HELLO_ACK for the current HELLO: the device has handled the stale CONFIRM by now.
                staleConfirm = false
                val confirm = ch.onHelloAck(msg)
                if (confirm != null) enqueue(GattOp.WriteRequest(confirm))
                else failSecure("Secure handshake failed (bad HELLO_ACK).")
            }
            SecureChannel.T_CONFIRM_ACK -> {
                if (ch.onConfirmAck(msg)) {
                    cancelHandshakeTimeout()
                    secureEstablished = true
                    becomeReady(secure = true)
                } else {
                    failSecure("Secure handshake failed — wrong passphrase?")
                }
            }
            // The device explicitly refused the secure channel and told us why, instead of
            // going silent — surface that reason rather than letting the handshake time out.
            SecureChannel.T_REJECT -> {
                val reason = if (msg.size >= 2) msg[1] else 0
                // "No channel" answers a DATA frame sent under the previous channel and arrived
                // late: the handshake under way is the answer to it, so let it (or its timeout) decide.
                if (viaPipe && reason == SecureChannel.REJECT_NO_CHANNEL) return
                // The device's verdict on the CONFIRM it re-keyed past (see T_HELLO_ACK above): not
                // the passphrase. Its channel is gone now, so start the fresh handshake at once.
                if (viaPipe && staleConfirm && reason == SecureChannel.REJECT_AUTH_FAILED) {
                    staleConfirm = false
                    handler.post(retryHandshake)
                    return
                }
                failSecure(rejectReason(reason))
            }
            // Anything else (e.g. a plaintext line from a device not in secure mode) → fail.
            else -> failSecure("Device did not complete the secure handshake — check the passphrase / device secret.")
        }
    }

    /** Map a device SC_REJECT reason byte to a message the user can act on. */
    private fun rejectReason(reason: Byte): String = when (reason) {
        SecureChannel.REJECT_NO_PASSPHRASE ->
            "This device has no secure passphrase set. Run `blesecret <passphrase>` on the device, " +
                "or clear the passphrase in Settings to connect in plaintext."
        SecureChannel.REJECT_AUTH_FAILED ->
            "Wrong passphrase (or the connection was tampered with). " +
                "Check the passphrase in Settings and try again."
        SecureChannel.REJECT_NO_CHANNEL ->
            "HardwareOne has no secure channel for this connection any more. Connect again."
        // Any other/future reason byte → treat as a generic auth failure (per the contract).
        else ->
            "Device refused the secure channel (reason ${reason.toInt() and 0xff}). " +
                "Check the passphrase / device secret."
    }

    // Terminal secure-handshake failure, surfaced beyond the console. The console does get an
    // error line, but the Devices page can't show it: fail() drops the link, closeGatt() nulls
    // deviceInfo, and the connection card (the page's only status surface) disappears with it —
    // the connect just "stops" with no explanation. The Devices page pops this in a dialog
    // instead. Sticky until the user dismisses it or a new connect attempt starts.
    private val _secureFailure = MutableStateFlow<String?>(null)
    val secureFailure: StateFlow<String?> = _secureFailure.asStateFlow()

    /** Devices-page failure dialog dismissed. */
    fun dismissSecureFailure() { _secureFailure.value = null }

    private fun failSecure(reason: String) {
        cancelHandshakeTimeout()
        channel = null
        secureEstablished = false
        _secureFailure.value = reason
        fail(reason)
    }

    private val handshakeTimeout = Runnable {
        if (channel != null && !secureEstablished) {
            if (viaPipe) {
                // No reply on the phone link means no console slot on the device (bleconsole off,
                // no blesecret, or the pipe not ready there): an attach failure, not a passphrase one.
                cancelHandshakeTimeout()
                channel = null
                probeConsoleOff()
            } else {
                failSecure("Secure handshake timed out — check the passphrase / device secret.")
            }
        }
    }

    /**
     * Attach path, handler thread, after an unanswered handshake: read de03 to tell "console off on
     * the device" (`{"state":"unavailable"}`, a supported setting: closed quietly) from a fault (the
     * NO_REPLY attach failure). Only now: both HELLO writes have made the device reconcile its
     * console slot, so its answer is reliable; read before the first write it might not be yet.
     */
    private fun probeConsoleOff() {
        val char = statusChar
        if (char == null || !hasConnectPermission()) {
            failSetup(NO_REPLY_REASON, ATTACH_NO_REPLY, AttachProblem.NO_REPLY)
            return
        }
        statusProbe = true
        handler.removeCallbacks(statusProbeTimeout)
        handler.postDelayed(statusProbeTimeout, ATTACH_STEP_TIMEOUT_MS)
        enqueue(GattOp.ReadChar(char))
    }

    private val statusProbeTimeout = Runnable { finishStatusProbe(null) }

    /** Handler thread: the de03 answer ([text], null = failed or none in time). */
    private fun finishStatusProbe(text: String?) {
        if (!statusProbe) return
        statusProbe = false
        handler.removeCallbacks(statusProbeTimeout)
        if (text != null && ConsoleNotices.consoleOff(text)) {
            _attachProblem.value = AttachProblem.CONSOLE_OFF
            // A setting, not a fault, but a tap that ends with no word would look like it did nothing.
            if (attachUserInitiated) _attachFailure.value = ATTACH_CONSOLE_OFF
            closeAttached(ATTACH_CONSOLE_OFF)
        } else {
            failSetup(NO_REPLY_REASON, ATTACH_NO_REPLY, AttachProblem.NO_REPLY)
        }
    }

    /**
     * Attach path, Ready, commands unanswered (the watchdog's silence, or a capture that timed out
     * with nothing received). `bleconsole off`, or `blesecret` cleared, ends the device's console
     * session without a word, and from then on it drops this link's writes, so read de03: when it says
     * `{"state":"unavailable"}` the console is off there, and the client closes as at attach time.
     * Otherwise the device is only busy. [alert] raises the silent-device warning after the read
     * unless a reply came meanwhile ([login]: it was a login); the listener decides that. False when
     * nothing was started (the caller alerts as before); at most one read per [READY_PROBE_INTERVAL_MS].
     */
    override fun probeConsoleOff(alert: Boolean, login: Boolean): Boolean {
        if (!viaPipe || !secureEstablished || _state.value !is ConnectionState.Ready) return false
        if (readyProbe) {
            readyProbeAlert = readyProbeAlert || alert
            readyProbeLogin = readyProbeLogin || login
            return true
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (readyProbeAt != 0L && now - readyProbeAt < READY_PROBE_INTERVAL_MS) return false
        val char = statusChar ?: return false
        val g = gatt ?: return false
        if (!hasConnectPermission()) return false
        readyProbe = true
        readyProbeRead = true
        readyProbeGatt = g
        readyProbeAt = now
        readyProbeAlert = alert
        readyProbeLogin = login
        handler.removeCallbacks(readyProbeTimeout)
        handler.postDelayed(readyProbeTimeout, ATTACH_STEP_TIMEOUT_MS)
        enqueue(GattOp.ReadChar(char))
        return true
    }

    private val readyProbeTimeout = Runnable { finishReadyProbe(null) }

    /** Handler thread: the de03 answer to [probeConsoleOff] ([text], null = failed or none in time). */
    private fun finishReadyProbe(text: String?) {
        if (!readyProbe) return
        readyProbe = false
        handler.removeCallbacks(readyProbeTimeout)
        val g = readyProbeGatt
        readyProbeGatt = null
        if (!viaPipe || g == null || gatt !== g || _state.value !is ConnectionState.Ready) return
        if (text != null && ConsoleNotices.consoleOff(text)) {
            _attachProblem.value = AttachProblem.CONSOLE_OFF
            closeAttached(ATTACH_CONSOLE_OFF)
            return
        }
        listener?.onConsoleOnAfterProbe(readyProbeAlert, readyProbeLogin, readyProbeAt)
    }

    private fun cancelReadyProbe() {
        readyProbe = false
        readyProbeGatt = null
        handler.removeCallbacks(readyProbeTimeout)
    }

    /**
     * The whole handshake gets [HANDSHAKE_TIMEOUT_MS]; the attach path resends HELLO halfway
     * unless [resendHello] is false.
     */
    private fun scheduleHandshakeTimeout(resendHello: Boolean = true) {
        handler.postDelayed(handshakeTimeout, HANDSHAKE_TIMEOUT_MS)
        if (viaPipe && resendHello) handler.postDelayed(helloResend, HELLO_RESEND_MS)
    }

    private fun cancelHandshakeTimeout() {
        handler.removeCallbacks(handshakeTimeout)
        handler.removeCallbacks(helloResend)
        helloBytes = null
    }

    // --- Inbound (notifications) ----------------------------------------------------

    private fun handleNotification(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        if (characteristic.uuid != BleConstants.RESPONSE_CHAR) return
        addRx(value.size)
        // The handshake was given up and its channel dropped: a late handshake frame is not text.
        if (statusProbe) return
        val sink = listener
        sink?.onFrame()
        val ch = channel
        if (ch == null) {
            // Plaintext mode: one notification == one reply (may contain '\n').
            sink?.onText(value.toString(Charsets.UTF_8), whole = true)
            return
        }
        if (ch.state != SecureChannel.State.ESTABLISHED) {
            handleHandshakeMessage(ch, value)
            return
        }
        // The device renewed its console session under the live link and holds no channel for us
        // any more: it says so once, in plaintext, in answer to our next DATA frame.
        if (viaPipe && SecureChannel.isNoChannelReject(value)) {
            postRenewChannel(ch)
            return
        }
        // Established: decrypt a DATA frame, then reassemble the device→app message it's a fragment
        // of. A multi-frame message only surfaces once its last fragment arrives; a dropped frame
        // leaves it incomplete (expired in SecureChannel), and the waiting capture's timeout re-asks.
        val pt = ch.decrypt(value)
        if (pt != null) {
            // Reassemble the framed device→app message this fragment belongs to (lockstep with the
            // firmware framing); it surfaces only once its last fragment arrives.
            val msg = ch.reassemble(pt, android.os.SystemClock.elapsedRealtime())
            if (msg != null) {
                if (msg.binary) {
                    // Raw binary blob (a `fileread … bin` chunk): opaque bytes, never text.
                    sink?.onBinary(msg.bytes)
                } else {
                    val s = String(msg.bytes, Charsets.UTF_8)
                    // Terminate the message so the line stream emits its final line now (each
                    // reassembled message is a complete unit — no cross-message buffering).
                    sink?.onText(if (s.endsWith("\n")) s else s + "\n", whole = false)
                }
            }
        } else {
            // On the phone link the device sends its refusal unencrypted when it holds no channel
            // for us any more: our session there is gone (the em dash makes it non-ASCII).
            if (viaPipe && ConsoleNotices.parse(value.toString(Charsets.UTF_8)) == ConsoleNotice.SecureRequired) {
                sink?.onNotice(ConsoleNotice.SecureRequired)
                postEndPipeSession(ATTACH_SESSION_ENDED)
                return
            }
            // Diagnostic: a RESPONSE we couldn't decrypt while secured. Distinguish a
            // plaintext leak (path A unencrypted) from a counter/tag mismatch.
            val looksAscii = value.isNotEmpty() && value.all { (it.toInt() and 0xff) in 0x09..0x7e }
            if (looksAscii) {
                emitError("⟂ plaintext on secure link: \"${value.toString(Charsets.UTF_8).take(120)}\"")
            } else {
                val b0 = value.firstOrNull()?.let { "0x%02x".format(it) } ?: "—"
                emitError("⟂ undecryptable secure frame (${value.size} B, first byte $b0)")
            }
        }
    }

    /**
     * Attach path: SC_REJECT "no channel" on an established channel. The device renewed its console
     * session while the link stayed up (`bledisconnect`, the OLED's End console, `bleconsole` off and
     * on, `blesecret` cleared and set) and sends nothing else for that session. As the firmware
     * contract asks, run the handshake again on this client, then log in again. Bound to the current
     * gatt and channel, so a late post cannot touch a newer one.
     */
    private fun postRenewChannel(ch: SecureChannel) {
        val g = gatt ?: return
        handler.post {
            if (!viaPipe || gatt !== g || channel !== ch || detaching || statusProbe) return@post
            renewChannel()
        }
    }

    private fun renewChannel() {
        // Not Ready from here on, so nothing new is sent under the old keys meanwhile (a capture
        // consumer re-asking from the cancellations below is refused at once).
        _state.value = ConnectionState.Securing(currentName)
        // The REJECT answered the first DATA frame the renewed session saw, and that frame and every
        // one after it were dropped unrun. The listener decides what that says about the last
        // tracked command from the counter of the last DATA frame written, says so, and ends the
        // session's login, captures and watchdog.
        val seq = synchronized(opLock) { dataSeq }
        // DATA under the old keys: the device drops it now. The in-flight op completes as usual.
        synchronized(opLock) { opQueue.clear() }
        listener?.onSessionRenewed(seq)
        cancelReadyProbe()
        sessionEstablished = false // a failure from here on is an attach failure again
        secureEstablished = false
        // A new handshake cycle: it gets its own retry after a double HELLO_ACK.
        handshakeRetried = false
        staleConfirm = false
        retryPending = false
        handler.removeCallbacks(retryHandshake)
        startSecureHandshake() // new channel and HELLO, with the attach path's resend and timeout
    }

    override fun onConsoleNotice(notice: ConsoleNotice) {
        when (notice) {
            // Encrypted, so the channel is up, yet the device saw a non-channel write: on the
            // phone link its console session is gone. (Direct path: shown, nothing else.)
            ConsoleNotice.SecureRequired -> if (viaPipe && secureEstablished) postEndPipeSession(ATTACH_SESSION_ENDED)
            // `bledisconnect`: the device ended this session and keeps the link. The ViewModel
            // latches "detached" on this notice so the console does not attach straight back.
            ConsoleNotice.ConsoleSessionEnded -> if (viaPipe) postEndPipeSession(null)
            else -> Unit
        }
    }

    /**
     * The device ended the console session on the phone link while the link stays up: close our
     * client (never the link) on the handler thread, and wait for a new attach. [failure] is shown
     * sticky. Bound to the current gatt, so a late post cannot end a newer attach.
     */
    private fun postEndPipeSession(failure: String?) {
        val g = gatt ?: return
        handler.post {
            if (!viaPipe || gatt !== g) return@post
            if (failure != null) _attachFailure.value = failure
            closeAttached(failure ?: "The device ended the console session. The phone link stays up.")
        }
    }

    private fun handleRead(characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        if (statusProbe && characteristic.uuid == BleConstants.STATUS_CHAR) {
            val answer = value.toString(Charsets.UTF_8).trim().takeIf { status == BluetoothGatt.GATT_SUCCESS }
            handler.post { finishStatusProbe(answer) }
            return
        }
        // probeConsoleOff's read: its answer is not a console line, even after the probe gave up.
        if (readyProbeRead && characteristic.uuid == BleConstants.STATUS_CHAR) {
            readyProbeRead = false
            val answer = value.toString(Charsets.UTF_8).trim().takeIf { status == BluetoothGatt.GATT_SUCCESS }
            handler.post { finishReadyProbe(answer) }
            return
        }
        if (status != BluetoothGatt.GATT_SUCCESS) return
        val text = value.toString(Charsets.UTF_8).trim()
        if (text.isEmpty()) return
        when (characteristic.uuid) {
            BleConstants.STATUS_CHAR -> emitInfo("status: $text")
            BleConstants.FIRMWARE_CHAR -> {
                emitInfo("firmware: $text")
                _deviceInfo.value = _deviceInfo.value?.copy(firmware = text)
            }
            BleConstants.MODEL_CHAR -> {
                emitInfo("model: $text")
                _deviceInfo.value = _deviceInfo.value?.copy(model = text)
            }
            BleConstants.MANUFACTURER_CHAR -> {
                emitInfo("manufacturer: $text")
                _deviceInfo.value = _deviceInfo.value?.copy(manufacturer = text)
            }
        }
    }

    // --- Outbound operations (serialised) -------------------------------------------

    private sealed interface GattOp {
        /** [onDone] runs (on any thread, so it must not block) once the write completed or failed to start. */
        class WriteRequest(val bytes: ByteArray, val onDone: (() -> Unit)? = null) : GattOp
        class ReadChar(val characteristic: BluetoothGattCharacteristic) : GattOp
    }

    private val opLock = Any()
    private val opQueue = ArrayDeque<GattOp>()
    private var opInFlight = false
    private var inFlightOp: GattOp? = null // guarded by opLock

    // DATA frames written (commands, captures, OTA chunks, the detach logout), guarded by opLock and
    // never reset: a command noted with the counter of its own write is known to be the last DATA
    // frame while the counter still says so (see ConsoleResend.decide).
    private var dataSeq = 0L

    private fun enqueue(op: GattOp) = synchronized(opLock) { opQueue.addLast(op); runNextLocked() }

    /** Queue one DATA frame (a command or OTA chunk, encrypted or not); returns its [dataSeq]. */
    private fun enqueueData(bytes: ByteArray, onDone: (() -> Unit)? = null): Long = synchronized(opLock) {
        val seq = ++dataSeq
        opQueue.addLast(GattOp.WriteRequest(bytes, onDone))
        runNextLocked()
        seq
    }

    private fun onOpComplete() {
        val done = synchronized(opLock) {
            inFlightOp.also { inFlightOp = null; opInFlight = false; runNextLocked() }
        }
        (done as? GattOp.WriteRequest)?.onDone?.invoke()
    }

    private fun runNextLocked() {
        if (opInFlight || resuming) return // resuming: hold ops until the rediscovered chars are back
        val g = gatt ?: run { opQueue.clear(); return }
        val op = opQueue.removeFirstOrNull() ?: return
        opInFlight = true
        inFlightOp = op
        val ok = when (op) {
            is GattOp.WriteRequest -> requestChar?.let {
                addTx(op.bytes.size)
                writeCharacteristicCompat(g, it, op.bytes)
            } ?: false
            is GattOp.ReadChar -> g.readCharacteristic(op.characteristic)
        }
        if (!ok) {
            opInFlight = false
            inFlightOp = null
            emitError("BLE operation could not be started.")
            (op as? GattOp.WriteRequest)?.onDone?.invoke()
            runNextLocked()
        }
    }

    /**
     * Write one command line as a DATA frame (encrypted when the channel is up). The core checks
     * Ready first and arms its watchdog after.
     * @return the frame's [dataSeq], or 0 when the command was refused (and an error line shown)
     * instead of queued.
     */
    override fun sendLine(bytes: ByteArray): Long {
        if (!hasConnectPermission()) {
            emitError("BLUETOOTH_CONNECT permission not granted.")
            return 0L
        }
        val ch = channel
        val seq = if (ch != null && secureEstablished) {
            // One command per encrypted write, never a long write (the device refuses those).
            val maxPlain = lineCapacity
            if (bytes.size > maxPlain) {
                emitError("Command too long for one secure frame (${bytes.size} > $maxPlain bytes).")
                return 0L
            }
            enqueueData(ch.encrypt(bytes))
        } else {
            if (bytes.size > BleConstants.MAX_COMMAND_BYTES) {
                emitError("Command too long (${bytes.size} > ${BleConstants.MAX_COMMAND_BYTES} bytes).")
                return 0L
            }
            enqueueData(bytes)
        }
        noteActivity() // a write (command or poll) keeps the session alive
        return seq
    }

    /** Queue one byte-exact binary frame (an OTA chunk) under the secure channel. */
    override fun sendBinary(frame: ByteArray): Boolean {
        if (!hasConnectPermission()) return false
        val ch = channel ?: return false
        val sealed = runCatching { ch.encrypt(frame) }.getOrNull() ?: return false
        // Deliberately write-WITH-response. WriteNoResponse was tried and is
        // strictly worse here: it wedged the GATT queue on the very first burst
        // (0 bytes accepted, ~32 s stall) — and the secure channel drops any
        // frame whose counter is not strictly increasing, so it cannot tolerate
        // the reordering an unacknowledged write permits.
        enqueueData(sealed)
        noteActivity()
        return true
    }

    /** Read the STATUS characteristic (JSON snapshot — plaintext, outside the channel). */
    fun readStatus() {
        val char = statusChar
        if (char == null || _state.value !is ConnectionState.Ready) {
            emitError("Not connected.")
            return
        }
        enqueue(GattOp.ReadChar(char))
    }

    private fun requestDeviceInfo() {
        val g = gatt ?: return
        val info = g.getService(BleConstants.DEVICE_INFO_SERVICE) ?: return
        listOf(BleConstants.FIRMWARE_CHAR, BleConstants.MODEL_CHAR, BleConstants.MANUFACTURER_CHAR).forEach { uuid ->
            info.getCharacteristic(uuid)?.let { enqueue(GattOp.ReadChar(it)) }
        }
    }

    // --- API-level compatibility shims ----------------------------------------------

    private fun writeCharacteristicCompat(g: BluetoothGatt, char: BluetoothGattCharacteristic, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(char, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION") run {
                char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                char.value = value
                g.writeCharacteristic(char)
            }
        }

    private fun writeDescriptorCompat(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, value: ByteArray) {
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(descriptor, value) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION") run { descriptor.value = value; g.writeDescriptor(descriptor) }
        }
        if (!ok) failSetup("Failed to write CCCD descriptor.")
    }

    // --- Helpers --------------------------------------------------------------------

    // --- Idle auto-disconnect -----------------------------------------------------------
    //
    // An open GATT link holds the radio on both ends indefinitely; lifecycle gating stops
    // polling but not the connection itself. As a power-safety net, drop the link after
    // [IDLE_DISCONNECT_MS] with no traffic. Every write — a user command or a live-page poll —
    // resets the timer, so an actively-used session never trips it, while a backgrounded or
    // forgotten-idle one (polling stopped → no writes) does. Reconnect with RECONNECT.
    // Not on the attach path: the pipe holds that link anyway, so closing our client frees nothing.
    private val idleDisconnect = Runnable {
        if (_state.value is ConnectionState.Ready && !viaPipe) {
            emitInfo(
                "Disconnected after ${IDLE_DISCONNECT_MS / 60_000} min idle (Bluetooth power " +
                    "saver). Tap RECONNECT to resume.",
            )
            disconnect()
        }
    }

    private fun noteActivity() {
        if (_state.value !is ConnectionState.Ready || viaPipe) return
        handler.removeCallbacks(idleDisconnect)
        handler.postDelayed(idleDisconnect, IDLE_DISCONNECT_MS)
    }

    /**
     * Ends the current client and resets every per-connection field: close() only, never
     * disconnect(). Leaves [viaPipe] as it was, for [reconnect].
     */
    private fun closeGatt() {
        handler.removeCallbacks(idleDisconnect)
        handler.removeCallbacks(autoReconnectRunnable)
        clearSetupStep()
        cancelHandshakeTimeout()
        helloResent = false
        staleConfirm = false
        handshakeRetried = false
        retryPending = false
        handler.removeCallbacks(retryHandshake)
        cancelReadyProbe()
        readyProbeRead = false
        readyProbeAt = 0L
        detaching = false
        handler.removeCallbacks(finishDetach)
        statusProbe = false
        handler.removeCallbacks(statusProbeTimeout)
        awaitingPsk = false
        handler.removeCallbacks(pskWaitTimeout)
        // The console's per-connection state: notes, the held resend, captures (delivered as timed
        // out), the watchdog, buffered text and any half-received binary body.
        listener?.onTransportState(ConsoleTransport.Change.CLOSED)
        channel = null
        secureEstablished = false
        synchronized(opLock) { opQueue.clear(); opInFlight = false; inFlightOp = null }
        resuming = false
        attemptRef.set(null) // first: no late callback of this attempt may adopt a gatt again
        val g = gattRef.getAndSet(null)
        if (g != null && hasConnectPermission()) runCatching { g.close() }
        requestChar = null
        responseChar = null
        statusChar = null
        negotiatedMtu = 23 // never carry a 517 from a direct session onto a 244 link
        mtuApplied.set(false)
        _deviceInfo.value = null
        _attachedViaPipe.value = false
        // release() was waiting for this client to close (its detach logout, or anything sooner).
        if (releasing) handler.post { if (releasing) finishRelease() }
    }

    private fun fail(reason: String) {
        emitError(reason)
        if (viaPipe) {
            // Close at once: the pipe holds this link, so no disconnect callback would come.
            closeGatt()
            signedOut()
            _state.value = ConnectionState.Failed(reason)
            return
        }
        _state.value = ConnectionState.Failed(reason)
        userInitiatedDisconnect = true
        if (hasConnectPermission()) gatt?.disconnect()
    }

    /**
     * [fail] for a connect-sequence step. On the attach path, while still setting up, it also
     * records [problem] and, for an attach the user started, sets the sticky [attachFailure] to
     * [attachText]; an automatic one shows that text as a console line only.
     */
    private fun failSetup(
        reason: String,
        attachText: String = ATTACH_SETUP_FAILED,
        problem: AttachProblem = AttachProblem.SETUP,
    ) {
        if (viaPipe && !sessionEstablished) {
            _attachProblem.value = problem
            if (attachUserInitiated) _attachFailure.value = attachText
            else if (attachText != reason) emitInfo(attachText)
        }
        fail(reason)
    }

    // --- Attach-path step timeouts ----------------------------------------------------
    //
    // On the pipe's link each setup step gets ~3 s instead of hanging (and holding an ATT
    // request open on a link the pipe depends on). One timer at a time; the token cancels the
    // pending one, and the generation stops a timer that already fired from acting on a later step.

    /**
     * Discovery gets longer than the single-request steps: on a link Android has no cached GATT
     * table for, it walks the device's whole table at the P4's idle connection parameters, which
     * took longer than 3 s on hardware (the cached re-attaches took well under 1 s).
     */
    private enum class SetupStep(val label: String, val timeoutMs: Long = ATTACH_STEP_TIMEOUT_MS) {
        CONNECT("connect"), DISCOVER("service discovery", ATTACH_DISCOVERY_TIMEOUT_MS), MTU("MTU exchange"),
        CCCD("notification subscribe"),
    }

    private val setupStepToken = Any()
    private val setupStepGen = AtomicInteger()

    private fun armSetupStep(step: SetupStep) {
        if (!viaPipe) return
        val gen = setupStepGen.incrementAndGet()
        handler.removeCallbacksAndMessages(setupStepToken)
        HandlerCompat.postDelayed(
            handler,
            { if (setupStepGen.get() == gen) onSetupStepTimeout(step) },
            setupStepToken,
            step.timeoutMs,
        )
    }

    private fun clearSetupStep() {
        setupStepGen.incrementAndGet()
        handler.removeCallbacksAndMessages(setupStepToken)
    }

    private fun onSetupStepTimeout(step: SetupStep) {
        val g = gatt ?: return
        if (!viaPipe) return
        if (step == SetupStep.MTU) {
            // The MTU on this link is the one the pipe negotiated; carry on with it.
            applyMtu(g, mtuFallback(), "no answer to the MTU request")
        } else {
            failSetup("Console setup over the phone link timed out (${step.label}).")
        }
    }

    private fun emitInfo(text: String) { listener?.onMessage(BleMessage(text, BleMessage.Kind.INFO)) }
    private fun emitError(text: String) { listener?.onMessage(BleMessage(text, BleMessage.Kind.ERROR)) }

    /** The device's login no longer applies on this connection. */
    private fun signedOut() { listener?.onTransportState(ConsoleTransport.Change.SIGNED_OUT) }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) hasPermission(Manifest.permission.BLUETOOTH_SCAN)
        else hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)

    fun hasConnectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        else true

    // Last in the class on purpose: once registered, the pipe may call the hook from its own thread
    // at any moment, so every field it (or the posts it makes) touches must already be initialised.
    init {
        PhonePipe.registerConsoleRelease(consoleRelease)
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 6_000L
        private const val PSK_WAIT_TIMEOUT_MS = 6_000L
        private const val IDLE_DISCONNECT_MS = 30 * 60 * 1000L // power-safety: drop an idle link
        private const val MAX_AUTO_RECONNECT = 3
        private const val AUTO_RECONNECT_BASE_MS = 1500L
        private const val ATTACH_STEP_TIMEOUT_MS = 3_000L
        private const val ATTACH_DISCOVERY_TIMEOUT_MS = 12_000L
        private const val HELLO_RESEND_MS = 3_000L // then the rest of HANDSHAKE_TIMEOUT_MS
        private const val DETACH_LOGOUT_WAIT_MS = 1_000L
        private const val PIPE_FALLBACK_MTU = 244 // the device's MTU on the phone link
        /** At most one Ready-time de03 read per this long (see probeConsoleOff). */
        private const val READY_PROBE_INTERVAL_MS = 20_000L

        /** How the console names the device on the attach path (it never shows its address). */
        const val PIPE_DEVICE_NAME = "HardwareOne (via phone link)"

        private const val ATTACH_NO_CONSOLE =
            "No console on the phone link. HardwareOne serves it there only in glasses mode " +
                "(`blemode client`) with `bleconsole` on; `blemode phone-client` runs the phone link alone. " +
                "Run `openble` for a direct connection, or turn off \"Open console when the phone link is up\" " +
                "on the Phone link page."
        private const val ATTACH_NO_REPLY =
            "HardwareOne did not answer on the phone link. Check that `blesecret` is set and " +
                "`bleconsole` is on (`bleconsole status`)."
        private const val NO_REPLY_REASON = "Secure handshake timed out on the phone link."
        private const val ATTACH_CONSOLE_OFF =
            "The console is off on HardwareOne (`bleconsole off`, or no `blesecret`); the phone link " +
                "keeps running. Turn it on there, then tap HardwareOne (via phone link)."
        private const val ATTACH_NO_PASSPHRASE =
            "The console over the phone link needs the secure-channel passphrase. Set it in " +
                "Settings → Secure channel."
        private const val ATTACH_PASSPHRASE_LOCKED =
            "The saved secure-channel passphrase can't be unlocked on this phone. Re-enter it in " +
                "Settings → Secure channel."
        private const val ATTACH_SETUP_FAILED =
            "The console over the phone link did not finish setting up. Tap HardwareOne (via phone " +
                "link) to try again."
        private const val ATTACH_SESSION_ENDED =
            "The device ended the console session. Tap HardwareOne (via phone link) to attach again."
        private const val DETACHED_INFO = "Console detached. The phone link stays up."
    }
}
