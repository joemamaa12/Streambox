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
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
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
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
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

class MainActivity : ComponentActivity() {

    private companion object {
        const val ALL = "All channels"
        const val FAV = "★ Favorites"
        const val HOUR = 3_600_000L
        const val GUIDE_BACK = 6 * HOUR      // keep 6 hours of past listings (also the catch-up window shown)
        const val GUIDE_AHEAD = 48 * HOUR    // and two days ahead
        const val TICK = "tick"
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
    private lateinit var guideTitle: TextView
    private lateinit var guideEmpty: TextView
    private lateinit var groupsRv: RecyclerView
    private lateinit var channelsRv: RecyclerView
    private lateinit var programmesRv: RecyclerView

    private var groups: List<Group> = listOf(Group(ALL, Filter.All), Group(FAV, Filter.Fav))
    private var group: String = ALL
    private var filter: Filter = Filter.All
    private var query = ""
    private var paged: Paged? = null
    private var hasChannels = false

    private var current: Ch? = null
    private var currentPos = -1
    private var guideFor: Ch? = null
    private var programmes: List<Prog> = emptyList()

    private var started = false
    private var pickingEpg = false
    private var lastBack = 0L
    private var syncJob: Job? = null
    private var filterJob: Job? = null
    private var guideJob: Job? = null
    private var zapJob: Job? = null
    private var searchJob: Job? = null

    private val ui = Handler(Looper.getMainLooper())
    private val hideBanner = Runnable { banner.visibility = View.GONE }
    private val hideStatus = Runnable { status.visibility = View.GONE }
    private val tick = object : Runnable {
        override fun run() {
            if (panel.visibility == View.VISIBLE) paged?.refresh()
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
        guideTitle = findViewById(R.id.guideTitle)
        guideEmpty = findViewById(R.id.guideEmpty)
        groupsRv = findViewById(R.id.groups)
        channelsRv = findViewById(R.id.channels)
        programmesRv = findViewById(R.id.programmes)
        root.keepScreenOn = false   // only held while something is actually playing

        findViewById<View>(R.id.guide).visibility = if (resources.configuration.screenWidthDp >= 600) View.VISIBLE else View.GONE

        for ((rv, ad) in listOf(groupsRv to groupsAdapter, channelsRv to channelsAdapter, programmesRv to guideAdapter)) {
            rv.layoutManager = LinearLayoutManager(this)
            rv.itemAnimator = null
            rv.setHasFixedSize(true)
            // Keep enough spare rows that even a page-sized jump re-uses existing rows instead of building new ones.
            rv.recycledViewPool.setMaxRecycledViews(0, 30)
            rv.setItemViewCacheSize(4)
            rv.adapter = ad
        }

        findViewById<View>(R.id.settings).setOnClickListener { openSettings() }
        findViewById<View>(R.id.touch).setOnClickListener { showPanel() }
        findViewById<EditText>(R.id.search).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim() ?: ""
                searchJob?.cancel()
                searchJob = lifecycleScope.launch { delay(300); applyFilter() }   // wait for typing to pause
            }
        })

        engine = Engine(
            this,
            onStatus = { msg, sticky -> if (msg == null) status.visibility = View.GONE else say(msg, sticky) },
            onPlaying = { playing -> root.keepScreenOn = playing },
        )
        findViewById<PlayerView>(R.id.player).player = engine.player

