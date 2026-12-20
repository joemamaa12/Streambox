package app.streambox

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A pretend stream server that counts how many connections are open at the same moment. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineTest {
    private fun settle(n: Int = 25) { repeat(n) { Thread.sleep(40); ShadowLooper.idleMainLooper(30, TimeUnit.MILLISECONDS) } }

    @Test fun neverTwoConnections() {
        val open = AtomicInteger(); val max = AtomicInteger(); val total = AtomicInteger()
        val paths = java.util.Collections.synchronizedList(ArrayList<String>())
        val ss = ServerSocket(0)
        val packet = ByteArray(188).also { it[0] = 0x47; it[1] = 0x1F; it[2] = 0xFF.toByte(); it[3] = 0x10 }   // empty MPEG-TS packet
        Thread {
            try {
                while (true) {
                    val s = ss.accept()
                    Thread {
                        val nowOpen = open.incrementAndGet(); total.incrementAndGet()
                        max.accumulateAndGet(nowOpen) { a, b -> maxOf(a, b) }
                        try {
                            val line = s.getInputStream().bufferedReader().readLine() ?: ""
                            paths.add(line.split(' ').getOrElse(1) { "" })
                            val o = s.getOutputStream()
                            o.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
                            while (true) { repeat(20) { o.write(packet) }; o.flush(); Thread.sleep(20) }   // endless live stream
                        } catch (_: Exception) {
                        } finally { open.decrementAndGet(); runCatching { s.close() } }
                    }.start()
                }
            } catch (_: Exception) {}
        }.start()

        val base = "http://127.0.0.1:${ss.localPort}"
        val statuses = ArrayList<String?>()
        val e = Engine(ApplicationProvider.getApplicationContext(), { m, _ -> statuses.add(m) }, {})
        fun pb(n: Int) = Playback(listOf("$base/live/u/p/$n.ts"), live = true, hls = false, guessHls = false, ua = null, ref = null, label = "ch$n")

        e.play(pb(1)); settle()
        assertEquals(1, open.get())
        for (n in 2..9) { e.play(pb(n)); settle(6) }             // steady zapping
        for (n in 10..30) { e.play(pb(n)); settle(1) }           // holding the button down
        settle()
        println("zapped through 30 channels: ${total.get()} connections made, most open at once = ${max.get()}")
        assertEquals(1, max.get())
        assertEquals(1, open.get())
        assertEquals("/live/u/p/30.ts", paths.last())
        assertTrue("button-mashing must skip channels, not dial each one", total.get() < 30)
        e.hangUp(); settle(8)
        assertEquals(0, open.get())                               // leaving the app frees the connection
        e.resume(); settle()
        assertEquals(1, open.get()); assertEquals(1, max.get())
        e.release(); settle(8)
        assertEquals(0, open.get())
        ss.close()
    }
}
