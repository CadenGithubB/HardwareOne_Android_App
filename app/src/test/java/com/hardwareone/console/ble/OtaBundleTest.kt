package com.hardwareone.console.ble

import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * [OtaBundle.parse] against packages built here the way `tools/ota/make_manifest.py` and
 * `make_bundle.py` build them: the envelope's `signature.keyId`, unknown envelope keys, and the
 * signed payload's `minDataSchema` / `maxDataSchema` / `minReaderVersion` with reserved bytes
 * 210..219 ignored (hw1_ota_protocol.h).
 */
class OtaBundleTest {

    private companion object {
        /** One RSA-3072 key for every test (generating one takes a moment). */
        val key: KeyPair by lazy {
            KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
        }
        val other: KeyPair by lazy {
            KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
        }
    }

    private class Fields(
        var minSchema: Int = 1,
        var maxSchema: Int = 1,
        var minReader: Int = 1,
        var reserved: Byte = 0,
        var formatVersion: Int = 1,
        var keyId: String? = null,     // null = the signing key's own
        var extraEnvelopeKey: Boolean = false,
    )

    private val version = "1.0.1"
    private val project = "hardwareone-idf"

    private fun firmware(): ByteArray {
        val image = ByteArray(32 + 256 + 64) { (it % 7).toByte() }
        ByteBuffer.wrap(image, 32, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(0xABCD5432.toInt())
        fun cstr(off: Int, s: String) { ByteArray(32).also { s.toByteArray().copyInto(it) }.copyInto(image, off) }
        cstr(32 + 16, version)
        cstr(32 + 48, project)
        return image
    }

    private fun payload(image: ByteArray, f: Fields): ByteArray {
        val p = ByteArray(224)
        val b = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0, 0x314D3148)
        b.putShort(4, 1)
        b.putShort(6, 224)
        fun text(off: Int, cap: Int, s: String) { ByteArray(cap).also { s.toByteArray().copyInto(it) }.copyInto(p, off) }
        text(8, 24, "feathers3")
        text(32, 24, "hw1-f3-ota-v1")
        text(56, 32, project)
        text(88, 48, version)
        b.putInt(136, image.size)
        MessageDigest.getInstance("SHA-256").digest(image).copyInto(p, 140)
        text(172, 32, "1.0.0")
        b.putShort(204, f.minSchema.toShort())
        b.putShort(206, f.maxSchema.toShort())
        b.putShort(208, f.minReader.toShort())
        for (i in 210 until 220) p[i] = f.reserved
        b.putInt(220, CRC32().apply { update(p, 0, 220) }.value.toInt())
        return p
    }

    private fun sign(payload: ByteArray, k: KeyPair): ByteArray =
        Signature.getInstance("SHA256withRSAandMGF1", BouncyCastleProvider()).run {
            setParameter(PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1))
            initSign(k.private)
            update(payload)
            sign()
        }

    private fun keyIdOf(k: KeyPair) =
        MessageDigest.getInstance("SHA-256").digest(k.public.encoded).joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(16)

    private fun pem(k: KeyPair) =
        "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(k.public.encoded) +
            "\n-----END PUBLIC KEY-----\n"

    private fun bundle(f: Fields = Fields(), bundledKey: KeyPair = key): ByteArray {
        val image = firmware()
        val p = payload(image, f)
        val envelope = JSONObject()
            .put("format", "hardwareone-ota-envelope")
            .put("formatVersion", f.formatVersion)
            .put("payload", Base64.getEncoder().encodeToString(p))
            .put("signature", JSONObject().apply {
                put("algorithm", "rsa-pss-sha256")
                if (f.keyId != "") put("keyId", f.keyId ?: keyIdOf(key))
                put("value", Base64.getEncoder().encodeToString(sign(p, key)))
                if (f.extraEnvelopeKey) put("comment", "a later release's field")
            })
        if (f.extraEnvelopeKey) envelope.put("notes", "ignored")
        val meta = JSONObject()
            .put("format", "hardwareone-ota-bundle").put("formatVersion", 1)
            .put("manifest", "manifest.json").put("firmware", "firmware.bin").put("publicKey", "public-key.pem")
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in listOf(
                "bundle.json" to meta.toString().toByteArray(),
                "manifest.json" to envelope.toString().toByteArray(),
                "public-key.pem" to pem(bundledKey).toByteArray(),
                "firmware.bin" to image,
            )) {
                val e = ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    size = bytes.size.toLong()
                    compressedSize = bytes.size.toLong()
                    crc = CRC32().apply { update(bytes) }.value
                }
                zip.putNextEntry(e)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun refused(bytes: ByteArray, expect: String) {
        try {
            OtaBundle.parse(bytes)
            fail("accepted; expected '$expect'")
        } catch (e: IllegalArgumentException) {
            assertTrue("'${e.message}' should mention '$expect'", e.message!!.contains(expect))
        }
    }

    @Test
    fun aCurrentPackageParsesWithItsKeyIdAndSchemaRange() {
        val b = OtaBundle.parse(bundle(Fields(minSchema = 1, maxSchema = 3, reserved = 0x5a, extraEnvelopeKey = true)))
        assertEquals(keyIdOf(key), b.keyId)
        assertEquals(b.publicKeyFingerprint.take(16), b.keyId)
        assertEquals(1 to 3, b.minDataSchema to b.maxDataSchema)
        assertEquals(1, b.minReaderVersion)
        assertEquals(version, b.version)
        assertEquals("feathers3" to "hw1-f3-ota-v1", b.board to b.layout)
        // minReaderVersion 0 (a writer before the field) reads too.
        assertEquals(0, OtaBundle.parse(bundle(Fields(minReader = 0))).minReaderVersion)
    }

    @Test
    fun theKeyIdIsRequiredAndMustNameTheBundledKey() {
        refused(bundle(Fields(keyId = "")), "keyId")
        refused(bundle(Fields(keyId = "ABCDEF0123456789")), "keyId")
        refused(bundle(Fields(keyId = keyIdOf(other))), "not the bundled public key")
        // The envelope names our key but the bundle carries another one.
        refused(bundle(bundledKey = other), "not the bundled public key")
    }

    @Test
    fun aPackageForANewerReaderIsRefusedAsSuch() {
        refused(bundle(Fields(minReader = OtaBundle.MANIFEST_READER_VERSION + 1)), "needs a newer app")
        refused(bundle(Fields(formatVersion = 2)), "needs a newer app")
    }

    @Test
    fun anInvalidDataSchemaRangeIsRefused() {
        refused(bundle(Fields(minSchema = 0, maxSchema = 1)), "data-schema range")
        refused(bundle(Fields(minSchema = 3, maxSchema = 2)), "data-schema range")
    }
}
