package com.noslop.mvp

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Proves the receive-path trust boundary ([verifyPacket], wired into [MeshNode] via [MeshClient]): valid
 * signed handshakes/reactions pass; tampered or unsigned ones are rejected; unsigned posts and DMs still
 * pass (lenient by design). Uses the Ed25519 self-test keypair so signing is real.
 */
class PacketVerifierTest {
    private val pub = Ed25519SelfTest.PUB_X509_B64       // base64 X.509 — the Android id form
    private val priv = Ed25519SelfTest.PRIV_PKCS8_B64

    private fun handshake(ts: Long, sig: String?) = PeerHandshakePayload(
        id = "h1", fromUserId = pub, fromUsername = "alice", fromDisplayName = "alice.x1",
        fromHomeNode = "bridge.onion", fromEncryptionPublicKey = "encpub", timestamp = ts, signature = sig,
        requestNonce = "nonce-1", targetUserId = "target", version = 2,
    )

    @Test
    fun valid_handshake_passes_tampered_and_unsigned_are_rejected() {
        val ts = 1718900000000L
        val sig = sign(handshake(ts, null).canonicalV2(), priv)
        val ok = handshakePacket(pub, "target", handshake(ts, sig), "CONNECTION_REQUEST")
        assertTrue(verifyPacket(ok), "a correctly signed v2 handshake must verify")

        // Tamper the signed content (username) — signature no longer matches.
        val tampered = ok.copy(payload = NetworkPacket.payloadOf(handshake(ts, sig).copy(fromUsername = "mallory"), PeerHandshakePayload.serializer()))
        assertFalse(verifyPacket(tampered), "tampered handshake must be rejected")

        // Unsigned handshake — rejected outright (handshakes are required-signed).
        val unsigned = ok.copy(payload = NetworkPacket.payloadOf(handshake(ts, null), PeerHandshakePayload.serializer()), signature = null)
        assertFalse(verifyPacket(unsigned), "unsigned handshake must be rejected")
    }

    /** NOSLOP_SEC_F02_V1: the nonce the signature covers is the one that belongs to the packet type. */
    @Test
    fun signed_request_cannot_be_turned_into_a_user_handshake_with_an_unsigned_nonce() {
        val ts = 1718900000500L
        val sig = sign(handshake(ts, null).canonicalV2(), priv)                 // a CONNECTION_REQUEST, request_nonce = nonce-1
        val relabelled = handshakePacket(pub, "target", handshake(ts, sig).copy(inReplyToNonce = "victims-pending-nonce"), "USER_HANDSHAKE")
        assertFalse(verifyPacket(relabelled), "in_reply_to_nonce is not covered by a request's signature")

        val accept = handshake(ts, null).copy(requestNonce = null, inReplyToNonce = "nonce-9")
        val acceptSig = sign(accept.canonicalV2(), priv)
        assertTrue(verifyPacket(handshakePacket(pub, "target", accept.copy(signature = acceptSig), "USER_HANDSHAKE")))
        val swapped = accept.copy(signature = acceptSig, inReplyToNonce = "nonce-other")
        assertFalse(verifyPacket(handshakePacket(pub, "target", swapped, "USER_HANDSHAKE")), "a changed in_reply_to_nonce must fail")
    }

    @Test
    fun valid_reaction_passes_forged_fails() {
        val ts = 1718900001000L
        val r = ReactionPayload(postId = "post1", reactionType = "👍", authorId = pub, timestamp = ts,
            signature = sign("post1|👍|$pub|$ts", priv))
        assertTrue(verifyPacket(reactionPacket("sender", r)), "a correctly signed reaction must verify")

        val forged = reactionPacket("sender", r).copy(
            payload = NetworkPacket.payloadOf(r.copy(reactionType = "❤️"), ReactionPayload.serializer()))
        assertFalse(verifyPacket(forged), "reaction with a mismatched type vs its signature must be rejected")
    }

    @Test
    fun valid_comment_passes_tampered_fails() {
        val ts = 1718900002000L
        val cd = CommentData(id = "c1", authorId = pub, authorName = "alice", content = "nice post", timestamp = ts,
            signature = sign("post1|c1|nice post|$ts", priv))
        val c = CommentPayload(postId = "post1", comment = cd, parentCommentId = null)
        assertTrue(verifyPacket(commentPacket("sender", c)), "a correctly signed comment must verify")

        val forged = commentPacket("sender", c).copy(
            payload = NetworkPacket.payloadOf(c.copy(comment = cd.copy(content = "hacked")), CommentPayload.serializer()))
        assertFalse(verifyPacket(forged), "comment with tampered content vs its signature must be rejected")
    }

