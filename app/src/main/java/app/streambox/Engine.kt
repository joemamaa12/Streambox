package app.streambox

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import java.io.File

class App : Application(), ImageLoaderFactory {
    val db by lazy { Db(this) }

    /**
     * Two background-priority threads do all picture downloading and decoding. Posters are big files; without
     * this, a fast scroll through Movies could take the processor and the connection away from the live picture.
     */
    private val pictureThreads = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "pictures").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    /** Logos and posters: 16 MB at most, decoded at on-screen size, 16-bit when there is no transparency. */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient(Net.images)
        .fetcherDispatcher(pictureThreads)
        .decoderDispatcher(pictureThreads)
        .memoryCache { MemoryCache.Builder(this).maxSizeBytes(LOGO_CACHE_BYTES).build() }
        .diskCache { DiskCache.Builder().directory(File(cacheDir, "logos")).maxSizeBytes(40L * 1024 * 1024).build() }
        .components {
            // Plays the opening animation (GIF).
            if (android.os.Build.VERSION.SDK_INT >= 28) add(coil.decode.ImageDecoderDecoder.Factory()) else add(coil.decode.GifDecoder.Factory())
        }
        .allowRgb565(true)
        .crossfade(false)
        .respectCacheHeaders(false)
        .build()

    /** The system is short on memory, or the list is off screen: give the logo memory back at once. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_UI_HIDDEN) dropLogos()
    }

    fun dropLogos() { coil.Coil.imageLoader(this).memoryCache?.clear() }
}

/** What to play: the same stream on each known server address (first = preferred). */
const val STREAM_BUFFER_BYTES = 24 * 1024 * 1024
const val STREAM_HARD_LIMIT_BYTES = 64 * 1024 * 1024
const val LOGO_CACHE_BYTES = 16 * 1024 * 1024

class Playback(val urls: List<String>, val live: Boolean, val hls: Boolean, val guessHls: Boolean, val ua: String?, val ref: String?, val label: String, var startAt: Long = 0)

