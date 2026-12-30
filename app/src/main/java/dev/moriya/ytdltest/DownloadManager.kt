package dev.moriya.ytdltest

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File

enum class DlStatus { QUEUED, RUNNING, DONE, FAILED, NO_SINGLE, CANCELLED }

data class DlState(
    val videoId: String,
    val status: DlStatus,
    val percent: Double = 0.0,
    val phase: String? = null,
    val startedAtMs: Long = 0,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    val speedBps: Double = 0.0,
    val formatLabel: String? = null,
    val filesize: Long = 0,
    val path: String? = null,
    val elapsedSec: Double = 0.0,
    val avgSpeedBps: Double = 0.0,
    val errorText: String? = null,
    val formatsTable: String? = null,
    val log: String? = null,
    val title: String? = null,
    val channelName: String? = null,
    /** MediaStore Uri once the file is published (v0.1.9); [path]
     * then holds the human-readable "Movies/YT Offline/…" path. */
    val mediaUri: String? = null,
    /** Whether the published file is still on the device (v0.1.23).
     * The DONE flag is durable -- it survives the file being deleted
     * (e.g. watched, then deleted) -- but this says whether the file
     * itself is still saved. Seeded true at load; corrected by the
     * startup reconciliation. */
    val filePresent: Boolean = false,
)

/** Download manager. The queue itself is in-memory (a persistent
 * queue is the main app's concern), but completed downloads are
 * recorded durably (DownloadedStore, v0.1.11) so their DONE flag
 * survives restarts.
 *
 * Continuous-selection semantics: enqueue() never blocks the UI. At most
 * [maxParallel] downloads run at once -- that number is the only knob,
 * adjustable live from the main screen; the rest wait as QUEUED and
 * start automatically as slots free up.
 *
 * UI non-blocking rules (v0.1.7, after continuous selection felt heavy
 * on device): listeners are notified WITH the changed video id (null =
 * everything) so screens refresh only the affected row instead of
 * rebinding the whole list; the progress poller reads only the tail of
 * each log file; and the cancel-flag file writes/deletes run on a
 * background IO executor, never on the caller's (UI) thread. */
