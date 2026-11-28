package com.hardwareone.console.security

import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SecureChannel] against the firmware's own interop vectors for the console channel
 * (`tools/ble_secure/fixtures/secure_channel_v1_vectors.json`, copied byte-identical into
 * `src/test/resources/secure/`): the versioned HELLO / HELLO_ACK, the key schedule, CONFIRM,
 * CONFIRM_ACK, an app→device DATA frame, and a text and a binary device→app reply.
 */
class SecureChannelFixtureTest {

    private val v: JSONObject by lazy {
        val stream = SecureChannelFixtureTest::class.java.getResourceAsStream("/secure/secure_channel_v1_vectors.json")
            ?: error("fixture missing")
        JSONObject(stream.bufferedReader().use { it.readText() })
    }

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** An app channel through HELLO with the fixture's fixed key and nonce. */
    private fun appAfterHello(): Pair<SecureChannel, ByteArray> {
        val hs = v.getJSONObject("handshake")
        val psk = SecureChannel.derivePsk(hs.getString("passphrase_utf8"))
        val app = SecureChannel(psk)
        val hello = app.hello(X25519PrivateKeyParameters(hex(hs.getString("app_private_key_hex")), 0), hex(hs.getString("app_nonce_hex")))
        return app to hello
    }

    @Test
    fun theWholeExchangeMatchesTheFirmwaresVectors() {
        val hs = v.getJSONObject("handshake")
        val protocol = v.getJSONObject("protocol")
        assertEquals("HW1-SC-v1", protocol.getString("label_ascii"))
        assertEquals(protocol.getInt("channel_version"), SecureChannel.CHANNEL_VERSION.toInt())
        assertEquals(v.getJSONObject("derived").getString("psk_hex"), SecureChannel.derivePsk(hs.getString("passphrase_utf8")).hex())

        val (app, hello) = appAfterHello()
        assertEquals(hs.getString("hello_hex"), hello.hex())
        assertEquals(SecureChannel.HELLO_SIZE, hello.size)
        assertEquals("version byte", protocol.getInt("channel_version"), hello[1].toInt())

        val confirm = app.onHelloAck(hex(hs.getString("hello_ack_hex")))
        assertNotNull(confirm)
        val conf = v.getJSONObject("confirmation")
        assertEquals(conf.getString("confirm_hex"), confirm!!.hex())
        assertTrue(app.onConfirmAck(hex(conf.getString("confirm_ack_hex"))))
        assertEquals(SecureChannel.State.ESTABLISHED, app.state)

        val c2d = v.getJSONObject("c2d_data")
        assertEquals(1, c2d.getInt("counter"))
        assertEquals(c2d.getString("frame_hex"), app.encrypt(c2d.getString("plaintext_utf8").toByteArray()).hex())

        // A three-fragment text reply, then a binary one (fragment ver 0x02).
        val text = v.getJSONObject("d2c_text_reply")
        val frames = text.getJSONArray("frames_hex")
        val fragments = text.getJSONArray("plaintext_fragments_hex")
        var assembled: SecureChannel.Assembled? = null
        for (i in 0 until frames.length()) {
            val pt = app.decrypt(hex(frames.getString(i)))!!
            assertEquals(fragments.getString(i), pt.hex())
            val m = app.reassemble(pt, nowMs = 0)
            if (i < frames.length() - 1) assertNull(m) else assembled = m
        }
        assertFalse(assembled!!.binary)
        assertEquals(text.getString("payload_utf8"), String(assembled.bytes, Charsets.UTF_8))

        val bin = v.getJSONObject("d2c_binary_reply")
        val pt = app.decrypt(hex(bin.getString("frame_hex")))!!
        assertEquals(bin.getString("plaintext_fragment_hex"), pt.hex())
        val m = app.reassemble(pt, nowMs = 0)!!
        assertTrue(m.binary)
        assertArrayEquals(hex(bin.getString("payload_hex")), m.bytes)
    }

    @Test
    fun aHelloAckOfAnotherVersionIsRefusedAndAGrownOneIsRead() {
        val ack = hex(v.getJSONObject("handshake").getString("hello_ack_hex"))
        // Another version: refused, and the version is readable for the message.
        val (other, _) = appAfterHello()
        val v2 = ack.copyOf().also { it[1] = 2 }
        assertNull(other.onHelloAck(v2))
        assertEquals(2.toByte(), other.helloAckVersion(v2))
        assertEquals(SecureChannel.State.FAILED, other.state)
        // The pre-version 49-byte form (an older firmware) is refused.
        val (old, _) = appAfterHello()
        assertNull(old.onHelloAck(byteArrayOf(SecureChannel.T_HELLO_ACK) + ack.copyOfRange(2, ack.size)))
        // HELLO_ACK may grow at its end: the first 50 bytes are read, the same keys result.
        val (grown, _) = appAfterHello()
        val confirm = grown.onHelloAck(ack + byteArrayOf(0x7f, 0x00))
        assertEquals(v.getJSONObject("confirmation").getString("confirm_hex"), confirm!!.hex())
    }
}
