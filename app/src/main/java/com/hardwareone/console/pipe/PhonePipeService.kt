package com.hardwareone.console.pipe

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.hardwareone.console.MainActivity
import com.hardwareone.console.R
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service (connectedDevice) that keeps the phone's half of the phone link (the BLE relay
 * pipe) alive while the screen is locked. It owns one [PipeRuntime]; the UI talks to it through
 * [PhonePipe]. The link needs only the stored secret; relay forwarding is optional.
 *
 * Recovery (FW-1): started from the UI, from [PipeBootReceiver] after a reboot or an app update,
 * or by a sticky restart after process death, in every automatic case only while the user left the
 * link enabled and "Keep the link in the background" on. With it off the link runs while the app is
 * visible and stops [PipeRuntime.BACKGROUND_GRACE_MS] after the app was last seen, unless a relay
 * stream is live or something holds it through [PhonePipe.holdForeground] (a hook for a later OTA
 * integration; nothing takes it yet, so an update over the phone link needs the app kept open); it
 * stays enabled, so opening the app starts it again. A transient problem (no Nearby devices permission, Bluetooth off, no
 * VPN) pauses the link without disabling it. If Android refuses a background start, the link stays
 * enabled and a "tap to resume" notification is posted; only Stop and Forget disable it.
 */
