package dev.photohub.shared

import dev.photohub.shared.source.drive.parseCameraFileName
import dev.photohub.shared.source.drive.parseDottedDateTimeFileName
import dev.photohub.shared.source.drive.parseFacebookFileName
import dev.photohub.shared.source.drive.parseFileNameCaptureDate
import dev.photohub.shared.source.drive.parseWhatsAppFileName
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DriveDatesTest {

    @Test
    fun parsesImgPrefixedWhatsAppFileName() {
        val epochMs = parseWhatsAppFileName("IMG-20230923-WA0003.jpg", TimeZone.UTC)
        assertEquals("2023-09-23T00:00:00Z", kotlinx.datetime.Instant.fromEpochMilliseconds(epochMs!!).toString())
    }

    @Test
    fun parsesVidPrefixedWhatsAppFileName() {
        val epochMs = parseWhatsAppFileName("VID-20220417-WA0000.mp4", TimeZone.UTC)
        assertEquals("2022-04-17T00:00:00Z", kotlinx.datetime.Instant.fromEpochMilliseconds(epochMs!!).toString())
    }

    @Test
    fun ignoresNonWhatsAppFileNames() {
        assertNull(parseWhatsAppFileName("20260812_194605.jpg"))
        assertNull(parseWhatsAppFileName("vacation.jpg"))
    }

    @Test
    fun rejectsImpossibleDates() {
        assertNull(parseWhatsAppFileName("IMG-20231399-WA0000.jpg"))
    }

    @Test
    fun parsesWhatsAppFileNameWrappedInUploadUuidAndHash() {
        // Real shape seen on MEGA: a prior upload step (ArchivePaths.fileName)
        // wraps the original name in a UUID prefix and a short hash suffix.
        val epochMs = parseWhatsAppFileName(
            "d32cb200-2fdf-408d-a3d3-92f862c45f4b-IMG-20230320-WA0002-870cb7b9.jpg",
            TimeZone.UTC,
        )
        assertEquals("2023-03-20T00:00:00Z", Instant.fromEpochMilliseconds(epochMs!!).toString())
    }

    @Test
    fun parsesBareCameraTimestampFileName() {
        val epochMs = parseCameraFileName("20240615_192409.jpg", TimeZone.UTC)
        assertEquals("2024-06-15T19:24:09Z", Instant.fromEpochMilliseconds(epochMs!!).toString())
    }

    @Test
    fun parsesImgPrefixedCameraTimestampFileName() {
        val epochMs = parseCameraFileName("IMG_20220113_133605.jpg", TimeZone.UTC)
        assertEquals("2022-01-13T13:36:05Z", Instant.fromEpochMilliseconds(epochMs!!).toString())
    }

    @Test
    fun parsesCameraTimestampWithBurstSuffix() {
        val epochMs = parseCameraFileName("IMG_20170903_142737708.jpg", TimeZone.UTC)
        assertEquals("2017-09-03T14:27:37Z", Instant.fromEpochMilliseconds(epochMs!!).toString())
    }

    @Test
    fun parsesScreenshotTimestampFileName() {
        val epochMs = parseCameraFileName("Screenshot_20250223_150957_Maps.jpg", TimeZone.UTC)
        assertEquals("2025-02-23T15:09:57Z", Instant.fromEpochMilliseconds(epochMs!!).toString())
    }

    @Test
    fun parsesCameraTimestampWrappedInUploadUuidAndHash() {
        val epochMs = parseCameraFileName(
            "05dfb567-233c-4bbf-bca9-f2d560c9b9be-20261125_130635-980c78c6.jpg",
            TimeZone.UTC,
        )
        assertEquals("2026-11-25T13:06:35Z", Instant.fromEpochMilliseconds(epochMs!!).toString())
    }

    @Test
    fun ignoresNonCameraTimestampFileNames() {
        assertNull(parseCameraFileName("IMG_0616.HEIC"))
        assertNull(parseCameraFileName("Kitchen-North.jpg"))
        assertNull(parseCameraFileName("vacation.jpg"))
    }

    @Test
    fun rejectsImpossibleCameraTimestamps() {
        assertNull(parseCameraFileName("IMG_20221399_250000.jpg"))
    }

    @Test
    fun parsesDottedExportStyleFileName() {
        val epochMs = parseDottedDateTimeFileName("2021-08-22 19.46.41.jpg", TimeZone.UTC)
        assertEquals("2021-08-22T19:46:41Z", Instant.fromEpochMilliseconds(epochMs!!).toString())
    }

    @Test
    fun parsesWhatsAppDottedFileName() {
        val epochMs = parseDottedDateTimeFileName("WhatsApp Image 2022-01-01 at 07.53.56.jpeg", TimeZone.UTC)
        assertEquals("2022-01-01T07:53:56Z", Instant.fromEpochMilliseconds(epochMs!!).toString())
    }

    @Test
    fun parsesFacebookSavedImageFileName() {
        val epochMs = parseFacebookFileName("FB_IMG_1717236213722.jpg")
        assertEquals(1717236213722L, epochMs)
    }

    @Test
    fun rejectsImplausibleFacebookEpoch() {
        assertNull(parseFacebookFileName("FB_IMG_0000000000000.jpg"))
    }

    @Test
    fun captureDateTriesEveryPatternInOrder() {
        assertEquals(
            parseWhatsAppFileName("IMG-20230923-WA0003.jpg", TimeZone.UTC),
            parseFileNameCaptureDate("IMG-20230923-WA0003.jpg", TimeZone.UTC),
        )
        assertEquals(
            parseCameraFileName("20240615_192409.jpg", TimeZone.UTC),
            parseFileNameCaptureDate("20240615_192409.jpg", TimeZone.UTC),
        )
        assertEquals(1717236213722L, parseFileNameCaptureDate("FB_IMG_1717236213722.jpg", TimeZone.UTC))
        assertNull(parseFileNameCaptureDate("IMG_0616.HEIC", TimeZone.UTC))
        assertNull(parseFileNameCaptureDate("Kitchen-North.jpg", TimeZone.UTC))
    }
}
