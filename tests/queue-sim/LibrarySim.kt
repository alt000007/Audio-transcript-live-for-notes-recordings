import app.scribe.*
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetSocketAddress
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/* Recordings made in Scribe, getting them back after a crash, automatic
 * retries, analysis and export. */

/** An ADTS file of [frames] complete frames, then optionally half of another. */
fun adtsFile(f: File, frames: Int, payload: Int = 100, tail: Int = 0) {
    f.parentFile.mkdirs()
    f.outputStream().use { o ->
        repeat(frames) { o.write(Adts.header(payload, 16_000, 1)); o.write(ByteArray(payload) { 0x11 }) }
        if (tail > 0) { o.write(Adts.header(payload, 16_000, 1)); o.write(ByteArray(tail) { 0x22 }) }
    }
}

fun testAdts() {
    println("\n[16] recording file: every frame stands alone, a cut-off end is trimmed")
    val h = Adts.header(100, 16_000, 1)
    check(h.size == 7 && h[0] == 0xFF.toByte() && h[1] == 0xF1.toByte(), "sync word, MPEG-4, no CRC")
    check(((h[2].toInt() ushr 2) and 0xF) == 8 && ((h[2].toInt() ushr 6) and 3) == 1, "16 kHz, AAC-LC")
    val len = ((h[3].toInt() and 3) shl 11) or ((h[4].toInt() and 0xFF) shl 3) or ((h[5].toInt() and 0xFF) ushr 5)
    check(len == 107, "frame length includes the header ($len)")

    val dir = tmpDir("adts")
    val f = File(dir, "a.aac")
    adtsFile(f, 50, tail = 40)
    val (frames, good) = Adts.scan(f)
    check(frames == 50L && good == 50L * 107, "50 whole frames found, half frame ignored ($frames, $good)")
    check(Adts.durationMs(f, 16_000) == 3_200L, "duration from frames: 3.2 s (${Adts.durationMs(f, 16_000)})")
    check(Adts.sampleRateOf(f) == 16_000, "sample rate read back from the file")
    check(Adts.trimToFrames(f) == 50L * 107 && f.length() == 50L * 107, "trimmed to the last complete frame")
    check(Adts.trimToFrames(File(dir, "none.aac")) == 0L, "a missing file is just empty")
    f.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
    check(Adts.scan(f).first == 0L, "garbage is not mistaken for audio")
}

fun testRecoverInterrupted() {
    println("\n[17] app killed while recording: the recording is kept, finished off and queued")
    val dir = tmpDir("rec")
    var store = newStore(dir)
    fun recording(name: String): Job = Job(java.util.UUID.randomUUID().toString(), System.currentTimeMillis()).apply {
        this.name = name; ext = "aac"; status = Status.RECORDING; origin = "recording"; session = "Filosofia 3"
        recordedAt = System.currentTimeMillis()
    }.also { store.add(it) }
    val cut = recording("Scribe 12-12-2026 09.30.aac")
    adtsFile(store.source(cut), 2_000, tail = 33)           // ~2 min 8 s, then a half-written frame
    val empty = recording("Scribe 12-12-2026 11.00.aac")      // killed before a single frame
    val done = addJob(store, "old.m4a", 60)
    synchronized(store) { done.status = Status.DONE; store.save(done) }

    // While recording, the queue leaves it alone.
    val runner = JobRunner(store, FakePreparer(300, 1), mapOf("groq" to FakeEngine("groq", 3, 1, 0.001)), { QueueSettings(engine = "groq") })
    val w = Watch(store); runner.listener = w
    runner.start()
    check(waitIdle(w, 5_000), "the queue goes idle with a recording in progress")
    check(store.get(cut.id)!!.status == Status.RECORDING && store.get(cut.id)!!.chunks.isEmpty(), "a recording still being made is not touched")
    runner.stop()

    // The process dies; the next start loads it from disk.
    store = newStore(dir)
    check(store.get(cut.id)?.status == Status.RECORDING, "still there after a restart, marked as recording")
    val back = store.recoverInterrupted(16_000)
    val r = store.get(cut.id)!!
    check(back.map { it.id } == listOf(cut.id), "the cut-off recording is recovered (${back.size})")
    check(r.status == Status.WAITING && r.copied && r.recovered, "and put in line to transcribe, marked recovered")
    check(r.durationMs == 2_000L * 1024 * 1000 / 16_000, "its length comes from the frames on disk (${r.durationMs} ms)")
    check(store.source(r).length() == 2_000L * 107 && r.size == store.source(r).length(), "the half-written frame at the end is cut off")
    check(r.session == "Filosofia 3" && r.origin == "recording", "session and origin kept")
    check(store.get(empty.id) == null, "a recording with no audio at all is dropped")
    check(store.get(done.id)?.status == Status.DONE, "finished transcriptions untouched")
    check(newStore(dir).get(cut.id)?.recovered == true, "the recovery itself is saved")

    // And it is transcribed like anything else (the fake preparer reads a length, not audio).
    store.source(r).writeText("seconds=128")
    val runner2 = JobRunner(store, FakePreparer(300, 1), mapOf("groq" to FakeEngine("groq", 3, 1, 0.001)), { QueueSettings(engine = "groq") })
    val w2 = Watch(store); runner2.listener = w2
    runner2.start()
    check(waitIdle(w2, 10_000) && store.get(cut.id)!!.status == Status.DONE, "recovered recording transcribed")
}

