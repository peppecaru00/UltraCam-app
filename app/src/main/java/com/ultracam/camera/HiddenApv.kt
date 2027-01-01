package com.ultracam.camera

import android.content.Context
import android.media.MediaCodec
import android.os.Build
import android.util.Log
import android.util.Range

/**
 * The chip's own APV encoder and decoder: 10-bit 4:2:2 at up to 4K120. This phone has them but took them off Android's
 * codec list. shortcut: only the phone that was tested, add others after checking there that both open.
 */
internal object HiddenApv {
    private const val TAG = "HiddenApv"
    private const val HIDDEN = "c2.qti.apv."
    private const val LISTED = "c2.android.apv."
    private const val ENCODER = "${HIDDEN}encoder"
    private const val DECODER = "${HIDDEN}decoder"
    private const val TRYING = "trying"

    private var checked = false
    private var found: Encoder? = null

    @Synchronized
    fun encoder(context: Context): Encoder? {
        if (!checked && Build.MODEL == "CPH2841") found = find(context)
        checked = true
        return found
    }

    /** The decoder's name, or null. */
    fun decoder(context: Context): String? = DECODER.takeIf { encoder(context) != null }

    /** A system update could make this crash. The note left behind then keeps it from happening at every start. */
    private fun find(context: Context): Encoder? {
        val notes = context.getSharedPreferences("hidden_apv", Context.MODE_PRIVATE)
        if (notes.getString(TRYING, null) == Build.FINGERPRINT) return null
        notes.edit().putString(TRYING, Build.FINGERPRINT).commit()
        val encoder = runCatching {
            System.loadLibrary("ultracam")
            install(HIDDEN, LISTED)?.let { error(it) }
            for (name in listOf(ENCODER, DECODER)) MediaCodec.createByCodecName(name).release()
            // Both limits come from the phone's own settings file for this encoder; the bitrate has to fit an Int.
            Encoder(ENCODER, Range(1, 2_000_000_000)) { size, fps -> size.width <= 4096 && fps <= 60 }
        }.onFailure { Log.w(TAG, "not available", it) }.getOrNull()
        notes.edit().remove(TRYING).commit()
        return encoder
    }

    /** Returns what stopped it, or null. */
    private external fun install(hidden: String, listed: String): String?
}
