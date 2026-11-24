// FILE: app/src/main/java/com/noslop/app/data/HubClient.kt
package com.noslop.app.data

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.noslop.app.crypto.CryptoService
import com.noslop.app.debug.Logger
import com.noslop.app.net.HttpClientProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * NOSLOP_HUB_OWNER_API_V1 — the phone's client for its own HAI-Net Home HUB.
 *
 * Every request is signed by the owner's personal identity (the Hub holds the same identity), in
 * four headers: `X-NoSlop-Hub-Key`, `X-NoSlop-Hub-Ts`, `X-NoSlop-Hub-Nonce` and `X-NoSlop-Hub-Sig` =
 * Ed25519 over `encodeForSigning("noslop-hub-api-v1", METHOD, PATH, ts, nonce, sha256hex(body bytes))`.
 * The Hub refuses anything unsigned, stale (±5 min), replayed or signed by another key; being able to
 * reach port 8080 on the LAN or the onion is no longer enough (hainet-noslop `hub::api`).
 *
 * Bodies are built with Gson ([com.noslop.app.util.Json.gson]) so packets the Hub passes on keep
 * their member order: the envelope signature covers Gson's rendering of the payload, and org.json
 * reorders members.
 *
 * Route: the Hub's onion on port 8080 over Tor. The private LAN address the Hub was linked at is tried
 * first only for the bulk transfers in [LAN_COMMANDS] / [LAN_PATHS], and only where the network security
 * config allows cleartext to it (it does not in a stock build).
 *
 * NOSLOP_SEC_F06_V1 — why the LAN route is that narrow. The owner signature proves the phone to the Hub;
 * nothing proves the Hub to the phone except the route. Over Tor, only the holder of our own identity
 * key can answer at the onion our key gives, and the stream is encrypted. `http://<lan-ip>:8080` is
 * neither: whoever answers at that address on the network the phone happens to be on reads the request
 * (the creator's private keys in `creator_identity_set`, DM text in `sync_push_dms`, the contact list),
 * can replay the still-fresh signed request to the real Hub's onion and read the answer, and can answer
 * itself (`get_mesh_peers` restores contacts as accepted; `sync_pull_dms` has the phone send DMs in the
 * user's name). So everything that carries a secret, or whose answer the phone acts on, goes by onion
 * only, and the onion is derived from our key here, never read from a stored or reported address.
 */
object HubClient {
    private const val TAG = "HUB_API"
    private const val LABEL = "noslop-hub-api-v1"
    private val JSON = "application/json".toMediaType()
    private val OCTETS = "application/octet-stream".toMediaType()
    private val random = SecureRandom()

    /**
     * NOSLOP_SEC_F06_V1: the `/api/invoke` commands that may use the cleartext LAN route. Their bodies
     * are the creator's public posts and public media, and nothing is done with the answer beyond
     * counting what the Hub took.
     */
    internal val LAN_COMMANDS = setOf("creator_content_sync", "creator_media_put")

    /** NOSLOP_SEC_F06_V1: as [LAN_COMMANDS], for whole paths. The backup archive is already encrypted. */
    internal val LAN_PATHS = setOf("/api/backup/push")

    /** Whether a request may leave by the cleartext LAN route (internal for tests). */
    internal fun lanRouteAllowed(path: String, cmd: String?): Boolean =
        if (path == "/api/invoke") cmd != null && cmd in LAN_COMMANDS else path in LAN_PATHS

    /** Whether the last request reached the Hub (for the Hub page). */
    @Volatile var lastReachedAt: Long = 0L

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun nonce(): String {
        val b = ByteArray(24)
        random.nextBytes(b)
        return android.util.Base64.encodeToString(b, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
    }

    /** The signature headers for one request (internal for tests). */
    internal fun signatureHeaders(keys: CryptoService.IdentityKeys, method: String, path: String, bodySha256Hex: String, now: Long = System.currentTimeMillis(), nonce: String = nonce()): Map<String, String> {
        val signed = CryptoService.encodeForSigning(LABEL, method, path, now.toString(), nonce, bodySha256Hex)
        return mapOf(
            "X-NoSlop-Hub-Key" to keys.publicKeyB64,
            "X-NoSlop-Hub-Ts" to now.toString(),
            "X-NoSlop-Hub-Nonce" to nonce,
            "X-NoSlop-Hub-Sig" to CryptoService.sign(signed, keys.privateKeyB64)
        )
    }

    private data class Route(val baseUrl: String, val client: OkHttpClient)

    private suspend fun routes(repo: NoSlopRepository, longTransfer: Boolean, allowLan: Boolean): List<Route> {
        val hubStatus = repo.getAppSetting("hub_deployment_status") ?: return emptyList()
        val out = mutableListOf<Route>()
        val isLegacy = hubStatus == "Active (Legacy Connection)"
        val lanIp = if (isLegacy || !allowLan) null else hubStatus.substringAfter("Active at ").trim()
        val canCleartextLan = NoSlopRepository.isPrivateLanAddress(lanIp) && lanIp != null && try {
            android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(lanIp)
        } catch (_: Throwable) { false }
        if (canCleartextLan && lanIp != null) {
            out.add(Route("http://$lanIp:8080", HttpClientProvider.rawClearnetClient.newBuilder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(if (longTransfer) 300 else 30, TimeUnit.SECONDS)
                .writeTimeout(if (longTransfer) 300 else 30, TimeUnit.SECONDS)
                .build()))
        }
        // NOSLOP_SEC_F06_V1: the onion our own key gives (the Hub holds the same identity), so the
        // answer can only come from a holder of that key.
        val onion = repo.getLocalIdentity()?.let { CryptoService.onionOf(it.publicKeyB64) }
        if (!onion.isNullOrBlank()) {
            val tor = if (longTransfer) HttpClientProvider.torClient.newBuilder()
                .readTimeout(600, TimeUnit.SECONDS).writeTimeout(600, TimeUnit.SECONDS).build() else HttpClientProvider.torClient
            out.add(Route("http://$onion:8080", tor))
        }
        return out
    }

    /**
     * Sends one signed request, trying each route in turn. [handle] reads the response (called only for
     * a 2xx); returns null when no route answered with success.
     */
    suspend fun <T> request(
        repo: NoSlopRepository,
        method: String,
        path: String,
        body: ByteArray,
        contentType: okhttp3.MediaType = JSON,
        longTransfer: Boolean = false,
        allowLan: Boolean = false,
        handle: (Response) -> T
    ): T? = requestWith(repo, method, path, sha256Hex(body), { body.toRequestBody(contentType) }, longTransfer, allowLan, handle)

    /** As [request], for a body given by a factory (a file streamed from disk) with its SHA-256. */
    suspend fun <T> requestWith(
        repo: NoSlopRepository,
        method: String,
        path: String,
        bodySha256Hex: String,
        bodyFactory: () -> okhttp3.RequestBody,
        longTransfer: Boolean,
        allowLan: Boolean = false,
        handle: (Response) -> T
    ): T? = withContext(Dispatchers.IO) {
        val keys = repo.getLocalIdentity() ?: return@withContext null
        for (route in routes(repo, longTransfer, allowLan)) {
            try {
                val builder = Request.Builder().url(route.baseUrl + path)
                // A fresh signature per attempt: the nonce must never be reused.
                signatureHeaders(keys, method, path, bodySha256Hex).forEach { (k, v) -> builder.header(k, v) }
                if (method == "POST") builder.post(bodyFactory()) else builder.get()
                route.client.newCall(builder.build()).execute().use { response ->
                    if (response.isSuccessful) {
                        lastReachedAt = System.currentTimeMillis()
                        return@withContext handle(response)
                    }
                    val err = response.body?.string()?.take(300)
                    Logger.warn(TAG, "$method $path via ${route.baseUrl.take(24)} returned HTTP ${response.code}: $err")
                    if (response.code == 401) return@withContext null // a refused signature won't pass on another route
                }
            } catch (e: Exception) {
                Logger.warn(TAG, "$method $path via ${route.baseUrl.take(24)} failed: ${e.message}")
            }
        }
        null
    }

    /** `/api/invoke` with a Gson body; the reply as a Gson object. */
    suspend fun invoke(repo: NoSlopRepository, cmd: String, args: JsonObject = JsonObject(), longTransfer: Boolean = false): JsonObject? {
        val body = JsonObject().apply { addProperty("cmd", cmd); add("args", args) }
        val bytes = com.noslop.app.util.Json.gson.toJson(body).toByteArray(Charsets.UTF_8)
        return request(repo, "POST", "/api/invoke", bytes, longTransfer = longTransfer, allowLan = lanRouteAllowed("/api/invoke", cmd)) { r ->
            val text = r.body?.string().orEmpty().ifBlank { "{}" }
            try { JsonParser.parseString(text).asJsonObject } catch (_: Exception) { JsonObject() }
        }
    }

    /** `/api/invoke` with a raw JSON args string (org.json callers); the reply as text. */
    suspend fun invokeRaw(repo: NoSlopRepository, cmd: String, argsJson: String): String? {
        val bytes = "{\"cmd\":${com.noslop.app.util.Json.gson.toJson(cmd)},\"args\":$argsJson}".toByteArray(Charsets.UTF_8)
        return request(repo, "POST", "/api/invoke", bytes) { r -> r.body?.string().orEmpty().ifBlank { "{}" } }
    }

    /** `hub_send`: each packet to the onion the phone chose. */
    suspend fun send(repo: NoSlopRepository, items: List<Pair<String, com.noslop.app.mesh.NetworkPacket>>): Boolean {
        if (items.isEmpty()) return true
        val arr = JsonArray()
        for ((onion, packet) in items) {
            arr.add(JsonObject().apply {
                addProperty("onion", onion)
                add("packet", com.noslop.app.util.Json.gson.toJsonTree(packet))
            })
        }
        val res = invoke(repo, "hub_send", JsonObject().apply { add("items", arr) }) ?: return false
        val rejected = res.get("rejected")?.takeIf { it.isJsonArray }?.asJsonArray
        if (rejected != null && rejected.size() > 0) Logger.warn(TAG, "hub_send: the Hub refused ${rejected.size()} item(s): $rejected")
        return true
    }

    /** `POST /api/backup/push`: the encrypted backup file as the raw body. */
    suspend fun pushBackup(repo: NoSlopRepository, file: java.io.File): Boolean = withContext(Dispatchers.IO) {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        requestWith(repo, "POST", "/api/backup/push", sha, { file.asRequestBody(OCTETS) }, longTransfer = true, allowLan = lanRouteAllowed("/api/backup/push", null)) { true } ?: false
    }

    fun JsonObject.str(key: String): String? = get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
    fun JsonObject.bool(key: String): Boolean = get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asBoolean ?: false
    fun JsonObject.obj(key: String): JsonObject? = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
    fun JsonElement.objOrNull(): JsonObject? = takeIf { it.isJsonObject }?.asJsonObject
}
