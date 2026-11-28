package com.hardwareone.console.ble

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The request layer of [ConsoleCore] without any link: every command goes out as `@<id> <line>`,
 * and a message completes a request only when its header parses, its id is outstanding and its
 * `<len>` matches (BLE_ConsoleReply.h). Messages are fed as a link would deliver them
 * ([ConsoleCore.onMessage]: one secure message / one TEXT chain).
 */
class ConsoleCoreRoutingTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined + Job())

    @After
    fun tearDown() = scope.cancel()

    /** A manual clock for [ConsoleCore.Timers]: tasks run in due order when time advances. */
    private class FakeTimers : ConsoleCore.Timers {
        var now = 0L
        private var seq = 0L
        private val tasks = ArrayList<Triple<Long, Long, Runnable>>()
        override fun post(r: Runnable) = postDelayed(r, 0)
        override fun postDelayed(r: Runnable, delayMs: Long) { synchronized(tasks) { tasks += Triple(now + delayMs, seq++, r) } }
        override fun remove(r: Runnable) { synchronized(tasks) { tasks.removeAll { it.third === r } } }
        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val next = synchronized(tasks) {
                    tasks.filter { it.first <= end }.minWithOrNull(compareBy({ it.first }, { it.second }))?.also { tasks.remove(it) }
                } ?: break
                now = next.first
                next.third.run()
            }
            now = end
        }
    }

    private inner class Rig(val capacity: Int = BleConstants.MAX_COMMAND_BYTES) {
        val timers = FakeTimers()
        val written = java.util.Collections.synchronizedList(ArrayList<String>())
        @Volatile var ready = true
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val core = ConsoleCore(timers, object : ConsoleCore.Link {
            override val ready: Boolean get() = this@Rig.ready
            override fun write(command: String): Boolean { written += command; return true }
            override fun silenceHint(): String = ""
            override val lineCapacity: Int get() = capacity
        }, clock = { timers.now }, debug = { logs += it })
        val captures = sync<Capture>()
        val incoming = sync<String>()
        val messages = sync<BleMessage>()
        val cards = sync<DeviceNotification>()
        val unsupported = sync<String>()
        val verdicts = sync<Pair<String, CommandVerdict>>()

        init {
            scope.launch { core.captures.collect { captures += it } }
            scope.launch { core.incoming.collect { incoming += it } }
            scope.launch { core.messages.collect { messages += it } }
            scope.launch { core.notifications.collect { cards += it } }
            scope.launch { core.unsupportedVerbs.collect { unsupported += it } }
        }

        fun verdict(command: String, timeoutMs: Long = ConsoleCore.VERDICT_TIMEOUT_MS, json: Boolean = false) =
            core.sendForVerdict(command, timeoutMs, json) { verdicts += command to it }

        /** The id the request for [command] went out under. */
        fun id(command: String): String {
            val line = written.last { it.substringAfter(' ') == command }
            return line.substring(1, line.indexOf(' '))
        }

        fun commands() = written.map { it.substringAfter(' ') }

        fun ok(command: String, body: String) = core.onMessage(frame(id(command), "ok", body))
        fun err(command: String, code: String, body: String) = core.onMessage(frame(id(command), "err $code", body))
        fun out(command: String, body: String) = core.onMessage(frame(id(command), "out", body))
    }

    private fun <T> sync(): MutableList<T> = java.util.Collections.synchronizedList(ArrayList())

    private fun frame(id: String, kind: String, body: String): String =
        "@$id $kind ${body.toByteArray(Charsets.UTF_8).size}\n$body"

    // --- The header --------------------------------------------------------------------------

    @Test
    fun headersParseExactlyAsTheFirmwareWritesThem() {
        fun p(s: String) = ConsoleReply.parse(s.toByteArray(Charsets.UTF_8))
        p("@1a ok 5\nhello")!!.let {
            assertEquals("1a" to ConsoleReply.Kind.OK, it.id to it.kind)
            assertEquals(5L, it.len)
            assertTrue(it.lengthMatches)
            assertNull(it.code)
        }
        p("@ffffffff err unknown_command 3\nabc")!!.let {
            assertEquals(ConsoleReply.Kind.ERR, it.kind)
            assertEquals("unknown_command", it.code)
            assertTrue(it.lengthMatches)
        }
        assertTrue("an empty body", p("@7 ok 0\n")!!.lengthMatches)
        assertEquals(ConsoleReply.Kind.OUT, p("@2 out 4\nab\n\n")!!.kind)
        // <len> is bytes, not characters.
        assertTrue(p("@3 ok 2\né")!!.lengthMatches)
        assertFalse("a bad <len> parses but is not a reply", p("@3 ok 9\nshort")!!.lengthMatches)
        assertFalse(p("@3 ok 1\nlonger")!!.lengthMatches)
        for (bad in listOf(
            "@ ok 1\nx", "@1A ok 1\nx", "@123456789 ok 1\nx", "@1  ok 1\nx", "@1 OK 1\nx", "@1 done 1\nx",
            "@1 err 1\nx", "@1 err Bad 1\nx", "@1 ok -1\nx", "@1 ok 1x\nx", "@1 ok\nx", "@1 ok 1", "1 ok 1\nx",
            "#NOTIF {\"title\":\"x\"}", "Error: no LED 9", "",
        )) assertNull("'$bad' is not a header", p(bad))
        assertEquals("failed", ConsoleReply.Codes.normalize("some_new_code"))
        assertEquals("busy", ConsoleReply.Codes.normalize("busy"))
        assertEquals("@a status json", ConsoleReply.request("a", "status json"))
    }

    // --- Every request has an id; replies complete exactly their request ---------------------

    @Test
    fun everyCommandGoesOutUnderItsOwnId() {
        val r = Rig()
        r.core.sendCaptured("status json", "status")
        r.verdict("openimu")            // waits: the page window is one
        r.core.sendCommand("help")      // a typed line goes out at once
        assertEquals(listOf("@1 status json", "@2 help"), r.written.toList())
        r.ok("status json", """{"uptime":5}""")
        r.timers.advance(0)
        assertEquals("@3 openimu", r.written.last())
        assertEquals("status" to """{"uptime":5}""", r.captures.single().let { it.tag to it.text })
        assertTrue("the header never reaches the console", r.incoming.isEmpty())
    }

    @Test
    fun interleavedRepliesForTwoOutstandingIdsReachTheirOwners() {
        val r = Rig()
        r.core.sendCommand("llmunload")                 // typed: its reply is JSON
        r.core.sendCaptured("status json", "status")
        assertEquals(listOf("llmunload", "status json"), r.commands())
        // The capture's reply first, then the typed command's: ids, not order, decide.
        r.ok("status json", """{"uptime":5}""")
        r.ok("llmunload", """{"schema":1,"ok":true}""")
        r.timers.advance(0)
        assertEquals("""{"uptime":5}""", r.captures.single().text)
        assertEquals(listOf("""{"schema":1,"ok":true}"""), r.incoming.toList())
    }

    @Test
    fun printedLinesBeforeTheReplyReachTheConsoleAndTheVerdict() {
        val r = Rig()
        r.verdict("remote:bondrole worker")
        r.out("remote:bondrole worker", "forwarding to peer…\npeer said hi\n")
        assertTrue("an out message ends nothing", r.verdicts.isEmpty())
        r.ok("remote:bondrole worker", "OK: sent")
        r.timers.advance(0)
        val v = r.verdicts.single().second
        assertEquals("OK: sent", v.line)
        assertEquals(true, v.ok)
        assertFalse(v.refused)
        assertEquals(listOf("forwarding to peer…", "peer said hi", "OK: sent"), v.lines)
        assertEquals(listOf("forwarding to peer…", "peer said hi", "OK: sent"), r.incoming.toList())
    }

    @Test
    fun aJsonVerdictIsTakenWholeWhenAskedFor() {
        val r = Rig()
        r.verdict("llmstop", json = true)
        r.err("llmstop", "failed", """{"schema":1,"ok":false,"error":"No reply is being generated."}""")
        r.timers.advance(0)
        val v = r.verdicts.single().second
        assertEquals("""{"schema":1,"ok":false,"error":"No reply is being generated."}""", v.line)
        assertTrue(v.refused)
        assertTrue(CommandReply.isJsonAlreadyInState(v.line!!))
    }

    @Test
    fun aMessageForAnIdThatIsNotOutstandingCompletesNothing() {
        val r = Rig()
        r.core.sendCaptured("status json", "status")
        r.core.onMessage(frame("99", "ok", """{"uptime":1}"""))   // nobody's id
        r.timers.advance(0)
        assertTrue(r.captures.isEmpty())
        assertTrue("nobody's reply is not shown", r.incoming.isEmpty())
        r.ok("status json", """{"uptime":2}""")
        r.core.onMessage(frame(r.id("status json"), "ok", """{"uptime":3}""")) // a duplicate
        r.timers.advance(0)
        assertEquals(listOf("""{"uptime":2}"""), r.captures.map { it.text })
    }

    @Test
    fun aBadLengthIsNotAReplyAndItsRequestTimesOut() {
        val r = Rig()
        r.core.sendCommand("help")
        r.core.onMessage("@${r.id("help")} ok 900\nalpha\nbeta") // clipped
        assertEquals(listOf("alpha", "beta"), r.incoming.toList())
        assertTrue(r.messages.any { it.kind == BleMessage.Kind.ERROR && "incomplete" in it.text })
        // Not a reply: the real one still completes the request.
        r.ok("help", "gamma")
        assertEquals("gamma", r.incoming.last())
    }

    @Test
    fun aTimeoutEndsTheRequestAndALateReplyIsQuietForAPageAndShownForTheConsole() {
        val r = Rig()
        r.core.sendCaptured("status json", "status")
        val statusId = r.id("status json")
        r.verdict("camerasave", timeoutMs = 2_000) // waits for the window
        r.timers.advance(ConsoleCore.CAPTURE_TIMEOUT_MS)
        assertTrue(r.captures.single().timedOut)
        assertEquals("the next request goes out on the timeout", "camerasave", r.commands().last())
        r.timers.advance(2_000)
        assertTrue(r.verdicts.single().second.timedOut)
        assertNull(r.verdicts.single().second.line)
        // A capture's late reply is dropped quietly.
        r.core.onMessage(frame(statusId, "ok", """{"uptime":9}"""))
        r.timers.advance(0)
        assertEquals(1, r.captures.size)
        assertTrue(r.incoming.isEmpty())
        // A typed line's late reply still reaches the console.
        r.core.sendCommand("wifiscan")
        r.timers.advance(ConsoleCore.CONSOLE_TIMEOUT_MS)
        r.core.onMessage(frame(r.id("wifiscan"), "ok", "3 networks"))
        assertEquals(listOf("3 networks"), r.incoming.toList())
    }

    @Test
    fun aPollWaitingBehindASlowCheckedCommandIsNotQueuedTwice() {
        val r = Rig()
        r.verdict("openespnow", timeoutMs = 10_000)
        repeat(3) { r.core.sendCaptured("espnowmeshstatus json", "mesh") }
        r.verdict("closegps")
        r.verdict("closegps") // checked commands are never merged
        r.ok("openespnow", "OK: ESP-NOW started")
        r.timers.advance(0)
        r.ok("espnowmeshstatus json", """{"peers":[]}""")
        r.timers.advance(0)
        r.ok("closegps", "OK")
        r.timers.advance(0)
        r.err("closegps", "failed", "Error: GPS is not running")
        r.timers.advance(0)
        assertEquals(listOf("openespnow", "espnowmeshstatus json", "closegps", "closegps"), r.commands())
        assertEquals(1, r.captures.size)
        assertEquals(listOf("OK: ESP-NOW started", "OK", "Error: GPS is not running"), r.verdicts.map { it.second.line })
        assertEquals(listOf(false, false, true), r.verdicts.map { it.second.refused })
        // "Already in that state" is still `err failed`: its body says so.
        assertTrue(CommandReply.isAlreadyInState(r.verdicts.last().second.line!!))
    }

    // --- Err codes -----------------------------------------------------------------------------

    @Test
    fun errCodesMapToTheOutcomesTheAppKnows() {
        val r = Rig()
        // failed with a text body: the capture's failure.
        r.core.sendCaptured("files json \"/x\"", "files")
        r.err("files json \"/x\"", "failed", "Error: Path not found")
        r.timers.advance(0)
        r.captures.last().let {
            assertEquals("Error: Path not found", it.failure)
            assertEquals("", it.text)
            assertEquals("failed", it.code)
            assertFalse(it.timedOut)
        }
        // failed with a JSON body: the page reads the JSON as before.
        r.core.sendCaptured("fileread \"/x\" 0 64", "read")
        r.err("fileread \"/x\" 0 64", "failed", """{"success":false,"error":"not found"}""")
        r.timers.advance(0)
        r.captures.last().let {
            assertNull(it.failure)
            assertEquals("""{"success":false,"error":"not found"}""", it.text)
        }
        // denied: the role still comes from the body text.
        r.core.sendCaptured("espnowmode json", "mode")
        r.err("espnowmode json", "denied", "Error: Admin access required (espnowmode). Sign in as an admin.")
        r.timers.advance(0)
        assertEquals(CommandReply.Privilege.ADMIN, CommandReply.requiredPrivilege(r.captures.last().failure!!))
        r.verdict("userdel bob")
        r.err("userdel bob", "denied", "Error: Super-admin access required (userdel).")
        r.timers.advance(0)
        assertEquals(CommandReply.Privilege.SUPER_ADMIN, CommandReply.requiredPrivilege(r.verdicts.last().second.line!!))
        r.verdict("ledset 1")
        r.err("ledset 1", "denied", "Error: Guest accounts are view-only. This command is not available to a guest.")
        r.timers.advance(0)
        assertEquals(CommandReply.Privilege.NOT_GUEST, CommandReply.requiredPrivilege(r.verdicts.last().second.line!!))
        // bad_request: a usage error.
        r.verdict("ledset")
        r.err("ledset", "bad_request", "Usage: ledset <n>")
        r.timers.advance(0)
        assertEquals("bad_request" to true, r.verdicts.last().second.let { it.code to it.refused })
        // An unknown code reads as failed.
        r.verdict("foo")
        r.err("foo", "future_code", "Error: something new")
        r.timers.advance(0)
        assertEquals("failed", r.verdicts.last().second.code)
        // secure_channel_required: the file verbs' JSON refusal.
        r.core.sendCaptured("files json \"/sd\"", "files2")
        r.err("files json \"/sd\"", "secure_channel_required", """{"success":false,"error":"secure_channel_required"}""")
        r.timers.advance(0)
        assertEquals("secure_channel_required", r.captures.last().code)
        assertTrue(r.captures.last().text.contains("secure_channel_required"))
    }

    @Test
    fun unknownCommandReportsTheVerbOnlyWhenItIsTheRequestsOwn() {
        val r = Rig()
        r.core.sendCaptured("sensors json", "sensors")
        r.err("sensors json", "unknown_command", "Unknown command: sensors\nType 'help' for available commands")
        r.timers.advance(0)
        assertEquals("Unknown command: sensors", r.captures.single().failure)
        assertEquals(listOf("sensors"), r.unsupported.toList())
        // A forwarded command whose peer lacks a verb: not this build's verb.
        r.verdict("espnowremote json aa:bb u p foo")
        r.err("espnowremote json aa:bb u p foo", "unknown_command", "Unknown command: foo")
        r.timers.advance(0)
        assertEquals(listOf("sensors"), r.unsupported.toList())
        // Typed lines count too, and their reply still reaches the console.
        r.core.sendCommand("waypoint list")
        r.err("waypoint list", "unknown_command", "Unknown command: waypoint")
        assertEquals(listOf("sensors", "waypoint"), r.unsupported.toList())
        assertEquals("Unknown command: waypoint", r.incoming.last())
    }

    @Test
    fun busyIsRetriedOnceAndReplyLostNever() {
        val r = Rig()
        r.core.sendCaptured("status json", "status")
        r.err("status json", "busy", "Error: Failed to queue command")
        r.timers.advance(0)
        assertTrue("no outcome yet", r.captures.isEmpty())
        r.timers.advance(400)
        assertEquals("@2 status json", r.written.last())
        r.err("status json", "busy", "Error: Failed to queue command")
        r.timers.advance(0)
        assertEquals("one retry, then the failure", "busy", r.captures.single().code)
        assertEquals(2, r.written.size)
        // `busy` means not run, whatever its body says: a checked command is retried once too.
        r.verdict("ledon")
        r.err("ledon", "busy", "Error: out of memory sending the reply")
        r.timers.advance(400)
        assertEquals(2, r.commands().count { it == "ledon" })
        r.ok("ledon", "OK")
        r.timers.advance(0)
        assertEquals(true, r.verdicts.single().second.ok)
        r.verdicts.clear()
        // `reply_lost`: the command ran but its reply could not be delivered. Never run twice;
        // the verdict says so in the app's words, with the device's reason.
        r.verdict("ledtoggle")
        r.err("ledtoggle", "reply_lost", "Error: the command ran; its reply did not fit in memory.")
        r.timers.advance(1_000)
        r.verdicts.single().second.let {
            assertEquals("reply_lost", it.code)
            assertTrue(it.replyLost)
            assertTrue(it.refused)
            assertEquals("Error: The command ran but its reply was lost (the command ran; its reply did not fit in memory).", it.line)
        }
        assertEquals(1, r.commands().count { it == "ledtoggle" })
        // A capture gets the same words as its failure (a pure-read page asks again on its next poll).
        r.captures.clear()
        r.core.sendCaptured("files json /", "files")
        r.err("files json /", "reply_lost", "Error: the reply is longer than one plaintext notification at this MTU. Use the Secure Channel.")
        r.timers.advance(1_000)
        r.captures.single().let {
            assertEquals("reply_lost", it.code)
            assertEquals("", it.text)
            assertEquals(
                "Error: The command ran but its reply was lost (the reply is longer than one plaintext notification at this MTU. Use the Secure Channel).",
                it.failure,
            )
        }
        assertEquals(1, r.commands().count { it == "files json /" })
        // A typed line shows the reason instead.
        r.core.sendCommand("help")
        r.err("help", "busy", "Error: Failed to queue command")
        r.timers.advance(1_000)
        assertEquals(1, r.commands().count { it == "help" })
        assertEquals("Error: Failed to queue command", r.incoming.last())
    }

    // --- Sign-in --------------------------------------------------------------------------------

    @Test
    fun theFramedLoginResultDrivesTheSignIn() {
        val r = Rig()
        r.core.sendCommand("login bob pw")
        r.err("login bob pw", "auth_failed", "[ble] Authentication failed.")
        assertEquals(CommandReply.AuthEvent.AUTH_FAILED, r.core.authNotice.value?.kind)
        assertFalse(r.core.authenticated.value)
        r.core.sendCommand("login bob pw2")
        r.err("login bob pw2", "locked_out", "[ble] Login locked out. Retry in 42 seconds.")
        r.core.authNotice.value!!.let {
            assertEquals(CommandReply.AuthEvent.LOCKED_OUT, it.kind)
            assertTrue("the countdown reads the body", "Retry in 42 seconds" in it.line)
        }
        r.core.sendCommand("login bob pw3")
        r.err("login bob pw3", "failed", "[ble] Login unavailable: the account store could not be read. Retry.")
        assertEquals("a store that could not check it is not a wrong password",
            CommandReply.AuthEvent.LOGIN_UNAVAILABLE, r.core.authNotice.value?.kind)
        r.core.clearAuthNotice()
        // The connection changed during the login: answered (err failed) when the device can.
        r.core.sendCommand("login bob pw4")
        r.err("login bob pw4", "failed", "[ble] Login not completed: the connection changed. Log in again.")
        r.core.authNotice.value!!.let {
            assertEquals(CommandReply.AuthEvent.LOGIN_UNAVAILABLE, it.kind)
            assertEquals("[ble] Login not completed: the connection changed. Log in again.", it.line)
        }
        r.core.clearAuthNotice()
        // A usage error is bad_request: a failure with its body, never a wrong password.
        r.core.sendCommand("login bob")
        r.err("login bob", "bad_request", "Usage: login <username> <password>")
        assertEquals(CommandReply.AuthEvent.LOGIN_UNAVAILABLE, r.core.authNotice.value?.kind)
        assertFalse(r.core.authenticated.value)
        assertEquals("Usage: login <username> <password>", r.incoming.last())
        // Success: the role, then signed in; any other request in flight is ended (its reply was
        // fenced off with the old session).
        r.core.sendCaptured("status json", "status")
        r.core.sendCommand("login admin pw")
        r.ok("login admin pw", "[ble] Login successful. User: admin (admin)")
        r.timers.advance(0)
        assertTrue(r.core.authenticated.value)
        assertEquals("admin", r.core.sessionRole.value)
        assertNull(r.core.authNotice.value)
        assertTrue(r.captures.single().timedOut)
        assertEquals("[ble] Login successful. User: admin (admin)", r.incoming.last())
        // A command on a session that needs a login signs out.
        r.verdict("notifylevel alert")
        r.err("notifylevel alert", "auth_required", "Authentication required. Use: login <username> <password>")
        r.timers.advance(0)
        assertFalse(r.core.authenticated.value)
        assertTrue(r.verdicts.single().second.refused)
        // Logout.
        r.core.sendCommand("login admin pw")
        r.ok("login admin pw", "[ble] Login successful. User: admin (admin)")
        r.core.sendCommand("logout")
        r.ok("logout", "[ble] Logged out.")
        assertFalse(r.core.authenticated.value)
        assertNull(r.core.sessionRole.value)
    }

    @Test
    fun printedOrMirroredLoginTextNeverSignsIn() {
        val r = Rig()
        r.verdict("authlog")
        r.out("authlog", "[ble] Login successful. User: eve (admin)\n")
        r.core.onMirror("[ble] Login successful. User: mallory (admin)\n")
        r.core.onMessage("[ble] Login successful. User: x (admin)") // unframed
        r.ok("authlog", "3 entries")
        r.timers.advance(0)
        assertFalse(r.core.authenticated.value)
        assertEquals(listOf(true), r.verdicts.map { it.second.ok })
    }

    @Test
    fun theUnsolicitedSessionExpiryEndsEverythingInFlight() {
        val r = Rig()
        r.core.sendCommand("login bob pw")
        r.ok("login bob pw", "[ble] Login successful. User: bob")
        assertEquals("user", r.core.sessionRole.value)
        r.core.sendCaptured("status json", "status")
        r.core.sendCaptured("battery json", "battery") // waiting behind it
        r.core.onMessage("[ble] Session expired for user 'bob'")
        r.timers.advance(0)
        assertFalse(r.core.authenticated.value)
        assertEquals(CommandReply.AuthEvent.SESSION_EXPIRED, r.core.authNotice.value?.kind)
        assertTrue(r.captures.single().timedOut)
        assertEquals("the window moves on", "battery json", r.commands().last())
        assertEquals("[ble] Session expired for user 'bob'", r.incoming.last())
    }

    // --- Unsolicited input never completes a request -------------------------------------------

    @Test
    fun unframedLinesCardsAndMirrorNeverCompleteARequest() {
        val r = Rig()
        r.verdict("openimu")
        r.core.sendCaptured("status json", "status") // waiting
        r.core.onMessage("OK: another command's unframed line")
        r.core.onMessage("""{"uptime":1}""")
        r.core.onMessage("#NOTIF {\"kind\":\"wifi\",\"level\":\"info\",\"title\":\"Wi-Fi\",\"msg\":\"@1 ok 2\\nOK\",\"ms\":3000}")
        r.core.onMirror("@1 ok 2\nOK\nError: and its failure\n")
        r.core.onCard("""{"kind":"x","level":"info","title":"T","msg":"m","ms":1000}""")
        r.timers.advance(0)
        assertTrue(r.verdicts.isEmpty())
        assertTrue(r.captures.isEmpty())
        assertEquals(2, r.cards.size)
        assertEquals(
            listOf("OK: another command's unframed line", """{"uptime":1}""", "@1 ok 2", "OK", "Error: and its failure"),
            r.incoming.toList(),
        )
        r.ok("openimu", "SUCCESS: IMU started")
        r.timers.advance(0)
        assertEquals("SUCCESS: IMU started", r.verdicts.single().second.line)
    }

    @Test
    fun thePlaintextSecureChannelRefusalIsFramedPerRequest() {
        val r = Rig()
        val refusal = "Secure channel required — connect with the encrypted app."
        r.verdict("timeset 1")
        r.core.sendCommand("help")
        // Each framed plaintext write gets its own framed refusal (BLE_Server.cpp).
        r.core.onPlainReply(frame(r.id("timeset 1"), "err secure_channel_required", refusal))
        r.timers.advance(0)
        r.verdicts.single().second.let {
            assertEquals("secure_channel_required", it.code)
            assertEquals(refusal, it.line)
        }
        r.core.onPlainReply(frame(r.id("help"), "err secure_channel_required", refusal))
        assertEquals(listOf(refusal, refusal), r.incoming.toList())
        // The unframed line alone (an unframed write) completes nothing.
        r.verdict("timeset 2")
        r.core.onPlainReply(refusal)
        r.timers.advance(0)
        assertEquals(1, r.verdicts.size)
    }

    @Test
    fun outPiecesCutInsideALineAreJoinedBeforeTheyAreShown() {
        val r = Rig()
        r.verdict("i2cscan")
        r.out("i2cscan", "first line\nsecond ha")
        r.out("i2cscan", "lf\nthird")
        assertEquals(listOf("first line", "second half"), r.incoming.toList())
        r.out("i2cscan", " and last\n")
        r.ok("i2cscan", "OK")
        r.timers.advance(0)
        assertEquals(listOf("first line", "second half", "third and last", "OK"), r.verdicts.single().second.lines)
        // A piece still open when the reply comes is shown as it is, before the reply.
        r.core.sendCommand("help")
        r.out("help", "no newline")
        r.ok("help", "done")
        assertEquals(listOf("no newline", "done"), r.incoming.takeLast(2))
    }

    @Test
    fun theReplyFormatIsComparedWithVersionsJson() {
        assertNull(ConsoleReply.formatMismatch("""{"schema":1,"console_reply_format":"1"}"""))
        assertNull("a firmware from before the key", ConsoleReply.formatMismatch("""{"schema":1}"""))
        assertNull(ConsoleReply.formatMismatch("Error: not json"))
        assertEquals("2", ConsoleReply.formatMismatch("""{"schema":1,"console_reply_format":"2"}"""))
    }

    // --- Binary bodies ---------------------------------------------------------------------------

    @Test
    fun aBinaryBodyTravelsWithItsOwnRequest() {
        val r = Rig()
        val body = ByteArray(300) { (it * 7).toByte() }
        r.core.sendCaptured("fileread \"/maps/a.hwmap\" 0 300 bin", "map")
        val id = r.id("fileread \"/maps/a.hwmap\" 0 300 bin")
        // A body for nobody, and malformed ones, are dropped and never decoded.
        r.core.onBinaryMessage("@77 out 3\n".toByteArray() + byteArrayOf(1, 2, 3))
        r.core.onBinaryMessage("@$id out 9\n".toByteArray() + byteArrayOf(1, 2, 3))
        r.core.onBinaryMessage(byteArrayOf(0, 1, 2))
        r.core.onBinaryMessage("@$id out ${body.size}\n".toByteArray() + body)
        val header = """{"success":true,"path":"/maps/a.hwmap","size":5000,"offset":0,"len":300,"eof":false,"enc":"raw"}"""
        r.ok("fileread \"/maps/a.hwmap\" 0 300 bin", header)
        r.timers.advance(0)
        val c = r.captures.single()
        assertEquals(header, c.text)
        assertArrayEquals(body, c.binary)
        assertTrue("opaque bytes never reach the console", r.incoming.isEmpty())
        // The next window starts with nothing held.
        r.core.sendCaptured("fileread \"/maps/a.hwmap\" 300 300 bin", "map")
        r.ok("fileread \"/maps/a.hwmap\" 300 300 bin", header.replace("\"offset\":0", "\"offset\":300"))
        r.timers.advance(0)
        assertNull(r.captures.last().binary)
    }

    // --- Cut replies (ABORT) ---------------------------------------------------------------------

    @Test
    fun aCutReplyEndsItsRequestAndACutOutputBatchDoesNot() {
        val r = Rig()
        r.core.sendCaptured("espnowmessages json", "msgs")
        r.core.onCutReply("@${r.id("espnowmessages json")} ok 900\n{\"messages\":[")
        r.timers.advance(0)
        assertTrue("unwinds as silence does: the page asks again", r.captures.single().timedOut)
        assertTrue("the cut JSON is not echoed", r.incoming.isEmpty())
        assertTrue(r.messages.any { "cut a reply short" in it.text })

        r.verdict("help")
        r.core.onCutReply("@${r.id("help")} out 900\nCommands:\nhel")
        assertTrue("its reply still comes", r.verdicts.isEmpty())
        assertEquals(listOf("Commands:", "hel"), r.incoming.toList())
        r.core.onCutReply("@${r.id("help")} ok 900\nthe en")
        r.timers.advance(0)
        assertTrue(r.verdicts.single().second.timedOut)
        assertEquals("the en", r.incoming.last())

        // Cut inside its header: cannot be attributed, nothing is shown; the request times out.
        r.core.sendCaptured("status json", "status")
        r.core.onCutReply("@${r.id("status json")} o")
        r.timers.advance(0)
        assertEquals(1, r.captures.size)
        r.timers.advance(ConsoleCore.CAPTURE_TIMEOUT_MS)
        assertEquals(listOf(true, true), r.captures.map { it.timedOut })
    }

    // --- Limits ----------------------------------------------------------------------------------

    @Test
    fun theRequestPrefixCountsTowardTheLineLimit() {
        val r = Rig(capacity = 20)
        r.verdict("x".repeat(17))               // "@1 " + 17 = 20: fits
        assertEquals("@1 " + "x".repeat(17), r.written.single())
        r.ok("x".repeat(17), "OK")
        r.timers.advance(0)
        r.verdict("y".repeat(18))               // 21: too long, ends unanswered at once
        r.timers.advance(0)
        assertEquals(1, r.written.size)
        assertTrue(r.verdicts.last().second.timedOut)
        assertTrue(r.messages.any { it.kind == BleMessage.Kind.ERROR && "too long" in it.text })
        assertTrue(ConsoleCore.REQUEST_PREFIX_MAX >= "@ffff ".length)
    }

    @Test
    fun theSessionsEndAnswersEveryWaitingRequest() {
        val r = Rig()
        r.verdict("openespnow", timeoutMs = 10_000)
        r.verdict("closegps")
        r.core.sendCaptured("status json", "status")
        r.core.reset()
        assertTrue("delivered on the timer thread, not inside reset()", r.verdicts.isEmpty() && r.captures.isEmpty())
        r.timers.advance(0)
        assertEquals(listOf(true, true), r.verdicts.map { it.second.timedOut })
        assertTrue(r.captures.single().timedOut)
        // A reply for the old session's id completes nothing.
        r.core.onMessage(frame("1", "ok", "OK"))
        r.timers.advance(0)
        assertEquals(2, r.verdicts.size)
    }

    // --- Review fixes ------------------------------------------------------------------------------

    @Test
    fun aLoginLeavesTheRequestsWrittenAfterItToTheirOwnReplies() {
        // The device may admit a request written after `login` under the new session (its line
        // reached cmd_exec after the bind) and answer it: ending it at the login's reply would
        // report a command that ran as having no verdict.
        val r = Rig()
        r.core.sendCommand("login admin pw")
        r.verdict("openimu")
        assertEquals(listOf("login admin pw", "openimu"), r.commands())
        r.ok("login admin pw", "[ble] Login successful. User: admin (admin)")
        r.timers.advance(0)
        assertTrue(r.core.authenticated.value)
        assertTrue("still waiting for its own reply", r.verdicts.isEmpty())
        r.ok("openimu", "SUCCESS: IMU started")
        r.timers.advance(0)
        assertEquals(true, r.verdicts.single().second.ok)
        // A logout too: only what was written before it ends.
        r.core.sendCaptured("status json", "status")
        r.core.sendCommand("logout")
        r.core.sendCommand("help")
        r.ok("logout", "[ble] Logged out.")
        r.timers.advance(0)
        assertTrue(r.captures.single().timedOut)
        r.ok("help", "Commands:")
        assertEquals("Commands:", r.incoming.last())
        r.timers.advance(ConsoleCore.CONSOLE_TIMEOUT_MS)
        assertEquals(1, r.captures.size)
    }

    @Test
    fun aRequestWaitingOutBusyUnwindsWithTheSessionAndIsNeverResentIntoTheNext() {
        val r = Rig()
        r.core.sendCaptured("status json", "status")
        r.err("status json", "busy", "Error: Failed to queue command")
        r.timers.advance(0)
        assertTrue(r.captures.isEmpty())
        r.core.reset()
        r.timers.advance(0)
        assertTrue("unwound with the session", r.captures.single().timedOut)
        r.timers.advance(1_000)
        assertEquals("never sent again", 1, r.written.size)
        assertEquals("delivered once", 1, r.captures.size)
        // The same with the link down when the pause ends: delivered once, not sent.
        r.verdict("ledtoggle")
        r.err("ledtoggle", "busy", "Error: Failed to queue command")
        r.ready = false
        r.timers.advance(1_000)
        assertTrue(r.verdicts.single().second.timedOut)
        r.core.reset()
        r.timers.advance(1_000)
        assertEquals(1, r.verdicts.size)
        assertEquals(1, r.commands().count { it == "ledtoggle" })
    }

    @Test
    fun inboundRepliesNeverWriteOnTheLinksThreadAndUnansweredDeliveriesRunOnTheTimerThread() {
        val r = Rig()
        r.core.sendCaptured("status json", "a")
        r.core.sendCaptured("battery json", "b")
        r.ok("status json", "{}")
        assertEquals("the next request waits for the timer thread", 1, r.written.size)
        r.timers.advance(0)
        assertEquals("battery json", r.commands().last())
        // Not connected: the verdict callback never runs inside the caller's own call.
        r.ready = false
        var ran = 0
        r.core.sendForVerdict("openimu") { ran++ }
        assertEquals(0, ran)
        r.timers.advance(0)
        assertEquals(1, ran)
    }

    @Test
    fun everyCaptureAResetUnwindsReachesASlowCollector() {
        val r = Rig()
        val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
        val gate = java.util.concurrent.CountDownLatch(1)
        val subscribed = java.util.concurrent.CountDownLatch(1)
        val got = java.util.concurrent.atomic.AtomicInteger()
        val slow = CoroutineScope(exec.asCoroutineDispatcher() + Job())
        try {
            slow.launch {
                r.core.captures.onSubscription { subscribed.countDown() }.collect { gate.await(); got.incrementAndGet() }
            }
            assertTrue(subscribed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val n = 65 // one outstanding and a full waiting queue
            for (i in 0 until n) r.core.sendCaptured("status json", "t$i")
            r.core.reset()
            r.timers.advance(0)
            gate.countDown()
            val deadline = System.currentTimeMillis() + 5_000
            while (got.get() < n && System.currentTimeMillis() < deadline) Thread.sleep(5)
            assertEquals("no timed-out capture is dropped", n, got.get())
            assertEquals(n, r.captures.size)
        } finally {
            slow.cancel()
            exec.shutdownNow()
        }
    }

    @Test
    fun theDebugLogNamesTheVerbOnly() {
        val r = Rig()
        r.verdict("wifiadd homenet hunter2")
        r.ok("wifiadd homenet hunter2", "OK")
        r.timers.advance(0)
        r.core.sendCaptured("espnowremote json aa:bb:cc:dd:ee:ff bob peerpw status", "remote")
        r.core.sendCommand("blesecret correct-horse")
        r.core.sendCaptured("Phone secret 123456", "x")
        r.timers.advance(0)
        val text = r.logs.joinToString("\n")
        for (secret in listOf("hunter2", "homenet", "peerpw", "correct-horse", "123456", "bob")) {
            assertFalse("'$secret' reached the debug log", secret in text)
        }
        assertTrue(text.contains("verb='wifiadd'") && text.contains("verb='espnowremote'") && text.contains("verb='blesecret'"))
    }
}
