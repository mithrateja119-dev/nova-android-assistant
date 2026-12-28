package com.skyagent.nativeactions

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Prepared app-private destination file and temporary `FileProvider` URI.
 */
data class CameraCaptureTarget(
    val file: File,
    val contentUri: Uri
)

/**
 * Outcome of validating the external camera activity result against the destination file.
 */
sealed class CameraCaptureOutcome {
    data class Captured(val file: File, val message: String) : CameraCaptureOutcome()
    data class Cancelled(val message: String) : CameraCaptureOutcome()
    data class Failure(val message: String) : CameraCaptureOutcome()
}

/**
 * Safe external Camera capture helper using `MediaStore.ACTION_IMAGE_CAPTURE` and
 * app-private `FileProvider` storage (`filesDir/photos/`).
 *
 * Security & privacy invariants:
 * - Zero CameraX, zero Nova Vision, zero continuous frame processing.
 * - Zero broad storage or CAMERA permissions required.
 * - Never uploads captured photographs to any remote service.
 * - Unique filenames prevent overwriting earlier captures.
 * - Never claims success until `RESULT_OK` AND non-empty file verification succeed.
 */
object CameraCaptureHelper {

    const val PHOTOS_SUBDIR = "photos"
    const val DEFAULT_THUMBNAIL_MAX_PX = 480

    fun fileProviderAuthority(packageName: String): String = "$packageName.fileprovider"

    /**
     * Pure-Kotlin unique filename generator (JVM-testable).
     */
    fun generateUniquePhotoFileName(
        timestampMs: Long = System.currentTimeMillis(),
        uniqueId: String = UUID.randomUUID().toString().take(8)
    ): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(timestampMs))
        val safeId = uniqueId.replace(Regex("[^A-Za-z0-9]"), "").ifEmpty { "photo" }
        return "nova_photo_${stamp}_${safeId}.jpg"
    }

    /**
     * Returns the app-private `filesDir/photos/` directory (never exposes all of `filesDir`).
     */
    fun photosDirectory(filesDir: File): File = File(filesDir, PHOTOS_SUBDIR)

    /**
     * Creates a unique empty destination file inside `filesDir/photos/`.
     */
    fun createDestinationFile(filesDir: File): File {
        val dir = photosDirectory(filesDir)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("Unable to create private photos directory.")
        }
        val file = File(dir, generateUniquePhotoFileName())
        if (!file.exists()) {
            file.createNewFile()
        }
        return file
    }

    /**
     * Prepares an app-private output file and matching `FileProvider` URI.
     */
    fun prepareCaptureTarget(context: Context): Result<CameraCaptureTarget> = runCatching {
        val file = createDestinationFile(context.filesDir)
        val authority = fileProviderAuthority(context.packageName)
        val uri = FileProvider.getUriForFile(context, authority, file)
        CameraCaptureTarget(file = file, contentUri = uri)
    }

    /**
     * Builds the `ACTION_IMAGE_CAPTURE` intent with `EXTRA_OUTPUT` and scoped URI grants.
     * Returns `null` if no external camera application can handle capture.
     */
    fun buildCaptureIntent(context: Context, outputUri: Uri): Intent? {
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, outputUri)
            clipData = ClipData.newRawUri("Nova Photo", outputUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        val pm = context.packageManager
        val handlers = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        if (handlers.isEmpty()) {
            return null
        }
        for (info in handlers) {
            val pkg = info.activityInfo?.packageName ?: continue
            runCatching {
                context.grantUriPermission(
                    pkg,
                    outputUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }
        return intent
    }

    /**
     * Pure-Kotlin verification of a saved photo file (missing or zero-byte files rejected).
     */
    fun verifySavedPhotoFile(file: File?): Boolean =
        file != null && file.exists() && file.isFile && file.length() > 0L

    /**
     * Validates an external camera `ActivityResult` truthfully.
     * Cleans up empty placeholder files on cancellation or failure.
     */
    fun validateCaptureResult(resultCode: Int, destinationPath: String?): CameraCaptureOutcome {
        val file = destinationPath?.takeIf { it.isNotBlank() }?.let { File(it) }
        if (resultCode == Activity.RESULT_CANCELED) {
            if (file != null && file.exists() && file.length() == 0L) {
                runCatching { file.delete() }
            }
            return CameraCaptureOutcome.Cancelled("Photo capture cancelled.")
        }
        if (resultCode != Activity.RESULT_OK) {
            if (file != null && file.exists() && file.length() == 0L) {
                runCatching { file.delete() }
            }
            return CameraCaptureOutcome.Failure("Unable to save photograph.")
        }
        if (!verifySavedPhotoFile(file)) {
            if (file != null && file.exists() && file.length() == 0L) {
                runCatching { file.delete() }
            }
            return CameraCaptureOutcome.Failure("Unable to save photograph: output file was missing or empty.")
        }
        return CameraCaptureOutcome.Captured(file = file!!, message = "Your photograph has been captured.")
    }

    /**
     * Pure-Kotlin power-of-two sample-size calculator so thumbnails stay strictly bounded in memory.
     */
    fun computeSampleSize(
        rawWidth: Int,
        rawHeight: Int,
        maxDimensionPx: Int = DEFAULT_THUMBNAIL_MAX_PX
    ): Int {
        if (rawWidth <= 0 || rawHeight <= 0 || maxDimensionPx <= 0) return 1
        var sample = 1
        val largest = maxOf(rawWidth, rawHeight)
        while ((largest / sample) > maxDimensionPx * 2) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    /**
     * Decodes a memory-safe, EXIF-oriented thumbnail off the main thread.
     * Never loads the full-resolution image into memory.
     */
    fun decodeThumbnail(
        filePath: String,
        maxDimensionPx: Int = DEFAULT_THUMBNAIL_MAX_PX
    ): Bitmap? = runCatching {
        val file = File(filePath)
        if (!verifySavedPhotoFile(file)) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, maxDimensionPx)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val sampled = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
        val rotationDeg = readExifRotationDegrees(file.absolutePath)
        val rotated = if (rotationDeg != 0f) {
            val matrix = Matrix().apply { postRotate(rotationDeg) }
            Bitmap.createBitmap(sampled, 0, 0, sampled.width, sampled.height, matrix, true).also {
                if (it !== sampled) sampled.recycle()
            }
        } else {
            sampled
        }

        val maxSide = maxOf(rotated.width, rotated.height)
        if (maxSide <= maxDimensionPx) return rotated
        val scale = maxDimensionPx.toFloat() / maxSide.toFloat()
        val dstW = (rotated.width * scale).toInt().coerceAtLeast(1)
        val dstH = (rotated.height * scale).toInt().coerceAtLeast(1)
        Bitmap.createScaledBitmap(rotated, dstW, dstH, true).also {
            if (it !== rotated) rotated.recycle()
        }
    }.getOrNull()

    private fun readExifRotationDegrees(path: String): Float = runCatching {
        when (ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
    }.getOrDefault(0f)
}
