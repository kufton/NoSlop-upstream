package com.noslop.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MediaIdsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun acceptsRealisticIds() {
        listOf("dm-IMG_2031.jpg", "3f2a9c1e-77aa-4b1e-9d51-0c0c0c0c0c0c.mp4", "photo..final.png", "a b.jpg")
            .forEach { assertTrue(it, MediaIds.isSafe(it)) }
    }

    @Test fun rejectsTraversalAndSeparators() {
        listOf(
            "../../databases/mesh.db", "..", ".", "a/b", "/etc/passwd", "..\\..\\x",
            "a\u0000b", "", "x".repeat(256)
        ).forEach { assertFalse(it, MediaIds.isSafe(it)) }
        assertFalse(MediaIds.isSafe(null))
    }

    @Test fun resolveInsideStaysInBase() {
        val base = tmp.newFolder("NoSlop")
        assertEquals(File(base, "ok.jpg"), MediaIds.resolveInside(base, "ok.jpg"))
        assertNull(MediaIds.resolveInside(base, "../outside.txt"))
        assertNull(MediaIds.resolveInside(base, "sub/file"))
    }

    @Test fun resolveInsideRejectsSymlinkEscape() {
        val base = tmp.newFolder("NoSlop")
        val secret = tmp.newFile("secret.db")
        val link = File(base, "evil.jpg")
        try {
            java.nio.file.Files.createSymbolicLink(link.toPath(), secret.toPath())
        } catch (e: Exception) {
            return // filesystem without symlink support; nothing to assert
        }
        assertNull(MediaIds.resolveInside(base, "evil.jpg"))
    }
}
