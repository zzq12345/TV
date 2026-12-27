package com.fongmi.android.tv.player;

import androidx.annotation.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Interlaced/progressive identification for live TV, modelled on
 * FFmpeg's idet filter but without touching decoded frames: idet
 * accumulates per-frame field-difference statistics into
 * TFF/BFF/Progressive/Undetermined counters; here the counters are
 * fed by bitstream flags (H.264 SPS frame_mbs_only_flag, HEVC SPS
 * progressive/interlaced source flags, MPEG-2 sequence extension
 * progressive_sequence, AVS sequence header), track/channel labels
 * ("1080i", "720p", ...) and weak dimension/frame-rate evidence,
 * observed repeatedly as track formats arrive. Live playback is
 * hardware-decoded, so no software per-frame analysis ever runs;
 * a confident interlaced verdict only asks the hardware path
 * (Exo tunneling / system-native / mpv hwdec) to deinterlace.
 *
 * Voting is deliberately conservative: UNDETERMINED never enables
 * anything. A single weak signal (a label alone, 1080 height at
 * 25 fps alone, frame_mbs_only_flag=0 alone -- MBAFF progressive
 * content also clears it) stays under the threshold; explicit
 * sequence-header flags (AVS/MPEG-2/HEVC) or two agreeing signals
 * (e.g. frame_mbs_only_flag=0 at 1080@25, the classic 1080i50
 * broadcast shape) cross it. 1080p50/720p/4K collect progressive
 * evidence instead and never trip the interlaced side.
 *
 * Pure logic, no Android dependencies, so it is unit-testable.
 */
public final class InterlaceDetector {

    public enum Verdict {
        /** Interlaced, top field first. */
        TFF,
        /** Interlaced, bottom field first. */
        BFF,
        /** Interlaced, field order not signalled; hardware picks. */
        INTERLACED,
        PROGRESSIVE,
        UNDETERMINED
    }

    // idet-style counters (weighted votes, not frame counts).
    private int interlacedVotes;
    private int progressiveVotes;
    private int tffVotes;
    private int bffVotes;
    private int observations;
    /** Repeat confirmations per evidence source, capped (see add). */
    private final Map<String, Integer> seen = new HashMap<>();

    private static final int INTERLACED_THRESHOLD = 60;
    private static final int PROGRESSIVE_THRESHOLD = 60;
    private static final int MARGIN = 20;
    // Capped well below the gap between the strongest weak signal
    // (frame_mbs_only_flag=0, 50) and the threshold (60): repeats
    // confirm, they never promote a lone weak signal.
    private static final int REPEAT_BONUS_CAP = 6;

    public void reset() {
        interlacedVotes = progressiveVotes = tffVotes = bffVotes = observations = 0;
        seen.clear();
    }

    /**
     * Add one evidence source. The first sighting counts at full
     * weight; repeats of the same source (the same format reported
     * again on the next tracks change, idet's next frame) add a
     * small capped bonus, so one repeated weak signal can never
     * inflate itself over the threshold.
     */
    private void add(String source, int interlaced, int progressive, int tff, int bff) {
        if (interlaced == 0 && progressive == 0 && tff == 0 && bff == 0) return;
        observations++;
        int repeats = seen.merge(source, 1, Integer::sum) - 1;
        if (repeats == 0) {
            interlacedVotes += interlaced;
            progressiveVotes += progressive;
            tffVotes += tff;
            bffVotes += bff;
        } else if (repeats * 2 <= REPEAT_BONUS_CAP) {
            // +2 per repeat, capped: confirmation, not new evidence.
            if (interlaced > progressive) interlacedVotes += 2;
            else if (progressive > interlaced) progressiveVotes += 2;
            if (tff > bff) tffVotes += 2;
            else if (bff > tff) bffVotes += 2;
        }
    }

    public Verdict verdict() {
        if (interlacedVotes >= INTERLACED_THRESHOLD
                && interlacedVotes > progressiveVotes + MARGIN) {
            if (tffVotes > bffVotes + MARGIN) return Verdict.TFF;
            if (bffVotes > tffVotes + MARGIN) return Verdict.BFF;
            return Verdict.INTERLACED;
        }
        if (progressiveVotes >= PROGRESSIVE_THRESHOLD
                && progressiveVotes > interlacedVotes + MARGIN) {
            return Verdict.PROGRESSIVE;
        }
        return Verdict.UNDETERMINED;
    }

    public boolean isInterlaced() {
        Verdict verdict = verdict();
        return verdict == Verdict.TFF || verdict == Verdict.BFF || verdict == Verdict.INTERLACED;
    }

