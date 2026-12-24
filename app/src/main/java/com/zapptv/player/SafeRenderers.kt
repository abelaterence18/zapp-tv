package com.zapptv.player

import android.content.Context
import android.os.Handler
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/**
 * Safe video switching for boxes whose video driver can freeze (whole box stuck, black screen)
 * or show a still picture when the picture moves from one screen to another (Live TV ↔ Home).
 * Instead of handing the running decoder a new screen, the decoder is closed and opened again
 * for the new screen – a fraction of a second slower, but these drivers never lock up.
 */
@UnstableApi
class SafeRenderersFactory(ctx: Context) : DefaultRenderersFactory(ctx) {
    override fun buildVideoRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean, eventHandler: Handler, eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>
    ) {
        out.add(object : MediaCodecVideoRenderer(context, mediaCodecSelector, allowedVideoJoiningTimeMs,
            enableDecoderFallback, eventHandler, eventListener, MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY) {
            override fun codecNeedsSetOutputSurfaceWorkaround(name: String): Boolean = true
        })
    }
}
