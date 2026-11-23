package com.noslop.mvp

import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `NOSLOP_SEC_F09_V1` / `NOSLOP_SEC_F08_V1` at the unit level: network-supplied garbage must come back as
 * false / null (never an exception), frames are capped, and a directed DM packet is not flooded.
 */
class MalformedInputTest {

    @Test fun verify_returnsFalseOnMalformedBase64() {
        assertFalse(verify("payload", "!", Ed25519SelfTest.PUB_X509_B64), "bad signature encoding")
        assertFalse(verify("payload", Ed25519SelfTest.GOLDEN_SIG_B64, "!"), "bad key encoding")
        assertFalse(verify("payload", "", ""), "empty inputs")
    }

    @Test fun reactionWithMalformedSignature_isRejectedNotThrown() {
        // The exact packet from the finding: author_id and signature are "!".
        val r = ReactionPayload(postId = "p", reactionType = "x", authorId = "!", timestamp = 1, signature = "!")
        assertFalse(verifyPacket(reactionPacket("a", r)))
    }

    @Test fun decryptDM_returnsNullOnMalformedInput() {
        assertNull(decryptDM("!", DmSelfTest.NONCE_B64, DmSelfTest.A_PUB_X509_B64, DmSelfTest.B_PRIV_PKCS8_B64))
        assertNull(decryptDM(DmSelfTest.CIPHERTEXT_B64, "!", DmSelfTest.A_PUB_X509_B64, DmSelfTest.B_PRIV_PKCS8_B64))
        assertNull(decryptDM(DmSelfTest.CIPHERTEXT_B64, DmSelfTest.NONCE_B64, "!", DmSelfTest.B_PRIV_PKCS8_B64))
        assertNull(encryptDM("hi", "!", DmSelfTest.B_PRIV_PKCS8_B64))
    }

    private fun reader(text: String, max: Int = 64) =
        FrameReader(ByteReadChannel(text.encodeToByteArray()), maxFrameBytes = max, frameTimeoutMs = 5_000)

    @Test fun frameReader_splitsLines_dropsCr_andReturnsAnUnterminatedTail() = runTest {
        val r = reader("one\r\n\ntwo\nthree")
        assertEquals("one", r.readFrame())
        assertEquals("", r.readFrame())
        assertEquals("two", r.readFrame())
        assertEquals("three", r.readFrame(), "a peer that writes a packet and closes without a newline")
        assertNull(r.readFrame())
    }

    @Test fun frameReader_rejectsAnOversizeFrame() = runTest {
        assertFailsWith<FrameTooLongException> { reader("x".repeat(65) + "\n").readFrame() }
        assertFailsWith<FrameTooLongException> { reader("x".repeat(100_000)).readFrame() }   // and with no newline at all
        assertEquals("x".repeat(64), reader("x".repeat(64) + "\n").readFrame(), "exactly at the cap is fine")
    }

    @Test fun frameReader_capCanBeRaisedBetweenFrames() = runTest {
        // The transport reads the id / handshake lines under a tiny cap and raises it once the peer is known.
        val big = "y".repeat(50_000)
        val r = reader("id\n$big\nnext\n", max = 16)
        assertEquals("id", r.readFrame())
        r.maxFrameBytes = 60_000
        assertEquals(big, r.readFrame(), "larger than the reader's initial buffer, too")
        assertEquals("next", r.readFrame())
    }

    /** Star: A, B, C all linked to the hub only. */
    private suspend fun sendFromA(sinks: Map<String, RecordingSink>, packet: NetworkPacket) {
        val ts = (listOf("hub") + sinks.keys).associateWith { InMemoryTransport(it) }
        sinks.keys.forEach { InMemoryTransport.link(ts.getValue(it), ts.getValue("hub")) }
        MeshNode("hub", ts.getValue("hub"), RecordingSink(), MeshFirewall({ 0L }))
        val nodes = sinks.mapValues { (id, sink) -> MeshNode(id, ts.getValue(id), sink, MeshFirewall({ 0L })) }
        nodes.getValue("leafA").broadcast(packet)
    }

    private fun dmTo(target: String?) =
        messagePacket("leafA", targetUserId = "x", dm = EncryptedPayload(id = "dm1", nonce = "n", ciphertext = "c")).copy(targetUserId = target)

    @Test fun directedMessage_reachesOnlyItsTargetLink() = runTest {
        val sinks = mapOf("leafA" to RecordingSink(), "leafB" to RecordingSink(), "leafC" to RecordingSink())
        sendFromA(sinks, dmTo("leafB"))
        assertEquals(1, sinks.getValue("leafB").messages.size, "the target gets the DM")
        assertTrue(sinks.getValue("leafC").messages.isEmpty(), "a bystander leaf must not see the ciphertext")
    }

    @Test fun directedMessage_forAnUnlinkedTarget_isNotFlooded() = runTest {
        val sinks = mapOf("leafA" to RecordingSink(), "leafB" to RecordingSink(), "leafC" to RecordingSink())
        sendFromA(sinks, dmTo("someoneElse"))
        assertTrue(sinks.getValue("leafB").messages.isEmpty() && sinks.getValue("leafC").messages.isEmpty())
    }

    @Test fun gossip_stillReachesEveryLeaf() = runTest {
        val sinks = mapOf("leafA" to RecordingSink(), "leafB" to RecordingSink(), "leafC" to RecordingSink())
        sendFromA(sinks, postPacket("leafA", PostPayload(id = "p", authorId = "a", authorName = "a", authorPublicKey = "a", content = "c", timestamp = 0)))
        assertEquals(1, sinks.getValue("leafB").posts.size)
        assertEquals(1, sinks.getValue("leafC").posts.size)
    }

    @Test fun onlyDmTypesAreDirected() {
        val dm = EncryptedPayload(id = "dm1", nonce = "n", ciphertext = "c")
        assertEquals("t", directedTarget(messagePacket("s", "t", dm)))
        assertEquals("t", directedTarget(NetworkPacket(id = "1", senderId = "s", targetUserId = "t", type = "DM_ACK")))
        assertNull(directedTarget(messagePacket("s", "t", dm).copy(targetUserId = null)), "no target: gossip")
        assertNull(directedTarget(NetworkPacket(id = "1", senderId = "s", targetUserId = "t", type = "USER_HANDSHAKE")))
    }

    @Test fun sameNode_matchesAcrossTheHexAndAndroidForms() {
        val hex = "11".repeat(32)
        assertTrue(sameNode(hex, NodeId.hexToAndroid(hex)))
        assertTrue(sameNode("leafB", "leafB"))
        assertFalse(sameNode(hex, "22".repeat(32)))
        assertFalse(sameNode("leafB", "leafC"), "ids that are not keys only match exactly")
    }
}
