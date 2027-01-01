package com.ultracam.camera

import com.ultracam.Curve
import com.ultracam.LOOK_NONE
import kotlin.math.ln
import kotlin.math.pow

// O-Log2 as OPPO's white paper of 2026-04-17 defines it. The colours are BT.2020, which the camera already delivers.

/** Light the curve ends at, where 1 is a perfectly white surface. */
internal const val BRIGHTEST = 12.0

/** The camera uses 256 points and ignores the rest, although it says it takes 512. */
private const val POINTS = 256

/**
 * O-Log2 leaves highlights room above white, so its pictures get less light than usual and a light meter has to be set
 * to a higher ISO than the sensor's own. This is how many times higher, where the phone doesn't say it.
 */
internal const val LOG_ISO = 4

/**
 * The light that fills the sensor at an ISO it calls its own. Measured against the phone's own camera app at the same
 * exposure, on three lenses. A picture that is exposed darker and made brighter afterwards holds that much more.
 */
internal const val SENSOR_WHITE = 1.95

internal fun oLog2(light: Double) = when {
    // The paper's two halves miss each other by 4 codes, so the upper one starts where the lower one ended.
    light >= 0.006 -> (0.08550479 * ln(light + 0.00964052) / ln(2.0) + 0.69336945).coerceAtLeast(0.18418888)
    light >= -0.05641088 -> 47.28711236 * (light + 0.05641088).pow(2)
    else -> 0.0
}

/** Pairs of sensor value and code value, both 0..1, closest together in the shadows where the curves bend most. */
internal fun toneCurve(white: Double, code: (light: Double) -> Double) = FloatArray(POINTS * 2) { i ->
    val sensor = (i / 2 / (POINTS - 1.0)).pow(3)
    (if (i % 2 == 0) sensor else code(sensor * white).coerceAtMost(1.0)).toFloat()
}

/**
 * The most light the viewfinder's picture may span. Before the camera applies the curve it squeezes what is dark so hard that it falls
 * apart into coloured blocks. The more a [look] lifts the shadows, the less that may be (measured on the CPH2841). In Rec.709 what is
 * lost above lies between 96 % and white.
 */
internal fun viewPeak(curve: Curve, look: String) = SENSOR_WHITE * if (curve == Curve.REC709) 2 else if (look != LOOK_NONE) 4 else 8

/** How much brighter the camera has to make the viewfinder's picture before its curve, in percent, when the sensor's brightest value stands for [peak] and only [wanted] may be left. RAW pictures don't change. */
internal fun viewBoost(peak: Double, wanted: Double, most: Int) = (peak / wanted * 100).toInt().coerceIn(100, most)
