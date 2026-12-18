package app.scribe

import org.json.JSONArray
import org.json.JSONObject

/**
 * A short summary, the key points, and a heading per stretch of a recording,
 * written by a Groq chat model from the transcript.
 *
 * A two-hour lecture is far more text than the free plan accepts per minute,
 * so the transcript is read in parts: each part gets a heading and its own
 * points, then the part summaries are combined into the summary and key
 * points for the whole. Each finished part is handed to [save], so an
 * interrupted analysis resumes with the next part instead of starting over.
 *
 * Nothing here touches Android, so it is tested on a desktop JVM.
 */
class Analyzer(private val chat: GroqChat) {

    class Topic(val heading: String, val startMs: Long, val bullets: List<String>)

    class Notes(val summary: String, val keyPoints: List<String>, val topics: List<Topic>) {
        /** The shape the app's notes view and exports read: the same as notes made by hand. */
        fun toJson(): JSONObject = JSONObject()
            .put("summary", summary)
            .put("keyPoints", JSONArray(keyPoints))
            .put("topics", JSONArray().apply {
                topics.forEach { t -> put(JSONObject().put("heading", t.heading).put("startMs", t.startMs).put("bullets", JSONArray(t.bullets))) }
            })
            .put("corrections", JSONArray())
            .put("source", "analysis")
    }

    /** Stretches of transcript of at most [maxChars], split between segments. */
    fun pieces(segs: List<Seg>, maxChars: Int = PIECE_CHARS): List<List<Seg>> {
        val out = ArrayList<List<Seg>>()
        var cur = ArrayList<Seg>()
        var len = 0
        for (s in segs) {
            if (s.text.isBlank()) continue
            if (cur.isNotEmpty() && len + s.text.length > maxChars) { out.add(cur); cur = ArrayList(); len = 0 }
            cur.add(s)
            len += s.text.length + 1
        }
        if (cur.isNotEmpty()) out.add(cur)
        return out
    }

    fun analyze(
        segs: List<Seg>,
        cached: (Int) -> JSONObject? = { null },
        save: (Int, JSONObject) -> Unit = { _, _ -> },
    ): Notes {
        val parts = pieces(segs)
        val total = parts.sumOf { p -> p.sumOf { it.text.length } }
        if (total < MIN_CHARS) return Notes("", emptyList(), emptyList())

        if (parts.size == 1) {
            val o = chat.json(SINGLE, "Transcript:\n\n" + text(parts[0]), "analyse this recording")
            return Notes(clean(o.optString("summary")), list(o, "keyPoints"), emptyList())
        }

        val topics = parts.mapIndexed { i, p ->
            val o = cached(i) ?: chat.json(
                PART,
                "Part ${i + 1} of ${parts.size}. Transcript:\n\n" + text(p),
                "analyse part of this recording",
            ).also { save(i, it) }
            Topic(clean(o.optString("heading")).ifEmpty { "Parte ${i + 1}" }, p.first().startMs, list(o, "points"))
        }
        val outline = topics.mapIndexed { i, t ->
            "Part ${i + 1} (${Exporter.clock(t.startMs)}): ${t.heading}\n" + t.bullets.joinToString("\n") { "- $it" }
        }.joinToString("\n\n")
        val o = chat.json(COMBINE, outline, "summarise this recording")
        return Notes(clean(o.optString("summary")), list(o, "keyPoints"), topics)
    }

    private fun text(p: List<Seg>) = p.joinToString(" ") { it.text.trim() }

    private fun clean(s: String) = s.replace(Regex("\\s+"), " ").trim()

    private fun list(o: JSONObject, name: String): List<String> {
        val a = o.optJSONArray(name) ?: return emptyList()
        return (0 until a.length()).map { clean(a.optString(it)) }.filter { it.isNotEmpty() }.take(15)
    }

    companion object {
        /** About 2,500 tokens of Italian: well inside the free plan's per-minute limit with the reply. */
        const val PIECE_CHARS = 9_000
        /** Less than this is not worth a summary. */
        const val MIN_CHARS = 200

        private const val RULES = """
- Write in the same language as the transcript.
- Use only what is actually said. Never add facts, examples or conclusions that are not there.
- Skip greetings, roll call, admin chatter and filler.
- The transcript comes from speech recognition and has errors; read past them, do not quote them."""

        val SINGLE = """You summarise a recorded lesson or spoken note.
Reply with JSON only: {"summary": "...", "keyPoints": ["...", "..."]}
- summary: 2-4 sentences on what the recording covers.
- keyPoints: the 4-10 most important points, in the order they come, one sentence each.$RULES"""

        val PART = """You summarise one part of a recorded lesson.
Reply with JSON only: {"heading": "...", "points": ["...", "..."]}
- heading: 2-6 words naming what this part is about.
- points: 3-8 key points made in this part, in order, one sentence each.$RULES"""

        val COMBINE = """Below are the summaries of consecutive parts of one recorded lesson.
Reply with JSON only: {"summary": "...", "keyPoints": ["...", "..."]}
- summary: 3-5 sentences on what the whole recording covers.
- keyPoints: the 5-12 most important points of the whole recording, in order, one sentence each.$RULES"""
    }
}
