package app.scribe

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * One combined file for many transcriptions: every recording in the order it
 * was recorded, each under a header with its name, date and length, after a
 * numbered contents list that says how many there are — so a reader, or
 * Claude, can check nothing is missing.
 *
 * Markdown, plain text and Word. The Markdown keeps a hidden line per
 * recording and a timestamp on each transcript line, which is what Scribe's
 * own "Restore transcripts from a file" reads back: every export is also a
 * backup.
 *
 * Nothing here touches Android, so it is tested on a desktop JVM.
 */
object Exporter {

    class Topic(val heading: String, val startMs: Long, val bullets: List<String>)

    class Item(
        val id: String,
        val title: String,
        val file: String,
        val recordedAt: Long,
        val durationMs: Long,
        val subject: String = "",
        val number: Int = 0,
        val theme: String = "",
        val session: String = "",
        val summary: String = "",
        val keyPoints: List<String> = emptyList(),
        val topics: List<Topic> = emptyList(),
        val segments: List<Seg> = emptyList(),
    )

    /** Notes as the app stores them, read into export form. */
    fun notesParts(notes: JSONObject?): Triple<String, List<String>, List<Topic>> {
        if (notes == null) return Triple("", emptyList(), emptyList())
        val kp = notes.optJSONArray("keyPoints")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
        val topics = notes.optJSONArray("topics")?.let { a ->
            (0 until a.length()).map { i ->
                val t = a.getJSONObject(i)
                val b = t.optJSONArray("bullets")
                Topic(t.optString("heading"), t.optLong("startMs"), b?.let { x -> (0 until x.length()).map { x.optString(it) } } ?: emptyList())
            }
        } ?: emptyList()
        return Triple(notes.optString("summary"), kp.filter { it.isNotBlank() }, topics)
    }

    /** "4:05" or "1:32:10". */
    fun clock(ms: Long): String {
        val t = (ms.coerceAtLeast(0) / 1000)
        val h = t / 3600
        val m = (t % 3600) / 60
        val s = t % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private fun date(ms: Long, zone: TimeZone): String =
        SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ROOT).apply { timeZone = zone }.format(Date(ms))

    /** Oldest first: the order the lessons happened in. */
    fun ordered(items: List<Item>): List<Item> = items.sortedWith(compareBy<Item>({ it.recordedAt }, { it.title }))

    fun fileName(heading: String, ext: String): String =
        Naming.fileSafe("Scribe - $heading").ifEmpty { "Scribe" } + ".$ext"

    fun markdown(items: List<Item>, heading: String, exportedAt: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val list = ordered(items)
        val out = StringBuilder()
        out.append("# Scribe — ").append(heading).append("\n\n")
        out.append("_").append(list.size).append(if (list.size == 1) " transcription" else " transcriptions")
            .append(", oldest first. Exported ").append(date(exportedAt, zone)).append("._\n\n")
        out.append("## Contents\n\n")
        list.forEachIndexed { i, r ->
            out.append(i + 1).append(". ").append(r.title).append(" — ").append(date(r.recordedAt, zone))
                .append(" — ").append(clock(r.durationMs))
            if (r.session.isNotEmpty()) out.append(" — ").append(r.session)
            out.append("\n")
        }
        for ((i, r) in list.withIndex()) {
            out.append("\n---\n\n## ").append(r.title).append("\n\n")
            val meta = JSONObject().put("id", r.id).put("file", r.file).put("startedAt", r.recordedAt)
                .put("durationMs", r.durationMs).put("subject", r.subject).put("number", r.number)
                .put("theme", r.theme).put("session", r.session).put("n", i + 1)
            out.append("<!-- scribe ").append(meta.toString().replace("--", "\\u002d\\u002d")).append(" -->\n\n")
            out.append("*Recording ").append(i + 1).append(" of ").append(list.size).append(" · ")
                .append(date(r.recordedAt, zone)).append(" · ").append(clock(r.durationMs))
            if (r.session.isNotEmpty()) out.append(" · Session: ").append(r.session)
            if (r.file.isNotEmpty()) out.append(" · ").append(r.file)
            out.append("*\n\n")
            if (r.summary.isNotEmpty()) out.append("### Summary\n\n").append(r.summary).append("\n\n")
            if (r.keyPoints.isNotEmpty()) {
                out.append("### Key points\n\n")
                r.keyPoints.forEach { out.append("- ").append(it).append("\n") }
                out.append("\n")
            }
            for (t in r.topics) {
                if (t.bullets.isEmpty()) continue
                out.append("### ").append(t.heading).append("\n\n*").append(clock(t.startMs)).append("*\n\n")
                t.bullets.forEach { out.append("- ").append(it).append("\n") }
                out.append("\n")
            }
            out.append("### Transcript\n\n")
            for (s in r.segments) if (s.text.isNotBlank()) {
                out.append("[").append(clock(s.startMs)).append("] ").append(s.text.replace('\n', ' ').trim()).append("\n")
            }
        }
        return out.toString()
    }

