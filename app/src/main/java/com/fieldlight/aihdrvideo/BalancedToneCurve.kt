@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.fieldlight.aihdrvideo

import android.graphics.Color
import androidx.media3.effect.SingleColorLut
import kotlin.math.max

/**
 * A restrained SDR tone curve: gentle shadow lift and highlight roll-off.
 * This is not native HDR and cannot recover sensor-clipped detail.
 */
object BalancedToneCurve {
    fun create(): SingleColorLut {
        val size = 17
        val cube = Array(size) { redIndex ->
            Array(size) { greenIndex ->
                IntArray(size) { blueIndex ->
                    Color.rgb(
                        toByte(map(redIndex / (size - 1f))),
                        toByte(map(greenIndex / (size - 1f))),
                        toByte(map(blueIndex / (size - 1f)))
                    )
                }
            }
        }
        return SingleColorLut.createFromCube(cube)
    }

    private fun map(value: Float): Float {
        val shadowLift = 0.025f * (1f - value) * (1f - value)
        val highlightPosition = max(0f, (value - 0.72f) / 0.28f)
        val highlightRollOff = 0.035f * highlightPosition * highlightPosition
        return (value + shadowLift - highlightRollOff).coerceIn(0f, 1f)
    }

    private fun toByte(value: Float): Int =
        (value * 255f + 0.5f).toInt().coerceIn(0, 255)
}
