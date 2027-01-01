package com.ultracam.clips

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.ultracam.Codec
import com.ultracam.FrameSize
import com.ultracam.GalleryActivity
import com.ultracam.R
import com.ultracam.camera.bytesPerSecond
import com.ultracam.ui.lutsOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.math.roundToInt

private const val TAG = "ExportQueue"
private const val HELD_MS = 200L

/** The time left is shown after this long; earlier it jumps around. */
private const val GUESS_AFTER_MS = 2_000L

/** Holds the application's context, which is there as long as this. */
@SuppressLint("StaticFieldLeak")
private var shared: ExportQueue? = null

@Synchronized
fun exportsOf(context: Context): Exports = queueOf(context)

private fun queueOf(context: Context) = shared ?: ExportQueue(context.applicationContext).also { shared = it }

/** Set while a clip is being recorded, which needs everything the phone can do. */
@Volatile internal var exportsHeld = false

/** shortcut: only in memory, so the queue is gone when Android ends the app. Save it if exports take hours. */
internal class ExportQueue(private val context: Context) : Exports {
    private val _tasks = MutableStateFlow(emptyList<ExportTask>())
    override val tasks: StateFlow<List<ExportTask>> = _tasks

    override fun add(clips: List<Clip>, settings: ExportSettings) {
        _tasks.update { tasks ->
            val last = tasks.maxOfOrNull { it.id } ?: 0
            tasks + clips.filter { it.kind != ClipKind.CINEMADNG }.mapIndexed { i, clip -> ExportTask(last + 1 + i, clip, settings) }
        }
        context.startForegroundService(Intent(context, ExportService::class.java))
    }

    override fun cancel(id: Int) = change(id) {
        if (it.phase == ExportPhase.WAITING || it.phase == ExportPhase.RUNNING) it.copy(phase = ExportPhase.CANCELLED, secondsLeft = null) else it
    }

    override fun repeat(id: Int) {
        val task = _tasks.value.find { it.id == id } ?: return
        add(listOf(task.clip), task.settings)
    }

    override fun clearFinished() = _tasks.update { tasks -> tasks.filter { it.phase == ExportPhase.WAITING || it.phase == ExportPhase.RUNNING } }

    private fun change(id: Int, to: (ExportTask) -> ExportTask) = _tasks.update { tasks -> tasks.map { if (it.id == id) to(it) else it } }

    private fun ended(id: Int, phase: ExportPhase, result: String) = change(id) {
        if (it.phase == ExportPhase.RUNNING) it.copy(phase = phase, progress = if (phase == ExportPhase.DONE) 1f else it.progress, secondsLeft = null, result = result) else it
    }

    /** Works through all that wait. [onProgress] hears about the running one. */
    fun work(onProgress: (ExportTask) -> Unit) {
        while (true) {
            val task = _tasks.value.firstOrNull { it.phase == ExportPhase.WAITING } ?: return
            change(task.id) { if (it.phase == ExportPhase.WAITING) it.copy(phase = ExportPhase.RUNNING) else it }
            try {
                ended(task.id, ExportPhase.DONE, export(task, onProgress))
            } catch (e: Throwable) { // also when the memory for the pictures or the native library is missing
                if (find(task.id)?.phase == ExportPhase.CANCELLED) continue
                Log.e(TAG, "${task.clip.name} as ${task.settings}", e)
                ended(task.id, ExportPhase.FAILED, (e as? IOException)?.message ?: "The export stopped because of a problem.")
            }
        }
    }

    /** What is left can't go on, because Android ends the service. */
    fun giveUp() = _tasks.value.forEach { ended(it.id, ExportPhase.FAILED, "Android stopped the export. Start it again with the app open.") }

    private fun find(id: Int) = _tasks.value.find { it.id == id }

    private fun export(task: ExportTask, onProgress: (ExportTask) -> Unit): String {
        val settings = task.settings
        fun film(from: Footage): String {
            checkSpace(settings.codec, from.size, from.fps, from.count)
            return MovieExport(context, from, task.clip, settings, stepsOf(task, from.count, onProgress)).run()
        }
        if (task.clip.kind == ClipKind.MOVIE) return LogFootage(context, task.clip, settings, lutsOf(context)).use(::film)
        return RawSource(context, task.clip).use { source ->
            val frames = framesOf(settings.trimMs, source.reader.frames, source.first.fps)
            if (settings.codec != Codec.RAW) return RawFootage(source, settings, frames, lutsOf(context)).use(::film)
            val total = frames.last - frames.first + 1
            checkSpace(Codec.RAW, FrameSize(source.reader.width, source.reader.height), source.first.fps, total, source.first.bits)
            exportDng(context, source, task.clip, frames, stepsOf(task, total, onProgress))
        }
    }

    /** What is called before each of [total] pictures, with how many are done: tells about it, waits while a clip is recorded, and throws when the export was cancelled. */
    private fun stepsOf(task: ExportTask, total: Int, onProgress: (ExportTask) -> Unit): (Int) -> Unit {
        var sinceMs = SystemClock.elapsedRealtime()
        return { done ->
            val before = SystemClock.elapsedRealtime()
            while (exportsHeld && find(task.id)?.phase == ExportPhase.RUNNING) Thread.sleep(HELD_MS)
            val now = SystemClock.elapsedRealtime()
            sinceMs += now - before
            if (find(task.id)?.phase != ExportPhase.RUNNING) throw IOException("Cancelled")
            val left = if (now - sinceMs > GUESS_AFTER_MS && done > 0) ((now - sinceMs) * (total - done) / done / 1000f).roundToInt() else null
            change(task.id) { it.copy(progress = done / total.toFloat(), secondsLeft = left) }
            find(task.id)?.let(onProgress)
        }
    }

    private fun checkSpace(codec: Codec, size: FrameSize, fps: Int, frames: Int, bits: Int = 10) {
        val needed = bytesPerSecond(codec, size, fps, bits) * frames / fps
        val free = Environment.getExternalStorageDirectory().usableSpace
        if (needed > free) throw IOException("The storage is too full. This export needs about %.1f GB, %.1f GB are free.".format(needed / 1e9, free / 1e9))
    }
}

/** Keeps the app running while exports go on in the background. */
class ExportService : Service() {
    private var worker: Thread? = null
    private var shownPercent = -1
    private val awake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UltraCam:export") }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.exports), NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIFICATION, notification(null), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val before = worker
        worker = thread(name = "export") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            before?.join() // It may have seen the end of the queue just before something was added.
            awake.acquire()
            try {
                queueOf(this).work(::show)
            } finally {
                awake.release()
                stopSelf(startId) // Not when another start has come in since.
            }
        }
        return START_NOT_STICKY
    }

    /** Android allows this six hours a day while the app isn't open. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        queueOf(this).giveUp()
        stopSelf()
    }

    private fun show(task: ExportTask) {
        val percent = (task.progress * 100).toInt()
        if (percent == shownPercent) return
        shownPercent = percent
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(task))
    }

    private fun notification(task: ExportTask?): Notification {
        val percent = task?.let { (it.progress * 100).toInt() } ?: 0
        val list = Intent(this, GalleryActivity::class.java).putExtra(GalleryActivity.QUEUE, true)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_clips)
            .setContentTitle(getString(R.string.exporting, percent))
            .setContentText(task?.clip?.name)
            .setProgress(100, percent, task == null)
            .setContentIntent(PendingIntent.getActivity(this, 0, list, PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val CHANNEL = "exports"
        const val NOTIFICATION = 1
    }
}