    /** Log-safe one-line summary (no URL, no label text). */
    public String summary() {
        return "verdict=" + verdict() + " interlacedVotes=" + interlacedVotes
                + " progressiveVotes=" + progressiveVotes
                + " tffVotes=" + tffVotes + " bffVotes=" + bffVotes
                + " observations=" + observations;
    }

    // ---- Evidence intake -------------------------------------------------

    /**
     * Feed one selected video track. {@code initializationData} is
     * Format.initializationData (csd-0...), {@code label} the track
     * label and/or channel name, dimensions/frameRate as reported
     * by the extractor (frameRate <= 0 when unknown).
     */
    public void observe(@Nullable String sampleMimeType, @Nullable String codecs,
                        @Nullable List<byte[]> initializationData, @Nullable String label,
                        int width, int height, float frameRate) {
        observeBitstream(sampleMimeType, codecs, initializationData);
        observeLabel(label);
        observeShape(width, height, frameRate);
    }

    public void observeBitstream(@Nullable String sampleMimeType, @Nullable String codecs,
                                 @Nullable List<byte[]> initializationData) {
        if (initializationData == null) return;
        String mime = sampleMimeType == null ? "" : sampleMimeType.toLowerCase(Locale.ROOT);
        String codec = codecs == null ? "" : codecs.toLowerCase(Locale.ROOT);
        for (byte[] csd : initializationData) {
            if (csd == null || csd.length == 0) continue;
            if (mime.contains("avc") || codec.startsWith("avc")) observeAvc(csd);
            else if (mime.contains("hevc") || mime.contains("h265") || codec.startsWith("hev") || codec.startsWith("hvc")) observeHevc(csd);
            else if (mime.contains("mp2v") || mime.contains("mpeg2") || codec.startsWith("mp4v")) observeMpeg2(csd);
            else if (mime.contains("avs") || mime.contains("cavs")) observeAvs(csd, mime);
        }
    }

    private static final Pattern LABEL_INTERLACED = Pattern.compile(
            "(?i)(?:^|[^0-9])(?:1080|576|480|720)i(?:[^a-z0-9]|$)|interlaced|隔行");
    private static final Pattern LABEL_PROGRESSIVE = Pattern.compile(
            "(?i)(?:^|[^0-9])(?:4320|2160|1440|1080|720|576|480)p(?:[^a-z0-9]|$)|progressive|逐行");

    public void observeLabel(@Nullable String label) {
        if (label == null || label.isEmpty()) return;
        boolean interlaced = LABEL_INTERLACED.matcher(label).find();
        boolean progressive = LABEL_PROGRESSIVE.matcher(label).find();
        // A label naming both ("1080i/1080p" quality lists) says
        // nothing about this stream; count neither side.
        if (interlaced == progressive) return;
        if (interlaced) add("label", 40, 0, 0, 0);
        else add("label", 0, 40, 0, 0);
    }

    /**
     * Weak shape evidence. Broadcast interlace lives at
     * 1080@25/29.97 (1080i50/60 reported at frame rate), 576@25 and
     * 480@29.97; 720-line, >=48 fps and 4K shapes are progressive
     * in practice. Shape alone (max 50) never crosses the
     * threshold -- it only corroborates a flag or a label, and a
     * progressive shape vetoes a lone frame_mbs_only_flag=0.
     */
    public void observeShape(int width, int height, float frameRate) {
        if (height <= 0) return;
        boolean rate25 = frameRate > 23f && frameRate < 26f;
        boolean rate30 = frameRate > 28f && frameRate < 31f;
        if (frameRate >= 47f) add("shape", 0, 40, 0, 0);
        else if (height >= 1440) add("shape", 0, 50, 0, 0);
        else if (height == 720 || height == 540 && width >= 1280) {
            // 720p broadcast; 1920x540 is one field of 1080i
            // reported as a frame by some extractors -- the width
            // separates the two, handled below.
            if (height == 720) add("shape", 0, 30, 0, 0);
            else add("shape", 40, 0, 0, 0);
        } else if (height == 1080 && (rate25 || rate30)) add("shape", 25, 0, 0, 0);
        else if (height == 576 && rate25) add("shape", 25, 0, 0, 0);
        else if (height == 480 && rate30) add("shape", 20, 0, 0, 0);
        else if (height == 288 && rate25) add("shape", 20, 0, 0, 0);
    }

    // ---- Bitstream flags -------------------------------------------------

