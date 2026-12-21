package app.streambox

import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** Up/Down while watching must stay inside the section the channel was picked from. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land")
class ZapTest {
    private fun settle(n: Int = 25) { repeat(n) { Thread.sleep(40); ShadowLooper.idleMainLooper(30, TimeUnit.MILLISECONDS) } }

    @Test fun zappingStaysInTheSection() {
        val app = ApplicationProvider.getApplicationContext<App>()
        val sb = StringBuilder("#EXTM3U\n")
        // every third channel is a movie channel: Movie A = ch 3, Movie B = ch 6, ...
        for (i in 1..60) sb.append("#EXTINF:-1 group-title=\"${if (i % 3 == 0) "Movies" else "General"}\",${if (i % 3 == 0) "Movie Ch ${i / 3}" else "Plain $i"}\nhttp://127.0.0.1:9/$i.ts\n")
        Sync.m3u(sb.toString().reader().buffered(), app.db) {}
        app.getSharedPreferences("streambox", 0).edit().putLong("ch_time", System.currentTimeMillis()).putLong("epg_time", System.currentTimeMillis()).putLong("upd_checked", System.currentTimeMillis()).commit()
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); settle()
        val list = a.findViewById<RecyclerView>(R.id.channels); val chips = a.findViewById<RecyclerView>(R.id.groups)
        val rows = a.findViewById<RecyclerView>(R.id.rows)
        val name = a.findViewById<TextView>(R.id.bannerName)
        fun lay(v: View, w: Int = 780, h: Int = 360) { repeat(2) { v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)); v.layout(0, 0, w, h); settle(6) } }
        fun key(c: Int) { a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, c)); settle() }
        fun playing() = name.text.toString().substringAfter("   ")

        // --- from the Live TV guide with the Movies button selected
        a.findViewById<View>(R.id.navLive).performClick(); settle(); lay(list); lay(chips, 780, 40)
        (0 until chips.childCount).map { chips.getChildAt(it) as TextView }.first { it.text == "Movies" }.performClick(); settle(); lay(list)
        assertEquals(20, list.adapter!!.itemCount)
        (list.findViewHolderForAdapterPosition(4)!!.itemView.findViewById<ViewGroup>(R.id.track).getChildAt(0)).performClick(); settle()
        assertEquals("Movie Ch 5", playing())
        key(KeyEvent.KEYCODE_DPAD_UP); assertEquals("Movie Ch 6", playing())
        key(KeyEvent.KEYCODE_DPAD_DOWN); assertEquals("Movie Ch 5", playing())
        key(KeyEvent.KEYCODE_DPAD_DOWN); assertEquals("Movie Ch 4", playing())
        key(KeyEvent.KEYCODE_DPAD_UP); key(KeyEvent.KEYCODE_DPAD_UP); key(KeyEvent.KEYCODE_DPAD_UP); assertEquals("Movie Ch 7", playing())
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS); settle(5)                 // lists are dropped after 20 s of watching
        key(KeyEvent.KEYCODE_DPAD_DOWN); assertEquals("Movie Ch 6", playing())

        // --- from the Home row "Live · Movies" while the guide itself is showing All: Up/Down must still stay in Movies
        key(KeyEvent.KEYCODE_DPAD_CENTER); lay(list); lay(chips, 780, 40)
        (0 until chips.childCount).map { chips.getChildAt(it) as TextView }.first { it.text == "All" }.performClick(); settle(); lay(list)
        assertEquals(60, list.adapter!!.itemCount)
        a.findViewById<View>(R.id.navHome).performClick(); settle()
        val titles = (0 until rows.adapter!!.itemCount).map { rows.scrollToPosition(it); lay(rows); rows.findViewHolderForAdapterPosition(it)!!.itemView.findViewById<TextView>(R.id.rowTitle).text.toString() }
        val r = titles.indexOf("Live  ·  Movies"); rows.scrollToPosition(r); lay(rows)
        val rowList = rows.findViewHolderForAdapterPosition(r)!!.itemView.findViewById<RecyclerView>(R.id.rowList)
        rowList.findViewHolderForAdapterPosition(2)!!.itemView.performClick(); settle()
        assertEquals("Movie Ch 3", playing())
        key(KeyEvent.KEYCODE_DPAD_UP); assertEquals("Movie Ch 4", playing())
        key(KeyEvent.KEYCODE_DPAD_DOWN); assertEquals("Movie Ch 3", playing())
        key(KeyEvent.KEYCODE_DPAD_DOWN); assertEquals("Movie Ch 2", playing())
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS); settle(5)
        key(KeyEvent.KEYCODE_DPAD_DOWN); assertEquals("Movie Ch 1", playing())
        key(KeyEvent.KEYCODE_DPAD_DOWN); assertEquals("Movie Ch 20", playing())       // wraps inside the section
        key(KeyEvent.KEYCODE_DPAD_UP); assertEquals("Movie Ch 1", playing())

        // --- opening and closing the guide on another section must not change what Up/Down steps through
        key(KeyEvent.KEYCODE_DPAD_CENTER); a.findViewById<View>(R.id.navLive).performClick(); settle(); lay(list)
        a.onBackPressedDispatcher.onBackPressed(); settle()                           // back to the picture, guide was on All
        key(KeyEvent.KEYCODE_DPAD_UP); assertEquals("Movie Ch 2", playing())

        // --- picking a channel from the guide's All list switches Up/Down to all channels
        key(KeyEvent.KEYCODE_DPAD_CENTER); lay(list)
        list.scrollToPosition(9); lay(list)
        (list.findViewHolderForAdapterPosition(9)!!.itemView.findViewById<ViewGroup>(R.id.track).getChildAt(0)).performClick(); settle()
        assertEquals("Plain 10", playing())
        key(KeyEvent.KEYCODE_DPAD_UP); assertEquals("Plain 11", playing())
        key(KeyEvent.KEYCODE_DPAD_DOWN); key(KeyEvent.KEYCODE_DPAD_DOWN); assertEquals("Movie Ch 3", playing())   // channel 9

        // --- a restart resumes the channel AND the list it came from
        key(KeyEvent.KEYCODE_DPAD_CENTER); a.findViewById<View>(R.id.navHome).performClick(); settle()
        rows.scrollToPosition(r); lay(rows)
        rows.findViewHolderForAdapterPosition(r)!!.itemView.findViewById<RecyclerView>(R.id.rowList).findViewHolderForAdapterPosition(0)!!.itemView.performClick(); settle()
        val b = Robolectric.buildActivity(MainActivity::class.java).setup().get(); settle()
        val bn = b.findViewById<TextView>(R.id.bannerName)
        assertTrue(bn.text.endsWith("Movie Ch 1"))
        b.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)); settle()
        assertTrue(bn.text.endsWith("Movie Ch 2"))
    }
}
