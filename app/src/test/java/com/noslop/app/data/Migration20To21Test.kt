// FILE: app/src/test/java/com/noslop/app/data/Migration20To21Test.kt
package com.noslop.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * NOSLOP_CREATOR_CARD_V1: a real version-20 database (from app/schemas/.../20.json) opened through Room with
 * MIGRATION_20_21. Room validates the v21 schema. Legacy payment links are backed up to app settings and
 * cleared; the official node's link stays; nothing else changes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Migration20To21Test {

    private lateinit var context: Context
    private val dbName = "migration-20-21-test.db"
    private var room: NoSlopDatabase? = null

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        room?.close()
        context.deleteDatabase(dbName)
    }

    private fun schemaFile(version: Int): File {
        var dir: File? = File(".").canonicalFile
        while (dir != null) {
            val f = File(dir, "app/schemas/com.noslop.app.data.NoSlopDatabase/$version.json")
            if (f.exists()) return f
            val g = File(dir, "schemas/com.noslop.app.data.NoSlopDatabase/$version.json")
            if (g.exists()) return g
            dir = dir.parentFile
        }
        error("Could not locate schema $version.json")
    }

    private fun createVersion20(): SQLiteDatabase {
        val schema = JsonParser.parseString(schemaFile(20).readText()).asJsonObject.getAsJsonObject("database")
        val file = context.getDatabasePath(dbName)
        file.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        for (entity in schema.getAsJsonArray("entities")) {
            val e = entity.asJsonObject
            val table = e.get("tableName").asString
            db.execSQL(e.get("createSql").asString.replace("\${TABLE_NAME}", table))
            e.getAsJsonArray("indices")?.forEach { idx ->
                db.execSQL(idx.asJsonObject.get("createSql").asString.replace("\${TABLE_NAME}", table))
            }
        }
        for (q in schema.getAsJsonArray("setupQueries")) db.execSQL(q.asString)
        db.version = 20
        return db
    }

    private fun SQLiteDatabase.peer(pub: String, fundMeLink: String?) {
        insertOrThrow("peers", null, ContentValues().apply {
            put("publicKeyB64", pub); put("handle", pub); put("tripcode", "t"); put("onionAddress", "$pub.onion")
            put("encPublicKeyB64", ""); put("isTrusted", 0); put("isOnline", 0); put("lastSeenAt", 1L)
            put("isTemporary", 0); put("isDiscoverable", 1); put("isCreator", 1); put("isFollowing", 0)
            put("relationship", "NONE"); put("fundMeLink", fundMeLink); put("bio", "kept")
        })
    }

    @Test
    fun legacyPaymentLinks_areBackedUpAndCleared_officialLinkStays() = runBlocking<Unit> {
        val official = NoSlopRepository.OFFICIAL_CREATOR_PUBKEY
        createVersion20().apply {
            peer("creatorA", "https://a.example/give")
            peer("creatorB", null)
            peer(official, "https://donate.example/official")
            close()
        }
        room = Room.databaseBuilder(context, NoSlopDatabase::class.java, dbName)
            .addMigrations(NoSlopDatabase.MIGRATION_20_21)
            .allowMainThreadQueries()
            .build()
        val db = room!!

        assertNull(db.peerDao().getPeerByPublicKey("creatorA")!!.fundMeLink)
        assertEquals("https://a.example/give", db.appSettingDao().getSetting("${Migration20To21.LEGACY_FUND_LINK_PREFIX}creatorA"))
        assertNull(db.appSettingDao().getSetting("${Migration20To21.LEGACY_FUND_LINK_PREFIX}creatorB"))
        assertEquals("https://donate.example/official", db.peerDao().getPeerByPublicKey(official)!!.fundMeLink)
        assertNull(db.appSettingDao().getSetting("${Migration20To21.LEGACY_FUND_LINK_PREFIX}$official"))
        assertEquals("kept", db.peerDao().getPeerByPublicKey("creatorA")!!.bio)
        assertEquals(3, db.peerDao().getAllPeersList().size)
        assertNull("the cards table starts empty", db.discoveryDao().getCard("creatorA"))
    }
}
