package com.hardwareone.console.ble

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ConsoleCore] on the JVM, behind a fake [ConsoleTransport] and fake [ConsoleTimers]: line
 * assembly, card diversion, the capture engine, auth sniffing, the watchdog, the attach path's
 * resend and binary bodies. The load-bearing rules: a capture claims only the JSON it waits for and
 * keeps each reply under its own tag; a card never reaches the console, a capture or the auth
 * sniffer; and only the device's own lines change who is logged in.
 */
class ConsoleCoreTest {

    /** The main thread on a fake clock: [advance] runs what falls due, by due time, then post order. */
    private class FakeTimers : ConsoleTimers {
        var clock = 1_000_000L
        private var posted = 0L
        private val tasks = mutableListOf<Task>()

        private class Task(val due: Long, val order: Long, val task: Runnable)

        override fun post(task: Runnable) = postDelayed(task, 0L)
        override fun postDelayed(task: Runnable, delayMs: Long) { tasks += Task(clock + delayMs, posted++, task) }
        override fun cancel(task: Runnable) { tasks.removeAll { it.task === task } }
        override fun now(): Long = clock

        fun advance(ms: Long) {
            val end = clock + ms
            while (true) {
                val next = tasks.filter { it.due <= end }
                    .minWithOrNull(compareBy<Task>({ it.due }, { it.order })) ?: break
                tasks.remove(next)
                clock = maxOf(clock, next.due)
                next.task.run()
            }
            clock = end
        }

        fun runPending() = advance(0L)
    }

    /** Records what the core sends; Ready and secure on the direct path unless a test says otherwise. */
    private class FakeTransport : ConsoleTransport {
        override var kind = ConsoleTransport.Kind.DIRECT_GATT
        val stateFlow = MutableStateFlow<ConnectionState>(ConnectionState.Ready("HardwareOne", 247))
        override val state: StateFlow<ConnectionState> = stateFlow
        override var secure = true
        override var lineCapacity = 219
        override var binaryCapacity = 219

        var listener: ConsoleTransport.Listener? = null
        val lines = mutableListOf<String>()
        val binaries = mutableListOf<ByteArray>()
        val sessionNotices = mutableListOf<ConsoleNotice>()
        val probes = mutableListOf<Pair<Boolean, Boolean>>()
        var refuse = false
        var probeStarts = false
        var seq = 0L

        override fun bind(listener: ConsoleTransport.Listener?) { this.listener = listener }

        override fun sendLine(bytes: ByteArray): Long {
            if (refuse) return 0L
            lines += String(bytes, Charsets.UTF_8)
            return ++seq
        }

        override fun sendBinary(frame: ByteArray): Boolean {
            if (refuse) return false
            binaries += frame
            ++seq
            return true
        }

        override fun close() {}

        override fun probeConsoleOff(alert: Boolean, login: Boolean): Boolean {
            probes += alert to login
            return probeStarts
        }

        override fun onConsoleNotice(notice: ConsoleNotice) { sessionNotices += notice }
    }

    private val scope = CoroutineScope(Dispatchers.Unconfined)

    /** Everything [flow] emits from now on, collected synchronously. */
    private fun <T> collected(flow: Flow<T>): List<T> =
        mutableListOf<T>().also { out -> scope.launch { flow.collect { out += it } } }

    @After
    fun tearDown() = scope.cancel()

    private val timers = FakeTimers()
    private val transport = FakeTransport()
    private val core = ConsoleCore(timers).also { it.bind(transport) }

    private val incoming = collected(core.incoming)
    private val messages = collected(core.messages)
    private val captures = collected(core.captures)
    private val cards = collected(core.notifications)
    private val notices = collected(core.notices)

    /** What the transport hands the core: bound by [ConsoleCore.bind]. */
    private val inbound: ConsoleTransport.Listener get() = requireNotNull(transport.listener)

    private fun errors() = messages.filter { it.kind == BleMessage.Kind.ERROR }.map { it.text }
    private fun infos() = messages.filter { it.kind == BleMessage.Kind.INFO }.map { it.text }

    private fun line(text: String) = inbound.onText("$text\n", whole = false)

    // --- Line assembly ---------------------------------------------------------------

