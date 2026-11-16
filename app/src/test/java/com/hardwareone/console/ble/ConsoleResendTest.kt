package com.hardwareone.console.ble

import com.hardwareone.console.ble.ConsoleResend.Claim
import com.hardwareone.console.ble.ConsoleResend.Decision
import com.hardwareone.console.ble.ConsoleResend.Note
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The attach path's resend after a renewed console session. The load-bearing rules: only a command
 * that was the last DATA frame is known not to have run; only a typed, credential-free one, alone
 * since the last reply, is sent again; and only for the account that sent it.
 */
class ConsoleResendTest {

    private val now = 1_000_000L

    private fun note(
        command: String? = "status",
        user: String? = "alice",
        seq: Long = 7L,
        count: Int = 1,
        sentAt: Long = now - 1_000L,
    ) = Note(command, user, seq, count, sentAt)

    @Test
    fun theLastDataFrameAloneIsSentAgainForItsAccount() {
        assertEquals(Decision(Claim.DID_NOT_RUN, "status", "alice"), ConsoleResend.decide(note(), 7L, now))
    }

    @Test
    fun nothingUnansweredMakesNoClaim() {
        assertEquals(Decision(Claim.NONE), ConsoleResend.decide(null, 7L, now))
        assertEquals(Decision(Claim.NONE), ConsoleResend.decide(note(count = 0), 7L, now))
    }

    @Test
    fun aFrameSentAfterItMeansItMayHaveRun() {
        // `camerasave` ran under the old session, its reply was dropped, and the next page poll
        // (a capture) drew the REJECT: sending it again would take a second photo.
        assertEquals(Decision(Claim.MAY_HAVE_RUN), ConsoleResend.decide(note(command = "camerasave", seq = 7L), 8L, now))
        // Noted but never written.
        assertEquals(Decision(Claim.MAY_HAVE_RUN), ConsoleResend.decide(note(seq = 0L), 0L, now))
    }

    @Test
    fun severalUnansweredCommandsAreNotSplit() {
        // startLiveTrack's four commands back to back: resending only the tail would start logging
        // with the wrong format and no GPS.
        assertEquals(Decision(Claim.MAY_HAVE_RUN), ConsoleResend.decide(note(count = 4), 7L, now))
    }

    @Test
    fun didNotRunButIsNotSentAgain() {
        // A page action, or a typed command that carries credentials (noted without its text).
        assertEquals(Decision(Claim.DID_NOT_RUN), ConsoleResend.decide(note(command = null), 7L, now))
        // Nobody was logged in when it was sent.
        assertEquals(Decision(Claim.DID_NOT_RUN), ConsoleResend.decide(note(user = null), 7L, now))
        // Sent longer ago than the window.
        assertEquals(
            Decision(Claim.DID_NOT_RUN),
            ConsoleResend.decide(note(sentAt = now - ConsoleResend.WINDOW_MS - 1), 7L, now),
        )
        assertEquals(
            Decision(Claim.DID_NOT_RUN, "status", "alice"),
            ConsoleResend.decide(note(sentAt = now - ConsoleResend.WINDOW_MS), 7L, now),
        )
    }

    @Test
    fun credentialAndSessionVerbsAreNeverResendable() {
        listOf(
            "login bob pw", "LOGIN bob pw", "login\tbob\tpw", "  login bob pw",
            "otapin secret", "wifiadd home pw", "espnowremote aa:bb:cc:dd:ee:ff u p status",
            "espnowfetch aa:bb u p /x", "useradd bob pw 0 user", "userchangepassword a b b",
            "userresetpassword bob x", "usersync a b c d e f", "userrequest bob pw",
            "mqttpassword x", "llmhttptoken t", "llmhttpurl https://u:p@h", "espnowsetpassphrase m p",
            "espnowroomcmd r u p c", "espnowtagcmd t u p c", "espnowbrowse t u p", "testpassword x",
            "testencryption x", "automationadd x",
            "espnowmeshes setpassphrase lbl pw", "phone secret pw", "automation add x",
            "logout", "bledisconnect", "bleconsole off", "blesecret pw",
            // Routed to a bonded peer: the same command there.
            "remote:useradd bob pw", "remote useradd bob pw", "@login bob pw", "remote:phone secret pw",
        ).forEach { assertFalse(it, ConsoleResend.resendable(it)) }
    }

    @Test
    fun ordinaryCommandsAreResendable() {
        listOf(
            "status", "status json", "filedelete /a confirm", "espnowmeshes list", "phone status",
            "automation list", "remote:status", "@status", "loginhistory", "remotely",
        ).forEach { assertTrue(it, ConsoleResend.resendable(it)) }
        assertFalse(ConsoleResend.resendable(""))
        assertFalse(ConsoleResend.resendable("   "))
        assertFalse(ConsoleResend.resendable("remote:"))
    }

    @Test
    fun wordsSplitOnAnyWhitespaceWithoutTheRemotePrefix() {
        assertEquals(listOf("login", "bob", "pw"), ConsoleResend.words("login\tbob \r\n pw"))
        assertEquals(listOf("useradd", "bob"), ConsoleResend.words("remote:UserAdd bob"))
        assertEquals(listOf("status"), ConsoleResend.words("@ status"))
    }

    @Test
    fun aLocalLoginIsRecognisedWhateverTheWhitespace() {
        assertTrue(ConsoleResend.isLogin("login bob pw"))
        assertTrue(ConsoleResend.isLogin("Login\tbob\tpw"))
        assertFalse(ConsoleResend.isLogin("loginhistory"))
        assertFalse(ConsoleResend.isLogin("remote:login bob pw"))
        assertFalse(ConsoleResend.isLogin("status"))
    }

    @Test
    fun theLoginReplyNamesTheAccount() {
        // The firmware's `[ble] Login successful. User: %s%s` (Bluetooth.cpp).
        assertEquals("alice", ConsoleResend.loginUser("[ble] Login successful. User: alice"))
        assertEquals("root", ConsoleResend.loginUser("[ble] Login successful. User: root (admin)"))
        assertEquals("bob", ConsoleResend.loginUser("[ble] Login successful. User: bob (admin)\r"))
        assertTrue(ConsoleResend.isLoginOk("[ble] Login successful. User: alice"))
    }

    @Test
    fun otherLinesNameNoAccount() {
        assertNull(ConsoleResend.loginUser("[ble] Login successful"))
        assertNull(ConsoleResend.loginUser("[ble] Login successful. User: "))
        // Mirrored console output that mentions a login must not count.
        assertNull(ConsoleResend.loginUser("[login] Login successful for user: alice"))
        assertNull(ConsoleResend.loginUser(" [ble] Login successful. User: alice"))
        assertFalse(ConsoleResend.isLoginOk("[serial] [ble] Login successful. User: alice"))
    }
}
