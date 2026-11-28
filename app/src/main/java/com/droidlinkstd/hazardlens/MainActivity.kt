package com.droidlinkstd.hazardlens

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.AudioManager
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.util.Size
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import coil.load
import com.droidlinkstd.hazardlens.data.Detection
import com.droidlinkstd.hazardlens.databinding.ActivityMainBinding
import com.droidlinkstd.hazardlens.databinding.DialogSettingsBinding
import com.droidlinkstd.hazardlens.detector.HazardDetector
import com.droidlinkstd.hazardlens.util.HazardSnapshotManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.tabs.TabLayout
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "HazardLensMainActivity"
        private const val MODE_CAMERA = 0
        private const val MODE_IMAGE = 1
        private const val MODE_VIDEO = 2
        private const val PREFS_NAME = "hazardlens_prefs"
        private const val KEY_HAPTICS = "pref_haptics_enabled"
        private const val KEY_AUDIO = "pref_audio_enabled"
        private const val KEY_AUTO_SAVE = "pref_auto_save_enabled"
        private const val STATIC_IMAGE_MAX_DIM = 1088
        private const val VIDEO_FRAME_MAX_DIM = 720
        private const val EMERGENCY_TONE_DURATION_MS = 280

        internal fun calculateInSampleSize(
            rawWidth: Int,
            rawHeight: Int,
            maxDimension: Int = STATIC_IMAGE_MAX_DIM
        ): Int {
            if (rawWidth <= 0 || rawHeight <= 0 || maxDimension <= 0) return 1
            var sampleSize = 1
            val longest = max(rawWidth, rawHeight)
            while (longest / sampleSize > maxDimension * 2) {
                sampleSize *= 2
            }
            return sampleSize
        }

        internal fun exifOrientationToDegrees(orientation: Int): Int = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var snapshotManager: HazardSnapshotManager
    private var exoPlayer: ExoPlayer? = null
    private var camera: Camera? = null
    private var isFlashOn = false
    private var currentMode = MODE_CAMERA
    private var hasSelectedImage = false
    private var hasSelectedVideo = false
    private var isCameraActive = false

    // Alert Feedback Settings (Persisted in SharedPreferences)
    private var isHapticsEnabled = true
    private var isAudioEnabled = true
    private var toneGenerator: ToneGenerator? = null
    private var lastAlertTimeMs = 0L
    private val alertDebounceMs = 1500L

    // Hazard Detector & Async Worker
    private var detector: HazardDetector? = null
    private val detectorExecutor = Executors.newSingleThreadExecutor()
    private var currentImageUri: Uri? = null
    private var reusableCameraBitmap: Bitmap? = null

    // Video Frame Analysis Support
    private var videoRetriever: MediaMetadataRetriever? = null
    private val videoHandler = Handler(Looper.getMainLooper())
    private val videoFrameIntervalMs = 250L
    private val isVideoFrameInFlight = AtomicBoolean(false)

    // Android Photo & Video Picker (PhotoPicker API)
    private val pickVisualMediaLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) {
            handleSelectedMedia(uri)
        } else {
            Log.d(TAG, "No visual media selected")
        }
    }

    // Camera Permission Launcher
    private val requestCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            startCameraPreview()
        } else {
            isCameraActive = false
            binding.tvStatus.text = getString(R.string.status_no_permission)
            if (currentMode == MODE_CAMERA) {
                binding.previewView.isVisible = false
                binding.btnStopCamera.isVisible = false
                binding.btnFlashToggle.isVisible = false
                binding.layoutPlaceholder.isVisible = true
            }
        }
    }

    private val videoAnalysisRunnable = object : Runnable {
        override fun run() {
            val player = exoPlayer
            val currentDetector = detector
            if (currentMode == MODE_VIDEO &&
                player != null &&
                player.isPlaying &&
                currentDetector != null &&
                currentDetector.isLoaded &&
                isVideoFrameInFlight.compareAndSet(false, true)
            ) {
                val currentPositionUs = player.currentPosition * 1000L
                executeOnDetector {
                    try {
                        val frame = grabVideoFrame(currentPositionUs)
                        if (frame != null) {
                            val frameW = frame.width
                            val frameH = frame.height
                            val result = currentDetector.detect(frame, binding.overlayView.minConfidence)
                            if (result.detections.isNotEmpty()) {
                                snapshotManager.checkAndSaveAsync(
                                    bitmap = frame,
                                    detections = result.detections,
                                    isContinuousStream = true,
                                    latencyMs = result.latencyMs,
                                    onSaved = ::onSnapshotSaved
                                )
                            }
                            frame.recycle()
                            runOnUiThread {
                                if (currentMode == MODE_VIDEO && player.isPlaying && !isFinishing && !isDestroyed) {
                                    binding.overlayView.sourceWidth = frameW
                                    binding.overlayView.sourceHeight = frameH
                                    updateDetectionUI(result.detections, result.latencyMs)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Video frame detection error", e)
                    } finally {
                        isVideoFrameInFlight.set(false)
                    }
                }
            }
            if (currentMode == MODE_VIDEO && hasSelectedVideo) {
                videoHandler.postDelayed(this, videoFrameIntervalMs)
            }
        }
    }

    private fun grabVideoFrame(positionUs: Long): Bitmap? {
        val retriever = videoRetriever ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val scaled = retriever.getScaledFrameAtTime(
                positionUs,
                MediaMetadataRetriever.OPTION_CLOSEST,
                VIDEO_FRAME_MAX_DIM,
                VIDEO_FRAME_MAX_DIM
            )
            if (scaled != null) return scaled
        }
        return retriever.getFrameAtTime(positionUs, MediaMetadataRetriever.OPTION_CLOSEST)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.main) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        detector = HazardDetector(this)
        snapshotManager = HazardSnapshotManager(this)

        loadAlertSettings()
        setupTabNavigation()
        setupActionButtons()
        setupSensitivityControls()
        updateModelStatusUI()

        // Default to Camera mode (shows "Open Camera" placeholder)
        updateDetectionMode(MODE_CAMERA)
    }

    private fun updateModelStatusUI() {
        val det = detector
        if (det != null && det.isLoaded) {
            val modelName = det.modelFileName ?: "model.tflite"
            binding.tvSubtitle.text = "Loaded: $modelName • Classes (${det.labels.size}): ${det.labels.joinToString(", ")}"
            binding.tvStatus.text = "Model: Ready"
        } else {
            binding.tvSubtitle.text = "No .tflite model found in assets. Add your model to app/src/main/assets/"
            binding.tvStatus.text = "Model: Awaiting .tflite"
        }
    }

    private fun setupTabNavigation() {
        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                updateDetectionMode(tab?.position ?: MODE_CAMERA)
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })
    }

    private fun setupSensitivityControls() {
        binding.overlayView.minConfidence = 0.25f
        binding.toggleSensitivity.check(R.id.btnRecall)

        binding.toggleSensitivity.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                when (checkedId) {
                    R.id.btnRecall -> {
                        binding.overlayView.minConfidence = 0.25f
                    }
                    R.id.btnBalanced -> {
                        binding.overlayView.minConfidence = 0.45f
                    }
                    R.id.btnStrict -> {
                        binding.overlayView.minConfidence = 0.65f
                    }
                }
                if (currentMode == MODE_IMAGE && currentImageUri != null) {
                    processStaticImage(currentImageUri!!)
                }
            }
        }
    }

    private fun setupActionButtons() {
        binding.btnPlaceholderSelect.setOnClickListener {
            if (currentMode == MODE_CAMERA) {
                startCameraMode()
            } else {
                launchMediaPicker()
            }
        }

        binding.layoutPlaceholder.setOnClickListener {
            if (currentMode == MODE_CAMERA) {
                startCameraMode()
            } else {
                launchMediaPicker()
            }
        }

        binding.btnStopCamera.setOnClickListener {
            stopCameraMode()
        }

        binding.btnFlashToggle.setOnClickListener {
            toggleFlashlight()
        }

        binding.btnChangeMedia.setOnClickListener {
            launchMediaPicker()
        }

        binding.btnSettings.setOnClickListener {
            showSettingsDialog()
        }

        binding.imageView.setOnClickListener {
            launchMediaPicker()
        }
    }

    private fun loadAlertSettings() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        isHapticsEnabled = prefs.getBoolean(KEY_HAPTICS, true)
        isAudioEnabled = prefs.getBoolean(KEY_AUDIO, true)
        snapshotManager.isAutoSaveEnabled = prefs.getBoolean(KEY_AUTO_SAVE, true)
    }

    private fun saveAlertSettings(
        haptics: Boolean,
        audio: Boolean,
        autoSave: Boolean = snapshotManager.isAutoSaveEnabled
    ) {
        isHapticsEnabled = haptics
        isAudioEnabled = audio
        snapshotManager.isAutoSaveEnabled = autoSave
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_HAPTICS, haptics)
            .putBoolean(KEY_AUDIO, audio)
            .putBoolean(KEY_AUTO_SAVE, autoSave)
            .apply()
    }

    private fun onSnapshotSaved(filename: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                Toast.makeText(this@MainActivity, "📸 Saved snapshot: $filename", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showSettingsDialog() {
        val bottomSheet = BottomSheetDialog(this)
        val dialogBinding = DialogSettingsBinding.inflate(layoutInflater)
        bottomSheet.setContentView(dialogBinding.root)

        // Set current toggle states
        dialogBinding.switchHaptics.isChecked = isHapticsEnabled
        dialogBinding.switchAudio.isChecked = isAudioEnabled
        dialogBinding.switchAutoSave.isChecked = snapshotManager.isAutoSaveEnabled

        dialogBinding.switchHaptics.setOnCheckedChangeListener { _, isChecked ->
            saveAlertSettings(isChecked, isAudioEnabled)
            if (isChecked) {
                triggerHapticFeedback()
            }
        }

        dialogBinding.switchAudio.setOnCheckedChangeListener { _, isChecked ->
            saveAlertSettings(isHapticsEnabled, isChecked)
            if (isChecked) {
                triggerAudioBeep()
            }
        }

        dialogBinding.switchAutoSave.setOnCheckedChangeListener { _, isChecked ->
            saveAlertSettings(isHapticsEnabled, isAudioEnabled, isChecked)
        }

        // Active model information
        val det = detector
        if (det != null && det.isLoaded) {
            val modelName = det.modelFileName ?: "hazardlens_yolov8n_544.tflite"
            dialogBinding.tvModelNameDetail.text = modelName
            dialogBinding.tvModelClassesDetail.text = "Classes (${det.labels.size}): ${det.labels.joinToString(", ")}"
        } else {
            dialogBinding.tvModelNameDetail.text = "No active model"
            dialogBinding.tvModelClassesDetail.text = "Classes: None"
        }

        dialogBinding.btnCloseSettings.setOnClickListener {
            bottomSheet.dismiss()
        }

        bottomSheet.show()
    }

    private fun triggerHazardAlerts() {
        val now = SystemClock.uptimeMillis()
        if (now - lastAlertTimeMs < alertDebounceMs) return
        lastAlertTimeMs = now

        if (isHapticsEnabled) {
            triggerHapticFeedback()
        }
        if (isAudioEnabled) {
            triggerAudioBeep()
        }
    }

    private fun triggerHapticFeedback() {
        try {
            val timings = longArrayOf(0, 140, 80, 180)
            val amplitudes = intArrayOf(0, 255, 0, 255)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vibratorManager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vibratorManager?.defaultVibrator?.vibrate(
                    VibrationEffect.createWaveform(timings, amplitudes, -1)
                )
            } else {
                @Suppress("DEPRECATION")
                val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator?.vibrate(
                        VibrationEffect.createWaveform(timings, amplitudes, -1)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(timings, -1)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Haptic feedback error", e)
        }
    }

    private fun triggerAudioBeep() {
        try {
            if (toneGenerator == null) {
                // Use STREAM_ALARM at 100% MAX_VOLUME for a loud, piercing vehicle safety warning
                toneGenerator = ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME)
            }
            // TONE_CDMA_EMERGENCY_RINGBACK produces a loud, high-intensity emergency alert tone
            toneGenerator?.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, EMERGENCY_TONE_DURATION_MS)
        } catch (e: Exception) {
            try {
                toneGenerator?.release()
                toneGenerator = ToneGenerator(AudioManager.STREAM_MUSIC, ToneGenerator.MAX_VOLUME)
                toneGenerator?.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, EMERGENCY_TONE_DURATION_MS)
            } catch (ex: Exception) {
                Log.e(TAG, "Audio warning tone error", ex)
            }
        }
    }

    private fun toggleFlashlight() {
        val cam = camera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) {
            return
        }
        isFlashOn = !isFlashOn
        cam.cameraControl.enableTorch(isFlashOn)
        binding.btnFlashToggle.setIconTintResource(
            if (isFlashOn) R.color.hazard_amber else R.color.white
        )
    }

    private fun startCameraMode() {
        isCameraActive = true
        binding.layoutPlaceholder.isVisible = false
        binding.previewView.isVisible = true
        binding.btnStopCamera.isVisible = true
        binding.overlayView.isVisible = true
        binding.overlayView.sourceWidth = 0
        binding.overlayView.sourceHeight = 0
        checkCameraPermissionAndStart()
    }

    private fun stopCameraMode() {
        isCameraActive = false
        if (isFlashOn) {
            camera?.cameraControl?.enableTorch(false)
            isFlashOn = false
            binding.btnFlashToggle.setIconTintResource(R.color.white)
        }
        binding.btnFlashToggle.isVisible = false
        camera = null

        try {
            val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
            if (cameraProviderFuture.isDone) {
                cameraProviderFuture.get().unbindAll()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error unbinding camera", e)
        }

        binding.overlayView.detections = emptyList()
        binding.overlayView.sourceWidth = 0
        binding.overlayView.sourceHeight = 0
        binding.layoutHazardAlert.isVisible = false

        if (currentMode == MODE_CAMERA) {
            binding.previewView.isVisible = false
            binding.btnStopCamera.isVisible = false
            binding.layoutPlaceholder.isVisible = true
            binding.ivPlaceholderIcon.setImageResource(android.R.drawable.ic_menu_camera)
            binding.tvPlaceholderTitle.text = getString(R.string.placeholder_camera_title)
            binding.tvPlaceholderDesc.text = getString(R.string.placeholder_camera_desc)
            binding.btnPlaceholderSelect.text = getString(R.string.action_open_camera)
            binding.overlayView.isVisible = false
            binding.tvStatus.text = getString(R.string.status_idle)
            binding.tvDetected.text = "Detected: None"
            binding.tvLatency.text = "Latency: --"
        }
    }

    private fun launchMediaPicker() {
        when (currentMode) {
            MODE_IMAGE -> {
                pickVisualMediaLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            }
            MODE_VIDEO -> {
                pickVisualMediaLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                )
            }
        }
    }

    private fun updateDetectionMode(mode: Int) {
        currentMode = mode
        stopVideoAnalysis()

        when (mode) {
            MODE_CAMERA -> {
                pausePlayer()
                binding.btnChangeMedia.isVisible = false

                if (isCameraActive) {
                    binding.previewView.isVisible = true
                    binding.layoutPlaceholder.isVisible = false
                    binding.btnStopCamera.isVisible = true
                    binding.overlayView.isVisible = true
                    checkCameraPermissionAndStart()
                    binding.tvStatus.text = getString(R.string.status_camera_active)
                } else {
                    binding.previewView.isVisible = false
                    binding.playerView.isVisible = false
                    binding.imageView.isVisible = false
                    binding.btnStopCamera.isVisible = false
                    binding.btnFlashToggle.isVisible = false
                    binding.layoutPlaceholder.isVisible = true
                    binding.overlayView.isVisible = false
                    binding.ivPlaceholderIcon.setImageResource(android.R.drawable.ic_menu_camera)
                    binding.tvPlaceholderTitle.text = getString(R.string.placeholder_camera_title)
                    binding.tvPlaceholderDesc.text = getString(R.string.placeholder_camera_desc)
                    binding.btnPlaceholderSelect.text = getString(R.string.action_open_camera)
                    binding.tvStatus.text = getString(R.string.status_idle)
                }
            }
            MODE_IMAGE -> {
                stopCameraMode()
                pausePlayer()
                binding.btnStopCamera.isVisible = false
                binding.btnFlashToggle.isVisible = false
                binding.previewView.isVisible = false
                binding.playerView.isVisible = false

                if (hasSelectedImage && currentImageUri != null) {
                    binding.imageView.isVisible = true
                    binding.layoutPlaceholder.isVisible = false
                    binding.overlayView.isVisible = true
                    binding.btnChangeMedia.isVisible = true
                    processStaticImage(currentImageUri!!)
                } else {
                    binding.imageView.isVisible = false
                    binding.layoutPlaceholder.isVisible = true
                    binding.overlayView.isVisible = false
                    binding.btnChangeMedia.isVisible = false
                    binding.ivPlaceholderIcon.setImageResource(android.R.drawable.ic_menu_gallery)
                    binding.tvPlaceholderTitle.text = getString(R.string.placeholder_image_title)
                    binding.tvPlaceholderDesc.text = getString(R.string.placeholder_image_desc)
                    binding.btnPlaceholderSelect.text = getString(R.string.action_choose_image)
                    binding.tvStatus.text = "Status: Ready to Import Image"
                }
            }
            MODE_VIDEO -> {
                stopCameraMode()
                binding.btnStopCamera.isVisible = false
                binding.btnFlashToggle.isVisible = false
                binding.previewView.isVisible = false
                binding.imageView.isVisible = false

                if (hasSelectedVideo) {
                    binding.playerView.isVisible = true
                    binding.layoutPlaceholder.isVisible = false
                    binding.overlayView.isVisible = true
                    binding.btnChangeMedia.isVisible = true
                    exoPlayer?.play()
                    startVideoAnalysis()
                    binding.tvStatus.text = getString(R.string.status_video_playing)
                } else {
                    binding.playerView.isVisible = false
                    binding.layoutPlaceholder.isVisible = true
                    binding.overlayView.isVisible = false
                    binding.btnChangeMedia.isVisible = false
                    binding.ivPlaceholderIcon.setImageResource(android.R.drawable.ic_media_play)
                    binding.tvPlaceholderTitle.text = getString(R.string.placeholder_video_title)
                    binding.tvPlaceholderDesc.text = getString(R.string.placeholder_video_desc)
                    binding.btnPlaceholderSelect.text = getString(R.string.action_choose_video)
                    binding.tvStatus.text = "Status: Ready to Import Video"
                }
            }
        }
    }

    private fun handleSelectedMedia(uri: Uri) {
        when (currentMode) {
            MODE_IMAGE -> {
                hasSelectedImage = true
                currentImageUri = uri
                binding.layoutPlaceholder.isVisible = false
                binding.imageView.isVisible = true
                binding.overlayView.isVisible = true
                binding.btnChangeMedia.isVisible = true
                binding.imageView.load(uri) {
                    crossfade(true)
                }
                processStaticImage(uri)
            }
            MODE_VIDEO -> {
                hasSelectedVideo = true
                binding.layoutPlaceholder.isVisible = false
                binding.playerView.isVisible = true
                binding.overlayView.isVisible = true
                binding.btnChangeMedia.isVisible = true
                playVideo(uri)
                initVideoRetriever(uri)
                startVideoAnalysis()
                binding.tvStatus.text = getString(R.string.status_video_playing)
            }
        }
    }

    private fun executeOnDetector(action: () -> Unit) {
        if (!detectorExecutor.isShutdown && !detectorExecutor.isTerminated) {
            try {
                detectorExecutor.execute {
                    action()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Task rejected from executor", e)
            }
        }
    }

    private fun processStaticImage(uri: Uri) {
        val currentDetector = detector
        if (currentDetector == null || !currentDetector.isLoaded) {
            binding.tvStatus.text = "Add .tflite to assets to detect"
            binding.tvDetected.text = "Detected: Model Missing"
            return
        }

        binding.tvStatus.text = "Status: Analyzing..."
        executeOnDetector {
            try {
                // Fast pass 1: inspect bounds & EXIF orientation without decoding multi-megapixel pixels
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, boundsOpts)
                }

                val rotationDegrees = try {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        val exif = ExifInterface(stream)
                        exifOrientationToDegrees(
                            exif.getAttributeInt(
                                ExifInterface.TAG_ORIENTATION,
                                ExifInterface.ORIENTATION_NORMAL
                            )
                        )
                    } ?: 0
                } catch (_: Exception) {
                    0
                }

                // Fast pass 2: bounded JPEG IDCT subsampling directly reduces decode & scale latency
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = calculateInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val bitmap = contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, decodeOpts)
                }

                if (bitmap != null) {
                    val swapped = (rotationDegrees == 90 || rotationDegrees == 270)
                    val displayW = if (swapped) bitmap.height else bitmap.width
                    val displayH = if (swapped) bitmap.width else bitmap.height

                    val result = currentDetector.detect(
                        bitmap = bitmap,
                        minConfidence = binding.overlayView.minConfidence,
                        rotationDegrees = rotationDegrees
                    )

                    if (result.detections.isNotEmpty() && snapshotManager.isAutoSaveEnabled) {
                        val snapshotBitmap = if (rotationDegrees != 0) {
                            rotateBitmap(bitmap, rotationDegrees)
                        } else {
                            bitmap
                        }
                        snapshotManager.checkAndSaveAsync(
                            bitmap = snapshotBitmap,
                            detections = result.detections,
                            isContinuousStream = false,
                            latencyMs = result.latencyMs,
                            onSaved = ::onSnapshotSaved
                        )
                        if (snapshotBitmap !== bitmap) {
                            snapshotBitmap.recycle()
                        }
                    }

                    bitmap.recycle()
                    runOnUiThread {
                        if (currentMode == MODE_IMAGE && !isFinishing && !isDestroyed) {
                            binding.overlayView.sourceWidth = displayW
                            binding.overlayView.sourceHeight = displayH
                            updateDetectionUI(result.detections, result.latencyMs)
                            binding.tvStatus.text = getString(R.string.status_image_loaded)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Static image detection failed", e)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        binding.tvStatus.text = "Status: Analysis Failed"
                    }
                }
            }
        }
    }

    private fun checkCameraPermissionAndStart() {
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            startCameraPreview()
        } else {
            requestCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCameraPreview() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.surfaceProvider = binding.previewView.surfaceProvider
            }

            // Target ~640x480 so camera HAL avoids costly 1080p/4K RGBA copies while exceeding 544x544 input
            val analysisResolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(640, 480),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()

            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setResolutionSelector(analysisResolutionSelector)
                .build().also { analysis ->
                    analysis.setAnalyzer(detectorExecutor) { imageProxy ->
                        processCameraFrame(imageProxy)
                    }
                }

            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

            try {
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageAnalysis)
                binding.tvStatus.text = getString(R.string.status_camera_active)
                val hasFlash = camera?.cameraInfo?.hasFlashUnit() == true
                binding.btnFlashToggle.isVisible = hasFlash
            } catch (exc: Exception) {
                Log.e(TAG, "Use case binding failed", exc)
                binding.tvStatus.text = "Status: Cam Error"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun acquireCameraBitmap(imageProxy: ImageProxy): Pair<Bitmap, Boolean> {
        val plane = imageProxy.planes[0]
        val w = imageProxy.width
        val h = imageProxy.height
        if (plane.pixelStride == 4 && plane.rowStride == w * 4) {
            val reusable = reusableCameraBitmap
            val target = if (reusable != null && !reusable.isRecycled && reusable.width == w && reusable.height == h) {
                reusable
            } else {
                reusable?.recycle()
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { reusableCameraBitmap = it }
            }
            plane.buffer.rewind()
            target.copyPixelsFromBuffer(plane.buffer)
            return target to false
        }
        return imageProxy.toBitmap() to true
    }

    private fun rotateBitmap(source: Bitmap, rotationDegrees: Int): Bitmap {
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    private fun processCameraFrame(imageProxy: ImageProxy) {
        val currentDetector = detector
        if (currentDetector == null || !currentDetector.isLoaded || !isCameraActive || currentMode != MODE_CAMERA) {
            imageProxy.close()
            return
        }

        var frameBitmap: Bitmap? = null
        var shouldRecycleFrame = false
        try {
            val (bmp, transientBmp) = acquireCameraBitmap(imageProxy)
            frameBitmap = bmp
            shouldRecycleFrame = transientBmp

            val rotationDegrees = imageProxy.imageInfo.rotationDegrees
            val result = currentDetector.detect(
                bitmap = bmp,
                minConfidence = binding.overlayView.minConfidence,
                rotationDegrees = rotationDegrees
            )

            // Only rotate full snapshot when hazard is detected and save cooldown has elapsed
            if (result.detections.isNotEmpty() && snapshotManager.canSaveNow(isContinuousStream = true)) {
                val upright = if (rotationDegrees != 0) rotateBitmap(bmp, rotationDegrees) else bmp
                snapshotManager.checkAndSaveAsync(
                    bitmap = upright,
                    detections = result.detections,
                    isContinuousStream = true,
                    latencyMs = result.latencyMs,
                    onSaved = ::onSnapshotSaved
                )
                if (upright !== bmp) {
                    upright.recycle()
                }
            }

            runOnUiThread {
                if (isCameraActive && currentMode == MODE_CAMERA && !isFinishing && !isDestroyed) {
                    binding.overlayView.sourceWidth = 0
                    binding.overlayView.sourceHeight = 0
                    updateDetectionUI(result.detections, result.latencyMs)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Camera frame detection error", e)
        } finally {
            if (shouldRecycleFrame) {
                frameBitmap?.recycle()
            }
            imageProxy.close()
        }
    }

    private fun updateDetectionUI(detections: List<Detection>, latencyMs: Long) {
        binding.overlayView.detections = detections
        binding.tvLatency.text = "Latency: ${latencyMs}ms"

        if (detections.isEmpty()) {
            binding.tvDetected.text = "Detected: None (Road Clear)"
            binding.layoutHazardAlert.isVisible = false
        } else {
            val summary = detections.groupBy { it.label }
                .entries.joinToString(", ") { "${it.key} (${it.value.size})" }
            binding.tvDetected.text = "Detected: $summary"
            binding.layoutHazardAlert.isVisible = true
            binding.tvAlertBannerText.text = "HAZARD DETECTED: ${detections.first().label.uppercase()}"
            triggerHazardAlerts()
        }
    }

    private fun playVideo(uri: Uri) {
        if (exoPlayer == null) {
            exoPlayer = ExoPlayer.Builder(this).build().also { player ->
                binding.playerView.player = player
                player.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying) {
                            startVideoAnalysis()
                        } else {
                            stopVideoAnalysis()
                        }
                    }
                })
            }
        }

        exoPlayer?.let { player ->
            val mediaItem = MediaItem.fromUri(uri)
            player.setMediaItem(mediaItem)
            player.prepare()
            player.playWhenReady = true
        }
    }

    private fun initVideoRetriever(uri: Uri) {
        executeOnDetector {
            try {
                videoRetriever?.release()
                videoRetriever = MediaMetadataRetriever().apply {
                    setDataSource(this@MainActivity, uri)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize MediaMetadataRetriever", e)
            }
        }
    }

    private fun startVideoAnalysis() {
        videoHandler.removeCallbacks(videoAnalysisRunnable)
        videoHandler.post(videoAnalysisRunnable)
    }

    private fun stopVideoAnalysis() {
        videoHandler.removeCallbacks(videoAnalysisRunnable)
    }

    private fun pausePlayer() {
        exoPlayer?.pause()
        stopVideoAnalysis()
    }

    private fun releasePlayer() {
        stopVideoAnalysis()
        exoPlayer?.let { player ->
            player.stop()
            player.release()
        }
        exoPlayer = null
        binding.playerView.player = null

        executeOnDetector {
            videoRetriever?.release()
            videoRetriever = null
        }
    }

    override fun onStop() {
        super.onStop()
        stopCameraMode()
        pausePlayer()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopVideoAnalysis()
        snapshotManager.shutdown()
        detectorExecutor.shutdown()
        reusableCameraBitmap?.recycle()
        reusableCameraBitmap = null
        detector?.close()
        detector = null
        try {
            toneGenerator?.release()
            toneGenerator = null
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing ToneGenerator", e)
        }
        releasePlayer()
    }
}
