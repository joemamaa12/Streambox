package app.streambox

import android.content.SharedPreferences
import android.util.JsonReader
import android.util.JsonToken
import android.util.Xml
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

object Net {
    /** What most providers expect from a player. Change it in Settings if yours wants something else. */
    const val DEFAULT_UA = "VLC/3.0.20 LibVLC/3.0.20"

    @Volatile var userAgent: String = DEFAULT_UA

    /** Playlist, guide and login requests. Follows redirects between http and https. */
    val api: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .addInterceptor { chain ->
            val r = chain.request()
            chain.proceed(if (r.header("User-Agent") == null) r.newBuilder().header("User-Agent", userAgent).build() else r)
        }
        .build()

    /**
     * Video only. Its own dispatcher and a one-socket pool, so "cancel everything and close
     * every socket" on a channel change can never touch a playlist or guide download.
     */
    val stream: OkHttpClient = api.newBuilder()
        .dispatcher(Dispatcher())
        .connectionPool(ConnectionPool(1, 5, TimeUnit.SECONDS))
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** Small pool for channel logos so a fast scroll can't open dozens of connections. */
    val images: OkHttpClient = api.newBuilder()
        .dispatcher(Dispatcher().apply { maxRequests = 3; maxRequestsPerHost = 2 })   // pictures must never crowd out the video stream
        .build()

    /**
     * Busy-server answers (429, 502, 503, 504) are retried a few times with a pause before giving up,
     * because big providers often turn away a request that would succeed seconds later.
     */
    fun get(url: String): Response {
        var attempt = 0
        while (true) {
            val resp = api.newCall(Request.Builder().url(url).build()).execute()
            if (resp.isSuccessful) return resp
            val code = resp.code
            val wait = resp.header("Retry-After")?.toLongOrNull()?.times(1000)
            resp.close()
            val busy = code == 429 || code == 502 || code == 503 || code == 504
            if (!busy || attempt >= 3) throw HttpError(code)
            Thread.sleep((wait ?: (1500L shl attempt)).coerceIn(500L, 10_000L))   // 1.5 s, 3 s, 6 s
            attempt++
        }
    }

    class HttpError(val code: Int) : IOException(
        when (code) {
            503, 502, 504 -> "the server is busy or down right now (HTTP $code)"
            429 -> "the server says too many requests (HTTP 429)"
            401, 403 -> "the server refused this login (HTTP $code)"
            404 -> "that address has no such page (HTTP 404)"
            else -> "server answered HTTP $code"
        }
    )

    /** Body as a stream, unzipped on the fly when the content itself is gzip (e.g. epg.xml.gz). */
    fun body(resp: Response): InputStream = gunzip(resp.body!!.byteStream())

    fun gunzip(raw: InputStream): InputStream {
        val s = BufferedInputStream(raw, 1 shl 16)
        s.mark(4)
        val a = s.read()
        val b = s.read()
        s.reset()
        return if (a == 0x1f && b == 0x8b) GZIPInputStream(s, 1 shl 16) else s
    }
}

/** A provider login (Xtream Codes style): one or more server addresses, a username and a password. */
class Account(val hosts: List<String>, val user: String, val pass: String, val hls: Boolean, val tz: String?) {
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    fun api(host: String, action: String?) =
        "$host/player_api.php?username=${enc(user)}&password=${enc(pass)}" + (if (action != null) "&action=$action" else "")
    fun xmltv(host: String) = "$host/xmltv.php?username=${enc(user)}&password=${enc(pass)}"
    fun live(host: String, streamId: Int) = "$host/live/$user/$pass/$streamId." + (if (hls) "m3u8" else "ts")

    /** Film or episode link from a resume key such as "movie/123.mkv" or "series/456.mp4". */
    fun vod(host: String, key: String) = "$host/${key.substringBefore('/')}/$user/$pass/${key.substringAfter('/')}"

    /** Catch-up link for a past programme. Providers expect the start in their own time zone. */
    fun timeshift(host: String, streamId: Int, p: Prog): String {
        val f = SimpleDateFormat("yyyy-MM-dd:HH-mm", Locale.US)
        if (!tz.isNullOrBlank()) f.timeZone = TimeZone.getTimeZone(tz)
        val minutes = ((p.stop - p.start) / 60_000L).coerceAtLeast(1)
        return "$host/timeshift/$user/$pass/$minutes/${f.format(Date(p.start))}/$streamId.ts"
    }

