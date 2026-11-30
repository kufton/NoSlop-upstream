// FILE: app/src/main/java/com/noslop/app/mesh/DmPacketHandler.kt
package com.noslop.app.mesh

import com.noslop.app.data.*
import com.noslop.app.crypto.CryptoService
import com.noslop.app.debug.Logger
import com.noslop.app.util.Constants
import java.util.*
import kotlinx.coroutines.launch

/**
 * Handles incoming DM mesh packets (handleDirectMessage).
 *
 * Extracted from the monolithic MeshPacketHandler (Phase 0, Stage 0.3) into one handler per packet
 * domain behind a dispatcher. Constructed with (repo, db) like the original; method bodies are a
 * verbatim move (ADR-004). The dispatcher routes by packet type; this class owns the per-type logic.
 */
class DmPacketHandler(
    private val repo: NoSlopRepository,
    private val db: NoSlopDatabase
) {
    private val TAG = "MESH_HANDLER"
    private val peerDao = db.peerDao()
    private val messageDao = db.messageDao()
    private val notificationDao = db.notificationDao()
    private val lastAutoConnRequests = java.util.concurrent.ConcurrentHashMap<String, Long>()

    companion object {
        private const val MAX_SEEN_CACHE = 5000
        private val seenV2Messages: MutableSet<String> = java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(
                object : java.util.LinkedHashMap<String, Boolean>(100, 0.75f, true) {
                    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean {
                        return size > MAX_SEEN_CACHE
                    }
                }
            )
        )

        /**
         * D05: AppSetting prefix marking a key that has proved it speaks DM v2 (a v2 message or an
         * authenticated DM_ACK from it, or a v2-signed handshake). Legacy v1 DMs from such a key are
         * refused: v1 binds neither the message id nor the direction, so a relay could reflect or
         * re-label captured traffic. Kept in app settings rather than on the peer row so no peer
         * rewrite can reset it.
         */
        const val DM_V2_SEEN_PREFIX = "dm_v2_seen_"

        /** D05: AppSetting prefix marking a key that sent us a domain-separated DM_ACK (so it reads them). */
        const val DM_ACK_V3_PREFIX = "dm_ack_v3_"

        /** The plaintext every DM_ACK carries; anything else is not an acknowledgement. */
        internal const val ACK_PLAINTEXT = "ACK"

        suspend fun markDmV2Seen(db: NoSlopDatabase, peerPub: String) {
            if (peerPub.isBlank()) return
            val key = DM_V2_SEEN_PREFIX + peerPub
            if (db.appSettingDao().getSetting(key) == null) {
                db.appSettingDao().insertSetting(AppSetting(key, System.currentTimeMillis().toString()))
            }
        }

        suspend fun isDmV2Seen(db: NoSlopDatabase, peerPub: String): Boolean =
            db.appSettingDao().getSetting(DM_V2_SEEN_PREFIX + peerPub) != null

        suspend fun markAckV3Peer(db: NoSlopDatabase, peerPub: String) {
            val key = DM_ACK_V3_PREFIX + peerPub
            if (db.appSettingDao().getSetting(key) == null) {
                db.appSettingDao().insertSetting(AppSetting(key, System.currentTimeMillis().toString()))
            }
        }

        suspend fun isAckV3Peer(db: NoSlopDatabase, peerPub: String): Boolean =
            db.appSettingDao().getSetting(DM_ACK_V3_PREFIX + peerPub) != null

        // NOSLOP_DM_CLEAR_STICKS_V1 (§16.65): "Clear Chat" records when; older copies (the contact's DM sync
        // answer, re-sends, the Hub) are acknowledged but not stored again.
        const val DM_CLEARED_BEFORE_PREFIX = "dm_cleared_before_"

        suspend fun dmClearedBefore(db: NoSlopDatabase, peerPub: String): Long =
            db.appSettingDao().getSetting(DM_CLEARED_BEFORE_PREFIX + peerPub)?.toLongOrNull() ?: 0L
    }

    suspend fun handleDirectMessage(packet: NetworkPacket, localKeys: CryptoService.IdentityKeys): Boolean {
        val burnableKeys = repo.getBurnableIdentity()
        var myKeys = if (packet.targetUserId == localKeys.publicKeyB64) {
            localKeys
        } else if (burnableKeys != null && packet.targetUserId == burnableKeys.publicKeyB64) {
            burnableKeys
        } else if (packet.targetUserId.isNullOrBlank()) {
            localKeys
        } else {
            // NOSLOP_DM_PATH_NO_SILENT_EXIT_V1
            Logger.warn(TAG, "Dropping DM from ${packet.senderId.take(12)}: addressed to ${packet.targetUserId?.take(12)}, an identity this node does not hold (a creator identity removed from this device, or never on it)")
            return false
        }

        val msgPay = packet.getMessagePayload() ?: return false

        // Deduplication: if message already exists locally, do not re-notify or re-download media
        val existingMsg = messageDao.getMessageById(msgPay.id)
        if (existingMsg != null) {
            Logger.debug(TAG, "Dropping duplicate DM ${msgPay.id}: already delivered, echoing ACK")
            if (msgPay.groupId.isNullOrBlank()) {
                // R1: never block inbound processing on the return path (see below).
                com.noslop.app.util.AppScopes.io.launch { sendDmAck(msgPay.id, packet.senderId, myKeys) }
            }
            return true
        }

        // NOSLOP_DM_CLEAR_STICKS_V1: a DM from before this chat was cleared (the contact's DM sync answer
        // since=0, or a re-send of an unacknowledged one) is acknowledged, so the sender stops, but not stored.
        if (msgPay.groupId.isNullOrBlank()) {
            val clearedBefore = dmClearedBefore(db, packet.senderId)
            val sentAt = msgPay.timestamp ?: 0L
            if (clearedBefore > 0L && sentAt in 1..clearedBefore) {
                Logger.info(TAG, "DM ${msgPay.id} from ${packet.senderId.take(12)} predates the cleared chat; acknowledged, not stored")
                com.noslop.app.util.AppScopes.io.launch { sendDmAck(msgPay.id, packet.senderId, myKeys) }
                return true
            }
        }

        val peer = peerDao.getPeerByPublicKey(packet.senderId)
        val opponentEncPub = peer?.encPublicKeyB64?.takeIf { it.isNotBlank() }
        
        if (opponentEncPub == null) {
            // D01/D06: never send a CONNECTION_REQUEST on our own initiative here. An automatic
            // OUTGOING_PENDING row would count as the user's consent if the sender's own request
            // then crossed it. Group members' keys come from the signed group directory instead.
            val groupIdHint = msgPay.groupId?.takeIf { it.isNotBlank() }
            val now = System.currentTimeMillis()
            val lastReq = lastAutoConnRequests[packet.senderId] ?: 0L
            if (groupIdHint != null && now - lastReq > 60_000L) {
                lastAutoConnRequests[packet.senderId] = now
                Logger.warn(TAG, "Missing X25519 key for group member ${packet.senderId.take(12)}; requesting group catch-up for $groupIdHint")
                // Fire-and-forget: the catch-up may wait for Tor; never block inbound packet processing.
                com.noslop.app.util.AppScopes.io.launch {
                    try {
                        repo.requestGroupCatchup(groupIdHint)
                    } catch (e: Exception) {
                        Logger.error(TAG, "Failed to request group catch-up for $groupIdHint: ${e.message}")
                    }
                }
            } else {
                Logger.warn(TAG, "Dropping DM from ${packet.senderId.take(12)}: no X25519 key on record (no accepted handshake)")
            }
            return false
        }

        val effectiveTimestamp = msgPay.timestamp ?: System.currentTimeMillis()
        val seenKey = "${packet.senderId}:${msgPay.id}"

        // C08: Replay attack prevention under protocol v2
        if (msgPay.v == 2 && seenV2Messages.contains(seenKey)) {
            Logger.warn(TAG, "Rejected replayed v2 message: $seenKey")
            return false
        }

        var plaintext: String? = null
        var isLegacy = false

        // C08: Receivers try v2 directional AAD decryption first
        plaintext = CryptoService.decryptDMV2(
            ciphertextB64 = msgPay.ciphertext,
            nonceB64 = msgPay.nonce,
            theirEncPubB64 = opponentEncPub,
            myEncPrivB64 = myKeys.encPrivateKeyB64,
            senderEdPub = packet.senderId,
            recipientEdPub = myKeys.publicKeyB64,
            msgId = msgPay.id,
            groupId = msgPay.groupId,
            timestamp = effectiveTimestamp
        )
        if (plaintext == null && burnableKeys != null) {
            val altKeys = if (myKeys.publicKeyB64 == localKeys.publicKeyB64) burnableKeys else localKeys
            val altPlaintext = CryptoService.decryptDMV2(
                ciphertextB64 = msgPay.ciphertext,
                nonceB64 = msgPay.nonce,
                theirEncPubB64 = opponentEncPub,
                myEncPrivB64 = altKeys.encPrivateKeyB64,
                senderEdPub = packet.senderId,
                recipientEdPub = altKeys.publicKeyB64,
                msgId = msgPay.id,
                groupId = msgPay.groupId,
                timestamp = effectiveTimestamp
            )
            if (altPlaintext != null) {
                plaintext = altPlaintext
                myKeys = altKeys
                Logger.info(TAG, "Decrypted follower DM (v2) using burnable identity keys")
            }
        }

        // C08: Accept v1 only when groupId is null; reject legacy v1 group messages
        // D05: ...and only from a key that has never shown it speaks v2 (see DM_V2_SEEN_PREFIX).
        if (plaintext == null && msgPay.groupId.isNullOrBlank() && isDmV2Seen(db, packet.senderId)) {
            Logger.warn(TAG, "Rejected DM ${msgPay.id} from ${packet.senderId.take(12)}: not v2-authenticated, and this sender speaks v2 (legacy v1 refused)")
            return false
        }
        if (plaintext == null) {
            if (msgPay.groupId.isNullOrBlank()) {
                plaintext = CryptoService.decryptDM(msgPay.ciphertext, msgPay.nonce, opponentEncPub, myKeys.encPrivateKeyB64)
                if (plaintext == null && burnableKeys != null) {
                    val altKeys = if (myKeys.publicKeyB64 == localKeys.publicKeyB64) burnableKeys else localKeys
                    val altPlaintext = CryptoService.decryptDM(msgPay.ciphertext, msgPay.nonce, opponentEncPub, altKeys.encPrivateKeyB64)
                    if (altPlaintext != null) {
                        plaintext = altPlaintext
                        myKeys = altKeys
                        Logger.info(TAG, "Decrypted follower DM (v1) using burnable identity keys")
                    }
                }
                if (plaintext != null) {
                    isLegacy = true
                    Logger.warn(TAG, "Received legacy v1 unauthenticated DM ${msgPay.id} from ${packet.senderId.take(8)}...; flagged as legacy")
                }
            } else {
                Logger.error(TAG, "FATAL: Group message ${msgPay.id} failed v2 authenticated decryption or has invalid AAD. Legacy v1 group messages rejected.")
                return false
            }
        }

        if (plaintext == null) {
            Logger.error(TAG, "FATAL: DM Decryption failed for sender ${packet.senderId}.")
            return false
        }

        if (!isLegacy) {
            seenV2Messages.add(seenKey)
            // D05: from now on this sender's v1 traffic is refused.
            markDmV2Seen(db, packet.senderId)
        }
        if (plaintext != null) {
            // Once cryptographically authenticated: remember that this sender reached our burnable identity,
            // so our replies come from it too. D01: an accepted contact's bound identity is never changed
            // here, and for anyone else this is only the *requested* identity until the user accepts.
            if (myKeys.publicKeyB64 == burnableKeys?.publicKeyB64 && peer?.relationship != PeerRelationship.ACCEPTED) {
                db.appSettingDao().insertSetting(AppSetting("requested_identity_${packet.senderId}", "burnable"))
            }

            var finalContent = plaintext
            var mediaId: String? = null
            var mediaType: String? = null
            var mediaMetadata: MediaMetadata? = null
            var replyToMessageId: String? = null

            try {
                val obj = com.noslop.app.util.Json.gson.fromJson(plaintext, com.google.gson.JsonObject::class.java)
                if (obj.has("content")) {
                    finalContent = obj.get("content").asString
                }
                if (obj.has("media")) {
                    mediaMetadata = com.noslop.app.util.Json.gson.fromJson(obj.get("media"), MediaMetadata::class.java)
                    mediaId = mediaMetadata.id
                    mediaType = mediaMetadata.type
                }
                if (obj.has("replyTo")) {
                    replyToMessageId = obj.get("replyTo").asString
                }
            } catch (e: Exception) {
                // Not JSON, use raw plaintext
            }

            // --- NOSLOP_GROUP_DM_V1 ---
            // A group message must land in the group thread, not in the 1:1 DM
            // thread with whoever happened to send it. sendGroupMessage keys
            // its local echo on groupId, so match that here. groupId is read
            // from the payload, falling back to the plaintext body for peers
            // that only populate it there.
            var groupId: String? = msgPay.groupId?.takeIf { it.isNotBlank() }
            if (groupId == null) {
                try {
                    val gObj = com.noslop.app.util.Json.gson.fromJson(plaintext, com.google.gson.JsonObject::class.java)
                    if (gObj.has("groupId")) groupId = gObj.get("groupId").asString?.takeIf { it.isNotBlank() }
                } catch (e: Exception) { /* not JSON -- an ordinary 1:1 DM */ }
            }
            if (groupId != null) {
                val group = db.groupChatDao().getGroupChatById(groupId)
                if (group == null) {
                    Logger.warn(TAG, "Dropping group message for unknown group $groupId")
                    return false
                }
                val members: List<String> = try {
                    com.noslop.app.util.Json.gson.fromJson(group.membersJson, Array<String>::class.java).toList()
                } catch (e: Exception) { emptyList() }
                val isMemberOrAdmin = members.contains(packet.senderId) || 
                    group.adminPublicKeyB64 == packet.senderId ||
                    db.peerDao().getPeerByPublicKey(packet.senderId)?.let { p ->
                        members.contains(p.publicKeyB64) || group.adminPublicKeyB64 == p.publicKeyB64
                    } == true
                if (!isMemberOrAdmin) {
                    Logger.warn(TAG, "Dropping group message for $groupId: sender ${packet.senderId.take(8)}... is not a member")
                    return false
                }
                if (group.getBannedMembers().contains(packet.senderId)) {
                    Logger.warn(TAG, "Dropping group message for $groupId: sender ${packet.senderId.take(8)}... is banned")
                    return false
                }
            }

            // Peer just delivered an authenticated DM, immediately clear any network failure cooldown
            peer?.onionAddress?.takeIf { it.isNotBlank() }?.let {
                GossipService.recordSendSuccess(it)
            }

            // Peer just delivered an authenticated DM, update online presence and clear typing status
            repo.updatePeerTypingState(packet.senderId, false)
            peer?.let {
                peerDao.updatePresence(it.publicKeyB64, true, System.currentTimeMillis())
            }

            val threadKey = groupId ?: packet.senderId
            val (storedCiphertext, storedNonce) = if (groupId != null) {
                try {
                    com.noslop.app.crypto.GroupMessageCrypto.encrypt(finalContent, groupId = groupId, msgId = msgPay.id)
                } catch (e: Exception) {
                    Logger.error(TAG, "Failed to encrypt group message at rest for $groupId: ${e.message}")
                    return false
                }
            } else {
                Pair(msgPay.ciphertext, msgPay.nonce)
            }
            val msg = ChatMessage(
                id = msgPay.id,
                chatWithPeerPub = threadKey,
                senderPub = packet.senderId,
                ciphertext = storedCiphertext,
                nonce = storedNonce,
                timestamp = msgPay.timestamp ?: System.currentTimeMillis(),
                mediaId = mediaId,
                mediaType = mediaType,
                replyToMessageId = replyToMessageId,
                isLegacy = isLegacy,
                deliveryStatus = "DELIVERED"
            )
            messageDao.insertMessage(msg)
            repo.triggerDmSync()

            // C18: Send AEAD-authenticated DM_ACK for direct messages.
            // R1: fire-and-forget. Sending it inline held the inbound handler (and a DM slot) for up to
            // ~2 minutes whenever the sender's onion was not reachable yet.
            if (msgPay.groupId.isNullOrBlank()) {
                com.noslop.app.util.AppScopes.io.launch { sendDmAck(msgPay.id, packet.senderId, myKeys) }
            }
            
            val group = if (groupId != null) db.groupChatDao().getGroupChatById(groupId) else null
            val anon = com.noslop.app.util.LanguageManager.translate("Anonymous")
            val title = if (groupId != null) com.noslop.app.util.LanguageManager.translate("New Group Message") else com.noslop.app.util.LanguageManager.translate("New Direct Message")
            val msgBody = if (groupId != null) {
                com.noslop.app.util.LanguageManager.translate("Message from {author} in {group}")
                    .replace("{author}", peer?.handle ?: anon)
                    .replace("{group}", group?.title ?: "Group")
            } else {
                com.noslop.app.util.LanguageManager.translate("Message from {author}")
                    .replace("{author}", peer?.handle ?: anon)
            }
            val route = if (groupId != null) "group_chat/$groupId" else "chat/${packet.senderId}"
            val icon = if (groupId != null) "group" else "dm"
            
            notificationDao.insertNotification(
                NotificationItem(
                    id = UUID.randomUUID().toString(),
                    type = "DM",
                    title = title,
                    body = msgBody,
                    targetRoute = route,
                    iconType = icon,
                    senderPub = packet.senderId
                )
            )

            com.noslop.app.util.NotificationHelper.showNotification(
                context = repo.context,
                title = title,
                message = msgBody,
                deepLinkRoute = route
            )
            
            if (mediaMetadata != null) {
                // R3b: prefer the authenticated sender's current onion. The attachment's originNode is only a
                // hint written at send time (group attachments were stamped with the burnable onion even
                // when the message came from the main identity), and both of a node's onions reach the
                // same app, so the sender's known address is the reliable one.
                val onion = peer?.onionAddress?.takeIf { it.isNotBlank() && it.endsWith(".onion") } ?: mediaMetadata.originNode
                MediaManager.checkAndAutoDownload(
                    mediaMetadata,
                    if (groupId != null) "group" else "private",
                    packet.senderId,
                    onion
                )
            }

            Logger.info(TAG, "E2EE Direct Message decrypted and delivered safely")
            return true
        }
        return false
    }

    suspend fun handleDeleteMessage(packet: NetworkPacket): Boolean {
        val deletePay = packet.getDeleteMessagePayload() ?: return false
        val signature = packet.signature ?: return false

        // NOSLOP_DM_DELETE_SIGNATURE_V1 (§16.65): every sender signs encodeForSigning(id, author, ts), which
        // MeshPacketVerifier checks; this used to re-check the older "id|author|ts" text only, so no DM delete
        // was ever applied here. Both forms are accepted.
        val signedNow = CryptoService.encodeForSigning(deletePay.messageId, deletePay.authorId, deletePay.timestamp.toString())
        val signedLegacy = "${deletePay.messageId}|${deletePay.authorId}|${deletePay.timestamp}"
        if (!CryptoService.verify(signedNow, signature, deletePay.authorId) &&
            !CryptoService.verify(signedLegacy, signature, deletePay.authorId)
        ) {
            Logger.warn(TAG, "Rejected DELETE_MESSAGE ${deletePay.messageId}: signature does not verify")
            return false
        }

        val groupId = deletePay.groupId
        if (groupId != null) {
            // Group delete: author must be message sender OR group admin
            val group = db.groupChatDao().getGroupChatById(groupId)
            if (group == null) {
                Logger.warn(TAG, "Ignoring DELETE_MESSAGE for unknown group $groupId")
                return false
            }
            val isAdmin = deletePay.authorId == group.adminPublicKeyB64
            val msg = messageDao.getMessageById(deletePay.messageId)
            if (msg == null) return true // Already deleted

            // --- NOSLOP_SEC_F24_V1 --- The group named in the packet only grants authority over messages
            // in THAT group's thread (group threads are keyed on the group id). Without this the admin of
            // any group we are in could delete a message by id from another group or from a 1:1 thread.
            if (msg.chatWithPeerPub != groupId) {
                Logger.warn(TAG, "Rejected DELETE_MESSAGE ${deletePay.messageId}: message is not in group $groupId")
                return false
            }

            val isOwnMessage = deletePay.authorId == msg.senderPub
            if (!isOwnMessage && !isAdmin) {
                Logger.warn(TAG, "Rejected DELETE_MESSAGE ${deletePay.messageId}: not author or admin")
                return false
            }

            messageDao.deleteMessageById(deletePay.messageId)
            Logger.info(TAG, "Deleted group message ${deletePay.messageId} in $groupId by ${if (isAdmin) "admin" else "author"}")
        } else {
            // DM delete: only the sender of the message can delete it
            if (deletePay.authorId != packet.senderId) return false
            messageDao.deleteMessageByIdAndSender(deletePay.messageId, deletePay.authorId)
            Logger.info(TAG, "Deleted E2EE message ${deletePay.messageId} by request of sender ${deletePay.authorId}")
        }

        repo.triggerDmSync()
        return true
    }

    suspend fun handleTyping(packet: NetworkPacket): Boolean {
        val typing = packet.getTypingPayload() ?: return false
        Logger.debug(TAG, "Received TYPING signal from ${packet.senderId}: isTyping=${typing.isTyping}")
        repo.updatePeerTypingState(packet.senderId, typing.isTyping)
        peerDao.getPeerByPublicKey(packet.senderId)?.let {
            peerDao.updatePresence(it.publicKeyB64, true, System.currentTimeMillis())
        }
        return true
    }

    suspend fun handleReadReceipt(packet: NetworkPacket): Boolean {
        val receipt = packet.getReadReceiptPayload() ?: return false
        Logger.debug(TAG, "Received READ_RECEIPT for message ${receipt.messageId} from ${packet.senderId}")
        // Was markAsRead(packet.senderId), which marked the entire conversation
        // read and ignored the messageId the packet actually carries.
        if (receipt.messageId.isBlank()) return false
        messageDao.markAsReadById(receipt.messageId)
        repo.triggerDmSync()
        return true
    }

    suspend fun handleDmSyncRequest(packet: NetworkPacket, localKeys: CryptoService.IdentityKeys): Boolean {
        val syncReq = packet.getDmSyncRequestPayload() ?: return false
        val peerPub = packet.senderId
        val peer = peerDao.getPeerByPublicKey(peerPub)
        if (peer == null || !peer.isTrusted || peer.onionAddress.isBlank()) {
            Logger.warn(TAG, "Rejecting DM_SYNC_REQUEST: sender ${peerPub.take(12)}... not trusted or missing onion")
            return false
        }

        GossipService.recordSendSuccess(peer.onionAddress)

        // D04: the messages we sent as the identity this contact knows, re-sent as that identity. This
        // used to look up (and send as) the personal identity only, so a creator contact got nothing back
        // and every resend named the personal key.
        val me = repo.identityRouter.forPeer(peerPub, peer)?.keys
        if (me == null) {
            // NOSLOP_DM_PATH_NO_SILENT_EXIT_V1
            Logger.warn(TAG, "DM_SYNC_REQUEST from ${peer.handle}: not answered, the identity this contact knows is no longer on this node")
            return true
        }
        val missedMessages = messageDao.getMessagesSentAfter(
            peerPub = peerPub,
            myPub = me.publicKeyB64,
            since = syncReq.since,
            limit = 50
        )

        if (missedMessages.isEmpty()) {
            Logger.info(TAG, "DM_SYNC_REQUEST from ${peer.handle}: up to date (since=${syncReq.since})")
            return true
        }

        Logger.info(TAG, "DM_SYNC_REQUEST from ${peer.handle}: catching up ${missedMessages.size} missed message(s)")
        for (msg in missedMessages) {
            val (resendCiphertext, resendNonce) = resendableCiphertext(msg, me, peer)
            val msgPay = EncryptedPayload(
                id = msg.id,
                nonce = resendNonce,
                ciphertext = resendCiphertext,
                timestamp = msg.timestamp,
                v = 2
            )
            val packetToSend = NetworkPacket(
                id = UUID.randomUUID().toString(),
                hops = 3,
                senderId = me.publicKeyB64,
                targetUserId = peerPub,
                type = "MESSAGE",
                payload = com.noslop.app.util.Json.gson.toJsonTree(msgPay)
            )
            repo.meshTransport.sendPacket(peer.onionAddress, packet = packetToSend)
            kotlinx.coroutines.delay(100L)
        }
        return true
    }

    /**
     * D05: the wire form of one of our own messages for a DM sync answer. A message is normally stored
     * as the v2 ciphertext it was sent as, and goes out unchanged. A message stored as v1 (one written
     * via the Hub web UI before this round) is re-sealed as v2 under the same id and timestamp, since a
     * v2 peer refuses v1. (It used to go out as v1 labelled v2.) If it can't be read, it goes out as stored.
     */
    private fun resendableCiphertext(msg: ChatMessage, me: CryptoService.IdentityKeys, peer: Peer): Pair<String, String> {
        val peerEnc = peer.encPublicKeyB64.takeIf { it.isNotBlank() } ?: return msg.ciphertext to msg.nonce
        val asV2 = CryptoService.decryptDMV2(
            ciphertextB64 = msg.ciphertext,
            nonceB64 = msg.nonce,
            theirEncPubB64 = peerEnc,
            myEncPrivB64 = me.encPrivateKeyB64,
            senderEdPub = me.publicKeyB64,
            recipientEdPub = peer.publicKeyB64,
            msgId = msg.id,
            groupId = null,
            timestamp = msg.timestamp
        )
        if (asV2 != null) return msg.ciphertext to msg.nonce
        val plain = CryptoService.decryptDM(msg.ciphertext, msg.nonce, peerEnc, me.encPrivateKeyB64)
            ?: return msg.ciphertext to msg.nonce
        Logger.info(TAG, "Re-sealing stored v1 message ${msg.id} as v2 for DM sync")
        return CryptoService.encryptDMV2(
            plaintext = plain,
            theirEncPubB64 = peerEnc,
            myEncPrivB64 = me.encPrivateKeyB64,
            senderEdPub = me.publicKeyB64,
            recipientEdPub = peer.publicKeyB64,
            msgId = msg.id,
            groupId = null,
            timestamp = msg.timestamp
        )
    }

    suspend fun sendDmAck(
        msgId: String,
        recipientPub: String,
        myKeys: CryptoService.IdentityKeys
    ) {
        val peer = peerDao.getPeerByPublicKey(recipientPub) ?: return
        val recipientEncPub = peer.encPublicKeyB64.takeIf { it.isNotBlank() } ?: return
        val onion = peer.onionAddress.takeIf { it.isNotBlank() } ?: return
        val now = System.currentTimeMillis()

        // D05: the acknowledgement proper, under its own AAD label.
        val (ackCiphertext, ackNonce) = CryptoService.encryptDMV2(
            plaintext = ACK_PLAINTEXT,
            theirEncPubB64 = recipientEncPub,
            myEncPrivB64 = myKeys.encPrivateKeyB64,
            senderEdPub = myKeys.publicKeyB64,
            recipientEdPub = recipientPub,
            msgId = msgId,
            groupId = null,
            timestamp = now,
            domain = CryptoService.DM_AAD_ACK
        )
        // Earlier builds only read the legacy form (sealed like a message), so it rides along until
        // this peer has shown it reads the new one.
        val (ciphertext, nonce) = if (isAckV3Peer(db, recipientPub)) {
            "" to ""
        } else {
            CryptoService.encryptDMV2(
                plaintext = ACK_PLAINTEXT,
                theirEncPubB64 = recipientEncPub,
                myEncPrivB64 = myKeys.encPrivateKeyB64,
                senderEdPub = myKeys.publicKeyB64,
                recipientEdPub = recipientPub,
                msgId = msgId,
                groupId = null,
                timestamp = now
            )
        }

        if (ackCiphertext.isBlank() || ackNonce.isBlank()) {
            Logger.error(TAG, "Failed to encrypt DM_ACK for $msgId")
            return
        }

        val ackPayload = DmAckPayload(
            msgId = msgId,
            nonce = nonce,
            ciphertext = ciphertext,
            timestamp = now,
            v = 3,
            ackNonce = ackNonce,
            ackCiphertext = ackCiphertext
        )

        val packet = NetworkPacket(
            id = UUID.randomUUID().toString(),
            hops = 3,
            senderId = myKeys.publicKeyB64,
            targetUserId = recipientPub,
            type = "DM_ACK",
            payload = com.noslop.app.util.Json.gson.toJsonTree(ackPayload)
        )

        val success = repo.meshTransport.sendPacket(onion, Constants.MESH_PORT, packet)
        if (!success) {
            val gossipPacket = packet.copy(
                id = UUID.randomUUID().toString(),
                hops = 6
            )
            GossipService.broadcast(gossipPacket)
        }
        Logger.info(TAG, "Sent DM_ACK for message $msgId to $recipientPub")
    }

    suspend fun handleDmAck(packet: NetworkPacket, localKeys: CryptoService.IdentityKeys): Boolean {
        val ackPay = packet.getDmAckPayload() ?: return false
        val burnableKeys = repo.getBurnableIdentity()
        val myKeys = if (packet.targetUserId == localKeys.publicKeyB64) {
            localKeys
        } else if (burnableKeys != null && packet.targetUserId == burnableKeys.publicKeyB64) {
            burnableKeys
        } else if (packet.targetUserId.isNullOrBlank()) {
            localKeys
        } else {
            // NOSLOP_DM_PATH_NO_SILENT_EXIT_V1
            Logger.warn(TAG, "Dropping DM_ACK from ${packet.senderId.take(12)}: addressed to ${packet.targetUserId?.take(12)}, an identity this node does not hold")
            return false
        }

        val peer = peerDao.getPeerByPublicKey(packet.senderId)
        val opponentEncPub = peer?.encPublicKeyB64?.takeIf { it.isNotBlank() } ?: return false
        val effectiveTimestamp = ackPay.timestamp ?: System.currentTimeMillis()

        // Opens [ciphertext] as an ACK from the sender to whichever of our identities it was sealed for.
        fun openAck(ciphertext: String?, nonce: String?, domain: String): String? {
            if (ciphertext.isNullOrBlank() || nonce.isNullOrBlank()) return null
            val keySets = listOfNotNull(myKeys, burnableKeys?.let { if (myKeys.publicKeyB64 == localKeys.publicKeyB64) it else localKeys })
            for (keys in keySets.distinctBy { it.publicKeyB64 }) {
                val opened = CryptoService.decryptDMV2(
                    ciphertextB64 = ciphertext,
                    nonceB64 = nonce,
                    theirEncPubB64 = opponentEncPub,
                    myEncPrivB64 = keys.encPrivateKeyB64,
                    senderEdPub = packet.senderId,
                    recipientEdPub = keys.publicKeyB64,
                    msgId = ackPay.msgId,
                    groupId = null,
                    timestamp = effectiveTimestamp,
                    domain = domain
                )
                if (opened != null) return opened
            }
            return null
        }

        // D05: the domain-separated form first. The legacy form (sealed exactly like a MESSAGE) is
        // accepted only from a peer that has never sent the new one, and only if it says "ACK".
        val viaAckDomain = openAck(ackPay.ackCiphertext, ackPay.ackNonce, CryptoService.DM_AAD_ACK)
        val authenticated = if (viaAckDomain != null) {
            viaAckDomain == ACK_PLAINTEXT
        } else if (isAckV3Peer(db, packet.senderId)) {
            Logger.warn(TAG, "Rejected DM_ACK for ${ackPay.msgId}: legacy form from a peer that sends domain-separated ACKs")
            return false
        } else {
            openAck(ackPay.ciphertext, ackPay.nonce, CryptoService.DM_AAD_MESSAGE) == ACK_PLAINTEXT
        }

        if (!authenticated) {
            Logger.warn(TAG, "Rejected DM_ACK for ${ackPay.msgId}: authentication failed")
            return false
        }
        if (viaAckDomain != null) markAckV3Peer(db, packet.senderId)
        // Only builds that speak DM v2 send DM_ACKs at all.
        markDmV2Seen(db, packet.senderId)

        // D05: an ACK settles only a message in this sender's own chat, never one in another chat.
        val acked = messageDao.getMessageById(ackPay.msgId)
        if (acked != null && (acked.chatWithPeerPub != packet.senderId || acked.senderPub == packet.senderId)) {
            Logger.warn(TAG, "Rejected DM_ACK for ${ackPay.msgId}: not a message sent to ${packet.senderId.take(12)}")
            return false
        }

        Logger.info(TAG, "Authenticated DM_ACK received for ${ackPay.msgId} from ${packet.senderId}")
        repo.onDmAckReceived(ackPay.msgId, packet.senderId)
        return true
    }
}


