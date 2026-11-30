// FILE: app/src/main/java/com/noslop/app/data/MeshSocialRepository.kt
package com.noslop.app.data

import com.noslop.app.crypto.CryptoService
import com.noslop.app.debug.Logger
import com.noslop.app.mesh.DiscoveryPolicy
import com.noslop.app.mesh.MeshTransport
import com.noslop.app.util.Constants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * The social/mesh heart of NoSlop: composing, signing, locally persisting, and broadcasting every
 * user action onto the encrypted mesh — posts, comments, reactions/votes, direct messages, peer
 * connection handshakes, identity/exit announcements — plus the periodic presence heartbeat.
 *
 * Architecture (Phase 0, Stage 0.3 — final repository extracted from the NoSlopRepository god-object):
 * - Decoupled from identity/profile storage: [getLocalIdentity], [getLocalHandle] and [getUserProfile]
 *   are injected as suspend accessors, so this class needs no reference to IdentityRepository or
 *   PreferencesRepository. The facade's identity-lifecycle methods (logout, updateLocalHandle,
 *   saveLocalIdentity, unlock) call into this repo to trigger the matching broadcasts / presence loop.
 * - Shares the facade's [repositoryScope] so fire-and-forget sends and the presence loop keep identical
 *   cancellation semantics. Outbound sends go through [meshTransport]; gossip via the GossipService object.
 * - Owns [incomingRequestFlow] (pending inbound connection requests), re-exposed by the facade.
 *
 * Behavior is a verbatim move from the original repository — no logic changes (ADR-004).
 */
