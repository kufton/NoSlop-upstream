// FILE: app/src/main/java/com/noslop/app/mesh/CreatorCard.kt
package com.noslop.app.mesh

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName
import com.noslop.app.crypto.CryptoService

/**
 * NOSLOP_CREATOR_CARD_V1 (ADR-013, discovery plan Phase 2): the signed creator card.
 *
 * A self-contained record signed by the creator's key. Unlike `ANNOUNCE_DISCOVERABLE` it has one
 * canonical, length-prefixed, domain-separated signing string that covers every field shown or stored,
 * a monotonic [CreatorCardPayload.revision] for rollback protection, and its own validity window, so a
 * cached card stays usable through an outage and a relay may re-wrap it in its own envelope.
 *
 * Absent optional fields travel as "" (never null) so the signed string has exactly one form.
 */
@Keep
data class CreatorCardPayload(
    @SerializedName("v") val v: Int,
    @SerializedName("creator_pub") val creatorPub: String,
    @SerializedName("handle") val handle: String,
    @SerializedName("onion_address") val onionAddress: String,
    @SerializedName("enc_public_key") val encPublicKey: String,
    @SerializedName("is_creator") val isCreator: Boolean,
    @SerializedName("fund_link") val fundLink: String,
    @SerializedName("avatar_b64") val avatarB64: String,
    @SerializedName("bio") val bio: String,
    @SerializedName("mirror_policy") val mirrorPolicy: String,
    @SerializedName("revision") val revision: Long,
    @SerializedName("issued_at") val issuedAt: Long,
    @SerializedName("expires_at") val expiresAt: Long,
    @SerializedName("signature") val signature: String,
)

object CreatorCard {
    const val TYPE = "CREATOR_CARD"
    const val VERSION = 1
    private const val DOMAIN = "noslop-creator-card-v1"

    /** A card may be issued at most this far in the future (clock skew). */
    const val MAX_FUTURE_SKEW_MS = 10 * 60 * 1000L

    /** Longest validity window a card may claim. [OPEN] owner question (a) in ADR-013. */
    const val MAX_LIFETIME_MS = 7L * 24 * 60 * 60 * 1000L

    const val MAX_HANDLE = 64
    const val MAX_BIO = 1_000
    const val MAX_FUND_LINK = 512
    const val MAX_AVATAR_B64 = 96 * 1024

    /** The only mirror policy defined so far. [OPEN] owner question (b) in ADR-013. */
    val MIRROR_POLICIES = setOf("none")

    /** The exact string the creator signs. Every field but the signature, in a fixed order. */
    fun signingString(p: CreatorCardPayload): String = CryptoService.encodeForSigning(
        DOMAIN, p.v.toString(), p.creatorPub, p.handle, p.onionAddress, p.encPublicKey, p.isCreator.toString(),
        p.fundLink, p.avatarB64, p.bio, p.mirrorPolicy, p.revision.toString(), p.issuedAt.toString(), p.expiresAt.toString()
    )

    /** Builds and signs a card for [keys]. [revision] must be higher than any card sent before. */
    fun create(
        keys: CryptoService.IdentityKeys,
        handle: String,
        onionAddress: String,
        fundLink: String?,
        avatarB64: String?,
        bio: String?,
        revision: Long,
        issuedAt: Long,
        lifetimeMs: Long = MAX_LIFETIME_MS,
    ): CreatorCardPayload {
        val unsigned = CreatorCardPayload(
            v = VERSION, creatorPub = keys.publicKeyB64, handle = handle, onionAddress = onionAddress,
            encPublicKey = keys.encPublicKeyB64, isCreator = true, fundLink = fundLink.orEmpty(),
            avatarB64 = avatarB64.orEmpty(), bio = bio.orEmpty(), mirrorPolicy = "none",
            revision = revision, issuedAt = issuedAt, expiresAt = issuedAt + lifetimeMs.coerceAtMost(MAX_LIFETIME_MS),
            signature = "",
        )
        return unsigned.copy(signature = CryptoService.sign(signingString(unsigned), keys.privateKeyB64))
    }

