package com.fieldlight.aihdrvideo

import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Pure, Android-free scene model so the maths can be unit tested.
 * All luma values are normalised to 0..1 (video range 16..235 -> 0..1).
 */
internal data class SceneStats(
    val p5: Float,
    val p95: Float,
    /** Fraction of pixels at or above ~98% luma (about to clip). */
    val nearClipFraction: Float,
    /** Fraction of pixels in deep shadow (below ~12% luma). */
    val crushedFraction: Float,
    /** Mean luma of the central subject zone. */
    val subjectMean: Float,
    /** Mean luma outside the subject zone (sky, windows, background). */
    val surroundMean: Float
)

internal data class ToneParams(
    /** Mid/shadow lift, 0..~0.25. Black point is not raised. */
    val shadowLift: Float,
    /** Luma where the highlight knee starts. */
    val shoulderStart: Float,
    /** Knee strength. Kept below the monotonic limit in [curveValue]. */
    val shoulderStrength: Float,
    /** Mild S-curve contrast for flat/hazy scenes. */
    val contrast: Float
) {
    fun blendToward(target: ToneParams, alpha: Float) = ToneParams(
        shadowLift + (target.shadowLift - shadowLift) * alpha,
        shoulderStart + (target.shoulderStart - shoulderStart) * alpha,
        shoulderStrength + (target.shoulderStrength - shoulderStrength) * alpha,
        contrast + (target.contrast - contrast) * alpha
    )

    fun maxDifference(other: ToneParams): Float = max(
        max(kotlin.math.abs(shadowLift - other.shadowLift), kotlin.math.abs(shoulderStart - other.shoulderStart)),
        max(kotlin.math.abs(shoulderStrength - other.shoulderStrength), kotlin.math.abs(contrast - other.contrast))
    )

    companion object {
        val NEUTRAL = ToneParams(shadowLift = 0.04f, shoulderStart = 0.62f, shoulderStrength = 0.03f, contrast = 0.04f)
    }
}

internal object AdaptiveToneModel {

    private const val DARK_SUBJECT = 0.40f
    private const val DARK_SUBJECT_TARGET = 0.44f
    private const val BRIGHT_SUBJECT = 0.74f
    private const val BRIGHT_SUBJECT_TARGET = 0.70f
    private const val CLIP_BUDGET = 0.06f

    /**
     * Desired exposure change in stops (positive = brighten). Only acts when the
     * subject is genuinely dark or the highlights are about to clip, so bright
     * airy scenes such as white-walled rooms are left alone.
     */
    fun exposureErrorEv(s: SceneStats): Float {
        var error = when {
            s.subjectMean < DARK_SUBJECT ->
                GAMMA * log2(DARK_SUBJECT_TARGET / max(s.subjectMean, 0.03f))
            s.subjectMean > BRIGHT_SUBJECT ->
                GAMMA * log2(BRIGHT_SUBJECT_TARGET / s.subjectMean)
            else -> 0f
        }
        if (s.nearClipFraction > CLIP_BUDGET) {
            // Highlights win over shadows: the tone curve can lift shadows, but clipped sky is gone.
            error = min(error, -(s.nearClipFraction - CLIP_BUDGET) * 12f)
        }
        return error.coerceIn(-1.0f, 1.0f)
    }

    fun toneTargets(s: SceneStats): ToneParams {
        val backlit = ((s.surroundMean - s.subjectMean - 0.05f) / 0.30f).coerceIn(0f, 1f)
        val shadowNeed = (s.crushedFraction / 0.25f).coerceIn(0f, 1f)
        val rangeNeed = ((s.p95 - s.p5 - 0.70f) / 0.25f).coerceIn(0f, 1f)
        val clipNeed = (s.nearClipFraction / 0.10f).coerceIn(0f, 1f)
        val hdr = max(max(backlit, shadowNeed), rangeNeed)
        val flat = ((0.60f - (s.p95 - s.p5)) / 0.30f).coerceIn(0f, 1f)

        return ToneParams(
            shadowLift = 0.04f + 0.08f * hdr,
            shoulderStart = 0.62f - 0.12f * clipNeed,
            shoulderStrength = 0.03f + 0.05f * max(hdr, clipNeed),
            contrast = 0.04f + 0.08f * flat
        )
    }

    /** Tone shaping on gamma-encoded luma y in 0..1. Monotonic, 0->0 and 1->1. */
    fun shape(y: Float, p: ToneParams): Float {
        val knee = kneeCurve(y, p)
        val white = kneeCurve(1f, p)
        var out = (knee / white).coerceIn(0f, 1f)
        out += p.contrast * out * (1f - out) * (2f * out - 1f)
        return out.coerceIn(0f, 1f)
    }

    private fun kneeCurve(y: Float, p: ToneParams): Float {
        val lift = y + p.shadowLift * 6.75f * y * (1f - y) * (1f - y)
        val s = max(0f, (y - p.shoulderStart) / (1f - p.shoulderStart))
        // Keep d/dy positive: strength < (1 - start) / 2.
        val strength = min(p.shoulderStrength, 0.8f * (1f - p.shoulderStart) / 2f)
        return lift - strength * s * s
    }

    private fun srgbEncode(x: Float): Float =
        if (x <= 0.0031308f) 12.92f * x else 1.055f * x.pow(1f / 2.4f) - 0.055f

    /**
     * Interleaved (in, out) pairs for android.hardware.camera2.params.TonemapCurve.
     * Camera2 CONTRAST_CURVE maps linear input to the encoded output, so the sRGB
     * transfer is baked in before the tone shaping. Inputs are spaced densely in the
     * shadows where linear light changes fastest.
     */
    fun buildCurve(p: ToneParams, points: Int): FloatArray {
        val n = max(points, 8)
        val out = FloatArray(n * 2)
        for (i in 0 until n) {
            val t = i / (n - 1).toFloat()
            val linear = t.pow(2.2f)
            out[2 * i] = if (i == n - 1) 1f else linear
            out[2 * i + 1] = if (i == 0) 0f else shape(srgbEncode(linear), p)
        }
        // TonemapCurve requires strictly increasing input values.
        for (i in 1 until n) {
            if (out[2 * i] <= out[2 * (i - 1)]) out[2 * i] = out[2 * (i - 1)] + 1e-5f
        }
        out[2 * (n - 1)] = 1f
        return out
    }

    private const val GAMMA = 2.2f // luma is ~gamma encoded, so stops ~ 2.2 * log2(luma ratio)
}