fun testAutoRetry() {
    println("\n[18] a failed transcription says why, retries once by itself, and can be retried by hand")
    val dir = tmpDir("retry")
    val store = newStore(dir)
    val a = addJob(store, "a.m4a", 60)
    val eng = FakeEngine("groq", 3, 1, 0.001)
    eng.failWith = { n -> if (n <= JobRunner.MAX_ATTEMPTS) Fatal("Groq could not read this audio") else null }
    val offset = AtomicLong(0)
    val runner = JobRunner(store, FakePreparer(300, 1), mapOf("groq" to eng), { QueueSettings(engine = "groq") },
        clock = { System.currentTimeMillis() + offset.get() })
    val w = Watch(store); runner.listener = w
    runner.start()
    var until = System.currentTimeMillis() + 15_000
    while (store.get(a.id)!!.status != Status.FAILED && System.currentTimeMillis() < until) { Thread.sleep(30); offset.addAndGet(2_000) }
    val f = store.get(a.id)!!
    check(f.status == Status.FAILED && f.error!!.contains("could not read this audio"), "failed, with the reason: '${f.error}'")
    check(f.retryAt > 0 && f.autoRetries == 0, "an automatic retry is booked")
    check(runner.isRunning && !w.idle, "the queue stays up for it")
    check(JSONObject(f.summary(System.currentTimeMillis(), 0).toString()).optLong("retryAt") == f.retryAt, "the list is told when")

    offset.addAndGet(JobRunner.AUTO_RETRY_MS + 60_000)
    runner.kick()
    until = System.currentTimeMillis() + 15_000
    while (store.get(a.id)!!.status != Status.DONE && System.currentTimeMillis() < until) Thread.sleep(20)
    check(store.get(a.id)!!.status == Status.DONE && store.get(a.id)!!.autoRetries == 1, "retried by itself, and done")
    check(store.get(a.id)!!.retryAt == 0L, "nothing more booked")

    // Failing again after its automatic retry: left for the user.
    val b = addJob(store, "b.m4a", 60)
    synchronized(store) { b.autoRetries = JobRunner.AUTO_RETRIES; store.save(b) }
    eng.failWith = { _ -> Fatal("Groq could not read this audio") }
    w.idle = false
    runner.start()
    until = System.currentTimeMillis() + 15_000
    while (store.get(b.id)!!.status != Status.FAILED && System.currentTimeMillis() < until) { Thread.sleep(30); offset.addAndGet(2_000) }
    check(store.get(b.id)!!.status == Status.FAILED && store.get(b.id)!!.retryAt == 0L, "second failure: no more automatic retries")
    check(waitIdle(w, 5_000), "the queue goes idle")
    eng.failWith = null
    w.idle = false
    runner.retry(b.id)
    runner.start()
    check(waitIdle(w, 10_000) && store.get(b.id)!!.status == Status.DONE, "Retry by hand works")
}

/** Records when it ran and whether naming had finished first. */
class FakeAnalysis(val store: JobStore, var on: Boolean = true, var blocked: String? = null) : PostProcessor {
    val order = ArrayList<String>()
    var namedFirst = true
    override fun enabled() = on
    override fun unavailable() = blocked
    override fun process(job: Job) {
        synchronized(store) {
            if (job.naming == "pending") namedFirst = false
            store.writeNotes(job, JSONObject().put("summary", "About ${job.name}").put("keyPoints", JSONArray().put("one")).put("source", "analysis"))
            job.analysis = "done"
            store.save(job)
            order.add(job.name)
        }
    }
}

