package dev.photohub.shared

import dev.photohub.shared.platform.renderThumbnail
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies that video files (which ImageIO cannot decode) still get a
 * thumbnail via the ffmpeg frame-extraction fallback on desktop.
 */
class VideoThumbnailTest {

    @Test
    fun rendersVideoFrameThumbnailViaFfmpeg() = runTest {
        if (!runCommand(listOf("ffmpeg", "-version"))) return@runTest

        val dir = Files.createTempDirectory("video-thumb-test").toFile()
        val source = File(dir, "clip.mp4")
        val target = File(dir, "thumb.jpg")

        val generated = runCommand(
            listOf(
                "ffmpeg", "-v", "error", "-y",
                "-f", "lavfi", "-i", "testsrc=duration=2:size=640x480:rate=15",
                "-c:v", "libx264", "-pix_fmt", "yuv420p",
                source.absolutePath,
            ),
        ) || runCommand(
            listOf(
                "ffmpeg", "-v", "error", "-y",
                "-f", "lavfi", "-i", "testsrc=duration=2:size=640x480:rate=15",
                "-c:v", "mpeg4", "-pix_fmt", "yuv420p",
                source.absolutePath,
            ),
        )
        assertTrue(generated && source.isFile && source.length() > 0, "ffmpeg could not create a test video")

        val ok = renderThumbnail(
            sourceRef = source.absolutePath,
            target = target.absolutePath.toPath(),
            maxEdge = 200,
            allowFullHeicFallback = false,
        )

        assertTrue(ok, "renderThumbnail should extract a video frame")
        assertTrue(target.isFile && target.length() > 0)
        val image = assertNotNull(ImageIO.read(target))
        assertTrue(image.width in 1..200 && image.height in 1..200, "unexpected size ${image.width}x${image.height}")
        // testsrc is colourful noise; a blank capture would be near-uniform.
        assertTrue(image.getRGB(image.width / 2, image.height / 2) != 0)
    }

    private fun runCommand(command: List<String>): Boolean = runCatching {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val finished = process.waitFor(60, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            false
        } else {
            process.exitValue() == 0
        }
    }.getOrDefault(false)
}
