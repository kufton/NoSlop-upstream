package com.noslop.app.util

import java.io.File

/**
 * Media ids arrive off the wire (MEDIA_REQUEST, MediaMetadata, relay requests) and used to be
 * concatenated straight into file paths, so `../../databases/mesh.db` read or overwrote arbitrary
 * app files. Every place that turns a media id into a File must go through [resolveInside].
 *
 * Legit ids are file-name-like (`dm-<name>.jpg`, `<uuid>.mp4`), so we do not whitelist characters;
 * we require a single plain path component.
 */
object MediaIds {
    private const val MAX_LEN = 255

    fun isSafe(id: String?): Boolean {
        if (id.isNullOrEmpty() || id.length > MAX_LEN) return false
        if (id == "." || id == "..") return false
        return id.none { it == '/' || it == '\\' || it == '\u0000' }
    }

    /**
     * [base]/[id] if [id] is a safe single component whose canonical path stays inside [base]
     * (defends against symlinks too); otherwise null.
     */
    fun resolveInside(base: File, id: String?): File? {
        if (!isSafe(id)) return null
        val candidate = File(base, id!!)
        return try {
            val baseCanon = base.canonicalFile
            val canon = candidate.canonicalFile
            if (canon.parentFile == baseCanon) candidate else null
        } catch (e: java.io.IOException) {
            null
        }
    }
}
