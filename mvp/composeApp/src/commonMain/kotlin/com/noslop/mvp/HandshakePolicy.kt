package com.noslop.mvp

/**
 * Leaf-side handshake policy (`NOSLOP_SEC_F01_V1`, `NOSLOP_SEC_F02_V1`): given an incoming
 * CONNECTION_REQUEST / USER_HANDSHAKE whose v2 signature [verifyPacket] has already checked, decide
 * whether this leaf acts on it and what happens to the peer's stored X25519 DM key.
 *
 * It mirrors the consent rules of the Android app's `HandshakePacketHandler` (upstream C01/D06/D07):
 * a peer becomes an accepted contact only when the local user asked for it (they saved the contact and
 * the USER_HANDSHAKE echoes the nonce of our own request) or explicitly accepts the peer's request.
 * Before this, the leaf acted on every handshake the hub or bridge fanned out to it: it saved the
 * sender as a contact, marked it accepted and answered, whoever the handshake was addressed to.
 *
 * Pure: no crypto, no storage, no clock of its own, so it is unit-tested in `commonTest`.
 */

/** What to do with the peer's stored X25519 key. */
enum class HandshakeKeyAction {
    /** Nothing to change: no key offered, or it equals the stored one. */
    NONE,

    /** The saved contact has no key yet: store the offered (signed) one. */
    SET,

    /** A different key is stored: keep it and tell the user. A handshake never replaces a stored key. */
    KEEP_STORED,
}

/** Outcome of [decideHandshake]. */
sealed interface HandshakeDecision {
    /** Ignore the handshake entirely. */
    data class Drop(val reason: String) : HandshakeDecision

    /**
     * A valid, fresh CONNECTION_REQUEST addressed to us from someone who is not a saved contact: show it
     * to the user and act only if they accept. [nonce] is the request nonce the accepting handshake echoes.
     */
    data class AskUser(val nonce: String) : HandshakeDecision

    /**
     * Act on it: apply [keyAction], mark the contact accepted, and answer with a USER_HANDSHAKE echoing
     * [replyNonce] when that is non-null (i.e. for a CONNECTION_REQUEST).
     */
    data class Accept(val keyAction: HandshakeKeyAction, val replyNonce: String?) : HandshakeDecision
}

/**
 * How far a handshake's signed timestamp may be from our clock, either way. Same bound as the envelope
 * (`EnvelopeAuth.MAX_SKEW_MS` in the Android app); a requester re-signs every probe with a fresh time.
 */
const val HANDSHAKE_MAX_SKEW_MS: Long = 60 * 60 * 1000L

/** An incoming request waiting for the user's decision (kept in memory only, see [AskUser][HandshakeDecision.AskUser]). */
data class IncomingRequest(val contact: MeshContact, val nonce: String)

/** Upper bound on queued [IncomingRequest]s, so strangers cannot grow the list without limit. */
const val MAX_INCOMING_REQUESTS: Int = 20

/**
 * Decide what to do with a signature-verified handshake.
 *
 * @param packetType the envelope type, `CONNECTION_REQUEST` or `USER_HANDSHAKE`.
 * @param hs the payload, with `target_user_id` already filled from the envelope when the payload omits
 *   it (exactly as [verifyPacket] does before checking the signature).
 * @param localNodeIdHex this node's id in hex form.
 * @param stored the saved contact for the sender, or null. A saved contact is one the user added
 *   themselves (scanned or pasted card, or an accepted request): that is the consent signal.
 * @param blocked true when the user blocked the sender.
 * @param nowMs current epoch millis.
 */
fun decideHandshake(
    packetType: String,
    hs: PeerHandshakePayload,
    localNodeIdHex: String,
    stored: MeshContact?,
    blocked: Boolean,
    nowMs: Long,
): HandshakeDecision {
    if (NodeId.toHex(hs.fromUserId) == localNodeIdHex) return HandshakeDecision.Drop("our own handshake")
    // The v2 signature covers the target, so this proves the sender meant it for us. The bridge fans every
    // inbound packet out to all its leaves, so most handshakes a leaf sees are for someone else.
    val target = hs.targetUserId?.takeIf { it.isNotBlank() } ?: return HandshakeDecision.Drop("no target")
    if (NodeId.toHex(target) != localNodeIdHex) return HandshakeDecision.Drop("addressed to another node")
    if (blocked) return HandshakeDecision.Drop("sender is blocked")
    // WHY: without a freshness bound a captured handshake stays valid for its target forever.
    if (kotlin.math.abs(nowMs - hs.timestamp) > HANDSHAKE_MAX_SKEW_MS) return HandshakeDecision.Drop("stale timestamp")

    val offered = hs.fromEncryptionPublicKey?.takeIf { it.isNotBlank() }

    if (packetType == "USER_HANDSHAKE") {
        // WHY (F-01): a USER_HANDSHAKE is an ANSWER. It counts only from a contact the user saved, and only
        // if it echoes the nonce of the request we sent them, or they are accepted already (a refresh).
        if (stored == null) return HandshakeDecision.Drop("USER_HANDSHAKE from a non-contact")
        val answersOurRequest = !stored.pendingNonce.isNullOrBlank() && hs.inReplyToNonce == stored.pendingNonce
        if (!stored.accepted && !answersOurRequest) return HandshakeDecision.Drop("USER_HANDSHAKE does not answer a request we sent")
        return HandshakeDecision.Accept(keyAction(stored, offered), replyNonce = null)
    }

    val nonce = hs.requestNonce?.takeIf { it.isNotBlank() } ?: return HandshakeDecision.Drop("request without a nonce")
    if (stored == null) {
        // WHY (F-01): no auto-accept of strangers. The user decides, as on Android (INCOMING_PENDING).
        if (offered == null) return HandshakeDecision.Drop("request without an encryption key")
        return HandshakeDecision.AskUser(nonce)
    }
    // A request from a contact the user saved themselves: both sides asked, which is mutual consent
    // (upstream D06 "crossing requests"), or an accepted contact re-requesting after a reinstall.
    return HandshakeDecision.Accept(keyAction(stored, offered), replyNonce = nonce)
}

/**
 * WHY (F-02): the stored key is what DMs to and from this contact are sealed with. It came from the
 * contact card the user scanned, so a handshake may fill an empty slot but never swaps it; the user
 * re-adds the contact (scans their code again) to take a new key.
 */
private fun keyAction(stored: MeshContact, offered: String?): HandshakeKeyAction = when {
    offered == null -> HandshakeKeyAction.NONE
    stored.encPublicKeyX509B64.isBlank() -> HandshakeKeyAction.SET
    sameEncKey(stored.encPublicKeyX509B64, offered) -> HandshakeKeyAction.NONE
    else -> HandshakeKeyAction.KEEP_STORED
}

/**
 * True when two X25519 public keys are the same key, whichever of the two encodings (raw 32 bytes or
 * X.509-wrapped, both base64) each one uses. Falls back to string equality for anything unparseable.
 */
fun sameEncKey(a: String, b: String): Boolean {
    val na = DmKeys.normalizePeerPublicX509B64(a) ?: a
    val nb = DmKeys.normalizePeerPublicX509B64(b) ?: b
    return na == nb
}
