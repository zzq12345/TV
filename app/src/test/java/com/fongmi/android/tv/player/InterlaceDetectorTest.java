package com.fongmi.android.tv.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fongmi.android.tv.player.InterlaceDetector.Verdict;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.util.List;

public class InterlaceDetectorTest {

    // ---- Bitstream flag parsing -------------------------------------------

    @Test
    public void avcSpsFrameMbsOnlyParsed() {
        assertEquals(Boolean.TRUE, InterlaceDetector.avcFrameMbsOnly(avcCsd(true)));
        assertEquals(Boolean.FALSE, InterlaceDetector.avcFrameMbsOnly(avcCsd(false)));
        assertNull(InterlaceDetector.avcFrameMbsOnly(new byte[]{1, 2, 3}));
    }

    @Test
    public void hevcSourceFlagsParsed() {
        int[] interlaced = InterlaceDetector.hevcSourceFlags(hevcCsd(false, true));
        assertEquals(0, interlaced[0]);
        assertEquals(1, interlaced[1]);
        int[] unspecified = InterlaceDetector.hevcSourceFlags(hevcCsd(false, false));
        assertEquals(0, unspecified[0]);
        assertEquals(0, unspecified[1]);
    }

    @Test
    public void mpeg2SequenceAndPictureExtensionParsed() {
        assertEquals(Boolean.FALSE, InterlaceDetector.mpeg2ProgressiveSequence(mpeg2Csd(false, 3, true, false)));
        assertEquals(Boolean.TRUE, InterlaceDetector.mpeg2ProgressiveSequence(mpeg2Csd(true, 3, true, true)));
        int[] picture = InterlaceDetector.mpeg2PictureExtension(mpeg2Csd(false, 3, true, false));
        assertEquals(3, picture[0]);
        assertEquals(1, picture[1]); // top_field_first
        assertEquals(0, picture[2]); // progressive_frame
    }

    @Test
    public void avsSequenceProgressiveParsed() {
        assertEquals(Boolean.FALSE, InterlaceDetector.avsProgressive(avsCsd(false, false), false));
        assertEquals(Boolean.TRUE, InterlaceDetector.avsProgressive(avsCsd(true, false), false));
        // AVS2 field_coded overrides progressive_sequence.
        assertEquals(Boolean.FALSE, InterlaceDetector.avsProgressive(avsCsd(true, true), true));
    }

    // ---- Voting ------------------------------------------------------------

    @Test
    public void broadcast1080i50Hits() {
        InterlaceDetector detector = new InterlaceDetector();
        // H.264 1080i50: frame_mbs_only=0, reported 1920x1080@25.
        detector.observe("video/avc", "avc1.640028", List.of(avcCsd(false)), null, 1920, 1080, 25f);
        assertTrue(detector.isInterlaced());
    }

    @Test
    public void avsPlus1080iHitsOnSequenceFlagAlone() {
        InterlaceDetector detector = new InterlaceDetector();
        detector.observe("video/avs", "AVS+", List.of(avsCsd(false, false)), "AVS+", 1920, 1080, 25f);
        assertTrue(detector.isInterlaced());
    }

    @Test
    public void mpeg2InterlacedGivesFieldOrder() {
        InterlaceDetector detector = new InterlaceDetector();
        detector.observe("video/mp2v", null, List.of(mpeg2Csd(false, 3, true, false)), null, 1920, 1080, 25f);
        assertEquals(Verdict.TFF, detector.verdict());
    }

