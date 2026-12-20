package app.streambox

import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land")
class UpdateTest {
    private fun settle(n: Int = 25) { repeat(n) { Thread.sleep(40); ShadowLooper.idleMainLooper(30, TimeUnit.MILLISECONDS) } }

    @Test fun checkDownloadAndOfferInstall() {
        val server = MockWebServer()
        var published = 1
        val apkBytes = ByteArray(300_000) { (it % 251).toByte() }
        var cut = false
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(r: RecordedRequest): MockResponse = when (r.requestUrl!!.encodedPath) {
                "/version.json" -> MockResponse().setBody("""{"versionCode": $published, "versionName": "9.9", "notes": "Adds a thing."}""")
                "/Lantern.apk" -> if (cut) MockResponse().setHeader("Content-Length", apkBytes.size).setBody(Buffer().write(apkBytes, 0, 1000)).setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                    else MockResponse().setBody(Buffer().write(apkBytes))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        Updater.infoUrl = server.url("/version.json").toString(); Updater.apkUrl = server.url("/Lantern.apk").toString()
        val ctx = ApplicationProvider.getApplicationContext<App>()
        val mine = Updater.installedCode(ctx)

        // data layer
        assertEquals(1, Updater.latest().code); assertEquals("9.9", Updater.latest().name)
        val f = Updater.file(ctx); val seen = ArrayList<Int>()
        Updater.download(f) { seen.add(it) }
        assertArrayEquals(apkBytes, f.readBytes()); assertEquals(100, seen.last()); assertTrue(seen.size > 3)
        assertEquals("the downloaded file is not an app", Updater.problemWith(ctx, f))         // random bytes are rejected before the installer opens
        cut = true; f.delete()
        try { Updater.download(f) {}; fail() } catch (e: java.io.IOException) {}
        assertFalse("a half download never appears as the finished file", f.exists()); cut = false
        val intent = Updater.installIntent(ctx, f.also { it.writeBytes(apkBytes) })
        assertEquals("application/vnd.android.package-archive", intent.type); assertEquals("content", intent.data!!.scheme)

        // screens: nothing newer -> no prompt; newer -> prompt with notes
        ctx.getSharedPreferences("streambox", 0).edit().putLong("upd_checked", System.currentTimeMillis()).commit()
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); settle()
        val settings = ShadowAlertDialog.getLatestAlertDialog()!!                       // first run opens Settings
        assertTrue(settings.findViewById<TextView>(R.id.info).text.startsWith("Lantern "))
        published = mine
        settings.findViewById<View>(R.id.update).performClick(); settle()
        assertSame("already up to date: no new dialog", settings, ShadowAlertDialog.getLatestAlertDialog())
        published = mine + 1
        a.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MENU)); settle()
        ShadowAlertDialog.getLatestAlertDialog()!!.findViewById<View>(R.id.update).performClick(); settle()
        val prompt = ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog
        val sh = shadowOf(prompt)
        assertEquals("Lantern 9.9 is ready", sh.title.toString()); assertTrue(sh.message.toString().contains("Adds a thing."))
        prompt.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); settle(); settle()
        // the fake file is not a real app, so the update stops with a clear message instead of opening the installer
        assertTrue(a.findViewById<TextView>(R.id.status).text.toString().startsWith("Update stopped"))
        assertNull(shadowOf(a).nextStartedActivity)
        server.shutdown()
    }
}
