// FILE: app/src/main/java/com/noslop/app/data/HubLogin.kt
package com.noslop.app.data

import org.json.JSONObject

/**
 * NOSLOP_SEC_F03_V1 — the rules for the Home HUB's web login (`/api/auth/qr/init`, `/api/auth/qr/verify`).
 *
 * The Hub's web page shows a session id (as a QR code, or in the reply to `init` when linking), and the
 * phone proves who it is by signing that id with the personal identity key. The Hub verifies the
 * signature over the id exactly as sent, so the id is the whole signed message and it comes from outside
 * the app. Before, any string was signed: a QR code or a host posing as a Hub could hand over a mesh
 * signed string (an envelope, a post, an `ANNOUNCE_PEER`, a handshake) and get it back signed in the
 * user's name, posted to a host of its own choosing.
 *
 * Without a change on the Hub the signed message can't get a label of its own (see [HubClient] for the
 * labelled form the owner API uses), so the id is restricted instead:
 *
 * * [isSafeSessionId]: one token of 16–128 characters from `A-Z a-z 0-9 _ - + / =`. Every string the
 *   mesh signs contains `:` (the length-prefixed and colon-joined forms) or `|` (the pipe-joined forms),
 *   so no accepted id can be one of them, whatever the Hub's id format is (UUID, hex, Base64).
 * * [resolveQrLoginHost]: a scanned code is answered only at the Hub this phone is linked to.
 * * [isVerifySuccess]: only HTTP 200 is a login. 404 used to count, so any web server "linked".
 *
 * Pure functions, tested in `HubLoginTest`.
 */
object HubLogin {
    private val SESSION_ID = Regex("^[A-Za-z0-9_+/=-]{16,128}$")
    private val HOST = Regex("^[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?$")
    private val LOOPBACK_ALIASES = setOf("localhost", "127.0.0.1", "0.0.0.0")

    /** Whether [sessionId] may be signed with the identity key (see the class comment). */
    fun isSafeSessionId(sessionId: String?): Boolean = sessionId != null && SESSION_ID.matches(sessionId)

    /** A bare host name or IPv4 address in lower case: no port, path, user info or whitespace. */
    fun isValidHost(host: String?): Boolean = host != null && HOST.matches(host)

    /** The LAN address in a `hub_deployment_status` value ("Active at 192.168.1.20"), or null. */
    fun hubLanAddress(hubDeploymentStatus: String?): String? =
        hubDeploymentStatus?.takeIf { it.contains("Active at ") }
            ?.substringAfter("Active at ")?.trim()?.lowercase()?.takeIf { isValidHost(it) }

    /**
     * The host a scanned login code is answered at, or null when it must be refused: no Hub is linked,
     * or the code names a host other than the linked Hub's LAN address or our own onion address (the
     * Hub publishes its web port on the personal onion). A loopback alias (the page opened on the Hub
     * itself, or a Hub bound to 0.0.0.0) stands for the linked LAN address.
     */
    fun resolveQrLoginHost(qrHost: String?, hubDeploymentStatus: String?, ownOnion: String?): String? {
        if (hubDeploymentStatus.isNullOrBlank() || qrHost == null) return null
        val lan = hubLanAddress(hubDeploymentStatus)
        val host = qrHost.trim().lowercase()
        if (host in LOOPBACK_ALIASES) return lan
        val own = ownOnion?.trim()?.lowercase()?.takeIf { it.endsWith(".onion") && isValidHost(it) }
        return host.takeIf { isValidHost(it) && (it == lan || it == own) }
    }

    /** The body of `POST /api/auth/qr/verify` (the Hub's existing fields, escaped by org.json). */
    fun verifyBody(sessionId: String, publicKeyB64: String, signatureB64: String): String =
        JSONObject().apply {
            put("session_id", sessionId)
            put("public_key", publicKeyB64)
            put("signature", signatureB64)
        }.toString()

    /** Only 200 means the Hub accepted the login. */
    fun isVerifySuccess(httpCode: Int): Boolean = httpCode == 200
}
