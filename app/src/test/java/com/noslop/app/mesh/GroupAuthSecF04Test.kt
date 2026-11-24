// FILE: app/src/test/java/com/noslop/app/mesh/GroupAuthSecF04Test.kt
package com.noslop.app.mesh

import android.content.Context
import androidx.room.Room
import com.noslop.app.crypto.CryptoService
import com.noslop.app.data.AppSetting
import com.noslop.app.data.ChatMessage
import com.noslop.app.data.GroupChat
import com.noslop.app.data.NoSlopDatabase
import com.noslop.app.data.NoSlopRepository
import com.noslop.app.util.Json
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Security sweep 2026-11-23, findings F-04 and F-24b, against the real handlers and an in-memory Room
 * database (nothing under test is mocked). Upstream already signs every field of GROUP_INVITE /
 * GROUP_UPDATE / GROUP_SYNC and checks an existing group's sync against its stored members; these cover
 * what was still open:
 *  - `NOSLOP_SEC_F04_V1`: a GROUP_SYNC for a group we only hold a pending invite for was checked against
 *    the admin key named inside the same payload, so anyone who knew the group id could feed us a member
 *    directory; a non-admin member could rewrite other members' display names.
 *  - `NOSLOP_SEC_F24_V1`: a group DELETE_MESSAGE did not check that the message is in the named group.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GroupAuthSecF04Test {

    private lateinit var context: Context
    private lateinit var db: NoSlopDatabase
    private lateinit var repo: NoSlopRepository
    private lateinit var handshake: HandshakePacketHandler
    private lateinit var dm: DmPacketHandler

    private val alice = CryptoService.generateIdentity("alice")     // this device
    private val bob = CryptoService.generateIdentity("bob")         // a member
    private val dave = CryptoService.generateIdentity("dave")       // the admin
    private val mallory = CryptoService.generateIdentity("mallory")
    private val eve = CryptoService.generateIdentity("eve")         // a key we hold no peer row for

    private val groupId = UUID.randomUUID().toString()
    private val t0 = System.currentTimeMillis() - 60_000L

    @Before
    fun setup() = runBlocking<Unit> {
        GossipService.resetForTesting()
        MeshTransport.sendInterceptorForTesting = { _, _ -> true }
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, NoSlopDatabase::class.java).allowMainThreadQueries().build()
        repo = NoSlopRepository(context, db)
        repo.saveLocalIdentity("alice", alice, "mnemonic test word cloud phrase")
        handshake = HandshakePacketHandler(repo, db)
        dm = DmPacketHandler(repo, db)
    }

    @After
    fun tearDown() {
        repo.stopPresenceHeartbeat()
        MeshTransport.sendInterceptorForTesting = null
        GossipService.resetForTesting()
        db.close()
    }

    private fun group(
        admin: String, members: List<String>, id: String = groupId, handles: Map<String, String> = emptyMap(),
        allowMemberInvites: Boolean = true
    ) = GroupChat(
        groupId = id, title = "Group", adminPublicKeyB64 = admin,
        membersJson = Json.gson.toJson(members), createdAt = t0,
        allowMemberInvites = allowMemberInvites, allowMemberSelfRemove = true,
        memberHandlesJson = Json.gson.toJson(handles), revision = t0
    )

    private fun syncPacket(
        signer: CryptoService.IdentityKeys, state: GroupChat, timestamp: Long,
        details: Map<String, GroupMemberInfo>? = null
    ): NetworkPacket {
        val json = Json.gson.toJson(state)
        val sig = CryptoService.sign(
            canonicalGroupSyncPayload(state.groupId, json, timestamp, canonicalMemberDetailsString(details)),
            signer.privateKeyB64
        )
        return NetworkPacket(
            id = UUID.randomUUID().toString(), hops = 1, senderId = signer.publicKeyB64, targetUserId = alice.publicKeyB64,
            type = "GROUP_SYNC",
            payload = Json.gson.toJsonTree(GroupSyncPayload(groupChatJson = json, memberDetails = details, timestamp = timestamp, signature = sig))
        )
    }

    private suspend fun storePendingInvite(admin: String, members: List<String>) {
        val invite = GroupInvitePayload(
            groupId = groupId, title = "Group", adminPublicKeyB64 = admin, members = members,
            timestamp = t0, signature = "checked-when-the-invite-arrived"
        )
        db.appSettingDao().insertSetting(AppSetting("pending_group_invite_$groupId", Json.gson.toJson(invite)))
    }

    private suspend fun storedHandles(): Map<String, String> = db.groupChatDao().getGroupChatById(groupId)!!.getMemberHandles()

    // ------------------------------------------------------------------ F-04: GROUP_SYNC before the invite is accepted

    @Test
    fun syncForAPendingInvite_signedByAStrangerNamingItselfAdmin_isRejected() = runBlocking<Unit> {
        storePendingInvite(dave.publicKeyB64, listOf(dave.publicKeyB64, alice.publicKeyB64, bob.publicKeyB64))

        // Mallory knows the group id, names herself admin in the record and signs it with her own key.
        val forged = group(mallory.publicKeyB64, listOf(mallory.publicKeyB64, alice.publicKeyB64))
        val poison = mapOf(eve.publicKeyB64 to GroupMemberInfo("Eve", mallory.encPublicKeyB64, mallory.onionAddress))
        assertFalse(handshake.handleGroupSync(syncPacket(mallory, forged, System.currentTimeMillis(), poison)))

        assertNull("no address or key was learned from the forged directory", db.peerDao().getPeerByPublicKey(eve.publicKeyB64))
        assertNull(db.groupChatDao().getGroupChatById(groupId))
    }

    @Test
    fun syncForAPendingInvite_signedByAStrangerOverTheRealAdminsRecord_isRejected() = runBlocking<Unit> {
        storePendingInvite(dave.publicKeyB64, listOf(dave.publicKeyB64, alice.publicKeyB64, bob.publicKeyB64))

        val realRecord = group(dave.publicKeyB64, listOf(dave.publicKeyB64, alice.publicKeyB64, bob.publicKeyB64))
        val poison = mapOf(eve.publicKeyB64 to GroupMemberInfo("Eve", mallory.encPublicKeyB64, mallory.onionAddress))
        assertFalse(handshake.handleGroupSync(syncPacket(mallory, realRecord, System.currentTimeMillis(), poison)))
        assertNull(db.peerDao().getPeerByPublicKey(eve.publicKeyB64))
    }

    @Test
    fun syncForAPendingInvite_signedByTheInvitesAdminOrAMember_stillFillsTheDirectory() = runBlocking<Unit> {
        storePendingInvite(dave.publicKeyB64, listOf(dave.publicKeyB64, alice.publicKeyB64, bob.publicKeyB64))
        val record = group(dave.publicKeyB64, listOf(dave.publicKeyB64, alice.publicKeyB64, bob.publicKeyB64))

        val fromAdmin = mapOf(bob.publicKeyB64 to GroupMemberInfo("Bob", bob.encPublicKeyB64, bob.onionAddress))
        assertTrue(handshake.handleGroupSync(syncPacket(dave, record, System.currentTimeMillis(), fromAdmin)))
        assertEquals(bob.encPublicKeyB64, db.peerDao().getPeerByPublicKey(bob.publicKeyB64)?.encPublicKeyB64)

        val fromMember = mapOf(dave.publicKeyB64 to GroupMemberInfo("Dave", dave.encPublicKeyB64, dave.onionAddress))
        assertTrue(handshake.handleGroupSync(syncPacket(bob, record, System.currentTimeMillis(), fromMember)))
        assertEquals(dave.encPublicKeyB64, db.peerDao().getPeerByPublicKey(dave.publicKeyB64)?.encPublicKeyB64)

        assertNull("a sync never accepts the invite for the user", db.groupChatDao().getGroupChatById(groupId))
    }

    @Test
    fun syncForAnExistingGroup_cannotReplaceTheAdmin() = runBlocking<Unit> {
        db.groupChatDao().insertGroupChat(group(dave.publicKeyB64, listOf(dave.publicKeyB64, alice.publicKeyB64, bob.publicKeyB64)))

        // The takeover from the finding: a later record naming the sender as admin, signed by the sender.
        val takeover = group(mallory.publicKeyB64, listOf(mallory.publicKeyB64, alice.publicKeyB64)).copy(createdAt = t0 + 10)
        assertFalse(handshake.handleGroupSync(syncPacket(mallory, takeover, System.currentTimeMillis())))
        // A current member cannot do it either: a member's sync never changes the admin key.
        val byMember = group(bob.publicKeyB64, listOf(bob.publicKeyB64, alice.publicKeyB64))
        handshake.handleGroupSync(syncPacket(bob, byMember, System.currentTimeMillis()))

        assertEquals(dave.publicKeyB64, db.groupChatDao().getGroupChatById(groupId)!!.adminPublicKeyB64)
    }

    // ------------------------------------------------------------------ F-04: member display names

    @Test
    fun memberHandles_aMemberMayNameItselfAndUnnamedKeys_onlyTheAdminMayRenameOthers() {
        val existing = mapOf(dave.publicKeyB64 to "Dave", alice.publicKeyB64 to "Alice")
        val incoming = mapOf(dave.publicKeyB64 to "Not Dave", bob.publicKeyB64 to "Bobby", eve.publicKeyB64 to "Eve")

        val byMember = mergeGroupMemberHandles(existing, incoming, signer = bob.publicKeyB64, signerIsAdmin = false)
        assertEquals("Dave", byMember[dave.publicKeyB64])
        assertEquals("Bobby", byMember[bob.publicKeyB64])
        assertEquals("Eve", byMember[eve.publicKeyB64])
        assertEquals("Alice", byMember[alice.publicKeyB64])

        val byAdmin = mergeGroupMemberHandles(existing, incoming, signer = dave.publicKeyB64, signerIsAdmin = true)
        assertEquals("Not Dave", byAdmin[dave.publicKeyB64])

        assertEquals(existing, mergeGroupMemberHandles(existing, null, signer = bob.publicKeyB64, signerIsAdmin = false))
    }

    @Test
    fun memberSync_cannotRenameAnotherMember() = runBlocking<Unit> {
        val members = listOf(dave.publicKeyB64, alice.publicKeyB64, bob.publicKeyB64)
        db.groupChatDao().insertGroupChat(group(dave.publicKeyB64, members, handles = mapOf(dave.publicKeyB64 to "Dave")))

        val spoof = group(dave.publicKeyB64, members, handles = mapOf(dave.publicKeyB64 to "Mallory's friend", bob.publicKeyB64 to "Bob"))
        assertTrue(handshake.handleGroupSync(syncPacket(bob, spoof, System.currentTimeMillis())))

        assertEquals("Dave", storedHandles()[dave.publicKeyB64])
        assertEquals("Bob", storedHandles()[bob.publicKeyB64])
    }

    @Test
    fun memberUpdate_cannotRenameAnotherMember_butTheAdminCan() = runBlocking<Unit> {
        val members = listOf(dave.publicKeyB64, alice.publicKeyB64, bob.publicKeyB64)
        db.groupChatDao().insertGroupChat(group(dave.publicKeyB64, members, handles = mapOf(dave.publicKeyB64 to "Dave")))

        fun update(signer: CryptoService.IdentityKeys, handles: Map<String, String>, ts: Long): NetworkPacket {
            val sig = CryptoService.sign(
                canonicalGroupUpdatePayload(
                    groupId, null, signer.publicKeyB64, ts, "", "", encodeOptBanned(null), null, null, null, null,
                    canonicalMemberDetailsString(null), canonicalMemberHandlesString(handles)
                ),
                signer.privateKeyB64
            )
            return NetworkPacket(
                id = UUID.randomUUID().toString(), hops = 3, senderId = signer.publicKeyB64, type = "GROUP_UPDATE",
                payload = Json.gson.toJsonTree(GroupUpdatePayload(groupId = groupId, memberHandles = handles, timestamp = ts, signature = sig))
            )
        }

        val now = System.currentTimeMillis()
        assertTrue(handshake.handleGroupUpdate(update(bob, mapOf(dave.publicKeyB64 to "Spoofed", bob.publicKeyB64 to "Bob"), now)))
        assertEquals("Dave", storedHandles()[dave.publicKeyB64])
        assertEquals("Bob", storedHandles()[bob.publicKeyB64])

        assertTrue(handshake.handleGroupUpdate(update(dave, mapOf(dave.publicKeyB64 to "David"), now + 1)))
        assertEquals("David", storedHandles()[dave.publicKeyB64])
    }

    // ------------------------------------------------------------------ F-24b: group DELETE_MESSAGE

    private fun deletePacket(author: CryptoService.IdentityKeys, messageId: String, gid: String?): NetworkPacket {
        val ts = System.currentTimeMillis()
        val sig = CryptoService.sign("$messageId|${author.publicKeyB64}|$ts", author.privateKeyB64)
        return NetworkPacket(
            id = UUID.randomUUID().toString(), hops = 3, senderId = author.publicKeyB64, signature = sig, type = "DELETE_MESSAGE",
            payload = Json.gson.toJsonTree(DeleteMessagePayload(messageId = messageId, authorId = author.publicKeyB64, timestamp = ts, signature = sig, groupId = gid))
        )
    }

    private fun message(id: String, thread: String, sender: String) =
        ChatMessage(id = id, chatWithPeerPub = thread, senderPub = sender, ciphertext = "c", nonce = "n")

    @Test
    fun groupAdmin_cannotDeleteAMessageOutsideItsGroup() = runBlocking<Unit> {
        // Mallory administers a group we are in. Bob's 1:1 thread and Dave's group are none of her business.
        val malloryGroup = UUID.randomUUID().toString()
        db.groupChatDao().insertGroupChat(group(mallory.publicKeyB64, listOf(mallory.publicKeyB64, alice.publicKeyB64), id = malloryGroup))
        db.groupChatDao().insertGroupChat(group(dave.publicKeyB64, listOf(dave.publicKeyB64, alice.publicKeyB64, bob.publicKeyB64)))
        db.messageDao().insertMessageRow(message("dm-1", bob.publicKeyB64, bob.publicKeyB64))
        db.messageDao().insertMessageRow(message("other-group-1", groupId, bob.publicKeyB64))
        db.messageDao().insertMessageRow(message("own-group-1", malloryGroup, alice.publicKeyB64))

        assertFalse(dm.handleDeleteMessage(deletePacket(mallory, "dm-1", malloryGroup)))
        assertFalse(dm.handleDeleteMessage(deletePacket(mallory, "other-group-1", malloryGroup)))
        assertNotNull(db.messageDao().getMessageById("dm-1"))
        assertNotNull(db.messageDao().getMessageById("other-group-1"))

        // Inside her own group the admin delete still works, and so does an author deleting their own message.
        assertTrue(dm.handleDeleteMessage(deletePacket(mallory, "own-group-1", malloryGroup)))
        assertNull(db.messageDao().getMessageById("own-group-1"))
        assertTrue(dm.handleDeleteMessage(deletePacket(bob, "other-group-1", groupId)))
        assertNull(db.messageDao().getMessageById("other-group-1"))
    }
}
