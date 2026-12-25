package dev.photohub.shared.mega

import dev.photohub.shared.source.mega.parseMegaDateManifest
import dev.photohub.shared.source.mega.resolveMegaDateTaken
import dev.photohub.shared.source.mega.serializeMegaDateManifest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The photohub-dates.json sidecar keeps real capture dates for libraries
 * Silly imported into MEGA, whose node timestamps are immutable upload days.
 * Parsing must never fail a listing, so junk in -> empty manifest out.
 */
class MegaDateManifestTest {

    @Test
    fun parsesFilenameToEpochMap() {
        val manifest = parseMegaDateManifest(
            """{"IMG_0868.HEIC": 1770595200000, "IMG_0047.MOV": 1735689600000}""",
        )
        assertEquals(1770595200000L, manifest["IMG_0868.HEIC"])
        assertEquals(1735689600000L, manifest["IMG_0047.MOV"])
    }

    @Test
    fun blankAndMalformedInputIsEmpty() {
        assertTrue(parseMegaDateManifest(null).isEmpty())
        assertTrue(parseMegaDateManifest("").isEmpty())
        assertTrue(parseMegaDateManifest("not json").isEmpty())
        assertTrue(parseMegaDateManifest("""{"IMG_1.JPG": "tomorrow"}""").isEmpty())
    }

    @Test
    fun nonPositiveEpochsAreDropped() {
        val manifest = parseMegaDateManifest("""{"a.jpg": 0, "b.jpg": -5, "c.jpg": 123}""")
        assertEquals(mapOf("c.jpg" to 123L), manifest)
    }

    @Test
    fun serializeRoundTripsAndSortsKeys() {
        val manifest = mapOf("b.jpg" to 2L, "a.jpg" to 1L)
        val text = serializeMegaDateManifest(manifest)
        assertEquals(manifest, parseMegaDateManifest(text))
        assertTrue(text.indexOf("a.jpg") < text.indexOf("b.jpg"), text)
    }

    @Test
    fun manifestDateWinsOverFallback() {
        val manifest = mapOf("IMG_1.HEIC" to 42L)
        assertEquals(42L, resolveMegaDateTaken("IMG_1.HEIC", manifest, 999L))
        assertEquals(999L, resolveMegaDateTaken("IMG_2.HEIC", manifest, 999L))
    }
}
