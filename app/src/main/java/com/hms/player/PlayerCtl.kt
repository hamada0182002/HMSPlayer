@file:OptIn(UnstableApi::class)

package com.hms.player

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.mediarouter.media.MediaRouter
import android.net.Uri
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.SessionAvailabilityListener
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * All player logic: ExoPlayer, auto-reconnect (live + movies), resume position,
 * next/previous (channels / episodes), progress saving.
 */
/** after the phone closes its stream, wait this long so the IPTV server frees the connection slot for the screen */
private const val CAST_HANDOVER_MS = 3_000L

class PlayerCtl(
    ctx: Context,
    private val vm: AppVM,
    val req: PlayerRequest,
    private val scope: CoroutineScope
) {
    val local: ExoPlayer = ExoPlayer.Builder(
        ctx,
        DefaultRenderersFactory(ctx)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)
    )
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(ctx).setDataSourceFactory(
                DefaultHttpDataSource.Factory()
                    .setUserAgent(IPTV_UA)
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(15_000)
                    .setReadTimeoutMs(20_000)
            )
        )
        .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(20_000, 60_000, 2_000, 5_000).build())
        .setHandleAudioBecomingNoisy(true)
        .build()

    private val castCtx = if (vm.deviceMode != DeviceMode.TV) castContextOrNull(ctx) else null
    private val castPlayer: CastPlayer? = castCtx?.let { runCatching { CastPlayer(it) }.getOrNull() }

    /** the player that is active now: the local ExoPlayer, or the CastPlayer while casting to a screen */
    var player: Player by mutableStateOf(local)
        private set
    var casting by mutableStateOf(false)
        private set
    var castName by mutableStateOf<String?>(null)
        private set
    val hasGoogleCast get() = castPlayer != null

    // Google Cast devices, listed by name in our own dialog (picked through MediaRouter)
    val castRoutes = mutableStateListOf<CastRoute>()
    private val router: MediaRouter? = castCtx?.let { runCatching { MediaRouter.getInstance(ctx.applicationContext) }.getOrNull() }
    private val routeCb = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
    }
    private var routeScan = false

    private fun refreshRoutes() {
        val rt = router ?: return
        val sel = castCtx?.mergedSelector ?: return
        val list = rt.routes.filter { it.matchesSelector(sel) }.map { CastRoute(it.id, it.name) }
        castRoutes.clear(); castRoutes.addAll(list)
    }

    fun scanCast() {
        val rt = router ?: return
        val sel = castCtx?.mergedSelector ?: return
        if (!routeScan) { routeScan = true; rt.addCallback(sel, routeCb, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY) }
        refreshRoutes()
    }

    fun stopScanCast() {
        if (routeScan) { routeScan = false; runCatching { router?.removeCallback(routeCb) } }
    }

    /** Connects to the picked Cast device; the Cast framework then opens a session and [startCast] runs. */
    fun pickCastRoute(id: String) {
        val rt = router ?: return
        rt.routes.firstOrNull { it.id == id }?.let { rt.selectRoute(it) }
    }

    // DLNA (Samsung / LG / any smart TV): the "player" for it is a DlnaPlayer
    private val appCtx = ctx.applicationContext
    private val dlna: DlnaPlayer? = if (vm.deviceMode != DeviceMode.TV) DlnaPlayer() else null
    private var viaDlna = false
    val dlnaDevices = mutableStateListOf<DlnaDevice>()
    var scanning by mutableStateOf(false)
        private set
    private var scanJob: Job? = null
    /** phone only: the cast button is shown when Google Cast or DLNA is available */
    val canCast get() = castPlayer != null || dlna != null

    var index by mutableIntStateOf(req.index)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var buffering by mutableStateOf(true)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var failed by mutableStateOf(false)
        private set
    var toast by mutableStateOf<String?>(null)
        private set
    var pos by mutableLongStateOf(0L)
        private set
    var dur by mutableLongStateOf(0L)
        private set
    var videoSize by mutableStateOf("")
        private set
    /** width / height of the current video (used for the picture-in-picture window shape). */
    var videoRatio by mutableFloatStateOf(16f / 9f)
        private set
    var speed by mutableFloatStateOf(1f)
        private set
    var resize by mutableIntStateOf(vm.store.resizeMode)
        private set

    val cur: PlayItem get() = req.items[index]
    val hasPrev get() = index > 0
    val hasNext get() = index < req.items.size - 1

    private var retry = 0
    private var everPlayed = false
    private var job: Job? = null
    private var toastJob: Job? = null
    private var lastSave = 0L
    private var stableSince = 0L

    init {
        // subtitles OFF by default (turn them on from the subtitles button when needed)
        local.trackSelectionParameters = local.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        fun attach(src: Player) = src.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (src !== player) return
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) { message = null; failed = false }
                if (state == Player.STATE_ENDED) ended()
            }

            override fun onIsPlayingChanged(p: Boolean) {
                if (src !== player) return
                isPlaying = p
                if (p) { everPlayed = true; stableSince = System.currentTimeMillis() }
            }

            override fun onPlayerError(error: PlaybackException) { if (src === player) reconnect(error) }

            override fun onVideoSizeChanged(v: VideoSize) {
                if (src !== player) return
                videoSize = if (v.width > 0) "${v.width}×${v.height}" else ""
                if (v.width > 0 && v.height > 0) videoRatio = v.width * v.pixelWidthHeightRatio / v.height
            }
        })
        attach(local)
        castPlayer?.let { cp ->
            attach(cp)
            cp.setSessionAvailabilityListener(object : SessionAvailabilityListener {
                override fun onCastSessionAvailable() { if (!viaDlna) startCast() }
                override fun onCastSessionUnavailable() { if (!viaDlna) endCasting() }
            })
        }
        dlna?.let { d ->
            attach(d)
            d.onCommandError = { m -> flash(tr("الشاشة ماقبلتش الأمر ($m)", "The screen didn't accept the command ($m)"), 8_000) }
            d.onLost = { if (viaDlna) { endCasting(); flash(tr("الشاشة مابتردش — رجعت للموبايل", "The screen stopped responding — back on the phone")) } }
        }
    }

    fun start() {
        // a cast session is already open (e.g. the previous channel was cast): keep casting
        castPlayer?.takeIf { it.isCastSessionAvailable }?.let { casting = true; player = it; castName = castDeviceName(castCtx) }
        play(req.index, req.fromStart)
    }

    /** Phone -> screen: free the phone's connection first (many IPTV plans allow one device), then play on the screen. */
    private fun startCast() {
        val cp = castPlayer ?: return
        if (casting) return
        job?.cancel()
        val resume = if (cur.live || pos < 5_000) C.TIME_UNSET else pos
        local.stop(); local.clearMediaItems()
        casting = true; player = cp; castName = castDeviceName(castCtx)
        retry = 0; everPlayed = false; failed = false; message = null
        val it = cur
        job = scope.launch { delay(CAST_HANDOVER_MS); load(it, resume) }
        flash(tr("بتصل بـ ${castName ?: "الشاشة"}...", "Connecting to ${castName ?: "the screen"}..."), CAST_HANDOVER_MS + 500)
    }

    /** Looks for DLNA screens on the Wi-Fi (~5 s). Results appear in [dlnaDevices]. */
    fun scanDlna() {
        if (scanning || dlna == null) return
        dlnaDevices.clear(); scanning = true
        scanJob = scope.launch {
            try {
                Dlna.discover(appCtx) { d -> if (dlnaDevices.none { it.location == d.location }) dlnaDevices.add(d) }
            } finally { scanning = false }
        }
    }

    /** Phone -> DLNA screen (Samsung / LG ...). */
    fun startDlna(dev: DlnaDevice) {
        val dl = dlna ?: return
        if (casting) return
        job?.cancel()
        val resume = if (cur.live || pos < 5_000) C.TIME_UNSET else pos
        local.stop(); local.clearMediaItems()
        dl.bind(dev)
        viaDlna = true; casting = true; player = dl; castName = dev.name
        retry = 0; everPlayed = false; failed = false; message = null
        val it = cur
        job = scope.launch { delay(CAST_HANDOVER_MS); load(it, resume) }
        flash(tr("بتصل بـ ${dev.name}...", "Connecting to ${dev.name}..."), CAST_HANDOVER_MS + 500)
    }

    /** Stop casting (Google Cast or DLNA) and continue on the phone. */
    fun disconnectCast() {
        if (viaDlna) endCasting() else castCtx?.sessionManager?.endCurrentSession(true)
    }

    /** Screen disconnected: continue on the phone from the same point. */
    private fun endCasting() {
        if (!casting) return
        job?.cancel()
        val resume = if (cur.live || pos < 5_000) C.TIME_UNSET else pos
        if (viaDlna) { dlna?.unbind(); viaDlna = false }
        casting = false; castName = null; player = local
        retry = 0; everPlayed = false; failed = false; message = null
        load(cur, resume)
    }

    /** Plays item [i]. VOD resumes from the saved position unless [fromStart]. */
    fun play(i: Int, fromStart: Boolean = false) {
        job?.cancel()
        saveNow()
        index = i
        retry = 0; everPlayed = false; failed = false; message = null; pos = 0; dur = 0
        var startMs = C.TIME_UNSET
        val it = cur
        if (!it.live && !fromStart) {
            vm.progressOf(it.key)?.let { p -> if (!p.done && p.pos > 15_000) startMs = (p.pos - 3_000).coerceAtLeast(0) }
        }
        load(it, startMs)
    }

    private fun load(it: PlayItem, startMs: Long) {
        val item = if (casting) MediaItem.Builder()
            .setUri(if (viaDlna) dlnaUrl(it) else it.url)
            .setMimeType(if (viaDlna) dlnaMime(it) else castMime(it))
            .setMediaId(if (it.live) "live" else "vod")
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle(it.title).setArtworkUri(it.img?.let { u -> Uri.parse(u) })
                    .apply { if (!it.live && dur > 0) setExtras(android.os.Bundle().apply { putLong("durMs", dur) }) }.build()
            )
            .build()
        else MediaItem.fromUri(it.url)
        player.setMediaItem(item, startMs)
        player.prepare()
        player.playWhenReady = true
    }

    fun retryNow() {
        job?.cancel(); retry = 0; failed = false; message = null
        load(cur, if (cur.live || pos < 5_000) C.TIME_UNSET else pos - 3_000)
    }

    private fun reconnect(e: PlaybackException?) {
        if (job?.isActive == true) return
        val it = cur
        retry++
        if (casting && retry > 2) {
            val why = e?.message?.takeIf { m -> m.isNotBlank() } ?: e?.errorCodeName ?: "?"
            endCasting()
            flash(tr("الشاشة ماقبلتش البث ($why) — كملت على الموبايل", "The screen refused the stream ($why) — continuing on the phone"), 8_000)
            return
        }
        val limit = if (!everPlayed && !it.live) 2 else 8
        if (retry > limit) {
            failed = true
            message = if (!everPlayed && !it.live)
                tr("الملف مش شغال (${e?.errorCodeName ?: "?"}). غالباً عدد الأجهزة المسموح بيها في اشتراكك اتملى، أو الملف معطّل، أو صيغته مش مدعومة.",
                    "This file won't play (${e?.errorCodeName ?: "?"}). Most likely the device limit of your subscription is full, the file is disabled, or its format isn't supported.")
            else tr("تعذّر تشغيل البث (${e?.errorCodeName ?: "?"}). اتأكد من الإنترنت واضغط إعادة المحاولة.",
                "Couldn't play the stream (${e?.errorCodeName ?: "?"}). Check your internet and tap Retry.")
            return
        }
        message = tr("انقطع البث... بعيد الاتصال تلقائياً (محاولة $retry)", "Stream interrupted... reconnecting automatically (attempt $retry)")
        val resume = if (it.live || pos < 5_000) C.TIME_UNSET else pos - 3_000
        job = scope.launch {
            delay(minOf(1_500L * retry, 15_000L))
            load(it, resume)
        }
    }

    private fun ended() {
        val it = cur
        if (it.live) { reconnect(null); return }
        val d = player.duration
        if (d != C.TIME_UNSET && player.currentPosition < d - 30_000 && retry < 3) { reconnect(null); return }
        markDone()
        if (hasNext && !req.items[index + 1].live) play(index + 1) else close()
    }

    private fun markDone() {
        val it = cur
        vm.saveProgress(it, dur, dur, true)
        // so the next episode shows up in "continue watching"
        req.items.getOrNull(index + 1)?.let { n ->
            if (!n.live && n.sid != null && vm.progressOf(n.key) == null) vm.saveProgress(n, 0, 0, false)
        }
    }

    fun saveNow() {
        val it = cur
        if (it.live || dur <= 0) return
        if (pos > (dur * 0.95).toLong()) markDone() else if (pos > 10_000) vm.saveProgress(it, pos, dur, false)
    }

    /** called ~2x per second from the UI */
    fun tick() {
        pos = player.currentPosition.coerceAtLeast(0)
        val d = player.duration
        dur = if (d == C.TIME_UNSET || d < 0) 0 else d
        val now = System.currentTimeMillis()
        if (isPlaying && now - stableSince > 20_000) retry = 0
        if (!cur.live && now - lastSave > 5_000) { lastSave = now; saveNow() }
    }

    fun next() { if (hasNext) play(index + 1) }
    fun prev() { if (hasPrev) play(index - 1) }

    /**
     * App went to background / screen off: really close the HTTP connection.
     * (A paused player keeps its socket open, so the server keeps counting this device.)
     */
    fun suspendStream() {
        if (casting) { saveNow(); return }   // the screen keeps playing; the phone can lock
        job?.cancel()
        saveNow()
        player.playWhenReady = false
        player.stop()
        message = null
    }

    fun playNow() {
        if (player.playbackState == Player.STATE_IDLE) { retry = 0; failed = false; player.prepare() }
        player.play()
    }

    fun toggle() {
        if (player.isPlaying) player.pause()
        else {
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }
    }

    fun seekBy(ms: Long) {
        val d = player.duration
        val max = if (d == C.TIME_UNSET || d <= 0) Long.MAX_VALUE else d
        player.seekTo((player.currentPosition + ms).coerceIn(0L, max))
    }

    fun seekTo(ms: Long) = player.seekTo(ms.coerceAtLeast(0))

    fun changeSpeed(s: Float) { speed = s; player.setPlaybackSpeed(s); flash(tr("السرعة ${s}x", "Speed ${s}x")) }

    fun cycleResize() {
        resize = when (resize) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        vm.store.resizeMode = resize
        flash(when (resize) {
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> tr("ملء الشاشة (تمديد)", "Fill screen (stretch)")
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> tr("تكبير (قص الأطراف)", "Zoom (crop edges)")
            else -> tr("الأصلي (ملائم)", "Original (fit)")
        })
    }

    fun flash(t: String, ms: Long = 1_100) {
        toast = t
        toastJob?.cancel()
        toastJob = scope.launch { delay(ms); toast = null }
    }

    fun close() {
        tick()
        vm.closePlayer()
    }

    fun release() {
        job?.cancel(); toastJob?.cancel()
        saveNow()
        scanJob?.cancel()
        stopScanCast()
        if (casting) { if (viaDlna) dlna?.unbind() else runCatching { castPlayer?.stop() } }
        dlna?.release()
        castPlayer?.setSessionAvailabilityListener(null)
        castPlayer?.release()
        local.release()
    }
}
