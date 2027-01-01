package com.ultracam.raw

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.ultracam.Microphones
import java.nio.ShortBuffer

/** Android's [source] gives the microphone at the top as channel 0 and the one at the bottom as 1. [left] and [right] are what the clip gets of them. */
data class Microphone(val source: Int, val left: Int, val right: Int)

/** [deviceRotation] is clockwise. On its side the phone has one microphone left and one right, but which is where depends on how it was turned. */
internal fun microphone(layout: Microphones, deviceRotation: Int, front: Boolean): Microphone {
    val source = if (layout == Microphones.RAW) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.CAMCORDER
    val topIsRight = deviceRotation == if (front) 270 else 90 // the front lens looks the other way
    return when (layout) {
        Microphones.TOP -> Microphone(source, 0, 0)
        Microphones.BOTTOM -> Microphone(source, 1, 1)
        else -> if (topIsRight) Microphone(source, 1, 0) else Microphone(source, 0, 1)
    }
}

/** Already running. Throws when the microphone can't be used. */
@SuppressLint("MissingPermission") // Without the permission build() throws.
internal fun Microphone.open(bufferBytes: Int): AudioRecord {
    val record = AudioRecord.Builder()
        .setAudioSource(source)
        .setAudioFormat(
            AudioFormat.Builder().setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
        )
        .setBufferSizeInBytes(bufferBytes)
        .build()
    try {
        record.startRecording()
        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "The microphone is in use" }
    } catch (e: RuntimeException) {
        record.release()
        throw e
    }
    return record
}

/** Puts the first [count] samples of [sound] where they belong in the clip. */
internal fun Microphone.place(sound: ShortBuffer, count: Int) {
    if (left == 0 && right == 1) return
    for (i in 0 until count - 1 step 2) {
        val top = sound[i]
        val bottom = sound[i + 1]
        sound.put(i, if (left == 0) top else bottom).put(i + 1, if (right == 0) top else bottom)
    }
}
