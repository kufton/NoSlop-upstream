package com.noslop.mvp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The [LinkHandshake] line format and proof rules (ADR-012, `NOSLOP_SEC_F08_V1`). */
class LinkHandshakeTest {
    private val priv = Ed25519SelfTest.PRIV_PKCS8_B64
    private val me = NodeId.androidToHex(Ed25519SelfTest.PUB_X509_B64)     // the node that holds `priv`
    private val hub = "ab".repeat(32)
    private val nonce = "0123456789abcdef".repeat(4)

    @Test fun controlLines_areNeverValidPacketJson() {
        // An older node parses every line after the id as a packet and skips what fails: these must fail.
        listOf(LinkHandshake.challengeLine(nonce), LinkHandshake.proofLine("c2ln"), LinkHandshake.DECLINE_LINE).forEach { line ->
            assertTrue(LinkHandshake.isControl(line))
            assertNull(runCatching { NetworkPacket.fromJson(line) }.getOrNull(), "must not parse as a packet: $line")
        }
        assertFalse(LinkHandshake.isControl("""{"sender_id":"a","type":"POST"}"""))
        assertFalse(LinkHandshake.isControl(me), "a node id line is not a control line")
        assertFalse(LinkHandshake.isControl(LinkHandshake.PREFIX + "X CHALLENGE $nonce"))
    }

    @Test fun parse_acceptsOnlyTheDefinedShapes() {
        assertEquals(LinkHandshake.Control.Challenge(nonce), LinkHandshake.parse(LinkHandshake.challengeLine(nonce)))
        assertEquals(LinkHandshake.Control.Proof("c2ln"), LinkHandshake.parse(LinkHandshake.proofLine("c2ln")))
        assertIs<LinkHandshake.Control.Decline>(LinkHandshake.parse(LinkHandshake.DECLINE_LINE))
        val bad = listOf(
            LinkHandshake.PREFIX,
            "${LinkHandshake.PREFIX} CHALLENGE",
            "${LinkHandshake.PREFIX} CHALLENGE ${nonce.uppercase()}",         // not lowercase hex
            "${LinkHandshake.PREFIX} CHALLENGE ${nonce.dropLast(1)}",         // wrong length
            "${LinkHandshake.PREFIX} CHALLENGE $nonce|extra",
            "${LinkHandshake.PREFIX} CHALLENGE $nonce extra",
            "${LinkHandshake.PREFIX} PROOF ${"A".repeat(200)}",               // far longer than a signature
            "${LinkHandshake.PREFIX} HELLO $nonce",
        )
        bad.forEach { assertIs<LinkHandshake.Control.Malformed>(LinkHandshake.parse(it), "should be malformed: $it") }
    }

    @Test fun signedString_isLengthPrefixedAndDomainSeparated() {
        assertEquals("14:noslop-link-v164:${nonce}64:${me}64:$hub", LinkHandshake.signedString(nonce, me, hub))
    }

    @Test fun nonce_isFresh64Hex() {
        val a = assertNotNull(LinkHandshake.newNonce()); val b = assertNotNull(LinkHandshake.newNonce())
        assertTrue(NodeId.isHexId(a) && NodeId.isHexId(b))
        assertTrue(a != b)
    }

    @Test fun prove_refusesToSignAnythingButHexNonceAndId() {
        val sign: (String) -> String? = { "sig" }
        assertNotNull(LinkHandshake.prove(sign, nonce, me, hub))
        assertNull(LinkHandshake.prove(sign, "x|y", me, hub), "a nonce that is not 64 hex")
        assertNull(LinkHandshake.prove(sign, nonce, me, Ed25519SelfTest.PUB_X509_B64), "a peer id that is not 64 hex")
        assertNull(LinkHandshake.prove({ null }, nonce, me, hub), "no identity key")
        assertNull(LinkHandshake.prove({ error("boom") }, nonce, me, hub), "a signer that throws")
    }

    @Test fun proof_verifiesOnlyForTheRightKeyNonceAndPair() {
        if (!Signer.isAvailable) return   // Kotlin/Native unit tests have no crypto bridge
        val signer: (String) -> String? = { sign(it, priv) }
        // I (me) answer the hub's challenge; the hub checks it against its own nonce and id.
        val proof = assertNotNull(LinkHandshake.prove(signer, nonce, me, hub))
        assertTrue(LinkHandshake.verifyProof(proof, myNonce = nonce, myNodeId = hub, peerNodeId = me))

        val otherNonce = "f".repeat(64)
        assertFalse(LinkHandshake.verifyProof(proof, otherNonce, hub, me), "a proof is bound to the nonce (no replay)")
        assertFalse(LinkHandshake.verifyProof(proof, nonce, "cd".repeat(32), me), "and to the node it was made for")
        assertFalse(LinkHandshake.verifyProof(proof, nonce, hub, "ef".repeat(32)), "and to the claimed id's key")
        assertFalse(LinkHandshake.verifyProof(proof, nonce, me, me), "a node never links to itself")
        assertFalse(LinkHandshake.verifyProof("!not base64!", nonce, hub, me), "garbage is false, not an exception")
        // The mirrored string (roles swapped) is a different message: a reflected proof does not verify.
        val mirrored = assertNotNull(signer(LinkHandshake.signedString(nonce, hub, me)))
        assertFalse(LinkHandshake.verifyProof(mirrored, nonce, hub, me))
    }
}
