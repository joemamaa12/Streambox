package app.streambox

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement

class Prog(val start: Long, val stop: Long, val title: String, val desc: String)

class Cat(val id: String, val name: String, var enabled: Boolean)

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
) {
    var now: Prog? = null
    var next: Prog? = null
}

/** Which slice of the channel table a list is showing. */
sealed class Filter {
    object All : Filter()
    object Fav : Filter()
    class InCat(val id: String) : Filter()
    class Search(val q: String) : Filter()
}

/**
 * Everything lives on flash, nothing in RAM: channels, sections and the guide.
 * Lists read it one page at a time. A re-sync writes a new "generation" next to the old
 * rows and swaps when it finishes, so a failed download never wipes what you had.
 */
class Db(ctx: Context) : SQLiteOpenHelper(ctx, "streambox.db", null, 1) {

    @Volatile private var chGen = 0L
    @Volatile private var epgGen = 0L

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()   // lists keep reading while a sync writes
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE categories(id TEXT PRIMARY KEY, name TEXT NOT NULL, pos INTEGER NOT NULL, enabled INTEGER NOT NULL DEFAULT 1)")
        db.execSQL(
            "CREATE TABLE channels(id INTEGER PRIMARY KEY, gen INTEGER NOT NULL, num INTEGER NOT NULL, name TEXT NOT NULL, " +
                "key TEXT NOT NULL, url TEXT NOT NULL, stream_id INTEGER NOT NULL, cat TEXT NOT NULL, logo TEXT NOT NULL, " +
                "epg_id TEXT NOT NULL, archive INTEGER NOT NULL, fav INTEGER NOT NULL DEFAULT 0, ua TEXT, ref TEXT)"
        )
        db.execSQL("CREATE INDEX ch_cat_num ON channels(cat, num)")
        db.execSQL("CREATE INDEX ch_num ON channels(num)")
        db.execSQL("CREATE INDEX ch_key ON channels(key)")
        db.execSQL("CREATE TABLE programmes(epg_id TEXT NOT NULL, start INTEGER NOT NULL, stop INTEGER NOT NULL, title TEXT NOT NULL, descr TEXT NOT NULL, gen INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX pr_ch_start ON programmes(epg_id, start)")
        db.execSQL("CREATE TABLE favs(key TEXT PRIMARY KEY)")
        db.execSQL("CREATE TABLE meta(k TEXT PRIMARY KEY, v INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}

    override fun onOpen(db: SQLiteDatabase) {
        chGen = meta(db, "ch_gen")
        epgGen = meta(db, "epg_gen")
        // Leftovers from a sync that was killed half way.
        db.execSQL("DELETE FROM channels WHERE gen != $chGen")
        db.execSQL("DELETE FROM programmes WHERE gen != $epgGen")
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
            "INSERT INTO channels(gen,num,name,key,url,stream_id,cat,logo,epg_id,archive,ua,ref) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)"
        )
        val count get() = b.total

        fun add(num: Int, name: String, key: String, url: String, streamId: Int, cat: String, logo: String, epgId: String, archive: Int, ua: String?, ref: String?) {
            b.add { s ->
                s.bindLong(1, gen); s.bindLong(2, num.toLong()); s.bindString(3, name); s.bindString(4, key)
                s.bindString(5, url); s.bindLong(6, streamId.toLong()); s.bindString(7, cat); s.bindString(8, logo)
                s.bindString(9, epgId); s.bindLong(10, archive.toLong())
                if (ua != null) s.bindString(11, ua)
                if (ref != null) s.bindString(12, ref)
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

    private val cols = "id,num,name,key,url,stream_id,cat,logo,epg_id,archive,fav,ua,ref"

    private fun row(c: Cursor) = Ch(
        c.getLong(0), c.getInt(1), c.getString(2), c.getString(3), c.getString(4), c.getInt(5), c.getString(6),
        c.getString(7), c.getString(8), c.getInt(9), c.getInt(10) != 0,
        if (c.isNull(11)) null else c.getString(11), if (c.isNull(12)) null else c.getString(12),
    )

    private fun where(f: Filter, args: ArrayList<String>): String = when (f) {
        is Filter.All -> "gen=$chGen"
        is Filter.Fav -> "gen=$chGen AND fav=1"
        is Filter.InCat -> { args.add(f.id); "gen=$chGen AND cat=?" }
        is Filter.Search -> {
            args.add("%" + f.q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%")
            "gen=$chGen AND name LIKE ? ESCAPE '\\'"
        }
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
        readableDatabase.rawQuery(
            "SELECT $cols FROM channels WHERE ${where(f, a)} ORDER BY num, id LIMIT $limit OFFSET $offset", a.toTypedArray()
        ).use { while (it.moveToNext()) out.add(row(it)) }
        attachNow(out, now)
        return out
    }

    /** Where [ch] sits in the list for [f], or -1 when it is not part of it. */
    fun position(f: Filter, ch: Ch): Int {
        val inList = when (f) {
            is Filter.All -> true
            is Filter.Fav -> ch.fav
            is Filter.InCat -> ch.cat == f.id
            is Filter.Search -> ch.name.contains(f.q, ignoreCase = true)
        }
        if (!inList) return -1
        val a = ArrayList<String>()
        val w = where(f, a)
        return readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM channels WHERE $w AND (num < ${ch.num} OR (num = ${ch.num} AND id < ${ch.id}))", a.toTypedArray()
        ).use { it.moveToFirst(); it.getInt(0) }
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
}
