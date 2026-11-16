package com.hardwareone.console.pipe

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import android.util.Log
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide view of the phone link (the BLE relay pipe) and the handle the UI uses to control
 * it. The [PhonePipeService] owns the running link and publishes here; screens only observe and
 * send intents. Secrets never travel in intents: the UI stores them through [PipeStore] and asks a
 * running link to reload. The destination appears only in [UiState.configured] for the pipe page
 * (never in the notification or logs).
 *
 * The link needs only the secret. Relay forwarding is a separate switch with an optional
 * destination; it also tracks whether the app is visible ("Keep the link in the background" off)
 * and the version-mismatch latch, which an automatic restart keeps and a process restart clears.
 *
 * Inner protocol v2 (firmware-009): the link may also carry the app console as a stream of its
 * own. [consoleStream] publishes it while it is open, and [setConsoleWanted] is the app's half of
 * the CONSOLE_WANTED flag the phone announces to the P4.
 */
object PhonePipe {
    /** What is stored. [target] is the display form of the approved destination, if any. */
    data class Configured(val target: String?, val hasSecret: Boolean, val lastAuthenticatedAt: Long) {
        /** The link can run: only the secret is needed (the destination is for relay forwarding). */
        val complete: Boolean get() = hasSecret
    }

    data class UiState(
        val running: Boolean = false,
        val bluetoothOn: Boolean? = null,
        val serverOpen: Boolean = false,
        val advertising: Boolean = false,
        val advertiseError: String? = null,
        val configured: Configured? = null,
        /** A Bluetooth prerequisite (Nearby devices) currently stops the BLE service; the pipe stays enabled. */
        val paused: String? = null,
        /** null = not tracking (service stopped). */
        val vpnAvailable: Boolean? = null,
        /** The GrapheneOS Network permission; without it every relay connection is refused. */
        val networkPermission: Boolean? = null,
        val coolingDownSeconds: Int = 0,
        val stats: PipeStats = PipeStats(),
        /** Why the pipe is not running when the user expected it to be. */
        val error: String? = null,
        /** Battery "Unrestricted" (ignoring battery optimisations); null = unknown. */
        val batteryUnrestricted: Boolean? = null,
        /** Battery "Restricted": Android stops the pipe in the background. */
        val backgroundRestricted: Boolean? = null,
        /** A passphrase is stored but cannot be read (e.g. its Keystore key is gone): enter it again. */
        val secretUnreadable: Boolean = false,
        /** GATT callbacks dropped because they reached a retired or replaced server instance. */
        val droppedCallbacks: Long = 0,
        /** The Relay forwarding switch (relay still needs a destination). */
        val relayEnabled: Boolean = false,
        /** "Keep the link in the background". */
        val linkBackground: Boolean = true,
        /** Three version-mismatch ends in a row: not advertising until Retry, Stop/Start or Forget. */
        val versionMismatch: Boolean = false,
    ) {
        val isConfigured: Boolean get() = configured?.complete == true
        /**
         * RELAY_ON as the phone announces it (phoneFlags bit 0): the switch is on, a destination is
         * stored and the network is usable (unknown counts as usable here).
         */
        val relayOn: Boolean get() = relayEnabled && configured?.target != null && vpnAvailable != false && networkPermission != false
        /** The P4's CONSOLE_OFFERED, from its HELLO or latest LINK_STATE; null outside a READY session. */
        val consoleOffered: Boolean? get() = stats.consoleOffered
        /** A v2 console stream is open on the link ([consoleStream] holds its handle). */
        val consoleStreamOpen: Boolean get() = stats.consoleOpen
    }

    /**
     * Every pipe store write, from the UI and the service, runs here: one owner, so a Forget and a
     * save never interleave inside the Keystore, and a Keystore failure becomes an error, not a crash.
     */
    private val storeIo = Executors.newSingleThreadExecutor { r -> Thread(r, "hw1-pipe-store").apply { isDaemon = true } }

    internal fun storeWrite(block: () -> Unit) {
        storeIo.execute {
            try {
                block()
            } catch (e: Exception) {
                Log.w("PhonePipe", "pipe store write failed: ${e.javaClass.simpleName}")
                update { it.copy(error = "Could not save the phone link settings on this phone. Try again.") }
            }
        }
    }

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    internal fun update(block: (UiState) -> UiState) = _state.update(block)

    /** The pipe's live link to HardwareOne, for the app console. In memory only; toString() carries no address. */
    class ConsoleLink internal constructor(val device: BluetoothDevice, val session: Long, val mtu: Int) {
        override fun toString(): String = "ConsoleLink(session=$session, mtu=$mtu)"
    }

