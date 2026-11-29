package dev.moriya.ytdltest

import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class DetailActivity : AppCompatActivity() {
    private lateinit var video: Video
    private lateinit var statusView: TextView
    private lateinit var resultView: TextView
    private lateinit var logView: TextView
    private lateinit var dlButton: TextView
    private val listener: (String?) -> Unit = { id ->
        if (id == null || id == video.id) render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        video = Video(
            id = intent.getStringExtra("video_id") ?: "",
            title = intent.getStringExtra("title") ?: "",
            channelName = intent.getStringExtra("channel_name"),
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
            val sb = resources.getIdentifier("status_bar_height", "dimen", "android")
            setPadding(0, if (sb > 0) resources.getDimensionPixelSize(sb) else 0, 0, 0)
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
        }
        scroll.addView(col)
        root.addView(scroll)

        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(200)
            )
            background = Ui.rounded(Ui.SURFACE, 10, this@DetailActivity)
            clipToOutline = true
        }
        Img.load(iv, Img.thumbUrl(video.id))
        col.addView(iv)
        col.addView(Ui.text(this, video.title, 17f, Ui.TEXT, true).apply {
            setPadding(0, dp(12), 0, 0)
        })
        col.addView(Ui.text(
            this,
            listOfNotNull(video.channelName, video.id).joinToString(" ・ "),
            13f, Ui.MUTED
        ).apply { setPadding(0, dp(4), 0, 0) })

        dlButton = Ui.chip(this, "ダウンロード", true).apply {
            setPadding(dp(20), dp(10), dp(20), dp(10))
            setOnClickListener {
                // While queued/running the button is the stop button;
                // in every terminal state it (re)starts the download.
                when (DownloadManager.state(video.id)?.status) {
                    DlStatus.QUEUED, DlStatus.RUNNING -> DownloadManager.cancel(video.id)
                    else -> DownloadManager.enqueue(video)
                }
            }
        }
        col.addView(dlButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })

        statusView = Ui.text(this, "", 14f, Ui.TEXT, true).apply {
            setPadding(0, dp(16), 0, 0)
        }
        col.addView(statusView)
        resultView = Ui.text(this, "", 13f, Ui.TEXT).apply {
            setPadding(0, dp(6), 0, 0)
        }
        col.addView(resultView)
        logView = Ui.text(this, "", 11f, Ui.MUTED).apply {
            setPadding(0, dp(12), 0, 0)
            movementMethod = ScrollingMovementMethod.getInstance()
            setTextIsSelectable(true)
        }
        col.addView(logView)

        setContentView(root)
        render()
    }

    override fun onStart() {
        super.onStart()
        DownloadManager.addListener(listener)
        // v0.1.14: same lost-notification window as the feed --
        // re-render from current state when this screen returns.
        render()
    }

    override fun onStop() {
        DownloadManager.removeListener(listener)
        super.onStop()
    }

    private fun render() {
        val st = DownloadManager.state(video.id)
        when (st?.status) {
            null -> {
                statusView.text = "未ダウンロード"
                resultView.text = ""
                logView.text = ""
                dlButton.text = "ダウンロード"
            }
            DlStatus.QUEUED -> {
                statusView.text = "待機中"
                dlButton.text = "停止"
            }
            DlStatus.RUNNING -> {
                val phaseLabel = when (st.phase) {
                    "extracting" -> "開始処理中（フォーマット取得・チャレンジ解決）"
                    "downloading" -> "ダウンロード中"
                    "finished" -> "仕上げ中"
                    "publishing" -> "保存中（端末へ登録）"
                    "stopping" -> "停止中…"
                    else -> "処理中"
                }
                statusView.text = "$phaseLabel ${"%.0f".format(st.percent)}%" +
                    if (st.startedAtMs > 0) {
                        "（経過 ${((System.currentTimeMillis() - st.startedAtMs) / 1000)} 秒）"
                    } else ""
                resultView.text = buildString {
                    if (st.totalBytes > 0) {
                        append("${Ui.fmtBytes(st.downloadedBytes)} / ${Ui.fmtBytes(st.totalBytes)}\n")
                    }
                    append("速度：${Ui.fmtSpeed(st.speedBps)}")
                }
                // Live log: dl.py streams it during the whole run, so the
                // slow start-up phase is no longer a black box.
                logView.text = if (!st.log.isNullOrBlank()) {
                    "--- yt-dlp ログ（ライブ） ---\n" + st.log
                } else ""
                dlButton.text = if (st.phase == "stopping") "停止中…" else "停止"
            }
            DlStatus.CANCELLED -> {
                statusView.text = "停止しました"
                resultView.text = "所要時間：${"%.1f".format(st.elapsedSec)} 秒（停止まで）"
                logView.text = sections(st)
                dlButton.text = "再試行"
            }
            DlStatus.DONE -> {
                statusView.text = "完了"
                resultView.text = buildString {
                    append("形式：${st.formatLabel}\n")
                    append("サイズ：${Ui.fmtBytes(st.filesize)}\n")
                    append("所要時間：${"%.1f".format(st.elapsedSec)} 秒")
                    append("（平均 ${Ui.fmtSpeed(st.avgSpeedBps)}）\n")
                    append("保存先：${st.path}")
                }
                logView.text = sections(st)
                dlButton.text = "ダウンロード済み"
            }
            DlStatus.FAILED -> {
                statusView.text = "失敗"
                resultView.text = st.errorText ?: ""
                logView.text = sections(st)
                dlButton.text = "再試行"
            }
            DlStatus.NO_SINGLE -> {
                statusView.text = "360p 以下の単一ファイル形式がありませんでした"
                resultView.text = "分離形式のみの動画です。下の形式一覧をご確認ください。"
                logView.text = sections(st)
                dlButton.text = "再試行"
            }
        }
    }

    private fun sections(st: DlState): String = buildString {
        if (!st.formatsTable.isNullOrBlank()) {
            append("--- 形式一覧 ---\n").append(st.formatsTable).append("\n\n")
        }
        if (!st.log.isNullOrBlank()) {
            append("--- yt-dlp ログ ---\n").append(st.log)
        }
    }
}