    companion object {
        fun cleanHost(raw: String): String {
            var h = raw.trim()
            if (h.isEmpty()) return h
            if (!h.startsWith("http://", true) && !h.startsWith("https://", true)) h = "http://$h"
            val pathStart = h.indexOf('/', h.indexOf("://") + 3)
            if (pathStart > 0) h = h.substring(0, pathStart)
            return h
        }

        /** Recognises a "get.php?username=..&password=.." playlist link and turns it into a login. */
        fun fromM3uLink(link: String): Triple<String, String, String>? {
            if (!link.contains("get.php", true)) return null
            val q = link.substringAfter('?', "")
            var u: String? = null
            var p: String? = null
            for (kv in q.split('&')) {
                val k = kv.substringBefore('=')
                val v = java.net.URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8")
                if (k == "username") u = v
                if (k == "password") p = v
            }
            return if (u.isNullOrEmpty() || p.isNullOrEmpty()) null else Triple(cleanHost(link), u, p)
        }

        fun load(prefs: SharedPreferences): Account? {
            val hosts = (prefs.getString("x_hosts", "") ?: "").split('\n').filter { it.isNotBlank() }
            val u = prefs.getString("x_user", "") ?: ""
            val p = prefs.getString("x_pass", "") ?: ""
            if (hosts.isEmpty() || u.isEmpty()) return null
            // The server that answered last time goes first.
            val active = prefs.getString("x_active", null)
            val ordered = if (active != null && active in hosts) listOf(active) + hosts.filter { it != active } else hosts
            return Account(ordered, u, p, prefs.getBoolean("x_hls", false), prefs.getString("x_tz", null))
        }
    }
}

/**
 * Sorts a channel into one of six plain sections from its name and the provider's pack name.
 * Done once, when channels are loaded, so the guide never has to think about it again.
 */
object Sections {
    val ALL = listOf("Local", "News", "Sports", "Movies", "Kids", "Entertainment")

    // Whole words (short names that would otherwise match inside other words) and plain fragments.
    private val KIDS = Regex("""\b(kids?|nick|jr|junior|toons?|baby|disney|boomerang|cbeebies|cbbc)\b|cartoon|nickelodeon|toonami|infantil""")
    private val SPORTS = Regex("""\b(nfl|nba|mlb|nhl|ufc|wwe|aew|f1|ppv|golf|tennis|soccer|football|futbol|boxing|cricket|rugby|racing|nascar|motogp|fight|tudn|dazn|bein|fs1|fs2|sec|acc|league|liga|redzone|olympics?)\b|sport|espn|deportes|wrestling""")
    private val NEWS = Regex("""\b(cnn|msnbc|cnbc|hln|oan|newsmax|bloomberg|weather|cspan|c-span|euronews)\b|news|noticias|jazeera""")
    private val MOVIES = Regex("""\b(hbo|tcm|mgm|epix|starz|encore|cine|amc)\b|movie|cinema|cinemax|film|showtime|flix""")

    // Local means the Seattle area only: its place names and its stations' call signs. A bare "FOX 13" or
    // "ABC 7" is NOT enough (other cities have those too), and neither is a provider pack that just says "local".
    private val LOCAL = Regex(
        // places in the Seattle market
        """seattle|tacoma|northwest|puget|\bpnw\b|everett|bellevue|olympia|king county|cascade pbs|""" +
            // every station on the Seattle broadcast and cable-only line-up, by call sign or name
            """\b(komo|kiro|kcpq|kcts|kstw|kzjo|kuns|kunp|kwpx|kbtc|ktbw|kffv|kwdk|kvos|kbcb|cbut|tvw|uwtv|tvsea|q13)\b|""" +
            """\bking ?5\b|\bking-tv\b|\bkong ?(6|16)\b|\bkong-tv\b"""
    )

    private fun match(t: String): String? = when {
        KIDS.containsMatchIn(t) -> "Kids"
        SPORTS.containsMatchIn(t) -> "Sports"            // regional sports networks stay under Sports
        LOCAL.containsMatchIn(t) -> "Local"              // local beats News: "FOX 13 Seattle News" is a Seattle station
        NEWS.containsMatchIn(t) -> "News"
        MOVIES.containsMatchIn(t) -> "Movies"
        else -> null
    }

