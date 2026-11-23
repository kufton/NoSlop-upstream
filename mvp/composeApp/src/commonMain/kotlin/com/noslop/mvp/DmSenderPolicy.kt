package com.noslop.mvp

/**
 * Which X25519 key an incoming DM is decrypted with (`NOSLOP_SEC_F10_V1`, finding F-10).
 *
 * A DM carries no Ed25519 signature of its own: what authenticates its sender is that the AEAD opens under
 * the X25519 key we already hold for them (DM v2 also binds the sender and recipient ids into the key and
 * the AAD, but the ids prove nothing when the key itself comes from the attacker). The receive path used to
 * prefer the key carried in the packet (`sender_enc_pub`) over the stored contact's key, so anyone could
 * seal a message with their own key, name a contact in `sender_node_id`, and land it in that contact's
 * thread. This policy makes the stored key the only one that counts for a saved contact, the same rule the
 * Android app applies (`DmPacketHandler` reads the key from the peer row and nowhere else).
 */
sealed interface DmSenderDecision {
    /** The claimed sender is a saved contact: decrypt with [storedKey] and nothing else. */
    data class Known(val storedKey: String) : DmSenderDecision

    /** No saved contact for the claimed sender: [payloadKey] is all there is, and the claimed id is unproven. */
    data class Unknown(val payloadKey: String) : DmSenderDecision

    /** Do not decrypt. */
    data class Reject(val reason: String) : DmSenderDecision
}

/**
 * Decide how to treat a DM from a claimed sender.
 *
 * @param storedKey the X25519 key saved for the claimed sender's node id, or null/blank if there is none.
 * @param payloadKey `sender_enc_pub` from the packet (present on KMP DMs, absent on Android's).
 */
fun resolveDmSender(storedKey: String?, payloadKey: String?): DmSenderDecision {
    val stored = storedKey?.takeIf { it.isNotBlank() }
    val offered = payloadKey?.takeIf { it.isNotBlank() }
    if (stored != null) {
        // WHY reject rather than ignore the payload key: a different key under a known contact's id is
        // either an impersonation attempt or a key change we have not been told about through a signed
        // handshake. Neither should be shown as that contact.
        if (offered != null && !sameEncKey(stored, offered)) {
            return DmSenderDecision.Reject("payload key differs from the stored key for this contact")
        }
        return DmSenderDecision.Known(stored)
    }
    return if (offered != null) DmSenderDecision.Unknown(offered) else DmSenderDecision.Reject("no key for sender")
}

/**
 * True when [a] and [b] are the same X25519 public key. Contacts hold the key as it arrived (raw 32 bytes
 * from an iOS QR, X.509 from Android), so both sides are normalized before comparing; a value that is not
 * a key at all only equals itself.
 */
fun sameEncKey(a: String, b: String): Boolean {
    val na = DmKeys.normalizePeerPublicX509B64(a) ?: a
    val nb = DmKeys.normalizePeerPublicX509B64(b) ?: b
    return na == nb
}

/** What [openIncomingDm] made of a `MESSAGE` addressed to this node. */
sealed interface DmOpenResult {
    /**
     * The DM opened. [senderNodeId] is the claimed sender in this app's hex form and [senderEncPub] the key
     * it opened under. [fromContact] is true only when that key is the one stored for the sender; when it
     * is false the sender id is unproven and the message must not be filed under a contact.
     */
    data class Opened(
        val senderNodeId: String,
        val senderEncPub: String,
        val plaintext: String,
        val fromContact: Boolean,
    ) : DmOpenResult

    /** The DM was refused or did not decrypt. [senderNodeId] is the id it claimed. */
    data class Refused(val senderNodeId: String, val reason: String) : DmOpenResult
}

/**
 * Open a DM addressed to us, choosing the key by [resolveDmSender] (`NOSLOP_SEC_F10_V1`).
 *
 * The claimed sender is `sender_node_id` when present (KMP DMs carry it because a hub re-stamps
 * `NetworkPacket.senderId` on each forward) and the packet sender otherwise (Android DMs, which the bridge
 * only re-encodes). DM v2 is tried first with that claimed sender in the key derivation and the AAD, since
 * that is the id the sender sealed with; v1 is the fallback for 1:1 messages from older builds, as before.
 *
 * @param storedKeyFor the X25519 key saved for a node id (hex form), or null when there is no such contact.
 * @param allowUnknown false drops a sender with no saved contact without decrypting anything.
 */
fun openIncomingDm(
    packetSenderId: String,
    myNodeId: String,
    dm: EncryptedPayload,
    myEncPrivPkcs8B64: String,
    now: Long,
    allowUnknown: Boolean,
    storedKeyFor: (nodeIdHex: String) -> String?,
): DmOpenResult {
    val claimed = NodeId.toHex(dm.senderNodeId?.takeIf { it.isNotBlank() } ?: packetSenderId)
    val (key, fromContact) = when (val who = resolveDmSender(storedKeyFor(claimed), dm.senderEncPublicKey)) {
        is DmSenderDecision.Known -> who.storedKey to true
        is DmSenderDecision.Unknown ->
            if (allowUnknown) who.payloadKey to false else return DmOpenResult.Refused(claimed, "no saved contact for sender")
        is DmSenderDecision.Reject -> return DmOpenResult.Refused(claimed, who.reason)
    }
    val x509 = DmKeys.normalizePeerPublicX509B64(key) ?: return DmOpenResult.Refused(claimed, "sender key is malformed")
    val plain = decryptDmV2(
        dm.ciphertext, dm.nonce, x509, myEncPrivPkcs8B64,
        senderEdPub = claimed, recipientEdPub = myNodeId, msgId = dm.id, groupId = dm.groupId, timestamp = dm.timestamp ?: now,
    ) ?: (if (dm.groupId == null) runCatching { decryptDM(dm.ciphertext, dm.nonce, x509, myEncPrivPkcs8B64) }.getOrNull() else null)
        ?: return DmOpenResult.Refused(claimed, if (fromContact) "did not decrypt under the stored key" else "did not decrypt")
    return DmOpenResult.Opened(claimed, x509, plain, fromContact)
}
