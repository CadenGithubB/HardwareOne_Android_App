package com.hardwareone.console.pipe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What [PhonePipe] decides from stored state alone (P1, A1): the link needs only the secret
 * ([PhonePipe.Configured.complete]), relay forwarding needs the switch and a destination, and the
 * status line reads "Phone link · Ready · relay off" / "… · relay on" / "… · N streams". Pure: no
 * Android call is made.
 */
class PhonePipeStatusTest {
    private val secretOnly = PhonePipe.Configured(target = null, hasSecret = true, lastAuthenticatedAt = 0)
    private val withDestination = PhonePipe.Configured(target = "relay.example:443", hasSecret = true, lastAuthenticatedAt = 0)

    private fun ready(
        configured: PhonePipe.Configured? = withDestination,
        relay: Boolean = true,
        opens: Int = 1,
        live: Int = 0,
    ) = PhonePipe.UiState(
        running = true,
        bluetoothOn = true,
        configured = configured,
        vpnAvailable = true,
        networkPermission = true,
        stats = PipeStats(stage = "ready", opens = opens, liveStreams = live),
        relayEnabled = relay,
    )

    @Test
    fun theLinkNeedsOnlyTheSecret() {
        assertTrue("no destination", secretOnly.complete)
        assertTrue(withDestination.complete)
        assertFalse("a destination without a secret", PhonePipe.Configured("relay.example:443", hasSecret = false, lastAuthenticatedAt = 0).complete)
        assertTrue(PhonePipe.UiState(configured = secretOnly).isConfigured)
        assertFalse(PhonePipe.UiState(configured = null).isConfigured)
    }

    @Test
    fun relayIsOnOnlyWithTheSwitchAndADestination() {
        assertTrue(ready(withDestination, relay = true).relayOn)
        assertFalse(ready(withDestination, relay = false).relayOn)
        assertFalse(ready(secretOnly, relay = true).relayOn)
        // RELAY_ON also needs a usable network.
        assertFalse(ready(withDestination, relay = true).copy(vpnAvailable = false).relayOn)
        assertFalse(ready(withDestination, relay = true).copy(networkPermission = false).relayOn)
    }

    @Test
    fun statusLineForms() {
        assertEquals("Phone link · Ready · relay off", PhonePipe.summary(ready(relay = false)))
        assertEquals("Phone link · Ready · relay on", PhonePipe.summary(ready(relay = true)))
        assertEquals("Phone link · Ready · 1 stream", PhonePipe.summary(ready(live = 1)))
        assertEquals("Phone link · Ready · 2 streams", PhonePipe.summary(ready(live = 2)))
        assertEquals("Phone link · Ready · relay off", PhonePipe.summary(ready(secretOnly, relay = false)))
        assertEquals("Phone link · Ready · relay on · no destination", PhonePipe.summary(ready(secretOnly, relay = true)))
        assertEquals("Phone link · Ready · relay on · network unavailable", PhonePipe.summary(ready().copy(vpnAvailable = false)))
        // FW-3: local readiness until the P4's first OPEN.
        assertEquals("Phone link · Ready (phone side) · relay off", PhonePipe.summary(ready(relay = false, opens = 0)))
        // The notification, titled "Phone link", carries the line without the prefix.
        assertEquals("Ready · relay on", PhonePipe.status(ready()))
    }

    @Test
    fun stoppedMismatchedAndErrorLines() {
        assertEquals("Phone link · Off", PhonePipe.summary(PhonePipe.UiState(configured = secretOnly)))
        assertEquals("Phone link · Off · not set up", PhonePipe.summary(PhonePipe.UiState()))
        assertEquals("To start the phone link, allow X.", PhonePipe.summary(PhonePipe.UiState(error = "To start the phone link, allow X.")))
        assertEquals(
            "Phone link · Firmware does not match this app",
            PhonePipe.summary(ready().copy(versionMismatch = true, stats = PipeStats(stage = "idle"))),
        )
        assertEquals("Phone link · Waiting for HardwareOne", PhonePipe.summary(ready().copy(stats = PipeStats(), advertising = true)))
    }

    /**
     * Only an authentication end charges the cooldown (A3: a version-mismatch end never does, X2 v2
     * `p4_hello_v1`), so the cooldown line always names authentication; the mismatch shows through
     * the 3-strike latch's own line.
     */
    @Test
    fun cooldownLineNamesItsCause() {
        fun cooling(lastEnd: PipeEndKind, lastError: PipeError?) =
            ready().copy(coolingDownSeconds = 27, stats = PipeStats(stage = "idle", lastEnd = lastEnd, lastError = lastError))

        val mismatch = cooling(PipeEndKind.PROTOCOL, PipeError.UNSUPPORTED_VERSION)
        assertEquals("Authentication failed or timed out", PhonePipe.cooldownReason(mismatch))

        val auth = cooling(PipeEndKind.AUTH, null)
        assertEquals("Phone link · Authentication failed or timed out · retry in 27 s", PhonePipe.summary(auth))
        assertEquals("Authentication failed or timed out", PhonePipe.cooldownReason(auth))
        assertEquals(
            "Authentication failed or timed out · retry in 27 s",
            PhonePipe.status(cooling(PipeEndKind.AUTH, PipeError.NOT_AUTHORIZED)),
        )
        // Once latched, the latch line wins over the cooldown.
        assertEquals("Firmware does not match this app", PhonePipe.status(mismatch.copy(versionMismatch = true)))
    }

    /** v2: the console's state comes from the engine's stats: offered from the P4's flags, open while its stream is. */
    @Test
    fun consoleOfferedAndOpenFollowTheStats() {
        assertEquals(null, PhonePipe.UiState().consoleOffered)
        assertFalse(PhonePipe.UiState().consoleStreamOpen)
        val s = ready().copy(stats = PipeStats(stage = "ready", consoleOffered = true, consoleOpen = true))
        assertEquals(true, s.consoleOffered)
        assertTrue(s.consoleStreamOpen)
        assertEquals(false, ready().copy(stats = PipeStats(stage = "ready", consoleOffered = false)).consoleOffered)
    }
}
