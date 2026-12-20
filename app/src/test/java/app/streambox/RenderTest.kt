package app.streambox

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.KeyEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit

/** Draws the real screens to PNG files (only when /tmp/RENDER exists), to eyeball the layout without a device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RenderTest {
    private fun settle(n: Int = 20) { repeat(n) { Thread.sleep(40); ShadowLooper.idleMainLooper(30, TimeUnit.MILLISECONDS) } }

    @Test fun screens() {
        if (!File("/tmp/RENDER").exists()) return
        val app = ApplicationProvider.getApplicationContext<App>()
        val db = app.db
        val names = listOf("Local 5 News", "Food & Home", "Classic Comedy", "Sports One", "Movie Central", "Kids Zone", "World News 24", "Nature HD", "Retro TV", "Crime & Mystery", "Music Hits", "Local 13")
        val sb = StringBuilder("#EXTM3U\n")
        for (i in 1..60) sb.append("#EXTINF:-1 tvg-id=\"id$i\" group-title=\"${listOf("News", "Sports", "Entertainment")[i % 3]}\",${names[(i - 1) % names.size]}${if (i > 12) " ${i / 12 + 1}" else ""}\nhttp://127.0.0.1:9/$i.ts\n")
        Sync.m3u(sb.toString().reader().buffered(), db) {}
        val f = java.text.SimpleDateFormat("yyyyMMddHHmmss Z")
        val now = System.currentTimeMillis(); val slot = now - now % 1_800_000
        val shows = listOf("Evening News", "Bake It Better", "The Neighbors", "Game Night Live", "Mystery at Maple Lane", "Cartoon Hour", "World Report", "Wild Coasts", "Good Old Days", "Cold Trail")
        val xml = StringBuilder("<tv>")
        for (i in 1..40) { var t = slot - (i % 3) * 600_000L; var k = 0
            while (t < slot + 5 * 3_600_000L) { val len = listOf(30, 60, 30, 120, 30, 60)[(i + k) % 6] * 60_000L
                xml.append("<programme channel=\"ID$i\" start=\"${f.format(t)}\" stop=\"${f.format(t + len)}\"><title>${shows[(i * 3 + k) % shows.size]}</title><desc>A short description of this programme so the header has something to show while you browse the guide.</desc></programme>"); t += len; k++ } }
        xml.append("</tv>")
        Sync.guide(xml.toString().byteInputStream(), db, now, 6 * 3600000L, 48 * 3600000L) {}
        for (kind in 1..2) {
            db.saveVcats(kind, listOf("1" to "Action", "2" to "Comedy", "3" to "Family"), true)
            val w = db.VodWriter(kind)
            for (i in 1..90) w.add(i, i, (if (kind == 1) "Film title " else "Series title ") + i, "${i % 3 + 1}", "", "mp4", if (i % 2 == 0) "7.2" else "", "20${10 + i % 15}")
            w.commit()
        }
        db.saveResume("movie/2.mp4", "Film title 2", "", 1_234_000, 5_400_000)
        app.getSharedPreferences("streambox", 0).edit().putString("x_hosts", "http://127.0.0.1:9").putString("x_user", "u").putString("x_pass", "p")
            .putLong("vod_time_1", now).putLong("vod_time_2", now).putLong("ch_time", now).putLong("epg_time", now).commit()

        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); settle()
        val root = a.findViewById<View>(R.id.root)
        fun shot(name: String) {
            repeat(3) { root.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)); root.layout(0, 0, 1920, 1080); settle(6) }
            val b = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(b))
            File("/tmp/shot_$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        fun key(c: Int) { a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, c)); settle(8) }
        shot("1_home_first")
        a.findViewById<View>(R.id.navLive).performClick(); settle(); shot("2_guide_idle")
        // tune a channel from the guide, come back: live picture in the corner, focus on a show
        val list = a.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.channels)
        (list.findViewHolderForAdapterPosition(2)!!.itemView.findViewById<android.view.ViewGroup>(R.id.track).getChildAt(0)).performClick(); settle()
        key(KeyEvent.KEYCODE_DPAD_CENTER); settle()
        list.findViewHolderForAdapterPosition(3)?.itemView?.findViewById<android.view.ViewGroup>(R.id.track)?.getChildAt(1)?.requestFocus(); settle(4)
        shot("3_guide_playing")
        a.findViewById<View>(R.id.navHome).performClick(); settle(); shot("4_home")
        a.findViewById<View>(R.id.navMovies).performClick(); settle(); shot("5_movies")
        a.findViewById<View>(R.id.navSearch).performClick(); settle()
        a.findViewById<android.widget.EditText>(R.id.search).setText("news"); settle(); settle(); shot("6_search")
    }
}
