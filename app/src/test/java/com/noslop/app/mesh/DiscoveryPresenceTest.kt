// FILE: app/src/test/java/com/noslop/app/mesh/DiscoveryPresenceTest.kt
package com.noslop.app.mesh

import android.content.Context
import androidx.room.Room
import com.noslop.app.crypto.CryptoService
import com.noslop.app.data.NoSlopDatabase
import com.noslop.app.data.NoSlopRepository
import com.noslop.app.data.Peer
import com.noslop.app.data.PeerRelationship
import com.noslop.app.util.Json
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
import java.util.UUID

/**
 * NOSLOP_DISCOVERY_PRESENCE_V1: a creator discovery announcement is cached metadata, not presence.
 *  A. receiving one does not mark the author online or refresh lastSeenAt; its receipt time is kept apart;
 *  B. a discovery entry expires by that receipt time, and only rows with no relationship are deleted;
 *  C. a followed creator survives the 30-day inactivity archive;
 *  D. a cached announcement shared with a new contact still carries a valid envelope signature;
 *  E. (NOSLOP_DISCOVERY_SIGNED_FIELDS_V1) profile fields the verifying signature form does not cover are ignored.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiscoveryPresenceTest {

    private lateinit var context: Context
    private lateinit var db: NoSlopDatabase
    private lateinit var repo: NoSlopRepository

    private val alice = CryptoService.generateIdentity("alice") // local user
    private val bob = CryptoService.generateIdentity("bob") // a discoverable creator

    private val minute = 60_000L
    private val day = 24 * 60 * minute

    @Before
    fun setup() = runBlocking<Unit> {
        GossipService.resetForTesting()
        EnvelopeAuth.resetForTesting()
        MediaManager.resetForTesting()
        MeshTransport.sendInterceptorForTesting = { _, _ -> true }
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, NoSlopDatabase::class.java).allowMainThreadQueries().build()
        repo = NoSlopRepository(context, db)
        repo.saveLocalIdentity("alice", alice, "mnemonic test word cloud phrase")
    }

    @After
    fun tearDown() {
        repo.stopPresenceHeartbeat()
        MeshTransport.sendInterceptorForTesting = null
        GossipService.resetForTesting()
        EnvelopeAuth.resetForTesting()
        db.close()
    }

    /** An announcement exactly as a relay delivers it: bob's own sender id and envelope, hops spent. */
    private fun announcement(ts: Long = System.currentTimeMillis(), hops: Int = 2): NetworkPacket {
        val signed = "${bob.publicKeyB64}:bobby:${bob.onionAddress}:${bob.encPublicKeyB64}:true:$ts"
        val sig = CryptoService.sign(signed, bob.privateKeyB64)
        val packet = NetworkPacket(
            id = UUID.randomUUID().toString(), hops = 4, senderId = bob.publicKeyB64,
            type = "ANNOUNCE_DISCOVERABLE",
            payload = Json.gson.toJsonTree(
                AnnounceDiscoverablePayload(bob.publicKeyB64, "bobby", bob.onionAddress, bob.encPublicKeyB64, isCreator = true, timestamp = ts, signature = sig)
            ),
            signature = sig
        )
        return EnvelopeAuth.sign(packet, bob).copy(hops = hops)
    }

    private fun row(
        relationship: String = PeerRelationship.NONE,
        trusted: Boolean = false,
        following: Boolean = false,
        discoverable: Boolean = true,
        lastSeenAt: Long = 0L,
    ) = Peer(
        publicKeyB64 = bob.publicKeyB64, handle = "bobby", tripcode = "t", onionAddress = bob.onionAddress,
        isTrusted = trusted, relationship = relationship, isFollowing = following,
        isDiscoverable = discoverable, lastSeenAt = lastSeenAt,
    )

    private fun seen(): Long? = runBlocking { db.discoveryDao().getCache(bob.publicKeyB64)?.receivedAt }

    // ---------------------------------------------------------------- A. receipt is not presence

    @Test
    fun a_newCreatorFromAnnouncement_isStoredOfflineWithReceiptTime() = runBlocking<Unit> {
        val before = System.currentTimeMillis()
        assertTrue(HandshakePacketHandler(repo, db).handleAnnounceDiscoverable(announcement()))
        val stored = db.peerDao().getPeerByPublicKey(bob.publicKeyB64)!!
        assertTrue(stored.isDiscoverable)
        assertFalse("an announcement says nothing about reachability", stored.isOnline)
        assertTrue(seen()!! >= before)
        assertNotNull(db.discoveryDao().getCache(bob.publicKeyB64)?.packetJson)
    }

    @Test
    fun a_announcementForOfflineContact_leavesPresenceAlone() = runBlocking<Unit> {
        val lastDirect = System.currentTimeMillis() - 2 * day
        db.peerDao().insertPeer(row(PeerRelationship.ACCEPTED, trusted = true, discoverable = false, lastSeenAt = lastDirect))
        assertTrue(HandshakePacketHandler(repo, db).handleAnnounceDiscoverable(announcement()))
        val stored = db.peerDao().getPeerByPublicKey(bob.publicKeyB64)!!
        assertFalse(stored.isOnline)
        assertEquals("lastSeenAt tracks direct contact only", lastDirect, stored.lastSeenAt)
        assertTrue("the creator card itself is still refreshed", stored.isDiscoverable && stored.isCreator)
        assertNotNull(seen())
    }

    // ---------------------------------------------------------------- B. discovery-cache retention

    @Test
    fun b_freshAnnouncementKeepsRow_evenWithoutDirectContact() {
        val now = 10 * day
        val action = DiscoveryPolicy.retentionAction(row(lastSeenAt = now - 5 * day), lastAnnouncementAt = now - minute, now = now, subscribed = false)
        assertEquals(DiscoveryPolicy.RetentionAction.KEEP, action)
    }

    @Test
    fun b_staleEntry_deletesOnlyRowsWithNoRelationship() {
        val now = 10 * day
        val stale = now - 16 * minute
        assertEquals(DiscoveryPolicy.RetentionAction.DELETE_ROW, DiscoveryPolicy.retentionAction(row(), stale, now, false))
        assertEquals(
            DiscoveryPolicy.RetentionAction.CLEAR_DISCOVERABLE_FLAG,
            DiscoveryPolicy.retentionAction(row(PeerRelationship.ACCEPTED, trusted = true), stale, now, false)
        )
        assertEquals(DiscoveryPolicy.RetentionAction.KEEP, DiscoveryPolicy.retentionAction(row(), stale, now, subscribed = true))
        assertEquals(DiscoveryPolicy.RetentionAction.KEEP, DiscoveryPolicy.retentionAction(row(PeerRelationship.OUTGOING_PENDING), stale, now, false))
        assertEquals(DiscoveryPolicy.RetentionAction.KEEP, DiscoveryPolicy.retentionAction(row(PeerRelationship.INCOMING_PENDING), stale, now, false))
        assertEquals(DiscoveryPolicy.RetentionAction.KEEP, DiscoveryPolicy.retentionAction(row(discoverable = false), stale, now, false))
    }

    @Test
    fun b_rowsFromBeforeV1_fallBackToLastSeenAt() {
        val now = 10 * day
        assertEquals(DiscoveryPolicy.RetentionAction.KEEP, DiscoveryPolicy.retentionAction(row(lastSeenAt = now - minute), null, now, false))
        assertEquals(DiscoveryPolicy.RetentionAction.DELETE_ROW, DiscoveryPolicy.retentionAction(row(lastSeenAt = now - 20 * minute), null, now, false))
    }

    // ---------------------------------------------------------------- C. archive

    @Test
    fun c_archiveNeverDeletesContactsSubscriptionsPendingOrMessages() {
        val now = 100 * day
        val idle = now - 31 * day
        assertTrue("an idle stranger with nothing attached", DiscoveryPolicy.isArchivable(row(lastSeenAt = idle), now, subscribed = false, hasMessages = false))
        assertFalse("trusted contact: keys kept, no fresh TOFU", DiscoveryPolicy.isArchivable(row(PeerRelationship.ACCEPTED, trusted = true, lastSeenAt = idle), now, false, false))
        assertFalse("followed creator", DiscoveryPolicy.isArchivable(row(lastSeenAt = now - 365 * day), now, subscribed = true, hasMessages = false))
        assertFalse("pending request", DiscoveryPolicy.isArchivable(row(PeerRelationship.INCOMING_PENDING, lastSeenAt = idle), now, false, false))
        assertFalse("messages are kept until the user deletes them", DiscoveryPolicy.isArchivable(row(lastSeenAt = idle), now, false, hasMessages = true))
        assertFalse("not idle long enough", DiscoveryPolicy.isArchivable(row(lastSeenAt = now - 29 * day), now, false, false))
    }

    // ---------------------------------------------------------------- D. sharing cached announcements

    @Test
    fun d_sharedCopyKeepsAValidEnvelope_andTheOldCopyDidNot() {
        val now = System.currentTimeMillis()
        val cached = NetworkPacket.fromJson(announcement(ts = now - minute).toJson())
        val shared = DiscoveryPolicy.shareableCopy(cached, now - minute, now)!!
        assertEquals(DiscoveryPolicy.SHARE_HOPS, shared.hops)
        assertEquals(EnvelopeAuth.Verdict.VALID, EnvelopeAuth.verify(NetworkPacket.fromJson(shared.toJson())))

        // What shareDiscoverableNodesWith sent before V1: a fresh id and a target.
        val preV1 = cached.copy(id = UUID.randomUUID().toString(), hops = 2, targetUserId = alice.publicKeyB64)
        assertEquals(EnvelopeAuth.Verdict.INVALID, EnvelopeAuth.verify(NetworkPacket.fromJson(preV1.toJson())))
    }

    @Test
    fun d_announcementTooOldForTheReceiver_isNotShared() {
        val now = System.currentTimeMillis()
        val cached = announcement(ts = now - 31 * minute)
        assertNull(DiscoveryPolicy.shareableCopy(cached, now - 31 * minute, now))
    }

    @Test
    fun d_sharedCopyIsAcceptedByTheReceivingHandler() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        val shared = DiscoveryPolicy.shareableCopy(announcement(ts = now - minute), now - minute, now)!!
        assertTrue(HandshakePacketHandler(repo, db).handleAnnounceDiscoverable(NetworkPacket.fromJson(shared.toJson())))
        assertNotNull(db.peerDao().getPeerByPublicKey(bob.publicKeyB64))
    }

    // ---------------------------------------------------------------- E. signed fields only

    /** An announcement whose payload carries [link], signed in the full s1 form or the legacy s3 form. */
    private fun announcementWithLink(link: String, legacyS3: Boolean, ts: Long = System.currentTimeMillis()): NetworkPacket {
        val signed = if (legacyS3) {
            "${bob.publicKeyB64}:bobby:${bob.onionAddress}:${bob.encPublicKeyB64}:true:$ts"
        } else {
            "${bob.publicKeyB64}:bobby:${bob.onionAddress}:${bob.encPublicKeyB64}:true:$link:::$ts"
        }
        val sig = CryptoService.sign(signed, bob.privateKeyB64)
        val packet = NetworkPacket(
            id = UUID.randomUUID().toString(), hops = 4, senderId = bob.publicKeyB64,
            type = "ANNOUNCE_DISCOVERABLE",
            payload = Json.gson.toJsonTree(
                AnnounceDiscoverablePayload(bob.publicKeyB64, "bobby", bob.onionAddress, bob.encPublicKeyB64, isCreator = true, fundMeLink = link, timestamp = ts, signature = sig)
            ),
            signature = sig
        )
        return EnvelopeAuth.sign(packet, bob)
    }

    @Test
    fun e_legacyAnnouncements_neverSetAPaymentLink_inAnySignedForm() = runBlocking<Unit> {
        // NOSLOP_CREATOR_CARD_V1 superseded NOSLOP_DISCOVERY_SIGNED_FIELDS_V1 for the payment link: it now
        // comes only from a verified CREATOR_CARD (ADR-013), even when the legacy form signed it.
        val handler = HandshakePacketHandler(repo, db)
        assertTrue(handler.handleAnnounceDiscoverable(announcementWithLink("https://bob.example/give", legacyS3 = false)))
        assertNull(db.peerDao().getPeerByPublicKey(bob.publicKeyB64)!!.fundMeLink)
        assertTrue(handler.handleAnnounceDiscoverable(announcementWithLink("https://mallory.example/pay", legacyS3 = true)))
        assertNull(db.peerDao().getPeerByPublicKey(bob.publicKeyB64)!!.fundMeLink)
    }

    @Test
    fun e_existingLinkIsNotChangedByALegacyAnnouncement() = runBlocking<Unit> {
        // A current lastSeenAt: with 0 the presence heartbeat archives the row as an idle stranger first.
        db.peerDao().insertPeer(row(lastSeenAt = System.currentTimeMillis()).copy(fundMeLink = "https://bob.example/from-a-card"))
        assertTrue(HandshakePacketHandler(repo, db).handleAnnounceDiscoverable(announcementWithLink("https://mallory.example/pay", legacyS3 = false)))
        assertEquals("https://bob.example/from-a-card", db.peerDao().getPeerByPublicKey(bob.publicKeyB64)!!.fundMeLink)
    }
}
