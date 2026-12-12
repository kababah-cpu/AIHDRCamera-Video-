package com.fieldlight.aihdrvideo

import android.hardware.camera2.CaptureResult
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.RggbChannelVector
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
 * Exposure controller for 8-bit YUV preview frames. Android YUV luma is normally
 * video-range (16..235), so highlight detection is performed in that range.
 * Uses frame percentiles so a large bright sky/window is not hidden by dark
 * foreground pixels in the overall average.
 */
@OptIn(ExperimentalCamera2Interop::class)
internal class ExposureStabilityController(
    private val camera: Camera,
    private val mainExecutor: Executor
) : ImageAnalysis.Analyzer {

    private val control = Camera2CameraControl.from(camera.cameraControl)
    private val requestInFlight = AtomicBoolean(false)
    private val compensationInFlight = AtomicBoolean(false)
    private val compensationRange = camera.cameraInfo.exposureState.exposureCompensationRange

    @Volatile private var aeLocked = false
    @Volatile private var metadataSettled = false
    @Volatile private var awbLocked = false
    private var previousAwbGains: RggbChannelVector? = null
    private var stableAwbFrames = 0

    private var previousExposureNs: Long? = null
    private var previousIso: Int? = null
    private var stableMetadataFrames = 0
    private var smoothedLuma = -1.0
    private var baselineLuma = -1.0
    private var stableLumaFrames = 0
    private var changedLumaFrames = 0
    private var candidateCompensation = 0
    private var candidateFrames = 0
    @Volatile private var currentCompensation = 0

    fun onCaptureResult(result: TotalCaptureResult) {
        val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
        val awbState = result.get(CaptureResult.CONTROL_AWB_STATE)
        val awbGains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        if (awbState == CaptureResult.CONTROL_AWB_STATE_CONVERGED || awbState == CaptureResult.CONTROL_AWB_STATE_LOCKED) {
            val oldGains = previousAwbGains
            if (oldGains != null && awbGains != null && gainsStable(oldGains, awbGains)) stableAwbFrames++ else stableAwbFrames = 0
            previousAwbGains = awbGains
            if (!awbLocked && stableAwbFrames >= 20) setAwbLock(true)
        } else { stableAwbFrames = 0; previousAwbGains = null }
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
        if (exposureStable && isoStable) stableMetadataFrames++ else stableMetadataFrames = 0
        previousExposureNs = exposureNs
        previousIso = iso
        metadataSettled = stableMetadataFrames >= 12
    }

    private fun gainsStable(a: RggbChannelVector, b: RggbChannelVector): Boolean {
        fun close(x: Float, y: Float): Boolean = abs(x - y) / max(abs(x), abs(y)).coerceAtLeast(0.01f) < 0.025f
        return close(a.red, b.red) && close(a.greenEven, b.greenEven) && close(a.greenOdd, b.greenOdd) && close(a.blue, b.blue)
    }

    private fun setAwbLock(locked: Boolean) {
        if (awbLocked == locked || !requestInFlight.compareAndSet(false, true)) return
        val options = CaptureRequestOptions.Builder().setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, locked).build()
        try {
            control.addCaptureRequestOptions(options).addListener({ awbLocked = locked; requestInFlight.set(false) }, mainExecutor)
        } catch (_: Exception) { requestInFlight.set(false) }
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
            val histogram = IntArray(256)
            var sum = 0L
            var count = 0

            // Sample almost the full image, including sky and shaded foreground.
            val left = image.width / 32
            val right = image.width * 31 / 32
            val top = image.height / 32
            val bottom = image.height * 31 / 32
            var y = top
            while (y < bottom) {
                var x = left
                while (x < right) {
                    val index = base + y * rowStride + x * pixelStride
                    if (index >= base && index < bytes.limit()) {
                        val value = (bytes.get(index).toInt() and 0xFF).coerceIn(0, 255)
                        histogram[value]++
                        sum += value
                        count++
                    }
                    x += 8
                }
                y += 8
            }
            if (count == 0) return

            val mean = sum.toDouble() / count
            val p95 = percentile(histogram, count, 0.95)
            val p99 = percentile(histogram, count, 0.99)
            // Video-range YUV commonly tops out near 235, not 255.
            val nearClipFraction = histogram.slice(230..255).sum().toDouble() / count
            val normalizedMean = ((mean - 16.0) / 219.0).coerceIn(0.0, 1.0)

            if (smoothedLuma < 0.0) smoothedLuma = normalizedMean
            val previous = smoothedLuma
            smoothedLuma = previous * 0.84 + normalizedMean * 0.16
            if (baselineLuma < 0.0) baselineLuma = smoothedLuma

            // Highlight percentiles take priority over the whole-frame average.
            // Protect highlights only. Never add positive exposure compensation
            // to lift dark scenes: that amplifies chroma noise and creates blue/purple
            // shadow patches on this sensor. Let genuinely dark shadows stay dark.
            val desiredCompensation = when {
                p99 >= 232 || nearClipFraction >= 0.025 -> -2
                p95 >= 220 || nearClipFraction >= 0.008 -> -1
                else -> 0
            }.coerceIn(compensationRange.lower, compensationRange.upper)

            if (!aeLocked && desiredCompensation != currentCompensation) {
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

            if (aeLocked) {
                val relativeChange = abs(smoothedLuma - baselineLuma) /
                    baselineLuma.coerceAtLeast(0.08)
                if (relativeChange > 0.18) changedLumaFrames++ else changedLumaFrames = 0
                if (changedLumaFrames >= 4) {
                    changedLumaFrames = 0
                    stableLumaFrames = 0
                    baselineLuma = smoothedLuma
                    resetMetadataStability()
                    setAeLock(false)
                    setAwbLock(false)
                }
            } else if (metadataSettled && desiredCompensation == currentCompensation) {
                if (abs(smoothedLuma - previous) < 0.012) stableLumaFrames++
                else stableLumaFrames = 0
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

    private fun percentile(histogram: IntArray, count: Int, fraction: Double): Int {
        val target = (count * fraction).toInt().coerceAtLeast(1)
        var cumulative = 0
        for (value in histogram.indices) {
            cumulative += histogram[value]
            if (cumulative >= target) return value
        }
        return 255
    }

    private fun applyExposureCompensation(index: Int) {
        if (!compensationInFlight.compareAndSet(false, true)) return
        try {
            camera.cameraControl.setExposureCompensationIndex(index).addListener({
                currentCompensation = index
                resetMetadataStability()
                stableLumaFrames = 0
                compensationInFlight.set(false)
            }, mainExecutor)
        } catch (_: Exception) {
            compensationInFlight.set(false)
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