fun testAnalysisStage() {
    println("\n[19] analysis runs by itself after transcription and naming")
    val dir = tmpDir("an")
    val store = newStore(dir)
    val jobs = listOf("x.m4a", "y.m4a").map { addJob(store, it, 120) }
    val namer = FakeNamer(store, mapOf("x.m4a" to ("Storia" to "Napoleone"), "y.m4a" to ("Filosofia" to "Kant")))
    val an = FakeAnalysis(store)
    val runner = JobRunner(store, FakePreparer(300, 1), mapOf("groq" to FakeEngine("groq", 3, 1, 0.001)), { QueueSettings(engine = "groq") },
        namer = namer, analyzer = an)
    val w = Watch(store); runner.listener = w
    runner.start()
    check(waitIdle(w, 15_000), "idle once everything is done")
    check(jobs.all { store.get(it.id)!!.analysis == "done" && store.get(it.id)!!.naming == "done" }, "both named and analysed")
    check(an.namedFirst, "analysis came after naming")
    check(jobs.all { store.notes(store.get(it.id)!!)?.optString("summary")?.startsWith("About") == true }, "notes saved with the transcript")

    // Turned off: new transcriptions are not marked for it.
    an.on = false
    val z = addJob(store, "z.m4a", 60)
    w.idle = false
    runner.start()
    check(waitIdle(w, 10_000) && store.get(z.id)!!.analysis == "", "with analysis off, nothing is queued for it")

    // On but without a key: waits, does not block the queue.
    an.on = true
    an.blocked = "Add a free Groq key in Settings to analyse recordings"
    synchronized(store) { store.get(z.id)!!.analysis = "pending"; store.save(store.get(z.id)!!) }
    w.idle = false
    runner.start()
    check(waitIdle(w, 5_000) && store.get(z.id)!!.analysis == "pending", "no key: it waits, and the queue still goes idle")
    an.blocked = null
    w.idle = false
    runner.start()
    check(waitIdle(w, 5_000) && store.get(z.id)!!.analysis == "done", "key added: it runs")
}

fun testAnalyzer() {
    println("\n[20] analysis requests: one for a short lesson, parts then a summary for a long one")
    val replies = ArrayDeque<Pair<Int, String>>()
    val requests = ArrayList<JSONObject>()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { ex ->
        synchronized(requests) { requests.add(JSONObject(ex.requestBody.readBytes().toString(Charsets.UTF_8))) }
        // An unexpected extra request fails the test instead of hanging it.
        val (code, body) = synchronized(replies) { replies.removeFirstOrNull() } ?: (500 to "{}")
        val b = body.toByteArray()
        ex.sendResponseHeaders(code, b.size.toLong()); ex.responseBody.use { it.write(b) }
    }
    server.start()
    val base = "http://127.0.0.1:${server.address.port}/"
    fun reply(o: JSONObject) = 200 to JSONObject().put("choices", JSONArray().put(
        JSONObject().put("message", JSONObject().put("content", o.toString())))).toString()
    val an = Analyzer(GroqChat({ "gsk_x" }, base))

    check(an.analyze(listOf(Seg(0, 1000, "Buongiorno a tutti."))).summary.isEmpty() && requests.isEmpty(), "a few words: nothing sent")

    val sentence = "Kant distingue i giudizi analitici dai giudizi sintetici a priori. "
    val short = (0 until 40).map { Seg(it * 10_000L, it * 10_000L + 9_000, sentence) }
    replies.add(reply(JSONObject().put("summary", "La lezione  introduce\nKant.").put("keyPoints", JSONArray().put("Giudizi analitici").put("Giudizi sintetici a priori"))))
    val n1 = an.analyze(short)
    check(n1.summary == "La lezione introduce Kant." && n1.keyPoints == listOf("Giudizi analitici", "Giudizi sintetici a priori"), "summary and key points read, whitespace tidied")
    check(requests.size == 1 && requests[0].getJSONArray("messages").getJSONObject(0).getString("content").contains("keyPoints"), "one request")
    check(n1.toJson().optString("source") == "analysis" && n1.toJson().has("corrections"), "stored in the same shape as notes made in the app")

    val long = (0 until 390).map { Seg(it * 10_000L, it * 10_000L + 9_000, sentence) }   // ~27k characters
    val pieces = an.pieces(long)
    check(pieces.size == 3 && pieces.all { p -> p.sumOf { it.text.length } <= Analyzer.PIECE_CHARS }, "split into ${pieces.size} parts under the limit")
    requests.clear()
    val saved = HashMap<Int, JSONObject>()
    val cached = mapOf(0 to JSONObject().put("heading", "Introduzione").put("points", JSONArray().put("Chi era Kant")))
    replies.add(reply(JSONObject().put("heading", "Giudizi").put("points", JSONArray().put("Analitici").put("Sintetici"))))
    replies.add(reply(JSONObject().put("heading", "Spazio e tempo").put("points", JSONArray().put("Forme a priori"))))
    replies.add(reply(JSONObject().put("summary", "Tutta la lezione.").put("keyPoints", JSONArray().put("A").put("B").put("C"))))
    val n2 = an.analyze(long, { cached[it] }, { i, o -> saved[i] = o })
    check(requests.size == 3, "part 1 came from a saved earlier attempt: 2 part requests + 1 summary (${requests.size})")
    check(saved.keys == setOf(1, 2), "each new part saved as it arrives, so an interruption costs nothing")
    check(n2.topics.map { it.heading } == listOf("Introduzione", "Giudizi", "Spazio e tempo"), "one section per part, in order")
    check(n2.topics.map { it.startMs } == pieces.map { it.first().startMs }, "each section knows where it starts")
    check(n2.summary == "Tutta la lezione." && n2.keyPoints.size == 3, "overall summary and key points")
    check(requests.last().getJSONArray("messages").getJSONObject(1).getString("content").contains("Part 2 ("), "the summary is made from the parts")

    replies.add(429 to "{\"error\":{\"message\":\"Rate limit reached. Please try again in 2s.\"}}")
    check(runCatching { an.analyze(short) }.exceptionOrNull() is RateLimited, "rate limit passed to the queue, which waits")
    server.stop(0)
}