        onBackPressedDispatcher.addCallback(this) {
            when {
                panel.visibility != View.VISIBLE -> showPanel()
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
                // Upgrading from version 1: the saved playlist link is still there, so load it again.
                if (canRefresh) syncChannels(quiet = false) else openSettings()
                return@launch
            }
            if (last != null) play(last, -1) else showPanel()
            // Keep things fresh without being asked: channels daily, guide twice a day.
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
        engine.hangUp()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        paged?.close()
        engine.release()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- remote / keys

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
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
        current = ch
        currentPos = pos
        prefs.edit().putString("last_key", ch.key).apply()
        engine.play(playbackFor(ch))
        hidePanel()
        showBanner(ch, ch.now, ch.next)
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

    /** Full-screen watching: the channel list, guide column and logos are let go, so only the video costs memory. */
    private fun hidePanel() {
        if (panel.visibility != View.VISIBLE) return
        panel.visibility = View.GONE
        ui.removeCallbacks(freeLists)
        ui.postDelayed(freeLists, 20_000)   // not straight away, in case you pop right back into the list
    }

    private val freeLists = Runnable {
        if (panel.visibility != View.VISIBLE) {
            paged?.drop()
            programmes = emptyList()
            guideAdapter.notifyDataSetChanged()
            (application as App).dropLogos()
        }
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

    // ---------------------------------------------------------------- channel panel

    /** Re-reads sections and the channel list from the database (after start-up or a sync). */
    private suspend fun reloadLists() {
        val cats = io { db.categories(enabledOnly = true) }
        groups = listOf(Group(ALL, Filter.All), Group(FAV, Filter.Fav)) + cats.map { Group(it.name, Filter.InCat(it.id)) }
        if (groups.none { it.label == group }) group = ALL
        groupsAdapter.notifyDataSetChanged()
        hasChannels = io { db.count(Filter.All) } > 0
        applyFilter()
    }

    private fun applyFilter() {
        val f = if (query.isNotEmpty()) Filter.Search(query) else groups.firstOrNull { it.label == group }?.filter ?: Filter.All
        filter = f
        filterJob?.cancel()
        filterJob = lifecycleScope.launch {
            val cur = current
            val (total, pos) = io { db.count(f) to (if (cur != null) db.position(f, cur) else -1) }
            paged?.close()
            paged = Paged(lifecycleScope, total, { off, lim -> db.page(f, off, lim, System.currentTimeMillis()) }) { from, n ->
                if (channelsRv.isComputingLayout) channelsRv.post { channelsAdapter.notifyItemRangeChanged(from, n, TICK) }
                else channelsAdapter.notifyItemRangeChanged(from, n, TICK)
            }
            currentPos = pos
            channelsAdapter.notifyDataSetChanged()
            channelsRv.scrollToPosition(0)
            empty.text = when {
                !hasChannels -> "Nothing loaded yet. Open Settings and log in to your provider or add a playlist link."
                query.isNotEmpty() -> "No channel matches \"$query\"."
                f is Filter.Fav -> "No favorites yet. Press and hold a channel to add it."
                else -> "No channels here."
            }
            empty.visibility = if (total == 0) View.VISIBLE else View.GONE
        }
    }

    private fun showPanel() {
        banner.visibility = View.GONE
        ui.removeCallbacks(freeLists)
        panel.visibility = View.VISIBLE
        val p = paged
        if (p == null || p.total == 0) { findViewById<View>(R.id.settings).requestFocus(); return }
        p.refresh()
        val pos = if (currentPos in 0 until p.total) currentPos else 0
        current?.let { showGuide(it) }
        (channelsRv.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(pos, channelsRv.height / 3)
        channelsRv.post { channelsRv.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus() }
    }

    private fun selectGroup(g: Group) {
        if (g.label == group && query.isEmpty()) return
        group = g.label
        for (i in 0 until groupsRv.childCount) {
            val v = groupsRv.getChildAt(i)
            v.isActivated = v.tag == g.label
        }
        applyFilter()
    }

    private fun showGuide(ch: Ch) {
        guideFor = ch
        guideTitle.text = ch.name
        guideJob?.cancel()
        guideJob = lifecycleScope.launch {
            val now = System.currentTimeMillis()
            // Channels with catch-up also list what already aired, so it can be replayed.
            val from = if (ch.archive > 0) now - GUIDE_BACK else now
            val list = io { db.schedule(ch.epgId, from, 120) }
            programmes = list
            guideEmpty.text = "No guide data for this channel."
            guideEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            guideAdapter.notifyDataSetChanged()
            val live = list.indexOfFirst { it.stop > now }
            if (live > 0) (programmesRv.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(live, 0)
        }
    }

    private fun toggleFavorite(ch: Ch) {
        lifecycleScope.launch {
            val on = !ch.fav
            io { db.setFav(ch, on) }
            toast(if (on) "Added to favorites" else "Removed from favorites")
            if (filter is Filter.Fav) applyFilter() else paged?.refresh()
        }
    }

    private fun range(p: Prog): String {
        val a = Date(p.start)
        val today = Calendar.getInstance()
        val day = Calendar.getInstance().apply { time = a }
        val prefix = if (today.get(Calendar.DAY_OF_YEAR) == day.get(Calendar.DAY_OF_YEAR)) "" else dayFmt.format(a)
        return "$prefix${timeFmt.format(a)} – ${timeFmt.format(Date(p.stop))}"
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
                if (!quiet) say("That didn't work: ${e.message ?: e.javaClass.simpleName}", sticky = true)
            }
        }
    }

    private fun login(hosts: List<String>, user: String, pass: String, hls: Boolean) = sync(false) {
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
        val firstTime = io { db.categories(false).isEmpty() }
        val cats = io {
            db.saveCategories(Sync.categories(acct), defaultEnabled = true)
            db.categories(false)
        }
        status.visibility = View.GONE
        pickSections(cats, firstTime)
        null
    }

    private fun pickSections(cats: List<Cat>, firstTime: Boolean) {
        if (cats.isEmpty()) { toast("The provider sent no sections"); return }
        val names = cats.map { it.name }.toTypedArray()
        val checked = BooleanArray(cats.size) { cats[it].enabled }
        val d = AlertDialog.Builder(this)
            .setTitle(if (firstTime) "Pick the sections you want (${cats.size})" else "Sections to load (${cats.size})")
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
            lifecycleScope.launch {
                syncJob?.join()
                io { db.setEnabled(ids) }
                syncChannels(quiet = false)
            }
        }
    }

    private fun syncChannels(quiet: Boolean) = sync(quiet) {
        val acct = Account.load(prefs)
        val link = prefs.getString("m3u_url", "") ?: ""
        val n: Int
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

    private fun syncGuide(quiet: Boolean) = sync(quiet) { guideNow(quiet) }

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
        paged?.refresh()
        guideFor?.let { showGuide(it) }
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
        paged?.refresh()
        guideFor?.let { showGuide(it) }
        if (rows == 0) "That guide has nothing for your channels" else "Guide ready"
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
                if (Account.load(prefs) == null || cats.isEmpty()) toast("Log in to a provider first") else pickSections(cats, false)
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

    // ---------------------------------------------------------------- adapters

    private class Holder(v: View) : RecyclerView.ViewHolder(v)

    private val groupsAdapter = object : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = groups.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_group, parent, false))