    // Kept out of UiState, which is a data class: its toString() would carry the device.
    private val consoleLock = Any()
    private val consoleGate = LinkGate<ConsoleLink>()
    private val _consoleLink = MutableStateFlow<ConsoleLink?>(null)

    /**
     * Published synchronously when a pipe session reaches ready, and cleared synchronously on every
     * exit from it, before the pipe releases or retires that link.
     */
    val consoleLink: StateFlow<ConsoleLink?> = _consoleLink.asStateFlow()

    private val consoleRelease = AtomicReference<((ConsoleLink) -> Unit)?>(null)
    private val sessionTokens = AtomicLong()

    /**
     * BleManager registers a hook that closes its console client; called synchronously (any thread)
     * with the link that was cleared, whenever a published link is cleared. Must not block or call
     * pipe APIs. The newest registration wins.
     */
    fun registerConsoleRelease(hook: (ConsoleLink) -> Unit) {
        consoleRelease.set(hook)
    }

    /**
     * Unregisters [hook], and only it: an older BleManager released after a newer one registered
     * (an activity finishing while its replacement starts) must not remove the newer one's hook.
     */
    fun unregisterConsoleRelease(hook: (ConsoleLink) -> Unit) {
        consoleRelease.compareAndSet(hook, null)
    }

    /** From the pipe's "ready" report. Refused when this session was already cleared (a late report). */
    internal fun publishConsoleLink(link: ConsoleLink) {
        // A newer session's link supersedes an older one: that session is over, so it is released first.
        clearConsoleLink(link.session - 1)
        synchronized(consoleLock) {
            if (consoleGate.publish(link.session, link)) _consoleLink.value = consoleGate.current()?.second
        }
    }

    /**
     * Clears the published link for [session] (or an older one; null = whichever) and remembers it,
     * so a late "ready" for that session is refused. Idempotent. When a link was actually cleared,
     * the release hook runs on this thread, outside the lock, before this returns.
     */
    internal fun clearConsoleLink(session: Long?) {
        val cleared = synchronized(consoleLock) {
            val link = consoleGate.clear(session) ?: return
            _consoleLink.value = consoleGate.current()?.second
            link
        }
        val hook = consoleRelease.get() ?: return
        try {
            hook(cleared)
        } catch (e: Exception) {
            Log.w("PhonePipe", "console release failed: ${e.javaClass.simpleName}")
        }
    }

    /** Process-wide, monotonic session tokens (never 0), shared by every PipeGattServer instance. */
    internal fun nextSessionToken(): Long = sessionTokens.incrementAndGet()

    // ---- the v2 console stream (firmware-009 §5.2, §5.3) --------------------------------------

    private val _consoleStream = MutableStateFlow<ConsoleStreamHandle?>(null)

    /**
     * The live v2 console stream: set at the OPEN_OK of the P4's console OPEN (type 4), and cleared
     * synchronously when that stream closes (either side), is reset, or its session ends. In memory
     * only; the handle's toString carries no address. Its events reach the listener inline on the
     * pipe's engine thread.
     */
    val consoleStream: StateFlow<ConsoleStreamHandle?> = _consoleStream.asStateFlow()

    /** From the running link's engine, under its lock: publish only. */
    internal fun publishConsoleStream(handle: ConsoleStreamHandle) {
        _consoleStream.value = handle
    }

    /** Clears [handle] if it is still the published one (a newer stream is never cleared by an older end). */
    internal fun clearConsoleStream(handle: ConsoleStreamHandle) {
        _consoleStream.compareAndSet(handle, null)
    }

    private val consoleWanted = AtomicBoolean(false)
    private val flagsListener = AtomicReference<(() -> Unit)?>(null)

    /**
     * The app wants the console over the phone link: the facade's half of CONSOLE_WANTED (phoneFlags
     * bit 1). A change is offered to the running link at once and goes out as LINK_STATE (at most one
     * per second); the phone announces 1 only while its stored secret is also a valid device code,
     * and while it is 0 every console OPEN is refused with 16. Any thread; never blocks.
     */
    fun setConsoleWanted(wanted: Boolean) {
        if (consoleWanted.getAndSet(wanted) == wanted) return
        runCatching { flagsListener.get()?.invoke() }
    }

    /** What the app last asked for through [setConsoleWanted]. */
    internal val consoleWantedByApp: Boolean get() = consoleWanted.get()

    /** The running link registers how a flag change reaches its engine; the newest registration wins. */
    internal fun registerFlagsListener(listener: () -> Unit) {
        flagsListener.set(listener)
    }

