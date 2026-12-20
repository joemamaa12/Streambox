package app.streambox

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.request.repeatCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * One activity, two states: watching full screen, or browsing. Browsing has a rail on the left
 * (Home, Live TV, Movies, Series, Search, Settings), a details header on top with the live
 * picture in its corner, and the page below it.
 */
class MainActivity : ComponentActivity() {

    private companion object {
        const val GUIDE = 0          // Live TV: time-grid guide
        const val MOVIES = 1
        const val SERIES = 2
        const val HOME = 3           // rows of everything
        const val SEARCH = 4
        const val ALL = "All"
        const val FAV = "★ Favorites"
        const val RECENT = "Recent"
        const val HOUR = 3_600_000L
        const val GUIDE_BACK = 6 * HOUR      // keep 6 hours of past listings (also the catch-up window)
        const val GUIDE_AHEAD = 48 * HOUR    // and two days ahead
        const val TICK = "tick"
        const val CONT = "▶ Continue watching"
        const val UPDATE = "↻ Update list"
    }

    private class Group(val label: String, val filter: Filter)

    private lateinit var prefs: SharedPreferences
    private lateinit var db: Db
    private lateinit var engine: Engine

    private lateinit var root: View
    private lateinit var panel: View
    private lateinit var banner: View
    private lateinit var status: TextView
    private lateinit var empty: TextView
    private lateinit var hTitle: TextView
    private lateinit var hSub: TextView
    private lateinit var hDesc: TextView
    private lateinit var header: View
    private lateinit var timeHeader: LinearLayout
    private lateinit var groupsRv: RecyclerView      // section chips
    private lateinit var channelsRv: RecyclerView    // guide rows, or the poster grid
    private lateinit var rowsRv: RecyclerView        // Home and Search rows
    private lateinit var playerView: PlayerView
    private lateinit var touch: View
    private lateinit var searchBox: EditText

    // --- live TV
    private var groups: List<Group> = listOf(Group(ALL, Filter.All))
    private var group: String = ALL
    private var filter: Filter = Filter.All
    private val query = ""                           // per-page search is gone; Search is its own page
    private var paged: Paged<Ch>? = null
    private var hasChannels = false
    private var current: Ch? = null
    private var currentPos = -1
    private var gridStart = 0L                       // left edge of the guide's time window
    private var gridMinutes = 180

    // --- movies and series
    private class VodNow(val key: String, val title: String, val icon: String)
    private var mode = HOME                          // the page that is open
    private var vGroups: List<Group> = emptyList()
    private var vGroup = ""
    private var vPaged: Paged<Vod>? = null
    private var conts: List<Resume>? = null          // non-null while "Continue watching" is the open section
    private var vodNow: VodNow? = null

    // --- home and search rows
    private sealed class Card {
        class Live(val ch: Ch) : Card()
        class Title(val v: Vod) : Card()
        class Cont(val r: Resume) : Card()
    }
    private inner class RowData(val title: String, val posters: Boolean, val total: Int, val load: (Int, Int) -> List<Card>) {
        val adapter = CardAdapter(this)
        val paged: Paged<Card> by lazy { Paged(lifecycleScope, total, load) { from, n -> ui.post { adapter.notifyItemRangeChanged(from, n, TICK) } } }
    }
    private var rows: List<RowData> = emptyList()
    private var searchText = ""

    private val liveLayout by lazy { LinearLayoutManager(this) }
    private val gridLayout by lazy { GridLayoutManager(this, 5) }
    private val savePos = object : Runnable {
        override fun run() { saveVodPos(); ui.postDelayed(this, 10_000) }
    }

    private var started = false
    private var pickingEpg = false
    private var lastBack = 0L
    private var syncJob: Job? = null
    private var step = ""          // what the current sync is doing, so an error says which part failed
    private var filterJob: Job? = null
    private var rowsJob: Job? = null
    private var zapJob: Job? = null
    private var searchJob: Job? = null

