package com.noslop.mvp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [PendingRequests] (NOSLOP_SEC_F01_V1): strangers' connection requests survive a restart, but the stored
 * list stays bounded, expires, and never brings back blocked senders or existing contacts.
 */
class PendingRequestsTest {
    private val now = 1_800_000_000_000L
    private val key = "QUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUE="

    private fun req(n: Int, at: Long = now, handle: String = "p$n") =
        IncomingRequest(MeshContact(handle, n.toString(16).padStart(2, '0').repeat(32), key), "nonce$n", at)

    private fun roundTrip(list: List<IncomingRequest>, contacts: Set<String> = emptySet(), blocked: Set<String> = emptySet(), at: Long = now) =
        PendingRequests.decode(PendingRequests.encode(list), at, contacts, blocked)

    @Test
    fun roundTripKeepsOrderNonceAndTime() {
        val list = listOf(req(1), req(2, now - 1000))
        assertEquals(list, roundTrip(list))
    }

    @Test
    fun expiredAndFutureDatedEntriesAreDropped() {
        val list = listOf(req(1, now - PENDING_REQUEST_TTL_MS - 1), req(2, now + HANDSHAKE_MAX_SKEW_MS + 1), req(3))
        assertEquals(listOf("nonce3"), roundTrip(list).map { it.nonce })
    }

    @Test
    fun contactsAndBlockedSendersAreDropped() {
        val a = req(1); val b = req(2); val c = req(3)
        val out = roundTrip(listOf(a, b, c), contacts = setOf(a.contact.nodeId), blocked = setOf(NodeId.hexToAndroid(b.contact.nodeId)))
        assertEquals(listOf(c), out)
    }

    @Test
    fun boundedAndOnePerSender() {
        val many = (1..(MAX_INCOMING_REQUESTS + 15)).map { req(it) }
        assertEquals(MAX_INCOMING_REQUESTS, roundTrip(many).size)
        val dup = WireJson.encodeToString(kotlinx.serialization.json.JsonElement.serializer(),
            WireJson.parseToJsonElement(PendingRequests.encode(listOf(req(1), req(1, now - 5)))))
        assertEquals(1, PendingRequests.decode(dup, now, emptySet(), emptySet()).size)
    }

    @Test
    fun handleIsTruncatedAndAcceptedFlagCleared() {
        val r = req(1, handle = "x".repeat(500)).let { it.copy(contact = it.contact.copy(accepted = true)) }
        val out = roundTrip(listOf(r)).single()
        assertEquals(40, out.contact.handle.length)
        assertEquals(false, out.contact.accepted)
    }

    @Test
    fun malformedBlobsYieldNothing() {
        for (bad in listOf(null, "", "not json", "{}", "[{\"nonce\":\"x\"}]")) {
            assertTrue(PendingRequests.decode(bad, now, emptySet(), emptySet()).isEmpty(), "blob: $bad")
        }
        val noNonce = PendingRequests.encode(listOf(req(1).copy(nonce = "")))
        assertTrue(PendingRequests.decode(noNonce, now, emptySet(), emptySet()).isEmpty())
    }
}