    /** Unregisters [listener], and only it (a runtime stopping after its replacement started keeps the new one). */
    internal fun unregisterFlagsListener(listener: () -> Unit) {
        flagsListener.compareAndSet(listener, null)
    }

    // ---- version-mismatch latch (firmware-009 §5.4) ------------------------------------------

    /** In memory only: an automatic restart of the service keeps it, an app process restart clears it. */
    private val versionLatch = PipeVersionLatch()

    internal fun versionLatched(): Boolean = synchronized(versionLatch) { versionLatch.latched }

    /** A finished session; true = this end latched the streak. */
    internal fun noteSessionEnd(end: PipeEnd): Boolean = synchronized(versionLatch) { versionLatch.onEnd(end) }

    /** A session reached READY. */
    internal fun noteReady() = synchronized(versionLatch) { versionLatch.onReady() }

    /** Retry, Stop/Start or Forget. */
    internal fun clearVersionLatch() {
        synchronized(versionLatch) { versionLatch.clear() }
        update { it.copy(versionMismatch = false) }
    }

    // ---- app visibility, for "Keep the link in the background" off ---------------------------

    /** Activity callbacks on the main thread; the runtime reads [visible] and [hiddenSince]. */
    private object Visibility : Application.ActivityLifecycleCallbacks {
        private val started: MutableSet<Activity> = Collections.newSetFromMap(WeakHashMap())
        @Volatile var visible = false
            private set
        /** When the last activity stopped (elapsedRealtime); 0 = not yet known. */
        val hiddenSince = AtomicLong()

        fun shown(activity: Activity) {
            started += activity
            visible = true
        }

        private fun gone(activity: Activity) {
            if (started.remove(activity) && started.isEmpty()) {
                visible = false
                hiddenSince.set(SystemClock.elapsedRealtime())
            }
        }

        override fun onActivityStarted(activity: Activity) = shown(activity)
        // Also covers the activity that registered these callbacks from its own onResume.
        override fun onActivityResumed(activity: Activity) = shown(activity)
        override fun onActivityStopped(activity: Activity) = gone(activity)
        override fun onActivityDestroyed(activity: Activity) = gone(activity)
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    }

    private val tracking = AtomicBoolean(false)

    /** Starts the visibility tracking once per process, from an activity's [load]. Main thread. */
    private fun trackVisibility(context: Context) {
        val app = context.applicationContext as? Application ?: return
        if (!tracking.compareAndSet(false, true)) return
        app.registerActivityLifecycleCallbacks(Visibility)
        // Registered from inside a started activity (its onResume or first frame): its onStart is past.
        (context as? Activity)?.let(Visibility::shown)
    }

    /**
     * How long no activity of this app has been started, on [now] (elapsedRealtime); 0 while one
     * is. A process where no activity was ever seen counts from the first call.
     */
    internal fun hiddenForMs(now: Long): Long {
        if (Visibility.visible) return 0
        Visibility.hiddenSince.compareAndSet(0L, now)
        return (now - Visibility.hiddenSince.get()).coerceAtLeast(0)
    }

    private val foregroundHolds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Keeps the link up while the app is hidden even with "Keep the link in the background" off,
     * for work that must not lose the link mid-way (an OTA over the console). [reason] is a
     * short fixed tag; holds are per reason and in memory only. Release with [releaseForeground].
     */
    fun holdForeground(reason: String) {
        foregroundHolds += reason
    }

    fun releaseForeground(reason: String) {
        foregroundHolds -= reason
    }

    internal val foregroundHeld: Boolean get() = foregroundHolds.isNotEmpty()

    /**
     * Refreshes what is stored while the service is not running (fresh process, after a reboot), and
     * restarts a link the user left enabled (FW-1: opening the app needs no Start tap; with "Keep
     * the link in the background" off this is how it comes back). Keystore work happens off the
     * main thread. Call it from a visible activity (its onResume): that also marks the app visible.
     */
    fun load(context: Context) {
        trackVisibility(context)
        val app = context.applicationContext
        refreshBattery(app)
        if (state.value.running) return
        storeIo.execute {
            val store = PipeStore(app)
            val view = runCatching { configuredView(store) }.getOrNull()
            val unreadable = view?.hasSecret == false && store.hasSecret()
            val relay = store.relayEnabled
            val background = store.linkBackground
            update {
                if (it.running) it else it.copy(
                    configured = view, secretUnreadable = unreadable, relayEnabled = relay, linkBackground = background,
                    versionMismatch = versionLatched(),
                )
            }
            if (store.enabled && view?.complete == true && missingBlePrerequisite(app) == null) {
                // BOOT, not START: the service re-checks `enabled`, so a racing STOP is never undone.
                startForeground(app, Intent(app, PhonePipeService::class.java).setAction(PhonePipeService.ACTION_BOOT))
            }
        }
    }

