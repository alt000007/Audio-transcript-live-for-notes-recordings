package app.scribe

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/**
 * The recordings already on the phone, as Android's media library knows them.
 *
 * Reading the library rather than one app's private folder means it works
 * with whichever recorder made them, and new recordings show up here on their
 * own. Recorders keep their files in a folder of their own ("MIUI/
 * sound_recorder", "Recordings", …), so the user picks which folders count.
 */
object RecorderLibrary {

    class Item(
        val id: Long,
        val name: String,
        val size: Long,
        val durationMs: Long,
        val addedMs: Long,
        val modifiedMs: Long,
        val folder: String,
        /** Set for a file found on disk that the media library does not list. */
        private val file: File? = null,
    ) {
        val uri: Uri get() = file?.let { Uri.fromFile(it) } ?: ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)

        /** The time in the file name if it has one, else the earliest file date. */
        val recordedAt: Long
            get() = Naming.dateFromName(name)
                ?: listOf(addedMs, modifiedMs).filter { it > 0 }.minOrNull()
                ?: 0L
    }

    /** Everything audio on the phone, newest first. */
    fun items(context: Context): List<Item> {
        val out = ArrayList<Item>()
        val folderCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.Audio.Media.RELATIVE_PATH
                        else @Suppress("DEPRECATION") MediaStore.Audio.Media.DATA
        val cols = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DATE_MODIFIED,
            folderCol,
        )
        runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols, null, null,
                "${MediaStore.Audio.Media.DATE_ADDED} DESC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val raw = c.getString(6) ?: ""
                    val folder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) raw
                                 else File(raw).parent?.substringAfter("/0/", "")?.plus("/") ?: ""
                    out.add(
                        Item(
                            c.getLong(0), c.getString(1) ?: "recording", c.getLong(2), c.getLong(3),
                            c.getLong(4) * 1000, c.getLong(5) * 1000, folder,
                        ),
                    )
                }
            }
        }.onFailure { Diag.log("library", "query failed: ${it.message}") }
        return out
    }

    /** Where recorders are known to save. Android/data ones are listed so the probe can say they are closed. */
    val CANDIDATES = listOf(
        "MIUI/sound_recorder", "MIUI/sound_recorder/call_rec", "MIUI/sound_recorder/app_rec",
        "Recordings", "Recordings/SoundRecorder", "Recordings/Sound records", "Recorder", "SoundRecorder",
        "Sounds", "Music/Recordings", "Voice Recorder", "Documents/Recordings",
        "Android/data/com.android.soundrecorder/files", "Android/data/com.miui.soundrecorder/files",
    )

    private val AUDIO = setOf("m4a", "mp3", "aac", "amr", "3gp", "wav", "ogg", "opus", "flac")

    private fun root(): File = Environment.getExternalStorageDirectory()

    /**
     * Recordings in the usual recorder folders that the media library does not
     * list — a folder holding a ".nomedia" file is hidden from it. Reading
     * them directly needs "all files access"; without it this finds nothing.
     */
    fun unlistedItems(known: Set<String>): List<Item> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) return emptyList()
        val out = ArrayList<Item>()
        for (rel in CANDIDATES) {
            if (rel.startsWith("Android/")) continue
            val dir = File(root(), rel)
            val files = dir.listFiles() ?: continue
            for (f in files) {
                if (!f.isFile || f.extension.lowercase() !in AUDIO) continue
                val folder = "$rel/"
                if ("$folder${f.name}" in known) continue
                out.add(Item(-(f.absolutePath.hashCode().toLong() and 0x7fffffff) - 1, f.name, f.length(), 0, f.lastModified(), f.lastModified(), folder, f))
            }
        }
        return out
    }

    /**
     * Where the phone's recordings actually are, for the user and for
     * diagnosis: which recorder folders exist, how many recordings each
     * holds, and whether Scribe may read them.
     */
    fun probe(context: Context): JSONObject {
        val listed = items(context)
        val byFolder = listed.groupBy { it.folder.trimEnd('/') }
        val arr = JSONArray()
        for (rel in CANDIDATES) {
            val dir = File(root(), rel)
            val exists = dir.exists()
            val files = runCatching { dir.listFiles() }.getOrNull()
            val audio = files?.count { it.isFile && it.extension.lowercase() in AUDIO } ?: -1
            val inLibrary = byFolder[rel]?.size ?: 0
            if (!exists && inLibrary == 0) continue
            arr.put(
                JSONObject().put("path", rel).put("exists", exists).put("readable", files != null)
                    .put("audio", audio).put("inLibrary", inLibrary)
                    .put("private", rel.startsWith("Android/")),
            )
        }
        val allFiles = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
        // Xiaomi's Recorder keeps everything privately since Android 11; if it
        // is installed, that is where the recordings are, even when Android
        // will not so much as confirm the folder exists.
        val xiaomi = listOf("com.android.soundrecorder", "com.miui.soundrecorder").any { pkg ->
            runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess
        }
        return JSONObject().put("folders", arr).put("allFilesAccess", allFiles).put("libraryTotal", listed.size)
            .put("xiaomiRecorder", xiaomi)
            .put("sdk", Build.VERSION.SDK_INT)
    }

    /** Folders holding audio, the likeliest recorder folders first. */
    fun folders(context: Context): List<Pair<String, List<Item>>> =
        allItems(context).groupBy { it.folder }.toList()
            .sortedWith(compareByDescending<Pair<String, List<Item>>> { looksLikeRecorder(it.first) }.thenByDescending { it.second.size })

    /** The media library's recordings plus any it hides that Scribe can read directly. */
    fun allItems(context: Context): List<Item> {
        val listed = items(context)
        return listed + unlistedItems(listed.map { it.folder + it.name }.toSet())
    }

    fun looksLikeRecorder(folder: String): Boolean {
        val f = Naming.fold(folder)
        return listOf("record", "registr", "recorder", "voice", "memo", "dictaphone", "audio note").any { it in f }
    }

    /**
     * Renames a recording in the phone's library — which renames the file
     * itself. Only works with permission: "all files access", or a grant
     * from the system's "allow Scribe to modify these files?" dialog.
     */
    fun rename(context: Context, uri: Uri, newName: String): Boolean = try {
        if (uri.scheme == "file") {
            // A file the media library does not list: rename it on disk.
            val f = File(uri.path ?: "")
            val to = File(f.parentFile, newName)
            f.renameTo(to).also { ok ->
                if (ok) MediaScannerConnection.scanFile(context, arrayOf(f.absolutePath, to.absolutePath), null, null)
            }
        } else {
            val v = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, newName) }
            context.contentResolver.update(uri, v, null, null) > 0
        }
    } catch (e: Exception) {
        Diag.log("rename", "${e.javaClass.simpleName}: ${e.message}")
        false
    }

    /** The name the library has for it right now, or null if it is gone. */
    fun currentName(context: Context, uri: Uri): String? = runCatching {
        if (uri.scheme == "file") return@runCatching File(uri.path ?: "").takeIf { it.exists() }?.name
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()
}

