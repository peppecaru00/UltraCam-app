package com.ultracam.camera

import com.ultracam.Curve
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

// Every curve counts light the same way: 1 is a perfectly white surface, 0.18 is middle grey.

/** From light to a code value, 0..1, as the curve's maker defines it. */
internal fun Curve.code(light: Double): Double = when (this) {
    Curve.OLOG2 -> oLog2(light)
    Curve.LOGC3 -> logC3(light)
    Curve.REC709 -> rec709(light)
}.coerceIn(0.0, 1.0)

/**
 * What we record. O-Log2 ends six stops above grey, but with two gains the sensor sees up to three more. They bend into
 * the last half stop, so that a lamp keeps its shape instead of being cut off.
 */
internal fun Curve.record(light: Double) = code(if (this == Curve.OLOG2 && light > BENDS_AT) BRIGHTEST - (BRIGHTEST - BENDS_AT) * exp((BENDS_AT - light) / (BRIGHTEST - BENDS_AT)) else light)

private const val BENDS_AT = 8.0

/** From a code value to light. */
internal fun Curve.light(code: Double): Double = when (this) {
    Curve.OLOG2 -> if (code >= 0.18418888) 2.0.pow((code - 0.69336945) / 0.08550479) - 0.00964052 else sqrt(code / 47.28711236) - 0.05641088
    Curve.LOGC3 -> if (code > E * CUT + F) (10.0.pow((code - D) / C) - B) / A else (code - F) / E
    Curve.REC709 -> lightOfRec709(code)
}

// ARRI LogC3 for exposure index 800, from ARRI's "ALEXA LogC Curve - Usage in VFX" (2017).
private const val CUT = 0.010591
private const val A = 5.555556
private const val B = 0.052272
private const val C = 0.247190
private const val D = 0.385537
private const val E = 5.367655
private const val F = 0.092809

private fun logC3(light: Double) = if (light > CUT) C * log10(A * light + B) + D else E * light + F
