package androidx.media3.exoplayer.source.chunk;

import androidx.media3.common.C;
import androidx.media3.common.ParserException;
import androidx.media3.extractor.ChunkIndex;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Compatibility shim (added for the 5.9.8 port): parses the chunk
 * index that follows a track initialization segment (MP4
 * {@code sidx} box or WebM {@code Cues} element) into a
 * {@link ChunkIndex}, new in upstream 5.9.8. Public media3
 * 1.11.2 has no such type; its extractors keep sidx/cue parsing
 * internal.
 *
 * <p>Real implementation for both containers YouTube SABR tracks
 * use:
 * <ul>
 *   <li>MP4: references in the sidx box give exact chunk sizes and
 *       durations; the first chunk starts at the end of the sidx
 *       box plus its {@code first_offset}.</li>
 *   <li>WebM: cue points give chunk times and cluster positions
 *       (relative to the Segment data start, located by scanning
 *       the initialization bytes); sizes come from consecutive
 *       cluster positions. The final chunk size is not recorded in
 *       Cues, so it is {@link C#LENGTH_UNSET} — callers must not
 *       validate the last segment's length against the index.</li>
 * </ul>
 */
public final class ChunkIndexReader {

    private ChunkIndexReader() {
    }

    /**
     * Reads the index in {@code header[indexStart, indexEnd)} of an
     * initialization segment. {@code mimeType} is the container
     * mime type and selects the parser when it is unambiguous.
     */
    public static ChunkIndex readAfterInitialization(byte[] header, long indexStart,
                                                     long indexEnd, String mimeType)
            throws IOException {
        if (header == null || indexStart < 0 || indexEnd > header.length
                || indexEnd <= indexStart) {
            throw ParserException.createForMalformedContainer(
                    "Invalid chunk index range", null);
        }
        int start = (int) indexStart;
        int end = (int) indexEnd;
        boolean webm = mimeType != null && mimeType.contains("webm");
        if (!webm && isSidxAt(header, start, end)) return readSidx(header, start, end);
        if (webm || isCuesAt(header, start, end)) return readCues(header, start, end);
        // Unknown container: try both shapes before failing.
        try {
            return readSidx(header, start, end);
        } catch (IOException sidxError) {
            return readCues(header, start, end);
        }
    }

    // --- MP4 sidx ---

    private static boolean isSidxAt(byte[] data, int start, int end) {
        // Boxes may be preceded by free/skip boxes; scan box headers.
        int position = start;
        while (position + 8 <= end) {
            long size = boxSize(data, position, end);
            if (size < 8 || position + size > end) return false;
            if (boxTypeEquals(data, position, "sidx")) return true;
            position += (int) size;
        }
        return false;
    }

    private static ChunkIndex readSidx(byte[] data, int start, int end) throws IOException {
        int position = start;
        while (position + 8 <= end) {
            long size = boxSize(data, position, end);
            if (size < 8 || position + size > end) break;
            if (boxTypeEquals(data, position, "sidx")) {
                return parseSidx(data, position, (int) size);
            }
            position += (int) size;
        }
        throw ParserException.createForMalformedContainer("Missing sidx box", null);
    }

    private static ChunkIndex parseSidx(byte[] data, int boxStart, int boxSize)
            throws IOException {
        int headerSize = boxHeaderSize(data, boxStart);
        int cursor = boxStart + headerSize;
        int boxEnd = boxStart + boxSize;
        if (cursor + 12 > boxEnd) throw malformed("Truncated sidx box");
        int version = data[cursor] & 0xFF;
        cursor += 4; // version + flags
        cursor += 4; // reference_ID
        long timescale = readUnsignedInt(data, cursor);
        cursor += 4;
        if (timescale <= 0) throw malformed("Invalid sidx timescale");
        long firstOffset;
        if (version == 0) {
            cursor += 4; // earliest_presentation_time
            firstOffset = readUnsignedInt(data, cursor);
            cursor += 4;
        } else if (version == 1) {
            cursor += 8; // earliest_presentation_time
            firstOffset = readUnsignedLong(data, cursor);
            cursor += 8;
        } else {
            throw malformed("Unsupported sidx version " + version);
        }
        if (cursor + 4 > boxEnd) throw malformed("Truncated sidx references");
        cursor += 2; // reserved
        int referenceCount = readUnsignedShort(data, cursor);
        cursor += 2;
        if (referenceCount <= 0 || cursor + referenceCount * 12L > boxEnd) {
            throw malformed("Invalid sidx reference count");
        }
        int[] sizes = new int[referenceCount];
        long[] offsets = new long[referenceCount];
        long[] durationsUs = new long[referenceCount];
        long[] timesUs = new long[referenceCount];
        long offset = boxEnd + firstOffset;
        long timeUs = 0;
        for (int i = 0; i < referenceCount; i++) {
            long referencedSize = readUnsignedInt(data, cursor);
            cursor += 4;
            if ((referencedSize & 0x8000_0000L) != 0) {
                throw malformed("Nested sidx references are not supported");
            }
            long duration = readUnsignedInt(data, cursor);
            cursor += 4;
            cursor += 4; // starts_with_SAP / SAP type / delta
            sizes[i] = (int) referencedSize;
            offsets[i] = offset;
            durationsUs[i] = duration * C.MICROS_PER_SECOND / timescale;
            timesUs[i] = timeUs;
            offset += referencedSize;
            timeUs += durationsUs[i];
        }
        return new ChunkIndex(sizes, offsets, durationsUs, timesUs);
    }

    private static long boxSize(byte[] data, int position, int end) {
        long size = readUnsignedInt(data, position);
        if (size == 1) {
            if (position + 16 > end) return -1;
            return readUnsignedLong(data, position + 8);
        }
        if (size == 0) return end - position;
        return size;
    }

    private static int boxHeaderSize(byte[] data, int position) {
        return readUnsignedInt(data, position) == 1 ? 16 : 8;
    }

    private static boolean boxTypeEquals(byte[] data, int position, String type) {
        for (int i = 0; i < 4; i++) {
            if (data[position + 4 + i] != (byte) type.charAt(i)) return false;
        }
        return true;
    }

    // --- WebM Cues ---

    private static final long ID_EBML = 0x1A45DFA3L;
    private static final long ID_SEGMENT = 0x18538067L;
    private static final long ID_INFO = 0x1549A966L;
    private static final long ID_TIMESTAMP_SCALE = 0x2AD7B1L;
    private static final long ID_CUES = 0x1C53BB6BL;
    private static final long ID_CUE_POINT = 0xBBL;
    private static final long ID_CUE_TIME = 0xB3L;
    private static final long ID_CUE_TRACK_POSITIONS = 0xB7L;
    private static final long ID_CUE_CLUSTER_POSITION = 0xF1L;
    private static final long ID_CUE_DURATION = 0xB2L;

    private static boolean isCuesAt(byte[] data, int start, int end) {
        try {
            EbmlReader reader = new EbmlReader(data, start, end);
            return reader.readId() == ID_CUES;
        } catch (IOException error) {
            return false;
        }
    }

    private static ChunkIndex readCues(byte[] data, int start, int end) throws IOException {
        long segmentDataStart = findSegmentDataStart(data, start);
        long timestampScale = findTimestampScale(data, start, segmentDataStart);
        EbmlReader reader = new EbmlReader(data, start, end);
        if (reader.readId() != ID_CUES) throw malformed("Missing Cues element");
        long cuesSize = reader.readSize();
        int cuesEnd = cuesSize < 0 ? end : (int) Math.min(end, reader.position() + cuesSize);
        List<Long> times = new ArrayList<>();
        List<Long> positions = new ArrayList<>();
        List<Long> durations = new ArrayList<>();
        while (reader.position() < cuesEnd) {
            long id = reader.readId();
            long size = reader.readSize();
            int elementEnd = size < 0 ? cuesEnd
                    : (int) Math.min(cuesEnd, reader.position() + size);
            if (id == ID_CUE_POINT) {
                readCuePoint(reader, elementEnd, times, positions, durations);
            }
            reader.seek(elementEnd);
        }
        if (times.isEmpty() || times.size() != positions.size()) {
            throw malformed("No cue points in index");
        }
        int count = times.size();
        int[] sizes = new int[count];
        long[] offsets = new long[count];
        long[] durationsUs = new long[count];
        long[] timesUs = new long[count];
        for (int i = 0; i < count; i++) {
            offsets[i] = segmentDataStart + positions.get(i);
            timesUs[i] = times.get(i) * timestampScale / 1000;
            long duration = durations.get(i);
            if (duration < 0 && i + 1 < count) duration = times.get(i + 1) - times.get(i);
            if (duration < 0 && i > 0) duration = times.get(i) - times.get(i - 1);
            durationsUs[i] = Math.max(0, duration) * timestampScale / 1000;
            sizes[i] = i + 1 < count
                    ? (int) (positions.get(i + 1) - positions.get(i))
                    : C.LENGTH_UNSET;
        }
        return new ChunkIndex(sizes, offsets, durationsUs, timesUs);
    }

    private static void readCuePoint(EbmlReader reader, int elementEnd, List<Long> times,
                                     List<Long> positions, List<Long> durations)
            throws IOException {
        long time = -1;
        long clusterPosition = -1;
        long duration = -1;
        while (reader.position() < elementEnd) {
            long id = reader.readId();
            long size = reader.readSize();
            int childEnd = size < 0 ? elementEnd
                    : (int) Math.min(elementEnd, reader.position() + size);
            if (id == ID_CUE_TIME) {
                time = reader.readUnsigned(size);
            } else if (id == ID_CUE_TRACK_POSITIONS) {
                while (reader.position() < childEnd) {
                    long childId = reader.readId();
                    long childSize = reader.readSize();
                    int grandchildEnd = childSize < 0 ? childEnd
                            : (int) Math.min(childEnd, reader.position() + childSize);
                    if (childId == ID_CUE_CLUSTER_POSITION && clusterPosition < 0) {
                        clusterPosition = reader.readUnsigned(childSize);
                    } else if (childId == ID_CUE_DURATION) {
                        duration = reader.readUnsigned(childSize);
                    }
                    reader.seek(grandchildEnd);
                }
            }
            reader.seek(childEnd);
        }
        if (time >= 0 && clusterPosition >= 0) {
            times.add(time);
            positions.add(clusterPosition);
            durations.add(duration);
        }
    }

    /**
     * Cluster positions are relative to the Segment element's data
     * start. The initialization bytes hold EBML + Segment (+ Info /
     * Tracks), so scan the top-level elements before the index.
     * Falls back to 0 (positions already absolute) when no Segment
     * header is found.
     */
    private static long findSegmentDataStart(byte[] data, int indexStart) {
        try {
            EbmlReader reader = new EbmlReader(data, 0, indexStart);
            while (reader.position() < indexStart) {
                long id = reader.readId();
                long size = reader.readSize();
                if (id == ID_SEGMENT) return reader.position();
                if (size < 0) break;
                reader.seek((int) Math.min(indexStart, reader.position() + size));
            }
        } catch (IOException ignored) {
            // Fall through to absolute positions.
        }
        return 0;
    }

    private static long findTimestampScale(byte[] data, int indexStart, long segmentDataStart) {
        try {
            EbmlReader reader = new EbmlReader(data, (int) segmentDataStart, indexStart);
            while (reader.position() < indexStart) {
                long id = reader.readId();
                long size = reader.readSize();
                int elementEnd = size < 0 ? indexStart
                        : (int) Math.min(indexStart, reader.position() + size);
                if (id == ID_INFO) {
                    while (reader.position() < elementEnd) {
                        long childId = reader.readId();
                        long childSize = reader.readSize();
                        int childEnd = childSize < 0 ? elementEnd
                                : (int) Math.min(elementEnd, reader.position() + childSize);
                        if (childId == ID_TIMESTAMP_SCALE) {
                            long scale = reader.readUnsigned(childSize);
                            if (scale > 0) return scale;
                        }
                        reader.seek(childEnd);
                    }
                    break;
                }
                reader.seek(elementEnd);
            }
        } catch (IOException ignored) {
            // Default scale below.
        }
        return 1_000_000L;
    }

    /** Minimal EBML variable-length integer reader. */
    private static final class EbmlReader {

        private final byte[] data;
        private final int end;
        private int position;

        EbmlReader(byte[] data, int start, int end) {
            this.data = data;
            this.position = start;
            this.end = end;
        }

        int position() {
            return position;
        }

        void seek(int newPosition) {
            position = Math.min(newPosition, end);
        }

        long readId() throws IOException {
            int first = readByte();
            int length = vintLength(first);
            long id = first & 0xFFL;
            for (int i = 1; i < length; i++) id = (id << 8) | (readByte() & 0xFFL);
            return id;
        }

        /** Element size, or -1 for the unknown-size marker. */
        long readSize() throws IOException {
            int first = readByte();
            int length = vintLength(first);
            long value = first & (0xFF >>> length);
            boolean unknown = value == (0xFF >>> length);
            for (int i = 1; i < length; i++) {
                int next = readByte() & 0xFF;
                value = (value << 8) | next;
                unknown &= next == 0xFF;
            }
            return unknown ? -1 : value;
        }

        long readUnsigned(long size) throws IOException {
            long value = 0;
            for (long i = 0; i < size; i++) value = (value << 8) | (readByte() & 0xFFL);
            return value;
        }

        private int readByte() throws IOException {
            if (position >= end) throw malformed("Truncated EBML element");
            return data[position++];
        }

        private static int vintLength(int firstByte) throws IOException {
            int mask = 0x80;
            for (int length = 1; length <= 8; length++) {
                if ((firstByte & mask) != 0) return length;
                mask >>>= 1;
            }
            throw malformed("Invalid EBML variable-length integer");
        }
    }

    private static ParserException malformed(String message) {
        return ParserException.createForMalformedContainer(message, null);
    }

    private static int readUnsignedShort(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }

    private static long readUnsignedInt(byte[] data, int offset) {
        return ((long) (data[offset] & 0xFF) << 24)
                | ((long) (data[offset + 1] & 0xFF) << 16)
                | ((long) (data[offset + 2] & 0xFF) << 8)
                | (data[offset + 3] & 0xFFL);
    }

    private static long readUnsignedLong(byte[] data, int offset) {
        return (readUnsignedInt(data, offset) << 32) | readUnsignedInt(data, offset + 4);
    }
}