    private val ui = Handler(Looper.getMainLooper())
    private val hideBanner = Runnable { banner.visibility = View.GONE }
    private val hideStatus = Runnable { status.visibility = View.GONE }
    private val tick = object : Runnable {
        override fun run() {
            if (panel.visibility == View.VISIBLE && mode == GUIDE) {
                // The guide's window slides forward every half hour; in between only "min left" changes.
                if (windowStart() != gridStart) applyFilter() else paged?.refresh()
            }
            ui.postDelayed(this, 60_000)
        }
    }
    private val timeFmt: DateFormat by lazy { android.text.format.DateFormat.getTimeFormat(this) }
    private val dayFmt = SimpleDateFormat("EEE ", Locale.getDefault())

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            if (pickingEpg) syncGuideFile(uri) else syncM3uFile(uri)
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    /** Heavy imports run at background priority so they can never steal time from the video or the remote. */
    private suspend fun <T> slow(block: () -> T): T = withContext(Dispatchers.IO) {
        val tid = android.os.Process.myTid()
        val before = android.os.Process.getThreadPriority(tid)
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        try { block() } finally { android.os.Process.setThreadPriority(before) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private val wide get() = resources.configuration.screenWidthDp >= 600

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        prefs = getSharedPreferences("streambox", MODE_PRIVATE)
        db = (application as App).db
        Net.userAgent = prefs.getString("ua", null)?.takeIf { it.isNotBlank() } ?: Net.DEFAULT_UA

        root = findViewById(R.id.root)
        panel = findViewById(R.id.panel)
        banner = findViewById(R.id.banner)
        status = findViewById(R.id.status)
        empty = findViewById(R.id.empty)
        header = findViewById(R.id.header)
        hTitle = findViewById(R.id.hTitle)
        hSub = findViewById(R.id.hSub)
        hDesc = findViewById(R.id.hDesc)
        timeHeader = findViewById(R.id.timeHeader)
        groupsRv = findViewById(R.id.groups)
        channelsRv = findViewById(R.id.channels)
        rowsRv = findViewById(R.id.rows)
        touch = findViewById(R.id.touch)
        playerView = findViewById(R.id.player)
        searchBox = findViewById(R.id.search)
        root.keepScreenOn = false   // only held while something is actually playing
        gridMinutes = if (wide) 180 else 60

        // Opening screen: the lantern animation plays once (3 s) while the last channel is already tuning underneath.
        findViewById<ImageView>(R.id.splash).let { splash ->
            splash.load(R.raw.splash) {
                repeatCount(0)
                memoryCachePolicy(coil.request.CachePolicy.DISABLED)
            }
            ui.postDelayed({
                splash.animate().alpha(0f).setDuration(400).withEndAction {
                    splash.visibility = View.GONE
                    splash.setImageDrawable(null)        // the animation's frames are released straight away
                }.start()
            }, 3_100)
        }

        groupsRv.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        groupsRv.itemAnimator = null
        groupsRv.adapter = groupsAdapter
        channelsRv.layoutManager = liveLayout
        channelsRv.itemAnimator = null
        channelsRv.setHasFixedSize(true)
        channelsRv.recycledViewPool.setMaxRecycledViews(0, 24)
        channelsRv.recycledViewPool.setMaxRecycledViews(1, 40)
        channelsRv.setItemViewCacheSize(4)
        channelsRv.adapter = gridAdapter
        rowsRv.layoutManager = LinearLayoutManager(this)
        rowsRv.itemAnimator = null
        rowsRv.adapter = rowsAdapter
        cardPool.setMaxRecycledViews(0, 24)
        cardPool.setMaxRecycledViews(1, 30)

        findViewById<View>(R.id.navHome).setOnClickListener { showPage(HOME) }
        findViewById<View>(R.id.navLive).setOnClickListener { showPage(GUIDE) }
        findViewById<View>(R.id.navMovies).setOnClickListener { showPage(MOVIES) }
        findViewById<View>(R.id.navSeries).setOnClickListener { showPage(SERIES) }
        findViewById<View>(R.id.navSearch).setOnClickListener { showPage(SEARCH) }
        findViewById<View>(R.id.settings).setOnClickListener { openSettings() }
        touch.setOnClickListener { showPanel() }

        searchBox.setOnEditorActionListener { v, _, _ ->
            // Search/Done on the keyboard: close it and jump to the first result.
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
            searchJob?.cancel()
            buildSearch(focusFirst = true)
            true
        }
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim() ?: ""
                if (q == searchText) return
                searchText = q
                searchJob?.cancel()
                searchJob = lifecycleScope.launch { delay(350); buildSearch(focusFirst = false) }   // wait for typing to pause
            }
        })

        engine = Engine(
            this,
            onStatus = { msg, sticky -> if (msg == null) status.visibility = View.GONE else say(msg, sticky) },
            onPlaying = { playing -> root.keepScreenOn = playing },
            onEnded = { vodNow?.let { v -> lifecycleScope.launch { io { db.clearResume(v.key) }; exitVod(save = false) } } },
        )
        playerView.player = engine.player
        playerView.setShowNextButton(false)
        playerView.setShowPreviousButton(false)
        playerView.controllerShowTimeoutMs = 3500

        onBackPressedDispatcher.addCallback(this) {
            when {
                vodNow != null && panel.visibility != View.VISIBLE -> exitVod(save = true)
                // Browsing with something playing: Back returns to the picture.
                panel.visibility == View.VISIBLE && engine.active -> { hidePanel(); current?.let { showBanner(it, it.now, it.next) } }
                System.currentTimeMillis() - lastBack < 2500 -> finish()
                else -> { lastBack = System.currentTimeMillis(); toast("Press back again to exit") }
            }
        }

        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            val last = io {
                db.trimGuide(now, GUIDE_BACK)
                prefs.getString("last_key", null)?.let { db.byKey(it) }
            }
            reloadLists()
            val canRefresh = Account.load(prefs) != null || !prefs.getString("m3u_url", "").isNullOrBlank()
            if (!hasChannels) {
                showPanel()
                if (canRefresh) syncChannels(quiet = false) else openSettings()
                return@launch
            }
            // Opens straight into live TV on the last channel, like a television does.
            if (last != null) play(last, -1) else showPanel()
            if (canRefresh && now - prefs.getLong("ch_time", 0) > 24 * HOUR) syncChannels(quiet = true)
            else if (now - prefs.getLong("epg_time", 0) > 12 * HOUR) syncGuide(quiet = true)
        }
    }

    override fun onStart() {
        super.onStart()
        ui.post(tick)
        if (started) engine.resume()
        started = true
    }

    override fun onStop() {
        super.onStop()
        ui.removeCallbacks(tick)
        saveVodPos()
        engine.hangUp()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        paged?.close()
        vPaged?.close()
        engine.release()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- remote / keys

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN && vodNow != null && panel.visibility != View.VISIBLE) {
            // Watching a film or episode: Left/Right skip, OK pauses, Back returns to the list.
            when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { engine.seekBy(-10_000); playerView.showController(); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { engine.seekBy(30_000); playerView.showController(); return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    if (e.repeatCount == 0) engine.togglePause()
                    playerView.showController(); return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { playerView.showController(); return true }
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN -> return true
            }
        }
        if (e.action == KeyEvent.ACTION_DOWN) {
            when (e.keyCode) {
                KeyEvent.KEYCODE_MENU -> { openSettings(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    if (e.repeatCount == 0) engine.togglePause()
                    return true
                }
                KeyEvent.KEYCODE_CHANNEL_UP -> { zap(1); return true }
                KeyEvent.KEYCODE_CHANNEL_DOWN -> { zap(-1); return true }
            }
            if (panel.visibility != View.VISIBLE) {
                when (e.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP -> { zap(1); return true }
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { zap(-1); return true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> { showPanel(); return true }
                }
            }
        }
        return super.dispatchKeyEvent(e)
    }

    private fun zap(step: Int) {
        if (vodNow != null) return
        val p = paged ?: return
        if (p.total == 0) return
        val base = if (currentPos in 0 until p.total) currentPos else if (step > 0) -1 else 0
        val pos = ((base + step) % p.total + p.total) % p.total
        currentPos = pos
        zapJob?.cancel()   // holding the button only tunes the channel you land on
        zapJob = lifecycleScope.launch {
            val ch = p.get(pos) ?: return@launch
            play(ch, pos)
        }
    }

    // ---------------------------------------------------------------- playback

    private fun playbackFor(ch: Ch): Playback {
        val a = Account.load(prefs)
        return if (ch.streamId > 0 && a != null) {
            Playback(a.hosts.map { a.live(it, ch.streamId) }, live = true, hls = a.hls, guessHls = false, ua = null, ref = null, label = ch.name)
        } else {
            Playback(listOf(ch.url), live = true, hls = ch.url.contains(".m3u8", true), guessHls = true, ua = ch.ua, ref = ch.ref, label = ch.name)
        }
    }

    private fun play(ch: Ch, pos: Int) {
        endVodUi()
        current = ch
        currentPos = pos
        prefs.edit().putString("last_key", ch.key).apply()
        engine.play(playbackFor(ch))
        if (panel.visibility == View.VISIBLE) hidePanel() else placePlayer(fullScreen = true)
        showBanner(ch, ch.now, ch.next)
        lifecycleScope.launch { io { db.touchRecent(ch.key) } }
        if (pos < 0) lifecycleScope.launch {
            val f = filter
            val found = io { db.position(f, ch) }
            if (current === ch && filter === f) currentPos = found
        }
    }

    private fun playCatchUp(ch: Ch, p: Prog) {
        val a = Account.load(prefs) ?: return
        engine.play(Playback(a.hosts.map { a.timeshift(it, ch.streamId, p) }, live = false, hls = false, guessHls = false, ua = null, ref = null, label = p.title))
        hidePanel()
        showBanner(ch, p, null)
    }

    private fun showBanner(ch: Ch, now: Prog?, next: Prog?) {
        findViewById<ImageView>(R.id.bannerLogo).load(ch.logo.ifBlank { null })
        findViewById<TextView>(R.id.bannerName).text = "${ch.num}   ${ch.name}"
        val t = System.currentTimeMillis()
        val nowTv = findViewById<TextView>(R.id.bannerNow)
        val nextTv = findViewById<TextView>(R.id.bannerNext)
        val bar = findViewById<ProgressBar>(R.id.bannerProgress)
        if (now != null) {
            nowTv.text = "${range(now)}   ${now.title}"
            val live = now.stop > t
            bar.progress = if (live) ((t - now.start) * 1000 / (now.stop - now.start).coerceAtLeast(1)).toInt() else 0
            bar.visibility = if (live) View.VISIBLE else View.GONE
            nextTv.text = when {
                !live -> "Catch-up"
                next != null -> "Next: ${timeFmt.format(Date(next.start))}   ${next.title}"
                else -> ""
            }
        } else {
            nowTv.text = groups.firstOrNull { (it.filter as? Filter.InCat)?.id == ch.cat }?.label ?: ""
            nextTv.text = ""
            bar.visibility = View.GONE
        }
        banner.visibility = View.VISIBLE
        ui.removeCallbacks(hideBanner)
        ui.postDelayed(hideBanner, 5000)
    }

    // ---------------------------------------------------------------- browsing: rail, header, pages

    private fun setHeader(title: String, sub: String, desc: String) {
        hTitle.text = title
        hSub.text = sub
        hDesc.text = desc
    }

    private fun headerFor(ch: Ch, p: Prog?) {
        val now = System.currentTimeMillis()
        val prog = p ?: ch.now
        if (prog == null) { setHeader(ch.name, "No guide information", ""); return }
        val live = prog.start <= now && prog.stop > now
        val left = if (live) "  ·  ${minLeft(prog, now)}" else ""
        val next = if (live && ch.next != null && p == null) "\nNext: ${ch.next!!.title}" else ""
        setHeader(prog.title, "${ch.name}  ·  ${range(prog)}$left", prog.desc + next)
    }

    private fun minLeft(p: Prog, now: Long): String {
        val m = ((p.stop - now + 59_999) / 60_000).toInt().coerceAtLeast(1)
        return if (m >= 60) "${m / 60} hr ${m % 60} min left" else "$m min left"
    }

    /** The video is a small picture in the header corner while browsing, and the whole screen while watching. */
    private fun placePlayer(fullScreen: Boolean) {
        val lp = playerView.layoutParams as FrameLayout.LayoutParams
        val preview = !fullScreen && wide && engine.active
        if (fullScreen) {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT; lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.gravity = Gravity.NO_GRAVITY; lp.setMargins(0, 0, 0, 0)
        } else {
            lp.width = dp(288); lp.height = dp(162)
            lp.gravity = Gravity.TOP or Gravity.END; lp.setMargins(0, dp(10), dp(12), 0)
        }
        playerView.layoutParams = lp
        playerView.visibility = if (fullScreen || preview) View.VISIBLE else View.INVISIBLE
        header.setPadding(0, dp(14), if (preview) dp(300) else 0, 0)
    }

    private fun showPanel() {
        banner.visibility = View.GONE
        ui.removeCallbacks(freeLists)
        panel.visibility = View.VISIBLE
        touch.visibility = View.GONE
        placePlayer(fullScreen = false)
        showPage(mode, focus = true)
    }

    /** Full-screen watching: lists, posters and logos are let go, so only the video costs memory. */
    private fun hidePanel() {
        if (panel.visibility != View.VISIBLE) return
        panel.visibility = View.GONE
        placePlayer(fullScreen = true)
        if (vodNow == null) touch.visibility = View.VISIBLE
        ui.removeCallbacks(freeLists)
        ui.postDelayed(freeLists, 20_000)   // not straight away, in case you pop right back into the list
    }

    private val freeLists = Runnable {
        if (panel.visibility != View.VISIBLE) {
            paged?.drop()
            vPaged?.drop()
            for (r in rows) r.paged.drop()
            (application as App).dropLogos()
        }
    }

    private fun showPage(p: Int, focus: Boolean = true) {
        mode = p
        findViewById<View>(R.id.navHome).isActivated = p == HOME
        findViewById<View>(R.id.navLive).isActivated = p == GUIDE
        findViewById<View>(R.id.navMovies).isActivated = p == MOVIES
        findViewById<View>(R.id.navSeries).isActivated = p == SERIES
        findViewById<View>(R.id.navSearch).isActivated = p == SEARCH
        val list = p == GUIDE || p == MOVIES || p == SERIES
        searchBox.visibility = if (p == SEARCH) View.VISIBLE else View.GONE
        groupsRv.visibility = if (list) View.VISIBLE else View.GONE
        timeHeader.visibility = if (p == GUIDE) View.VISIBLE else View.GONE
        channelsRv.visibility = if (list) View.VISIBLE else View.GONE
        rowsRv.visibility = if (list) View.GONE else View.VISIBLE
        empty.visibility = View.GONE
        groupsAdapter.notifyDataSetChanged()
        when (p) {
            GUIDE -> {
                if (channelsRv.adapter !== gridAdapter) { channelsRv.adapter = null; channelsRv.layoutManager = liveLayout; channelsRv.adapter = gridAdapter }
                current?.let { headerFor(it, null) } ?: setHeader("Live TV", "", "")
                applyFilter(focus)
            }
            MOVIES, SERIES -> {
                // As many columns as fit roughly 125dp posters.
                gridLayout.spanCount = ((resources.configuration.screenWidthDp - 180) / 125).coerceIn(2, 8)
                if (channelsRv.adapter !== vodAdapter) { channelsRv.adapter = null; channelsRv.layoutManager = gridLayout; channelsRv.adapter = vodAdapter }
                setHeader(kindName(p), "", "")
                lifecycleScope.launch {
                    loadVodGroups()
                    applyVodFilter()
                    if (focus) focusFirst(channelsRv)
                    // First visit: nothing stored yet, so fetch the section list and ask what to load.
                    val acct = Account.load(prefs)
                    val stored = io { db.vodCount(p, Filter.All) }
                    if (acct != null && stored == 0 && syncJob?.isActive != true) updateVod(p)
                    else if (acct != null && System.currentTimeMillis() - prefs.getLong("vod_time_$p", 0) > 3 * 24 * HOUR) syncVod(p, quiet = true)
                }
            }
            HOME -> buildHome(focus)
            SEARCH -> {
                setHeader("Search", "Channels, movies and series you have loaded", "")
                buildSearch(focusFirst = false)
                if (focus) searchBox.requestFocus()
            }
        }
    }

    private fun focusFirst(rv: RecyclerView) {
        rv.postDelayed({
            if (panel.visibility == View.VISIBLE) {
                val v = rv.findViewHolderForAdapterPosition(0)?.itemView
                if (v == null || !v.requestFocus()) rv.requestFocus()
            }
        }, 150)
    }

    private fun refreshOpenPage() {
        if (panel.visibility != View.VISIBLE) return
        when (mode) {
            GUIDE -> paged?.refresh()
            HOME -> buildHome(false)
        }
    }

    // ---------------------------------------------------------------- Home and Search rows

    private fun liveRow(title: String, f: Filter, total: Int) =
        RowData(title, false, total) { o, l -> db.page(f, o, l, System.currentTimeMillis()).map { Card.Live(it) } }

    private fun vodRow(title: String, kind: Int, f: Filter, total: Int) =
        RowData(title, true, total) { o, l -> db.vodPage(kind, f, o, l).map { Card.Title(it) } }

    private fun setRows(list: List<RowData>, emptyText: String, focus: Boolean) {
        rows = list
        rowsAdapter.notifyDataSetChanged()
        rowsRv.scrollToPosition(0)
        empty.text = emptyText
        empty.visibility = if (list.isEmpty() && (mode == HOME || mode == SEARCH)) View.VISIBLE else View.GONE
        if (focus && list.isNotEmpty()) rowsRv.postDelayed({
            if (panel.visibility == View.VISIBLE && !rowsRv.hasFocus()) rowsRv.requestFocus()
        }, 150)
    }

    /** Everything in one place: channels you watch, what you were in the middle of, then live sections, movies and series. */
    private fun buildHome(focus: Boolean) {
        if (current == null) setHeader("Lantern", "", "")
        rowsJob?.cancel()
        rowsJob = lifecycleScope.launch {
            val list = io {
                val out = ArrayList<RowData>()
                db.count(Filter.Recent).let { if (it > 0) out.add(liveRow("Recent channels", Filter.Recent, it)) }
                db.count(Filter.Fav).let { if (it > 0) out.add(liveRow("Favorite channels", Filter.Fav, it)) }
                val cont = db.resumes("", 40)
                if (cont.isNotEmpty()) out.add(RowData("Continue watching", true, cont.size) { o, l -> cont.drop(o).take(l).map { Card.Cont(it) } })
                db.count(Filter.All).let { if (it > 0) out.add(liveRow("Live now", Filter.All, it)) }
                for (c in db.vcats(MOVIES, true).take(6)) db.vodCount(MOVIES, Filter.InCat(c.id)).let { if (it > 0) out.add(vodRow("Movies  ·  ${c.name}", MOVIES, Filter.InCat(c.id), it)) }
                for (c in db.vcats(SERIES, true).take(6)) db.vodCount(SERIES, Filter.InCat(c.id)).let { if (it > 0) out.add(vodRow("Series  ·  ${c.name}", SERIES, Filter.InCat(c.id), it)) }
                for (c in db.categories(true).take(5)) db.count(Filter.InCat(c.id)).let { if (it > 0) out.add(liveRow("Live  ·  ${c.name}", Filter.InCat(c.id), it)) }
                out
            }
            if (mode == HOME) setRows(list, "Nothing loaded yet. Open Settings and log in to your provider or add a playlist link.", focus)
        }
    }

    private fun buildSearch(focusFirst: Boolean) {
        val q = searchText
        rowsJob?.cancel()
        rowsJob = lifecycleScope.launch {
            val list = if (q.length < 2) emptyList() else io {
                val f = Filter.Search(q)
                val out = ArrayList<RowData>()
                db.count(f).let { if (it > 0) out.add(liveRow("Channels", f, it)) }
                db.vodCount(MOVIES, f).let { if (it > 0) out.add(vodRow("Movies", MOVIES, f, it)) }
                db.vodCount(SERIES, f).let { if (it > 0) out.add(vodRow("Series", SERIES, f, it)) }
                out
            }
            if (mode != SEARCH) return@launch
            setRows(
                list,
                if (q.length < 2) "Type at least two letters."
                else "Nothing you have loaded matches \"$q\". Search covers the sections you ticked; add more in Settings (live TV) or with \"$UPDATE\" in Movies and Series.",
                focusFirst,
            )
        }
    }

    private val cardPool = RecyclerView.RecycledViewPool()

    private class RowHolder(v: View) : RecyclerView.ViewHolder(v) {
        val title: TextView = v.findViewById(R.id.rowTitle)
        val list: RecyclerView = v.findViewById(R.id.rowList)
    }

    private val rowsAdapter = object : RecyclerView.Adapter<RowHolder>() {
        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
            val h = RowHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_row, parent, false))
            h.list.layoutManager = LinearLayoutManager(parent.context, LinearLayoutManager.HORIZONTAL, false)
            h.list.itemAnimator = null
            h.list.setRecycledViewPool(cardPool)
            h.list.setHasFixedSize(true)
            return h
        }

        override fun onBindViewHolder(h: RowHolder, position: Int) {
            val r = rows[position]
            h.title.text = r.title
            h.list.layoutParams.height = dp(if (r.posters) 222 else 156)
            if (h.list.adapter !== r.adapter) h.list.adapter = r.adapter
        }
    }

    private class CardHolder(v: View, posters: Boolean) : RecyclerView.ViewHolder(v) {
        val image: ImageView = v.findViewById(if (posters) R.id.poster else R.id.logo)
        val title: TextView = v.findViewById(if (posters) R.id.title else R.id.name)
        val now: TextView? = v.findViewById(R.id.now)
        val progress: ProgressBar = v.findViewById(R.id.progress)
        var card: Card? = null
        var shown: String? = null
    }

    private inner class CardAdapter(val row: RowData) : RecyclerView.Adapter<CardHolder>() {
        override fun getItemCount() = row.total
        override fun getItemViewType(position: Int) = if (row.posters) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardHolder {
            val posters = viewType == 1
            val h = CardHolder(LayoutInflater.from(parent.context).inflate(if (posters) R.layout.item_poster else R.layout.item_card_live, parent, false), posters)
            h.itemView.setOnClickListener {
                when (val c = h.card) {
                    is Card.Live -> play(c.ch, -1)
                    is Card.Title -> openVod(c.v)
                    is Card.Cont -> playVod(c.r.key, c.r.title, c.r.icon, c.r.pos)
                    null -> {}
                }
            }
            h.itemView.setOnLongClickListener { (h.card as? Card.Live)?.let { toggleFavorite(it.ch) }; true }
            h.itemView.setOnFocusChangeListener { _, has -> if (has) h.card?.let { describe(it) } }
            return h
        }

        override fun onBindViewHolder(h: CardHolder, position: Int, payloads: MutableList<Any>) = onBindViewHolder(h, position)

        override fun onBindViewHolder(h: CardHolder, position: Int) {
            val c = row.paged.peek(position)
            h.card = c
            val icon: String?
            when (c) {
                is Card.Live -> {
                    icon = c.ch.logo
                    h.title.text = (if (c.ch.fav) "★ " else "") + c.ch.name
                    val p = c.ch.now
                    h.now?.text = p?.title ?: ""
                    if (p != null) {
                        h.progress.progress = ((System.currentTimeMillis() - p.start) * 1000 / (p.stop - p.start).coerceAtLeast(1)).toInt()
                        h.progress.visibility = View.VISIBLE
                    } else h.progress.visibility = View.INVISIBLE
                }
                is Card.Title -> { icon = c.v.icon; h.title.text = c.v.name; h.progress.visibility = View.INVISIBLE }
                is Card.Cont -> {
                    icon = c.r.icon; h.title.text = c.r.title
                    h.progress.progress = if (c.r.dur > 0) (c.r.pos * 1000 / c.r.dur).toInt() else 0
                    h.progress.visibility = View.VISIBLE
                }
                null -> { icon = null; h.title.text = "…"; h.now?.text = ""; h.progress.visibility = View.INVISIBLE }
            }
            if (icon != h.shown || icon == null) { h.image.load(icon?.ifBlank { null }); h.shown = icon }
            if (h.itemView.isFocused && c != null) describe(c)
        }
    }

    private fun describe(c: Card) {
        when (c) {
            is Card.Live -> headerFor(c.ch, null)
            is Card.Title -> setHeader(c.v.name, listOf(if (c.v.kind == MOVIES) "Movie" else "Series", c.v.year, if (c.v.rating.isNotEmpty()) "★ ${c.v.rating}" else "").filter { it.isNotEmpty() }.joinToString("  ·  "), "Press OK for details.")
            is Card.Cont -> setHeader(c.r.title, "Resume at ${clock(c.r.pos)}" + (if (c.r.dur > 0) " of ${clock(c.r.dur)}" else ""), "Press OK to carry on watching.")
        }
    }

    // ---------------------------------------------------------------- Live TV: the time-grid guide

    private fun windowStart(): Long { val now = System.currentTimeMillis(); return now - now % (30 * 60_000L) }

    /** Re-reads sections and the channel list from the database (after start-up or a sync). */
    private suspend fun reloadLists() {
        val cats = io { db.categories(enabledOnly = true) }
        groups = listOf(Group(ALL, Filter.All), Group(FAV, Filter.Fav), Group(RECENT, Filter.Recent)) + cats.map { Group(it.name, Filter.InCat(it.id)) }
        if (groups.none { it.label == group }) group = ALL
        hasChannels = io { db.count(Filter.All) } > 0
        // The channel list always exists (Up/Down while watching steps through it), whichever page is open.
        applyFilter(false)
        if (panel.visibility == View.VISIBLE) showPage(mode, focus = false)
    }

    private fun trackWidth(): Int {
        val w = if (channelsRv.width > 0) channelsRv.width else resources.displayMetrics.widthPixels - dp(150 + 24)
        return (w - dp(152)).coerceAtLeast(dp(120))
    }

    private fun buildTimeHeader() {
        timeHeader.removeAllViews()
        timeHeader.addView(TextView(this).apply { text = "CHANNEL"; textSize = 11f; setTextColor(0xFF7DE8B0.toInt()); gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), 0, 0, 0) },
            LinearLayout.LayoutParams(dp(152), ViewGroup.LayoutParams.MATCH_PARENT))
        val slot = trackWidth() * 30 / gridMinutes
        for (i in 0 until gridMinutes / 30) {
            timeHeader.addView(TextView(this).apply {
                text = timeFmt.format(Date(gridStart + i * 30 * 60_000L)); textSize = 12f; setTextColor(0xB0FFFFFF.toInt())
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), 0, 0, 0)
            }, LinearLayout.LayoutParams(slot, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    private fun applyFilter(focus: Boolean = false) {
        val f = groups.firstOrNull { it.label == group }?.filter ?: Filter.All
        filter = f
        gridStart = windowStart()
        val from = gridStart
        val to = gridStart + gridMinutes * 60_000L
        filterJob?.cancel()
        filterJob = lifecycleScope.launch {
            val cur = current
            val (total, pos) = io { db.count(f) to (if (cur != null) db.position(f, cur) else -1) }
            paged?.close()
            paged = Paged(lifecycleScope, total, { off, lim -> db.pageGrid(f, off, lim, System.currentTimeMillis(), from, to) }) { fromRow, n ->
                ui.post { if (mode == GUIDE) gridAdapter.notifyItemRangeChanged(fromRow, n, TICK) }
            }
            currentPos = pos
            if (mode != GUIDE) return@launch
            buildTimeHeader()
            gridAdapter.notifyDataSetChanged()
            val at = if (pos >= 0) pos else 0
            liveLayout.scrollToPositionWithOffset(at, dp(58))
            empty.text = when {
                !hasChannels -> "Nothing loaded yet. Open Settings and log in to your provider or add a playlist link."
                f is Filter.Fav -> "No favorites yet. Press and hold OK on a channel to add it."
                f is Filter.Recent -> "Channels you watch will show up here."
                else -> "No channels here."
            }
            empty.visibility = if (total == 0) View.VISIBLE else View.GONE
            if (focus && total > 0) channelsRv.postDelayed({
                val row = channelsRv.findViewHolderForAdapterPosition(at) as? GridHolder
                if (panel.visibility == View.VISIBLE && mode == GUIDE) (row?.cells?.firstOrNull { it.visibility == View.VISIBLE } ?: row?.chan)?.requestFocus()
            }, 150)
        }
    }

    private fun selectGroup(g: Group, clicked: Boolean) {
        if (mode == MOVIES || mode == SERIES) {
            if (g.label == UPDATE) { if (clicked) updateVod(mode); return }
            if (g.label == vGroup) return
            vGroup = g.label
        } else {
            if (g.label == group) return
            group = g.label
        }
        for (i in 0 until groupsRv.childCount) {
            val v = groupsRv.getChildAt(i)
            v.isActivated = v.tag == g.label
        }
        if (mode == GUIDE) applyFilter() else applyVodFilter()
    }

    private fun toggleFavorite(ch: Ch) {
        lifecycleScope.launch {
            val on = !ch.fav
            io { db.setFav(ch, on) }
            toast(if (on) "Added to favorites" else "Removed from favorites")
            if (mode == GUIDE && filter is Filter.Fav) applyFilter() else refreshOpenPage()
        }
    }

    /** What already aired on a channel with catch-up, newest first, to replay. */
    private fun showEarlier(ch: Ch) {
        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            val past = io { db.schedule(ch.epgId, now - GUIDE_BACK, 200) }.filter { it.stop <= now }.reversed()
            if (past.isEmpty()) { toast("Nothing earlier is listed for ${ch.name}"); return@launch }
            AlertDialog.Builder(this@MainActivity).setTitle("${ch.name}: earlier today")
                .setItems(past.map { "${range(it)}   ${it.title}" }.toTypedArray()) { _, i -> playCatchUp(ch, past[i]) }
                .setNegativeButton("Close", null).show()
        }
    }

    private fun range(p: Prog): String {
        val a = Date(p.start)
        val today = Calendar.getInstance()
        val day = Calendar.getInstance().apply { time = a }
        val prefix = if (today.get(Calendar.DAY_OF_YEAR) == day.get(Calendar.DAY_OF_YEAR)) "" else dayFmt.format(a)
        return "$prefix${timeFmt.format(a)} – ${timeFmt.format(Date(p.stop))}"
    }

    private class GridHolder(v: View) : RecyclerView.ViewHolder(v) {
        val chan: View = v.findViewById(R.id.chan)
        val logo: ImageView = v.findViewById(R.id.logo)
        val name: TextView = v.findViewById(R.id.name)
        val track: LinearLayout = v.findViewById(R.id.track)
        val cells = ArrayList<TextView>()
        var ch: Ch? = null
        var shown: String? = null
    }

    private val gridAdapter = object : RecyclerView.Adapter<GridHolder>() {
        override fun getItemCount() = paged?.total ?: 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GridHolder {
            val h = GridHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_grid_row, parent, false))
            // The channel cell: OK tunes in; on channels with catch-up it lists what already aired.
            h.chan.setOnClickListener { h.ch?.let { c -> if (c.archive > 0 && c.streamId > 0) showEarlier(c) else play(c, h.bindingAdapterPosition) } }
            h.chan.setOnLongClickListener { h.ch?.let { toggleFavorite(it) }; true }
            h.chan.setOnFocusChangeListener { _, has -> if (has) h.ch?.let { c -> headerFor(c, null); if (c.archive > 0) hDesc.text = "Press OK to replay something that already aired.\n" + hDesc.text } }
            return h
        }

        override fun onBindViewHolder(h: GridHolder, position: Int, payloads: MutableList<Any>) = onBindViewHolder(h, position)

        /** Hands out one programme cell, re-using the row's existing views. */
        private fun cell(h: GridHolder, i: Int): TextView {
            if (i < h.cells.size) return h.cells[i]
            val tv = TextView(h.itemView.context).apply {
                setBackgroundResource(R.drawable.cell_bg)
                isFocusable = true; isClickable = true; isLongClickable = true
                setTextColor(0xFFFFFFFF.toInt()); textSize = 13f; maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), 0, dp(6), 0)
            }
            h.track.addView(tv)
            h.cells.add(tv)
            return tv
        }

        override fun onBindViewHolder(h: GridHolder, position: Int) {
            val ch = paged?.peek(position)
            h.ch = ch
            val now = System.currentTimeMillis()
            val t0 = gridStart
            val t1 = gridStart + gridMinutes * 60_000L
            val width = trackWidth()
            var used = 0
            var n = 0
            fun put(from: Long, to: Long, p: Prog?) {
                val w = ((to - from) * width / (t1 - t0)).toInt()
                if (w <= 0) return
                val tv = cell(h, n++)
                tv.visibility = View.VISIBLE
                tv.layoutParams = LinearLayout.LayoutParams(w - dp(2), ViewGroup.LayoutParams.MATCH_PARENT).apply { rightMargin = dp(2) }
                used += w
                val onNow = from <= now && to > now
                val title = p?.title ?: (if (ch == null) "…" else "No guide information")
                tv.maxLines = if (w < dp(120)) 1 else 2      // narrow cells stay on one line instead of breaking mid-word
                tv.text = when {
                    w < dp(44) -> ""
                    onNow && p != null && w >= dp(120) -> "${minLeft(p, now).uppercase()}\n$title"
                    else -> title
                }
                tv.isActivated = onNow && ch != null && ch.key == current?.key
                tv.alpha = if (p == null) 0.6f else 1f
                tv.setOnClickListener {
                    val c = h.ch ?: return@setOnClickListener
                    if (from <= System.currentTimeMillis()) play(c, h.bindingAdapterPosition)
                    else toast("${p?.title ?: c.name} starts at ${timeFmt.format(Date(from))}")
                }
                tv.setOnLongClickListener { h.ch?.let { toggleFavorite(it) }; true }
                tv.setOnFocusChangeListener { _, has -> if (has) h.ch?.let { headerFor(it, p) } }
                if (tv.isFocused && ch != null) headerFor(ch, p)
            }
            if (ch == null) {
                h.name.text = ""
                if (h.shown != null) { h.logo.load(null as String?); h.shown = null }
                put(t0, t1, null)
            } else {
                h.name.text = (if (ch.fav) "★ " else "") + ch.name
                if (h.shown != ch.logo) { h.logo.load(ch.logo.ifBlank { null }); h.shown = ch.logo }
                var cursor = t0
                for (p in ch.sched) {
                    val a = maxOf(p.start, t0)
                    val b = minOf(p.stop, t1)
                    if (b <= cursor) continue
                    if (a > cursor + 60_000) put(cursor, a, null)        // a hole in the listings
                    put(maxOf(a, cursor), b, p)
                    cursor = b
                    if (cursor >= t1) break
                }
                if (cursor < t1) put(cursor, t1, null)
            }
            for (i in n until h.cells.size) h.cells[i].visibility = View.GONE
            h.chan.isActivated = ch != null && ch.key == current?.key
        }
    }


    // ---------------------------------------------------------------- syncing (all off the screen thread)

    private fun progress(label: String): (Int) -> Unit = { n -> ui.post { say("$label: %,d".format(n), sticky = true) } }

    /** One sync at a time. [work] returns the message to show when it is done. */
    private fun sync(quiet: Boolean, work: suspend () -> String?) {
        if (syncJob?.isActive == true) {
            if (!quiet) toast("Still busy with the last update")
            return
        }
        syncJob = lifecycleScope.launch {
            try {
                val msg = work()
                if (!quiet && msg != null) say(msg)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!quiet) say("${step.ifEmpty { "That" }} didn't work: ${e.message ?: e.javaClass.simpleName}", sticky = true)
            }
        }
    }

    private fun login(hosts: List<String>, user: String, pass: String, hls: Boolean) = sync(false) {
        step = "Login"
        say("Logging in…", sticky = true)
        val probe = Account(hosts, user, pass, hls, null)
        val (info, host) = io { Sync.login(probe) }
        val exp = if (info.expires > 0) DateFormat.getDateInstance().format(Date(info.expires)) else "no end date"
        prefs.edit()
            .putString("x_hosts", hosts.joinToString("\n")).putString("x_user", user).putString("x_pass", pass)
            .putBoolean("x_hls", hls).putString("x_active", host).putString("x_tz", info.tz)
            .putString("x_info", "Account ${info.status.ifEmpty { "ok" }}, valid until $exp, ${info.maxConnections} connection(s) allowed")
            .putString("m3u_url", "").apply()
        val acct = Account.load(prefs)!!
        step = "Getting the section list"
        val firstTime = io { db.categories(false).isEmpty() }
        val cats = io {
            db.saveCategories(Sync.categories(acct), defaultEnabled = false)
            db.categories(false)
        }
        status.visibility = View.GONE
        pickSections(0, cats, if (firstTime) "Pick the live TV sections you want" else "Live TV sections to load") { ids ->
            io { db.setEnabled(ids) }
            syncChannels(quiet = false)
        }
        null
    }

    /**
     * [which] is 0 for live TV, 1 for movies, 2 for series. Until a choice has been saved for it,
     * every section starts unticked, so you tick the few you want instead of unticking hundreds.
     */
    private fun pickSections(which: Int, cats: List<Cat>, title: String, onSave: suspend (Set<String>) -> Unit) {
        if (cats.isEmpty()) { toast("The provider sent no sections"); return }
        val chosenBefore = prefs.getBoolean("picked_$which", false)
        val names = cats.map { it.name }.toTypedArray()
        val checked = BooleanArray(cats.size) { chosenBefore && cats[it].enabled }
        val d = AlertDialog.Builder(this)
            .setTitle("$title (${cats.size})")
            .setMultiChoiceItems(names, checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Save and load", null)
            .setNeutralButton("All / none", null)
            .setNegativeButton("Cancel", null)
            .create()
        d.show()
        d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val on = !checked.all { it }
            for (i in checked.indices) { checked[i] = on; d.listView.setItemChecked(i, on) }
        }
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val ids = cats.filterIndexed { i, _ -> checked[i] }.mapTo(HashSet()) { it.id }
            if (ids.isEmpty()) { toast("Pick at least one section"); return@setOnClickListener }
            d.dismiss()
            prefs.edit().putBoolean("picked_$which", true).apply()
            lifecycleScope.launch {
                syncJob?.join()
                onSave(ids)
            }
        }
    }

    private fun syncChannels(quiet: Boolean) = sync(quiet) {
        val acct = Account.load(prefs)
        val link = prefs.getString("m3u_url", "") ?: ""
        val n: Int
        step = "Loading channels"
        if (acct != null && link.isBlank()) {
            if (!quiet) say("Loading channels…", sticky = true)
            n = slow { Sync.channels(acct, db, if (quiet) { _ -> } else progress("Channels")) }
        } else if (link.isNotBlank()) {
            if (!quiet) say("Loading playlist…", sticky = true)
            val epg = slow {
                Net.get(link).use { Sync.m3u(Net.body(it).bufferedReader(), db, if (quiet) { _ -> } else progress("Channels")) }
            }
            if ((prefs.getString("epg_url", "") ?: "").isBlank() && !epg.isNullOrBlank()) prefs.edit().putString("epg_url", epg).apply()
            n = io { db.count(Filter.All) }
        } else return@sync null
        prefs.edit().putLong("ch_time", System.currentTimeMillis()).apply()
        reloadLists()
        if (!quiet) showPanel()
        val g = runCatching { guideNow(quiet) }.getOrElse { if (quiet) null else "guide failed (${it.message})" }
        "%,d channels loaded".format(n) + (if (g != null) ", $g" else "")
    }

    private fun syncGuide(quiet: Boolean) = sync(quiet) { step = "Loading the guide"; guideNow(quiet) }

    /** Downloads the guide straight into the database. Returns a short result line, or null when there is no guide source. */
    private suspend fun guideNow(quiet: Boolean): String? {
        val custom = prefs.getString("epg_url", "") ?: ""
        val acct = Account.load(prefs)
        if (custom.isBlank() && acct == null) return null
        if (!quiet) say("Loading TV guide…", sticky = true)
        val now = System.currentTimeMillis()
        val onProgress = if (quiet) { _: Int -> } else progress("Guide entries")
        val rows = slow {
            if (custom.isNotBlank()) Net.get(custom).use { Sync.guide(Net.body(it), db, now, GUIDE_BACK, GUIDE_AHEAD, onProgress) }
            else Sync.withHosts(acct!!.hosts) { h ->
                Net.get(acct.xmltv(h)).use { Sync.guide(Net.body(it), db, now, GUIDE_BACK, GUIDE_AHEAD, onProgress) }
            }.first
        }
        prefs.edit().putLong("epg_time", now).apply()
        refreshOpenPage()
        return if (rows == 0) "the guide has nothing for your channels" else "guide ready"
    }

    private fun syncM3uFile(uri: Uri) = sync(false) {
        say("Reading playlist…", sticky = true)
        val epg = slow {
            val input = contentResolver.openInputStream(uri) ?: throw IOException("Could not open that file")
            input.use { Sync.m3u(Net.gunzip(it).bufferedReader(), db, progress("Channels")) }
        }
        // A playlist file replaces a provider login as the source.
        val e = prefs.edit().putString("m3u_url", "").putString("x_hosts", "").putLong("ch_time", System.currentTimeMillis())
        if (!epg.isNullOrBlank()) e.putString("epg_url", epg)
        e.apply()
        reloadLists()
        showPanel()
        val g = runCatching { guideNow(false) }.getOrNull()
        "Playlist loaded" + (if (g != null) ", $g" else "")
    }

    private fun syncGuideFile(uri: Uri) = sync(false) {
        say("Reading TV guide…", sticky = true)
        val now = System.currentTimeMillis()
        val rows = slow {
            val input = contentResolver.openInputStream(uri) ?: throw IOException("Could not open that file")
            input.use { Sync.guide(Net.gunzip(it), db, now, GUIDE_BACK, GUIDE_AHEAD, progress("Guide entries")) }
        }
        prefs.edit().putLong("epg_time", now).apply()
        refreshOpenPage()
        if (rows == 0) "That guide has nothing for your channels" else "Guide ready"
    }

    // ---------------------------------------------------------------- movies and series

    private fun kindName(kind: Int) = if (kind == 1) "Movies" else "Series"

    private fun kindPrefix(kind: Int) = if (kind == 1) "movie/" else "series/"

    private suspend fun loadVodGroups() {
        val kind = mode
        val cats = io { db.vcats(kind, enabledOnly = true) }
        vGroups = listOf(Group(CONT, Filter.Fav), Group("All ${kindName(kind).lowercase()}", Filter.All)) +
            cats.map { Group(it.name, Filter.InCat(it.id)) } + Group(UPDATE, Filter.All)
        if (vGroups.none { it.label == vGroup } || vGroup == UPDATE) vGroup = vGroups[1].label
        groupsAdapter.notifyDataSetChanged()
    }

    private fun applyVodFilter() {
        val kind = mode
        if (kind == 0) return
        val f = if (query.isNotEmpty()) Filter.Search(query) else vGroups.firstOrNull { it.label == vGroup }?.filter ?: Filter.All
        filterJob?.cancel()
        filterJob = lifecycleScope.launch {
            vPaged?.close()
            val total: Int
            if (f is Filter.Fav) {
                val list = io { db.resumes(kindPrefix(kind), 60) }
                conts = list; vPaged = null; total = list.size
            } else {
                total = io { db.vodCount(kind, f) }
                conts = null
                vPaged = Paged(lifecycleScope, total, { off, lim -> db.vodPage(kind, f, off, lim) }) { from, n ->
                    ui.post { if (mode == kind) vodAdapter.notifyItemRangeChanged(from, n, TICK) }
                }
            }
            vodAdapter.notifyDataSetChanged()
            channelsRv.scrollToPosition(0)
            empty.text = when {
                Account.load(prefs) == null -> "${kindName(kind)} come from a provider login. Add one in Settings."
                query.isNotEmpty() -> "Nothing in the ${kindName(kind).lowercase()} you have loaded matches \"$query\". Search only covers the sections you ticked. \"$UPDATE\" on the left adds more."
                f is Filter.Fav -> "Nothing in progress. Films and episodes you start show up here."
                else -> "Nothing loaded yet. Choose \"$UPDATE\" at the end of the row above."
            }
            empty.visibility = if (total == 0) View.VISIBLE else View.GONE
        }
    }

    /** Fetch the provider's section list for films or series, let the user pick, then load the catalogue. */
    private fun updateVod(kind: Int) {
        val acct = Account.load(prefs)
        if (acct == null) { toast("Log in to a provider first"); return }
        sync(false) {
            step = "Getting the ${kindName(kind).lowercase()} section list"
            say("Getting ${kindName(kind).lowercase()} sections…", sticky = true)
            val cats = io {
                db.saveVcats(kind, Sync.vodCategories(acct, kind), defaultEnabled = false)
                db.vcats(kind, false)
            }
            status.visibility = View.GONE
            pickSections(kind, cats, "${kindName(kind)} sections to load") { ids ->
                io { db.setVcatsEnabled(kind, ids) }
                syncVod(kind, quiet = false)
            }
            null
        }
    }

    private fun syncVod(kind: Int, quiet: Boolean) = sync(quiet) {
        val acct = Account.load(prefs) ?: return@sync null
        step = "Loading ${kindName(kind).lowercase()}"
        if (!quiet) say("Loading ${kindName(kind).lowercase()}…", sticky = true)
        val n = slow { Sync.vod(acct, db, kind, if (quiet) { _ -> } else progress(kindName(kind))) }
        prefs.edit().putLong("vod_time_$kind", System.currentTimeMillis()).apply()
        if (mode == kind) { loadVodGroups(); applyVodFilter() }
        "%,d ${kindName(kind).lowercase()} loaded".format(n)
    }

    private fun clock(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    private fun openVod(v: Vod) {
        val acct = Account.load(prefs) ?: return
        val view = layoutInflater.inflate(R.layout.dialog_vod, null)
        val meta = view.findViewById<TextView>(R.id.meta)
        val plot = view.findViewById<TextView>(R.id.plot)
        val play = view.findViewById<TextView>(R.id.play)
        val restart = view.findViewById<View>(R.id.restart)
        val list = view.findViewById<android.widget.ListView>(R.id.episodes)
        view.findViewById<ImageView>(R.id.poster).load(v.icon.ifBlank { null })
        val d = AlertDialog.Builder(this).setTitle(v.name + (if (v.year.isNotEmpty()) " (${v.year})" else "")).setView(view).setNegativeButton("Close", null).create()

        if (v.kind == 1) {
            var ext = v.ext
            fun key() = "movie/${v.sid}.$ext"
            // A saved position is found by film id, whatever file type it was saved under.
            play.setOnClickListener { d.dismiss(); lifecycleScope.launch { val r = io { db.resumes("movie/${v.sid}.", 1).firstOrNull() }; playVod(r?.key ?: key(), v.name, v.icon, r?.pos ?: 0) } }
            restart.setOnClickListener { d.dismiss(); playVod(key(), v.name, v.icon, 0) }
            lifecycleScope.launch {
                val info = runCatching { io { Sync.movieInfo(acct, v.sid) } }.getOrNull()
                if (info?.ext != null) ext = info.ext
                val r = io { db.resumes("movie/${v.sid}.", 1).firstOrNull() }
                meta.text = info?.meta?.ifEmpty { null } ?: (if (v.rating.isNotEmpty()) "★ ${v.rating}" else "")
                plot.text = info?.plot ?: ""
                if (r != null && r.pos > 0) { play.text = "Resume ${clock(r.pos)}"; restart.visibility = View.VISIBLE }
            }
        } else {
            view.findViewById<View>(R.id.buttons).visibility = View.GONE
            list.visibility = View.VISIBLE
            lifecycleScope.launch {
                val info = runCatching { io { Sync.seriesInfo(acct, v.sid) } }.getOrNull()
                if (info == null) { meta.text = "Could not load the episode list. Try again."; return@launch }
                val marks = io { db.resumes("series/", 500).associateBy { it.key.substringBeforeLast('.') } }
                meta.text = info.meta.ifEmpty { "${info.episodes.size} episodes" }
                plot.text = info.plot
                plot.maxLines = 3
                val eps = info.episodes
                val rows = eps.map { e ->
                    val r = marks["series/${e.id}"]
                    "S${e.season} · E${e.num}   ${e.title}" + (if (e.minutes > 0) "   ${e.minutes} min" else "") + (if (r != null) "   ▸ ${clock(r.pos)}" else "")
                }
                list.adapter = android.widget.ArrayAdapter(this@MainActivity, android.R.layout.simple_list_item_1, rows)
                list.setOnItemClickListener { _, _, i, _ ->
                    val e = eps[i]
                    val key = "series/${e.id}.${e.ext}"
                    d.dismiss()
                    val r = marks["series/${e.id}"]
                    playVod(r?.key ?: key, "${v.name} · S${e.season} E${e.num}", v.icon, r?.pos ?: 0)
                }
                if (eps.isEmpty()) meta.text = "The provider lists no episodes for this series."
                list.requestFocus()
            }
        }
        d.show()
        if (v.kind == 1) play.requestFocus()
    }

    private fun playVod(key: String, title: String, icon: String, startAt: Long) {
        val a = Account.load(prefs) ?: return
        saveVodPos()
        vodNow = VodNow(key, title, icon)
        engine.play(Playback(a.hosts.map { a.vod(it, key) }, live = false, hls = false, guessHls = false, ua = null, ref = null, label = title, startAt = startAt))
        hidePanel()
        banner.visibility = View.GONE
        touch.visibility = View.GONE          // the player's own controls take taps while a film plays
        playerView.useController = true
        playerView.showController()
        ui.removeCallbacks(savePos)
        ui.postDelayed(savePos, 10_000)
    }

    /** Remembers where you are, or forgets the title once you are within the last 5%. */
    private fun saveVodPos() {
        val v = vodNow ?: return
        val pos = engine.player.currentPosition
        val dur = engine.player.duration
        if (pos <= 5_000 || dur <= 0) return
        val done = pos > dur * 95 / 100
        lifecycleScope.launch { io { if (done) db.clearResume(v.key) else db.saveResume(v.key, v.title, v.icon, pos, dur) } }
    }

    private fun endVodUi() {
        vodNow = null
        ui.removeCallbacks(savePos)
        playerView.useController = false
        touch.visibility = View.VISIBLE
    }

    private fun exitVod(save: Boolean) {
        if (save) saveVodPos()
        endVodUi()
        engine.stop()
        showPanel()
    }

    private class VodHolder(v: View) : RecyclerView.ViewHolder(v) {
        val poster: ImageView = v.findViewById(R.id.poster)
        val title: TextView = v.findViewById(R.id.title)
        val progress: ProgressBar = v.findViewById(R.id.progress)
        var vod: Vod? = null
        var resume: Resume? = null
        var shown: String? = null
    }

    private val vodAdapter = object : RecyclerView.Adapter<VodHolder>() {
        override fun getItemCount() = conts?.size ?: (vPaged?.total ?: 0)
        override fun getItemViewType(position: Int) = 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VodHolder {
            val h = VodHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_vod, parent, false))
            h.itemView.setOnClickListener {
                val r = h.resume
                val v = h.vod
                if (r != null) playVod(r.key, r.title, r.icon, r.pos) else if (v != null) openVod(v)
            }
            h.itemView.setOnFocusChangeListener { _, has ->
                if (has) (h.resume?.let { Card.Cont(it) } ?: h.vod?.let { Card.Title(it) })?.let { describe(it) }
            }
            return h
        }

        override fun onBindViewHolder(h: VodHolder, position: Int, payloads: MutableList<Any>) = onBindViewHolder(h, position)

        override fun onBindViewHolder(h: VodHolder, position: Int) {
            val r = conts?.getOrNull(position)
            val v = if (conts == null) vPaged?.peek(position) else null
            h.resume = r
            h.vod = v
            val icon = r?.icon ?: v?.icon
            h.title.text = r?.title ?: v?.name ?: "…"
            if (icon != h.shown || icon == null) { h.poster.load(icon?.ifBlank { null }); h.shown = icon }
            if (r != null && r.dur > 0) {
                h.progress.progress = (r.pos * 1000 / r.dur).toInt()
                h.progress.visibility = View.VISIBLE
            } else h.progress.visibility = View.INVISIBLE
        }
    }

    // ---------------------------------------------------------------- settings

    private fun openSettings() {
        val v = layoutInflater.inflate(R.layout.dialog_settings, null)
        val xHost = v.findViewById<EditText>(R.id.xHost)
        val xBackups = v.findViewById<EditText>(R.id.xBackups)
        val xUser = v.findViewById<EditText>(R.id.xUser)
        val xPass = v.findViewById<EditText>(R.id.xPass)
        val xHls = v.findViewById<CheckBox>(R.id.xHls)
        val m3u = v.findViewById<EditText>(R.id.m3uUrl)
        val epgUrl = v.findViewById<EditText>(R.id.epgUrl)
        val ua = v.findViewById<EditText>(R.id.ua)
        val info = v.findViewById<TextView>(R.id.info)

        val hosts = (prefs.getString("x_hosts", "") ?: "").split('\n').filter { it.isNotBlank() }
        xHost.setText(hosts.firstOrNull() ?: "")
        xBackups.setText(hosts.drop(1).joinToString(", "))
        xUser.setText(prefs.getString("x_user", ""))
        xPass.setText(prefs.getString("x_pass", ""))
        xHls.isChecked = prefs.getBoolean("x_hls", false)
        m3u.setText(prefs.getString("m3u_url", ""))
        epgUrl.setText(prefs.getString("epg_url", ""))
        ua.setText(Net.userAgent)
        val help = "Remote: OK opens the channel list, Up/Down or CH+/CH- changes channel, Play/Pause pauses, " +
            "hold OK on a channel to favorite it. Channels refresh daily, the guide twice a day."
        info.text = help
        lifecycleScope.launch {
            val (n, g) = io { db.count(Filter.All) to db.guideChannels() }
            val acct = if (hosts.isNotEmpty()) (prefs.getString("x_info", "") ?: "") + "\n" else ""
            info.text = "$acct%,d channels stored · guide for %,d of them\n$help".format(n, g)
        }

        val d = AlertDialog.Builder(this).setTitle("Settings").setView(v).setNegativeButton("Close", null).create()

        fun saveCommon() {
            val agent = ua.text.toString().trim()
            Net.userAgent = agent.ifEmpty { Net.DEFAULT_UA }
            val e = epgUrl.text.toString().trim()
            prefs.edit().putString("ua", agent).putString("epg_url", e).putBoolean("x_hls", xHls.isChecked).apply()
        }
        fun link(e: EditText): String? {
            val s = e.text.toString().trim()
            if (s.startsWith("http://", true) || s.startsWith("https://", true)) return s
            toast("Enter a link that starts with http:// or https://")
            return null
        }
        fun doLogin(host: String, user: String, pass: String) {
            val all = (listOf(host) + xBackups.text.toString().split(',', '\n', ' ')).map { Account.cleanHost(it) }.filter { it.isNotEmpty() }.distinct()
            if (all.isEmpty() || user.isEmpty() || pass.isEmpty()) { toast("Fill in server, username and password"); return }
            saveCommon()
            d.dismiss()
            login(all, user, pass, xHls.isChecked)
        }
        fun pick(forEpg: Boolean) {
            saveCommon()
            pickingEpg = forEpg
            d.dismiss()
            try {
                picker.launch(arrayOf("*/*"))
            } catch (e: ActivityNotFoundException) {
                toast("This device has no file picker. Use a link instead.")
            }
        }

        v.findViewById<View>(R.id.xLogin).setOnClickListener { doLogin(xHost.text.toString(), xUser.text.toString().trim(), xPass.text.toString().trim()) }
        v.findViewById<View>(R.id.xCats).setOnClickListener {
            saveCommon()
            d.dismiss()
            lifecycleScope.launch {
                val cats = io { db.categories(false) }
                if (Account.load(prefs) == null || cats.isEmpty()) toast("Log in to a provider first")
                else pickSections(0, cats, "Live TV sections to load") { ids -> io { db.setEnabled(ids) }; syncChannels(quiet = false) }
            }
        }
        v.findViewById<View>(R.id.m3uLoad).setOnClickListener {
            val url = link(m3u) ?: return@setOnClickListener
            // A provider's "get.php" link carries the login, and logging in is far lighter than its giant playlist.
            val asLogin = Account.fromM3uLink(url)
            if (asLogin != null) { doLogin(asLogin.first, asLogin.second, asLogin.third); return@setOnClickListener }
            saveCommon()
            prefs.edit().putString("m3u_url", url).putString("x_hosts", "").apply()
            d.dismiss()
            syncChannels(quiet = false)
        }
        v.findViewById<View>(R.id.epgLoad).setOnClickListener {
            if (epgUrl.text.toString().isNotBlank() && link(epgUrl) == null) return@setOnClickListener
            saveCommon()
            d.dismiss()
            syncGuide(quiet = false)
        }
        v.findViewById<View>(R.id.m3uPick).setOnClickListener { pick(false) }
        v.findViewById<View>(R.id.epgPick).setOnClickListener { pick(true) }
        v.findViewById<View>(R.id.refresh).setOnClickListener { saveCommon(); d.dismiss(); syncChannels(quiet = false) }
        d.setOnDismissListener { saveCommon() }
        d.show()
    }

    private fun say(msg: String, sticky: Boolean = false) {
        status.text = msg
        status.visibility = View.VISIBLE
        ui.removeCallbacks(hideStatus)
        if (!sticky) ui.postDelayed(hideStatus, 4000)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- section chips

    private class Holder(v: View) : RecyclerView.ViewHolder(v)

    private val groupsAdapter = object : RecyclerView.Adapter<Holder>() {
        private fun list() = when (mode) { GUIDE -> groups; MOVIES, SERIES -> vGroups; else -> emptyList() }
        override fun getItemCount() = list().size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_group, parent, false))

        override fun onBindViewHolder(h: Holder, position: Int) {
            val g = list()[position]
            val tv = h.itemView as TextView
            tv.text = g.label
            tv.tag = g.label
            tv.isActivated = g.label == (if (mode == GUIDE) group else vGroup)
            tv.setOnClickListener { selectGroup(g, true) }
        }
    }
}