    @Test
    fun bindingMakesTheCoreTheTransportsListener() {
        assertTrue(transport.listener === core)
    }

    @Test
    fun streamTextBecomesLinesAndAPartialLineWaitsForQuiet() {
        inbound.onText("one\r\ntwo\nthr", whole = false)
        assertEquals(listOf("one", "two"), incoming)
        inbound.onText("ee", whole = false)
        timers.advance(249L)
        assertEquals(listOf("one", "two"), incoming)
        timers.advance(1L)
        assertEquals(listOf("one", "two", "three"), incoming)
    }

    @Test
    fun aWholeReplyStaysOneMessage() {
        inbound.onText("line a\nline b", whole = true)
        assertEquals(listOf("line a\nline b"), incoming)
    }

    @Test
    fun aNewChannelDropsTextLeftFromTheOldOne() {
        inbound.onText("half", whole = false)
        inbound.onTransportState(ConsoleTransport.Change.CHANNEL_STARTED)
        timers.advance(1_000L)
        line("fresh")
        assertEquals(listOf("fresh"), incoming)
    }

    // --- Notification cards ----------------------------------------------------------

    @Test
    fun cardsLeaveTheConsoleAndNeverReachTheAuthSniffer() {
        val loginCard = """#NOTIF {"kind":"x","title":"T","msg":"[ble] Login successful. User: mallory"}"""
        inbound.onText("$CARD\nok\n$loginCard\n", whole = false)
        assertEquals(listOf("ok"), incoming)
        assertEquals(listOf("Peer online: kitchen", "[ble] Login successful. User: mallory"), cards.map { it.msg })
        assertFalse(core.authenticated.value)
    }

    @Test
    fun aCardNeverJoinsACapture() {
        core.sendCaptured("status json", "status")
        line("{\"a\":")
        line(CARD)
        line("1}")
        timers.runPending()
        assertEquals("{\"a\":\n1}", captures.single().text)
        assertEquals(1, cards.size)
    }

    @Test
    fun aCardDeliveredOnItsOwnIsACard() {
        inbound.onCard("""{"kind":"peer_online","title":"Mesh","msg":"Peer online: kitchen"}""")
        assertEquals("Peer online: kitchen", cards.single().msg)
        assertTrue(incoming.isEmpty())
    }

    // --- Captures --------------------------------------------------------------------

    @Test
    fun aCaptureTakesItsJsonOffTheConsole() {
        core.sendCaptured("status json", "status")
        assertEquals(listOf("status json"), transport.lines)
        line("{\"uptime\":5}")
        assertTrue(captures.isEmpty()) // delivered on the next main-thread turn
        timers.runPending()
        assertEquals(listOf(Capture("status", "{\"uptime\":5}", timedOut = false)), captures)
        assertTrue(incoming.isEmpty())
    }

    @Test
    fun aFragmentedReplyIsHeldUntilItBalances() {
        core.sendCaptured("devices json", "devices")
        line("{\"list\":[{\"name\":\"a}\"},")
        timers.advance(4_000L) // a gap far longer than any quiet window, still under the timeout
        assertTrue(captures.isEmpty())
        line("{\"name\":\"b\"}]}")
        timers.runPending()
        assertEquals(Capture("devices", "{\"list\":[{\"name\":\"a}\"},\n{\"name\":\"b\"}]}", false), captures.single())
    }

    @Test
    fun aCaptureLetsALoginReplyThrough() {
        core.sendCaptured("status json", "status")
        line("[ble] Login successful. User: alice")
        assertEquals(listOf("[ble] Login successful. User: alice"), incoming)
        assertTrue(core.authenticated.value)
        assertTrue(captures.isEmpty())
    }

    @Test
    fun capturesQueueAndEachReplyKeepsItsTag() {
        core.sendCaptured("status json", "a")
        core.sendCaptured("devices json", "b")
        assertEquals(listOf("status json"), transport.lines)
        line("{\"a\":1}")
        timers.runPending()
        assertEquals(listOf("status json", "devices json"), transport.lines)
        line("{\"b\":2}")
        timers.runPending()
        assertEquals(listOf(Capture("a", "{\"a\":1}", false), Capture("b", "{\"b\":2}", false)), captures)
    }

