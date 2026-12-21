package com.fieldlight.aihdrvideo

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.TonemapCurve
import android.os.SystemClock
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Real-time scene adaptation. Every ~80 ms it measures a small luma frame, then:
 *  1. nudges exposure compensation (closed loop, <= 1 s to settle) so dark subjects
 *     against bright sky come up and clipping highlights come down;
 *  2. blends a tone curve (shadow lift + highlight knee) and sends it to the camera
 *     ISP, so it affects both the preview and the recorded video at no GPU cost.
 * Parameters are smoothed so the image never visibly pumps.
 */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
internal class AdaptiveSceneController(
    private val camera: Camera,
    private val mainExecutor: Executor
) : ImageAnalysis.Analyzer {

    private val evRange = camera.cameraInfo.exposureState.exposureCompensationRange
    private val evStep = camera.cameraInfo.exposureState.exposureCompensationStep.toFloat()
        .let { if (it > 0f) it else 1f / 3f }

    private val camera2Info = Camera2CameraInfo.from(camera.cameraInfo)
    private val camera2Control = Camera2CameraControl.from(camera.cameraControl)

    /** True when the ISP will honour a custom tone curve. */
    val toneCurveSupported: Boolean = run {
        val modes = camera2Info.getCameraCharacteristic(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        modes?.contains(CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE) == true
    }
    private val maxCurvePoints: Int =
        camera2Info.getCameraCharacteristic(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0

    private val evInFlight = AtomicBoolean(false)
    private val curveInFlight = AtomicBoolean(false)

    private var lastAnalysisMs = 0L
    private var lastCurveMs = 0L
    private var evTarget = 0f          // desired compensation in stops
    @Volatile private var evIndex = 0
    private var params = ToneParams.NEUTRAL
    private var sentParams: ToneParams? = null

    override fun analyze(image: ImageProxy) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastAnalysisMs < ANALYSIS_INTERVAL_MS) return
            lastAnalysisMs = now
            val stats = measure(image) ?: return
            adjustExposure(stats)
            adjustTone(stats, now)
        } finally {
            image.close()
        }
    }

    private fun measure(image: ImageProxy): SceneStats? {
        if (image.planes.isEmpty()) return null
        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate()
        val base = buffer.position()
        val limit = buffer.limit()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val w = image.width
        val h = image.height
        val step = max(2, w / 96)

        val histogram = IntArray(256)
        var total = 0
        var subjectSum = 0L
        var subjectCount = 0
        var surroundSum = 0L
        var surroundCount = 0

        val cl = w * 30 / 100
        val cr = w * 70 / 100
        val ct = h * 20 / 100
        val cb = h * 80 / 100

        var y = h / 32
        while (y < h * 31 / 32) {
            var x = w / 32
            while (x < w * 31 / 32) {
                val index = base + y * rowStride + x * pixelStride
                if (index in base until limit) {
                    val v = buffer.get(index).toInt() and 0xFF
                    histogram[v]++
                    total++
                    if (x in cl until cr && y in ct until cb) {
                        subjectSum += v; subjectCount++
                    } else {
                        surroundSum += v; surroundCount++
                    }
                }
                x += step
            }
            y += step
        }
        if (total == 0 || subjectCount == 0) return null

        fun norm(v: Double) = ((v - 16.0) / 219.0).coerceIn(0.0, 1.0).toFloat()
        fun percentile(p: Double): Float {
            val goal = total * p
            var acc = 0
            for (i in 0..255) {
                acc += histogram[i]
                if (acc >= goal) return norm(i.toDouble())
            }
            return 1f
        }

        val nearClip = (230..255).sumOf { histogram[it] }.toFloat() / total
        val crushed = (0..42).sumOf { histogram[it] }.toFloat() / total // ~ <12% luma
        val surround = if (surroundCount > 0) norm(surroundSum.toDouble() / surroundCount) else norm(subjectSum.toDouble() / subjectCount)
        return SceneStats(
            p5 = percentile(0.05),
            p95 = percentile(0.95),
            nearClipFraction = nearClip,
            crushedFraction = crushed,
            subjectMean = norm(subjectSum.toDouble() / subjectCount),
            surroundMean = surround
        )
    }

    private fun adjustExposure(stats: SceneStats) {
        val error = AdaptiveToneModel.exposureErrorEv(stats)
        if (abs(error) < EV_DEADBAND) return
        // Proportional step, rate limited. The measurement already includes the current
        // compensation, so this is an incremental closed loop.
        val delta = (error * EV_GAIN).coerceIn(-EV_MAX_STEP, EV_MAX_STEP)
        val lo = max(evRange.lower * evStep, -MAX_AUTO_EV)
        val hi = min(evRange.upper * evStep, MAX_AUTO_EV)
        evTarget = (evTarget + delta).coerceIn(lo, hi)
        val index = (evTarget / evStep).roundToInt().coerceIn(evRange.lower, evRange.upper)
        if (index != evIndex && evInFlight.compareAndSet(false, true)) {
            try {
                camera.cameraControl.setExposureCompensationIndex(index).addListener({
                    evIndex = index
                    evInFlight.set(false)
                }, mainExecutor)
            } catch (_: Exception) {
                evInFlight.set(false)
            }
        }
    }

    private fun adjustTone(stats: SceneStats, now: Long) {
        if (!toneCurveSupported || maxCurvePoints < 16) return
        params = params.blendToward(AdaptiveToneModel.toneTargets(stats), TONE_SMOOTHING)
        val previous = sentParams
        val changed = previous == null || params.maxDifference(previous) > TONE_EPSILON
        if (!changed || now - lastCurveMs < CURVE_INTERVAL_MS) return
        if (!curveInFlight.compareAndSet(false, true)) return
        try {
            val pairs = AdaptiveToneModel.buildCurve(params, min(maxCurvePoints, 65))
            val curve = TonemapCurve(pairs, pairs, pairs)
            val options = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                .setCaptureRequestOption(CaptureRequest.TONEMAP_CURVE, curve)
                .build()
            val sent = params
            camera2Control.setCaptureRequestOptions(options).addListener({
                sentParams = sent
                lastCurveMs = SystemClock.elapsedRealtime()
                curveInFlight.set(false)
            }, mainExecutor)
        } catch (_: Exception) {
            curveInFlight.set(false)
        }
    }

    private companion object {
        const val ANALYSIS_INTERVAL_MS = 80L   // ~12 Hz
        const val CURVE_INTERVAL_MS = 200L     // <= 5 curve updates per second
        const val MAX_AUTO_EV = 1.3f
        const val EV_DEADBAND = 0.15f
        const val EV_GAIN = 0.40f
        const val EV_MAX_STEP = 0.34f
        const val TONE_SMOOTHING = 0.25f       // ~0.3 s time constant at 12 Hz
        const val TONE_EPSILON = 0.01f
    }
}
