package com.noslop.mvp

/**
 * Link authentication between two mvp nodes (leaf <-> hub, leaf <-> bridge): ADR-012, `NOSLOP_SEC_F08_V1`.
 *
 * Before this, each end of a [SocketTransport] link *announced* its node id as a line of text and the other
 * end believed it, so anyone could claim any id and take over that id's link and backlog. Upstream's packet
 * envelope ([Envelope]) does not help here: it proves who signed a packet, not who is on the other end of
 * the socket, and a hub re-signs what it relays.
 *
 * The exchange is layered on the existing id line so that it stays readable by nodes built before it:
 *
 * ```
 * A -> B   <A nodeId>                                    (unchanged first line)
 * A -> B   NOSLOP_LINK_V1 CHALLENGE <A nonce>
 * B -> A   <B nodeId>
 * B -> A   NOSLOP_LINK_V1 CHALLENGE <B nonce>
 * A -> B   NOSLOP_LINK_V1 PROOF <base64 Ed25519_A(signedString(B nonce, A nodeId, B nodeId))>
 * B -> A   NOSLOP_LINK_V1 PROOF <base64 Ed25519_B(signedString(A nonce, B nodeId, A nodeId))>
 * ```
 *
 * WHY plain-text control lines rather than a new packet type: an older node parses every line after the id
 * as packet JSON and silently skips what does not parse, so these lines are invisible to it. A JSON packet
 * of an unknown type would instead be admitted and flooded to every link by an older hub.
 *
 * A node id is the mvp form: 64 lowercase hex chars = the raw 32-byte Ed25519 identity public key, so the
 * claimed id *is* the verification key. Whether an unproven link is kept is the transport's policy
 * (`requireLinkAuth`), not this object's.
 *
 * This is an **mvp-only** exchange. Android nodes speak the app's newline-JSON `MeshTransport` (no id line)
 * and are reached through the handshake-less mode of [SocketTransport]; that path is unchanged.
 *
 * Limits: it authenticates the peer at link-up and does not encrypt or bind the rest of the stream. Against
 * an attacker *on the path* that guarantee comes from Tor (the onion address) and not from this exchange.
 */
object LinkHandshake {
    /** First token of every control line. */
    const val PREFIX = "NOSLOP_LINK_V1"

    /** Domain label: first field of the signed string, so a proof can never be read as any other signature. */
    private const val LABEL = "noslop-link-v1"

    /** The id line and the control lines are tiny; the frame cap stays this low until the peer has proven itself. */
    const val MAX_LINE_BYTES = 512

    private const val NONCE_BYTES = 32
    private const val MAX_SIGNATURE_CHARS = 128   // a base64 Ed25519 signature is 88

    /** A parsed control line. */
    sealed interface Control {
        /** "Sign this nonce to prove you hold your id's key." */
        data class Challenge(val nonce: String) : Control
        /** The answer to our challenge. */
        data class Proof(val signatureB64: String) : Control
        /** The peer understood the challenge but has no identity key to sign with. */
        data object Decline : Control
        /** Starts with [PREFIX] but is not a line this version defines. */
        data object Malformed : Control
    }

    /** True for a line that belongs to this exchange and must never be parsed as a packet. */
    fun isControl(line: String): Boolean = line.startsWith(PREFIX) && (line.length == PREFIX.length || line[PREFIX.length] == ' ')

    fun challengeLine(nonce: String): String = "$PREFIX CHALLENGE $nonce"
    fun proofLine(signatureB64: String): String = "$PREFIX PROOF $signatureB64"
    const val DECLINE_LINE: String = "$PREFIX DECLINE"

    /**
     * Parse a control line. WHY so strict about the nonce: it ends up inside a string we sign with our
     * identity key. Fixed-length lowercase hex, behind a label no packet uses, means the hub cannot be used
     * as a signing oracle for packet signatures.
     */
    fun parse(line: String): Control {
        val parts = line.trim().split(' ')
        if (parts.firstOrNull() != PREFIX) return Control.Malformed
        return when {
            parts.size == 3 && parts[1] == "CHALLENGE" && NodeId.isHexId(parts[2]) -> Control.Challenge(parts[2])
            parts.size == 3 && parts[1] == "PROOF" && parts[2].length in 1..MAX_SIGNATURE_CHARS -> Control.Proof(parts[2])
            parts.size == 2 && parts[1] == "DECLINE" -> Control.Decline
            else -> Control.Malformed
        }
    }

    /**
     * A fresh 32-byte nonce as 64 hex chars, or null when the platform RNG produced nothing usable.
     * WHY null instead of a weak fallback: a predictable nonce lets a recorded proof be replayed, so a node
     * that cannot draw randomness sends no challenge and authenticates nobody.
     */
    fun newNonce(): String? {
        val bytes = runCatching { DmCrypto.randomBytes(NONCE_BYTES) }.getOrNull() ?: return null
        if (bytes.size != NONCE_BYTES || bytes.all { it == 0.toByte() }) return null
        return bytes.toLowerHex()
    }

    /**
     * The string a node signs to prove it holds [ownNodeId]'s key, bound to this peer and this nonce.
     * Length-prefixed like every upstream v2 signed string ([encodeForSigning]).
     */
    fun signedString(peerNonce: String, ownNodeId: String, peerNodeId: String): String =
        encodeForSigning(LABEL, peerNonce, ownNodeId, peerNodeId)

    /** Our proof for the peer: sign its nonce with our identity key. Null if we cannot sign. */
    fun prove(sign: (String) -> String?, peerNonce: String, ownNodeId: String, peerNodeId: String): String? {
        if (!NodeId.isHexId(peerNonce) || !NodeId.isHexId(peerNodeId)) return null
        return runCatching { sign(signedString(peerNonce, ownNodeId, peerNodeId)) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /**
     * Check the peer's proof: a signature by [peerNodeId]'s key over *our* nonce and both ids (from the
     * peer's point of view it is the "own" node and we are the "peer"). Never throws.
     */
    fun verifyProof(signatureB64: String, myNonce: String, myNodeId: String, peerNodeId: String): Boolean {
        if (!NodeId.isHexId(peerNodeId) || peerNodeId == myNodeId) return false
        // The verification key is the claimed id itself, re-encoded to the X.509 form `verify` expects.
        val peerKeyX509B64 = NodeId.hexToAndroid(peerNodeId)
        return runCatching { verify(signedString(myNonce, peerNodeId, myNodeId), signatureB64.trim(), peerKeyX509B64) }
            .getOrDefault(false)
    }
}
