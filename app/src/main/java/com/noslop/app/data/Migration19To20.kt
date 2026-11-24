// FILE: app/src/main/java/com/noslop/app/data/Migration19To20.kt
package com.noslop.app.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * NOSLOP_DISCOVERY_STATE_V1: schema 19 -> 20. Adds `subscriptions`, `followers`, `creator_prefs` and
 * `discovery_cache` (see DiscoveryEntities.kt) and copies today's state into them.
 *
 * Nothing is dropped and no source row is deleted, so the old data is still there if this has to be
 * undone (owner rule: nothing irreversible):
 *  - `peers.isFollowing` stays. Rows with `isFollowing = 1` are copied:
 *      creator rows      -> `subscriptions` (we follow creators; the Follow button is on creator cards);
 *      non-creator rows  -> `followers` with an unknown followed identity (""), and their
 *                           `isFollowing` is reset to 0, because there it meant "they follow me".
 *    WHY the split is a heuristic: before v20 the same flag was set by our Follow button and by a peer's
 *    FOLLOW packet, so the database cannot say which. A creator that also followed us stays a
 *    subscription, the safe side: subscriptions only protect a row from clean-up.
 *  - The `disc_packet_<key>` / `disc_seen_<key>` app settings are copied into `discovery_cache` and left
 *    in place (no longer read). A packet that does not parse is skipped.
 */
object Migration19To20 : Migration(19, 20) {

    private const val PACKET_PREFIX = "disc_packet_"
    private const val SEEN_PREFIX = "disc_seen_"

    override fun migrate(db: SupportSQLiteDatabase) {
        // Exactly what Room generates for the v20 entities (validated after migration).
        db.execSQL("CREATE TABLE IF NOT EXISTS `subscriptions` (`creatorPub` TEXT NOT NULL, `followedAt` INTEGER NOT NULL, PRIMARY KEY(`creatorPub`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `followers` (`followerPub` TEXT NOT NULL, `followedPub` TEXT NOT NULL, `since` INTEGER NOT NULL, PRIMARY KEY(`followerPub`, `followedPub`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_followers_followedPub` ON `followers` (`followedPub`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `creator_prefs` (`creatorPub` TEXT NOT NULL, `shareOnward` INTEGER NOT NULL, `mirrorOptIn` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`creatorPub`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `discovery_cache` (`creatorPub` TEXT NOT NULL, `packetJson` TEXT NOT NULL, `announcedAt` INTEGER NOT NULL, `receivedAt` INTEGER NOT NULL, PRIMARY KEY(`creatorPub`))")

        val now = System.currentTimeMillis()
        db.execSQL(
            "INSERT OR IGNORE INTO subscriptions (creatorPub, followedAt) " +
                "SELECT publicKeyB64, ? FROM peers WHERE isFollowing = 1 AND isCreator = 1",
            arrayOf<Any?>(now)
        )
        db.execSQL(
            "INSERT OR IGNORE INTO followers (followerPub, followedPub, since) " +
                "SELECT publicKeyB64, '', ? FROM peers WHERE isFollowing = 1 AND isCreator = 0",
            arrayOf<Any?>(now)
        )
        db.execSQL("UPDATE peers SET isFollowing = 0 WHERE isFollowing = 1 AND isCreator = 0")

        copyDiscoveryCache(db)
    }

    private fun copyDiscoveryCache(db: SupportSQLiteDatabase) {
        val seen = HashMap<String, Long>()
        db.query("SELECT `key`, `value` FROM app_settings WHERE `key` LIKE '$SEEN_PREFIX%'").use { c ->
            while (c.moveToNext()) {
                val at = c.getString(1)?.toLongOrNull() ?: continue
                seen[c.getString(0).removePrefix(SEEN_PREFIX)] = at
            }
        }
        val lastSeen = HashMap<String, Long>()
        db.query("SELECT publicKeyB64, lastSeenAt FROM peers").use { c ->
            while (c.moveToNext()) lastSeen[c.getString(0)] = c.getLong(1)
        }
        db.query("SELECT `key`, `value` FROM app_settings WHERE `key` LIKE '$PACKET_PREFIX%'").use { c ->
            while (c.moveToNext()) {
                val creator = c.getString(0).removePrefix(PACKET_PREFIX)
                val json = c.getString(1) ?: continue
                val announcedAt = announcedAtOf(json) ?: continue
                // Pre-V1 rows have no receipt time; lastSeenAt was refreshed on every receipt then.
                val receivedAt = seen[creator] ?: lastSeen[creator] ?: 0L
                db.execSQL(
                    "INSERT OR IGNORE INTO discovery_cache (creatorPub, packetJson, announcedAt, receivedAt) VALUES (?, ?, ?, ?)",
                    arrayOf<Any?>(creator, json, announcedAt, receivedAt)
                )
            }
        }
    }

    /** The signed timestamp of a cached `ANNOUNCE_DISCOVERABLE` packet, or null if it does not parse. */
    internal fun announcedAtOf(packetJson: String): Long? = try {
        com.noslop.app.mesh.NetworkPacket.fromJson(packetJson).getAnnounceDiscoverablePayload()?.timestamp
    } catch (e: Exception) {
        null
    }
}