    /** What is stored; a secret counts only if it can still be read. Keystore work: not on the main thread. */
    internal fun configuredView(store: PipeStore): Configured? {
        val target = store.config()?.target?.display()
        val hasSecret = store.secret()?.let { it.fill(0); true } ?: false
        if (target == null && !hasSecret) return null
        return Configured(target, hasSecret, store.lastAuthenticatedAt)
    }

    fun refreshBattery(context: Context) {
        val power = context.getSystemService(PowerManager::class.java)
        val unrestricted = runCatching { power?.isIgnoringBatteryOptimizations(context.packageName) }.getOrNull()
        val restricted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted }.getOrNull()
        } else {
            null
        }
        update { it.copy(batteryUnrestricted = unrestricted, backgroundRestricted = restricted) }
    }

    /** The Nearby devices permission, without which Android refuses the GATT server and advertising. */
    fun missingBlePrerequisite(context: Context): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val missing = listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
                .filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
            if (missing.isNotEmpty()) return "allow the Nearby devices permission"
        }
        return null
    }

    /**
     * GrapheneOS exposes INTERNET as a per-app "Network" toggle and leaves it OFF for an app that
     * gains the permission in an update. The BLE pipe still works; every relay connection is refused.
     */
    fun hasNetworkPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.INTERNET) == PackageManager.PERMISSION_GRANTED

    fun start(context: Context) {
        missingBlePrerequisite(context)?.let { problem ->
            update { it.copy(error = "To start the phone link, ${problem}.") }
            return
        }
        if (!state.value.isConfigured) {
            update { it.copy(error = "Set the phone link passphrase first.") }
            return
        }
        // A user Start clears the version-mismatch streak (the service clears it again on START).
        clearVersionLatch()
        startForeground(context, Intent(context, PhonePipeService::class.java).setAction(PhonePipeService.ACTION_START))
    }

    /** Stop phone link: ends the session and the service, and disables it until Start. */
    fun stop(context: Context) {
        // Cleared here first, so a [load] racing the service's own STOP never restarts it.
        PipeStore(context).enabled = false
        clearVersionLatch()
        PhonePipeService.cancelResumeNotification(context)
        if (state.value.running) runCatching { context.startService(Intent(context, PhonePipeService::class.java).setAction(PhonePipeService.ACTION_STOP)) }
    }

    /**
     * Retry after the version-mismatch latch: clears it and advertises again (the cooldown too),
     * or starts the link if it is not running.
     */
    fun retry(context: Context) {
        clearVersionLatch()
        if (state.value.running) {
            runCatching { context.startService(Intent(context, PhonePipeService::class.java).setAction(PhonePipeService.ACTION_RETRY)) }
        } else {
            start(context)
        }
    }

    /**
     * The Relay forwarding switch. Off ends live relay streams and refuses new ones; the link and
     * the session stay up. On admits again (when a destination is stored).
     */
    fun setRelayEnabled(context: Context, on: Boolean) {
        val app = context.applicationContext
        storeWrite {
            PipeStore(app).relayEnabled = on
            update { it.copy(relayEnabled = on) }
            reload(app)
        }
    }

    /** "Keep the link in the background"; a running link picks it up within a second. */
    fun setLinkBackground(context: Context, on: Boolean) {
        val app = context.applicationContext
        storeWrite {
            PipeStore(app).linkBackground = on
            update { it.copy(linkBackground = on) }
        }
    }

    /**
     * Stores a new secret ([normalized] from [PipeSecret.normalize]; wiped here). A running pipe
     * treats it as an authority change: its session ends and the new PSK is derived before it
     * advertises again.
     */
    fun saveSecret(context: Context, normalized: ByteArray) {
        val app = context.applicationContext
        val copy = normalized.copyOf()
        normalized.fill(0)
        storeWrite {
            val store = PipeStore(app)
            try {
                store.saveSecret(copy)
            } finally {
                copy.fill(0)
            }
            update { it.copy(error = null, configured = configuredView(store), secretUnreadable = false) }
            reload(app)
        }
    }

    /** Replaces the approved destination. A running link keeps its channel and ends streams to the old one. */
    fun saveTarget(context: Context, url: String) {
        val app = context.applicationContext
        storeWrite {
            val target = try {
                PipeTarget.parseUrl(url.trim())
            } catch (e: PipeTarget.Invalid) {
                update { it.copy(error = e.reason) }
                return@storeWrite
            }
            val store = PipeStore(app)
            // The same destination again changes nothing (no stream is ended for it).
            if (store.config()?.target != target) {
                store.saveConfig(PipeConfig(target))
                reload(app)
            }
            update { it.copy(error = null, configured = configuredView(store)) }
        }
    }

    /**
     * Remove destination: deletes only the destination on this phone. The link stays up; live
     * relay streams end (as for a destination change) and relay OPENs are refused until a new one.
     */
    fun removeTarget(context: Context) {
        val app = context.applicationContext
        storeWrite {
            val store = PipeStore(app)
            store.clearConfig()
            reload(app)
            update { it.copy(error = null, configured = configuredView(store)) }
        }
    }

    /**
     * Forget this P4: deletes the secret and destination on this phone and stops the link (also
     * clearing the version-mismatch streak). Nothing on the P4 changes.
     */
    fun forget(context: Context) {
        clearVersionLatch()
        PhonePipeService.cancelResumeNotification(context)
        if (state.value.running) {
            runCatching { context.startService(Intent(context, PhonePipeService::class.java).setAction(PhonePipeService.ACTION_FORGET)) }
        } else {
            val app = context.applicationContext
            storeWrite {
                val store = PipeStore(app)
                store.enabled = false
                store.clear()
                update { it.copy(configured = null, error = null, secretUnreadable = false) }
            }
        }
    }

    private fun reload(context: Context) {
        if (state.value.running) runCatching { context.startService(Intent(context, PhonePipeService::class.java).setAction(PhonePipeService.ACTION_RELOAD)) }
    }

    private fun startForeground(context: Context, intent: Intent) {
        runCatching { ContextCompat.startForegroundService(context, intent) }
            .onFailure { update { it.copy(error = "Android did not allow the phone link to start. Open the app and try again.") } }
    }

    /**
     * The status line for the Settings card and the pipe page: "Phone link · Ready · relay off",
     * "… · relay on", "… · N streams". A stopped link's error is shown as it is. Contains no
     * endpoint or address.
     */
    fun summary(s: UiState): String = s.error?.takeIf { !s.running } ?: "Phone link · ${status(s)}"

    /** [summary] without its "Phone link · " prefix: the ongoing notification, titled "Phone link", shows this. */
    fun status(s: UiState): String {
        val st = s.stats
        return when {
            !s.running -> s.error ?: if (!s.isConfigured) "Off · not set up" else "Off"
            s.secretUnreadable -> "Enter the phone link passphrase again (the stored one cannot be read)"
            s.versionMismatch -> "Firmware does not match this app"
            s.paused != null -> "Paused · ${s.paused}"
            s.bluetoothOn == false -> "Paused · Bluetooth off"
            !s.isConfigured -> "Not set up"
            st.stage == "ready" -> {
                // Local readiness until the P4 shows progress with its first OPEN (FW-3).
                val base = if (st.opens == 0) "Ready (phone side)" else "Ready"
                "$base · ${relayStatus(s)}"
            }
            st.stage == "secure" -> "Secure channel up"
            st.stage == "handshake" -> "Authenticating"
            s.coolingDownSeconds > 0 -> "${cooldownReason(s)} · retry in ${s.coolingDownSeconds} s"
            s.advertising -> "Waiting for HardwareOne"
            else -> s.advertiseError ?: "Starting…"
        }
    }

    /**
     * Why the 30 s cooldown is running. Only an authentication end against the current key charges
     * it (R14): a version-mismatch end never does (X2 v2 `p4_hello_v1`). It counts toward the
     * 3-strike latch instead, whose own line is "Firmware does not match this app" ([status]).
     */
    @Suppress("UNUSED_PARAMETER")
    fun cooldownReason(s: UiState): String = "Authentication failed or timed out"

    private fun relayStatus(s: UiState): String {
        val live = s.stats.liveStreams
        return when {
            live > 0 -> "$live stream${if (live == 1) "" else "s"}"
            !s.relayEnabled -> "relay off"
            s.configured?.target == null -> "relay on · no destination"
            s.vpnAvailable == false || s.networkPermission == false -> "relay on · network unavailable"
            else -> "relay on"
        }
    }

    /** The state left behind when the service stops, keeping what is stored and the settings. */
    internal fun stoppedState(s: UiState, clearConfigured: Boolean, error: String? = null) = UiState(
        configured = if (clearConfigured) null else s.configured,
        batteryUnrestricted = s.batteryUnrestricted,
        backgroundRestricted = s.backgroundRestricted,
        relayEnabled = s.relayEnabled,
        linkBackground = s.linkBackground,
        versionMismatch = versionLatched(),
        error = error,
    )
}
