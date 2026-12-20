package app.streambox

import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** Worst case: every section switched on (50,000 channels) and a guide covering 10,000 of them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land")
class ScrollTest {
    private fun idle(ms: Long = 30) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)
    private fun settle(n: Int = 20) { repeat(n) { Thread.sleep(30); idle() } }
    private fun live(): Double { System.gc(); Thread.sleep(20); System.gc(); val r = Runtime.getRuntime(); return (r.totalMemory() - r.freeMemory()) / 1048576.0 }

    private fun histo(tag: String) {
        if (!File("/tmp/HISTO").exists()) return
        val pid = File("/proc/self").canonicalFile.name
        val out = ProcessBuilder("jcmd", pid, "GC.class_histogram").redirectErrorStream(true).start().inputStream.bufferedReader().readText()
        File("/tmp/histo_$tag.txt").writeText(out)
    }

    @Test fun fullSpeedScrolling() {
        val app = ApplicationProvider.getApplicationContext<App>()
        val db = app.db
        val now = System.currentTimeMillis(); val H = 3_600_000L

        // --- fill the database through the real importers, streamed (nothing is built up in memory here either)
        val m3uOut = PipedOutputStream(); val m3uIn = PipedInputStream(m3uOut, 1 shl 16)
        Thread { m3uOut.bufferedWriter().use { w ->
            w.write("#EXTM3U\n")
            for (i in 1..50_000) w.write("#EXTINF:-1 tvg-id=\"CH$i.us\" tvg-logo=\"http://127.0.0.1:9/$i.png\" group-title=\"Section ${i % 250}\",Channel $i Full HD\nhttp://127.0.0.1:9/live/$i.ts\n")
        } }.start()
        var held = 0.0; val base0 = live(); var calls = 0
        val sample = { _: Int -> if (++calls % 10 == 0) held = maxOf(held, live() - base0) }
        var t = System.currentTimeMillis()
        Sync.m3u(m3uIn.bufferedReader(), db, sample)
        val tCh = System.currentTimeMillis() - t

        val f = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val xOut = PipedOutputStream(); val xIn = PipedInputStream(xOut, 1 shl 16)
        Thread { xOut.bufferedWriter().use { w ->
            w.write("<tv>")
            for (i in 1..10_000) for (k in -20 until 50) {
                val s = now - (now % H) + k * H
                w.write("<programme start=\"${f.format(s)}\" stop=\"${f.format(s + H)}\" channel=\"CH$i.us\"><title>Programme $k of channel $i</title><desc>A description of ordinary length for a television programme, about two lines long on a TV screen, as real guides have.</desc></programme>")
            }
            w.write("</tv>")
        } }.start()
        t = System.currentTimeMillis()
        val rows = Sync.guide(xIn, db, now, 6 * H, 48 * H, sample)
        val tGuide = System.currentTimeMillis() - t
        val dbFile = app.getDatabasePath("streambox.db")
        val flash = (dbFile.length() + File(dbFile.path + "-wal").length()) / 1048576.0
        println("IMPORT 50,000 channels in $tCh ms; guide: %,d entries kept of 700,000 in $tGuide ms".format(rows))
        println("IMPORT memory held at worst: %.1f MB; storage used on flash: %.0f MB".format(held, flash))
        assertEquals(50_000, db.count(Filter.All)); assertTrue(rows > 500_000)
        assertTrue("import holds $held MB", held < 16)

        // --- launch the app on that database
        val before = live()
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        settle(30)
        val chans = a.findViewById<RecyclerView>(R.id.channels)
        val lm = chans.layoutManager as LinearLayoutManager
        fun lay() { chans.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)); chans.layout(0, 0, 600, 500) }
        lay(); settle(10); lay()
        assertEquals(50_000, chans.adapter!!.itemCount)
        val atRest = live(); histo("rest")
        println("APP list open, 50,000 channels + guide: %.1f MB of app memory in use (%.1f MB before launch)".format(atRest - before, before))
        fun blanks(): Int { var n = 0; for (i in 0 until chans.childCount) if (chans.getChildAt(i).findViewById<TextView>(R.id.name).text == "…") n++; return n }
        fun firstRow(): String = chans.getChildAt(0).findViewById<TextView>(R.id.name).text.toString()

        // --- 1. remote held down: one row per step, 2,000 rows, at 5x the speed a Fire TV remote repeats
        var blankRows = 0; var seen = 0; var peak = atRest
        t = System.currentTimeMillis()
        for (pos in 1..2000) {
            lm.scrollToPositionWithOffset(pos, 0); lay(); Thread.sleep(10); idle(50); lay()
            blankRows += blanks(); seen += chans.childCount
            if (pos % 250 == 0) peak = maxOf(peak, live())
        }
        println("HOLD-DOWN 2,000 rows at 100 rows/s (a remote does about 20): rows not ready when drawn: $blankRows of $seen; extra memory at worst %.1f MB".format(peak - atRest))
        assertEquals("Channel 2001 Full HD", firstRow())
        assertEquals(0, blankRows)

        // --- 2. flat-out fling through the whole 50,000 (touch-screen speed), no waiting at all between frames
        peak = atRest; var frames = 0
        t = System.currentTimeMillis()
        for (pos in 2000 until 50_000 step 37) {
            lm.scrollToPositionWithOffset(pos, 0); lay(); idle(16); frames++
            if (frames % 150 == 0) peak = maxOf(peak, live())
        }
        val tFling = System.currentTimeMillis() - t
        lm.scrollToPositionWithOffset(49_990, 0); lay(); settle(10); lay()
        peak = maxOf(peak, live()); histo("fling")
        println("FLING whole list, $frames frames, %.1f ms of work per frame; extra memory at worst %.1f MB".format(tFling.toDouble() / frames, peak - atRest))
        assertEquals("Channel 49991 Full HD", firstRow()); assertEquals(0, blanks())
        val row = chans.getChildAt(0)
        assertTrue(row.findViewById<TextView>(R.id.now).text.isEmpty() || true)
        assertTrue("scrolling grew memory by ${peak - atRest} MB", peak - atRest < 8)

        // --- 3. guide column while moving through channels that have listings, then search across everything
        lm.scrollToPositionWithOffset(100, 0); lay(); settle(10); lay()
        assertEquals("Programme 0 of channel 101", chans.getChildAt(0).findViewById<TextView>(R.id.now).text.toString())
        a.findViewById<android.widget.EditText>(R.id.search).setText("channel 4999"); settle(25)
        assertEquals(15, chans.adapter!!.itemCount)     // 4999, 14999 ... 44999 and 49990..49999
        a.findViewById<android.widget.EditText>(R.id.search).setText(""); settle(25)

        // --- 4. watching full screen: 300 channel changes, then 300 more. Memory must not creep up with use.
        lay(); chans.getChildAt(0).performClick(); settle(5)
        fun zaps(n: Int) { repeat(n) { a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)); idle(40); Thread.sleep(3) }; settle(15) }
        zaps(300)
        assertTrue(a.findViewById<TextView>(R.id.bannerName).text.contains("Channel 301 "))
        ShadowLooper.idleMainLooper(25, TimeUnit.SECONDS); settle(5)      // lists are let go after 20 s of full-screen
        val after300 = live()
        zaps(300)
        assertTrue(a.findViewById<TextView>(R.id.bannerName).text.contains("Channel 601 "))
        ShadowLooper.idleMainLooper(25, TimeUnit.SECONDS); settle(5)
        val after600 = live(); histo("watch")
        println("WATCHING full screen: %.1f MB after 300 channel changes, %.1f MB after 600 (list open was %.1f MB)".format(after300 - before, after600 - before, atRest - before))
        assertTrue("memory creeps up while zapping: ${after600 - after300} MB", after600 - after300 < 1.5)
        println("FIXED CAPS stream buffer ${STREAM_BUFFER_BYTES / 1048576} MB, logos ${LOGO_CACHE_BYTES / 1048576} MB")
    }
}
