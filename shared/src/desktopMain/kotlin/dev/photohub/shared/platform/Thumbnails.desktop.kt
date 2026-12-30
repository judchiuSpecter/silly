package dev.photohub.shared.platform

import dev.photohub.shared.model.PhotoEditOptions
import dev.photohub.shared.model.RenderedImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Path
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.math.roundToInt

/**
 * Desktop thumbnail renderer built on ImageIO.
 *
 * Decoding is subsampled: rather than reading a 4K original into memory and then
 * shrinking it, the reader is told to skip pixels while decoding, which keeps
 * peak memory and CPU proportional to the thumbnail rather than the original.
 */
/**
 * Desktop can use every core: a thumbnail pass is a foreground action the user
 * is waiting on, and leaving one core free keeps the UI responsive.
 */
actual val thumbnailConcurrency: Int =
    (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 8)

actual suspend fun renderThumbnail(
    sourceRef: String,
    target: Path,
    maxEdge: Int,
    allowFullHeicFallback: Boolean,
): Boolean = withContext(Dispatchers.IO) {
    val file = File(sourceRef)
    if (!file.isFile) return@withContext false

    val scaled = if (HeicDecoder.isHeic(file)) {
        // Only the embedded preview is decoded by default. Expanding the full
        // HEIF grid costs ~4s and ~600MB per file. A local-library scan has
        // nothing to show for that cost (the original is already on disk
        // either way), so it skips files without a preview. Callers that
        // already downloaded the whole original just to get here (MEGA, NAS)
        // opt into the fallback instead, since the expensive part already
        // happened.
        val heic = HeicDecoder.decodePreview(file)
            ?: (if (allowFullHeicFallback) HeicDecoder.decodeFull(file) else null)
            ?: return@withContext false
        scaleToFit(heic.toBufferedImage(), maxEdge)
    } else {
        val decoded = decodeSubsampled(file, maxEdge)
            ?: decodeVideoFrame(file, maxEdge)
            ?: return@withContext false
        scaleToFit(decoded, maxEdge)
    }

    val out = File(target.toString())
    out.parentFile?.mkdirs()
    // Write to a temp file then move, so a crash mid-write cannot leave a
    // truncated thumbnail that would be treated as valid on the next run.
    val tmp = File(out.absolutePath + ".tmp")
    val ok = runCatching {
        ImageIO.write(scaled, "jpg", tmp) && tmp.renameTo(out)
    }.getOrDefault(false)
    if (!ok) tmp.delete()
    ok
}

actual suspend fun renderEditedImage(
    sourceRef: String,
    target: Path,
    options: PhotoEditOptions,
    dateTakenEpochMs: Long,
): Result<RenderedImage> = withContext(Dispatchers.IO) {
    runCatching {
        val file = File(sourceRef)
        if (!file.isFile) error("Edited source is not a file: $sourceRef")
        val decoded = if (HeicDecoder.isHeic(file)) {
            HeicDecoder.decodeFull(file)?.toBufferedImage()
        } else {
            runCatching { ImageIO.read(file) }.getOrNull()
        } ?: error("Could not decode ${file.name}")

        val resized = if (options.reduceSize) decoded.resized(options.percent) else decoded.toRgb()
        val scaled = resized.rotated(options.rotateQuarterTurns)
        val out = File(target.toString())
        out.parentFile?.mkdirs()
        val tmp = File(out.absolutePath + ".tmp")
        try {
            val writer = ImageIO.getImageWritersByFormatName("jpg").next()
                ?: error("No JPEG writer available")
            val params = writer.defaultWriteParam.apply {
                if (canWriteCompressed()) {
                    compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
                    compressionQuality = 0.88f
                }
            }
            tmp.outputStream().use { output ->
                ImageIO.createImageOutputStream(output).use { imageOutput ->
                    writer.output = imageOutput
                    try {
                        writer.write(null, javax.imageio.IIOImage(scaled, null, null), params)
                        imageOutput.flush()
                    } finally {
                        writer.dispose()
                    }
                }
            }
            if (out.exists() && !out.delete()) error("Could not replace ${out.name}")
            if (!tmp.renameTo(out)) error("Could not write ${out.name}")
        } finally {
            tmp.delete()
        }
        stampJpegDate(target, dateTakenEpochMs)
        RenderedImage(
            width = scaled.width,
            height = scaled.height,
            sizeBytes = out.length(),
            originalWidth = decoded.width,
            originalHeight = decoded.height,
        )
    }
}

/** [percent] is linear: 100 keeps both edges, 0 makes the longest edge 1px. */
private fun BufferedImage.resized(percent: Int): BufferedImage {
    val scale = percent.coerceIn(0, 100) / 100f
    val width = (this.width * scale).roundToInt().coerceAtLeast(1)
    val height = (this.height * scale).roundToInt().coerceAtLeast(1)
    if (width == this.width && height == this.height) return toRgb()
    return BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).apply {
        createGraphics().run {
            setRenderingHint(
                RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BICUBIC,
            )
            setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            drawImage(this@resized, 0, 0, width, height, null)
            dispose()
        }
    }
}