    fun text(items: List<Item>, heading: String, exportedAt: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val list = ordered(items)
        val rule = "=".repeat(60)
        val out = StringBuilder()
        out.append("SCRIBE — ").append(heading.uppercase()).append("\n")
        out.append(list.size).append(if (list.size == 1) " transcription" else " transcriptions")
            .append(", oldest first. Exported ").append(date(exportedAt, zone)).append(".\n\nCONTENTS\n")
        list.forEachIndexed { i, r ->
            out.append("  ").append(i + 1).append(". ").append(r.title).append(" — ").append(date(r.recordedAt, zone))
                .append(" — ").append(clock(r.durationMs))
            if (r.session.isNotEmpty()) out.append(" — ").append(r.session)
            out.append("\n")
        }
        for ((i, r) in list.withIndex()) {
            out.append("\n").append(rule).append("\n")
            out.append(i + 1).append(" of ").append(list.size).append(". ").append(r.title).append("\n")
            out.append("Recorded: ").append(date(r.recordedAt, zone)).append("    Duration: ").append(clock(r.durationMs))
            if (r.session.isNotEmpty()) out.append("    Session: ").append(r.session)
            if (r.file.isNotEmpty()) out.append("    File: ").append(r.file)
            out.append("\n").append(rule).append("\n\n")
            if (r.summary.isNotEmpty()) out.append("SUMMARY\n").append(r.summary).append("\n\n")
            if (r.keyPoints.isNotEmpty()) {
                out.append("KEY POINTS\n")
                r.keyPoints.forEach { out.append(" - ").append(it).append("\n") }
                out.append("\n")
            }
            for (t in r.topics) {
                if (t.bullets.isEmpty()) continue
                out.append(t.heading.uppercase()).append(" (").append(clock(t.startMs)).append(")\n")
                t.bullets.forEach { out.append(" - ").append(it).append("\n") }
                out.append("\n")
            }
            out.append("TRANSCRIPT\n")
            for (s in r.segments) if (s.text.isNotBlank()) {
                out.append("[").append(clock(s.startMs)).append("] ").append(s.text.replace('\n', ' ').trim()).append("\n")
            }
        }
        return out.toString()
    }

    /**
     * A Word document, written directly as the zip of XML parts a .docx is:
     * no library, and it opens in Word, Google Docs and LibreOffice.
     */
    fun docx(items: List<Item>, heading: String, exportedAt: Long, zone: TimeZone = TimeZone.getDefault()): ByteArray {
        val list = ordered(items)
        val body = StringBuilder()
        fun para(text: String, size: Int = 22, bold: Boolean = false, italic: Boolean = false, pageBreak: Boolean = false) {
            body.append("<w:p>")
            if (pageBreak) body.append("<w:r><w:br w:type=\"page\"/></w:r>")
            body.append("<w:r><w:rPr>")
            if (bold) body.append("<w:b/>")
            if (italic) body.append("<w:i/>")
            body.append("<w:sz w:val=\"").append(size).append("\"/></w:rPr><w:t xml:space=\"preserve\">")
                .append(xml(text)).append("</w:t></w:r></w:p>")
        }
        para("Scribe — $heading", 36, bold = true)
        para("${list.size} ${if (list.size == 1) "transcription" else "transcriptions"}, oldest first. Exported ${date(exportedAt, zone)}.", italic = true)
        para("Contents", 28, bold = true)
        list.forEachIndexed { i, r ->
            para("${i + 1}. ${r.title} — ${date(r.recordedAt, zone)} — ${clock(r.durationMs)}" + if (r.session.isNotEmpty()) " — ${r.session}" else "")
        }
        for ((i, r) in list.withIndex()) {
            para(r.title, 32, bold = true, pageBreak = true)
            para("Recording ${i + 1} of ${list.size} · ${date(r.recordedAt, zone)} · ${clock(r.durationMs)}" +
                (if (r.session.isNotEmpty()) " · Session: ${r.session}" else "") +
                (if (r.file.isNotEmpty()) " · ${r.file}" else ""), 20, italic = true)
            if (r.summary.isNotEmpty()) { para("Summary", 26, bold = true); para(r.summary) }
            if (r.keyPoints.isNotEmpty()) { para("Key points", 26, bold = true); r.keyPoints.forEach { para("• $it") } }
            for (t in r.topics) {
                if (t.bullets.isEmpty()) continue
                para("${t.heading} (${clock(t.startMs)})", 24, bold = true)
                t.bullets.forEach { para("• $it") }
            }
            para("Transcript", 26, bold = true)
            for (s in r.segments) if (s.text.isNotBlank()) para("[${clock(s.startMs)}] ${s.text.trim()}")
        }
        val document = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>$body<w:sectPr/></w:body></w:document>"""
        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>"""
        val rels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>"""
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { z ->
            for ((name, content) in listOf("[Content_Types].xml" to contentTypes, "_rels/.rels" to rels, "word/document.xml" to document)) {
                z.putNextEntry(ZipEntry(name))
                z.write(content.toByteArray(Charsets.UTF_8))
                z.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    /** Escaped for XML, with characters XML 1.0 forbids dropped. */
    private fun xml(s: String): String {
        val b = StringBuilder(s.length)
        for (c in s) {
            when {
                c == '&' -> b.append("&amp;")
                c == '<' -> b.append("&lt;")
                c == '>' -> b.append("&gt;")
                c == '"' -> b.append("&quot;")
                c == '\t' || c == '\n' || c == '\r' -> b.append(' ')
                c < ' ' || c == '\uFFFE' || c == '\uFFFF' -> {}
                else -> b.append(c)
            }
        }
        return b.toString()
    }
}