fun sampleItems(): List<Exporter.Item> {
    val day = 86_400_000L
    val t0 = 1_765_000_000_000L
    fun segs(vararg t: String) = t.mapIndexed { i, s -> Seg(i * 65_000L, i * 65_000L + 60_000, s) }
    return listOf(
        Exporter.Item("id-c", "Storia 02 Napoleone & l'Europa", "12-12-2025 10.00.m4a", t0 + 2 * day, 3_725_000,
            "Storia", 2, "Napoleone", "", segments = segs("Napoleone nasce in Corsica.", "Le campagne d'Italia.")),
        Exporter.Item("id-a", "Filosofia 01 Kant", "Scribe 10-12-2025 09.00.aac", t0, 2_400_000,
            "Filosofia", 1, "Kant", "Filosofia -- sessione 1", "Introduzione a Kant.", listOf("Giudizi analitici", "Sintetici a priori"),
            listOf(Exporter.Topic("Critica", 0, listOf("La ragione pura"))), segs("Oggi parliamo di Kant.", "La critica della ragione pura.")),
        Exporter.Item("id-b", "Storia 01 La rivoluzione", "11-12-2025 11.00.m4a", t0 + day, 95_000,
            "Storia", 1, "La rivoluzione", "", segments = segs("La presa della Bastiglia.")),
    )
}

