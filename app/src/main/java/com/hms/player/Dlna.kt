@file:OptIn(UnstableApi::class)

package com.hms.player

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * DLNA / UPnP casting for screens that have no Google Cast (Samsung Tizen, LG webOS, most other smart TVs).
 * The phone finds "Media Renderers" on the Wi-Fi (SSDP) and tells the TV to open the stream URL itself
 * (AVTransport SOAP). The TV then plays directly from the IPTV server.
 */
data class DlnaDevice(val name: String, val location: String, val controlUrl: String, val serviceType: String)

data class DlnaStatus(val state: String, val posMs: Long, val durMs: Long)

/** Live channels are cast as raw MPEG-TS (`.ts`): TVs open that far more reliably than HLS over DLNA. */
fun dlnaUrl(p: PlayItem): String =
    if (p.live && p.url.endsWith(".m3u8")) p.url.removeSuffix(".m3u8") + ".ts" else p.url

fun dlnaMime(p: PlayItem): String = when (dlnaUrl(p).substringBefore('?').substringAfterLast('.', "").lowercase()) {
    "ts" -> "video/mpeg"
    "m3u8" -> "application/vnd.apple.mpegurl"
    "mkv" -> "video/x-matroska"
    "avi" -> "video/x-msvideo"
    "webm" -> "video/webm"
    else -> "video/mp4"
}

object Dlna {
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()

    // ------------------------------------------------------------------ discovery
    /** Searches the Wi-Fi for ~5 seconds; [onFound] is called on the main thread for every screen found. */
    suspend fun discover(ctx: Context, onFound: (DlnaDevice) -> Unit) = withContext(Dispatchers.IO) {
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = runCatching { wifi?.createMulticastLock("hms-dlna")?.apply { setReferenceCounted(false); acquire() } }.getOrNull()
        var sock: DatagramSocket? = null
        val seen = HashSet<String>()
        try {
            sock = DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(0)); soTimeout = 800 }
            val group = InetAddress.getByName("239.255.255.250")
            for (st in listOf("urn:schemas-upnp-org:device:MediaRenderer:1", "urn:schemas-upnp-org:service:AVTransport:1")) {
                val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n").toByteArray()
                repeat(2) { sock.send(DatagramPacket(msg, msg.size, group, 1900)) }
            }
            val end = System.currentTimeMillis() + 5_000
            val buf = ByteArray(4096)
            while (isActive && System.currentTimeMillis() < end) {
                val pk = DatagramPacket(buf, buf.size)
                try { sock.receive(pk) } catch (_: SocketTimeoutException) { continue }
                val txt = String(pk.data, 0, pk.length)
                val loc = Regex("(?im)^location:\\s*(\\S+)").find(txt)?.groupValues?.get(1) ?: continue
                if (!seen.add(loc)) continue
                val d = describe(loc) ?: continue
                withContext(Dispatchers.Main) { onFound(d) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        } finally {
            runCatching { sock?.close() }
            runCatching { lock?.release() }
        }
    }