/**
 * The one and only player. A channel change closes the old stream's sockets and waits until
 * they are really gone before the new request goes out, so the provider never sees two
 * connections from this app. Drops are retried with growing pauses and the picture surface is left alone.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class Engine(ctx: Context, private val onStatus: (String?, Boolean) -> Unit, private val onPlaying: (Boolean) -> Unit, private val onEnded: () -> Unit = {}) {

    private val ui = Handler(Looper.getMainLooper())
    private val http = OkHttpDataSource.Factory(Net.stream as Call.Factory)
    private val allocator = androidx.media3.exoplayer.upstream.DefaultAllocator(true, androidx.media3.common.C.DEFAULT_BUFFER_SEGMENT_SIZE)

    val player: ExoPlayer = ExoPlayer.Builder(
        ctx,
        DefaultRenderersFactory(ctx)
            // Hardware video first; software audio (AC3 / E-AC3 / DTS) steps in when the box has no decoder.
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
    )
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setAllocator(allocator)
                // Start after 1 s of video, resume after a stall at 2.5 s, hold 10-20 s when the stream allows it.
                .setBufferDurationsMs(10_000, 20_000, 1_000, 2_500)
                // The 24 MB figure is a target, and TIME wins over it. With size winning, a channel that reached
                // the size limit was told to "play now" with almost nothing buffered and could never refill:
                // it twitched forever until you left and came back. The watchdog below is the hard memory limit instead.
                .setTargetBufferBytes(STREAM_BUFFER_BYTES)
                .setPrioritizeTimeOverSizeThresholds(true)
                .setBackBuffer(0, false)
                .build()
        )
        .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(ctx, http)))
        .build()

    private var cur: Playback? = null
    private var token = 0
    private var attempt = 0
    private var host = 0
    private var forceHls = false
    private var opened = false

    private val retry = Runnable { cur?.let { closeSockets(); open(it) } }

    // --- watchdog: does by itself what "leave the channel and come back" does by hand
    private val stalls = ArrayDeque<Long>()
    private var wasReady = false
    private var bufferingSince = 0L
    private var lastRestart = 0L
    var restarts = 0
        private set
    private val watch = object : Runnable {
        override fun run() {
            val now = android.os.SystemClock.elapsedRealtime()
            if (cur != null && opened) {
                when {
                    allocator.totalBytesAllocated > STREAM_HARD_LIMIT_BYTES -> restart(now)          // memory ceiling
                    bufferingSince > 0 && player.playWhenReady && now - bufferingSince > 12_000 -> restart(now)   // stuck loading
                }
            }
            ui.postDelayed(this, 2_000)
        }
    }

    private fun restart(now: Long) {
        val p = cur ?: return
        if (now - lastRestart < 15_000) return
        lastRestart = now
        restarts++
        stalls.clear(); wasReady = false; bufferingSince = 0
        if (!p.live && player.currentPosition > 0) p.startAt = player.currentPosition
        onStatus("Reconnecting…", true)
        ui.removeCallbacks(retry)
        val t = ++token
        player.stop()
        player.clearMediaItems()
        opened = false
        awaitClosed(t, 0)
    }

    init {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (state == Player.STATE_BUFFERING) {
                    onStatus("Loading…", true)
                    if (bufferingSince == 0L) bufferingSince = now
                    if (wasReady) {                       // a stall in the middle of playing
                        stalls.addLast(now)
                        while (stalls.isNotEmpty() && now - stalls.first() > 20_000) stalls.removeFirst()
                        if (stalls.size >= 4) restart(now)   // four stalls in 20 s = stuck stutter, start the stream afresh
                    }
                }
                if (state == Player.STATE_READY) { attempt = 0; wasReady = true; bufferingSince = 0; onStatus(null, false) }
                if (state == Player.STATE_ENDED && cur?.live == false) onEnded()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) = onPlaying(isPlaying)

            override fun onPlayerError(error: PlaybackException) {
                val p = cur ?: return
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    player.seekToDefaultPosition(); player.prepare(); return
                }
                if (!p.live && player.currentPosition > 0) p.startAt = player.currentPosition   // a film picks up where it dropped
                attempt++
                // Links with no file ending are sometimes HLS: try that once, straight away.
                if (p.guessHls && attempt == 1) { forceHls = !forceHls; ui.post(retry); return }
                if (attempt > 8) {
                    onStatus("Can't play ${p.label} (${error.errorCodeName})", true)
                    return
                }
                val network = error.errorCode in 2000..2999
                if (network && p.urls.size > 1 && attempt % 2 == 0) host = (host + 1) % p.urls.size   // try a backup address
                val wait = (500L shl (attempt - 1)).coerceAtMost(8_000L)                                // 0.5 s, 1 s, 2 s ... 8 s
                onStatus("Reconnecting…", true)
                ui.postDelayed(retry, wait)
            }
        })
        ui.postDelayed(watch, 2_000)
    }

    /** True while a channel, catch-up show or film is the current thing to play. */
    val active get() = cur != null

    fun play(p: Playback) {
        val t = ++token
        cur = p
        stalls.clear(); wasReady = false; bufferingSince = 0
        attempt = 0
        host = 0
        forceHls = false
        ui.removeCallbacks(retry)
        // 1. stop reading, 2. cancel what is in flight and drop every socket, 3. only then dial the new channel
        player.stop()
        player.clearMediaItems()
        opened = false
        awaitClosed(t, 0)
    }

    private fun closeSockets() {
        Net.stream.dispatcher.cancelAll()
        Net.stream.connectionPool.evictAll()
    }

    private fun awaitClosed(t: Int, tries: Int) {
        if (t != token) return               // a newer channel change took over
        closeSockets()
        val idle = Net.stream.dispatcher.runningCallsCount() == 0 && Net.stream.connectionPool.connectionCount() == 0
        if ((idle && tries >= 1) || tries >= 40) cur?.let { open(it) }
        else ui.postDelayed({ awaitClosed(t, tries + 1) }, 15)
    }

    private fun open(p: Playback) {
        val headers = HashMap<String, String>()
        p.ref?.let { headers["Referer"] = it }
        http.setUserAgent(p.ua ?: Net.userAgent)
        http.setDefaultRequestProperties(headers)
        val item = MediaItem.Builder().setUri(p.urls[host % p.urls.size])
        if (p.hls || forceHls) item.setMimeType(MimeTypes.APPLICATION_M3U8)
        if (!p.live && p.startAt > 0) player.setMediaItem(item.build(), p.startAt) else player.setMediaItem(item.build())
        player.prepare()
        player.playWhenReady = true
        opened = true
    }

    /** Play/pause key. Live TV jumps back to "now" when resumed. */
    fun togglePause() {
        val p = cur ?: return
        if (player.isPlaying) player.pause()
        else {
            if (p.live) player.seekToDefaultPosition()
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }
    }

    /** App left the screen: hang up so the connection is free for another device. */
    fun hangUp() {
        cur?.let { if (!it.live && player.currentPosition > 0) it.startAt = player.currentPosition }
        token++
        ui.removeCallbacks(retry)
        opened = false
        bufferingSince = 0
        player.stop()
        closeSockets()
    }

    fun resume() { cur?.let { val at = it.startAt; play(it); it.startAt = at } }

    /** Stop for good (leaving a film): nothing is resumed afterwards. */
    fun stop() {
        token++
        cur = null
        opened = false
        bufferingSince = 0
        ui.removeCallbacks(retry)
        player.stop()
        player.clearMediaItems()
        closeSockets()
        onStatus(null, false)
    }

    fun seekBy(ms: Long) {
        if (cur?.live != false) return
        val d = player.duration
        var to = (player.currentPosition + ms).coerceAtLeast(0)
        if (d > 0) to = to.coerceAtMost(d - 2000)
        player.seekTo(to)
    }

    fun release() {
        token++
        ui.removeCallbacksAndMessages(null)
        player.release()
        closeSockets()
    }
}

