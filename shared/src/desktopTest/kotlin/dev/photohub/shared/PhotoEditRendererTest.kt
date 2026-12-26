package dev.photohub.shared

import com.drew.imaging.ImageMetadataReader
import com.drew.metadata.exif.ExifDirectoryBase
import com.drew.metadata.exif.ExifIFD0Directory
import com.drew.metadata.exif.ExifSubIFDDirectory
import dev.photohub.shared.model.PhotoEditOptions
import dev.photohub.shared.platform.renderEditedImage
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import okio.Path.Companion.toPath
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Verifies the JPEG edit path writes smaller pixels and keeps the capture date. */
class PhotoEditRendererTest {

    @Test
    fun rendersScaledJpegWithCaptureDateInExif() = runTest {
        val dir = Files.createTempDirectory("photo-edit-test").toFile()
        val source = File(dir, "source.png")
        val output = File(dir, "edited.jpg")
        val capturedAt = 1_767_000_000_000L

        ImageIO.write(
            BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB),
            "png",
            source,
        )

        val result = renderEditedImage(
            sourceRef = source.absolutePath,
            target = output.absolutePath.toPath(),
            options = PhotoEditOptions(reduceSize = true, percent = 50),
            dateTakenEpochMs = capturedAt,
        ).getOrThrow()

        assertEquals(200, result.width)
        assertEquals(100, result.height)
        assertEquals(400, result.originalWidth)
        assertEquals(200, result.originalHeight)
        assertTrue(output.isFile)
        assertTrue(result.sizeBytes > 0)

        val metadata = ImageMetadataReader.readMetadata(output)
        val expected = Instant.fromEpochMilliseconds(capturedAt)
            .toLocalDateTime(TimeZone.currentSystemDefault())
            .let { date ->
                "${date.year.toString().padStart(4, '0')}:" +
                    "${date.monthNumber.toString().padStart(2, '0')}:" +
                    "${date.dayOfMonth.toString().padStart(2, '0')} " +
                    "${date.hour.toString().padStart(2, '0')}:" +
                    "${date.minute.toString().padStart(2, '0')}:" +
                    "${date.second.toString().padStart(2, '0')}"
            }

        val ifd0 = metadata.getFirstDirectoryOfType(ExifIFD0Directory::class.java)
        val subIfd = metadata.getFirstDirectoryOfType(ExifSubIFDDirectory::class.java)
        assertEquals(expected, ifd0?.getString(ExifDirectoryBase.TAG_DATETIME)?.trim())
        assertEquals(expected, subIfd?.getString(ExifDirectoryBase.TAG_DATETIME_ORIGINAL)?.trim())
        assertEquals(expected, subIfd?.getString(ExifDirectoryBase.TAG_DATETIME_DIGITIZED)?.trim())
    }
}
