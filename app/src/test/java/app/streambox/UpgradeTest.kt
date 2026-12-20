package app.streambox

import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A database left behind by version 3.2 must open in this version with nothing lost and channels sorted into sections. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpgradeTest {
    @Test fun oldDatabaseIsSortedOnce() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val f = ctx.getDatabasePath("streambox.db"); f.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(f, null).apply {
            // exactly what 3.2 created (schema version 3)
            execSQL("CREATE TABLE categories(id TEXT PRIMARY KEY, name TEXT NOT NULL, pos INTEGER NOT NULL, enabled INTEGER NOT NULL DEFAULT 1)")
            execSQL("CREATE TABLE channels(id INTEGER PRIMARY KEY, gen INTEGER NOT NULL, num INTEGER NOT NULL, name TEXT NOT NULL, key TEXT NOT NULL, url TEXT NOT NULL, stream_id INTEGER NOT NULL, cat TEXT NOT NULL, logo TEXT NOT NULL, epg_id TEXT NOT NULL, archive INTEGER NOT NULL, fav INTEGER NOT NULL DEFAULT 0, ua TEXT, ref TEXT)")
            execSQL("CREATE INDEX ch_cat_num ON channels(cat, num)"); execSQL("CREATE INDEX ch_num ON channels(num)"); execSQL("CREATE INDEX ch_key ON channels(key)")
            execSQL("CREATE TABLE programmes(epg_id TEXT NOT NULL, start INTEGER NOT NULL, stop INTEGER NOT NULL, title TEXT NOT NULL, descr TEXT NOT NULL, gen INTEGER NOT NULL)")
            execSQL("CREATE INDEX pr_ch_start ON programmes(epg_id, start)")
            execSQL("CREATE TABLE favs(key TEXT PRIMARY KEY)"); execSQL("CREATE TABLE meta(k TEXT PRIMARY KEY, v INTEGER NOT NULL)")
            execSQL("CREATE TABLE vcats(kind INTEGER NOT NULL, id TEXT NOT NULL, name TEXT NOT NULL, pos INTEGER NOT NULL, enabled INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(kind, id))")
            execSQL("CREATE TABLE vod(id INTEGER PRIMARY KEY, gen INTEGER NOT NULL, kind INTEGER NOT NULL, sid INTEGER NOT NULL, num INTEGER NOT NULL, name TEXT NOT NULL, cat TEXT NOT NULL, icon TEXT NOT NULL, ext TEXT NOT NULL, rating TEXT NOT NULL, year TEXT NOT NULL)")
            execSQL("CREATE INDEX vod_cat_num ON vod(kind, cat, num)"); execSQL("CREATE INDEX vod_num ON vod(kind, num)")
            execSQL("CREATE TABLE resume(key TEXT PRIMARY KEY, title TEXT NOT NULL, icon TEXT NOT NULL, pos INTEGER NOT NULL, dur INTEGER NOT NULL, updated INTEGER NOT NULL)")
            execSQL("CREATE TABLE recents(key TEXT PRIMARY KEY, at INTEGER NOT NULL)")
            execSQL("INSERT INTO meta VALUES('ch_gen', 5)")
            execSQL("INSERT INTO categories VALUES('12','US | SPORTS PPV',0,1)"); execSQL("INSERT INTO categories VALUES('30','USA General',1,1)")
            for ((i, n) in listOf("ESPN", "CNN HD", "Event 03", "HBO Family", "TLC", "PBS Kids", "FOX 13 Seattle").withIndex())
                execSQL("INSERT INTO channels(gen,num,name,key,url,stream_id,cat,logo,epg_id,archive,fav) VALUES(5,${i + 1},'$n','x:${i + 1}','',${i + 1},'${if (i == 2) 12 else 30}','','',0,${if (i == 1) 1 else 0})")
            execSQL("INSERT INTO favs VALUES('x:2')"); execSQL("INSERT INTO resume VALUES('movie/9.mkv','A film','',1000,5000,1)"); execSQL("INSERT INTO recents VALUES('x:4', 7)")
            version = 3
            close()
        }
        var db = Db(ctx)
        assertEquals(7, db.count(Filter.All))
        assertEquals(listOf("Sports", "News", "Sports", "Movies", "Entertainment", "Kids", "Local"), db.page(Filter.All, 0, 10, 0).map { it.simple })
        assertEquals(2, db.count(Filter.Simple("Sports"))); assertEquals(1, db.count(Filter.Simple("Local")))
        assertEquals(1, db.count(Filter.Fav)); assertEquals(1, db.count(Filter.Recent)); assertEquals(1, db.resumes("movie/", 5).size)
        assertEquals(0, db.resumes("movie/", 5)[0].sid)                      // old resume points gain the new field
        db.saveResume("series/5.mp4", "S · S1 E1", "", 9000, 90000, sid = 44); assertEquals(44, db.resumes("series/", 5)[0].sid)
        db.close()
        // a database from 3.4 (schema 5, before Local was narrowed to Seattle) is sorted again on first open
        SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READWRITE).apply { execSQL("UPDATE channels SET simple='Entertainment' WHERE name LIKE 'FOX 13%'"); version = 6; close() }
        db = Db(ctx)
        assertEquals(1, db.count(Filter.Simple("Local"))); assertEquals(7, db.count(Filter.All))
        db.close()
    }
}
