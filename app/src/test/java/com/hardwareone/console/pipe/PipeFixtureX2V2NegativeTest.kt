package com.hardwareone.console.pipe

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Firmware fixture **X2 v2** (`phone_pipe_v2_negative.json`, 97 vectors, SHA-256 pinned in
 * [V2Fixtures]), copied verbatim from hardwareone-idf `tools/ble_secure/fixtures/`, against the
 * Android side of inner protocol v2.
 *
 * X2 has three sources ([Row.source]):
 *  - `contract` (7, P4 → phone): production P4 bytes and the answer Android owes under the rule in
 *    `rule`: an authentication failure (disconnect, no REJECT), a refusal with 16, or CLOSE_ACK for
 *    a console CLOSE that crossed Android's refusal or reset (§6.2 #2). Each is replayed into
 *    [V2Phone] at the point it belongs and Android's answer is decrypted with an independent P4
 *    opener ([P4Crypto]) and compared with the inner frame written out here.
 *  - `contract_synthetic` (11, P4 → phone): bytes no production P4 writes (sealed under the
 *    counter and sequence the P4 would use), which Android must refuse under `rule`: the version
 *    signal for a v1 HELLO (exactly `01 25 0000 00000000 0200 03 00 | 0200`, before any HELLO_ACK),
 *    OPEN_ERR 17 / 9, or BAD_PROTOCOL.
 *  - `p4_production` (79, phone → P4): what the production P4 decided about a phone value. Each
 *    is classified for Android in [ROWS]: [Kind.ANDROID_SENDS] vectors are replayed and Android's
 *    own value, in the same situation, must be the vector's byte for byte
 *    ([androidSendsTheVectorsPhoneValuesByteForByte]); [Kind.NOT_ANDROIDS] values are ones Android's
 *    encoder never produces, shown against Android's code paths ([androidNeverProducesTheProbes]);
 *    [Kind.OUTER] vectors concern the unchanged HW1-PIPE-v1 secure channel, the ATT policy or a
 *    P4-side event (PipeSecureChannelTest, PipeAttPolicyTest and PipeEngineSecureTest cover
 *    Android's side; the reproducible values are checked here too).
 *
 * Every pipe-stage vector continues X1 v2's MTU-247 session after the phone's HELLO_ACK (frames
 * 0–6; `base.pipe`), every pipe_hello vector after the P4's secure CONFIRM_ACK (frames 0–4), with
 * Android's entropy X1's, so every Android value is comparable byte for byte. [ROWS] pins every
 * vector's metadata, so a regenerated fixture that changes an outcome or adds a vector fails
 * [theX2v2FixtureIsTheFirmwareFileAndEveryVectorIsClassified] until it is reviewed. No endpoint,
 * address or secret appears beyond the fixtures' synthetic values.
 */
class PipeFixtureX2V2NegativeTest {

    enum class Kind {
        /** P4 → phone: Android's answer is asserted by the named test. */
        ANDROID_ANSWERS,
        /** Phone → P4: Android, in the same situation, sends the vector's phone values byte for byte. */
        ANDROID_SENDS,
        /** Phone → P4: a value Android's encoder never produces. */
        NOT_ANDROIDS,
        /** The outer channel, the ATT policy or a P4-side event. */
        OUTER,
    }

    /** One vector's pinned metadata: [cooldown] is `auth_cooldown` or `android_auth_cooldown`. */
    private class Row(
        val id: String,
        val direction: String,
        val source: String,
        val stage: String,
        val expected: String,
        val cooldown: Boolean,
        val continues: Boolean?,
        val p4Error: String?,
        val kind: Kind,
        val mtu: Int = 247,
    )

    private companion object {
        const val BASE = 1_000_000L

        fun prod(id: String, stage: String, expected: String, cooldown: Boolean, continues: Boolean, p4Error: String, kind: Kind, mtu: Int = 247) =
            Row(id, "phone_to_p4", "p4_production", stage, expected, cooldown, continues, p4Error, kind, mtu)

        fun contract(id: String, stage: String, expected: String, cooldown: Boolean, synthetic: Boolean = false) =
            Row(id, "p4_to_phone", if (synthetic) "contract_synthetic" else "contract", stage, expected, cooldown, null, null, Kind.ANDROID_ANSWERS)

        private const val REJECT_COOLDOWN = "REJECT, teardown, cooldown"
        private const val NO_COOLDOWN = "teardown, no cooldown"
        private const val PROTOCOL = "teardown, no cooldown, Protocol"
        private const val BAD = "BAD_PROTOCOL: session fails"

        val ROWS = listOf(
            prod("wrong_passphrase", "handshake", REJECT_COOLDOWN, true, false, "Unauthorized", Kind.ANDROID_SENDS),
            prod("console_domain", "handshake", REJECT_COOLDOWN, true, false, "Unauthorized", Kind.OUTER),
            prod("tampered_confirm", "handshake", REJECT_COOLDOWN, true, false, "Unauthorized", Kind.OUTER),
            prod("zero_public_key", "handshake", REJECT_COOLDOWN, true, false, "Unauthorized", Kind.OUTER),
            prod("low_order_public_key", "handshake", REJECT_COOLDOWN, true, false, "Unauthorized", Kind.OUTER),
            prod("phone_sends_reject", "handshake", REJECT_COOLDOWN, true, false, "Unauthorized", Kind.OUTER),
            prod("short_hello", "handshake", REJECT_COOLDOWN, true, false, "Unauthorized", Kind.OUTER),
            prod("data_before_confirm", "handshake", REJECT_COOLDOWN, true, false, "Unauthorized", Kind.OUTER),
            prod("peer_silent_after_hello_ack", "handshake", "teardown, cooldown, no REJECT", true, false, "Unauthorized", Kind.OUTER),
            prod("secure_expiry_local_stall", "handshake", "teardown, no cooldown (A-5: the P4 owed the next step)", false, false, "Deadline", Kind.OUTER),
            prod("hello_ack_completion_timeout", "handshake", NO_COOLDOWN, false, false, "Deadline", Kind.OUTER),
            prod("disconnect_during_handshake", "handshake", NO_COOLDOWN, false, false, "Connect", Kind.OUTER),
            prod("mtu_63", "transport", "no CCCD write, teardown, no cooldown", false, false, "Connect", Kind.OUTER, mtu = 63),
            prod("cccd_refused_0x11", "transport", NO_COOLDOWN, false, false, "Protocol", Kind.OUTER),
            prod("version_reset_v1_header", "pipe_hello", "teardown, no cooldown, Version, a mismatch strike", false, false, "Version", Kind.ANDROID_SENDS),
            prod("version_reset_v2_header", "pipe_hello", "teardown, no cooldown, Version, a mismatch strike", false, false, "Version", Kind.NOT_ANDROIDS),
            prod("version_reset_v1_code_3", "pipe_hello", "teardown, no cooldown, Protocol, no strike", false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("hello_reset_code_13", "pipe_hello", "teardown, no cooldown, Deadline, no strike", false, false, "Deadline", Kind.NOT_ANDROIDS),
            prod("hello_unanswered_disconnect", "pipe_hello", "teardown, no cooldown, Connect, a mismatch strike (silence within 1500 ms)", false, false, "Connect", Kind.OUTER),
            prod("hello_unanswered_disconnect_late", "pipe_hello", "teardown, no cooldown, Connect, no strike", false, false, "Connect", Kind.OUTER),
            prod("hello_unanswered_deadline", "pipe_hello", "teardown, no cooldown, Deadline, a mismatch strike", false, false, "Deadline", Kind.OUTER),
            prod("hello_ack_v1_header", "pipe_hello", "teardown, no cooldown, Protocol, no strike", false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("hello_ack_max_streams_2", "pipe_hello", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("hello_ack_bad_flag_bit", "pipe_hello", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("hello_ack_relay_off", "pipe_hello", "READY, session continues", false, true, "None", Kind.ANDROID_SENDS),
            prod("link_state_before_ready", "pipe_hello", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("counter_gap_allowed", "pipe", "both accepted; P4 answers each PING", false, true, "None", Kind.NOT_ANDROIDS),
            prod("counter_regression_after_gap", "pipe", "teardown, cooldown", true, false, "Unauthorized", Kind.NOT_ANDROIDS),
            prod("replayed_counter", "pipe", "teardown, cooldown", true, false, "Unauthorized", Kind.NOT_ANDROIDS),
            prod("counter_2_pow_63", "pipe", "accepted", false, true, "None", Kind.NOT_ANDROIDS),
            prod("counter_max_once", "pipe", "first accepted, second: teardown, cooldown", true, false, "Unauthorized", Kind.NOT_ANDROIDS),
            prod("tampered_data_tag", "pipe", "teardown, cooldown", true, false, "Unauthorized", Kind.NOT_ANDROIDS),
            prod("plaintext_after_handshake", "pipe", "teardown, cooldown", true, false, "Unauthorized", Kind.NOT_ANDROIDS),
            prod("secure_hello_after_ready", "pipe", "teardown, cooldown", true, false, "Unauthorized", Kind.NOT_ANDROIDS),
            prod("truncated_data", "pipe", "teardown, cooldown", true, false, "Unauthorized", Kind.NOT_ANDROIDS),
            prod("oversize_value", "pipe", "teardown, no cooldown (refused before decryption)", false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("inner_sequence_gap", "pipe", NO_COOLDOWN, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("inner_version_1_after_ready", "pipe", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("inner_version_3", "pipe", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("version_reset_after_ready", "pipe", "teardown, no cooldown, Protocol, no strike", false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("session_reset_version_after_ready", "pipe", "teardown, no cooldown, Version, no strike", false, false, "Version", Kind.ANDROID_SENDS),
            prod("frame_for_future_stream", "pipe", NO_COOLDOWN, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("phone_reset_stream_0", "pipe", NO_COOLDOWN, false, false, "Deadline", Kind.ANDROID_SENDS),
            prod("session_reset_paused", "pipe", "teardown, no cooldown, Paused (an ordinary session end, no strike)", false, false, "Paused", Kind.ANDROID_SENDS),
            prod("session_reset_19", "pipe", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("link_state_relay_off", "pipe", "accepted, session continues", false, true, "None", Kind.ANDROID_SENDS),
            prod("link_state_bad_flag_bit", "pipe", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("link_state_upper_bytes", "pipe", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("link_state_nonzero_stream", "pipe", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("link_state_short_body", "pipe", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("open_ok_window_4097", "pipe", NO_COOLDOWN, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("open_ok_window_4096", "pipe", "accepted", false, true, "None", Kind.NOT_ANDROIDS),
            prod("credit_beyond_sent_plus_4096", "pipe", NO_COOLDOWN, false, false, "Flow", Kind.NOT_ANDROIDS),
            prod("credit_repeat_tolerated", "pipe", "accepted", false, true, "None", Kind.NOT_ANDROIDS),
            prod("receive_window_overflow", "pipe", NO_COOLDOWN, false, false, "Flow", Kind.NOT_ANDROIDS),
            prod("open_err_vpn", "pipe", "stream ends with Vpn, session continues", false, true, "None", Kind.ANDROID_SENDS),
            prod("open_err_service_off_relay", "pipe", "stream ends with ServiceOff, session continues", false, true, "None", Kind.ANDROID_SENDS),
            prod("open_err_service_off_console", "pipe", "stream ends with ServiceOff, session continues", false, true, "None", Kind.ANDROID_SENDS),
            prod("open_err_unsupported_console", "pipe", "stream ends with Unsupported, session continues", false, true, "None", Kind.NOT_ANDROIDS),
            prod("open_err_busy_console", "pipe", "stream ends with Busy, session continues", false, true, "None", Kind.NOT_ANDROIDS),
            prod("console_stream_reset_1", "pipe", "stream ends with Protocol and remoteEnd, session continues", false, true, "None", Kind.ANDROID_SENDS),
            prod("open_err_19", "pipe", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("stream_reset_19", "pipe", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("late_close_for_ended_stream", "pipe", "CLOSE_ACK, session continues", false, true, "None", Kind.NOT_ANDROIDS),
            prod("console_open_ok_4096", "pipe", "accepted, session continues", false, true, "None", Kind.ANDROID_SENDS),
            prod("console_credit_overrun", "pipe", "teardown, no cooldown, Flow", false, false, "Flow", Kind.NOT_ANDROIDS),
            prod("console_receive_window_4096", "pipe", "accepted, session continues", false, true, "None", Kind.NOT_ANDROIDS),
            prod("console_receive_overflow", "pipe", "teardown, no cooldown, Flow", false, false, "Flow", Kind.NOT_ANDROIDS),
            prod("relay_close_reason_2", "pipe", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("console_close_reason_0", "pipe", "CLOSE_ACK, session continues", false, true, "None", Kind.ANDROID_SENDS),
            prod("console_close_reason_5", "pipe", "CLOSE_ACK, session continues", false, true, "None", Kind.NOT_ANDROIDS),
            prod("console_close_reason_6", "pipe", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("retired_close_reason_5", "pipe", "CLOSE_ACK, session continues", false, true, "None", Kind.NOT_ANDROIDS),
            prod("retired_close_reason_6", "pipe", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("fin_on_console", "pipe", PROTOCOL, false, false, "Protocol", Kind.NOT_ANDROIDS),
            prod("control_queue_12", "pipe", "12 CLOSE_ACKs, session continues", false, true, "None", Kind.NOT_ANDROIDS),
            prod("control_queue_12_then_13", "pipe", "the 13th: teardown, no cooldown, Resources", false, false, "Resources", Kind.NOT_ANDROIDS),
            prod("ping_flood_coalesced_pong", "pipe", "one PONG with cookie 20, session continues", false, true, "None", Kind.NOT_ANDROIDS),
            prod("service_changed_after_ready", "pipe", NO_COOLDOWN, false, false, "Protocol", Kind.OUTER),
            contract("tampered_confirm_ack", "handshake", "disconnect, no REJECT", true),
            contract("p4_reject", "handshake", "disconnect", true),
            contract("zero_device_public_key", "handshake", "disconnect", true),
            contract("replayed_p4_data", "pipe", "disconnect", true),
            contract("console_open_while_unwanted", "pipe", "OPEN_ERR 16 for stream 1, then CLOSE_ACK for the CLOSE 4 that crossed it; session continues", false),
            contract("console_close_2_after_reset_1", "pipe", "CLOSE_ACK for stream 1, session continues", false),
            contract("relay_open_while_relay_off", "pipe", "OPEN_ERR 16 for stream 1, session continues", false),
            contract("p4_hello_v1", "pipe_hello", "stream-0 RESET 2 under a v1 header (seq 0) before any HELLO_ACK, then disconnect; a mismatch strike", false, synthetic = true),
            contract("p4_hello_bad_flag_bit", "pipe_hello", BAD, false, synthetic = true),
            contract("console_open_len_1", "pipe", BAD, false, synthetic = true),
            contract("console_open_port_2", "pipe", "OPEN_ERR 17 for stream 1, session continues", false, synthetic = true),
            contract("second_console_open", "pipe", "OPEN_ERR 9 for stream 2; stream 1 and the session continue", false, synthetic = true),
            contract("third_relay_open", "pipe", "OPEN_ERR 9 for stream 3; streams 1, 2 and the session continue", false, synthetic = true),
            contract("console_close_reason_6_from_p4", "pipe", BAD, false, synthetic = true),
            contract("relay_close_reason_2_from_p4", "pipe", BAD, false, synthetic = true),
            contract("fin_on_console_from_p4", "pipe", BAD, false, synthetic = true),
            contract("link_state_bad_flag_bit_from_p4", "pipe", BAD, false, synthetic = true),
            contract("p4_reset_19", "pipe", BAD, false, synthetic = true),
        )

        val vectors: List<JSONObject> by lazy { V2Fixtures.x2.getJSONArray("vectors").let { a -> List(a.length()) { a.getJSONObject(it) } } }
        fun vector(id: String): JSONObject = vectors.single { it.getString("id") == id }
        fun frames(id: String): List<FxFrame> = V2Fixtures.frames(vector(id))

        val phoneKey: ByteArray by lazy { hex(V2Fixtures.x1.getString("phone_to_p4_key_hex")) }
        val p4Key: ByteArray by lazy { hex(V2Fixtures.x1.getString("p4_to_phone_key_hex")) }
        val x1: List<FxFrame> by lazy { V2Fixtures.frames(V2Fixtures.x1Session(247)) }
    }

    // ---- The replay ------------------------------------------------------------------------

    private fun phone(): V2Phone =
        V2Phone(247, V2Fixtures.psk, hex(V2Fixtures.x1.getString("phone_private_key_hex")), V2Fixtures.random(), BASE, V2Fixtures.x1Targets())

    /**
     * Android after X1 v2's MTU-247 prefix: frames 0–6 for the pipe stage (READY, HELLO_ACK sent),
     * 0–4 for pipe_hello (CONFIRM_ACK verified, the P4's HELLO due). Android's values on the way
     * must be X1's. [beforeHello] runs just before the P4's HELLO (frame 5) is delivered.
     */
    private fun prefixed(stage: String, beforeHello: ((V2Phone) -> Unit)? = null): V2Phone {
        val p = phone()
        val last = if (stage == "pipe") 6 else 4
        for (f in x1.take(last + 1)) {
            p.advanceTo(f.t + BASE)
            if (!f.fromP4) continue
            if (f.kind == "cccd_enable") p.subscribe() else {
                if (f.i == 5) beforeHello?.invoke(p)
                p.write(f.value)
            }
        }
        // Unless the caller changed the situation, Android's values on the way are X1's.
        if (beforeHello == null) {
            assertEquals("the X1 prefix is Android's", x1.take(last + 1).filter { !it.fromP4 }.map { toHex(it.value) }, p.sent.map { toHex(it.value) })
        }
        return p
    }

    /**
     * Delivers one of the vector's P4 values at its time (phone frames in a vector are Android's
     * own, compared by the caller). [crossing] changes the app's state at that same instant, so no
     * send opportunity falls between the change and the P4 value that crossed it.
     */
    private fun deliver(p: V2Phone, f: FxFrame, crossing: (V2Phone) -> Unit = {}) {
        assertTrue("$f is a P4 value", f.fromP4)
        p.advanceTo(f.t + BASE)
        crossing(p)
        p.write(f.value)
    }

    /** One phone value as the P4 opens it: the inner frame, through the independent [P4Crypto]. */
    private fun opened(value: ByteArray): ByteArray {
        assertEquals(0x10, value[0].toInt() and 0xff)
        return P4Crypto.open(phoneKey, P4Crypto.nonce(0, counterOf(value)), value.copyOfRange(9, value.size))
            ?: throw AssertionError("the P4 cannot open Android's value")
    }

    /** Android's values from [from] on, as the P4 opens them, in hex. */
    private fun answers(p: V2Phone, from: Int): List<String> = p.sent.drop(from).map { toHex(opened(it.value)) }

    /** A P4 → phone DATA value for [inner] at P4 counter [counter], sealed independently of Android. */
    private fun p4Value(inner: ByteArray, counter: Long): ByteArray =
        ByteBuffer.allocate(9).put(0x10.toByte()).putLong(counter).array() + P4Crypto.seal(p4Key, P4Crypto.nonce(1, counter), inner)

    /** The inner frame [op] for [id] at phone sequence [seq] (v2 header, one control fragment). */
    private fun frame(op: Int, id: Int, seq: Long, body: String = ""): String =
        toHex(rawFrame(op, id, seq, F_BOTH, hex(body), version = PipeWire.VERSION))

    // ---- Classification --------------------------------------------------------------------

    @Test
    fun theX2v2FixtureIsTheFirmwareFileAndEveryVectorIsClassified() {
        assertEquals(V2Fixtures.X2_SHA256, V2Fixtures.sha256(V2Fixtures.raw(V2Fixtures.X2_PATH)))
        assertEquals(97, vectors.size)
        assertEquals("every vector is classified once", vectors.map { it.getString("id") }, ROWS.map { it.id })
        for (row in ROWS) {
            val v = vector(row.id)
            val id = row.id
            assertEquals("$id direction", row.direction, v.getString("direction"))
            assertEquals("$id source", row.source, v.getString("source"))
            assertEquals("$id stage", row.stage, v.getString("stage"))
            assertEquals("$id att_mtu", row.mtu, v.getInt("att_mtu"))
            assertEquals("$id expected", row.expected, v.getString("expected"))
            if (row.direction == "p4_to_phone") {
                assertEquals("$id android_auth_cooldown", row.cooldown, v.getBoolean("android_auth_cooldown"))
                assertTrue("$id has a rule", v.getString("rule").isNotEmpty())
                assertEquals("$id source vs synthetic_frames", row.source == "contract_synthetic", v.has("synthetic_frames"))
            } else {
                assertEquals("$id auth_cooldown", row.cooldown, v.getBoolean("auth_cooldown"))
                assertEquals("$id session_continues", row.continues, v.getBoolean("session_continues"))
                assertEquals("$id p4_error", row.p4Error, v.getString("p4_error"))
                // The version signal and the strike, as the P4 decided them.
                val signal = id.startsWith("version_reset_v") && id != "version_reset_v1_code_3"
                assertEquals("$id version_signal", signal, v.getBoolean("version_signal"))
                val strike = signal || id == "hello_unanswered_disconnect" || id == "hello_unanswered_deadline"
                assertEquals("$id strike", strike, v.getBoolean("strike"))
            }
            // Every inner frame in X2 v2 speaks v2, except the version probes.
            for (f in V2Fixtures.frames(v).filter { it.inner != null }) {
                val version = f.inner!![0].toInt()
                val probe = id in setOf("version_reset_v1_header", "version_reset_v1_code_3", "hello_ack_v1_header", "inner_version_1_after_ready",
                    "inner_version_3", "version_reset_after_ready", "p4_hello_v1")
                if (!probe) assertEquals("$f of $id header byte", PipeWire.VERSION, version)
            }
        }
        // The fixture's own words for the two v2 rules this file leans on most.
        val fields = V2Fixtures.x2.getJSONObject("fields")
        assertTrue(fields.getString("refused_or_reset_ids").contains("answers CLOSE_ACK"))
        assertTrue(fields.getString("frame_order").contains("console_open_while_unwanted"))
    }

    // ---- P4 → phone: Android's answers -----------------------------------------------------

    @Test
    fun contractHandshakeVectorsEndTheSessionAsAnAuthenticationFailureWithNoFurtherValue() {
        // tampered_confirm_ack: X1's CCCD, HELLO, HELLO_ACK and CONFIRM, then the tampered CONFIRM_ACK.
        for (id in listOf("tampered_confirm_ack", "p4_reject")) {
            val p = phone()
            for (f in x1.take(4)) {
                p.advanceTo(f.t + BASE)
                if (f.fromP4) { if (f.kind == "cccd_enable") p.subscribe() else p.write(f.value) }
            }
            assertEquals("$id: HELLO and CONFIRM", listOf(x1[1], x1[3]).map { toHex(it.value) }, p.sent.map { toHex(it.value) })
            deliver(p, frames(id).single())
            assertEquals(if (id == "p4_reject") "REJECT 2" else "channel refused the value", p.ended)
            assertEquals("$id: nothing after (no REJECT of ours)", 2, p.sent.size)
            assertNull(p.session)
        }
        val p = phone()
        p.advanceTo(BASE)
        p.subscribe()
        deliver(p, frames("zero_device_public_key").single())
        assertEquals("channel refused the value", p.ended)
        assertEquals("zero_device_public_key: only HELLO", 1, p.sent.size)
        // replayed_p4_data: X1's pipe HELLO a second time after READY.
        val q = prefixed("pipe")
        val replay = frames("replayed_p4_data").single()
        assertArrayEquals(x1[5].value, replay.value)
        deliver(q, replay)
        assertEquals("channel refused the value", q.ended)
        assertEquals("no stream-0 RESET after a crypto failure", 3, q.sent.size)
    }

    /**
     * Erratum 7 / §6.2 #2–#3: Android's LINK_STATE 0 (the vector's phone frame, byte for byte)
     * crosses the P4's console OPEN; Android refuses it with 16, answers the CLOSE 4 that crossed
     * that refusal with CLOSE_ACK, and owes a LINK_STATE with its current flags, which keeps the 1 s
     * spacing from the first: OPEN_ERR 16, CLOSE_ACK, then LINK_STATE 0.
     */
    @Test
    fun consoleOpenWhileUnwantedGetsOpenErr16CloseAckThenLinkState0() {
        val (open, linkState, close) = frames("console_open_while_unwanted")
        assertFalse(linkState.fromP4)
        val p = prefixed("pipe")
        p.advanceTo(open.t - 1 + BASE)
        // Relay forwarding and the console both off: flags 0, as the vector's phone has them.
        p.relayEnabled = false
        p.setConsoleWanted(false)
        assertEquals("Android's LINK_STATE 0 is the vector's", toHex(linkState.value), toHex(p.sent[3].value))
        val queuedAt = p.sent[3].at
        deliver(p, open)
        deliver(p, close)
        p.runFor(2_000)
        assertEquals(
            listOf(frame(Op.OPEN_ERR, 1, 2, "1000"), frame(Op.CLOSE_ACK, 1, 3), frame(0x32, 0, 4, "00000000")),
            answers(p, 4),
        )
        assertTrue("the second LINK_STATE keeps the 1 s spacing", p.sent[6].at - queuedAt >= PipeWire.LINK_STATE_SPACING_MS)
        assertNull(p.ended)
        assertEquals(PipeSession.State.READY, p.session!!.state)
        assertNull("no console was opened", p.console)
        assertTrue(p.published.isEmpty())
    }

    /**
     * §6.2 #2: the console's OPEN_OK and Android's RESET 1 (the malformed-record path) are the
     * vector's phone frames byte for byte; the P4's CLOSE 2, queued before that RESET arrived,
     * gets CLOSE_ACK (never the relay bound) and the session continues.
     */
    @Test
    fun consoleClose2AfterReset1GetsCloseAck() {
        val (open, ok, reset, close) = frames("console_close_2_after_reset_1")
        val p = prefixed("pipe")
        deliver(p, open)
        assertEquals(toHex(ok.value), toHex(p.sent[3].value))
        p.advanceTo(reset.t + BASE)
        p.resetStream(1, PipeError.BAD_PROTOCOL)
        assertEquals(toHex(reset.value), toHex(p.sent[4].value))
        deliver(p, close)
        p.runFor(2_000)
        assertEquals(listOf(frame(Op.CLOSE_ACK, 1, 3)), answers(p, 5))
        assertNull(p.ended)
        assertEquals(listOf("closed:null"), p.consoleEvents.getValue(1))
    }

    /** R2 admit: relay off (or no destination) gives 16, and the flag change follows as LINK_STATE 2. */
    @Test
    fun relayOpenWhileRelayOffGetsOpenErr16() {
        val p = prefixed("pipe")
        deliver(p, frames("relay_open_while_relay_off").single()) { it.relayOffCrossing() }
        p.runFor(500)
        assertEquals(listOf(frame(Op.OPEN_ERR, 1, 1, "1000"), frame(0x32, 0, 2, "02000000")), answers(p, 3))
        assertNull(p.ended)
    }

    /**
     * firmware-009 §5.4 / §6.2 #8: a v1 P4's HELLO gets exactly `01 25 0000 00000000 0200 03 00 |
     * 0200` (v1 header, sequence 0) as Android's first and only inner frame, before any HELLO_ACK,
     * and the session ends as a version mismatch. It is the value X2's `version_reset_v1_header`
     * vector sends, byte for byte.
     */
    @Test
    fun aV1HelloGetsExactlyTheV1HeaderVersionSignal() {
        val p = prefixed("pipe_hello")
        val hello = frames("p4_hello_v1").single()
        assertEquals("the v1 golden's first P4 DATA", V2Fixtures.goldenV1.getString("p4_to_phone_data_hex"), toHex(hello.value))
        deliver(p, hello)
        assertEquals(PipeError.UNSUPPORTED_VERSION, p.endError)
        assertTrue(p.session!!.versionMismatch)
        assertFalse(p.session!!.helloAckSent)
        assertEquals(3, p.sent.size)
        assertEquals("0125000000000000020003000200", toHex(opened(p.sent[2].value)))
        assertEquals(toHex(PipeWire.VERSION_SIGNAL), toHex(opened(p.sent[2].value)))
        assertEquals(1L, counterOf(p.sent[2].value))
        assertEquals("X2's version_reset_v1_header is this value", toHex(frames("version_reset_v1_header").single().value), toHex(p.sent[2].value))
    }

    @Test
    fun syntheticVectorsGetTheirRefusals() {
        // An undefined P4 flag bit in HELLO: BAD_PROTOCOL before any HELLO_ACK, so nothing is sent.
        prefixed("pipe_hello").let { p ->
            deliver(p, frames("p4_hello_bad_flag_bit").single())
            assertEquals(PipeError.BAD_PROTOCOL, p.endError)
            assertEquals("HELLO and CONFIRM only", 2, p.sent.size)
        }
        // After READY a protocol failure ends the session with a stream-0 RESET 1.
        for (id in listOf("console_open_len_1", "console_close_reason_6_from_p4", "relay_close_reason_2_from_p4", "fin_on_console_from_p4",
            "link_state_bad_flag_bit_from_p4", "p4_reset_19")) {
            val p = prefixed("pipe")
            val fs = frames(id)
            fs.dropLast(1).forEach { deliver(p, it) }
            val before = p.sent.size
            deliver(p, fs.last())
            assertEquals("$id", PipeError.BAD_PROTOCOL, p.endError)
            assertEquals("$id: a stream-0 RESET 1 is the last value", frame(Op.RESET, 0, before - 2L, "0100"), toHex(opened(p.sent.last().value)))
            assertEquals("$id", before + 1, p.sent.size)
        }
        // A console OPEN on port 2: OPEN_ERR 17, no LINK_STATE (17 is not 16), the session continues.
        prefixed("pipe").let { p ->
            deliver(p, frames("console_open_port_2").single())
            p.runFor(1_500)
            assertEquals(listOf(frame(Op.OPEN_ERR, 1, 1, "1100")), answers(p, 3))
            assertNull(p.ended)
        }
        // A second console OPEN while the first is open: OPEN_ERR 9; stream 1 continues.
        prefixed("pipe").let { p ->
            val (first, second) = frames("second_console_open")
            deliver(p, first)
            deliver(p, second)
            p.runFor(500)
            assertEquals(listOf(frame(Op.OPEN_OK, 1, 1, "00100000"), frame(Op.OPEN_ERR, 2, 2, "0900")), answers(p, 3))
            assertNotNull(p.console)
            assertEquals(1, p.console!!.streamId)
            assertNull(p.ended)
        }
        // A third relay OPEN: OPEN_ERR 9; streams 1 and 2 (still connecting) continue.
        prefixed("pipe").let { p ->
            frames("third_relay_open").forEach { deliver(p, it) }
            p.runFor(500)
            assertEquals(listOf(frame(Op.OPEN_ERR, 3, 1, "0900")), answers(p, 3))
            assertEquals(2, p.session!!.liveStreams)
            assertNull(p.ended)
        }
    }

    // ---- Phone → P4: Android's own values ---------------------------------------------------

    /**
     * [Kind.ANDROID_SENDS]: Android, put in each vector's situation, sends the vector's phone values
     * byte for byte (outer counter, inner sequence, opcode, stream, flags and body).
     */
    @Test
    fun androidSendsTheVectorsPhoneValuesByteForByte() {
        fun phoneValues(id: String) = frames(id).filter { !it.fromP4 }.map { toHex(it.value) }
        fun sentFrom(p: V2Phone, k: Int) = p.sent.drop(k).map { toHex(it.value) }

        // wrong_passphrase: Android's CONFIRM under a PSK from "WrongPipe!456" is the vector's.
        run {
            val wrong = (PipeSecret.normalize("WrongPipe!456") as PipeSecret.Result.Ok).bytes
            val ch = PipeSecureChannel(PipeSecret.derivePsk(wrong), V2Fixtures.random(), hex(V2Fixtures.x1.getString("phone_private_key_hex")))
            val fs = frames("wrong_passphrase")
            assertEquals(toHex(fs[1].value), toHex(ch.hello()))
            val confirm = ch.receive(fs[2].value) as PipeSecureChannel.Rx.Reply
            assertEquals(toHex(fs[3].value), toHex(confirm.value))
        }
        // hello_ack_relay_off: relay off at the HELLO: Android's HELLO_ACK carries flags 2.
        prefixed("pipe") { it.relayEnabled = false }.let { p ->
            assertEquals(phoneValues("hello_ack_relay_off"), sentFrom(p, 2))
            assertEquals(PipeWire.PHONE_CONSOLE_WANTED, p.session!!.announcedFlags)
        }
        // link_state_relay_off: relay goes off after READY: LINK_STATE 2 at once.
        prefixed("pipe").let { p ->
            p.advanceTo(frames("link_state_relay_off").single().t + BASE)
            p.relayEnabled = false
            p.setConsoleWanted(true) // the engine's flagsChanged(): a send opportunity
            assertEquals(phoneValues("link_state_relay_off"), sentFrom(p, 3))
        }
        // session_reset_paused: the lifecycle pauses the link: RESET 18.
        prefixed("pipe").let { p ->
            p.advanceTo(frames("session_reset_paused").single().t + BASE)
            p.pause()
            assertEquals(phoneValues("session_reset_paused"), sentFrom(p, 3))
        }
        // phone_reset_stream_0: 150 s without a P4 frame ends the session with RESET 13 (DEADLINE).
        prefixed("pipe").let { p ->
            p.runFor(PipeWire.SILENCE_MS + PipeEngine.TICK_MS)
            assertEquals(PipeError.DEADLINE, p.endError)
            assertEquals(phoneValues("phone_reset_stream_0"), sentFrom(p, 3))
        }
        // session_reset_version_after_ready: a P4 frame under header byte 1 after READY is a plain
        // version error: RESET 2 under Android's own v2 header (not the version signal).
        prefixed("pipe").let { p ->
            p.advanceTo(141 + BASE)
            p.write(p4Value(hex("01300000010000000400030001020304"), 2))
            assertEquals(PipeError.UNSUPPORTED_VERSION, p.endError)
            assertFalse(p.session!!.versionMismatch)
            assertEquals(phoneValues("session_reset_version_after_ready"), sentFrom(p, 3))
        }
        // The console's OPEN_OK 4096, at once.
        prefixed("pipe").let { p ->
            deliver(p, frames("console_open_ok_4096").first())
            assertEquals(phoneValues("console_open_ok_4096"), sentFrom(p, 3))
        }
        // OPEN_ERR 16 for a console OPEN that crossed CONSOLE_WANTED falling.
        prefixed("pipe").let { p ->
            deliver(p, frames("open_err_service_off_console").first()) { it.consoleUnwantedCrossing() }
            assertEquals(phoneValues("open_err_service_off_console"), sentFrom(p, 3).take(1))
        }
        // OPEN_ERR 16 for a relay OPEN that crossed relay off.
        prefixed("pipe").let { p ->
            deliver(p, frames("open_err_service_off_relay").first()) { it.relayOffCrossing() }
            assertEquals(phoneValues("open_err_service_off_relay"), sentFrom(p, 3).take(1))
        }
        // OPEN_ERR 5 for an allowed relay OPEN while the VPN is down.
        prefixed("pipe").let { p ->
            deliver(p, frames("open_err_vpn").first()) { it.vpnDownCrossing() }
            assertEquals(phoneValues("open_err_vpn"), sentFrom(p, 3).take(1))
        }
        // console_stream_reset_1: OPEN_OK, then RESET 1 (the malformed-record path).
        prefixed("pipe").let { p ->
            val fs = frames("console_stream_reset_1")
            deliver(p, fs[0])
            p.advanceTo(fs[2].t + BASE)
            p.resetStream(1, PipeError.BAD_PROTOCOL)
            assertEquals(phoneValues("console_stream_reset_1"), sentFrom(p, 3))
        }
        // console_close_reason_0: OPEN_OK, then the app's close: CLOSE 0; the P4's CLOSE_ACK retires it.
        prefixed("pipe").let { p ->
            val fs = frames("console_close_reason_0")
            deliver(p, fs[0])
            p.advanceTo(fs[2].t + BASE)
            p.console!!.close()
            assertEquals(phoneValues("console_close_reason_0"), sentFrom(p, 3).take(2))
            deliver(p, fs[3])
            assertNull(p.ended)
            assertNull(p.session!!.find(1))
            assertEquals(listOf("closed:null"), p.consoleEvents.getValue(1))
        }
        // version_reset_v1_header: see aV1HelloGetsExactlyTheV1HeaderVersionSignal.
        assertEquals(ROWS.filter { it.kind == Kind.ANDROID_SENDS }.map { it.id }.toSet(), setOf(
            "wrong_passphrase", "hello_ack_relay_off", "link_state_relay_off", "session_reset_paused", "phone_reset_stream_0",
            "session_reset_version_after_ready", "console_open_ok_4096", "open_err_service_off_console", "open_err_service_off_relay",
            "open_err_vpn", "console_stream_reset_1", "console_close_reason_0", "version_reset_v1_header",
        ))
    }

    /**
     * [Kind.NOT_ANDROIDS]: the probes the fixture phone sends are values Android's code never
     * produces. Shown on Android's own paths: its HELLO_ACK and LINK_STATE under every flag value,
     * its version signal, its outer counters and inner sequences in a whole X1 session, its OPEN_OK
     * windows, its credit, its CLOSE (only CLOSE 0 on the console), and the queue rules it shares
     * with the P4 (12 messages; PONG coalesced to the newest cookie).
     */
    @Test
    fun androidNeverProducesTheProbes() {
        // HELLO_ACK: v2 header, max_streams 3, flags within RELAY_ON | CONSOLE_WANTED, whatever the app says.
        for (bits in 0..3) {
            val p = prefixed("pipe") { it.relayEnabled = bits and 1 != 0; it.setConsoleWanted(bits and 2 != 0) }
            val ack = opened(p.sent[2].value)
            assertEquals(listOf(2, Op.HELLO_ACK, 3, bits), listOf(ack[0].toInt(), ack[1].toInt(), ack[12 + 16].toInt(), ack[12 + 17].toInt()))
            for (probe in listOf("hello_ack_v1_header", "hello_ack_max_streams_2", "hello_ack_bad_flag_bit", "link_state_before_ready",
                "version_reset_v2_header", "version_reset_v1_code_3", "hello_reset_code_13")) {
                assertNotEquals("$probe is not Android's first pipe value", toHex(frames(probe).single().value), toHex(p.sent[2].value))
            }
        }
        // LINK_STATE: stream 0, one fragment, a 4-byte body with only bits 0–1; never on a nonzero stream.
        val p = prefixed("pipe")
        for (bits in listOf(2, 0, 1, 3)) {
            p.runFor(PipeWire.LINK_STATE_SPACING_MS)
            p.relayEnabled = bits and 1 != 0
            p.setConsoleWanted(bits and 2 != 0)
            val ls = opened(p.sent.last().value)
            assertEquals(listOf(2, 0x32, 0, 4, F_BOTH), listOf(ls[0].toInt(), ls[1].toInt(), u16(ls, 2), u16(ls, 8), ls[10].toInt()))
            assertEquals(bits.toLong(), u32(ls, 12))
        }
        // Counters and sequences: strictly +1 from 1 in a whole session (no gaps, no repeats, no 2^63).
        val r = V2Phone(247, V2Fixtures.psk, hex(V2Fixtures.x1.getString("phone_private_key_hex")), V2Fixtures.random(), BASE, V2Fixtures.x1Targets())
        for (f in x1.take(7)) { r.advanceTo(f.t + BASE); if (f.fromP4) { if (f.kind == "cccd_enable") r.subscribe() else r.write(f.value) } }
        r.pause()
        val data = r.sent.filter { it.inner != null }
        assertEquals((1L..data.size).toList(), data.map { counterOf(it.value) })
        assertEquals((0L until data.size).toList(), data.map { u32(opened(it.value), 4) })
        // OPEN_OK: 1024 for a relay, 4096 for the console, never 4097; Android's credit never runs past
        // consumed + 4096, and it never repeats a grant.
        val q = prefixed("pipe")
        q.write(p4Value(hex("02100100010000000c00030000040000bb010104c000020a"), 2))
        q.advanceTo(q.now + 100)
        q.connect(1)
        q.runFor(200)
        assertEquals(listOf(frame(Op.OPEN_OK, 1, 1, "00040000"), frame(Op.CREDIT, 1, 2, "00100000")), answers(q, 3))
        assertNotEquals(toHex(frames("open_ok_window_4097")[1].value), toHex(q.sent[3].value))
        assertNotEquals(toHex(frames("open_ok_window_4096")[1].value), toHex(q.sent[3].value))
        // Android stops at the P4's window: 1100 bytes from TCP, 1024 sent until the P4's CREDIT.
        q.tcpRead(1, ByteArray(1100) { (it * 7).toByte() })
        q.runFor(1_000)
        val sentData = q.sent.drop(5).map { opened(it.value) }.filter { it[1].toInt() == Op.DATA }.sumOf { u16(it, 8) }
        assertEquals(1024, sentData)
        // Android's only CLOSE is CLOSE 0 on the console; it never FINs the console.
        val c = prefixed("pipe")
        c.write(p4Value(hex("0210010001000000080003000010000001000400"), 2))
        c.tcpEof(1)
        c.console!!.close()
        c.runFor(500)
        assertEquals(listOf(frame(Op.OPEN_OK, 1, 1, "00100000"), frame(Op.CLOSE, 1, 2, "0000"), frame(0x32, 0, 3, "03000000")), answers(c, 3))
        // The control queue (as the P4's, control_queue_12 / ping_flood_coalesced_pong): 11 CLOSE_ACKs
        // for a refused id and 20 PINGs coalesced into one PONG (newest cookie) fill its 12 entries
        // exactly; a 13th message ends the session with NO_RESOURCES.
        fun ready(): Pair<PipeSession, Device> {
            val s = PipeSession(219, 0, admit = { PipeError.CONNECT_FAILED }, random = FakeRandom(PHONE_NONCE), flags = { 3 })
            val dev = Device(219)
            dev.send(s, Op.HELLO, 0, hex("0807060504030201") + byteArrayOf(3, 1) + le16(219))
            dev.send(s, Op.OPEN, 1, openBody(ADDR_IPV4, TEST_IPV4, 443))
            drain(s)
            for (k in 1..11) assertEquals("CLOSE $k for the refused id", PipeSession.Rx.ACCEPTED, dev.send(s, Op.CLOSE, 1, le16(0)))
            for (cookie in 1..20) assertEquals(PipeSession.Rx.ACCEPTED, dev.send(s, Op.PING, 0, le32(cookie.toLong())))
            assertEquals(12, s.queuedControl)
            return s to dev
        }
        ready().let { (s, _) ->
            val out = drain(s)
            assertEquals(11, out.count { it.op == Op.CLOSE_ACK })
            assertEquals(listOf(20L), out.filter { it.op == Op.PONG }.map { u32(it.body, 0) })
            assertEquals(PipeSession.State.READY, s.state)
        }
        ready().let { (s, dev) ->
            assertEquals(PipeSession.Rx.REJECTED, dev.send(s, Op.CLOSE, 1, le16(0)))
            assertEquals(PipeError.NO_RESOURCES, s.error)
        }
    }

    /**
     * [Kind.OUTER]: the outer channel is HW1-PIPE-v1, unchanged by v2. Android's HELLO is X1's in
     * every handshake vector that has one; the tampered and console-domain CONFIRMs differ from
     * Android's own; an MTU below 64 gives no frame limit, so no session starts; Android's public
     * key is never zero or low-order (it is X1's).
     */
    @Test
    fun outerChannelVectorsMeetAndroidsUnchangedChannel() {
        val hello = toHex(x1[1].value)
        for (id in listOf("wrong_passphrase", "console_domain", "tampered_confirm", "data_before_confirm", "peer_silent_after_hello_ack",
            "secure_expiry_local_stall", "hello_ack_completion_timeout", "disconnect_during_handshake")) {
            assertEquals("$id starts with Android's HELLO", hello, toHex(frames(id)[1].value))
        }
        for (id in listOf("zero_public_key", "low_order_public_key", "short_hello", "phone_sends_reject")) {
            assertNotEquals("$id's first phone value is not Android's HELLO", hello, toHex(frames(id)[1].value))
        }
        assertNotEquals(toHex(x1[3].value), toHex(frames("tampered_confirm")[3].value))
        assertEquals(1, x1[3].value.indices.count { x1[3].value[it] != frames("tampered_confirm")[3].value[it] })
        assertNotEquals(toHex(x1[3].value), toHex(frames("console_domain")[3].value))
        assertEquals(0, PipeWire.frameLimit(63))
        assertEquals(PipeWire.MIN_MTU, 64)
    }
}