class PhonePipeService : Service() {
    private var runtime: PipeRuntime? = null
    private var lastNotificationText: String? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Created or, for an existing channel, renamed (Android keeps the user's importance).
        createChannel(getSystemService(NotificationManager::class.java))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val store = PipeStore(this)
        when (intent?.action) {
            ACTION_STOP -> {
                store.enabled = false
                PhonePipe.clearVersionLatch()
                return shutDown(clearConfigured = false)
            }
            ACTION_FORGET -> {
                store.enabled = false
                PhonePipe.clearVersionLatch()
                runtime?.forget()
                // Off the main thread, serialised with every other pipe store write.
                PhonePipe.storeWrite { store.clear() }
                return shutDown(clearConfigured = true)
            }
            ACTION_RELOAD, ACTION_RETRY -> {
                val r = runtime ?: run {
                    // Not running (the UI's view was stale): nothing to reload, do not linger.
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                if (intent?.action == ACTION_RETRY) r.retry() else r.reload()
                return START_STICKY
            }
        }
        // ACTION_START, ACTION_BOOT, or a sticky restart after process death (intent == null). Only
        // the sticky restart was not started with startForegroundService(), so only it may stop
        // without entering the foreground first. With the background setting off nothing restarts
        // the link behind the app's back: opening the app starts it.
        if (intent == null && (!store.enabled || !store.linkBackground)) {
            stopSelf()
            return START_NOT_STICKY
        }
        // A user Start (the page, or the resume notification) clears the version-mismatch streak.
        if (intent?.action == ACTION_START) PhonePipe.clearVersionLatch()
        // startForegroundService() obliges startForeground() before any stopSelf(), or Android kills
        // the app. connectedDevice is satisfied by CHANGE_NETWORK_STATE even without Bluetooth
        // permissions, so enter the foreground first; missing permissions only pause the pipe.
        if (!enterForeground()) {
            // A redundant start reaching a live pipe must not stop it.
            if (runtime != null) return START_STICKY
            postResumeNotification(this)
            stopSelf()
            return START_NOT_STICKY
        }
        cancelResumeNotification(this)
        // Disabled since the boot receiver looked, or nothing to serve (e.g. a stale resume tap
        // after Forget): stop rather than run, and never re-enable a link without a secret. The
        // link needs only the secret; a destination matters for relay forwarding alone.
        if ((intent?.action == ACTION_BOOT && !store.enabled) || !store.hasSecret()) {
            store.enabled = false
            return shutDown(clearConfigured = false)
        }
        store.enabled = true
        if (runtime == null) {
            PhonePipe.update { it.copy(running = true, error = null) }
            runtime = PipeRuntime(this, store, onStateChanged = { refreshNotification() }, onBackgroundIdle = {
                // Re-checked on the main thread, where the app's visibility changes. The app
                // lifecycle stops the link: its session ends with RESET 18 (PAUSED).
                main.post { if (runtime?.backgroundIdle() == true) shutDown(clearConfigured = false, paused = true) }
            }).also { it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        // Every stop of ours clears the runtime first (shutDown), and the other stopSelf() paths
        // only run in an instance that never had one, so a live runtime here means Android stopped
        // the service itself, e.g. battery Restricted. `enabled` stays set: show the stop, and let
        // the notification or the next open resume it.
        val stoppedByAndroid = runtime != null
        stopRuntime()
        if (stoppedByAndroid) {
            PhonePipe.update { s ->
                PhonePipe.stoppedState(
                    s, clearConfigured = false,
                    error = if (s.backgroundRestricted == true) {
                        "Battery is set to Restricted, so Android stopped the phone link. Set battery to Unrestricted, then open the app."
                    } else {
                        "Android stopped the phone link in the background. Tap its notification or open the app to resume."
                    },
                )
            }
            postResumeNotification(this)
        }
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /**
     * Stops the service and its runtime: Stop and Forget (which cleared `enabled` first), a start
     * with nothing to serve, or the background grace (which leaves the link enabled; [paused]: its
     * session ends with RESET 18 rather than 14).
     */
    private fun shutDown(clearConfigured: Boolean, paused: Boolean = false): Int {
        cancelResumeNotification(this)
        stopRuntime(paused)
        PhonePipe.update { s -> PhonePipe.stoppedState(s, clearConfigured) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        return START_NOT_STICKY
    }

    private fun stopRuntime(paused: Boolean = false) {
        runtime?.stop(paused)
        runtime = null
    }

    private fun enterForeground(): Boolean = try {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(PhonePipe.status(PhonePipe.state.value)), type)
        true
    } catch (e: Exception) {
        // ForegroundServiceStartNotAllowedException (API 31+) or a policy SecurityException.
        Log.w(TAG, "startForeground refused: ${e.javaClass.simpleName}")
        PhonePipe.update { it.copy(running = false, error = "Android did not let the phone link restart in the background. Tap its notification or open the app to resume.") }
        false
    }


    private fun refreshNotification() {
        val text = PhonePipe.status(PhonePipe.state.value)
        if (text == lastNotificationText) return
        lastNotificationText = text
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text)) }
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 11,
            // Own action: never filterEquals the widget's action-less MainActivity intents.
            Intent(this, MainActivity::class.java).setAction(ACTION_OPEN_PAGE).putExtra(MainActivity.EXTRA_OPEN_PIPE, true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 12,
            Intent(this, PhonePipeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_pipe)
            .setContentTitle("Phone link")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    companion object {
        private const val TAG = "PhonePipeService"
        const val ACTION_START = "com.hardwareone.console.pipe.START"
        /**
         * From [PipeBootReceiver] and [PhonePipe.load]: start only if the pipe is still enabled,
         * re-checked here so a STOP that lands after the caller looked always wins.
         */
        const val ACTION_BOOT = "com.hardwareone.console.pipe.BOOT"
        const val ACTION_STOP = "com.hardwareone.console.pipe.STOP"
        /** The stored secret, destination or relay switch changed; carries no data (secrets never travel in intents). */
        const val ACTION_RELOAD = "com.hardwareone.console.pipe.RELOAD"
        /** Retry after the version-mismatch latch (already cleared by [PhonePipe.retry]): advertise again. */
        const val ACTION_RETRY = "com.hardwareone.console.pipe.RETRY"
        const val ACTION_FORGET = "com.hardwareone.console.pipe.FORGET"
        private const val ACTION_OPEN_PAGE = "com.hardwareone.console.pipe.OPEN_PAGE"
        private const val CHANNEL = "ble_pipe"
        private const val NOTIFICATION_ID = 7102
        private const val RESUME_NOTIFICATION_ID = 7103

        /**
         * The visible fallback after a refused background start (FW-1): a notification tap may
         * start a foreground service. Posted from the service or from [PipeBootReceiver].
         */
        private fun createChannel(manager: NotificationManager) {
            runCatching {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Phone link", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Shows while the phone link to HardwareOne runs over Bluetooth."
                        setShowBadge(false)
                    },
                )
            }
        }

        fun postResumeNotification(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL) == null) createChannel(manager)
            val resume = PendingIntent.getForegroundService(
                context, 13,
                Intent(context, PhonePipeService::class.java).setAction(ACTION_START),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_pipe)
                .setContentTitle("Phone link paused")
                .setContentText("Android stopped it in the background. Tap to resume.")
                .setContentIntent(resume)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
            runCatching { manager.notify(RESUME_NOTIFICATION_ID, n) }
        }