/**
 * Wakes when the media library changes — a new recording saved — even with
 * Scribe closed, and adds it to the queue.
 *
 * Android may not let an app in the background start its transcription
 * service; then a notification offers to start it with one tap instead, so a
 * new recording is never silently left untranscribed.
 */
class LibraryWatchJob : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        thread(name = "scribe-library-watch", isDaemon = true) {
            try {
                Queue.init(this)
                val added = Queue.syncLibrary(this)
                if (added > 0 && !TranscribeService.start(this)) TranscribeService.notifyNewRecordings(this, added)
            } catch (e: Throwable) {
                Diag.log("library", "watch failed: ${e.message}")
            } finally {
                jobFinished(params, false)
                // Content-change jobs fire once; set the next one up.
                schedule(this)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true

    companion object {
        private const val JOB_ID = 4711

        fun schedule(context: Context) {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, LibraryWatchJob::class.java))
                .addTriggerContentUri(
                    JobInfo.TriggerContentUri(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS),
                )
                // A recorder writes a file in several steps; wait for it to settle.
                .setTriggerContentUpdateDelay(15_000)
                .setTriggerContentMaxDelay(120_000)
                .build()
            runCatching { js.schedule(job) }.onFailure { Diag.log("library", "could not schedule watch: ${it.message}") }
        }

        fun cancel(context: Context) {
            runCatching { (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).cancel(JOB_ID) }
        }
    }
}
