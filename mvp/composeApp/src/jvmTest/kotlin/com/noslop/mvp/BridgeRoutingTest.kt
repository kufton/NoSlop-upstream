package com.noslop.mvp

import java.io.ByteArrayInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The bridge's trust rules (`BridgeRouting.kt`): DIAL_PEER validation, backlog bounds, directed relay. */
class BridgeRoutingTest {
    private val onion = "a".repeat(56) + ".onion"
    private val peerId = Ed25519SelfTest.PUB_X509_B64            // a real Android-form (base64 X.509) id
    private val otherPeer = NodeId.hexToAndroid("11".repeat(32))
    private fun dial(onion: String = this.onion, id: String = peerId, port: Int = 9999) = DialPayload(onion, id, port)

    @Test fun dialPeer_onlyFromATrustedLeaf() {
        val reg = DialRegistry()
        assertEquals(DialResult.UNAUTHENTICATED, reg.offer(dial(), fromTrustedLeaf = false))
        assertTrue(reg.peers.isEmpty())
        assertEquals(DialResult.ACCEPTED, reg.offer(dial(), fromTrustedLeaf = true))
        assertEquals(onion, reg.peers[peerId]?.onion)
    }

    @Test fun dialPeer_neverOverwritesAnExistingEntry() {
        val reg = DialRegistry()
        reg.offer(dial(), true)
        val attackerOnion = "b".repeat(56) + ".onion"
        assertEquals(DialResult.DUPLICATE, reg.offer(dial(onion = attackerOnion), true))
        assertEquals(onion, reg.peers[peerId]?.onion, "the known peer still points at its original onion")
        assertFalse(reg.seed(dial(onion = attackerOnion)), "seeding cannot overwrite either")
    }

    @Test fun dialPeer_validatesOnionPortAndPeerId() {
        val reg = DialRegistry()
        val bad = listOf(
            dial(onion = "example.com"),
            dial(onion = "a".repeat(55) + ".onion"),
            dial(onion = "A".repeat(56) + ".onion"),
            dial(onion = "a".repeat(55) + "1.onion"),                 // '1' is not base32
            dial(onion = "$onion:9999"),
            dial(onion = "evil.com/" + onion),
            dial(port = 0), dial(port = -1), dial(port = 65536),
            dial(id = "22".repeat(32)),                               // a leaf (hex) id is not an Android peer
            dial(id = "not-a-key"), dial(id = ""),
        )
        bad.forEach { assertEquals(DialResult.INVALID, reg.offer(it, true), "should be invalid: $it") }
        assertTrue(reg.peers.isEmpty())
        assertEquals(DialResult.ACCEPTED, reg.offer(dial(port = 1), true))
        assertEquals(DialResult.ACCEPTED, reg.offer(dial(id = otherPeer, port = 65535), true))
    }

    @Test fun dialPeer_registryIsCapped() {
        val reg = DialRegistry(maxPeers = 2)
        fun id(n: Int) = NodeId.hexToAndroid("%064x".format(n))
        assertEquals(DialResult.ACCEPTED, reg.offer(dial(id = id(1)), true))
        assertEquals(DialResult.ACCEPTED, reg.offer(dial(id = id(2)), true))
        assertEquals(DialResult.FULL, reg.offer(dial(id = id(3)), true))
        assertEquals(2, reg.peers.size)
    }

    private val leafA = "aa".repeat(32); private val leafB = "bb".repeat(32)
    private fun dmTo(target: String?, id: String = "m") =
        messagePacket("s", "x", EncryptedPayload(id = id, nonce = "n", ciphertext = "c")).copy(targetUserId = target)

    @Test fun directedMessage_goesToItsTargetLeafOnly() {
        val leaves = listOf(leafA, leafB)
        assertEquals(listOf(leafB), leafRecipients(dmTo(leafB), leaves))
        assertTrue(leafRecipients(dmTo("cc".repeat(32)), leaves).isEmpty(), "offline target: nobody (caller backlogs)")
        val post = postPacket("s", PostPayload(id = "p", authorId = "a", authorName = "a", authorPublicKey = "a", content = "c", timestamp = 0))
        assertEquals(leaves, leafRecipients(post, leaves), "gossip still reaches every leaf")
        val ack = NetworkPacket(id = "a", senderId = "s", targetUserId = leafA, type = "DM_ACK")
        assertEquals(listOf(leafA), leafRecipients(ack, leaves), "a DM_ACK is as private as its DM")
        val handshake = NetworkPacket(id = "h", senderId = "s", targetUserId = leafA, type = "USER_HANDSHAKE")
        assertEquals(leaves, leafRecipients(handshake, leaves), "handshakes keep gossiping")
    }

    @Test fun backlog_isHandedOverOnceToTheNamedLeaf_andIsBounded() {
        val backlog = BridgeBacklog(perTarget = 3, maxTargets = 2)
        repeat(5) { assertTrue(backlog.hold(leafA, dmTo(leafA, "m$it"))) }
        assertTrue(backlog.drain(leafB).isEmpty(), "another leaf gets nothing")
        assertEquals(listOf("m2", "m3", "m4"), backlog.drain(leafA).map { it.id }, "newest 3 kept, in order")
        assertTrue(backlog.drain(leafA).isEmpty(), "handed over once")

        assertFalse(backlog.hold(peerId, dmTo(peerId)), "only leaf (hex) ids are backlogged")
        assertTrue(backlog.hold(leafA, dmTo(leafA)) && backlog.hold(leafB, dmTo(leafB)))
        assertFalse(backlog.hold("cc".repeat(32), dmTo("cc".repeat(32))), "target count is capped")
    }

    @Test fun boundedLine_readsLines_andRejectsOversize() {
        val input = ByteArrayInputStream("one\r\n\ntwo".toByteArray())
        assertEquals("one", readBoundedLine(input, 16))
        assertEquals("", readBoundedLine(input, 16))
        assertEquals("two", readBoundedLine(input, 16))
        assertNull(readBoundedLine(input, 16))
        assertFailsWith<LineTooLongException> { readBoundedLine(ByteArrayInputStream(ByteArray(1024) { 'x'.code.toByte() }), 16) }
    }
}