    /** H.264 SPS frame_mbs_only_flag. */
    private void observeAvc(byte[] csd) {
        Boolean frameMbsOnly = avcFrameMbsOnly(csd);
        if (frameMbsOnly == null) return;
        // frame_mbs_only=1 is definitive progressive. =0 means the
        // stream may carry fields (PAFF/MBAFF): broadcast 1080i
        // always clears it, but so does MBAFF progressive content,
        // so it needs shape/label corroboration to cross.
        if (frameMbsOnly) add("avc-sps", 0, 70, 0, 0);
        else add("avc-sps", 50, 0, 0, 0);
    }

    /** HEVC SPS general_progressive/interlaced_source_flag. */
    private void observeHevc(byte[] csd) {
        int[] flags = hevcSourceFlags(csd);
        if (flags == null) return;
        boolean progressive = flags[0] != 0;
        boolean interlaced = flags[1] != 0;
        // Both clear is the common "unspecified" encoding: no vote.
        if (interlaced && !progressive) add("hevc-sps", 80, 0, 0, 0);
        else if (progressive && !interlaced) add("hevc-sps", 0, 80, 0, 0);
    }

    /** MPEG-2 sequence extension progressive_sequence (+ picture ext). */
    private void observeMpeg2(byte[] csd) {
        Boolean progressive = mpeg2ProgressiveSequence(csd);
        if (progressive != null) {
            if (progressive) add("mpeg2-seq", 0, 80, 0, 0);
            else add("mpeg2-seq", 80, 0, 0, 0);
        }
        int[] picture = mpeg2PictureExtension(csd);
        if (picture != null) {
            // picture_structure: 1 top field, 2 bottom field, 3 frame.
            if (picture[0] == 1) add("mpeg2-pic", 40, 0, 40, 0);
            else if (picture[0] == 2) add("mpeg2-pic", 40, 0, 0, 40);
            else if (picture[0] == 3 && picture[2] == 0) {
                // Frame picture, progressive_frame=0: interlaced
                // frame; top_field_first gives the order.
                add("mpeg2-pic", 40, 0, picture[1] != 0 ? 40 : 0, picture[1] != 0 ? 0 : 40);
            } else if (picture[0] == 3) add("mpeg2-pic", 0, 40, 0, 0);
        }
    }

    /** AVS/AVS+/AVS2/AVS3 sequence header progressive_sequence. */
    private void observeAvs(byte[] csd, String mime) {
        Boolean progressive = avsProgressive(csd, mime.contains("avs2") || mime.contains("avs3"));
        if (progressive == null) return;
        // Explicit sequence flag, same layout AvsHardware parses:
        // AVS+ CAVS broadcast is usually 1080i (progressive=0).
        if (progressive) add("avs-seq", 0, 80, 0, 0);
        else add("avs-seq", 80, 0, 0, 0);
    }

    // ---- Parsers (package-private static for tests) ----------------------

