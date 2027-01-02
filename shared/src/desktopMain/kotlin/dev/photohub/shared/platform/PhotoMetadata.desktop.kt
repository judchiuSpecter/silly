package dev.photohub.shared.platform

import com.drew.imaging.ImageMetadataReader
import com.drew.metadata.Directory
import com.drew.metadata.exif.ExifDirectoryBase
import com.drew.metadata.exif.ExifIFD0Directory
import com.drew.metadata.exif.ExifSubIFDDirectory
import com.drew.metadata.exif.GpsDirectory
import dev.photohub.shared.model.PhotoMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Desktop EXIF reader, backed by metadata-extractor (already used by the HEIC decoder). */
actual suspend fun readPhotoMetadata(ref: String, mimeType: String): PhotoMetadata? =
    withContext(Dispatchers.IO) {
        runCatching {
            val file = File(ref)
            if (!file.isFile) return@withContext null
            val metadata = ImageMetadataReader.readMetadata(file)
            val ifd0 = metadata.getFirstDirectoryOfType(ExifIFD0Directory::class.java)
            val subIfd = metadata.getFirstDirectoryOfType(ExifSubIFDDirectory::class.java)
            val gps = metadata.getFirstDirectoryOfType(GpsDirectory::class.java)

            fun text(directory: Directory?, tag: Int): String? =
                directory?.getString(tag)?.trim()?.takeIf { it.isNotBlank() }

            // getDouble() throws MetadataException when the tag is simply
            // absent (common: not every camera writes ISO/aperture/focal
            // length), which used to blow up the whole runCatching block
            // below and silently discard originalDate/make/model along with
            // it for any photo missing just one of these. getDoubleObject()
            // returns null instead of throwing, so one missing numeric tag
            // no longer costs the rest of a perfectly good read.
            fun number(directory: Directory?, tag: Int): Double? =
                directory?.getDoubleObject(tag)?.takeIf { !it.isNaN() }

            val location = runCatching { gps?.geoLocation }.getOrNull()

            PhotoMetadata(
                make = text(ifd0, ExifDirectoryBase.TAG_MAKE),
                model = text(ifd0, ExifDirectoryBase.TAG_MODEL),
                lens = text(ifd0, ExifDirectoryBase.TAG_LENS_MODEL),
                iso = number(ifd0, ExifDirectoryBase.TAG_ISO_EQUIVALENT)?.toInt(),
                aperture = number(ifd0, ExifDirectoryBase.TAG_FNUMBER),
                shutter = text(ifd0, ExifDirectoryBase.TAG_EXPOSURE_TIME),
                focalLength = number(ifd0, ExifDirectoryBase.TAG_FOCAL_LENGTH),
                latitude = location?.latitude,
                longitude = location?.longitude,
                // DateTimeOriginal (the SubIFD, when the shutter actually
                // fired) over IFD0's plain DateTime (when the file was last
                // modified, which keeps getting touched by syncs/edits and is
                // usually blank anyway) — this is the field the backfill
                // relies on; reading the wrong one silently recovered zero
                // dates across thousands of real photos before this fix.
                originalDate = text(subIfd, ExifDirectoryBase.TAG_DATETIME_ORIGINAL)
                    ?: text(ifd0, ExifDirectoryBase.TAG_DATETIME),
                software = text(ifd0, ExifDirectoryBase.TAG_SOFTWARE),
                orientation = number(ifd0, ExifDirectoryBase.TAG_ORIENTATION)?.toInt(),
            )
        }.getOrNull()
    }
