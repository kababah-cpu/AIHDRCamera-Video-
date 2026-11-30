package com.fieldlight.aihdrvideo

import android.hardware.camera2.CaptureRequest
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Holds auto exposure after it has settled, then releases it when the
 * center-weighted scene brightness changes materially. This reduces small
 * repeated AE corrections in steady scenes while preserving AE adaptation
 * when the user moves into different lighting.
 */
@OptIn(ExperimentalCamera2Interop::class)
internal class ExposureStabilityController(
    private val camera: Camera,
    private val mainExecutor: java.util.concurrent.Executor
) : ImageAnalysis.Analyzer {

    private val control = Camera2CameraControl.from(camera.cameraControl)
    private val requestInFlight = AtomicBoolean(false)

    private var smoothedLuma = -1.0
    private var baselineLuma = -1.0
    private var stableFrames = 0
    private var changedFrames = 0
    private var aeLocked = false

    override fun analyze(image: ImageProxy) {
        try {
            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val left = image.width / 4
            val right = image.width * 3 / 4
            val top = image.height / 4
            val bottom = image.height * 3 / 4
            var sum = 0L
            var count = 0
            val bytes = buffer.duplicate()
            var y = top
            while (y < bottom) {
                var x = left
                while (x < right) {
                    val index = y * rowStride + x * pixelStride
                    if (index < bytes.limit()) {
                        sum += (bytes.get(index).toInt() and 0xFF)
                        count++
                    }
                    x += 8
                }
                y += 8
            }
            if (count == 0) return
            val luma = sum.toDouble() / count / 255.0
            if (smoothedLuma < 0.0) smoothedLuma = luma
            val previous = smoothedLuma
            smoothedLuma = previous * 0.82 + luma * 0.18

            if (baselineLuma < 0.0) baselineLuma = smoothedLuma

            if (aeLocked) {
                val relativeChange = abs(smoothedLuma - baselineLuma) /
                    baselineLuma.coerceAtLeast(0.08)
                if (relativeChange > 0.22) changedFrames++ else changedFrames = 0
                if (changedFrames >= 4) {
                    changedFrames = 0
                    stableFrames = 0
                    baselineLuma = smoothedLuma
                    setAeLock(false)
                }
            } else {
                val frameDelta = abs(smoothedLuma - previous)
                if (frameDelta < 0.012) stableFrames++ else stableFrames = 0
                if (stableFrames >= 18) {
                    stableFrames = 0
                    baselineLuma = smoothedLuma
                    setAeLock(true)
                }
            }
        } finally {
            image.close()
        }
    }

    private fun setAeLock(locked: Boolean) {
        if (aeLocked == locked || !requestInFlight.compareAndSet(false, true)) return
        val options = CaptureRequestOptions.Builder()
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, locked)
            .build()
        try {
            control.addCaptureRequestOptions(options).addListener({
                try {
                    aeLocked = locked
                } catch (_: Exception) {
                    // Keep the current state if the device rejects this request.
                } finally {
                    requestInFlight.set(false)
                }
            }, mainExecutor)
        } catch (_: Exception) {
            requestInFlight.set(false)
        }
    }
}
