// FILE: app/src/test/java/com/noslop/app/mesh/DiscoveryStateTest.kt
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
import kotlinx.coroutines.flow.first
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
 * NOSLOP_DISCOVERY_STATE_V1 (schema v20): subscriptions, followers and per-creator prefs.
 *  A. a FOLLOW records a follower only when it names one of our identities, and never touches the
 *     sender's peers.isFollowing (which a stranger could use to make its row undeletable);
 *  B. our own Follow button writes a subscription;
 *  C. a trusted creator's card is shared with new contacts only with the per-creator opt-in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiscoveryStateTest {

    private lateinit var context: Context
    private lateinit var db: NoSlopDatabase
    private lateinit var repo: NoSlopRepository
    private val sent: MutableList<Pair<String, NetworkPacket>> = Collections.synchronizedList(mutableListOf())

    private val alice = CryptoService.generateIdentity("alice") // local user
    private val bob = CryptoService.generateIdentity("bob") // a creator
    private val carol = CryptoService.generateIdentity("carol") // a new contact
    private val mallory = CryptoService.generateIdentity("mallory")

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
    }

    @After
    fun tearDown() {
        repo.stopPresenceHeartbeat()
        MeshTransport.sendInterceptorForTesting = null
        GossipService.resetForTesting()
        EnvelopeAuth.resetForTesting()
        db.close()
    }

    private fun follow(from: CryptoService.IdentityKeys, followed: String, action: String = "follow"): NetworkPacket {
        val ts = System.currentTimeMillis()
        val sig = CryptoService.sign(CryptoService.encodeForSigning(followed, from.publicKeyB64, ts.toString()), from.privateKeyB64)
        return NetworkPacket(
            id = UUID.randomUUID().toString(), hops = 1, senderId = from.publicKeyB64, type = "FOLLOW",
            payload = Json.gson.toJsonTree(FollowPayload(followed, from.publicKeyB64, ts, sig, action))
        )
    }

    private fun peerRow(keys: CryptoService.IdentityKeys, trusted: Boolean = false, creator: Boolean = false, discoverable: Boolean = false) = Peer(
        publicKeyB64 = keys.publicKeyB64, handle = keys.publicKeyB64.take(6), tripcode = "t", onionAddress = keys.onionAddress,
        isTrusted = trusted, relationship = if (trusted) PeerRelationship.ACCEPTED else PeerRelationship.NONE,
        isCreator = creator, isDiscoverable = discoverable,
    )

    // ---------------------------------------------------------------- A. FOLLOW

    @Test
    fun a_followNamingUs_recordsAFollower_andLeavesTheSendersRowAlone() = runBlocking<Unit> {
        db.peerDao().insertPeer(peerRow(mallory))
        val handler = HandshakePacketHandler(repo, db)
        assertTrue(handler.handleFollow(follow(mallory, alice.publicKeyB64)))
        assertFalse("a FOLLOW must not mark the sender as followed by us", db.peerDao().getPeerByPublicKey(mallory.publicKeyB64)!!.isFollowing)
        assertEquals(0, db.discoveryDao().isSubscribed(mallory.publicKeyB64))
        val followers = db.discoveryDao().followersOf(alice.publicKeyB64).first()
        assertEquals(listOf(mallory.publicKeyB64), followers.map { it.followerPub })

        assertTrue(handler.handleFollow(follow(mallory, alice.publicKeyB64, action = "unfollow")))
        assertTrue(db.discoveryDao().followersOf(alice.publicKeyB64).first().isEmpty())
    }

    @Test
    fun a_followNamingSomeoneElse_isRefused() = runBlocking<Unit> {
        assertFalse(HandshakePacketHandler(repo, db).handleFollow(follow(mallory, bob.publicKeyB64)))
        assertTrue(db.discoveryDao().followersOf(bob.publicKeyB64).first().isEmpty())
    }

    // ---------------------------------------------------------------- B. subscriptions

    @Test
    fun b_followButtonWritesAndRemovesASubscription() = runBlocking<Unit> {
        db.peerDao().insertPeer(peerRow(bob, creator = true))
        repo.toggleFollowPeer(bob.publicKeyB64, true)
        assertEquals(1, db.discoveryDao().isSubscribed(bob.publicKeyB64))
        assertTrue(db.peerDao().getPeerByPublicKey(bob.publicKeyB64)!!.isFollowing)
        repo.toggleFollowPeer(bob.publicKeyB64, false)
        assertEquals(0, db.discoveryDao().isSubscribed(bob.publicKeyB64))
        assertFalse(db.peerDao().getPeerByPublicKey(bob.publicKeyB64)!!.isFollowing)
    }

    // ---------------------------------------------------------------- C. sharing trusted creators

    /** Bob's own announcement, accepted through the handler so the cache holds exactly what arrived. */
    private suspend fun cacheBobsAnnouncement() {
        val ts = System.currentTimeMillis()
        val signed = "${bob.publicKeyB64}:bobby:${bob.onionAddress}:${bob.encPublicKeyB64}:true::::$ts"
        val sig = CryptoService.sign(signed, bob.privateKeyB64)
        val packet = EnvelopeAuth.sign(
            NetworkPacket(
                id = UUID.randomUUID().toString(), hops = 4, senderId = bob.publicKeyB64, type = "ANNOUNCE_DISCOVERABLE",
                payload = Json.gson.toJsonTree(AnnounceDiscoverablePayload(bob.publicKeyB64, "bobby", bob.onionAddress, bob.encPublicKeyB64, isCreator = true, timestamp = ts, signature = sig)),
                signature = sig
            ),
            bob
        )
        assertTrue(HandshakePacketHandler(repo, db).handleAnnounceDiscoverable(packet))
    }

    private suspend fun sharedWithCarol(): List<NetworkPacket> {
        sent.clear()
        repo.shareDiscoverableNodesWith(peerRow(carol, trusted = true))
        delay(500) // dispatchPacket sends on the repository scope
        return synchronized(sent) { sent.filter { it.first == carol.onionAddress && it.second.type == "ANNOUNCE_DISCOVERABLE" }.map { it.second } }
    }

    @Test
    fun c_untrustedDiscoverableCreator_isShared() = runBlocking<Unit> {
        cacheBobsAnnouncement()
        assertEquals(1, sharedWithCarol().size)
    }

    @Test
    fun c_trustedCreator_isSharedOnlyWithTheOptIn() = runBlocking<Unit> {
        cacheBobsAnnouncement()
        db.peerDao().insertPeer(db.peerDao().getPeerByPublicKey(bob.publicKeyB64)!!.copy(isTrusted = true, relationship = PeerRelationship.ACCEPTED))
        assertTrue("default: a trusted creator is not passed on", sharedWithCarol().isEmpty())

        repo.setCreatorShareOnward(bob.publicKeyB64, true)
        val shared = sharedWithCarol()
        assertEquals(1, shared.size)
        assertEquals(EnvelopeAuth.Verdict.VALID, EnvelopeAuth.verify(NetworkPacket.fromJson(shared.single().toJson())))

        repo.setCreatorShareOnward(bob.publicKeyB64, false)
        assertTrue(sharedWithCarol().isEmpty())
    }

    @Test
    fun c_prefsDefaultToOff() = runBlocking<Unit> {
        assertNull(db.discoveryDao().getPrefs(bob.publicKeyB64))
        repo.setCreatorShareOnward(bob.publicKeyB64, true)
        val prefs = db.discoveryDao().getPrefs(bob.publicKeyB64)
        assertNotNull(prefs)
        assertFalse("mirroring stays off unless chosen separately", prefs!!.mirrorOptIn)
    }
}
