package dev.photohub.shared.source.drive

import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant

/**
 * Parses the two different timestamp formats Drive returns.
 *
 * `createdTime`/`modifiedTime` are RFC 3339 UTC (`2026-11-21T14:03:22.000Z`),
 * but `imageMediaMetadata.time` is the raw EXIF string
 * (`2026:11:21 14:03:22`) — colon-separated, with no zone at all. Feeding the
 * EXIF form to an RFC 3339 parser throws, which would silently drop the only
 * accurate capture time we get, so both shapes are handled here.
 *
 * Returns null for absent or unparseable input; callers fall back to another field.
 */
internal fun parseRfc3339(value: String?): Long? {
    if (value.isNullOrBlank()) return null

    // RFC 3339 / ISO 8601, what Drive uses for file timestamps.
    runCatching { return Instant.parse(value).toEpochMilliseconds() }

    return parseExifDateTime(value)
}

/**
 * Parses an EXIF `YYYY:MM:DD HH:MM:SS` timestamp.
 *
 * EXIF carries no time zone, and the convention is that it records the camera's
 * local wall-clock time. It is therefore interpreted in the device's current
 * zone, which keeps a photo on the day the user remembers taking it — the same
 * choice the timeline's day grouping makes.
 */
internal fun parseExifDateTime(
    value: String,
    zone: TimeZone = TimeZone.currentSystemDefault(),
): Long? {
    val trimmed = value.trim()
    // "2026:11:21 14:03:22" — 19 chars; anything shorter is not this format.
    if (trimmed.length < 19) return null

    val date = trimmed.substring(0, 10).split(':', '-')
    val time = trimmed.substring(11, 19).split(':')
    if (date.size != 3 || time.size != 3) return null

    val year = date[0].toIntOrNull() ?: return null
    val month = date[1].toIntOrNull() ?: return null
    val day = date[2].toIntOrNull() ?: return null
    val hour = time[0].toIntOrNull() ?: return null
    val minute = time[1].toIntOrNull() ?: return null
    val second = time[2].toIntOrNull() ?: return null

    // Some cameras write all zeros when the clock was never set; that is not a
    // real date and must not become 0000-01-01 in the timeline.
    if (year < 1900 || month !in 1..12 || day !in 1..31) return null

    return runCatching {
        LocalDateTime(year, month, day, hour, minute, second)
            .toInstant(zone)
            .toEpochMilliseconds()
    }.getOrNull()
}

/**
 * `IMG-YYYYMMDD-WA####.*`, the filename WhatsApp gives a saved photo or
 * video. Not anchored to the start: a prior upload step (see
 * ArchivePaths.fileName) commonly wraps this in a UUID prefix and a hash
 * suffix (`<uuid>-IMG-20230320-WA0002-<hash>.jpg`), and the literal
 * IMG/VID ... WA#### text is specific enough not to need one.
 */
private val whatsAppFileNamePattern = Regex("""(?:IMG|VID)-(\d{4})(\d{2})(\d{2})-WA\d+""")

/**
 * `YYYYMMDD_HHMMSS` or `YYYYMMDD-HHMMSS`, optionally prefixed by a camera/gallery
 * app's own tag (`IMG_`, `VID_`, `PANO_`, `MVIMG_`, `Screenshot_`) and optionally
 * followed by burst-sequence digits or a disambiguating suffix (`IMG_...708.jpg`,
 * `..._1.mp4`). This is the single most common filename shape for a library that
 * was never uploaded through Silly itself — it covers the large majority of a
 * MEGA account's files once WhatsApp's dash form has already been tried.
 *
 * Not anchored to the start (a leading digit boundary is still
 * required, so it will not match the middle of a longer digit run such
 * as a hash or an FB_IMG epoch number): device filenames are often
 * wrapped in a UUID prefix and a hash suffix by a prior upload step
 * (see ArchivePaths.fileName).
 */
private val cameraFileNamePattern =
    Regex("""(?<![0-9])(?:IMG|VID|PANO|MVIMG|Screenshot)?[_-]?(\d{4})(\d{2})(\d{2})[_-](\d{2})(\d{2})(\d{2})""")

/**
 * `YYYY-MM-DD HH.MM.SS` (a common export-tool naming) and `WhatsApp Image/Video
 * YYYY-MM-DD at HH.MM.SS` (WhatsApp's own "Save to..." filename on newer
 * versions, dotted rather than the older dashed `IMG-YYYYMMDD-WA####` form).
 * Not anchored to the start: the date sits after a label in the WhatsApp case.
 */
private val dottedDateTimePattern =
    Regex("""(\d{4})-(\d{2})-(\d{2})[ _](?:at )?(\d{2})\.(\d{2})\.(\d{2})""")

