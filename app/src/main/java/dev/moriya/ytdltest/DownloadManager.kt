package dev.moriya.ytdltest

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File

enum class DlStatus { QUEUED, RUNNING, DONE, FAILED, NO_SINGLE }

data class DlState(
    val videoId: String,
    val status: DlStatus,
    val percent: Double = 0.0,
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
)

/** In-memory download manager (the persistent ContentProvider queue of
 * the main app is out of scope for this test app).
 *
 * Continuous-selection semantics: enqueue() never blocks the UI. At most
 * [maxParallel] downloads run at once -- that number is the only knob,
 * adjustable live from the main screen; the rest wait as QUEUED and
 * start automatically as slots free up. */
object DownloadManager {
    @Volatile var maxParallel: Int = 4

    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()
    private val states = LinkedHashMap<String, DlState>()
    private val pending = ArrayDeque<String>()
    private var running = 0
    private val listeners = mutableListOf<() -> Unit>()
    @Volatile private var dlDir: File? = null
    @Volatile private var pollerStarted = false

    fun init(dir: File) {
        dlDir = dir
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

    fun addListener(l: () -> Unit) { synchronized(lock) { listeners.add(l) } }
    fun removeListener(l: () -> Unit) { synchronized(lock) { listeners.remove(l) } }

    private fun notifyListeners() {
        val copy = synchronized(lock) { listeners.toList() }
        main.post { copy.forEach { it() } }
    }

    fun state(videoId: String): DlState? = synchronized(lock) { states[videoId] }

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
            states[v.id] = DlState(v.id, DlStatus.QUEUED, title = v.title)
            pending.addLast(v.id)
        }
        notifyListeners()
        pump()
    }

    fun cancelQueued(videoId: String) {
        synchronized(lock) {
            val cur = states[videoId] ?: return
            if (cur.status != DlStatus.QUEUED) return
            pending.remove(videoId)
            states.remove(videoId)
        }
        notifyListeners()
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
            notifyListeners()
            startDownload(next)
        }
    }

    private fun startDownload(videoId: String) {
        Dl.download(videoId) { root ->
            val data = root.optJSONObject("data") ?: JSONObject()
            val okFlag = root.optBoolean("ok")
            val newState = if (okFlag) {
                when (data.optString("status")) {
                    "ok" -> DlState(
                        videoId = videoId,
                        status = DlStatus.DONE,
                        percent = 100.0,
                        formatLabel = formatLabel(data),
                        filesize = data.optLong("filesize"),
                        path = if (data.isNull("path")) null else data.optString("path"),
                        elapsedSec = data.optDouble("elapsed_sec"),
                        avgSpeedBps = data.optDouble("avg_speed_bps"),
                        formatsTable = data.optString("formats_table"),
                        log = data.optString("log"),
                        title = synchronized(lock) { states[videoId]?.title },
                    )
                    else -> DlState(
                        videoId = videoId,
                        status = DlStatus.NO_SINGLE,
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
            notifyListeners()
            pump()
        }
    }

    private fun formatLabel(data: JSONObject): String {
        val h = data.optInt("height")
        val res = if (h > 0) "${data.optInt("width")}x$h" else ""
        return "format ${data.optString("format_id")} / ${data.optString("ext")} $res"
    }

    /** Reads the per-video progress JSON files dl.py writes and folds
     * them into the RUNNING states. */
    private fun pollProgress() {
        val dir = dlDir ?: return
        val runningIds = synchronized(lock) {
            states.values.filter { it.status == DlStatus.RUNNING }.map { it.videoId }
        }
        var changed = false
        for (id in runningIds) {
            val f = File(dir, "$id.progress.json")
            if (!f.exists()) continue
            try {
                val o = JSONObject(f.readText())
                synchronized(lock) {
                    val cur = states[id] ?: return@synchronized
                    if (cur.status != DlStatus.RUNNING) return@synchronized
                    states[id] = cur.copy(
                        percent = o.optDouble("percent", cur.percent),
                        downloadedBytes = o.optLong("downloaded_bytes", cur.downloadedBytes),
                        totalBytes = o.optLong("total_bytes", cur.totalBytes),
                        speedBps = o.optDouble("speed", cur.speedBps),
                    )
                    changed = true
                }
            } catch (e: Exception) { /* partial write; next poll retries */ }
        }
        if (changed) notifyListeners()
    }
}
