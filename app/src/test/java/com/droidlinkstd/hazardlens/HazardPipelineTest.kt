package com.droidlinkstd.hazardlens

import android.media.ExifInterface
import com.droidlinkstd.hazardlens.detector.HazardDetector
import com.droidlinkstd.hazardlens.util.HazardSnapshotManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HazardPipelineTest {

    @Test
    fun computeLetterboxTransform_uprightAndRotatedPreserveAspectRatio() {
        val t0 = HazardDetector.computeLetterboxTransform(
            srcWidth = 640f,
            srcHeight = 480f,
            targetWidth = 544,
            targetHeight = 544,
            rotationDegrees = 0
        )
        assertEquals(640f, t0.effectiveWidth, 1e-4f)
        assertEquals(480f, t0.effectiveHeight, 1e-4f)
        assertEquals(544f / 640f, t0.scale, 1e-4f)
        assertEquals(0f, t0.padX, 1e-3f)
        assertEquals(68f, t0.padY, 1e-3f)

        val t90 = HazardDetector.computeLetterboxTransform(
            srcWidth = 640f,
            srcHeight = 480f,
            targetWidth = 544,
            targetHeight = 544,
            rotationDegrees = 90
        )
        assertEquals(480f, t90.effectiveWidth, 1e-4f)
        assertEquals(640f, t90.effectiveHeight, 1e-4f)
        assertEquals(544f / 640f, t90.scale, 1e-4f)
        assertEquals(68f, t90.padX, 1e-3f)
        assertEquals(0f, t90.padY, 1e-3f)
        assertEquals(90, t90.normalizedRotation)

        val tNeg90 = HazardDetector.computeLetterboxTransform(
            srcWidth = 640f,
            srcHeight = 480f,
            targetWidth = 544,
            targetHeight = 544,
            rotationDegrees = -90
        )
        assertEquals(270, tNeg90.normalizedRotation)
        assertEquals(480f, tNeg90.effectiveWidth, 1e-4f)
        assertEquals(640f, tNeg90.effectiveHeight, 1e-4f)

        assertEquals(114, (HazardDetector.LETTERBOX_COLOR shr 16) and 0xFF)
        assertEquals(114, (HazardDetector.LETTERBOX_COLOR shr 8) and 0xFF)
        assertEquals(114, HazardDetector.LETTERBOX_COLOR and 0xFF)
    }

    @Test
    fun calculateInSampleSize_downsamplesLargePhotosSafely() {
        assertEquals(1, MainActivity.calculateInSampleSize(1080, 1920, maxDimension = 1088))
        assertEquals(2, MainActivity.calculateInSampleSize(4000, 3000, maxDimension = 1088))
        assertEquals(4, MainActivity.calculateInSampleSize(8000, 6000, maxDimension = 1088))
    }

    @Test
    fun exifOrientationToDegrees_mapsStandardRotations() {
        assertEquals(0, MainActivity.exifOrientationToDegrees(ExifInterface.ORIENTATION_NORMAL))
        assertEquals(90, MainActivity.exifOrientationToDegrees(ExifInterface.ORIENTATION_ROTATE_90))
        assertEquals(180, MainActivity.exifOrientationToDegrees(ExifInterface.ORIENTATION_ROTATE_180))
        assertEquals(270, MainActivity.exifOrientationToDegrees(ExifInterface.ORIENTATION_ROTATE_270))
    }

    @Test
    fun snapshotManagerCooldownAndLabelSanitization_behaveCorrectly() {
        assertTrue(HazardSnapshotManager.isCooldownElapsed(1000L, 0L, isContinuousStream = true))
        assertFalse(HazardSnapshotManager.isCooldownElapsed(2000L, 1000L, isContinuousStream = true, cooldownMs = 2500L))
        assertTrue(HazardSnapshotManager.isCooldownElapsed(3500L, 1000L, isContinuousStream = true, cooldownMs = 2500L))
        assertTrue(HazardSnapshotManager.isCooldownElapsed(1100L, 1000L, isContinuousStream = false, cooldownMs = 2500L))

        assertEquals("POTHOLE", HazardSnapshotManager.sanitizeLabelForFilename("pothole"))
        assertEquals("SPEED_BREAKER", HazardSnapshotManager.sanitizeLabelForFilename("Speed / Breaker"))
        assertEquals("HAZARD", HazardSnapshotManager.sanitizeLabelForFilename("   "))
        assertEquals("HAZARD", HazardSnapshotManager.sanitizeLabelForFilename(null))
    }
}
