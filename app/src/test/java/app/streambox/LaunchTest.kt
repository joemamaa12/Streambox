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
        repeat(6) { if (ShadowAlertDialog.getLatestAlertDialog() == null) settle() }     // first start also creates the database
        assertNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.panel).visibility)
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
