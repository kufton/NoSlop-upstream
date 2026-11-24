package com.noslop.mvp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * [decideHandshake] (NOSLOP_SEC_F01_V1 / NOSLOP_SEC_F02_V1): a leaf acts on a handshake only when it is
 * addressed to it and the local user consented, and a handshake never swaps a stored DM key.
 */
class HandshakePolicyTest {
    private val me = "aa".repeat(32)
    private val peer = "bb".repeat(32)
    private val other = "cc".repeat(32)
    private val now = 1_800_000_000_000L
    private val keyA = "QUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUE="   // 32 raw bytes of 'A'
    private val keyB = "QkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkI="   // 32 raw bytes of 'B'

    private fun hs(
        target: String? = NodeId.hexToAndroid(me), requestNonce: String? = null, inReplyTo: String? = null,
        enc: String? = keyA, ts: Long = now, from: String = peer,
    ) = PeerHandshakePayload(
        id = "h", fromUserId = NodeId.hexToAndroid(from), fromUsername = "bob", fromDisplayName = "bob.x",
        fromHomeNode = "bob.onion", fromEncryptionPublicKey = enc, timestamp = ts,
        requestNonce = requestNonce, inReplyToNonce = inReplyTo, targetUserId = target, version = 2,
    )

    private fun contact(enc: String = keyA, accepted: Boolean = false, pendingNonce: String? = null) =
        MeshContact("bob", peer, enc, onionAddress = "bob.onion", accepted = accepted, pendingNonce = pendingNonce)

    private fun decide(type: String, h: PeerHandshakePayload, stored: MeshContact?, blocked: Boolean = false) =
        decideHandshake(type, h, me, stored, blocked, now)

    // ---- F-01: consent ------------------------------------------------------------------------------

    @Test
    fun unsolicited_user_handshake_from_a_stranger_is_dropped() {
        assertIs<HandshakeDecision.Drop>(decide("USER_HANDSHAKE", hs(inReplyTo = "n"), stored = null))
    }

    @Test
    fun user_handshake_from_a_saved_contact_we_never_asked_is_dropped() {
        assertIs<HandshakeDecision.Drop>(decide("USER_HANDSHAKE", hs(inReplyTo = "n"), contact(pendingNonce = null)))
        assertIs<HandshakeDecision.Drop>(decide("USER_HANDSHAKE", hs(inReplyTo = null), contact(pendingNonce = null)))
    }

    @Test
    fun user_handshake_with_the_wrong_nonce_is_dropped_and_the_right_one_accepts() {
        assertIs<HandshakeDecision.Drop>(decide("USER_HANDSHAKE", hs(inReplyTo = "wrong"), contact(pendingNonce = "n1")))
        val ok = decide("USER_HANDSHAKE", hs(inReplyTo = "n1"), contact(pendingNonce = "n1"))
        assertEquals(HandshakeDecision.Accept(HandshakeKeyAction.NONE, replyNonce = null), ok)
    }

    @Test
    fun stranger_request_is_shown_to_the_user_not_auto_accepted() {
        assertEquals(HandshakeDecision.AskUser("rn"), decide("CONNECTION_REQUEST", hs(requestNonce = "rn"), stored = null))
        assertIs<HandshakeDecision.Drop>(decide("CONNECTION_REQUEST", hs(requestNonce = "rn", enc = null), stored = null))
        assertIs<HandshakeDecision.Drop>(decide("CONNECTION_REQUEST", hs(requestNonce = null), stored = null))
    }

    @Test
    fun request_from_a_saved_contact_is_answered_with_their_nonce() {
        val d = decide("CONNECTION_REQUEST", hs(requestNonce = "rn"), contact())
        assertEquals(HandshakeDecision.Accept(HandshakeKeyAction.NONE, replyNonce = "rn"), d)
    }

    @Test
    fun blocked_sender_is_dropped() {
        assertIs<HandshakeDecision.Drop>(decide("CONNECTION_REQUEST", hs(requestNonce = "rn"), contact(), blocked = true))
        assertIs<HandshakeDecision.Drop>(decide("CONNECTION_REQUEST", hs(requestNonce = "rn"), null, blocked = true))
    }

    // ---- F-02: addressing, freshness, key pinning ---------------------------------------------------

    @Test
    fun handshake_for_another_node_or_without_a_target_is_dropped() {
        val c = contact(pendingNonce = "n1")
        assertIs<HandshakeDecision.Drop>(decide("USER_HANDSHAKE", hs(target = NodeId.hexToAndroid(other), inReplyTo = "n1"), c))
        assertIs<HandshakeDecision.Drop>(decide("USER_HANDSHAKE", hs(target = null, inReplyTo = "n1"), c))
        assertIs<HandshakeDecision.Drop>(decide("CONNECTION_REQUEST", hs(target = NodeId.hexToAndroid(other), requestNonce = "rn"), null))
    }

    @Test
    fun target_is_accepted_in_hex_or_android_form() {
        assertIs<HandshakeDecision.Accept>(decide("USER_HANDSHAKE", hs(target = me, inReplyTo = "n1"), contact(pendingNonce = "n1")))
    }

    @Test
    fun our_own_handshake_is_dropped() {
        assertIs<HandshakeDecision.Drop>(decide("CONNECTION_REQUEST", hs(requestNonce = "rn", from = me), null))
    }

    @Test
    fun stale_or_future_handshake_is_dropped() {
        val c = contact(pendingNonce = "n1")
        assertIs<HandshakeDecision.Drop>(decide("USER_HANDSHAKE", hs(inReplyTo = "n1", ts = now - HANDSHAKE_MAX_SKEW_MS - 1), c))
        assertIs<HandshakeDecision.Drop>(decide("USER_HANDSHAKE", hs(inReplyTo = "n1", ts = now + HANDSHAKE_MAX_SKEW_MS + 1), c))
        assertIs<HandshakeDecision.Accept>(decide("USER_HANDSHAKE", hs(inReplyTo = "n1", ts = now - HANDSHAKE_MAX_SKEW_MS), c))
    }

    @Test
    fun a_handshake_never_replaces_a_stored_key() {
        val accepted = contact(enc = keyA, accepted = true)
        val refresh = decide("USER_HANDSHAKE", hs(enc = keyB), accepted)
        assertEquals(HandshakeDecision.Accept(HandshakeKeyAction.KEEP_STORED, replyNonce = null), refresh)
        val request = decide("CONNECTION_REQUEST", hs(enc = keyB, requestNonce = "rn"), accepted)
        assertEquals(HandshakeDecision.Accept(HandshakeKeyAction.KEEP_STORED, replyNonce = "rn"), request)
    }

    @Test
    fun an_empty_key_slot_is_filled_and_the_same_key_in_either_encoding_is_no_change() {
        val set = decide("CONNECTION_REQUEST", hs(enc = keyA, requestNonce = "rn"), contact(enc = ""))
        assertEquals(HandshakeDecision.Accept(HandshakeKeyAction.SET, replyNonce = "rn"), set)
        val wrapped = DmKeys.normalizePeerPublicX509B64(keyA)!!
        val same = decide("CONNECTION_REQUEST", hs(enc = wrapped, requestNonce = "rn"), contact(enc = keyA))
        assertEquals(HandshakeDecision.Accept(HandshakeKeyAction.NONE, replyNonce = "rn"), same)
    }
}
