// FILE: app/src/main/java/com/noslop/app/mesh/DiscoveryPolicy.kt
package com.noslop.app.mesh

import com.noslop.app.data.Peer

/**
 * NOSLOP_DISCOVERY_PRESENCE_V1 (discovery plan Phase 1, first slice): the rules that keep the creator
 * discovery cache apart from presence and from the user's relationships.
 *
 * An `ANNOUNCE_DISCOVERABLE` is relayed with its author's own sender id and envelope
 * ([GossipService.preservesOriginalSender]), and cached copies are handed to new contacts
 * ([com.noslop.app.data.MeshSocialRepository.shareDiscoverableNodesWith]). Receiving one therefore says
 * the author published it recently, not that the author is reachable. Before V1 every receipt set
 * `isOnline` and `lastSeenAt`, reset the onion's send cooldown, and (for a contact) resent group invites,
 * so a relayed announcement made an offline creator look online and kept its row fresh indefinitely.
 *
 * What V1 changes:
 *  - presence (`isOnline`, `lastSeenAt`, cooldown) comes only from direct traffic such as `ANNOUNCE_PEER`;
 *  - when an announcement was last received is kept separately, under [seenKey], and only that time
 *    decides when a discovery row expires ([retentionAction]);
 *  - a followed creator is never removed by the 30-day inactivity archive: following is a local
 *    subscription and must survive the creator being offline (plan §7, acceptance "Followed creator's
 *    discovery route expires");
 *  - a cached announcement is shared unchanged except for `hops`, which the envelope does not cover
 *    ([shareableCopy]). Re-issuing it under a new id or target broke the author's envelope signature,
 *    so receivers dropped every shared announcement.
 *
 * No wire format or database schema changes. Pure functions so the rules are unit-tested directly.
 */
object DiscoveryPolicy {

    /** A discovery row with no newer announcement is dropped (or loses its discoverable flag) after this. */
    const val DISCOVERY_CACHE_TTL_MS = 15 * 60 * 1000L

    /** A peer with no direct contact for this long is archived, unless [isArchivable] says otherwise. */
    const val ARCHIVE_AFTER_MS = 30L * 24 * 60 * 60 * 1000L

    /**
     * [com.noslop.app.mesh.HandshakePacketHandler.handleAnnounceDiscoverable] ignores announcements whose
     * signed timestamp is further than this from local time, so sharing an older cached one is wasted.
     */
    const val ANNOUNCE_MAX_AGE_MS = 30 * 60 * 1000L

    /** Hop budget for a cached announcement shared with a new contact (unchanged from before V1). */
    const val SHARE_HOPS = 2

    /** App-setting key for the time (local clock, ms) an announcement from [publicKeyB64] was last accepted. */
    fun seenKey(publicKeyB64: String) = "disc_seen_$publicKeyB64"

    /** App-setting key for the last accepted announcement packet itself (existing key, kept for compatibility). */
    fun packetKey(publicKeyB64: String) = "disc_packet_$publicKeyB64"

    /** What the cleanup loop does with a discoverable row whose cache entry is stale. */
    enum class RetentionAction { KEEP, DELETE_ROW, CLEAR_DISCOVERABLE_FLAG }

    /**
     * A discoverable row with no relationship at all: not trusted, no pending request either way, not
     * followed. Only such rows may be deleted when their discovery entry expires.
     */
    fun isDisposableDiscoveryRow(peer: Peer): Boolean =
        !peer.isTrusted && peer.relationship == com.noslop.app.data.PeerRelationship.NONE && !peer.isFollowing

    /**
     * Decides what happens to [peer]'s discovery entry. [lastAnnouncementAt] is the stored [seenKey] time,
     * or null for rows written before V1, which fall back to `lastSeenAt` (the old behaviour) once.
     */
    fun retentionAction(peer: Peer, lastAnnouncementAt: Long?, now: Long): RetentionAction {
        if (!peer.isDiscoverable) return RetentionAction.KEEP
        val freshAt = lastAnnouncementAt ?: peer.lastSeenAt
        if (now - freshAt <= DISCOVERY_CACHE_TTL_MS) return RetentionAction.KEEP
        return when {
            isDisposableDiscoveryRow(peer) -> RetentionAction.DELETE_ROW
            peer.isTrusted -> RetentionAction.CLEAR_DISCOVERABLE_FLAG
            // D10b fix 2: a pending request (either way) or a followed creator stays as it is.
            else -> RetentionAction.KEEP
        }
    }

    /**
     * Whether the 30-day inactivity archive may delete [peer] (and its messages). A followed creator is a
     * subscription, not a presence record, so it is kept however long the creator stays away.
     */
    fun isArchivable(peer: Peer, now: Long): Boolean =
        !peer.isFollowing && now - peer.lastSeenAt > ARCHIVE_AFTER_MS

    /**
     * NOSLOP_DISCOVERY_SIGNED_FIELDS_V1: the profile fields an `ANNOUNCE_DISCOVERABLE` signature covers,
     * by the signed-string form that verified (see `HandshakePacketHandler.handleAnnounceDiscoverable`).
     */
    enum class SignedFields(val fundLinkAndAvatar: Boolean, val bio: Boolean) {
        /** s1: id, handle, onion, enc key, creator flag, fund link, avatar, bio, time. */
        ALL(true, true),
        /** s2: as s1 without the bio. */
        NO_BIO(true, false),
        /** s3 / s4: id, handle, onion, enc key, creator flag, time only. */
        CORE_ONLY(false, false),
    }

    /** The optional profile fields of an announcement, with any field its signature does not cover set to null. */
    data class SignedProfile(val fundMeLink: String?, val authorAvatarB64: String?, val bio: String?)

    fun signedProfile(payload: AnnounceDiscoverablePayload, coverage: SignedFields) = SignedProfile(
        fundMeLink = payload.fundMeLink.takeIf { coverage.fundLinkAndAvatar },
        authorAvatarB64 = payload.authorAvatarB64.takeIf { coverage.fundLinkAndAvatar },
        bio = payload.bio.takeIf { coverage.bio },
    )

    /**
     * The copy of a cached announcement to send to a new contact, or null when it is too old for the
     * receiver to accept. Only `hops` changes: id, target and everything else are covered by the author's
     * envelope signature ([EnvelopeAuth]), which a relay cannot redo.
     */
    fun shareableCopy(cached: NetworkPacket, announcedAt: Long, now: Long): NetworkPacket? {
        if (Math.abs(now - announcedAt) > ANNOUNCE_MAX_AGE_MS) return null
        val envTs = cached.envTs
        if (envTs != null && Math.abs(now - envTs) > EnvelopeAuth.MAX_SKEW_MS) return null
        return cached.copy(hops = SHARE_HOPS)
    }
}
