package dev.moriya.ytdltest

import java.io.File
import java.net.URLEncoder

/** Last-good feed per group (v0.1.26): the feed JSON saved on every
 * successful (or partial) refresh, so the app opens on the last feed
 * instead of an empty list, and a refresh never blanks the screen
 * while it fetches -- the adapter is only swapped once the new data
 * arrives. Same tmp+rename style as DownloadedStore; a failed write
 * is best-effort and never breaks the refresh. */
object FeedCache {
    private fun file(dir: File, group: String): File {
        val safe = URLEncoder.encode(group, "UTF-8")
        return File(dir, "feed_cache_$safe.json")
    }

    fun save(dir: File, group: String, json: String) {
        try {
            val tmp = File(dir, "feed_cache.tmp")
            tmp.writeText(json)
            val target = file(dir, group)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            android.util.Log.w("FeedCache", "save failed", e)
        }
    }

    fun load(dir: File, group: String): String? {
        val f = file(dir, group)
        if (!f.exists()) return null
        return try {
            f.readText()
        } catch (e: Exception) {
            null
        }
    }
}