    /** Why a card was refused, for logs and tests. */
    enum class Rejection { BAD_VERSION, BAD_SIGNATURE, ONION_NOT_DERIVED, NOT_A_CREATOR, FUTURE, EXPIRED, LIFETIME, OVERSIZED, BAD_FUND_LINK, BAD_MIRROR_POLICY }

    /**
     * Stateless checks, in order of cost. Null means valid. Revision and rollback need stored state and are
     * decided by [revisionVerdict].
     */
    fun validate(p: CreatorCardPayload, now: Long): Rejection? {
        if (p.v != VERSION) return Rejection.BAD_VERSION // no fallback to another format (no downgrade)
        if (p.handle.length > MAX_HANDLE || p.bio.length > MAX_BIO || p.fundLink.length > MAX_FUND_LINK ||
            p.avatarB64.length > MAX_AVATAR_B64) return Rejection.OVERSIZED
        if (!p.isCreator) return Rejection.NOT_A_CREATOR
        if (p.mirrorPolicy !in MIRROR_POLICIES) return Rejection.BAD_MIRROR_POLICY
        if (p.fundLink.isNotEmpty() && !isAcceptableFundLink(p.fundLink)) return Rejection.BAD_FUND_LINK
        if (p.issuedAt - now > MAX_FUTURE_SKEW_MS) return Rejection.FUTURE
        if (p.expiresAt <= now) return Rejection.EXPIRED
        if (p.expiresAt <= p.issuedAt || p.expiresAt - p.issuedAt > MAX_LIFETIME_MS) return Rejection.LIFETIME
        if (!CryptoService.verify(signingString(p), p.signature, p.creatorPub)) return Rejection.BAD_SIGNATURE
        if (!CryptoService.isOnionOf(p.creatorPub, p.onionAddress)) return Rejection.ONION_NOT_DERIVED
        return null
    }

    /** `https://` with a host, no credentials, no whitespace or control characters. */
    internal fun isAcceptableFundLink(link: String): Boolean {
        if (link.any { it.isWhitespace() || it.isISOControl() }) return false
        val uri = try { java.net.URI(link) } catch (e: Exception) { return false }
        return uri.scheme.equals("https", ignoreCase = false) && !uri.host.isNullOrBlank() && uri.rawUserInfo == null
    }

    /** How a verified card relates to the one already stored for its creator. */
    enum class RevisionVerdict { NEWER, DUPLICATE, ROLLBACK, CONFLICT }

    /**
     * [storedRevision]/[storedSignature] are those of the stored card, or null when there is none. A lower
     * revision is a rollback; the same revision is a duplicate only if it is the same signed card.
     */
    fun revisionVerdict(card: CreatorCardPayload, storedRevision: Long?, storedSignature: String?): RevisionVerdict = when {
        storedRevision == null || card.revision > storedRevision -> RevisionVerdict.NEWER
        card.revision < storedRevision -> RevisionVerdict.ROLLBACK
        card.signature == storedSignature -> RevisionVerdict.DUPLICATE
        else -> RevisionVerdict.CONFLICT
    }

    /** The next revision to send: strictly above the last one, and at least the issue time. */
    fun nextRevision(lastSent: Long?, now: Long): Long = maxOf((lastSent ?: 0L) + 1, now)

    /**
     * The card in [packet], or null when it is not a card or a field is missing. WHY the null checks: Gson
     * fills absent keys with null even for non-null Kotlin types, which would surface later as a crash.
     */
    @Suppress("SENSELESS_COMPARISON")
    fun parse(packet: NetworkPacket): CreatorCardPayload? {
        if (packet.type != TYPE || packet.payload == null || !packet.payload.isJsonObject) return null
        val p = try { com.noslop.app.util.Json.gson.fromJson(packet.payload, CreatorCardPayload::class.java) } catch (e: Exception) { return null }
            ?: return null
        val strings: List<String?> = listOf(p.creatorPub, p.handle, p.onionAddress, p.encPublicKey, p.fundLink, p.avatarB64, p.bio, p.mirrorPolicy, p.signature)
        if (strings.any { it == null }) return null
        val o = packet.payload.asJsonObject
        if (listOf("v", "is_creator", "revision", "issued_at", "expires_at").any { !o.has(it) }) return null
        return p
    }
}
