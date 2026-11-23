package com.noslop.mvp

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * `NOSLOP_SEC_F10_V1`: for a saved contact only the stored X25519 key may open a DM, a different key in the
 * payload is refused, and a sender with no contact is never treated as one. The crypto cases self-guard on
 * Kotlin/Native, where the CryptoKit bridge is not reachable from a unit test (see [DmCryptoTest]).
 */
@OptIn(ExperimentalEncodingApi::class)
class DmSenderPolicyTest {
    private val stored = DmSelfTest.A_PUB_X509_B64

    private class Party(seed: Int) {
        val nodeId: String = seed.toString(16).padStart(2, '0').repeat(32)             // 64 lowercase hex chars
        private val rawPriv = Base64.encode(ByteArray(32) { (seed + it).toByte() })
        val encPriv: String = DmKeys.privPkcs8B64(rawPriv)
        val encPub: String by lazy { DmKeys.derivePublicX509B64(rawPriv)!! }
    }

    private val me = Party(0x11)
    private val contact = Party(0x22)
    private val mallory = Party(0x33)
    private val hubId = "44".repeat(32)
    private val ts = 1_700_000_000_000L

    /** [from] seals a v2 DM to me, sealing as [sealAs] (its own id unless it is lying). */
    private fun sealed(from: Party, sealAs: String = from.nodeId, text: String = "{\"content\":\"hi\"}"): Pair<String, String> =
        encryptDmV2(text, me.encPub, from.encPriv, senderEdPub = sealAs, recipientEdPub = me.nodeId, msgId = "m1", groupId = null, timestamp = ts)!!

    private fun open(packetSender: String, dm: EncryptedPayload, allowUnknown: Boolean = false) = openIncomingDm(
        packetSenderId = packetSender, myNodeId = me.nodeId, dm = dm, myEncPrivPkcs8B64 = me.encPriv, now = ts,
        allowUnknown = allowUnknown,
    ) { id -> if (id == contact.nodeId) contact.encPub else null }

    // ---- the pure decision -----------------------------------------------------------------------------

    @Test
    fun knownContact_differentPayloadKey_isRejected() {
        assertIs<DmSenderDecision.Reject>(resolveDmSender(stored, "ATTACKER-KEY"))
    }

    @Test
    fun knownContact_usesStoredKey_whenPayloadKeyIsAbsentOrEqual() {
        assertEquals(DmSenderDecision.Known(stored), resolveDmSender(stored, null))   // Android DMs carry none
        assertEquals(DmSenderDecision.Known(stored), resolveDmSender(stored, stored))
    }

    @Test
    fun knownContact_storedAsRawKey_matchesTheSameKeyInX509Form() {
        val raw = Base64.encode(Base64.decode(stored).copyOfRange(12, 44))
        assertTrue(sameEncKey(raw, stored))
        assertEquals(DmSenderDecision.Known(raw), resolveDmSender(raw, stored))
        assertFalse(sameEncKey(raw, Base64.encode(ByteArray(32) { 7 })))
    }

    @Test
    fun noContact_isUnknown_orRejectedWithoutAnyKey() {
        assertEquals(DmSenderDecision.Unknown("SOME-KEY"), resolveDmSender(null, "SOME-KEY"))
        assertEquals(DmSenderDecision.Unknown("SOME-KEY"), resolveDmSender("", "SOME-KEY"))
        assertIs<DmSenderDecision.Reject>(resolveDmSender(null, null))
    }

    // ---- the receive path, with real crypto --------------------------------------------------------------

    /** The finding: seal with your own key, carry it in the payload, name a contact as the sender. */
    @Test
    fun forgedDm_namingAContact_withTheAttackersKeyInThePayload_isRefused() {
        if (!DmCrypto.isAvailable) return
        val (ct, nonce) = sealed(mallory, sealAs = contact.nodeId)
        val dm = EncryptedPayload(id = "m1", nonce = nonce, ciphertext = ct, timestamp = ts, v = 2,
            senderEncPublicKey = mallory.encPub, senderNodeId = contact.nodeId)
        assertIs<DmOpenResult.Refused>(open(mallory.nodeId, dm))
        assertIs<DmOpenResult.Refused>(open(mallory.nodeId, dm, allowUnknown = true))
    }

