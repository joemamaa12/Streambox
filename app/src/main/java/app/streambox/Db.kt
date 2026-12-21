package app.streambox

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement

class Prog(val start: Long, val stop: Long, val title: String, val desc: String)

class Cat(val id: String, val name: String, var enabled: Boolean)

/** A movie (kind 1) or a series (kind 2). [sid] is the provider's id for it. */
class Vod(val id: Long, val kind: Int, val sid: Int, val name: String, val cat: String, val icon: String, val ext: String, val rating: String, val year: String)

/** Where you stopped in a film or episode. [key] is "movie/<id>.<ext>" or "series/<episode id>.<ext>". */
class Resume(val key: String, val title: String, val icon: String, val pos: Long, val dur: Long,
    /** For an episode: the provider's id of its series, so the next episode can be found. 0 for films. */
    val sid: Int = 0)

class Ch(
    val id: Long,
    val num: Int,
    val name: String,
    /** Stable identity across re-syncs: "x:<stream id>" for provider logins, the link for M3U. */
    val key: String,
    val url: String,
    val streamId: Int,
    val cat: String,
    val logo: String,
    val epgId: String,
    /** Days of catch-up the provider keeps for this channel, 0 = none. */
    val archive: Int,
    var fav: Boolean,
    val ua: String?,
    val ref: String?,
    /** One of the simple sections ("Local", "News", "Sports", ...), worked out once when the channel was loaded. */
    val simple: String = "",
) {
    var now: Prog? = null
    var next: Prog? = null
    /** Listings inside the guide's visible time window (only filled for the grid guide). */
    var sched: List<Prog> = emptyList()
}

/** Which slice of the channel table a list is showing. */
sealed class Filter {
    /** A short text form, used to tell two lists apart and to remember the last one across restarts. */
    fun id(): String = when (this) {
        is All -> "all"; is Fav -> "fav"; is Recent -> "recent"
        is InCat -> "cat:$id"; is Simple -> "simple:$name"; is Search -> "search:$q"
    }

    companion object {
        fun fromId(s: String?): Filter = when {
            s == null -> All
            s == "fav" -> Fav
            s.startsWith("cat:") -> InCat(s.substring(4))
            s.startsWith("simple:") -> Simple(s.substring(7))
            else -> All
        }
    }

    object All : Filter()
    object Fav : Filter()
    /** Channels watched lately, most recent first. */
    object Recent : Filter()
    class InCat(val id: String) : Filter()
    /** One of the simple live sections. */
    class Simple(val name: String) : Filter()
    class Search(val q: String) : Filter()
}

/**
 * Everything lives on flash, nothing in RAM: channels, sections and the guide.
 * Lists read it one page at a time. A re-sync writes a new "generation" next to the old
 * rows and swaps when it finishes, so a failed download never wipes what you had.
 */
class Db(ctx: Context) : SQLiteOpenHelper(ctx, "streambox.db", null, 8) {

