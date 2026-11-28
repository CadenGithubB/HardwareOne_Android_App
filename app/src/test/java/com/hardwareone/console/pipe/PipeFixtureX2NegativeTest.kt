package com.hardwareone.console.pipe

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Firmware fixture X2, `phone_pipe_v2_negative.json` (131 vectors, inner protocol 1 with the 1.0
 * extension rules; copied verbatim from hardwareone-idf `tools/ble_secure/fixtures/`, SHA-256
 * checked), every vector checked ([x2EveryVectorIsChecked] fails on a vector nobody handles). The
 * checks follow the firmware's reference phone (`hw1peer/tests/test_x2.py`) group for group, on
 * Android's own [PipeSecureChannel] and [PipeSession] through [V2Link]:
 *
 *  - **P4 to phone** (`contract`, `contract_synthetic`): the answer the phone owes. Each is replayed
 *    into a session from X2's `base` point (the MTU-247 X1 session after frame 4, 5 or 6), and the
 *    session must give exactly the owed answer: a refusal code, CLOSE_ACK on a refused, reset or
 *    unknown-reason CLOSE, UNSUPPORTED for an unknown op, the end the P4's RESET asks for, or a
 *    BAD_PROTOCOL / MUST_UNDERSTAND failure. Phone frames the vector itself records are matched
 *    byte for byte. The outer-layer ones end in the channel before any session exists.
 *  - **Phone to P4** (`p4_production`): what the production P4 did with a phone frame. The
 *    phone-side rule is the converse: the session builds the legal frames byte for byte
 *    ([BYTES]) and never builds the illegal ones ([NEVER]: the session's own frame differs from
 *    the vector's in exactly the field the vector broke, cut or grew, or the control that would
 *    build it refuses), or the vector is outer/GATT-only ([OUTER]: checked against the channel
 *    and [PipeAttPolicy]).
 *
 * The regenerated fixture's prose labels now match its machine fields and the reference phone:
 * `p4_hello_v1` (a pre-1.0 P4's 12-byte HELLO under header byte 1) expects BAD_PROTOCOL, which is
 * what `inner.py` and Android do; `hello_ack_v1_header` and `inner_version_1_after_ready` are the
 * session's own frames ([BYTES]); `version_reset_after_ready` is what [PipeSession.endSession] (2)
 * builds ([BYTES], an ordinary peer reset on the P4).
 */
class PipeFixtureX2NegativeTest {

    private class Vector(val o: JSONObject) {
        val id: String = o.getString("id")
        val source: String = o.getString("source")
        val stage: String = o.getString("stage")
        val frames: List<FxFrame> = framesOf(o.getJSONArray("frames"))
        val phone: List<FxFrame> get() = frames.filter { !it.fromP4 }
        val p4: List<FxFrame> get() = frames.filter { it.fromP4 }
    }

    private companion object {
        const val SHA256 = "78a955343bb9a8f8b1e510f948e899c22b78f7453bb4327000fb83064601688d"
        const val CONTRACT = "contract"
        const val SYNTHETIC = "synthetic"
        const val BYTES = "bytes"
        const val NEVER = "never"
        const val OUTER = "outer"
        const val P4_HELLO_V1 = "p4_hello_v1"

        val vectors: Map<String, Vector> by lazy {
            val a = X2.json.getJSONArray("vectors")
            (0 until a.length()).map { Vector(a.getJSONObject(it)) }.associateBy { it.id }
        }
        /** The X2 generator's PING cookie. */
        val COOKIE = hex("09080706")
        val X1_247: List<FxFrame> by lazy { x1Frames(247) }
    }

    private val checks = LinkedHashMap<String, Pair<String, (Vector) -> Unit>>()

    private fun check(kind: String, vararg ids: String, fn: (Vector) -> Unit) {
        for (id in ids) {
            assertTrue("unknown vector $id", id in vectors)
            assertTrue("checked twice: $id", id !in checks)
            checks[id] = kind to fn
        }
    }

    private fun runGroup(kind: String): Int {
        register()
        var ran = 0
        for ((id, c) in checks) if (c.first == kind) {
            try {
                c.second(vectors.getValue(id))
            } catch (e: AssertionError) {
                throw AssertionError("vector $id: ${e.message}", e)
            }
            ran++
        }
        return ran
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun cookies(vararg c: ByteArray) = FixedRandom(ArrayDeque(c.toList()))

    /**
     * X2's base point on the MTU-247 X1 session: the P4 HELLO (frame 5) delivered and, with
     * [throughHelloAck], the phone HELLO_ACK (frame 6) sent and checked byte for byte.
     */
    private fun pipeBase(
        throughHelloAck: Boolean = true,
        relayOn: Boolean = true,
        consoleWanted: Boolean = true,
        answer: (PipeTarget) -> PipeError? = { null },
        acceptAtOnce: Set<Int> = emptySet(),
        random: FixedRandom = FixedRandom(),
    ): V2Link {
        val link = V2Link(247, X1_247[4].t, relayOn, consoleWanted, answer, acceptAtOnce, random)
        if (throughHelloAck) {
            val hello = X1_247[5]
            val ack = X1_247[6]
            assertTrue(link.p4(hello.value, hello.t))
            val sent = link.step(ack.t)
            assertTrue("HELLO_ACK differs from X1 frame 6", sent != null && sent.value.contentEquals(ack.value))
            link.sent.clear()
        }
        return link
    }

    /** The pipe_hello base for a phone answer: the P4's pipe HELLO (X1 frame 5) delivered. */
    private fun helloLink(relayOn: Boolean = true, consoleWanted: Boolean = true): V2Link {
        val link = pipeBase(throughHelloAck = false, relayOn = relayOn, consoleWanted = consoleWanted)
        assertTrue(link.p4(X1_247[5].value, X1_247[5].t))
        return link
    }

    /**
     * Plays [v] against [link]: P4 frames at their `t_ms` ([pre] runs just before one), [actions]
     * at the time of the phone frame they cause, the session stepped every millisecond in between
     * and [settle] ms after.
     */
    private fun scenario(
        link: V2Link, v: Vector, actions: Map<Int, (PipeSession, Long) -> Unit> = emptyMap(),
        pre: Map<Int, (PipeSession, Long) -> Unit> = emptyMap(), start: Long = 91, settle: Long = 400,
    ): V2Link {
        var t = start
        for (f in v.frames) {
            while (t < f.t) link.step(t++)
            if (f.fromP4) {
                pre[f.i]?.invoke(link.session, t)
                link.p4(f.value, t)
            } else {
                actions[f.i]?.invoke(link.session, t)
            }
        }
        link.run(t, t + settle)
        return link
    }

    private fun synthetic(v: Vector): V2Link =
        if (v.stage == "pipe_hello") scenario(V2Link(247, X1_247[4].t), v, start = 61) else scenario(pipeBase(), v)

    private fun assertSent(link: V2Link, expected: List<FxFrame>, id: String) {
        assertTrue("$id: sent ${link.sent.size} < ${expected.size}", link.sent.size >= expected.size)
        for ((mine, theirs) in link.sent.zip(expected)) {
            assertEquals("$id frame ${theirs.i} inner", toHex(theirs.inner!!), toHex(mine.inner))
            assertEquals("$id frame ${theirs.i} value", toHex(theirs.value), toHex(mine.value))
        }
    }

    private fun ops(link: V2Link, from: Int = 0) = link.sent.drop(from).map { Triple(it.frame.op, it.frame.id, toHex(it.frame.body)) }

    private fun endedFailed(s: PipeSession, error: PipeError = PipeError.BAD_PROTOCOL): Boolean =
        s.state == PipeSession.State.FAILED && s.endKind == PipeSession.EndKind.FAILED && s.error == error

    private fun differsOnlyAt(mine: ByteArray, theirs: ByteArray, positions: Set<Int>): Boolean =
        mine.size == theirs.size && mine.indices.filter { mine[it] != theirs[it] }.toSet() == positions

    private fun myPing(seq: Long, cookie: ByteArray = COOKIE) = rawFrame(Op.PING, 0, seq, F_BOTH, cookie)

    private fun failureFrame(s: PipeSession): ByteArray? {
        val out = ByteArray(32)
        val n = s.failureFrame(out)
        return if (n == 0) null else out.copyOf(n)
    }

    /** The outer DATA counter of a value (big endian, bytes 1..8). */
    private fun counterOf(value: ByteArray): Long {
        var c = 0L
        for (k in 1..8) c = (c shl 8) or (value[k].toLong() and 0xff)
        return c
    }

    private fun le32h(v: Long) = toHex(le32(v))
    private fun le16h(v: Int) = toHex(le16(v))

    private fun channel(psk: ByteArray = X1.hexOf("psk_hex"), key: ByteArray = X1.hexOf("phone_private_key_hex")) =
        PipeSecureChannel(psk, FixedRandom(), key)

    // ---- the checks ---------------------------------------------------------------------------

    private var registered = false

    private fun register() {
        if (registered) return
        registered = true
        contract()
        synthetics()
        bytes()
        never()
        outer()
    }

    private fun contract() {
        check(CONTRACT, "console_open_while_unwanted") { v ->
            // The phone's LINK_STATE 0 crossed the P4's console OPEN: OPEN_ERR 16, then CLOSE_ACK for
            // the CLOSE 4 that crossed the refusal (an ID the phone refused: reasons 0..5 accepted).
            val (opened, state, close) = v.frames
            val link = pipeBase()
            link.session.setConsoleWanted(false)
            link.session.setRelayOn(false)
            link.run(91, state.t + 1)
            assertSent(link, listOf(state), v.id)
            assertTrue(link.p4(opened.value, state.t + 1))
            assertTrue(link.p4(close.value, close.t))
            link.run(close.t, close.t + 1500)
            val out = ops(link, 1)
            assertEquals(listOf(Triple(Op.OPEN_ERR, 1, le16h(16)), Triple(Op.CLOSE_ACK, 1, "")), out.take(2))
            // A LINK_STATE with the current flags follows the 16, 1 s after the last one was queued.
            assertEquals(Triple(Op.LINK_STATE, 0, le32h(0)), out[2])
            assertEquals(91 + PipeWire.LINK_STATE_SPACING_MS, link.sent[3].t)
            assertEquals(4, link.sent.size)
            assertEquals(PipeSession.State.READY, link.session.state)
            assertEquals(emptyList<Int>(), link.console.opens)
        }
        check(CONTRACT, "console_close_2_after_reset_1") { v ->
            val link = scenario(pipeBase(), v, actions = mapOf(2 to { s, _ -> s.consoleReset(PipeError.BAD_PROTOCOL) }))
            assertSent(link, v.phone, v.id) // OPEN_OK 4096, RESET 1
            val ack = link.sent[2].frame
            assertEquals(listOf(Op.CLOSE_ACK, 1, 3L, ""), listOf(ack.op, ack.id, ack.seq, toHex(ack.body)))
            assertEquals(4L, counterOf(link.sent[2].value))
            assertEquals(listOf(Triple(1, PipeSession.EndHow.LOCAL_RESET, 1)), link.console.endList())
            assertEquals(PipeSession.State.READY, link.session.state)
            assertEquals(3, link.sent.size)
        }
        check(CONTRACT, "relay_open_while_relay_off") { v ->
            // Relay switched off just before the OPEN: the session refuses it by itself.
            var link = scenario(pipeBase(), v, pre = mapOf(0 to { s, _ -> s.setRelayOn(false) }))
            assertEquals(listOf(Triple(Op.OPEN_ERR, 1, le16h(16)), Triple(Op.LINK_STATE, 0, le32h(PipeWire.PHONE_CONSOLE_WANTED.toLong()))), ops(link))
            assertEquals(emptyList<PipeTarget>(), link.admitted)
            assertEquals(PipeSession.State.READY, link.session.state)
            // Relay on but no destination: admission refuses with 16; the LINK_STATE still follows.
            link = scenario(pipeBase(answer = { PipeError.SERVICE_OFF }), v)
            assertEquals(listOf(Triple(Op.OPEN_ERR, 1, le16h(16)), Triple(Op.LINK_STATE, 0, le32h(3))), ops(link))
            assertEquals(PipeSession.State.READY, link.session.state)
        }
        check(CONTRACT, "tampered_confirm_ack", "zero_device_public_key", "p4_reject") { v ->
            // Outer handshake failures: the channel fails and no inner session ever starts.
            val frames = X1_247
            val phone = channel()
            assertArrayEquals(frames[1].value, phone.hello())
            if (v.id != "zero_device_public_key") {
                val r = phone.receive(frames[2].value)
                assertTrue(r is PipeSecureChannel.Rx.Reply && r.value.contentEquals(frames[3].value))
            }
            val rx = phone.receive(v.frames[0].value)
            if (v.id == "p4_reject") assertTrue(rx is PipeSecureChannel.Rx.Rejected) else assertEquals(PipeSecureChannel.Rx.Invalid, rx)
            assertEquals(PipeSecureChannel.State.FAILED, phone.state)
            assertEquals(PipeSecureChannel.Failure.AUTH, phone.failure)
        }
        check(CONTRACT, "p4_reject_version", "hello_ack_version_2") { v ->
            // The outer channel's version (REJECT 05 04 01, or a HELLO_ACK naming version 2): the
            // channel fails as VERSION, never AUTH, no inner session starts and no cooldown applies.
            assertFalse(v.o.getBoolean("android_auth_cooldown"))
            val phone = channel()
            assertArrayEquals(X1_247[1].value, phone.hello())
            val rx = phone.receive(v.frames[0].value)
            if (v.id == "p4_reject_version") {
                assertTrue(rx is PipeSecureChannel.Rx.Rejected)
                rx as PipeSecureChannel.Rx.Rejected
                assertEquals(PipeSecureChannel.REJECT_VERSION, rx.reason)
                assertEquals(PipeSecureChannel.CHANNEL_VERSION, rx.deviceVersion)
            } else {
                assertEquals(PipeSecureChannel.Rx.Version, rx)
            }
            assertEquals(PipeSecureChannel.State.FAILED, phone.state)
            assertEquals(PipeSecureChannel.Failure.VERSION, phone.failure)
            assertNull(phone.seal(byteArrayOf(1)))
        }
        check(CONTRACT, "replayed_p4_data") { v ->
            val link = pipeBase()
            assertEquals(PipeSecureChannel.Rx.Invalid, link.channel.receive(v.frames[0].value))
            assertEquals(PipeSecureChannel.Failure.AUTH, link.channel.failure)
            assertEquals(PipeSession.State.READY, link.session.state) // untouched: the engine disconnects on the channel failure
        }
    }

    private fun synthetics() {
        check(SYNTHETIC, P4_HELLO_V1) { v ->
            // A pre-1.0 P4's 12-byte HELLO (no capability word) under header byte 1: shorter than 16,
            // so BAD_PROTOCOL before any HELLO_ACK (nothing sent, no failure frame).
            assertTrue(v.o.getString("expected").startsWith("BAD_PROTOCOL"))
            val link = synthetic(v)
            assertEquals(emptyList<V2Link.Sent>(), link.sent)
            assertTrue(endedFailed(link.session))
            assertFalse(link.session.helloAckSent)
            assertNull("no HELLO_ACK went out: nothing safe to send", failureFrame(link.session))
            // Only another version byte gets the version signal: the v1-header RESET 2, byte for
            // byte X2's version_reset_v1_header value.
            val other = V2Link(247, X1_247[4].t)
            val hello = WireFrame(v.frames[0].inner!!).bytes.copyOf().also { it[0] = 2 }
            assertTrue(other.p4Inner(hello, 90))
            other.run(90, 91)
            assertEquals(listOf(toHex(PipeWire.versionReset())), other.sent.map { toHex(it.inner) })
            assertEquals(toHex(vectors.getValue("version_reset_v1_header").frames[0].value), toHex(other.sent[0].value))
            assertEquals(PipeSession.EndKind.VERSION, other.session.endKind)
            assertEquals(PipeError.UNSUPPORTED_VERSION, other.session.error)
        }
        check(SYNTHETIC, "p4_hello_bad_flag_bit", "p4_hello_longer") { v ->
            // An unknown ordinary flag bit, unknown caps bits and bytes after the caps are ignored.
            val link = synthetic(v)
            val s = link.session
            assertEquals(listOf(Op.HELLO_ACK), link.sent.map { it.frame.op })
            assertEquals(PipeSession.State.READY, s.state)
            assertEquals(PipeWire.P4_CONSOLE_OFFERED, s.deviceFlags)
            assertEquals(3L, s.caps)
            if (v.id == "p4_hello_longer") assertEquals(0x83L, s.deviceCaps)
        }
        check(SYNTHETIC, "p4_open_console_without_cap", "p4_open_relay_without_cap") { v ->
            // An OPEN for a stream whose capability is not in the common word (the P4 announced relay
            // only, or console only): OPEN_ERR 16, as for a service that is off; the session goes on.
            val link = synthetic(v)
            val s = link.session
            assertEquals(listOf(Triple(Op.HELLO_ACK, 0, toHex(link.sent[0].frame.body)), Triple(Op.OPEN_ERR, 1, le16h(16))), ops(link).take(2))
            assertEquals(PipeSession.State.READY, s.state)
            assertEquals(if (v.id == "p4_open_console_without_cap") PipeWire.CAP_RELAY else PipeWire.CAP_CONSOLE, s.caps)
            assertTrue(link.console.opens.isEmpty())
            assertEquals(emptyList<PipeTarget>(), link.admitted)
        }
        check(SYNTHETIC, "p4_hello_must_understand_flag") { v ->
            val link = synthetic(v)
            assertTrue(link.sent.isEmpty() && endedFailed(link.session, PipeError.MUST_UNDERSTAND))
            assertNull("no HELLO_ACK went out: nothing safe to send", failureFrame(link.session))
        }
        check(SYNTHETIC, "console_open_len_1", "fin_on_console_from_p4") { v ->
            val link = synthetic(v)
            val s = link.session
            assertTrue("${s.endKind} ${s.error}", endedFailed(s))
            assertEquals(toHex(rawFrame(Op.RESET, 0, s.txSequence, F_BOTH, le16(1))), toHex(failureFrame(s)!!))
            if (v.id == "fin_on_console_from_p4") {
                assertEquals(listOf(Op.OPEN_OK), link.sent.map { it.frame.op })
                assertEquals(listOf(Triple(1, PipeSession.EndHow.SESSION, 1)), link.console.endList())
            }
        }
        check(SYNTHETIC, "link_state_must_understand_from_p4", "p4_header_must_understand") { v ->
            // A must-understand bit (flag byte 0xC0, header flags 0xF0): the failure frame is RESET 19.
            val link = synthetic(v)
            val s = link.session
            assertTrue("${s.endKind} ${s.error}", endedFailed(s, PipeError.MUST_UNDERSTAND))
            assertEquals(toHex(rawFrame(Op.RESET, 0, s.txSequence, F_BOTH, le16(19))), toHex(failureFrame(s)!!))
        }
        check(SYNTHETIC, "console_close_reason_6_from_p4", "relay_close_reason_2_from_p4") { v ->
            // A CLOSE reason the phone does not know closes the stream with an error: CLOSE_ACK.
            val link = synthetic(v)
            val last = link.sent.last().frame
            assertEquals(listOf(Op.CLOSE_ACK, 1), listOf(last.op, last.id))
            assertEquals(PipeSession.State.READY, link.session.state)
            if (v.id.startsWith("console")) {
                assertEquals(listOf(Triple(1, PipeSession.EndHow.PEER_CLOSE, 6)), link.console.endList())
            } else {
                assertEquals(listOf(1 to "close:2"), link.relayEnds())
                assertTrue(link.ends.single().byPeer)
            }
        }
        check(SYNTHETIC, "link_state_bad_flag_bit_from_p4") { v ->
            val link = synthetic(v)
            assertTrue(link.sent.isEmpty())
            assertEquals(PipeSession.State.READY, link.session.state)
            assertEquals(1, link.session.deviceFlags)
        }
        check(SYNTHETIC, "p4_reset_19", "p4_reset_unknown_code_42") { v ->
            // The P4's stream-0 RESET ends the session with its code, a known one or not.
            val link = synthetic(v)
            val s = link.session
            assertEquals(PipeSession.EndKind.PEER_RESET, s.endKind)
            if (v.id == "p4_reset_19") {
                assertEquals(PipeError.MUST_UNDERSTAND, s.error)
                assertEquals(19, s.errorCode)
            } else {
                assertEquals(PipeError.OTHER, s.error)
                assertEquals(42, s.errorCode)
            }
            assertNull(failureFrame(s))
        }
        check(SYNTHETIC, "p4_unknown_op") { v ->
            // An op the phone does not know: UNSUPPORTED {op, 0, stream}; the session continues. The
            // sealed value is X2's phone_unsupported_answer phone value, byte for byte.
            val link = synthetic(v)
            assertEquals(listOf(Triple(Op.UNSUPPORTED, 0, "40000000")), ops(link))
            assertEquals(toHex(vectors.getValue("phone_unsupported_answer").phone[0].value), toHex(link.sent[0].value))
            assertEquals(PipeSession.State.READY, link.session.state)
            assertEquals(1, link.session.unknownSkipped)
        }
        check(SYNTHETIC, "p4_header_reserved_ignored") { v ->
            val link = synthetic(v)
            assertEquals(listOf(Triple(Op.PONG, 0, le32h(7))), ops(link))
            assertEquals(PipeSession.State.READY, link.session.state)
        }
        check(SYNTHETIC, "console_open_port_2") { v ->
            val link = synthetic(v)
            assertEquals(listOf(Triple(Op.OPEN_ERR, 1, le16h(17))), ops(link))
            assertEquals(PipeSession.State.READY, link.session.state)
            assertTrue(link.console.opens.isEmpty())
        }
        check(SYNTHETIC, "second_console_open") { v ->
            val link = synthetic(v)
            assertEquals(listOf(Triple(Op.OPEN_OK, 1, le32h(4096)), Triple(Op.OPEN_ERR, 2, le16h(9))), ops(link))
            assertEquals(PipeSession.State.READY, link.session.state)
            assertEquals(1, link.session.consoleId)
            assertTrue(link.console.ends.isEmpty())
        }
        check(SYNTHETIC, "third_relay_open") { v ->
            val link = synthetic(v)
            assertEquals(listOf(Triple(Op.OPEN_ERR, 3, le16h(9))), ops(link))
            assertEquals(2, link.admitted.size)
            assertEquals(listOf(1, 2), link.session.streams.filter { it.live }.map { it.id })
            assertEquals(PipeSession.State.READY, link.session.state)
        }
    }

    private fun bytes() {
        check(BYTES, "version_reset_v1_header") { v ->
            // Android answers a HELLO under another inner version byte with the version signal.
            val link = pipeBase(throughHelloAck = false)
            val hello = X1_247[5].inner!!.copyOf().also { it[0] = 2 }
            assertTrue(link.p4Inner(hello, 90))
            link.run(90, 91)
            assertSent(link, v.phone, v.id)
            assertEquals(PipeSession.EndKind.VERSION, link.session.endKind)
            assertEquals(PipeSession.State.FAILED, link.session.state)
        }
        check(BYTES, "hello_ack_v1_header") { v ->
            // The session's own HELLO_ACK under the current header (version byte 1), accepted by the P4.
            val link = helloLink()
            link.run(90, 91)
            assertSent(link, v.phone, v.id)
            assertEquals("None", v.o.getString("p4_error"))
        }
        check(BYTES, "hello_ack_relay_off") { v ->
            val link = helloLink(relayOn = false)
            link.run(90, 91)
            assertSent(link, v.phone, v.id)
            assertEquals(PipeSession.State.READY, link.session.state)
            assertEquals(PipeWire.PHONE_CONSOLE_WANTED, link.session.localFlags)
        }
        check(BYTES, "counter_gap_allowed", "counter_2_pow_63") { v ->
            // The phone's PING (cookie from its random source) at the vector's outer counters; the
            // P4's PONG clears it.
            val link = pipeBase(random = cookies(COOKIE, COOKIE, COOKIE, COOKIE))
            var rx = 1L
            for (f in v.frames) {
                if (!f.fromP4) {
                    link.channel.setCountersForTest(counterOf(f.value), rx)
                    assertTrue(link.session.ping(f.t))
                    link.run(f.t, f.t + 1)
                    assertEquals(toHex(f.inner!!), toHex(link.sent.last().inner))
                    assertEquals(toHex(f.value), toHex(link.sent.last().value))
                } else {
                    assertTrue(link.session.pingOutstanding)
                    assertTrue(link.p4(f.value, f.t))
                    rx = counterOf(f.value)
                    assertFalse(link.session.pingOutstanding)
                }
            }
            assertEquals(PipeSession.State.READY, link.session.state)
            assertEquals(v.phone.size, link.random.pings)
        }
        check(BYTES, "inner_version_1_after_ready") { v ->
            // The session's own PING 1, byte for byte (inner and sealed value); the P4's PONG clears it.
            val link = pipeBase(random = cookies(COOKIE))
            assertTrue(link.session.ping(141))
            link.run(141, 142)
            assertSent(link, v.phone, v.id)
            assertTrue(link.p4(v.p4.single().value, v.p4.single().t))
            assertFalse(link.session.pingOutstanding)
            assertEquals(PipeSession.State.READY, link.session.state)
            assertTrue(v.o.getBoolean("session_continues"))
            assertEquals("None", v.o.getString("p4_error"))
        }
        check(BYTES, "session_reset_paused", "version_reset_after_ready", "session_reset_19") { v ->
            // endSession(code) with a legal code (18, 2, 19): the vector's stream-0 RESET exactly.
            val frame = v.phone.single()
            val code = PipeError.of(u16(frame.body, 0))!!
            val link = pipeBase()
            assertTrue(link.session.endSession(code))
            link.run(91, 200)
            assertSent(link, listOf(frame), v.id)
            assertEquals(PipeSession.EndKind.LOCAL_RESET, link.session.endKind)
            assertEquals(code, link.session.error)
        }
        check(BYTES, "phone_reset_stream_0") { v ->
            // RESET 13 on stream 0 is the phone's failure frame after a DEADLINE failure (150 s silence).
            val frame = v.phone.single()
            val link = pipeBase()
            link.session.tick(90 + PipeWire.SILENCE_MS)
            assertTrue(endedFailed(link.session, PipeError.DEADLINE))
            val reset = failureFrame(link.session)!!
            assertEquals(toHex(frame.inner!!), toHex(reset))
            assertEquals(toHex(frame.value), toHex(link.channel.seal(reset)!!))
        }
        check(BYTES, "link_state_relay_off") { v ->
            val link = pipeBase()
            link.session.setRelayOn(false)
            link.run(141, 142)
            assertSent(link, v.phone, v.id)
        }
        check(BYTES, "open_err_vpn", "late_close_for_ended_stream", "retired_close_reason_5", "retired_close_reason_6",
            "control_queue_13", "control_queue_13_then_14", "open_err_19") { v ->
            // Admission refuses (5: VPN, 7: connect failed, 19): the OPEN_ERR exactly. The phone never
            // sends CLOSE on an ID it refused, so the vectors' later phone CLOSEs are not ours; the
            // P4's CLOSE_ACKs for that retired ID are discarded and the session continues.
            val code = PipeError.of(u16(v.phone[0].body, 0))!!
            val link = scenario(pipeBase(answer = { code }), v)
            assertSent(link, v.phone.take(1), v.id)
            assertEquals(1, link.sent.size)
            assertEquals(PipeSession.State.READY, link.session.state)
            assertEquals(mapOf(code to 1), link.refused)
            assertEquals(listOf(1 to "open_err:${code.code}"), link.relayEnds())
        }
        check(BYTES, "open_err_service_off_relay") { v ->
            val link = scenario(pipeBase(), v, pre = mapOf(0 to { s, _ -> s.setRelayOn(false) }))
            assertSent(link, v.phone, v.id)
        }
        check(BYTES, "open_err_service_off_console") { v ->
            val link = scenario(pipeBase(), v, pre = mapOf(0 to { s, _ -> s.setConsoleWanted(false) }))
            assertSent(link, v.phone, v.id)
            assertEquals(Op.LINK_STATE, link.sent[1].frame.op)
            assertEquals(PipeSession.State.READY, link.session.state)
        }
        check(BYTES, "console_open_ok_4096", "console_stream_reset_1") { v ->
            val link = scenario(pipeBase(), v, actions = mapOf(2 to { s, _ -> s.consoleReset(PipeError.BAD_PROTOCOL) }))
            assertSent(link, v.phone, v.id)
            assertEquals(v.phone.size, link.sent.size)
            assertEquals(PipeSession.State.READY, link.session.state)
        }
        check(BYTES, "open_err_unsupported_console") { v ->
            // This vector's OPEN_ERR 17 is, byte for byte, the session's answer to a console OPEN on
            // port 2 (X2's synthetic console_open_port_2) at the same point of the session.
            var link = scenario(pipeBase(), vectors.getValue("console_open_port_2"))
            assertSent(link, v.phone, v.id)
            // The production OPEN (port 1, console wanted) is accepted instead.
            link = scenario(pipeBase(), v)
            assertEquals(Op.OPEN_OK, link.sent[0].frame.op)
        }
        check(BYTES, "console_close_reason_0", "console_close_reason_5") { v ->
            // The phone's console CLOSE 0/5 exactly; the P4's CLOSE_ACK ends it; LINK_STATE follows.
            val reason = u16(v.phone[1].body, 0)
            val link = scenario(pipeBase(), v, actions = mapOf(2 to { s, _ -> s.consoleClose(reason) }))
            assertSent(link, v.phone, v.id)
            assertEquals(listOf(Triple(1, PipeSession.EndHow.LOCAL_CLOSE, reason)), link.console.endList())
            assertEquals(listOf(Triple(Op.LINK_STATE, 0, le32h(3))), ops(link, 2))
            assertEquals(PipeSession.State.READY, link.session.state)
        }
        check(BYTES, "phone_unsupported_answer") { v ->
            // The phone's UNSUPPORTED is its answer to the P4's unknown op 0x40 (synthetic p4_unknown_op).
            val link = synthetic(vectors.getValue("p4_unknown_op"))
            assertSent(link, v.phone, v.id)
            assertEquals(1, link.sent.size)
        }
        check(BYTES, "console_receive_window_4096") { v ->
            // 4096 console bytes (the P4's whole OPEN window) in 207-byte DATA frames, exactly.
            val data = v.phone.filter { it.op == "DATA" }.fold(ByteArray(0)) { a, f -> a + f.body }
            assertEquals(4096, data.size)
            val link = scenario(pipeBase(), v, actions = mapOf(2 to { s, _ -> assertTrue(s.consoleSend(data)) }))
            assertSent(link, v.phone, v.id)
            val console = link.session.streams.single { it.live }
            assertEquals(v.phone.size, link.sent.size)
            assertEquals(listOf(4096L, 4096L), listOf(console.sent, console.peerLimit))
        }
    }

    private fun never() {
        check(NEVER, "version_reset_v2_header", "version_reset_v1_code_3") { v ->
            // The phone's version signal is always the v1-header RESET 2.
            val positions = if (v.id == "version_reset_v2_header") setOf(0) else setOf(12)
            assertTrue(differsOnlyAt(PipeWire.versionReset(), v.phone.single().inner!!, positions))
        }
        check(NEVER, "hello_reset_code_13", "hello_unanswered_disconnect", "hello_unanswered_disconnect_late",
            "hello_unanswered_deadline", "link_state_before_ready") { _ ->
            // Before HELLO_ACK the phone sends nothing but HELLO_ACK (or the version signal): no
            // stream-0 RESET, no LINK_STATE; and it answers the HELLO in the same millisecond.
            val link = V2Link(247, 60)
            val s = link.session
            s.setRelayOn(false)
            assertFalse(s.endSession(PipeError.DEADLINE))
            assertFalse(s.ping(70))
            link.run(61, 90)
            assertTrue(link.sent.isEmpty())
            assertTrue(link.p4(X1_247[5].value, 90))
            link.run(90, 91)
            assertEquals(listOf(Op.HELLO_ACK), link.sent.map { it.frame.op })
            assertEquals(90L, link.sent[0].t)
            // A failure before HELLO_ACK (here the 3 s deadline) has no RESET to send.
            val late = V2Link(247, 60)
            late.run(61, 60 + PipeWire.HELLO_DEADLINE_MS + 1)
            assertTrue(endedFailed(late.session, PipeError.DEADLINE))
            assertNull(failureFrame(late.session))
            assertTrue(late.sent.isEmpty())
        }
        check(NEVER, "hello_ack_v2_header", "hello_ack_max_streams_2", "hello_ack_bad_flag_bit", "hello_ack_must_understand_flag",
            "hello_ack_caps_relay_only", "hello_ack_short_20", "hello_ack_longer") { v ->
            // The vector's HELLO_ACK is the session's own with one field broken, cut or grown.
            val link = helloLink()
            link.run(90, 91)
            val mine = link.sent[0].inner
            val theirs = v.phone.single().inner!!
            val field = mapOf(
                "hello_ack_v2_header" to setOf(0), "hello_ack_max_streams_2" to setOf(12 + 16),
                "hello_ack_bad_flag_bit" to setOf(12 + 17), "hello_ack_must_understand_flag" to setOf(12 + 17),
                "hello_ack_caps_relay_only" to setOf(12 + 20, 12 + 21),
            )
            when (v.id) {
                in field -> assertTrue(differsOnlyAt(mine, theirs, field.getValue(v.id)))
                "hello_ack_short_20" -> {
                    assertEquals(toHex(WireFrame(mine).body.copyOf(20)), toHex(WireFrame(theirs).body))
                    assertEquals(PipeWire.HELLO_ACK_SIZE, WireFrame(mine).body.size)
                }
                else -> {
                    assertEquals(toHex(WireFrame(mine).body), toHex(WireFrame(theirs).body.copyOf(24)))
                    assertEquals(32, WireFrame(theirs).body.size)
                }
            }
            for (relayOn in listOf(false, true)) for (wanted in listOf(false, true)) {
                val other = helloLink(relayOn = relayOn, consoleWanted = wanted)
                other.run(90, 91)
                val body = other.sent[0].frame.body
                assertEquals(PipeWire.HELLO_ACK_SIZE, body.size)
                assertEquals(0, body[17].toInt() and PipeWire.PHONE_FLAG_MASK.inv())
                assertEquals(0L, u32(body, 20) and PipeWire.CAP_KNOWN.inv())
            }
        }
        check(NEVER, "inner_sequence_gap", "inner_version_2_after_ready", "inner_version_3", "session_reset_version_after_ready",
            "frame_for_future_stream", "header_must_understand_bit", "header_reserved_bits_ignored", "ping_longer_body") { v ->
            // After HELLO_ACK the phone's frames carry header byte 1, flags FIRST|LAST only, byte 11
            // zero, a 4-byte PING, contiguous sequence numbers, for streams that exist; the version
            // signal is never sent after READY.
            val theirs = v.phone[0].inner!!
            val link = pipeBase(random = cookies(COOKIE))
            assertTrue(link.session.ping(141))
            link.run(141, 400)
            assertEquals(listOf(toHex(myPing(1))), link.sent.map { toHex(it.inner) })
            when (v.id) {
                "inner_sequence_gap" -> assertTrue(differsOnlyAt(myPing(1), theirs, setOf(4)))
                "inner_version_2_after_ready", "inner_version_3" -> assertTrue(differsOnlyAt(myPing(1), theirs, setOf(0)))
                "session_reset_version_after_ready" -> {
                    assertTrue(differsOnlyAt(rawFrame(Op.RESET, 0, 1, F_BOTH, le16(2)), theirs, setOf(0)))
                    // A P4 frame under another version byte after READY is a protocol failure
                    // (RESET 1), never the version signal.
                    val other = pipeBase()
                    assertFalse(other.p4Inner(rawFrame(Op.PING, 0, 1, F_BOTH, COOKIE, version = 2), 141))
                    assertTrue(endedFailed(other.session))
                    other.run(141, 400)
                    assertTrue(other.sent.isEmpty())
                    assertEquals(toHex(rawFrame(Op.RESET, 0, other.session.txSequence, F_BOTH, le16(1))), toHex(failureFrame(other.session)!!))
                }
                "header_must_understand_bit" -> assertTrue(differsOnlyAt(myPing(1), theirs, setOf(10)))
                "header_reserved_bits_ignored" -> assertTrue(differsOnlyAt(myPing(1), theirs, setOf(10, 11)))
                "ping_longer_body" -> {
                    assertEquals(Op.PING, WireFrame(theirs).op)
                    assertEquals(listOf(8, 4), listOf(WireFrame(theirs).body.size, WireFrame(myPing(1)).body.size))
                }
                else -> {
                    assertEquals(5, WireFrame(theirs).id)
                    assertTrue(link.session.streams.none { it.live })
                }
            }
        }
        check(NEVER, "session_reset_unknown_code_42", "session_reset_code_0", "open_err_unknown_code_42", "open_err_code_0",
            "stream_reset_unknown_code_42", "console_close_reason_6") { v ->
            // The phone sends only codes 1..19 and console CLOSE reasons 0..5: codes 0 and 42 have
            // no PipeError (OTHER is refused by every local control), and CLOSE 6 is refused.
            val link = if (v.p4.isNotEmpty()) scenario(pipeBase(acceptAtOnce = setOf(1)), v) else pipeBase()
            val s = link.session
            assertNull(PipeError.of(0))
            assertNull(PipeError.of(42))
            val calls = listOf<() -> Unit>(
                { s.endSession(PipeError.OTHER) }, { s.resetStream(1, PipeError.OTHER) }, { s.consoleClose(6) },
                { PhonePipe.console.close(6) },
            )
            for ((i, call) in calls.withIndex()) {
                try {
                    call()
                    if (i != 1 || s.find(1)?.console == false) fail("${v.id}: call $i accepted a bad code")
                } catch (expected: IllegalArgumentException) {
                }
            }
            // A relay admission answering OTHER is refused too.
            val answers = pipeBase(answer = { PipeError.OTHER })
            try {
                answers.p4(vectors.getValue("open_err_vpn").p4[0].value, 142)
                fail("an admission answering OTHER was accepted")
            } catch (expected: IllegalArgumentException) {
            }
            val code = u16(v.phone.last().body, 0)
            assertTrue(code == 42 || code == 0 || code == 6)
        }
        check(NEVER, "stream_reset_19") { v ->
            // RESET 19 on an open relay stream: what resetStream(1, 19) builds after its OPEN_OK
            // (same op, stream and body; the phone's CREDIT may come first).
            val theirs = WireFrame(v.phone.last().inner!!)
            assertEquals(listOf(Op.RESET, 1, le16h(19)), listOf(theirs.op, theirs.id, toHex(theirs.body)))
            val link = scenario(pipeBase(acceptAtOnce = setOf(1)), vectors.getValue("open_ok_window_4096"))
            link.session.resetStream(1, PipeError.MUST_UNDERSTAND)
            link.run(800, 900)
            val last = link.sent.last().frame
            assertEquals(listOf(Op.RESET, 1, le16h(19)), listOf(last.op, last.id, toHex(last.body)))
        }
        check(NEVER, "unknown_op_unsupported", "unknown_op_on_stream", "unknown_op_flood_coalesced") { v ->
            // The phone builds only the ops it knows: every op these vectors send is outside them,
            // and the P4 answered each with UNSUPPORTED on stream 0.
            assertTrue(v.phone.isNotEmpty() && v.phone.all { PipeOp.of(WireFrame(it.inner!!).op) == null })
            val answers = v.p4.map { WireFrame(it.inner!!) }
            assertTrue(answers.isNotEmpty() && answers.all { it.op == Op.UNSUPPORTED && it.id == 0 })
        }
        check(NEVER, "link_state_bad_flag_bit", "link_state_upper_bytes", "link_state_nonzero_stream", "link_state_short_body",
            "link_state_must_understand") { _ ->
            // Every LINK_STATE the phone can send: stream 0, a 4-byte body, flag bits 0-1 only.
            val link = pipeBase()
            var t = 91L
            for (flags in listOf(2, 0, 1, 3, 0, 3)) {
                link.session.setRelayOn(flags and 1 != 0)
                link.session.setConsoleWanted(flags and 2 != 0)
                link.run(t, t + 1100)
                t += 1100
            }
            val states = link.sent.map { it.frame }
            assertEquals(listOf(2L, 0L, 1L, 3L, 0L, 3L), states.map { u32(it.body, 0) })
            assertTrue(states.all { it.op == Op.LINK_STATE && it.id == 0 && it.body.size == 4 && it.flags == F_BOTH })
        }
        check(NEVER, "open_ok_window_4097", "open_ok_window_4096", "credit_beyond_sent_plus_4096", "credit_repeat_tolerated",
            "receive_window_overflow", "relay_close_reason_2", "open_ok_longer_body") { vector ->
            // A relay OPEN gets OPEN_OK 1024 and then CREDIT consumed + 4096 (X1's rule), never above,
            // never repeated, never longer than 4 bytes; DATA never exceeds the P4's window; the
            // phone never CLOSEs a relay. relay_close_reason_2's P4 CLOSE_ACK answers the vector's
            // CLOSE, never one of ours, so it is not replayed.
            val v = if (vector.id != "relay_close_reason_2") vector
            else Vector(JSONObject(vector.o.toString()).also { o ->
                val all = o.getJSONArray("frames")
                val kept = org.json.JSONArray()
                for (k in 0 until all.length()) if (all.getJSONObject(k).optString("op") != "CLOSE_ACK") kept.put(all.getJSONObject(k))
                o.put("frames", kept)
            })
            val data = v.phone.filter { it.op == "DATA" }.fold(ByteArray(0)) { a, f -> a + f.body }
            val actions = if (data.isNotEmpty()) mapOf(2 to { s: PipeSession, _: Long -> assertEquals(data.size, s.tcpRead(1, data, 0, data.size)); Unit }) else emptyMap()
            val link = scenario(pipeBase(acceptAtOnce = setOf(1)), v, actions = actions)
            val out = link.sent.map { it.frame }
            assertEquals(listOf(Op.OPEN_OK.toLong(), PipeWire.INITIAL_LIMIT), listOf(out[0].op.toLong(), u32(out[0].body, 0)))
            assertEquals(listOf(Op.CREDIT.toLong(), 4096L), listOf(out[1].op.toLong(), u32(out[1].body, 0)))
            assertTrue(out.none { it.op == Op.CLOSE })
            val credits = out.filter { it.op == Op.CREDIT }.map { u32(it.body, 0) }
            assertEquals(credits.toSortedSet().toList(), credits)
            if (data.isNotEmpty()) {
                val sent = out.filter { it.op == Op.DATA }.fold(ByteArray(0)) { a, f -> a + f.body }
                assertArrayEquals("the P4's OPEN window, not 1025", data.copyOf(PipeWire.INITIAL_LIMIT.toInt()), sent)
                assertEquals(v.phone.drop(1).take(4).map { toHex(it.body) }, out.filter { it.op == Op.DATA }.take(4).map { toHex(it.body) })
            }
            if (v.id == "open_ok_window_4097") assertEquals(le32h(4097), toHex(v.phone[0].body))
            if (v.id == "open_ok_longer_body") assertEquals(le32h(1024) + "01020304", toHex(v.phone[0].body))
            assertTrue(out.filter { it.op == Op.OPEN_OK || it.op == Op.CREDIT }.all { it.body.size == 4 })
            assertEquals(PipeSession.State.READY, link.session.state)
        }
        check(NEVER, "console_credit_overrun", "console_receive_overflow", "fin_on_console") { v ->
            // The console's grant stays 4096 until bytes are consumed; consoleSend never exceeds the
            // P4's window; there is no FIN on the console.
            val link = scenario(pipeBase(), v)
            val s = link.session
            assertEquals(listOf(Op.OPEN_OK), link.sent.map { it.frame.op }) // no CREDIT without consumption
            assertFalse(s.consoleSend(ByteArray(4097)))
            assertTrue(s.consoleSend(ByteArray(4096)))
            assertFalse(s.consoleSend(ByteArray(1)))
            s.tcpEof(1) // a console ID: ignored
            link.run(800, 1800)
            val out = link.sent.drop(1).map { it.frame }
            assertEquals(4096, out.filter { it.op == Op.DATA }.sumOf { it.body.size })
            assertTrue(out.none { it.op == Op.FIN })
        }
        check(NEVER, "open_err_busy_console") { v ->
            // 9 refuses only a second console: the first one (this vector's OPEN) gets OPEN_OK, and
            // the session's own 9 (second_console_open) differs from this frame in stream ID and seq.
            val link = scenario(pipeBase(), v)
            assertEquals(listOf(Op.OPEN_OK), link.sent.map { it.frame.op })
            val second = synthetic(vectors.getValue("second_console_open"))
            assertTrue(differsOnlyAt(second.sent[1].inner, v.phone[0].inner!!, setOf(2, 4)))
        }
        check(NEVER, "ping_flood_coalesced_pong") { v ->
            // One PING outstanding at a time (its frame is the vector's first, exactly); a PONG whose
            // cookie is not the outstanding one fails the session.
            val first = v.phone[0]
            val link = pipeBase(random = cookies(first.body))
            assertTrue(link.session.ping(141))
            assertFalse(link.session.ping(142))
            link.run(141, 142)
            assertSent(link, listOf(first), v.id)
            val pong = v.p4[0]
            assertFalse(toHex(pong.body) == toHex(first.body))
            assertFalse(link.p4(pong.value, 713))
            assertTrue(endedFailed(link.session))
        }
    }

    private fun outer() {
        check(OUTER, "wrong_passphrase", "console_domain", "tampered_confirm") { v ->
            // Under the right secret the phone's CONFIRM differs from the vector's: that one comes
            // only from another secret (WrongPipe!456), the console's derivation (salt and HKDF
            // label HW1-SC-v1, which the pipe never uses) or one flipped tag bit. The P4's REJECT
            // then fails the channel for good.
            val hello = v.frames[1].value
            val ack = v.frames[2].value
            val theirs = v.frames[3].value
            val reject = v.frames[4].value
            val mine = channel()
            assertArrayEquals(hello, mine.hello())
            val good = mine.receive(ack) as PipeSecureChannel.Rx.Reply
            assertEquals(theirs.size, good.value.size)
            assertFalse(good.value.contentEquals(theirs))
            assertArrayEquals(X1_247[3].value, good.value)
            when (v.id) {
                "wrong_passphrase" -> {
                    val wrong = PipeSecret.normalize("WrongPipe!456") as PipeSecret.Result.Ok
                    val other = channel(psk = PipeSecret.derivePsk(wrong.bytes))
                    assertArrayEquals(hello, other.hello())
                    assertArrayEquals(theirs, (other.receive(ack) as PipeSecureChannel.Rx.Reply).value)
                }
                "console_domain" -> assertEquals("HW1-PIPE-v1", PipeSecret.SALT) // the pipe's only label
                else -> {
                    assertTrue(differsOnlyAt(good.value, theirs, setOf(theirs.size - 1)))
                    assertEquals(1, (good.value.last().toInt() xor theirs.last().toInt()) and 0xff)
                }
            }
            assertTrue(mine.receive(reject) is PipeSecureChannel.Rx.Rejected)
            assertEquals(PipeSecureChannel.State.FAILED, mine.state)
            assertNull(mine.seal(byteArrayOf(1)))
        }
        check(OUTER, "zero_public_key", "low_order_public_key", "short_hello") { v ->
            // hello() is always 50 B: 01 ‖ 01 ‖ X25519(drawn key, base point) ‖ nonce, never a zero
            // or small-order key (a clamped scalar times the prime-order base point), and runs once.
            val theirs = v.frames[1].value
            val phone = channel()
            val mine = phone.hello()
            assertEquals(50, mine.size)
            assertEquals(listOf(1, 1), listOf(mine[0].toInt(), mine[1].toInt()))
            assertTrue(mine.copyOfRange(2, 34).any { it.toInt() != 0 })
            try {
                phone.hello()
                fail("a second HELLO")
            } catch (expected: IllegalStateException) {
            }
            if (v.id == "short_hello") {
                // One byte short of the 50-byte minimum: the P4's channel-version REJECT, no cooldown.
                assertArrayEquals(mine.copyOf(49), theirs)
                assertEquals("050401", toHex(v.frames[2].value))
                assertFalse(v.o.getBoolean("auth_cooldown"))
                assertEquals("Version", v.o.getString("p4_error"))
            } else {
                assertEquals(50, theirs.size)
                assertArrayEquals(mine.copyOfRange(34, 50), theirs.copyOfRange(34, 50))
                assertFalse(mine.copyOfRange(2, 34).contentEquals(theirs.copyOfRange(2, 34)))
                // Their key is the zero point or of small order: X25519 with it is all zero.
                assertNull(P4Crypto.sharedSecret(X1.hexOf("device_private_key_hex"), theirs.copyOfRange(2, 34)))
            }
        }
        check(OUTER, "hello_without_version", "hello_version_2", "hello_longer") { v ->
            // The P4 reads the channel version first: a HELLO from before the version byte, or naming
            // version 2, gets REJECT 05 04 01 (no cooldown, error Version); a longer HELLO is answered
            // with an ordinary HELLO_ACK. The phone's own HELLO is never one of the refused forms, and
            // its channel reads that REJECT as a version failure.
            val mine = channel().hello()
            val theirs = v.frames[1].value
            val answer = v.frames[2].value
            if (v.id == "hello_longer") {
                assertArrayEquals(mine, theirs.copyOf(50))
                assertEquals(58, theirs.size)
                assertArrayEquals(X1_247[2].value, answer)
                return@check
            }
            assertEquals("050401", toHex(answer))
            assertFalse(v.o.getBoolean("auth_cooldown"))
            assertEquals("Version", v.o.getString("p4_error"))
            if (v.id == "hello_without_version") assertArrayEquals(mine.copyOf(1) + mine.copyOfRange(2, 50), theirs)
            else assertArrayEquals(mine.copyOf(1) + byteArrayOf(2) + mine.copyOfRange(2, 50), theirs)
            val phone = channel()
            phone.hello()
            assertTrue(phone.receive(answer) is PipeSecureChannel.Rx.Rejected)
            assertEquals(PipeSecureChannel.Failure.VERSION, phone.failure)
        }
        check(OUTER, "phone_sends_reject") { v ->
            // No channel path emits a 05 value: HELLO is 01, the reply to HELLO_ACK is 03, then 10.
            assertEquals("0502", toHex(v.frames[1].value))
            val phone = channel()
            val out = arrayListOf(phone.hello())
            (phone.receive(X1_247[2].value) as? PipeSecureChannel.Rx.Reply)?.let { out += it.value }
            assertEquals(PipeSecureChannel.Rx.Established, phone.receive(X1_247[4].value))
            repeat(3) { out += phone.seal(byteArrayOf(1, 2, 3))!! }
            assertEquals(setOf(1, 3, 0x10), out.map { it[0].toInt() }.toSet())
        }
        check(OUTER, "data_before_confirm") { v ->
            // seal() is null until ESTABLISHED, and the channel's reply to HELLO_ACK is its CONFIRM.
            val theirs = v.frames[3].value
            val phone = channel()
            assertNull(phone.seal(byteArrayOf(1)))
            phone.hello()
            assertNull(phone.seal(byteArrayOf(1)))
            val reply = phone.receive(v.frames[2].value) as PipeSecureChannel.Rx.Reply
            assertNull(phone.seal(byteArrayOf(1)))
            assertEquals(3, reply.value[0].toInt())
            assertEquals(0x10, theirs[0].toInt())
        }
        check(OUTER, "peer_silent_after_hello_ack", "secure_expiry_local_stall", "hello_ack_completion_timeout",
            "disconnect_during_handshake") { v ->
            // The channel answers HELLO_ACK at once (the engine submits it within one 30 ms gap) and
            // never retransmits: hello() runs once and nothing else is produced without a P4 value.
            // The engine's own handshake cap is PipeEngine.HANDSHAKE_MS (covered by PipeEngineSecureTest).
            val phone = channel()
            assertArrayEquals(v.frames[1].value, phone.hello())
            if (v.frames.size > 2) {
                val reply = phone.receive(v.frames[2].value) as PipeSecureChannel.Rx.Reply
                assertArrayEquals(X1_247[3].value, reply.value)
            }
            try {
                phone.hello()
                fail("a retransmitted HELLO")
            } catch (expected: IllegalStateException) {
            }
            assertTrue(PipeEngine.NOTIFY_INTERVAL_MS + PipeEngine.TICK_MS < 1_000)
        }
        check(OUTER, "cccd_refused_0x11") { v ->
            // A subscription Android cannot serve (a second central, the cooldown, nothing ready) is
            // answered 0x11 and starts nothing.
            assertEquals(listOf("cccd_enable"), v.frames.map { it.kind })
            for ((other, cooling, ready) in listOf(Triple(true, false, true), Triple(false, true, true), Triple(false, false, false))) {
                val d = PipeAttPolicy.cccdWrite(true, true, false, 0, byteArrayOf(1, 0), false, other, cooling, ready, 247)
                assertEquals(PipeAttPolicy.ATT_INSUFFICIENT_RESOURCES, d.status)
                assertEquals(PipeAttPolicy.Action.NONE, d.action)
            }
        }
        check(OUTER, "mtu_63") { _ ->
            // Below ATT MTU 64 there is no inner frame limit: no session can be built or admitted.
            assertEquals(listOf(0, 36, 487), listOf(PipeWire.frameLimit(63), PipeWire.frameLimit(64), PipeWire.frameLimit(517)))
            val s = PipeSession(PipeWire.frameLimit(63), 0, { null }, {})
            assertEquals(PipeSession.State.FAILED, s.state)
            val d = PipeAttPolicy.cccdWrite(true, true, false, 0, byteArrayOf(1, 0), false, false, false, true, 63)
            assertEquals(PipeAttPolicy.Action.NONE, d.action)
        }
        check(OUTER, "service_changed_after_ready") { v ->
            // GATT-level: the app's server never adds or removes its service while a link runs. That
            // lives in PipeGattServer (Android only, review-covered); here the vector's shape.
            assertEquals("Protocol", v.o.getString("p4_error"))
            assertEquals("pipe", v.stage)
            assertTrue(v.frames.isEmpty())
        }
        check(OUTER, "counter_regression_after_gap", "replayed_counter", "counter_max_once", "tampered_data_tag",
            "plaintext_after_handshake", "secure_hello_after_ready", "truncated_data", "oversize_value") { v ->
            // A broken outer layer around inner frames the session does build: every inner frame
            // recorded is the session's own PING at that sequence.
            for (f in v.phone) {
                when {
                    f.inner != null -> assertEquals(toHex(myPing(f.seq, f.body)), toHex(f.inner))
                    f.kind == "plaintext_inner" -> assertEquals(toHex(myPing(1)), toHex(f.value))
                }
            }
            if (v.id == "oversize_value") {
                // The session never frames more than the negotiated value.
                val link = pipeBase()
                val opened = vectors.getValue("console_open_ok_4096").p4[0]
                link.p4(opened.value, 142)
                assertTrue(link.session.consoleSend(ByteArray(4096)))
                link.run(142, 1200)
                assertEquals(PipeWire.valueLimit(247), link.sent.maxOf { it.value.size })
                assertEquals(PipeWire.valueLimit(247) + 1, v.phone[0].value.size)
            }
        }
    }

    // ---- tests --------------------------------------------------------------------------------

    @Test
    fun x2IsTheFirmwareFile() {
        assertEquals(SHA256, X2.sha256)
        // X2 shares X1's keys: the phone's sealed values here use the X1 phone-to-P4 key.
        val frame = vectors.getValue("session_reset_paused").phone[0]
        val ch = channel()
        ch.hello()
        ch.receive(X1_247[2].value)
        ch.receive(X1_247[4].value)
        ch.setCountersForTest(counterOf(frame.value), 1)
        assertEquals(toHex(frame.value), toHex(ch.seal(frame.inner!!)!!))
    }

    @Test
    fun x2ContractVectors() = assertEquals(9, runGroup(CONTRACT))

    @Test
    fun x2ContractSyntheticVectors() = assertEquals(20, runGroup(SYNTHETIC))

    @Test
    fun x2PhoneFramesBuiltByteForByte() = assertEquals(27, runGroup(BYTES))

    @Test
    fun x2PhoneFramesNeverBuilt() = assertEquals(49, runGroup(NEVER))

    @Test
    fun x2OuterVectors() = assertEquals(26, runGroup(OUTER))

    @Test
    fun x2EveryVectorIsChecked() {
        register()
        assertEquals(131, vectors.size)
        assertEquals(vectors.keys, checks.keys)
        val bySource = vectors.values.groupBy({ it.source }, { checks.getValue(it.id).first })
        assertEquals(setOf(CONTRACT), bySource.getValue("contract").toSet())
        assertEquals(setOf(SYNTHETIC), bySource.getValue("contract_synthetic").toSet())
        assertEquals(setOf(BYTES, NEVER, OUTER), bySource.getValue("p4_production").toSet())
    }
}
