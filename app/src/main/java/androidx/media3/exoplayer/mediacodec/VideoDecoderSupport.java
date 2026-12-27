package androidx.media3.exoplayer.mediacodec;

import android.media.MediaCodecInfo;
import android.os.Build;
import android.view.Display;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.util.CodecSpecificDataUtil;
import androidx.media3.exoplayer.DecoderMode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Compatibility shim (added for the 5.9.8 port): whether a video
 * format can be decoded on this device, new in upstream 5.9.8.
 * Public media3 1.11.2 has no such type.
 *
 * <p>Real implementation on the public MediaCodec APIs: a format
 * is supported when a decoder for its mime type matches the
 * requested {@link DecoderMode} (hardware-accelerated for
 * HARDWARE, software-only for SOFTWARE, either otherwise),
 * supports the codec profile/level parsed from the format, and
 * supports its size/frame rate. HDR formats additionally require
 * the display to report a matching HDR type (HDR10 for ST2084,
 * HLG for HLG) when a display is supplied. Decoder capability does
 * not change at runtime, so results are cached process-wide: the
 * YouTube resolver probes dozens of formats through several
 * short-lived instances per video (preferred-set selection and
 * SABR support), and re-querying MediaCodec capabilities for the
 * same format on every video is serial startup work. The display
 * HDR check stays per-instance and runs before the cache lookup,
 * so a display change is still honoured.
 */
public final class VideoDecoderSupport {

    private static final Map<String, Boolean> CACHE = new ConcurrentHashMap<>();

    @Nullable private final Display display;

    public VideoDecoderSupport(@Nullable Display display) {
        this.display = display;
    }

    /** Whether any decoder (hardware or software) supports the format. */
    public boolean supports(Format format, boolean hdr) {
        try {
            return supports(format, hdr, DecoderMode.AUTO);
        } catch (MediaCodecUtil.DecoderQueryException error) {
            return false;
        }
    }

    /** Whether a decoder matching {@code mode} supports the format. */
    public boolean supports(Format format, boolean hdr, DecoderMode mode)
            throws MediaCodecUtil.DecoderQueryException {
        if (format.sampleMimeType == null) return false;
        if (hdr && !displaySupportsHdr(format)) return false;
        String key = format.sampleMimeType + '|' + format.codecs + '|' + format.width
                + 'x' + format.height + '@' + format.frameRate + '|' + mode;
        Boolean cached = CACHE.get(key);
        if (cached != null) return cached;
        boolean supported = query(format, mode);
        CACHE.put(key, supported);
        return supported;
    }

    private boolean query(Format format, DecoderMode mode)
            throws MediaCodecUtil.DecoderQueryException {
        List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> decoders =
                MediaCodecUtil.getDecoderInfos(format.sampleMimeType, false, false);
        CodecSpecificDataUtil.MediaCodecProfileAndLevel profileAndLevel =
                CodecSpecificDataUtil.getMediaCodecProfileAndLevel(format);
        for (androidx.media3.exoplayer.mediacodec.MediaCodecInfo decoder : decoders) {
            if (mode == DecoderMode.HARDWARE
                    && (!decoder.hardwareAccelerated || decoder.softwareOnly)) continue;
            if (mode == DecoderMode.SOFTWARE && !decoder.softwareOnly) continue;
            if (!isProfileAndLevelSupported(decoder, profileAndLevel)) continue;
            if (format.width > 0 && format.height > 0
                    && !decoder.isVideoSizeAndRateSupported(
                            format.width, format.height, format.frameRate)) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static boolean isProfileAndLevelSupported(
            androidx.media3.exoplayer.mediacodec.MediaCodecInfo decoder,
            @Nullable CodecSpecificDataUtil.MediaCodecProfileAndLevel profileAndLevel) {
        if (profileAndLevel == null) return true;
        if (!profileAndLevel.isSupportableByMediaCodec()) return false;
        for (MediaCodecInfo.CodecProfileLevel supported : decoder.getProfileLevels()) {
            if (supported.profile == profileAndLevel.getProfile()
                    && supported.level >= profileAndLevel.getLevel()) {
                return true;
            }
        }
        return decoder.getProfileLevels().length == 0;
    }

    private boolean displaySupportsHdr(Format format) {
        if (display == null || Build.VERSION.SDK_INT < 24) return display == null;
        int[] supportedTypes = display.getHdrCapabilities().getSupportedHdrTypes();
        if (supportedTypes.length == 0) return false;
        int transfer = format.colorInfo == null
                ? Format.NO_VALUE : format.colorInfo.colorTransfer;
        int requiredType = transfer == C.COLOR_TRANSFER_HLG
                ? Display.HdrCapabilities.HDR_TYPE_HLG
                : Display.HdrCapabilities.HDR_TYPE_HDR10;
        for (int type : supportedTypes) {
            if (type == requiredType) return true;
            // Dolby Vision / HDR10+ displays also accept plain HDR10.
            if (requiredType == Display.HdrCapabilities.HDR_TYPE_HDR10
                    && (type == Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION
                            || type == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS)) {
                return true;
            }
        }
        return Objects.equals(transfer, Format.NO_VALUE);
    }
}
