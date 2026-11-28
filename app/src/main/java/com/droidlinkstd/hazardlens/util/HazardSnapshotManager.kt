package com.droidlinkstd.hazardlens.util

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import com.droidlinkstd.hazardlens.data.Detection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Manages event-triggered automatic hazard frame capture and storage for HazardLens.
 *
 * Automatically renders bounding boxes, labels, and forensic watermarks onto detected frames,
 * applying an anti-spam cooldown so continuous video and camera streams do not saturate storage.
 */
class HazardSnapshotManager(private val context: Context) {

    companion object {
        private const val TAG = "HazardSnapshotManager"
        const val COOLDOWN_MS = 2500L

        internal fun isCooldownElapsed(
            nowUptimeMs: Long,
            lastSavedUptimeMs: Long,
            isContinuousStream: Boolean,
            cooldownMs: Long = COOLDOWN_MS
        ): Boolean {
            if (!isContinuousStream) return true
            if (lastSavedUptimeMs <= 0L) return true
            return (nowUptimeMs - lastSavedUptimeMs) >= cooldownMs
        }

        internal fun sanitizeLabelForFilename(rawLabel: String?): String {
            val cleaned = rawLabel
                .orEmpty()
                .trim()
                .replace(Regex("[^A-Za-z0-9_-]+"), "_")
                .trim('_')
                .uppercase(Locale.US)
            return if (cleaned.isNotEmpty()) cleaned else "HAZARD"
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val cooldownLock = Any()
    private var lastSavedUptime = 0L

    @Volatile
    var isAutoSaveEnabled: Boolean = true

    /**
     * Non-mutating preflight check so callers can avoid preparing upright bitmaps
     * on frames that would be skipped by auto-save settings or stream cooldown.
     */
    fun canSaveNow(isContinuousStream: Boolean = true): Boolean {
        if (!isAutoSaveEnabled) return false
        val now = SystemClock.uptimeMillis()
        synchronized(cooldownLock) {
            return isCooldownElapsed(now, lastSavedUptime, isContinuousStream)
        }
    }

    /**
     * Inspects detections and saves the frame if auto-save is enabled and cooldown has passed.
     *
     * @param bitmap Upright frame bitmap matching normalized coordinates (must not be recycled yet).
     * @param detections Detected hazards.
     * @param isContinuousStream True for Camera/Video (applies 2.5s cooldown), False for Image mode.
     * @param latencyMs Detection latency for the watermark banner.
     * @param onSaved Callback invoked on the background thread with the saved filename.
     */
    fun checkAndSaveAsync(
        bitmap: Bitmap,
        detections: List<Detection>,
        isContinuousStream: Boolean = true,
        latencyMs: Long = 0L,
        onSaved: ((String) -> Unit)? = null
    ) {
        if (!isAutoSaveEnabled || detections.isEmpty() || executor.isShutdown) return

        val now = SystemClock.uptimeMillis()
        synchronized(cooldownLock) {
            if (!isCooldownElapsed(now, lastSavedUptime, isContinuousStream)) {
                return
            }
            lastSavedUptime = now
        }

        // Copy before the caller recycles or reuses the source bitmap.
        val bitmapCopy = try {
            bitmap.copy(Bitmap.Config.ARGB_8888, true)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy bitmap for hazard snapshot", e)
            return
        }

        try {
            executor.execute {
                try {
                    val savedFilename = renderAndSave(bitmapCopy, detections, latencyMs)
                    if (savedFilename != null) {
                        onSaved?.invoke(savedFilename)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error saving hazard snapshot", e)
                } finally {
                    bitmapCopy.recycle()
                }
            }
        } catch (e: Exception) {
            bitmapCopy.recycle()
            Log.w(TAG, "Snapshot task rejected", e)
        }
    }

    fun shutdown() {
        executor.shutdown()
    }

    private fun renderAndSave(
        bitmap: Bitmap,
        detections: List<Detection>,
        latencyMs: Long
    ): String? {
        val width = bitmap.width.toFloat()
        val height = bitmap.height.toFloat()
        val canvas = Canvas(bitmap)

        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(4f, width * 0.005f)
            color = Color.parseColor("#FF5252")
        }

        val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#E6181A20")
        }

        val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = max(20f, width * 0.032f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        val primaryLabel = sanitizeLabelForFilename(detections.firstOrNull()?.label)

        // 1. Draw detection bounding boxes & badges
        for (det in detections) {
            val left = det.boundingBox.left * width
            val top = det.boundingBox.top * height
            val right = det.boundingBox.right * width
            val bottom = det.boundingBox.bottom * height

            canvas.drawRect(left, top, right, bottom, boxPaint)

            val text = "${det.label.uppercase(Locale.US)} ${(det.confidence * 100).toInt()}%"
            val textWidth = badgeTextPaint.measureText(text)
            val textHeight = badgeTextPaint.textSize

            val badgeLeft = left
            val badgeTop = max(0f, top - textHeight - 14f)
            val badgeRight = badgeLeft + textWidth + 20f
            val badgeBottom = badgeTop + textHeight + 14f

            canvas.drawRect(badgeLeft, badgeTop, badgeRight, badgeBottom, badgeBgPaint)
            canvas.drawText(text, badgeLeft + 10f, badgeBottom - 9f, badgeTextPaint)
        }

        // 2. Draw watermark footer banner (Timestamp + Latency)
        val timeStamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val watermarkText = "HAZARDLENS HAZARD DETECTED • $timeStamp • Latency: ${latencyMs}ms"
        val watermarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E676")
            textSize = max(16f, width * 0.024f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val wmBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#D90E1015")
        }

        val wmHeight = watermarkPaint.textSize + 20f
        canvas.drawRect(0f, height - wmHeight, width, height, wmBgPaint)
        canvas.drawText(watermarkText, 16f, height - 12f, watermarkPaint)

        // 3. Write to MediaStore (Pictures/RoadHazards)
        val fileTimestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.getDefault()).format(Date())
        val filename = "HAZARDLENS_${primaryLabel}_$fileTimestamp.jpg"

        val resolver = context.contentResolver
        val contentValues = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/RoadHazards")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
        if (uri != null) {
            resolver.openOutputStream(uri)?.use { stream ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, stream)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                contentValues.clear()
                contentValues.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, contentValues, null, null)
            }

            Log.i(TAG, "Hazard snapshot saved: $filename")
            return filename
        }

        return null
    }
}