    @Test
    fun valid_vote_passes_tampered_fails() {
        val ts = 1718900003000L
        val v = VotePayload(postId = "post1", voteType = "upvote", authorId = pub, timestamp = ts,
            signature = sign("post1|upvote|$pub|$ts", priv))
        assertTrue(verifyPacket(votePacket("sender", v)), "a correctly signed vote must verify")
        val forged = votePacket("sender", v).copy(
            payload = NetworkPacket.payloadOf(v.copy(voteType = "downvote"), VotePayload.serializer()))
        assertFalse(verifyPacket(forged), "vote with type flipped vs its signature must be rejected")
    }

    @Test
    fun valid_chat_reaction_passes_forged_fails() {
        val ts = 1718900004000L
        val r = ChatReactionPayload(messageId = "msg1", reactionType = "👍", authorId = pub, timestamp = ts,
            signature = sign("msg1|👍|$pub|$ts", priv))
        assertTrue(verifyPacket(chatReactionPacket("sender", r)), "a correctly signed chat reaction must verify")
        val forged = chatReactionPacket("sender", r).copy(
            payload = NetworkPacket.payloadOf(r.copy(reactionType = "❤️"), ChatReactionPayload.serializer()))
        assertFalse(verifyPacket(forged), "chat reaction with a mismatched type vs its signature must be rejected")
    }

    @Test
    fun valid_comment_reaction_passes_forged_fails() {
        val ts = 1718900005000L
        val r = CommentReactionPayload(commentId = "c1", reactionType = "🔥", authorId = pub, timestamp = ts,
            signature = sign("c1|🔥|$pub|$ts", priv))
        assertTrue(verifyPacket(commentReactionPacket("sender", r)), "a correctly signed comment reaction must verify")
        val forged = commentReactionPacket("sender", r).copy(
            payload = NetworkPacket.payloadOf(r.copy(commentId = "c2"), CommentReactionPayload.serializer()))
        assertFalse(verifyPacket(forged), "comment reaction with a mismatched comment id vs its signature must be rejected")
    }

    @Test
    fun valid_comment_vote_passes_tampered_fails() {
        val ts = 1718900006000L
        val v = CommentVotePayload(commentId = "c1", voteType = "upvote", authorId = pub, timestamp = ts,
            signature = sign("c1|upvote|$pub|$ts", priv))
        assertTrue(verifyPacket(commentVotePacket("sender", v)), "a correctly signed comment vote must verify")
        val forged = commentVotePacket("sender", v).copy(
            payload = NetworkPacket.payloadOf(v.copy(voteType = "downvote"), CommentVotePayload.serializer()))
        assertFalse(verifyPacket(forged), "comment vote with type flipped vs its signature must be rejected")
    }

    @Test
    fun signed_post_passes_unsigned_and_tampered_rejected() {
        val ts = 1718900007000L
        val signed = sign("p1|$pub|hello mesh|$ts", priv)
        val post = PostPayload(id = "p1", authorId = pub, authorName = "A", authorPublicKey = pub, content = "hello mesh", timestamp = ts, signature = signed)
        assertTrue(verifyPacket(postPacket(pub, post, signature = signed)), "a correctly signed post must verify")

        val unsigned = post.copy(signature = null)
        assertFalse(verifyPacket(postPacket(pub, unsigned)), "unsigned post must be rejected (required-signed now)")

        val tampered = postPacket(pub, post, signature = signed).copy(
            payload = NetworkPacket.payloadOf(post.copy(content = "evil"), PostPayload.serializer()))
        assertFalse(verifyPacket(tampered), "post with tampered content vs its signature must be rejected")
    }

    @Test
    fun unsigned_dm_is_allowed() {
        val dm = EncryptedPayload(id = "m1", nonce = "n", ciphertext = "c")
        assertTrue(verifyPacket(messagePacket("s", "t", dm)), "E2E DM has no packet signature — allowed")
    }

    @Test
    fun valid_edit_post_passes_tampered_fails() {
        val ts = 1718900008000L
        val e = EditPostPayload(postId = "p1", authorId = pub, content = "edited text", timestamp = ts,
            signature = sign("p1|$pub|edited text|$ts", priv))
        assertTrue(verifyPacket(editPostPacket("sender", e)), "a correctly signed edit must verify")
        val forged = editPostPacket("sender", e).copy(
            payload = NetworkPacket.payloadOf(e.copy(content = "attacker text"), EditPostPayload.serializer()))
        assertFalse(verifyPacket(forged), "edit with tampered content vs its signature must be rejected")
    }

    @Test
    fun valid_delete_post_passes_retargeted_fails() {
        val ts = 1718900009000L
        val d = DeletePostPayload(postId = "p1", authorId = pub, timestamp = ts,
            signature = sign("p1|$pub|$ts", priv))
        assertTrue(verifyPacket(deletePostPacket("sender", d)), "a correctly signed delete must verify")
        // Re-aim the signed delete at a different post — the classic replay-against-another-target.
        val retargeted = deletePostPacket("sender", d).copy(
            payload = NetworkPacket.payloadOf(d.copy(postId = "p2"), DeletePostPayload.serializer()))
        assertFalse(verifyPacket(retargeted), "delete re-aimed at another post id must be rejected")
    }
}
