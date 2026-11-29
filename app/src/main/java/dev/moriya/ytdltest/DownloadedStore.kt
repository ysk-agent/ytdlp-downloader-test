package dev.moriya.ytdltest

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Durable record of completed downloads (v0.1.11): one JSON file,
 * downloaded.json in the downloads dir, keyed by videoId.
 *
 * DownloadManager's states are in-memory, so before this the
 * "downloaded" flag on feed rows vanished whenever the process
 * died, even though the published files themselves persist in
 * MediaStore. The record is the app's own index -- deliberately
 * NOT a scan of the shared Movies folder (that is the NewPipe
 * failure mode); startup reconciliation against MediaStore is a
 * single indexed query for our relative path, however many files
 * there are. */
object DownloadedStore {

    data class Record(
        val videoId: String,
        val title: String?,
        val channelName: String?,
        val formatLabel: String?,
        val filesize: Long,
        val path: String?,
        val mediaUri: String?,
        val downloadedAtMs: Long,
    )

    private const val FILE_NAME = "downloaded.json"

    fun load(dir: File): List<Record> {
        val f = File(dir, FILE_NAME)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Record(
                    videoId = o.getString("video_id"),
                    title = o.optString("title").ifBlank { null },
                    channelName = o.optString("channel").ifBlank { null },
                    formatLabel = o.optString("format_label").ifBlank { null },
                    filesize = o.optLong("filesize"),
                    path = o.optString("path").ifBlank { null },
                    mediaUri = o.optString("media_uri").ifBlank { null },
                    downloadedAtMs = o.optLong("downloaded_at"),
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun save(dir: File, records: Collection<Record>) {
        val arr = JSONArray()
        for (r in records) {
            arr.put(JSONObject()
                .put("video_id", r.videoId)
                .put("title", r.title ?: "")
                .put("channel", r.channelName ?: "")
                .put("format_label", r.formatLabel ?: "")
                .put("filesize", r.filesize)
                .put("path", r.path ?: "")
                .put("media_uri", r.mediaUri ?: "")
                .put("downloaded_at", r.downloadedAtMs))
        }
        val tmp = File(dir, "$FILE_NAME.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(File(dir, FILE_NAME))) {
            tmp.copyTo(File(dir, FILE_NAME), overwrite = true)
            tmp.delete()
        }
    }
}
