package com.droidlinkstd.hazardlens.detector

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import com.droidlinkstd.hazardlens.data.Detection
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/**
 * High-performance on-device detector for road hazards using TensorFlow Lite.
 *
 * Supports Ultralytics YOLOv8 / YOLOv11 / YOLOv5 models exported to TFLite (FP32/FP16/INT8),
 * as well as end-to-end [1, 300, 6] TFLite exports. Uses preallocated Bitmaps, single-pass LUT
 * FloatArray bulk transfers, XNNPACK SIMD execution, and single-matrix rotation+letterboxing
 * to minimize per-frame latency and GC churn.
 */
class HazardDetector(private val context: Context) : AutoCloseable {

    companion object {
        private const val TAG = "HazardDetector"
        private const val DEFAULT_IOU_THRESHOLD = 0.45f
        private const val MAX_DETECTIONS = 25
        internal const val LETTERBOX_COLOR = 0xFF727272.toInt() // RGB(114, 114, 114)
        private val NORM_LUT = FloatArray(256) { it / 255.0f }

        private val PREFERRED_MODEL_NAMES = listOf(
            "hazardlens_yolov8n_544.tflite",
            "hazard_model.tflite",
            "best_float32.tflite",
            "best_float16.tflite",
            "best.tflite",
            "model.tflite"
        )

        private val DEFAULT_LABELS = listOf(
            "pothole",
            "manhole",
            "crack"
        )

        internal data class LetterboxTransform(
            val effectiveWidth: Float,
            val effectiveHeight: Float,
            val scale: Float,
            val padX: Float,
            val padY: Float,
            val normalizedRotation: Int
        )

        internal fun computeLetterboxTransform(
            srcWidth: Float,
            srcHeight: Float,
            targetWidth: Int,
            targetHeight: Int,
            rotationDegrees: Int
        ): LetterboxTransform {
            val normRot = ((rotationDegrees % 360) + 360) % 360
            val swapped = (normRot == 90 || normRot == 270)
            val effW = if (swapped) srcHeight else srcWidth
            val effH = if (swapped) srcWidth else srcHeight
            val scale = min(targetWidth / effW, targetHeight / effH)
            val scaledW = effW * scale
            val scaledH = effH * scale
            val padX = (targetWidth - scaledW) / 2f
            val padY = (targetHeight - scaledH) / 2f
            return LetterboxTransform(effW, effH, scale, padX, padY, normRot)
        }

        internal fun decodeOutputArray(
            floatOutput: FloatArray,
            dim1: Int,
            dim2: Int,
            inputWidth: Int,
            inputHeight: Int,
            effW: Float,
            effH: Float,
            scale: Float,
            padX: Float,
            padY: Float,
            minConfidence: Float,
            labels: List<String>,
            iouThreshold: Float = DEFAULT_IOU_THRESHOLD
        ): List<Detection> {
            val isChannelFirst = (dim1 < dim2)
            val numElements = if (isChannelFirst) dim1 else dim2
            val numBoxes = if (isChannelFirst) dim2 else dim1
            if (numElements <= 4 || numBoxes <= 0) return emptyList()

            val numClasses = numElements - 4
            val isEndToEnd = (numElements == 6 && !isChannelFirst)
            val invScaleW = 1f / (scale * effW)
            val invScaleH = 1f / (scale * effH)
            val candidates = ArrayList<DetectionCandidate>(min(numBoxes, MAX_DETECTIONS * 2))

            if (isEndToEnd) {
                for (i in 0 until numBoxes) {
                    val base = i * 6
                    val score = floatOutput[base + 4]
                    if (score < minConfidence) continue

                    val p0 = floatOutput[base]
                    val p1 = floatOutput[base + 1]
                    val p2 = floatOutput[base + 2]
                    val p3 = floatOutput[base + 3]
                    val classId = floatOutput[base + 5].toInt()

                    val isNorm = (p0 <= 1.0f && p1 <= 1.0f && p2 <= 1.0f && p3 <= 1.0f)
                    val x1 = if (isNorm) p0 * inputWidth else p0
                    val y1 = if (isNorm) p1 * inputHeight else p1
                    val x2 = if (isNorm) p2 * inputWidth else p2
                    val y2 = if (isNorm) p3 * inputHeight else p3

                    val left = max(0.0f, min(1.0f, (min(x1, x2) - padX) * invScaleW))
                    val top = max(0.0f, min(1.0f, (min(y1, y2) - padY) * invScaleH))
                    val right = max(0.0f, min(1.0f, (max(x1, x2) - padX) * invScaleW))
                    val bottom = max(0.0f, min(1.0f, (max(y1, y2) - padY) * invScaleH))

                    if (right > left && bottom > top) {
                        candidates.add(DetectionCandidate(RectF(left, top, right, bottom), classId, score))
                    }
                }
            } else if (isChannelFirst) {
                val xOff = 0
                val yOff = numBoxes
                val wOff = 2 * numBoxes
                val hOff = 3 * numBoxes
                val scoreBase = 4 * numBoxes

                for (i in 0 until numBoxes) {
                    var maxScore = 0f
                    var maxClass = 0
                    var cOffset = scoreBase + i
                    for (c in 0 until numClasses) {
                        val score = floatOutput[cOffset]
                        if (score > maxScore) {
                            maxScore = score
                            maxClass = c
                        }
                        cOffset += numBoxes
                    }
                    if (maxScore < minConfidence) continue

                    val cx = floatOutput[xOff + i]
                    val cy = floatOutput[yOff + i]
                    val w = floatOutput[wOff + i]
                    val h = floatOutput[hOff + i]

                    val isNorm = (cx <= 1.0f && cy <= 1.0f && w <= 1.0f && h <= 1.0f)
                    val pixelCx = if (isNorm) cx * inputWidth else cx
                    val pixelCy = if (isNorm) cy * inputHeight else cy
                    val halfW = (if (isNorm) w * inputWidth else w) * 0.5f
                    val halfH = (if (isNorm) h * inputHeight else h) * 0.5f

                    val left = max(0.0f, min(1.0f, (pixelCx - halfW - padX) * invScaleW))
                    val top = max(0.0f, min(1.0f, (pixelCy - halfH - padY) * invScaleH))
                    val right = max(0.0f, min(1.0f, (pixelCx + halfW - padX) * invScaleW))
                    val bottom = max(0.0f, min(1.0f, (pixelCy + halfH - padY) * invScaleH))

                    if (right > left && bottom > top) {
                        candidates.add(DetectionCandidate(RectF(left, top, right, bottom), maxClass, maxScore))
                    }
                }
            } else {
                for (i in 0 until numBoxes) {
                    val base = i * numElements
                    var maxScore = 0f
                    var maxClass = 0
                    for (c in 0 until numClasses) {
                        val score = floatOutput[base + 4 + c]
                        if (score > maxScore) {
                            maxScore = score
                            maxClass = c
                        }
                    }
                    if (maxScore < minConfidence) continue

                    val cx = floatOutput[base]
                    val cy = floatOutput[base + 1]
                    val w = floatOutput[base + 2]
                    val h = floatOutput[base + 3]

                    val isNorm = (cx <= 1.0f && cy <= 1.0f && w <= 1.0f && h <= 1.0f)
                    val pixelCx = if (isNorm) cx * inputWidth else cx
                    val pixelCy = if (isNorm) cy * inputHeight else cy
                    val halfW = (if (isNorm) w * inputWidth else w) * 0.5f
                    val halfH = (if (isNorm) h * inputHeight else h) * 0.5f

                    val left = max(0.0f, min(1.0f, (pixelCx - halfW - padX) * invScaleW))
                    val top = max(0.0f, min(1.0f, (pixelCy - halfH - padY) * invScaleH))
                    val right = max(0.0f, min(1.0f, (pixelCx + halfW - padX) * invScaleW))
                    val bottom = max(0.0f, min(1.0f, (pixelCy + halfH - padY) * invScaleH))

                    if (right > left && bottom > top) {
                        candidates.add(DetectionCandidate(RectF(left, top, right, bottom), maxClass, maxScore))
                    }
                }
            }

            return applyNms(candidates, labels, iouThreshold)
        }

        internal fun applyNms(
            candidates: List<DetectionCandidate>,
            labels: List<String>,
            iouThreshold: Float = DEFAULT_IOU_THRESHOLD
        ): List<Detection> {
            if (candidates.isEmpty()) return emptyList()
            val sorted = candidates.sortedByDescending { it.confidence }
            val selected = ArrayList<DetectionCandidate>(min(sorted.size, MAX_DETECTIONS))

            for (candidate in sorted) {
                var shouldSelect = true
                for (chosen in selected) {
                    if (candidate.classIndex == chosen.classIndex &&
                        calculateIoU(candidate.box, chosen.box) > iouThreshold
                    ) {
                        shouldSelect = false
                        break
                    }
                }
                if (shouldSelect) {
                    selected.add(candidate)
                    if (selected.size >= MAX_DETECTIONS) break
                }
            }

            return selected.map { candidate ->
                val label = labels.getOrElse(candidate.classIndex) { "Hazard #${candidate.classIndex}" }
                Detection(
                    boundingBox = candidate.box,
                    label = label,
                    confidence = candidate.confidence
                )
            }
        }

        private fun calculateIoU(a: RectF, b: RectF): Float {
            val left = max(a.left, b.left)
            val top = max(a.top, b.top)
            val right = min(a.right, b.right)
            val bottom = min(a.bottom, b.bottom)

            val intersection = max(0f, right - left) * max(0f, bottom - top)
            if (intersection <= 0f) return 0f
            val areaA = (a.right - a.left) * (a.bottom - a.top)
            val areaB = (b.right - b.left) * (b.bottom - b.top)
            val union = areaA + areaB - intersection
            return if (union > 0f) intersection / union else 0f
        }
    }

