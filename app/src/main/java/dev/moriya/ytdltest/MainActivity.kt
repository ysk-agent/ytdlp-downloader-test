package dev.moriya.ytdltest

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var modeChip: TextView
    private lateinit var groupChip: TextView
    private lateinit var parallelValue: TextView
    private lateinit var feedAdapter: FeedAdapter
    private lateinit var feedRv: RecyclerView
    private lateinit var feedLm: LinearLayoutManager
    // Feed groups from assets/groups.json (v0.1.15; the full
    // 12-group set is shared with yt-client-android -- until now
    // only the economy group was bundled). The selected group is
    // persisted; the feed shows one group at a time.
    private var groups: List<Pair<String, List<String>>> = emptyList()
    private var currentGroup: String = ""
    private var continuous: Boolean = false
    // v0.1.26: feed refreshes in flight (a counter, not a boolean --
    // a stale result for the previous group must not clear the flag
    // while the new group's fetch is still running). The auto-refresh
    // loop only fires while this is zero.
    private var feedInFlight = 0
    // v0.1.26: when the last feed refresh (manual or automatic,
    // success or failure) completed. The auto-refresh timer fires at
    // most once per interval, measured from here, so it never
    // hammers a gated endpoint or fights the user's own refreshes.
    private var lastFeedRefreshMs: Long = 0
    private val autoRefreshHandler = Handler(Looper.getMainLooper())
    private var autoRefreshRunnable: Runnable? = null
    // Feed scroll position, kept explicitly (v0.1.10): the platform's
    // automatic RecyclerView state restore does not survive this
    // screen's lifecycle -- the feed loads asynchronously into an
    // initially empty adapter, and the activity is liable to be
    // recreated while the user is in the detail screen or the app
    // is backgrounded (the download engine makes the process heavy),
    // so the saved anchor was dropped and the list reopened at the
    // top. The anchor is the first visible row's videoId (the feed
    // shifts as new videos arrive, so a bare index is not stable)
    // plus that row's pixel offset; it is persisted in onPause.
    private var scrollAnchorId: String? = null
    private var scrollAnchorOffset: Int = 0
    private var scrollAnchorPos: Int = 0
    // v0.1.16: anchors are kept PER GROUP (Yosuke's request) -- the
    // fields above hold the anchor of [currentGroup]; each group's
    // anchor is persisted under its own prefs keys, saved when the
    // group is left and loaded when it becomes current. [displayedGroup]
    // is the group whose items the adapter currently shows, which
    // lags [currentGroup] between a switch and the fetch returning.
    private var displayedGroup: String? = null
    // v0.1.7: refresh only the changed row (a null id means everything).
    // The old listener rebound the whole list on every notification --
    // with the 600 ms progress poller that saturated the UI thread
    // while the user was tapping through continuous selection.
    private val dlListener: (String?) -> Unit = { id ->
        if (id == null) feedAdapter.notifyDataSetChanged() else feedAdapter.refreshRow(id)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("settings", 0)
        continuous = prefs.getBoolean("continuous", false)
        DownloadManager.maxParallel = prefs.getInt("max_parallel", 4)
        lastFeedRefreshMs = prefs.getLong("feed_last_refresh_ms", 0)

        // The background-download foreground service posts a progress
        // notification; Android 13+ needs the runtime permission for
        // it to be visible (the service runs either way).
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
            val sb = resources.getIdentifier("status_bar_height", "dimen", "android")
            setPadding(0, if (sb > 0) resources.getDimensionPixelSize(sb) else 0, 0, 0)
        }

        // Header: app name + version + bundled yt-dlp version.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(2))
        }
        header.addView(Ui.text(this, "YT-DL Test", 19f, Ui.TEXT, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(Ui.text(this, "v${BuildConfig.VERSION_NAME} / yt-dlp ${BuildConfig.YTDLP_VERSION}", 11.5f, Ui.MUTED))
        // v0.1.26: settings live on their own screen now (feed
        // parallelism + auto-refresh interval).
        header.addView(Ui.chip(this, "⚙").apply {
            setOnClickListener {
                startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
            }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(8) })
        root.addView(header)

        // Controls: continuous-selection toggle, max-parallel stepper, refresh.
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(2))
        }
        groupChip = Ui.chip(this, "", true).apply {
            setOnClickListener { showGroupPicker() }
        }
        controls.addView(groupChip)
        modeChip = Ui.chip(this, "", continuous).apply {
            setOnClickListener {
                continuous = !continuous
                prefs.edit().putBoolean("continuous", continuous).apply()
                refreshModeChip()
            }
        }
        controls.addView(modeChip, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(8) })
        // v0.1.19 (Yosuke): refresh is icon-only, and the row drops
        // the "最大並列" label -- with the old label text the row
        // overflowed the screen width and the parallel stepper was
        // pushed off-screen and invisible.
        val refresh = Ui.chip(this, "↻").apply {
            setOnClickListener { loadFeed() }
        }
        controls.addView(refresh, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(8) })
        controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val minus = Ui.chip(this, "−").apply {
            setOnClickListener { stepParallel(-1) }
        }
        controls.addView(minus, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(8) })
        parallelValue = Ui.text(this, "${DownloadManager.maxParallel}", 15f, Ui.TEXT, true).apply {
            setPadding(dp(10), 0, dp(10), 0)
        }
        controls.addView(parallelValue)
        val plus = Ui.chip(this, "＋").apply {
            setOnClickListener { stepParallel(1) }
        }
        controls.addView(plus)
        root.addView(controls)

        // Manual input row (for videos the feed does not carry).
        val manual = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(2))
        }
        val input = EditText(this).apply {
            hint = "videoId または YouTube URL"
            setHintTextColor(Ui.MUTED)
            setTextColor(Ui.TEXT)
            textSize = 14f
            background = Ui.rounded(Ui.SURFACE, 20, this@MainActivity)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setSingleLine(true)
        }
        manual.addView(input)
        val go = Ui.chip(this, "DL", true).apply {
            setOnClickListener {
                val id = parseVideoId(input.text.toString())
                if (id == null) {
                    status.text = "videoId を解釈できませんでした"
                } else {
                    val v = Video(id = id, title = id)
                    DownloadManager.enqueue(v)
                    openDetail(v)
                }
            }
        }
        manual.addView(go, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(8) })
        root.addView(manual)

        status = Ui.text(this, "読み込み中…", 12.5f, Ui.MUTED).apply {
            setPadding(dp(16), dp(6), dp(16), dp(4))
        }
        root.addView(status)

        feedAdapter = FeedAdapter()
        feedLm = LinearLayoutManager(this)
        feedRv = RecyclerView(this).apply {
            layoutManager = feedLm
            adapter = feedAdapter
            // Progress updates rebind the downloading row on
            // every poll tick; the default item animator
            // crossfades the whole row on each change, which
            // reads as a flash. Progress should just update
            // in place, so change animations are off.
            (itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)
                ?.supportsChangeAnimations = false
            setPadding(dp(12), 0, dp(12), dp(8))
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(feedRv)
        setContentView(root)

        refreshModeChip()
        loadGroups()
        loadAnchor(currentGroup)
        refreshGroupChip()
        // v0.1.26: show the last good feed immediately (persisted per
        // group), then refresh in the background -- the list is never
        // blank while a fetch is running.
        restoreFeedCache(currentGroup)
        loadFeed()
    }

    override fun onPause() {
        saveAnchorForDisplayed()
        super.onPause()
    }

    /** Persists the anchor fields under [group]'s own keys. */
    private fun persistAnchor(group: String) {
        getSharedPreferences("settings", 0).edit()
            .putString("feed_anchor_id_$group", scrollAnchorId)
            .putInt("feed_anchor_offset_$group", scrollAnchorOffset)
            .putInt("feed_anchor_pos_$group", scrollAnchorPos)
            .apply()
    }

    /** Loads [group]'s persisted anchor into the fields. */
    private fun loadAnchor(group: String) {
        val prefs = getSharedPreferences("settings", 0)
        scrollAnchorId = prefs.getString("feed_anchor_id_$group", null)
        scrollAnchorOffset = prefs.getInt("feed_anchor_offset_$group", 0)
        scrollAnchorPos = prefs.getInt("feed_anchor_pos_$group", 0)
    }

    /** Captures the on-screen position and saves it under the
     * DISPLAYED group's keys (which may lag the selected group
     * while a switch fetch is in flight). */
    private fun saveAnchorForDisplayed() {
        val g = displayedGroup ?: return
        captureScrollAnchor()
        persistAnchor(g)
    }

    /** Remembers the first visible row as the scroll anchor. A no-op
     * when the list is empty (e.g. right after recreation, before
     * the feed arrives), so a previously persisted anchor survives. */
    private fun captureScrollAnchor() {
        if (!::feedLm.isInitialized) return
        val pos = feedLm.findFirstVisibleItemPosition()
        if (pos == RecyclerView.NO_POSITION) return
        val id = feedAdapter.idAt(pos) ?: return
        scrollAnchorId = id
        scrollAnchorOffset =
            (feedLm.findViewByPosition(pos)?.top ?: 0) - feedRv.paddingTop
        scrollAnchorPos = pos
    }

    /** Scrolls back to the anchor after the feed (re)loads: by
     * videoId when it is still in the feed, else by the saved index
     * clamped into range. */
    private fun restoreScrollAnchor() {
        if (feedAdapter.itemCount == 0) return
        val byId = scrollAnchorId?.let { feedAdapter.indexOf(it) } ?: -1
        val idx = if (byId >= 0) byId
            else scrollAnchorPos.coerceIn(0, feedAdapter.itemCount - 1)
        feedRv.post { feedLm.scrollToPositionWithOffset(idx, scrollAnchorOffset) }
    }

    override fun onStart() {
        super.onStart()
        DownloadManager.addListener(dlListener)
        // v0.1.14: notifications are fire-and-forget -- while this
        // screen is stopped (detail screen open, app backgrounded)
        // its listener is unregistered, so a download that completes
        // in that window never rebinds its row, and the row keeps
        // showing a frozen "DL中 N%" even though the download itself
        // finished normally (Yosuke's report; the videos played
        // fine). Rebind everything from current state on return.
        feedAdapter.notifyDataSetChanged()
        // v0.1.26: foreground-only auto-refresh -- refresh at once if
        // the feed is stale (a manual refresh already running counts
        // as fresh), then let the 60 s loop take over.
        maybeAutoRefresh()
        startAutoRefreshLoop()
    }

    override fun onStop() {
        stopAutoRefreshLoop()
        DownloadManager.removeListener(dlListener)
        super.onStop()
    }

    /** One auto-refresh check: fires only when the interval is set,
     * no refresh is in flight, and at least one interval has passed
     * since the last completed refresh. */
    private fun maybeAutoRefresh() {
        val minutes = getSharedPreferences("settings", 0)
            .getInt("auto_refresh_minutes", 0)
        if (minutes <= 0 || feedInFlight > 0) return
        if (System.currentTimeMillis() - lastFeedRefreshMs >= minutes * 60_000L) {
            loadFeed()
        }
    }

    /** Foreground-only timer (v0.1.26): a 60 s check loop, started in
     * onStart and stopped in onStop. No WorkManager, no background
     * refresh -- the app only refreshes while it is on screen. */
    private fun startAutoRefreshLoop() {
        stopAutoRefreshLoop()
        val runnable = object : Runnable {
            override fun run() {
                maybeAutoRefresh()
                autoRefreshHandler.postDelayed(this, 60_000L)
            }
        }
        autoRefreshRunnable = runnable
        autoRefreshHandler.postDelayed(runnable, 60_000L)
    }

    private fun stopAutoRefreshLoop() {
        autoRefreshRunnable?.let { autoRefreshHandler.removeCallbacks(it) }
        autoRefreshRunnable = null
    }

    private fun refreshModeChip() {
        // v0.1.19 (Yosuke): no ON/OFF text -- the chip's colour
        // (accent when on, surface when off) carries the state.
        modeChip.text = "連続選択"
        modeChip.background = Ui.rounded(if (continuous) Ui.ACCENT else Ui.SURFACE, 16, this)
        modeChip.setTextColor(if (continuous) 0xFF000000.toInt() else Ui.TEXT)
    }

    private fun stepParallel(delta: Int) {
        val n = (DownloadManager.maxParallel + delta).coerceIn(1, 16)
        DownloadManager.applyMaxParallel(n)
        getSharedPreferences("settings", 0).edit().putInt("max_parallel", n).apply()
        parallelValue.text = "$n"
    }

    private fun loadGroups() {
        try {
            val text = assets.open("groups.json").bufferedReader().readText()
            val arr = JSONArray(text)
            val loaded = ArrayList<Pair<String, List<String>>>()
            for (i in 0 until arr.length()) {
                val g = arr.getJSONObject(i)
                val ids = g.getJSONArray("channel_ids")
                loaded.add(
                    g.optString("name") to
                        (0 until ids.length()).map { ids.getString(it) }
                )
            }
            groups = loaded
            val saved = getSharedPreferences("settings", 0)
                .getString("feed_group", null)
            currentGroup = when {
                saved != null && loaded.any { it.first == saved } -> saved
                loaded.any { it.first == "経済" } -> "経済"
                else -> loaded.firstOrNull()?.first ?: ""
            }
        } catch (e: Exception) {
            status.text = "groups.json の読み込みに失敗しました: ${e.message}"
        }
    }

    private fun refreshGroupChip() {
        val n = groups.firstOrNull { it.first == currentGroup }?.second?.size ?: 0
        // v0.1.19 (Yosuke): no channel count after the feed name;
        // counts stay in the picker dialog where they aid choosing.
        groupChip.text = "$currentGroup ▾"
    }

    private fun showGroupPicker() {
        if (groups.isEmpty()) return
        val labels = groups.map { "${it.first}（${it.second.size} チャンネル）" }
            .toTypedArray()
        val checked = groups.indexOfFirst { it.first == currentGroup }
        // v0.1.26: the feed-parallel stepper moved to the settings
        // screen -- the picker is just the group list again.
        val list = android.widget.ListView(this).apply {
            choiceMode = android.widget.ListView.CHOICE_MODE_SINGLE
            adapter = android.widget.ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_list_item_single_choice,
                labels,
            )
            setItemChecked(checked, true)
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("フィードのグループ")
            .setView(list)
            .setNegativeButton("キャンセル", null)
            .create()
        list.setOnItemClickListener { _, _, which, _ ->
            dialog.dismiss()
            val name = groups[which].first
            if (name == currentGroup) return@setOnItemClickListener
            // Per-group anchors (v0.1.16): save where the old
            // feed was left, then adopt the new group's anchor.
            saveAnchorForDisplayed()
            currentGroup = name
            getSharedPreferences("settings", 0).edit()
                .putString("feed_group", name).apply()
            loadAnchor(name)
            refreshGroupChip()
            // v0.1.26: show the new group's cached feed at once,
            // then fetch fresh in the background.
            restoreFeedCache(name)
            loadFeed()
        }
        dialog.show()
    }

    private fun currentGroupIds(): List<String> =
        groups.firstOrNull { it.first == currentGroup }?.second ?: emptyList()

    /** Parses the bridge feed payload ({items: [...], errors: {...}})
     * into videos. Shared by the fetch callback and the disk-cache
     * restore, so both show exactly the same rows. */
    private fun parseFeedItems(data: JSONObject): List<Video> {
        val itemsArr = data.optJSONArray("items") ?: return emptyList()
        val items = ArrayList<Video>()
        for (i in 0 until itemsArr.length()) {
            val v = Video.from(itemsArr.getJSONObject(i))
            if (v.id.isNotBlank()) items.add(v)
        }
        return items
    }

    /** Shows the last good feed for [group] from disk (v0.1.26),
     * if one was saved. A no-op when there is none or it does not
     * parse -- the fetch that follows fills the list. Does not touch
     * the new-count bookkeeping: a cached restore is not a refresh. */
    private fun restoreFeedCache(group: String) {
        val raw = FeedCache.load(filesDir, group) ?: return
        val items = try {
            parseFeedItems(JSONObject(raw))
        } catch (e: Exception) {
            return
        }
        if (items.isEmpty()) return
        feedAdapter.set(items)
        displayedGroup = group
        restoreScrollAnchor()
    }

    private fun loadFeed() {
        val ids = currentGroupIds()
        if (ids.isEmpty()) {
            status.text = "「$currentGroup」グループのチャンネルがありません"
            return
        }
        // Refreshing the group already on screen: fold the latest
        // on-screen position into its anchor first. On a group
        // switch the screen still shows the OLD feed, whose anchor
        // the picker already saved -- capturing here would overwrite
        // the new group's anchor with the old feed's position.
        if (displayedGroup == currentGroup) captureScrollAnchor()
        val groupAtCall = currentGroup
        // v0.1.26: feed parallelism is read fresh here (it now lives
        // on the settings screen), so a change there applies to the
        // next refresh without restarting the app.
        val feedParallel = getSharedPreferences("settings", 0)
            .getInt("feed_parallel", 32)
        status.setTextColor(Ui.MUTED)
        status.text = "feed を取得中…"
        feedInFlight++
        Bridge.call("feeds", JSONArray(ids).toString(), feedParallel) { data, err ->
            // Every fetch completes here -- success, failure, or
            // stale -- so the in-flight count and the auto-refresh
            // clock are settled first, before any early return.
            feedInFlight = (feedInFlight - 1).coerceAtLeast(0)
            lastFeedRefreshMs = System.currentTimeMillis()
            getSharedPreferences("settings", 0).edit()
                .putLong("feed_last_refresh_ms", lastFeedRefreshMs).apply()
            // A group switch during the fetch starts its own load;
            // this stale result must not overwrite the new feed.
            if (groupAtCall != currentGroup) return@call
            if (err != null || data == null) {
                status.text = "feed 取得に失敗しました: $err"
                return@call
            }
            val items = parseFeedItems(data)
            // v0.1.26: a (partial) success is the new cache -- the
            // next cold start and the next refresh both open on it.
            FeedCache.save(filesDir, groupAtCall, data.toString())
            val errors = data.optJSONObject("errors")
            val errCount = errors?.length() ?: 0
            // New-since-last-update count (v0.1.11): the previous
            // feed's id set is persisted PER GROUP (v0.1.15); the
            // headline number stays the grand total, with how many
            // items are newer than the previous update shown
            // alongside.
            val prefs = getSharedPreferences("settings", 0)
            val prevKey = "feed_prev_ids_$groupAtCall"
            val prevIds = prefs.getString(prevKey, null)
                ?.split("\n")?.filter { it.isNotBlank() }?.toHashSet()
            val newCount = prevIds?.let { p -> items.count { it.id !in p } }
            prefs.edit()
                .putString(prevKey, items.joinToString("\n") { it.id })
                .apply()
            feedAdapter.set(items)
            displayedGroup = groupAtCall
            restoreScrollAnchor()
            // v0.1.19 removed the counts; v0.1.20 brings back the
            // one Yosuke actually wants -- how many videos are new
            // since the previous refresh -- in the accent colour.
            // The total count stays removed. Channel fetch failures
            // are appended after it.
            val newText =
                if (newCount != null && newCount > 0) "新しい動画 ${newCount} 件" else ""
            status.setTextColor(if (newText.isNotEmpty()) Ui.ACCENT else Ui.MUTED)
            status.text = listOfNotNull(
                newText.ifEmpty { null },
                if (errCount > 0) "${errCount} チャンネル取得失敗" else null,
            ).joinToString(" / ")
        }
    }

    private fun openDetail(v: Video) {
        startActivity(Intent(this, DetailActivity::class.java).apply {
            putExtra("video_id", v.id)
            putExtra("title", v.title)
            putExtra("channel_name", v.channelName)
        })
    }

    private fun onRowTap(v: Video) {
        if (!continuous) {
            openDetail(v)
            return
        }
        when (DownloadManager.state(v.id)?.status) {
            DlStatus.QUEUED -> DownloadManager.cancelQueued(v.id)
            DlStatus.RUNNING, DlStatus.DONE, DlStatus.FAILED, DlStatus.NO_SINGLE,
            DlStatus.CANCELLED ->
                openDetail(v)
            null -> DownloadManager.enqueue(v)
        }
    }

    private fun parseVideoId(raw: String): String? {
        val s = raw.trim()
        if (s.matches(Regex("^[A-Za-z0-9_-]{11}$"))) return s
        val m = Regex("[?&]v=([A-Za-z0-9_-]{11})").find(s)
            ?: Regex("youtu\\.be/([A-Za-z0-9_-]{11})").find(s)
            ?: Regex("shorts/([A-Za-z0-9_-]{11})").find(s)
        return m?.groupValues?.get(1)
    }

    inner class FeedAdapter : RecyclerView.Adapter<FeedAdapter.Holder>() {
        private var items: List<Video> = emptyList()

        fun set(newItems: List<Video>) {
            items = newItems
            notifyDataSetChanged()
        }

        /** Rebinds the single row for [videoId], if it is in the feed. */
        fun refreshRow(videoId: String) {
            val pos = items.indexOfFirst { it.id == videoId }
            if (pos >= 0) notifyItemChanged(pos)
        }

        fun idAt(pos: Int): String? = items.getOrNull(pos)?.id

        fun indexOf(videoId: String): Int = items.indexOfFirst { it.id == videoId }

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val rootRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setPadding(0, ctx.dp(8), 0, ctx.dp(8))
                isClickable = true
            }
            val iv = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(ctx.dp(120), ctx.dp(68))
                background = Ui.rounded(Ui.SURFACE, 8, ctx)
                clipToOutline = true
            }
            rootRow.addView(iv)
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setPadding(ctx.dp(10), 0, 0, 0)
            }
            val title = Ui.text(ctx, "", 14f, Ui.TEXT, true).apply { maxLines = 2 }
            val meta = Ui.text(ctx, "", 12f, Ui.MUTED).apply { setPadding(0, ctx.dp(3), 0, 0) }
            // Status row (v0.1.23): the saved-on-device icon sits next
            // to the status text, visible only when the DONE file is
            // still present on the device.
            val dlRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setPadding(0, ctx.dp(3), 0, 0)
                gravity = Gravity.CENTER_VERTICAL
            }
            val savedIcon = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(ctx.dp(14), ctx.dp(14)).apply {
                    marginEnd = ctx.dp(4)
                }
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageResource(R.drawable.ic_saved_on_device)
                visibility = View.GONE
            }
            val dl = Ui.text(ctx, "", 12f, Ui.MUTED).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            dlRow.addView(savedIcon); dlRow.addView(dl)
            col.addView(title); col.addView(meta); col.addView(dlRow)
            rootRow.addView(col)
            return Holder(rootRow, iv, title, meta, dl, savedIcon)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val v = items[position]
            Img.load(holder.iv, Img.thumbUrl(v.id))
            holder.title.text = v.title
            holder.meta.text = listOfNotNull(
                v.channelName,
                v.published,
                v.views,
            ).joinToString(" ・ ")
            val st = DownloadManager.state(v.id)
            holder.dl.text = when (st?.status) {
                null -> ""
                DlStatus.QUEUED -> "待機中（タップで取消）"
                DlStatus.RUNNING ->
                    "DL中 ${"%.0f".format(st.percent)}%" +
                        (if (st.totalBytes > 0) " / ${Ui.fmtBytes(st.totalBytes)}" else "") +
                        " ・ ${Ui.fmtSpeed(st.speedBps)}"
                DlStatus.DONE -> "完了：${st.formatLabel} / ${Ui.fmtBytes(st.filesize)}"
                DlStatus.FAILED -> "失敗（タップで詳細）"
                DlStatus.NO_SINGLE -> "単一ファイル形式なし（タップで詳細）"
                DlStatus.CANCELLED -> "停止済み（タップで詳細）"
            }
            holder.dl.setTextColor(
                when (st?.status) {
                    DlStatus.DONE -> Ui.OK
                    DlStatus.FAILED, DlStatus.NO_SINGLE -> Ui.NG
                    DlStatus.RUNNING, DlStatus.QUEUED -> Ui.ACCENT
                    null, DlStatus.CANCELLED -> Ui.MUTED
                }
            )
            // v0.1.23: the saved-on-device icon marks a DONE row whose
            // file is still on the device; a downloaded-then-deleted
            // row keeps its green 完了 with no icon. Set on every
            // bind (recycled rows must not keep a stale icon).
            holder.savedIcon.visibility =
                if (st?.status == DlStatus.DONE && st.filePresent) View.VISIBLE else View.GONE
            holder.root.setOnClickListener { onRowTap(v) }
        }

        inner class Holder(
            val root: View,
            val iv: ImageView,
            val title: TextView,
            val meta: TextView,
            val dl: TextView,
            val savedIcon: ImageView,
        ) : RecyclerView.ViewHolder(root)
    }
}
