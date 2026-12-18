package app.scribe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.io.File
import kotlin.concurrent.thread

/**
 * Records in a foreground service, so recording continues with the screen
 * off and another app in front.
 *
 * Every tenth of a second of audio is encoded and appended to the
 * recording's own file as it arrives, in a format that stays playable up to
 * the last frame written. The recording is in the list from its first
 * second. When it stops, it goes straight into the transcription queue; if
 * the app is closed, killed or crashes instead, the next start finds the
 * file, finishes it off at its last complete frame and transcribes that.
 * Nothing depends on the screen being open, and nothing waits on the page.
 *
 * The page may also ask for a live preview: short pieces, cut at pauses,
 * that it transcribes as you speak. Those are only a preview — the
 * recording itself is the file.
 */
class RecordingService : Service() {

    private val vad = Vad()
    @Volatile private var running = false
    private var worker: Thread? = null
    @Volatile private var job: Job? = null
    private var startedAt = 0L
    private val main by lazy { Handler(Looper.getMainLooper()) }

    data class Segment(val index: Int, val startMs: Long, val endMs: Long, val file: File)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopCapture(byUser = true); stopSelf(); return START_NOT_STICKY }
            ACTION_START -> startCapture(intent.getStringExtra(EXTRA_TITLE) ?: "", intent.getStringExtra(EXTRA_SESSION) ?: "", false)
            null -> {
                // Android restarted the service after killing the app while it
                // was recording. The part recorded so far has been recovered by
                // now; carry on recording into a new one, if this was recent.
                val p = prefs()
                val recent = System.currentTimeMillis() - p.getLong("beat", 0) < 5 * 60_000L
                if (p.getBoolean("active", false) && recent) {
                    Diag.log("service", "restarted while recording; continuing")
                    startCapture(p.getString("title", "") ?: "", p.getString("session", "") ?: "", true)
                } else {
                    p.edit().putBoolean("active", false).apply()
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
            else -> startCapture("", "", false)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopCapture(byUser = true)
        super.onDestroy()
    }

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun goForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun startCapture(title: String, session: String, continued: Boolean) {
        if (running) {
            // Started again while recording (a double tap): Android still
            // expects the foreground notification after every start.
            runCatching { goForeground() }
            return
        }
        Diag.log("service", "startCapture")
        // Loads the queue, and with it finishes off any recording a crash cut short.
        Queue.init(this)
        startedAt = System.currentTimeMillis()
        try {
            goForeground()
        } catch (e: Exception) {
            // Android 14 does not let a microphone service start from the
            // background, so a restart after a kill can be refused.
            Diag.log("service", "foreground refused: ${e.message}")
            prefs().edit().putBoolean("active", false).apply()
            notifyError("Recording could not continue after Scribe was closed. What was recorded is saved and being transcribed.")
            stopSelf()
            return
        }
        val name = if (continued && title.isNotEmpty()) "$title (continued)" else title
        val j = Library.beginRecording(this, name, session)
        job = j
        prefs().edit()
            .putBoolean("active", true).putString("title", title).putString("session", session)
            .putLong("beat", System.currentTimeMillis())
            .apply()
        running = true
        instance = this
        File(cacheDir, "preview").deleteRecursively()
        worker = thread(name = "scribe-capture", isDaemon = true) { captureLoop(j) }
        stateListener?.invoke(true)
    }

    private fun stopCapture(byUser: Boolean) {
        if (running) Diag.log("service", "stopCapture")
        running = false
        // The worker finishes the file and hands it to the queue on its way out.
        worker?.join(10_000)
        worker = null
        if (byUser) prefs().edit().putBoolean("active", false).apply()
        if (instance === this) instance = null
        job = null
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        }
        stateListener?.invoke(false)
    }

    /** Ends the service from the capture thread, after an error. */
    private fun endFromWorker() {
        main.post {
            if (!running) return@post
            running = false
            prefs().edit().putBoolean("active", false).apply()
            if (instance === this) instance = null
            job = null
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
                else @Suppress("DEPRECATION") stopForeground(true)
            }
            stateListener?.invoke(false)
            stopSelf()
        }
    }

    private fun openRecorder(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return null
        // MIC first: VOICE_RECOGNITION is tuned for short commands and on some
        // phones applies processing that leaves long-form speech very quiet.
        val sources = intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.DEFAULT,
        )
        for (source in sources) {
            val candidate = try {
                AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 4, SAMPLE_RATE),  // ~1s of slack against scheduling hiccups
                )
            } catch (t: Throwable) { null }
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) return candidate
            candidate?.release()
        }
        return null
    }

    private fun captureLoop(job: Job) {
        val recorder = openRecorder()
        if (recorder == null) {
            Diag.log("capture", "no audio source would open")
            notifyError("The microphone could not be opened on this phone.")
            Library.finishRecording(this, job, 0)
            endFromWorker()
            return
        }
        val writer = try {
            AdtsAacWriter(Queue.store.source(job), SAMPLE_RATE, AdtsAacWriter.BIT_RATE)
        } catch (t: Throwable) {
            Diag.log("capture", "encoder: ${t.message}")
            notifyError("This phone's audio encoder would not start: ${t.message}")
            recorder.release()
            Library.finishRecording(this, job, 0)
            endFromWorker()
            return
        }
        Diag.audioSource = when (recorder.audioSource) {
            MediaRecorder.AudioSource.MIC -> "MIC"
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
            else -> "DEFAULT"
        }
        Diag.log("capture", "started on ${Diag.audioSource} into ${job.name}")

        val block = ShortArray(SAMPLE_RATE / 10)             // 100 ms per read
        // Live preview only: pieces cut at pauses.
        val segment = ShortArray(SAMPLE_RATE * MAX_SEG_SEC)
        var segLen = 0
        var index = 0
        var totalSamples = 0L
        var segStartMs = 0L
        var silenceMs = 0
        var sawSpeech = false
        var levelTick = 0
        var lastProgress = System.currentTimeMillis()
        var failed = false

        recorder.startRecording()
        vad.resetPeak()

        try {
            while (running) {
                val read = recorder.read(block, 0, block.size)
                if (read <= 0) continue
                writer.write(block, read)
                totalSamples += read

                val level = vad.push(block, read)
                levelTick += 1
                if (levelTick % 2 == 0) {
                    Diag.levelSamples++
                    Diag.lastLevel = level
                    levelListener?.invoke(level, vad.speaking)
                }

                val now = System.currentTimeMillis()
                if (now - lastProgress >= PROGRESS_MS) {
                    lastProgress = now
                    Library.recordingProgress(job, writer.durationMs, writer.bytes)
                    prefs().edit().putLong("beat", now).apply()
                }

                // The preview is only made while someone is looking at it.
                val preview = Queue.livePreview && listener != null
                if (!preview) { segLen = 0; segStartMs = totalSamples * 1000 / SAMPLE_RATE; sawSpeech = false; continue }
                if (segLen + read <= segment.size) {
                    System.arraycopy(block, 0, segment, segLen, read)
                    segLen += read
                }
                val blockMs = read * 1000 / SAMPLE_RATE
                if (vad.speaking) { sawSpeech = true; silenceMs = 0 } else silenceMs += blockMs
                val nowMs = totalSamples * 1000 / SAMPLE_RATE
                val durMs = nowMs - segStartMs
                val atPause = sawSpeech && durMs >= MIN_SEG_MS && silenceMs >= SILENCE_HOLD_MS
                val atCap = durMs >= MAX_SEG_SEC * 1000
                if (atPause || atCap) {
                    if (atPause || vad.peak > Vad.AUDIBLE) emit(job, index++, segStartMs, nowMs, segment, segLen)
                    segLen = 0; segStartMs = nowMs; silenceMs = 0; sawSpeech = false
                    vad.resetPeak()
                }
            }
            if (segLen > 0 && sawSpeech && Queue.livePreview && listener != null) {
                emit(job, index, segStartMs, totalSamples * 1000 / SAMPLE_RATE, segment, segLen)
            }
        } catch (t: Throwable) {
            failed = true
            Diag.log("capture", "stopped: ${t.message}")
            notifyError("Recording stopped: ${t.message}. What was recorded is saved and will be transcribed.")
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            runCatching { writer.close() }
            Library.finishRecording(this, job, writer.durationMs)
            prefs().edit().putLong("beat", 0).apply()
        }
        if (failed) endFromWorker()
    }

    private fun emit(job: Job, index: Int, startMs: Long, endMs: Long, pcm: ShortArray, length: Int) {
        val dir = File(cacheDir, "preview").apply { mkdirs() }
        val file = File(dir, "${job.id.take(8)}-%05d.m4a".format(index))
        if (!AacEncoder.encode(pcm, length, SAMPLE_RATE, file)) {
            file.delete()
            return
        }
        Diag.segmentsEmitted++
        val l = listener
        if (l == null) { file.delete(); return }
        l(Segment(index, startMs, endMs, file))
    }

    private fun notifyError(message: String) {
        Diag.log("error", message)
        errorListener?.invoke(message)
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Recording", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while Scribe is recording"
                    setShowBadge(false)
                },
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        @Suppress("DEPRECATION")
        return builder
            .setContentTitle("Scribe is recording")
            .setContentText("Saved as it records. Tap to open.")
            .setSmallIcon(android.R.drawable.presence_audio_online)
            .setOngoing(true)
            .setUsesChronometer(true)
            .setWhen(startedAt)
            .setShowWhen(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    companion object {
        const val ACTION_START = "app.scribe.START"
        const val ACTION_STOP = "app.scribe.STOP"
        const val EXTRA_TITLE = "title"
        const val EXTRA_SESSION = "session"
        private const val PREFS = "scribe-recording"
        private const val CHANNEL = "scribe-recording"
        private const val NOTIFICATION_ID = 1
        const val SAMPLE_RATE = 16_000
        private const val MIN_SEG_MS = 4_000
        private const val MAX_SEG_SEC = 12
        private const val SILENCE_HOLD_MS = 550
        private const val PROGRESS_MS = 5_000L

        @Volatile private var instance: RecordingService? = null

        /** Live preview pieces, called on the capture thread. Only while the page is listening. */
        @Volatile var listener: ((Segment) -> Unit)? = null
        @Volatile var errorListener: ((String) -> Unit)? = null
        /** Recording started (true) or stopped (false), however it happened. */
        @Volatile var stateListener: ((Boolean) -> Unit)? = null

        /** Current loudness, for the meter. Set only while the app is on screen. */
        @Volatile var levelListener: ((Float, Boolean) -> Unit)? = null

        val isRunning: Boolean get() = instance?.running == true

        /** The recording being made, for the list to mark. */
        val currentJobId: String? get() = instance?.takeIf { it.running }?.job?.id

        fun start(context: Context, title: String = "", session: String = "") {
            val intent = Intent(context, RecordingService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_TITLE, title).putExtra(EXTRA_SESSION, session)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, RecordingService::class.java).setAction(ACTION_STOP))
        }
    }
}