fun testExporter() {
    println("\n[21] export: one file, every transcription in order, with headers and a count")
    val utc = TimeZone.getTimeZone("UTC")
    val items = sampleItems()
    val md = Exporter.markdown(items, "All transcriptions", 1_765_500_000_000L, utc)
    check(md.startsWith("# Scribe — All transcriptions\n") && md.contains("_3 transcriptions, oldest first."), "title and count")
    val titles = Regex("(?m)^## (.+)$").findAll(md).map { it.groupValues[1] }.filter { it != "Contents" }.toList()
    check(titles == listOf("Filosofia 01 Kant", "Storia 01 La rivoluzione", "Storia 02 Napoleone & l'Europa"), "oldest first: $titles")
    val contents = md.substringAfter("## Contents\n\n").substringBefore("\n---").trim().lines()
    check(contents.size == 3 && contents[0].startsWith("1. Filosofia 01 Kant — 06/12/2025 05:46 — 40:00 — Filosofia -- sessione 1"), "numbered contents with date, length and session: ${contents[0]}")
    check(md.contains("*Recording 3 of 3 · 08/12/2025 05:46 · 1:02:05 · 12-12-2025 10.00.m4a*"), "each has 'recording i of n', date, length and file")
    val metas = Regex("<!-- scribe (.+?) -->").findAll(md).map { JSONObject(it.groupValues[1]) }.toList()
    check(metas.map { it.getString("id") } == listOf("id-a", "id-b", "id-c") && metas.map { it.getInt("n") } == listOf(1, 2, 3), "hidden restore line per recording, in order")
    check(metas[0].getString("session") == "Filosofia -- sessione 1" && !Regex("<!-- scribe [^\n]*--[^>]").containsMatchIn(md), "a '--' inside is escaped so the comment stays closed")
    check(md.contains("### Summary\n\nIntroduzione a Kant.") && md.contains("### Key points\n\n- Giudizi analitici\n- Sintetici a priori"), "summary and key points")
    check(md.contains("### Transcript\n\n[0:00] Oggi parliamo di Kant.\n[1:05] La critica della ragione pura."), "timestamped transcript")
    File("build").mkdirs()
    File("build/export-sample.md").writeText(md)

    val txt = Exporter.text(items, "Session Filosofia", 1_765_500_000_000L, utc)
    check(txt.startsWith("SCRIBE — SESSION FILOSOFIA\n3 transcriptions") && txt.contains("CONTENTS\n  1. Filosofia 01 Kant"), "text: title, count, contents")
    check(Regex("(?m)^(\\d) of 3\\. ").findAll(txt).map { it.groupValues[1] }.toList() == listOf("1", "2", "3"), "text: each recording numbered under a ruled header")
    check(txt.contains("Recorded: 07/12/2025 05:46    Duration: 1:35    File: 11-12-2025 11.00.m4a"), "text: date, length, file")
    check(txt.contains("KEY POINTS\n - Giudizi analitici") && txt.contains("TRANSCRIPT\n[0:00] La presa della Bastiglia."), "text: key points and transcript")

    val docx = Exporter.docx(items, "All transcriptions", 1_765_500_000_000L, utc)
    val parts = HashMap<String, ByteArray>()
    ZipInputStream(ByteArrayInputStream(docx)).use { z -> while (true) { val e = z.nextEntry ?: break; parts[e.name] = z.readBytes() } }
    check(parts.keys == setOf("[Content_Types].xml", "_rels/.rels", "word/document.xml"), "docx: a valid package")
    val doc = runCatching {
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(ByteArrayInputStream(parts["word/document.xml"]))
    }.getOrNull()
    check(doc != null, "docx: well-formed XML")
    val text = doc?.documentElement?.textContent ?: ""
    check(text.indexOf("Filosofia 01 Kant") < text.indexOf("Storia 01 La rivoluzione") &&
        text.indexOf("Storia 01 La rivoluzione") < text.lastIndexOf("Storia 02 Napoleone & l'Europa"), "docx: in order, '&' intact")
    check(text.contains("Recording 2 of 3") && text.contains("[1:05] Le campagne d'Italia."), "docx: headers and transcript")

    check(Exporter.fileName("All transcriptions", "md") == "Scribe - All transcriptions.md" &&
        Exporter.fileName("Session Filo/sofia: 1", "txt").let { !it.contains('/') && !it.contains(':') }, "safe file names")
    check(Exporter.markdown(emptyList(), "All transcriptions", 0, utc).contains("_0 transcriptions"), "an empty export says so")
}

fun testPhoneCopyKeepsAudio() {
    println("\n[22] a recording's audio is kept until its copy in Recordings/Scribe exists")
    val dir = tmpDir("copy")
    var store = newStore(dir)
    val a = addJob(store, "Scribe 21-12-2026 10.05.aac", 60)
    synchronized(store) { a.origin = "recording"; a.copyPending = true; store.save(a) }
    val runner = JobRunner(store, FakePreparer(300, 1), mapOf("groq" to FakeEngine("groq", 3, 1, 0.001)), { QueueSettings(engine = "groq", keepAudio = false) })
    val w = Watch(store); runner.listener = w
    runner.start()
    check(waitIdle(w, 10_000) && store.get(a.id)!!.status == Status.DONE, "transcribed while its copy is still owed")
    check(store.source(store.get(a.id)!!).exists(), "its audio was not deleted: the copy is made from it")
    check(store.get(a.id)!!.chunks.none { store.chunkAudio(a, it).exists() }, "the parts made for transcription are cleaned up as usual")

    store = newStore(dir)
    val back = store.get(a.id)!!
    check(back.copyPending, "a copy still owed is remembered after a restart, to be made then")
    synchronized(store) { back.copyPending = false; back.copyUri = "content://media/external/audio/media/7"; back.copyExt = "m4a"; store.save(back) }
    store.dropAudio(back)
    check(!store.source(back).exists(), "once the copy exists, the app's own audio can go")
    val again = newStore(dir).get(a.id)!!
    check(again.copyUri.endsWith("/7") && again.copyExt == "m4a" && !again.copyPending, "where the copy is, and its type, are kept")
}
