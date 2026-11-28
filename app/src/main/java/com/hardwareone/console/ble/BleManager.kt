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
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.hardwareone.console.pipe.PhonePipe
import com.hardwareone.console.pipe.PipeConsole
import com.hardwareone.console.security.SecureChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The app console's connection, on one of two Bluetooth links at a time ([transport]):
 *
 *  - **Direct** ([ConsoleTransport.DIRECT]): a small, coroutine-friendly wrapper around the raw
 *    `android.bluetooth` GATT API that drives the firmware-mandated connect sequence. Security is
 *    **app-layer** (HardwareOne Secure Channel v1): no BLE pairing/bonding. When a PSK is
 *    configured ([setPsk]) the manager runs the X25519/ChaCha20-Poly1305 handshake after
 *    subscribing and before "Ready", then frames all REQUEST/RESPONSE traffic through
 *    [SecureChannel]. With no PSK it talks plaintext, exactly as the firmware's plaintext mode.
 *    On firmware 1.0 the device offers this only in its console server role (`openconsole`).
 *  - **Phone link** ([ConsoleTransport.PHONE_LINK]): the console stream the device runs inside the
 *    phone link ([PhoneLinkConsole] over [PhonePipe.console]); "Ready" = the stream is open.
 *
 * Everything above the link — the request layer (ids, replies, captures, checked commands),
 * sign-in tracking, cards, the watchdog, binary bodies, traffic counters — is [ConsoleCore],
 * shared by both. Switching to one
 * link ends the other; detaching the console never stops the phone link or its relay.
 *
 * Threading: GATT callbacks arrive on a binder thread and the link's events on its collector; we
 * only touch thread-safe [MutableStateFlow.value] / tryEmit there. GATT operations are serialised
 * through a tiny queue. Timeouts, idle flushing and every transport switch run on a main-thread
 * [Handler].
 */
