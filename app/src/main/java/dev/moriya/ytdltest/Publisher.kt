package dev.moriya.ytdltest

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Publishes a completed download so it is visible outside the app
 * (v0.1.9). Steps, all best-effort in order:
 *  1. Embed metadata into the MP4 itself via Mp4Meta: the full
 *     record as one JSON freeform item, plus the standard ©nam
 *     (title) and ©ART (channel) atoms other players display.
 *  2. On Android 10+, copy the file into MediaStore under
 *     Movies/YT Offline with a "channel - title.mp4" display name
 *     and TITLE/ARTIST columns set, then delete the internal copy.
 *     The app never lists that directory -- its own records key on
 *     videoId, and the returned Uri is kept in DlState -- so the
 *     NewPipe failure mode (choking while scanning a growing
 *     shared folder) cannot occur.
 *  3. Below Android 10, or on any MediaStore failure, the internal
 *     file (already tagged) stays where it was.
 * Returns the display path for the UI and the MediaStore Uri when
 * published, null otherwise. */
object Publisher {

    data class Outcome(val displayPath: String, val mediaUri: String?)

    const val RELATIVE_PATH = "Movies/YT Offline"

    fun publish(
        ctx: Context,
        file: File,
        videoId: String,
        data: JSONObject,
        fallbackTitle: String?,
        fallbackChannel: String?,
    ): Outcome {
        val title = data.optString("title").ifBlank { fallbackTitle ?: "" }
        val channel = data.optString("uploader")
            .ifBlank { fallbackChannel ?: "" }

        // 1) In-file metadata (JSON record + standard atoms).
        // v=2 (v0.1.21): the record also carries what dl.py picked
        // up from the extraction info -- description, the source
        // tags/categories, chapters, caption language lists,
        // engagement counts, music fields, heatmap, thumbnail --
        // plus the tag candidates generated once on this side.
        // Every v2 field is optional: absent in data, absent in
        // the record.
        val record = JSONObject()
            .put("v", 2)
            .put("id", videoId)
            .put("title", title)
            .put("channel", channel)
            .put("channel_id", data.optString("channel_id"))
            .put("upload_date", data.optString("upload_date"))
            .put("url", data.optString("webpage_url"))
            .put("format_id", data.optString("format_id_actual")
                .ifBlank { data.optString("format_id") })
            .put("duration", data.optInt("duration"))
            .put("downloaded_at",
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
                    .format(Date()))
        for (key in listOf(
            "description", "source_tags", "categories", "chapters",
            "subtitle_langs", "auto_caption_langs",
            "view_count", "like_count", "comment_count",
            "track", "artist", "album", "heatmap", "thumbnail",
            "tags", "tag_model",
        )) {
            if (data.has(key) && !data.isNull(key)) {
                record.put(key, data.get(key))
            }
        }
        val json = record.toString()
        try {
            Mp4Meta.embed(file, title, channel, json)
        } catch (e: Exception) {
            android.util.Log.w("Publisher", "metadata embed failed", e)
        }

        // 2) MediaStore publication (scoped-storage era only).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Outcome(file.absolutePath, null)
        }
        val displayName = displayName(channel, title, videoId)
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, RELATIVE_PATH)
            if (title.isNotBlank()) put(MediaStore.Video.Media.TITLE, title)
            if (channel.isNotBlank()) put(MediaStore.Video.Media.ARTIST, channel)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = try {
            resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        } catch (e: Exception) {
            android.util.Log.w("Publisher", "mediastore insert failed", e)
            null
        } ?: return Outcome(file.absolutePath, null)
        try {
            val out = resolver.openOutputStream(uri, "w")
                ?: throw IllegalStateException("no output stream")
            out.use { o -> file.inputStream().use { it.copyTo(o) } }
            resolver.update(uri, ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }, null, null)
        } catch (e: Exception) {
            android.util.Log.w("Publisher", "mediastore copy failed", e)
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            return Outcome(file.absolutePath, null)
        }
        file.delete()
        return Outcome("$RELATIVE_PATH/$displayName", uri.toString())
    }

    private fun displayName(channel: String, title: String, videoId: String): String {
        val base = when {
            channel.isNotBlank() && title.isNotBlank() -> "$channel - $title"
            title.isNotBlank() -> title
            else -> videoId
        }
        val cleaned = base
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(140)
            .ifBlank { videoId }
        return "$cleaned.mp4"
    }
}
