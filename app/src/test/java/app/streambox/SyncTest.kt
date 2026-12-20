package app.streambox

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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPOutputStream

/** A pretend provider with 50,000 channels in 40 sections and a 210,000-entry guide. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncTest {
    private val server = MockWebServer()
    private val now = System.currentTimeMillis()
    private val H = 3_600_000L
    private var authOk = true
    private var busyHits = 0

    private fun streams(): Buffer {
        val b = Buffer()
        b.writeUtf8("[")
        for (i in 1..50_000) {
            if (i > 1) b.writeUtf8(",")
            val cat = (i % 40) + 1
            // mixed number/string types and nulls, like real panels send
            b.writeUtf8("""{"num":$i,"name":"Channel $i HD","stream_type":"live","stream_id":${100000 + i},"stream_icon":"http://img.example/$i.png","epg_channel_id":${if (i % 4 == 0) "null" else "\"CH$i.us\""},"added":"1700000000","category_id":"$cat","custom_sid":"","tv_archive":${if (i % 10 == 0) 1 else 0},"direct_source":"","tv_archive_duration":"${if (i % 10 == 0) 3 else 0}","extra":{"a":[1,2,{"b":null}]}}""")
        }
        b.writeUtf8("]")
        return b
    }

    private fun xmltvGz(): Buffer {
        val f = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val out = Buffer()
        GZIPOutputStream(out.outputStream()).bufferedWriter().use { w ->
            w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?><!DOCTYPE tv SYSTEM \"xmltv.dtd\"><tv>")
            for (i in 1..3000) w.write("<channel id=\"CH$i.us\"><display-name>Channel $i HD</display-name></channel>")
            w.write("<channel id=\"byname.one\"><display-name>channel 40004 hd</display-name></channel>")   // channel 40004 has no guide id
            for (i in 1..3000) for (k in -20 until 50) {     // hourly, 20 h back to 50 h ahead = 70 per channel
                val s = now - (now % H) + k * H
                w.write("<programme start=\"${f.format(s)}\" stop=\"${f.format(s + H)}\" channel=\"CH$i.us\"><title lang=\"en\">Show $k on $i &amp; more</title><desc>Some description text for the programme, long enough to matter in storage.</desc><category>X</category></programme>")
            }
            val s = now - (now % H)
            w.write("<programme start=\"${f.format(s)}\" stop=\"${f.format(s + H)}\" channel=\"byname.one\"><title>Matched by name</title></programme></tv>")
        }
        return out
    }

    @Before fun up() {
        val streams = streams(); val guide = xmltvGz()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(r: RecordedRequest): MockResponse {
                val u = r.requestUrl!!
                assertEquals(Net.DEFAULT_UA, r.getHeader("User-Agent"))
                if (u.encodedPath == "/xmltv.php") return MockResponse().setBody(guide.clone())
                if (u.encodedPath == "/busy") return if (busyHits++ < 2) MockResponse().setResponseCode(503).setHeader("Retry-After", "0") else MockResponse().setBody("ok")
                if (u.encodedPath == "/down") return MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                if (u.encodedPath == "/moved") return MockResponse().setResponseCode(302).setHeader("Location", "/player_api.php?" + u.encodedQuery)
                if (u.queryParameter("password") != "p w") return MockResponse().setBody("""{"user_info":{"auth":0}}""")
                return when (u.queryParameter("action")) {
                    null -> MockResponse().setBody(if (authOk) """{"user_info":{"username":"u","auth":1,"status":"Active","exp_date":"1893456000","is_trial":"0","active_cons":"0","max_connections":"1","allowed_output_formats":["m3u8","ts"]},"server_info":{"url":"x","port":"80","timezone":"Europe/London","timestamp_now":1}}""" else """{"user_info":{"auth":1,"status":"Expired"}}""")
                    "get_live_categories" -> MockResponse().setBody((1..40).joinToString(",", "[", "]") { """{"category_id":"$it","category_name":"Section $it","parent_id":0}""" })
                    "get_live_streams" -> MockResponse().setBody(streams.clone())
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After fun down() = server.shutdown()

    private fun used(): Long { val r = Runtime.getRuntime(); return (r.totalMemory() - r.freeMemory()) / (1024 * 1024) }

    @Test fun bigProvider() {
        val db = Db(ApplicationProvider.getApplicationContext())
        val good = server.url("/").toString().trimEnd('/')
        // first address is dead: the backup must take over
        val acct = Account(listOf("http://127.0.0.1:1", good), "u", "p w", false, "Europe/London")
        val (info, host) = Sync.login(acct)
        assertEquals(good, host); assertEquals("Europe/London", info.tz); assertEquals(1, info.maxConnections)
        try { Sync.login(Account(listOf(good), "u", "bad", false, null)); fail() } catch (e: Sync.Rejected) {}
        authOk = false
        try { Sync.login(acct); fail() } catch (e: Sync.Rejected) { assertTrue(e.message!!.contains("Expired")) }
        authOk = true

        db.saveCategories(Sync.categories(acct), true)
        assertEquals(40, db.categories(false).size)
        db.setEnabled((1..10).mapTo(HashSet()) { it.toString() })       // keep 10 of 40 sections

        // Live memory is sampled in the middle of the imports, right after a forced clean-up,
        // so it shows what the importer is really holding on to (not garbage waiting to be collected).
        System.gc(); val base = used(); var peak = base; var calls = 0
        val sample = { _: Int -> if (++calls % 4 == 0) { System.gc(); peak = maxOf(peak, used()) } }

        var t = System.currentTimeMillis()
        val n = Sync.channels(acct, db, sample)
        println("channels: stored $n of 50000 in ${System.currentTimeMillis() - t} ms")
        assertEquals(12_500, n); assertEquals(12_500, db.count(Filter.All))

        t = System.currentTimeMillis()
        val rows = server.url("/xmltv.php").let { u -> Net.get(u.toString()).use { Sync.guide(Net.body(it), db, now, 6 * H, 48 * H, sample) } }
        println("guide: stored $rows of 210001 entries in ${System.currentTimeMillis() - t} ms")
        println("memory held while importing: ${peak - base} MB above baseline ($calls progress reports)")
        assertTrue("import holds too much memory: ${peak - base} MB", peak - base < 12)

        // Only channels we kept get guide rows (sections 1-10 of the first 3000 = 750; those without a guide id
        // are matched by name), plus one matched purely by name, and only from 6 h back to 48 h ahead.
        assertEquals(751, db.guideChannels())
        assertTrue(rows in 750 * 53 + 1..750 * 56 + 1)

        // paging: deep page, order, now/next attached
        t = System.nanoTime()
        val page = db.page(Filter.All, 12_000, 60, now)
        println("deep page read: ${(System.nanoTime() - t) / 1_000_000} ms")
        assertEquals(60, page.size); assertTrue(page.zipWithNext().all { (a, b) -> a.num < b.num })
        val first = db.page(Filter.InCat("3"), 0, 60, now)
        assertTrue(first.all { it.cat == "3" }); assertEquals(2, first[0].num)
        assertEquals("Show 0 on 2 & more", first[0].now!!.title); assertEquals("Show 1 on 2 & more", first[0].next!!.title)
        assertTrue(db.schedule(first[0].epgId, now - 6 * H, 200).size in 54..55)
        val ch4 = db.byKey("x:140004")!!                                   // had no guide id: matched by name
        assertEquals("byname.one", ch4.epgId); assertEquals("Matched by name", ch4.now!!.title)
        assertNull(db.byKey("x:100011"))                                   // section 12 is switched off

        // position, search, favorites surviving a re-sync
        val some = page[30]
        assertEquals(12_030, db.position(Filter.All, some)); assertEquals(-1, db.position(Filter.Fav, some))
        assertEquals(5, db.count(Filter.Search("hd 4242 CHANNEL")))        // words in any order, any case: 4242, 14242 ... 44242
        assertEquals(0, db.count(Filter.Search("100%_")))
        db.setFav(some, true); assertEquals(1, db.count(Filter.Fav))
        assertEquals(12_500, Sync.channels(acct, db) {})
        assertEquals(12_500, db.count(Filter.All)); assertEquals(1, db.count(Filter.Fav))
        assertEquals(some.key, db.page(Filter.Fav, 0, 10, now)[0].key)

        // a failed re-sync must leave everything in place
        server.shutdown()
        try { Sync.channels(Account(listOf(good), "u", "p w", false, null), db) {}; fail() } catch (e: java.io.IOException) {}
        assertEquals(12_500, db.count(Filter.All))

        // links
        val arch = db.byKey("x:100040")!!; assertEquals(3, arch.archive)
        val p = Prog(1766167200000L, 1766167200000L + 90 * 60_000, "t", "")   // 2025-12-19 18:00 UTC = 18:00 London
        assertEquals("$good/timeshift/u/p w/90/2025-12-19:18-00/100040.ts", acct.timeshift(good, 100040, p))
        assertEquals("$good/live/u/p w/100040.ts", acct.live(good, 100040))
        assertEquals(Triple("http://line.example.tv:8080", "abc", "x&y"), Account.fromM3uLink("http://line.example.tv:8080/get.php?username=abc&password=x%26y&type=m3u_plus&output=ts"))
        assertNull(Account.fromM3uLink("https://example.com/list.m3u"))
        assertEquals("http://a.b:80", Account.cleanHost(" a.b:80/player_api.php?x=1 "))
        db.close()
    }

    @Test fun redirectsAndM3u() {
        val db = Db(ApplicationProvider.getApplicationContext())
        // 302 to the real endpoint is followed
        val via = server.url("/moved?username=u&password=p%20w").toString()
        Net.get(via).use { assertTrue(it.body!!.string().contains("\"auth\":1")) }
        // a busy server is retried and then succeeds; one that stays down gives a plain-language error
        Net.get(server.url("/busy").toString()).use { assertEquals("ok", it.body!!.string()) }
        try { Net.get(server.url("/down").toString()); fail() } catch (e: Net.HttpError) { assertEquals(503, e.code); assertTrue(e.message!!.contains("busy or down")) }
        val m3u = "\uFEFF#EXTM3U url-tvg=\"http://e.x/epg.xml.gz,http://e.x/b.xml\"\n" +
            "#EXTINF:-1 tvg-id=\"News.us\" tvg-name=\"News HD\" tvg-logo=\"http://l/n.png\" group-title=\"News, Local\",News, Live HD\nhttp://s.x/live/1.ts\n" +
            "#EXTINF:-1,Plain One\n#EXTGRP:Sports\n#EXTVLCOPT:http-user-agent=VLC/3\nhttp://s.x/2.m3u8\n" +
            "#EXTINF:-1 group-title=\"Movies\",A Film\nhttp://s.x/movie/u/p/55.mkv\n" +
            "\n#EXTINF:0 tvg-id=\"\" group-title=\"\",Third\nhttp://s.x/3|User-Agent=Foo&Referer=http://r/\n"
        assertEquals("http://e.x/epg.xml.gz", Sync.m3u(m3u.reader().buffered(), db) {})
        assertEquals(3, db.count(Filter.All))                                // the movie entry is skipped
        val rows = db.page(Filter.All, 0, 10, now)
        assertEquals("News, Live HD", rows[0].name); assertEquals("news.us", rows[0].epgId); assertEquals("News, Local", rows[0].cat)
        assertEquals("VLC/3", rows[1].ua); assertEquals("Sports", rows[1].cat)
        assertEquals("http://s.x/3", rows[2].url); assertEquals("Foo", rows[2].ua); assertEquals("http://r/", rows[2].ref)
        assertEquals(listOf("News, Local", "Sports", "Other"), db.categories(true).map { it.name })
        // one-time sorting into the five simple sections
        assertEquals(listOf("News", "Sports", "Entertainment"), rows.map { it.simple })
        assertEquals(mapOf("News" to 1, "Sports" to 1, "Entertainment" to 1), db.sectionCounts())
        assertEquals(1, db.count(Filter.Simple("Sports"))); assertEquals(0, db.position(Filter.Simple("Sports"), rows[1]))
        for ((name, pack, want) in listOf(
            Triple("ESPN 2 HD", "US | Entertainment", "Sports"), Triple("Sky Sports News", "UK", "Sports"), Triple("NFL RedZone", "", "Sports"),
            Triple("beIN 1", "", "Sports"), Triple("FOX News Channel", "USA", "News"), Triple("CNN", "", "News"), Triple("BBC World News", "", "News"),
            Triple("The Weather Channel", "", "News"), Triple("HBO 2 East", "", "Movies"), Triple("Sky Cinema Action", "", "Movies"),
            Triple("Hallmark Movies & Mysteries", "", "Movies"), Triple("Nick Jr", "", "Kids"), Triple("Cartoon Network", "", "Kids"),
            Triple("Disney Channel", "", "Kids"), Triple("Discovery Kids", "Sports", "Kids"), Triple("Comedy Central", "", "Entertainment"),
            Triple("Nickel Mines TV", "", "Entertainment"), Triple("FOX 13 Seattle", "Local TV", "Local"), Triple("Channel 7", "US NEWS", "News"),
            Triple("FOX 13 Seattle", "", "Local"), Triple("KOMO 4 News", "USA", "Local"), Triple("KING 5", "", "Local"), Triple("NBC 5 HD", "", "Entertainment"),
            Triple("ABC HD", "US | LOCALS", "Entertainment"), Triple("Northwest Cable News", "", "Local"), 
            Triple("Root Sports Northwest", "", "Sports"), Triple("FOX Sports 1", "", "Sports"), Triple("ABC News Live", "", "News"),
            Triple("FOX Business", "", "Entertainment"), Triple("HBO West", "", "Movies"), Triple("Kids Central", "", "Kids"), Triple("CBS Sports Network", "", "Sports"),
            Triple("Lion King TV", "", "Entertainment"), Triple("Localish", "", "Entertainment"),
            // other cities' stations must stay out of Local
            Triple("FOX 13 Tampa Bay", "US LOCALS", "Entertainment"), Triple("ABC 7 New York", "USA Local", "Entertainment"), Triple("FOX 13", "", "Entertainment"),
            Triple("NBC 5 Chicago News", "Local", "News"), Triple("WABC-TV", "", "Entertainment"), Triple("KTLA 5", "", "Entertainment"),
            Triple("FOX 13", "US | Seattle WA", "Local"),
            // the Seattle line-up, as providers tend to write it
            Triple("KOMO ABC 4 HD", "", "Local"), Triple("NBC KING 5", "", "Local"), Triple("KONG 6", "", "Local"), Triple("KZJO FOX 13+", "", "Local"),
            Triple("KSTW Seattle 11", "", "Local"), Triple("KBTC PBS", "", "Local"), Triple("KCPQ FOX", "", "Local"), Triple("KBCB TCT", "", "Local"),
            Triple("KFFV MeTV", "", "Local"), Triple("KWDK Daystar", "", "Local"), Triple("KTBW TBN", "", "Local"), Triple("KWPX ION", "", "Local"),
            Triple("Seattle Channel", "", "Local"), Triple("King County TV", "", "Local"), Triple("TVW", "", "Local"), Triple("UWTV", "", "Local"),
            Triple("KUNS CW ARC Seattle", "", "Local"), Triple("KVOS Univision", "", "Local"), Triple("CBUT CBC Vancouver", "", "Local"), Triple("Cascade PBS", "", "Local"),
            Triple("KXLY-TV Spokane", "", "Entertainment"), Triple("KCTV 5 Kansas City", "", "Entertainment"), Triple("ION Television", "", "Entertainment"), Triple("MeTV", "", "Entertainment"), Triple("KIRO 7", "", "Local"), Triple("KCTS 9 PBS", "", "Local"), Triple("KING-TV", "", "Local"), Triple("Q13 FOX", "", "Local"),
            Triple("Arena 4", "PPV EVENTS", "Sports"), Triple("History", "Documentary", "Entertainment"), Triple("Food Network", "", "Entertainment"),
        )) assertEquals("$name / $pack", want, Sections.of(name, pack))
        fun t(s: String) = java.time.ZonedDateTime.parse(s).toInstant().toEpochMilli()
        assertEquals(t("2026-12-15T17:00:00Z"), Sync.parseTime("20261215180000 +0100"))
        assertEquals(t("2027-01-01T04:30:00Z"), Sync.parseTime("20261231203000 -0800"))
        assertEquals(0L, Sync.parseTime("garbage"))
        db.close()
    }
}
