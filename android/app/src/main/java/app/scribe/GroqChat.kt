package app.scribe

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * One JSON answer from a Groq chat model, for naming and for analysis.
 *
 * Retired models are stepped over, and failures are reported in the same
 * terms as transcription — a rate limit to wait out, a dropped connection to
 * retry, a refused key — so the queue handles all of them the same way.
 */
class GroqChat(
    private val key: () -> String?,
    private val base: String = "https://api.groq.com/openai/v1/",
    private val models: List<String> = MODELS,
) {
    @Volatile private var modelIndex = 0

    fun hasKey(): Boolean = !key().isNullOrBlank()

    /** @param what what is being asked, for error messages ("name this recording"). */
    fun json(system: String, user: String, what: String): JSONObject {
        val k = key()
        if (k.isNullOrBlank()) throw KeyRejected("Add a free Groq key in Settings")
        while (true) {
            val model = models[modelIndex.coerceAtMost(models.size - 1)]
            val body = JSONObject()
                .put("model", model)
                .put("temperature", 0.1)
                .put("response_format", JSONObject().put("type", "json_object"))
                .put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user)))
            if (model.startsWith("openai/gpt-oss")) body.put("reasoning_effort", "low")

            val (code, reply, retryAfter) = post(k, body.toString())
            when {
                code in 200..299 -> return parse(reply)
                code == 404 || (code == 400 && reply.contains("model", ignoreCase = true) && reply.contains("decommission", ignoreCase = true)) -> {
                    // Retired model: step down the list.
                    if (modelIndex >= models.size - 1) throw Fatal("None of the Groq models Scribe uses are available on this account.")
                    modelIndex++
                }
                code == 413 -> throw Fatal("Too long for Groq to $what in one go.")
                code == 429 -> {
                    val stated = GroqEngine.retryDelayFrom(reply)
                    val wait = maxOf(retryAfter ?: 0L, stated ?: 0L).takeIf { it > 0 } ?: 20_000L
                    throw RateLimited(wait + 750, "Rate limit reached")
                }
                code == 401 -> throw KeyRejected("Groq rejected the key \u2014 check it in Settings")
                code >= 500 -> throw Transient("Groq is having trouble ($code)")
                else -> throw Fatal("Groq could not $what ($code)")
            }
        }
    }

    private fun post(key: String, json: String): Triple<Int, String, Long?> {
        val conn: HttpURLConnection
        try {
            conn = URL(base + "chat/completions").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 20_000
            conn.readTimeout = 120_000
            conn.setRequestProperty("Authorization", "Bearer $key")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
        } catch (e: IOException) {
            throw Transient("No connection (${e.javaClass.simpleName})")
        }
        try {
            val code = try { conn.responseCode } catch (e: IOException) { throw Transient("No connection") }
            val body = try {
                (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            } catch (e: IOException) {
                throw Transient("Connection dropped while reading the reply")
            }
            val retry = conn.getHeaderField("retry-after")?.toDoubleOrNull()?.let { (it * 1000).toLong() }
            return Triple(code, body, retry)
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(reply: String): JSONObject {
        val content = runCatching {
            JSONObject(reply).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
        }.getOrNull() ?: throw Fatal("The model returned nothing.")
        return runCatching { JSONObject(content.substring(content.indexOf('{'), content.lastIndexOf('}') + 1)) }.getOrNull()
            ?: throw Fatal("The model did not return JSON.")
    }

    companion object {
        /** Best first; a retired one is skipped. */
        val MODELS = listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b", "llama-3.1-8b-instant")
    }
}