    /** The channel's own name decides first; the provider's pack name is the fallback; everything else is Entertainment. */
    fun of(name: String, pack: String): String = match(name.lowercase()) ?: match(pack.lowercase()) ?: "Entertainment"
}

class LoginInfo(val status: String, val expires: Long, val maxConnections: Int, val tz: String?)

object Sync {
    class Rejected(msg: String) : IOException(msg)

    /** Runs [block] against each server address in turn until one answers. Returns the result and the address that worked. */
    fun <T> withHosts(hosts: List<String>, block: (String) -> T): Pair<T, String> {
        var last: Exception? = null
        for (h in hosts) {
            try {
                return block(h) to h
            } catch (e: Rejected) {
                throw e
            } catch (e: Net.HttpError) {
                // 401/403 mean the server is there and said no. A dead or overloaded edge is worth another address.
                if (e.code == 401 || e.code == 403) throw e
                last = e
            } catch (e: IOException) {
                last = e
            }
        }
        throw last ?: IOException("No server address set")
    }

    // ------------------------------------------------------------------ provider login (streamed JSON)

    private fun JsonReader.str(): String? = when (peek()) {
        JsonToken.NULL -> { nextNull(); null }
        JsonToken.STRING, JsonToken.NUMBER -> nextString()
        JsonToken.BOOLEAN -> if (nextBoolean()) "1" else "0"
        else -> { skipValue(); null }
    }

    private fun JsonReader.int(): Int = str()?.trim()?.toDoubleOrNull()?.toInt() ?: 0

    private fun json(resp: Response) = JsonReader(InputStreamReader(Net.body(resp), Charsets.UTF_8)).apply { isLenient = true }

