// FILE: app/src/test/java/com/noslop/app/data/Migration19To20Test.kt
package com.noslop.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.google.gson.JsonParser
import com.noslop.app.crypto.CryptoService
import com.noslop.app.mesh.AnnounceDiscoverablePayload
import com.noslop.app.mesh.NetworkPacket
import com.noslop.app.util.Json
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
import java.io.File

/**
 * NOSLOP_DISCOVERY_STATE_V1: builds a real version-19 database from the exported schema
 * (app/schemas/.../19.json), seeds the states the migration has to handle, then opens it through Room
 * with MIGRATION_19_20. Room validates every table against the v20 entities after migrating, so SQL that
 * does not produce exactly the v20 schema fails here. Then checks the copied data and that nothing old
 * was deleted (owner rule: nothing irreversible).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Migration19To20Test {

    private lateinit var context: Context
    private val dbName = "migration-19-20-test.db"
    private var room: NoSlopDatabase? = null

    private val bob = CryptoService.generateIdentity("bob")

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

    private fun createVersion19(): SQLiteDatabase {
        val schema = JsonParser.parseString(schemaFile(19).readText()).asJsonObject.getAsJsonObject("database")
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
        db.version = 19
        return db
    }

    private fun SQLiteDatabase.peer(pub: String, isFollowing: Int, isCreator: Int, lastSeenAt: Long = 1L, relationship: String = "NONE") {
        insertOrThrow("peers", null, ContentValues().apply {
            put("publicKeyB64", pub); put("handle", pub); put("tripcode", "t"); put("onionAddress", "$pub.onion")
            put("encPublicKeyB64", ""); put("isTrusted", if (relationship == "ACCEPTED") 1 else 0); put("isOnline", 0)
            put("lastSeenAt", lastSeenAt); put("isTemporary", 0); put("isDiscoverable", 1); put("isCreator", isCreator)
            put("isFollowing", isFollowing); put("relationship", relationship)
        })
    }

    private fun SQLiteDatabase.setting(key: String, value: String) {
        insertOrThrow("app_settings", null, ContentValues().apply { put("key", key); put("value", value) })
    }

    private fun SQLiteDatabase.message(id: String, peer: String) {
        insertOrThrow("chat_messages", null, ContentValues().apply {
            put("id", id); put("chatWithPeerPub", peer); put("senderPub", peer); put("ciphertext", "c"); put("nonce", "n")
            put("timestamp", 1L); put("isRead", 1); put("isLegacy", 0); put("deliveryStatus", "DELIVERED")
        })
    }

    private fun announcementJson(ts: Long): String {
        val signed = "${bob.publicKeyB64}:bobby:${bob.onionAddress}:${bob.encPublicKeyB64}:true::::$ts"
        val sig = CryptoService.sign(signed, bob.privateKeyB64)
        return NetworkPacket(
            id = "disc-1", hops = 2, senderId = bob.publicKeyB64, type = "ANNOUNCE_DISCOVERABLE",
            payload = Json.gson.toJsonTree(AnnounceDiscoverablePayload(bob.publicKeyB64, "bobby", bob.onionAddress, bob.encPublicKeyB64, isCreator = true, timestamp = ts, signature = sig)),
            signature = sig
        ).toJson()
    }

    @Test
    fun migrates19To20_copyingStateAndDeletingNothing() = runBlocking<Unit> {
        createVersion19().apply {
            peer(bob.publicKeyB64, isFollowing = 1, isCreator = 1)          // a creator we follow
            peer("fan", isFollowing = 1, isCreator = 0)                     // pre-v20: a peer that followed us
            peer("contact", isFollowing = 0, isCreator = 0, relationship = "ACCEPTED")
            peer("legacyCreator", isFollowing = 0, isCreator = 1, lastSeenAt = 4242L)
            setting("disc_packet_${bob.publicKeyB64}", announcementJson(1_700_000_000_000L))
            setting("disc_seen_${bob.publicKeyB64}", "1700000000500")
            setting("disc_packet_legacyCreator", announcementJson(1_600_000_000_000L)) // no disc_seen_: pre-V1
            setting("disc_packet_broken", "{not json")
            setting("is_discoverable_enabled", "true")
            message("m-1", "contact")
            close()
        }

        room = Room.databaseBuilder(context, NoSlopDatabase::class.java, dbName)
            .addMigrations(NoSlopDatabase.MIGRATION_19_20, NoSlopDatabase.MIGRATION_20_21)
            .allowMainThreadQueries()
            .build()
        val db = room!!
        val discovery = db.discoveryDao()

        // Follow state split by meaning.
        assertEquals(listOf(bob.publicKeyB64), discovery.subscribedKeys())
        assertTrue(db.peerDao().getPeerByPublicKey(bob.publicKeyB64)!!.isFollowing)
        assertEquals(listOf("fan"), discovery.followersOf("").first().map { it.followerPub })
        assertFalse("there it meant 'they follow me'", db.peerDao().getPeerByPublicKey("fan")!!.isFollowing)

        // Discovery cache copied, with receipt times.
        val bobCache = discovery.getCache(bob.publicKeyB64)!!
        assertEquals(1_700_000_000_000L, bobCache.announcedAt)
        assertEquals(1_700_000_000_500L, bobCache.receivedAt)
        assertEquals("disc-1", NetworkPacket.fromJson(bobCache.packetJson).id)
        assertEquals("no receipt time: falls back to lastSeenAt", 4242L, discovery.getCache("legacyCreator")!!.receivedAt)
        assertNull("an unparseable packet is skipped", discovery.getCache("broken"))

        // Nothing deleted.
        assertEquals(4, db.peerDao().getAllPeersList().size)
        assertNotNull(db.appSettingDao().getSetting("disc_packet_${bob.publicKeyB64}"))
        assertNotNull(db.appSettingDao().getSetting("disc_packet_broken"))
        assertEquals("true", db.appSettingDao().getSetting("is_discoverable_enabled"))
        assertEquals(1, discovery.messageCountWith("contact"))

        // New per-creator choices start empty (= off).
        assertNull(discovery.getPrefs(bob.publicKeyB64))
    }

    @Test
    fun emptyVersion19Database_migrates() = runBlocking<Unit> {
        createVersion19().close()
        room = Room.databaseBuilder(context, NoSlopDatabase::class.java, dbName)
            .addMigrations(NoSlopDatabase.MIGRATION_19_20, NoSlopDatabase.MIGRATION_20_21)
            .allowMainThreadQueries()
            .build()
        assertTrue(room!!.discoveryDao().subscribedKeys().isEmpty())
    }
}