    @Test
    public void progressiveShapesNeverTrip() {
        // 1080p50
        InterlaceDetector p50 = new InterlaceDetector();
        p50.observe("video/avc", "avc1.64002a", List.of(avcCsd(true)), "1080p", 1920, 1080, 50f);
        assertEquals(Verdict.PROGRESSIVE, p50.verdict());
        assertFalse(p50.isInterlaced());
        // 720p, even with an MBAFF-style frame_mbs_only=0
        InterlaceDetector p720 = new InterlaceDetector();
        p720.observe("video/avc", null, List.of(avcCsd(false)), "720p", 1280, 720, 50f);
        assertFalse(p720.isInterlaced());
        // 4K HEVC, source flags unspecified
        InterlaceDetector uhd = new InterlaceDetector();
        uhd.observe("video/hevc", "hev1.2.4", List.of(hevcCsd(false, false)), null, 3840, 2160, 50f);
        assertFalse(uhd.isInterlaced());
        // 1080p25 (film-rate live): SPS progressive vetoes shape
        InterlaceDetector p25 = new InterlaceDetector();
        p25.observe("video/avc", null, List.of(avcCsd(true)), null, 1920, 1080, 25f);
        assertEquals(Verdict.PROGRESSIVE, p25.verdict());
    }

    @Test
    public void undeterminedNeverEnables() {
        // Label alone
        InterlaceDetector label = new InterlaceDetector();
        label.observeLabel("CCTV 1080i");
        assertEquals(Verdict.UNDETERMINED, label.verdict());
        // Shape alone
        InterlaceDetector shape = new InterlaceDetector();
        shape.observeShape(1920, 1080, 25f);
        assertEquals(Verdict.UNDETERMINED, shape.verdict());
        // frame_mbs_only=0 alone, repeated (MBAFF progressive risk)
        InterlaceDetector mbaff = new InterlaceDetector();
        for (int i = 0; i < 8; i++) mbaff.observe("video/avc", null, List.of(avcCsd(false)), null, 1920, 1080, -1f);
        assertEquals(Verdict.UNDETERMINED, mbaff.verdict());
        // Nothing at all
        assertEquals(Verdict.UNDETERMINED, new InterlaceDetector().verdict());
    }

    @Test
    public void labelPlusShapeCorroborates() {
        InterlaceDetector detector = new InterlaceDetector();
        detector.observe(null, null, null, "Phoenix 1080i", 1920, 1080, 25f);
        assertTrue(detector.isInterlaced());
    }

    // ---- Synthetic csd builders -------------------------------------------

    /** Annex-B SPS (profile 100) with the given frame_mbs_only_flag. */
    private static byte[] avcCsd(boolean frameMbsOnly) {
        BitWriter bits = new BitWriter();
        bits.write(100, 8); // profile_idc
        bits.write(0, 8); // constraint flags
        bits.write(40, 8); // level_idc
        bits.ue(0); // sps id
        bits.ue(1); // chroma_format_idc
        bits.ue(0); // bit_depth_luma_minus8
        bits.ue(0); // bit_depth_chroma_minus8
        bits.write(0, 1); // qpprime
        bits.write(0, 1); // seq_scaling_matrix_present
        bits.ue(0); // log2_max_frame_num_minus4
        bits.ue(0); // pic_order_cnt_type
        bits.ue(0); // log2_max_pic_order_cnt_lsb_minus4
        bits.ue(4); // max_num_ref_frames
        bits.write(0, 1); // gaps
        bits.ue(119); // pic_width_in_mbs_minus1 (1920)
        bits.ue(67); // pic_height_in_map_units_minus1
        bits.write(frameMbsOnly ? 1 : 0, 1);
        if (!frameMbsOnly) bits.write(0, 1); // mb_adaptive_frame_field
        bits.write(1, 1); // direct_8x8
        bits.write(0, 1); // frame_cropping
        bits.write(0, 1); // vui present
        return annexB(0x67, bits.bytes());
    }

    /** Annex-B HEVC SPS with the given source flags. */
    private static byte[] hevcCsd(boolean progressive, boolean interlaced) {
        BitWriter bits = new BitWriter();
        bits.write(0, 4); // vps id
        bits.write(0, 3); // max sub layers minus1
        bits.write(1, 1); // temporal id nesting
        bits.write(0, 2); // profile space
        bits.write(0, 1); // tier
        bits.write(2, 5); // profile idc (Main10)
        bits.write(0x60000000, 32); // compatibility flags
        bits.write(progressive ? 1 : 0, 1);
        bits.write(interlaced ? 1 : 0, 1);
        bits.write(0, 1); // non-packed
        bits.write(0, 1); // frame-only
        bits.write(0, 44); // constraint flags
        bits.write(120, 8); // level
        return annexB2(33, bits.bytes());
    }