/**
 * `FB_IMG_<13-digit epoch ms>.*`, the filename the Facebook app gives an image
 * saved to the device. The number is a save time rather than a true capture
 * time, but — like the WhatsApp filename date — it is still far closer to the
 * truth than a bulk-upload timestamp years later, and it is all this shape
 * of filename carries.
 */
private val facebookFileNamePattern = Regex("""FB_IMG_(\d{13})""")

/**
 * Tries every filename convention this file recognizes, in order from most to
 * least specific, and returns the first capture date found. Used by sources
 * (MEGA) that have no EXIF of their own and whose node/upload timestamp is not
 * the capture date for anything that was not uploaded through Silly itself.
 */
internal fun parseFileNameCaptureDate(
    name: String,
    zone: TimeZone = TimeZone.currentSystemDefault(),
): Long? = parseWhatsAppFileName(name, zone)
    ?: parseCameraFileName(name, zone)
    ?: parseDottedDateTimeFileName(name, zone)
    ?: parseFacebookFileName(name)

/** See [cameraFileNamePattern]. */
internal fun parseCameraFileName(
    name: String,
    zone: TimeZone = TimeZone.currentSystemDefault(),
): Long? {
    val match = cameraFileNamePattern.find(name) ?: return null
    val (yearText, monthText, dayText, hourText, minuteText, secondText) = match.destructured
    return buildDateTimeEpochMs(yearText, monthText, dayText, hourText, minuteText, secondText, zone)
}

/** See [dottedDateTimePattern]. */
internal fun parseDottedDateTimeFileName(
    name: String,
    zone: TimeZone = TimeZone.currentSystemDefault(),
): Long? {
    val match = dottedDateTimePattern.find(name) ?: return null
    val (yearText, monthText, dayText, hourText, minuteText, secondText) = match.destructured
    return buildDateTimeEpochMs(yearText, monthText, dayText, hourText, minuteText, secondText, zone)
}

/** See [facebookFileNamePattern]. */
internal fun parseFacebookFileName(name: String): Long? {
    val match = facebookFileNamePattern.find(name) ?: return null
    val epochMs = match.groupValues[1].toLongOrNull() ?: return null
    // A plausibility floor, same idea as MegaUploadTarget's MIN_PLAUSIBLE_EPOCH_MS:
    // guards against a 13-digit number that happens to match but is not really
    // a 2001+ millisecond timestamp.
    return epochMs.takeIf { it >= MIN_PLAUSIBLE_FILENAME_EPOCH_MS }
}

private const val MIN_PLAUSIBLE_FILENAME_EPOCH_MS = 978_307_200_000L // 2001-01-01

private fun buildDateTimeEpochMs(
    yearText: String,
    monthText: String,
    dayText: String,
    hourText: String,
    minuteText: String,
    secondText: String,
    zone: TimeZone,
): Long? {
    val year = yearText.toIntOrNull() ?: return null
    val month = monthText.toIntOrNull() ?: return null
    val day = dayText.toIntOrNull() ?: return null
    val hour = hourText.toIntOrNull() ?: return null
    val minute = minuteText.toIntOrNull() ?: return null
    val second = secondText.toIntOrNull() ?: return null

    if (year < 1995 || year > 2100) return null
    if (month !in 1..12 || day !in 1..31) return null
    if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null

    return runCatching {
        LocalDateTime(year, month, day, hour, minute, second)
            .toInstant(zone)
            .toEpochMilliseconds()
    }.getOrNull()
}

/**
 * Recovers the capture date from a WhatsApp-style filename.
 *
 * WhatsApp strips EXIF (and `imageMediaMetadata.time`/`videoMediaMetadata`
 * along with it) from everything it saves, so Drive's only other timestamps
 * are `createdTime`/`modifiedTime` — when the file was uploaded, not taken.
 * For a library migrated or backed up well after the fact, that is the day
 * of the upload for every such file, which pushes years of old WhatsApp
 * photos onto one day in the timeline, each looking like a "new" duplicate of
 * whatever was actually taken that day. WhatsApp encodes the real date in the
 * filename itself, so that is tried before the upload-time fallbacks.
 *
 * No time-of-day is in the filename, so this returns local midnight — later
 * than EXIF would give, but it keeps the item on the right day, which is what
 * the timeline groups by.
 */
internal fun parseWhatsAppFileName(
    name: String,
    zone: TimeZone = TimeZone.currentSystemDefault(),
): Long? {
    val match = whatsAppFileNamePattern.find(name) ?: return null
    val (yearText, monthText, dayText) = match.destructured
    val year = yearText.toIntOrNull() ?: return null
    val month = monthText.toIntOrNull() ?: return null
    val day = dayText.toIntOrNull() ?: return null
    if (year < 1900 || month !in 1..12 || day !in 1..31) return null

    return runCatching {
        LocalDateTime(year, month, day, 0, 0, 0)
            .toInstant(zone)
            .toEpochMilliseconds()
    }.getOrNull()
}
