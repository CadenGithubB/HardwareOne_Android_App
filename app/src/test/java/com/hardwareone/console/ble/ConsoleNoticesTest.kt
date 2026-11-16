package com.hardwareone.console.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The device's console notices, byte for byte as the firmware sends them
 * (`components/hardwareone/Bluetooth.cpp`). The load-bearing rule is position: a notice must start
 * the line, so console output that only mentions one (mirrored or echoed) changes nothing.
 */
class ConsoleNoticesTest {

    @Test
    fun lockoutCarriesTheRetrySeconds() {
        assertEquals(
            ConsoleNotice.LockedOut(30),
            ConsoleNotices.parse("[ble] Login locked out. Retry in 30 seconds."),
        )
        assertEquals(ConsoleNotice.LockedOut(1), ConsoleNotices.parse("[ble] Login locked out. Retry in 1 seconds."))
        assertEquals(ConsoleNotice.LockedOut(1), ConsoleNotices.parse("[ble] Login locked out. Retry in 1 second."))
        assertEquals(ConsoleNotice.LockedOut(900), ConsoleNotices.parse("[ble] Login locked out. Retry in 900 seconds"))
    }

    @Test
    fun lockoutWithoutOrBeyondANumberStillParses() {
        assertEquals(ConsoleNotice.LockedOut(0), ConsoleNotices.parse("[ble] Login locked out."))
        assertEquals(
            ConsoleNotice.LockedOut(Int.MAX_VALUE),
            ConsoleNotices.parse("[ble] Login locked out. Retry in 99999999999999999999 seconds."),
        )
    }

    @Test
    fun sessionExpiryCarriesTheUser() {
        assertEquals(
            ConsoleNotice.SessionExpired("alice"),
            ConsoleNotices.parse("[ble] Session expired for user 'alice'"),
        )
        // A name may itself contain a quote; the outer pair delimits it.
        assertEquals(
            ConsoleNotice.SessionExpired("o'neil"),
            ConsoleNotices.parse("[ble] Session expired for user 'o'neil'"),
        )
        assertEquals(
            ConsoleNotice.SessionExpired("bob"),
            ConsoleNotices.parse("[ble] Session expired for user 'bob'. \r"),
        )
    }

    @Test
    fun sessionExpiryWithoutANameHasANullUser() {
        assertEquals(ConsoleNotice.SessionExpired(null), ConsoleNotices.parse("[ble] Session expired for user ''"))
        assertEquals(ConsoleNotice.SessionExpired(null), ConsoleNotices.parse("[ble] Session expired for user"))
    }

    @Test
    fun fixedNoticesMatchTheFirmwareText() {
        assertEquals(
            ConsoleNotice.SecureRequired,
            ConsoleNotices.parse("Secure channel required — connect with the encrypted app."),
        )
        assertEquals(
            ConsoleNotice.ConsoleSessionEnded,
            ConsoleNotices.parse(SESSION_ENDED),
        )
        assertEquals(ConsoleNotice.LoggedOut, ConsoleNotices.parse("[ble] Logged out."))
        assertEquals(
            ConsoleNotice.AuthRequired,
            ConsoleNotices.parse("Authentication required. Use: login <username> <password>"),
        )
        assertEquals(ConsoleNotice.AuthFailed, ConsoleNotices.parse("[ble] Authentication failed."))
    }

    @Test
    fun trailingPeriodAndWhitespaceAreTolerated() {
        assertEquals(ConsoleNotice.LoggedOut, ConsoleNotices.parse("[ble] Logged out"))
        assertEquals(ConsoleNotice.LoggedOut, ConsoleNotices.parse("[ble] Logged out.\r\n"))
        assertEquals(ConsoleNotice.AuthFailed, ConsoleNotices.parse("[ble] Authentication failed  "))
        assertEquals(
            ConsoleNotice.SecureRequired,
            ConsoleNotices.parse("Secure channel required — connect with the encrypted app"),
        )
        assertEquals(
            ConsoleNotice.ConsoleSessionEnded,
            ConsoleNotices.parse("$SESSION_ENDED.\n"),
        )
        assertEquals(
            ConsoleNotice.AuthRequired,
            ConsoleNotices.parse("Authentication required. Use: login <username> <password>."),
        )
    }

    @Test
    fun mirroredOrEchoedLinesAreNotNotices() {
        listOf(
            "[CMD] logout -> [ble] Logged out.",
            "[serial] Login locked out. Retry in 30 seconds.",
            "Serial - Authentication required. Use: login <username> <password>",
            "Error: Authentication required.",
            "web: Secure channel required — connect with the encrypted app.",
            "[audit] $SESSION_ENDED",
            "note: [ble] Session expired for user 'alice'",
            " [ble] Logged out.",
            "\t[ble] Authentication failed.",
        ).forEach { assertNull(it, ConsoleNotices.parse(it)) }
    }

    @Test
    fun otherRepliesAreNotNotices() {
        listOf(
            "",
            "   ",
            "[ble] Login successful. User: alice (admin)",
            "Logged out from ble",
            "[ble] Logged out. Bye",
            "[ble] Authentication failed. Try again",
            "Authentication required",
            "[ble] Login locked outside",
            "[ble] Session expired for users 'alice'",
            "App console session ended",
            "Secure channel required",
            "{\"ok\":false,\"error\":\"Login locked out. Retry in 30 seconds.\"}",
        ).forEach { assertNull(it, ConsoleNotices.parse(it)) }
    }

    /**
     * firmware-009 §6.2 #9 changed the `bledisconnect` reply; old firmware is not supported, so the
     * old text (which 2.7.x pinned) is ordinary reply text now, and so are near misses of the new one.
     */
    @Test
    fun onlyTheNewSessionEndedTextIsTheNotice() {
        listOf(
            "App console session ended; the relay pipe keeps the phone link",
            "App console session ended; the relay pipe keeps the phone link.",
            "App console session ended; the phone link stays",
            "App console session ended; the phone link stays and the console starts a new session",
            "$SESSION_ENDED; bye",
        ).forEach { assertNull(it, ConsoleNotices.parse(it)) }
        assertEquals(ConsoleNotice.ConsoleSessionEnded, ConsoleNotices.parse("$SESSION_ENDED  \r"))
    }

    /** de03 as CmdStatusCallbacks writes it: "unavailable" means the console is off on the device. */
    @Test
    fun statusReadTellsConsoleOff() {
        assertTrue(ConsoleNotices.consoleOff("{\"state\":\"unavailable\"}"))
        assertTrue(ConsoleNotices.consoleOff("{ \"state\" : \"unavailable\" }"))
        assertFalse(ConsoleNotices.consoleOff("{\"state\":\"connected\",\"uptime\":12,\"rx\":3,\"tx\":4}"))
        assertFalse(ConsoleNotices.consoleOff("{\"error\":\"unavailable\"}"))
        assertFalse(ConsoleNotices.consoleOff(""))
    }

    private companion object {
        /** `bledisconnect`'s reply as firmware-009 §6.2 #9 gives it. */
        const val SESSION_ENDED =
            "App console session ended; the phone link stays and the console starts a new signed-out session"
    }
}
