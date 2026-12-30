package dev.photohub.shared.platform

import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import okio.Path
import java.io.File

/**
 * Writes a minimal EXIF APP1 segment containing DateTime, DateTimeOriginal and
 * DateTimeDigitized into a freshly encoded JPEG.
 *
 * `metadata-extractor` on the JVM is read-only and Android's ExifInterface is
 * only available in one source set. Keeping one writer here means both targets
 * preserve the same capture metadata in the same way. The segment is inserted
 * directly after SOI; the renderer writes a new JPEG, so there is no existing
 * EXIF block to merge with.
 */
internal fun stampJpegDate(target: Path, dateTakenEpochMs: Long) {
    val file = File(target.toString())
    if (!file.isFile) return
    val bytes = file.readBytes()
    if (bytes.size < 4 || bytes[0] != 0xff.toByte() || bytes[1] != 0xd8.toByte()) return

    val date = Instant.fromEpochMilliseconds(dateTakenEpochMs)
        .toLocalDateTime(TimeZone.currentSystemDefault())
    val stamp = buildString {
        append(date.year.toString().padStart(4, '0')).append(':')
        append(date.monthNumber.toString().padStart(2, '0')).append(':')
        append(date.dayOfMonth.toString().padStart(2, '0')).append(' ')
        append(date.hour.toString().padStart(2, '0')).append(':')
        append(date.minute.toString().padStart(2, '0')).append(':')
        append(date.second.toString().padStart(2, '0'))
    }.toByteArray(Charsets.US_ASCII) + byteArrayOf(0)

    val stringOffset = 38
    val exifIfdOffset = stringOffset + 20
    val originalOffset = exifIfdOffset + 30
    val digitizedOffset = originalOffset + 20

    val tiff = ByteArray(128)
    fun u16(offset: Int, value: Int) {
        tiff[offset] = (value and 0xff).toByte()
        tiff[offset + 1] = ((value shr 8) and 0xff).toByte()
    }
    fun u32(offset: Int, value: Int) {
        u16(offset, value)
        u16(offset + 2, value ushr 16)
    }
    fun ascii(offset: Int, value: ByteArray) = value.copyInto(tiff, offset)

    // TIFF header: little endian, magic 42, IFD0 immediately after it.
    tiff[0] = 'I'.code.toByte()
    tiff[1] = 'I'.code.toByte()
    u16(2, 42)
    u32(4, 8)

    // IFD0: DateTime plus a pointer to the Exif sub-IFD.
    u16(8, 2)
    entry(tiff, 10, 0x0132, 2, 20, stringOffset)
    entry(tiff, 22, 0x8769, 4, 1, exifIfdOffset)
    u32(34, 0)
    ascii(stringOffset, stamp)

    // Exif sub-IFD: the two date tags cameras actually report as capture time.
    u16(exifIfdOffset, 2)
    entry(tiff, exifIfdOffset + 2, 0x9003, 2, 20, originalOffset)
    entry(tiff, exifIfdOffset + 14, 0x9004, 2, 20, digitizedOffset)
    u32(exifIfdOffset + 26, 0)
    ascii(originalOffset, stamp)
    ascii(digitizedOffset, stamp)

    val payload = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiff
    val segment = ByteArray(2 + payload.size + 2)
    segment[0] = 0xff.toByte()
    segment[1] = 0xe1.toByte()
    val length = payload.size + 2
    segment[2] = ((length shr 8) and 0xff).toByte()
    segment[3] = (length and 0xff).toByte()
    payload.copyInto(segment, 4)

    val tmp = File(file.absolutePath + ".exif")
    try {
        tmp.outputStream().use { out ->
            out.write(bytes, 0, 2) // SOI
            out.write(segment)
            out.write(bytes, 2, bytes.size - 2)
        }
        if (!tmp.renameTo(file)) {
            file.outputStream().use { out -> tmp.inputStream().use { it.copyTo(out) } }
        }
    } finally {
        tmp.delete()
    }
}

/** Writes one 12-byte little-endian TIFF directory entry. */
private fun entry(tiff: ByteArray, offset: Int, tag: Int, type: Int, count: Int, value: Int) {
    fun u16(at: Int, v: Int) {
        tiff[at] = (v and 0xff).toByte()
        tiff[at + 1] = ((v shr 8) and 0xff).toByte()
    }
    fun u32(at: Int, v: Int) {
        u16(at, v)
        u16(at + 2, v ushr 16)
    }
    u16(offset, tag)
    u16(offset + 2, type)
    u32(offset + 4, count)
    u32(offset + 8, value)
}
