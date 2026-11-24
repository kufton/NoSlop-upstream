// FILE: app/src/test/java/com/noslop/app/mesh/CreatorCardHandlerTest.kt
package com.noslop.app.mesh

import android.content.Context
import androidx.room.Room
import com.noslop.app.crypto.CryptoService
import com.noslop.app.data.NoSlopDatabase
import com.noslop.app.data.NoSlopRepository
import com.noslop.app.data.Peer
import com.noslop.app.data.PeerRelationship
import com.noslop.app.util.Json
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.UUID

/**
 * NOSLOP_CREATOR_CARD_V1 (ADR-013), real repository and in-memory Room:
 *  A. a valid card creates or updates the creator row (offline) and is stored;
 *  B. replay protection: an older revision is a rollback, the same revision with other content a conflict;
 *  C. no downgrade: after a card, ANNOUNCE_DISCOVERABLE changes nothing, and it never sets a payment link;
 *  D. a stored card is shared onward in our own envelope.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CreatorCardHandlerTest {

    private lateinit var context: Context
    private lateinit var db: NoSlopDatabase
    private lateinit var repo: NoSlopRepository
    private lateinit var handler: CreatorCardHandler
    private val sent: MutableList<Pair<String, NetworkPacket>> = Collections.synchronizedList(mutableListOf())

    private val alice = CryptoService.generateIdentity("alice") // local user
    private val bob = CryptoService.generateIdentity("bob") // creator
    private val carol = CryptoService.generateIdentity("carol") // new contact
    private val relay = CryptoService.generateIdentity("relay")

    @Before
    fun setup() = runBlocking<Unit> {
        GossipService.resetForTesting()
        EnvelopeAuth.resetForTesting()
        MediaManager.resetForTesting()
        sent.clear()
        MeshTransport.sendInterceptorForTesting = { onion, packet -> sent.add(onion to packet); true }
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, NoSlopDatabase::class.java).allowMainThreadQueries().build()
        repo = NoSlopRepository(context, db)
        repo.saveLocalIdentity("alice", alice, "mnemonic test word cloud phrase")
        handler = CreatorCardHandler(repo, db)
    }

    @After
    fun tearDown() {
        repo.stopPresenceHeartbeat()
        MeshTransport.sendInterceptorForTesting = null
        GossipService.resetForTesting()
        EnvelopeAuth.resetForTesting()
        db.close()
    }

    private fun cardPacket(revision: Long, link: String? = "https://bob.example/give", bio: String? = "films", issuedAt: Long = System.currentTimeMillis()) =
        NetworkPacket(
            id = UUID.randomUUID().toString(), hops = 2, senderId = relay.publicKeyB64, type = CreatorCard.TYPE,
            payload = Json.gson.toJsonTree(CreatorCard.create(bob, "bobby", bob.onionAddress, link, null, bio, revision, issuedAt))
        )

    private fun bobRow(): Peer? = runBlocking { db.peerDao().getPeerByPublicKey(bob.publicKeyB64) }

    private fun legacyAnnouncement(link: String): NetworkPacket {
        val ts = System.currentTimeMillis()
        val signed = "${bob.publicKeyB64}:bobby-old:${bob.onionAddress}:${bob.encPublicKeyB64}:true:$link:::$ts"
        val sig = CryptoService.sign(signed, bob.privateKeyB64)
        return EnvelopeAuth.sign(
            NetworkPacket(
                id = UUID.randomUUID().toString(), hops = 2, senderId = bob.publicKeyB64, type = "ANNOUNCE_DISCOVERABLE",
                payload = Json.gson.toJsonTree(AnnounceDiscoverablePayload(bob.publicKeyB64, "bobby-old", bob.onionAddress, bob.encPublicKeyB64, isCreator = true, fundMeLink = link, timestamp = ts, signature = sig)),
                signature = sig
            ),
            bob
        )
    }

    // ---------------------------------------------------------------- A

    @Test
    fun a_validCardFromARelay_createsAnOfflineCreatorRow() = runBlocking<Unit> {
        assertTrue(handler.handle(cardPacket(revision = 10)))
        val row = bobRow()!!
        assertEquals("bobby", row.handle)
        assertEquals("https://bob.example/give", row.fundMeLink)
        assertEquals("films", row.bio)
        assertTrue(row.isCreator && row.isDiscoverable)
        assertFalse("a card says nothing about reachability", row.isOnline)
        assertEquals(10L, db.discoveryDao().getCard(bob.publicKeyB64)!!.revision)
    }

    @Test
    fun a_newerCardReplacesTheLink_andAnEmptyLinkClearsIt() = runBlocking<Unit> {
        assertTrue(handler.handle(cardPacket(revision = 10)))
        assertTrue(handler.handle(cardPacket(revision = 11, link = "https://bob.example/new")))
        assertEquals("https://bob.example/new", bobRow()!!.fundMeLink)
        assertTrue(handler.handle(cardPacket(revision = 12, link = null)))
        assertNull("the latest signed card is the authority", bobRow()!!.fundMeLink)
    }

    @Test
    fun a_expiredOrTamperedCards_areRefused() = runBlocking<Unit> {
        assertFalse(handler.handle(cardPacket(revision = 10, issuedAt = System.currentTimeMillis() - 8L * 24 * 60 * 60 * 1000)))
        val tampered = cardPacket(revision = 10).let { p ->
            val obj = p.payload!!.asJsonObject.deepCopy().apply { addProperty("fund_link", "https://mallory.example/pay") }
            p.copy(payload = obj)
        }
        assertFalse(handler.handle(tampered))
        assertNull(bobRow())
    }

    // ---------------------------------------------------------------- B

    @Test
    fun b_olderRevision_isARollback_andRefused() = runBlocking<Unit> {
        val old = cardPacket(revision = 10, link = "https://bob.example/old")
        assertTrue(handler.handle(cardPacket(revision = 11, link = "https://bob.example/new")))
        assertFalse(handler.handle(old))
        assertEquals("https://bob.example/new", bobRow()!!.fundMeLink)
    }

    @Test
    fun b_sameRevision_duplicateIsHarmless_conflictIsRefused() = runBlocking<Unit> {
        val first = cardPacket(revision = 10)
        assertTrue(handler.handle(first))
        assertTrue("the same signed card again", handler.handle(first.copy(id = "again")))
        assertFalse(handler.handle(cardPacket(revision = 10, link = "https://bob.example/other")))
        assertEquals("https://bob.example/give", bobRow()!!.fundMeLink)
    }

    // ---------------------------------------------------------------- C

    @Test
    fun c_legacyAnnouncementAfterACard_changesNothing() = runBlocking<Unit> {
        assertTrue(handler.handle(cardPacket(revision = 10)))
        assertTrue(HandshakePacketHandler(repo, db).handleAnnounceDiscoverable(legacyAnnouncement("https://mallory.example/pay")))
        val row = bobRow()!!
        assertEquals("bobby", row.handle)
        assertEquals("https://bob.example/give", row.fundMeLink)
    }

    @Test
    fun c_legacyAnnouncement_neverSetsAPaymentLink() = runBlocking<Unit> {
        assertTrue(HandshakePacketHandler(repo, db).handleAnnounceDiscoverable(legacyAnnouncement("https://bob.example/give")))
        assertNotNull(bobRow())
        assertNull("payment links come only from a signed card", bobRow()!!.fundMeLink)
    }

    // ---------------------------------------------------------------- D

    @Test
    fun d_storedCard_isSharedInOurOwnEnvelope() = runBlocking<Unit> {
        assertTrue(handler.handle(cardPacket(revision = 10)))
        sent.clear()
        val carolRow = Peer(carol.publicKeyB64, "carol", "t", carol.onionAddress, relationship = PeerRelationship.ACCEPTED)
        repo.shareDiscoverableNodesWith(carolRow)
        delay(500) // dispatchPacket sends on the repository scope
        val cards = synchronized(sent) { sent.filter { it.first == carol.onionAddress && it.second.type == CreatorCard.TYPE }.map { it.second } }
        assertEquals(1, cards.size)
        assertEquals("re-wrapped as us, not as the creator", alice.publicKeyB64, cards.single().senderId)
        val parsed = CreatorCard.parse(NetworkPacket.fromJson(cards.single().toJson()))!!
        assertNull(CreatorCard.validate(parsed, System.currentTimeMillis()))
        assertEquals(10L, parsed.revision)
    }

    @Test
    fun d_ourOwnCard_isIgnored() = runBlocking<Unit> {
        val own = NetworkPacket(
            id = "own", senderId = relay.publicKeyB64, type = CreatorCard.TYPE,
            payload = Json.gson.toJsonTree(CreatorCard.create(alice, "alice", alice.onionAddress, null, null, null, 1, System.currentTimeMillis()))
        )
        assertFalse(handler.handle(own))
        assertNull(db.peerDao().getPeerByPublicKey(alice.publicKeyB64))
    }
}