object DownloadManager {
    @Volatile var maxParallel: Int = 4

    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()
    private val states = LinkedHashMap<String, DlState>()
    private val pending = ArrayDeque<String>()
    private var running = 0
    private val listeners = mutableListOf<(String?) -> Unit>()
    private val ioExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "dl-flag-io").apply { isDaemon = true }
    }
    @Volatile private var dlDir: File? = null
    @Volatile private var pollerStarted = false
    @Volatile private var appContext: android.content.Context? = null
    /** Durable downloaded records (v0.1.11), mirrored into [states]
     * as DONE entries so the feed's downloaded flag survives feed
     * refreshes and process restarts. Guarded by [lock]. */
    private val records = LinkedHashMap<String, DownloadedStore.Record>()

    fun init(dir: File, ctx: android.content.Context? = null) {
        dlDir = dir
        if (ctx != null) appContext = ctx.applicationContext
        // Seed DONE states from the durable record, then reconcile
        // file presence off-thread (v0.1.23: the record -- and its
        // green 完了 -- stays even if the file was deleted; only the
        // filePresent flag is corrected).
        val loaded = DownloadedStore.load(dir)
        synchronized(lock) {
            for (r in loaded) {
                records[r.videoId] = r
                if (states[r.videoId] == null) states[r.videoId] = r.toState()
            }
        }
        val c = appContext
        if (c != null && loaded.isNotEmpty()) {
            ioExec.execute { reconcileRecords(c) }
        }
        if (!pollerStarted) {
            pollerStarted = true
            Thread {
                while (true) {
                    try { pollProgress() } catch (e: Exception) { /* best-effort */ }
                    Thread.sleep(600)
                }
            }.apply { isDaemon = true; name = "dl-progress-poller" }.start()
        }
    }

    private fun DownloadedStore.Record.toState(): DlState = DlState(
        videoId = videoId,
        status = DlStatus.DONE,
        percent = 100.0,
        startedAtMs = downloadedAtMs,
        formatLabel = formatLabel,
        filesize = filesize,
        path = path,
        mediaUri = mediaUri,
        title = title,
        channelName = channelName,
        // Seeded present; reconcileRecords() corrects it shortly
        // after startup if the file is actually gone.
        filePresent = true,
    )

    /** Records a finished download durably. Call on ioExec: it
     * rewrites the (small) records file. */
    private fun persistRecord(state: DlState) {
        val dir = dlDir ?: return
        val rec = DownloadedStore.Record(
            videoId = state.videoId,
            title = state.title,
            channelName = state.channelName,
            formatLabel = state.formatLabel,
            filesize = state.filesize,
            path = state.path,
            mediaUri = state.mediaUri,
            downloadedAtMs = System.currentTimeMillis(),
        )
        val snapshot = synchronized(lock) {
            records[state.videoId] = rec
            records.values.toList()
        }
        try {
            DownloadedStore.save(dir, snapshot)
        } catch (e: Exception) {
            android.util.Log.w("DownloadManager", "record save failed", e)
        }
    }

    /** Corrects [DlState.filePresent] per record (v0.1.23): for
     * published files, one MediaStore query over our relative path
     * (indexed, O(1) round trips regardless of file count); for
     * internal files, an existence check. Records are NEVER deleted
     * here -- a file deleted after being watched keeps its durable
     * 完了 flag; only the presence icon goes away. Runs on ioExec at
     * startup. Notifies listeners if any presence changed, so feed
     * rows refresh their icon. */
    private fun reconcileRecords(ctx: android.content.Context) {
        val existingIds = HashSet<Long>()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            try {
                ctx.contentResolver.query(
                    android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(android.provider.MediaStore.Video.Media._ID),
                    "${android.provider.MediaStore.Video.Media.RELATIVE_PATH} = ?" +
                        " OR ${android.provider.MediaStore.Video.Media.RELATIVE_PATH} = ?",
                    arrayOf(Publisher.RELATIVE_PATH, Publisher.RELATIVE_PATH + "/"),
                    null,
                )?.use { c ->
                    while (c.moveToNext()) existingIds.add(c.getLong(0))
                }
            } catch (e: Exception) {
                // If the query itself fails, trust the seeded
                // filePresent=true rather than hiding icons on a
                // transient error.
                android.util.Log.w("DownloadManager", "reconcile query failed", e)
                return
            }
        }
        val snapshot = synchronized(lock) { records.values.toList() }
        var changed = false
        synchronized(lock) {
            for (r in snapshot) {
                val present = if (r.mediaUri != null) {
                    val id = r.mediaUri.substringAfterLast('/').toLongOrNull()
                    id != null && id in existingIds
                } else {
                    r.path != null && File(r.path).exists()
                }
                val st = states[r.videoId]
                if (st != null && st.status == DlStatus.DONE && st.filePresent != present) {
                    states[r.videoId] = st.copy(filePresent = present)
                    changed = true
                }
            }
        }
        if (changed) notifyListeners(null)
    }

    fun addListener(l: (String?) -> Unit) { synchronized(lock) { listeners.add(l) } }
    fun removeListener(l: (String?) -> Unit) { synchronized(lock) { listeners.remove(l) } }

    private fun notifyListeners(changedId: String? = null) {
        val copy = synchronized(lock) { listeners.toList() }
        main.post { copy.forEach { it(changedId) } }
    }

    fun state(videoId: String): DlState? = synchronized(lock) { states[videoId] }

    /** True while anything is queued or running (drives the
     * foreground service's lifetime). */
    fun hasActive(): Boolean = synchronized(lock) {
        states.values.any { it.status == DlStatus.QUEUED || it.status == DlStatus.RUNNING }
    }

    /** (running, queued) counts for the service notification. */
    fun activeCounts(): Pair<Int, Int> = synchronized(lock) {
        var r = 0; var q = 0
        for (s in states.values) {
            when (s.status) {
                DlStatus.RUNNING -> r++
                DlStatus.QUEUED -> q++
                else -> { }
            }
        }
        r to q
    }

    /** Byte-weighted progress across running downloads, or null when
     * no running download knows its total size yet. */
    fun aggregatePercent(): Double? = synchronized(lock) {
        var dl = 0L; var tot = 0L
        for (s in states.values) {
            if (s.status == DlStatus.RUNNING && s.totalBytes > 0) {
                dl += s.downloadedBytes; tot += s.totalBytes
            }
        }
        if (tot > 0) dl * 100.0 / tot else null
    }

    /** Starts the foreground service if downloads are active. Called
     * from enqueue/pump, i.e. always while the app is in the
     * foreground (Android 12+ forbids FGS starts from the background;
     * downloads here are only ever started by user interaction). The
     * service stops itself when the queue drains. */
    private fun ensureService() {
        val ctx = appContext ?: return
        if (!hasActive()) return
        try {
            androidx.core.content.ContextCompat.startForegroundService(
                ctx, android.content.Intent(ctx, DownloadService::class.java)
            )
        } catch (e: Exception) { /* best-effort: downloads still run in-process */ }
    }

    fun applyMaxParallel(n: Int) {
        synchronized(lock) { maxParallel = n.coerceIn(1, 16) }
        pump()
        notifyListeners()
    }

    fun enqueue(v: Video) {
        synchronized(lock) {
            val cur = states[v.id]
            if (cur != null && cur.status in
                setOf(DlStatus.QUEUED, DlStatus.RUNNING, DlStatus.DONE)
            ) return
            states[v.id] = DlState(
                v.id, DlStatus.QUEUED, title = v.title,
                channelName = v.channelName,
                startedAtMs = System.currentTimeMillis(),
            )
            pending.addLast(v.id)
        }
        // A stale cancel flag from a previous run must not kill this one;
        // dl.py also clears it at start, but the flag is ours to own.
        // File IO runs on the IO executor, not the caller's thread.
        val dir = dlDir
        if (dir != null) ioExec.execute { File(dir, "${v.id}.cancel").delete() }
        notifyListeners(v.id)
        pump()
        ensureService()
    }

    /** Stop a queued or running download (Yosuke's request, 2026-11-28).
     * Queued items are dropped at once. Running items are stopped
     * cooperatively: dl.py polls the <id>.cancel flag in its progress
     * hook and at phase boundaries, deletes the .part file and returns
     * status "cancelled"; until that lands the state stays RUNNING with
     * phase "stopping" so the UI can show the stop is in flight. A stop
     * requested during the extraction phase takes effect when extraction
     * returns -- yt-dlp offers no hook to interrupt it sooner. */
    fun cancel(videoId: String) {
        var changed = false
        synchronized(lock) {
            val cur = states[videoId] ?: return
            when (cur.status) {
                DlStatus.QUEUED -> {
                    pending.remove(videoId)
                    states[videoId] = cur.copy(status = DlStatus.CANCELLED)
                    changed = true
                }
                DlStatus.RUNNING -> {
                    val dir = dlDir
                    if (dir != null) ioExec.execute {
                        try { File(dir, "$videoId.cancel").writeText("1") } catch (e: Exception) { }
                    }
                    states[videoId] = cur.copy(phase = "stopping")
                    changed = true
                }
                else -> { }
            }
        }
        if (changed) notifyListeners(videoId)
    }

    fun cancelQueued(videoId: String) {
        synchronized(lock) {
            val cur = states[videoId] ?: return
            if (cur.status != DlStatus.QUEUED) return
            pending.remove(videoId)
            states.remove(videoId)
        }
        notifyListeners(videoId)
    }

    private fun pump() {
        while (true) {
            val next: String = synchronized(lock) {
                if (running >= maxParallel || pending.isEmpty()) return
                running++
                val id = pending.removeFirst()
                states[id] = states[id]!!.copy(status = DlStatus.RUNNING)
                id
            }
            notifyListeners(next)
            startDownload(next)
        }
    }

    private fun startDownload(videoId: String) {
        Dl.download(videoId) { root -> finishDownload(videoId, root) }
    }

    private fun finishDownload(videoId: String, root: JSONObject) {
            val dir0 = dlDir
            if (dir0 != null) ioExec.execute { File(dir0, "$videoId.cancel").delete() }
            val data = root.optJSONObject("data") ?: JSONObject()
            val okFlag = root.optBoolean("ok")
            val prevStarted = synchronized(lock) { states[videoId]?.startedAtMs ?: 0 }

            // v0.1.9: a completed download is published (metadata
            // embed + MediaStore) before it becomes DONE. That is
            // file IO, so it runs on the IO executor while the slot
            // stays occupied and the state shows a "publishing"
            // phase; the DONE transition happens when it returns.
            val rawPath = if (data.isNull("path")) null else data.optString("path")
            if (okFlag && data.optString("status") == "ok" &&
                !rawPath.isNullOrBlank() && appContext != null
            ) {
                val prevTitle = synchronized(lock) { states[videoId]?.title }
                val prevChannel = synchronized(lock) { states[videoId]?.channelName }
                synchronized(lock) {
                    val cur = states[videoId]
                    if (cur != null) {
                        states[videoId] = cur.copy(phase = "publishing", percent = 100.0)
                    }
                }
                notifyListeners(videoId)
                val ctx = appContext!!
                ioExec.execute {
                    val pub = try {
                        Publisher.publish(
                            ctx, File(rawPath), videoId, data, prevTitle, prevChannel,
                        )
                    } catch (e: Exception) {
                        android.util.Log.w("DownloadManager", "publish failed", e)
                        null
                    }
                    val done = DlState(
                        videoId = videoId,
                        status = DlStatus.DONE,
                        startedAtMs = prevStarted,
                        percent = 100.0,
                        formatLabel = formatLabel(data),
                        filesize = data.optLong("filesize"),
                        path = pub?.displayPath ?: rawPath,
                        mediaUri = pub?.mediaUri,
                        elapsedSec = data.optDouble("elapsed_sec"),
                        avgSpeedBps = data.optDouble("avg_speed_bps"),
                        formatsTable = data.optString("formats_table"),
                        log = data.optString("log"),
                        title = prevTitle,
                        channelName = prevChannel,
                        filePresent = true,
                    )
                    synchronized(lock) {
                        states[videoId] = done
                        running = (running - 1).coerceAtLeast(0)
                    }
                    persistRecord(done)
                    notifyListeners(videoId)
                    pump()
                }
                return
            }

            val newState = if (okFlag) {
                when (data.optString("status")) {
                    "cancelled" -> DlState(
                        videoId = videoId,
                        status = DlStatus.CANCELLED,
                        startedAtMs = prevStarted,
                        elapsedSec = data.optDouble("elapsed_sec"),
                        formatsTable = data.optString("formats_table"),
                        log = data.optString("log"),
                        title = synchronized(lock) { states[videoId]?.title },
                    )
                    "ok" -> DlState(
                        videoId = videoId,
                        status = DlStatus.DONE,
                        startedAtMs = prevStarted,
                        percent = 100.0,
                        formatLabel = formatLabel(data),
                        filesize = data.optLong("filesize"),
                        path = if (data.isNull("path")) null else data.optString("path"),
                        elapsedSec = data.optDouble("elapsed_sec"),
                        avgSpeedBps = data.optDouble("avg_speed_bps"),
                        formatsTable = data.optString("formats_table"),
                        log = data.optString("log"),
                        title = synchronized(lock) { states[videoId]?.title },
                        // Non-publish path (no app context): the file
                        // itself was just written, so it is present.
                        filePresent = true,
                    )
                    else -> DlState(
                        videoId = videoId,
                        status = DlStatus.NO_SINGLE,
                        startedAtMs = prevStarted,
                        formatLabel = "単一ファイル形式なし（360p以下）",
                        elapsedSec = data.optDouble("elapsed_sec"),
                        formatsTable = data.optString("formats_table"),
                        log = data.optString("log"),
                        title = synchronized(lock) { states[videoId]?.title },
                    )
                }
            } else {
                val e = root.optJSONObject("error")
                val errText = buildString {
                    append("${e?.optString("type") ?: "Error"}: ${e?.optString("message") ?: ""}")
                    val tb = e?.optString("traceback")
                    if (!tb.isNullOrBlank()) append("\n\n").append(tb)
                }
                DlState(
                    videoId = videoId,
                    status = DlStatus.FAILED,
                    startedAtMs = prevStarted,
                    elapsedSec = data.optDouble("elapsed_sec"),
                    errorText = errText,
                    formatsTable = data.optString("formats_table"),
                    log = data.optString("log"),
                    title = synchronized(lock) { states[videoId]?.title },
                )
            }
            synchronized(lock) {
                states[videoId] = newState
                running = (running - 1).coerceAtLeast(0)
            }
            if (newState.status == DlStatus.DONE) {
                ioExec.execute { persistRecord(newState) }
            }
            notifyListeners(videoId)
            pump()
    }

    private fun formatLabel(data: JSONObject): String {
        val h = data.optInt("height")
        val res = if (h > 0) "${data.optInt("width")}x$h" else ""
        return "format ${data.optString("format_id")} / ${data.optString("ext")} $res"
    }

    /** Reads the per-video progress JSON files dl.py writes and folds
     * them into the RUNNING states. Also folds in the live log file
     * dl.py streams (<id>.log.txt, tail only) so the detail screen can
     * show what the engine is doing during the slow start-up phase,
     * and the phase name from the progress JSON -- unless a stop is
     * already in flight, whose "stopping" phase wins. */
    private fun pollProgress() {
        val dir = dlDir ?: return
        val runningIds = synchronized(lock) {
            states.values.filter { it.status == DlStatus.RUNNING }.map { it.videoId }
        }
        val changedIds = mutableListOf<String>()
        for (id in runningIds) {
            var phase: String? = null
            var percent: Double? = null
            var downloaded = 0L
            var total = 0L
            var speed = 0.0
            val pf = File(dir, "$id.progress.json")
            if (pf.exists()) {
                try {
                    val o = JSONObject(pf.readText())
                    phase = o.optString("status").ifBlank { null }
                    percent = o.optDouble("percent", Double.NaN)
                        .takeUnless { it.isNaN() }
                    downloaded = o.optLong("downloaded_bytes", 0)
                    total = o.optLong("total_bytes", 0)
                    speed = o.optDouble("speed", 0.0)
                } catch (e: Exception) { /* partial write; next poll retries */ }
            }
            var liveLog: String? = null
            val lf = File(dir, "$id.log.txt")
            if (lf.exists()) {
                try {
                    liveLog = readTail(lf, 12000)
                } catch (e: Exception) { /* best-effort */ }
            }
            if (phase == null && liveLog == null) continue
            synchronized(lock) {
                val cur = states[id] ?: return@synchronized
                if (cur.status != DlStatus.RUNNING) return@synchronized
                val next = cur.copy(
                    phase = if (cur.phase == "stopping") "stopping" else phase ?: cur.phase,
                    percent = percent ?: cur.percent,
                    downloadedBytes = if (downloaded > 0) downloaded else cur.downloadedBytes,
                    totalBytes = if (total > 0) total else cur.totalBytes,
                    speedBps = if (speed > 0) speed else cur.speedBps,
                    log = liveLog ?: cur.log,
                )
                if (next != cur) {
                    states[id] = next
                    changedIds.add(id)
                }
            }
        }
        for (id in changedIds) notifyListeners(id)
    }

    /** Reads at most the last [maxChars] characters of [f] without
     * loading the whole file (the poller runs every 600 ms per running
     * download; the log files grow to tens of KB). */
    private fun readTail(f: File, maxChars: Int): String {
        val len = f.length()
        if (len == 0L) return ""
        val bytesToRead = minOf(len, (maxChars * 2).toLong())
        java.io.RandomAccessFile(f, "r").use { raf ->
            raf.seek(len - bytesToRead)
            val buf = ByteArray(bytesToRead.toInt())
            raf.readFully(buf)
            val text = String(buf, Charsets.UTF_8)
            return if (text.length > maxChars) text.takeLast(maxChars) else text
        }
    }
}
