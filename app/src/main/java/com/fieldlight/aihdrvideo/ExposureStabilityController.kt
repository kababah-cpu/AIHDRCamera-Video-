package com.fieldlight.aihdrvideo

import androidx.camera.core.Camera
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/**
 * Exposure controller for 8-bit YUV preview frames. Android YUV luma is normally
 * video-range (16..235), so highlight detection is performed in that range.
 * Separately meters the central subject area and global highlight clipping.
 */
internal class ExposureStabilityController(
    private val camera: Camera,
    private val mainExecutor: Executor
) : ImageAnalysis.Analyzer {

    private val requestInFlight = AtomicBoolean(false)
    private val compensationInFlight = AtomicBoolean(false)
    private val compensationRange = camera.cameraInfo.exposureState.exposureCompensationRange

    private var candidateCompensation = 0
    private var candidateFrames = 0
    @Volatile private var currentCompensation = 0

    override fun analyze(image: ImageProxy) {
        try {
            if (image.planes.isEmpty()) return
            val plane = image.planes[0]
            val bytes = plane.buffer.duplicate()
            val base = bytes.position()
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val histogram = IntArray(256)
            var centerSum = 0L
            var centerCount = 0
            var count = 0

            // Sample almost the full image, including sky and shaded foreground.
            val left = image.width / 32
            val right = image.width * 31 / 32
            val top = image.height / 32
            val bottom = image.height * 31 / 32
            val centerLeft = image.width * 30 / 100
            val centerRight = image.width * 70 / 100
            val centerTop = image.height * 20 / 100
            val centerBottom = image.height * 80 / 100
            var y = top
            while (y < bottom) {
                var x = left
                while (x < right) {
                    val index = base + y * rowStride + x * pixelStride
                    if (index >= base && index < bytes.limit()) {
                        val value = (bytes.get(index).toInt() and 0xFF).coerceIn(0, 255)
                        histogram[value]++
                        count++
                        if (x in centerLeft until centerRight && y in centerTop until centerBottom) {
                            centerSum += value
                            centerCount++
                        }
                    }
                    x += 8
                }
                y += 8
            }
            if (count == 0) return

            val centerMean = if (centerCount > 0) centerSum.toDouble() / centerCount else 110.0
            // Video-range YUV commonly tops out near 235, not 255.
            val nearClipFraction = histogram.slice(230..255).sum().toDouble() / count
            // Meter the central subject region separately from the bright background.
            // A modest +1/3 EV lift can help a backlit central subject without lifting every shadow.
            // Cancel that lift when the sky/highlights are already near clipping.
            val desiredCompensation = when {
                nearClipFraction > 0.10 -> -1
                centerMean < 100.0 && nearClipFraction < 0.06 -> 1
                else -> 0
            }.coerceIn(compensationRange.lower, compensationRange.upper)

            if (desiredCompensation != currentCompensation) {
                if (desiredCompensation == candidateCompensation) candidateFrames++
                else {
                    candidateCompensation = desiredCompensation
                    candidateFrames = 1
                }
                if (candidateFrames >= 8) {
                    candidateFrames = 0
                    applyExposureCompensation(desiredCompensation)
                }
            } else {
                candidateFrames = 0
            }

        } finally {
            image.close()
        }
    }

    private fun applyExposureCompensation(index: Int) {
        if (!compensationInFlight.compareAndSet(false, true)) return
        try {
            camera.cameraControl.setExposureCompensationIndex(index).addListener({
                currentCompensation = index
                compensationInFlight.set(false)
            }, mainExecutor)
        } catch (_: Exception) {
            compensationInFlight.set(false)
        }
    }

}