        fun cancelResumeNotification(context: Context) {
            runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(RESUME_NOTIFICATION_ID) }
        }
    }
}

/**
 * After a reboot (once the user has unlocked: BOOT_COMPLETED) or an app update, restarts a link the
 * user left enabled with "Keep the link in the background" on. connectedDevice may start from
 * BOOT_COMPLETED on Android 15+, and both broadcasts carry a temporary foreground-service start
 * allowance.
 */
class PipeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val store = PipeStore(context)
        if (!store.enabled || !store.linkBackground) return
        runCatching {
            ContextCompat.startForegroundService(context, Intent(context, PhonePipeService::class.java).setAction(PhonePipeService.ACTION_BOOT))
        }.onFailure {
            Log.w("PipeBootReceiver", "start refused: ${it.javaClass.simpleName}")
            PhonePipeService.postResumeNotification(context)
        }
    }
}

/**
 * Everything the running link needs on Android: the GATT server and advertiser, the engine and its
 * dispatching connector (relay streams to the VPN-bound connector, the console to its in-memory
 * endpoint), the PSK, the relay switch, the phone's flags (RELAY_ON, CONSOLE_WANTED), the cooldown
 * and the version-mismatch latch, and the adapter receiver. Broadcast, VPN, engine-end and stage
 * callbacks hop onto one runtime thread; GATT callbacks call the engine directly (it only queues).
 * Holds a partial wake lock from admission until READY and while relay streams are live; the
 * console stream never holds it (the engine takes its short kick lock for console traffic).
 */
