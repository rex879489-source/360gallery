package com.photosphere360.viewer.scanner

import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets

data class DetectionResult(
    val isPhotosphere: Boolean,
    val width: Int,
    val height: Int,
    val cameraTag: String?
)

object PhotosphereDetector {

    private val EQUIRECTANGULAR_REGEX = Regex(
        pattern = "projectiontype\\s*[=>]\\s*[\"']?equirectangular",
        option = RegexOption.IGNORE_CASE
    )

    private val USE_PANO_VIEWER_TRUE_REGEX = Regex(
        pattern = "usepanoramaviewer\\s*[=>]\\s*[\"']?(true|1)",
        option = RegexOption.IGNORE_CASE
    )

    private val PROJECTION_OTHER_REGEX = Regex(
        pattern = "projectiontype\\s*[=>]\\s*[\"']?(cylindrical|fisheye|perspective|rectilinear)",
        option = RegexOption.IGNORE_CASE
    )

    private val FULL_PANO_WIDTH_REGEX = Regex(
        pattern = "fullpanowidthpixels\\s*[=>]\\s*[\"']?(\\d+)",
        option = RegexOption.IGNORE_CASE
    )

    private val FULL_PANO_HEIGHT_REGEX = Regex(
        pattern = "fullpanoheightpixels\\s*[=>]\\s*[\"']?(\\d+)",
        option = RegexOption.IGNORE_CASE
    )

    private val SPHERICAL_XMP_HINTS = listOf(
        "gpano:projectiontype",
        "gpano:usepanoramaviewer",
        "stitched by",
        "google street view",
        "photo sphere",
        "photosphere"
    )

    private val CAMERA_KEYWORDS_360 = listOf(
        "ricoh theta" to "Ricoh Theta",
        "theta s" to "Ricoh Theta",
        "theta sc" to "Ricoh Theta",
        "theta v" to "Ricoh Theta",
        "theta z1" to "Ricoh Theta",
        "theta x" to "Ricoh Theta",
        "insta360" to "Insta360",
        "arashi vision" to "Insta360",
        "gear 360" to "Samsung Gear 360",
        "sm-c200" to "Samsung Gear 360",
        "sm-r210" to "Samsung Gear 360",
        "gopro max" to "GoPro MAX",
        "gopro fusion" to "GoPro Fusion",
        "mi sphere" to "Mi Sphere",
        "madv" to "MadV 360",
        "qoocam" to "Kandao QooCam",
        "kandao" to "Kandao",
        "vuze" to "Vuze 360",
        "yi 360" to "YI 360 VR"
    )

    fun inspect(file: File): DetectionResult {
        var width = 0
        var height = 0
        var xmp: String? = null
        var exifSummary = ""

        try {
            val exif = ExifInterface(file)
            width = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
            height = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
            xmp = exif.getAttribute(ExifInterface.TAG_XMP)

            val make = exif.getAttribute(ExifInterface.TAG_MAKE).orEmpty()
            val model = exif.getAttribute(ExifInterface.TAG_MODEL).orEmpty()
            val software = exif.getAttribute(ExifInterface.TAG_SOFTWARE).orEmpty()
            val desc = exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION).orEmpty()
            val comment = exif.getAttribute(ExifInterface.TAG_USER_COMMENT).orEmpty()

            exifSummary = "$make $model $software $desc $comment".lowercase()
        } catch (_: Throwable) {
            // Fall through to header scan
        }

        if (xmp.isNullOrBlank()) {
            xmp = readXmpPacketFromHeader(file)
        }

        if (width <= 0 || height <= 0) {
            val bounds = readImageBounds(file)
            width = bounds.first
            height = bounds.second
        }

        if (width <= 0 || height <= 0) {
            return DetectionResult(false, 0, 0, null)
        }

        val xmpLower = xmp?.lowercase().orEmpty()
        val combinedMeta = "$xmpLower $exifSummary"

        // 1. Explicit equirectangular projection in XMP (Google GPano or general XMP)
        if (xmp != null && EQUIRECTANGULAR_REGEX.containsMatchIn(xmp)) {
            val tag = detectCameraLabel(combinedMeta) ?: "GPano 360"
            return DetectionResult(true, width, height, tag)
        }

        // 2. GPano UsePanoramaViewer=true without a non-spherical projection
        if (xmp != null && USE_PANO_VIEWER_TRUE_REGEX.containsMatchIn(xmp) &&
            !PROJECTION_OTHER_REGEX.containsMatchIn(xmp)
        ) {
            val fullW = FULL_PANO_WIDTH_REGEX.find(xmp)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val fullH = FULL_PANO_HEIGHT_REGEX.find(xmp)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val isFullSphereRatio = if (fullW != null && fullH != null && fullH > 0) {
                isApprox2To1(fullW, fullH)
            } else {
                isApprox2To1(width, height)
            }
            if (isFullSphereRatio) {
                val tag = detectCameraLabel(combinedMeta) ?: "Photo Sphere"
                return DetectionResult(true, width, height, tag)
            }
        }

        // 3. Explicit 360 camera Make / Model / Software / XMP tags + 2:1 equirectangular ratio
        val cameraLabel = detectCameraLabel(combinedMeta)
        if (cameraLabel != null && isApprox2To1(width, height)) {
            return DetectionResult(true, width, height, cameraLabel)
        }

        // 4. Generic spherical metadata keywords in EXIF/XMP + 2:1 ratio
        if (isApprox2To1(width, height) &&
            (combinedMeta.contains("equirectangular") ||
                SPHERICAL_XMP_HINTS.any {
                    combinedMeta.contains(it) && !PROJECTION_OTHER_REGEX.containsMatchIn(combinedMeta)
                })
        ) {
            return DetectionResult(true, width, height, "360 Metadata")
        }

        return DetectionResult(false, width, height, null)
    }

    private fun detectCameraLabel(lowerMeta: String): String? {
        for ((needle, label) in CAMERA_KEYWORDS_360) {
            if (lowerMeta.contains(needle)) return label
        }
        return null
    }

    private fun isApprox2To1(w: Int, h: Int): Boolean {
        if (w <= 0 || h <= 0) return false
        val ratio = w.toFloat() / h.toFloat()
        return ratio in 1.90f..2.10f
    }

    private fun readImageBounds(file: File): Pair<Int, Int> {
        return try {
            val opts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            opts.outWidth to opts.outHeight
        } catch (_: Throwable) {
            0 to 0
        }
    }

    private fun readXmpPacketFromHeader(file: File): String? {
        return try {
            val maxRead = 256 * 1024
            val buffer = ByteArray(maxRead)
            val bytesRead = FileInputStream(file).use { input ->
                var total = 0
                while (total < maxRead) {
                    val read = input.read(buffer, total, maxRead - total)
                    if (read <= 0) break
                    total += read
                }
                total
            }
            if (bytesRead <= 0) return null
            val text = String(buffer, 0, bytesRead, StandardCharsets.ISO_8859_1)
            val start = text.indexOf("<x:xmpmeta").takeIf { it >= 0 }
                ?: text.indexOf("<?xpacket").takeIf { it >= 0 }
                ?: return null
            val end = text.indexOf("</x:xmpmeta>", start).let {
                if (it >= 0) it + "</x:xmpmeta>".length else -1
            }.takeIf { it > start }
                ?: text.indexOf("<?xpacket end", start).let {
                    if (it >= 0) (it + 32).coerceAtMost(text.length) else text.length
                }
            text.substring(start, end)
        } catch (_: Throwable) {
            null
        }
    }
}
