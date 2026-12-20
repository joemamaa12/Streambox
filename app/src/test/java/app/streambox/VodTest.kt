package app.streambox

import android.content.Context
import android.view.KeyEvent
import android.view.View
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
        db.saveResume("series/7002.mp4", "Show 1 · S1 E2", "", 600_000, 2_580_000)
        db.saveResume("movie/500002.mkv", "Film number 2", "http://img.example/f2.jpg", 1_234_000, 5_400_000)
        assertEquals(1, db.resumes("movie/", 10).size); assertEquals(1_234_000, db.resumes("movie/500002.mkv", 1)[0].pos)

        // ---- screens
        app.getSharedPreferences("streambox", Context.MODE_PRIVATE).edit()
            .putString("x_hosts", host).putString("x_user", "u").putString("x_pass", "p")
            .putLong("vod_time_1", System.currentTimeMillis()).putLong("vod_time_2", System.currentTimeMillis()).commit()
        Sync.m3u("#EXTM3U\n#EXTINF:-1 group-title=\"News\",One\nhttp://127.0.0.1:9/1.ts\n".reader().buffered(), db) {}
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); settle()
        val grid = a.findViewById<RecyclerView>(R.id.channels)
        val groups = a.findViewById<RecyclerView>(R.id.groups)
        fun lay() { grid.measure(View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)); grid.layout(0, 0, 780, 500); settle(8) }
        assertEquals(1, grid.adapter!!.itemCount)
        a.findViewById<View>(R.id.modeMovies).performClick(); settle(); lay(); lay()
        assertEquals(20_003, grid.adapter!!.itemCount)
        assertEquals(View.GONE, a.findViewById<View>(R.id.guide).visibility)
        assertEquals(2 + 6 + 1, groups.adapter!!.itemCount)                    // continue, all, 6 sections, update
        assertEquals("Film number 1", grid.getChildAt(0).findViewById<TextView>(R.id.title).text.toString())
        assertTrue("several posters per row", grid.getChildAt(1).left > grid.getChildAt(0).left)
        // fling the poster grid end to end
        val before = live(); var peak = before
        for (pos in 0 until 20_000 step 53) { grid.scrollToPosition(pos); grid.measure(View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)); grid.layout(0, 0, 780, 500); ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS); if (pos % 5300 == 0) peak = maxOf(peak, live()) }
        settle(8); peak = maxOf(peak, live())
        println("POSTER GRID fling through 20,000 films: extra memory at worst %.1f MB".format(peak - before))
        assertTrue(peak - before < 6)
        grid.scrollToPosition(0); lay(); lay()

        // film details -> resume offered -> play -> skip -> back to the list
        grid.getChildAt(1).performClick(); settle()      // "Film number 2", which has a saved position
        val d = ShadowAlertDialog.getLatestAlertDialog()!!
        assertEquals("Resume 20:34", d.findViewById<TextView>(R.id.play).text.toString())
        assertTrue(d.findViewById<TextView>(R.id.meta).text.contains("90 min"))
        d.findViewById<View>(R.id.play).performClick(); settle()
        assertEquals(View.GONE, a.findViewById<View>(R.id.panel).visibility)
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)); a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)); settle(5)
        a.onBackPressedDispatcher.onBackPressed(); settle()
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.panel).visibility)
        assertEquals(20_003, grid.adapter!!.itemCount)

        // search, then series with its episode list
        a.findViewById<EditText>(R.id.search).setText("number 1999"); settle()
        assertEquals(db.vodCount(1, Filter.Search("number 1999")), grid.adapter!!.itemCount)
        // switching tab empties the box and shows the whole series list
        a.findViewById<View>(R.id.modeSeries).performClick(); settle(); lay(); lay()
        assertEquals("", a.findViewById<EditText>(R.id.search).text.toString())
        assertEquals(30_000, grid.adapter!!.itemCount)
        // series search: words in any order, any case
        a.findViewById<EditText>(R.id.search).setText("1234 SHOW"); settle(); lay()
        assertEquals(db.vodCount(2, Filter.Search("show 1234")), grid.adapter!!.itemCount)
        assertTrue(grid.adapter!!.itemCount in 1..20)
        assertEquals("Show 1234", grid.getChildAt(0).findViewById<TextView>(R.id.title).text.toString())
        a.findViewById<EditText>(R.id.search).setText("zzzz"); settle()
        assertEquals(0, grid.adapter!!.itemCount)
        assertTrue(a.findViewById<TextView>(R.id.empty).text.contains("sections you ticked"))
        a.findViewById<EditText>(R.id.search).setText(""); settle(); lay(); lay()
        assertEquals(30_000, grid.adapter!!.itemCount)
        grid.getChildAt(0).performClick(); settle()
        val sd = ShadowAlertDialog.getLatestAlertDialog()!!
        val list = sd.findViewById<ListView>(R.id.episodes)
        assertEquals(3, list.adapter.count)
        assertTrue(list.adapter.getItem(1).toString().contains("Second") && list.adapter.getItem(1).toString().contains("▸ 10:00"))
        list.performItemClick(null, 1, 1); settle()
        assertEquals(View.GONE, a.findViewById<View>(R.id.panel).visibility)
        a.onBackPressedDispatcher.onBackPressed(); settle()

        // continue watching, then back to live TV
        (groups.adapter as RecyclerView.Adapter<RecyclerView.ViewHolder>).let { ad ->
            groups.measure(View.MeasureSpec.makeMeasureSpec(150, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)); groups.layout(0, 0, 150, 400)
            groups.getChildAt(0).performClick(); settle()
        }
        assertEquals(1, grid.adapter!!.itemCount); lay()
        assertEquals("Show 1 · S1 E2", grid.getChildAt(0).findViewById<TextView>(R.id.title).text.toString())
        a.findViewById<View>(R.id.modeLive).performClick(); settle(); lay()
        assertEquals(1, grid.adapter!!.itemCount)
        assertEquals("One", grid.getChildAt(0).findViewById<TextView>(R.id.name).text.toString())
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.guide).visibility)
    }
}
