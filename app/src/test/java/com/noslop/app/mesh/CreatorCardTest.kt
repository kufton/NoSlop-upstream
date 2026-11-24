// FILE: app/src/test/java/com/noslop/app/mesh/CreatorCardTest.kt
package com.noslop.app.mesh

import com.google.gson.JsonObject
import com.noslop.app.crypto.CryptoService
import com.noslop.app.util.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * NOSLOP_CREATOR_CARD_V1 (ADR-013): the record format and its stateless rules. Robolectric because
 * CryptoService needs android Base64.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CreatorCardTest {

    private val bob = CryptoService.generateIdentity("bob")
    private val mallory = CryptoService.generateIdentity("mallory")
    private val now = 1_800_000_000_000L
    private val hour = 60 * 60 * 1000L

    private fun card(
        link: String? = "https://bob.example/give",
        revision: Long = now,
        issuedAt: Long = now,
        lifetime: Long = CreatorCard.MAX_LIFETIME_MS,
        keys: CryptoService.IdentityKeys = bob,
    ) = CreatorCard.create(keys, "bobby", keys.onionAddress, link, null, "films", revision, issuedAt, lifetime)

    @Test
    fun aFreshCard_isValid_andSurvivesTheWire() {
        val c = card()
        assertNull(CreatorCard.validate(c, now))
        val packet = NetworkPacket(id = "x", hops = 2, senderId = mallory.publicKeyB64, type = CreatorCard.TYPE, payload = Json.gson.toJsonTree(c))
        val parsed = CreatorCard.parse(NetworkPacket.fromJson(packet.toJson()))!!
        assertEquals(c, parsed)
        assertNull("a relay may wrap it in its own envelope", CreatorCard.validate(parsed, now))
    }

    @Test
    fun everyDisplayedOrStoredField_isCoveredByTheSignature() {
        val c = card()
        val tampered = listOf(
            c.copy(handle = "b0bby"), c.copy(onionAddress = mallory.onionAddress), c.copy(encPublicKey = mallory.encPublicKeyB64),
            c.copy(fundLink = "https://mallory.example/pay"), c.copy(fundLink = ""), c.copy(avatarB64 = "AAAA"),
            c.copy(bio = "scam"), c.copy(revision = c.revision + 1), c.copy(issuedAt = c.issuedAt + 1),
            c.copy(expiresAt = c.expiresAt - 1),
        )
        for (t in tampered) assertEquals(t.toString(), CreatorCard.Rejection.BAD_SIGNATURE, CreatorCard.validate(t, now))
    }

    @Test
    fun cardsSignedByAnotherKey_orForAForeignOnion_areRefused() {
        val forged = card(keys = mallory).copy(creatorPub = bob.publicKeyB64)
        assertEquals(CreatorCard.Rejection.BAD_SIGNATURE, CreatorCard.validate(forged, now))
        val foreignOnion = CreatorCard.create(bob, "bobby", mallory.onionAddress, null, null, null, now, now)
        assertEquals(CreatorCard.Rejection.ONION_NOT_DERIVED, CreatorCard.validate(foreignOnion, now))
    }

    @Test
    fun versionTimeAndSizeRules() {
        assertEquals("no other version is accepted", CreatorCard.Rejection.BAD_VERSION, CreatorCard.validate(card().copy(v = 2), now))
        assertEquals(CreatorCard.Rejection.FUTURE, CreatorCard.validate(card(issuedAt = now + hour), now))
        assertNull("small clock skew is fine", CreatorCard.validate(card(issuedAt = now + 5 * 60_000L), now))
        assertEquals(CreatorCard.Rejection.EXPIRED, CreatorCard.validate(card(issuedAt = now - 8 * 24 * hour, lifetime = 7 * 24 * hour), now))
        val tooLong = card().let { it.copy(expiresAt = it.issuedAt + CreatorCard.MAX_LIFETIME_MS + 1) }
        assertEquals(CreatorCard.Rejection.LIFETIME, CreatorCard.validate(tooLong, now))
        assertEquals(CreatorCard.Rejection.OVERSIZED, CreatorCard.validate(card().copy(bio = "x".repeat(CreatorCard.MAX_BIO + 1)), now))
        assertEquals(CreatorCard.Rejection.NOT_A_CREATOR, CreatorCard.validate(card().copy(isCreator = false), now))
        assertEquals(CreatorCard.Rejection.BAD_MIRROR_POLICY, CreatorCard.validate(card().copy(mirrorPolicy = "any"), now))
    }

    @Test
    fun fundLinksMustBePlainHttps() {
        assertTrue(CreatorCard.isAcceptableFundLink("https://bob.example/give?x=1"))
        for (bad in listOf("http://bob.example", "javascript:alert(1)", "https://user:pw@bob.example", "https:///nohost", "https://bob.example/a b", "ftp://bob.example")) {
            assertFalse(bad, CreatorCard.isAcceptableFundLink(bad))
        }
        assertEquals(CreatorCard.Rejection.BAD_FUND_LINK, CreatorCard.validate(card(link = "http://bob.example"), now))
        assertNull("no link at all is fine", CreatorCard.validate(card(link = null), now))
    }

    @Test
    fun revisionRules() {
        val c = card(revision = 100)
        assertEquals(CreatorCard.RevisionVerdict.NEWER, CreatorCard.revisionVerdict(c, null, null))
        assertEquals(CreatorCard.RevisionVerdict.NEWER, CreatorCard.revisionVerdict(c, 99, "s"))
        assertEquals(CreatorCard.RevisionVerdict.ROLLBACK, CreatorCard.revisionVerdict(c, 101, "s"))
        assertEquals(CreatorCard.RevisionVerdict.DUPLICATE, CreatorCard.revisionVerdict(c, 100, c.signature))
        assertEquals(CreatorCard.RevisionVerdict.CONFLICT, CreatorCard.revisionVerdict(c, 100, "other"))
        assertEquals(now, CreatorCard.nextRevision(null, now))
        assertEquals("strictly increasing even if the clock went back", now + 6, CreatorCard.nextRevision(now + 5, now))
    }

    @Test
    fun incompleteOrForeignPayloads_doNotParse() {
        val full = Json.gson.toJsonTree(card()).asJsonObject
        for (key in listOf("creator_pub", "handle", "fund_link", "signature", "revision", "expires_at", "v")) {
            val partial: JsonObject = full.deepCopy().apply { remove(key) }
            assertNull(key, CreatorCard.parse(NetworkPacket(senderId = "s", type = CreatorCard.TYPE, payload = partial)))
        }
        assertNull(CreatorCard.parse(NetworkPacket(senderId = "s", type = "ANNOUNCE_DISCOVERABLE", payload = full)))
    }

    @Test
    fun theRelayGateUsesTheSameSigningString() {
        val good = NetworkPacket(id = "x", senderId = mallory.publicKeyB64, type = CreatorCard.TYPE, payload = Json.gson.toJsonTree(card()))
        assertEquals(MeshPacketVerifier.Verdict.VALID, MeshPacketVerifier.verify(good))
        val bad = good.copy(payload = Json.gson.toJsonTree(card().copy(fundLink = "https://mallory.example/pay")))
        assertEquals(MeshPacketVerifier.Verdict.INVALID, MeshPacketVerifier.verify(bad))
        assertNotNull(CreatorCard.parse(bad))
    }
}
