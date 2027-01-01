package com.ultracam

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ultracam.ui.GalleryScreen

/**
 * Everything in the clip folder, to play, share, export and delete. An activity of its own, so that the camera lets go of the
 * chip's video hardware, and so that the picture turns with the phone.
 */
class GalleryActivity : ComponentActivity() {
    private var queue by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        useFastScreen()
        enableEdgeToEdge()
        queue = intent.getBooleanExtra(QUEUE, false)
        setContent { GalleryScreen(queue, { queue = it }, onClose = ::finish) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(QUEUE, false)) queue = true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    companion object {
        /** An extra that opens the exports right away, for their notification. */
        const val QUEUE = "queue"
    }
}
