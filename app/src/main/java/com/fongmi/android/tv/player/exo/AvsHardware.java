package com.fongmi.android.tv.player.exo;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;
import android.util.Log;
import android.util.SparseArray;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory;
import androidx.media3.exoplayer.hls.HlsExtractorFactory;
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.ElementaryStreamReader;
import androidx.media3.extractor.ts.PesReader;
import androidx.media3.extractor.ts.TsExtractor;
import androidx.media3.extractor.ts.TsPayloadReader;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * AVS+ / AVS2 / AVS3 hardware decoding for the Exo engine (owner request,
 * 2026-12-24; single-item exception to the frozen FongMi UI/features).
 *
 * <p>Android has no standard AVS MIME type and Media3's TS reader drops the
 * AVS stream types, so a box whose chip decodes AVS in hardware never got
 * the chance: sound, black screen. This recognises the PMT stream types
 * itself (0x42 AVS+, 0xD2 AVS2, 0xD4 AVS3, plus private-data entries named
 * only by a registration descriptor), asks the box which MIME type its own
 * hardware decoder registered for that codec (Amlogic registers
 * {@code video/avs} / {@code video/avs2}; other vendors differ), labels the
 * track with that MIME type and the AVS+/AVS2/AVS3 label (which is what the
 * track list / on-screen info shows), and hands the elementary stream to
 * the system decoder unchanged. The renderers factory's MediaCodecSelector
 * additionally orders hardware decoders first for AVS MIME types
 * ({@link #hardwareFirst}), so a software AVS codec never shadows the chip.
 *
 * <p>Hardware only, by design: no AVS software decoder is bundled here. With
 * no hardware decoder registered the track is still emitted under the
 * canonical MIME type ({@code video/avs}, {@code video/avs2},
 * {@code video/avs3}) so the failure is visible in the log/track list
 * instead of the track silently vanishing. AVS in DASH/MP4/MKV containers
 * is not identified; MPEG-TS (progressive and HLS segments) is the route,
 * which is how AVS broadcast/live streams arrive. The mpv engine is
 * untouched.
 *
 * <p>Self-written following the same approach as Xivimate's TvAvs; no code
 * or assets copied from any other player.
 */
@UnstableApi
final class AvsHardware {

    private static final String TAG = "AvsHardware";

    private AvsHardware() {
    }

    enum Kind {
        AVS_PLUS(0x42, "AVS+", "video/avs",
                List.of("video/avs", "video/cavs", "video/x-cavs", "video/avs-plus", "video/avsplus")),
        AVS2(0xD2, "AVS2", "video/avs2",
                List.of("video/avs2", "video/x-avs2", "video/avst")),
        AVS3(0xD4, "AVS3", "video/avs3",
                List.of("video/avs3", "video/x-avs3"));

        final int streamType;
        final String label;
        /** Canonical MIME type, used when the box has no hardware decoder. */
        final String canonicalMime;
        final List<String> candidates;

        Kind(int streamType, String label, String canonicalMime, List<String> candidates) {
            this.streamType = streamType;
            this.label = label;
            this.canonicalMime = canonicalMime;
            this.candidates = candidates;
        }
    }

    @Nullable
    static Kind kindForStreamType(int streamType) {
        for (Kind kind : Kind.values()) if (kind.streamType == streamType) return kind;
        return null;
    }

    /**
     * Which AVS kind a PMT entry carries, from its stream_type and ES
     * descriptors. The standard types (0x42/0xD2/0xD4) win. Some muxers
     * instead carry AVS as private data (0x06, or a user-private type) named
     * only by a registration descriptor (tag 0x05) format_identifier --
     * "AVSV" is the SMPTE-registered identifier for AVS video, and
     * "AVS2"/"AVS3"/"CAVS" are the spellings vendor muxers write. Without
     * this those tracks were dropped as unknown private data. A standard
     * AVS stream_type wins over the descriptor: some muxers write the
     * generic "AVSV" identifier on AVS2/AVS3 entries too, and that must not
     * relabel them AVS+.
     */
    @Nullable
    static Kind kindForPmt(int streamType, @Nullable byte[] descriptors) {
        Kind kind = kindForStreamType(streamType);
        return kind != null ? kind : kindForDescriptors(streamType, descriptors);
    }

    /**
     * The AVS kind the ES descriptors name, or null: a registration
     * descriptor (tag 0x05), or the AVS2 video descriptor (tag
     * 0x40) some muxers write instead. Tag 0x40 is only trusted on
     * a private stream_type (0x06 / user-private 0x80+): descriptor
     * tags are reused across specifications, and an 0x40 on a
     * standard H.264/HEVC entry is not an AVS2 declaration.
     */
    @Nullable
    static Kind kindForDescriptors(int streamType, @Nullable byte[] descriptors) {
        if (descriptors == null) return null;
        boolean privateType = streamType == 0x06 || streamType >= 0x80;
        int i = 0;
        while (i + 2 <= descriptors.length) {
            int tag = descriptors[i] & 0xFF;
            int length = descriptors[i + 1] & 0xFF;
            if (tag == 0x40 && privateType && length >= 1 && i + 2 + length <= descriptors.length) {
                return Kind.AVS2;
            }
            if (tag == 0x05 && length >= 4 && i + 6 <= descriptors.length) {
                String id = new String(descriptors, i + 2, 4, StandardCharsets.US_ASCII)
                        .toLowerCase(Locale.ROOT);
                switch (id) {
                    case "avs2" -> {
                        return Kind.AVS2;
                    }
                    case "avs3" -> {
                        return Kind.AVS3;
                    }
                    // AVSV: SMPTE-registered AVS video identifier (AVS1/AVS+ broadcast).
                    case "avsv", "cavs", "avs ", "avs+", "avsp", "avs1" -> {
                        return Kind.AVS_PLUS;
                    }
                    default -> {
                    }
                }
            }
            i += 2 + length;
        }
        return null;
    }

    static boolean isAvsMime(@Nullable String mimeType) {
        if (mimeType == null) return false;
        String mime = mimeType.toLowerCase(Locale.ROOT);
        return mime.startsWith("video/") && (mime.contains("avs") || mime.contains("cavs"));
    }

    /**
     * Which AVS kind an emitted format is, from its label (the TS reader
     * labels AVS tracks "AVS+"/"AVS2"/"AVS3") or MIME type. The label
     * matters when the box registered one unified {@code video/avs}
     * decoder for every kind.
     */
    @Nullable
    static Kind kindForFormat(@Nullable String label, @Nullable String mimeType) {
        if (label != null) {
            String name = label.trim().toUpperCase(Locale.ROOT);
            if (name.startsWith("AVS2")) return Kind.AVS2;
            if (name.startsWith("AVS3")) return Kind.AVS3;
            if (name.startsWith("AVS+") || name.startsWith("CAVS")) return Kind.AVS_PLUS;
        }
        if (!isAvsMime(mimeType)) return null;
        String mime = mimeType.toLowerCase(Locale.ROOT);
        if (mime.contains("avs2")) return Kind.AVS2;
        if (mime.contains("avs3")) return Kind.AVS3;
        return Kind.AVS_PLUS;
    }

    private static final Map<Kind, String> PROBED = new EnumMap<>(Kind.class);
    private static final Map<Kind, Boolean> PROBE_DONE = new EnumMap<>(Kind.class);
    // The box's hardware decoder list, scanned once for all kinds:
    // probing per kind re-ran the full MediaCodecList scan (with a
    // MediaCodecUtil query per codec/type) up to three times on
    // the first AVS tunes.
    @Nullable private static List<String[]> hardwareCache;

    /**
     * The MIME type to label {@code kind} with: the one this box's hardware
     * decoder registered when it has one, otherwise the canonical type.
     * Probed once per kind; the outcome (decoder component name or "no
     * hardware decoder") is logged once, which is the on-device proof of
     * which system decoder will be called.
     */
    static synchronized String mimeFor(Kind kind) {
        if (!PROBE_DONE.containsKey(kind)) {
            String mime = probe(kind);
            PROBE_DONE.put(kind, true);
            if (mime != null) PROBED.put(kind, mime);
            if (mime != null) {
                Log.i(TAG, kind.label + ": box hardware decoder " + decoderName(kind, mime)
                        + " (" + mime + ")");
            } else {
                Log.w(TAG, kind.label + ": no hardware decoder registered on this box, "
                        + "track labelled " + kind.canonicalMime + " (hardware-only, no software fallback)");
            }
        }
        String mime = PROBED.get(kind);
        return mime != null ? mime : kind.canonicalMime;
    }

    /**
     * Name of the eligible hardware decoder for the log, from the
     * cached scan: MStar components are excluded for AVS2/AVS3, so
     * the log never names a decoder hardwareFirst will refuse to
     * open as if it were the one that will be called.
     */
    @Nullable
    private static String decoderName(Kind kind, String mime) {
        for (String[] entry : hardwareDecoders()) {
            if (entry == null || entry.length == 0 || entry[0] == null) continue;
            if (kind != Kind.AVS_PLUS && isMStar(entry[0])) continue;
            for (int i = 1; i < entry.length; i++) {
                if (mime.equals(entry[i])) return entry[0];
            }
        }
        return null;
    }

    static boolean isMStar(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        // MediaTek bought MStar; newer TV SoCs (MT9653/Pentonic
        // 700 in the Thunderbird Peng7 2025) name the same
        // firmware decode line c2.mtk.* / OMX.MTK.* instead of
        // omx.ms.* / c2.ms.*. AVS2/AVS3 must not open through
        // MediaCodec on either naming: the system-player route
        // owns those channels.
        return lower.startsWith("omx.ms.") || lower.startsWith("c2.ms.")
                || lower.startsWith("omx.mtk.") || lower.startsWith("c2.mtk.")
                || lower.contains("mediatek") || lower.contains("mtk");
    }

    @Nullable
    private static String probe(Kind kind) {
        return chooseMime(kind, hardwareDecoders());
    }

    /**
     * The box's hardware decoders as {name, supported types...},
     * scanned once and cached. Alias entries are included
     * (ALL_CODECS): some vendors register the AVS decoder only as
     * an alias of a unified component, and REGULAR_CODECS hid it.
     * Hardware-only: a software AVS decoder would not keep up
     * with a TV picture, and must not shadow the chip. Vendor
     * components are the chip decoder; that is the whole point of
     * labelling the track with their registered MIME type.
     */
    private static synchronized List<String[]> hardwareDecoders() {
        if (hardwareCache != null) return hardwareCache;
        List<String[]> hardware = new ArrayList<>();
        try {
            MediaCodecInfo[] codecInfos =
                    new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos();
            if (codecInfos != null) {
                for (MediaCodecInfo info : codecInfos) {
                    if (info == null || info.isEncoder() || info.getName() == null) continue;
                    String[] types = info.getSupportedTypes();
                    if (types == null) continue;
                    List<String> lowered = new ArrayList<>(types.length);
                    for (String type : types) {
                        if (type != null) lowered.add(type.toLowerCase(Locale.ROOT));
                    }
                    if (!isHardwareAccelerated(info, lowered)) continue;
                    String[] entry = new String[lowered.size() + 1];
                    entry[0] = info.getName();
                    for (int i = 0; i < lowered.size(); i++) entry[i + 1] = lowered.get(i);
                    hardware.add(entry);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "MediaCodecList probe failed", e);
        }
        return hardwareCache = hardware;
    }

    private static boolean isHardwareAccelerated(MediaCodecInfo info, List<String> types) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                if (info.isHardwareAccelerated()) return true;
            } catch (Exception ignored) {
            }
        }
        // Pre-Q (and as a cross-check): media3's own classification.
        // Alias entries report the canonical component name there,
        // so match that too, not only the alias name.
        String canonical = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                canonical = info.getCanonicalName();
            } catch (Exception ignored) {
            }
        }
        for (String mime : types) {
            try {
                for (androidx.media3.exoplayer.mediacodec.MediaCodecInfo decoder
                        : MediaCodecUtil.getDecoderInfos(mime, false, false)) {
                    if (decoder.hardwareAccelerated
                            && (decoder.name.equals(info.getName())
                            || decoder.name.equals(canonical))) {
                        return true;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    /**
     * Which registered MIME type to label {@code kind} with, given the box's
     * hardware decoders as {name, supported types...}. Exact spellings
     * first, then a decoder whose own component name names the codec
     * (several vendors register one unified AVS decoder under the generic
     * {@code video/avs} while the component name still says avs2/avs3),
     * last that generic unified decoder itself: labelling AVS2
     * {@code video/avs2} when the box only registered {@code video/avs}
     * would leave the track with no decoder at all -- sound, no picture,
     * on a chip that decodes AVS2 fine.
     */
    @Nullable
    static String chooseMime(Kind kind, List<String[]> hardware) {
        // MStar AVS2/AVS3 never opens through MediaCodec (the HAL
        // crashes mediaserver; the system-player route handles
        // those channels). Exclude MStar components entirely for
        // AVS2/AVS3, including the generic video/avs fallback:
        // labelling an AVS2 stream video/avs because only
        // OMX.MS.AVS.Decoder registered it bypassed the avs2-mime
        // guard in hardwareFirst and opened the MStar HAL anyway.
        // AVS+ keeps MStar: OMX.MS.AVS.Decoder is its decoder.
        if (kind != Kind.AVS_PLUS) {
            List<String[]> safe = new ArrayList<>();
            for (String[] entry : hardware) {
                if (entry == null || entry.length == 0 || entry[0] == null
                        || !isMStar(entry[0])) {
                    safe.add(entry);
                }
            }
            hardware = safe;
        }
        List<String> types = new ArrayList<>();
        for (String[] entry : hardware) {
            if (entry == null) continue;
            for (int i = 1; i < entry.length; i++) {
                if (entry[i] != null && !types.contains(entry[i])) types.add(entry[i]);
            }
        }
        List<String> wanted = new ArrayList<>(kind.candidates);
        for (String type : types) if (namesCodec(type, kind) && !wanted.contains(type)) wanted.add(type);
        for (String candidate : wanted) if (types.contains(candidate)) return candidate;
        List<String> tokens = switch (kind) {
            case AVS_PLUS -> List.of("avsplus", "avs_plus", "cavs");
            case AVS2 -> List.of("avs2");
            case AVS3 -> List.of("avs3");
        };
        for (String[] entry : hardware) {
            if (entry == null || entry.length == 0 || entry[0] == null) continue;
            String name = entry[0].toLowerCase(Locale.ROOT);
            boolean named = false;
            for (String token : tokens) if (name.contains(token)) named = true;
            if (!named) continue;
            for (int i = 1; i < entry.length; i++) {
                // A component named for this codec may still register only
                // another kind's MIME type (e.g. a "cavs" component that
                // only exposes video/avs2); labelling this kind with that
                // type would hand the stream to the wrong decoder.
                if (isAvsMime(entry[i]) && !namesOtherKind(entry[i], kind)) return entry[i];
            }
        }
        if (kind != Kind.AVS_PLUS) {
            for (String generic : List.of("video/avs", "video/cavs", "video/avst", "video/x-cavs")) {
                if (types.contains(generic)) return generic;
            }
        }
        return null;
    }

    /** Whether a MIME type explicitly names a different AVS kind than {@code kind}. */
    private static boolean namesOtherKind(String mime, Kind kind) {
        for (Kind other : Kind.values()) {
            if (other != kind && namesCodec(mime, other)) return true;
        }
        return false;
    }

    /**
     * Whether a registered MIME type itself names {@code kind} (vendor
     * spellings beyond the exact candidates, e.g.
     * {@code video/vnd.vendor.avs2}). The generic unified spellings
     * deliberately do not name AVS2/AVS3 here.
     */
    private static boolean namesCodec(String mime, Kind kind) {
        String type = mime.toLowerCase(Locale.ROOT);
        if (!isAvsMime(type)) return false;
        return switch (kind) {
            case AVS_PLUS -> (type.contains("avsplus") || type.contains("avs_plus")
                    || type.contains("avs-plus") || type.contains("cavs"))
                    && !type.contains("avs2") && !type.contains("avs3");
            case AVS2 -> type.contains("avs2");
            case AVS3 -> type.contains("avs3");
        };
    }

    /**
     * Hardware decoders first for AVS MIME types (stable order otherwise).
     * Applied by the renderers factory's MediaCodecSelector on top of the
     * decoder-mode filter and the preferred-name ordering, so the system
     * hardware decoder is always tried before any software AVS codec.
     */
    static List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> hardwareFirst(
            @Nullable String mimeType,
            List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> infos) {
        if (!isAvsMime(mimeType) || infos == null) return infos;
        String mime = mimeType.toLowerCase(Locale.ROOT);
        // AVS3 was missing here: chooseMime already excluded
        // MStar for both kinds, but a canonical/vendor avs3 label
        // still reached this selector with the MStar component in
        // the list -- and a preferred-decoder name could move it
        // to the front -- opening the HAL that crashes
        // mediaserver. The guard covers AVS2 and AVS3 alike.
        if (mime.contains("avs2") || mime.contains("avs3")) {
            List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> safe = new ArrayList<>();
            for (androidx.media3.exoplayer.mediacodec.MediaCodecInfo info : infos) {
                // TCL/MStar OMX.MS.AVS2.Decoder crashes mediaserver in
                // MS_MFC_AVSDec_Init (owner capture 2026-12-26); never open
                // it. System-player route is not in this engine.
                if (isMStar(info.name)) {
                    Log.w(TAG, "AVS2/AVS3: MStar decoder " + info.name + " skipped (HAL crashes mediaserver)");
                    continue;
                }
                safe.add(info);
            }
            infos = safe;
        }
        if (infos.size() < 2) return infos;
        // Order: non-MStar hardware, MStar hardware, software. A
        // generic video/avs label can still be an AVS2/AVS3 stream
        // (unified decoder registration), and the selector only
        // sees the MIME type, not the kind; MStar must not be the
        // first component opened for it when another vendor
        // decoder exists. It stays in the list (decoder fallback)
        // because for AVS+ on TCL it is the decoder.
        List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> reordered =
                new ArrayList<>(infos.size());
        for (androidx.media3.exoplayer.mediacodec.MediaCodecInfo info : infos) {
            if (info.hardwareAccelerated && !isMStar(info.name)) reordered.add(info);
        }
        for (androidx.media3.exoplayer.mediacodec.MediaCodecInfo info : infos) {
            if (info.hardwareAccelerated && isMStar(info.name)) reordered.add(info);
        }
        for (androidx.media3.exoplayer.mediacodec.MediaCodecInfo info : infos) {
            if (!info.hardwareAccelerated) reordered.add(info);
        }
        return reordered;
    }

    // ------------------------------------------------------------------
    // TS payload readers
    // ------------------------------------------------------------------

    /**
     * TS payload reader factory: AVS PMT entries go to
     * {@link AvsElementaryReader}; everything else delegates to
     * {@link DefaultTsPayloadReaderFactory} unchanged.
     */
    static final class PayloadReaderFactory implements TsPayloadReader.Factory {

        private final DefaultTsPayloadReaderFactory delegate;

        PayloadReaderFactory(int flags, List<Format> subtitleFormats) {
            delegate = new DefaultTsPayloadReaderFactory(flags, subtitleFormats);
        }

        @Override
        public SparseArray<TsPayloadReader> createInitialPayloadReaders() {
            return delegate.createInitialPayloadReaders();
        }

        @Override
        @Nullable
        public TsPayloadReader createPayloadReader(int streamType, TsPayloadReader.EsInfo esInfo) {
            Kind kind = kindForPmt(streamType, esInfo.descriptorBytes);
            if (kind != null) {
                if (kindForStreamType(streamType) == null) {
                    Log.i(TAG, kind.label + ": PMT stream_type 0x"
                            + Integer.toHexString(streamType) + " named by registration descriptor");
                }
                return new PesReader(new AvsElementaryReader(kind, mimeFor(kind)));
            }
            return delegate.createPayloadReader(streamType, esInfo);
        }
    }

    /**
     * Extractors factory for progressive sources: replaces the delegate's
     * plain MPEG-TS extractor with one whose payload readers recognise AVS.
     * Other containers pass through unchanged. The delegate's TS settings
     * are not readable, so its defaults are repeated: single PMT and the
     * default timestamp search, as DefaultExtractorsFactory creates it.
     */
    static final class ExtractorsFactoryWrapper implements ExtractorsFactory {

        private final ExtractorsFactory delegate;
        private SubtitleParser.Factory subtitleParserFactory = new DefaultSubtitleParserFactory();
        private boolean textTrackTranscodingEnabled = true;

        ExtractorsFactoryWrapper(ExtractorsFactory delegate) {
            this.delegate = delegate;
        }

        @Override
        public Extractor[] createExtractors() {
            return wrap(delegate.createExtractors());
        }

        @Override
        public Extractor[] createExtractors(Uri uri, Map<String, List<String>> responseHeaders) {
            return wrap(delegate.createExtractors(uri, responseHeaders));
        }

        @Override
        public ExtractorsFactory setSubtitleParserFactory(SubtitleParser.Factory subtitleParserFactory) {
            this.subtitleParserFactory = subtitleParserFactory;
            delegate.setSubtitleParserFactory(subtitleParserFactory);
            return this;
        }

        @Override
        public ExtractorsFactory experimentalSetTextTrackTranscodingEnabled(boolean enabled) {
            textTrackTranscodingEnabled = enabled;
            delegate.experimentalSetTextTrackTranscodingEnabled(enabled);
            return this;
        }

        // No experimentalSetCodecsToParseWithinGopSampleDependencies here:
        // Media3 1.11.2's ExtractorsFactory no longer declares it (the
        // delegate keeps its H.264/H.265 default internally), so an
        // @Override of it does not compile against the public API.

        @Override
        public ExtractorsFactory setParseHagcMetadata(boolean parseHagcMetadata) {
            delegate.setParseHagcMetadata(parseHagcMetadata);
            return this;
        }

        private Extractor[] wrap(Extractor[] extractors) {
            boolean replaced = false;
            Extractor[] wrapped = new Extractor[extractors.length];
            for (int i = 0; i < extractors.length; i++) {
                if (extractors[i] instanceof TsExtractor) {
                    replaced = true;
                    int extractorFlags = textTrackTranscodingEnabled
                            ? 0 : TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA;
                    SubtitleParser.Factory parserFactory = textTrackTranscodingEnabled
                            ? subtitleParserFactory : SubtitleParser.Factory.UNSUPPORTED;
                    wrapped[i] = new TsExtractor(
                            TsExtractor.MODE_SINGLE_PMT, extractorFlags, parserFactory,
                            new TimestampAdjuster(0),
                            // Empty caption formats, as DefaultExtractorsFactory
                            // passes for progressive TS: a pre-emptive CEA-608
                            // format here would add a spurious text track to
                            // every ordinary progressive TS stream (that
                            // pre-emption is the HLS factory's behaviour, not
                            // the progressive one's).
                            new PayloadReaderFactory(0, List.of()),
                            TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES);
                } else {
                    wrapped[i] = extractors[i];
                }
            }
            return replaced ? wrapped : extractors;
        }
    }

    /**
     * HLS extractor factory whose MPEG-TS extractor recognises AVS. The TS
     * setup copies {@link DefaultHlsExtractorFactory} so live channels
     * behave as before; every other segment kind goes to it unchanged.
     */
    static final class HlsExtractorFactoryWrapper implements HlsExtractorFactory {

        private final DefaultHlsExtractorFactory fallback = new DefaultHlsExtractorFactory();
        private SubtitleParser.Factory subtitleParserFactory = new DefaultSubtitleParserFactory();
        private boolean parseSubtitlesDuringExtraction;

        @Override
        public HlsMediaChunkExtractor createExtractor(
                Uri uri, Format format, @Nullable List<Format> muxedCaptionFormats,
                TimestampAdjuster timestampAdjuster, Map<String, List<String>> responseHeaders,
                ExtractorInput sniffingExtractorInput, PlayerId playerId) throws IOException {
            TsExtractor extractor = createTsExtractor(format, muxedCaptionFormats, timestampAdjuster);
            boolean isTs;
            try {
                sniffingExtractorInput.resetPeekPosition();
                isTs = extractor.sniff(sniffingExtractorInput);
            } catch (EOFException e) {
                isTs = false;
            } finally {
                sniffingExtractorInput.resetPeekPosition();
            }
            if (isTs) return new ReusableTsChunkExtractor(extractor);
            // Not MPEG-TS: only TS carries AVS here, so Media3 decides.
            return fallback.createExtractor(uri, format, muxedCaptionFormats, timestampAdjuster,
                    responseHeaders, sniffingExtractorInput, playerId);
        }

        @Override
        public HlsExtractorFactory setSubtitleParserFactory(SubtitleParser.Factory subtitleParserFactory) {
            this.subtitleParserFactory = subtitleParserFactory;
            fallback.setSubtitleParserFactory(subtitleParserFactory);
            return this;
        }

        @Override
        public HlsExtractorFactory experimentalParseSubtitlesDuringExtraction(boolean parse) {
            parseSubtitlesDuringExtraction = parse;
            fallback.experimentalParseSubtitlesDuringExtraction(parse);
            return this;
        }

        // No experimentalSetCodecsToParseWithinGopSampleDependencies here:
        // Media3 1.11.2's HlsExtractorFactory no longer declares it, so an
        // @Override of it does not compile against the public API.

        @Override
        public Format getOutputTextFormat(Format sourceFormat) {
            return fallback.getOutputTextFormat(sourceFormat);
        }

        /** DefaultHlsExtractorFactory's MPEG-TS setup, with AVS payload readers. */
        private TsExtractor createTsExtractor(
                Format format, @Nullable List<Format> declaredCaptionFormats,
                TimestampAdjuster timestampAdjuster) {
            int flags = DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM;
            List<Format> captionFormats;
            if (declaredCaptionFormats != null) {
                flags |= DefaultTsPayloadReaderFactory.FLAG_OVERRIDE_CAPTION_DESCRIPTORS;
                captionFormats = declaredCaptionFormats;
            } else {
                captionFormats = List.of(new Format.Builder()
                        .setSampleMimeType(MimeTypes.APPLICATION_CEA608).build());
            }
            String codecs = format.codecs;
            if (!TextUtils.isEmpty(codecs)) {
                if (!MimeTypes.containsCodecsCorrespondingToMimeType(codecs, MimeTypes.AUDIO_AAC)) {
                    flags |= DefaultTsPayloadReaderFactory.FLAG_IGNORE_AAC_STREAM;
                }
                if (!MimeTypes.containsCodecsCorrespondingToMimeType(codecs, MimeTypes.VIDEO_H264)) {
                    flags |= DefaultTsPayloadReaderFactory.FLAG_IGNORE_H264_STREAM;
                }
            }
            int extractorFlags = 0;
            SubtitleParser.Factory parserFactory;
            if (parseSubtitlesDuringExtraction) {
                parserFactory = subtitleParserFactory;
            } else {
                extractorFlags |= TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA;
                parserFactory = SubtitleParser.Factory.UNSUPPORTED;
            }
            return new TsExtractor(
                    TsExtractor.MODE_HLS, extractorFlags, parserFactory, timestampAdjuster,
                    new PayloadReaderFactory(flags, captionFormats),
                    TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES);
        }
    }

    /** A reusable MPEG-TS extractor as an HLS chunk extractor. */
    private static final class ReusableTsChunkExtractor implements HlsMediaChunkExtractor {

        private final TsExtractor extractor;
        private final PositionHolder positionHolder = new PositionHolder();

        ReusableTsChunkExtractor(TsExtractor extractor) {
            this.extractor = extractor;
        }

        @Override
        public void init(ExtractorOutput extractorOutput) {
            extractor.init(extractorOutput);
        }

        @Override
        public boolean read(ExtractorInput extractorInput) throws IOException {
            return extractor.read(extractorInput, positionHolder) == Extractor.RESULT_CONTINUE;
        }

        @Override
        public boolean isPackedAudioExtractor() {
            return false;
        }

        @Override
        public boolean isReusable() {
            return true;
        }

        @Override
        public HlsMediaChunkExtractor recreate() {
            throw new IllegalStateException("A reusable TS extractor is never recreated");
        }

        @Override
        public void onTruncatedSegmentParsed() {
            extractor.seek(0, 0);
        }
    }

    // ------------------------------------------------------------------
    // AVS elementary stream
    // ------------------------------------------------------------------

    /** Start codes shared by AVS+, AVS2 and AVS3. */
    static final class StartCodes {

        static final int SEQUENCE_HEADER = 0xB0;
        static final int INTRA_PICTURE = 0xB3;
        static final int INTER_PICTURE = 0xB6;
        static final int EXTENSION = 0xB5;

        private StartCodes() {
        }

        /** Every {@code 00 00 01 xx} start code in data, as {offset, code} pairs. */
        static List<int[]> scan(byte[] data) {
            List<int[]> out = new ArrayList<>();
            int i = 0;
            while (i + 4 <= data.length) {
                if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                    out.add(new int[]{i, data[i + 3] & 0xFF});
                    i += 4;
                } else {
                    i++;
                }
            }
            return out;
        }

        static boolean has(byte[] data, int code) {
            for (int[] unit : scan(data)) if (unit[1] == code) return true;
            return false;
        }

        /**
         * Codec-specific data for csd-0: the sequence header plus the
         * extension units (0xB5) that immediately follow it, up to the first
         * picture or user-data unit. Several vendor decoders initialise
         * from csd-0 alone and never see the in-band extension units.
         * (0xB5 is an extension, never a keyframe; 0xB6 is an inter
         * picture, P or B, and is not flagged keyframe either.)
         */
        @Nullable
        static byte[] csdBytes(byte[] data) {
            List<int[]> codes = scan(data);
            int index = -1;
            for (int i = 0; i < codes.size(); i++) {
                if (codes.get(i)[1] == SEQUENCE_HEADER) {
                    index = i;
                    break;
                }
            }
            if (index < 0) return null;
            int end = data.length;
            for (int i = index + 1; i < codes.size(); i++) {
                if (codes.get(i)[1] != EXTENSION) {
                    end = codes.get(i)[0];
                    break;
                }
            }
            return Arrays.copyOfRange(data, codes.get(index)[0], end);
        }

        /** What an AVS sequence header says about the picture. */
        static final class Sequence {
            final int profile;
            final int level;
            final int width;
            final int height;
            final float frameRate;
            /** progressive_sequence: false for interlaced broadcast (AVS+ CAVS is usually 1080i). */
            final boolean progressive;

            Sequence(int profile, int level, int width, int height, float frameRate, boolean progressive) {
                this.profile = profile;
                this.level = level;
                this.width = width;
                this.height = height;
                this.frameRate = frameRate;
                this.progressive = progressive;
            }

            @Override
            public boolean equals(Object other) {
                if (!(other instanceof Sequence that)) return false;
                return profile == that.profile && level == that.level && width == that.width
                        && height == that.height && Float.compare(frameRate, that.frameRate) == 0
                        && progressive == that.progressive;
            }

            @Override
            public int hashCode() {
                return Arrays.hashCode(new int[]{profile, level, width, height,
                        Float.floatToIntBits(frameRate), progressive ? 1 : 0});
            }
        }

        private static final float[] FRAME_RATES = {
                0f, 24000f / 1001f, 24f, 25f, 30000f / 1001f, 30f, 50f, 60000f / 1001f, 60f,
                100f, 120f, 200f, 240f, 300f, 0f, 0f,
        };

        /**
         * The sequence header in data, if any. AVS+, AVS2 and AVS3 all lay
         * its head out the same: profile, level, progressive flag, width
         * and height (14 bits each), chroma format, sample precision,
         * aspect ratio, frame-rate code.
         */
        @Nullable
        static Sequence sequenceHeader(byte[] data) {
            return sequenceHeader(data, Kind.AVS_PLUS);
        }

        @Nullable
        static Sequence sequenceHeader(byte[] data, Kind kind) {
            int at = -1;
            for (int[] unit : scan(data)) {
                if (unit[1] == SEQUENCE_HEADER) {
                    at = unit[0];
                    break;
                }
            }
            if (at < 0) return null;
            int start = at + 4;
            if (start + (kind == Kind.AVS3 ? 9 : 8) > data.length) return null;
            BitReader bits = new BitReader(data, start);
            int profile = bits.read(8);
            int level = bits.read(8);
            boolean progressive = bits.read(1) != 0;
            // AVS2/AVS3 head layout differs from AVS+: parsing them as AVS+
            // gave nonsense sizes (3840x2160 sample -> width 10307).
            boolean fieldCoded = kind != Kind.AVS_PLUS && bits.read(1) != 0;
            if (kind == Kind.AVS3) bits.read(3); // library_picture_enable + reserved
            int width = bits.read(14);
            if (kind == Kind.AVS3) bits.read(1); // reserved
            int height = bits.read(14);
            if (width <= 0 || height <= 0) return null;
            bits.read(2); // chroma_format
            bits.read(3); // sample_precision
            if (kind != Kind.AVS_PLUS && profile == 0x22) bits.read(3); // encoding_precision
            if (kind == Kind.AVS3) bits.read(1); // reserved
            bits.read(4); // aspect_ratio
            float frameRate = FRAME_RATES[bits.read(4)];
            return new Sequence(profile, level, width, height, frameRate, progressive && !fieldCoded);
        }

        private static final class BitReader {
            private final byte[] data;
            private int bit;

            BitReader(byte[] data, int start) {
                this.data = data;
                bit = start * 8;
            }

            int read(int count) {
                int value = 0;
                for (int i = 0; i < count; i++) {
                    int b = bit / 8 < data.length ? data[bit / 8] : 0;
                    value = (value << 1) | ((b >> (7 - bit % 8)) & 1);
                    bit++;
                }
                return value;
            }
        }
    }

    /**
     * One AVS elementary stream from MPEG-TS, reassembled into access units
     * (one picture each) and handed to the box's decoder. A PES packet is
     * usually one picture, but AVS2 broadcast muxers also split a large
     * picture over several PES packets (same PTS, or none on the
     * continuation) and pack several pictures into one PES; feeding either
     * shape to a vendor decoder as-is gives sound and no picture. Pictures
     * are split on their start codes, continuations joined, and a picture
     * emitted when the next one starts (or the next PES carries a different
     * PTS). Units are never reordered: a sequence/extension/user-data unit
     * that follows picture data stays at the end of that picture's AU,
     * instead of being moved to the head of the next AU, where an AU
     * starting with an extension start code left AVS+ broadcast pictures
     * green. An interlaced sequence (AVS+ CAVS 1080i) codes one frame as
     * two field pictures, usually in one PES under one PTS; the pair is
     * kept in one AU, as feeding a vendor decoder a lone field also came
     * out green. The latest sequence header goes into the format as csd-0
     * (several vendor AVS decoders only initialise from codec-specific
     * data) and is prepended to any keyframe that arrives without one. The
     * format waits for the first sequence header, so the decoder is
     * configured with the real size; pictures before the first keyframe
     * are dropped, as they cannot be decoded anyway.
     */
    static final class AvsElementaryReader implements ElementaryStreamReader {

        /** Past this a PES packet is broken (or not one picture); dropped, not buffered. */
        private static final int MAX_PACKET_BYTES = 32 * 1024 * 1024;

        private final Kind kind;
        private final String mimeType;

        @Nullable private TrackOutput output;
        @Nullable private String formatId;
        @Nullable private StartCodes.Sequence sequence;
        @Nullable private byte[] sequenceBytes;
        private boolean formatEmitted;
        private boolean seenKeyframe;
        private long packetTimeUs = C.TIME_UNSET;
        private final ByteArrayOutputStream packet = new ByteArrayOutputStream();
        /** The current PES packet exceeded the size cap; drop it whole. */
        private boolean packetOverflow;
        /**
         * Trailing bytes of the last PES packet that are a prefix of a
         * start code ({@code 00}, {@code 00 00} or {@code 00 00 01}), held
         * back so a start code split across PES packets is still recognised
         * as one unit boundary instead of merging two pictures into one AU.
         */
        @Nullable private byte[] carry;
        /** Sequence header / extension / user data waiting to ride with the next picture. */
        @Nullable private ByteArrayOutputStream prefix;
        /** Prefix size at the last split-sequence-header parse attempt. */
        private int prefixParsedSize;
        /** The picture being assembled, its PTS and whether it is a keyframe. */
        @Nullable private ByteArrayOutputStream pending;
        private long pendingTimeUs = C.TIME_UNSET;
        private boolean pendingKeyframe;
        /** Picture headers in pending (2 for an interlaced field pair) and its PES serial. */
        private int pendingPictures;
        private long pendingPacket = -1;
        private long packetSerial;
        /** Last format actually emitted, so stuffing-only repeats do not restart the decoder. */
        @Nullable private StartCodes.Sequence emittedSequence;
        @Nullable private byte[] emittedCsd;
        /**
         * A format change whose sequence header arrived while the previous
         * AU was still pending; emitted only after that AU is output, so
         * the old AU is not tagged with the new format.
         */
        @Nullable private StartCodes.Sequence deferredFormat;
        /** PTS of the last picture started, for interpolating packed pictures / missing PTS. */
        private long lastPictureTimeUs = C.TIME_UNSET;

        AvsElementaryReader(Kind kind, String mimeType) {
            this.kind = kind;
            this.mimeType = mimeType;
        }

        @Override
        public void createTracks(ExtractorOutput extractorOutput, TsPayloadReader.TrackIdGenerator idGenerator) {
            idGenerator.generateNewId();
            formatId = idGenerator.getFormatId();
            output = extractorOutput.track(idGenerator.getTrackId(), C.TRACK_TYPE_VIDEO);
            // A sequence header seen before the track existed still has to
            // produce the format; emitFormat no longer marks it emitted
            // while output is null, and this covers the header arriving
            // only once, before createTracks.
            if (sequence != null) {
                deferredFormat = null;
                emitFormat(sequence);
            }
        }

        @Override
        public void seek() {
            packet.reset();
            packetOverflow = false;
            carry = null;
            prefix = null;
            prefixParsedSize = 0;
            pending = null;
            pendingTimeUs = C.TIME_UNSET;
            pendingKeyframe = false;
            pendingPictures = 0;
            pendingPacket = -1;
            lastPictureTimeUs = C.TIME_UNSET;
            seenKeyframe = false;
            packetTimeUs = C.TIME_UNSET;
        }

        @Override
        public void packetStarted(long pesTimeUs, int flags) {
            packet.reset();
            packetOverflow = false;
            packetSerial++;
            packetTimeUs = pesTimeUs;
            // A new PTS means the picture being assembled is complete. A
            // continuation PES repeats the PTS (or carries none), so it
            // must not flush a half picture to the decoder.
            if (pending != null && pesTimeUs != C.TIME_UNSET && pesTimeUs != pendingTimeUs) {
                flushPending();
            }
        }

        @Override
        public void consume(ParsableByteArray data) {
            int left = data.bytesLeft();
            if (left <= 0) return;
            if (packetOverflow || packet.size() + left > MAX_PACKET_BYTES) {
                // Drop the whole packet in packetFinished, not just its
                // tail: emitting the first MAX_PACKET_BYTES as if they were
                // a complete picture hands a truncated AU to the decoder.
                packetOverflow = true;
                data.skipBytes(left);
                return;
            }
            byte[] bytes = new byte[left];
            data.readBytes(bytes, 0, left);
            packet.write(bytes, 0, left);
        }

        @Override
        public void packetFinished() {
            packetFinished(false);
        }

        private void packetFinished(boolean endOfInput) {
            byte[] packetBytes = packet.toByteArray();
            packet.reset();
            if (packetOverflow) {
                packetOverflow = false;
                carry = null;
                prefix = null;
                prefixParsedSize = 0;
                pending = null;
                pendingPictures = 0;
                // The dropped packet may have carried the keyframe (or part
                // of it) later pictures reference; wait for the next intra.
                seenKeyframe = false;
                emitDeferredFormat();
                return;
            }
            byte[] data = packetBytes;
            if (carry != null) {
                data = new byte[carry.length + packetBytes.length];
                System.arraycopy(carry, 0, data, 0, carry.length);
                System.arraycopy(packetBytes, 0, data, carry.length, packetBytes.length);
                carry = null;
            }
            if (!endOfInput) {
                int hold = partialStartCodeSuffix(data);
                if (hold > 0) {
                    carry = Arrays.copyOfRange(data, data.length - hold, data.length);
                    data = Arrays.copyOf(data, data.length - hold);
                }
            }
            if (data.length == 0) return;
            discardOversizedPending();
            List<int[]> codes = StartCodes.scan(data);
            maybeUpdateSequence(data);
            if (codes.isEmpty()) {
                // No start code at all: raw continuation of the picture (or
                // of the prefix unit, e.g. a sequence header split across
                // PES packets) being assembled.
                if (pending != null) pending.write(data, 0, data.length);
                else appendPrefixContinuation(data, 0, data.length);
                finishPacket();
                return;
            }
            // Walk the units in stream order, never reordering them. Bytes
            // before the first start code continue the picture (or prefix
            // unit) being assembled.
            int lead = codes.get(0)[0];
            if (lead > 0) {
                if (pending != null) pending.write(data, 0, lead);
                else appendPrefixContinuation(data, 0, lead);
            }
            boolean firstPictureInPacket = true;
            for (int index = 0; index < codes.size(); index++) {
                int offset = codes.get(index)[0];
                int code = codes.get(index)[1];
                int end = index + 1 < codes.size() ? codes.get(index + 1)[0] : data.length;
                if (code == StartCodes.INTRA_PICTURE || code == StartCodes.INTER_PICTURE) {
                    // Interlaced field pair: the second field of a frame
                    // arrives in the same PES (or a PES repeating the frame
                    // PTS) and belongs in the same AU.
                    ByteArrayOutputStream current = pending;
                    boolean fieldPair = current != null && sequence != null && !sequence.progressive
                            && pendingPictures == 1
                            && (pendingPacket == packetSerial
                            || (packetTimeUs != C.TIME_UNSET && packetTimeUs == pendingTimeUs));
                    if (fieldPair) {
                        writePrefixTo(current);
                        prefix = null;
                        current.write(data, offset, end - offset);
                        pendingPictures++;
                        if (code == StartCodes.INTRA_PICTURE) pendingKeyframe = true;
                    } else {
                        flushPending();
                        long timeUs;
                        if (firstPictureInPacket && packetTimeUs != C.TIME_UNSET) {
                            timeUs = packetTimeUs;
                        } else if (lastPictureTimeUs != C.TIME_UNSET) {
                            timeUs = lastPictureTimeUs + frameDurationUs();
                        } else {
                            timeUs = packetTimeUs;
                        }
                        lastPictureTimeUs = timeUs;
                        ByteArrayOutputStream next = new ByteArrayOutputStream();
                        writePrefixTo(next);
                        next.write(data, offset, end - offset);
                        pending = next;
                        prefix = null;
                        pendingTimeUs = timeUs;
                        pendingKeyframe = code == StartCodes.INTRA_PICTURE;
                        pendingPictures = 1;
                        pendingPacket = packetSerial;
                    }
                    firstPictureInPacket = false;
                } else if (pending != null) {
                    pending.write(data, offset, end - offset);
                } else {
                    appendPrefix(data, offset, end - offset);
                }
            }
            finishPacket();
        }

        /** Length of the trailing partial start code in data (0-3), to hold for the next PES. */
        private static int partialStartCodeSuffix(byte[] data) {
            int length = data.length;
            if (length >= 3 && data[length - 3] == 0 && data[length - 2] == 0
                    && data[length - 1] == 1) {
                return 3;
            }
            if (length >= 2 && data[length - 2] == 0 && data[length - 1] == 0) return 2;
            if (length >= 1 && data[length - 1] == 0) return 1;
            return 0;
        }

        private void finishPacket() {
            discardOversizedPending();
            // A first sequence header split across PES packets only becomes
            // parseable once its continuation has joined the prefix; the
            // packet that carried its start code could not emit the format.
            // Reparse only once the prefix has at least doubled, so a stream
            // of non-picture units with no sequence header does not copy and
            // rescan the whole prefix on every packet (flushPending parses
            // the assembled AU once, which covers the remaining cases).
            if (prefix == null) {
                prefixParsedSize = 0;
            } else if (!formatEmitted
                    && (prefixParsedSize == 0 || prefix.size() >= prefixParsedSize * 2)) {
                prefixParsedSize = prefix.size();
                maybeUpdateSequence(prefix.toByteArray());
            }
        }

        private void discardOversizedPending() {
            if (pending == null || pending.size() <= MAX_PACKET_BYTES) return;
            // Continuations joined across PES packets are not bounded by
            // the per-packet cap; a stream with no picture boundary would
            // otherwise buffer without limit. Drop the AU and wait for the
            // next intra picture, which later pictures may reference.
            pending = null;
            pendingPictures = 0;
            seenKeyframe = false;
            emitDeferredFormat();
        }

        private void appendPrefix(byte[] data, int offset, int length) {
            if (prefix == null) prefix = new ByteArrayOutputStream();
            if (prefix.size() + length > MAX_PACKET_BYTES) {
                prefix = null;
                return;
            }
            prefix.write(data, offset, length);
        }

        /** Continuation bytes only join a prefix unit that already started. */
        private void appendPrefixContinuation(byte[] data, int offset, int length) {
            if (prefix != null) appendPrefix(data, offset, length);
        }

        private void writePrefixTo(ByteArrayOutputStream out) {
            if (prefix == null) return;
            byte[] bytes = prefix.toByteArray();
            out.write(bytes, 0, bytes.length);
        }

        private void maybeUpdateSequence(byte[] data) {
            StartCodes.Sequence seq = StartCodes.sequenceHeader(data, kind);
            if (seq == null) return;
            byte[] bytes = StartCodes.csdBytes(data);
            // The unit runs to the next start code, so it can carry a
            // varying amount of stuffing (0x80 / zero bytes) from one
            // GOP to the next. That is not a format change: re-emitting
            // the format for it restarted the vendor decoder every GOP
            // and flashed green. Compare with the stuffing trimmed
            // (the csd itself is kept as first seen, untrimmed).
            if (!seq.equals(sequence)
                    || !Arrays.equals(trimmed(bytes), trimmed(sequenceBytes))) {
                sequence = seq;
                if (bytes != null) sequenceBytes = bytes;
                if (formatEmitted && pending != null) deferredFormat = seq;
                else emitFormat(seq);
            }
        }

        @Override
        public void endOfInputReached() {
            packetFinished(true);
            flushPending();
        }

        private long frameDurationUs() {
            float rate = sequence != null ? sequence.frameRate : 0f;
            return rate > 0f ? (long) (1_000_000f / rate) : 40_000L;
        }

        private void flushPending() {
            ByteArrayOutputStream current = pending;
            if (current == null) return;
            pending = null;
            pendingPictures = 0;
            if (current.size() > MAX_PACKET_BYTES) {
                seenKeyframe = false;
                emitDeferredFormat();
                return;
            }
            byte[] sample = current.toByteArray();
            if (!formatEmitted) {
                // The sequence header may have been split across PES packets
                // and only become parseable inside the assembled AU.
                maybeUpdateSequence(sample);
            }
            if (!formatEmitted) return; // No sequence header yet: size unknown, wait for a keyframe.
            if (output == null) return;
            if (!pendingKeyframe && !seenKeyframe) {
                emitDeferredFormat();
                return;
            }
            if (pendingKeyframe) seenKeyframe = true;
            // A keyframe without its sequence header cannot start a vendor
            // decoder; the header may have ridden with an earlier (dropped)
            // picture, so put the latest one back.
            byte[] header = sequenceBytes;
            if (pendingKeyframe && header != null
                    && !StartCodes.has(sample, StartCodes.SEQUENCE_HEADER)) {
                byte[] joined = new byte[header.length + sample.length];
                System.arraycopy(header, 0, joined, 0, header.length);
                System.arraycopy(sample, 0, joined, header.length, sample.length);
                sample = joined;
            }
            TrackOutput track = output;
            if (track == null) return;
            // PesReader hands us PTS only; AUs go out in decode order with
            // their presentation times, B-pictures included, which is what
            // MediaCodec expects. A picture whose PES carried no PTS steps
            // from the last one.
            long timeUs = pendingTimeUs != C.TIME_UNSET ? pendingTimeUs
                    : lastPictureTimeUs != C.TIME_UNSET
                    ? lastPictureTimeUs + frameDurationUs() : C.TIME_UNSET;
            track.sampleData(new ParsableByteArray(sample), sample.length);
            track.sampleMetadata(timeUs,
                    pendingKeyframe ? C.BUFFER_FLAG_KEY_FRAME : 0,
                    sample.length, 0, null);
            emitDeferredFormat();
        }

        private void emitDeferredFormat() {
            StartCodes.Sequence deferred = deferredFormat;
            if (deferred == null || output == null) return;
            deferredFormat = null;
            emitFormat(deferred);
        }

        /** bytes without trailing stuffing (0x00 / 0x80), for change detection only. */
        private static byte[] trimmed(@Nullable byte[] bytes) {
            if (bytes == null) return new byte[0];
            int end = bytes.length;
            while (end > 0 && (bytes[end - 1] == 0 || bytes[end - 1] == (byte) 0x80)) end--;
            return Arrays.copyOf(bytes, end);
        }

        private void emitFormat(StartCodes.Sequence seq) {
            if (output == null) return;
            // Never re-emit an unchanged format: ExoPlayer reconfigures
            // (restarts) the decoder for it, a green flash on vendor AVS.
            byte[] csd = trimmed(sequenceBytes);
            if (seq.equals(emittedSequence) && Arrays.equals(csd, emittedCsd)) return;
            emittedSequence = seq;
            emittedCsd = csd;
            formatEmitted = true;
            Format.Builder builder = new Format.Builder()
                    .setId(formatId)
                    .setLabel(kind.label)
                    .setContainerMimeType(MimeTypes.VIDEO_MP2T)
                    .setSampleMimeType(mimeType)
                    .setWidth(seq.width)
                    .setHeight(seq.height)
                    .setMaxInputSize(Math.max(1, seq.width * seq.height / 2));
            if (seq.frameRate > 0) builder.setFrameRate(seq.frameRate);
            // csd-0: several vendor AVS decoders initialise only from
            // codec-specific data and ignore an in-band sequence header.
            if (sequenceBytes != null) builder.setInitializationData(List.of(sequenceBytes));
            output.format(builder.build());
        }
    }
}
