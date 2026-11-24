// FILE: app/src/test/java/com/noslop/app/data/HubLoginTest.kt
package com.noslop.app.data

import com.noslop.app.crypto.CryptoService
import com.noslop.app.mesh.EnvelopeAuth
import com.noslop.app.mesh.NetworkPacket
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * NOSLOP_SEC_F03_V1 / NOSLOP_SEC_F06_V1: what the identity key will sign for a Hub web login, where a
 * scanned login code may be answered, and which Hub requests may use the cleartext LAN route.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HubLoginTest {

    private val status = "Active at 192.168.1.20"
    private val ownOnion = "ovoezojfnst43rfm7xdm73w2qsibpznz7fiu5gizdplh4cynij3c2tad.onion"

    @Test
    fun sessionIdsTheHubCouldIssueAreAccepted() {
        assertTrue(HubLogin.isSafeSessionId("3f2b8c1e-9a4d-4e21-b7a0-5c6d7e8f9a0b")) // UUID
        assertTrue(HubLogin.isSafeSessionId("a".repeat(64)))                            // hex
        assertTrue(HubLogin.isSafeSessionId("nonce_aaaaaaaaaaaaaaaa"))                  // Base64url
        assertTrue(HubLogin.isSafeSessionId("q83vEjRWeJq83vEjRWeJqw=="))                // Base64
    }

    @Test
    fun noMeshSignedStringIsAnAcceptedSessionId() {
        val keys = CryptoService.generateIdentity("alice")
        val now = 1763700000000L
        val packet = NetworkPacket(id = "p1", senderId = keys.publicKeyB64, targetUserId = null, type = "POST",
            payload = com.google.gson.JsonObject())
        val meshStrings = listOf(
            EnvelopeAuth.signingString(packet, now),                                                   // every packet
            CryptoService.canonicalAnnouncePeerV2(keys.publicKeyB64, keys.onionAddress, now),          // ANNOUNCE_PEER
            CryptoService.encodeForSigning("post-1", keys.publicKeyB64, "hello", now.toString()),      // length-prefixed forms
            CryptoService.encodeForSigning("noslop-hub-api-v1", "POST", "/api/invoke", now.toString(), "nonce_aaaaaaaaaaaaaaaa", "00"),
            "${keys.publicKeyB64}|$now",                                                               // pipe-joined forms
            "${keys.publicKeyB64}:alice:${keys.onionAddress}:${keys.encPublicKeyB64}:true:::$now",    // colon-joined forms
            "post-1|${keys.publicKeyB64}|DELETE"
        )
        for (s in meshStrings) assertFalse("would be signed as a login: $s", HubLogin.isSafeSessionId(s))
    }

    @Test
    fun malformedSessionIdsAreRefused() {
        for (bad in listOf(null, "", "short", "a".repeat(129), "has space in the middle", "tab\tinside_the_token",
            "new\nline_inside_token", "quote\"inside_the_token", "0123456789abcdef|x", "0123456789abcdef:x")) {
            assertFalse("accepted: $bad", HubLogin.isSafeSessionId(bad))
        }
    }

    @Test
    fun aLoginCodeIsAnsweredOnlyAtTheLinkedHub() {
        assertEquals("192.168.1.20", HubLogin.resolveQrLoginHost("192.168.1.20", status, ownOnion))
        assertEquals(ownOnion, HubLogin.resolveQrLoginHost(ownOnion.uppercase(), status, ownOnion))
        // The page opened on the Hub itself, or a Hub bound to 0.0.0.0, means the linked address.
        for (alias in listOf("localhost", "127.0.0.1", "0.0.0.0")) {
            assertEquals("192.168.1.20", HubLogin.resolveQrLoginHost(alias, status, ownOnion))
        }
        val foreignOnion = "a".repeat(56) + ".onion"
        for (foreign in listOf(foreignOnion, "192.168.1.21", "10.0.2.2", "evil.example", "192.168.1.20:8080@evil.example",
            "192.168.1.20/x", "192.168.1.20 ", "")) {
            val resolved = HubLogin.resolveQrLoginHost(foreign, status, ownOnion)
            assertTrue("answered at $resolved for '$foreign'", resolved == null || resolved == "192.168.1.20")
        }
        assertNull(HubLogin.resolveQrLoginHost(foreignOnion, status, ownOnion))
        assertNull(HubLogin.resolveQrLoginHost("192.168.1.21", status, ownOnion))
        assertNull(HubLogin.resolveQrLoginHost("192.168.1.20:8080@evil.example", status, ownOnion))
    }

    @Test
    fun withoutALinkedHubNoLoginCodeIsAnswered() {
        assertNull(HubLogin.resolveQrLoginHost("192.168.1.20", null, ownOnion))
        assertNull(HubLogin.resolveQrLoginHost(ownOnion, "", ownOnion))
        assertNull(HubLogin.resolveQrLoginHost("localhost", "Active (Legacy Connection)", ownOnion))
        // The emulator fallback (10.0.2.2) is gone: a loopback alias without a linked address is refused.
        assertNull(HubLogin.resolveQrLoginHost("127.0.0.1", "Active at ", ownOnion))
    }

    @Test
    fun theVerifyBodyIsEscapedJsonWithTheHubsFields() {
        val body = JSONObject(HubLogin.verifyBody("3f2b8c1e-9a4d-4e21-b7a0-5c6d7e8f9a0b", "pub\"key", "sig"))
        assertEquals(setOf("session_id", "public_key", "signature"), body.keys().asSequence().toSet())
        assertEquals("pub\"key", body.getString("public_key"))
    }

    @Test
    fun only200IsALogin() {
        assertTrue(HubLogin.isVerifySuccess(200))
        for (code in listOf(204, 301, 401, 404, 500)) assertFalse(HubLogin.isVerifySuccess(code))
    }

    @Test
    fun onlyPublicOrEncryptedBulkTransfersMayUseTheCleartextLanRoute() {
        assertTrue(HubClient.lanRouteAllowed("/api/invoke", "creator_content_sync"))
        assertTrue(HubClient.lanRouteAllowed("/api/invoke", "creator_media_put"))
        assertTrue(HubClient.lanRouteAllowed("/api/backup/push", null))
        // Secrets, private data, and every answer the phone acts on: onion only.
        for (cmd in listOf("creator_identity_set", "sync_push_dms", "get_dms", "sync_pull_dms", "get_mesh_peers",
            "hub_contacts_push", "hub_feed_push", "hub_send", "sync_push_packets", "hub_inbox_pull", "hub_inbox_ack",
            "hub_status", "get_node_info", "get_social_feed", "creator_hosting_set", "creator_profile_set", "a_future_command")) {
            assertFalse("$cmd may not use the LAN route", HubClient.lanRouteAllowed("/api/invoke", cmd))
        }
        assertFalse(HubClient.lanRouteAllowed("/api/invoke", null))
        assertFalse(HubClient.lanRouteAllowed("/api/backup/pull", null))
    }
}
