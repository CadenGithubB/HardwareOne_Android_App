package com.hardwareone.console.pipe

import android.content.Context
import com.hardwareone.console.security.SecretBox

/**
 * Persistence for the phone link (R11/R12): the dedicated pipe secret and the optional relay
 * destination, each encrypted under its own non-exportable Keystore key, plus plain flags. No P4
 * address or P4 enrollment marker is kept: proving the secret is the authority, and nothing the
 * phone stores says the P4 committed anything. The link needs only the secret; the destination and
 * [relayEnabled] decide relay forwarding alone.
 *
 * The keys need no unlocked device or user authentication, so a restart while the phone is locked
 * (after its first unlock) can still read them: deliberate, for unattended recovery (FW-1).
 */
class PipeStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val secretBox = SecretBox(appContext, alias = "hw_pipe_key", prefsName = "hw_pipe_key")
    private val configBox = SecretBox(appContext, alias = "hw_pipe_config", prefsName = "hw_pipe_config")
    /** The bonded design's record (address + destination); only its destination is migrated. */
    private val legacyBox = SecretBox(appContext, alias = "hw_pipe_enrollment", prefsName = "hw_pipe_secret")

    /** The user wants the phone link running (survives process death, reboot and updates). */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    /**
     * Relay forwarding: while off (or with no destination stored) every relay OPEN is refused
     * and the link stays up. Forget leaves the switch as it is.
     */
    var relayEnabled: Boolean
        get() {
            applyDefaults()
            return prefs.getBoolean(KEY_RELAY_ENABLED, false)
        }
        set(value) {
            applyDefaults()
            prefs.edit().putBoolean(KEY_RELAY_ENABLED, value).apply()
        }

    /**
     * "Keep the link in the background" (default on): on, the link runs while [enabled], also
     * after a reboot or an update; off, it runs while the app is visible and stops after a grace.
     */
    var linkBackground: Boolean
        get() {
            applyDefaults()
            return prefs.getBoolean(KEY_LINK_BACKGROUND, true)
        }
        set(value) {
            applyDefaults()
            prefs.edit().putBoolean(KEY_LINK_BACKGROUND, value).apply()
        }

    /** Wall-clock time of the last authenticated pipe (HELLO_ACK completed locally); 0 = never. */
    var lastAuthenticatedAt: Long
        get() = prefs.getLong(KEY_LAST_AUTH, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_AUTH, value).apply()

    /** Changes whenever the secret is replaced or cleared: a running pipe compares it on reload. */
    val secretVersion: Long get() = prefs.getLong(KEY_SECRET_VERSION, 0L)
    /** Changes whenever the destination is replaced or cleared. */
    val configVersion: Long get() = prefs.getLong(KEY_CONFIG_VERSION, 0L)

    /** The approved destination, migrating a bonded-design record once. */
    fun config(): PipeConfig? {
        configBox.get()?.let { return PipeConfig.fromJson(it) }
        if (!legacyBox.hasCiphertext()) return null
        val migrated = legacyBox.get()?.let { PipeConfig.fromLegacyEnrollment(it) }
        legacyBox.clear()
        migrated?.let { saveConfig(it) }
        return migrated
    }

    fun saveConfig(config: PipeConfig) {
        configBox.put(config.toJson())
        bump(KEY_CONFIG_VERSION)
    }

    /** The normalised secret bytes ([PipeSecret.normalize]); the caller wipes them. */
    fun secret(): ByteArray? = secretBox.getBytes()

    fun hasSecret(): Boolean = secretBox.hasCiphertext()

    /**
     * The stored secret is a pairing code (`secret_is_code`): its bytes are a valid code's 16
     * canonical symbols ([PipeSecret.isCanonicalCode]), as [PipeSecret.normalize] stores any entry
     * that parses as a code. Only then may the phone want the console; the P4 offers it by its own
     * device-made mark. False with no secret, and for every secret stored before codes existed
     * (their class rules required a lowercase letter, which no canonical code has).
     */
    val secretIsCode: Boolean get() = prefs.getBoolean(KEY_SECRET_IS_CODE, false)

    fun saveSecret(normalized: ByteArray) {
        secretBox.putBytes(normalized)
        // Before the version moves: a reader that sees the new version sees the new kind.
        prefs.edit().putBoolean(KEY_SECRET_IS_CODE, PipeSecret.isCanonicalCode(normalized)).apply()
        bump(KEY_SECRET_VERSION)
    }

    /** Remove destination: the destination only (the secret, the link and the relay switch stay). */
    fun clearConfig() {
        configBox.clear()
        legacyBox.clear()
        bump(KEY_CONFIG_VERSION)
    }

    /** Forget: the secret, the destination and the last-authenticated time (Android state only). */
    fun clear() {
        secretBox.clear()
        configBox.clear()
        legacyBox.clear()
        prefs.edit().remove(KEY_LAST_AUTH).remove(KEY_SECRET_IS_CODE).apply()
        bump(KEY_SECRET_VERSION)
        bump(KEY_CONFIG_VERSION)
    }

    private fun bump(key: String) {
        prefs.edit().putLong(key, prefs.getLong(key, 0L) + 1).apply()
    }

    /**
     * Upgrade defaults, persisted once (the first read after the update that added them): relay
     * forwarding is on exactly when a destination is stored, as every 2.7.x pipe relayed, and the
     * link keeps running in the background, as before. A value already stored is never replaced.
     */
    private fun applyDefaults() {
        if (prefs.getInt(KEY_DEFAULTS, 0) >= DEFAULTS_VERSION) return
        val destination = configBox.hasCiphertext() || legacyBox.hasCiphertext()
        val edit = prefs.edit()
        if (!prefs.contains(KEY_RELAY_ENABLED)) edit.putBoolean(KEY_RELAY_ENABLED, destination)
        if (!prefs.contains(KEY_LINK_BACKGROUND)) edit.putBoolean(KEY_LINK_BACKGROUND, true)
        edit.putInt(KEY_DEFAULTS, DEFAULTS_VERSION).apply()
    }

    private companion object {
        const val PREFS = "hw_pipe_prefs"
        const val KEY_ENABLED = "enabled"
        const val KEY_LAST_AUTH = "last_auth_at"
        const val KEY_SECRET_VERSION = "secret_version"
        const val KEY_SECRET_IS_CODE = "secret_is_code"
        const val KEY_CONFIG_VERSION = "config_version"
        const val KEY_RELAY_ENABLED = "relay_enabled"
        const val KEY_LINK_BACKGROUND = "link_background"
        const val KEY_DEFAULTS = "defaults_version"
        const val DEFAULTS_VERSION = 1
    }
}