    /** MPEG-2 sequence header + sequence/picture extensions. */
    private static byte[] mpeg2Csd(boolean progressiveSequence, int structure,
                                   boolean topFieldFirst, boolean progressiveFrame) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // Sequence header 00 00 01 B3: 1920x1080, aspect, rate code.
        out.writeBytes(new byte[]{0, 0, 1, (byte) 0xB3, 0x78, 0x04, 0x38, 0x34});
        BitWriter seq = new BitWriter();
        seq.write(1, 4); // sequence extension id
        seq.write(0x44, 8); // profile_and_level
        seq.write(progressiveSequence ? 1 : 0, 1);
        seq.write(1, 2); // chroma_format
        seq.write(0, 2 + 2 + 12 + 1 + 8 + 1 + 2 + 2);
        out.writeBytes(new byte[]{0, 0, 1, (byte) 0xB5});
        out.writeBytes(seq.bytes());
        BitWriter pic = new BitWriter();
        pic.write(8, 4); // picture coding extension id
        pic.write(0xFFFF, 16); // f_code
        pic.write(0, 2); // intra_dc_precision
        pic.write(structure, 2);
        pic.write(topFieldFirst ? 1 : 0, 1);
        pic.write(0, 7); // frame_pred..chroma_420_type
        pic.write(progressiveFrame ? 1 : 0, 1);
        out.writeBytes(new byte[]{0, 0, 1, (byte) 0xB5});
        out.writeBytes(pic.bytes());
        return out.toByteArray();
    }

    /** AVS sequence header 00 00 01 B0. */
    private static byte[] avsCsd(boolean progressive, boolean fieldCoded) {
        BitWriter bits = new BitWriter();
        bits.write(0x20, 8); // profile
        bits.write(0x40, 8); // level
        bits.write(progressive ? 1 : 0, 1);
        bits.write(fieldCoded ? 1 : 0, 1);
        bits.write(1920, 14);
        bits.write(1080, 14);
        bits.write(0, 16);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{0, 0, 1, (byte) 0xB0});
        out.writeBytes(bits.bytes());
        return out.toByteArray();
    }

    private static byte[] annexB(int nalHeader, byte[] rbsp) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{0, 0, 0, 1, (byte) nalHeader});
        out.writeBytes(escape(rbsp));
        return out.toByteArray();
    }

    private static byte[] annexB2(int nalType, byte[] rbsp) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{0, 0, 0, 1, (byte) (nalType << 1), 1});
        out.writeBytes(escape(rbsp));
        return out.toByteArray();
    }

    private static byte[] escape(byte[] rbsp) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int zeros = 0;
        for (byte b : rbsp) {
            if (zeros >= 2 && (b & 0xFF) <= 3) {
                out.write(3);
                zeros = 0;
            }
            out.write(b);
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return out.toByteArray();
    }

    private static final class BitWriter {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private int current;
        private int used;

        void write(long value, int count) {
            for (int i = count - 1; i >= 0; i--) {
                current = (current << 1) | (int) (value >> i & 1);
                if (++used == 8) {
                    out.write(current);
                    current = 0;
                    used = 0;
                }
            }
        }

        void ue(int value) {
            int codeNum = value + 1;
            int zeros = 31 - Integer.numberOfLeadingZeros(codeNum);
            write(0, zeros);
            write(codeNum, zeros + 1);
        }

        byte[] bytes() {
            if (used > 0) write(1, 8 - used); // rbsp stop bit + align
            return out.toByteArray();
        }
    }
}
