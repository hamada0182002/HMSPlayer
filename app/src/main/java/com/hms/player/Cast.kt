package com.hms.player

import android.content.Context
import android.view.ContextThemeWrapper
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.mediarouter.app.MediaRouteButton
import androidx.media3.common.MimeTypes
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability

/** Google Cast setup: uses Google's Default Media Receiver (no registration needed). */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions = CastOptions.Builder()
        .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
        .setStopReceiverApplicationWhenEndingSession(true)
        .build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

/** CastContext, or null when the phone has no Google Play services (then the cast button is hidden). */
@Suppress("DEPRECATION")
fun castContextOrNull(ctx: Context): CastContext? = runCatching {
    if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(ctx) != ConnectionResult.SUCCESS) null
    else CastContext.getSharedInstance(ctx)
}.getOrNull()

fun castDeviceName(cc: CastContext?): String? =
    runCatching { cc?.sessionManager?.currentCastSession?.castDevice?.friendlyName }.getOrNull()

/** The receiver needs the exact content type of the stream. */
fun castMime(p: PlayItem): String {
    val ext = p.url.substringBefore('?').substringAfterLast('.', "").lowercase()
    return when {
        p.live || ext == "m3u8" -> MimeTypes.APPLICATION_M3U8
        ext == "mkv" -> MimeTypes.VIDEO_MATROSKA
        ext == "webm" -> MimeTypes.VIDEO_WEBM
        ext == "ts" -> "video/mp2t"
        else -> MimeTypes.VIDEO_MP4
    }
}

/** A Google Cast device found on the Wi-Fi (shown in our own list by name only). */
data class CastRoute(val id: String, val name: String)
