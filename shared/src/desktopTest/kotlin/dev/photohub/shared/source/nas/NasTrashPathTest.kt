package dev.photohub.shared.source.nas

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * NAS delete is a move into `.silly-trash` under the share root, preserving
 * the relative path. These paths are the safety net for pruning the only
 * remaining copy of a photo, so they must stay inside the configured root.
 */
class NasTrashPathTest {

    @Test
    fun preservesPathRelativeToShareRoot() {
        assertEquals(
            "/share/Photos/.silly-trash/2024/06/IMG_1.jpg",
            nasTrashPath("/share/Photos/2024/06/IMG_1.jpg", "/share/Photos"),
        )
    }

    @Test
    fun rootSlashKeepsLeadingTrashAtShareTop() {
        assertEquals(
            "/.silly-trash/share/Photos/IMG_1.jpg",
            nasTrashPath("/share/Photos/IMG_1.jpg", "/"),
        )
    }

    @Test
    fun uniquifierGoesBeforeExtension() {
        assertEquals(
            "/share/Photos/.silly-trash/IMG_1-ab12cd34.jpg",
            nasTrashPath("/share/Photos/IMG_1.jpg", "/share/Photos", "ab12cd34"),
        )
        assertEquals(
            "/share/Photos/.silly-trash/IMG_1-ab12cd34",
            nasTrashPath("/share/Photos/IMG_1", "/share/Photos", "ab12cd34"),
        )
    }

    @Test
    fun detectsPathsAlreadyInTrash() {
        assertTrue(isNasTrashPath("/share/Photos/.silly-trash/2024/a.jpg", "/share/Photos"))
        assertTrue(isNasTrashPath("/.silly-trash/a.jpg", "/"))
        assertFalse(isNasTrashPath("/share/Photos/2024/a.jpg", "/share/Photos"))
        assertFalse(isNasTrashPath("/share/Photos/.silly-trash-backup/a.jpg", "/share/Photos"))
    }
}