    private var interpreter: Interpreter? = null
    private val detectLock = Any()

    var labels: List<String> = emptyList()
        private set

    var modelFileName: String? = null
        private set

    val isLoaded: Boolean
        get() = interpreter != null

    var inputWidth: Int = 544
        private set
    var inputHeight: Int = 544
        private set

    private var isModelQuantized: Boolean = false
    private var isNCHW: Boolean = false

    // Preallocated buffers & canvas for zero-allocation inference loops
    private var preallocatedLetterboxBitmap: Bitmap? = null
    private var letterboxCanvas: Canvas? = null
    private val letterboxMatrix = Matrix()
    private val letterboxPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private var preallocatedInputBuffer: ByteBuffer? = null
    private var preallocatedInputFloatBuffer: FloatBuffer? = null
    private var preallocatedFloatInput: FloatArray? = null
    private var preallocatedPixels: IntArray? = null

    private var preallocatedOutputBuffer: ByteBuffer? = null
    private var preallocatedOutputFloatBuffer: FloatBuffer? = null
    private var preallocatedFloatOutput: FloatArray? = null

    init {
        loadLabels()
        loadModel()
    }

    private fun loadLabels() {
        val loaded = mutableListOf<String>()
        try {
            context.assets.open("labels.txt").use { inputStream ->
                BufferedReader(InputStreamReader(inputStream)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                            loaded.add(trimmed)
                        }
                        line = reader.readLine()
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "No labels.txt found in assets; falling back to default classes: ${e.message}")
        }

        labels = if (loaded.isNotEmpty()) loaded else DEFAULT_LABELS
        Log.i(TAG, "Loaded ${labels.size} hazard classes: $labels")
    }

