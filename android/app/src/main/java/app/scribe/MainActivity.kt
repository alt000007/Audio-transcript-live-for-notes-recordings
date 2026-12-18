package app.scribe

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/**
 * Hosts the existing web app and gives it a microphone that keeps working when
 * the phone is locked.
 *
 * The page is served through WebViewAssetLoader rather than a file:// URL, so
 * it runs on an https origin. That matters for more than tidiness: a file://
 * page has a null origin, which breaks CORS against the transcription API, and
 * it is not a secure context.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private var pendingStart = false
    /** Title and session typed before Record was pressed, kept while the permission is asked. */
    private var pendingTitle = ""
    private var pendingSession = ""

    private lateinit var imports: File

    private var pageReady = false
    /** A notification asked to open a transcript before the page had loaded. */
    private var pendingOpenJob: String? = null

    private val ui = Handler(Looper.getMainLooper())
    private var queuePushQueued = false

    /** The page's pending <input type="file">, waiting on the picker. */
    private var fileChooser: ValueCallback<Array<Uri>>? = null

    /** The picker opened by the page's own button, rather than by an input. */
    private val pickForBridge = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uris = if (result.resultCode == RESULT_OK) urisFrom(result.data) else emptyList()
        if (uris.isEmpty()) toJs("window.__scribeFileCancelled && window.__scribeFileCancelled()")
        else addToQueue(uris)
    }

    private val pickFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val cb = fileChooser
        fileChooser = null
        // parseResult yields null when the user backed out, and the callback
        // must still be answered — leaving it unanswered wedges the input so
        // every later tap does nothing at all.
        cb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data))
    }

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && pendingStart) beginRecording(pendingTitle, pendingSession) else if (!granted) {
            toJs("window.__scribeError && window.__scribeError(${json("Microphone permission was declined. Scribe cannot record without it.")})")
        }
        pendingStart = false
    }

    private val askNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val mediaPermission
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.READ_MEDIA_AUDIO
                else Manifest.permission.READ_EXTERNAL_STORAGE

    private val askMedia = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) emitRecordings()
        else toJs("window.__scribeNoMediaAccess && window.__scribeNoMediaAccess()")
    }

    /** The same permission, asked for by the "organise my recordings" settings. */
    private val askMediaForLibrary = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) emitLibraryFolders()
        else toJs("window.__scribeNoMediaAccess && window.__scribeNoMediaAccess()")
    }

    /**
     * A file the user chose — normally in Google Drive — that Scribe keeps
     * rewritten with every transcript, so Claude (or anything else that can
     * read their Drive) always has the whole library to work from.
     */
    private val linkDoc = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode != RESULT_OK || uri == null) {
            toJs("window.__scribeDocLinked && window.__scribeDocLinked(null)")
            return@registerForActivityResult
        }
        val kept = runCatching {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }.isSuccess
        if (!kept) {
            Diag.log("link", "no lasting access to $uri")
            toJs(
                "window.__scribeError && window.__scribeError(" +
                    json("That app does not let Scribe keep writing to the file. Choose a file in Google Drive, or use Share instead.") + ")",
            )
            return@registerForActivityResult
        }
        val name = Queue.displayName(this, uri)
        linkPrefs().edit().putString("uri", uri.toString()).putString("name", name).remove("error").apply()
        Diag.log("link", "linked $name")
        // Filled from the library on disk straight away, and after every change.
        Library.scheduleExport()
        toJs("window.__scribeDocLinked && window.__scribeDocLinked(${json(name)})")
    }

    private fun linkPrefs() = getSharedPreferences("scribe-link", MODE_PRIVATE)

    /** The folder the automatic export keeps its files in. */
    private val pickExportFolder = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode != RESULT_OK || uri == null) {
            toJs("window.__scribeExportFolder && window.__scribeExportFolder(null)")
            return@registerForActivityResult
        }
        val kept = runCatching {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }.isSuccess
        if (!kept) {
            toJs("window.__scribeError && window.__scribeError(${json("Scribe could not keep access to that folder. Choose a folder on the phone, or in Google Drive.")})")
            return@registerForActivityResult
        }
        val name = runCatching { DocumentsContract.getTreeDocumentId(uri).substringAfter(':') }.getOrDefault("").ifEmpty { "Chosen folder" }
        Library.setExportFolder(uri, name)
        Diag.log("export", "folder chosen: $name")
        toJs("window.__scribeExportFolder && window.__scribeExportFolder(${json(name)})")
        pushQueue()
    }

    /** Rewrites the linked file. Called from the page's bridge thread, never the UI one. */
    private fun writeLinked(text: String): Boolean {
        val uri = linkPrefs().getString("uri", null)?.let(Uri::parse) ?: return false
        val bytes = text.toByteArray(Charsets.UTF_8)
        val ok = listOf("wt", "w").any { mode ->
            runCatching {
                contentResolver.openOutputStream(uri, mode)?.use { it.write(bytes) } != null
            }.getOrDefault(false)
        }
        linkPrefs().edit().apply {
            if (ok) putLong("written", System.currentTimeMillis()).putInt("bytes", bytes.size).remove("error")
            else putString("error", "Could not write to the file. It may have been deleted or moved; choose it again.")
        }.apply()
        if (!ok) Diag.log("link", "write failed")
        return ok
    }

    /**
     * Saves text as a file in Download/Scribe. A link with a download
     * attribute does nothing inside the app — a WebView has no downloads of
     * its own — so the page's Download buttons come here instead.
     */
    private fun saveToDownloads(name: String, text: String): String? {
        val safe = Naming.fileSafe(name).ifEmpty { "Scribe" } + ".md"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safe)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/markdown")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Scribe/")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return null
            contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            "Download/Scribe/" + (Queue.displayName(this, uri).ifEmpty { safe })
        }.getOrNull()
    }

    /** Renames waiting on the system's "allow Scribe to modify these files?" answer. */
    private var pendingRename: Pair<List<Pair<Job, String>>, Boolean>? = null

    private val askWrite = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val (targets, restore) = pendingRename ?: return@registerForActivityResult
        pendingRename = null
        if (result.resultCode != RESULT_OK) {
            toJs("window.__scribeRenamed && window.__scribeRenamed(0, ${targets.size}, $restore, true)")
            return@registerForActivityResult
        }
        thread(isDaemon = true) {
            val done = Queue.performRenames(targets, restore)
            runOnUiThread { toJs("window.__scribeRenamed && window.__scribeRenamed($done, ${targets.size}, $restore, false)") }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        imports = File(cacheDir, "imports").apply { mkdirs() }

        // The file queue lives on disk; load it and carry on with anything
        // left unfinished by a crash, a reboot or the app being closed.
        Queue.init(this)
        Queue.pageListener = { pushQueue() }
        Queue.duplicateListener = { name, id, status ->
            runOnUiThread {
                toJs("window.__scribeDuplicate && window.__scribeDuplicate(${json(name)}, ${json(id)}, ${json(status)})")
            }
        }

        // A picked recording can be tens of megabytes. Handing that to the page
        // as base64 through the JavaScript bridge would mean holding several
        // copies in memory at once; serving it over the app's own origin lets
        // the page stream it with fetch() instead.
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/imports/", WebViewAssetLoader.InternalStoragePathHandler(this, imports))
            .build()

        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true        // the app keeps sessions in localStorage
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    loader.shouldInterceptRequest(request.url)

                /**
                 * The page's renderer was killed or crashed. Without this the
                 * whole app goes with it — recording included, before. Now the
                 * recording is in its own service and file, so only the page
                 * is rebuilt.
                 */
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    Diag.log("page", "renderer gone (crash=${detail.didCrash()}); reloading")
                    pageReady = false
                    runCatching { (view.parent as? android.view.ViewGroup)?.removeView(view); view.destroy() }
                    ui.post { recreate() }
                    return true
                }

                override fun onPageFinished(view: WebView, url: String) {
                    pageReady = true
                    Diag.log("page", "loaded")
                    pushQueue()
                    pendingOpenJob?.let { id ->
                        pendingOpenJob = null
                        toJs("window.__scribeOpenJob && window.__scribeOpenJob(${json(id)})")
                    }
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    // Only ever the microphone, and only once Android has granted it to us.
                    val wants = request.resources.filter { it == PermissionRequest.RESOURCE_AUDIO_CAPTURE }
                    if (wants.isNotEmpty() && hasMic()) request.grant(wants.toTypedArray()) else request.deny()
                }

                /**
                 * A WebView has no file picker of its own: without this, the
                 * page's file input silently does nothing when tapped.
                 */
                override fun onShowFileChooser(
                    view: WebView,
                    callback: ValueCallback<Array<Uri>>,
                    params: WebChromeClient.FileChooserParams,
                ): Boolean {
                    fileChooser?.onReceiveValue(null)   // abandon any earlier one
                    fileChooser = callback
                    for (action in listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT)) {
                        try {
                            // The page asks for audio, or for a text file (a
                            // Scribe export to restore); offer what it asked for.
                            val wantsText = params.acceptTypes.any { it.contains("text") || it.contains(".md") || it.contains(".txt") }
                            pickFile.launch(if (wantsText) textIntent(action) else pickIntent(action))
                            return true
                        } catch (e: ActivityNotFoundException) {
                            // Try the next one.
                        }
                    }
                    fileChooser = null
                    callback.onReceiveValue(null)
                    toJs("window.__scribeError && window.__scribeError(${json("No app on this phone can pick a file.")})")
                    return false
                }
            }
            addJavascriptInterface(Bridge(), "ScribeNative")
        }
        setContentView(web)
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        // A recreated activity is handed its original intent again; the share
        // in it was already queued the first time round.
        if (savedInstanceState == null) handleShare(intent)
        Queue.resume(this)

        RecordingService.listener = { seg -> deliver(seg) }
        RecordingService.errorListener = { msg ->
            runOnUiThread { toJs("window.__scribeError && window.__scribeError(${json(msg)})") }
        }
        RecordingService.stateListener = { on ->
            runOnUiThread { toJs("window.__scribeState && window.__scribeState($on)") }
            pushQueue()
        }
    }

    /** singleTask means a second share reuses this activity rather than
     *  starting another, so it arrives here instead of onCreate. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    /** Picks the audio out of a share or an open request, if there is one. */
    private fun handleShare(intent: Intent?) {
        if (intent?.action == TranscribeService.ACTION_OPEN) {
            val id = intent.getStringExtra(TranscribeService.EXTRA_JOB) ?: return
            if (pageReady) toJs("window.__scribeOpenJob && window.__scribeOpenJob(${json(id)})") else pendingOpenJob = id
            return
        }
        val uris: List<Uri> = when (intent?.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM),
            )
            Intent.ACTION_SEND_MULTIPLE ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList()
                else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            else -> emptyList()
        }
        Diag.log("share", "${intent?.action} -> ${uris.size} uri(s), pageReady=$pageReady")
        if (uris.isEmpty()) return
        // A share is consumed once; a configuration change or a return to the
        // app must not queue the same files again.
        intent?.action = Intent.ACTION_MAIN

        // Say so immediately, then copy. The queue does not need the page, so
        // a share is never held back waiting for it to load.
        val names = uris.joinToString(", ") { Queue.displayName(this, it) }
        toJs("window.__scribeShareIncoming && window.__scribeShareIncoming(${json(names)}, ${uris.size})")
        addToQueue(uris)
    }

    private fun addToQueue(uris: List<Uri>) {
        Queue.addFiles(this, uris)
        pushQueue()
    }

    /** Repaints the page's queue list, at most four times a second. */
    private fun pushQueue() {
        ui.post {
            if (queuePushQueued) return@post
            queuePushQueued = true
            ui.postDelayed({
                queuePushQueued = false
                if (pageReady) toJs("window.__scribeQueue && window.__scribeQueue(${Queue.snapshot()})")
            }, 250)
        }
    }

    override fun onResume() {
        super.onResume()
        // Only feed the meter while there is a screen to show it on; it is
        // several calls a second into the WebView.
        RecordingService.levelListener = { level, speaking ->
            runOnUiThread { toJs("window.__scribeLevel && window.__scribeLevel($level, $speaking)") }
        }
        // Unfinished files carry on, and the list catches up with whatever
        // happened while the app was away.
        Queue.resume(this)
        if (Queue.organise.auto && hasMediaAccess()) {
            // Recordings made since the app was last open.
            thread(isDaemon = true) {
                Queue.syncLibrary(this)
                Queue.renameWithoutAsking()
                if (Queue.hasUnfinished()) TranscribeService.start(this)
            }
        }
        pushQueue()
        toJs("window.__scribeState && window.__scribeState(${RecordingService.isRunning})")
    }

    override fun onPause() {
        RecordingService.levelListener = null
        super.onPause()
    }

    override fun onDestroy() {
        if (Queue.pageListener != null) Queue.pageListener = null
        Queue.duplicateListener = null
        RecordingService.levelListener = null
        RecordingService.listener = null
        RecordingService.errorListener = null
        RecordingService.stateListener = null
        // The WebView is not destroyed while a recording is running, so the
        // upload loop keeps going; the service owns the microphone either way.
        super.onDestroy()
    }

    private fun hasMic() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun beginRecording(title: String, session: String) {
        RecordingService.start(this, title, session)
        toJs("window.__scribeState && window.__scribeState(true)")
    }

    /**
     * Hands one live-preview piece to the page, to transcribe as you speak.
     * Only a preview: the recording itself is already safe in its own file,
     * so a piece the page is not there to take is simply dropped.
     */
    private fun deliver(seg: RecordingService.Segment) {
        val bytes = runCatching { seg.file.readBytes() }.getOrNull()
        seg.file.delete()
        if (bytes == null || !pageReady) return
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        Diag.segmentsDelivered++
        runOnUiThread {
            toJs("window.__scribeSegment && window.__scribeSegment(${seg.index}, ${seg.startMs}, ${seg.endMs}, ${json(b64)})")
        }
    }

    /** Sends a file to another app through the share sheet. */
    private fun shareFile(f: File, mime: String, title: String) {
        val send = Intent(Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(Intent.EXTRA_SUBJECT, title)
            .putExtra(Intent.EXTRA_STREAM, FileProvider.getUriForFile(this, "$packageName.files", f))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(send, title)) }
            .onFailure { toJs("window.__scribeError && window.__scribeError(${json("No app on this phone can receive a share.")})") }
    }

    /**
     * One export, as the Export screen asked for it. Runs on the bridge's
     * thread; only the share sheet needs the UI one.
     */
    private fun exportFor(optionsJson: String): String {
        val o = runCatching { JSONObject(optionsJson) }.getOrDefault(JSONObject())
        val r = Library.renderFor(optionsJson)
        val out = JSONObject().put("count", r.count).put("name", r.name)
        if (r.count == 0) return out.put("ok", false).put("error", "Nothing to export: no finished transcriptions match.").toString()
        when (o.optString("action", "share")) {
            "text" -> out.put("ok", true).put("text", String(r.bytes, Charsets.UTF_8))
            "save" -> {
                val where = Library.save(r)
                out.put("ok", where != null).put("where", where ?: JSONObject.NULL)
                if (where == null) out.put("error", "Could not save the file. Choose an export folder in Settings and try again.")
            }
            else -> {
                val f = Library.shareFile(r)
                runOnUiThread { shareFile(f, r.mime, r.name) }
                out.put("ok", true)
            }
        }
        Diag.log("export", "${o.optString("scope", "all")} ${o.optString("format", "md")} ${o.optString("action", "share")}: ${r.count}")
        return out.toString()
    }

    /** Builds the picker intent, preferring the Storage Access Framework. */
    private fun pickIntent(action: String) = Intent(action).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        // Filtering strictly on audio/* greys out recordings saved with a
        // vague type, which is common enough to look like a broken picker.
        type = "*/*"
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        putExtra(
            Intent.EXTRA_MIME_TYPES,
            arrayOf("audio/*", "video/mp4", "application/ogg", "application/octet-stream"),
        )
    }

    /** For restoring a Scribe export: Drive and file managers label .md files variously. */
    private fun textIntent(action: String) = Intent(action).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/*", "application/octet-stream"))
    }

    /** A result may carry one uri in the data, or several in the clip data. */
    private fun urisFrom(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        intent.clipData?.let { clip ->
            return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        }
        return listOfNotNull(intent.data)
    }

    private fun launchPicker(): Boolean {
        for (action in listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT)) {
            try {
                pickForBridge.launch(pickIntent(action))
                return true
            } catch (e: ActivityNotFoundException) {
                // Try the next one: a few devices ship without one or the other.
            }
        }
        return false
    }

    private fun hasMediaAccess() =
        ContextCompat.checkSelfPermission(this, mediaPermission) == PackageManager.PERMISSION_GRANTED

    /**
     * Lists the audio already on the phone so the app can show its own
     * chooser. The system document picker is one component among many on a
     * given device and can be absent, replaced or simply uncooperative;
     * reading MediaStore does not depend on any of that.
     */
    private fun emitRecordings() {
        thread(isDaemon = true) {
            val out = JSONArray()
            runCatching {
                val cols = arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.DISPLAY_NAME,
                    MediaStore.Audio.Media.SIZE,
                    MediaStore.Audio.Media.DURATION,
                )
                contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    cols, null, null,
                    "${MediaStore.Audio.Media.DATE_ADDED} DESC",
                )?.use { c ->
                    while (c.moveToNext() && out.length() < 300) {
                        out.put(
                            JSONObject()
                                .put("id", c.getLong(0).toString())
                                .put("name", c.getString(1) ?: "recording")
                                .put("size", c.getLong(2))
                                .put("duration", c.getLong(3)),
                        )
                    }
                }
            }
            runOnUiThread { toJs("window.__scribeRecordings && window.__scribeRecordings($out)") }
        }
    }

    private fun emitLibraryFolders() {
        thread(isDaemon = true) {
            val json = Queue.libraryFolders(this)
            runOnUiThread { toJs("window.__scribeLibraryFolders && window.__scribeLibraryFolders($json)") }
        }
    }

    /**
     * Renames recordings in the phone's library. With "all files access" it
     * just does it; otherwise Android shows one dialog for the whole batch.
     */
    private fun renameOnPhone(restore: Boolean) {
        val targets = Queue.renameTargets(restore)
        if (targets.isEmpty()) {
            toJs("window.__scribeRenamed && window.__scribeRenamed(0, 0, $restore, false)")
            return
        }
        if (Queue.hasAllFilesAccess()) {
            thread(isDaemon = true) {
                val done = Queue.performRenames(targets, restore)
                runOnUiThread { toJs("window.__scribeRenamed && window.__scribeRenamed($done, ${targets.size}, $restore, false)") }
            }
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            toJs("window.__scribeError && window.__scribeError(${json("Renaming other apps' recordings needs Android 11 or newer.")})")
            return
        }
        try {
            val request = MediaStore.createWriteRequest(contentResolver, targets.map { Uri.parse(it.first.mediaUri) })
            pendingRename = targets to restore
            askWrite.launch(IntentSenderRequest.Builder(request.intentSender).build())
        } catch (e: Exception) {
            pendingRename = null
            toJs("window.__scribeError && window.__scribeError(${json("Android would not let Scribe ask to rename these files: ${e.message}")})")
        }
    }

    private fun batteryUnrestricted(): Boolean =
        (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    /**
     * Shares a transcript. Short ones go as plain text; a long lecture is far
     * past what an intent can carry, so it goes as a file instead.
     */
    private fun shareOut(title: String, text: String) {
        val send = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_SUBJECT, title)
        if (text.length < 60_000) {
            send.type = "text/plain"
            send.putExtra(Intent.EXTRA_TEXT, text)
        } else {
            val dir = File(cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            val safe = title.filter { it.isLetterOrDigit() || it == ' ' || it == '-' }.trim().take(60).ifEmpty { "transcript" }
            val f = File(dir, "$safe.md")
            f.writeText(text)
            send.type = "text/plain"
            send.putExtra(Intent.EXTRA_STREAM, FileProvider.getUriForFile(this, "$packageName.files", f))
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(send, title)) }
            .onFailure { toJs("window.__scribeError && window.__scribeError(${json("No app on this phone can receive a share.")})") }
    }

    private fun toJs(script: String) {
        runCatching { web.evaluateJavascript(script, null) }
    }

    /** JSON-quotes a string so it is safe to paste into evaluateJavascript. */
    private fun json(value: String): String = JSONObject.quote(value)

    private inner class Bridge {
        @JavascriptInterface
        fun isNative(): Boolean = true

        @JavascriptInterface
        fun isRecording(): Boolean = RecordingService.isRunning

        @JavascriptInterface
        fun startRecording() = startRecordingWith("", "")

        /** Starts recording; [title] and [session] are optional, typed before pressing Record. */
        @JavascriptInterface
        fun startRecordingWith(title: String, session: String) {
            runOnUiThread {
                if (hasMic()) beginRecording(title, session)
                else {
                    pendingStart = true; pendingTitle = title; pendingSession = session
                    askMic.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }

        /** The recording being made right now, if any. */
        @JavascriptInterface
        fun recordingJobId(): String = RecordingService.currentJobId ?: ""

        /* ── the library: every finished transcription, kept on disk ── */

        @JavascriptInterface
        fun libraryInfo(): String = Library.libraryInfo()

        @JavascriptInterface
        fun jobNotes(id: String): String = Library.notesJson(id)

        /** An edit made in the app (corrected text, notes), so exports have it too. */
        @JavascriptInterface
        fun updateTranscript(id: String, json: String): Boolean = Library.updateTranscript(id, json)

        @JavascriptInterface
        fun renameRecording(id: String, title: String): Boolean = Library.rename(id, title).also { pushQueue() }

        @JavascriptInterface
        fun setSession(idsJson: String, session: String): Int = Library.setSession(idsJson, session).also { pushQueue() }

        /** Summary and key points for every transcription that has none yet. */
        @JavascriptInterface
        fun analyseAll(): Int = Library.analyseAll().also { pushQueue() }

        /** Recordings recovered after the app was closed while recording. */
        @JavascriptInterface
        fun recoveredReport(): String = Library.recoveredReport()

        /* ── export ── */

        /** {scope: all|session|range|ids, format: md|txt|docx, action: share|save|text, ...} */
        @JavascriptInterface
        fun exportFile(optionsJson: String): String = exportFor(optionsJson)

        @JavascriptInterface
        fun exportStatus(): String = Library.exportSettings()

        @JavascriptInterface
        fun setExportSettings(json: String) { Library.setExportSettings(json); pushQueue() }

        @JavascriptInterface
        fun chooseExportFolder() {
            runOnUiThread {
                try {
                    pickExportFolder.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
                    ))
                } catch (e: ActivityNotFoundException) {
                    toJs("window.__scribeError && window.__scribeError(${json("No app on this phone can choose a folder.")})")
                }
            }
        }

        /** Rewrites the automatic export (and the linked Drive file) now. @return how many transcriptions. */
        @JavascriptInterface
        fun exportNow(): Int = Library.exportNow()

        /** Shares the whole library, as the automatic export has it. */
        @JavascriptInterface
        fun shareLatestExport(): String =
            exportFor(JSONObject().put("scope", "all").put("format", Library.formats().first()).put("action", "share").toString())

        /** Opens the system picker directly, without going through the page's
         *  file input — which is inert in a WebView unless the host handles it,
         *  and is the part most likely to misbehave. */
        @JavascriptInterface
        fun pickFile() {
            runOnUiThread {
                if (!launchPicker()) {
                    toJs("window.__scribeError && window.__scribeError(${json("No app on this phone can pick a file.")})")
                }
            }
        }

        /** Ask for the phone's own list of recordings. */
        @JavascriptInterface
        fun listRecordings() {
            runOnUiThread {
                if (hasMediaAccess()) emitRecordings() else askMedia.launch(mediaPermission)
            }
        }

        /** Import entries from that list — one id, or a JSON array of them. */
        @JavascriptInterface
        fun openRecordings(idsJson: String) {
            runOnUiThread {
                val ids = runCatching {
                    val a = JSONArray(idsJson)
                    (0 until a.length()).mapNotNull { a.optString(it).toLongOrNull() }
                }.getOrDefault(emptyList())
                if (ids.isEmpty()) return@runOnUiThread
                addToQueue(ids.map { ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, it) })
            }
        }

        @JavascriptInterface
        fun openRecording(id: String) = openRecordings("[\"$id\"]")

        /** The page has finished with a copied file, so it can go. */
        @JavascriptInterface
        fun releaseImport(name: String) {
            // Constrain to our own directory: the name comes back through
            // JavaScript and must not be able to point anywhere else.
            val safe = File(imports, File(name).name)
            if (safe.parentFile == imports) safe.delete()
        }

        /** Everything the native side knows about this session, as JSON. */
        @JavascriptInterface
        fun diagnostics(): String = Diag.snapshot(
            mapOf(
                "micPermission" to hasMic(),
                "mediaPermission" to hasMediaAccess(),
                "pageReady" to pageReady,
                "pendingShare" to 0,
                "importsDir" to (if (::imports.isInitialized) imports.listFiles()?.size ?: 0 else -1),
                "queueJobs" to Queue.store.all().size,
                "queueOpen" to Queue.store.all().count { !Status.finished(it.status) },
                "queueRunning" to Queue.runner.isRunning,
                "batteryUnrestricted" to batteryUnrestricted(),
            ),
        )

        /* ── the file queue ── */

        /** The whole list, as JSON. The page also gets this pushed on every change. */
        @JavascriptInterface
        fun queueSnapshot(): String = Queue.snapshot()

        /** One file's transcript so far — complete when it is done, partial while it runs. */
        @JavascriptInterface
        fun jobSegments(id: String): String = Queue.segmentsJson(id)

        @JavascriptInterface
        fun cancelJob(id: String) = Queue.runner.cancel(id)

        @JavascriptInterface
        fun retryJob(id: String) {
            Queue.runner.retry(id)
            Queue.resume(this@MainActivity)
        }

        @JavascriptInterface
        fun moveJob(id: String, delta: Int) = Queue.move(id, delta)

        /** Forgets a file entirely, so sharing it again transcribes it again. */
        @JavascriptInterface
        fun removeJob(id: String) = Queue.remove(id)

        @JavascriptInterface
        fun clearFinished() = Queue.clearFinished()

        /** The page has copied a finished transcript into its library. */
        @JavascriptInterface
        fun markImported(id: String) = Queue.markImported(id)

        @JavascriptInterface
        fun setQueueSettings(json: String) = Queue.applySettings(this@MainActivity, json)

        /* ── the Groq key, kept in the Android Keystore rather than in the page ── */

        @JavascriptInterface
        fun setKey(key: String): Boolean = Queue.setKey(this@MainActivity, key)

        @JavascriptInterface
        fun getKey(): String = Queue.getKey(this@MainActivity)

        /* ── the on-device engine ── */

        @JavascriptInterface
        fun downloadModel(id: String): Boolean = Queue.local.download(id).also { pushQueue() }

        @JavascriptInterface
        fun deleteModel() { Queue.local.deleteModel(); pushQueue() }

        /* ── odds and ends ── */

        /** Hands text to another app through the share sheet. */
        @JavascriptInterface
        fun shareText(title: String, text: String) {
            runOnUiThread { shareOut(title, text) }
        }

        @JavascriptInterface
        fun isBatteryUnrestricted(): Boolean = batteryUnrestricted()

        /* ── a file in Google Drive Claude can read ── */

        /** Asks where to keep the always-up-to-date transcripts file. */
        @JavascriptInterface
        fun linkDocument() {
            runOnUiThread {
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/markdown")
                    .putExtra(Intent.EXTRA_TITLE, "Scribe transcripts.md")
                try { linkDoc.launch(i) } catch (e: ActivityNotFoundException) {
                    toJs("window.__scribeError && window.__scribeError(${json("No app on this phone can create the file.")})")
                }
            }
        }

        @JavascriptInterface
        fun unlinkDocument() {
            linkPrefs().getString("uri", null)?.let { u ->
                runCatching {
                    contentResolver.releasePersistableUriPermission(
                        Uri.parse(u), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
            }
            linkPrefs().edit().clear().apply()
        }

        @JavascriptInterface
        fun linkedDocument(): String {
            val p = linkPrefs()
            return JSONObject()
                .put("linked", p.contains("uri"))
                .put("name", p.getString("name", ""))
                .put("written", p.getLong("written", 0))
                .put("bytes", p.getInt("bytes", 0))
                .put("error", p.getString("error", null) ?: JSONObject.NULL)
                .toString()
        }

        @JavascriptInterface
        fun writeLinkedDocument(text: String): Boolean = writeLinked(text)

        /** @return where it was saved, or null. */
        @JavascriptInterface
        fun saveToDownloads(name: String, text: String): String? = this@MainActivity.saveToDownloads(name, text)

        /* ── organising the phone's recordings ── */

        /** Folders with audio in them; answered through __scribeLibraryFolders. */
        @JavascriptInterface
        fun libraryFolders() {
            runOnUiThread {
                if (hasMediaAccess()) emitLibraryFolders() else askMediaForLibrary.launch(mediaPermission)
            }
        }

        @JavascriptInterface
        fun setOrganise(json: String) = Queue.applyOrganise(this@MainActivity, json)

        /** A recording made in Scribe and transcribed by the page: name it with the rest. */
        @JavascriptInterface
        fun adoptTranscript(id: String, title: String, startedAt: Double, durationMs: Double, segmentsJson: String, metaJson: String): Boolean =
            Queue.adoptTranscript(this@MainActivity, id, title, startedAt.toLong(), durationMs.toLong(), segmentsJson, metaJson)

        @JavascriptInterface
        fun knownIds(): String = Queue.knownIds()

        /** Where the recorder folders are and whether Scribe can read them. */
        @JavascriptInterface
        fun probeRecorder(): String = RecorderLibrary.probe(this@MainActivity).toString()

        @JavascriptInterface
        fun namedJobs(): String = Queue.namedJobs()

        @JavascriptInterface
        fun retryNaming() = Queue.retryNaming()

        /** Gives the files on the phone their new names (or, with restore, their old ones). */
        @JavascriptInterface
        fun renameOnPhone(restore: Boolean) {
            runOnUiThread { renameOnPhone(restore) }
        }

        @JavascriptInterface
        fun hasAllFilesAccess(): Boolean = Queue.hasAllFilesAccess()

        /** "All files access" lets Scribe rename recordings as they are named, without asking each time. */
        @JavascriptInterface
        fun requestAllFilesAccess() {
            runOnUiThread {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@runOnUiThread
                val direct = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
                try { startActivity(direct) } catch (e: Exception) {
                    runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                }
            }
        }

        /** Asks to be left alone by battery optimisation, which on some phones stops background work. */
        @JavascriptInterface
        fun openBatterySettings() {
            runOnUiThread {
                val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                try { startActivity(direct) } catch (e: Exception) {
                    runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                }
            }
        }

        @JavascriptInterface
        fun stopRecording() {
            runOnUiThread {
                RecordingService.stop(this@MainActivity)
                toJs("window.__scribeState && window.__scribeState(false)")
            }
        }

        /** Forgets the export folder; the automatic export stops. */
        @JavascriptInterface
        fun clearExportFolder() {
            getSharedPreferences("scribe-export", MODE_PRIVATE).getString("tree", null)?.let { u ->
                runCatching {
                    contentResolver.releasePersistableUriPermission(
                        Uri.parse(u), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
            }
            getSharedPreferences("scribe-export", MODE_PRIVATE).edit().remove("tree").remove("treeName").putBoolean("auto", false).apply()
            pushQueue()
        }
    }
}
