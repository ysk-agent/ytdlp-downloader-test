package dev.moriya.ytdltest

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

fun android.content.Context.dp(v: Int): Int = android.util.TypedValue.applyDimension(
    android.util.TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
).toInt()

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(this))
        }
        Bridge.init(filesDir.absolutePath)
        Dl.init(File(filesDir, "downloads"), applicationInfo.nativeLibraryDir)
        DownloadManager.init(File(filesDir, "downloads"), this)
    }
}

/** Feed bridge: same shape as yt-client's. All calls run on a single
 * background thread; Python calls never happen on the UI thread. */
object Bridge {
    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var inited = false

    fun init(filesDir: String) {
        exec.execute {
            try {
                Python.getInstance().getModule("bridge").callAttr("init", filesDir)
                inited = true
            } catch (e: Exception) {
                android.util.Log.e("Bridge", "init failed", e)
            }
        }
    }

    fun call(fn: String, vararg args: Any, cb: (JSONObject?, String?) -> Unit) {
        exec.execute {
            var data: JSONObject? = null
            var err: String? = null
            try {
                var tries = 0
                while (!inited && tries < 50) { Thread.sleep(100); tries++ }
                val raw = Python.getInstance().getModule("bridge")
                    .callAttr(fn, *args).toString()
                val root = JSONObject(raw)
                if (root.optBoolean("ok")) {
                    data = root.optJSONObject("data") ?: JSONObject()
                } else {
                    val e = root.optJSONObject("error")
                    err = "${e?.optString("type") ?: "Error"}: ${e?.optString("message") ?: raw}"
                }
            } catch (e: Exception) {
                err = "BridgeError: ${e.message}"
            }
            val d = data; val er = err
            main.post { cb(d, er) }
        }
    }
}

/** Download bridge: a thread pool, NOT the single feed thread, so several
 * downloads genuinely run in parallel. Each call blocks its pool thread
 * inside Python until yt-dlp finishes; progress travels through the
 * per-video progress JSON files that dl.py writes. The raw Python result
 * is delivered whole (data and error objects) so the UI can show the
 * full traceback and format table. */
object Dl {
    private val exec = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var inited = false

    fun init(dlDir: File, nativeLibDir: String) {
        exec.execute {
            try {
                dlDir.mkdirs()
                // Bun ships as a jniLibs "library" (libbun.so) so it lands
                // in nativeLibraryDir, the one place Android lets an app
                // execute a bundled binary from. What dl.py registers as
                // the JS runtime is the shim (libbunshim.so, same dir):
                // yt-dlp feeds the solver script to Bun on stdin, and
                // Bun's stdin entry mode fails on Android, so the shim
                // spools stdin to a file and runs that instead (it finds
                // libbun.so next to itself). dl.py checks it exists.
                val bunPath = File(nativeLibDir, "libbunshim.so").absolutePath
                android.util.Log.i("Dl", "bun shim exists=${File(bunPath).exists()} path=$bunPath")
                Python.getInstance().getModule("dl").callAttr("init", dlDir.absolutePath, bunPath)
                inited = true
            } catch (e: Exception) {
                android.util.Log.e("Dl", "init failed", e)
            }
        }
    }

    /** cb receives the full result root: {ok, data, error}. */
    fun download(videoId: String, cb: (JSONObject) -> Unit) {
        exec.execute {
            val root = try {
                var tries = 0
                while (!inited && tries < 100) { Thread.sleep(100); tries++ }
                val raw = Python.getInstance().getModule("dl")
                    .callAttr("download", videoId).toString()
                JSONObject(raw)
            } catch (e: Exception) {
                JSONObject().put("ok", false).put(
                    "error",
                    JSONObject().put("type", "BridgeError").put("message", "${e.message}")
                )
            }
            main.post { cb(root) }
        }
    }
}

/** Minimal thumbnail loader: memory cache + network, no disk cache.
 * This is a test app; yt-client's two-level cache is not needed here. */
object Img {
    private val cache = object : LruCache<String, Bitmap>(16 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }
    private val exec = Executors.newFixedThreadPool(4)
    private val main = Handler(Looper.getMainLooper())

    fun thumbUrl(videoId: String) = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

    fun load(iv: ImageView, url: String) {
        iv.tag = url
        cache.get(url)?.let { iv.setImageBitmap(it); return }
        iv.setImageBitmap(null)
        exec.execute {
            val bmp = try {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.inputStream.use { BitmapFactory.decodeStream(it) }
            } catch (e: Exception) { null }
            if (bmp != null) {
                cache.put(url, bmp)
                main.post { if (iv.tag == url) iv.setImageBitmap(bmp) }
            }
        }
    }
}

data class Video(
    val id: String,
    val title: String,
    val channelName: String? = null,
    val channelId: String? = null,
    val published: String? = null,
    val views: String? = null,
) {
    companion object {
        fun from(o: JSONObject): Video {
            fun s(k: String): String? =
                if (o.isNull(k)) null else o.optString(k).ifBlank { null }
            val published = s("published_at")?.let { iso ->
                try {
                    val ms = java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli()
                    relLabel(ms)
                } catch (e: Exception) { iso.substring(0, 10) }
            }
            val viewsRaw = if (o.isNull("view_count")) null else o.opt("view_count")
            val views = when (viewsRaw) {
                is Number -> "${viewsRaw.toLong()}回"
                else -> s("view_count_text")
            }
            return Video(
                id = o.optString("video_id"),
                title = s("title") ?: "(無題)",
                channelName = s("channel_name"),
                channelId = s("channel_id"),
                published = published,
                views = views,
            )
        }

        fun relLabel(ms: Long): String {
            val diff = System.currentTimeMillis() - ms
            val min = diff / 60000
            val hour = min / 60
            val day = hour / 24
            return when {
                min < 60 -> "${min}分前"
                hour < 24 -> "${hour}時間前"
                day < 30 -> "${day}日前"
                day < 365 -> "${day / 30}か月前"
                else -> "${day / 365}年前"
            }
        }
    }
}