@SuppressLint("MissingPermission") // every BLE call site is guarded by a runtime check.
class BleManager(context: Context) {

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val bluetoothManager: BluetoothManager? =
        ContextCompat.getSystemService(appContext, BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? = bluetoothManager?.adapter
    private val scanner: BluetoothLeScanner?
        get() = adapter?.bluetoothLeScanner

    private val timers = object : ConsoleCore.Timers {
        override fun post(r: Runnable) { handler.post(r) }
        override fun postDelayed(r: Runnable, delayMs: Long) { handler.postDelayed(r, delayMs) }
        override fun remove(r: Runnable) = handler.removeCallbacks(r)
    }

    /** What the shared console logic sees of the link in use. */
    private val coreLink = object : ConsoleCore.Link {
        override val ready: Boolean
            get() = if (linkMode) link.open else _state.value is ConnectionState.Ready
        override fun write(command: String): Boolean = if (linkMode) link.write(command) else writeDirect(command)
        override val lineCapacity: Int get() = if (linkMode) link.commandCapacity else directLineCapacity()
        override fun silenceHint(): String = when {
            linkMode -> " The phone link is up; HardwareOne may be busy, or its console stopped answering."
            secureEstablished -> " The secure channel is on; the device's secret may not match this phone's " +
                "passphrase (Settings → Secure channel)."
            else -> " If the device requires a secure channel, set its passphrase in " +
                "Settings → Secure channel."
        }
    }

    private val core: ConsoleCore = ConsoleCore(
        timers, coreLink,
        clock = { android.os.SystemClock.elapsedRealtime() },
        debug = { android.util.Log.d("HW1CAP", it) },
    )

    // --- Public state ---------------------------------------------------------------

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _transport = MutableStateFlow(ConsoleTransport.DIRECT)
    /** The link the console uses (or will use: the phone link while it is attached but not open). */
    val transport: StateFlow<ConsoleTransport> = _transport.asStateFlow()

    private val _scanResults = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val scanResults: StateFlow<List<DiscoveredDevice>> = _scanResults.asStateFlow()

    val authenticated: StateFlow<Boolean> get() = core.authenticated

    /** The signed-in account's role as the login reply named it ("admin" or "user"); null when signed out. */
    val sessionRole: StateFlow<String?> get() = core.sessionRole

    /** The last sign-in problem the device reported (failed, locked out, session expired). */
    val authNotice: StateFlow<AuthNotice?> get() = core.authNotice

    private val _deviceInfo = MutableStateFlow<DeviceInfo?>(null)
    val deviceInfo: StateFlow<DeviceInfo?> = _deviceInfo.asStateFlow()

    /** Plain-text reply lines for the console. */
    val incoming: SharedFlow<String> get() = core.incoming

    /** Connection lifecycle / info / error lines for the console. */
    val messages: SharedFlow<BleMessage> get() = core.messages

    /** Off-console captured command replies (e.g. `status json`), keyed by [Capture.tag]. */
    val captures: SharedFlow<Capture> get() = core.captures

    /** Unsolicited notification cards pushed by the device — see [DeviceNotification]. */
    val notifications: SharedFlow<DeviceNotification> get() = core.notifications

    /** Verbs the device answered `unknown_command` for (see [ConsoleCore.unsupportedVerbs]). */
    val unsupportedVerbs: SharedFlow<String> get() = core.unsupportedVerbs

    /** Bytes moved over the current link this session (raw GATT payloads / console records). */
    val traffic: StateFlow<BleTraffic> get() = core.traffic

    val isBluetoothSupported: Boolean get() = adapter != null
    val isBluetoothEnabled: Boolean get() = adapter?.isEnabled == true

    // --- Secure channel -------------------------------------------------------------

    @Volatile private var psk: ByteArray? = null
    private var channel: SecureChannel? = null
    @Volatile private var secureEstablished = false
    /**
     * A REJECT 0x03 (the device renewed its console session under our channel) re-ran the
     * handshake, and no message has been decrypted on the new channel yet: a second REJECT now
     * ends the link instead of handshaking in a loop.
     */
    private var rehandshakeSpent = false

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

    val secureModeConfigured: Boolean get() = psk != null

    // --- Internal connection state --------------------------------------------------

    private var gatt: BluetoothGatt? = null
    private var requestChar: BluetoothGattCharacteristic? = null
    private var responseChar: BluetoothGattCharacteristic? = null

    private var lastDevice: BluetoothDevice? = null
    private var currentName: String = "HardwareOne"
    private var negotiatedMtu: Int = 23

    private var userInitiatedDisconnect = false
    // Auto-reconnect: only after a session was established, only on an *unexpected* drop, bounded.
    private var sessionEstablished = false
    private var autoReconnectAttempt = 0
    private val autoReconnectRunnable = Runnable { lastDevice?.let { doConnect(it) } }

    // --- Phone link -----------------------------------------------------------------

    /** The console runs on the phone link (set and cleared on the handler thread only). */
    @Volatile private var linkMode = false
    /** The user let the link's console go: no automatic attach until the link offers it anew. */
    private var linkDetachedByUser = false
    private var linkWasOffered = false

    private val link: PhoneLinkConsole = PhoneLinkConsole(PhonePipe.console, core, timers, scope) { handler.post { publishLink() } }

    init {
        // Auto-attach follows the link's offer and the setting; the label follows the stream.
        scope.launch { PhonePipe.state.collect { handler.post { evaluateAutoAttach() } } }
        scope.launch { PhonePipe.console.state.collect { handler.post { publishLink() } } }
        scope.launch { _state.collect { handler.post { evaluateAutoAttach() } } }
    }

    /** The phone link is up and its device offers the console (`phone pair new` code, `bleconsole on`). */
    fun linkOffersConsole(): Boolean = PhonePipe.state.value.let {
        it.running && it.stats.stage == "ready" && it.stats.consoleOffered
    }

    /**
     * Run the console over the phone link (the Devices page's "via phone link" entry, and the
     * automatic attach). A direct connection is ended first: one transport at a time.
     */
    fun attachLink() {
        if (Looper.myLooper() != Looper.getMainLooper()) { handler.post { attachLink() }; return }
        linkDetachedByUser = false
        if (linkMode) return
        stopScan()
        if (gatt != null || (_state.value !is ConnectionState.Disconnected && _state.value !is ConnectionState.Failed)) {
            emitInfo("Ending the direct connection: the console moves to the phone link.")
            endDirect()
        }
        linkMode = true
        _transport.value = ConsoleTransport.PHONE_LINK
        _secureFailure.value = null
        core.resetTraffic()
        core.signOut()
        emitInfo("Opening the console over the phone link…")
        link.attach()
        publishLink()
    }

    /** "Detach console": let the link's console go. The phone link and its relay stay up. */
    private fun detachLink(byUser: Boolean) {
        if (!linkMode) return
        if (byUser) linkDetachedByUser = true
        linkMode = false
        link.detach()
        _transport.value = ConsoleTransport.DIRECT
        _deviceInfo.value = null
        _state.value = ConnectionState.Disconnected
        emitInfo("Console detached from the phone link (the link and its relay stay up).")
    }

    /** Main thread: the link's state as this manager's [state] and [deviceInfo]. */
    private fun publishLink() {
        if (!linkMode) return
        val st = PhonePipe.console.state.value
        _state.value = when {
            link.open -> ConnectionState.Ready(LINK_NAME, 0)
            st == PipeConsole.State.OPENING || st == PipeConsole.State.OPEN -> ConnectionState.Connecting(LINK_NAME)
            else -> ConnectionState.Disconnected
        }
        val info = link.info
        // No address: the phone link never names the device's (and the app never shows one for it).
        _deviceInfo.value = DeviceInfo(
            name = LINK_NAME, address = "", mtu = 0, secure = link.open,
            firmware = info?.firmware, model = info?.model, viaLink = true,
        )
    }

    /** Main thread: attach on its own when the link offers the console, unless told otherwise. */
    private fun evaluateAutoAttach() {
        val s = PhonePipe.state.value
        val offered = linkOffersConsole()
        // A new offer (the link came back, or the device turned its console on): forget a detach.
        if (offered && !linkWasOffered) linkDetachedByUser = false
        linkWasOffered = offered
        if (!offered || linkMode || linkDetachedByUser || !s.consoleAuto) return
        val directIdle = gatt == null &&
            (_state.value is ConnectionState.Disconnected || _state.value is ConnectionState.Failed)
        if (directIdle) attachLink()
    }

    /** Unregister/teardown. Call from ViewModel.onCleared(). */
    fun release() {
        if (linkMode) {
            linkMode = false
            link.detach()
        }
        closeGatt()
        scope.cancel()
    }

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
        // Scanning picks the direct path: the link's console (attached, not open) lets go.
        detachLink(byUser = true)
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
        // One transport at a time: a direct connect ends the link's console.
        detachLink(byUser = true)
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
        stopScan()
        closeGatt()

        core.resetTraffic()
        lastDevice = device
        currentName = runCatching { device.name }.getOrNull() ?: "HardwareOne"
        userInitiatedDisconnect = false
        _secureFailure.value = null // stale failure dialog must not outlive a fresh attempt
        core.signOut()
        _deviceInfo.value = DeviceInfo(name = currentName, address = device.address)

        _state.value = ConnectionState.Connecting(currentName)
        emitInfo("Connecting to $currentName (${device.address})…")
        gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    /**
     * RECONNECT, the widget and the OTA return loop. While the console is on the phone link this
     * does nothing: the link reconnects by itself and its stream reopens while it is wanted. A link
     * that offers the console is preferred to a direct attempt (on firmware 1.0 a device offers
     * the direct console only in its server role, which stops the phone link).
     */
    fun reconnect() {
        if (linkMode) return
        if (linkOffersConsole()) {
            attachLink()
            return
        }
        val device = lastDevice
        if (device == null) {
            emitError("No previous device to reconnect to.")
            return
        }
        connect(device)
    }

    /** DISCONNECT (direct) or "Detach console" (phone link). */
    fun disconnect() {
        if (linkMode) {
            detachLink(byUser = true)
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

    /** End the direct link at once (the console is moving to the phone link). */
    private fun endDirect() {
        userInitiatedDisconnect = true
        sessionEstablished = false
        autoReconnectAttempt = 0
        handler.removeCallbacks(autoReconnectRunnable)
        closeGatt()
        core.signOut()
        _state.value = ConnectionState.Disconnected
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onLinkLost("Connection error (status $status).")
                return
            }
            when (newState) {
                BluetoothGatt.STATE_CONNECTED -> {
                    emitInfo("Connected. Requesting high priority + discovering services…")
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    requestFastPhy(g)
                    _state.value = ConnectionState.DiscoveringServices(currentName)
                    g.discoverServices()
                }
                BluetoothGatt.STATE_DISCONNECTED -> {
                    if (userInitiatedDisconnect) {
                        closeGatt()
                        core.signOut()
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

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("Service discovery failed (status $status).")
                return
            }
            val service = g.getService(BleConstants.COMMAND_SERVICE)
            if (service == null) {
                fail("Command service not found — is this a HardwareOne device? Its app console must be " +
                    "running: start it on the device with openconsole.")
                return
            }
            requestChar = service.getCharacteristic(BleConstants.REQUEST_CHAR)
            responseChar = service.getCharacteristic(BleConstants.RESPONSE_CHAR)
            if (requestChar == null || responseChar == null) {
                fail("Required characteristics missing on device.")
                return
            }
            _state.value = ConnectionState.NegotiatingMtu(currentName)
            emitInfo("Services found. Negotiating MTU…")
            g.requestMtu(BleConstants.TARGET_MTU)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            negotiatedMtu = if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23
            emitInfo("MTU = $negotiatedMtu (max ${negotiatedMtu - 3} bytes/notification).")
            _state.value = ConnectionState.EnablingNotifications(currentName)
            enableResponseNotifications(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid != BleConstants.CCCD) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("Failed to enable notifications (status $status).")
                return
            }
            // Subscribed. Decide secure vs plaintext on the handler thread so this can't race
            // the background PSK load (setPsk also runs through the handler).
            handler.post { decideSecurity() }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) emitError("Write failed (status $status).")
            onOpComplete()
        }

        // Android 13+ delivers the value; older devices use the deprecated overload.
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) =
            handleNotification(characteristic, value)

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) =
            handleNotification(characteristic, characteristic.value ?: ByteArray(0))

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            handleRead(characteristic, value, status)
            onOpComplete()
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            handleRead(characteristic, characteristic.value ?: ByteArray(0), status)
            onOpComplete()
        }
    }

    private fun enableResponseNotifications(g: BluetoothGatt) {
        val char = responseChar ?: return fail("Response characteristic missing.")
        if (!g.setCharacteristicNotification(char, true)) {
            fail("setCharacteristicNotification returned false.")
            return
        }
        val cccd = char.getDescriptor(BleConstants.CCCD) ?: return fail("Response CCCD (0x2902) not found.")
        writeDescriptorCompat(g, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
    }

    // An unexpected link loss (GATT error or device-initiated disconnect). Auto-reconnect only if
    // we had a working session, the user didn't ask to disconnect, and we're under the retry cap.
    // Each retry re-runs the full secure handshake (fresh ephemeral keys, same stored PSK) and
    // leaves login gated exactly as a fresh connect — so it's security-neutral.
    private fun onLinkLost(reason: String) {
        closeGatt()
        core.signOut()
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
            fail("Secure key didn't load in time — reopen the app or re-enter the passphrase.")
        }
    }

    /** The device's console session was renewed (REJECT 0x03): a new channel, signed out. */
    private fun rehandshake() {
        rehandshakeSpent = true
        cancelHandshakeTimeout()
        core.signOut()
        // Frames sealed under the old channel would only be dropped by the device.
        synchronized(opLock) { opQueue.removeAll { it is GattOp.WriteRequest } }
        emitInfo("HardwareOne renewed its console session; securing the channel again. You are signed out.")
        startSecureHandshake()
    }

    private fun startSecureHandshake() {
        val key = psk ?: return becomeReady(secure = false)
        val ch = SecureChannel(key)
        channel = ch
        secureEstablished = false
        core.reset() // no partial reply line of an earlier channel survives into this one
        _state.value = ConnectionState.Securing(currentName)
        emitInfo("Securing channel…")
        scheduleHandshakeTimeout()
        enqueue(GattOp.WriteRequest(ch.hello()))
    }

    private fun handleHandshakeMessage(ch: SecureChannel, msg: ByteArray) {
        if (msg.isEmpty()) return
        when (msg[0]) {
            SecureChannel.T_HELLO_ACK -> {
                val confirm = ch.onHelloAck(msg)
                when {
                    confirm != null -> enqueue(GattOp.WriteRequest(confirm))
                    ch.helloAckVersion(msg)?.let { it != SecureChannel.CHANNEL_VERSION } == true ->
                        failSecure(VERSION_MISMATCH)
                    else -> failSecure("Secure handshake failed (bad HELLO_ACK).")
                }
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
            // A REJECT may grow at its end: read the bytes we know (at least type and reason).
            SecureChannel.T_REJECT -> {
                val reason = if (msg.size >= 2) msg[1] else 0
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
            "The device renewed its console session; connect again to run the secure handshake anew."
        // Never a passphrase problem: the device speaks another channel version
        // (REJECT 05 04 <deviceVersion>).
        SecureChannel.REJECT_VERSION -> VERSION_MISMATCH
        // Any other/future reason byte → a generic failure (per the contract).
        else ->
            "Device refused the secure channel (reason ${reason.toInt() and 0xff})."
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
            failSecure("Secure handshake timed out — check the passphrase / device secret.")
        }
    }

    private fun scheduleHandshakeTimeout() = handler.postDelayed(handshakeTimeout, HANDSHAKE_TIMEOUT_MS)
    private fun cancelHandshakeTimeout() = handler.removeCallbacks(handshakeTimeout)

    // --- Inbound (notifications) ----------------------------------------------------

    private fun handleNotification(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        if (characteristic.uuid != BleConstants.RESPONSE_CHAR) return
        core.addRx(value.size)
        core.beginFrame()
        val ch = channel
        if (ch == null) {
            // Plaintext mode: one notification == one message (may contain '\n').
            core.onPlainReply(value)
            return
        }
        if (ch.state != SecureChannel.State.ESTABLISHED) {
            handleHandshakeMessage(ch, value)
            return
        }
        // A REJECT on an established channel (0x03: the console session was renewed under it, and
        // the device sends one per session): handshake again, once; anything else ends the link.
        if (value.size >= 2 && value[0] == SecureChannel.T_REJECT) {
            when (SecureChannel.establishedRejectAction(value[1], rehandshakeSpent)) {
                SecureChannel.RejectAction.REHANDSHAKE -> rehandshake()
                SecureChannel.RejectAction.FAIL -> failSecure(rejectReason(value[1]))
            }
            return
        }
        // Established: decrypt a DATA frame, then reassemble the device→app message it's a fragment
        // of. A multi-frame message only surfaces once its last fragment arrives; a dropped frame
        // leaves it incomplete (expired in SecureChannel), and the waiting capture's timeout re-asks.
        val pt = ch.decrypt(value)
        if (pt != null) {
            rehandshakeSpent = false // the channel works: a later renewal may handshake again
            // Reassemble the framed device→app message this fragment belongs to (lockstep with the
            // firmware framing); it surfaces only once its last fragment arrives.
            val msg = ch.reassemble(pt, android.os.SystemClock.elapsedRealtime())
            if (msg != null) {
                if (msg.binary) {
                    // A binary message (`@<id> out <len>\n` + a `fileread … bin` window): tied to
                    // its request by the id — never UTF-8-decoded or console-echoed.
                    core.onBinaryMessage(msg.bytes)
                } else {
                    core.onMessage(msg.bytes)
                }
            }
        } else {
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

    // --- Off-console capture (Status / Device pages): see ConsoleCore --------------

    /**
     * Send [command] and capture its reply off-console under [tag] (see
     * [ConsoleCore.sendCaptured]); works on either link.
     */
    fun sendCaptured(command: String, tag: String, timeoutMs: Long = ConsoleCore.CAPTURE_TIMEOUT_MS) =
        core.sendCaptured(command, tag, timeoutMs)

    /** Send a checked command and get its verdict (see [ConsoleCore.sendForVerdict]); either link. */
    fun sendForVerdict(
        command: String,
        timeoutMs: Long = ConsoleCore.VERDICT_TIMEOUT_MS,
        json: Boolean = false,
        onReply: (CommandVerdict) -> Unit,
    ) = core.sendForVerdict(command, timeoutMs, json, onReply)

    /** Forget the last sign-in notice once the UI has shown it. */
    fun clearAuthNotice() = core.clearAuthNotice()

    private fun handleRead(characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) return
        val text = value.toString(Charsets.UTF_8).trim()
        if (text.isEmpty()) return
        when (characteristic.uuid) {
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
        class WriteRequest(val bytes: ByteArray) : GattOp
        class ReadChar(val characteristic: BluetoothGattCharacteristic) : GattOp
    }

    private val opLock = Any()
    private val opQueue = ArrayDeque<GattOp>()
    private var opInFlight = false

    private fun enqueue(op: GattOp) = synchronized(opLock) { opQueue.addLast(op); runNextLocked() }

    private fun onOpComplete() = synchronized(opLock) { opInFlight = false; runNextLocked() }

    private fun runNextLocked() {
        if (opInFlight) return
        val g = gatt ?: run { opQueue.clear(); return }
        val op = opQueue.removeFirstOrNull() ?: return
        opInFlight = true
        val ok = when (op) {
            is GattOp.WriteRequest -> requestChar?.let {
                core.addTx(op.bytes.size)
                writeCharacteristicCompat(g, it, op.bytes)
            } ?: false
            is GattOp.ReadChar -> g.readCharacteristic(op.characteristic)
        }
        if (!ok) {
            opInFlight = false
            emitError("BLE operation could not be started.")
            runNextLocked()
        }
    }

    /**
     * Max bytes a single command (without its `@<id> ` request prefix) may occupy. File-write
     * base64 chunks must be sized so the whole `filewrite …` line stays under this (no
     * reassembly on the REQUEST side). The device reads the prefix into its 511-byte line
     * (BLE_Server.cpp), so the room is the line limit — one secure frame's plaintext on the
     * direct link ([directLineCapacity]), the stream's COMMAND limit on the phone link (INFO
     * `line`, 511) — less the longest prefix the request layer writes.
     */
    fun secureCommandCapacity(): Int =
        (if (linkMode) link.commandCapacity else directLineCapacity()) - ConsoleCore.REQUEST_PREFIX_MAX

    /**
     * The longest request line on the direct link: the device's 511-byte line, and with the
     * secure channel up also one DATA frame's plaintext (a write of MTU − 3 bytes carries the
     * type, an 8-byte counter and a 16-byte tag: MTU − 28; no reassembly on the REQUEST side).
     */
    private fun directLineCapacity(): Int =
        if (channel != null && secureEstablished) (negotiatedMtu - 28).coerceIn(20, BleConstants.MAX_COMMAND_BYTES)
        else BleConstants.MAX_COMMAND_BYTES

    /** Maximum raw OTA bytes that fit beside the OTA binary header in one
     * encrypted GATT write at the negotiated MTU, or in one BINARY record of the phone link
     * (INFO `bin` 489 less the 12-byte head: the firmware's kBleUploadChunkMax, 477). */
    fun otaChunkCapacity(): Int =
        if (linkMode) link.otaChunkCapacity
        else ((negotiatedMtu - 28).coerceIn(40, 480) - OtaBleWire.HEADER_SIZE).coerceAtLeast(1)

    /** Queue one byte-exact OTA payload frame. No command watchdog/reply is
     * armed; the caller batches frames and follows them with `otawrite status`,
     * whose explicit offset is the durable checkpoint. On the phone link the frame
     * and that checkpoint share one ordered queue that waits for the device's credit. */
    fun sendOtaChunk(offset: Long, payload: ByteArray): Boolean {
        if (linkMode) return link.open && link.writeOta(offset, payload)
        if (_state.value !is ConnectionState.Ready || !secureEstablished || !hasConnectPermission()) {
            return false
        }
        if (payload.isEmpty() || payload.size > otaChunkCapacity()) return false
        val ch = channel ?: return false
        val plaintext = OtaBleWire.encodeChunk(offset, payload)
        // Seal and queue under the op lock: the counter is taken at the seal, so the frames must
        // reach the queue in counter order (the device drops a frame whose counter is not above
        // the last one) and two writers must never share a counter.
        val queued = synchronized(opLock) {
            val frame = runCatching { ch.encrypt(plaintext) }.getOrNull() ?: return@synchronized false
            enqueue(GattOp.WriteRequest(frame))
            true
        }
        if (!queued) return false
        // Deliberately write-WITH-response. WriteNoResponse was tried and is
        // strictly worse here: it wedged the GATT queue on the very first burst
        // (0 bytes accepted, ~32 s stall) — and the secure channel drops any
        // frame whose counter is not strictly increasing, so it cannot tolerate
        // the reordering an unacknowledged write permits.
        noteActivity()
        return true
    }

    /** Send a free-text CLI command (encrypted as a DATA frame when the channel is up). */
    fun sendCommand(command: String) = core.sendCommand(command)

    /** The direct link's write of one command line (the core has checked Ready). */
    private fun writeDirect(command: String): Boolean {
        if (!hasConnectPermission()) {
            emitError("BLUETOOTH_CONNECT permission not granted.")
            return false
        }
        // The request layer has sized the line to [directLineCapacity]; this is the last guard.
        val bytes = command.toByteArray(Charsets.UTF_8)
        val max = directLineCapacity()
        if (bytes.size > max) {
            emitError("Command too long (${bytes.size} > $max bytes).")
            return false
        }
        val ch = channel
        if (ch != null && secureEstablished) {
            // Seal and queue as one step (see [sendOtaChunk]).
            synchronized(opLock) { enqueue(GattOp.WriteRequest(ch.encrypt(bytes))) }
        } else {
            enqueue(GattOp.WriteRequest(bytes))
        }
        noteActivity() // a write (command or poll) keeps the session alive
        return true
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
        if (!ok) fail("Failed to write CCCD descriptor.")
    }

    // --- Helpers --------------------------------------------------------------------

    // --- Idle auto-disconnect -----------------------------------------------------------
    //
    // An open GATT link holds the radio on both ends indefinitely; lifecycle gating stops
    // polling but not the connection itself. As a power-safety net, drop the link after
    // [IDLE_DISCONNECT_MS] with no traffic. Every write — a user command or a live-page poll —
    // resets the timer, so an actively-used session never trips it, while a backgrounded or
    // forgotten-idle one (polling stopped → no writes) does. Reconnect with RECONNECT.
    // Direct link only: the phone link belongs to its own service, which keeps it up anyway.
    private val idleDisconnect = Runnable {
        if (!linkMode && _state.value is ConnectionState.Ready) {
            emitInfo(
                "Disconnected after ${IDLE_DISCONNECT_MS / 60_000} min idle (Bluetooth power " +
                    "saver). Tap RECONNECT to resume.",
            )
            disconnect()
        }
    }

    private fun noteActivity() {
        if (_state.value !is ConnectionState.Ready) return
        handler.removeCallbacks(idleDisconnect)
        handler.postDelayed(idleDisconnect, IDLE_DISCONNECT_MS)
    }

    private fun closeGatt() {
        handler.removeCallbacks(idleDisconnect)
        cancelHandshakeTimeout()
        awaitingPsk = false
        handler.removeCallbacks(pskWaitTimeout)
        // Requests, the watchdog and partial lines end with the link.
        if (!linkMode) core.reset()
        channel = null
        secureEstablished = false
        rehandshakeSpent = false
        synchronized(opLock) { opQueue.clear(); opInFlight = false }
        if (hasConnectPermission()) gatt?.close()
        gatt = null
        requestChar = null
        responseChar = null
        if (!linkMode) _deviceInfo.value = null
    }

    private fun fail(reason: String) {
        emitError(reason)
        _state.value = ConnectionState.Failed(reason)
        userInitiatedDisconnect = true
        if (hasConnectPermission()) gatt?.disconnect()
    }

    private fun emitInfo(text: String) = core.emitInfo(text)
    private fun emitError(text: String) = core.emitError(text)

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) hasPermission(Manifest.permission.BLUETOOTH_SCAN)
        else hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)

    fun hasConnectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        else true

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 6_000L
        private const val PSK_WAIT_TIMEOUT_MS = 6_000L
        private const val IDLE_DISCONNECT_MS = 30 * 60 * 1000L // power-safety: drop an idle link
        private const val MAX_AUTO_RECONNECT = 3
        private const val AUTO_RECONNECT_BASE_MS = 1500L
        /** SC REJECT 0x04 or a HELLO_ACK of another version: never a passphrase problem. */
        const val VERSION_MISMATCH =
            "The app and firmware speak different console channel versions; update the app or the firmware."
        /** How the device is named while the console runs on the phone link (it sends no name). */
        const val LINK_NAME = "HardwareOne"

        fun requiredPermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
    }
}

/** The link the app console runs on. */
enum class ConsoleTransport { DIRECT, PHONE_LINK }
