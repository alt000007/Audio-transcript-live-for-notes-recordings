package app.scribe

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.DocumentsContract
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Everything about the library as a whole: recordings made in Scribe, getting
 * them back after the app was killed, analysis, and keeping exports up to
 * date.
 *
 * The transcripts themselves live in the queue's store on disk — the one
 * place that survives the app being closed, killed or its web storage being
 * cleared — so this is also what the page rebuilds its list from, and what
 * every export is written from, with or without the app open.
 */
object Library {
    private const val EXPORT_PREFS = "scribe-export"
    private const val LINK_PREFS = "scribe-link"
    const val SAMPLE_RATE = 16_000

    private lateinit var app: Context
    private val store get() = Queue.store

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
    }

    /* ══════════ recordings made in Scribe ══════════ */

    /**
     * A new recording: a job that exists from the first second, with its
     * audio file growing on disk as it records. It is in the list straight
     * away, marked as recording, and nothing about it depends on the app's
     * screen being alive.
     */
    fun beginRecording(context: Context, title: String, session: String): Job {
        Queue.init(context)
        val now = System.currentTimeMillis()
        val stamp = SimpleDateFormat("dd-MM-yyyy HH.mm", Locale.ROOT).format(Date(now))
        val own = Naming.fileSafe(title)
        val job = Job(UUID.randomUUID().toString(), now).apply {
            name = "${own.ifEmpty { "Scribe $stamp" }}.aac"
            ext = "aac"
            status = Status.RECORDING
            origin = "recording"
            recordedAt = now
            this.session = session.trim()
            // A title typed before recording is kept; naming leaves it alone.
            if (own.isNotEmpty()) { userTitle = own; this.title = own }
        }
        store.add(job)
        Diag.log("record", "started ${job.name}")
        Queue.pageListener?.invoke()
        return job
    }

    /** Saved every few seconds while recording, so the list shows the length and a recovery knows it. */
    fun recordingProgress(job: Job, durationMs: Long, bytes: Long) {
        synchronized(store) {
            if (store.get(job.id) == null) return
            job.durationMs = durationMs
            job.size = bytes
            store.save(job)
        }
        Queue.pageListener?.invoke()
    }

    /** Recording stopped: the file is complete, so it goes straight into the queue. */
    fun finishRecording(context: Context, job: Job, durationMs: Long) {
        val src = store.source(job)
        val kept = if (src.exists()) Adts.trimToFrames(src) else 0L
        synchronized(store) {
            if (store.get(job.id) == null) return
            if (kept < 1024) {
                Diag.log("record", "nothing recorded in ${job.name}")
                store.remove(job.id)
                Queue.pageListener?.invoke()
                return
            }
            job.durationMs = maxOf(durationMs, Adts.durationMs(src, SAMPLE_RATE))
            job.size = kept
            job.status = Status.WAITING
            job.copied = true
            // Owed before transcription can finish and let the audio go.
            if (phoneCopyWanted()) job.copyPending = true
            store.save(job)
        }
        Diag.log("record", "finished ${job.name}, ${job.durationMs / 1000}s, $kept bytes")
        Queue.runner.kick()
        TranscribeService.start(context)
        Queue.pageListener?.invoke()
        if (job.copyPending) Thread({ saveToPhone(job) }, "scribe-phone-copy").apply { isDaemon = true }.start()
    }

    /* ══════════ a copy of every recording, as an ordinary audio file ══════════ */

    /** Save every recording made in Scribe in Recordings/Scribe as well. On by default. */
    @Volatile var phoneCopy = true

    private fun phoneCopyWanted() = phoneCopy && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /** "Recordings" only takes audio from Android 12; before that, Music. */
    private fun phoneFolder(): String =
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "Recordings" else "Music") + "/Scribe/"

    /**
     * Saves a recording made in Scribe as an ordinary audio file in
     * Recordings/Scribe: playable in any app, found in Files, and kept
     * whatever happens to Scribe — even if it is uninstalled. Made as an .m4a
     * (it shows its length and can be skipped through in every player); if
     * this phone cannot do that, the recording's own .aac file is copied
     * instead. Once it exists, it is renamed with the recording, and moved
     * into its subject's folder when it is named. Until it exists, the app
     * keeps the recording's audio, and tries again at the next start.
     */
    @Synchronized
    fun saveToPhone(job: Job) {
        val src = store.source(job)
        if (store.get(job.id) == null || !job.copyPending) return
        if (job.copyUri.isNotEmpty() || !src.exists() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            settleCopy(job, ok = job.copyUri.isNotEmpty())
            return
        }
        val tmp = File(app.cacheDir, "phone-copy-${job.id.take(8)}.m4a")
        val m4a = runCatching { remuxToM4a(src, tmp) }.onFailure { Diag.log("copy", "m4a failed: ${it.message}") }.getOrDefault(false)
        val file = if (m4a) tmp else src
        val ext = if (m4a) "m4a" else "aac"
        val base = job.title.ifEmpty { Naming.stripExt(job.name) }.ifEmpty { "Scribe" }
        val name = Naming.fileSafe(base).ifEmpty { "Scribe" } + ".$ext"
        val cr = app.contentResolver
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, if (m4a) "audio/mp4" else "audio/aac")
            put(MediaStore.MediaColumns.RELATIVE_PATH, phoneFolder())
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            put(MediaStore.MediaColumns.DATE_TAKEN, job.recordedAt.takeIf { it > 0 } ?: job.createdAt)
        }
        val uri = runCatching { cr.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v) }
            .onFailure { Diag.log("copy", "could not create ${phoneFolder()}$name: ${it.message}") }.getOrNull()
        val ok = uri != null && runCatching {
            cr.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out, 256 * 1024) } } != null
        }.getOrDefault(false)
        tmp.delete()
        if (!ok) {
            uri?.let { u -> runCatching { cr.delete(u, null, null) } }
            Diag.log("copy", "could not save ${job.name} to ${phoneFolder()}; the app keeps its audio and tries again at the next start")
            synchronized(store) { phoneCopyFailed.add(job.id) }
            Queue.pageListener?.invoke()
            return
        }
        runCatching { cr.update(uri!!, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) }
        synchronized(store) {
            job.copyUri = uri.toString()
            job.copyExt = ext
            phoneCopyFailed.remove(job.id)
        }
        Diag.log("copy", "saved ${phoneFolder()}$name")
        settleCopy(job, ok = true)
        // Named or renamed meanwhile: give the copy that name too.
        if (job.title.isNotEmpty()) Queue.syncCopies()
    }

    /** Recordings whose copy could not be saved this time, for the screen to say so. */
    val phoneCopyFailed: MutableSet<String> = HashSet()

    /** The copy is made (or never will be): the app's own audio can go once transcribed. */
    private fun settleCopy(job: Job, ok: Boolean) {
        synchronized(store) {
            if (store.get(job.id) == null) return
            job.copyPending = false
            store.save(job)
            // Kept if the named copies still need it to make one.
            val neededForCopy = Queue.organise.copies && job.copyUri.isEmpty()
            if (job.status == Status.DONE && !Queue.settings.keepAudio && !neededForCopy) store.dropAudio(job)
        }
        if (ok) Queue.pageListener?.invoke()
    }

    /** The recording's AAC frames, unchanged, in an .m4a container. @return false if nothing usable came out. */
    private fun remuxToM4a(src: File, out: File): Boolean {
        out.delete()
        val ex = MediaExtractor()
        var mux: MediaMuxer? = null
        var samples = 0
        try {
            ex.setDataSource(src.absolutePath)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return false
            ex.selectTrack(track)
            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mux = m
            val t = m.addTrack(ex.getTrackFormat(track))
            m.start()
            val buf = ByteBuffer.allocate(64 * 1024)
            val info = MediaCodec.BufferInfo()
            while (true) {
                buf.clear()
                val n = ex.readSampleData(buf, 0)
                if (n < 0) break
                info.set(0, n, ex.sampleTime.coerceAtLeast(0), MediaCodec.BUFFER_FLAG_KEY_FRAME)
                m.writeSampleData(t, buf, info)
                samples++
                ex.advance()
            }
            m.stop()
        } finally {
            runCatching { mux?.release() }
            ex.release()
        }
        // A sound file at least a third the size of the original, that opens and has a length.
        if (samples == 0 || out.length() < src.length() / 3) return false
        return runCatching {
            val check = MediaExtractor()
            try {
                check.setDataSource(out.absolutePath)
                check.trackCount > 0 && check.getTrackFormat(0).let { !it.containsKey(MediaFormat.KEY_DURATION) || it.getLong(MediaFormat.KEY_DURATION) > 0 }
            } finally { check.release() }
        }.getOrDefault(false)
    }

    /** Recordings got back since the app started, for the page to announce once. */
    private val recovered = ArrayList<JSONObject>()

    fun recoveredReport(): String = synchronized(recovered) { JSONArray(recovered).toString() }

    /**
     * Called once when the app's process starts. A recording still marked as
     * recording was cut off — the app closed, killed or crashed — so its file
     * is finished off at its last complete frame and transcribed like any
     * other. Then any pieces an older version of Scribe left behind are
     * looked for and put back together.
     */
    fun recoverAtStart(context: Context) {
        init(context)
        if (RecordingService.isRunning) return
        val jobs = store.recoverInterrupted(SAMPLE_RATE)
        for (j in jobs) {
            Diag.log("record", "recovered ${j.name}, ${j.durationMs / 1000}s")
            synchronized(recovered) {
                recovered.add(JSONObject().put("id", j.id).put("title", j.displayTitle()).put("durationMs", j.durationMs).put("kind", "interrupted"))
            }
        }
        if (phoneCopyWanted()) synchronized(store) {
            for (j in jobs) { j.copyPending = true; store.save(j) }
        }
        if (jobs.isNotEmpty()) {
            TranscribeService.notifyRecovered(context, jobs.size, jobs.sumOf { it.durationMs })
            Queue.runner.kick()
        }
        Thread({
            // Copies not made last time — the app was closed mid-copy, or the phone refused.
            val owed = synchronized(store) { store.all().filter { it.copyPending && it.status != Status.RECORDING } }
            for (j in owed) if (phoneCopyWanted()) saveToPhone(j) else settleCopy(j, ok = false)
            recoverOldPieces(context)
        }, "scribe-recover").apply { isDaemon = true }.start()
    }

    /**
     * Before this version, a recording was cut into short pieces kept in the
     * app's cache until the screen took them. A piece left there was recorded
     * but never handed over: the only audio of those recordings that can
     * still exist. They are joined back, in order, into one recording per
     * sitting (a gap of more than three minutes starts a new one) and
     * transcribed. The pieces are deleted only once that has worked.
     */
    private fun recoverOldPieces(context: Context) {
        val dir = File(context.cacheDir, "segments")
        val parts = dir.listFiles { f -> f.isFile && f.name.endsWith(".m4a") && f.length() > 0 }
            ?.sortedWith(compareBy<File>({ it.lastModified() }, { it.name })) ?: return
        if (parts.isEmpty()) { dir.delete(); return }
        Diag.log("record", "found ${parts.size} piece(s) left by an older version")

        val sittings = ArrayList<MutableList<File>>()
        for (p in parts) {
            val last = sittings.lastOrNull()?.last()
            if (last == null || p.lastModified() - last.lastModified() > 3 * 60_000L) sittings.add(mutableListOf(p))
            else sittings.last().add(p)
        }
        for (group in sittings) {
            val at = group.first().lastModified()
            val stamp = SimpleDateFormat("dd-MM-yyyy HH.mm", Locale.ROOT).format(Date(at))
            val job = Job(UUID.randomUUID().toString(), System.currentTimeMillis()).apply {
                name = "Recovered $stamp.aac"
                ext = "aac"
                status = Status.RECORDING   // until it is assembled
                origin = "recording"
                recordedAt = at
                recovered = true
            }
            store.add(job)
            var ok = false
            try {
                AdtsAacWriter(store.source(job), SAMPLE_RATE, AdtsAacWriter.BIT_RATE).use { w ->
                    val shorts = ShortArray(16_384)
                    for (p in group) {
                        runCatching {
                            AudioDecoder.decode(p, 0, { false }) { s, n, rate ->
                                if (rate != SAMPLE_RATE) return@decode   // every old piece was 16 kHz
                                var i = 0
                                while (i < n) {
                                    val m = minOf(shorts.size, n - i)
                                    for (k in 0 until m) shorts[k] = (s[i + k].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                                    w.write(shorts, m)
                                    i += m
                                }
                            }
                        }.onFailure { Diag.log("record", "piece ${p.name} unreadable: ${it.message}") }
                    }
                }
                ok = true
            } catch (e: Exception) {
                Diag.log("record", "could not rebuild old pieces: ${e.message}")
            }
            finishRecording(context, job, 0)
            val kept = store.get(job.id)
            if (ok && kept != null) {
                group.forEach { it.delete() }
                synchronized(recovered) {
                    recovered.add(JSONObject().put("id", kept.id).put("title", kept.displayTitle()).put("durationMs", kept.durationMs)
                        .put("kind", "pieces").put("pieces", group.size))
                }
                TranscribeService.notifyRecovered(context, 1, kept.durationMs)
            }
        }
        if (dir.listFiles().isNullOrEmpty()) dir.delete()
        Queue.pageListener?.invoke()
    }

    /* ══════════ analysis: summary and key points ══════════ */

    @Volatile var analyse = true

    private val analyzer by lazy { Analyzer(GroqChat({ SecureStore.get(app, Queue.KEY_NAME) })) }

    val analysisStage = object : PostProcessor {
        override fun enabled() = analyse
        override fun unavailable(): String? =
            if (SecureStore.get(app, Queue.KEY_NAME).isNullOrBlank()) "Add a free Groq key in Settings to analyse recordings" else null

        override fun process(job: Job) {
            val segs = store.segments(job)
            val notes = analyzer.analyze(
                segs,
                { i -> store.analysisParts(job).optJSONObject(i.toString()) },
                { i, o -> store.saveAnalysisPart(job, i, o) },
            )
            synchronized(store) {
                if (store.get(job.id) == null) return
                // Notes written or generated by hand in the app are not replaced.
                val existing = store.notes(job)
                if (existing == null || existing.optString("source") == "analysis") {
                    store.writeNotes(job, notes.toJson())
                    job.notesAt = System.currentTimeMillis()
                }
                job.analysis = "done"
                job.analysisError = ""
                store.clearAnalysisParts(job)
                store.save(job)
                Queue.touchLibrary()
            }
            Diag.log("analysis", "${job.name}: ${notes.keyPoints.size} key points, ${notes.topics.size} parts")
            scheduleExport()
        }
    }

    /** Puts every transcription without notes in line for analysis — older ones included. */
    fun analyseAll(): Int {
        var n = 0
        synchronized(store) {
            for (j in store.all()) {
                if (j.status != Status.DONE || store.notes(j) != null) continue
                if (j.analysis == "pending") continue
                j.analysis = "pending"
                j.analysisError = ""
                store.save(j)
                n++
            }
        }
        Queue.runner.kick()
        if (n > 0) TranscribeService.start(app)
        return n
    }

    /* ══════════ the library, as the page sees it ══════════ */

    /** Every finished transcription, with what the page needs to list it and keep in step. */
    fun libraryInfo(): String {
        val arr = JSONArray()
        synchronized(store) {
            for (j in store.all()) {
                if (j.status != Status.DONE) continue
                arr.put(
                    JSONObject().put("id", j.id).put("title", j.displayTitle()).put("file", j.name)
                        .put("subject", j.subject).put("number", j.number).put("theme", j.theme)
                        .put("recordedAt", j.recordedAt.takeIf { it > 0 } ?: j.createdAt).put("durationMs", j.durationMs)
                        .put("session", j.session).put("origin", j.origin).put("recovered", j.recovered)
                        .put("naming", j.naming).put("analysis", j.analysis).put("analysisError", j.analysisError)
                        .put("notesAt", j.notesAt).put("userTitle", j.userTitle),
                )
            }
        }
        return arr.toString()
    }

    fun notesJson(id: String): String = synchronized(store) { store.get(id)?.let { store.notes(it)?.toString() } } ?: "null"

    /**
     * An edit made in the app — the transcript corrected, notes generated —
     * so the copy on disk, and every export, has it too.
     */
    fun updateTranscript(id: String, json: String): Boolean {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return false
        synchronized(store) {
            val job = store.get(id) ?: return false
            o.optJSONArray("segments")?.let { a ->
                val segs = (0 until a.length()).map { val s = a.getJSONObject(it); Seg(s.optLong("s"), s.optLong("e"), s.optString("t")) }
                if (segs.isNotEmpty()) store.writeResult(job, segs)
            }
            if (o.has("notes")) {
                val n = o.optJSONObject("notes")
                store.writeNotes(job, n?.put("source", n.optString("source").ifEmpty { "page" }))
                job.notesAt = System.currentTimeMillis()
            }
            store.save(job)
        }
        scheduleExport()
        return true
    }

    /** The user's own name for a recording: kept by naming, used everywhere. */
    fun rename(id: String, title: String): Boolean {
        val t = Naming.fileSafe(title)
        synchronized(store) {
            val job = store.get(id) ?: return false
            job.userTitle = t
            if (t.isNotEmpty()) job.title = t
            else if (job.naming == "done") Naming.renumber(store.all(), Queue.organise.format).forEach { store.save(it) }
            else job.title = ""
            job.renamePending = Queue.organise.renameFiles && job.mediaUri.isNotEmpty() && job.appliedName != Queue.fileNameFor(job)
            store.save(job)
            Queue.touchLibrary()
        }
        Thread { Queue.syncCopies() }.start()
        scheduleExport()
        return true
    }

    fun setSession(idsJson: String, session: String): Int {
        val ids = runCatching { JSONArray(idsJson).let { a -> (0 until a.length()).map { a.getString(it) } } }.getOrDefault(emptyList())
        var n = 0
        synchronized(store) {
            for (id in ids) {
                val job = store.get(id) ?: continue
                job.session = session.trim()
                store.save(job)
                n++
            }
            Queue.touchLibrary()
        }
        scheduleExport()
        return n
    }

    fun sessions(): List<String> = synchronized(store) {
        store.all().map { it.session }.filter { it.isNotEmpty() }.distinct().sorted()
    }

    /* ══════════ export ══════════ */

    private fun item(j: Job): Exporter.Item? {
        val segs = store.segments(j)
        if (segs.isEmpty()) return null
        val (summary, keyPoints, topics) = Exporter.notesParts(store.notes(j))
        return Exporter.Item(
            j.id, j.displayTitle(), j.name,
            j.recordedAt.takeIf { it > 0 } ?: j.createdAt,
            j.durationMs.takeIf { it > 0 } ?: segs.last().endMs,
            j.subject, j.number, j.theme, j.session, summary, keyPoints, topics, segs,
        )
    }

    /** Finished transcriptions matching [filter], ready to export. */
    fun items(filter: (Job) -> Boolean): List<Exporter.Item> {
        val jobs = synchronized(store) { store.all().filter { it.status == Status.DONE && filter(it) } }
        return jobs.mapNotNull { item(it) }
    }

    class Rendered(val name: String, val mime: String, val bytes: ByteArray, val count: Int)

    fun mimeFor(format: String) = when (format) {
        "txt" -> "text/plain"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        else -> "text/markdown"
    }

    fun render(items: List<Exporter.Item>, heading: String, format: String): Rendered {
        val now = System.currentTimeMillis()
        val bytes = when (format) {
            "txt" -> Exporter.text(items, heading, now).toByteArray(Charsets.UTF_8)
            "docx" -> Exporter.docx(items, heading, now)
            else -> Exporter.markdown(items, heading, now).toByteArray(Charsets.UTF_8)
        }
        val ext = if (format == "txt" || format == "docx") format else "md"
        return Rendered(Exporter.fileName(heading, ext), mimeFor(ext), bytes, items.size)
    }

    /**
     * What the Export screen asked for: everything, one session, a range of
     * dates, chosen recordings or a single one, in one format.
     */
    fun renderFor(optionsJson: String): Rendered {
        val o = runCatching { JSONObject(optionsJson) }.getOrDefault(JSONObject())
        val format = o.optString("format", "md")
        val zone = java.util.TimeZone.getDefault()
        val day = SimpleDateFormat("dd-MM-yyyy", Locale.ROOT).apply { timeZone = zone }
        val (heading, filter) = when (o.optString("scope", "all")) {
            "session" -> {
                val s = o.optString("session")
                "Session $s" to { j: Job -> j.session == s }
            }
            "range" -> {
                val from = o.optLong("from", 0)
                val to = o.optLong("to", Long.MAX_VALUE)
                "${day.format(Date(from))} to ${day.format(Date(to))}" to { j: Job -> (j.recordedAt.takeIf { it > 0 } ?: j.createdAt) in from..to }
            }
            "ids" -> {
                val ids = o.optJSONArray("ids")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet()
                val one = if (ids.size == 1) store.get(ids.first())?.displayTitle() else null
                (one ?: "${ids.size} selected recordings") to { j: Job -> j.id in ids }
            }
            else -> "All transcriptions" to { _: Job -> true }
        }
        return render(items(filter), o.optString("heading").ifEmpty { heading }, format)
    }

    /* ── keeping an export up to date by itself ── */

    private fun prefs() = app.getSharedPreferences(EXPORT_PREFS, Context.MODE_PRIVATE)

    private val worker by lazy { HandlerThread("scribe-export").apply { start() } }
    private val handler by lazy { Handler(worker.looper) }
    private val exportRun = Runnable { runCatching { exportNow() }.onFailure { Diag.log("export", "failed: ${it.message}") } }

    /** After anything changes: a few seconds later, so a burst of changes writes once. */
    fun scheduleExport() {
        if (!::app.isInitialized) return
        if (!autoExportOn() && linkedDoc() == null) return
        handler.removeCallbacks(exportRun)
        handler.postDelayed(exportRun, 4_000)
    }

    fun autoExportOn(): Boolean = prefs().getBoolean("auto", false) && prefs().getString("tree", null) != null

    private fun linkedDoc(): Uri? = app.getSharedPreferences(LINK_PREFS, Context.MODE_PRIVATE).getString("uri", null)?.let(Uri::parse)

    fun formats(): List<String> =
        (prefs().getString("formats", "md,txt") ?: "md,txt").split(',').map { it.trim() }.filter { it in setOf("md", "txt", "docx") }.ifEmpty { listOf("md") }

    fun exportSettings(): String {
        val p = prefs()
        return JSONObject()
            .put("auto", p.getBoolean("auto", false))
            .put("folder", p.getString("treeName", "") ?: "")
            .put("hasFolder", p.getString("tree", null) != null)
            .put("formats", JSONArray(formats()))
            .put("perSession", p.getBoolean("perSession", true))
            .put("lastAt", p.getLong("lastAt", 0))
            .put("lastCount", p.getInt("lastCount", 0))
            .put("lastFiles", p.getString("lastFiles", "") ?: "")
            .put("error", p.getString("error", null) ?: JSONObject.NULL)
            .put("sessions", JSONArray(sessions()))
            .toString()
    }

    fun setExportSettings(json: String) {
        val o = runCatching { JSONObject(json) }.getOrDefault(JSONObject())
        prefs().edit().apply {
            if (o.has("auto")) putBoolean("auto", o.optBoolean("auto"))
            if (o.has("formats")) putString("formats", o.optJSONArray("formats")?.let { a -> (0 until a.length()).joinToString(",") { a.getString(it) } } ?: "md")
            if (o.has("perSession")) putBoolean("perSession", o.optBoolean("perSession"))
        }.apply()
        scheduleExport()
    }

    fun setExportFolder(tree: Uri, name: String) {
        prefs().edit().putString("tree", tree.toString()).putString("treeName", name).putBoolean("auto", true).remove("error").apply()
        scheduleExport()
    }

    /**
     * Rewrites the combined files: all transcriptions, and one per session,
     * in each chosen format, in the chosen folder — plus the linked Google
     * Drive file, if there is one. Runs in the background after every
     * finished transcription, naming, analysis or edit, app open or not.
     */
    @Synchronized
    fun exportNow(): Int {
        val all = items { true }
        val written = ArrayList<String>()
        var error: String? = null
        val tree = prefs().getString("tree", null)?.let(Uri::parse)
        if (prefs().getBoolean("auto", false) && tree != null) {
            val jobs = ArrayList<Pair<String, List<Exporter.Item>>>()
            jobs.add("All transcriptions" to all)
            if (prefs().getBoolean("perSession", true)) {
                for (s in all.map { it.session }.filter { it.isNotEmpty() }.distinct()) jobs.add("Session $s" to all.filter { it.session == s })
            }
            for ((heading, list) in jobs) for (f in formats()) {
                val r = render(list, heading, f)
                if (writeToFolder(tree, r.name, r.mime, r.bytes)) written.add(r.name)
                else error = "Could not write to the export folder. Choose it again in Settings."
            }
        }
        linkedDoc()?.let { uri ->
            val bytes = render(all, "All transcriptions", "md").bytes
            val ok = listOf("wt", "w").any { mode ->
                runCatching { app.contentResolver.openOutputStream(uri, mode)?.use { it.write(bytes) } != null }.getOrDefault(false)
            }
            app.getSharedPreferences(LINK_PREFS, Context.MODE_PRIVATE).edit().apply {
                if (ok) putLong("written", System.currentTimeMillis()).putInt("bytes", bytes.size).remove("error")
                else putString("error", "Could not write to the Google Drive file. It may have been deleted or moved; choose it again.")
            }.apply()
        }
        prefs().edit().apply {
            putLong("lastAt", System.currentTimeMillis())
            putInt("lastCount", all.size)
            putString("lastFiles", written.joinToString(", "))
            if (error != null) putString("error", error) else remove("error")
        }.apply()
        Diag.log("export", "${all.size} transcriptions, wrote ${written.size} file(s)${error?.let { "; $it" } ?: ""}")
        Queue.pageListener?.invoke()
        return all.size
    }

    /** Creates or replaces a file in a folder the user picked. */
    fun writeToFolder(tree: Uri, name: String, mime: String, bytes: ByteArray): Boolean = runCatching {
        val cr = app.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId)
        var target: Uri? = null
        cr.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name) { target = DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)); break }
        }
        var uri = target ?: DocumentsContract.createDocument(cr, parent, mime, name) ?: return@runCatching false
        if (target == null) {
            // Some folders add an extension of their own ("….md.txt"); put the
            // name back, or the next export would not find it and make another.
            val given = cr.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            if (given != null && given != name) {
                runCatching { DocumentsContract.renameDocument(cr, uri, name) }.getOrNull()?.let { uri = it }
            }
        }
        listOf("wt", "w").any { mode -> runCatching { cr.openOutputStream(uri, mode)?.use { it.write(bytes) } != null }.getOrDefault(false) }
    }.getOrElse {
        Diag.log("export", "write $name: ${it.message}")
        false
    }

    /** Saves into the export folder if one is chosen, else into Download/Scribe. @return where. */
    fun save(r: Rendered): String? {
        prefs().getString("tree", null)?.let(Uri::parse)?.let { tree ->
            if (writeToFolder(tree, r.name, r.mime, r.bytes)) return "${prefs().getString("treeName", "your export folder")}/${r.name}"
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, r.name)
                put(MediaStore.MediaColumns.MIME_TYPE, r.mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Scribe/")
            }
            val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return null
            app.contentResolver.openOutputStream(uri)?.use { it.write(r.bytes) }
            "Download/Scribe/" + Queue.displayName(app, uri).ifEmpty { r.name }
        }.getOrNull()
    }

    /** A copy in the app's own cache, for handing to another app with Share. */
    fun shareFile(r: Rendered): File {
        val dir = File(app.cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        return File(dir, r.name).apply { writeBytes(r.bytes) }
    }
}