    private fun tag(xml: String, name: String): String? =
        Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)?.trim()

    private fun describe(loc: String): DlnaDevice? = try {
        val xml = http.newCall(Request.Builder().url(loc).build()).execute().use { it.body?.string() }.orEmpty()
        val svc = Regex("<service>(.*?)</service>", RegexOption.DOT_MATCHES_ALL).findAll(xml)
            .map { it.groupValues[1] }.firstOrNull { it.contains("AVTransport") }
        val type = svc?.let { tag(it, "serviceType") }
        val ctl = svc?.let { tag(it, "controlURL") }
        if (type == null || ctl == null) null
        else DlnaDevice(
            name = unesc(tag(xml, "friendlyName") ?: "TV"),
            location = loc,
            controlUrl = URL(URL(tag(xml, "URLBase") ?: loc), ctl).toString(),
            serviceType = type
        )
    } catch (_: Exception) { null }

    // ------------------------------------------------------------------ control (blocking: call from IO)
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
    private fun unesc(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    private fun soap(d: DlnaDevice, action: String, args: String = ""): String {
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:$action xmlns:u=\"${d.serviceType}\"><InstanceID>0</InstanceID>$args</u:$action></s:Body></s:Envelope>"
        val req = Request.Builder().url(d.controlUrl)
            .header("SOAPACTION", "\"${d.serviceType}#$action\"")
            .post(body.toRequestBody("text/xml; charset=utf-8".toMediaType())).build()
        return http.newCall(req).execute().use { r ->
            val t = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val code = tag(t, "errorCode"); val desc = tag(t, "errorDescription")
                throw IOException("$action ${r.code}" + (code?.let { " - UPnP $it ${desc.orEmpty()}" } ?: ""))
            }
            t
        }
    }

    /**
     * IPTV servers often answer with a redirect (302) to another host. Samsung TVs don't follow redirects
     * (they answer "716 Resource not found"), so the phone follows them and hands the TV the final URL.
     * Also returns the file size in bytes (or -1), used as a last-resort seek mode.
     */
    fun resolve(url: String): Pair<String, Long> = try {
        val req = Request.Builder().url(url).header("User-Agent", IPTV_UA).header("Range", "bytes=0-0").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) Pair(url, -1L)
            else {
                val total = r.header("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull()
                    ?: if (r.code == 200) r.header("Content-Length")?.toLongOrNull() else null
                Pair(r.request.url.toString(), total ?: -1L)
            }
        }
    } catch (_: Exception) { Pair(url, -1L) }

    private fun hmsMs(ms: Long): String {
        val s = ms / 1000
        return "%d:%02d:%02d.%03d".format(s / 3600, s % 3600 / 60, s % 60, ms % 1000)
    }

    private fun didl(url: String, title: String, mime: String, live: Boolean, size: Long = -1, durMs: Long = -1): String {
        val op = if (live) "00" else "01"
        val attrs = (if (!live && size > 0) " size=\"$size\"" else "") + (if (!live && durMs > 0) " duration=\"${hmsMs(durMs)}\"" else "")
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"><item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
            "<dc:title>${esc(title)}</dc:title><upnp:class>object.item.videoItem</upnp:class>" +
            "<res$attrs protocolInfo=\"http-get:*:$mime:DLNA.ORG_OP=$op;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\">${esc(url)}</res>" +
            "</item></DIDL-Lite>"
    }

    /** Some TVs (Samsung especially) reject strict metadata, so on failure retry with generic / no metadata. */
    fun setUri(d: DlnaDevice, url: String, title: String, mime: String, live: Boolean, size: Long = -1, durMs: Long = -1) {
        fun send(meta: String) = soap(d, "SetAVTransportURI", "<CurrentURI>${esc(url)}</CurrentURI><CurrentURIMetaData>${esc(meta)}</CurrentURIMetaData>")
        try {
            send(didl(url, title, mime, live, size, durMs))
        } catch (first: IOException) {
            try { send(didl(url, title, "video/mp4", live, size, durMs)) }
            catch (_: IOException) {
                try { send("") } catch (_: IOException) { throw first }
            }
        }
    }
    fun play(d: DlnaDevice) { soap(d, "Play", "<Speed>1</Speed>") }
    fun pause(d: DlnaDevice) { soap(d, "Pause") }
    fun stop(d: DlnaDevice) { soap(d, "Stop") }
    private val seekCache = HashMap<String, Int>()   // controlUrl -> index of the seek format that worked

    /**
     * Samsung answers "402 Invalid Args" to some seek formats, so try them one by one (REL_TIME / ABS_TIME with and
     * without milliseconds, then a byte offset) and remember the one that works for this TV.
     */
    fun seek(d: DlnaDevice, ms: Long, totalBytes: Long = -1, durMs: Long = -1) {
        val s = ms / 1000
        val h1 = "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60)
        val h2 = "%02d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60)
        val variants = listOf(
            "REL_TIME" to h1, "REL_TIME" to h2, "REL_TIME" to "$h2.000", "REL_TIME" to "$h1.000",
            "ABS_TIME" to h2, "ABS_TIME" to "$h2.000",
            "X_DLNA_REL_BYTE" to (if (totalBytes > 0 && durMs > 0) (totalBytes * ms / durMs).toString() else "")
        )
        val first = seekCache[d.controlUrl]
        val order = (if (first != null) listOf(first) else emptyList()) + variants.indices.filter { it != first }
        val tried = ArrayList<String>()
        for (i in order) {
            val (unit, t) = variants[i]
            if (t.isEmpty()) continue
            try {
                soap(d, "Seek", "<Unit>$unit</Unit><Target>$t</Target>")
                seekCache[d.controlUrl] = i
                return
            } catch (e: Exception) {
                val code = Regex("UPnP (\\d+)").find(e.message.orEmpty())?.groupValues?.get(1) ?: "?"
                tried += unit.substringAfter("X_DLNA_REL_").substringBefore('_') + " " + code
            }
        }
        throw IOException("Seek: " + tried.joinToString(", "))
    }

    private fun parseTime(t: String?): Long {
        if (t.isNullOrBlank()) return -1
        val p = t.substringBefore('.').split(':').mapNotNull { it.trim().toLongOrNull() }
        if (p.size != 3) return -1
        return (p[0] * 3600 + p[1] * 60 + p[2]) * 1000
    }

    fun status(d: DlnaDevice): DlnaStatus {
        val ti = soap(d, "GetTransportInfo")
        val state = tag(ti, "CurrentTransportState") ?: "UNKNOWN"
        val pi = runCatching { soap(d, "GetPositionInfo") }.getOrDefault("")
        return DlnaStatus(state, parseTime(tag(pi, "RelTime")), parseTime(tag(pi, "TrackDuration")))
    }
}

