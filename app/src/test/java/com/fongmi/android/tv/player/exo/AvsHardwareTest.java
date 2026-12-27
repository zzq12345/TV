package com.fongmi.android.tv.player.exo;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.extractor.DataReader;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.TsPayloadReader;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class AvsHardwareTest {

    @Test
    public void standardStreamTypesAreRecognised() {
        assertEquals(AvsHardware.Kind.AVS_PLUS, AvsHardware.kindForPmt(0x42, null));
        assertEquals(AvsHardware.Kind.AVS2, AvsHardware.kindForPmt(0xD2, null));
        assertEquals(AvsHardware.Kind.AVS3, AvsHardware.kindForPmt(0xD4, null));
        assertNull(AvsHardware.kindForPmt(0x1B, null));
        assertNull(AvsHardware.kindForPmt(0x06, null));
    }

    @Test
    public void registrationDescriptorNamesPrivateAvs() {
        assertEquals(AvsHardware.Kind.AVS2,
                AvsHardware.kindForPmt(0x06, descriptor("AVS2")));
        assertEquals(AvsHardware.Kind.AVS3,
                AvsHardware.kindForPmt(0x06, descriptor("AVS3")));
        assertEquals(AvsHardware.Kind.AVS_PLUS,
                AvsHardware.kindForPmt(0x06, descriptor("AVSV")));
        assertEquals(AvsHardware.Kind.AVS_PLUS,
                AvsHardware.kindForPmt(0x06, descriptor("CAVS")));
        // A standard stream_type wins over a generic descriptor.
        assertEquals(AvsHardware.Kind.AVS2,
                AvsHardware.kindForPmt(0xD2, descriptor("AVSV")));
        assertNull(AvsHardware.kindForPmt(0x06, descriptor("HDMV")));
        // AVS2 video descriptor (tag 0x40): trusted only on a
        // private stream_type, never on a standard entry.
        byte[] avs2Descriptor = new byte[]{0x40, 2, 0x22, 0x10};
        assertEquals(AvsHardware.Kind.AVS2, AvsHardware.kindForPmt(0x06, avs2Descriptor));
        assertEquals(AvsHardware.Kind.AVS2, AvsHardware.kindForPmt(0xD2, avs2Descriptor));
        assertNull(AvsHardware.kindForPmt(0x1B, avs2Descriptor));
        assertNull(AvsHardware.kindForPmt(0x06, new byte[]{0x40, 4, 0x22}));
        // Truncated / malformed descriptor lists must not crash or match.
        assertNull(AvsHardware.kindForPmt(0x06, new byte[]{0x05, 4, 'A', 'V'}));
        assertNull(AvsHardware.kindForPmt(0x06, new byte[]{0x05}));
        assertNull(AvsHardware.kindForPmt(0x06, new byte[0]));
    }

    private static byte[] descriptor(String id) {
        byte[] bytes = id.getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[2 + bytes.length];
        out[0] = 0x05;
        out[1] = (byte) bytes.length;
        System.arraycopy(bytes, 0, out, 2, bytes.length);
        return out;
    }

    @Test
    public void mimeChoicePrefersExactThenComponentNameThenGeneric() {
        // Exact spelling registered.
        assertEquals("video/avs2", AvsHardware.chooseMime(AvsHardware.Kind.AVS2,
                List.of(new String[]{"OMX.amlogic.avs2.decoder", "video/avs2"})));
        // Unified generic decoder whose component name says avs2.
        assertEquals("video/avs", AvsHardware.chooseMime(AvsHardware.Kind.AVS2,
                List.of(new String[]{"OMX.amlogic.avs2.decoder", "video/avs"})));
        // Generic unified decoder as last resort for AVS2/AVS3.
        assertEquals("video/avs", AvsHardware.chooseMime(AvsHardware.Kind.AVS3,
                List.of(new String[]{"OMX.vendor.avs.decoder", "video/avs"})));
        // AVS+ does not fall back to an AVS2-only registration.
        assertNull(AvsHardware.chooseMime(AvsHardware.Kind.AVS_PLUS,
                List.of(new String[]{"OMX.vendor.avs2.decoder", "video/avs2"})));
        // Nothing registered.
        assertNull(AvsHardware.chooseMime(AvsHardware.Kind.AVS_PLUS, List.of()));
        // A component named for one kind but registering only another
        // kind's MIME type must not label this kind with that type.
        assertNull(AvsHardware.chooseMime(AvsHardware.Kind.AVS_PLUS,
                List.of(new String[]{"OMX.vendor.cavs.decoder", "video/avs2"})));
        assertNull(AvsHardware.chooseMime(AvsHardware.Kind.AVS2,
                List.of(new String[]{"OMX.vendor.avs2.decoder", "video/avs3"})));
        // MStar never labels AVS2/AVS3, not even through the
        // generic video/avs fallback (HAL crashes mediaserver;
        // the system-player route handles those channels).
        assertNull(AvsHardware.chooseMime(AvsHardware.Kind.AVS2,
                List.of(new String[]{"OMX.MS.AVS2.Decoder", "video/avs2"})));
        assertNull(AvsHardware.chooseMime(AvsHardware.Kind.AVS2,
                List.of(new String[]{"OMX.MS.AVS.Decoder", "video/avs"})));
        assertNull(AvsHardware.chooseMime(AvsHardware.Kind.AVS3,
                List.of(new String[]{"c2.ms.avs.decoder", "video/avs"})));
        // AVS+ keeps the MStar decoder.
        assertEquals("video/avs", AvsHardware.chooseMime(AvsHardware.Kind.AVS_PLUS,
                List.of(new String[]{"OMX.MS.AVS.Decoder", "video/avs"})));
        // MTK naming (MT9653/Pentonic): same guard, AVS2/AVS3
        // never label through c2.mtk / OMX.MTK components.
        assertNull(AvsHardware.chooseMime(AvsHardware.Kind.AVS2,
                List.of(new String[]{"c2.mtk.avs2.decoder", "video/avs2"})));
        assertNull(AvsHardware.chooseMime(AvsHardware.Kind.AVS3,
                List.of(new String[]{"OMX.MTK.AVS3.Decoder", "video/avs3"})));
        assertNull(AvsHardware.chooseMime(AvsHardware.Kind.AVS2,
                List.of(new String[]{"c2.mediatek.avs.decoder", "video/avs"})));
        assertTrue(AvsHardware.isMStar("c2.mtk.avs2.decoder"));
        assertTrue(AvsHardware.isMStar("OMX.MTK.AVS.Decoder"));
        assertFalse(AvsHardware.isMStar("OMX.amlogic.avs2.decoder"));
        assertFalse(AvsHardware.isMStar(null));
    }

    @Test
    public void sequenceHeaderParsesSizeAndRate() {
        AvsHardware.StartCodes.Sequence seq =
                AvsHardware.StartCodes.sequenceHeader(sequenceHeader(true, 1920, 1080));
        assertEquals(1920, seq.width);
        assertEquals(1080, seq.height);
        assertTrue(seq.progressive);
        assertEquals(25f, seq.frameRate, 0.01f);
    }

    @Test
    public void avs2SequenceHeaderParsesMain10Size() {
        // AVS2: profile 0x22, level, progressive, field_coded(0), w/h,
        // chroma, sample_precision, encoding_precision, aspect, rate=50.
        int[] fields = {0x22, 8, 0x40, 8, 1, 1, 0, 1, 3840, 14, 2160, 14,
                1, 2, 2, 3, 2, 3, 2, 4, 6, 4};
        long acc = 0; int accBits = 0;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < fields.length; i += 2) {
            acc = (acc << fields[i + 1]) | fields[i]; accBits += fields[i + 1];
            while (accBits >= 8) { accBits -= 8; body.write((int) (acc >> accBits) & 0xFF); }
        }
        if (accBits > 0) body.write((int) (acc << (8 - accBits)) & 0xFF);
        byte[] header = join(new byte[]{0, 0, 1, (byte) 0xB0}, body.toByteArray());
        AvsHardware.StartCodes.Sequence seq =
                AvsHardware.StartCodes.sequenceHeader(header, AvsHardware.Kind.AVS2);
        assertEquals(3840, seq.width);
        assertEquals(2160, seq.height);
        assertEquals(50f, seq.frameRate, 0.01f);
    }

    /** 00 00 01 B0 + profile/level/progressive/width/height/chroma/precision/aspect/rate. */
    private static byte[] sequenceHeader(boolean progressive, int width, int height) {
        ByteArrayOutputStream bits = new ByteArrayOutputStream();
        int[] fields = {0x20, 8, 0x40, 8, progressive ? 1 : 0, 1, width, 14, height, 14,
                1, 2, 1, 3, 2, 4, 3, 4};
        long acc = 0;
        int accBits = 0;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < fields.length; i += 2) {
            acc = (acc << fields[i + 1]) | fields[i];
            accBits += fields[i + 1];
            while (accBits >= 8) {
                accBits -= 8;
                body.write((int) (acc >> accBits) & 0xFF);
            }
        }
        if (accBits > 0) body.write((int) (acc << (8 - accBits)) & 0xFF);
        bits.write(new byte[]{0, 0, 1, (byte) 0xB0}, 0, 4);
        byte[] bodyBytes = body.toByteArray();
        bits.write(bodyBytes, 0, bodyBytes.length);
        return bits.toByteArray();
    }

    private static byte[] unit(int code, int payloadBytes) {
        byte[] out = new byte[4 + payloadBytes];
        out[2] = 1;
        out[3] = (byte) code;
        for (int i = 4; i < out.length; i++) out[i] = (byte) code;
        return out;
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }

    private static final class FakeTrack implements TrackOutput {
        Format format;
        final List<byte[]> samples = new ArrayList<>();
        final List<Long> times = new ArrayList<>();
        final List<Integer> flags = new ArrayList<>();

        @Override
        public void format(Format format) {
            this.format = format;
        }

        @Override
        public int sampleData(DataReader input, int length, boolean allowEndOfInput) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void sampleData(ParsableByteArray data, int length) {
            byte[] sample = new byte[length];
            data.readBytes(sample, 0, length);
            samples.add(sample);
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset, CryptoData cryptoData) {
            times.add(timeUs);
            this.flags.add(flags);
        }
    }

    private static FakeTrack reader(AvsHardware.AvsElementaryReader reader) {
        FakeTrack track = new FakeTrack();
        reader.createTracks(new ExtractorOutput() {
            @Override
            public TrackOutput track(int id, int type) {
                return track;
            }

            @Override
            public void endTracks() {
            }

            @Override
            public void seekMap(SeekMap seekMap) {
            }
        }, new TsPayloadReader.TrackIdGenerator(0, 1));
        return track;
    }

    private static void packet(AvsHardware.AvsElementaryReader reader, long ptsUs, byte[] data) {
        reader.packetStarted(ptsUs, 0);
        reader.consume(new ParsableByteArray(data));
        reader.packetFinished();
    }

    @Test
    public void readerEmitsLabelledFormatAndAccessUnits() {
        AvsHardware.AvsElementaryReader reader =
                new AvsHardware.AvsElementaryReader(AvsHardware.Kind.AVS2, "video/avs2");
        FakeTrack track = reader(reader);
        byte[] header = sequenceHeader(true, 3840, 2160);
        packet(reader, 0, join(header, unit(0xB3, 16)));
        packet(reader, 40_000, unit(0xB6, 8));
        reader.endOfInputReached();

        assertEquals("AVS2", track.format.label);
        assertEquals("video/avs2", track.format.sampleMimeType);
        assertEquals(3840, track.format.width);
        assertEquals(2160, track.format.height);
        assertArrayEquals(header, track.format.initializationData.get(0));
        assertEquals(2, track.samples.size());
        assertEquals(C.BUFFER_FLAG_KEY_FRAME, (int) track.flags.get(0));
        assertEquals(0, (int) track.flags.get(1));
        assertEquals(40_000L, (long) track.times.get(1));
    }

    @Test
    public void interlacedFieldPairStaysInOneAccessUnit() {
        AvsHardware.AvsElementaryReader reader =
                new AvsHardware.AvsElementaryReader(AvsHardware.Kind.AVS_PLUS, "video/avs");
        FakeTrack track = reader(reader);
        byte[] header = sequenceHeader(false, 1920, 1080);
        // One PES: sequence header + two field pictures (1080i frame).
        packet(reader, 0, join(header, unit(0xB3, 10), unit(0xB6, 10)));
        packet(reader, 40_000, join(unit(0xB6, 10), unit(0xB6, 10)));
        reader.endOfInputReached();

        assertEquals("AVS+", track.format.label);
        assertEquals(2, track.samples.size());
    }

    @Test
    public void startCodeSplitAcrossPesPacketsStillSplitsPictures() {
        AvsHardware.AvsElementaryReader reader =
                new AvsHardware.AvsElementaryReader(AvsHardware.Kind.AVS2, "video/avs2");
        FakeTrack track = reader(reader);
        byte[] header = sequenceHeader(true, 1920, 1080);
        packet(reader, 0, join(header, unit(0xB3, 16)));
        // The inter picture's start code is split: 00 00 ends one PES,
        // 01 B6 ... starts the next. The two pictures must not merge.
        byte[] inter = unit(0xB6, 8);
        packet(reader, 40_000, new byte[]{inter[0], inter[1]});
        byte[] rest = new byte[inter.length - 2];
        System.arraycopy(inter, 2, rest, 0, rest.length);
        packet(reader, 40_000, rest);
        reader.endOfInputReached();

        assertEquals(2, track.samples.size());
        assertEquals(40_000L, (long) track.times.get(1));
    }

    @Test
    public void sequenceHeaderSplitAcrossPesPacketsStillEmitsFormat() {
        AvsHardware.AvsElementaryReader reader =
                new AvsHardware.AvsElementaryReader(AvsHardware.Kind.AVS2, "video/avs2");
        FakeTrack track = reader(reader);
        byte[] header = sequenceHeader(true, 1920, 1080);
        byte[] first = new byte[7];
        System.arraycopy(header, 0, first, 0, first.length);
        byte[] rest = new byte[header.length - first.length];
        System.arraycopy(header, first.length, rest, 0, rest.length);
        packet(reader, 0, first);
        packet(reader, 0, join(rest, unit(0xB3, 16)));
        packet(reader, 40_000, unit(0xB6, 8));
        reader.endOfInputReached();

        assertEquals("AVS2", track.format.label);
        assertEquals(1920, track.format.width);
        assertEquals(2, track.samples.size());
    }
}
