// FILE: app/src/main/java/com/noslop/app/data/Migration20To21.kt
package com.noslop.app.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * NOSLOP_CREATOR_CARD_V1: schema 20 -> 21 (ADR-013).
 *
 *  1. Adds `creator_cards`, the highest verified signed card per creator.
 *  2. From now on a payment (fund) link is shown only when it came from a verified card. Links already in
 *     `peers.fundMeLink` came from `ANNOUNCE_DISCOVERABLE`, whose older signature forms leave the link
 *     unsigned (TECHNICAL_REFERENCE §16.69), so they are cleared. Each is first copied to the app setting
 *     `legacy_fund_link_<key>`, so nothing is lost and this can be undone. The official node's link is a
 *     constant in the app, not network data, and is left alone.
 */
object Migration20To21 : Migration(20, 21) {

    const val LEGACY_FUND_LINK_PREFIX = "legacy_fund_link_"

    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `creator_cards` (`creatorPub` TEXT NOT NULL, `revision` INTEGER NOT NULL, " +
                "`signature` TEXT NOT NULL, `cardJson` TEXT NOT NULL, `issuedAt` INTEGER NOT NULL, `expiresAt` INTEGER NOT NULL, " +
                "`receivedAt` INTEGER NOT NULL, PRIMARY KEY(`creatorPub`))"
        )
        val official = NoSlopRepository.OFFICIAL_CREATOR_PUBKEY
        db.execSQL(
            "INSERT OR REPLACE INTO app_settings (`key`, `value`) " +
                "SELECT '$LEGACY_FUND_LINK_PREFIX' || publicKeyB64, fundMeLink FROM peers " +
                "WHERE fundMeLink IS NOT NULL AND fundMeLink != '' AND publicKeyB64 != ?",
            arrayOf<Any?>(official)
        )
        db.execSQL(
            "UPDATE peers SET fundMeLink = NULL WHERE fundMeLink IS NOT NULL AND publicKeyB64 != ?",
            arrayOf<Any?>(official)
        )
    }
}