class MeshSocialRepository(
    private val db: NoSlopDatabase,
    private val meshTransport: MeshTransport,
    private val repositoryScope: CoroutineScope,
    private val getLocalIdentity: suspend () -> CryptoService.IdentityKeys?,
    private val getBurnableIdentity: suspend () -> CryptoService.IdentityKeys? = { null },
    private val getLocalHandle: suspend () -> String,
    private val getUserProfile: suspend () -> UserProfile,
    private val getMeshFilterSettings: suspend () -> com.noslop.app.data.MeshFilterSettings = { com.noslop.app.data.MeshFilterSettings() },
    /** D04: picks the identity and profile for each outgoing packet (NoSlopRepository passes its own). */
    private val identityRouter: IdentityRouter = IdentityRouter(
        db, getLocalIdentity, getBurnableIdentity, getLocalHandle, getUserProfile, getCreatorProfile = { UserProfile() }
    )
) {
    private val TAG = "REPOSITORY"

    private val postDao = db.postDao()

    /**
     * NOSLOP_DELETION_BUDGET_V1
     *
     * How many times a single deletion is re-announced before going quiet. The
     * post stays orphaned either way — this only stops the shouting. The budget
     * refills whenever a peer that was offline reconnects (see
     * HandshakePacketHandler), which is what makes deletions still reach
     * someone who was away.
     */
    private val MAX_DELETION_BROADCASTS = 5

    /** Deletions announced per heartbeat cycle. Each is paced 2s apart. */
    private val MAX_DELETIONS_PER_CYCLE = 5
    private val peerDao = db.peerDao()
    private val messageDao = db.messageDao()
    private val commentDao = db.commentDao()
    private val reactionDao = db.reactionDao()
    private val chatReactionDao = db.chatReactionDao()
    private val commentReactionDao = db.commentReactionDao()
    private val voteDao = db.voteDao()
    private val commentVoteDao = db.commentVoteDao()
    // P1-B: own add/remove keep the engagement tombstones in step (see EngagementOrdering).
    private val engagementOrdering = EngagementOrdering(db.appSettingDao())

    /**
     * Which of our identities a peer knows us by ([IdentityRouter.forPeer]). The bound contact identity
     * wins; before the user has accepted, the identity the peer addressed (requested_identity_*) is used
     * so a reply to someone who contacted our burnable identity never comes from the personal one.
     *
     * D04: null when the peer knows us as a creator and the creator identity is gone. Callers used to
     * fall back to the personal identity then, which handed that peer the personal key.
     */
    private suspend fun getIdentityForPeer(peerPubKey: String): CryptoService.IdentityKeys? =
        identityRouter.forPeer(peerPubKey)?.keys

    // Persistent DM outbox: queued packets waiting for peer connection
    private val pendingOutboxMessages = java.util.concurrent.ConcurrentHashMap<String, MutableList<com.noslop.app.mesh.NetworkPacket>>()
    private val inFlightFlushes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val packetRetryAttempts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val packetLastAttemptTime = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var outboxWorkerJob: kotlinx.coroutines.Job? = null

    /**
     * R3 (register R8 / review D05): per outbox entry (keyed by packet id), when it was queued and how
     * many times it was delivered to the peer without a DM_ACK coming back. Persisted next to the
     * outbox ("pending_dm_outbox_meta") so the limits survive restarts. Before this, an unanswered
     * entry was re-sent forever, across restarts.
     */
    internal data class OutboxEntryMeta(val enqueuedAt: Long, val unackedDeliveries: Int = 0)
    private val outboxMeta = java.util.concurrent.ConcurrentHashMap<String, OutboxEntryMeta>()
    private val outboxSaveMutex = kotlinx.coroutines.sync.Mutex()
    /** Time source for outbox ageing; replaced only by tests. */
    internal var outboxClock: () -> Long = { System.currentTimeMillis() }

    companion object {
        /** NOSLOP_CREATOR_CARD_V1: the heartbeat resends an unchanged card at most this often. */
        const val CREATOR_CARD_RESEND_MS = 6 * 60 * 60 * 1000L

        /**
         * D10b fix 2: whether the inactive-discoverable clean-up may delete this row: only a node we
         * merely saw announce itself. A pending request (either way) or a followed creator stays; the
         * clean-up used to delete those too, and the pending request with them.
         */
        internal fun isDisposableDiscoverableRow(peer: Peer, subscribed: Boolean = peer.isFollowing): Boolean =
            DiscoveryPolicy.isDisposableDiscoveryRow(peer, subscribed)

        /**
         * D10c: in creator mode the identity a post is signed by follows its privacy, as when it is
         * written ([composeAndBroadcastPost]): public posts are the creator identity's, friends-only
         * posts the personal identity's. An edit that crosses that line moves the post to the other
         * identity ([moveMeshPostToOtherIdentity]). Null when nothing moves: creator mode off, no
         * creator identity, or a post that is not ours.
         *
         * Before D10c a friends-only post edited to public stayed the personal identity's, and D04
         * keeps personal posts from creator contacts, so the creator's followers never got it.
         */
        internal fun identityMoveFor(
            authorPub: String,
            newPrivacy: String,
            isCreatorMode: Boolean,
            personalPub: String?,
            creatorPub: String?
        ): IdentityMove? {
            if (!isCreatorMode || personalPub.isNullOrBlank() || creatorPub.isNullOrBlank()) return null
            return when {
                authorPub == personalPub && newPrivacy != "friends" -> IdentityMove.TO_CREATOR
                authorPub == creatorPub && newPrivacy == "friends" -> IdentityMove.TO_PERSONAL
                else -> null
            }
        }

        /** D10c: "<creator key>|<name>" last sent to the creator identity's contacts (announceCreatorPresence). */
        internal const val CREATOR_NAME_SENT_KEY = "creator_identity_name_sent"

        /** An entry not delivered (or, for a DM, not acknowledged) within 7 days is given up. */
        internal const val OUTBOX_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        /** A DM delivered this many times with no DM_ACK is given up (the peer never acknowledges). */
        internal const val OUTBOX_MAX_UNACKED_DELIVERIES = 50
        /** Event-triggered flushes (peer seen, chat opened) ignore the backoff but not this spacing. */
        internal const val OUTBOX_EVENT_MIN_INTERVAL_MS = 15_000L
        /** chat_messages.deliveryStatus of a DM the outbox gave up on; the chat offers a retry. */
        const val DELIVERY_FAILED = "FAILED"

        /** {packetId: [enqueuedAt, unackedDeliveries]} — plain JSON, no reflection, so R8 cannot break it. */
        internal fun encodeOutboxMeta(meta: Map<String, OutboxEntryMeta>): String {
            val obj = com.google.gson.JsonObject()
            meta.forEach { (id, m) ->
                obj.add(id, com.google.gson.JsonArray().apply { add(m.enqueuedAt); add(m.unackedDeliveries) })
            }
            return obj.toString()
        }

        internal fun decodeOutboxMeta(json: String?): Map<String, OutboxEntryMeta> {
            if (json.isNullOrBlank()) return emptyMap()
            val out = mutableMapOf<String, OutboxEntryMeta>()
            val obj = com.google.gson.JsonParser.parseString(json).asJsonObject
            for ((id, el) in obj.entrySet()) {
                val arr = el.asJsonArray
                if (arr.size() >= 2) out[id] = OutboxEntryMeta(arr[0].asLong, arr[1].asInt)
            }
            return out
        }

        /** The outbox bookkeeping key of a packet: its id (a DM's id is its message id). */
        internal fun outboxKey(packet: com.noslop.app.mesh.NetworkPacket): String =
            packet.id ?: (try { packet.getMessagePayload()?.id } catch (_: Exception) { null }) ?: ""

        /** Only a 1:1 MESSAGE is acknowledged (DM_ACK). Group fan-out legs are never acknowledged. */
        internal fun awaitsDmAck(packet: com.noslop.app.mesh.NetworkPacket): Boolean =
            packet.type == "MESSAGE" && (try { packet.getMessagePayload()?.groupId } catch (_: Exception) { null }).isNullOrBlank()
    }

    init {
        loadPersistedOutbox()
        startOutboxWorker()
    }

    private fun loadPersistedOutbox() {
        repositoryScope.launch(Dispatchers.IO) {
            try {
                val json = db.appSettingDao().getSetting("pending_dm_outbox")
                if (!json.isNullOrBlank()) {
                    val jsonObj = com.google.gson.JsonParser.parseString(json).asJsonObject
                    val gson = com.noslop.app.util.Json.gson
                    jsonObj.entrySet().forEach { (peerPub, element) ->
                        if (element.isJsonArray) {
                            val list = mutableListOf<com.noslop.app.mesh.NetworkPacket>()
                            for (item in element.asJsonArray) {
                                try {
                                    val pkt = gson.fromJson(item, com.noslop.app.mesh.NetworkPacket::class.java)
                                    if (pkt != null) list.add(pkt)
                                } catch (e: Exception) {
                                    Logger.warn(TAG, "Dropped an unreadable outbox entry: ${e.message}")
                                }
                            }
                            if (list.isNotEmpty()) {
                                pendingOutboxMessages[peerPub] = java.util.Collections.synchronizedList(list)
                            }
                        }
                    }
                    val total = pendingOutboxMessages.values.sumOf { it.size }
                    Logger.info(TAG, "Restored $total pending DM(s) from persistent outbox")
                }
                // R3: restore the entry ages / unacknowledged delivery counts. Stored as
                // {packetId: [enqueuedAt, unackedDeliveries]} (plain JSON, no reflection, R8-safe).
                // Entries queued by an older build have no record and start their clock now.
                try {
                    outboxMeta.putAll(decodeOutboxMeta(db.appSettingDao().getSetting("pending_dm_outbox_meta")))
                } catch (e: Exception) {
                    Logger.warn(TAG, "Ignoring unreadable outbox metadata: ${e.message}")
                }
                val now = outboxClock()
                pendingOutboxMessages.values.forEach { list ->
                    synchronized(list) { list.forEach { outboxMeta.putIfAbsent(outboxKey(it), OutboxEntryMeta(now)) } }
                }
            } catch (e: Exception) {
                Logger.error(TAG, "Failed to load persisted outbox: ${e.message}")
            }
        }
    }

    private fun savePersistedOutbox() {
        repositoryScope.launch(Dispatchers.IO) { persistOutboxNow() }
    }

    /**
     * Writes the outbox and its metadata. R3: the snapshot is taken under a lock, so concurrent saves
     * can no longer land out of order and leave an older outbox on disk than in memory.
     */
    internal suspend fun persistOutboxNow() {
        try {
            outboxSaveMutex.lock()
            try {
                val copy = mutableMapOf<String, List<com.noslop.app.mesh.NetworkPacket>>()
                pendingOutboxMessages.forEach { (peerPub, list) ->
                    val snapshot = synchronized(list) { list.toList() }
                    if (snapshot.isNotEmpty()) {
                        copy[peerPub] = snapshot
                    }
                }
                val liveIds = copy.values.flatten().map { outboxKey(it) }.toSet()
                outboxMeta.keys.retainAll(liveIds)
                val json = com.noslop.app.util.Json.gson.toJson(copy)
                db.appSettingDao().insertSetting(AppSetting("pending_dm_outbox", json))
                db.appSettingDao().insertSetting(AppSetting("pending_dm_outbox_meta", encodeOutboxMeta(outboxMeta.toMap())))
            } finally {
                outboxSaveMutex.unlock()
            }
        } catch (e: Exception) {
            Logger.error(TAG, "Failed to save outbox: ${e.message}")
        }
    }

    /** Test/diagnostic view of what is queued for a peer. */
    internal fun pendingOutboxFor(recipientPub: String): List<com.noslop.app.mesh.NetworkPacket> =
        pendingOutboxMessages[recipientPub]?.let { synchronized(it) { it.toList() } } ?: emptyList()

    internal fun outboxMetaFor(packetId: String): OutboxEntryMeta? = outboxMeta[packetId]

    /** Counts one delivery of a 1:1 DM that has not been acknowledged yet (see [expireOutbox]). */
    internal fun recordUnackedDelivery(packetId: String) {
        outboxMeta.computeIfPresent(packetId) { _, m -> m.copy(unackedDeliveries = m.unackedDeliveries + 1) }
    }

    /**
     * R3: gives up on entries older than [OUTBOX_MAX_AGE_MS], and on DMs delivered
     * [OUTBOX_MAX_UNACKED_DELIVERIES] times without an ACK. A DM given up on is marked
     * [DELIVERY_FAILED] (unless an ACK already marked it DELIVERED); the chat offers "retry".
     * Returns the number of entries removed.
     */
    internal suspend fun expireOutbox(): Int {
        val now = outboxClock()
        val expired = mutableListOf<com.noslop.app.mesh.NetworkPacket>()
        pendingOutboxMessages.values.forEach { list ->
            synchronized(list) {
                val iter = list.iterator()
                while (iter.hasNext()) {
                    val packet = iter.next()
                    val key = outboxKey(packet)
                    val meta = outboxMeta[key] ?: OutboxEntryMeta(now).also { m -> outboxMeta[key] = m }
                    val tooOld = now - meta.enqueuedAt > OUTBOX_MAX_AGE_MS
                    val neverAcked = awaitsDmAck(packet) && meta.unackedDeliveries >= OUTBOX_MAX_UNACKED_DELIVERIES
                    if (tooOld || neverAcked) {
                        iter.remove()
                        expired.add(packet)
                    }
                }
            }
        }
        if (expired.isEmpty()) return 0
        for (packet in expired) {
            val msgId = packet.getMessagePayload()?.id ?: outboxKey(packet)
            outboxMeta.remove(outboxKey(packet))
            packetRetryAttempts.remove(msgId)
            packetLastAttemptTime.remove(msgId)
            if (awaitsDmAck(packet)) {
                val current = messageDao.getMessageById(msgId)
                if (current != null && current.deliveryStatus != "DELIVERED") {
                    messageDao.updateDeliveryStatus(msgId, DELIVERY_FAILED)
                }
            }
            Logger.warn(TAG, "Outbox gave up on ${packet.type} ${packet.id} for ${packet.targetUserId?.take(12)}")
        }
        persistOutboxNow()
        return expired.size
    }

    /**
     * R3: re-sends a DM the outbox gave up on, byte-for-byte (same id, nonce and ciphertext), so the
     * receiver's de-duplication and ACK work exactly as for the first send. Only for our own 1:1 DMs.
     */
    suspend fun retryFailedDirectMessage(msgId: String): Boolean = withContext(Dispatchers.IO) {
        val (onion, packet) = requeueFailedDirectMessage(msgId) ?: return@withContext false
        dispatchPacket(onion, packet)
        true
    }

    /** The queueing half of [retryFailedDirectMessage]: returns the peer's onion and the re-queued packet. */
    internal suspend fun requeueFailedDirectMessage(msgId: String): Pair<String, com.noslop.app.mesh.NetworkPacket>? {
        val msg = messageDao.getMessageById(msgId) ?: return null
        if (msg.deliveryStatus != DELIVERY_FAILED) return null
        val main = getLocalIdentity() ?: return null
        val burnable = getBurnableIdentity()
        if (msg.senderPub != main.publicKeyB64 && msg.senderPub != burnable?.publicKeyB64) return null
        if (db.groupChatDao().getGroupChatById(msg.chatWithPeerPub) != null) return null
        val peer = peerDao.getPeerByPublicKey(msg.chatWithPeerPub) ?: return null
        val packet = com.noslop.app.mesh.NetworkPacket(
            id = msg.id,
            hops = 3,
            senderId = msg.senderPub,
            targetUserId = msg.chatWithPeerPub,
            type = "MESSAGE",
            payload = com.noslop.app.util.Json.gson.toJsonTree(
                com.noslop.app.mesh.EncryptedPayload(
                    id = msg.id, nonce = msg.nonce, ciphertext = msg.ciphertext, timestamp = msg.timestamp, v = 2
                )
            )
        )
        messageDao.updateDeliveryStatus(msgId, "SENDING")
        packetRetryAttempts.remove(msgId)
        packetLastAttemptTime.remove(msgId)
        outboxMeta.remove(outboxKey(packet))
        enqueuePendingDm(msg.chatWithPeerPub, packet)
        Logger.info(TAG, "Retrying DM $msgId to ${peer.handle} after the outbox gave up on it")
        return peer.onionAddress to packet
    }

    internal fun enqueuePendingDm(recipientPub: String, packet: com.noslop.app.mesh.NetworkPacket) {
        val list = pendingOutboxMessages.getOrPut(recipientPub) { 
            java.util.Collections.synchronizedList(mutableListOf()) 
        }
        synchronized(list) {
            if (list.none { it.id == packet.id }) {
                list.add(packet)
            }
        }
        outboxMeta.putIfAbsent(outboxKey(packet), OutboxEntryMeta(outboxClock()))
        savePersistedOutbox()
        Logger.info(TAG, "Enqueued message ${packet.id} for $recipientPub in persistent outbox (pending: ${list.size})")
    }

    /**
     * [force] marks an event-triggered flush (the peer was just seen, the chat was opened, Tor came
     * up). R3 (register R8): such a flush skips the exponential backoff (but still spaces attempts by
     * [OUTBOX_EVENT_MIN_INTERVAL_MS]); before, a DM that had backed off to 5 minutes waited them out
     * even though the peer had just announced itself. The periodic worker keeps the backoff.
     */
    fun flushOutboxForPeer(recipientPub: String, onionAddress: String, force: Boolean = false) {
        if (onionAddress.isBlank()) return
        val list = pendingOutboxMessages[recipientPub]
        val hasHandshake = list?.any { it.type == "CONNECTION_REQUEST" || it.type == "USER_HANDSHAKE" } == true
        if (!hasHandshake && com.noslop.app.mesh.GossipService.isPeerInCooldown(onionAddress)) {
            return
        }
        if (!inFlightFlushes.add(recipientPub)) return // Prevent racing flushes on the same peer

        // 1. Flush standard DM outbox
        if (list != null) {
            val toSend = synchronized(list) { list.toList() }
            if (toSend.isNotEmpty()) {
                repositoryScope.launch(Dispatchers.IO) {
                    try {
                        val now = System.currentTimeMillis()
                        Logger.info(TAG, "Flushing ${toSend.size} pending DM(s) to $onionAddress")
                        for (packet in toSend) {
                            val msgId = packet.getMessagePayload()?.id ?: packet.id ?: ""
                            val attempts = packetRetryAttempts.getOrDefault(msgId, 0)
                            val lastAttempt = packetLastAttemptTime.getOrDefault(msgId, 0L)
                            // C18: Exponential backoff retry: 10s * 2^attempts, capped at 5 minutes
                            val backoffMs = if (attempts <= 0) 0L else (10_000L * (1L shl (attempts - 1).coerceAtMost(5))).coerceAtMost(300_000L)
                            val waitMs = if (force) minOf(backoffMs, OUTBOX_EVENT_MIN_INTERVAL_MS) else backoffMs
                            if (attempts > 0 && now - lastAttempt < waitMs) {
                                continue
                            }

                            packetLastAttemptTime[msgId] = now
                            packetRetryAttempts[msgId] = attempts + 1

                            val success = meshTransport.sendPacket(onionAddress, Constants.MESH_PORT, packet)
                            if (success) {
                                // R3: only a 1:1 DM waits for its DM_ACK. Group fan-out legs (also type
                                // MESSAGE) are never acknowledged and were re-sent forever.
                                if (awaitsDmAck(packet)) {
                                    if (msgId.isNotBlank()) {
                                        val current = messageDao.getMessageById(msgId)
                                        if (current != null && current.deliveryStatus != "DELIVERED") {
                                            messageDao.updateDeliveryStatus(msgId, "SENT")
                                            meshTransport.repository.triggerDmSync()
                                        }
                                    }
                                    recordUnackedDelivery(outboxKey(packet))
                                    savePersistedOutbox()
                                    Logger.info(TAG, "Sent outbox DM $msgId to $onionAddress (awaiting ACK)")
                                } else {
                                    list.remove(packet)
                                    savePersistedOutbox()
                                    Logger.info(TAG, "Delivered outbox packet ${packet.id} to $onionAddress")
                                }
                            } else {
                                break
                            }
                        }
                    } finally {
                        inFlightFlushes.remove(recipientPub)
                    }
                }
            } else {
                inFlightFlushes.remove(recipientPub)
            }
        } else {
            inFlightFlushes.remove(recipientPub)
        }

        // 2. P0-1: Flush pending group messages for this peer
        repositoryScope.launch(Dispatchers.IO) {
            try {
                val pendingGroupMsgs = db.pendingGroupMessageDao().getPendingForMember(recipientPub)
                if (pendingGroupMsgs.isNotEmpty()) {
                    Logger.info(TAG, "Flushing ${pendingGroupMsgs.size} pending group message(s) to $onionAddress")
                    for (pending in pendingGroupMsgs) {
                        val packet = pendingGroupPacket(pending) ?: continue
                        val success = meshTransport.sendPacket(onionAddress, Constants.MESH_PORT, packet)
                        if (success) {
                            db.pendingGroupMessageDao().delete(pending.groupId, pending.memberPub, pending.msgId)
                            Logger.info(TAG, "Delivered pending group message ${pending.msgId} to $onionAddress")
                        } else {
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Logger.error(TAG, "Failed to flush pending group messages: ${e.message}")
            }
        }
    }

    /**
     * R3: the wire packet for a queued group message. It must name the identity that encrypted it:
     * the v2 AAD binds the sender key, and sendGroupMessage may send as the burnable identity. The
     * flush used to always send as the main identity (and as v1), so every queued message from a
     * burnable-identity member failed to decrypt at the recipient. The sender is the local echo's
     * senderPub; without the echo (deleted locally) the main identity is used as before.
     */
    internal suspend fun pendingGroupPacket(pending: PendingGroupMessage): com.noslop.app.mesh.NetworkPacket? {
        val main = getLocalIdentity() ?: return null
        val burnable = getBurnableIdentity()
        val echoSender = messageDao.getMessageById(pending.msgId)?.senderPub
        val senderPub = if (echoSender != null && (echoSender == main.publicKeyB64 || echoSender == burnable?.publicKeyB64)) {
            echoSender
        } else {
            main.publicKeyB64
        }
        val msgPayload = com.noslop.app.mesh.EncryptedPayload(
            id = pending.msgId,
            ciphertext = pending.ciphertext,
            nonce = pending.nonce,
            groupId = pending.groupId,
            timestamp = pending.createdAt,
            v = 2
        )
        return com.noslop.app.mesh.NetworkPacket(
            id = java.util.UUID.randomUUID().toString(),
            senderId = senderPub,
            targetUserId = pending.memberPub,
            type = "MESSAGE",
            payload = com.noslop.app.util.Json.gson.toJsonTree(msgPayload)
        )
    }

    private fun startOutboxWorker() {
        if (outboxWorkerJob?.isActive == true) return
        outboxWorkerJob = repositoryScope.launch(Dispatchers.IO) {
            while (isActive) {
                kotlinx.coroutines.delay(10_000L) // Scan pending outbox every 10s
                // R3: give up on entries past their age / unacknowledged-delivery limits.
                try { expireOutbox() } catch (e: Exception) { Logger.warn(TAG, "Outbox expiry failed: ${e.message}") }
                // Do not flush outbox if Tor is not ready. R3 (regression restore): the outbox is no longer
                // paused while a video player is mounted (679a5a1) — DMs, handshakes and group messages
                // waited indefinitely because those flags are often never cleared.
                if (com.noslop.app.tor.TorService.torState.value != com.noslop.app.tor.TorState.READY) {
                    continue
                }
                // P0-1: Prune pending group messages older than 7 days
                try {
                    val sevenDaysAgo = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000L
                    db.pendingGroupMessageDao().deleteExpired(sevenDaysAgo)
                } catch (e: Exception) {
                    Logger.warn(TAG, "Pruning expired group messages failed: ${e.message}")
                }

                val hasPending = pendingOutboxMessages.values.any { it.isNotEmpty() }
                if (hasPending) {
                    val allPeers = peerDao.getAllPeersList().filter { it.onionAddress.isNotBlank() }
                    for (peer in allPeers) {
                        val hasHandshake = pendingOutboxMessages[peer.publicKeyB64]?.any { it.type == "CONNECTION_REQUEST" || it.type == "USER_HANDSHAKE" } == true
                        if (!hasHandshake && com.noslop.app.mesh.GossipService.isPeerInCooldown(peer.onionAddress)) continue
                        if (peer.isTrusted || pendingOutboxMessages.containsKey(peer.publicKeyB64)) {
                            flushOutboxForPeer(peer.publicKeyB64, peer.onionAddress)
                        }
                    }
                }
            }
        }
    }

    fun dispatchPacket(onionAddress: String, packet: com.noslop.app.mesh.NetworkPacket) {
        repositoryScope.launch {
            // NOSLOP_HUB_OWNER_API_V1: with a Home HUB linked, MeshTransport.sendPacket hands the packet to
            // the Hub for this onion (and still tries directly). It used to be pushed to the Hub here as well,
            // without a destination, so the Hub sent it to every trusted contact.
            // The rest is what a phone without a Hub has always done.
            val isDirected = !packet.targetUserId.isNullOrBlank()
            run {
                if (onionAddress.isNotBlank()) {
                    val msgId = packet.getMessagePayload()?.id ?: packet.id ?: ""
                    packetLastAttemptTime[msgId] = System.currentTimeMillis()
                    packetRetryAttempts[msgId] = 1

                    val success = meshTransport.sendPacket(onionAddress, Constants.MESH_PORT, packet)
                    if (success) {
                        if (packet.type == "MESSAGE" && msgId.isNotBlank()) {
                            val current = messageDao.getMessageById(msgId)
                            if (current != null && current.deliveryStatus != "DELIVERED") {
                                messageDao.updateDeliveryStatus(msgId, "SENT")
                                meshTransport.repository.triggerDmSync()
                            }
                        }
                    } else if (isDirected) {
                        val directOnly = com.noslop.app.mesh.GossipService.isDirectOnly(packet.type)
                        Logger.warn(TAG, "Direct send to $onionAddress failed for ${packet.type} ${packet.id}. " +
                            if (directOnly) "It is not relayed." else "Enqueueing in persistent outbox and gossip relaying.")
                        val peer = peerDao.getPeerByPublicKey(packet.targetUserId!!)
                        if (peer != null) {
                            val isCriticalOutboxType = packet.type == "MESSAGE" || packet.type == "CONNECTION_REQUEST" ||
                                packet.type == "USER_HANDSHAKE" || packet.type == "GROUP_INVITE" ||
                                packet.type == "GROUP_UPDATE" || packet.type == "GROUP_DELETE" || packet.type == "DELETE_MESSAGE"
                            if (isCriticalOutboxType) {
                                enqueuePendingDm(packet.targetUserId!!, packet)
                            }

                            // Relay via mesh gossip with full hops
                            if (!directOnly) {
                                val gossipPacket = packet.copy(
                                    id = UUID.randomUUID().toString(),
                                    hops = 6
                                )
                                com.noslop.app.mesh.GossipService.broadcast(gossipPacket)
                            }

                            // Outbox worker will retry delivery without flooding circuits
                        }
                    }
                } else if (com.noslop.app.mesh.GossipService.isDirectOnly(packet.type)) {
                    Logger.warn(TAG, "No onion address for ${packet.type} ${packet.id}. It is not relayed.")
                } else {
                    Logger.warn(TAG, "No onion address for recipient of directed packet ${packet.id}. Falling back to gossip relay.")
                    // Even without a direct onion, we can still try to reach them via mesh gossip
                    val gossipDm = packet.copy(
                        id = UUID.randomUUID().toString(),
                        hops = 6
                    )
                    com.noslop.app.mesh.GossipService.broadcast(gossipDm)
                }
            }
        }
    }

    private var presenceJob: kotlinx.coroutines.Job? = null

    private val _incomingRequestFlow = MutableStateFlow<Peer?>(null)
    /** Pending inbound connection request awaiting the user's accept/decline (null when none). */
    val incomingRequestFlow: StateFlow<Peer?> = _incomingRequestFlow.asStateFlow()

    private val _acceptedHandshakeFlow = MutableStateFlow<Peer?>(null)
    /** Fires once when a peer accepts our outgoing connection request; cleared after consumption. */
    val acceptedHandshakeFlow: StateFlow<Peer?> = _acceptedHandshakeFlow.asStateFlow()

    fun setHandshakeAccepted(peer: Peer) {
        _acceptedHandshakeFlow.value = peer
    }

    fun clearHandshakeAccepted() {
        _acceptedHandshakeFlow.value = null
    }

    private var creatorPresenceJob: kotlinx.coroutines.Job? = null

    /**
     * D04: the creator identity's own presence. An ANNOUNCE_PEER signed by the creator key (only creator
     * contacts receive it; they never got one before, since the personal announce names the personal
     * key) and, when discoverable, the ANNOUNCE_DISCOVERABLE with the creator profile's handle and bio
     * (it used to carry the personal handle and bio).
     */
    internal suspend fun announceCreatorPresence() {
        val creator = identityRouter.creator() ?: return
        val keys = creator.keys
        val timestamp = System.currentTimeMillis()
        // NOSLOP_HUB_CREATOR_HOSTING_V1: while the Home HUB hosts the creator identity it sends the
        // creator's ANNOUNCE_PEER and ANNOUNCE_DISCOVERABLE itself (every 60 s, phone on or off), so the
        // phone sends neither. The name update below still goes from here (the Hub doesn't send it).
        val hubHostsCreator = com.noslop.app.HubFeature.enabled &&
            db.appSettingDao().getSetting(NoSlopRepository.HUB_CREATOR_HOSTED_KEY) == "true" &&
            !meshTransport.repository.getAppSetting(com.noslop.app.HubFeature.STATUS_KEY).isNullOrBlank()
        // S2 (E2): the v2 announce signature covers the onion address.
        val announceSig = CryptoService.sign(CryptoService.canonicalAnnouncePeerV2(keys.publicKeyB64, keys.onionAddress, timestamp), keys.privateKeyB64)
        if (!hubHostsCreator) com.noslop.app.mesh.GossipService.broadcast(
            com.noslop.app.mesh.NetworkPacket(
                id = UUID.randomUUID().toString(),
                hops = 3,
                senderId = keys.publicKeyB64,
                type = "ANNOUNCE_PEER",
                payload = com.noslop.app.util.Json.gson.toJsonTree(
                    com.noslop.app.mesh.AnnouncePeerPayload(
                        authorId = keys.publicKeyB64,
                        onionAddress = keys.onionAddress,
                        timestamp = timestamp,
                        signature = announceSig
                    )
                ),
                signature = announceSig
            )
        )

        // D10c: the contacts that know this identity learn its current name. A follower's secondary
        // identity went out as "Creator" before D10c, and the creators it follows kept that name. Sent
        // when the name differs from the one last sent and one of those contacts is online, so it is
        // not lost while nobody is reachable.
        val nameToSend = "${keys.publicKeyB64}|${creator.handle}"
        if (db.appSettingDao().getSetting(CREATOR_NAME_SENT_KEY) != nameToSend) {
            val contactOnline = peerDao.getAllPeersList().any { it.isOnline && identityRouter.knowsUsAsCreator(it.publicKeyB64, it) }
            if (contactOnline && broadcastCreatorIdentityUpdate()) {
                db.appSettingDao().insertSetting(AppSetting(CREATOR_NAME_SENT_KEY, nameToSend))
                Logger.info(TAG, "Sent the secondary identity's current name to the contacts that know it")
            }
        }

        if (hubHostsCreator) return
        if (db.appSettingDao().getSetting("is_discoverable_enabled") != "true") return
        val creatorAddress = keys.onionAddress.takeIf { it.isNotBlank() } ?: com.noslop.app.tor.TorService.currentBurnableOnionAddress ?: return
        val isCreator = db.appSettingDao().getSetting("is_creator_enabled") == "true"
        val link = db.appSettingDao().getSetting("creator_fundme_link")?.takeIf { it.isNotBlank() }
        // Omit avatar to save bandwidth on the periodic background heartbeat
        val msgToSign = "${keys.publicKeyB64}:${creator.handle}:${creatorAddress}:${keys.encPublicKeyB64}:${isCreator}:${link ?: ""}::${creator.bio ?: ""}:${timestamp}"
        val sig = CryptoService.sign(msgToSign, keys.privateKeyB64)
        val discPayload = com.noslop.app.mesh.AnnounceDiscoverablePayload(
            authorId = keys.publicKeyB64,
            handle = creator.handle,
            onionAddress = creatorAddress,
            encPublicKey = keys.encPublicKeyB64,
            isCreator = isCreator,
            fundMeLink = link,
            authorAvatarB64 = null,
            bio = creator.bio,
            timestamp = timestamp,
            signature = sig
        )
        com.noslop.app.mesh.GossipService.broadcast(
            com.noslop.app.mesh.NetworkPacket(
                id = UUID.randomUUID().toString(),
                hops = 4, // 4 hops to reach wider network periodically
                senderId = keys.publicKeyB64,
                type = "ANNOUNCE_DISCOVERABLE",
                payload = com.noslop.app.util.Json.gson.toJsonTree(discPayload),
                signature = sig
            )
        )
        // NOSLOP_CREATOR_CARD_V1: the signed card goes out next to the legacy announcement (ADR-013 §7).
        if (isCreator) {
            broadcastCreatorCard(keys, creator.handle, creatorAddress, link, creator.bio, force = false, hops = 4)
        }
    }

    /**
     * NOSLOP_CREATOR_CARD_V1 (ADR-013): signs and broadcasts a CREATOR_CARD for [keys]. Sent when [force]d
     * (the user's manual broadcast) or when the content changed or the last card is over
     * [CREATOR_CARD_RESEND_MS] old, so the minute heartbeat does not flood the mesh. The revision is saved
     * before sending so it always increases, even across restarts. A fund link that receivers would
     * refuse (not https://) is left out rather than invalidating the card. Returns whether one was sent.
     */
    internal suspend fun broadcastCreatorCard(
        keys: CryptoService.IdentityKeys,
        handle: String,
        onionAddress: String,
        fundLink: String?,
        bio: String?,
        force: Boolean,
        hops: Int,
    ): Boolean {
        val settings = db.appSettingDao()
        val now = System.currentTimeMillis()
        val link = fundLink?.trim()?.takeIf { it.isNotEmpty() }?.let { candidate ->
            if (com.noslop.app.mesh.CreatorCard.isAcceptableFundLink(candidate)) candidate else {
                Logger.warn(TAG, "Creator card: fund link is not an https:// link; sent without it")
                null
            }
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(CryptoService.encodeForSigning(handle, onionAddress, link, bio).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val sentKey = "creator_card_sent_${keys.publicKeyB64}"
        val lastSent = settings.getSetting(sentKey)?.split("|")
        val lastSentAt = lastSent?.getOrNull(1)?.toLongOrNull()
        if (!force && lastSent?.getOrNull(0) == digest && lastSentAt != null && now - lastSentAt < CREATOR_CARD_RESEND_MS) return false

        val revisionKey = "creator_card_revision_${keys.publicKeyB64}"
        val revision = com.noslop.app.mesh.CreatorCard.nextRevision(settings.getSetting(revisionKey)?.toLongOrNull(), now)
        settings.insertSetting(AppSetting(revisionKey, revision.toString()))
        val card = com.noslop.app.mesh.CreatorCard.create(keys, handle, onionAddress, link, null, bio, revision, now)
        com.noslop.app.mesh.GossipService.broadcast(
            com.noslop.app.mesh.NetworkPacket(
                id = UUID.randomUUID().toString(), hops = hops, senderId = keys.publicKeyB64,
                type = com.noslop.app.mesh.CreatorCard.TYPE, payload = com.noslop.app.util.Json.gson.toJsonTree(card)
            )
        )
        settings.insertSetting(AppSetting(sentKey, "$digest|$now"))
        return true
    }

    /** Stops the background presence loop and any pending-request probing (Round A2). */
    fun stopPresenceHeartbeat() {
        presenceJob?.cancel()
        presenceJob = null
        creatorPresenceJob?.cancel()
        creatorPresenceJob = null
        outgoingRequestPolls.keys.toList().forEach { stopOutgoingRequestPoll(it) }
    }

    fun startPresenceHeartbeat() {
        if (presenceJob?.isActive == true) return
        presenceJob = repositoryScope.launch {
            while (isActive) {
                try {
                    val myKeys = getLocalIdentity()
                    if (myKeys != null) {
                        val timestamp = System.currentTimeMillis()
                        // S2 (E2): the v2 announce signature covers the onion address.
                        val payload = com.noslop.app.crypto.CryptoService.canonicalAnnouncePeerV2(myKeys.publicKeyB64, myKeys.onionAddress, timestamp)
                        val signature = CryptoService.sign(payload, myKeys.privateKeyB64)
                        
                        val announcePay = com.noslop.app.mesh.AnnouncePeerPayload(
                            authorId = myKeys.publicKeyB64,
                            onionAddress = myKeys.onionAddress,
                            timestamp = timestamp,
                            signature = signature
                        )
                        
                        val packet = com.noslop.app.mesh.NetworkPacket(
                            id = UUID.randomUUID().toString(),
                            hops = 3,
                            senderId = myKeys.publicKeyB64,
                            type = "ANNOUNCE_PEER",
                            payload = com.noslop.app.util.Json.gson.toJsonTree(announcePay),
                            signature = signature
                        )
                        
                        com.noslop.app.mesh.GossipService.broadcast(packet)

                        // D04: the creator identity's presence (and discoverable announcement) goes out
                        // separately, a random 5-50 s later, so the two never arrive together.
                        if (creatorPresenceJob?.isActive != true) {
                            creatorPresenceJob = repositoryScope.launch {
                                kotlinx.coroutines.delay(kotlin.random.Random.nextLong(5_000L, 50_000L))
                                try {
                                    announceCreatorPresence()
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Logger.warn(TAG, "Creator presence announce failed: ${e.message}")
                                }
                            }
                        }
                    }

                    val now = System.currentTimeMillis()
                    val timeout = now - 3 * 60 * 1000
                    // Rubbish dumping cycle every 30 minutes
                    if (System.currentTimeMillis() % (30 * 60 * 1000L) < 65_000L) {
                        purgeOrphanedPeerContent()
                    }

                    val peers = peerDao.getAllPeersList()
                    val discovery = db.discoveryDao()
                    val subscribed = discovery.subscribedKeys().toHashSet()
                    for (peer in peers) {
                        if (peer.isOnline && peer.lastSeenAt < timeout) {
                            peerDao.markOffline(peer.publicKeyB64)
                            Logger.info(TAG, "Marked peer offline due to timeout: ${peer.handle}")
                        }
                        val isSubscribed = peer.publicKeyB64 in subscribed
                        // NOSLOP_DISCOVERY_PRESENCE_V1: a discovery entry expires by when its last
                        // announcement arrived, not by lastSeenAt (direct contact). See DiscoveryPolicy.
                        if (peer.isDiscoverable) {
                            val lastAnnounced = discovery.getCache(peer.publicKeyB64)?.receivedAt
                            when (DiscoveryPolicy.retentionAction(peer, lastAnnounced, now, isSubscribed)) {
                                DiscoveryPolicy.RetentionAction.DELETE_ROW -> {
                                    peerDao.deletePeer(peer)
                                    forgetDiscoveryCache(peer.publicKeyB64)
                                    Logger.info(TAG, "Removed inactive discoverable peer: ${peer.handle}")
                                    continue
                                }
                                DiscoveryPolicy.RetentionAction.CLEAR_DISCOVERABLE_FLAG ->
                                    peerDao.setDiscoverableFlag(peer.publicKeyB64, false)
                                // D10b fix 2: a pending request (either way) or a followed creator stays.
                                DiscoveryPolicy.RetentionAction.KEEP -> Unit
                            }
                        }
                        // NOSLOP_ARCHIVE_KEEPS_CONTACTS_V1: contacts, pending requests, followed creators
                        // and anyone we have messages with are never archived (see DiscoveryPolicy).
                        if (DiscoveryPolicy.isArchivable(peer, now, isSubscribed, hasMessages = discovery.messageCountWith(peer.publicKeyB64) > 0)) {
                            deletePeer(peer.publicKeyB64)
                            forgetDiscoveryCache(peer.publicKeyB64)
                            Logger.info(TAG, "Archived idle stranger row after 30 days: ${peer.handle}")
                        }
                    }

                    // Periodic Deletion Sync — only broadcast if there are trusted online peers that are not in cooldown
                    // Defer background deletion broadcasts while user is actively watching or buffering videos
                    val isVideoActive = com.noslop.app.ui.PreloadManager.isVideoActive || com.noslop.app.ui.PreloadManager.currentlyPlayingUrl != null
                    val onlineReachablePeers = peers.any { 
                        it.isTrusted && it.isOnline && it.onionAddress.isNotBlank() && !com.noslop.app.mesh.GossipService.isPeerInCooldown(it.onionAddress) 
                    }
                    if (myKeys != null && onlineReachablePeers && !isVideoActive) {
                        val currentTimestamp = System.currentTimeMillis()
                        val orphanedPosts = postDao.getPendingDeletionsByAuthor(
                            myKeys.publicKeyB64,
                            MAX_DELETION_BROADCASTS,
                            MAX_DELETIONS_PER_CYCLE
                        )
                        for (post in orphanedPosts) {
                            val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(post.id, myKeys.publicKeyB64, currentTimestamp.toString())
                            val delSig = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)
                            val deletePay = com.noslop.app.mesh.DeletePostPayload(
                                postId = post.id,
                                authorId = myKeys.publicKeyB64,
                                timestamp = currentTimestamp,
                                signature = delSig
                            )
                            val delPacket = com.noslop.app.mesh.NetworkPacket(
                                id = java.util.UUID.randomUUID().toString(),
                                hops = 6,
                                senderId = myKeys.publicKeyB64,
                                type = "DELETE_POST",
                                payload = com.noslop.app.util.Json.gson.toJsonTree(deletePay),
                                signature = delSig
                            )
                            com.noslop.app.mesh.GossipService.broadcast(delPacket)
                            // --- NOSLOP_DELETION_BUDGET_V1 --- spend one unit of budget
                            postDao.incrementDeletionBroadcast(post.id)
                            kotlinx.coroutines.delay(2000L) // Pace the broadcasts to avoid Tor overload
                        }
                    }
                } catch (e: Exception) {
                    Logger.error(TAG, "Error in presence heartbeat: ${e.message}")
                }
                kotlinx.coroutines.delay(60_000)
            }
        }
    }

    suspend fun deleteMeshPost(postId: String): Boolean = withContext(Dispatchers.IO) {
        val myKeys = getLocalIdentity() ?: return@withContext false
        val burnableKeys = getBurnableIdentity()
        val existingPost = postDao.getPostById(postId) ?: return@withContext false
        
        val signingKey = when (existingPost.authorPublicKeyB64) {
            myKeys.publicKeyB64 -> myKeys
            burnableKeys?.publicKeyB64 -> burnableKeys
            else -> return@withContext false
        }
        
        val timestamp = System.currentTimeMillis()
        val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(postId, signingKey.publicKeyB64, timestamp.toString())
        val signature = CryptoService.sign(payloadToSign, signingKey.privateKeyB64)
        
        val deletePay = com.noslop.app.mesh.DeletePostPayload(
            postId = postId,
            authorId = signingKey.publicKeyB64,
            timestamp = timestamp,
            signature = signature
        )
        
        val packet = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = if (existingPost.privacy == "friends") 1 else 6,
            senderId = signingKey.publicKeyB64,
            type = "DELETE_POST",
            payload = com.noslop.app.util.Json.gson.toJsonTree(deletePay),
            signature = signature
        )
        
        postDao.markPostOrphaned(postId)
        com.noslop.app.mesh.GossipService.broadcast(packet)
        true
    }

    suspend fun editMeshPost(
        postId: String,
        newContent: String,
        mediaMetadata: com.noslop.app.mesh.MediaMetadata? = null,
        privacy: String = "public"
    ): Boolean = withContext(Dispatchers.IO) {
        val myKeys = getLocalIdentity() ?: return@withContext false
        val burnableKeys = getBurnableIdentity()
        val existingPost = postDao.getPostById(postId) ?: return@withContext false

        val signingKey = when (existingPost.authorPublicKeyB64) {
            myKeys.publicKeyB64 -> myKeys
            burnableKeys?.publicKeyB64 -> burnableKeys
            else -> return@withContext false
        }

        // D04: the avatar of the identity that wrote the post (a creator post never gets the personal one).
        val avatarB64 = identityRouter.forKey(signingKey.publicKeyB64)?.avatarB64
        val timestamp = System.currentTimeMillis()

        val effectiveMediaId = mediaMetadata?.id ?: existingPost.mediaUrl?.substringAfterLast("/")?.takeIf { it.isNotBlank() }
        val effectiveClearnetUrl = existingPost.clearnetUrl

        // U06: Emit complete authenticated descriptor for retained attachments on text-only edits
        // D08: with the media digest, so a caption edit keeps the C17 v2 (hash-binding) signature; it
        // used to drop to the 8-field form, and receivers then had nothing signed to check the file against.
        // D10c: a new attachment names the identity that signs the edit (the UI fills in the personal one).
        val effectiveMediaMetadata = mediaMetadata?.copy(originNode = signingKey.onionAddress, ownerId = signingKey.publicKeyB64)
            ?: if (effectiveMediaId != null) {
            com.noslop.app.mesh.MediaMetadata(
                id = effectiveMediaId,
                type = existingPost.mediaType ?: "image",
                mimeType = "application/octet-stream",
                size = existingPost.mediaSize,
                chunkCount = 0,
                thumbnailB64 = existingPost.thumbnailB64,
                originNode = signingKey.onionAddress,
                sha256 = meshTransport.repository.mediaDigestFor(effectiveMediaId)
            )
        } else null

        val mediaHash = effectiveMediaMetadata?.sha256
        val payloadToSign = if (mediaHash != null) {
            com.noslop.app.crypto.CryptoService.encodeForSigning(
                postId, signingKey.publicKeyB64, newContent, timestamp.toString(), avatarB64,
                privacy, effectiveMediaId, effectiveClearnetUrl, mediaHash
            )
        } else {
            com.noslop.app.crypto.CryptoService.encodeForSigning(
                postId, signingKey.publicKeyB64, newContent, timestamp.toString(), avatarB64,
                privacy, effectiveMediaId, effectiveClearnetUrl
            )
        }
        val signature = CryptoService.sign(payloadToSign, signingKey.privateKeyB64)

        val editPay = com.noslop.app.mesh.EditPostPayload(
            postId = postId,
            authorId = signingKey.publicKeyB64,
            authorAvatarB64 = avatarB64,
            content = newContent,
            timestamp = timestamp,
            signature = signature,
            mediaId = effectiveMediaId,
            mediaMetadata = effectiveMediaMetadata,
            privacy = privacy,
            clearnetUrl = effectiveClearnetUrl
        )

        val newMediaUrl = effectiveMediaId?.let { "noslop://${signingKey.onionAddress}/$it" }
        val newMediaType = effectiveMediaMetadata?.type
        val newThumb = effectiveMediaMetadata?.thumbnailB64
        val newSize = effectiveMediaMetadata?.size ?: 0L

        postDao.editPostSafely(
            id = postId,
            authorId = signingKey.publicKeyB64,
            newContent = newContent,
            newTimestamp = timestamp,
            newSignature = signature,
            authorAvatarB64 = avatarB64,
            mediaUrl = newMediaUrl,
            mediaType = newMediaType,
            thumbnailB64 = newThumb,
            mediaSize = newSize,
            privacy = privacy,
            clearnetUrl = effectiveClearnetUrl,
            signedMediaHash = mediaHash
        )

        val packet = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = if (privacy == "friends") 1 else 6,
            senderId = signingKey.publicKeyB64,
            type = "EDIT_POST",
            payload = com.noslop.app.util.Json.gson.toJsonTree(editPay),
            signature = signature
        )

        com.noslop.app.mesh.GossipService.broadcast(packet)
        Logger.info(TAG, "Edited post $postId and broadcasted EDIT_POST")
        true
    }

    /**
     * D10c: saves an edit of our own post that moves it to our other identity ([identityMoveFor]).
     * The author key of a signed post cannot change, so the post is published again by the identity
     * its new privacy belongs to (new id; same time, attachment and clearnet link) and the old copy is
     * deleted. Likes and comments stay with the old copy. Returns the new post, or null when nothing
     * moved (the old post is then untouched).
     */
    suspend fun moveMeshPostToOtherIdentity(
        postId: String,
        newContent: String,
        mediaMetadata: com.noslop.app.mesh.MediaMetadata? = null,
        privacy: String
    ): MeshPost? = withContext(Dispatchers.IO) {
        val existing = postDao.getPostById(postId) ?: return@withContext null
        if (existing.isOrphaned) return@withContext null
        val isCreator = db.appSettingDao().getSetting(CREATOR_MODE_KEY) == "true"
        val personal = identityRouter.main() ?: return@withContext null
        val creator = identityRouter.creator()
        val move = identityMoveFor(existing.authorPublicKeyB64, privacy, isCreator, personal.publicKeyB64, creator?.publicKeyB64)
            ?: return@withContext null
        val target = if (move == IdentityMove.TO_CREATOR) (creator ?: return@withContext null) else personal

        // The attachment stays: a new one from the edit sheet, or the post's own file.
        val keptMediaId = existing.mediaUrl?.substringAfterLast("/")?.takeIf { it.isNotBlank() }
        val media = mediaMetadata ?: keptMediaId?.let { mediaId ->
            com.noslop.app.mesh.MediaMetadata(
                id = mediaId,
                type = existing.mediaType ?: "image",
                mimeType = "application/octet-stream",
                size = existing.mediaSize,
                chunkCount = 0,
                thumbnailB64 = existing.thumbnailB64,
                sha256 = meshTransport.repository.mediaDigestFor(mediaId)
            )
        }

        val moved = composeAndBroadcastPost(
            content = newContent,
            mediaMetadata = media,
            privacy = privacy,
            clearnetUrl = existing.clearnetUrl,
            clearnetTitle = existing.clearnetTitle,
            clearnetThumbnailUrl = existing.clearnetThumbnailUrl,
            clearnetMediaType = existing.clearnetMediaType,
            timestampOverride = existing.timestamp
        ) ?: return@withContext null
        if (moved.authorPublicKeyB64 != target.publicKeyB64) {
            // composeAndBroadcastPost picks the identity by the same rule; never keep two copies.
            Logger.error(TAG, "Moving post $postId: the new copy was signed by the wrong identity; removing it")
            deleteMeshPost(moved.id)
            return@withContext null
        }
        deleteMeshPost(existing.id)
        Logger.info(TAG, "Moved post $postId to the ${if (move == IdentityMove.TO_CREATOR) "creator" else "personal"} identity as ${moved.id}")
        moved
    }

    suspend fun composeAndBroadcastPost(
        content: String,
        mediaMetadata: com.noslop.app.mesh.MediaMetadata? = null,
        privacy: String = "public",
        clearnetUrl: String? = null,
        clearnetTitle: String? = null,
        clearnetThumbnailUrl: String? = null,
        clearnetMediaType: String? = null,
        postIdOverride: String? = null,
        /** D10c: a post moved to our other identity keeps its time (and place in the feed). */
        timestampOverride: Long? = null
    ): MeshPost? = withContext(Dispatchers.IO) {
        val isCreator = db.appSettingDao().getSetting("is_creator_enabled") == "true"
        // D04: a creator post carries the creator profile's handle and avatar (it used to carry the
        // personal ones, signed by the creator key).
        val me = (if (isCreator && privacy != "friends") identityRouter.creator() else null) ?: identityRouter.main() ?: return@withContext null
        val myKeys = me.keys
        val handle = me.handle
        val timestamp = timestampOverride ?: System.currentTimeMillis()
        val id = postIdOverride ?: UUID.randomUUID().toString()
        val avatarB64 = me.avatarB64

        val mediaHash = mediaMetadata?.sha256
        val payload = if (mediaHash != null) {
            com.noslop.app.crypto.CryptoService.encodeForSigning(
                id, myKeys.publicKeyB64, content, timestamp.toString(), avatarB64,
                privacy, mediaMetadata.id, clearnetUrl, mediaHash
            )
        } else {
            com.noslop.app.crypto.CryptoService.encodeForSigning(
                id, myKeys.publicKeyB64, content, timestamp.toString(), avatarB64,
                privacy, mediaMetadata?.id, clearnetUrl
            )
        }
        val signature = CryptoService.sign(payload, myKeys.privateKeyB64)

        val postPay = com.noslop.app.mesh.PostPayload(
            id = id,
            authorId = myKeys.publicKeyB64,
            authorName = handle,
            authorPublicKey = myKeys.publicKeyB64,
            authorAvatarB64 = avatarB64,
            originNode = myKeys.onionAddress,
            content = content,
            timestamp = timestamp,
            signature = signature,
            privacy = privacy,
            mediaId = mediaMetadata?.id,
            // D10c: the attachment names the identity that posts. The UI fills in the personal onion
            // and key, which put them in every creator post with an attachment.
            mediaMetadata = mediaMetadata?.copy(originNode = myKeys.onionAddress, ownerId = myKeys.publicKeyB64),
            clearnetUrl = clearnetUrl,
            clearnetTitle = clearnetTitle,
            clearnetThumbnailUrl = clearnetThumbnailUrl,
            clearnetMediaType = clearnetMediaType
        )

        val gson = com.noslop.app.util.Json.gson
        val payloadJson = gson.toJsonTree(postPay)

        val packet = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = if (privacy == "friends") 1 else 6,
            senderId = myKeys.publicKeyB64,
            type = "POST",
            payload = payloadJson,
            signature = signature
        )

        val localPost = MeshPost(
            id = id,
            authorPublicKeyB64 = myKeys.publicKeyB64,
            authorHandle = handle,
            authorTripcode = myKeys.tripcode,
            authorAvatarB64 = avatarB64,
            content = content,
            timestamp = timestamp,
            signature = signature,
            mediaUrl = mediaMetadata?.id?.let { "noslop://${myKeys.onionAddress}/$it" },
            mediaType = mediaMetadata?.type,
            privacy = privacy,
            thumbnailB64 = mediaMetadata?.thumbnailB64,
            clearnetUrl = clearnetUrl,
            clearnetTitle = clearnetTitle,
            clearnetThumbnailUrl = clearnetThumbnailUrl,
            clearnetMediaType = clearnetMediaType,
            mediaSize = mediaMetadata?.size ?: 0L
        )

        postDao.insertPost(localPost)
        meshTransport.repository.recordMediaDigest(mediaMetadata?.id, mediaMetadata?.sha256)
        Logger.info(TAG, "Local post created and signed", "postId=${id}")

        val filterSettings = getMeshFilterSettings()
        val shouldBroadcast = if (clearnetUrl != null) {
            filterSettings.allowOutgoingClearnetShares
        } else {
            true // All native mesh broadcasts are sent unconditionally
        }

        if (shouldBroadcast) {
            com.noslop.app.mesh.GossipService.broadcast(packet)
        }
        localPost
    }

    suspend fun setIncomingRequest(peer: Peer) {
        _incomingRequestFlow.value = peer
    }

    suspend fun clearIncomingRequest() {
        _incomingRequestFlow.value = null
    }

    /**
     * Sends a CONNECTION_REQUEST. Must only be called from an explicit user action: an
     * OUTGOING_PENDING row is treated as the user's consent when the peer's request crosses ours (D06).
     *
     * D06: the peer row is merged, never rebuilt — an ACCEPTED friend is never downgraded, a
     * BLOCKED peer is never contacted, and an INCOMING_PENDING request is simply accepted.
     *
     * True when a request went out or their pending request was accepted; [sendConnectionRequestResult]
     * says which, or why nothing was sent.
     */
    suspend fun sendConnectionRequest(
        handle: String,
        publicKeyB64: String,
        onionAddress: String,
        encPublicKeyB64: String = "",
        useBurnableIdentity: Boolean = false,
        intro: String = ContactIntro.NETWORK,
        shareMainIdentity: Boolean = false
    ): Boolean = sendConnectionRequestResult(
        handle, publicKeyB64, onionAddress, encPublicKeyB64, useBurnableIdentity, intro, shareMainIdentity
    ).ok

    /**
     * [sendConnectionRequest], saying what happened (NOSLOP_DM_PATH_NO_SILENT_EXIT_V1).
     *
     * The identity to send from is chosen before anything is stored. When it is missing (a contact
     * bound to a creator identity that is no longer on this device), nothing is written or sent, the
     * reason is logged and returned so the screen can say it. This used to store an OUTGOING_PENDING
     * row, send nothing, log nothing and return true.
     */
    suspend fun sendConnectionRequestResult(
        handle: String,
        publicKeyB64: String,
        onionAddress: String,
        encPublicKeyB64: String = "",
        useBurnableIdentity: Boolean = false,
        intro: String = ContactIntro.NETWORK,
        /**
         * E4: "Share Permanent Identity" in a temporary chat: ask from the personal identity even when the
         * contact knows our secondary one (see [completeMainIdentityShare]).
         */
        shareMainIdentity: Boolean = false
    ): ConnectionRequestResult = withContext(Dispatchers.IO) {
        val existing = peerDao.getPeerByPublicKey(publicKeyB64)
        // D10b: scanning their QR code with the camera verifies them in person, for the keys in the code.
        val scanPin = if (intro == ContactIntro.QR_CAMERA && encPublicKeyB64.isNotBlank()) {
            CryptoService.deriveSafetyFingerprint(publicKeyB64, encPublicKeyB64)
        } else null
        if (existing != null && existing.relationship == PeerRelationship.BLOCKED) {
            Logger.warn(TAG, "Not sending CONNECTION_REQUEST to blocked peer ${publicKeyB64.take(12)}")
            return@withContext ConnectionRequestResult.BLOCKED
        }
        if (existing != null && existing.relationship == PeerRelationship.INCOMING_PENDING) {
            // They already asked us; the user asking them back is consent.
            Logger.info(TAG, "Connection request to a peer with a pending incoming request: accepting instead")
            if (scanPin != null && scanPin == CryptoService.deriveSafetyFingerprint(existing.publicKeyB64, existing.encPublicKeyB64)) {
                peerDao.setVerifiedFingerprint(publicKeyB64, scanPin)
            }
            return@withContext if (acceptConnectionRequest(existing)) {
                ConnectionRequestResult.ACCEPTED_THEIRS
            } else {
                ConnectionRequestResult.ACCEPT_REFUSED
            }
        }

        // NOSLOP_SEC_F07_V1: key parsing fails closed now, so a malformed key must not crash the caller.
        val tripcode = try {
            CryptoService.deriveTripcode(android.util.Base64.decode(publicKeyB64, android.util.Base64.DEFAULT))
        } catch (e: Exception) {
            Logger.warn(TAG, "Not sending CONNECTION_REQUEST: malformed public key")
            return@withContext ConnectionRequestResult.INVALID_KEY
        }
        val nonce = java.util.UUID.randomUUID().toString().replace("-", "")
        val targetOnion = onionAddress.ifBlank { existing?.onionAddress ?: "" }
        val isAcceptedFriend = existing != null && existing.relationship == PeerRelationship.ACCEPTED

        if (isAcceptedFriend) {
            // Re-sending to a friend (e.g. the DM screen's "reconnect"): keep ACCEPTED and every
            // stored field; their handshake reply is processed as a profile refresh.
            Logger.info(TAG, "Re-sending CONNECTION_REQUEST to already-accepted peer ${existing!!.handle}")
            // D10b: scanned in person; verified only if the code carries the keys we already use.
            if (scanPin != null && scanPin == CryptoService.deriveSafetyFingerprint(existing.publicKeyB64, existing.encPublicKeyB64)) {
                peerDao.setVerifiedFingerprint(publicKeyB64, scanPin)
            }
        }

        val boundIdentity = db.appSettingDao().getSetting("contact_identity_$publicKeyB64")
        // E4 (D04 leftover): "Share Permanent Identity" asked from the secondary identity, because a contact
        // bound to it always got that one. It now asks from the personal identity. The contact stays bound
        // to the secondary identity (so the temporary chat keeps working) until they accept: the answer to
        // this request's nonce moves the contact to the personal identity (completeMainIdentityShare).
        val sharingMain = shareMainIdentity && boundIdentity == "burnable"
        val useBurnable = !shareMainIdentity && (useBurnableIdentity || boundIdentity == "burnable")
        val me = if (useBurnable) identityRouter.creator() else identityRouter.main()
        if (me == null) {
            // NOSLOP_DM_PATH_NO_SILENT_EXIT_V1: never a pending row for a request that cannot go out.
            val why = if (useBurnable) {
                "it must come from our creator identity, which is no longer on this device"
            } else {
                "this device has no personal identity"
            }
            Logger.warn(TAG, "CONNECTION_REQUEST to ${handle.ifBlank { "?" }} (${publicKeyB64.take(12)}) not sent: $why. Nothing was stored.")
            return@withContext if (useBurnable) {
                ConnectionRequestResult.NO_CREATOR_IDENTITY
            } else {
                ConnectionRequestResult.NO_PERSONAL_IDENTITY
            }
        }

        if (!isAcceptedFriend) {
            val pending = (existing ?: Peer(
                publicKeyB64 = publicKeyB64,
                handle = handle,
                tripcode = tripcode,
                onionAddress = targetOnion
            )).copy(
                handle = handle.ifBlank { existing?.handle ?: "" },
                onionAddress = targetOnion,
                encPublicKeyB64 = encPublicKeyB64.ifBlank { existing?.encPublicKeyB64 ?: "" },
                isTemporary = (existing?.isTemporary ?: false) || useBurnableIdentity,
                lastSeenAt = System.currentTimeMillis(),
                relationship = PeerRelationship.OUTGOING_PENDING,
                pendingNonce = nonce,
                verifiedFingerprint = scanPin ?: existing?.verifiedFingerprint
            )
            peerDao.insertPeer(pending)
        }

        // Sync with hub before dispatching so the hub firewall is aware of the pending peer
        meshTransport.repository.syncPeersWithHub()

        // Asking them is consent: forget that we once declined a request from them.
        db.appSettingDao().removeSetting("declined_request_$publicKeyB64")

        if (useBurnable) {
            db.appSettingDao().insertSetting(AppSetting("contact_identity_$publicKeyB64", "burnable"))
        }
        if (sharingMain) {
            db.appSettingDao().insertSetting(AppSetting(mainShareKey(publicKeyB64), nonce))
        } else {
            db.appSettingDao().removeSetting(mainShareKey(publicKeyB64))
        }
        if (isAcceptedFriend) {
            // Nonce is only needed if the peer lost us; store it so their echo can be matched.
            peerDao.getPeerByPublicKey(publicKeyB64)?.let { peerDao.insertPeer(it.copy(pendingNonce = nonce)) }
        }
        // D10b: remembered so the pending-request probes carry the same signed intro.
        if (intro == ContactIntro.QR_CAMERA) {
            db.appSettingDao().insertSetting(AppSetting("outgoing_intro_$publicKeyB64", intro))
        } else {
            db.appSettingDao().removeSetting("outgoing_intro_$publicKeyB64")
        }
        val packet = buildConnectionRequestPacket(me, publicKeyB64, nonce, intro)
        dispatchPacket(targetOnion, packet)
        if (!isAcceptedFriend) {
            startOutgoingRequestPoll(publicKeyB64, nonce)
        }
        ConnectionRequestResult.SENT
    }

    /**
     * Builds a v2 CONNECTION_REQUEST from [myKeys] to [targetPub] for [nonce], signed now. Used for
     * the first send and for every Round A2 probe (same nonce, fresh timestamp and packet id).
     */
    private suspend fun buildConnectionRequestPacket(
        me: RoutedIdentity,
        targetPub: String,
        nonce: String,
        intro: String = ContactIntro.NETWORK
    ): com.noslop.app.mesh.NetworkPacket {
        // D04: the profile of the identity we ask from (the creator profile for a creator request).
        val myKeys = me.keys
        val avatarB64 = me.avatarB64
        val now = System.currentTimeMillis()
        val reqPay = com.noslop.app.mesh.PeerHandshakePayload(
            id = UUID.randomUUID().toString(),
            fromUserId = myKeys.publicKeyB64,
            fromUsername = myKeys.displayName,
            fromDisplayName = myKeys.displayName,
            authorAvatarB64 = avatarB64,
            bio = me.bio,
            fromHomeNode = myKeys.onionAddress,
            fromEncryptionPublicKey = myKeys.encPublicKeyB64,
            timestamp = now,
            signature = null,
            requestNonce = nonce,
            targetUserId = targetPub,
            version = 2,
            // D10b: only a camera scan is announced; everything else sends no intro.
            intro = intro.takeIf { it == ContactIntro.QR_CAMERA }
        )
        val payloadToSign = com.noslop.app.crypto.CryptoService.canonicalHandshakePayloadV2(
            fromUserId = myKeys.publicKeyB64,
            fromUsername = reqPay.fromUsername,
            fromHomeNode = myKeys.onionAddress,
            fromEncryptionPublicKey = myKeys.encPublicKeyB64,
            targetUserId = targetPub,
            nonce = nonce,
            timestamp = now,
            authorAvatarB64 = avatarB64,
            bio = reqPay.bio,
            intro = reqPay.intro
        )
        val reqSig = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)
        return com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = 3,
            senderId = myKeys.publicKeyB64,
            targetUserId = targetPub,
            type = "CONNECTION_REQUEST",
            payload = com.noslop.app.util.Json.gson.toJsonTree(reqPay),
            signature = reqSig
        )
    }

    /** E4: where the nonce of a pending "Share Permanent Identity" request is kept. */
    internal fun mainShareKey(peerPub: String) = "main_share_nonce_$peerPub"

    /**
     * E4: [peerPub] answered (with [inReplyToNonce]) the request we sent from our personal identity with
     * "Share Permanent Identity". From now on the contact knows our personal identity: it is no longer
     * bound to the secondary one, and no longer temporary. Only the answer to that request's nonce does
     * this. Returns whether it did. Called by HandshakePacketHandler on an accepted USER_HANDSHAKE.
     */
    internal suspend fun completeMainIdentityShare(peerPub: String, inReplyToNonce: String?): Boolean {
        val settings = db.appSettingDao()
        val expected = settings.getSetting(mainShareKey(peerPub))
        if (expected.isNullOrBlank() || inReplyToNonce.isNullOrBlank() || inReplyToNonce != expected) return false
        settings.removeSetting("contact_identity_$peerPub")
        settings.removeSetting(mainShareKey(peerPub))
        peerDao.getPeerByPublicKey(peerPub)?.let { if (it.isTemporary) peerDao.insertPeer(it.copy(isTemporary = false)) }
        Logger.info(TAG, "Contact ${peerPub.take(12)} accepted our personal identity; the chat now uses it")
        return true
    }

    // ---- Round A2: requester-side probing while our request is pending -----------------------

    private val outgoingRequestPolls = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val OUTGOING_POLL_INTERVAL_MS = 15_000L
    private val OUTGOING_POLL_WINDOW_MS = 10 * 60 * 1000L

    /**
     * The re-signed request for a pending outgoing request, or null when there is nothing pending.
     * Same nonce as the stored row (so the accepter's answer still matches), fresh timestamp (so
     * an accepter that already accepted treats it as current), fresh packet id (so mesh dedup lets
     * it through), same identity we originally asked from.
     */
    internal suspend fun buildPendingRequestProbe(peerPub: String): com.noslop.app.mesh.NetworkPacket? {
        val row = peerDao.getPeerByPublicKey(peerPub) ?: return null
        val nonce = row.pendingNonce
        if (row.relationship != PeerRelationship.OUTGOING_PENDING || nonce.isNullOrBlank()) return null
        // E4: a pending "Share Permanent Identity" request is probed from the personal identity.
        val useBurnable = db.appSettingDao().getSetting("contact_identity_$peerPub") == "burnable" &&
            db.appSettingDao().getSetting(mainShareKey(peerPub)) != nonce
        val me = (if (useBurnable) identityRouter.creator() else identityRouter.main()) ?: return null
        val intro = db.appSettingDao().getSetting("outgoing_intro_$peerPub") ?: ContactIntro.NETWORK
        return buildConnectionRequestPacket(me, peerPub, nonce, intro)
    }

    /**
     * While our request is pending, re-contact the peer every [OUTGOING_POLL_INTERVAL_MS] for up to
     * [OUTGOING_POLL_WINDOW_MS]. We can reach them long before they can reach us (a freshly
     * published onion descriptor takes minutes to propagate), and they answer on our connection.
     * The accepter never re-notifies the user for a request it already has. Stops as soon as the
     * row leaves OUTGOING_PENDING or its nonce changes (accepted, declined, cancelled, re-sent).
     */
    private fun startOutgoingRequestPoll(peerPub: String, nonce: String) {
        val job = repositoryScope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val deadline = System.currentTimeMillis() + OUTGOING_POLL_WINDOW_MS
            var probes = 0
            try {
                while (isActive && System.currentTimeMillis() < deadline) {
                    kotlinx.coroutines.delay(OUTGOING_POLL_INTERVAL_MS)
                    val row = peerDao.getPeerByPublicKey(peerPub) ?: break
                    if (row.relationship != PeerRelationship.OUTGOING_PENDING || row.pendingNonce != nonce) break
                    if (row.onionAddress.isBlank()) continue
                    if (com.noslop.app.tor.TorService.torState.value != com.noslop.app.tor.TorState.READY) continue
                    val probe = buildPendingRequestProbe(peerPub) ?: break
                    probes++
                    Logger.info(TAG, "Pending request to ${row.handle}: probe $probes (waiting for their answer)")
                    meshTransport.probeConnectionRequest(row.onionAddress, probe)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.warn(TAG, "Pending-request probing for ${peerPub.take(12)} stopped: ${e.message}")
            } finally {
                val self = coroutineContext[kotlinx.coroutines.Job]
                if (self != null) outgoingRequestPolls.remove(peerPub, self)
            }
        }
        outgoingRequestPolls.put(peerPub, job)?.cancel()
        job.start()
    }

    private fun stopOutgoingRequestPoll(peerPub: String) {
        outgoingRequestPolls.remove(peerPub)?.cancel()
    }

    /**
     * Accepts a pending incoming request (user consent, creator auto-accept, or crossing requests)
     * or re-sends our handshake to an already-accepted peer. Always re-reads the stored row: the
     * UI may hand us a stale snapshot, and only INCOMING_PENDING / ACCEPTED rows may be accepted.
     * This is the only code path that sets relationship = ACCEPTED besides handleUserHandshake's
     * nonce-verified promotion.
     */
    suspend fun acceptConnectionRequest(
        peer: Peer,
        replyVia: com.noslop.app.mesh.ReplyChannel? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val current = peerDao.getPeerByPublicKey(peer.publicKeyB64)
        if (current == null ||
            (current.relationship != PeerRelationship.INCOMING_PENDING && current.relationship != PeerRelationship.ACCEPTED)
        ) {
            Logger.warn(TAG, "acceptConnectionRequest refused for ${peer.publicKeyB64.take(12)}: relationship is ${current?.relationship ?: "absent"}")
            if (_incomingRequestFlow.value?.publicKeyB64 == peer.publicKeyB64) _incomingRequestFlow.value = null
            return@withContext false
        }
        // D01: the contact identity is bound only now, from the identity the peer actually addressed.
        val boundIdentity = db.appSettingDao().getSetting("contact_identity_${current.publicKeyB64}")
        val requestedIdentity = db.appSettingDao().getSetting("requested_identity_${current.publicKeyB64}")
        val contactIdentity = boundIdentity ?: requestedIdentity
        if (contactIdentity == "burnable") {
            db.appSettingDao().insertSetting(AppSetting("contact_identity_${current.publicKeyB64}", "burnable"))
        }
        db.appSettingDao().removeSetting("requested_identity_${current.publicKeyB64}")
        db.appSettingDao().removeSetting("declined_request_${current.publicKeyB64}")
        // D10b: read (if needed) by NoSlopRepository.acceptConnectionRequest before this point.
        db.appSettingDao().removeSetting("request_intro_${current.publicKeyB64}")
        val isTemp = current.isTemporary || contactIdentity == "burnable"
        val replyNonce = current.pendingNonce ?: ""
        peerDao.insertPeer(current.copy(isTemporary = isTemp, relationship = PeerRelationship.ACCEPTED, pendingNonce = null))
        com.noslop.app.mesh.GossipService.recordSendSuccess(current.onionAddress)
        _incomingRequestFlow.value = null
        
        // Sync with hub before dispatching so the hub firewall is aware of the new peer
        meshTransport.repository.syncPeersWithHub()
        
        // D04: answer as the identity they addressed, with that identity's profile. No fallback to the
        // personal identity (and no personal avatar or bio on a creator handshake).
        val me = identityRouter.forPeer(current.publicKeyB64)
        val myKeys = me?.keys
        val avatarB64 = me?.avatarB64
        val now = System.currentTimeMillis()
        if (me != null && myKeys != null) {
            val handshakePay = com.noslop.app.mesh.PeerHandshakePayload(
                id = UUID.randomUUID().toString(),
                fromUserId = myKeys.publicKeyB64,
                fromUsername = myKeys.displayName,
                fromDisplayName = myKeys.displayName,
                authorAvatarB64 = avatarB64,
                bio = me.bio,
                fromHomeNode = myKeys.onionAddress,
                fromEncryptionPublicKey = myKeys.encPublicKeyB64,
                timestamp = now,
                signature = null,
                inReplyToNonce = replyNonce,
                targetUserId = current.publicKeyB64,
                version = 2
            )
            val payloadToSign = com.noslop.app.crypto.CryptoService.canonicalHandshakePayloadV2(
                fromUserId = myKeys.publicKeyB64,
                fromUsername = handshakePay.fromUsername,
                fromHomeNode = myKeys.onionAddress,
                fromEncryptionPublicKey = myKeys.encPublicKeyB64,
                targetUserId = current.publicKeyB64,
                nonce = replyNonce,
                timestamp = now,
                authorAvatarB64 = avatarB64,
                bio = handshakePay.bio
            )
            val handshakeSig = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)
            val gson = com.noslop.app.util.Json.gson
            val packet = com.noslop.app.mesh.NetworkPacket(
                id = UUID.randomUUID().toString(),
                hops = 3,
                senderId = myKeys.publicKeyB64,
                targetUserId = current.publicKeyB64,
                type = "USER_HANDSHAKE",
                payload = gson.toJsonTree(handshakePay),
                signature = handshakeSig
            )
            // Round A2: answer on the requester's own connection when we have one. Our outbound
            // connection to a freshly (re)started requester can take minutes to build.
            val repliedInline = replyVia != null && try { replyVia(packet) } catch (_: Exception) { false }
            if (repliedInline) {
                Logger.info(TAG, "USER_HANDSHAKE for ${current.handle} returned on their own connection")
            } else {
                val alreadyQueued = pendingOutboxMessages[current.publicKeyB64]?.let { list ->
                    synchronized(list) { list.any { it.type == "USER_HANDSHAKE" } }
                } == true
                if (replyVia != null && alreadyQueued) {
                    // A probe whose connection closed before we answered: the next probe gets the
                    // answer, and a handshake is already queued for the outbound path.
                    Logger.debug(TAG, "USER_HANDSHAKE for ${current.handle} already queued; not dispatching again")
                } else {
                    dispatchPacket(current.onionAddress, packet)
                }
            }
        } else {
            // NOSLOP_DM_PATH_NO_SILENT_EXIT_V1: accepted here, but no answer can go out (the identity they
            // addressed is no longer on this device), so they will not see the acceptance.
            Logger.warn(TAG, "Accepted ${current.handle} (${current.publicKeyB64.take(12)}) but sent no USER_HANDSHAKE: the identity they addressed is no longer on this device")
        }
        true
    }

    /**
     * Round A2: a requester still probing a request the user already declined gets the rejection
     * on its own connection, signed by the identity the request addressed.
     */
    suspend fun answerDeclinedRequest(
        addressedIdentity: String,
        peerPub: String,
        reply: com.noslop.app.mesh.ReplyChannel
    ): Boolean = withContext(Dispatchers.IO) {
        val burnable = getBurnableIdentity()
        val myKeys = if (burnable != null && burnable.publicKeyB64 == addressedIdentity) burnable else getLocalIdentity()
        if (myKeys == null || myKeys.publicKeyB64 != addressedIdentity) return@withContext false
        try { reply(buildConnectionRejectedPacket(myKeys, peerPub)) } catch (_: Exception) { false }
    }

    private fun buildConnectionRejectedPacket(
        myKeys: CryptoService.IdentityKeys,
        peerPub: String
    ): com.noslop.app.mesh.NetworkPacket {
        val timestamp = System.currentTimeMillis()
        val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(myKeys.publicKeyB64, timestamp.toString())
        val signature = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)
        val rejectPay = com.noslop.app.mesh.ConnectionRejectedPayload(
            fromUserId = myKeys.publicKeyB64,
            timestamp = timestamp,
            signature = signature
        )
        return com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = 3,
            senderId = myKeys.publicKeyB64,
            targetUserId = peerPub,
            type = "CONNECTION_REJECTED",
            payload = com.noslop.app.util.Json.gson.toJsonTree(rejectPay),
            signature = signature
        )
    }

    /**
     * NOSLOP_DISCOVERY_PRESENCE_V1: drops the cached announcement for [publicKeyB64]. The pre-v20 app
     * settings are removed too: the migration left them in place, and they are of no use once the row goes.
     */
    private suspend fun forgetDiscoveryCache(publicKeyB64: String) {
        db.discoveryDao().deleteCache(publicKeyB64)
        db.appSettingDao().removeSetting(DiscoveryPolicy.packetKey(publicKeyB64))
        db.appSettingDao().removeSetting(DiscoveryPolicy.seenKey(publicKeyB64))
    }

    /**
     * Passes cached creator cards to a contact we have just connected with. Untrusted discoverable
     * creators are shared; a trusted creator only with the user's per-creator opt-in
     * ([DiscoveryPolicy.mayShareOnward], owner decision 2026-11-24).
     */
    suspend fun shareDiscoverableNodesWith(targetPeer: Peer) = withContext(Dispatchers.IO) {
        if (targetPeer.onionAddress.isBlank()) return@withContext
        val discovery = db.discoveryDao()
        val optedIn = discovery.shareOnwardKeys().toHashSet()
        val candidates = peerDao.getAllPeersList().filter {
            it.publicKeyB64 != targetPeer.publicKeyB64 &&
                (it.isDiscoverable || it.isTrusted || it.isCreator) &&
                DiscoveryPolicy.mayShareOnward(it, shareOnward = it.publicKeyB64 in optedIn)
        }
        val now = System.currentTimeMillis()
        // NOSLOP_CREATOR_CARD_V1 (ADR-013): a signed card authenticates itself, so it travels in our own
        // envelope, as the identity this contact knows (D04), and stays shareable for its whole lifetime.
        val ourPub = identityRouter.forPeer(targetPeer.publicKeyB64, targetPeer)?.keys?.publicKeyB64
        for (node in candidates) {
            val card = discovery.getCard(node.publicKeyB64)
            if (card != null && card.expiresAt > now && ourPub != null) {
                dispatchPacket(
                    targetPeer.onionAddress,
                    com.noslop.app.mesh.NetworkPacket(
                        id = UUID.randomUUID().toString(), hops = DiscoveryPolicy.SHARE_HOPS, senderId = ourPub,
                        type = com.noslop.app.mesh.CreatorCard.TYPE,
                        payload = com.noslop.app.util.Json.gson.fromJson(card.cardJson, com.google.gson.JsonElement::class.java)
                    )
                )
            }
            val cached = discovery.getCache(node.publicKeyB64) ?: continue
            try {
                val originalPacket = com.noslop.app.mesh.NetworkPacket.fromJson(cached.packetJson)
                // NOSLOP_DISCOVERY_PRESENCE_V1: the copy used to get a new id and a target, which the
                // author's envelope signature covers, so every receiver dropped it. Only hops changes now.
                val relayed = DiscoveryPolicy.shareableCopy(originalPacket, cached.announcedAt, now) ?: continue
                dispatchPacket(targetPeer.onionAddress, relayed)
            } catch (e: Exception) {
                Logger.warn(TAG, "Failed to share cached discoverable packet: ${e.message}")
            }
        }
    }

    private val lastDmSyncRequests = java.util.concurrent.ConcurrentHashMap<String, Long>()

    suspend fun requestDmSync(peer: Peer) = withContext(Dispatchers.IO) {
        val myKeys = getIdentityForPeer(peer.publicKeyB64) ?: return@withContext
        if (!peer.isTrusted || peer.onionAddress.isBlank()) return@withContext

        val now = System.currentTimeMillis()
        var shouldSkip = false
        lastDmSyncRequests.compute(peer.publicKeyB64) { _, lastReq ->
            if (lastReq != null && now - lastReq < 10_000L) {
                shouldSkip = true
                lastReq
            } else {
                now
            }
        }
        if (shouldSkip) {
            Logger.debug(TAG, "Skipping duplicate DM sync request to ${peer.handle} within 10s window")
            return@withContext
        }

        // NOSLOP_DM_CLEAR_STICKS_V1: after "Clear Chat" the conversation is empty, and since=0 used to ask the
        // contact for its whole history back.
        val since = maxOf(
            messageDao.getLatestReceivedTimestamp(peer.publicKeyB64) ?: 0L,
            com.noslop.app.mesh.DmPacketHandler.dmClearedBefore(db, peer.publicKeyB64)
        )
        val payload = com.noslop.app.mesh.DmSyncRequestPayload(since = since)
        val packet = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = 3,
            senderId = myKeys.publicKeyB64,
            targetUserId = peer.publicKeyB64,
            type = "DM_SYNC_REQUEST",
            payload = com.noslop.app.util.Json.gson.toJsonTree(payload)
        )
        Logger.info(TAG, "Requesting DM sync from ${peer.handle} (since=$since)")
        meshTransport.sendPacket(peer.onionAddress, packet = packet)
    }

    suspend fun requestAllPeersDmSync() = withContext(Dispatchers.IO) {
        val peers = peerDao.getAllPeersList().filter { it.isTrusted && it.onionAddress.isNotBlank() }
        for (peer in peers) {
            flushOutboxForPeer(peer.publicKeyB64, peer.onionAddress, force = true)
            requestDmSync(peer)
        }
    }

    suspend fun requestAllPeersInventorySync() = withContext(Dispatchers.IO) {
        val myKeys = getLocalIdentity() ?: return@withContext
        val peers = peerDao.getAllPeersList().filter { it.isTrusted && it.onionAddress.isNotBlank() }
        for (peer in peers) {
            requestInventorySync(peer)
        }
    }

    suspend fun requestInventorySync(peer: Peer) = withContext(Dispatchers.IO) {
        val me = identityRouter.forPeer(peer.publicKeyB64, peer) ?: return@withContext
        val myKeys = me.keys
        val contactIdentity = db.appSettingDao().getSetting("contact_identity_${peer.publicKeyB64}")
        val isTrustedDirectPeer = peer.isFriend && contactIdentity != "burnable"
        // D04: a creator contact is never told which posts our personal identity wrote.
        val hiddenAuthor = if (me.isCreator) getLocalIdentity()?.publicKeyB64 else null

        val syncCutoff = System.currentTimeMillis() - 365L * 24 * 60 * 60 * 1000L
        val myPub = myKeys.publicKeyB64
        val candidatePosts = postDao.getPostsSince(syncCutoff).filter { post ->
            post.authorPublicKeyB64 != hiddenAuthor &&
            com.noslop.app.mesh.SyncPacketHandler.canSharePost(post, isTrustedDirectPeer, myPub, peer.publicKeyB64)
        }.toMutableList()
        val olderOwnPosts = postDao.getPostsSince(0L).filter { post ->
            post.timestamp <= syncCutoff && post.authorPublicKeyB64 == myPub &&
            com.noslop.app.mesh.SyncPacketHandler.canSharePost(post, isTrustedDirectPeer, myPub, peer.publicKeyB64)
        }
        candidatePosts.addAll(olderOwnPosts)
        val inventory = candidatePosts.map { post ->
            val hashInput = "${post.id}|${post.authorPublicKeyB64}|${post.content}|${post.timestamp}".toByteArray(Charsets.UTF_8)
            val digest = org.bouncycastle.crypto.digests.SHA3Digest(256)
            val hashBytes = ByteArray(digest.digestSize)
            digest.update(hashInput, 0, hashInput.size)
            digest.doFinal(hashBytes, 0)
            val hashHex = hashBytes.joinToString("") { "%02x".format(it) }
            com.noslop.app.mesh.InventoryItem(post.id, hashHex)
        }
        
        val syncReqPay = com.noslop.app.mesh.InventorySyncRequestPayload(inventory = inventory)
        val gson = com.noslop.app.util.Json.gson
        val syncPacket = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = 3,
            senderId = myKeys.publicKeyB64,
            targetUserId = peer.publicKeyB64,
            type = "INVENTORY_SYNC_REQUEST",
            payload = gson.toJsonTree(syncReqPay)
        )
        dispatchPacket(peer.onionAddress, syncPacket)
    }

    suspend fun rejectConnectionRequest(peer: Peer): Boolean = withContext(Dispatchers.IO) {
        val current = peerDao.getPeerByPublicKey(peer.publicKeyB64)
        _incomingRequestFlow.value = null
        // D06: only a pending incoming request can be rejected; a stale notification must never
        // delete an accepted friend or a group-member stub.
        if (current == null || current.relationship != PeerRelationship.INCOMING_PENDING) {
            Logger.warn(TAG, "rejectConnectionRequest ignored for ${peer.publicKeyB64.take(12)}: relationship is ${current?.relationship ?: "absent"}")
            return@withContext false
        }
        // Resolve the identity they addressed BEFORE dropping requested_identity_*: otherwise a
        // request to our burnable identity would be declined by the main one.
        val myKeys = getIdentityForPeer(peer.publicKeyB64)
        peerDao.deletePeer(current)
        db.appSettingDao().removeSetting("requested_identity_${peer.publicKeyB64}")
        // Round A2: their requester keeps probing with this nonce; remember the decision so the
        // probes are answered with the rejection instead of re-asking the user.
        current.pendingNonce?.takeIf { it.isNotBlank() }?.let { declined ->
            db.appSettingDao().insertSetting(AppSetting("declined_request_${peer.publicKeyB64}", declined))
        }

        if (myKeys != null) {
            val packet = buildConnectionRejectedPacket(myKeys, peer.publicKeyB64)
            repositoryScope.launch {
                meshTransport.sendPacket(peer.onionAddress, Constants.MESH_PORT, packet)
            }
        }
        return@withContext true
    }

    /** D07: cancels a request we sent that was never answered (e.g. the peer runs an older version). */
    suspend fun cancelOutgoingRequest(publicKeyB64: String): Boolean = withContext(Dispatchers.IO) {
        val current = peerDao.getPeerByPublicKey(publicKeyB64) ?: return@withContext false
        if (current.relationship != PeerRelationship.OUTGOING_PENDING) return@withContext false
        stopOutgoingRequestPoll(publicKeyB64)
        if (current.isDiscoverable || current.publicKeyB64 == NoSlopRepository.OFFICIAL_CREATOR_PUBKEY) {
            // Keep discoverable nodes listed; just drop the pending state.
            peerDao.insertPeer(current.copy(relationship = PeerRelationship.NONE, pendingNonce = null))
        } else {
            peerDao.deletePeer(current)
        }
        db.appSettingDao().removeSetting("contact_identity_$publicKeyB64")
        pendingOutboxMessages[publicKeyB64]?.let { list ->
            synchronized(list) { list.removeAll { it.type == "CONNECTION_REQUEST" } }
            savePersistedOutbox()
        }
        true
    }

    suspend fun deletePeer(publicKeyB64: String, notifyRemote: Boolean = true) = withContext(Dispatchers.IO) {
        var peer = peerDao.getPeerByPublicKey(publicKeyB64)
        if (peer == null) {
            peer = peerDao.getAllPeersList().find { it.onionAddress.isNotBlank() && (it.onionAddress == publicKeyB64 || it.publicKeyB64 == publicKeyB64) }
        }
        val targetPub = peer?.publicKeyB64 ?: publicKeyB64
        val targetHandle = peer?.handle
        val targetOnion = peer?.onionAddress ?: ""

        val myKeys = getIdentityForPeer(targetPub)
        if (myKeys != null && notifyRemote && targetOnion.isNotBlank()) {
            val timestamp = System.currentTimeMillis()
            val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(myKeys.publicKeyB64, timestamp.toString())
            val signature = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)
            
            val removePayload = com.noslop.app.mesh.PeerRemovedPayload(
                userId = myKeys.publicKeyB64,
                timestamp = timestamp,
                signature = signature
            )
            
            val packet = com.noslop.app.mesh.NetworkPacket(
                id = java.util.UUID.randomUUID().toString(),
                hops = 3,
                senderId = myKeys.publicKeyB64,
                targetUserId = targetPub,
                type = "PEER_REMOVED",
                payload = com.noslop.app.util.Json.gson.toJsonTree(removePayload),
                signature = signature
            )
            
            dispatchPacket(targetOnion, packet)
        }

        if (targetPub == NoSlopRepository.OFFICIAL_CREATOR_PUBKEY) {
            db.appSettingDao().removeSetting("deleted_official_creator")
        }

        com.noslop.app.mesh.GossipService.recordDeletedPeer(targetPub)

        // Collect all media IDs associated with this peer to delete from disk
        val mediaIdsToDelete = mutableListOf<String>()
        try {
            val posts = postDao.getAllPostsList().filter { 
                // D10b: by key only. Anyone can post under the same handle.
                it.authorPublicKeyB64 == targetPub
            }
            posts.forEach { p ->
                p.mediaUrl?.substringAfterLast("/")?.takeIf { it.isNotBlank() }?.let { mediaIdsToDelete.add(it) }
                commentDao.deleteCommentsForPost(p.id)
                reactionDao.deleteReactionsForPost(p.id)
                voteDao.deleteVotesForPost(p.id)
                db.openHelper.writableDatabase.execSQL("DELETE FROM mesh_posts WHERE id = ?", arrayOf(p.id))
            }
            val messages = messageDao.getMessagesWithPeerList(targetPub)
            messages.forEach { m ->
                m.mediaId?.takeIf { it.isNotBlank() }?.let { mediaIdsToDelete.add(it) }
            }
            val comments = commentDao.getCommentsByAuthorList(targetPub)
            comments.forEach { c ->
                c.mediaId?.takeIf { it.isNotBlank() }?.let { mediaIdsToDelete.add(it) }
            }
        } catch (e: Exception) {
            Logger.warn(TAG, "Error collecting media for peer: ${e.message}")
        }

        if (mediaIdsToDelete.isNotEmpty()) {
            com.noslop.app.mesh.MediaManager.deleteMediaFiles(mediaIdsToDelete)
        }

        if (targetPub == NoSlopRepository.OFFICIAL_CREATOR_PUBKEY) {
            // Always restore the default official creator node back to discoverable state
            val pubBytes = try { android.util.Base64.decode(targetPub, android.util.Base64.DEFAULT) } catch (_: Exception) { null }
            val tripcode = if (pubBytes != null) CryptoService.deriveTripcode(pubBytes) else "noslop"
            peerDao.insertPeer(
                Peer(
                    publicKeyB64 = targetPub,
                    handle = "NoSlop",
                    tripcode = tripcode,
                    onionAddress = NoSlopRepository.OFFICIAL_CREATOR_ONION,
                    encPublicKeyB64 = NoSlopRepository.OFFICIAL_CREATOR_ENC_PUBKEY,
                    isTrusted = false,
                    isTemporary = false,
                    isDiscoverable = true,
                    isCreator = true,
                    fundMeLink = "https://donate.stripe.com/dRmfZae1F0jNfPNfFC9fW00",
                    bio = "Official NoSlop Creator Node — The unfiltered pulse of the mesh.",
                    lastSeenAt = System.currentTimeMillis()
                )
            )
        } else if (peer != null) {
            peerDao.deletePeer(peer)
        }
        messageDao.deleteMessagesWithPeer(targetPub)

        try {
            commentDao.deleteCommentsByAuthor(targetPub)
            commentVoteDao.deleteCommentVotesByAuthor(targetPub)
            reactionDao.deleteReactionsByAuthor(targetPub)
            voteDao.deleteVotesByAuthor(targetPub)
            chatReactionDao.deleteChatReactionsByAuthor(targetPub)
            commentReactionDao.deleteCommentReactionsByAuthor(targetPub)
            // D10b: by key only. Anyone can post under the same handle.
            postDao.deletePostsByAuthor(targetPub)
            db.notificationDao().deleteNotificationsBySender(targetPub)
            db.pendingGroupMessageDao().deleteForMember(targetPub)
            db.appSettingDao().removeSetting("contact_identity_$targetPub")
            db.appSettingDao().removeSetting("requested_identity_$targetPub")
            db.appSettingDao().removeSetting("disc_packet_$targetPub")
        } catch (e: Exception) {
            Logger.error(TAG, "Failed to purge peer content: ${e.message}")
        }

        pendingOutboxMessages.remove(targetPub)
        savePersistedOutbox()

        Logger.info(TAG, "Deleted peer and all of their content & media: $targetHandle ($targetPub)")
    }

    fun clearOutbox() {
        pendingOutboxMessages.clear()
        savePersistedOutbox()
    }

    suspend fun onDmAckReceived(msgId: String, senderPub: String) = withContext(Dispatchers.IO) {
        messageDao.updateDeliveryStatus(msgId, "DELIVERED")
        val list = pendingOutboxMessages[senderPub]
        if (list != null) {
            synchronized(list) {
                list.removeAll {
                    val match = it.id == msgId || it.getMessagePayload()?.id == msgId
                    if (match) outboxMeta.remove(outboxKey(it))
                    match
                }
            }
            savePersistedOutbox()
        }
        outboxMeta.remove(msgId)
        packetRetryAttempts.remove(msgId)
        packetLastAttemptTime.remove(msgId)
        meshTransport.repository.triggerDmSync()
        Logger.info(TAG, "DM_ACK processed for msgId $msgId from $senderPub. Marked DELIVERED and removed from outbox.")
    }

    suspend fun sendDirectMessage(
        recipientPubB64: String,
        messageText: String,
        mediaMetadata: com.noslop.app.mesh.MediaMetadata? = null,
        replyToMessageId: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val myKeys = getIdentityForPeer(recipientPubB64) ?: return@withContext false
        val peer = peerDao.getPeerByPublicKey(recipientPubB64) ?: return@withContext false
        // D11 (E1): a DM is sealed to the contact's X25519 key. Without one, fail clearly: the Ed25519
        // identity key used to stand in for it, and the contact could never decrypt that message.
        val recipientEncPub = peer.encPublicKeyB64
        if (recipientEncPub.isBlank()) {
            Logger.error(TAG, "DM not sent: no encryption key is known for this contact")
            return@withContext false
        }

        // Always wrap content with JSON to securely pass metadata over X25519 channel
        val map = mutableMapOf<String, Any>("content" to messageText)
        if (mediaMetadata != null) {
            // D10c: the attachment names the identity this contact knows (the creator for a follower).
            map["media"] = mediaMetadata.copy(originNode = myKeys.onionAddress, ownerId = myKeys.publicKeyB64)
        }
        if (replyToMessageId != null) {
            map["replyTo"] = replyToMessageId
        }
        val contentToSend = com.noslop.app.util.Json.gson.toJson(map)

        val msgId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()

        // C08: DM v2 Directional AAD encryption
        val (ciphertext, nonce) = CryptoService.encryptDMV2(
            plaintext = contentToSend,
            theirEncPubB64 = recipientEncPub,
            myEncPrivB64 = myKeys.encPrivateKeyB64,
            senderEdPub = myKeys.publicKeyB64,
            recipientEdPub = recipientPubB64,
            msgId = msgId,
            groupId = null,
            timestamp = now
        )

        if (ciphertext.isEmpty() || nonce.isEmpty()) {
            Logger.error(TAG, "X25519 + ChaCha20 direct message encryption failed")
            return@withContext false
        }

        // Store locally with initial SENDING status
        val localMsg = ChatMessage(
            id = msgId,
            chatWithPeerPub = recipientPubB64,
            senderPub = myKeys.publicKeyB64,
            ciphertext = ciphertext,
            nonce = nonce,
            timestamp = now,
            mediaId = mediaMetadata?.id,
            mediaType = mediaMetadata?.type,
            replyToMessageId = replyToMessageId,
            isLegacy = false,
            deliveryStatus = "SENDING"
        )
        messageDao.insertMessage(localMsg)
        Logger.info(TAG, "Sent E2EE DM (v2) locally stored", "msgId=${localMsg.id}")
        meshTransport.repository.triggerDmSync()

        // Send to peer onion address if we have it
        val msgPay = com.noslop.app.mesh.EncryptedPayload(
            id = localMsg.id,
            nonce = nonce,
            ciphertext = ciphertext,
            timestamp = localMsg.timestamp,
            v = 2
        )
        val gson = com.noslop.app.util.Json.gson
        val payloadJson = gson.toJsonTree(msgPay)
        val packet = com.noslop.app.mesh.NetworkPacket(
            id = localMsg.id,
            hops = 3,
            senderId = myKeys.publicKeyB64,
            targetUserId = recipientPubB64,
            type = "MESSAGE",
            payload = payloadJson
        )

        // C18: Enqueue in persistent outbox until DM_ACK arrives
        enqueuePendingDm(recipientPubB64, packet)

        dispatchPacket(peer.onionAddress, packet)

        true
    }

    suspend fun markMessagesAsRead(peerPub: String) = withContext(Dispatchers.IO) {
        messageDao.markAsRead(peerPub)
    }

    suspend fun composeAndBroadcastComment(
        postId: String,
        content: String,
        parentCommentId: String? = null,
        mediaMetadata: com.noslop.app.mesh.MediaMetadata? = null
    ): Boolean = withContext(Dispatchers.IO) {
        // D04: on our own creator posts, and on posts by peers who know us as a creator, we comment as the
        // creator (it used to be the personal identity, handle and avatar on every comment).
        val me = identityRouter.forPostAuthor(postDao.getPostById(postId)?.authorPublicKeyB64) ?: return@withContext false
        val myKeys = me.keys
        val handle = me.handle
        val timestamp = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val avatarB64 = me.avatarB64

        val mediaHash = mediaMetadata?.sha256
        val payload = if (mediaHash != null) {
            com.noslop.app.crypto.CryptoService.encodeForSigning(
                postId, id, content, timestamp.toString(), avatarB64, mediaHash
            )
        } else {
            com.noslop.app.crypto.CryptoService.encodeForSigning(
                postId, id, content, timestamp.toString(), avatarB64
            )
        }
        val signature = CryptoService.sign(payload, myKeys.privateKeyB64)

        val commentData = com.noslop.app.mesh.CommentData(
            id = id,
            authorId = myKeys.publicKeyB64,
            authorName = handle,
            authorAvatarB64 = avatarB64,
            content = content,
            timestamp = timestamp,
            signature = signature,
            mediaId = mediaMetadata?.id,
            mediaType = mediaMetadata?.type,
            // D10c: the attachment names the identity that comments (the creator on creator posts).
            mediaMetadata = mediaMetadata?.copy(originNode = myKeys.onionAddress, ownerId = myKeys.publicKeyB64)
        )

        val commentPay = com.noslop.app.mesh.CommentPayload(
            postId = postId,
            comment = commentData,
            parentCommentId = parentCommentId
        )

        val existingPost = postDao.getPostById(postId)
        val packet = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = if (existingPost?.privacy == "friends") 1 else 6,
            senderId = myKeys.publicKeyB64,
            type = "COMMENT",
            payload = com.noslop.app.util.Json.gson.toJsonTree(commentPay),
            signature = signature
        )

        val localComment = MeshComment(
            id = id,
            postId = postId,
            authorPublicKeyB64 = myKeys.publicKeyB64,
            authorHandle = handle,
            authorAvatarB64 = avatarB64,
            content = content,
            timestamp = timestamp,
            signature = signature,
            parentCommentId = parentCommentId,
            mediaId = mediaMetadata?.id,
            mediaType = mediaMetadata?.type
        )

        commentDao.insertComment(localComment)
        meshTransport.repository.recordMediaDigest(mediaMetadata?.id, mediaMetadata?.sha256)
        
        // Always broadcast comments on mesh posts (if we are commenting, the post is already tracked locally).
        // If we want to support isBridging for comments later, we can add it here.
        com.noslop.app.mesh.GossipService.broadcast(packet)
        true
    }

    suspend fun editComment(commentId: String, newContent: String): Boolean = withContext(Dispatchers.IO) {
        val myKeys = getLocalIdentity() ?: return@withContext false
        val burnableKeys = getBurnableIdentity()
        val existing = commentDao.getCommentById(commentId) ?: return@withContext false

        val signingKey = when (existing.authorPublicKeyB64) {
            myKeys.publicKeyB64 -> myKeys
            burnableKeys?.publicKeyB64 -> burnableKeys
            else -> return@withContext false
        }

        // D04: the avatar of the identity that wrote the comment.
        val avatarB64 = identityRouter.forKey(signingKey.publicKeyB64)?.avatarB64
        val timestamp = System.currentTimeMillis()

        var payloadToSign = "${existing.postId}|${commentId}|$newContent|$timestamp"
        if (avatarB64 != null) {
            payloadToSign += "|$avatarB64"
        }
        val signature = CryptoService.sign(payloadToSign, signingKey.privateKeyB64)

        val editPay = com.noslop.app.mesh.EditCommentPayload(
            postId = existing.postId,
            commentId = commentId,
            authorId = signingKey.publicKeyB64,
            authorAvatarB64 = avatarB64,
            content = newContent,
            timestamp = timestamp,
            signature = signature
        )

        commentDao.updateCommentContent(commentId, newContent, timestamp, signature)

        val existingPost = postDao.getPostById(existing.postId)
        val packet = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = if (existingPost?.privacy == "friends") 1 else 6,
            senderId = signingKey.publicKeyB64,
            type = "EDIT_COMMENT",
            payload = com.noslop.app.util.Json.gson.toJsonTree(editPay),
            signature = signature
        )

        com.noslop.app.mesh.GossipService.broadcast(packet)
        Logger.info(TAG, "Edited comment $commentId and broadcasted EDIT_COMMENT")
        true
    }

    suspend fun deleteComment(commentId: String): Boolean = withContext(Dispatchers.IO) {
        val myKeys = getLocalIdentity() ?: return@withContext false
        val burnableKeys = getBurnableIdentity()
        val existing = commentDao.getCommentById(commentId) ?: return@withContext false

        val signingKey = when (existing.authorPublicKeyB64) {
            myKeys.publicKeyB64 -> myKeys
            burnableKeys?.publicKeyB64 -> burnableKeys
            else -> return@withContext false
        }

        val timestamp = System.currentTimeMillis()
        val payloadToSign = "${existing.postId}|${commentId}|${signingKey.publicKeyB64}|$timestamp"
        val signature = CryptoService.sign(payloadToSign, signingKey.privateKeyB64)

        val deletePay = com.noslop.app.mesh.DeleteCommentPayload(
            postId = existing.postId,
            commentId = commentId,
            authorId = signingKey.publicKeyB64,
            timestamp = timestamp,
            signature = signature
        )

        // P1-A: tombstoned, so a COMMENT replayed back to us (e.g. in a sync reply) cannot restore it.
        commentDao.deleteCommentWithTombstone(commentId, signingKey.publicKeyB64, timestamp)

        val existingPost = postDao.getPostById(existing.postId)
        val packet = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = if (existingPost?.privacy == "friends") 1 else 6,
            senderId = signingKey.publicKeyB64,
            type = "DELETE_COMMENT",
            payload = com.noslop.app.util.Json.gson.toJsonTree(deletePay),
            signature = signature
        )

        com.noslop.app.mesh.GossipService.broadcast(packet)
        Logger.info(TAG, "Deleted comment $commentId and broadcasted DELETE_COMMENT")
        true
    }

    suspend fun reactToMeshPost(postId: String, reactionType: String, isBridging: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        // E4 (D04 leftover): a reaction is made by the identity that comments on this post
        // (IdentityRouter.forPostAuthor): the creator identity on our own creator posts and on posts by
        // peers who know us as a creator, the personal one otherwise. It used to be the personal identity
        // on every post, and relays carried it to creator contacts. Taking a reaction back always goes out
        // from the identity that made it.
        val madeBy = ownIdentityWith { pub -> reactionDao.getReactionById("${postId}_${pub}_$reactionType") != null }
        val myKeys = madeBy ?: identityRouter.forPostAuthor(postDao.getPostById(postId)?.authorPublicKeyB64)?.keys
            ?: return@withContext false

        val reactionId = "${postId}_${myKeys.publicKeyB64}_$reactionType"
        val action = if (madeBy != null) "remove" else "add"

        val timestamp = System.currentTimeMillis()
        val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(postId, reactionType, myKeys.publicKeyB64, timestamp.toString())
        val signature = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)

        val reactionPayload = com.noslop.app.mesh.ReactionPayload(
            postId = postId,
            reactionType = reactionType,
            authorId = myKeys.publicKeyB64,
            timestamp = timestamp,
            signature = signature,
            action = action
        )

        val existingPost = postDao.getPostById(postId)
        val packet = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = if (existingPost?.privacy == "friends") 1 else 6,
            senderId = myKeys.publicKeyB64,
            type = "REACTION",
            payload = com.noslop.app.util.Json.gson.toJsonTree(reactionPayload),
            signature = signature
        )

        engagementOrdering.applyLocal(EngagementOrdering.KIND_REACTION, reactionId, timestamp, isRemove = action == "remove") {
            if (action == "remove") {
                reactionDao.deleteReactionById(reactionId)
            } else {
                val localReaction = MeshReaction(
                    id = reactionId,
                    postId = postId,
                    authorPublicKeyB64 = myKeys.publicKeyB64,
                    reactionType = reactionType,
                    timestamp = timestamp,
                    signature = signature
                )
                reactionDao.insertReaction(localReaction)
            }
        }
        
        com.noslop.app.mesh.GossipService.broadcast(packet)
        true
    }

    suspend fun voteToMeshPost(postId: String, voteType: String): Boolean = withContext(Dispatchers.IO) {
        // E4 (D04 leftover): the identity that comments on this post, as for reactions (reactToMeshPost).
        val madeBy = ownIdentityWith { pub -> voteDao.getVoteById("${postId}_${pub}_$voteType") != null }
        val myKeys = madeBy ?: identityRouter.forPostAuthor(postDao.getPostById(postId)?.authorPublicKeyB64)?.keys
            ?: return@withContext false

        val voteId = "${postId}_${myKeys.publicKeyB64}_$voteType"
        val action = if (madeBy != null) "remove" else "add"

        val timestamp = System.currentTimeMillis()
        val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(postId, voteType, myKeys.publicKeyB64, timestamp.toString())
        val signature = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)

        val votePayload = com.noslop.app.mesh.VotePayload(
            postId = postId,
            voteType = voteType,
            authorId = myKeys.publicKeyB64,
            timestamp = timestamp,
            signature = signature,
            action = action
        )

        val existingPost = postDao.getPostById(postId)
        val packet = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = if (existingPost?.privacy == "friends") 1 else 6,
            senderId = myKeys.publicKeyB64,
            type = "VOTE",
            payload = com.noslop.app.util.Json.gson.toJsonTree(votePayload),
            signature = signature
        )

        engagementOrdering.applyLocal(EngagementOrdering.KIND_VOTE, voteId, timestamp, isRemove = action == "remove") {
            if (action == "remove") {
                voteDao.deleteVoteById(voteId)
            } else {
                val localVote = MeshVote(
                    id = voteId,
                    postId = postId,
                    authorPublicKeyB64 = myKeys.publicKeyB64,
                    voteType = voteType,
                    timestamp = timestamp,
                    signature = signature
                )
                voteDao.insertVote(localVote)
            }
        }

        com.noslop.app.mesh.GossipService.broadcast(packet)
        true
    }

    /**
     * E4: the one of our identities (personal first, then the secondary one) whose public key satisfies
     * [hasMade], or null. Used to find which identity made a reaction or vote that is being taken back.
     */
    private suspend fun ownIdentityWith(hasMade: suspend (String) -> Boolean): CryptoService.IdentityKeys? {
        for (keys in listOfNotNull(getLocalIdentity(), getBurnableIdentity())) {
            if (hasMade(keys.publicKeyB64)) return keys
        }
        return null
    }

    /** E4: the author of the post that [commentId] belongs to, when both are stored. */
    private suspend fun postAuthorOfComment(commentId: String): String? =
        commentDao.getCommentById(commentId)?.postId?.let { postDao.getPostById(it) }?.authorPublicKeyB64

    suspend fun reactToFeedItem(item: FeedItem) {
        reactToFeedItemWithType(item, "like")
    }

    suspend fun reactToFeedItemWithType(item: FeedItem, reactionType: String): Boolean = withContext(Dispatchers.IO) {
        // Derive deterministic Post ID for clearnet URL
        val clearnetUrl = item.url ?: return@withContext false
        val digest = org.bouncycastle.crypto.digests.SHA3Digest(256)
        val hash = ByteArray(digest.digestSize)
        val urlBytes = clearnetUrl.toByteArray()
        digest.update(urlBytes, 0, urlBytes.size)
        digest.doFinal(hash, 0)
        val anchorId = "clearnet_" + hash.joinToString("") { "%02x".format(it) }.take(16)

        val isNegative = reactionType in setOf("downvote", "slop", "vomit", "clown", "noslop")

        // Ensure anchor post exists locally and on mesh
        val existingCount = postDao.hasPost(anchorId)
        if (existingCount == 0) {
            if (isNegative) {
                Logger.info(TAG, "Negative reaction to clearnet item. Skipping mesh broadcast to prevent spam.")
                return@withContext false
            }
            
            composeAndBroadcastPost(
                content = "🔥 Shared Clearnet Post: ${item.title}",
                clearnetUrl = clearnetUrl,
                clearnetTitle = item.title,
                clearnetThumbnailUrl = item.thumbnailUrl,
                clearnetMediaType = item.mediaType,
                postIdOverride = anchorId
            )
        }

        if (reactionType != "bridge_only") {
            reactToMeshPost(anchorId, reactionType, existingCount == 0)
        } else {
            true
        }
}

    suspend fun reactToChat(messageId: String, reactionType: String, recipientPubB64: String): Boolean = withContext(Dispatchers.IO) {
        val myKeys = getIdentityForPeer(recipientPubB64) ?: return@withContext false
        val reactionId = "${messageId}_${myKeys.publicKeyB64}_$reactionType"
        val existingReaction = chatReactionDao.getReactionById(reactionId)
        val action = if (existingReaction != null) "remove" else "add"
        val timestamp = System.currentTimeMillis()
        
        val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(messageId, reactionType, myKeys.publicKeyB64, timestamp.toString())
        val signature = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)

        val reactionPayload = com.noslop.app.mesh.ChatReactionPayload(
            messageId = messageId,
            reactionType = reactionType,
            authorId = myKeys.publicKeyB64,
            timestamp = timestamp,
            signature = signature,
            action = action
        )

        engagementOrdering.applyLocal(EngagementOrdering.KIND_CHAT_REACTION, reactionId, timestamp, isRemove = action == "remove") {
            if (action == "remove") {
                chatReactionDao.deleteReactionById(reactionId)
            } else {
                val localReaction = ChatReaction(
                    id = reactionId,
                    messageId = messageId,
                    authorPublicKeyB64 = myKeys.publicKeyB64,
                    reactionType = reactionType,
                    timestamp = timestamp,
                    signature = signature
                )
                chatReactionDao.insertReaction(localReaction)
            }
        }

        val peer = peerDao.getPeerByPublicKey(recipientPubB64)
        if (peer != null) {
            val packet = com.noslop.app.mesh.NetworkPacket(
                id = UUID.randomUUID().toString(),
                hops = 3,
                senderId = myKeys.publicKeyB64,
                targetUserId = recipientPubB64,
                type = "CHAT_REACTION",
                payload = com.noslop.app.util.Json.gson.toJsonTree(reactionPayload),
                signature = signature
            )
            repositoryScope.launch {
                meshTransport.sendPacket(peer.onionAddress, Constants.MESH_PORT, packet)
            }
        }
        true
    }

    suspend fun reactToGroupChat(messageId: String, reactionType: String, groupId: String): Boolean = withContext(Dispatchers.IO) {
        val myKeys = getLocalIdentity() ?: return@withContext false
        val burnableKeys = getBurnableIdentity()
        val group = db.groupChatDao().getGroupChatById(groupId) ?: return@withContext false

        // Determine which identity we are known by in this group:
        // If our burnable key is in the group members or admin, use burnable; if open group, use burnable; else main.
        val parsedMembers: List<String> = try {
            com.noslop.app.util.Json.gson.fromJson(group.membersJson, Array<String>::class.java).toList()
        } catch (e: Exception) { emptyList() }
        // R3: the identity that is actually a member (see NoSlopRepository.groupMemberIdentity). An open
        // group no longer switches to the burnable identity when the main key is the member key.
        val senderKeys = if (burnableKeys != null && group.adminPublicKeyB64 == burnableKeys.publicKeyB64) {
            burnableKeys
        } else {
            NoSlopRepository.groupMemberIdentity(parsedMembers, group.allowMemberInvites, myKeys, burnableKeys)
        }

        val reactionId = "${messageId}_${senderKeys.publicKeyB64}_$reactionType"
        val existingReaction = chatReactionDao.getReactionById(reactionId)
        val action = if (existingReaction != null) "remove" else "add"
        val timestamp = System.currentTimeMillis()
        
        val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(messageId, reactionType, senderKeys.publicKeyB64, timestamp.toString())
        val signature = CryptoService.sign(payloadToSign, senderKeys.privateKeyB64)

        val reactionPayload = com.noslop.app.mesh.ChatReactionPayload(
            messageId = messageId,
            reactionType = reactionType,
            authorId = senderKeys.publicKeyB64,
            timestamp = timestamp,
            signature = signature,
            action = action,
            groupId = groupId
        )

        engagementOrdering.applyLocal(EngagementOrdering.KIND_CHAT_REACTION, reactionId, timestamp, isRemove = action == "remove") {
            if (action == "remove") {
                chatReactionDao.deleteReactionById(reactionId)
            } else {
                val localReaction = ChatReaction(
                    id = reactionId,
                    messageId = messageId,
                    authorPublicKeyB64 = senderKeys.publicKeyB64,
                    reactionType = reactionType,
                    timestamp = timestamp,
                    signature = signature
                )
                chatReactionDao.insertReaction(localReaction)
            }
        }

        val memberPubs: List<String> = try {
            com.noslop.app.util.Json.gson.fromJson(group.membersJson, Array<String>::class.java).toList()
        } catch (e: Exception) { emptyList() }

        val allMembers = (memberPubs + group.adminPublicKeyB64).distinct()
        for (memberPub in allMembers) {
            if (memberPub == senderKeys.publicKeyB64 || memberPub == myKeys.publicKeyB64) continue
            val peer = peerDao.getPeerByPublicKey(memberPub)
            if (peer != null && peer.onionAddress.isNotBlank()) {
                val directPacket = com.noslop.app.mesh.NetworkPacket(
                    id = UUID.randomUUID().toString(),
                    hops = 3,
                    senderId = senderKeys.publicKeyB64,
                    targetUserId = null, // Group reactions belong to the group, not a single user
                    type = "CHAT_REACTION",
                    payload = com.noslop.app.util.Json.gson.toJsonTree(reactionPayload),
                    signature = signature
                )
                repositoryScope.launch {
                    meshTransport.sendPacket(peer.onionAddress, Constants.MESH_PORT, directPacket)
                }
            }
        }
        // Broadcast single mesh-wide gossip packet so indirect/relay members receive the reaction
        val gossipPacket = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = 6,
            senderId = senderKeys.publicKeyB64,
            targetUserId = null,
            type = "CHAT_REACTION",
            payload = com.noslop.app.util.Json.gson.toJsonTree(reactionPayload),
            signature = signature
        )
        com.noslop.app.mesh.GossipService.broadcast(gossipPacket)
        meshTransport.repository.triggerDmSync()
        true
    }

    suspend fun reactToComment(commentId: String, reactionType: String): Boolean = withContext(Dispatchers.IO) {
        // E4 (D04 leftover): the identity that comments on the post this comment belongs to (it used to be
        // the personal identity everywhere). Taking a reaction back goes out from the identity that made it.
        val madeBy = ownIdentityWith { pub -> commentReactionDao.getReactionById("${commentId}_${pub}_$reactionType") != null }
        val myKeys = madeBy ?: identityRouter.forPostAuthor(postAuthorOfComment(commentId))?.keys
            ?: return@withContext false
        val reactionId = "${commentId}_${myKeys.publicKeyB64}_$reactionType"
        val action = if (madeBy != null) "remove" else "add"
        val timestamp = System.currentTimeMillis()
        
        val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(
            commentId, reactionType, myKeys.publicKeyB64, timestamp.toString()
        )
        val signature = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)

        val reactionPayload = com.noslop.app.mesh.CommentReactionPayload(
            commentId = commentId,
            reactionType = reactionType,
            authorId = myKeys.publicKeyB64,
            timestamp = timestamp,
            signature = signature,
            action = action
        )

        val existingComment = commentDao.getCommentById(commentId)
        val existingPost = existingComment?.postId?.let { postDao.getPostById(it) }

        engagementOrdering.applyLocal(EngagementOrdering.KIND_COMMENT_REACTION, reactionId, timestamp, isRemove = action == "remove") {
            if (action == "remove") {
                commentReactionDao.deleteReactionById(reactionId)
            } else {
                val localReaction = com.noslop.app.data.CommentReaction(
                    id = reactionId,
                    commentId = commentId,
                    authorPublicKeyB64 = myKeys.publicKeyB64,
                    reactionType = reactionType,
                    timestamp = timestamp,
                    signature = signature
                )
                commentReactionDao.insertReaction(localReaction)
            }
        }

        val packet = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = if (existingPost?.privacy == "friends") 1 else 6,
            senderId = myKeys.publicKeyB64,
            type = "COMMENT_REACTION",
            payload = com.noslop.app.util.Json.gson.toJsonTree(reactionPayload),
            signature = signature
        )
        com.noslop.app.mesh.GossipService.broadcast(packet)
        true
    }

    suspend fun voteToComment(commentId: String, voteType: String): Boolean = withContext(Dispatchers.IO) {
        // E4 (D04 leftover): as reactToComment.
        val madeBy = ownIdentityWith { pub -> commentVoteDao.getVoteById("${commentId}_${pub}_$voteType") != null }
        val myKeys = madeBy ?: identityRouter.forPostAuthor(postAuthorOfComment(commentId))?.keys
            ?: return@withContext false

        val voteId = "${commentId}_${myKeys.publicKeyB64}_$voteType"
        val action = if (madeBy != null) "remove" else "add"

        val timestamp = System.currentTimeMillis()
        val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(commentId, voteType, myKeys.publicKeyB64, timestamp.toString())
        val signature = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)

        val votePayload = com.noslop.app.mesh.CommentVotePayload(
            commentId = commentId,
            voteType = voteType,
            authorId = myKeys.publicKeyB64,
            timestamp = timestamp,
            signature = signature,
            action = action
        )

        val existingComment = commentDao.getCommentById(commentId)
        val existingPost = existingComment?.postId?.let { postDao.getPostById(it) }
        val packet = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = if (existingPost?.privacy == "friends") 1 else 6,
            senderId = myKeys.publicKeyB64,
            type = "COMMENT_VOTE",
            payload = com.noslop.app.util.Json.gson.toJsonTree(votePayload),
            signature = signature
        )

        engagementOrdering.applyLocal(EngagementOrdering.KIND_COMMENT_VOTE, voteId, timestamp, isRemove = action == "remove") {
            if (action == "remove") {
                commentVoteDao.deleteVoteById(voteId)
            } else {
                val localVote = com.noslop.app.data.CommentVote(
                    id = voteId,
                    commentId = commentId,
                    authorPublicKeyB64 = myKeys.publicKeyB64,
                    voteType = voteType,
                    timestamp = timestamp,
                    signature = signature
                )
                commentVoteDao.insertVote(localVote)
            }
        }

        com.noslop.app.mesh.GossipService.broadcast(packet)
        true
    }

    suspend fun broadcastIdentityUpdate(newHandle: String): Boolean = withContext(Dispatchers.IO) {
        val myKeys = getLocalIdentity() ?: return@withContext false
        val userProfile = getUserProfile()
        val avatarB64 = userProfile.avatarB64
        val bio = userProfile.bio
        val timestamp = System.currentTimeMillis()
        val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(
            myKeys.publicKeyB64, newHandle, timestamp.toString(), avatarB64, bio
        )
        val signature = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)

        val updatePayload = com.noslop.app.mesh.IdentityUpdatePayload(
            userId = myKeys.publicKeyB64,
            handle = newHandle,
            authorAvatarB64 = avatarB64,
            bio = bio.takeIf { it.isNotBlank() },
            timestamp = timestamp,
            signature = signature
        )
        val packet = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = 6,
            senderId = myKeys.publicKeyB64,
            type = "IDENTITY_UPDATE",
            payload = com.noslop.app.util.Json.gson.toJsonTree(updatePayload),
            signature = signature
        )
        com.noslop.app.mesh.GossipService.broadcast(packet)
        true
    }

    /**
     * D04: tells the creator identity's contacts about a changed creator profile. Signed by the creator
     * key over the same fields as [broadcastIdentityUpdate]; GossipService sends it to creator contacts
     * only.
     */
    suspend fun broadcastCreatorIdentityUpdate(): Boolean = withContext(Dispatchers.IO) {
        val creator = identityRouter.creator() ?: return@withContext false
        val timestamp = System.currentTimeMillis()
        val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(
            creator.publicKeyB64, creator.handle, timestamp.toString(), creator.avatarB64, creator.bio
        )
        val signature = CryptoService.sign(payloadToSign, creator.keys.privateKeyB64)
        val updatePayload = com.noslop.app.mesh.IdentityUpdatePayload(
            userId = creator.publicKeyB64,
            handle = creator.handle,
            authorAvatarB64 = creator.avatarB64,
            bio = creator.bio,
            timestamp = timestamp,
            signature = signature
        )
        com.noslop.app.mesh.GossipService.broadcast(
            com.noslop.app.mesh.NetworkPacket(
                id = UUID.randomUUID().toString(),
                hops = 6,
                senderId = creator.publicKeyB64,
                type = "IDENTITY_UPDATE",
                payload = com.noslop.app.util.Json.gson.toJsonTree(updatePayload),
                signature = signature
            )
        )
        true
    }

    suspend fun broadcastUserExit(): Boolean = withContext(Dispatchers.IO) {
        val myKeys = getLocalIdentity() ?: return@withContext false
        val timestamp = System.currentTimeMillis()

        val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(myKeys.publicKeyB64, timestamp.toString())
        val signature = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)

        val exitPayload = com.noslop.app.mesh.UserExitPayload(
            userId = myKeys.publicKeyB64,
            timestamp = timestamp,
            signature = signature
        )
        val packet = com.noslop.app.mesh.NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = 6,
            senderId = myKeys.publicKeyB64,
            type = "USER_EXIT",
            payload = com.noslop.app.util.Json.gson.toJsonTree(exitPayload),
            signature = signature
        )
        com.noslop.app.mesh.GossipService.broadcast(packet)
        true
    }

    fun broadcastUserExitAsync() {
        repositoryScope.launch {
            try {
                kotlinx.coroutines.withTimeoutOrNull(3000L) {
                    broadcastUserExit()
                }
            } catch (e: Exception) {
                Logger.error(TAG, "Failed to broadcast USER_EXIT: ${e.message}")
            }
        }
    }



    suspend fun deleteDirectMessages(messageIds: List<String>, peerPubB64: String): Boolean = withContext(Dispatchers.IO) {
        val myKeys = getIdentityForPeer(peerPubB64) ?: return@withContext false
        val peer = peerDao.getPeerByPublicKey(peerPubB64) ?: return@withContext false
        
        for (messageId in messageIds) {
            val msg = messageDao.getMessageById(messageId)
            if (msg != null && msg.senderPub == myKeys.publicKeyB64) {
                // If it's our own message, broadcast DELETE_MESSAGE
                val timestamp = System.currentTimeMillis()
                val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(messageId, myKeys.publicKeyB64, timestamp.toString())
                val signature = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)
                
                val deletePay = com.noslop.app.mesh.DeleteMessagePayload(
                    messageId = messageId,
                    authorId = myKeys.publicKeyB64,
                    timestamp = timestamp,
                    signature = signature
                )
                val packet = com.noslop.app.mesh.NetworkPacket(
                    id = java.util.UUID.randomUUID().toString(),
                    hops = 3,
                    senderId = myKeys.publicKeyB64,
                    targetUserId = peerPubB64,
                    type = "DELETE_MESSAGE",
                    payload = com.noslop.app.util.Json.gson.toJsonTree(deletePay),
                    signature = signature
                )
                
                messageDao.deleteMessageByIdAndSender(messageId, myKeys.publicKeyB64)
                dispatchPacket(peer.onionAddress, packet)
                kotlinx.coroutines.delay(300L) // Pace to prevent Tor TCP saturation
            } else if (msg != null) {
                // If it's their message, we can only delete it locally
                messageDao.deleteMessageByIdAndSender(messageId, peerPubB64)
            }
        }
        meshTransport.repository.triggerDmSync()
        true
    }

    suspend fun purgeOrphanedPeerContent() = withContext(Dispatchers.IO) {
        try {
            val myKeys = getLocalIdentity()
            val burnableKeys = getBurnableIdentity()
            val connectedPeers = peerDao.getAllPeersList()

            val validPubKeys = mutableSetOf<String>()
            myKeys?.publicKeyB64?.let { validPubKeys.add(it) }
            burnableKeys?.publicKeyB64?.let { validPubKeys.add(it) }
            if (peerDao.getPeerByPublicKey(NoSlopRepository.OFFICIAL_CREATOR_PUBKEY) != null) {
                validPubKeys.add(NoSlopRepository.OFFICIAL_CREATOR_PUBKEY)
            }
            connectedPeers.forEach { validPubKeys.add(it.publicKeyB64) }

            // D10b: by key only. A stranger posting under a contact's (or our) handle is not kept.
            val allPosts = postDao.getAllPostsList()
            val orphanedPosts = allPosts.filter { post -> post.authorPublicKeyB64 !in validPubKeys }

            if (orphanedPosts.isNotEmpty()) {
                val mediaIdsToDelete = mutableListOf<String>()
                for (post in orphanedPosts) {
                    post.mediaUrl?.substringAfterLast("/")?.takeIf { it.isNotBlank() }?.let { mediaIdsToDelete.add(it) }
                    commentDao.deleteCommentsForPost(post.id)
                    reactionDao.deleteReactionsForPost(post.id)
                    voteDao.deleteVotesForPost(post.id)
                    db.openHelper.writableDatabase.execSQL("DELETE FROM mesh_posts WHERE id = ?", arrayOf(post.id))
                }
                if (mediaIdsToDelete.isNotEmpty()) {
                    com.noslop.app.mesh.MediaManager.deleteMediaFiles(mediaIdsToDelete)
                }
                Logger.info(TAG, "Rubbish dump: Purged ${orphanedPosts.size} orphaned mesh posts from disconnected peers")
            }
        } catch (e: Exception) {
            Logger.warn(TAG, "Error in purgeOrphanedPeerContent: ${e.message}")
        }
    }

    suspend fun clearChat(peerPubB64: String) = withContext(Dispatchers.IO) {
        // D04: without the identity this contact knows (creator identity gone) nothing is announced, but
        // the chat is still cleared locally.
        val myKeys = getIdentityForPeer(peerPubB64)
        val peer = peerDao.getPeerByPublicKey(peerPubB64) ?: return@withContext
        // NOSLOP_DM_CLEAR_STICKS_V1: remember when, so the next DM sync or a re-send does not bring it all back.
        db.appSettingDao().insertSetting(
            AppSetting(com.noslop.app.mesh.DmPacketHandler.DM_CLEARED_BEFORE_PREFIX + peerPubB64, System.currentTimeMillis().toString())
        )
        
        val messages = messageDao.getMessagesWithPeerList(peerPubB64)
        for (msg in messages) {
            if (myKeys != null && msg.senderPub == myKeys.publicKeyB64) {
                val timestamp = System.currentTimeMillis()
                val payloadToSign = com.noslop.app.crypto.CryptoService.encodeForSigning(msg.id, myKeys.publicKeyB64, timestamp.toString())
                val signature = CryptoService.sign(payloadToSign, myKeys.privateKeyB64)
                
                val deletePay = com.noslop.app.mesh.DeleteMessagePayload(
                    messageId = msg.id,
                    authorId = myKeys.publicKeyB64,
                    timestamp = timestamp,
                    signature = signature
                )
                val packet = com.noslop.app.mesh.NetworkPacket(
                    id = java.util.UUID.randomUUID().toString(),
                    hops = 3,
                    senderId = myKeys.publicKeyB64,
                    targetUserId = peerPubB64,
                    type = "DELETE_MESSAGE",
                    payload = com.noslop.app.util.Json.gson.toJsonTree(deletePay),
                    signature = signature
                )
                dispatchPacket(peer.onionAddress, packet)
                kotlinx.coroutines.delay(300L) // Pace to prevent Tor TCP saturation
            }
        }
        
        // Delete all locally regardless of sender
        messageDao.deleteMessagesWithPeer(peerPubB64)
        meshTransport.repository.triggerDmSync()
    }
}

/** D10c: the identity an edited post moves to (see MeshSocialRepository.identityMoveFor). */
enum class IdentityMove { TO_CREATOR, TO_PERSONAL }
