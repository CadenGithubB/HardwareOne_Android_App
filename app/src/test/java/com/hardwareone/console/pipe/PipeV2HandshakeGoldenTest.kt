package com.hardwareone.console.pipe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The v2 handshake golden, `phone_secure_channel_v1_pipe_v2_vectors.json` (SHA-256 pinned in
 * [V2Fixtures]; firmware-009 §3): the MTU-247 transcript from the phone's secure HELLO to the first
 * DATA value each way, with inner protocol v2 inside an unchanged HW1-PIPE-v1 outer channel.
 *
 * Android must produce it from its own classes: [PipeSecret] derives the PSK from the passphrase,
 * [PipeSecureChannel] (with the golden's phone key and nonce) sends HELLO and CONFIRM and opens the
 * P4's values, and [PipeSession] (P = 219, flags RELAY_ON | CONSOLE_WANTED) answers the P4's v2 HELLO
 * with exactly the golden's HELLO_ACK, which the channel seals to exactly the golden's DATA value.
 * Its 14 handshake and key fields are the frozen v1 golden's; only the four inner-frame fields
 * changed, and only in the v2 bytes (header byte, max_streams, flags).
 */
class PipeV2HandshakeGoldenTest {
    private val g = V2Fixtures.golden
    private val v1 = V2Fixtures.goldenV1

    private fun bytes(name: String) = hex(g.getString(name))

    private val handshakeFields = listOf(
        "psk_hex", "phone_private_key_hex", "phone_public_key_hex", "device_private_key_hex", "device_public_key_hex",
        "phone_nonce_hex", "device_nonce_hex", "shared_secret_hex", "phone_to_p4_key_hex", "p4_to_phone_key_hex",
        "hello_hex", "hello_ack_hex", "confirm_hex", "confirm_ack_hex",
    )
    private val innerFields = listOf(
        "p4_to_phone_plaintext_hello_hex", "p4_to_phone_data_hex", "phone_to_p4_plaintext_hello_ack_hex", "phone_to_p4_data_hex",
    )

    @Test
    fun theGoldenIsTheFirmwareFileAndKeepsTheV1Handshake() {
        assertEquals(V2Fixtures.GOLDEN_SHA256, V2Fixtures.sha256(V2Fixtures.raw(V2Fixtures.GOLDEN_PATH)))
        assertEquals(14, handshakeFields.size)
        for (name in handshakeFields) assertEquals(name, v1.getString(name), g.getString(name))
        for (name in listOf("passphrase_utf8", "label_ascii")) assertEquals(name, v1.getString(name), g.getString(name))
        assertEquals(listOf(100_000L, 247L, 1L), listOf(g.getLong("pbkdf2_iterations"), g.getLong("att_mtu"), g.getLong("data_counter_each_direction")))
        assertEquals("every field is one of the two kinds", (handshakeFields + innerFields + listOf("passphrase_utf8", "label_ascii", "pbkdf2_iterations", "att_mtu", "data_counter_each_direction")).toSet(), g.keys().asSequence().toSet())
        // The inner frames moved from v1 to v2 in exactly the v2 bytes: header byte, max_streams, flags.
        val p4v1 = hex(v1.getString("p4_to_phone_plaintext_hello_hex"))
        val p4v2 = bytes("p4_to_phone_plaintext_hello_hex")
        assertEquals(listOf(0, 20, 21), p4v1.indices.filter { p4v1[it] != p4v2[it] })
        assertEquals(listOf(2, 3, 1), listOf(p4v2[0].toInt(), p4v2[20].toInt(), p4v2[21].toInt()))
        val ackV1 = hex(v1.getString("phone_to_p4_plaintext_hello_ack_hex"))
        val ackV2 = bytes("phone_to_p4_plaintext_hello_ack_hex")
        assertEquals(listOf(0, 28, 29), ackV1.indices.filter { ackV1[it] != ackV2[it] })
        assertEquals(listOf(2, 3, 3), listOf(ackV2[0].toInt(), ackV2[28].toInt(), ackV2[29].toInt()))
        for (name in innerFields) assertNotEquals(name, v1.getString(name), g.getString(name))
    }

    @Test
    fun androidDerivesThePskAndRunsTheSecureHandshake() {
        val ok = PipeSecret.normalize(g.getString("passphrase_utf8")) as PipeSecret.Result.Ok
        assertEquals(g.getString("psk_hex"), toHex(PipeSecret.derivePsk(ok.bytes)))
        val ch = PipeSecureChannel(bytes("psk_hex"), FakeRandom(bytes("phone_nonce_hex")), bytes("phone_private_key_hex"))
        assertEquals(g.getString("hello_hex"), toHex(ch.hello()))
        val confirm = ch.receive(bytes("hello_ack_hex"))
        assertTrue(confirm is PipeSecureChannel.Rx.Reply)
        assertEquals(g.getString("confirm_hex"), toHex((confirm as PipeSecureChannel.Rx.Reply).value))
        assertSame(PipeSecureChannel.Rx.Established, ch.receive(bytes("confirm_ack_hex")))
        val data = ch.receive(bytes("p4_to_phone_data_hex"))
        assertTrue(data is PipeSecureChannel.Rx.Data)
        assertEquals(g.getString("p4_to_phone_plaintext_hello_hex"), toHex((data as PipeSecureChannel.Rx.Data).plaintext))
    }

    /**
     * The P4's v2 HELLO (nonce, max_streams 3, CONSOLE_OFFERED, offer 219) through Android's session
     * at P = 219 with RELAY_ON | CONSOLE_WANTED: one HELLO_ACK, exactly the golden's plaintext, and
     * sealed at counter 1 exactly the golden's DATA value; the session is READY with the console offered.
     */
    @Test
    fun androidsSessionAnswersTheV2HelloWithTheGoldensHelloAck() {
        val ch = PipeSecureChannel(bytes("psk_hex"), FakeRandom(bytes("phone_nonce_hex")), bytes("phone_private_key_hex"))
        ch.hello()
        ch.receive(bytes("hello_ack_hex"))
        ch.receive(bytes("confirm_ack_hex"))
        val hello = (ch.receive(bytes("p4_to_phone_data_hex")) as PipeSecureChannel.Rx.Data).plaintext
        val frame = PipeWire.frameLimit(g.getInt("att_mtu"))
        assertEquals(219, frame)
        val session = PipeSession(
            maxFrame = frame, now = 0, admit = { null },
            random = FakeRandom(hex(V2Fixtures.x1.getJSONObject("pipe_nonces").getString("phone_hex"))),
            flags = { PipeWire.PHONE_RELAY_ON or PipeWire.PHONE_CONSOLE_WANTED },
        )
        assertEquals(PipeSession.Rx.ACCEPTED, session.receive(hello, hello.size, 1))
        assertEquals(PipeSession.State.READY, session.state)
        assertEquals(true, session.consoleOffered)
        val out = ByteArray(PipeWire.VALUE_CAP)
        val n = session.peek(out, 1)
        val ack = out.copyOf(n)
        assertEquals(g.getString("phone_to_p4_plaintext_hello_ack_hex"), toHex(ack))
        assertTrue(session.accept())
        assertEquals(0, session.peek(out, 1))
        val sealed = ch.seal(ack)!!
        assertEquals(g.getString("phone_to_p4_data_hex"), toHex(sealed))
        assertEquals(g.getLong("data_counter_each_direction"), counterOf(sealed))
        assertArrayEquals(bytes("phone_to_p4_data_hex"), sealed)
        assertEquals(PipeWire.PHONE_RELAY_ON or PipeWire.PHONE_CONSOLE_WANTED, session.announcedFlags)
    }
}