    /** Leaving the key out selects the stored key, under which the attacker's ciphertext does not open. */
    @Test
    fun forgedDm_namingAContact_withoutAPayloadKey_doesNotOpenUnderTheStoredKey() {
        if (!DmCrypto.isAvailable) return
        val (ct, nonce) = sealed(mallory, sealAs = contact.nodeId)
        val viaField = EncryptedPayload(id = "m1", nonce = nonce, ciphertext = ct, timestamp = ts, v = 2, senderNodeId = contact.nodeId)
        assertIs<DmOpenResult.Refused>(open(mallory.nodeId, viaField))
        // The same forgery with the contact's id as the packet sender (what a re-stamping relay could send).
        val viaPacket = EncryptedPayload(id = "m1", nonce = nonce, ciphertext = ct, timestamp = ts, v = 2)
        assertIs<DmOpenResult.Refused>(open(contact.nodeId, viaPacket))
        // v1 has no AAD; it still needs the contact's key.
        val (ct1, nonce1) = encryptDM("{\"content\":\"hi\"}", me.encPub, mallory.encPriv)!!
        assertIs<DmOpenResult.Refused>(open(contact.nodeId, EncryptedPayload(id = "m2", nonce = nonce1, ciphertext = ct1)))
    }

    /** A contact's DM relayed by a hub (packet sender re-stamped to the hub) opens as that contact. */
    @Test
    fun contactDm_relayedByAHub_opensUnderTheStoredKey() {
        if (!DmCrypto.isAvailable) return
        val (ct, nonce) = sealed(contact)
        val dm = EncryptedPayload(id = "m1", nonce = nonce, ciphertext = ct, timestamp = ts, v = 2,
            senderEncPublicKey = contact.encPub, senderNodeId = contact.nodeId)
        val opened = assertIs<DmOpenResult.Opened>(open(hubId, dm))
        assertEquals(contact.nodeId, opened.senderNodeId)
        assertTrue(opened.fromContact)
        assertEquals("{\"content\":\"hi\"}", opened.plaintext)
    }

    /** Android DMs carry neither field; the bridge re-encodes the sender id, which may arrive as base64. */
    @Test
    fun androidStyleDm_withNoSenderFields_opensUnderTheStoredKey() {
        if (!DmCrypto.isAvailable) return
        val (ct, nonce) = sealed(contact)
        val dm = EncryptedPayload(id = "m1", nonce = nonce, ciphertext = ct, timestamp = ts, v = 2)
        assertTrue(assertIs<DmOpenResult.Opened>(open(contact.nodeId, dm)).fromContact)
        val viaBase64 = assertIs<DmOpenResult.Opened>(open(NodeId.toAndroid(contact.nodeId), dm))
        assertEquals(contact.nodeId, viaBase64.senderNodeId)
    }

    /** No contact: dropped by default; a caller that opts in gets it flagged as not from a contact. */
    @Test
    fun unknownSender_isDroppedUnlessTheCallerOptsIn_andIsNeverAContact() {
        if (!DmCrypto.isAvailable) return
        val (ct, nonce) = sealed(mallory)
        val dm = EncryptedPayload(id = "m1", nonce = nonce, ciphertext = ct, timestamp = ts, v = 2,
            senderEncPublicKey = mallory.encPub, senderNodeId = mallory.nodeId)
        assertIs<DmOpenResult.Refused>(open(mallory.nodeId, dm))
        val opened = assertIs<DmOpenResult.Opened>(open(mallory.nodeId, dm, allowUnknown = true))
        assertFalse(opened.fromContact)
        assertEquals(mallory.nodeId, opened.senderNodeId)
    }
}