    @Test
    fun aCaptureWithNoReplyTimesOutAndFreesTheSlot() {
        core.sendCaptured("status json", "a")
        core.sendCaptured("devices json", "b", timeoutMs = 1_000L) // raised to the 5 s floor
        timers.advance(ConsoleCore.CAPTURE_TIMEOUT_MS - 1)
        assertTrue(captures.isEmpty())
        timers.advance(1L)
        assertEquals(listOf(Capture("a", "", timedOut = true)), captures)
        assertEquals(listOf("status json", "devices json"), transport.lines)
        timers.advance(ConsoleCore.CAPTURE_TIMEOUT_MS)
        assertEquals(Capture("b", "", timedOut = true), captures.last())
        // Nothing at all came back while each waited: the transport is asked to check the console.
        assertEquals(listOf(false to false, false to false), transport.probes)
    }

    @Test
    fun aCaptureWhileNotReadyTimesOutAtOnceAndSendsNothing() {
        transport.stateFlow.value = ConnectionState.Disconnected
        core.sendCaptured("status json", "a")
        assertEquals(listOf(Capture("a", "", timedOut = true)), captures)
        assertTrue(transport.lines.isEmpty())
    }

    @Test
    fun aRefusedWriteFinishesItsCaptureAndStartsTheNext() {
        transport.refuse = true
        core.sendCaptured("x".repeat(500), "a")
        core.sendCaptured("status json", "b")
        transport.refuse = false
        timers.runPending()
        assertEquals(Capture("a", "", timedOut = true), captures.single())
        assertEquals(listOf("status json"), transport.lines)
    }

    @Test
    fun aCommandWhileNotReadyIsRefusedWithALine() {
        transport.stateFlow.value = ConnectionState.Securing("HardwareOne")
        core.sendCommand("status")
        assertTrue(transport.lines.isEmpty())
        assertEquals(listOf(BleMessage("Not connected.", BleMessage.Kind.ERROR)), messages)
    }

    @Test
    fun closingEndsEveryCaptureAndWhatTheConnectionHeld() {
        core.sendCaptured("status json", "a")
        core.sendCaptured("devices json", "b")
        inbound.onBinary(byteArrayOf(1))
        inbound.onText("half a line", whole = false)
        inbound.onTransportState(ConsoleTransport.Change.CLOSED)
        assertEquals(listOf(Capture("a", "", true), Capture("b", "", true)), captures)
        assertNull(core.consumeBinaryBody())
        timers.advance(60_000L)
        assertTrue(incoming.isEmpty())
        assertEquals(2, captures.size)
        assertEquals(listOf("status json"), transport.lines)
    }

    @Test
    fun jsonCompleteIgnoresBracesInsideStrings() {
        assertTrue(ConsoleCore.jsonComplete("""{"a":"}{","b":[1,{"c":"\"}"}]}"""))
        assertFalse(ConsoleCore.jsonComplete("""{"a":"}"""))
        assertFalse(ConsoleCore.jsonComplete("""{"a":[1,2}"""))
        assertFalse(ConsoleCore.jsonComplete("plain text"))
    }

    // --- Auth sniffing ---------------------------------------------------------------

    @Test
    fun authFollowsTheDevicesOwnLinesOnly() {
        line("[login] Login successful for user: alice")
        assertFalse(core.authenticated.value)
        line("[ble] Login successful. User: alice (admin)")
        assertTrue(core.authenticated.value)
        line("[ble] Authentication failed.")
        assertTrue(core.authenticated.value)
        line("[ble] Session expired for user 'alice'")
        assertFalse(core.authenticated.value)
        assertEquals(listOf(ConsoleNotice.AuthFailed, ConsoleNotice.SessionExpired("alice")), notices)
    }

    @Test
    fun aWholeReplyIsSniffedLineByLine() {
        inbound.onText("[ble] Login successful. User: bob", whole = true)
        assertTrue(core.authenticated.value)
        inbound.onText("bye\n[ble] Logged out.", whole = true)
        assertFalse(core.authenticated.value)
        assertEquals(listOf(ConsoleNotice.LoggedOut), notices)
    }

