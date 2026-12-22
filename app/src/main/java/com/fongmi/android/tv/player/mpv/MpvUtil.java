package com.fongmi.android.tv.player.mpv;

import android.content.pm.PackageManager;

import androidx.annotation.Nullable;
import androidx.media3.common.Player;
import androidx.media3.mpvplayer.MpvAndroidOptions;
import androidx.media3.mpvplayer.MpvPlayer;
import androidx.media3.mpvplayer.MpvPlayerConfig;
import androidx.media3.mpvplayer.MpvSubtitleOptions;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.player.subtitle.ExternalFont;
import com.fongmi.android.tv.player.track.TrackUtil;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.PreloadSetting;
import com.fongmi.android.tv.setting.SubtitleSetting;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.RuntimeModule;

import org.json.JSONException;

import java.io.File;
import java.io.IOException;
import java.util.List;

public final class MpvUtil {

    private static final String ASSET_CA_FILE = "cacert.pem";
    private static final int VULKAN_1_2 = 0x00402000;
    private static String runtimeError;
    private static boolean runtimeLoaded;

    public static boolean checkInstalled() {
        if (RuntimeModule.MPV.isInstalled()) return true;
        Notify.show(ResUtil.getString(R.string.error_module_missing, RuntimeModule.MPV.title));
        return false;
    }

    public static boolean isAvailable() {
        try {
            // Degraded: the NewTV2 mpv AAR has no
            // MpvLibrary.setLibraryLoader, so the external runtime
            // libraries are loaded from the app layer before the AAR
            // is first touched instead of lazily by the AAR itself.
            if (RuntimeModule.MPV.isInstalled()) loadRuntime();
            boolean available = MpvPlayer.isAvailable();
            if (available) runtimeError = null;
            return available;
        } catch (RuntimeException | LinkageError e) {
            String error = Notify.getError(e);
            if (error == null) error = ResUtil.getString(R.string.error_mpv_runtime, Notify.getError(R.string.module_failed_title, e));
            if (!error.equals(runtimeError)) Notify.show(error);
            runtimeError = error;
            return false;
        }
    }

    public static boolean loadRuntime() {
        synchronized (RuntimeModule.MPV) {
            if (runtimeLoaded) return true;
            try {
                if (RuntimeModule.MPV.isRestartRequired()) throw new IllegalStateException(ResUtil.getString(R.string.module_restart));
                RuntimeModule.MPV.load();
                runtimeLoaded = true;
                return true;
            } catch (IOException e) {
                throw new IllegalStateException("Unable to prepare MPV module", e);
            }
        }
    }

