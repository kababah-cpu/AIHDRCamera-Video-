package com.fieldlight.aihdrvideo

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/**
 * Waits for Camera2 AE convergence and stable exposure metadata before locking.
 * Preview luma is then used as a scene-change signal to release the lock.
 */
@OptIn(ExperimentalCamera2Interop::class)
internal class ExposureStabilityController(
    private val camera: Camera,
    private val mainExecutor: Executor
) : ImageAnalysis.Analyzer {

    private val control = Camera2CameraControl.from(camera.cameraControl)
    private val requestInFlight = AtomicBoolean(false)

    @Volatile private var aeLocked = false
    @Volatile private var metadataSettled = false

    private var previousExposureNs: Long? = null
    private var previousIso: Int? = null
    private var stableMetadataFrames = 0
    private var smoothedLuma = -1.0
    private var baselineLuma = -1.0
    private var stableLumaFrames = 0
    private var changedLumaFrames = 0

    /** Called for each Camera2 preview capture result on the camera executor. */
    fun onCaptureResult(result: TotalCaptureResult) {
        val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
        val exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)

        if (aeState != CaptureResult.CONTROL_AE_STATE_CONVERGED &&
            aeState != CaptureResult.CONTROL_AE_STATE_LOCKED
        ) {
            resetMetadataStability()
            return
        }
        if (exposureNs == null || iso == null || exposureNs <= 0L || iso <= 0) {
            resetMetadataStability()
            return
        }

        val oldExposure = previousExposureNs
        val oldIso = previousIso
        val exposureStable = oldExposure != null &&
            abs(exposureNs.toDouble() - oldExposure.toDouble()) /
                max(exposureNs.toDouble(), oldExposure.toDouble()) < 0.04
        val isoStable = oldIso != null &&
            abs(iso.toDouble() - oldIso.toDouble()) /
                max(iso.toDouble(), oldIso.toDouble()) < 0.04

        if (exposureStable && isoStable) {
            stableMetadataFrames++
        } else {
            stableMetadataFrames = 0
        }
        previousExposureNs = exposureNs
        previousIso = iso
        metadataSettled = stableMetadataFrames >= 12
    }

    private fun resetMetadataStability() {
        stableMetadataFrames = 0
        previousExposureNs = null
        previousIso = null
        metadataSettled = false
    }

    override fun analyze(image: ImageProxy) {
        try {
            if (image.planes.isEmpty()) return
            val plane = image.planes[0]
            val bytes = plane.buffer.duplicate()
            val base = bytes.position()
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val left = image.width / 4
            val right = image.width * 3 / 4
            val top = image.height / 4
            val bottom = image.height * 3 / 4
            var sum = 0L
            var count = 0
            var y = top
            while (y < bottom) {
                var x = left
                while (x < right) {
                    val index = base + y * rowStride + x * pixelStride
                    if (index >= base && index < bytes.limit()) {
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
                if (relativeChange > 0.22) changedLumaFrames++ else changedLumaFrames = 0
                if (changedLumaFrames >= 4) {
                    changedLumaFrames = 0
                    stableLumaFrames = 0
                    baselineLuma = smoothedLuma
                    resetMetadataStability()
                    setAeLock(false)
                }
            } else if (metadataSettled) {
                val frameDelta = abs(smoothedLuma - previous)
                if (frameDelta < 0.012) stableLumaFrames++ else stableLumaFrames = 0
                if (stableLumaFrames >= 18) {
                    stableLumaFrames = 0
                    baselineLuma = smoothedLuma
                    setAeLock(true)
                }
            } else {
                stableLumaFrames = 0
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
                aeLocked = locked
                requestInFlight.set(false)
            }, mainExecutor)
        } catch (_: Exception) {
            requestInFlight.set(false)
        }
    }
}
