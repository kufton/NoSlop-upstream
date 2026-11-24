package com.noslop.app.crypto

import android.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * NOSLOP_SEC_F07_V1: Ed25519 key parsing fails closed. The old "use the last 32 bytes" fallback turned
 * any 33+ byte blob into a key; in the 0.4.8 snapshot that made Tor's collision path encode the private
 * seed as an "onion address".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CryptoKeyParsingTest {

    private fun b64(s: String) = Base64.decode(s, Base64.DEFAULT)

    @Test
    fun deriveOnionAddress_rejectsPrivateKeyBytes() {
        val id = CryptoService.generateIdentity("alice")
        try {
            val leaked = CryptoService.deriveOnionAddress(b64(id.privateKeyB64))
            fail("private key bytes were accepted as a public key: $leaked")
        } catch (expected: Exception) {
        }
    }

    @Test
    fun deriveFunctions_rejectMalformedPublicKeys() {
        for (bad in listOf(ByteArray(0), ByteArray(31), ByteArray(33), ByteArray(48) { 7 }, ByteArray(100))) {
            try { CryptoService.deriveOnionAddress(bad); fail("accepted ${bad.size} bytes") } catch (expected: Exception) {}
            try { CryptoService.deriveTripcode(bad); fail("accepted ${bad.size} bytes") } catch (expected: Exception) {}
        }
    }

    @Test
    fun onionAddressForPrivateKey_matchesTheIdentityAddress_andNeverEncodesTheSeed() {
        val id = CryptoService.generateIdentity("alice")
        assertEquals(id.onionAddress, CryptoService.onionAddressForPrivateKey(id.privateKeyB64))
        assertEquals(id.onionAddress, CryptoService.deriveOnionAddress(b64(id.publicKeyB64)))

        // The old collision path produced base32(seed || checksum || version). Decode the address
        // and check its first 32 bytes are the public key, never the seed. (Not via
        // deriveOnionAddress(seed): a random seed is usually not a valid curve point, so that
        // call throws about half the time and made this test flaky.)
        val seed = b64(id.privateKeyB64).let { it.copyOfRange(it.size - 32, it.size) }
        val embedded = base32Decode(id.onionAddress.removeSuffix(".onion")).copyOfRange(0, 32)
        val rawPub = b64(id.publicKeyB64).let { it.copyOfRange(it.size - 32, it.size) } // raw or X.509-wrapped
        assertTrue(embedded.contentEquals(rawPub))
        assertFalse(embedded.contentEquals(seed))
    }

    private fun base32Decode(s: String): ByteArray {
        val alphabet = "abcdefghijklmnopqrstuvwxyz234567"
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in s.lowercase()) {
            buffer = (buffer shl 5) or alphabet.indexOf(c).also { require(it >= 0) }
            bits += 5
            if (bits >= 8) { out.write((buffer shr (bits - 8)) and 0xFF); bits -= 8 }
        }
        return out.toByteArray()
    }

    @Test
    fun onionAddressForPrivateKey_failsClosed() {
        assertNull(CryptoService.onionAddressForPrivateKey(null))
        assertNull(CryptoService.onionAddressForPrivateKey(""))
        assertNull(CryptoService.onionAddressForPrivateKey(Base64.encodeToString(ByteArray(40) { 1 }, Base64.NO_WRAP)))
        val id = CryptoService.generateIdentity("alice")
        assertNull("a public key is not a private key", CryptoService.onionAddressForPrivateKey(id.publicKeyB64))
    }

    @Test
    fun signAndVerify_rejectMalformedKeys() {
        val id = CryptoService.generateIdentity("alice")
        val sig = CryptoService.sign("msg", id.privateKeyB64)
        assertTrue(CryptoService.verify("msg", sig, id.publicKeyB64))

        for (size in listOf(40, 48, 100)) {
            val junk = Base64.encodeToString(ByteArray(size) { 9 }, Base64.NO_WRAP)
            try {
                val forged = CryptoService.sign("msg", junk)
                fail("a malformed $size-byte private key signed: $forged")
            } catch (expected: Exception) {
            }
            assertFalse(CryptoService.verify("msg", sig, junk))
            assertNull(CryptoService.getRawEd25519Seed(junk))
        }
        assertFalse("private key is not a verification key", CryptoService.verify("msg", sig, id.privateKeyB64))
    }

    /** One key must have one spelling: padding a valid key with leading bytes used to verify too. */
    @Test
    fun verify_rejectsAPaddedSpellingOfAValidKey() {
        val id = CryptoService.generateIdentity("alice")
        val sig = CryptoService.sign("msg", id.privateKeyB64)
        val padded = Base64.encodeToString(ByteArray(7) { 1 } + b64(id.publicKeyB64), Base64.NO_WRAP)
        assertFalse(CryptoService.verify("msg", sig, padded))
        assertFalse(CryptoService.isOnionOf(padded, id.onionAddress))
        assertNull(CryptoService.tripcodeOfKey(padded))
        assertNotEquals(padded, id.publicKeyB64)
    }

    @Test
    fun controlReplyLogging_neverCarriesAPrivateKey() {
        val line = "250-PrivateKey=ED25519-V3:c2VjcmV0c2VjcmV0c2VjcmV0"
        val shown = com.noslop.app.tor.TorService.redactControlReply(line)
        assertFalse(shown.contains("c2VjcmV0"))
        assertEquals("250-ServiceID=abc", com.noslop.app.tor.TorService.redactControlReply("250-ServiceID=abc"))
    }
}
