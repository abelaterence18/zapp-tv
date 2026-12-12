-keep class com.zapptv.data.** { *; }
-keep class * extends androidx.work.ListenableWorker { public <init>(...); }
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# FFmpeg sound safety net: loaded by name by Media3 and called from native code – keep it exactly as it is
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keep class androidx.media3.decoder.SimpleDecoderOutputBuffer { *; }
-keep class androidx.media3.decoder.DecoderInputBuffer { *; }