/**
 * A media3 [Player] whose "screen" is a DLNA TV. PlayerCtl swaps to it exactly like it swaps to the CastPlayer,
 * so play / pause / seek / position / duration in the UI keep working unchanged.
 */
class DlnaPlayer : SimpleBasePlayer(Looper.getMainLooper()) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var dev: DlnaDevice? = null
    private var item: MediaItem? = null
    private var pwr = true
    private var st = Player.STATE_IDLE
    private var pos = 0L
    private var dur = C.TIME_UNSET
    private var err: PlaybackException? = null
    private var poll: Job? = null
    private var loading = false
    private var seenPlaying = false
    private var loadedAt = 0L
    private var lastCmd = 0L
    private var pendingSeek = -1L
    private var fails = 0
    private var totalBytes = -1L

    /** called when the TV stops answering (switched off / left the Wi-Fi) */
    var onLost: (() -> Unit)? = null
    /** called when the TV refuses a pause / play / seek command (message shown to the user) */
    var onCommandError: ((String) -> Unit)? = null

    private fun cmd(label: String, onFail: (() -> Unit)? = null, block: () -> Unit) = scope.launch(Dispatchers.IO) {
        try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            withContext(Dispatchers.Main) { onFail?.invoke(); onCommandError?.invoke("$label: ${e.message}") }
        }
    }

    fun bind(d: DlnaDevice) { dev = d }

    /** Stops the TV and forgets it. */
    fun unbind() {
        poll?.cancel(); poll = null
        val d = dev
        dev = null; item = null; st = Player.STATE_IDLE
        if (d != null) Thread { runCatching { Dlna.stop(d) } }.start()
    }

    override fun getState(): SimpleBasePlayer.State {
        val cmds = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA, Player.COMMAND_RELEASE
        ).build()
        val b = SimpleBasePlayer.State.Builder()
            .setAvailableCommands(cmds)
            .setPlayWhenReady(pwr, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(st)
            .setPlayerError(err)
        item?.let { mi ->
            val known = dur > 0
            b.setPlaylist(listOf(
                SimpleBasePlayer.MediaItemData.Builder("dlna").setMediaItem(mi)
                    .setDurationUs(if (known) dur * 1000 else C.TIME_UNSET)
                    .setIsSeekable(known).setIsDynamic(!known).build()
            ))
            b.setCurrentMediaItemIndex(0).setContentPositionMs(pos)
        }
        return b.build()
    }

    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        item = mediaItems.firstOrNull()
        pos = if (startPositionMs == C.TIME_UNSET) 0 else startPositionMs
        pendingSeek = if (pos > 5_000) pos else -1
        dur = C.TIME_UNSET; err = null; st = Player.STATE_BUFFERING
        seenPlaying = false; fails = 0; loadedAt = System.currentTimeMillis()
        startLoad()
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        pwr = playWhenReady; lastCmd = System.currentTimeMillis()
        val d = dev
        if (d != null && !loading) cmd(if (playWhenReady) "Play" else "Pause") { if (playWhenReady) Dlna.play(d) else Dlna.pause(d) }
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val before = pos
        pos = positionMs; lastCmd = System.currentTimeMillis()
        val d = dev
        // if the TV refuses, show where it really is instead of the position we wished for
        if (d != null && !loading) cmd("Seek", { pos = before; invalidateState() }) { Dlna.seek(d, positionMs, totalBytes, if (dur > 0) dur else -1) }
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        poll?.cancel(); st = Player.STATE_IDLE
        val d = dev
        if (d != null) scope.launch(Dispatchers.IO) { runCatching { Dlna.stop(d) } }
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        poll?.cancel(); scope.cancel()
        return Futures.immediateVoidFuture()
    }

    private fun startLoad() {
        val d = dev ?: return
        val mi = item ?: return
        poll?.cancel()
        poll = scope.launch {
            loading = true
            var info = ""
            try {
                val url0 = mi.localConfiguration?.uri?.toString() ?: throw IOException("no url")
                val mime = mi.localConfiguration?.mimeType ?: "video/mp4"
                withContext(Dispatchers.IO) {
                    runCatching { Dlna.stop(d) }
                    delay(300)
                    val (url, total) = Dlna.resolve(url0)
                    totalBytes = total
                    info = " [" + url.substringBefore("://") + ", ." + url.substringBefore('?').substringAfterLast('.', "?") +
                        (if (url != url0) ", redirected" else "") + "]"
                    Dlna.setUri(d, url, mi.mediaMetadata.title?.toString() ?: "HMS Player", mime, mi.mediaId == "live",
                        total, mi.mediaMetadata.extras?.getLong("durMs", -1L) ?: -1L)
                    Dlna.play(d)
                }
                loading = false
                loadedAt = System.currentTimeMillis()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loading = false
                err = PlaybackException(e.message + info, e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
                st = Player.STATE_IDLE
                invalidateState()
                err = null
                return@launch
            }
            watch(d)
        }
    }

    /** ~1x per second: mirror the TV's real state (position, duration, paused with its own remote, ended). */
    private suspend fun watch(d: DlnaDevice) {
        while (true) {
            delay(1_000)
            val s = try {
                withContext(Dispatchers.IO) { Dlna.status(d) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (++fails >= 5) { onLost?.invoke(); return }
                continue
            }
            fails = 0
            val mine = System.currentTimeMillis() - lastCmd < 2_500   // our own pause/seek not applied yet: don't mirror
            when (s.state) {
                "PLAYING" -> { seenPlaying = true; st = Player.STATE_READY; if (!mine) pwr = true }
                "PAUSED_PLAYBACK", "PAUSED_RECORDING" -> { seenPlaying = true; st = Player.STATE_READY; if (!mine) pwr = false }
                "TRANSITIONING" -> st = Player.STATE_BUFFERING
                "STOPPED", "NO_MEDIA_PRESENT" ->
                    st = if (seenPlaying || System.currentTimeMillis() - loadedAt > 20_000) Player.STATE_ENDED else Player.STATE_BUFFERING
            }
            if (s.posMs >= 0) { if (!mine) pos = s.posMs }
            else if (s.state == "PLAYING") pos += 1_000   // TV doesn't report its position: count the time ourselves
            if (s.durMs > 0) dur = s.durMs
            if (pendingSeek > 0 && st == Player.STATE_READY) {
                val t = pendingSeek; pendingSeek = -1
                try {
                    withContext(Dispatchers.IO) { Dlna.seek(d, t, totalBytes, if (dur > 0) dur else -1) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    pos = 0   // the TV started from the beginning
                    onCommandError?.invoke("Resume: ${e.message}")
                }
            }
            invalidateState()
            if (st == Player.STATE_ENDED) return
        }
    }
}