/**
 * A list that knows how many rows exist but only holds the few pages near the screen.
 * Rows off screen cost nothing; a 50,000-channel section uses the same memory as a 50-channel one.
 */
class Paged<T>(
    private val scope: CoroutineScope,
    val total: Int,
    private val load: (offset: Int, limit: Int) -> List<T>,
    private val onLoaded: (from: Int, count: Int) -> Unit,
) {
    private val size = 60
    private val pages = object : android.util.LruCache<Int, List<T>>(6) {}
    private val loading = HashSet<Int>()
    private var dead = false

    fun peek(pos: Int): T? {
        if (pos < 0 || pos >= total) return null
        val p = pos / size
        val page = pages.get(p)
        // Read one page ahead in the direction of travel so a held-down remote never outruns the data.
        val at = pos - p * size
        if (at >= size * 2 / 3 && (p + 1) * size < total && pages.get(p + 1) == null) request(p + 1)
        if (at < size / 3 && p > 0 && pages.get(p - 1) == null) request(p - 1)
        if (page != null) return page.getOrNull(at)
        request(p)
        return null
    }

    private val wanted = ArrayDeque<Int>()
    private var inFlight = 0

    /**
     * Pages are asked for while rows are being drawn, but never read right there: the newest
     * few wishes are kept, at most two reads run at once, and results are handed over between
     * frames. A flat-out fling therefore skips the pages it flew past instead of queueing them all.
     */
    private fun request(p: Int) {
        if (dead || p in loading) return
        wanted.remove(p)
        wanted.addLast(p)
        while (wanted.size > 3) wanted.removeFirst()
        pump()
    }

    private fun pump() {
        while (!dead && inFlight < 2 && wanted.isNotEmpty()) {
            val p = wanted.removeLast()
            if (pages.get(p) != null || !loading.add(p)) continue
            inFlight++
            // Dispatchers.Main (not "immediate"): the result always arrives as its own message, never in the middle of a layout pass.
            scope.launch(Dispatchers.Main) {
                try {
                    val rows = withContext(Dispatchers.IO) { load(p * size, size) }
                    if (!dead) { pages.put(p, rows); onLoaded(p * size, rows.size) }
                } finally {
                    loading.remove(p)
                    inFlight--
                    pump()
                }
            }
        }
    }

    suspend fun get(pos: Int): T? {
        if (pos < 0 || pos >= total) return null
        peek(pos)?.let { return it }
        val p = pos / size
        val rows = withContext(Dispatchers.IO) { load(p * size, size) }
        if (!dead) pages.put(p, rows)
        return rows.getOrNull(pos - p * size)
    }

    /** Re-reads the pages in memory (new "now playing", a favorite changed) without dropping what is on screen. */
    fun refresh() {
        for (p in pages.snapshot().keys) {
            scope.launch(Dispatchers.Main) {
                val rows = withContext(Dispatchers.IO) { load(p * size, size) }
                if (!dead) { pages.put(p, rows); onLoaded(p * size, rows.size) }
            }
        }
    }

    /** Forget everything held (used while watching full screen); it is re-read when the list opens again. */
    fun drop() { pages.evictAll() }

    fun close() { dead = true }
}
