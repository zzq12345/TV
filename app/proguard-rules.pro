# TV
-keep class androidx.leanback.widget.** { *; }

-keep class com.fongmi.android.tv.bean.** { *; }

-keep class com.fongmi.android.tv.ui.activity.WebActivity {
  public static boolean openWeb(java.lang.String);
  public static java.lang.String getUserAgent();
}

-keep class androidx.core.content.FileProvider {
  public static android.net.Uri getUriForFile(android.content.Context, java.lang.String, java.io.File);
}

# Gson
-keep class com.google.gson.** { *; }

# OkHttp
-dontwarn okhttp3.**
-keep class okio.** { *; }
-keep class okhttp3.** { *; }

# SLF4J
-keep class org.slf4j.** { *; }

# Kotlin
-keep class kotlin.** { *; }

# Nano
-keep class fi.iki.elonen.** { *; }

# Sardine
-keep class com.thegrizzlylabs.sardineandroid.** { *; }

# TVBus
-keep class com.tvbus.engine.** { *; }

# Zxing QRCode ABI
-keep class com.google.zxing.* { *; }
-keep class com.google.zxing.common.BitMatrix { *; }
-keep class com.google.zxing.common.HybridBinarizer { *; }
-keep class com.google.zxing.qrcode.QRCodeReader { *; }
-keep class com.google.zxing.qrcode.QRCodeWriter { *; }
-keep class com.google.zxing.qrcode.decoder.ErrorCorrectionLevel { *; }

# Media3 adaptive factories: DefaultMediaSourceFactory instantiates the
# HLS/DASH/SmoothStreaming/RTSP factories by reflection using their
# class names. If R8 renames or shrinks them away, every .m3u8/.mpd
# silently falls back to the progressive extractor and fails with
# "Container Unsupported", so keep them explicitly.
-keep class androidx.media3.exoplayer.hls.HlsMediaSource$Factory { <init>(...); }
-keep class androidx.media3.exoplayer.dash.DashMediaSource$Factory { <init>(...); }
-keep class androidx.media3.exoplayer.smoothstreaming.SsMediaSource$Factory { <init>(...); }
-keep class androidx.media3.exoplayer.rtsp.RtspMediaSource$Factory { <init>(...); }
# Extension renderers/extractors are also instantiated by reflection
# from DefaultRenderersFactory/DefaultExtractorsFactory; keep their
# names and constructors so R8 cannot rename them away.
-keep class androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer { <init>(...); }
-keep class androidx.media3.decoder.ffmpeg.ExperimentalFfmpegVideoRenderer { <init>(...); }
-keep class androidx.media3.decoder.mpegh.MpeghAudioRenderer { <init>(...); }
-keep class androidx.media3.exoplayer.hls.HlsMediaSource { *; }
-keep class androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser { *; }

# sherpa-onnx local ASR: JNI entry points and config fields are
# accessed from native code by name; R8 must not rename or shrink them.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**

# ML Kit Translation (com.google.mlkit:translate) and its Play services /
# Firebase transitive deps ship their own consumer R8 rules in their AARs
# (Xivimate release builds rely on those alone), so no broad
# -keep com.google.mlkit.** / com.google.android.gms.** here. Only mirror
# the ComponentRegistrar keep already used by runtime/proguard-rules.pro
# for ML Kit OCR, since registrars are instantiated by name.
-keepclassmembers class com.google.mlkit.** implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}
