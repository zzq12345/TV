package androidx.media3.exoplayer.text;

import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.SubtitleContent;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.zip.InflaterInputStream;

/**
 * Compatibility shim: extracts one embedded subtitle track from a local
 * Matroska file for whole-track translation.
 *
 * <p>Text tracks are really implemented with a small self-contained
 * EBML reader (no uncertain public-extractor surface): it walks
 * Segment/Info/Tracks/Cluster elements, collects the target track's
 * SimpleBlock/BlockGroup frames (including lacing and zlib track
 * compression), and maps them to {@link SubtitleContent} entries or a
 * reconstructed ASS script (CodecPrivate header + Dialogue lines, the
 * same reconstruction mkvextract performs). Only local files are
 * supported, matching the call sites, which already resolve the media
 * URI to a {@link File} before calling.
 *
 * <p>Bitmap tracks (PGS/DVB) are a documented downgrade:
 * {@link #readPgs}/{@link #readDvb} throw {@link IOException} because
 * decoding PGS/DVB display sets needs the private bitmap decoders.
 * Embedded bitmap OCR translation therefore fails with a clear error;
 * live bitmap OCR through player cue output is unaffected.
 * {@link #readText} on a bitmap codec returns
 * {@link SubtitleContent#UNSUPPORTED}.
 */
public final class MatroskaSubtitleFileReader {

    /** Receives one bitmap presentation; see downgrade note above. */
    public interface PresentationConsumer {
        void accept(List<Cue> cues, long startTimeUs, long endTimeUs) throws IOException;
    }

    private static final int MAX_SAMPLES = 20_000;
    private static final long MAX_SAMPLE_BYTES = 64L * 1024 * 1024;

    // EBML element IDs.
    private static final long ID_EBML = 0x1A45DFA3L;
    private static final long ID_SEGMENT = 0x18538067L;
    private static final long ID_INFO = 0x1549A966L;
    private static final long ID_TIMESTAMP_SCALE = 0x2AD7B1L;
    private static final long ID_TRACKS = 0x1654AE6BL;
    private static final long ID_TRACK_ENTRY = 0xAEL;
    private static final long ID_TRACK_NUMBER = 0xD7L;
    private static final long ID_TRACK_TYPE = 0x83L;
    private static final long ID_CODEC_ID = 0x86L;
    private static final long ID_CODEC_PRIVATE = 0x63A2L;
    private static final long ID_DEFAULT_DURATION = 0x23E383L;
    private static final long ID_CONTENT_ENCODINGS = 0x6D80L;
    private static final long ID_CONTENT_ENCODING = 0x6240L;
    private static final long ID_CONTENT_ENCODING_TYPE = 0x5033L;
    private static final long ID_CONTENT_COMPRESSION = 0x5034L;
    private static final long ID_CONTENT_COMP_ALGO = 0x4254L;
    private static final long ID_CLUSTER = 0x1F43B675L;
    private static final long ID_TIMESTAMP = 0xE7L;
    private static final long ID_SIMPLE_BLOCK = 0xA3L;
    private static final long ID_BLOCK_GROUP = 0xA0L;
    private static final long ID_BLOCK = 0xA1L;
    private static final long ID_BLOCK_DURATION = 0x9BL;

    private MatroskaSubtitleFileReader() {
    }

    /**
     * Reads an embedded text subtitle track (S_TEXT/UTF8, ASS/SSA
     * dialogue text, WebVTT) as whole-track content.
     */
    public static SubtitleContent readText(Uri uri, int trackNumber, String mimeType) throws IOException {
        ExtractedTrack extracted = extract(uri, trackNumber);
        String codec = extracted.track.codecId;
        if (isBitmapCodec(codec)) return SubtitleContent.UNSUPPORTED;
        List<SubtitleContent.Entry> entries = new ArrayList<>();
        List<Sample> samples = extracted.samples;
        for (int i = 0; i < samples.size(); i++) {
            Sample sample = samples.get(i);
            String text = sampleText(codec, sample.data);
            if (text == null || text.isBlank()) continue;
            long endTimeUs = sampleEndTimeUs(samples, i);
            entries.add(new SubtitleContent.Entry(sample.startTimeUs, endTimeUs, text.strip(), false));
        }
        entries.sort(Comparator.comparingLong(entry -> entry.startTimeUs));
        return new SubtitleContent(entries, extracted.truncated
                ? SubtitleContent.State.TRUNCATED : SubtitleContent.State.COMPLETE);
    }

