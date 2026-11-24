// FILE: app/src/main/java/com/noslop/app/mesh/CreatorCardHandler.kt
package com.noslop.app.mesh

import android.util.Base64
import com.noslop.app.crypto.CryptoService
import com.noslop.app.data.NoSlopDatabase
import com.noslop.app.data.NoSlopRepository
import com.noslop.app.data.Peer
import com.noslop.app.data.PeerRelationship
import com.noslop.app.data.StoredCreatorCard
import com.noslop.app.debug.Logger

/**
 * NOSLOP_CREATOR_CARD_V1 (ADR-013): receives a `CREATOR_CARD`.
 *
 * Order: parse -> stateless validation ([CreatorCard.validate]: version, sizes, lifetime, signature, key-
 * derived onion) -> revision against the stored card (rollback and same-revision conflicts refused) ->
 * store the card -> update the creator's `peers` row from the card.
 *
 * What the card changes on the row: handle, onion, encryption key, creator flag and the payment link are
 * taken exactly as signed (an empty link clears it: the latest signed card is the authority). Avatar and
 * bio are applied when the card carries them, otherwise the value from another signed source
 * (IDENTITY_UPDATE) stays. Presence (`isOnline`, `lastSeenAt`) is never touched (NOSLOP_DISCOVERY_PRESENCE_V1).
 */
class CreatorCardHandler(
    private val repo: NoSlopRepository,
    private val db: NoSlopDatabase,
) {
    private val tag = "CREATOR_CARD"

    /** Returns true when the packet was a well-formed card that was accepted or was a harmless duplicate. */
    suspend fun handle(packet: NetworkPacket, now: Long = System.currentTimeMillis()): Boolean {
        val card = CreatorCard.parse(packet) ?: return false
        val ours = setOfNotNull(repo.getLocalIdentity()?.publicKeyB64, repo.getBurnableIdentity()?.publicKeyB64)
        if (card.creatorPub in ours) return false

        CreatorCard.validate(card, now)?.let { reason ->
            Logger.warn(tag, "Refused card from ${card.creatorPub.take(12)}: $reason")
            return false
        }

        val dao = db.discoveryDao()
        val stored = dao.getCard(card.creatorPub)
        when (CreatorCard.revisionVerdict(card, stored?.revision, stored?.signature)) {
            CreatorCard.RevisionVerdict.ROLLBACK -> {
                Logger.warn(tag, "Refused card from ${card.creatorPub.take(12)}: revision ${card.revision} is older than ${stored?.revision}")
                return false
            }
            CreatorCard.RevisionVerdict.CONFLICT -> {
                Logger.warn(tag, "Conflicting cards from ${card.creatorPub.take(12)} at revision ${card.revision}; keeping the first")
                return false
            }
            CreatorCard.RevisionVerdict.DUPLICATE -> return true
            CreatorCard.RevisionVerdict.NEWER -> Unit
        }

        val peerDao = db.peerDao()
        val existing = peerDao.getPeerByPublicKey(card.creatorPub)
        if (existing == null && handleTakenByTrustedPeer(card)) {
            Logger.info(tag, "Ignored card for '${card.handle}': a trusted contact already uses that name")
            return false
        }

        dao.upsertCard(
            StoredCreatorCard(
                creatorPub = card.creatorPub, revision = card.revision, signature = card.signature,
                cardJson = com.noslop.app.util.Json.gson.toJson(card), issuedAt = card.issuedAt,
                expiresAt = card.expiresAt, receivedAt = now,
            )
        )

        val pubBytes = Base64.decode(card.creatorPub, Base64.DEFAULT)
        val handle = CryptoService.stripIdentityTag(card.handle, pubBytes)
        if (existing == null) {
            peerDao.insertPeer(
                Peer(
                    publicKeyB64 = card.creatorPub, handle = handle, tripcode = CryptoService.deriveTripcode(pubBytes),
                    onionAddress = card.onionAddress, encPublicKeyB64 = card.encPublicKey,
                    isTrusted = false, relationship = PeerRelationship.NONE, isTemporary = true,
                    isDiscoverable = true, isCreator = true,
                    fundMeLink = card.fundLink.ifEmpty { null },
                    authorAvatarB64 = card.avatarB64.ifEmpty { null }, bio = card.bio.ifEmpty { null },
                    isOnline = false, lastSeenAt = now,
                )
            )
        } else {
            peerDao.insertPeer(
                existing.copy(
                    handle = handle, onionAddress = card.onionAddress,
                    encPublicKeyB64 = existing.encPublicKeyB64.ifEmpty { card.encPublicKey },
                    isDiscoverable = true, isCreator = true,
                    fundMeLink = card.fundLink.ifEmpty { null },
                    authorAvatarB64 = card.avatarB64.ifEmpty { null } ?: existing.authorAvatarB64,
                    bio = card.bio.ifEmpty { null } ?: existing.bio,
                )
            )
            if (existing.encPublicKeyB64.isNotEmpty() && existing.encPublicKeyB64 != card.encPublicKey) {
                // WHY not applied: a contact's encryption key changes through the verified key-change flow
                // (D10b), which clears the in-person verification. A card must not bypass it.
                Logger.warn(tag, "Card for ${card.creatorPub.take(12)} carries a different encryption key; not applied")
            }
        }
        return true
    }

    /** The same squatting rule as ANNOUNCE_DISCOVERABLE: a new row may not reuse a trusted contact's name. */
    private suspend fun handleTakenByTrustedPeer(card: CreatorCardPayload): Boolean {
        if (card.handle.isBlank() || card.handle == "Anonymous") return false
        return db.peerDao().getAllPeersList().any {
            it.publicKeyB64 != card.creatorPub && it.isTrusted && it.handle.equals(card.handle, ignoreCase = true)
        }
    }
}