    /**
     * Auto-login runs once per [ConsoleCore.consoleSession] value: a new channel or another
     * transport counts, however its states were seen; the login's own end (a logout, an expiry, a
     * transport's sign-out or close) does not.
     */
    @Test
    fun eachNewChannelOrBoundTransportIsANewConsoleSessionAndALogoutIsNot() {
        val bound = core.consoleSession.value
        assertTrue("binding counts", bound > 0L)
        line("[ble] Login successful. User: bob")
        line("[ble] Logged out.")
        line("[ble] Session expired for user 'bob'")
        inbound.onTransportState(ConsoleTransport.Change.SIGNED_OUT)
        inbound.onTransportState(ConsoleTransport.Change.CLOSED)
        assertEquals(bound, core.consoleSession.value)
        inbound.onTransportState(ConsoleTransport.Change.CHANNEL_STARTED)
        assertEquals(bound + 1, core.consoleSession.value)
        core.bind(FakeTransport())
        assertEquals(bound + 2, core.consoleSession.value)
    }

    @Test
    fun theTransportCanEndTheLogin() {
        line("[ble] Login successful. User: bob")
        inbound.onTransportState(ConsoleTransport.Change.SIGNED_OUT)
        assertFalse(core.authenticated.value)
    }

    @Test
    fun onlySessionNoticesReachTheTransport() {
        line("Secure channel required — connect with the encrypted app.")
        line("[ble] Logged out.")
        assertEquals(listOf(ConsoleNotice.SecureRequired, ConsoleNotice.LoggedOut), notices)
        assertEquals(listOf(ConsoleNotice.SecureRequired), transport.sessionNotices)
    }

    @Test
    fun aNoticeFromTheTransportIsPublishedAsIs() {
        line("[ble] Login successful. User: bob")
        inbound.onNotice(ConsoleNotice.SecureRequired)
        assertEquals(listOf(ConsoleNotice.SecureRequired), notices)
        assertTrue(transport.sessionNotices.isEmpty())
        assertTrue(core.authenticated.value)
    }

    // --- Silent-device watchdog -----------------------------------------------------

    @Test
    fun twoSilentCommandsRaiseTheAlertOnce() {
        repeat(3) {
            core.sendCommand("status")
            timers.advance(3_500L)
        }
        val alert = errors().single()
        assertTrue(alert.startsWith("⚠ The device isn't responding"))
        assertTrue(alert.contains("The secure channel is on"))
    }

    @Test
    fun oneSilentLoginIsEnough() {
        core.sendCommand("login user pass")
        timers.advance(3_500L)
        assertTrue(errors().single().startsWith("⚠ No response to login"))
    }

    @Test
    fun aReplyClearsTheWatchdogButACardOnlyFrameDoesNot() {
        core.sendCommand("status")
        timers.advance(1_000L)
        inbound.onFrame()
        line("OK")
        timers.advance(10_000L)
        assertTrue(transport.probes.isEmpty()) // the watchdog never fired

        core.sendCommand("status")
        timers.advance(1_000L)
        inbound.onFrame()
        line(CARD)
        timers.advance(3_499L) // restored with a full window from the card
        assertTrue(transport.probes.isEmpty())
        timers.advance(1L)
        assertEquals(1, transport.probes.size)
    }

    @Test
    fun theAttachPathChecksTheConsoleBeforeAlerting() {
        transport.kind = ConsoleTransport.Kind.PIPE_ATTACH_GATT
        transport.probeStarts = true
        repeat(2) {
            core.sendCommand("status")
            timers.advance(3_500L)
        }
        assertEquals(listOf(false to false, true to false), transport.probes)
        assertTrue(errors().isEmpty())
        inbound.onConsoleOnAfterProbe(alert = true, login = false, since = timers.now() - 1)
        assertTrue(errors().single().contains("HardwareOne may be busy"))
    }

    @Test
    fun thePhoneLinkSilenceAlertDoesNotBlameThePassphrase() {
        transport.kind = ConsoleTransport.Kind.PHONE_LINK
        repeat(2) {
            core.sendCommand("status")
            timers.advance(3_500L)
        }
        val alert = errors().single()
        assertTrue(alert.contains("HardwareOne may be busy"))
        assertFalse(alert.contains("passphrase"))
    }

