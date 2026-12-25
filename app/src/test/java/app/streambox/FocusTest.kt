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

/** Drives the remote the way Android does (find the next view in a direction, give it focus) and watches where the highlight goes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land")
class FocusTest {
    private fun idle(ms: Long = 30) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)
    private fun settle(n: Int = 20) { repeat(n) { Thread.sleep(30); idle() } }

    @Test fun remoteNeverGetsStuck() {
        val app = ApplicationProvider.getApplicationContext<App>()
        val sb = StringBuilder("#EXTM3U\n")
        for (i in 1..900) sb.append("#EXTINF:-1 tvg-id=\"id$i\" group-title=\"${if (i % 3 == 0) "Movies" else "General"}\",${if (i % 3 == 0) "Movie Ch ${i / 3}" else "Plain $i"}\nhttp://127.0.0.1:9/$i.ts\n")
        Sync.m3u(sb.toString().reader().buffered(), app.db) {}
        val f = java.text.SimpleDateFormat("yyyyMMddHHmmss Z"); val now = System.currentTimeMillis(); val slot = now - now % 1_800_000
        val xml = StringBuilder("<tv>")
        for (i in 1..900) { if (i % 7 == 0) continue; var t = slot - (i % 4) * 600_000L; var k = 0
            while (t < slot + 5 * 3_600_000L) { val len = listOf(30, 60, 5, 120, 15, 60, 10)[(i + k) % 7] * 60_000L
                xml.append("<programme channel=\"ID$i\" start=\"${f.format(t)}\" stop=\"${f.format(t + len)}\"><title>Show $k of $i</title></programme>"); t += len; k++ } }
        xml.append("</tv>")
        Sync.guide(xml.toString().byteInputStream(), app.db, now, 6 * 3600000L, 48 * 3600000L) {}
        app.getSharedPreferences("streambox", 0).edit().putLong("ch_time", now).putLong("epg_time", now).putLong("upd_checked", now).commit()

        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); settle()
        val root = a.findViewById<View>(R.id.root)
        val list = a.findViewById<RecyclerView>(R.id.channels)
        fun lay() { root.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY)); root.layout(0, 0, 960, 540) }
        fun where(v: View?): String {
            if (v == null) return "NOTHING"
            var p: View? = v
            while (p != null) {
                if (p.id == R.id.rail) return "rail:" + ((v as? TextView)?.text ?: "")
                if (p.id == R.id.groups) return "chip:" + ((v as? TextView)?.text ?: "")
                if (p.parent === list) return "row:" + p.findViewById<TextView>(R.id.name).text + (if (v.id == R.id.chan) "/chan" else "/cell")
                p = p.parent as? View
            }
            return "other:" + v.javaClass.simpleName + "#" + (if (v.id != View.NO_ID) a.resources.getResourceEntryName(v.id) else "-")
        }
        /** One press of a direction key, done the way the system does it. Returns where the highlight is afterwards. */
        fun press(dir: Int, wait: Int = 2): String {
            val code = when (dir) { View.FOCUS_DOWN -> KeyEvent.KEYCODE_DPAD_DOWN; View.FOCUS_UP -> KeyEvent.KEYCODE_DPAD_UP; View.FOCUS_LEFT -> KeyEvent.KEYCODE_DPAD_LEFT; else -> KeyEvent.KEYCODE_DPAD_RIGHT }
            if (!a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))) {       // not handled by the app: the system's own search takes over
                val cur = root.findFocus()
                val next = if (cur == null) root.focusSearch(dir) else cur.focusSearch(dir)
                if (next != null && next !== cur) next.requestFocus(dir)
            }
            repeat(wait) { lay(); Thread.sleep(8); idle(40) }
            lay()
            return where(root.findFocus())
        }

        // open the Live TV guide, pick the Movies section, put the highlight on the first show
        a.findViewById<View>(R.id.navLive).performClick(); settle(); lay(); settle(5); lay()
        val chips = a.findViewById<RecyclerView>(R.id.groups)
        (0 until chips.childCount).map { chips.getChildAt(it) as TextView }.first { it.text == "Movies" }.performClick(); settle(); lay(); settle(5); lay()
        assertEquals(300, list.adapter!!.itemCount)
        list.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<ViewGroup>(R.id.track).getChildAt(0).requestFocus(); lay()
        assertEquals("row:Movie Ch 1/cell", where(root.findFocus()))

        // hold Down through the whole section
        val trail = ArrayList<String>(); var stuck = 0; var worst = 0; var last = ""
        for (i in 1..320) {
            val w = press(View.FOCUS_DOWN, if (i % 5 == 0) 2 else 1)
            if (w == last) { stuck++; worst = maxOf(worst, stuck) } else stuck = 0
            last = w
            if (trail.size < 400) trail.add(w)
            if (i == 150) { ShadowLooper.idleMainLooper(61, TimeUnit.SECONDS); settle(5); lay() }      // the once-a-minute refresh lands mid-scroll
        }
        val left = trail.filter { !it.startsWith("row:") }
        println("DOWN x320: ended on $last; longest run without moving: $worst; presses that left the list: ${left.size} ${left.take(6)}")
        println("sample: " + trail.take(12) + " ... " + trail.subList(140, 156))
        assertTrue("highlight left the channel list: ${left.take(8)}", left.isEmpty())
        assertEquals("row:Movie Ch 300", last.substringBefore('/'))

        // and back up, moving sideways now and then
        last = ""; stuck = 0; worst = 0; val up = ArrayList<String>()
        for (i in 1..120) {
            val w = if (i % 9 == 0) press(View.FOCUS_RIGHT) else press(View.FOCUS_UP)
            if (w == last) { stuck++; worst = maxOf(worst, stuck) } else stuck = 0
            last = w; up.add(w)
        }
        val leftUp = up.filter { !it.startsWith("row:") }
        println("UP trail: " + up.take(40))
        println("UP x120 with sideways moves: ended on $last; longest run without moving: $worst; left the list: ${leftUp.size} ${leftUp.take(6)}")
        assertTrue("highlight left the channel list going up: ${leftUp.take(8)}", leftUp.isEmpty())
        assertEquals("row:Movie Ch 193", last.substringBefore('/'))               // 300, minus 107 rows up (13 of the 120 presses went sideways)

        // the column is kept: go right twice, then down ten rows, and the highlighted shows all cover the same moment
        list.scrollToPosition(0); lay(); settle(5); lay()
        list.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<ViewGroup>(R.id.track).getChildAt(0).requestFocus(); lay()
        press(View.FOCUS_RIGHT); press(View.FOCUS_RIGHT)
        val col = (root.findFocus()!!.tag as LongArray)[0]
        repeat(10) {
            press(View.FOCUS_DOWN)
            val t = root.findFocus()!!.tag as? LongArray
            assertTrue("row ${where(root.findFocus())} lost the column", t != null && col >= t[0] && col < t[1])
        }
        // channel-name column: stays in that column all the way
        press(View.FOCUS_LEFT); press(View.FOCUS_LEFT); press(View.FOCUS_LEFT); press(View.FOCUS_LEFT)
        var w = where(root.findFocus()); if (!w.endsWith("/chan")) { press(View.FOCUS_RIGHT); w = where(root.findFocus()) }
        assertTrue(w, w.endsWith("/chan"))
        repeat(15) { assertTrue(press(View.FOCUS_DOWN).endsWith("/chan")) }
        // Up from the first channel reaches the section buttons, Down comes back
        list.scrollToPosition(0); lay(); settle(5); lay()
        list.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<ViewGroup>(R.id.track).getChildAt(0).requestFocus(); lay()
        assertTrue(press(View.FOCUS_UP).startsWith("chip:"))
        assertTrue(press(View.FOCUS_DOWN).startsWith("row:"))

        // ---------------- Home rows: down through every row, then along one row to its end and back
        a.findViewById<View>(R.id.navHome).performClick(); settle(); lay(); settle(5); lay()
        val rowsRv = a.findViewById<RecyclerView>(R.id.rows)
        fun rowOf(v: View?): String {
            var p: View? = v
            while (p != null) { if (p.parent === rowsRv) return p.findViewById<TextView>(R.id.rowTitle).text.toString(); p = p.parent as? View }
            return "OUT:" + where(v)
        }
        val firstList = rowsRv.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<RecyclerView>(R.id.rowList)
        firstList.getChildAt(0).requestFocus(); lay()
        val seen = ArrayList<String>(); seen.add(rowOf(root.findFocus()))
        repeat(rowsRv.adapter!!.itemCount + 3) { press(View.FOCUS_DOWN); seen.add(rowOf(root.findFocus())) }
        println("HOME rows visited going down: " + seen.distinct())
        assertEquals(rowsRv.adapter!!.itemCount, seen.distinct().size)
        assertTrue(seen.none { it.startsWith("OUT:") })
        repeat(8) { press(View.FOCUS_UP) }                                        // more presses than rows: stops on the top row
        assertEquals(seen.first(), rowOf(root.findFocus()))
        press(View.FOCUS_DOWN)
        val rowName = rowOf(root.findFocus())
        var moved = 0; var prevCard: View? = null
        repeat(140) { press(View.FOCUS_RIGHT, 1); val fnow = root.findFocus(); assertEquals(rowName, rowOf(fnow)); if (fnow !== prevCard) moved++; prevCard = fnow }
        println("ROW '$rowName': 140 presses right, highlight moved $moved times and never left the row")
        assertTrue(moved > 100)
        repeat(160) { press(View.FOCUS_LEFT, 1) }
        assertTrue("left edge leads to the menu: ${where(root.findFocus())}", where(root.findFocus()).startsWith("rail:"))
    }
}
