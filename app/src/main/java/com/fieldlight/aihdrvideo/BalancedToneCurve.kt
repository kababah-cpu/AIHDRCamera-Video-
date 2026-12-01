@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.fieldlight.aihdrvideo

import android.graphics.Color
import androidx.media3.effect.SingleColorLut
import kotlin.math.max

/**
 * Visible SDR luminance remapping: lifts dark regions and compresses the
 * upper range while scaling RGB together to preserve hue and saturation.
 * It cannot restore detail already clipped by the sensor.
 */
object BalancedToneCurve {
    fun create(): SingleColorLut {
        val size = 33
        val cube = Array(size) { redIndex ->
            Array(size) { greenIndex ->
                IntArray(size) { blueIndex ->
                    val red = redIndex / (size - 1f)
                    val green = greenIndex / (size - 1f)
                    val blue = blueIndex / (size - 1f)
                    val luminance = 0.2126f * red + 0.7152f * green + 0.0722f * blue
                    val mapped = mapLuminance(luminance)
                    val scale = if (luminance > 0.0001f) mapped / luminance else 0f
                    Color.rgb(
                        toByte((red * scale).coerceIn(0f, 1f)),
                        toByte((green * scale).coerceIn(0f, 1f)),
                        toByte((blue * scale).coerceIn(0f, 1f))
                    )
                }
            }
        }
        return SingleColorLut.createFromCube(cube)
    }

    private fun mapLuminance(value: Float): Float {
        val shadowLift = 0.16f * (1f - value) * (1f - value)
        val highlightPosition = max(0f, (value - 0.62f) / 0.38f)
        val highlightCompression = 0.12f * highlightPosition * highlightPosition
        return (value + shadowLift - highlightCompression).coerceIn(0f, 1f)
    }

    private fun toByte(value: Float): Int =
        (value * 255f + 0.5f).toInt().coerceIn(0, 255)
}