    @Test
    fun aReplyDuringTheConsoleCheckCancelsTheAlert() {
        val since = timers.now()
        timers.advance(10L)
        line("OK")
        inbound.onConsoleOnAfterProbe(alert = true, login = false, since = since)
        assertTrue(errors().isEmpty())
    }

    // --- Resend after a renewed session (attach path) ---------------------------------

    private fun renewAfterTyping(command: String) {
        transport.kind = ConsoleTransport.Kind.PIPE_ATTACH_GATT
        line("[ble] Login successful. User: alice")
        core.sendCommand(command, resendOnRenewal = true)
        transport.stateFlow.value = ConnectionState.Securing("HardwareOne")
        inbound.onSessionRenewed(lastSeq = transport.seq)
        transport.stateFlow.value = ConnectionState.Ready("HardwareOne", 247)
    }

    @Test
    fun aDroppedTypedCommandIsSentAgainAfterTheSameLogin() {
        renewAfterTyping("ledcolor red")
        assertFalse(core.authenticated.value)
        assertTrue(infos().last().contains("it is sent again once the same account has logged in"))
        line("[ble] Login successful. User: alice")
        timers.runPending()
        assertEquals(listOf("ledcolor red", "ledcolor red"), transport.lines)
        assertEquals("Sending the command that did not run again.", infos().last())
    }

    @Test
    fun anotherAccountsLoginDropsTheHeldCommand() {
        renewAfterTyping("ledcolor red")
        line("[ble] Login successful. User: mallory")
        timers.runPending()
        assertEquals(listOf("ledcolor red"), transport.lines)
        assertTrue(infos().last().contains("a different account logged in"))
    }

    @Test
    fun aCommandSentAfterTheTypedOneMayHaveRun() {
        transport.kind = ConsoleTransport.Kind.PIPE_ATTACH_GATT
        line("[ble] Login successful. User: alice")
        core.sendCommand("camerasave", resendOnRenewal = true)
        core.sendCaptured("status json", "status") // a later DATA frame drew the REJECT
        inbound.onSessionRenewed(lastSeq = transport.seq)
        assertTrue(infos().last().contains("the last command may not have run"))
        assertEquals(Capture("status", "", timedOut = true), captures.single())
    }

    @Test
    fun theDirectPathNeverHoldsACommand() {
        line("[ble] Login successful. User: alice")
        core.sendCommand("ledcolor red", resendOnRenewal = true)
        inbound.onSessionRenewed(lastSeq = transport.seq)
        line("[ble] Login successful. User: alice")
        timers.runPending()
        assertEquals(listOf("ledcolor red"), transport.lines)
    }

    // --- Binary bodies and OTA ---------------------------------------------------------

    @Test
    fun aBinaryBodyIsHeldOnceAndNeverReachesTheConsole() {
        val blob = byteArrayOf(0, 1, 2, -1)
        inbound.onBinary(blob)
        assertTrue(incoming.isEmpty())
        assertArrayEquals(blob, core.consumeBinaryBody())
        assertNull(core.consumeBinaryBody())
        inbound.onBinary(blob)
        core.clearBinaryBody()
        assertNull(core.consumeBinaryBody())
    }

    @Test
    fun anOtaChunkGoesOutAsOneBinaryFrameOnASecureSession() {
        val cap = core.otaChunkCapacity()
        assertEquals(transport.binaryCapacity - OtaBleWire.HEADER_SIZE, cap)
        val payload = ByteArray(cap) { it.toByte() }
        assertTrue(core.sendOtaChunk(4_096L, payload))
        assertArrayEquals(OtaBleWire.encodeChunk(4_096L, payload), transport.binaries.single())
        assertFalse(core.sendOtaChunk(0L, ByteArray(cap + 1)))
        assertFalse(core.sendOtaChunk(0L, ByteArray(0)))
        transport.secure = false
        assertFalse(core.sendOtaChunk(0L, payload))
        assertEquals(1, transport.binaries.size)
    }

    private companion object {
        const val CARD =
            """#NOTIF {"kind":"peer_online","level":"info","title":"Mesh","msg":"Peer online: kitchen","ms":2000}"""
    }
}
