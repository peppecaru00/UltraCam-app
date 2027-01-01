package com.ultracam.camera

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.util.UnstableApi
import kotlin.math.pow

// How a log picture looks on an ordinary screen, in the viewfinder, the player and H.264 clips.
// Our own look, not OPPO's: middle grey at 42 %, white at 79 %, and everything brighter rolls off smoothly.

internal const val CONTRAST = 1.3
internal const val SHOULDER = 0.8

/** Code value on a Rec.709 screen for [light], where 1 is a perfectly white surface. */
internal fun rec709(light: Double) = (roll(light.coerceIn(0.0, BRIGHTEST)) / roll(BRIGHTEST)).pow(1 / 2.4)

private fun roll(light: Double) = light.pow(CONTRAST).let { it / (it + SHOULDER) }

internal fun lightOfRec709(code: Double) = (code.pow(2.4) * roll(BRIGHTEST)).let { (SHOULDER * it / (1 - it)).pow(1 / CONTRAST) }

/** Whether a clip is O-Log2: 10 bits in BT.2020 without a named curve, because players know none for it. */
@OptIn(UnstableApi::class)
internal fun isOLog2(colors: ColorInfo?) = colors != null && colors.colorSpace == C.COLOR_SPACE_BT2020 &&
    colors.colorTransfer != C.COLOR_TRANSFER_HLG && colors.colorTransfer != C.COLOR_TRANSFER_ST2084
