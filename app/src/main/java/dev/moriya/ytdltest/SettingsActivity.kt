package dev.moriya.ytdltest

import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** Settings screen (v0.1.26): feed settings moved out of the group
 * picker dialog (v0.1.22 put the feed-parallel stepper there, where
 * it crowded the group choice) into a screen of their own, with room
 * to grow. Both settings persist immediately on change, as the old
 * stepper did, and MainActivity re-reads them on every refresh, so
 * a change here takes effect without restarting the app. */
class SettingsActivity : AppCompatActivity() {
    // Auto-refresh choices (minutes; 0 = off). Foreground-only: the
    // timer runs while MainActivity is started, never in background.
    private val intervalOptions = listOf(
        "オフ" to 0,
        "15分" to 15,
        "30分" to 30,
        "60分" to 60,
        "3時間" to 180,
        "6時間" to 360,
    )
    private val intervalRows = ArrayList<Triple<TextView, Int, String>>()
    private lateinit var parallelValue: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("settings", 0)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
            val sb = resources.getIdentifier("status_bar_height", "dimen", "android")
            setPadding(0, if (sb > 0) resources.getDimensionPixelSize(sb) else 0, 0, 0)
        }

        // Header: title + back.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(2))
        }
        header.addView(Ui.text(this, "設定", 19f, Ui.TEXT, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(Ui.chip(this, "‹ 戻る").apply {
            setOnClickListener { finish() }
        })
        root.addView(header)

        // Feed parallelism (moved from the group picker, v0.1.26).
        // Higher is faster but trips YouTube's per-IP RSS rate limit
        // sooner; the client retries 429/503 and falls back to
        // Innertube per channel.
        root.addView(Ui.text(this, "フィード並列", 15f, Ui.TEXT, true).apply {
            setPadding(dp(16), dp(20), dp(16), dp(2))
        })
        root.addView(Ui.text(this, "フィード取得の並列数。大きいほど速いが、YouTube の制限にかかりやすくなります。", 12.5f, Ui.MUTED).apply {
            setPadding(dp(16), dp(2), dp(16), dp(6))
        })
        var feedParallel = prefs.getInt("feed_parallel", 32)
        parallelValue = Ui.text(this, feedParallel.toString(), 15f, Ui.TEXT, true)
            .apply { setPadding(dp(10), 0, dp(10), 0) }
        fun stepFeedParallel(delta: Int) {
            feedParallel = (feedParallel + delta).coerceIn(4, 64)
            parallelValue.text = feedParallel.toString()
            prefs.edit().putInt("feed_parallel", feedParallel).apply()
        }
        val stepperRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(8))
        }
        stepperRow.addView(Ui.chip(this, "−").apply {
            setOnClickListener { stepFeedParallel(-4) }
        })
        stepperRow.addView(parallelValue)
        stepperRow.addView(Ui.chip(this, "＋").apply {
            setOnClickListener { stepFeedParallel(4) }
        })
        root.addView(stepperRow)

        // Auto-refresh interval (v0.1.26). Foreground-only: the timer
        // runs while the main screen is visible, at most once per
        // interval, and never while a refresh is already running.
        root.addView(Ui.text(this, "自動更新", 15f, Ui.TEXT, true).apply {
            setPadding(dp(16), dp(20), dp(16), dp(2))
        })
        root.addView(Ui.text(this, "アプリ表示中に、指定した間隔でフィードを自動更新します。", 12.5f, Ui.MUTED).apply {
            setPadding(dp(16), dp(2), dp(16), dp(6))
        })
        for ((label, minutes) in intervalOptions) {
            val row = Ui.text(this, label, 15f, Ui.TEXT).apply {
                setPadding(dp(16), dp(10), dp(16), dp(10))
                isClickable = true
            }
            row.setOnClickListener {
                prefs.edit().putInt("auto_refresh_minutes", minutes).apply()
                refreshIntervalRows()
            }
            intervalRows.add(Triple(row, minutes, label))
            root.addView(row)
        }
        refreshIntervalRows()

        root.addView(android.view.View(this), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)
    }

    private fun refreshIntervalRows() {
        val selected = getSharedPreferences("settings", 0)
            .getInt("auto_refresh_minutes", 0)
        for ((row, minutes, label) in intervalRows) {
            val on = minutes == selected
            row.text = if (on) "✓ $label" else label
            row.setTextColor(if (on) Ui.ACCENT else Ui.TEXT)
        }
    }
}