    private fun loadModel() {
        val resolvedName = findModelFile()
        if (resolvedName == null) {
            Log.w(TAG, "No .tflite model file found in assets directory.")
            return
        }

        try {
            context.assets.openFd(resolvedName).use { fileDescriptor ->
                FileInputStream(fileDescriptor.fileDescriptor).use { inputStream ->
                    val fileChannel = inputStream.channel
                    val modelBuffer = fileChannel.map(
                        FileChannel.MapMode.READ_ONLY,
                        fileDescriptor.startOffset,
                        fileDescriptor.declaredLength
                    )

                    val options = Interpreter.Options().apply {
                        setNumThreads(4)
                        setUseXNNPACK(true)
                    }

                    val interp = Interpreter(modelBuffer, options)
                    interpreter = interp
                    modelFileName = resolvedName

                    val inputTensor = interp.getInputTensor(0)
                    val shape = inputTensor.shape()
                    isModelQuantized = (inputTensor.dataType() == DataType.UINT8)

                    if (shape.size == 4) {
                        if (shape[1] == 3) {
                            isNCHW = true
                            inputHeight = shape[2]
                            inputWidth = shape[3]
                        } else {
                            isNCHW = false
                            inputHeight = shape[1]
                            inputWidth = shape[2]
                        }
                    }

                    val pixelCount = inputWidth * inputHeight
                    preallocatedLetterboxBitmap = Bitmap.createBitmap(
                        inputWidth,
                        inputHeight,
                        Bitmap.Config.ARGB_8888
                    ).also { bmp ->
                        letterboxCanvas = Canvas(bmp)
                    }

                    val bytesPerChannel = if (isModelQuantized) 1 else 4
                    val inBuf = ByteBuffer.allocateDirect(pixelCount * 3 * bytesPerChannel)
                        .order(ByteOrder.nativeOrder())
                    preallocatedInputBuffer = inBuf
                    if (!isModelQuantized) {
                        preallocatedInputFloatBuffer = inBuf.asFloatBuffer()
                        preallocatedFloatInput = FloatArray(pixelCount * 3)
                    }
                    preallocatedPixels = IntArray(pixelCount)

                    val outputTensor = interp.getOutputTensor(0)
                    val outShape = outputTensor.shape()
                    if (outShape.size == 3) {
                        val totalElements = outShape[0] * outShape[1] * outShape[2]
                        val outBuf = ByteBuffer.allocateDirect(totalElements * 4)
                            .order(ByteOrder.nativeOrder())
                        preallocatedOutputBuffer = outBuf
                        preallocatedOutputFloatBuffer = outBuf.asFloatBuffer()
                        preallocatedFloatOutput = FloatArray(totalElements)
                    }

                    Log.i(
                        TAG,
                        "TFLite loaded: $resolvedName (${inputWidth}x${inputHeight}, NCHW=$isNCHW, Quantized=$isModelQuantized, XNNPACK=true)"
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize TFLite interpreter from $resolvedName", e)
            interpreter = null
            modelFileName = null
        }
    }

    private fun findModelFile(): String? {
        val assetList = try {
            context.assets.list("") ?: emptyArray()
        } catch (e: Exception) {
            emptyArray()
        }

        for (preferred in PREFERRED_MODEL_NAMES) {
            if (assetList.contains(preferred)) {
                return preferred
            }
        }

        return assetList.firstOrNull { it.endsWith(".tflite", ignoreCase = true) }
    }

    /**
     * Executes inference on a given [Bitmap] with optional clockwise [rotationDegrees] folded into
     * the preallocated letterbox pass to avoid intermediate bitmap copies.
     */
    fun detect(
        bitmap: Bitmap,
        minConfidence: Float = 0.25f,
        rotationDegrees: Int = 0
    ): DetectionResult {
        val interp = interpreter ?: return DetectionResult(emptyList(), 0L)

        synchronized(detectLock) {
            val startTime = SystemClock.uptimeMillis()
            val srcW = bitmap.width.toFloat()
            val srcH = bitmap.height.toFloat()
            if (srcW <= 0f || srcH <= 0f) {
                return DetectionResult(emptyList(), 0L)
            }

            val transform = computeLetterboxTransform(
                srcWidth = srcW,
                srcHeight = srcH,
                targetWidth = inputWidth,
                targetHeight = inputHeight,
                rotationDegrees = rotationDegrees
            )

            // 1. Preprocess: Single-matrix rotation + letterbox into reusable 544x544 bitmap
            val targetBitmap = preallocatedLetterboxBitmap ?: Bitmap.createBitmap(
                inputWidth,
                inputHeight,
                Bitmap.Config.ARGB_8888
            ).also {
                preallocatedLetterboxBitmap = it
                letterboxCanvas = Canvas(it)
            }
            val canvas = letterboxCanvas ?: Canvas(targetBitmap).also { letterboxCanvas = it }

            letterboxMatrix.reset()
            letterboxMatrix.postTranslate(-srcW * 0.5f, -srcH * 0.5f)
            if (transform.normalizedRotation != 0) {
                letterboxMatrix.postRotate(transform.normalizedRotation.toFloat())
            }
            letterboxMatrix.postScale(transform.scale, transform.scale)
            letterboxMatrix.postTranslate(inputWidth * 0.5f, inputHeight * 0.5f)

            canvas.drawColor(LETTERBOX_COLOR)
            canvas.drawBitmap(bitmap, letterboxMatrix, letterboxPaint)

            // 2. Pack pixels via single-pass LUT + bulk native buffer write
            val pixelCount = inputWidth * inputHeight
            val pixels = preallocatedPixels ?: IntArray(pixelCount).also { preallocatedPixels = it }
            targetBitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)

            val bytesPerChannel = if (isModelQuantized) 1 else 4
            val inputBuffer = preallocatedInputBuffer ?: ByteBuffer.allocateDirect(pixelCount * 3 * bytesPerChannel)
                .order(ByteOrder.nativeOrder()).also { preallocatedInputBuffer = it }
            inputBuffer.clear()

            if (isModelQuantized) {
                if (isNCHW) {
                    for (i in 0 until pixelCount) {
                        inputBuffer.put(((pixels[i] shr 16) and 0xFF).toByte())
                    }
                    for (i in 0 until pixelCount) {
                        inputBuffer.put(((pixels[i] shr 8) and 0xFF).toByte())
                    }
                    for (i in 0 until pixelCount) {
                        inputBuffer.put((pixels[i] and 0xFF).toByte())
                    }
                } else {
                    for (i in 0 until pixelCount) {
                        val p = pixels[i]
                        inputBuffer.put(((p shr 16) and 0xFF).toByte())
                        inputBuffer.put(((p shr 8) and 0xFF).toByte())
                        inputBuffer.put((p and 0xFF).toByte())
                    }
                }
            } else {
                val lut = NORM_LUT
                val floatInput = preallocatedFloatInput ?: FloatArray(pixelCount * 3).also {
                    preallocatedFloatInput = it
                }
                val floatBuf = preallocatedInputFloatBuffer ?: inputBuffer.asFloatBuffer().also {
                    preallocatedInputFloatBuffer = it
                }
                if (isNCHW) {
                    val plane2Start = pixelCount * 2
                    for (i in 0 until pixelCount) {
                        val p = pixels[i]
                        floatInput[i] = lut[(p shr 16) and 0xFF]
                        floatInput[pixelCount + i] = lut[(p shr 8) and 0xFF]
                        floatInput[plane2Start + i] = lut[p and 0xFF]
                    }
                } else {
                    var idx = 0
                    for (i in 0 until pixelCount) {
                        val p = pixels[i]
                        floatInput[idx++] = lut[(p shr 16) and 0xFF]
                        floatInput[idx++] = lut[(p shr 8) and 0xFF]
                        floatInput[idx++] = lut[p and 0xFF]
                    }
                }
                floatBuf.rewind()
                floatBuf.put(floatInput)
            }
            inputBuffer.rewind()

            // 3. Run TFLite inference & decode using primitive FloatArray
            val outputTensor = interp.getOutputTensor(0)
            val outShape = outputTensor.shape()

            val finalDetections: List<Detection> = if (interp.outputTensorCount == 1 && outShape.size == 3) {
                val dim1 = outShape[1]
                val dim2 = outShape[2]
                val totalFloats = dim1 * dim2

                val outputBuffer = preallocatedOutputBuffer ?: ByteBuffer.allocateDirect(totalFloats * 4)
                    .order(ByteOrder.nativeOrder()).also {
                        preallocatedOutputBuffer = it
                        preallocatedOutputFloatBuffer = it.asFloatBuffer()
                        preallocatedFloatOutput = FloatArray(totalFloats)
                    }
                outputBuffer.clear()

                interp.run(inputBuffer, outputBuffer)

                val outFloatBuf = preallocatedOutputFloatBuffer ?: outputBuffer.asFloatBuffer().also {
                    preallocatedOutputFloatBuffer = it
                }
                val outFloats = preallocatedFloatOutput ?: FloatArray(totalFloats).also {
                    preallocatedFloatOutput = it
                }
                outFloatBuf.rewind()
                outFloatBuf.get(outFloats)

                decodeOutputArray(
                    floatOutput = outFloats,
                    dim1 = dim1,
                    dim2 = dim2,
                    inputWidth = inputWidth,
                    inputHeight = inputHeight,
                    effW = transform.effectiveWidth,
                    effH = transform.effectiveHeight,
                    scale = transform.scale,
                    padX = transform.padX,
                    padY = transform.padY,
                    minConfidence = minConfidence,
                    labels = labels
                )
            } else {
                decodeMultiTensorOutput(interp, inputBuffer, minConfidence)
            }

            val latencyMs = SystemClock.uptimeMillis() - startTime
            return DetectionResult(finalDetections, latencyMs)
        }
    }

    private fun decodeMultiTensorOutput(
        interp: Interpreter,
        inputBuffer: ByteBuffer,
        minConfidence: Float
    ): List<Detection> {
        val candidates = ArrayList<DetectionCandidate>()
        try {
            val boxes = Array(1) { Array(100) { FloatArray(4) } }
            val classes = Array(1) { FloatArray(100) }
            val scores = Array(1) { FloatArray(100) }
            val count = FloatArray(1)

            val outputs = mutableMapOf<Int, Any>(
                0 to boxes,
                1 to classes,
                2 to scores,
                3 to count
            )
            interp.runForMultipleInputsOutputs(arrayOf(inputBuffer), outputs)

            val totalDetections = min(count[0].toInt(), 100)
            for (i in 0 until totalDetections) {
                val score = scores[0][i]
                if (score >= minConfidence) {
                    val classIdx = classes[0][i].toInt()
                    val b = boxes[0][i]
                    val left = max(0f, min(1f, b[1]))
                    val top = max(0f, min(1f, b[0]))
                    val right = max(0f, min(1f, b[3]))
                    val bottom = max(0f, min(1f, b[2]))
                    if (right > left && bottom > top) {
                        candidates.add(DetectionCandidate(RectF(left, top, right, bottom), classIdx, score))
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Inference error during multi-output parsing", e)
        }
        return applyNms(candidates, labels)
    }

    override fun close() {
        synchronized(detectLock) {
            try {
                interpreter?.close()
            } catch (e: Exception) {
                Log.e(TAG, "Error closing interpreter", e)
            } finally {
                interpreter = null
                preallocatedLetterboxBitmap?.recycle()
                preallocatedLetterboxBitmap = null
                letterboxCanvas = null
                preallocatedInputBuffer = null
                preallocatedInputFloatBuffer = null
                preallocatedFloatInput = null
                preallocatedOutputBuffer = null
                preallocatedOutputFloatBuffer = null
                preallocatedFloatOutput = null
                preallocatedPixels = null
            }
        }
    }

    internal data class DetectionCandidate(
        val box: RectF,
        val classIndex: Int,
        val confidence: Float
    )

    data class DetectionResult(
        val detections: List<Detection>,
        val latencyMs: Long
    )
}
