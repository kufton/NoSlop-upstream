package com.noslop.mvp

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * NOSLOP_SEC_F01_V1: persistence for connection requests from strangers that are waiting for the user's
 * Accept, so a request is not lost when the app restarts.
 *
 * WHY these limits: every request comes from someone the user has not accepted, so whatever is stored is
 * chosen by strangers. The stored list therefore keeps the same bound as the live list
 * ([MAX_INCOMING_REQUESTS]) and holds one entry per sender. Entries expire after [PENDING_REQUEST_TTL_MS].
 * On load, entries from blocked senders and from people who are already contacts are dropped, as are
 * malformed or future-dated ones. A stored request only fills a row in the list: nothing is sent and no
 * contact is created until the user taps Accept. The stored handle is cut to the same 40 characters as
 * the live list.
 */
object PendingRequests {
    /** appMeta key holding the JSON list. */
    const val META_KEY: String = "pending_connection_requests_v1"

    @Serializable
    private data class Stored(
        val contact: MeshContact,
        val nonce: String,
        @SerialName("received_at") val receivedAt: Long,
    )

    private val listSerializer = ListSerializer(Stored.serializer())

    /** Encode the live list for storage. Order (newest first) and the bound are kept. */
    fun encode(requests: List<IncomingRequest>): String =
        WireJson.encodeToString(
            listSerializer,
            requests.take(MAX_INCOMING_REQUESTS).map { Stored(it.contact, it.nonce, it.receivedAt) },
        )

    /**
     * Decode a stored blob into requests that may still be shown. A blob that does not parse yields an
     * empty list, never an exception.
     *
     * @param contactIds hex node ids of saved contacts; their requests are no longer pending.
     * @param blocked blocked author ids in the Android base64 form used by `blockedAuthors`.
     */
    fun decode(blob: String?, now: Long, contactIds: Set<String>, blocked: Set<String>): List<IncomingRequest> {
        if (blob.isNullOrBlank()) return emptyList()
        val stored = runCatching { WireJson.decodeFromString(listSerializer, blob) }.getOrNull() ?: return emptyList()
        val seen = HashSet<String>()
        return stored.asSequence()
            .filter { it.nonce.isNotBlank() && it.contact.nodeId.isNotBlank() && it.contact.encPublicKeyX509B64.isNotBlank() }
            .filter { it.receivedAt <= now + HANDSHAKE_MAX_SKEW_MS && now - it.receivedAt <= PENDING_REQUEST_TTL_MS }
            .filter { it.contact.nodeId !in contactIds }
            .filter { runCatching { NodeId.hexToAndroid(it.contact.nodeId) }.getOrNull()?.let { id -> id !in blocked } ?: false }
            .filter { seen.add(it.contact.nodeId) }
            .take(MAX_INCOMING_REQUESTS)
            .map { IncomingRequest(it.contact.copy(handle = it.contact.handle.take(40), accepted = false), it.nonce, it.receivedAt) }
            .toList()
    }
}

/** How long an unanswered connection request is kept across restarts (7 days). */
const val PENDING_REQUEST_TTL_MS: Long = 7L * 24 * 60 * 60 * 1000
