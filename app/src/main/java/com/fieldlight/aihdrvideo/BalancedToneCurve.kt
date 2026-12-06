@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.fieldlight.aihdrvideo

import android.graphics.Color
import androidx.media3.effect.SingleColorLut
import kotlin.math.max

/**
 * Scene-referred-looking SDR tone mapping for the available 8-bit camera feed.
 * Lifts lower luminance, adds a smooth highlight shoulder, and scales RGB
 * together to limit hue shifts. Sensor-clipped detail cannot be reconstructed.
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
        // Gentle toe: reveal dark foreground without flattening black levels.
        val shadowLift = 0.19f * (1f - value) * (1f - value)
        // Broad shoulder begins earlier to retain more gradation in bright sky,
        // pale walls and white vehicles before the 8-bit signal reaches clipping.
        val shoulder = max(0f, (value - 0.48f) / 0.52f)
        val highlightCompression = 0.22f * shoulder * shoulder
        return (value + shadowLift - highlightCompression).coerceIn(0f, 1f)
    }

    private fun toByte(value: Float): Int =
        (value * 255f + 0.5f).toInt().coerceIn(0, 255)
}
