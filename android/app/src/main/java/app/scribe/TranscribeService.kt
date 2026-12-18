package app.scribe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/**
 * Keeps the file queue running with the screen off and the app closed.
 *
 * A foreground service with a progress notification is what Android requires
 * for long work the user asked for; without one the process is fair game as
 * soon as the app leaves the screen. The partial wake lock keeps the CPU
 * awake between uploads — a foreground service alone does not.
 *
 * The service holds no state of its own. Everything is in the queue's files,
 * so if Android stops it anyway, reopening the app carries on from the last
 * saved piece.
 */
class TranscribeService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var lastPaint = 0L
    private var paintQueued = false
    /** Files finished since this run started, for the "all done" notice. */
    private var finishedThisRun = 0
    private var failedThisRun = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Queue.init(this)
        channels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = progressNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFY_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFY_PROGRESS, n)
            }
        } catch (e: Exception) {
            // Android refused to let us run in the foreground right now (for
            // example, started from the background). The queue still runs
            // while the app is open, and resumes from disk next time.
            Diag.log("queue", "foreground refused: ${e.message}")
        }
        acquireWake()
        Queue.serviceListener = listener
        Queue.runner.start()
        return START_STICKY
    }

    private val listener = object : JobRunner.Listener {
        override fun onChange() = repaint()

        override fun onFinished(job: Job) {
            if (job.status == Status.DONE) finishedThisRun++ else if (job.status == Status.FAILED) failedThisRun++
            if (Queue.notifyReady && job.status == Status.DONE) {
                notifyDone(job.id.hashCode(), "Ready: ${job.displayTitle()}", "Transcribed. Tap to open it.", job.id)
            }
            repaint()
        }

        override fun onIdle() {
            main.post {
                // With one notification per recording, the summary is only
                // needed to say that something failed.
                val summary = if (Queue.notifyReady) failedThisRun > 0 else finishedThisRun + failedThisRun > 0
                if (Queue.notifyBatch && summary) {
                    val text = if (failedThisRun == 0) "Tap to open your transcripts"
                               else "$failedThisRun could not be finished — tap to see why"
                    val title = if (finishedThisRun == 1 && failedThisRun == 0) "Your transcription is ready"
                                else "$finishedThisRun transcription${if (finishedThisRun == 1) "" else "s"} finished"
                    notifyDone(NOTIFY_BATCH, title, text, null)
                }
                finishedThisRun = 0
                failedThisRun = 0
                // A file may have been shared in the meantime and restarted the queue.
                if (!Queue.runner.isRunning) stopSelf()
            }
        }
    }

    /** Notification updates are throttled: Android drops ones sent too quickly anyway. */
    private fun repaint() {
        main.post {
            val now = System.currentTimeMillis()
            if (now - lastPaint < 1000) {
                if (!paintQueued) {
                    paintQueued = true
                    main.postDelayed({ paintQueued = false; repaint() }, 1000)
                }
                return@post
            }
            lastPaint = now
            runCatching {
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(NOTIFY_PROGRESS, progressNotification())
            }
        }
    }

    private fun progressNotification(): Notification {
        val jobs = Queue.store.all().filter { !Status.finished(it.status) && it.status != Status.RECORDING }
        val active = jobs.firstOrNull { it.status == Status.PROCESSING } ?: jobs.firstOrNull()
        val total = jobs.sumOf { it.chunks.size }
        val done = jobs.sumOf { it.chunksDone() }
        val title = when {
            jobs.isEmpty() -> "Naming your recordings"
            jobs.size == 1 -> "Transcribing ${active?.name ?: ""}"
            else -> "Transcribing ${jobs.size} files"
        }
        val text = when {
            active == null -> "Finishing up…"
            active.note.isNotEmpty() -> active.note
            active.chunks.isNotEmpty() -> "${active.name} — part ${active.chunksDone() + 1} of ${active.chunks.size}" +
                if (!active.prepared) "+" else ""
            else -> active.name
        }
        return builder(CHANNEL_PROGRESS)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(maxOf(total, 1), done, total == 0)
            .setContentIntent(openApp(null, 0))
            .build()
    }

    private fun notifyDone(id: Int, title: String, text: String, jobId: String?) {
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(
                id,
                builder(CHANNEL_DONE)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                    .setAutoCancel(true)
                    .setContentIntent(openApp(jobId, id))
                    .build(),
            )
        }
    }

    private fun openApp(jobId: String?, request: Int): PendingIntent {
        val i = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setAction(ACTION_OPEN)
        if (jobId != null) i.putExtra(EXTRA_JOB, jobId)
        return PendingIntent.getActivity(this, request, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun builder(channel: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, channel)
        else @Suppress("DEPRECATION") Notification.Builder(this)

    private fun channels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val m = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        m.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, "Transcription progress", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while files are being transcribed"
                setShowBadge(false)
            },
        )
        m.createNotificationChannel(
            NotificationChannel(CHANNEL_DONE, "Finished transcriptions", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "When a file, or a whole batch, has been transcribed"
            },
        )
    }

    private fun acquireWake() {
        if (wake?.isHeld == true) return
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "scribe:queue").apply {
                setReferenceCounted(false)
                // Long, but bounded: a stuck run cannot hold the phone awake forever.
                acquire(6 * 60 * 60 * 1000L)
            }
    }

    /** Android 15 caps data-sync services at six hours a day. Stop cleanly; the queue resumes on next open. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Diag.log("queue", "foreground time limit reached")
        Queue.runner.stop()
        stopSelf()
    }

    override fun onDestroy() {
        if (Queue.serviceListener === listener) Queue.serviceListener = null
        if (Queue.runner.isRunning && Queue.pageListener == null) Queue.runner.stop()
        runCatching { wake?.release() }
        wake = null
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_OPEN = "app.scribe.OPEN_QUEUE"
        const val EXTRA_JOB = "job"
        private const val CHANNEL_PROGRESS = "scribe-queue"
        private const val CHANNEL_DONE = "scribe-done"
        private const val NOTIFY_PROGRESS = 2
        private const val NOTIFY_BATCH = 3
        private const val NOTIFY_NEW = 4
        private const val NOTIFY_RECOVERED = 5

        /** @return false when Android refused to let the service start from here. */
        fun start(context: Context): Boolean {
            val intent = Intent(context, TranscribeService::class.java)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
                else context.startService(intent)
                true
            } catch (e: Exception) {
                // Not allowed from where we are; run without the service for now.
                Diag.log("queue", "service start refused: ${e.message}")
                Queue.init(context)
                Queue.runner.start()
                false
            }
        }

        /** A recording cut off by the app closing was saved after all, and is being transcribed. */
        fun notifyRecovered(context: Context, count: Int, durationMs: Long) {
            val m = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                m.createNotificationChannel(
                    NotificationChannel(CHANNEL_DONE, "Finished transcriptions", NotificationManager.IMPORTANCE_DEFAULT),
                )
            }
            val open = PendingIntent.getActivity(
                context, NOTIFY_RECOVERED,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(context, CHANNEL_DONE)
                    else @Suppress("DEPRECATION") Notification.Builder(context)
            val min = (durationMs / 60_000).coerceAtLeast(if (durationMs > 0) 1 else 0)
            runCatching {
                m.notify(
                    NOTIFY_RECOVERED,
                    b.setContentTitle(if (count == 1) "Recording recovered" else "$count recordings recovered")
                        .setContentText("Scribe closed while recording. ${if (min > 0) "$min min" else "What was recorded"} kept and being transcribed.")
                        .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                        .setAutoCancel(true)
                        .setContentIntent(open)
                        .build(),
                )
            }
        }

        /**
         * New recordings were found while Scribe was closed and Android would
         * not let it start working in the background: offer a one-tap start.
         */
        fun notifyNewRecordings(context: Context, count: Int) {
            val m = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                m.createNotificationChannel(
                    NotificationChannel(CHANNEL_DONE, "Finished transcriptions", NotificationManager.IMPORTANCE_DEFAULT),
                )
            }
            val open = PendingIntent.getActivity(
                context, NOTIFY_NEW,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(context, CHANNEL_DONE)
                    else @Suppress("DEPRECATION") Notification.Builder(context)
            runCatching {
                m.notify(
                    NOTIFY_NEW,
                    b.setContentTitle(if (count == 1) "New recording found" else "$count new recordings found")
                        .setContentText("Tap to transcribe and name ${if (count == 1) "it" else "them"}")
                        .setSmallIcon(android.R.drawable.stat_sys_upload)
                        .setAutoCancel(true)
                        .setContentIntent(open)
                        .build(),
                )
            }
        }
    }
}