    fun login(acct: Account): Pair<LoginInfo, String> = withHosts(acct.hosts) { host ->
        Net.get(acct.api(host, null)).use { resp ->
            val r = json(resp)
            var auth = -1
            var status = ""
            var exp = 0L
            var max = 0
            var tz: String? = null
            if (r.peek() != JsonToken.BEGIN_OBJECT) throw Rejected("That address did not answer like a provider login")
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "user_info" -> {
                        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                        r.beginObject()
                        while (r.hasNext()) when (r.nextName()) {
                            "auth" -> auth = r.int()
                            "status" -> status = r.str() ?: ""
                            "exp_date" -> exp = (r.str()?.toLongOrNull() ?: 0L) * 1000
                            "max_connections" -> max = r.int()
                            else -> r.skipValue()
                        }
                        r.endObject()
                    }
                    "server_info" -> {
                        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                        r.beginObject()
                        while (r.hasNext()) when (r.nextName()) {
                            "timezone" -> tz = r.str()
                            else -> r.skipValue()
                        }
                        r.endObject()
                    }
                    else -> r.skipValue()
                }
            }
            if (auth == 0) throw Rejected("Username or password was not accepted")
            if (auth < 0) throw Rejected("That address did not answer like a provider login")
            if (status.isNotEmpty() && !status.equals("Active", true)) throw Rejected("The account is $status")
            LoginInfo(status, exp, max, tz)
        }
    }

    /** Section list. Tiny, so it is fine to hold in memory. */
    fun categories(acct: Account, action: String = "get_live_categories"): List<Pair<String, String>> = withHosts(acct.hosts) { host ->
        Net.get(acct.api(host, action)).use { resp ->
            val r = json(resp)
            val out = ArrayList<Pair<String, String>>()
            r.beginArray()
            while (r.hasNext()) {
                var id: String? = null
                var name: String? = null
                r.beginObject()
                while (r.hasNext()) when (r.nextName()) {
                    "category_id" -> id = r.str()
                    "category_name" -> name = r.str()
                    else -> r.skipValue()
                }
                r.endObject()
                if (id != null) out.add(id to (name ?: id).trim())
            }
            r.endArray()
            out
        }
    }.first

    /**
     * Live channels, straight from the socket into the database: one channel object is alive
     * at a time, and channels in switched-off sections are never stored at all.
     */
    fun channels(acct: Account, db: Db, progress: (Int) -> Unit): Int {
        val cats = db.categories(false)
        val enabled = cats.filter { it.enabled }.mapTo(HashSet()) { it.id }
        val packName = cats.associate { it.id to it.name }
        if (enabled.isEmpty()) throw Rejected("No sections are switched on")
        return withHosts(acct.hosts) { host ->
            val w = db.ChannelWriter()
            try {
                Net.get(acct.api(host, "get_live_streams")).use { resp ->
                    val r = json(resp)
                    var seen = 0
                    r.beginArray()
                    while (r.hasNext()) {
                        var num = 0; var name = ""; var id = 0; var icon = ""; var epg = ""; var cat = ""; var arch = 0; var archDays = 0
                        r.beginObject()
                        while (r.hasNext()) when (r.nextName()) {
                            "num" -> num = r.int()
                            "name" -> name = r.str() ?: ""
                            "stream_id" -> id = r.int()
                            "stream_icon" -> icon = r.str() ?: ""
                            "epg_channel_id" -> epg = r.str() ?: ""
                            "category_id" -> cat = r.str() ?: ""
                            "tv_archive" -> arch = r.int()
                            "tv_archive_duration" -> archDays = r.int()
                            else -> r.skipValue()
                        }
                        r.endObject()
                        seen++
                        if (id > 0 && cat in enabled) {
                            w.add(
                                if (num > 0) num else seen, name.trim().ifEmpty { "Channel $id" }, "x:$id", "", id, cat, icon.trim(),
                                epg.trim().lowercase(), if (arch == 1) archDays.coerceAtLeast(1) else 0, null, null,
                                Sections.of(name, packName[cat] ?: ""),
                            )
                            if (w.count % 500 == 0) progress(w.count)
                        }
                    }
                    r.endArray()
                }
                if (w.count == 0) throw Rejected("The provider sent no channels for the sections you picked")
                w.commit()
                w.count
            } catch (e: Exception) {
                w.abort()
                throw e
            }
        }.first
    }

    // ------------------------------------------------------------------ movies and series

    fun vodCategories(acct: Account, kind: Int) = categories(acct, if (kind == 1) "get_vod_categories" else "get_series_categories")

    /** The film (kind 1) or series (kind 2) catalogue, streamed row by row into the database; switched-off sections are skipped. */
    fun vod(acct: Account, db: Db, kind: Int, progress: (Int) -> Unit): Int {
        val enabled = db.vcats(kind, false).filter { it.enabled }.mapTo(HashSet()) { it.id }
        if (enabled.isEmpty()) throw Rejected("No sections are switched on")
        return withHosts(acct.hosts) { host ->
            val w = db.VodWriter(kind)
            try {
                Net.get(acct.api(host, if (kind == 1) "get_vod_streams" else "get_series")).use { resp ->
                    val r = json(resp)
                    var seen = 0
                    r.beginArray()
                    while (r.hasNext()) {
                        var num = 0; var name = ""; var id = 0; var icon = ""; var cat = ""; var ext = ""; var rating = ""; var year = ""
                        r.beginObject()
                        while (r.hasNext()) when (r.nextName()) {
                            "num" -> num = r.int()
                            "name" -> name = r.str() ?: ""
                            "stream_id", "series_id" -> id = r.int()
                            "stream_icon", "cover" -> icon = r.str() ?: ""
                            "category_id" -> cat = r.str() ?: ""
                            "container_extension" -> ext = r.str() ?: ""
                            "rating" -> rating = r.str() ?: ""
                            "year" -> r.str()?.let { if (it.isNotBlank()) year = it }
                            "releaseDate", "release_date", "releasedate" -> r.str()?.let { if (year.isEmpty() && it.length >= 4) year = it.take(4) }
                            else -> r.skipValue()
                        }
                        r.endObject()
                        seen++
                        if (id > 0 && cat in enabled) {
                            w.add(id, if (num > 0) num else seen, name.trim().ifEmpty { "Untitled" }, cat, icon.trim(), ext.ifBlank { "mp4" },
                                rating.takeIf { it.toDoubleOrNull()?.let { v -> v > 0 } == true } ?: "", year)
                            if (w.count % 500 == 0) progress(w.count)
                        }
                    }
                    r.endArray()
                }
                if (w.count == 0) throw Rejected("The provider sent nothing for the sections you picked")
                w.commit()
                w.count
            } catch (e: Exception) {
                w.abort()
                throw e
            }
        }.first
    }

    class Episode(val id: Int, val season: Int, val num: Int, val title: String, val ext: String, val minutes: Int)
    class Details(val plot: String, val meta: String, val ext: String?, val episodes: List<Episode>)

    private fun minutes(secs: Int) = if (secs > 0) (secs + 30) / 60 else 0

    /** Reads the small "info" block shared by films and series. Returns plot and a one-line summary. */
    private fun info(r: JsonReader): Pair<String, String> {
        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return "" to "" }
        var plot = ""; var genre = ""; var date = ""; var rating = ""; var cast = ""; var secs = 0
        r.beginObject()
        while (r.hasNext()) when (r.nextName()) {
            "plot", "description" -> r.str()?.let { if (plot.isEmpty()) plot = it.trim() }
            "genre" -> genre = r.str()?.trim() ?: ""
            "releasedate", "releaseDate", "release_date" -> r.str()?.let { if (it.length >= 4) date = it.take(4) }
            "rating" -> r.str()?.let { v -> if ((v.toDoubleOrNull() ?: 0.0) > 0) rating = "★ $v" }
            "cast" -> cast = r.str()?.trim() ?: ""
            "duration_secs" -> secs = r.int()
            else -> r.skipValue()
        }
        r.endObject()
        val mins = minutes(secs)
        val meta = listOf(date, genre, if (mins > 0) "$mins min" else "", rating).filter { it.isNotEmpty() }.joinToString("  ·  ") +
            (if (cast.isNotEmpty()) "\nWith ${cast.take(160)}" else "")
        return plot to meta
    }

    fun movieInfo(acct: Account, id: Int): Details = withHosts(acct.hosts) { host ->
        Net.get(acct.api(host, "get_vod_info") + "&vod_id=$id").use { resp ->
            val r = json(resp)
            var pm = "" to ""
            var ext: String? = null
            if (r.peek() != JsonToken.BEGIN_OBJECT) return@use Details("", "", null, emptyList())
            r.beginObject()
            while (r.hasNext()) when (r.nextName()) {
                "info" -> pm = info(r)
                "movie_data" -> {
                    if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                    r.beginObject()
                    while (r.hasNext()) if (r.nextName() == "container_extension") ext = r.str() else r.skipValue()
                    r.endObject()
                }
                else -> r.skipValue()
            }
            Details(pm.first, pm.second, ext?.takeIf { it.isNotBlank() }, emptyList())
        }
    }.first

    fun seriesInfo(acct: Account, id: Int): Details = withHosts(acct.hosts) { host ->
        Net.get(acct.api(host, "get_series_info") + "&series_id=$id").use { resp ->
            val r = json(resp)
            var pm = "" to ""
            val eps = ArrayList<Episode>()
            fun readSeason(seasonHint: Int) {
                if (r.peek() != JsonToken.BEGIN_ARRAY) { r.skipValue(); return }
                r.beginArray()
                while (r.hasNext()) {
                    if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                    var eid = 0; var num = 0; var title = ""; var ext = ""; var season = seasonHint; var secs = 0
                    r.beginObject()
                    while (r.hasNext()) when (r.nextName()) {
                        "id" -> eid = r.int()
                        "episode_num" -> num = r.int()
                        "title" -> title = r.str() ?: ""
                        "container_extension" -> ext = r.str() ?: ""
                        "season" -> r.int().let { if (it > 0) season = it }
                        "info" -> {
                            if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                            r.beginObject()
                            while (r.hasNext()) if (r.nextName() == "duration_secs") secs = r.int() else r.skipValue()
                            r.endObject()
                        }
                        else -> r.skipValue()
                    }
                    r.endObject()
                    if (eid > 0) eps.add(Episode(eid, season, num, title.trim(), ext.ifBlank { "mp4" }, minutes(secs)))
                }
                r.endArray()
            }
            if (r.peek() != JsonToken.BEGIN_OBJECT) return@use Details("", "", null, emptyList())
            r.beginObject()
            while (r.hasNext()) when (r.nextName()) {
                "info" -> pm = info(r)
                "episodes" -> when (r.peek()) {
                    JsonToken.BEGIN_OBJECT -> {            // {"1": [...], "2": [...]}
                        r.beginObject()
                        while (r.hasNext()) readSeason(r.nextName().toIntOrNull() ?: 0)
                        r.endObject()
                    }
                    JsonToken.BEGIN_ARRAY -> {             // [[...], [...]]
                        r.beginArray()
                        var i = 1
                        while (r.hasNext()) readSeason(i++)
                        r.endArray()
                    }
                    else -> r.skipValue()
                }
                else -> r.skipValue()
            }
            eps.sortWith(compareBy({ it.season }, { it.num }))
            Details(pm.first, pm.second, null, eps)
        }
    }.first

    // ------------------------------------------------------------------ M3U (streamed, line by line)

    private val ATTR = Regex("""([A-Za-z0-9_-]+)="([^"]*)"""")

    /** Returns the guide link named in the playlist header, if any. Movie and series entries are skipped. */
    fun m3u(reader: BufferedReader, db: Db, progress: (Int) -> Unit): String? {
        val w = db.ChannelWriter()
        val cats = LinkedHashMap<String, String>()
        var epg: String? = null
        var attrs: Map<String, String> = emptyMap()
        var name = ""
        var group: String? = null
        var ua: String? = null
        var ref: String? = null
        var pending = false
        try {
            while (true) {
                val raw = reader.readLine() ?: break
                val line = raw.trim().removePrefix("\uFEFF")
                when {
                    line.isEmpty() -> {}
                    line.startsWith("#EXTM3U") -> {
                        val a = ATTR.findAll(line).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
                        val u = (a["url-tvg"] ?: a["x-tvg-url"] ?: "").split(',').firstOrNull { it.isNotBlank() }
                        if (u != null) epg = u.trim()
                    }
                    line.startsWith("#EXTINF") -> {
                        attrs = ATTR.findAll(line).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
                        name = nameOf(line)
                        group = null
                        ua = attrs["user-agent"]
                        ref = null
                        pending = true
                    }
                    line.startsWith("#EXTGRP:") -> group = line.substring(8).trim()
                    line.startsWith("#EXTVLCOPT:") -> {
                        val o = line.substring(11)
                        if (o.startsWith("http-user-agent=")) ua = o.substringAfter('=')
                        if (o.startsWith("http-referrer=")) ref = o.substringAfter('=')
                    }
                    line.startsWith("#") -> {}
                    line.contains("://") -> {
                        var url = line
                        val bar = line.indexOf('|')
                        if (bar > 0) {
                            url = line.substring(0, bar)
                            for (kv in line.substring(bar + 1).split('&')) {
                                val k = kv.substringBefore('=').lowercase()
                                val v = kv.substringAfter('=', "")
                                if (k == "user-agent") ua = v
                                if (k == "referer" || k == "referrer") ref = v
                            }
                        }
                        val a = if (pending) attrs else emptyMap()
                        val onDemand = url.contains("/movie/") || url.contains("/series/")
                        if (!onDemand) {
                            val n = if (pending && name.isNotBlank()) name else (a["tvg-name"] ?: url.substringAfterLast('/'))
                            val g = a["group-title"]?.takeIf { it.isNotBlank() } ?: group?.takeIf { it.isNotBlank() } ?: "Other"
                            cats.getOrPut(g) { g }
                            w.add(
                                a["tvg-chno"]?.toIntOrNull() ?: (w.count + 1), n, url, url, 0, g, a["tvg-logo"] ?: a["logo"] ?: "",
                                (a["tvg-id"] ?: "").lowercase(), 0, if (pending) ua else null, if (pending) ref else null,
                                Sections.of(n, g),
                            )
                            if (w.count % 500 == 0) progress(w.count)
                        }
                        pending = false
                    }
                }
            }
            if (w.count == 0) throw Rejected("no live channels found. Is that an M3U playlist?")
            db.saveCategories(cats.map { it.key to it.value }, true)
            db.setEnabled(cats.keys)
            w.commit()
            return epg
        } catch (e: Exception) {
            w.abort()
            throw e
        }
    }

    private fun nameOf(line: String): String {
        var quoted = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') quoted = !quoted
            else if (c == ',' && !quoted) return line.substring(i + 1).trim()
        }
        return ""
    }

    // ------------------------------------------------------------------ guide (streamed XMLTV)

    fun norm(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    /** "20261215180000 +0100" -> epoch millis, 0 when unreadable. */
    fun parseTime(s: String?): Long {
        if (s == null) return 0
        val t = s.trim()
        if (t.length < 12) return 0
        fun num(from: Int, len: Int): Int {
            var v = 0
            for (i in from until from + len) {
                val d = t[i] - '0'
                if (d < 0 || d > 9) return -1
                v = v * 10 + d
            }
            return v
        }
        val y = num(0, 4); val mo = num(4, 2); val d = num(6, 2)
        val h = num(8, 2); val mi = num(10, 2)
        val sec = if (t.length >= 14 && t[12].isDigit()) num(12, 2) else 0
        if (y < 0 || mo < 1 || mo > 12 || d < 1 || d > 31 || h < 0 || mi < 0 || sec < 0) return 0
        val yy = if (mo <= 2) y - 1 else y
        val era = (if (yy >= 0) yy else yy - 399) / 400
        val yoe = yy - era * 400
        val doy = (153 * (mo + (if (mo > 2) -3 else 9)) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        val days = era * 146097L + doe - 719468L
        var ms = ((days * 24 + h) * 60 + mi) * 60_000L + sec * 1000L
        val sign = t.indexOfAny(charArrayOf('+', '-'), 12)
        if (sign > 0 && t.length >= sign + 5) {
            val oh = num(sign + 1, 2)
            val om = num(sign + 3, 2)
            if (oh >= 0 && om >= 0) {
                val off = (oh * 60 + om) * 60_000L
                ms += if (t[sign] == '+') -off else off
            }
        }
        return ms
    }

    /**
     * Reads a guide of any size from [input] and stores only what the playlist needs:
     * channels you actually have, from [backMs] ago to [aheadMs] ahead. Returns rows stored.
     */
    fun guide(input: InputStream, db: Db, now: Long, backMs: Long, aheadMs: Long, progress: (Int) -> Unit): Int {
        val keep = db.wantedEpgIds()
        val byName = db.unnamedForGuide(::norm)
        val assign = ArrayList<Pair<Long, String>>()
        val from = now - backMs
        val to = now + aheadMs
        val w = db.GuideWriter()
        try {
            val p = Xml.newPullParser()
            try { p.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) } catch (_: Exception) {}
            p.setInput(input, null)
            var ev = p.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) {
                    when (p.name) {
                        "channel" -> {
                            val id = (p.getAttributeValue(null, "id") ?: "").lowercase()
                            val depth = p.depth
                            while (true) {
                                val e = p.next()
                                if (e == XmlPullParser.END_DOCUMENT) break
                                if (e == XmlPullParser.END_TAG && p.depth == depth) break
                                if (e == XmlPullParser.START_TAG && p.name == "display-name") {
                                    val n = norm(text(p))
                                    val ids = if (id.isNotEmpty() && n.isNotEmpty()) byName.remove(n) else null
                                    if (ids != null) {
                                        keep.add(id)
                                        for (c in ids) assign.add(c to id)
                                    }
                                }
                            }
                        }
                        "programme" -> {
                            val id = (p.getAttributeValue(null, "channel") ?: "").lowercase()
                            val start = parseTime(p.getAttributeValue(null, "start"))
                            var stop = parseTime(p.getAttributeValue(null, "stop"))
                            val depth = p.depth
                            val wanted = id in keep && start in 1 until to && (stop == 0L || stop > from)
                            var title = ""
                            var desc = ""
                            while (true) {
                                val e = p.next()
                                if (e == XmlPullParser.END_DOCUMENT) break
                                if (e == XmlPullParser.END_TAG && p.depth == depth) break
                                if (wanted && e == XmlPullParser.START_TAG && p.depth == depth + 1) {
                                    if (p.name == "title" && title.isEmpty()) title = text(p).trim()
                                    else if (p.name == "desc" && desc.isEmpty()) desc = text(p).trim().take(300)
                                }
                            }
                            if (wanted) {
                                if (stop == 0L) stop = start + 30 * 60_000L
                                w.add(id, Prog(start, stop, title.ifEmpty { "No title" }, desc))
                                if (w.count % 2000 == 0) progress(w.count)
                            }
                        }
                    }
                }
                ev = p.next()
            }
            db.assignEpgIds(assign)
            w.commit()
            return w.count
        } catch (e: Exception) {
            w.abort()
            throw e
        }
    }

    private fun text(p: XmlPullParser): String {
        val depth = p.depth
        val sb = StringBuilder()
        while (true) {
            val e = p.next()
            if (e == XmlPullParser.TEXT) sb.append(p.text)
            else if (e == XmlPullParser.END_TAG && p.depth == depth) break
            else if (e == XmlPullParser.END_DOCUMENT) break
        }
        return sb.toString()
    }
}
