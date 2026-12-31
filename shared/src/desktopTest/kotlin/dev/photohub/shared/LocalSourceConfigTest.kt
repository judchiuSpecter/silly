package dev.photohub.shared

import dev.photohub.shared.model.LocalSourceConfig
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalSourceConfigTest {

    @Test
    fun emptyBucketListIncludesEverything() {
        val config = LocalSourceConfig()
        assertTrue(config.includesBucket("DCIM/Camera"))
        assertTrue(config.includesBucket("Pictures/Screenshots"))
        assertTrue(config.includesBucket(null))
    }

    @Test
    fun explicitBucketListMatchesPathAndLeafName() {
        val config = LocalSourceConfig(includeBuckets = listOf("DCIM/Camera"))
        assertTrue(config.includesBucket("DCIM/Camera"))
        // Pre-Android-10 scanners only see the leaf bucket name.
        assertTrue(config.includesBucket("Camera"))
        assertFalse(config.includesBucket("Pictures"))
        assertFalse(config.includesBucket(null))
    }

    @Test
    fun togglingOffFromAllMaterialisesAllButThatBucket() {
        val all = listOf("DCIM/Camera", "Pictures", "Pictures/Screenshots")
        val next = LocalSourceConfig.toggleIncludedBucket(emptyList(), "Pictures", all)
        assertEquals(listOf("DCIM/Camera", "Pictures/Screenshots"), next)
    }

    @Test
    fun togglingTheLastMissingBucketBackCollapsesToAll() {
        val all = listOf("DCIM/Camera", "Pictures")
        val next = LocalSourceConfig.toggleIncludedBucket(listOf("DCIM/Camera"), "Pictures", all)
        assertEquals(emptyList(), next, "empty is the canonical 'all buckets' value")
    }

    @Test
    fun togglingAddsAndRemovesMembership() {
        val all = listOf("DCIM/Camera", "Pictures", "Movies")
        val added = LocalSourceConfig.toggleIncludedBucket(listOf("Pictures"), "Movies", all)
        assertEquals(listOf("Pictures", "Movies"), added)
        val removed = LocalSourceConfig.toggleIncludedBucket(added, "Pictures", all)
        assertEquals(listOf("Movies"), removed)
    }

    @Test
    fun bucketListRoundTripsThroughConfigJson() {
        val config = LocalSourceConfig(
            roots = listOf("/home/user/Pictures"),
            includeBuckets = listOf("DCIM/Camera", "Pictures/Screenshots"),
        )
        val decoded = Json.decodeFromString<LocalSourceConfig>(Json.encodeToString(config))
        assertEquals(config, decoded)
    }

    @Test
    fun legacyConfigWithoutBucketsDecodesWithEmptyList() {
        val decoded = Json.decodeFromString<LocalSourceConfig>("""{"roots":["/pics"]}""")
        assertEquals(listOf("/pics"), decoded.roots)
        assertEquals(emptyList(), decoded.includeBuckets)
        assertTrue(decoded.includeVideos)
    }
}
