package com.hardwareone.console.ble

/**
 * A fixed notice the device sends on the console reply lane, recognised by [ConsoleNotices.parse].
 * The texts are the firmware's own (`components/hardwareone/Bluetooth.cpp`).
 */
sealed interface ConsoleNotice {
    /** `[ble] Login locked out. Retry in N seconds.` Logins are refused for [seconds] (0 = not stated). */
    data class LockedOut(val seconds: Int) : ConsoleNotice

    /**
     * `[ble] Session expired for user '<u>'` (no trailing period). The idle timeout logged [user]
     * out; the secure channel stays up, so only a new login is needed. Null when the name is absent.
     */
    data class SessionExpired(val user: String?) : ConsoleNotice

    /**
     * `Secure channel required — connect with the encrypted app.` The device refused a write that
     * was not a Secure Channel frame. On an established session over the phone link it means the
     * device's console session is gone.
     */
    data object SecureRequired : ConsoleNotice

    /**
     * `App console session ended; the phone link stays and the console starts a new signed-out
     * session` (`bledisconnect`, firmware-009 §6.2 #9). The session that ends this way on the phone
     * link's console stream is not this one (that one shows up as CLOSE 2); on the design-A attach
     * it ends the device's console session under the live link.
     */
    data object ConsoleSessionEnded : ConsoleNotice

    /** `[ble] Logged out.` */
    data object LoggedOut : ConsoleNotice

    /** `Authentication required. Use: login <username> <password>` (a command sent before login). */
    data object AuthRequired : ConsoleNotice

    /** `[ble] Authentication failed.` (a wrong login). The device keeps any login it already had. */
    data object AuthFailed : ConsoleNotice
}

/**
 * Recognises [ConsoleNotice]s in single reply lines. Pure, so it is unit-tested without a BLE stack.
 *
 * Strict about position: a notice must START the line, with no leading whitespace. Console output
 * that merely contains one (a mirrored `[serial] …` line, an audit echo, a file listing) is not a
 * notice. Fixed texts must match in full; the two with variable parts match on their prefix. A
 * trailing period and trailing whitespace are tolerated throughout.
 */
object ConsoleNotices {
    private const val LOCKED_OUT = "[ble] Login locked out"
    private const val SESSION_EXPIRED = "[ble] Session expired for user"
    private const val SECURE_REQUIRED = "Secure channel required — connect with the encrypted app."
    private const val SESSION_ENDED =
        "App console session ended; the phone link stays and the console starts a new signed-out session"
    private const val LOGGED_OUT = "[ble] Logged out."
    private const val AUTH_REQUIRED = "Authentication required. Use: login <username> <password>"
    private const val AUTH_FAILED = "[ble] Authentication failed."

    private val RETRY_SECONDS = Regex("""Retry in (\d+) seconds?""")
    private val STATUS_UNAVAILABLE = Regex(""""state"\s*:\s*"unavailable"""")

    /**
     * True when a read of the console's STATUS characteristic (de03) says the console is off on the
     * device: `{"state":"unavailable"}` (`bleconsole off`, or no `blesecret`, on the phone link).
     */
    fun consoleOff(status: String): Boolean = STATUS_UNAVAILABLE.containsMatchIn(status)

    /** The notice that [line] carries, or null for any other reply text. */
    fun parse(line: String): ConsoleNotice? {
        val s = line.trimEnd()
        if (s.isEmpty()) return null
        val n = normalise(s)
        return when {
            startsWithNotice(s, LOCKED_OUT) -> ConsoleNotice.LockedOut(lockoutSeconds(s))
            startsWithNotice(s, SESSION_EXPIRED) -> ConsoleNotice.SessionExpired(expiredUser(s))
            n == normalise(SECURE_REQUIRED) -> ConsoleNotice.SecureRequired
            n == normalise(SESSION_ENDED) -> ConsoleNotice.ConsoleSessionEnded
            n == normalise(LOGGED_OUT) -> ConsoleNotice.LoggedOut
            n == normalise(AUTH_REQUIRED) -> ConsoleNotice.AuthRequired
            n == normalise(AUTH_FAILED) -> ConsoleNotice.AuthFailed
            else -> null
        }
    }

    private fun normalise(s: String): String = s.trimEnd().trimEnd('.').trimEnd()

    /** [s] starts with [prefix] as whole words: what follows is nothing, a period or whitespace. */
    private fun startsWithNotice(s: String, prefix: String): Boolean {
        if (!s.startsWith(prefix)) return false
        val next = s.getOrNull(prefix.length) ?: return true
        return next == '.' || next.isWhitespace()
    }

    /** N from "Retry in N seconds", clamped to Int; 0 when the line does not state it. */
    private fun lockoutSeconds(s: String): Int {
        val digits = RETRY_SECONDS.find(s, LOCKED_OUT.length)?.groupValues?.get(1) ?: return 0
        return (digits.toLongOrNull() ?: Long.MAX_VALUE).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /** The name between the outer quotes after the prefix (it may itself contain a quote). */
    private fun expiredUser(s: String): String? {
        val rest = normalise(s.substring(SESSION_EXPIRED.length)).trim()
        val name = if (rest.length >= 2 && rest.first() == '\'' && rest.last() == '\'') {
            rest.substring(1, rest.length - 1)
        } else {
            rest
        }
        return name.takeIf { it.isNotBlank() }
    }
}