@SuppressLint("MissingPermission")
class PipeRuntime(
    private val context: Context,
    private val store: PipeStore,
    private val onStateChanged: () -> Unit,
    /**
     * "Keep the link in the background" is off and the app has been hidden for the grace with no
     * relay stream or console hold: the owner re-checks [backgroundIdle] and stops the service.
     * Called on the runtime thread, possibly more than once.
     */
    private val onBackgroundIdle: () -> Unit = {},
) : PipeGattHost {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val bluetooth = context.getSystemService(BluetoothManager::class.java)
    // Delayed tasks are dropped at shutdown, so Stop never waits out a pending timer.
    private val executor = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "hw1-pipe-runtime").apply { isDaemon = true } }.apply {
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }
    private val vpn = VpnNetworkTracker(cm) { post { onVpnChanged() } }
    @Volatile private var config: PipeConfig? = null
    /** The Relay forwarding switch as the gate applies it; changed only on the runtime thread. */
    @Volatile private var relayEnabled = false
    private val pskLock = Any()
    private var psk: ByteArray? = null // pskLock
    private var secretVersion = -1L
    /** Bluetooth's OFF → ON cycle as seen here (runtime thread only, like [onAdapterState]). */
    private val adapterCycle = AdapterCycle()
    private var configVersion = -1L
    /** Bumped per loaded key; a session ends against the key it was admitted with (cooldown, L2). */
    private var keyEpoch = 0L // pskLock
    private var admittedEpoch = -1L // pskLock
    /** A secret is stored but cannot be read or derived: the user must enter it again. */
    @Volatile private var secretUnreadable = false
    private val cooldown = PipeCooldown()
    @Volatile private var paused: String? = null
    private var vpnNetwork: Network? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeForStreams = false
    private var wakeBytes = -1L
    private var wakeOpened = -1
    /** A short lock taken synchronously, from any thread, the moment work starts (R5, A-1). */
    private val kickLock: PowerManager.WakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HardwareOne:pipe-start").apply {
        setReferenceCounted(false)
    }
    private val publishQueued = AtomicBoolean(false)
    private val log = PipeLog(context)
    /** Retired-instance callbacks counted at the previous session end, for each session's own share. */
    private val droppedAtLastEnd = java.util.concurrent.atomic.AtomicLong(0)
    private var tickTask: ScheduledFuture<*>? = null
    @Volatile private var stopped = false
    private val startedAt = SystemClock.elapsedRealtime()

    /** The network relay needs is usable (the VPN is up and the Network permission held); refreshed on VPN changes and every tick. */
    @Volatile private var networkUsable = false
    /** The stored secret is a valid device code, so the phone may want the console (firmware-009 §6.2 #7). */
    @Volatile private var secretIsCode = false
    /** The console handle this runtime's engine published last (engine lock). */
    private var publishedConsole: ConsoleStreamHandle? = null

    private val gate = object : PipeGate {
        // Relay off or no destination: OPEN_ERR 16 before the slot check and the allowlist; the link stays up.
        override fun relayAvailable(): Boolean = relayEnabled && config != null
        override fun allowed(target: PipeTarget): Boolean = config?.target == target
        // GrapheneOS can withdraw the Network permission at runtime; then the network is "down".
        override fun vpnAvailable(): Boolean = vpn.current() != null && PhonePipe.hasNetworkPermission(context)
        override fun routes(address: java.net.InetAddress): Boolean = vpn.routes(address)
        // The flags are read at every send opportunity, under the engine lock: cached values only.
        override fun relayOn(): Boolean = relayEnabled && config != null && networkUsable
        override fun consoleWanted(): Boolean = secretIsCode && PhonePipe.consoleWantedByApp
    }
    /** How the app's CONSOLE_WANTED reaches this runtime's engine ([PhonePipe.setConsoleWanted]). */
    private val flagsChanged: () -> Unit = { if (!stopped) engine.flagsChanged() }
    private val engine: PipeEngine = PipeEngine(
        DispatchingConnector(VpnPipeConnector(vpn)), gate,
        // Stats change per frame; the UI only needs a few refreshes a second.
        onStats = { publishSoon() },
        onEnd = { end -> post { onSessionEnd(end) } },
        // Logged here, not on the runtime thread, so the session that Stop ends is recorded too.
        onSessionRecord = { record ->
            val dropped = gatt.droppedCallbacks
            log.append(PipeLog.sessionLine(record, dropped - droppedAtLastEnd.getAndSet(dropped)))
        },
        // The console link first, on the reporting thread: post() is dropped once stopped, and the
        // engine's teardown (which releases the link) runs right after this returns.
        onStage = { token, st ->
            consoleStage(token, st)
            post { onStage(st) }
        },
        onWake = { wake() },
        // Called under the engine lock: hand the record to the runtime thread at once.
        onStreamRecord = { record -> log.append(PipeLog.streamLine(record)) },
        clock = { SystemClock.elapsedRealtime() },
        // Under the engine lock: publish or clear only. A stopped runtime publishes nothing new.
        onConsole = { handle -> consolePublished(handle) },
    )
    private val gatt: PipeGattServer = PipeGattServer(context, engine, this)

    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            val state = i?.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) ?: return
            post { onAdapterState(state) }
        }
    }

    // ---- PipeGattHost --------------------------------------------------------------------

    // The link needs only the PSK; the version-mismatch latch stops admitting until Retry.
    override fun ready(): Boolean = !PhonePipe.versionLatched() && synchronized(pskLock) { psk != null }

    override fun psk(): ByteArray? = synchronized(pskLock) {
        admittedEpoch = keyEpoch
        psk?.copyOf()
    }

    override fun wake() {
        runCatching { kickLock.acquire(KICK_WAKE_MS) }
    }

    override fun coolingDown(): Boolean = synchronized(cooldown) { cooldown.active(now()) }

    override fun post(delayMs: Long, block: () -> Unit) {
        if (stopped) return
        runCatching { executor.schedule({ if (!stopped) block() }, delayMs, TimeUnit.MILLISECONDS) }
    }

    override fun onChange() = publishSoon()

    override fun consoleGone(token: Long?) = PhonePipe.clearConsoleLink(token)

    // ---- lifecycle -----------------------------------------------------------------------

    fun start() {
        log.append(PipeLog.runLine(now(), appVersion(), lastExit()))
        vpn.start()
        // This broadcast comes from the Bluetooth process (uid bluetooth), which Android does not
        // deliver to NOT_EXPORTED receivers. It is a protected broadcast, so no app can forge it.
        runCatching {
            ContextCompat.registerReceiver(context, adapterReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        }
        post {
            vpnNetwork = vpn.current()
            refreshNetwork()
            // PBKDF2 runs here, before advertising and never in a Bluetooth callback (R11).
            loadSecret()
            loadConfig()
            relayEnabled = store.relayEnabled
            paused = PhonePipe.missingBlePrerequisite(context)
            if (paused == null && bluetoothOn()) gatt.open()
            publish()
        }
        PhonePipe.registerFlagsListener(flagsChanged)
        tickTask = runCatching { executor.scheduleWithFixedDelay({ tick() }, 1, 1, TimeUnit.SECONDS) }.getOrNull()
    }

    /**
     * Stops the link. [paused]: the app lifecycle stops it ("Keep the link in the background" off
     * and its grace expired), so the session ends with RESET 18 (PAUSED) instead of 14 (CANCELLED).
     */
    fun stop(paused: Boolean = false) {
        val why = if (paused) PipeError.PAUSED else PipeError.CANCELLED
        // The session ends first, while it is quiet, so its RESET is prepared. Clearing the console
        // link runs the app's Main.immediate collectors inline, and their CONSOLE_WANTED fall would
        // otherwise queue a LINK_STATE whose submission keeps the RESET from going out. The cancel
        // clears this session's link itself ("ending"), before its teardown releases the link.
        PhonePipe.unregisterFlagsListener(flagsChanged)
        engine.cancel(why)
        // A backstop for any older link, synchronously, before the server close.
        PhonePipe.clearConsoleLink(null)
        stopped = true
        tickTask?.cancel(false)
        runCatching { context.unregisterReceiver(adapterReceiver) }
        vpn.stop()
        // The RESET 14 (or 18) goes out best-effort through the still-open server; wait for the
        // teardown, then close it; dispose, not close: a task still queued on the runtime thread
        // must not reopen anything. The console stream's handle was cleared as its session ended.
        engine.shutdown(why)
        gatt.dispose()
        wipePsk()
        runCatching { executor.execute { releaseWakeLock() } }
        executor.shutdown()
        runCatching { executor.awaitTermination(3, TimeUnit.SECONDS) }
        runCatching { if (kickLock.isHeld) kickLock.release() }
    }

    /** The UI stored a new secret, destination or relay switch. */
    fun reload() = post {
        val sv = store.secretVersion
        val cv = store.configVersion
        if (sv != secretVersion) {
            // An authority change ends the session (FW-3). The old key stops admitting before the
            // new one is derived, and the cooldown clears only once the new key is in place.
            wipePsk()
            gatt.refreshAdvertising()
            engine.cancel()
            loadSecret()
            synchronized(cooldown) { cooldown.clear() }
        }
        if (cv != configVersion) {
            configVersion = cv
            val next = store.config()
            if (next?.target != config?.target) {
                // Target only: the channel stays; the allowlist swap, the generation step and the
                // end of every stream to the old destination happen as one step (FW-3).
                engine.retarget { config = next }
            } else {
                config = next // the same destination again: nothing to end
            }
        }
        val relay = store.relayEnabled
        if (relay != relayEnabled) {
            // Off: the gate flip and the end of every relay stream are one engine step; the
            // session and the console stay up. On: the gate simply admits again.
            if (relay) relayEnabled = true else engine.relayOff { relayEnabled = false }
        }
        // RELAY_ON may have changed (switch, destination): it goes out as LINK_STATE.
        engine.flagsChanged()
        gatt.refreshAdvertising()
        publish()
    }

    /** Retry after the version-mismatch latch (cleared by the caller): advertise again at once. */
    fun retry() = post {
        PhonePipe.clearVersionLatch()
        synchronized(cooldown) { cooldown.clear() }
        gatt.refreshAdvertising()
        publish()
    }

    /**
     * "Keep the link in the background" is off, the app has been hidden for
     * [BACKGROUND_GRACE_MS], and nothing needs the link: no relay stream is live and the console
     * holds no [PhonePipe.holdForeground]. Any thread.
     */
    fun backgroundIdle(): Boolean {
        if (stopped || store.linkBackground || PhonePipe.foregroundHeld) return false
        // Every start gets the full grace, also one from the resume notification while hidden.
        val hidden = minOf(PhonePipe.hiddenForMs(now()), now() - startedAt)
        return hidden >= BACKGROUND_GRACE_MS && engine.currentStats.liveStreams == 0
    }

    /** Forget: end the session and delete this phone's secret and destination. */
    fun forget() {
        // The session ends first, while it is quiet (see [stop]): no flag change can then queue a
        // LINK_STATE ahead of its RESET 14.
        engine.cancel()
        PhonePipe.clearConsoleLink(null)
        store.clear()
        config = null
        wipePsk()
    }

    private fun loadSecret() {
        secretVersion = store.secretVersion
        val secret = runCatching { store.secret() }.getOrNull()
        // The bytes the PSK comes from decide whether the phone may want the console: a device code's
        // 16 canonical symbols (B's PipeSecret.isCanonicalCode, as PipeStore records secret_is_code).
        secretIsCode = secret?.let { PipeSecret.isCanonicalCode(it) } == true
        val derived = secret?.let { s -> runCatching { PipeSecret.derivePsk(s) }.getOrNull().also { s.fill(0) } }
        secretUnreadable = derived == null && store.hasSecret()
        synchronized(pskLock) {
            psk?.fill(0)
            // Stop/Forget may have run during the PBKDF2: never leave a fresh key behind (R4).
            if (stopped) {
                derived?.fill(0)
                psk = null
                return
            }
            psk = derived
            keyEpoch++
        }
    }

    private fun loadConfig() {
        configVersion = store.configVersion
        config = store.config()
    }

    private fun hasPsk(): Boolean = synchronized(pskLock) { psk != null }

    private fun wipePsk() = synchronized(pskLock) {
        psk?.fill(0)
        psk = null
    }

    private fun onSessionEnd(end: PipeEnd) {
        // The cooldown is charged before the slot is freed, so advertising never resumes in between;
        // a failure against a key that has since been replaced charges nothing (the user fixed it).
        // A version mismatch never charges it (X2 v2 `p4_hello_v1`: no authentication cooldown); it
        // counts toward the latch, recorded first for the same reason: a latched end never
        // advertises again.
        val currentKey = synchronized(pskLock) { admittedEpoch == keyEpoch }
        if (end.kind == PipeEndKind.AUTH && currentKey) synchronized(cooldown) { cooldown.charge(now()) }
        if (PhonePipe.noteSessionEnd(end)) Log.w(TAG, "version mismatch ${PipeVersionLatch.LIMIT} times in a row: not advertising until Retry")
        gatt.sessionEnded(end)
        publish()
    }

    private fun onStage(st: String) {
        if (st == "ready") {
            store.lastAuthenticatedAt = System.currentTimeMillis()
            PhonePipe.noteReady()
        }
        publish()
    }

    /**
     * Publishes the admitted link for the app console on "ready" and clears it on every other
     * stage. A pre-ready stage clears only earlier sessions: clearing its own token would refuse
     * its own "ready". "idle" carries token 0 and clears whatever is left.
     */
    private fun consoleStage(token: Long, st: String) {
        when (st) {
            "ready" -> gatt.consoleLinkFor(token)?.let(PhonePipe::publishConsoleLink)
            "handshake", "secure" -> PhonePipe.clearConsoleLink(token - 1)
            else -> PhonePipe.clearConsoleLink(token.takeIf { it != 0L })
        }
    }

    private fun bluetoothOn(): Boolean = bluetooth?.adapter?.isEnabled == true

    private fun onAdapterState(state: Int) {
        when (state) {
            BluetoothAdapter.STATE_ON -> if (paused == null) {
                // Only an instance that outlived a stack restart whose OFF never reached us is stale
                // (open() would keep it and never advertise): drop that one first. After a seen OFF,
                // the tick may already have opened a fresh one: keep it ([AdapterCycle]).
                if (adapterCycle.onNeedsReset()) {
                    PhonePipe.clearConsoleLink(null)
                    gatt.close()
                }
                gatt.open()
            }
            // BLE_ON is reported as OFF: the first OFF (or TURNING_OFF) is final; callbacks may
            // never arrive after the stack cleans up, so the session ends here.
            BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                adapterCycle.off()
                PhonePipe.clearConsoleLink(null)
                gatt.close()
            }
        }
        publish()
    }

    private fun onVpnChanged() {
        val current = vpn.current()
        if (vpnNetwork != null && current != vpnNetwork) {
            // Lost, or replaced by a different network: sockets bound to the old one are invalid.
            // The authenticated pipe (and its console) stays READY; new OPENs get OPEN_ERR 5 until a
            // route returns (F5).
            engine.vpnLost()
        } else if (current != null) {
            // Same network, possibly new routes: a stream whose address left the tunnel ends.
            engine.recheckRoutes { vpn.routes(it) }
        }
        vpnNetwork = current
        refreshNetwork()
        publish()
    }

    /** Re-reads whether the network is usable for relay; a change of RELAY_ON goes out as LINK_STATE. */
    private fun refreshNetwork() {
        val usable = vpn.current() != null && PhonePipe.hasNetworkPermission(context)
        if (usable == networkUsable) return
        networkUsable = usable
        engine.flagsChanged()
    }

    /**
     * The engine's console handle, under its lock: publish it (unless this runtime has stopped) or
     * clear the one it published, never a newer runtime's.
     */
    private fun consolePublished(handle: ConsoleStreamHandle?) {
        if (handle != null) {
            if (stopped) return
            publishedConsole = handle
            PhonePipe.publishConsoleStream(handle)
        } else {
            publishedConsole?.let(PhonePipe::clearConsoleStream)
            publishedConsole = null
        }
    }

    private fun tick() {
        if (stopped) return
        val missing = PhonePipe.missingBlePrerequisite(context)
        if (missing != paused) {
            paused = missing
            if (missing != null) {
                PhonePipe.clearConsoleLink(null)
                gatt.close()
            } else if (bluetoothOn()) {
                gatt.open()
            }
        }
        if (missing == null) gatt.tick(bluetoothOn())
        // The Network permission can be withdrawn at runtime (GrapheneOS): RELAY_ON follows within a second.
        refreshNetwork()
        PhonePipe.refreshBattery(context)
        publish()
        if (backgroundIdle()) onBackgroundIdle()
    }

    private fun publish() {
        if (stopped) return
        val stats = engine.currentStats
        updateWakeLock(stats)
        val c = config
        val cooling = synchronized(cooldown) { cooldown.remainingMs(now()) }
        PhonePipe.update {
            it.copy(
                running = true,
                bluetoothOn = bluetooth?.adapter?.isEnabled,
                serverOpen = gatt.isOpen,
                advertising = gatt.isAdvertising,
                advertiseError = gatt.advertiseError ?: gatt.openError,
                configured = PhonePipe.Configured(c?.target?.display(), !secretUnreadable && (hasPsk() || store.hasSecret()), store.lastAuthenticatedAt)
                    .takeIf { v -> v.target != null || v.hasSecret },
                secretUnreadable = secretUnreadable,
                // The stored values, so a switch never flickers back while its reload is queued.
                relayEnabled = store.relayEnabled,
                linkBackground = store.linkBackground,
                versionMismatch = PhonePipe.versionLatched(),
                droppedCallbacks = gatt.droppedCallbacks,
                paused = paused,
                vpnAvailable = vpn.current() != null,
                networkPermission = PhonePipe.hasNetworkPermission(context),
                coolingDownSeconds = ((cooling + 999) / 1000).toInt(),
                stats = stats,
            )
        }
        onStateChanged()
    }

    /**
     * Partial wake lock from admission to READY (the handshake's deadlines must keep counting while
     * locked, R5) and while streams are live. The streams' timeout is a real cap: after it expires
     * it is taken again only if stream bytes moved meanwhile, so a stream left open without traffic
     * cannot keep the CPU awake indefinitely.
     */
    private fun updateWakeLock(stats: PipeStats) {
        // The handshake, and a teardown's last timers, are short and bounded (ENG-5).
        val handshake = stats.stage == "handshake" || stats.stage == "secure" || stats.stage == "ending"
        val streams = stats.liveStreams > 0
        if (!handshake && !streams) {
            releaseWakeLock()
            return
        }
        val bytes = stats.bytesUp + stats.bytesDown
        if (wakeLock?.isHeld == true && wakeForStreams == streams) return
        // An expired stream lock is taken again only for traffic or a newly opened stream.
        if (streams && !handshake && wakeLock != null && wakeLock?.isHeld != true && bytes == wakeBytes && stats.opened == wakeOpened) return
        releaseWakeLock()
        wakeBytes = bytes
        wakeOpened = stats.opened
        wakeForStreams = streams
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HardwareOne:pipe").apply {
            setReferenceCounted(false)
            acquire(if (streams) STREAM_WAKE_MS else HANDSHAKE_WAKE_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
    }

    private fun now(): Long = SystemClock.elapsedRealtime()

    /** Why this app's previous process ended (API 30+); no description, which may hold app text. */
    private fun lastExit(): org.json.JSONObject? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            am?.getHistoricalProcessExitReasons(context.packageName, 0, 1)?.firstOrNull()?.let { e ->
                org.json.JSONObject()
                    .put("reason", exitReasonName(e.reason))
                    .put("code", e.reason)
                    .put("importance", e.importance)
                    .put("at_wall_ms", e.timestamp)
            }
        }.getOrNull()
    }

    private fun exitReasonName(reason: Int): String = when (reason) {
        android.app.ApplicationExitInfo.REASON_CRASH -> "crash"
        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash_native"
        android.app.ApplicationExitInfo.REASON_ANR -> "anr"
        android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory"
        android.app.ApplicationExitInfo.REASON_SIGNALED -> "signaled"
        android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "exit_self"
        android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "user_requested"
        android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "user_stopped"
        android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "package_updated"
        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resource_usage"
        android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission_change"
        android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency_died"
        android.app.ApplicationExitInfo.REASON_FREEZER -> "freezer"
        android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization_failure"
        android.app.ApplicationExitInfo.REASON_OTHER -> "other"
        else -> "unknown"
    }

    private fun appVersion(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull() ?: "unknown"

    /** Coalesced before anything is queued, so a burst of stats changes costs one task. */
    private fun publishSoon() {
        if (!publishQueued.compareAndSet(false, true)) return
        post(PUBLISH_COALESCE_MS) { publishQueued.set(false); publish() }
    }

    companion object {
        private const val TAG = "PipeRuntime"
        /**
         * With "Keep the link in the background" off: how long after the app's last activity stopped
         * the link keeps running (returning within it is instant).
         */
        const val BACKGROUND_GRACE_MS = 5 * 60 * 1000L
        /** Safety net only; streams are bounded by the device's own 300 s chat limit. */
        private const val STREAM_WAKE_MS = 10 * 60 * 1000L
        /** Covers the 4.5 s handshake and the 3 s inner HELLO with margin. */
        private const val HANDSHAKE_WAKE_MS = 15_000L
        /** Bridges the gap until the stage- or stream-driven lock above takes over. */
        private const val KICK_WAKE_MS = 5_000L
        private const val PUBLISH_COALESCE_MS = 250L
    }
}