/** Decodes [file] at the smallest power-of-two subsampling that still covers [maxEdge]. */
private fun decodeSubsampled(file: File, maxEdge: Int): BufferedImage? = runCatching {
    val stream = ImageIO.createImageInputStream(file) ?: return null
    stream.use { input ->
        val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
        try {
            reader.setInput(input, true, true)
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)

            var step = 1
            while (minOf(width, height) / (step * 2) >= maxEdge) step *= 2

            val params = reader.defaultReadParam.apply {
                if (step > 1) setSourceSubsampling(step, step, 0, 0)
            }
            reader.read(0, params)
        } finally {
            reader.dispose()
        }
    }
}.getOrNull()

/**
 * Extracts one video frame with ffmpeg. Desktop has no platform video decoder
 * (ImageIO reads stills only), so MOV/MP4 thumbnails need an external tool.
 * Returns null when ffmpeg is unavailable or the file yields no frame.
 */
private fun decodeVideoFrame(file: File, maxEdge: Int): BufferedImage? {
    if (!ffmpegAvailable()) return null
    val out = runCatching { File.createTempFile("photohub-vthumb-", ".jpg") }.getOrNull() ?: return null
    try {
        for (timestamp in VIDEO_SEEK_TIMES_SECONDS) {
            val ok = runCatching {
                val process = ProcessBuilder(
                    "ffmpeg", "-v", "error",
                    "-ss", timestamp.toString(),
                    "-i", file.absolutePath,
                    "-frames:v", "1",
                    "-vf", "scale=$maxEdge:$maxEdge:force_original_aspect_ratio=decrease",
                    "-q:v", "3", "-y", out.absolutePath,
                ).redirectErrorStream(true).start()
                val finished = process.waitFor(VIDEO_FRAME_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    false
                } else {
                    // Drain remaining output so the child cannot block on a full pipe.
                    runCatching { process.inputStream.readBytes() }
                    process.exitValue() == 0 && out.length() > 0
                }
            }.getOrDefault(false)
            if (ok) {
                val image = runCatching { ImageIO.read(out) }.getOrNull()
                if (image != null) return image
            }
        }
        return null
    } finally {
        out.delete()
    }
}

@Volatile
private var ffmpegAvailableCached: Boolean? = null

private fun ffmpegAvailable(): Boolean {
    ffmpegAvailableCached?.let { return it }
    val available = runCatching {
        val process = ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start()
        val finished = process.waitFor(5, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            false
        } else {
            process.exitValue() == 0
        }
    }.getOrDefault(false)
    ffmpegAvailableCached = available
    return available
}

private val VIDEO_SEEK_TIMES_SECONDS = listOf(0.0, 1.0)
private const val VIDEO_FRAME_TIMEOUT_SECONDS = 30L

/** Scales [src] so its longest edge is [maxEdge], preserving aspect ratio. */
private fun scaleToFit(src: BufferedImage, maxEdge: Int): BufferedImage {
    val longest = maxOf(src.width, src.height)
    if (longest <= maxEdge) return src.toRgb()

    val ratio = maxEdge.toDouble() / longest
    val w = (src.width * ratio).toInt().coerceAtLeast(1)
    val h = (src.height * ratio).toInt().coerceAtLeast(1)

    // TYPE_INT_RGB because JPEG has no alpha channel; PNGs with transparency
    // would otherwise write out with corrupted colors.
    return BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).apply {
        createGraphics().run {
            setRenderingHint(
                RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR,
            )
            setRenderingHint(
                RenderingHints.KEY_RENDERING,
                RenderingHints.VALUE_RENDER_QUALITY,
            )
            drawImage(src, 0, 0, w, h, null)
            dispose()
        }
    }
}

/** Converts Openize's Rgba32 bytes into a Java2D image for scaling/encoding. */
private fun HeicDecoder.Rgba.toBufferedImage(): BufferedImage =
    BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).apply {
        var i = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val r = pixels[i++].toInt() and 0xff
                val g = pixels[i++].toInt() and 0xff
                val b = pixels[i++].toInt() and 0xff
                i++ // alpha; JPEG output is opaque
                setRGB(x, y, (r shl 16) or (g shl 8) or b)
            }
        }
    }

/** Rotates clockwise by [quarterTurns] * 90 degrees; 0 returns [this] unchanged. */
private fun BufferedImage.rotated(quarterTurns: Int): BufferedImage {
    if (quarterTurns == 0) return this
    val srcWidth = width
    val srcHeight = height
    val swapDimensions = quarterTurns % 2 != 0
    val outWidth = if (swapDimensions) srcHeight else srcWidth
    val outHeight = if (swapDimensions) srcWidth else srcHeight
    val src = this
    return BufferedImage(outWidth, outHeight, BufferedImage.TYPE_INT_RGB).apply {
        createGraphics().run {
            translate(outWidth / 2.0, outHeight / 2.0)
            rotate(Math.PI / 2 * quarterTurns)
            translate(-srcWidth / 2.0, -srcHeight / 2.0)
            drawImage(src, 0, 0, null)
            dispose()
        }
    }
}

private fun BufferedImage.toRgb(): BufferedImage {
    if (type == BufferedImage.TYPE_INT_RGB) return this
    return BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).apply {
        createGraphics().run {
            drawImage(this@toRgb, 0, 0, null)
            dispose()
        }
    }
}