    /**
     * Reconstructs the ASS/SSA script of an embedded ASS track:
     * CodecPrivate header plus one Dialogue line per sample.
     */
    public static byte[] readAss(Uri uri, int trackNumber) throws IOException {
        ExtractedTrack extracted = extract(uri, trackNumber);
        String codec = extracted.track.codecId;
        if (!isAssCodec(codec)) {
            throw new IOException("Matroska track " + trackNumber + " is not an ASS track (" + codec + ")");
        }
        String header = extracted.track.codecPrivate == null ? defaultAssHeader()
                : new String(extracted.track.codecPrivate, StandardCharsets.UTF_8);
        StringBuilder script = new StringBuilder(header);
        if (!header.endsWith("\n")) script.append('\n');
        if (!header.contains("[Events]")) {
            script.append("\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n");
        } else if (!header.substring(header.indexOf("[Events]")).contains("Format:")) {
            script.append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n");
        }
        List<Sample> samples = extracted.samples;
        for (int i = 0; i < samples.size(); i++) {
            Sample sample = samples.get(i);
            String payload = new String(sample.data, StandardCharsets.UTF_8);
            // Sample fields: ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
            String[] fields = payload.split(",", 9);
            String layer = "0", style = "Default", name = "", marginL = "0", marginR = "0", marginV = "0", effect = "", text = payload;
            if (fields.length == 9) {
                layer = fields[1];
                style = fields[2];
                name = fields[3];
                marginL = fields[4];
                marginR = fields[5];
                marginV = fields[6];
                effect = fields[7];
                text = fields[8];
            }
            long endTimeUs = sampleEndTimeUs(samples, i);
            if (endTimeUs == C.TIME_UNSET) endTimeUs = sample.startTimeUs + 2_000_000L;
            script.append("Dialogue: ").append(layer).append(',')
                    .append(formatAssTime(sample.startTimeUs)).append(',')
                    .append(formatAssTime(endTimeUs)).append(',')
                    .append(style).append(',').append(name).append(',')
                    .append(marginL).append(',').append(marginR).append(',').append(marginV).append(',')
                    .append(effect).append(',').append(text.replace("\r\n", "\\N").replace("\n", "\\N"))
                    .append('\n');
        }
        return script.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Downgrade: PGS display-set decoding is not available in the shim. */
    public static void readPgs(Uri uri, int trackNumber, PresentationConsumer consumer) throws IOException {
        throw new IOException("Embedded PGS extraction is not supported by the compatibility layer");
    }

    /** Downgrade: DVB display-set decoding is not available in the shim. */
    public static void readDvb(Uri uri, int trackNumber, PresentationConsumer consumer) throws IOException {
        throw new IOException("Embedded DVB extraction is not supported by the compatibility layer");
    }

    // --- Sample interpretation ---

    private static boolean isAssCodec(String codec) {
        return "S_TEXT/ASS".equals(codec) || "S_TEXT/SSA".equals(codec);
    }

    /**
     * Reads an embedded bitmap subtitle track as presentations
     * (5.9.8). Degraded: this build has no PGS/DVB/VobSub bitmap
     * decoder, so embedded bitmap OCR fails with a clear error;
     * live bitmap OCR through player cue output is unaffected.
     */
    public static void readBitmap(Uri uri, int trackNumber, String mimeType,
                                  PresentationConsumer consumer) throws IOException {
        throw new IOException("Bitmap subtitle extraction is not supported in this build: "
                + mimeType);
    }

    /** Whether the mime type is a bitmap subtitle format (5.9.8). */
    public static boolean supportsBitmapMimeType(String mimeType) {
        return androidx.media3.common.MimeTypes.APPLICATION_PGS.equals(mimeType)
                || androidx.media3.common.MimeTypes.APPLICATION_DVBSUBS.equals(mimeType)
                || androidx.media3.common.MimeTypes.APPLICATION_VOBSUB.equals(mimeType);
    }

    private static boolean isBitmapCodec(String codec) {
        return "S_HDMV/PGS".equals(codec) || "S_DVBSUB".equals(codec) || "S_VOBSUB".equals(codec);
    }

    private static String sampleText(String codec, byte[] data) {
        String text = new String(data, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        if (isAssCodec(codec)) {
            String[] fields = text.split(",", 9);
            if (fields.length == 9) text = fields[8];
            text = text.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ");
            text = text.replaceAll("\\{[^}]*\\}", "");
        }
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static long sampleEndTimeUs(List<Sample> samples, int index) {
        Sample sample = samples.get(index);
        if (sample.durationUs != C.TIME_UNSET && sample.durationUs > 0) {
            return sample.startTimeUs + sample.durationUs;
        }
        if (index + 1 < samples.size() && samples.get(index + 1).startTimeUs > sample.startTimeUs) {
            return samples.get(index + 1).startTimeUs;
        }
        return C.TIME_UNSET;
    }

    private static String formatAssTime(long timeUs) {
        long centiseconds = Math.max(0, timeUs) / 10_000L;
        long hours = centiseconds / 360_000L;
        long minutes = centiseconds % 360_000L / 6_000L;
        long seconds = centiseconds % 6_000L / 100L;
        long centis = centiseconds % 100L;
        return String.format(Locale.ROOT, "%d:%02d:%02d.%02d", hours, minutes, seconds, centis);
    }

    private static String defaultAssHeader() {
        return "[Script Info]\nScriptType: v4.00+\n\n[V4+ Styles]\n"
                + "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, "
                + "Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, "
                + "Alignment, MarginL, MarginR, MarginV, Encoding\n"
                + "Style: Default,Arial,48,&H00FFFFFF,&H0000FFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,0,2,10,10,10,1\n";
    }

    // --- EBML extraction ---

    private static ExtractedTrack extract(Uri uri, int trackNumber) throws IOException {
        String path = uri == null ? null : uri.getPath();
        if (path == null) throw new IOException("Matroska subtitle extraction needs a local file URI");
        File file = new File(path);
        if (!file.isFile()) throw new IOException("Matroska file not found: " + path);
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            Parser parser = new Parser(input, trackNumber);
            parser.parse();
            if (parser.track == null) {
                throw new IOException("Matroska subtitle track " + trackNumber + " not found");
            }
            List<Sample> samples = new ArrayList<>(parser.samples.size());
            for (Sample sample : parser.samples) {
                byte[] data = parser.track.compressionAlgo == 0 ? inflate(sample.data) : sample.data;
                long durationUs = sample.durationUs;
                if (durationUs == C.TIME_UNSET && parser.track.defaultDurationNs > 0) {
                    durationUs = parser.track.defaultDurationNs / 1_000L;
                }
                samples.add(new Sample(sample.startTimeUs, durationUs, data));
            }
            samples.sort(Comparator.comparingLong(sample -> sample.startTimeUs));
            return new ExtractedTrack(parser.track, samples, parser.truncated);
        }
    }

    private static byte[] inflate(byte[] data) throws IOException {
        try (InflaterInputStream input = new InflaterInputStream(new ByteArrayInputStream(data));
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (output.size() + read > MAX_SAMPLE_BYTES) throw new IOException("Subtitle sample is too large");
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    private record Sample(long startTimeUs, long durationUs, byte[] data) {
    }

    private record ExtractedTrack(Track track, List<Sample> samples, boolean truncated) {
    }

    private static final class Track {
        int number = C.INDEX_UNSET;
        int type;
        String codecId = "";
        byte[] codecPrivate;
        long defaultDurationNs;
        int compressionAlgo = -1;
    }

    private static final class Parser {

        private final RandomAccessFile input;
        private final long fileLength;
        private final int targetTrackNumber;
        private final List<Sample> samples = new ArrayList<>();
        private long timestampScale = 1_000_000L;
        private long sampleBytes;
        private boolean truncated;
        private Track track;

        Parser(RandomAccessFile input, int targetTrackNumber) throws IOException {
            this.input = input;
            this.fileLength = input.length();
            this.targetTrackNumber = targetTrackNumber;
        }

        void parse() throws IOException {
            long segmentEnd = fileLength;
            boolean segmentFound = false;
            while (input.getFilePointer() < fileLength) {
                Element element = readElement(fileLength);
                if (element == null) break;
                if (element.id == ID_EBML) {
                    skipTo(element.end);
                } else if (element.id == ID_SEGMENT) {
                    segmentFound = true;
                    segmentEnd = element.end;
                    parseSegment(segmentEnd);
                    break;
                } else {
                    // Tolerate files without an EBML header: treat the
                    // first unknown element as segment-level content.
                    if (!segmentFound) {
                        input.seek(element.contentStart - element.headerLength);
                        parseSegment(segmentEnd);
                        break;
                    }
                    skipTo(element.end);
                }
            }
            if (!segmentFound && track == null && samples.isEmpty()) {
                throw new IOException("Not a Matroska file");
            }
        }

        private void parseSegment(long segmentEnd) throws IOException {
            while (input.getFilePointer() < segmentEnd) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                Element element = readElement(segmentEnd);
                if (element == null) break;
                switch ((int) element.id) {
                    case (int) ID_INFO -> parseInfo(element.end);
                    case (int) ID_TRACKS -> parseTracks(element.end);
                    case (int) ID_CLUSTER -> parseCluster(element.end);
                    default -> skipTo(element.end);
                }
                if (truncated) return;
            }
        }

        private void parseInfo(long end) throws IOException {
            while (input.getFilePointer() < end) {
                Element element = readElement(end);
                if (element == null) break;
                if (element.id == ID_TIMESTAMP_SCALE) {
                    long scale = readUint(element);
                    if (scale > 0) timestampScale = scale;
                } else {
                    skipTo(element.end);
                }
            }
        }

        private void parseTracks(long end) throws IOException {
            while (input.getFilePointer() < end) {
                Element element = readElement(end);
                if (element == null) break;
                if (element.id == ID_TRACK_ENTRY) parseTrackEntry(element.end);
                else skipTo(element.end);
            }
        }

        private void parseTrackEntry(long end) throws IOException {
            Track candidate = new Track();
            while (input.getFilePointer() < end) {
                Element element = readElement(end);
                if (element == null) break;
                if (element.id == ID_TRACK_NUMBER) candidate.number = (int) readUint(element);
                else if (element.id == ID_TRACK_TYPE) candidate.type = (int) readUint(element);
                else if (element.id == ID_CODEC_ID) candidate.codecId = readString(element);
                else if (element.id == ID_CODEC_PRIVATE) candidate.codecPrivate = readBytes(element, 4 * 1024 * 1024);
                else if (element.id == ID_DEFAULT_DURATION) candidate.defaultDurationNs = readUint(element);
                else if (element.id == ID_CONTENT_ENCODINGS) parseContentEncodings(element.end, candidate);
                else skipTo(element.end);
            }
            if (candidate.number == targetTrackNumber) track = candidate;
        }

        private void parseContentEncodings(long end, Track candidate) throws IOException {
            while (input.getFilePointer() < end) {
                Element element = readElement(end);
                if (element == null) break;
                if (element.id == ID_CONTENT_ENCODING) parseContentEncoding(element.end, candidate);
                else skipTo(element.end);
            }
        }

        private void parseContentEncoding(long end, Track candidate) throws IOException {
            long encodingType = 0;
            int algo = -1;
            while (input.getFilePointer() < end) {
                Element element = readElement(end);
                if (element == null) break;
                if (element.id == ID_CONTENT_ENCODING_TYPE) encodingType = readUint(element);
                else if (element.id == ID_CONTENT_COMPRESSION) algo = parseContentCompression(element.end);
                else skipTo(element.end);
            }
            if (encodingType == 0 && algo >= 0) candidate.compressionAlgo = algo;
        }

        private int parseContentCompression(long end) throws IOException {
            int algo = -1;
            while (input.getFilePointer() < end) {
                Element element = readElement(end);
                if (element == null) break;
                if (element.id == ID_CONTENT_COMP_ALGO) algo = (int) readUint(element);
                else skipTo(element.end);
            }
            return algo;
        }

        private void parseCluster(long end) throws IOException {
            long clusterTimestamp = 0;
            while (input.getFilePointer() < end) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                Element element = readElement(end);
                if (element == null) break;
                if (element.id == ID_CLUSTER || element.id == ID_TRACKS || element.id == ID_INFO) {
                    // Unknown-size cluster: a segment-level element ends it.
                    input.seek(element.contentStart - element.headerLength);
                    return;
                }
                if (element.id == ID_TIMESTAMP) {
                    clusterTimestamp = readUint(element);
                } else if (element.id == ID_SIMPLE_BLOCK) {
                    parseBlock(element, clusterTimestamp, C.TIME_UNSET);
                } else if (element.id == ID_BLOCK_GROUP) {
                    parseBlockGroup(element.end, clusterTimestamp);
                } else {
                    skipTo(element.end);
                }
                if (truncated) return;
            }
        }

        private void parseBlockGroup(long end, long clusterTimestamp) throws IOException {
            Element block = null;
            long durationUs = C.TIME_UNSET;
            while (input.getFilePointer() < end) {
                Element element = readElement(end);
                if (element == null) break;
                if (element.id == ID_BLOCK) {
                    block = element;
                    skipTo(element.end);
                } else if (element.id == ID_BLOCK_DURATION) {
                    durationUs = readUint(element) * timestampScale / 1_000L;
                } else {
                    skipTo(element.end);
                }
            }
            if (block != null) {
                long position = input.getFilePointer();
                input.seek(block.contentStart);
                parseBlock(block, clusterTimestamp, durationUs);
                input.seek(Math.max(position, block.end));
            }
        }

        private void parseBlock(Element element, long clusterTimestamp, long durationUs) throws IOException {
            long blockEnd = element.end;
            long trackNumber = readVintValue(blockEnd);
            if (trackNumber != targetTrackNumber) {
                skipTo(blockEnd);
                return;
            }
            int blockTimestamp = readInt16(blockEnd);
            int flags = readByte(blockEnd);
            int lacing = (flags >> 1) & 0x3;
            List<Integer> frameSizes = new ArrayList<>();
            if (lacing == 0) {
                frameSizes.add((int) (blockEnd - input.getFilePointer()));
            } else {
                int laceCount = readByte(blockEnd) + 1;
                frameSizes = readLaceSizes(lacing, laceCount, blockEnd);
            }
            long startTimeUs = (clusterTimestamp + blockTimestamp) * timestampScale / 1_000L;
            for (int frameSize : frameSizes) {
                if (frameSize < 0 || input.getFilePointer() + frameSize > blockEnd) {
                    throw new IOException("Corrupt Matroska block lacing");
                }
                if (samples.size() >= MAX_SAMPLES || sampleBytes + frameSize > MAX_SAMPLE_BYTES) {
                    truncated = true;
                    skipTo(blockEnd);
                    return;
                }
                byte[] data = new byte[frameSize];
                input.readFully(data);
                sampleBytes += frameSize;
                samples.add(new Sample(startTimeUs, durationUs, data));
            }
            skipTo(blockEnd);
        }

        private List<Integer> readLaceSizes(int lacing, int laceCount, long blockEnd) throws IOException {
            List<Integer> sizes = new ArrayList<>(laceCount);
            if (lacing == 2) { // Fixed-size lacing.
                long remaining = blockEnd - input.getFilePointer();
                if (remaining % laceCount != 0) throw new IOException("Corrupt Matroska fixed lacing");
                for (int i = 0; i < laceCount; i++) sizes.add((int) (remaining / laceCount));
                return sizes;
            }
            long known = 0;
            for (int i = 0; i < laceCount - 1; i++) {
                long size;
                if (lacing == 1) { // Xiph lacing.
                    size = 0;
                    int value;
                    do {
                        value = readByte(blockEnd);
                        size += value;
                    } while (value == 255);
                } else { // EBML lacing: first unsigned, rest signed deltas.
                    size = i == 0 ? readVintValue(blockEnd)
                            : sizes.get(i - 1) + readSignedVint(blockEnd);
                }
                if (size < 0 || size > Integer.MAX_VALUE) throw new IOException("Corrupt Matroska lace size");
                sizes.add((int) size);
                known += size;
            }
            long last = blockEnd - input.getFilePointer() - known;
            if (last < 0 || last > Integer.MAX_VALUE) throw new IOException("Corrupt Matroska lace size");
            sizes.add((int) last);
            return sizes;
        }

        // --- Low-level EBML reading ---

        private record Element(long id, long contentStart, long end, long headerLength) {
        }

        /** Reads an element header; returns null at a clean end of parent. */
        private Element readElement(long parentEnd) throws IOException {
            long start = input.getFilePointer();
            if (start >= parentEnd) return null;
            long id = readId(parentEnd);
            long size = readSize(parentEnd);
            long contentStart = input.getFilePointer();
            long end = size < 0 ? parentEnd : Math.min(parentEnd, contentStart + size);
            return new Element(id, contentStart, end, contentStart - start);
        }

        private long readId(long limit) throws IOException {
            int first = readByte(limit);
            int length = vintLength(first, 4);
            long value = first;
            for (int i = 1; i < length; i++) value = value << 8 | readByte(limit);
            return value;
        }

        /** Element data size, or -1 for unknown size. */
        private long readSize(long limit) throws IOException {
            int first = readByte(limit);
            int length = vintLength(first, 8);
            long value = first & (0xFF >> length);
            boolean allOnes = value == (0xFF >> length);
            for (int i = 1; i < length; i++) {
                int next = readByte(limit);
                value = value << 8 | next;
                if (next != 0xFF) allOnes = false;
            }
            return allOnes ? -1 : value;
        }

        private long readVintValue(long limit) throws IOException {
            int first = readByte(limit);
            int length = vintLength(first, 8);
            long value = first & (0xFF >> length);
            for (int i = 1; i < length; i++) value = value << 8 | readByte(limit);
            return value;
        }

        private long readSignedVint(long limit) throws IOException {
            int first = readByte(limit);
            int length = vintLength(first, 8);
            long value = first & (0xFF >> length);
            for (int i = 1; i < length; i++) value = value << 8 | readByte(limit);
            long bias = (1L << (7 * length - 1)) - 1;
            return value - bias;
        }

        private int vintLength(int firstByte, int maxLength) throws IOException {
            if (firstByte == 0) throw new IOException("Corrupt EBML variable-length integer");
            int length = 1;
            int mask = 0x80;
            while ((firstByte & mask) == 0) {
                length++;
                mask >>= 1;
            }
            if (length > maxLength) throw new IOException("Corrupt EBML variable-length integer");
            return length;
        }

        private int readByte(long limit) throws IOException {
            if (input.getFilePointer() >= limit) throw new EOFException("Unexpected end of Matroska element");
            int value = input.read();
            if (value < 0) throw new EOFException("Unexpected end of Matroska file");
            return value;
        }

        private int readInt16(long limit) throws IOException {
            return (short) (readByte(limit) << 8 | readByte(limit));
        }

        private long readUint(Element element) throws IOException {
            long value = 0;
            long length = element.end - element.contentStart;
            if (length > 8) throw new IOException("Corrupt EBML unsigned integer");
            for (long i = 0; i < length; i++) value = value << 8 | readByte(element.end);
            return value;
        }

        private String readString(Element element) throws IOException {
            byte[] data = readBytes(element, 1024);
            int length = data.length;
            while (length > 0 && data[length - 1] == 0) length--;
            return new String(data, 0, length, StandardCharsets.UTF_8);
        }

        private byte[] readBytes(Element element, int maxBytes) throws IOException {
            long length = element.end - element.contentStart;
            if (length < 0 || length > maxBytes) throw new IOException("Matroska element is too large");
            byte[] data = new byte[(int) length];
            input.readFully(data);
            return data;
        }

        private void skipTo(long position) throws IOException {
            input.seek(Math.min(position, fileLength));
        }
    }
}
