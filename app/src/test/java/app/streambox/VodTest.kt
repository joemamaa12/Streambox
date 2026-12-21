package app.streambox

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** A pretend provider with 200,000 films in 60 sections and 30,000 series. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land")
class VodTest {
    private val server = MockWebServer()
    private fun settle(n: Int = 25) { repeat(n) { Thread.sleep(40); ShadowLooper.idleMainLooper(30, TimeUnit.MILLISECONDS) } }
    private fun live(): Double { System.gc(); Thread.sleep(20); System.gc(); val r = Runtime.getRuntime(); return (r.totalMemory() - r.freeMemory()) / 1048576.0 }

    @Before fun up() {
        val films = Buffer().apply {
            writeUtf8("[")
            for (i in 1..200_000) {
                if (i > 1) writeUtf8(",")
                writeUtf8("""{"num":$i,"name":"Film number $i","stream_type":"movie","stream_id":${500000 + i},"stream_icon":"http://img.example/f$i.jpg","rating":${if (i % 3 == 0) "\"7.4\"" else "0"},"rating_5based":3.5,"added":"1700000000","category_id":"${i % 60 + 1}","container_extension":"${if (i % 2 == 0) "mkv" else "mp4"}","custom_sid":null,"direct_source":""}""")
            }
            writeUtf8("]")
        }
        val series = Buffer().apply {
            writeUtf8("[")
            for (i in 1..30_000) {
                if (i > 1) writeUtf8(",")
                writeUtf8("""{"num":$i,"name":"Show $i","series_id":${i},"cover":"http://img.example/s$i.jpg","plot":"p","cast":"c","genre":"Drama","releaseDate":"2019-04-0${i % 9 + 1}","rating":"8","backdrop_path":["a","b"],"category_id":"${i % 20 + 1}"}""")
            }
            writeUtf8("]")
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(r: RecordedRequest): MockResponse {
                val u = r.requestUrl!!
                fun cats(n: Int, w: String) = MockResponse().setBody((1..n).joinToString(",", "[", "]") { """{"category_id":"$it","category_name":"$w $it","parent_id":0}""" })
                return when (u.queryParameter("action")) {
                    "get_vod_categories" -> cats(60, "Films")
                    "get_series_categories" -> cats(20, "Shows")
                    "get_vod_streams" -> MockResponse().setBody(films.clone())
                    "get_series" -> MockResponse().setBody(series.clone())
                    "get_vod_info" -> MockResponse().setBody("""{"info":{"movie_image":"x","plot":"A plot.","genre":"Action","releasedate":"2021-05-01","duration_secs":5400,"duration":"01:30:00","rating":"7.4","cast":"A, B","video":{"codec":"h264"},"audio":[]},"movie_data":{"stream_id":${u.queryParameter("vod_id")},"name":"n","container_extension":"avi"}}""")
                    "get_series_info" -> MockResponse().setBody(
                        if (u.queryParameter("series_id") == "2")   // seasons as a list of lists, empty info
                            """{"seasons":[],"info":[],"episodes":[[{"id":"9001","episode_num":1,"title":"Pilot","container_extension":"mp4","info":[]}],[{"id":"9002","episode_num":"1","title":"Back","container_extension":"mkv","info":{"duration_secs":"2700"}}]]}"""
                        else """{"seasons":[{"season_number":1}],"info":{"name":"Show","plot":"Series plot","genre":"Drama","releaseDate":"2019-04-01","rating":"8.1","cast":"X"},"episodes":{"2":[{"id":"7003","episode_num":1,"title":"S2 opener","container_extension":"mkv","info":{"duration_secs":3000},"season":2}],"1":[{"id":"7002","episode_num":2,"title":"Second","container_extension":"mp4","info":{"duration_secs":2580,"plot":"x"},"season":1},{"id":"7001","episode_num":1,"title":"First","container_extension":"mp4","info":{"duration_secs":2640},"season":1}]}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After fun down() = server.shutdown()

    @Test fun catalogueAndScreens() {
        val app = ApplicationProvider.getApplicationContext<App>()
        val db = app.db
        val host = server.url("/").toString().trimEnd('/')
        val acct = Account(listOf(host), "u", "p", false, null)

        // ---- import: 200,000 films, keep 6 of 60 sections
        db.saveVcats(1, Sync.vodCategories(acct, 1), true)
        db.setVcatsEnabled(1, (1..6).mapTo(HashSet()) { it.toString() })
        val base = live(); var held = 0.0; var calls = 0
        var t = System.currentTimeMillis()
        val films = Sync.vod(acct, db, 1) { if (++calls % 6 == 0) held = maxOf(held, live() - base) }
        println("FILMS stored %,d of 200,000 in %d ms, memory held at worst %.1f MB".format(films, System.currentTimeMillis() - t, held))
        assertEquals(20_003, films); assertTrue(held < 10)
        db.saveVcats(2, Sync.vodCategories(acct, 2), true)
        t = System.currentTimeMillis()
        assertEquals(30_000, Sync.vod(acct, db, 2) {})
        println("SERIES stored 30,000 in ${System.currentTimeMillis() - t} ms")
        assertEquals(20_003, db.vodCount(1, Filter.All)); assertEquals(30_000, db.vodCount(2, Filter.All))
        val page = db.vodPage(1, Filter.InCat("3"), 0, 60)
        assertEquals("Film number 2", page[0].name); assertEquals("mkv", page[0].ext); assertEquals("", page[0].rating)
        assertEquals("7.4", db.vodPage(1, Filter.Search("123 film"), 0, 5)[0].rating)      // "Film number 123", words in any order
        assertEquals("2019", db.vodPage(2, Filter.All, 0, 5)[0].year)
        assertEquals(20_003, Sync.vod(acct, db, 1) {}); assertEquals(20_003, db.vodCount(1, Filter.All))   // re-sync replaces, no doubles

        // ---- details
        val m = Sync.movieInfo(acct, 500002)
        assertEquals("A plot.", m.plot); assertEquals("avi", m.ext); assertTrue(m.meta.contains("2021") && m.meta.contains("90 min") && m.meta.contains("With A, B"))
        val s1 = Sync.seriesInfo(acct, 1)
        assertEquals(listOf(7001, 7002, 7003), s1.episodes.map { it.id }); assertEquals(44, s1.episodes[0].minutes); assertEquals(2, s1.episodes[2].season)
        val s2 = Sync.seriesInfo(acct, 2)
        assertEquals(listOf(1, 2), s2.episodes.map { it.season }); assertEquals(45, s2.episodes[1].minutes); assertEquals("", s2.plot)
        assertEquals("$host/movie/u/p/500002.mkv", acct.vod(host, "movie/500002.mkv")); assertEquals("$host/series/u/p/7001.mp4", acct.vod(host, "series/7001.mp4"))

        // ---- resume points
        db.saveResume("series/7002.mp4", "Show 1 · S1 E2", "", 600_000, 2_580_000, sid = 1)
        db.saveResume("movie/500002.mkv", "Film number 2", "http://img.example/f2.jpg", 1_234_000, 5_400_000)
        assertEquals(1, db.resumes("movie/", 10).size); assertEquals(1_234_000, db.resumes("movie/500002.mkv", 1)[0].pos)

        // ---- screens: 500 live channels with a guide, plus the films and series above
        app.getSharedPreferences("streambox", Context.MODE_PRIVATE).edit()
            .putString("x_hosts", host).putString("x_user", "u").putString("x_pass", "p")
            .putLong("vod_time_1", System.currentTimeMillis()).putLong("vod_time_2", System.currentTimeMillis())
            .putLong("ch_time", System.currentTimeMillis()).putLong("epg_time", System.currentTimeMillis()).commit()
        val sb = StringBuilder("#EXTM3U\n")
        for (i in 1..500) sb.append("#EXTINF:-1 tvg-id=\"id$i\" group-title=\"${if (i % 2 == 0) "Sports" else "News"}\",Chan $i\nhttp://127.0.0.1:9/$i.m3u8\n")
        Sync.m3u(sb.toString().reader().buffered(), db) {}
        val f = java.text.SimpleDateFormat("yyyyMMddHHmmss Z")
        val now = System.currentTimeMillis(); val slot = now - now % 1_800_000
        val xml = StringBuilder("<tv>")
        for (i in 1..40) for (k in 0 until 8) xml.append("<programme channel=\"ID$i\" start=\"${f.format(slot + k * 1_800_000L)}\" stop=\"${f.format(slot + (k + 1) * 1_800_000L)}\"><title>Show $k of $i</title><desc>About show $k.</desc></programme>")
        xml.append("</tv>")
        assertEquals(320, Sync.guide(xml.toString().byteInputStream(), db, now, 6 * 3600000L, 48 * 3600000L) {})

        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); settle()
        val panel = a.findViewById<View>(R.id.panel)
        val rows = a.findViewById<RecyclerView>(R.id.rows)
        val list = a.findViewById<RecyclerView>(R.id.channels)
        val chips = a.findViewById<RecyclerView>(R.id.groups)
        val player = a.findViewById<View>(R.id.player)
        val title = a.findViewById<TextView>(R.id.hTitle)
        fun lay(v: View, w: Int = 780, h: Int = 360) { repeat(2) { v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)); v.layout(0, 0, w, h); settle(6) } }
        fun rowTitles() = (0 until rows.adapter!!.itemCount).map { rows.scrollToPosition(it); lay(rows); (rows.findViewHolderForAdapterPosition(it)!!.itemView.findViewById<TextView>(R.id.rowTitle)).text.toString() }.also { rows.scrollToPosition(0); lay(rows) }
        fun card(row: Int, i: Int): View { rows.scrollToPosition(row); lay(rows); val l = rows.findViewHolderForAdapterPosition(row)!!.itemView.findViewById<RecyclerView>(R.id.rowList); return l.findViewHolderForAdapterPosition(i)!!.itemView }
        fun key(code: Int) { a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)); settle() }

        // Home: everything in one place
        assertEquals(View.VISIBLE, panel.visibility); assertEquals(View.VISIBLE, rows.visibility)
        val titles = rowTitles()
        assertEquals("Continue watching", titles[0]); assertEquals("Live now", titles[1])
        assertTrue(titles.any { it.startsWith("Movies  ·  Films") } && titles.any { it.startsWith("Series  ·  Shows") } && titles.any { it == "Live  ·  News" })
        assertEquals(View.INVISIBLE, player.visibility)                      // nothing playing yet, so no corner picture
        val live = card(1, 0)
        assertEquals("Chan 1", live.findViewById<TextView>(R.id.name).text.toString())
        assertEquals("Show 0 of 1", live.findViewById<TextView>(R.id.now).text.toString())
        live.performClick(); settle()                                        // play from Home -> full screen
        assertEquals(View.GONE, panel.visibility); assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, player.layoutParams.width)
        key(KeyEvent.KEYCODE_DPAD_CENTER)                                    // OK brings the browse screen back
        assertEquals(View.VISIBLE, panel.visibility); assertEquals(View.VISIBLE, player.visibility)
        assertTrue("live picture shrinks into the corner", player.layoutParams.width in 1..2000)
        assertEquals("Recent channels", rowTitles()[0])                      // the channel just watched shows up first
        assertEquals("Chan 1", card(0, 0).findViewById<TextView>(R.id.name).text.toString())
        a.onBackPressedDispatcher.onBackPressed(); settle()                  // Back returns to the picture
        assertEquals(View.GONE, panel.visibility); assertFalse(a.isFinishing)
        key(KeyEvent.KEYCODE_DPAD_UP)                                        // channel up while watching
        assertTrue(a.findViewById<TextView>(R.id.bannerName).text.contains("Chan 2"))

        // Live TV: the time grid
        key(KeyEvent.KEYCODE_DPAD_CENTER); a.findViewById<View>(R.id.navLive).performClick(); settle(); lay(list); lay(chips, 780, 40)
        assertEquals(500, list.adapter!!.itemCount); assertEquals(View.GONE, rows.visibility)
        assertEquals(3 + 2, chips.adapter!!.itemCount)                       // All, Favorites, Recent, News, Sports
        assertEquals(1 + 6, a.findViewById<ViewGroup>(R.id.timeHeader).childCount)   // channel column + six half hours
        list.scrollToPosition(0); lay(list)
        val row0 = list.findViewHolderForAdapterPosition(0)!!.itemView
        val track = row0.findViewById<ViewGroup>(R.id.track)
        val cells = (0 until track.childCount).map { track.getChildAt(it) as TextView }.filter { it.visibility == View.VISIBLE }
        assertEquals(6, cells.size)                                          // six half-hour shows across three hours
        assertEquals("Show 0 of 1", cells[0].text.toString())
        cells[0].onFocusChangeListener.onFocusChange(cells[0], true)
        assertTrue(a.findViewById<TextView>(R.id.hSub).text.contains("min left"))
        assertEquals("Show 3 of 1", cells[3].text.toString())
        assertEquals(cells[1].layoutParams.width, cells[2].layoutParams.width)
        cells[2].requestFocus(); cells[2].onFocusChangeListener.onFocusChange(cells[2], true)
        assertEquals("Show 2 of 1", title.text.toString())                   // header describes the highlighted show
        assertTrue(a.findViewById<TextView>(R.id.hDesc).text.contains("About show 2"))
        cells[2].performClick(); settle(3)
        assertEquals("a later show is not tuned", View.VISIBLE, panel.visibility)
        val row60 = run { list.scrollToPosition(60); lay(list); list.findViewHolderForAdapterPosition(60)!!.itemView.findViewById<ViewGroup>(R.id.track) }
        assertEquals("No guide information", (row60.getChildAt(0) as TextView).text.toString())   // channel 61 has no listings
        row60.getChildAt(0).performClick(); settle()
        assertEquals(View.GONE, panel.visibility); assertTrue(a.findViewById<TextView>(R.id.bannerName).text.contains("Chan 61"))
        key(KeyEvent.KEYCODE_DPAD_CENTER); lay(list); lay(chips, 780, 40)
        (0 until chips.childCount).map { chips.getChildAt(it) as TextView }.first { it.text == "Sports" }.performClick(); settle(); lay(list)
        assertEquals(250, list.adapter!!.itemCount)
        (0 until chips.childCount).map { chips.getChildAt(it) as TextView }.first { it.text == "Recent" }.performClick(); settle(); lay(list)
        assertEquals(3, list.adapter!!.itemCount)                            // 1, 2 and 61 were watched
        assertEquals("Chan 61", list.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<TextView>(R.id.name).text.toString())
        list.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<View>(R.id.chan).performLongClick(); settle()
        assertEquals(1, db.count(Filter.Fav))

        // Movies: every loaded section is its own left-to-right row
        a.findViewById<View>(R.id.navMovies).performClick(); settle()
        assertEquals(View.VISIBLE, rows.visibility); assertEquals(View.GONE, list.visibility); assertEquals(View.GONE, chips.visibility)
        val mt = rowTitles()
        assertEquals(listOf("Continue watching", "Films 1", "Films 2", "Films 3", "Films 4", "Films 5", "Films 6", "More"), mt)
        assertEquals("Film number 60", card(1, 0).findViewById<TextView>(R.id.title).text.toString())     // first film of section 1
        val row2 = run { rows.scrollToPosition(2); lay(rows); rows.findViewHolderForAdapterPosition(2)!!.itemView.findViewById<RecyclerView>(R.id.rowList) }
        assertEquals(db.vodCount(1, Filter.InCat("2")), row2.adapter!!.itemCount)
        val before = live(); var peak = before                                // fling one row end to end
        for (pos in 0 until row2.adapter!!.itemCount step 23) { row2.scrollToPosition(pos); lay(rows, 780, 360); ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS); if (pos % 690 == 0) peak = maxOf(peak, live()) }
        settle(8); peak = maxOf(peak, live())
        println("ROW fling through %,d films: extra memory at worst %.1f MB".format(row2.adapter!!.itemCount, peak - before))
        assertTrue(peak - before < 6)
        row2.scrollToPosition(0); lay(rows)
        val film2 = card(2, 1)                                               // "Film number 61"? section 2 holds 1, 61, 121...; find number 2's section instead
        assertEquals("Film number 2", card(3, 0).findViewById<TextView>(R.id.title).text.toString())
        card(3, 0).performClick(); settle()                                  // "Film number 2", which has a saved position
        val d = ShadowAlertDialog.getLatestAlertDialog()!!
        assertEquals("Resume 20:34", d.findViewById<TextView>(R.id.play).text.toString())
        assertTrue(d.findViewById<TextView>(R.id.meta).text.contains("90 min"))
        d.findViewById<View>(R.id.play).performClick(); settle()
        assertEquals(View.GONE, panel.visibility)
        key(KeyEvent.KEYCODE_DPAD_RIGHT); key(KeyEvent.KEYCODE_DPAD_CENTER)
        a.onBackPressedDispatcher.onBackPressed(); settle()                  // Back from a film returns to the movie rows
        assertEquals(View.VISIBLE, panel.visibility)
        assertEquals("Continue watching", rowTitles()[0])
        assertEquals("Film number 2", card(0, 0).findViewById<TextView>(R.id.title).text.toString())
        assertEquals("Choose sections", card(7, 0).findViewById<TextView>(R.id.name).text.toString())

        // Series: rows too; episode list with saved position
        a.findViewById<View>(R.id.navSeries).performClick(); settle()
        val st = rowTitles()
        assertEquals("Continue watching", st[0]); assertEquals(1 + 20 + 1, st.size)
        val show1 = (1..20).first { r -> card(r, 0).findViewById<TextView>(R.id.title).text.toString() == "Show 1" }
        card(show1, 0).performClick(); settle()
        val eps = ShadowAlertDialog.getLatestAlertDialog()!!.findViewById<ListView>(R.id.episodes)
        assertEquals(3, eps.adapter.count)
        assertTrue(eps.adapter.getItem(1).toString().contains("Second") && eps.adapter.getItem(1).toString().contains("▸ 10:00"))
        eps.performItemClick(null, 0, 0); settle()                           // start S1 E1
        assertEquals(View.GONE, panel.visibility); assertEquals("series/7001.mp4", a.playingKey)

        // Next episode: the card appears at the end, counts down from 10 and plays the next one by itself
        val nextBox = a.findViewById<View>(R.id.nextBox)
        a.vodEnded(); settle()
        assertEquals(View.VISIBLE, nextBox.visibility)
        assertTrue(a.findViewById<TextView>(R.id.nextTitle).text.contains("E2") && a.findViewById<TextView>(R.id.nextTitle).text.contains("Second"))
        assertTrue(a.findViewById<TextView>(R.id.nextHint).text.startsWith("Starts in"))
        assertEquals("series/7001.mp4", a.playingKey)
        ShadowLooper.idleMainLooper(11, TimeUnit.SECONDS); settle()
        assertEquals(View.GONE, nextBox.visibility); assertEquals("series/7002.mp4", a.playingKey)   // resumed copy of E2 (saved at 10:00)
        // OK on the card skips the wait; the list carries on into the next season
        a.vodEnded(); settle(); assertEquals(View.VISIBLE, nextBox.visibility)
        assertTrue(a.findViewById<TextView>(R.id.nextTitle).text.contains("S2"))
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals("series/7003.mkv", a.playingKey); assertEquals(View.GONE, nextBox.visibility)
        // last episode of the series: back to the list, nothing offered
        a.vodEnded(); settle()
        assertEquals(View.GONE, nextBox.visibility); assertNull(a.playingKey); assertEquals(View.VISIBLE, panel.visibility)
        // Back on the card stops instead of playing on
        card(show1, 0).performClick(); settle()
        ShadowAlertDialog.getLatestAlertDialog()!!.findViewById<ListView>(R.id.episodes).performItemClick(null, 0, 0); settle()
        a.vodEnded(); settle(); assertEquals(View.VISIBLE, nextBox.visibility)
        a.onBackPressedDispatcher.onBackPressed(); settle()
        assertEquals(View.GONE, nextBox.visibility); assertNull(a.playingKey); assertEquals(View.VISIBLE, panel.visibility)
        ShadowLooper.idleMainLooper(12, TimeUnit.SECONDS); settle(4); assertNull(a.playingKey)
        // started from "Continue watching": the episode list is fetched quietly, so "next" still works
        db.saveResume("series/7001.mp4", "Show 1 · S1 E1", "", 300_000, 2_640_000, sid = 1)
        a.findViewById<View>(R.id.navHome).performClick(); settle()
        val contRow = rowTitles().indexOf("Continue watching")
        val contCount = run { rows.scrollToPosition(contRow); lay(rows); rows.findViewHolderForAdapterPosition(contRow)!!.itemView.findViewById<RecyclerView>(R.id.rowList).adapter!!.itemCount }
        val contCard = (0 until contCount).map { card(contRow, it) }.first { it.findViewById<TextView>(R.id.title).text.toString() == "Show 1 · S1 E1" }
        contCard.performClick(); settle(); settle()
        assertEquals("series/7001.mp4", a.playingKey)
        a.vodEnded(); settle(); assertEquals(View.VISIBLE, nextBox.visibility)
        assertTrue(a.findViewById<TextView>(R.id.nextTitle).text.contains("Second"))
        // with the setting off, the end of an episode just returns to the list
        app.getSharedPreferences("streambox", Context.MODE_PRIVATE).edit().putBoolean("autoplay", false).commit()
        a.onBackPressedDispatcher.onBackPressed(); settle()
        contCard.let { a.findViewById<View>(R.id.navSeries).performClick(); settle() }
        card(show1, 0).performClick(); settle()
        ShadowAlertDialog.getLatestAlertDialog()!!.findViewById<ListView>(R.id.episodes).performItemClick(null, 0, 0); settle()
        a.vodEnded(); settle()
        assertEquals(View.GONE, nextBox.visibility); assertEquals(View.VISIBLE, panel.visibility)
        app.getSharedPreferences("streambox", Context.MODE_PRIVATE).edit().putBoolean("autoplay", true).commit()

        // Settings has a section picker for movies and for series as well as live TV
        key(KeyEvent.KEYCODE_MENU)
        val sd = ShadowAlertDialog.getLatestAlertDialog()!!
        assertEquals("Live TV sections", sd.findViewById<TextView>(R.id.xCats).text.toString())
        sd.findViewById<View>(R.id.xCatsMovies).performClick(); settle(); settle()
        val pick = ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog
        assertTrue(org.robolectric.Shadows.shadowOf(pick).title.toString().startsWith("Movies sections to load (60)"))
        assertEquals(60, pick.listView.count)
        pick.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick(); settle()

        // Search: one box for channels, movies and series
        a.findViewById<View>(R.id.navSearch).performClick(); settle()
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.search).visibility)
        a.findViewById<EditText>(R.id.search).setText("1234"); settle(); settle()
        assertEquals(listOf("Movies", "Series"), rowTitles())
        assertEquals("Show 1234", card(1, 0).findViewById<TextView>(R.id.title).text.toString())
        a.findViewById<EditText>(R.id.search).setText("49 CHAN"); settle(); settle()
        assertEquals(listOf("Channels"), rowTitles())
        assertEquals("Chan 49", card(0, 0).findViewById<TextView>(R.id.name).text.toString())
        a.findViewById<EditText>(R.id.search).setText("zzzz"); settle(); settle()
        assertEquals(0, rows.adapter!!.itemCount)
        assertTrue(a.findViewById<TextView>(R.id.empty).text.contains("sections you ticked"))

        // Home again: film in progress is offered, relaunch resumes the last channel full screen
        a.findViewById<View>(R.id.navHome).performClick(); settle()
        assertTrue(rowTitles().containsAll(listOf("Recent channels", "Favorite channels", "Continue watching")))
        val b = Robolectric.buildActivity(MainActivity::class.java).setup().get(); settle()
        assertEquals(View.GONE, b.findViewById<View>(R.id.panel).visibility)
        assertTrue(b.findViewById<TextView>(R.id.bannerName).text.contains("Chan 61"))
    }
}