    /** frame_mbs_only_flag from an avcC / Annex-B / raw-NAL csd, or null. */
    @Nullable
    static Boolean avcFrameMbsOnly(byte[] csd) {
        byte[] sps = findNal(csd, 7, false);
        if (sps == null || sps.length < 4) return null;
        try {
            BitReader bits = new BitReader(unescape(sps), 1); // skip NAL header
            int profile = bits.read(8);
            bits.read(16); // constraint flags + level_idc
            bits.ue(); // seq_parameter_set_id
            if (profile == 100 || profile == 110 || profile == 122 || profile == 244
                    || profile == 44 || profile == 83 || profile == 86 || profile == 118
                    || profile == 128 || profile == 138 || profile == 139
                    || profile == 134 || profile == 135) {
                int chroma = bits.ue();
                if (chroma == 3) bits.read(1); // separate_colour_plane_flag
                bits.ue(); // bit_depth_luma_minus8
                bits.ue(); // bit_depth_chroma_minus8
                bits.read(1); // qpprime_y_zero_transform_bypass_flag
                if (bits.read(1) != 0) { // seq_scaling_matrix_present_flag
                    int lists = chroma != 3 ? 8 : 12;
                    for (int i = 0; i < lists; i++) {
                        if (bits.read(1) != 0) skipScalingList(bits, i < 6 ? 16 : 64);
                    }
                }
            }
            bits.ue(); // log2_max_frame_num_minus4
            int pocType = bits.ue();
            if (pocType == 0) bits.ue();
            else if (pocType == 1) {
                bits.read(1); // delta_pic_order_always_zero_flag
                bits.se();
                bits.se();
                int cycle = bits.ue();
                for (int i = 0; i < cycle; i++) bits.se();
            }
            bits.ue(); // max_num_ref_frames
            bits.read(1); // gaps_in_frame_num_value_allowed_flag
            bits.ue(); // pic_width_in_mbs_minus1
            bits.ue(); // pic_height_in_map_units_minus1
            return bits.read(1) != 0; // frame_mbs_only_flag
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void skipScalingList(BitReader bits, int size) {
        int lastScale = 8;
        int nextScale = 8;
        for (int i = 0; i < size; i++) {
            if (nextScale != 0) {
                int delta = bits.se();
                nextScale = (lastScale + delta + 256) % 256;
            }
            lastScale = nextScale == 0 ? lastScale : nextScale;
        }
    }

    /** {progressive_source, interlaced_source} from HEVC SPS, or null. */
    @Nullable
    static int[] hevcSourceFlags(byte[] csd) {
        byte[] sps = findNal(csd, 33, true);
        if (sps == null || sps.length < 4) return null;
        try {
            BitReader bits = new BitReader(unescape(sps), 2); // skip NAL header
            bits.read(4); // sps_video_parameter_set_id
            bits.read(3); // sps_max_sub_layers_minus1
            bits.read(1); // sps_temporal_id_nesting_flag
            // profile_tier_level(general): profile_space, tier, profile_idc,
            // compatibility flags, then the source flags.
            bits.read(2 + 1 + 5 + 32);
            int progressive = bits.read(1);
            int interlaced = bits.read(1);
            return new int[]{progressive, interlaced};
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** MPEG-2 progressive_sequence, or null when no sequence extension. */
    @Nullable
    static Boolean mpeg2ProgressiveSequence(byte[] csd) {
        int at = findStartCode(csd, 0xB5, 1);
        if (at < 0) return null;
        try {
            BitReader bits = new BitReader(csd, at + 4);
            if (bits.read(4) != 1) return null; // sequence extension id
            bits.read(8); // profile_and_level_indication
            return bits.read(1) != 0; // progressive_sequence
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** {picture_structure, top_field_first, progressive_frame}, or null. */
    @Nullable
    static int[] mpeg2PictureExtension(byte[] csd) {
        int at = findStartCode(csd, 0xB5, 8);
        if (at < 0) return null;
        try {
            BitReader bits = new BitReader(csd, at + 4);
            if (bits.read(4) != 8) return null; // picture coding extension id
            bits.read(16); // f_code[0..3]
            bits.read(2); // intra_dc_precision
            int structure = bits.read(2);
            int topFieldFirst = bits.read(1);
            bits.read(1 + 1 + 1 + 1 + 1 + 1 + 1); // frame_pred..chroma_420_type
            int progressiveFrame = bits.read(1);
            return new int[]{structure, topFieldFirst, progressiveFrame};
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** AVS sequence-header progressive flag, or null. */
    @Nullable
    static Boolean avsProgressive(byte[] csd, boolean fieldCodedKind) {
        int at = findStartCode(csd, 0xB0, -1);
        if (at < 0 || at + 7 > csd.length) return null;
        BitReader bits = new BitReader(csd, at + 4);
        bits.read(16); // profile + level
        boolean progressive = bits.read(1) != 0;
        // AVS2/AVS3 lay field_coded right after progressive_sequence
        // (same head layout AvsHardware.Sequence parses).
        boolean fieldCoded = fieldCodedKind && bits.read(1) != 0;
        return progressive && !fieldCoded;
    }

    /** Offset of 00 00 01 {@code code} whose extension id matches, or -1. */
    private static int findStartCode(byte[] data, int code, int extensionId) {
        for (int i = 0; i + 4 <= data.length; i++) {
            if (data[i] != 0 || data[i + 1] != 0 || data[i + 2] != 1 || (data[i + 3] & 0xFF) != code) continue;
            if (extensionId < 0) return i;
            if (i + 4 < data.length && (data[i + 4] >> 4 & 0xF) == extensionId) return i;
        }
        return -1;
    }

    /**
     * NAL unit of {@code type} from an Annex-B stream, an avcC/hvcC
     * configuration record, or a bare NAL. AVC type is the low 5
     * bits of byte 0; HEVC type is bits 1..6 of byte 0.
     */
    @Nullable
    private static byte[] findNal(byte[] csd, int type, boolean hevc) {
        // Annex-B start codes.
        for (int i = 0; i + 4 <= csd.length; i++) {
            if (csd[i] != 0 || csd[i + 1] != 0) continue;
            int header = -1;
            if (csd[i + 2] == 1) header = i + 3;
            else if (i + 4 < csd.length && csd[i + 2] == 0 && csd[i + 3] == 1) header = i + 4;
            if (header < 0 || header >= csd.length) continue;
            if (nalType(csd[header], hevc) != type) continue;
            int end = csd.length;
            for (int j = header + 1; j + 3 <= csd.length; j++) {
                if (csd[j] == 0 && csd[j + 1] == 0 && (csd[j + 2] == 1
                        || j + 4 <= csd.length && csd[j + 2] == 0 && csd[j + 3] == 1)) {
                    end = j;
                    break;
                }
            }
            return slice(csd, header, end);
        }
        // Configuration record (avcC version 1 / hvcC version 1).
        if (csd.length > 7 && csd[0] == 1) {
            byte[] fromRecord = hevc ? findNalHvcC(csd, type) : findNalAvcC(csd, type);
            if (fromRecord != null) return fromRecord;
        }
        // Bare NAL unit.
        if (csd.length > 0 && nalType(csd[0], hevc) == type) return csd;
        return null;
    }

    private static int nalType(byte header, boolean hevc) {
        return hevc ? (header >> 1) & 0x3F : header & 0x1F;
    }

    @Nullable
    private static byte[] findNalAvcC(byte[] csd, int type) {
        // version, profile, compat, level, lengthSize, numSPS, then
        // length-prefixed SPS units, then numPPS + PPS units.
        int at = 5;
        if (at >= csd.length) return null;
        int numSps = csd[at++] & 0x1F;
        for (int i = 0; i < numSps; i++) {
            byte[] nal = readLengthPrefixed(csd, at);
            if (nal == null) return null;
            at += 2 + nal.length;
            if (nal.length > 0 && nalType(nal[0], false) == type) return nal;
        }
        if (at >= csd.length) return null;
        int numPps = csd[at++] & 0xFF;
        for (int i = 0; i < numPps; i++) {
            byte[] nal = readLengthPrefixed(csd, at);
            if (nal == null) return null;
            at += 2 + nal.length;
            if (nal.length > 0 && nalType(nal[0], false) == type) return nal;
        }
        return null;
    }

    @Nullable
    private static byte[] findNalHvcC(byte[] csd, int type) {
        // Fixed 23-byte header ending in numOfArrays, then arrays of
        // (completeness|nal_unit_type, numNalus, length-prefixed NALs).
        int at = 22;
        if (at >= csd.length) return null;
        int arrays = csd[at++] & 0xFF;
        for (int a = 0; a < arrays; a++) {
            if (at + 3 > csd.length) return null;
            int arrayType = csd[at++] & 0x3F;
            int numNalus = ((csd[at] & 0xFF) << 8) | (csd[at + 1] & 0xFF);
            at += 2;
            for (int i = 0; i < numNalus; i++) {
                byte[] nal = readLengthPrefixed(csd, at);
                if (nal == null) return null;
                at += 2 + nal.length;
                if (arrayType == type) return nal;
            }
        }
        return null;
    }

    @Nullable
    private static byte[] readLengthPrefixed(byte[] data, int at) {
        if (at + 2 > data.length) return null;
        int length = ((data[at] & 0xFF) << 8) | (data[at + 1] & 0xFF);
        if (length <= 0 || at + 2 + length > data.length) return null;
        return slice(data, at + 2, at + 2 + length);
    }

    private static byte[] slice(byte[] data, int from, int to) {
        byte[] out = new byte[to - from];
        System.arraycopy(data, from, out, 0, out.length);
        return out;
    }

    /** Remove emulation-prevention bytes (00 00 03 -> 00 00). */
    private static byte[] unescape(byte[] nal) {
        byte[] out = new byte[nal.length];
        int n = 0;
        int zeros = 0;
        for (byte b : nal) {
            if (zeros >= 2 && b == 3) {
                zeros = 0;
                continue;
            }
            out[n++] = b;
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return slice(out, 0, n);
    }

    private static final class BitReader {
        private final byte[] data;
        private int bit;

        BitReader(byte[] data, int byteOffset) {
            this.data = data;
            this.bit = byteOffset * 8;
        }

        int read(int count) {
            int value = 0;
            for (int i = 0; i < count; i++) {
                if (bit / 8 >= data.length) throw new IndexOutOfBoundsException("csd truncated");
                value = (value << 1) | ((data[bit / 8] >> (7 - bit % 8)) & 1);
                bit++;
            }
            return value;
        }

        int ue() {
            int zeros = 0;
            while (read(1) == 0) {
                if (++zeros > 31) throw new IllegalArgumentException("Exp-Golomb too long");
            }
            return (1 << zeros) - 1 + (zeros == 0 ? 0 : read(zeros));
        }

        int se() {
            int codeNum = ue();
            return (codeNum & 1) != 0 ? (codeNum + 1) / 2 : -codeNum / 2;
        }
    }
}