        override fun onBindViewHolder(h: Holder, position: Int) {
            val g = groups[position]
            val tv = h.itemView as TextView
            tv.text = g.label
            tv.tag = g.label
            tv.isActivated = g.label == group
            tv.setOnClickListener { selectGroup(g) }
            tv.setOnFocusChangeListener { _, has -> if (has) selectGroup(g) }
        }
    }

    private class ChannelHolder(v: View) : RecyclerView.ViewHolder(v) {
        val num: TextView = v.findViewById(R.id.num)
        val logo: ImageView = v.findViewById(R.id.logo)
        val name: TextView = v.findViewById(R.id.name)
        val now: TextView = v.findViewById(R.id.now)
        val progress: ProgressBar = v.findViewById(R.id.progress)
        val star: View = v.findViewById(R.id.star)
        var bound: Ch? = null
    }

    private val channelsAdapter = object : RecyclerView.Adapter<ChannelHolder>() {
        override fun getItemCount() = paged?.total ?: 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelHolder {
            val h = ChannelHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false))
            h.itemView.setOnClickListener {
                val ch = h.bound ?: return@setOnClickListener
                play(ch, h.bindingAdapterPosition)
            }
            h.itemView.setOnLongClickListener { h.bound?.let { toggleFavorite(it) }; true }
            h.itemView.setOnFocusChangeListener { _, has ->
                val ch = h.bound
                if (has && ch != null && guideFor?.key != ch.key) showGuide(ch)
            }
            return h
        }

        override fun onBindViewHolder(h: ChannelHolder, position: Int, payloads: MutableList<Any>) = onBindViewHolder(h, position)

        override fun onBindViewHolder(h: ChannelHolder, position: Int) {
            val ch = paged?.peek(position)
            val before = h.bound
            h.bound = ch
            if (ch == null) {              // still being read from storage
                h.num.text = ""
                h.name.text = "…"
                h.logo.load(null as String?)
                h.star.visibility = View.GONE
                h.now.visibility = View.GONE
                h.progress.visibility = View.GONE
                h.itemView.isActivated = false
                return
            }
            if (before?.key != ch.key || before.logo != ch.logo) h.logo.load(ch.logo.ifBlank { null })
            h.num.text = ch.num.toString()
            h.name.text = ch.name
            h.star.visibility = if (ch.fav) View.VISIBLE else View.GONE
            h.itemView.isActivated = ch.key == current?.key
            val p = ch.now
            if (p != null) {
                val t = System.currentTimeMillis()
                h.now.text = p.title
                h.progress.progress = ((t - p.start) * 1000 / (p.stop - p.start).coerceAtLeast(1)).toInt()
                h.now.visibility = View.VISIBLE
                h.progress.visibility = View.VISIBLE
            } else {
                h.now.visibility = View.GONE
                h.progress.visibility = View.GONE
            }
            // The row had focus before its data arrived: fill the guide column now.
            if (h.itemView.isFocused && guideFor?.key != ch.key) showGuide(ch)
        }
    }

    private class ProgrammeHolder(v: View) : RecyclerView.ViewHolder(v) {
        val time: TextView = v.findViewById(R.id.time)
        val title: TextView = v.findViewById(R.id.title)
        val desc: TextView = v.findViewById(R.id.desc)
    }

    private val guideAdapter = object : RecyclerView.Adapter<ProgrammeHolder>() {
        override fun getItemCount() = programmes.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            ProgrammeHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_programme, parent, false))

        override fun onBindViewHolder(h: ProgrammeHolder, position: Int) {
            val p = programmes[position]
            val now = System.currentTimeMillis()
            val ch = guideFor
            val past = p.stop <= now
            val canReplay = past && ch != null && ch.archive > 0 && ch.streamId > 0
            h.time.text = when {
                canReplay -> "CATCH-UP · ${range(p)}"
                p.start <= now && !past -> "NOW · ${range(p)}"
                else -> range(p)
            }
            h.title.text = p.title
            h.desc.text = p.desc
            h.desc.visibility = if (p.desc.isEmpty()) View.GONE else View.VISIBLE
            h.itemView.alpha = if (past && !canReplay) 0.5f else 1f
            h.itemView.setOnClickListener {
                when {
                    ch == null -> {}
                    canReplay -> playCatchUp(ch, p)
                    p.start <= now && !past -> play(ch, if (filter !is Filter.Search && ch.key == current?.key) currentPos else -1)
                    past -> toast("This channel has no catch-up")
                    else -> toast("Starts at ${timeFmt.format(Date(p.start))}")
                }
            }
        }
    }
}
