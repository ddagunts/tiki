package com.tkey.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.AEADBadTagException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Test vectors are from teslamotors/vehicle-command `pkg/protocol/protocol.md`
 * ("Response authentication") and `internal/authentication/metadata_test.go`.
 */
class SessionTest {

    private val k = hex("1b2fce19967b79db696f909cff89ea9a")
    private val vin = "5YJ30123456789ABC".toByteArray(Charsets.US_ASCII)
    private val requestUuid = hex("1588d5a30eabc6f8fc9a951b11f6fd11")
    private val sessionInfo = hex(
        "0806124104c7a1f47138486aa4729971494878d33b1a24e39571f748a6e16c5955b3d877d3a6aaa0e9" +
            "55166474af5d32c410f439a2234137ad1bb085fd4e8813c958f11d971a104c463f9cc0d3d26906e9" +
            "82ed224adde6255a0a0000",
    )
    private val sessionInfoTag = hex("996c1fe38331be138f8039c194b14db2198846ed7d8251e6749284d7b32ea002")
    private val vehiclePublicKey = hex(
        "04c7a1f47138486aa4729971494878d33b1a24e39571f748a6e16c5955b3d877d3a6aaa0e955166474" +
            "af5d32c410f439a2234137ad1bb085fd4e8813c958f11d97",
    )

    @Test
    fun sessionInfoHmacMatchesProtocolVector() {
        assertArrayEquals(sessionInfoTag, Session(k).sessionInfoHmac(vin, requestUuid, sessionInfo))
    }

    @Test
    fun sessionInfoSubkeyMatchesProtocolVector() {
        // SESSION_INFO_KEY = HMAC-SHA256(K, "session info"). Checked independently of Session.newHmac
        // so the label/derivation is pinned to the spec.
        val subkey = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(k, "HmacSHA256"))
            doFinal("session info".toByteArray(Charsets.US_ASCII))
        }
        assertArrayEquals(hex("fceb679ee7bca756fcd441bf238bf2f338629b41d9eb9c67be1b32c9672ce300"), subkey)
    }

    @Test
    fun verifySessionInfoAcceptsAuthenticTag() {
        assertTrue(Session(k).verifySessionInfo(vin, requestUuid, sessionInfo, sessionInfoTag))
    }

    @Test
    fun verifySessionInfoRejectsTampering() {
        val session = Session(k)
        val flippedTag = sessionInfoTag.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        // Forged clock_time: the attack response authentication exists to stop.
        val forgedInfo = sessionInfo.copyOf().also { it[it.size - 3] = 0x7f }
        val otherUuid = requestUuid.copyOf().also { it[15] = 0 }

        assertFalse(session.verifySessionInfo(vin, requestUuid, sessionInfo, flippedTag))
        assertFalse(session.verifySessionInfo(vin, requestUuid, forgedInfo, sessionInfoTag))
        assertFalse(session.verifySessionInfo(vin, otherUuid, sessionInfo, sessionInfoTag))
        assertFalse(session.verifySessionInfo("5YJ30123456789ABD".toByteArray(), requestUuid, sessionInfo, sessionInfoTag))
        assertFalse(session.verifySessionInfo(vin, requestUuid, sessionInfo, ByteArray(0)))
        assertFalse(Session(ByteArray(16)).verifySessionInfo(vin, requestUuid, sessionInfo, sessionInfoTag))
    }

    @Test
    fun metadataChecksumMatchesGoVector() {
        val checksum = Metadata.sha256()
            .addByte(Metadata.Tag.SIGNATURE_TYPE, 0x05)
            .addByte(Metadata.Tag.DOMAIN, 0x02)
            .add(Metadata.Tag.PERSONALIZATION, "testVIN".toByteArray(Charsets.US_ASCII))
            .add(Metadata.Tag.EPOCH, hex("aada928a4f215f55f9e6e45e66b6521e"))
            .addUint32BE(Metadata.Tag.EXPIRES_AT, 0x0e74)
            .addUint32BE(Metadata.Tag.COUNTER, 0x053a)
            .checksum()
        assertArrayEquals(hex("abab04d804499813382efd74a06791ce2de777439603246dfbaa8392ca05868e"), checksum)
    }

    @Test
    fun metadataRejectsOutOfOrderTags() {
        val meta = Metadata.sha256().addByte(Metadata.Tag.DOMAIN, 2)
        assertThrows(IllegalStateException::class.java) { meta.addByte(Metadata.Tag.SIGNATURE_TYPE, 5) }
    }

    @Test
    fun metadataSkipsNullValues() {
        val withNull = Metadata.sha256().addByte(Metadata.Tag.DOMAIN, 2).add(Metadata.Tag.EPOCH, null).checksum()
        val without = Metadata.sha256().addByte(Metadata.Tag.DOMAIN, 2).checksum()
        assertArrayEquals(without, withNull)
    }

    @Test
    fun gcmRoundTripAndTamperDetection() {
        val session = Session(k)
        val aad = byteArrayOf(1, 2, 3)
        val frame = session.encrypt("unlock".toByteArray(), aad)
        assertEquals(Session.NONCE_SIZE, frame.nonce.size)
        assertEquals(Session.TAG_BYTES, frame.tag.size)
        assertArrayEquals("unlock".toByteArray(), session.decrypt(frame.nonce, frame.ciphertext, frame.tag, aad))

        assertThrows(AEADBadTagException::class.java) {
            session.decrypt(frame.nonce, frame.ciphertext, frame.tag, byteArrayOf(1, 2, 4))
        }
    }

    @Test
    fun fromSharedSecretTruncatesSha1() {
        // SHA1(32 zero bytes) = de8a847bff8c343d69b853a215e6ee775ef2ef96
        assertArrayEquals(hex("de8a847bff8c343d69b853a215e6ee77"), Session.fromSharedSecret(ByteArray(32)).key)
        assertThrows(IllegalArgumentException::class.java) { Session.fromSharedSecret(ByteArray(31)) }
    }

    @Test
    fun decodePublicKeyAcceptsVehicleKeyAndRejectsOffCurvePoints() {
        val pub = Session.decodePublicKey(vehiclePublicKey)
        assertArrayEquals(vehiclePublicKey.copyOfRange(1, 33), pub.w.affineX.toByteArray().takeLast(32).toByteArray())

        val offCurve = vehiclePublicKey.copyOf().also { it[64] = (it[64].toInt() xor 1).toByte() }
        assertThrows(IllegalArgumentException::class.java) { Session.decodePublicKey(offCurve) }
        assertThrows(IllegalArgumentException::class.java) { Session.decodePublicKey(vehiclePublicKey.copyOf(64)) }
        val compressedPrefix = vehiclePublicKey.copyOf().also { it[0] = 0x02 }
        assertThrows(IllegalArgumentException::class.java) { Session.decodePublicKey(compressedPrefix) }
    }

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { i -> s.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
}
