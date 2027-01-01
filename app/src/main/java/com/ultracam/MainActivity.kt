package com.ultracam

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ultracam.camera.CameraEngine
import com.ultracam.camera.isMovie
import com.ultracam.raw.ClipFolder
import com.ultracam.ui.Body
import com.ultracam.ui.CameraScreen
import com.ultracam.ui.Faint
import com.ultracam.ui.GLASS
import com.ultracam.ui.PlateButton
import com.ultracam.ui.Type
import com.ultracam.ui.UltraCamTheme
import com.ultracam.ui.glass.GlassScreen
import com.ultracam.ui.rememberPhoneRotation
import com.ultracam.ui.toggleRecording
import java.io.File
import kotlin.math.roundToInt

class CameraViewModel(app: Application) : AndroidViewModel(app) {
    var controller by mutableStateOf(CameraEngine(app))
        private set

    fun restart() {
        onCleared()
        controller = CameraEngine(getApplication())
    }

    override fun onCleared() {
        controller.close()
    }
}

class MainActivity : ComponentActivity() {
    private val permissions = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
    private var granted by mutableStateOf(false)
    private var blocked by mutableStateOf(false)
    private var rotation = 0

    /** Created on first use, which is after the permissions are granted. */
    private val camera: CameraViewModel by viewModels()

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = hasPermissions()
        // Android stops asking after a second refusal; from then on only the settings page helps.
        blocked = permissions.any { !isGranted(it) && !shouldShowRequestPermissionRationale(it) }
    }

    private val askFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { folder ->
        folder?.let { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        useFastScreen()
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            if (granted) {
                val held = rememberPhoneRotation()
                SideEffect { rotation = held }
                val play = { startActivity(Intent(this, GalleryActivity::class.java)) }
                if (GLASS) GlassScreen(camera.controller, held, camera::restart, onPlay = play)
                else CameraScreen(camera.controller, held, camera::restart, onPlay = play)
                val state by camera.controller.state.collectAsStateWithLifecycle()
                val codec = state.settings?.codec
                LaunchedEffect(codec) { if (codec?.isMovie == false && !ClipFolder.approved(this@MainActivity)) approveFolder() }
            } else {
                PermissionScreen(blocked, { askPermissions.launch(permissions) }, ::openSettings)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        granted = hasPermissions()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    /** Android takes the camera away in the background, so finish the clip while there is still time. */
    override fun onStop() {
        if (granted && camera.controller.state.value.phase == Phase.RECORDING) camera.controller.stopRecording()
        super.onStop()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!granted || !isVolume(keyCode)) return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0) camera.controller.toggleRecording(rotation)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        granted && isVolume(keyCode) || super.onKeyUp(keyCode, event)

    private fun isVolume(keyCode: Int) = keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN

    private fun isGranted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun hasPermissions() = permissions.all(::isGranted)

    private fun approveFolder() {
        File(Environment.getExternalStorageDirectory(), ClipFolder.PATH).mkdirs()
        Toast.makeText(this, R.string.folder_why, Toast.LENGTH_LONG).show()
        askFolder.launch(ClipFolder.place)
    }

    private fun openSettings() =
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
}

/** Android keeps an app that doesn't ask for more at 60 Hz. With 144 pictures of 24, 30 or 60 fps would stay for unequal times, with 120 they don't. */
internal fun Activity.useFastScreen() {
    val screen = display ?: return
    val fast = screen.supportedModes.filter { it.physicalWidth == screen.mode.physicalWidth && it.refreshRate.roundToInt() % 60 == 0 }.maxByOrNull { it.refreshRate } ?: return
    window.attributes = window.attributes.apply { preferredDisplayModeId = fast.modeId }
}

internal fun Activity.hideSystemBars() = WindowCompat.getInsetsController(window, window.decorView).run {
    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    hide(WindowInsetsCompat.Type.systemBars())
}

@Composable
private fun PermissionScreen(blocked: Boolean, onAllow: () -> Unit, onSettings: () -> Unit) = UltraCamTheme {
    Column(
        Modifier
            .fillMaxSize()
            .background(Body)
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState(), reverseScrolling = true)
            .padding(24.dp),
        Arrangement.spacedBy(20.dp, Alignment.Bottom),
    ) {
        Text(stringResource(R.string.permission_title), Modifier.padding(bottom = 12.dp), style = Type.readout)
        Reason(stringResource(R.string.permission_camera), stringResource(R.string.permission_camera_why))
        Reason(stringResource(R.string.permission_microphone), stringResource(R.string.permission_microphone_why))
        if (blocked) Text(stringResource(R.string.permission_denied))
        PlateButton(
            stringResource(if (blocked) R.string.permission_settings else R.string.permission_allow),
            if (blocked) onSettings else onAllow,
            Modifier.fillMaxWidth().padding(top = 12.dp),
        )
    }
}

@Composable
private fun Reason(name: String, why: String) = Column(Modifier.semantics(mergeDescendants = true) {}) {
    Text(name, style = Type.value)
    Text(why, color = Faint)
}
