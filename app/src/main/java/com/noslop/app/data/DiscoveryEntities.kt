// FILE: app/src/main/java/com/noslop/app/data/DiscoveryEntities.kt
package com.noslop.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * NOSLOP_DISCOVERY_STATE_V1 (schema v20, discovery plan Phase 1, schema slice): the state that used to be
 * squeezed into one `peers` row and untyped app settings, split into its own tables.
 *
 *  - [Subscription]: creators *we* follow. A local action that must survive the creator's `peers` row
 *    expiring or being archived (plan §2 rule 3, §7).
 *  - [Follower]: peers that told us, with a signed FOLLOW, that they follow one of *our* identities.
 *    Before v20 a FOLLOW set `peers.isFollowing` on the sender's row, the same flag the local Follow
 *    button sets, so "I follow them" and "they follow me" were indistinguishable, and any peer could
 *    mark its own row as followed.
 *  - [CreatorPrefs]: per-creator choices the user makes explicitly. All default off.
 *  - [DiscoveryCacheEntry]: the last accepted `ANNOUNCE_DISCOVERABLE` per creator, its signed time and
 *    when it arrived (was the `disc_packet_<key>` / `disc_seen_<key>` app settings).
 *
 * `peers.isFollowing` stays as a mirror of [Subscription] for the screens that read it.
 */
@Entity(tableName = "subscriptions")
data class Subscription(
    @androidx.room.PrimaryKey val creatorPub: String,
    val followedAt: Long,
)

/** One signed FOLLOW: [followerPub] follows our identity [followedPub] ("" when migrated and unknown). */
@Entity(tableName = "followers", primaryKeys = ["followerPub", "followedPub"], indices = [Index("followedPub")])
data class Follower(
    val followerPub: String,
    val followedPub: String,
    val since: Long,
)

/**
 * Explicit, per-creator user choices. Missing row = every choice off.
 *
 * @property shareOnward pass this creator's discovery card to our new contacts even though we trust them.
 *   Off by default: a trusted creator is part of the user's contact graph (owner decision 2026-11-24).
 * @property mirrorOptIn help keep this creator available (community mirroring, plan §8). Stored only;
 *   nothing mirrors yet.
 */
@Entity(tableName = "creator_prefs")
data class CreatorPrefs(
    @androidx.room.PrimaryKey val creatorPub: String,
    val shareOnward: Boolean = false,
    val mirrorOptIn: Boolean = false,
    val updatedAt: Long = 0L,
)

/**
 * @property packetJson the whole accepted packet, envelope included, so it can be shared unchanged.
 * @property announcedAt the announcement's signed timestamp (author's clock).
 * @property receivedAt when we accepted it (our clock); drives cache expiry.
 */
@Entity(tableName = "discovery_cache")
data class DiscoveryCacheEntry(
    @androidx.room.PrimaryKey val creatorPub: String,
    val packetJson: String,
    val announcedAt: Long,
    val receivedAt: Long,
)

/**
 * NOSLOP_CREATOR_CARD_V1 (schema v21, ADR-013): the highest verified card per creator. Kept after it
 * expires so its [revision] still blocks a replay of an older card.
 */
@Entity(tableName = "creator_cards")
data class StoredCreatorCard(
    @androidx.room.PrimaryKey val creatorPub: String,
    val revision: Long,
    val signature: String,
    val cardJson: String,
    val issuedAt: Long,
    val expiresAt: Long,
    val receivedAt: Long,
)

@Dao
interface DiscoveryDao {
    // --- subscriptions
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSubscription(sub: Subscription)

    @Query("DELETE FROM subscriptions WHERE creatorPub = :creatorPub")
    suspend fun deleteSubscription(creatorPub: String)

    @Query("SELECT creatorPub FROM subscriptions")
    suspend fun subscribedKeys(): List<String>

    @Query("SELECT COUNT(*) FROM subscriptions WHERE creatorPub = :creatorPub")
    suspend fun isSubscribed(creatorPub: String): Int

    // --- followers
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFollower(f: Follower)

    @Query("DELETE FROM followers WHERE followerPub = :followerPub AND followedPub = :followedPub")
    suspend fun deleteFollower(followerPub: String, followedPub: String)

    @Query("SELECT * FROM followers WHERE followedPub = :followedPub ORDER BY since DESC")
    fun followersOf(followedPub: String): Flow<List<Follower>>

    // --- creator prefs
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPrefs(prefs: CreatorPrefs)

    @Query("SELECT * FROM creator_prefs WHERE creatorPub = :creatorPub LIMIT 1")
    suspend fun getPrefs(creatorPub: String): CreatorPrefs?

    @Query("SELECT * FROM creator_prefs WHERE creatorPub = :creatorPub LIMIT 1")
    fun observePrefs(creatorPub: String): Flow<CreatorPrefs?>

    @Query("SELECT creatorPub FROM creator_prefs WHERE shareOnward = 1")
    suspend fun shareOnwardKeys(): List<String>

    // --- discovery cache
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCache(entry: DiscoveryCacheEntry)

    @Query("SELECT * FROM discovery_cache WHERE creatorPub = :creatorPub LIMIT 1")
    suspend fun getCache(creatorPub: String): DiscoveryCacheEntry?

    @Query("SELECT * FROM discovery_cache WHERE creatorPub = :creatorPub LIMIT 1")
    fun observeCache(creatorPub: String): Flow<DiscoveryCacheEntry?>

    @Query("DELETE FROM discovery_cache WHERE creatorPub = :creatorPub")
    suspend fun deleteCache(creatorPub: String)

    // --- creator cards (v21)
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCard(card: StoredCreatorCard)

    @Query("SELECT * FROM creator_cards WHERE creatorPub = :creatorPub LIMIT 1")
    suspend fun getCard(creatorPub: String): StoredCreatorCard?

    @Query("SELECT * FROM creator_cards WHERE creatorPub = :creatorPub LIMIT 1")
    fun observeCard(creatorPub: String): Flow<StoredCreatorCard?>

    /** NOSLOP_ARCHIVE_KEEPS_CONTACTS_V1: whether any direct message with [peerPub] is stored. */
    @Query("SELECT COUNT(*) FROM chat_messages WHERE chatWithPeerPub = :peerPub")
    suspend fun messageCountWith(peerPub: String): Int
}