    public static boolean isVulkanSupported() {
        // Degraded: upstream 5.9.8 delegates to the private
        // MpvAndroidOptions.supportsVulkan, absent from the old AAR;
        // the PackageManager Vulkan 1.2 check it replaced is kept.
        return App.get().getPackageManager().hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, VULKAN_1_2);
    }

    public static boolean isMotionEnabled() {
        return getMotionFps() > 0;
    }

    static int getMotionFps() {
        // Degraded: the NewTV2 mpv AAR has no motion interpolation
        // (no setMotionInterpolationFps on the config builder, no
        // runtime listener/fps getters on the player), so mpv frame
        // interpolation is unavailable and must not force the
        // gpu-next/vulkan output paths on. The saved motion
        // preference still applies to the Exo engine.
        return 0;
    }

    static MpvPlayer buildPlayer(Player.Listener listener, MpvPlayerConfig config) {
        // Degraded: the NewTV2 mpv AAR has no MpvDecoderMode /
        // MpvSubtitleContentLoader, so neither the saved decoder mode
        // nor the whole-track subtitle content loader can be handed
        // to the player. mpv hwdec stays with mpv config; subtitle
        // translation content still works on the Exo path.
        if (RuntimeModule.MPV.isInstalled()) loadRuntime();
        MpvPlayer player = new MpvPlayer.Builder(App.get()).setConfig(config).build();
        player.setTrackSelectionParameters(TrackUtil.buildSelectionParameters(player.getTrackSelectionParameters().buildUpon()));
        player.addListener(listener);
        return player;
    }

    public static void applySubtitleStyle(MpvPlayer player) {
        player.setSubtitleOptions(buildSubtitleOptions(SubtitleSetting.getFont()));
    }

    static int getPreloadSeconds() {
        return PreloadSetting.isEnabled() ? PreloadSetting.getTimeSeconds() : 0;
    }

    // Upstream 5.9.8 signature (explicit gpuNext/vulkan/preload/proxy/
    // motion/vulkanSupported instead of the VideoOptions record).
    static MpvPlayerConfig buildConfig(boolean gpuNext, boolean vulkan, int preloadSeconds, String proxyUrl, int motionFps, boolean vulkanSupported) {
        ExternalFont.Item font = SubtitleSetting.getFont();
        File cacheDir = Path.mpvCache();
        ExternalFont.prepareAndroidFontConfig();
        // Degraded: the NewTV2 MpvPlayerConfig.Builder has no
        // setDefaultFontDirectories / addConfigDirectory (the mpv
        // config directory and default font directory are not handed
        // over, so user mpv.conf there is not picked up through this
        // path), no setSecondarySubtitleAutoSelectionExclusion, no
        // setAndroidSubtitleLayoutDefaults (5.9.8 replacement for
        // setSubtitleLayoutDefaults), no setProxyUrl (proxyUrl is
        // therefore unused here; proxy:// media URIs are resolved at
        // the app layer in MpvPlayerEngine instead) and no
        // addAndroidPlaybackDefaults / setPreferDirectVideoOutput on
        // the Android options (the direct-video-output preference
        // does not apply on the old AAR, and motionFps is always 0,
        // see getMotionFps). Upstream also dropped the app
        // DataSource factory in 5.9.8, matching this degraded build.
        // Core playback, TLS CA, subtitle options, Android options
        // and disk cache below are what the old AAR does support.
        MpvPlayerConfig.Builder builder = new MpvPlayerConfig.Builder();
        MpvAndroidOptions.Builder options = new MpvAndroidOptions.Builder().setShaderCacheDirectory(cacheDir).setAudioPassthroughEnabled(OutputSetting.isAudioPassThrough()).setDolbyVisionOutputPolicy(OutputSetting.getDolbyVisionOutputPolicy());
        options.setGpuNextEnabled(gpuNext);
        options.setVulkanEnabled(vulkanSupported && vulkan);
        builder.addAndroidDefaults(options.build());
        builder.addTlsCaFileFromAsset(App.get(), ASSET_CA_FILE, Path.files(ASSET_CA_FILE)).addAndroidSubtitleOptions(App.get(), buildSubtitleOptions(font));
        if (preloadSeconds > 0) builder.addDiskCacheOptions(cacheDir, preloadSeconds);
        return builder.build();
    }

    public static List<MpvScripts.Item> readScripts() {
        try {
            return MpvScripts.read();
        } catch (JSONException e) {
            Notify.show(Notify.getError(R.string.mpv_script_error, e));
            return List.of();
        }
    }

    static MpvSubtitleOptions buildSubtitleOptions(@Nullable ExternalFont.Item font) {
        // Degraded: the NewTV2 MpvSubtitleOptions.Builder has no
        // setVerticalOffset (subtitle vertical position setting does
        // not apply on mpv), no setBitmapSubtitleBrightness, no
        // secondary-subtitle position/offset/ASS-override setters
        // (dual-subtitle layout does not apply) and no
        // setFontFamily/setFontFile (the selected external font does
        // not apply to mpv subtitles). Position, scale and the
        // custom/system caption styles below are supported.
        MpvSubtitleOptions.Builder builder = new MpvSubtitleOptions.Builder();
        builder.setPosition(100.0);
        builder.setScale(SubtitleSetting.getAppliedScale());
        setCaptionStyle(builder);
        return builder.build();
    }

    private static void setCaptionStyle(MpvSubtitleOptions.Builder builder) {
        if (SubtitleSetting.isCustomStyle()) {
            builder.setCustomStyle(
                    SubtitleSetting.getTextColor(),
                    SubtitleSetting.getBackgroundColor(),
                    SubtitleSetting.getEdgeType(),
                    SubtitleSetting.getEdgeColor(),
                    SubtitleSetting.getEdgeWidth(),
                    SubtitleSetting.getShadow());
        } else if (SubtitleSetting.isSystemStyle()) {
            builder.setSystemCaptionStyle();
        }
        // Degraded: the NewTV2 MpvSubtitleOptions.Builder has no
        // setDefaultStyle, so in the default (original) style mode no
        // style is set here and mpv falls back to its own default
        // subtitle style; the app default colours/edge do not apply
        // on mpv. Custom and system styles above are unaffected.
    }
}
