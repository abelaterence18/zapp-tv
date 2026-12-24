package com.zapptv.player;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import androidx.annotation.Nullable;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;

/**
 * The normal video renderer with two choices:
 *  - safe: the decoder is opened again for a new screen instead of being handed over (see SafeRenderersFactory);
 *  - steady: the box is asked to turn HDR pictures into normal colours itself. A TV that has to change between HDR and
 *    normal goes completely black for about a second – with every picture in normal colours it never has to.
 *    (Android 12 and newer; a decoder that cannot do it ignores the request.)
 */
@UnstableApi
@SuppressLint("UnsafeOptInUsageError")
final class SteadyVideoRenderer extends MediaCodecVideoRenderer {
    /** colours the decoder really puts out, for the Error Report (0 = not said) */
    static volatile int outTransfer = 0;
    private final boolean safe, steady;

    SteadyVideoRenderer(Context c, MediaCodecSelector s, long joining, boolean fallback, @Nullable Handler h,
                        @Nullable VideoRendererEventListener l, int maxDropped, boolean safe, boolean steady) {
        super(c, s, joining, fallback, h, l, maxDropped);
        this.safe = safe; this.steady = steady;
    }

    @Override protected boolean codecNeedsSetOutputSurfaceWorkaround(String name) {
        return safe || super.codecNeedsSetOutputSurfaceWorkaround(name);
    }

    @Override protected MediaFormat getMediaFormat(Format format, String codecMimeType, CodecMaxValues max, float rate,
                                                   boolean noPostProcess, int tunnelingAudioSessionId) {
        MediaFormat f = super.getMediaFormat(format, codecMimeType, max, rate, noPostProcess, tunnelingAudioSessionId);
        // HDR only exists in these; the ordinary HD channels (H.264, MPEG-2) are opened exactly as always
        boolean canBeHdr = codecMimeType.equals("video/hevc") || codecMimeType.equals("video/av01")
            || codecMimeType.equals("video/x-vnd.on2.vp9") || codecMimeType.equals("video/dolby-vision");
        if (steady && canBeHdr && Build.VERSION.SDK_INT >= 31) f.setInteger("color-transfer-request", 3);   // normal (SDR) video
        return f;
    }

    @Override protected void onOutputFormatChanged(Format format, @Nullable MediaFormat mf) throws androidx.media3.exoplayer.ExoPlaybackException {
        try { outTransfer = mf != null && mf.containsKey("color-transfer") ? mf.getInteger("color-transfer") : 0; } catch (RuntimeException e) { outTransfer = 0; }
        super.onOutputFormatChanged(format, mf);
    }
}