    @Volatile private var chGen = 0L
    @Volatile private var epgGen = 0L
    private val vodGen = LongArray(3)

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()   // lists keep reading while a sync writes
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE categories(id TEXT PRIMARY KEY, name TEXT NOT NULL, pos INTEGER NOT NULL, enabled INTEGER NOT NULL DEFAULT 1)")
        db.execSQL(
            "CREATE TABLE channels(id INTEGER PRIMARY KEY, gen INTEGER NOT NULL, num INTEGER NOT NULL, name TEXT NOT NULL, " +
                "key TEXT NOT NULL, url TEXT NOT NULL, stream_id INTEGER NOT NULL, cat TEXT NOT NULL, logo TEXT NOT NULL, " +
                "epg_id TEXT NOT NULL, archive INTEGER NOT NULL, fav INTEGER NOT NULL DEFAULT 0, ua TEXT, ref TEXT, simple TEXT NOT NULL DEFAULT '')"
        )
        db.execSQL("CREATE INDEX ch_simple_num ON channels(simple, num)")
        db.execSQL("CREATE INDEX ch_cat_num ON channels(cat, num)")
        db.execSQL("CREATE INDEX ch_num ON channels(num)")
        db.execSQL("CREATE INDEX ch_key ON channels(key)")
        db.execSQL("CREATE TABLE programmes(epg_id TEXT NOT NULL, start INTEGER NOT NULL, stop INTEGER NOT NULL, title TEXT NOT NULL, descr TEXT NOT NULL, gen INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX pr_ch_start ON programmes(epg_id, start)")
        db.execSQL("CREATE TABLE favs(key TEXT PRIMARY KEY)")
        db.execSQL("CREATE TABLE meta(k TEXT PRIMARY KEY, v INTEGER NOT NULL)")
        createVod(db)
        createRecents(db)
    }

    private fun createRecents(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE recents(key TEXT PRIMARY KEY, at INTEGER NOT NULL)")
    }

    private fun createVod(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE vcats(kind INTEGER NOT NULL, id TEXT NOT NULL, name TEXT NOT NULL, pos INTEGER NOT NULL, enabled INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(kind, id))")
        db.execSQL(
            "CREATE TABLE vod(id INTEGER PRIMARY KEY, gen INTEGER NOT NULL, kind INTEGER NOT NULL, sid INTEGER NOT NULL, num INTEGER NOT NULL, " +
                "name TEXT NOT NULL, cat TEXT NOT NULL, icon TEXT NOT NULL, ext TEXT NOT NULL, rating TEXT NOT NULL, year TEXT NOT NULL)"
        )
        db.execSQL("CREATE INDEX vod_cat_num ON vod(kind, cat, num)")
        db.execSQL("CREATE INDEX vod_num ON vod(kind, num)")
        db.execSQL("CREATE TABLE resume(key TEXT PRIMARY KEY, title TEXT NOT NULL, icon TEXT NOT NULL, pos INTEGER NOT NULL, dur INTEGER NOT NULL, updated INTEGER NOT NULL, sid INTEGER NOT NULL DEFAULT 0)")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) createVod(db)
        if (old < 3) createRecents(db)
        if (!hasColumn(db, "channels", "simple")) {
            db.execSQL("ALTER TABLE channels ADD COLUMN simple TEXT NOT NULL DEFAULT ''")
            db.execSQL("CREATE INDEX IF NOT EXISTS ch_simple_num ON channels(simple, num)")
        }
        // Version 4 introduced the simple sections, 5 added "Local", 6 and 7 narrowed Local to the Seattle line-up:
        // channels loaded by an older version are sorted (again) once, right here, so nothing has to be reloaded.
        if (old < 7) resort(db)
        if (!hasColumn(db, "resume", "sid")) db.execSQL("ALTER TABLE resume ADD COLUMN sid INTEGER NOT NULL DEFAULT 0")
    }

    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            var found = false
            while (c.moveToNext()) if (c.getString(1) == column) found = true
            found
        }

    private fun resort(db: SQLiteDatabase) {
        val catNames = HashMap<String, String>()
        db.rawQuery("SELECT id, name FROM categories", null).use { while (it.moveToNext()) catNames[it.getString(0)] = it.getString(1) }
        val st = db.compileStatement("UPDATE channels SET simple=? WHERE id=?")
        db.rawQuery("SELECT id, name, cat FROM channels", null).use {
            while (it.moveToNext()) {
                st.bindString(1, Sections.of(it.getString(1), catNames[it.getString(2)] ?: it.getString(2)))
                st.bindLong(2, it.getLong(0))
                st.executeUpdateDelete()
            }
        }
        st.close()
    }

    override fun onOpen(db: SQLiteDatabase) {
        chGen = meta(db, "ch_gen")
        epgGen = meta(db, "epg_gen")
        // Leftovers from a sync that was killed half way.
        db.execSQL("DELETE FROM channels WHERE gen != $chGen")
        db.execSQL("DELETE FROM programmes WHERE gen != $epgGen")
        for (k in 1..2) {
            vodGen[k] = meta(db, "vod_gen_$k")
            db.execSQL("DELETE FROM vod WHERE kind=$k AND gen != ${vodGen[k]}")
        }
    }

    private fun meta(db: SQLiteDatabase, k: String): Long =
        db.rawQuery("SELECT v FROM meta WHERE k=?", arrayOf(k)).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    // ------------------------------------------------------------------ bulk writing

    /** Inserts in transactions of [size] rows so a huge import never builds a big journal or blocks readers for long. */
    class Batch(private val db: SQLiteDatabase, sql: String, private val size: Int = 500) {
        private val st: SQLiteStatement = db.compileStatement(sql)
        private var n = 0
        var total = 0
            private set

        fun add(bind: (SQLiteStatement) -> Unit) {
            if (n == 0) db.beginTransactionNonExclusive()
            st.clearBindings()
            bind(st)
            st.executeInsert()
            total++
            if (++n >= size) flush()
        }

        fun flush() {
            if (n > 0) {
                db.setTransactionSuccessful()
                db.endTransaction()
                n = 0
            }
        }

        fun abort() {
            if (n > 0) { db.endTransaction(); n = 0 }
            st.close()
        }

        fun close() { flush(); st.close() }
    }

    inner class ChannelWriter {
        private val gen = chGen + 1
        private val b = Batch(
            writableDatabase,
            "INSERT INTO channels(gen,num,name,key,url,stream_id,cat,logo,epg_id,archive,ua,ref,simple) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)"
        )
        val count get() = b.total

        fun add(num: Int, name: String, key: String, url: String, streamId: Int, cat: String, logo: String, epgId: String, archive: Int, ua: String?, ref: String?, simple: String) {
            b.add { s ->
                s.bindLong(1, gen); s.bindLong(2, num.toLong()); s.bindString(3, name); s.bindString(4, key)
                s.bindString(5, url); s.bindLong(6, streamId.toLong()); s.bindString(7, cat); s.bindString(8, logo)
                s.bindString(9, epgId); s.bindLong(10, archive.toLong())
                if (ua != null) s.bindString(11, ua)
                if (ref != null) s.bindString(12, ref)
                s.bindString(13, simple)
            }
        }

        /** Makes the new rows the live ones and drops the previous set. */
        fun commit() {
            b.close()
            val db = writableDatabase
            db.beginTransactionNonExclusive()
            try {
                db.execSQL("UPDATE channels SET fav=1 WHERE gen=$gen AND key IN (SELECT key FROM favs)")
                db.execSQL("INSERT OR REPLACE INTO meta(k,v) VALUES('ch_gen',$gen)")
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            chGen = gen
            db.execSQL("DELETE FROM channels WHERE gen != $gen")
        }

        fun abort() {
            b.abort()
            writableDatabase.execSQL("DELETE FROM channels WHERE gen = $gen")
        }
    }

    inner class GuideWriter {
        private val gen = epgGen + 1
        private val b = Batch(writableDatabase, "INSERT INTO programmes(epg_id,start,stop,title,descr,gen) VALUES(?,?,?,?,?,?)")
        val count get() = b.total

        fun add(epgId: String, p: Prog) {
            b.add { s ->
                s.bindString(1, epgId); s.bindLong(2, p.start); s.bindLong(3, p.stop)
                s.bindString(4, p.title); s.bindString(5, p.desc); s.bindLong(6, gen)
            }
        }

        fun commit() {
            b.close()
            writableDatabase.execSQL("INSERT OR REPLACE INTO meta(k,v) VALUES('epg_gen',$gen)")
            epgGen = gen
            writableDatabase.execSQL("DELETE FROM programmes WHERE gen != $gen")
        }

        fun abort() {
            b.abort()
            writableDatabase.execSQL("DELETE FROM programmes WHERE gen = $gen")
        }
    }

    /** Drops guide rows that ended more than [keepBackMs] ago. Cheap, safe to call often. */
    fun trimGuide(now: Long, keepBackMs: Long) {
        writableDatabase.execSQL("DELETE FROM programmes WHERE stop < ${now - keepBackMs}")
    }

    // ------------------------------------------------------------------ sections

    /** Stores the provider's section list, keeping the on/off choice already made for known ones. */
    fun saveCategories(list: List<Pair<String, String>>, defaultEnabled: Boolean) {
        val db = writableDatabase
        val old = HashMap<String, Boolean>()
        db.rawQuery("SELECT id, enabled FROM categories", null).use { while (it.moveToNext()) old[it.getString(0)] = it.getInt(1) != 0 }
        db.beginTransactionNonExclusive()
        try {
            db.execSQL("DELETE FROM categories")
            val st = db.compileStatement("INSERT OR REPLACE INTO categories(id,name,pos,enabled) VALUES(?,?,?,?)")
            list.forEachIndexed { i, (id, name) ->
                st.bindString(1, id); st.bindString(2, name); st.bindLong(3, i.toLong())
                st.bindLong(4, if (old[id] ?: defaultEnabled) 1 else 0)
                st.executeInsert()
            }
            st.close()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setEnabled(ids: Set<String>) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            db.execSQL("UPDATE categories SET enabled=0")
            val st = db.compileStatement("UPDATE categories SET enabled=1 WHERE id=?")
            for (id in ids) { st.bindString(1, id); st.executeUpdateDelete() }
            st.close()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun categories(enabledOnly: Boolean): List<Cat> {
        val out = ArrayList<Cat>()
        val where = if (enabledOnly) "WHERE enabled=1" else ""
        readableDatabase.rawQuery("SELECT id,name,enabled FROM categories $where ORDER BY pos", null).use {
            while (it.moveToNext()) out.add(Cat(it.getString(0), it.getString(1), it.getInt(2) != 0))
        }
        return out
    }

    // ------------------------------------------------------------------ channels

    /** Search: every word typed must appear in the name, in any order ("bad breaking" finds "Breaking Bad"). */
    private fun likeAll(q: String, args: ArrayList<String>): String {
        val sb = StringBuilder()
        for (word in q.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.take(6)) {
            args.add("%" + word.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%")
            sb.append(" AND name LIKE ? ESCAPE '\\'")
        }
        return sb.toString()
    }

    private val cols = "id,num,name,key,url,stream_id,cat,logo,epg_id,archive,fav,ua,ref,simple"

    private fun row(c: Cursor) = Ch(
        c.getLong(0), c.getInt(1), c.getString(2), c.getString(3), c.getString(4), c.getInt(5), c.getString(6),
        c.getString(7), c.getString(8), c.getInt(9), c.getInt(10) != 0,
        if (c.isNull(11)) null else c.getString(11), if (c.isNull(12)) null else c.getString(12), c.getString(13),
    )

    private fun where(f: Filter, args: ArrayList<String>): String = when (f) {
        is Filter.All -> "gen=$chGen"
        is Filter.Fav -> "gen=$chGen AND fav=1"
        is Filter.Recent -> "gen=$chGen AND key IN (SELECT key FROM recents)"
        is Filter.InCat -> { args.add(f.id); "gen=$chGen AND cat=?" }
        is Filter.Simple -> { args.add(f.name); "gen=$chGen AND simple=?" }
        is Filter.Search -> "gen=$chGen" + likeAll(f.q, args)
    }

    fun count(f: Filter): Int {
        val a = ArrayList<String>()
        return readableDatabase.rawQuery("SELECT COUNT(*) FROM channels WHERE ${where(f, a)}", a.toTypedArray()).use {
            it.moveToFirst(); it.getInt(0)
        }
    }

    /** One screenful of channels, with what's on now and next already attached. */
    fun page(f: Filter, offset: Int, limit: Int, now: Long): List<Ch> {
        val a = ArrayList<String>()
        val out = ArrayList<Ch>(limit)
        val sql = if (f is Filter.Recent) {
            "SELECT ${cols.split(',').joinToString(",") { "c.$it" }} FROM channels c JOIN recents r ON r.key = c.key " +
                "WHERE c.gen=$chGen ORDER BY r.at DESC LIMIT $limit OFFSET $offset"
        } else "SELECT $cols FROM channels WHERE ${where(f, a)} ORDER BY num, id LIMIT $limit OFFSET $offset"
        readableDatabase.rawQuery(sql, a.toTypedArray()).use { while (it.moveToNext()) out.add(row(it)) }
        attachNow(out, now)
        return out
    }

    /** Same, plus every listing between [from] and [to] for the grid guide. */
    fun pageGrid(f: Filter, offset: Int, limit: Int, now: Long, from: Long, to: Long): List<Ch> {
        val list = page(f, offset, limit, now)
        val ids = list.mapNotNull { it.epgId.takeIf { e -> e.isNotEmpty() } }.distinct()
        val found = HashMap<String, ArrayList<Prog>>()
        for (chunk in ids.chunked(200)) {
            val q = chunk.joinToString(",") { "?" }
            readableDatabase.rawQuery(
                "SELECT epg_id,start,stop,title,descr FROM programmes WHERE epg_id IN ($q) AND gen=$epgGen AND stop > $from AND start < $to ORDER BY epg_id, start",
                chunk.toTypedArray()
            ).use { while (it.moveToNext()) found.getOrPut(it.getString(0)) { ArrayList(6) }.add(Prog(it.getLong(1), it.getLong(2), it.getString(3), it.getString(4))) }
        }
        for (c in list) found[c.epgId]?.let { c.sched = it }
        return list
    }

    /** Notes that a channel was just watched; keeps the 30 most recent. */
    fun touchRecent(key: String) {
        val db = writableDatabase
        db.execSQL("INSERT OR REPLACE INTO recents(key, at) VALUES(?, ?)", arrayOf<Any>(key, System.currentTimeMillis()))
        db.execSQL("DELETE FROM recents WHERE key NOT IN (SELECT key FROM recents ORDER BY at DESC LIMIT 30)")
    }

    /** Where [ch] sits in the list for [f], or -1 when it is not part of it. */
    fun position(f: Filter, ch: Ch): Int {
        val inList = when (f) {
            is Filter.All -> true
            is Filter.Fav -> ch.fav
            is Filter.Recent -> false
            is Filter.InCat -> ch.cat == f.id
            is Filter.Simple -> ch.simple == f.name
            is Filter.Search -> f.q.trim().split(Regex("\\s+")).all { ch.name.contains(it, ignoreCase = true) }
        }
        if (!inList) return -1
        val a = ArrayList<String>()
        val w = where(f, a)
        return readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM channels WHERE $w AND (num < ${ch.num} OR (num = ${ch.num} AND id < ${ch.id}))", a.toTypedArray()
        ).use { it.moveToFirst(); it.getInt(0) }
    }

    /** How many channels each simple section holds. */
    fun sectionCounts(): Map<String, Int> {
        val out = HashMap<String, Int>()
        readableDatabase.rawQuery("SELECT simple, COUNT(*) FROM channels WHERE gen=$chGen GROUP BY simple", null).use {
            while (it.moveToNext()) out[it.getString(0)] = it.getInt(1)
        }
        return out
    }

    fun byKey(key: String): Ch? =
        readableDatabase.rawQuery("SELECT $cols FROM channels WHERE gen=$chGen AND key=? LIMIT 1", arrayOf(key)).use {
            if (it.moveToFirst()) row(it).also { c -> attachNow(listOf(c), System.currentTimeMillis()) } else null
        }

    fun setFav(ch: Ch, fav: Boolean) {
        val db = writableDatabase
        if (fav) db.execSQL("INSERT OR REPLACE INTO favs(key) VALUES(?)", arrayOf(ch.key))
        else db.execSQL("DELETE FROM favs WHERE key=?", arrayOf(ch.key))
        db.execSQL("UPDATE channels SET fav=? WHERE key=?", arrayOf<Any>(if (fav) 1 else 0, ch.key))
        ch.fav = fav
    }

    // ------------------------------------------------------------------ guide

    fun attachNow(list: List<Ch>, now: Long) {
        val ids = list.mapNotNull { it.epgId.takeIf { e -> e.isNotEmpty() } }.distinct()
        if (ids.isEmpty()) return
        val found = HashMap<String, ArrayList<Prog>>()
        for (chunk in ids.chunked(200)) {
            val q = chunk.joinToString(",") { "?" }
            readableDatabase.rawQuery(
                "SELECT epg_id,start,stop,title,descr FROM programmes WHERE epg_id IN ($q) AND gen=$epgGen " +
                    "AND stop > $now AND start < ${now + 8 * 3_600_000L} ORDER BY epg_id, start",
                chunk.toTypedArray()
            ).use {
                while (it.moveToNext()) {
                    val l = found.getOrPut(it.getString(0)) { ArrayList(2) }
                    if (l.size < 2) l.add(Prog(it.getLong(1), it.getLong(2), it.getString(3), it.getString(4)))
                }
            }
        }
        for (c in list) {
            val l = found[c.epgId] ?: continue
            val first = l[0]
            if (first.start <= now) { c.now = first; c.next = l.getOrNull(1) } else { c.now = null; c.next = first }
        }
    }

    fun schedule(epgId: String, from: Long, limit: Int): List<Prog> {
        if (epgId.isEmpty()) return emptyList()
        val out = ArrayList<Prog>()
        readableDatabase.rawQuery(
            "SELECT start,stop,title,descr FROM programmes WHERE epg_id=? AND gen=$epgGen AND stop > $from ORDER BY start LIMIT $limit",
            arrayOf(epgId)
        ).use { while (it.moveToNext()) out.add(Prog(it.getLong(0), it.getLong(1), it.getString(2), it.getString(3))) }
        return out
    }

    fun guideChannels(): Int =
        readableDatabase.rawQuery("SELECT COUNT(DISTINCT epg_id) FROM programmes WHERE gen=$epgGen", null).use { it.moveToFirst(); it.getInt(0) }

    /** Guide IDs the playlist asks for. */
    fun wantedEpgIds(): HashSet<String> {
        val out = HashSet<String>()
        readableDatabase.rawQuery("SELECT DISTINCT epg_id FROM channels WHERE gen=$chGen AND epg_id != ''", null).use {
            while (it.moveToNext()) out.add(it.getString(0))
        }
        return out
    }

    /** Channels with no guide ID, by simplified name, so the guide can be matched to them by name. */
    fun unnamedForGuide(norm: (String) -> String): HashMap<String, ArrayList<Long>> {
        val out = HashMap<String, ArrayList<Long>>()
        readableDatabase.rawQuery("SELECT id,name FROM channels WHERE gen=$chGen AND epg_id = ''", null).use {
            while (it.moveToNext()) {
                val n = norm(it.getString(1))
                if (n.isNotEmpty()) out.getOrPut(n) { ArrayList(1) }.add(it.getLong(0))
            }
        }
        return out
    }

    fun assignEpgIds(pairs: List<Pair<Long, String>>) {
        if (pairs.isEmpty()) return
        val db = writableDatabase
        val st = db.compileStatement("UPDATE channels SET epg_id=? WHERE id=?")
        for (part in pairs.chunked(500)) {
            db.beginTransactionNonExclusive()
            try {
                for ((id, epg) in part) { st.bindString(1, epg); st.bindLong(2, id); st.executeUpdateDelete() }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        st.close()
    }

    // ------------------------------------------------------------------ movies and series

    inner class VodWriter(private val kind: Int) {
        private val gen = vodGen[kind] + 1
        private val b = Batch(writableDatabase, "INSERT INTO vod(gen,kind,sid,num,name,cat,icon,ext,rating,year) VALUES(?,?,?,?,?,?,?,?,?,?)")
        val count get() = b.total

        fun add(sid: Int, num: Int, name: String, cat: String, icon: String, ext: String, rating: String, year: String) {
            b.add { s ->
                s.bindLong(1, gen); s.bindLong(2, kind.toLong()); s.bindLong(3, sid.toLong()); s.bindLong(4, num.toLong())
                s.bindString(5, name); s.bindString(6, cat); s.bindString(7, icon); s.bindString(8, ext); s.bindString(9, rating); s.bindString(10, year)
            }
        }

        fun commit() {
            b.close()
            writableDatabase.execSQL("INSERT OR REPLACE INTO meta(k,v) VALUES('vod_gen_$kind',$gen)")
            vodGen[kind] = gen
            writableDatabase.execSQL("DELETE FROM vod WHERE kind=$kind AND gen != $gen")
        }

        fun abort() {
            b.abort()
            writableDatabase.execSQL("DELETE FROM vod WHERE kind=$kind AND gen = $gen")
        }
    }

    fun saveVcats(kind: Int, list: List<Pair<String, String>>, defaultEnabled: Boolean) {
        val db = writableDatabase
        val old = HashMap<String, Boolean>()
        db.rawQuery("SELECT id, enabled FROM vcats WHERE kind=$kind", null).use { while (it.moveToNext()) old[it.getString(0)] = it.getInt(1) != 0 }
        db.beginTransactionNonExclusive()
        try {
            db.execSQL("DELETE FROM vcats WHERE kind=$kind")
            val st = db.compileStatement("INSERT OR REPLACE INTO vcats(kind,id,name,pos,enabled) VALUES($kind,?,?,?,?)")
            list.forEachIndexed { i, (id, name) ->
                st.bindString(1, id); st.bindString(2, name); st.bindLong(3, i.toLong())
                st.bindLong(4, if (old[id] ?: defaultEnabled) 1 else 0)
                st.executeInsert()
            }
            st.close()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setVcatsEnabled(kind: Int, ids: Set<String>) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            db.execSQL("UPDATE vcats SET enabled=0 WHERE kind=$kind")
            val st = db.compileStatement("UPDATE vcats SET enabled=1 WHERE kind=$kind AND id=?")
            for (id in ids) { st.bindString(1, id); st.executeUpdateDelete() }
            st.close()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun vcats(kind: Int, enabledOnly: Boolean): List<Cat> {
        val out = ArrayList<Cat>()
        val where = if (enabledOnly) "AND enabled=1" else ""
        readableDatabase.rawQuery("SELECT id,name,enabled FROM vcats WHERE kind=$kind $where ORDER BY pos", null).use {
            while (it.moveToNext()) out.add(Cat(it.getString(0), it.getString(1), it.getInt(2) != 0))
        }
        return out
    }

    private fun vodWhere(kind: Int, f: Filter, args: ArrayList<String>): String {
        val base = "kind=$kind AND gen=${vodGen[kind]}"
        return when (f) {
            is Filter.InCat -> { args.add(f.id); "$base AND cat=?" }
            is Filter.Search -> base + likeAll(f.q, args)
            else -> base
        }
    }

    fun vodCount(kind: Int, f: Filter): Int {
        val a = ArrayList<String>()
        return readableDatabase.rawQuery("SELECT COUNT(*) FROM vod WHERE ${vodWhere(kind, f, a)}", a.toTypedArray()).use { it.moveToFirst(); it.getInt(0) }
    }

    /** How many titles each section holds, in one query. */
    fun vodCounts(kind: Int): Map<String, Int> {
        val out = HashMap<String, Int>()
        readableDatabase.rawQuery("SELECT cat, COUNT(*) FROM vod WHERE kind=$kind AND gen=${vodGen[kind]} GROUP BY cat", null).use {
            while (it.moveToNext()) out[it.getString(0)] = it.getInt(1)
        }
        return out
    }

    fun vodPage(kind: Int, f: Filter, offset: Int, limit: Int): List<Vod> {
        val a = ArrayList<String>()
        val out = ArrayList<Vod>(limit)
        readableDatabase.rawQuery(
            "SELECT id,kind,sid,name,cat,icon,ext,rating,year FROM vod WHERE ${vodWhere(kind, f, a)} ORDER BY num, id LIMIT $limit OFFSET $offset", a.toTypedArray()
        ).use {
            while (it.moveToNext()) out.add(Vod(it.getLong(0), it.getInt(1), it.getInt(2), it.getString(3), it.getString(4), it.getString(5), it.getString(6), it.getString(7), it.getString(8)))
        }
        return out
    }

    // ------------------------------------------------------------------ resume points

    fun saveResume(key: String, title: String, icon: String, pos: Long, dur: Long, sid: Int = 0) {
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO resume(key,title,icon,pos,dur,updated,sid) VALUES(?,?,?,?,?,?,?)",
            arrayOf<Any>(key, title, icon, pos, dur, System.currentTimeMillis(), sid)
        )
    }

    fun clearResume(key: String) = writableDatabase.execSQL("DELETE FROM resume WHERE key=?", arrayOf(key))

    /** Unfinished films or episodes, most recent first. [prefix] is "movie/" or "series/". */
    fun resumes(prefix: String, limit: Int): List<Resume> {
        val out = ArrayList<Resume>()
        readableDatabase.rawQuery(
            "SELECT key,title,icon,pos,dur,sid FROM resume WHERE key LIKE ? ORDER BY updated DESC LIMIT $limit", arrayOf("$prefix%")
        ).use { while (it.moveToNext()) out.add(Resume(it.getString(0), it.getString(1), it.getString(2), it.getLong(3), it.getLong(4), it.getInt(5))) }
        return out
    }
}
