package app.streambox

import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land")
class LaunchTest {
    private fun settle() { repeat(25) { Thread.sleep(40); ShadowLooper.idleMainLooper(30, java.util.concurrent.TimeUnit.MILLISECONDS) } }

    @Test fun firstRunOpensSettings() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        settle()
        assertNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.panel).visibility)
    }

    @Test fun listsGuidePlayZapSearch() {
        val app = ApplicationProvider.getApplicationContext<App>()
        val sb = StringBuilder("#EXTM3U\n")
        for (i in 1..500) sb.append("#EXTINF:-1 tvg-id=\"id$i\" group-title=\"${if (i % 2 == 0) "Sports" else "News"}\",Chan $i\nhttp://127.0.0.1:9/$i.m3u8\n")
        Sync.m3u(sb.toString().reader().buffered(), app.db) {}
        val f = java.text.SimpleDateFormat("yyyyMMddHHmmss Z")
        val now = System.currentTimeMillis()
        val xml = "<tv><programme channel=\"ID1\" start=\"${f.format(now - 600000)}\" stop=\"${f.format(now + 600000)}\"><title>On Now</title></programme>" +
            "<programme channel=\"ID1\" start=\"${f.format(now + 600000)}\" stop=\"${f.format(now + 1200000)}\"><title>Later</title></programme></tv>"
        assertEquals(2, Sync.guide(xml.byteInputStream(), app.db, now, 6 * 3600000L, 48 * 3600000L) {})

        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        settle()
        val groups = a.findViewById<RecyclerView>(R.id.groups)
        val chans = a.findViewById<RecyclerView>(R.id.channels)
        assertEquals(4, groups.adapter!!.itemCount)   // All, Favorites, News, Sports
        assertEquals(500, chans.adapter!!.itemCount)
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.panel).visibility)
        fun lay() { chans.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)); chans.layout(0, 0, 600, 500); settle() }
        lay(); lay()
        assertTrue("only on-screen rows are created", chans.childCount in 1..20)
        val row = chans.findViewHolderForAdapterPosition(0)!!.itemView
        assertEquals("Chan 1", row.findViewById<TextView>(R.id.name).text.toString())
        assertEquals("On Now", row.findViewById<TextView>(R.id.now).text.toString())
        row.performLongClick(); settle()                                   // favorite
        assertEquals(1, app.db.count(Filter.Fav))
        chans.findViewHolderForAdapterPosition(0)!!.itemView.performClick(); settle()   // play -> full screen
        assertEquals(View.GONE, a.findViewById<View>(R.id.panel).visibility)
        assertTrue(a.findViewById<TextView>(R.id.bannerNow).text.contains("On Now"))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)); settle()
        assertTrue(a.findViewById<TextView>(R.id.bannerName).text.contains("Chan 2"))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN)); settle()
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN)); settle()
        assertTrue(a.findViewById<TextView>(R.id.bannerName).text.contains("Chan 500"))     // wraps around
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)); settle()
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)); settle()
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.panel).visibility)
        // Back from the list while a channel plays returns to the picture, it does not ask to exit
        a.onBackPressedDispatcher.onBackPressed(); settle()
        assertEquals(View.GONE, a.findViewById<View>(R.id.panel).visibility)
        assertFalse(a.isFinishing)
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)); settle()
        a.findViewById<EditText>(R.id.search).setText("49 CHAN"); settle(); settle()
        assertEquals(15, chans.adapter!!.itemCount)                         // 49, 149, 249, 349, 449, 490..499
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU)); settle()
        assertNotNull(ShadowAlertDialog.getLatestAlertDialog())
        Robolectric.buildActivity(MainActivity::class.java).setup().get(); settle()        // relaunch resumes last channel
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land")
class PickerTest {
    private fun settle() { repeat(25) { Thread.sleep(40); ShadowLooper.idleMainLooper(30, java.util.concurrent.TimeUnit.MILLISECONDS) } }

    @Test fun sectionsStartUnticked() {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(r: okhttp3.mockwebserver.RecordedRequest) = when (r.requestUrl!!.queryParameter("action")) {
                null -> okhttp3.mockwebserver.MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active","max_connections":"1"},"server_info":{}}""")
                "get_live_categories" -> okhttp3.mockwebserver.MockResponse().setBody((1..8).joinToString(",", "[", "]") { """{"category_id":"$it","category_name":"Pack $it"}""" })
                "get_live_streams" -> okhttp3.mockwebserver.MockResponse().setBody((1..80).joinToString(",", "[", "]") { """{"num":$it,"name":"C$it","stream_id":$it,"category_id":"${it % 8 + 1}"}""" })
                else -> okhttp3.mockwebserver.MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val app = ApplicationProvider.getApplicationContext<App>()
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); settle()
        val s = ShadowAlertDialog.getLatestAlertDialog()!!                    // settings opens on first run
        s.findViewById<EditText>(R.id.xHost).setText(server.url("/").toString())
        s.findViewById<EditText>(R.id.xUser).setText("u"); s.findViewById<EditText>(R.id.xPass).setText("p")
        s.findViewById<View>(R.id.xLogin).performClick(); settle(); settle()
        val d = ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog
        assertEquals(8, d.listView.count)
        assertEquals("every pack starts unticked", 0, d.listView.checkedItemCount)
        d.listView.performItemClick(null, 2, 2); d.listView.performItemClick(null, 5, 5)      // tick two packs
        d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); settle(); settle()
        assertEquals(20, app.db.count(Filter.All))                           // only those two packs were loaded
        assertEquals(listOf("Pack 3", "Pack 6"), app.db.categories(true).map { it.name })
        // opening the picker again shows the saved choice, not a blank slate
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU)); settle()
        ShadowAlertDialog.getLatestAlertDialog()!!.findViewById<View>(R.id.xCats).performClick(); settle()
        val again = ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog
        assertEquals(2, again.listView.checkedItemCount)
        server.shutdown()
    }
}
