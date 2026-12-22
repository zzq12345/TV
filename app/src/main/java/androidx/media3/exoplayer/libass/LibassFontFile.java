package androidx.media3.exoplayer.libass;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Compatibility shim: lists the faces inside a font file by parsing the
 * sfnt {@code name} table directly (TrueType/OpenType single fonts and
 * TrueType/OpenType collections), which is all ExternalFont needs to
 * label and select external subtitle fonts. This part is a real
 * implementation and does not depend on native libass.
 *
 * <p>Family name prefers name ID 16 (preferred family) over ID 1, style
 * name ID 17 over ID 2; Windows (platform 3, UTF-16BE) records win over
 * Unicode (platform 0) and Macintosh (platform 1, decoded as Latin-1
 * approximation of MacRoman) records. Files without a readable name
 * table yield an empty face list / null family name, which callers
 * already treat as an unsupported font.
 */
public final class LibassFontFile {

    private static final int MAX_FACES = 256;
    private static final int MAX_NAME_RECORDS = 4096;
    private static final int MAX_NAME_TABLE_BYTES = 16 * 1024 * 1024;

    private LibassFontFile() {
    }

    /** One face of a font file or collection. */
    public static final class Face {

        public final int index;
        public final boolean inCollection;
        public final String familyName;
        @Nullable
        public final String styleName;

        public Face(int index, boolean inCollection, String familyName, @Nullable String styleName) {
            this.index = index;
            this.inCollection = inCollection;
            this.familyName = familyName;
            this.styleName = styleName;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Face that)) return false;
            return index == that.index && inCollection == that.inCollection
                    && familyName.equals(that.familyName) && Objects.equals(styleName, that.styleName);
        }

        @Override
        public int hashCode() {
            return Objects.hash(index, inCollection, familyName, styleName);
        }

        @Override
        public String toString() {
            return "Face{index=" + index + ", inCollection=" + inCollection
                    + ", familyName=" + familyName + ", styleName=" + styleName + '}';
        }
    }

    /** All faces with a readable family name, in file order. */
    public static List<Face> listFaces(File file) throws IOException {
        if (file == null || !file.isFile()) return List.of();
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            long length = input.length();
            if (length < 12) return List.of();
            long tag = readUint32(input, 0);
            List<Face> faces = new ArrayList<>();
            if (tag == 0x74746366L) { // 'ttcf'
                long numFonts = readUint32(input, 8);
                if (numFonts <= 0 || numFonts > MAX_FACES) return List.of();
                for (int i = 0; i < numFonts; i++) {
                    long offset = readUint32(input, 12L + 4L * i);
                    Face face = readFace(input, offset, i, true);
                    if (face != null) faces.add(face);
                }
            } else {
                Face face = readFace(input, 0, 0, false);
                if (face != null) faces.add(face);
            }
            return List.copyOf(faces);
        }
    }

    /** Family name of the first face, or null when unreadable. */
    @Nullable
    public static String getFamilyName(File file) throws IOException {
        List<Face> faces = listFaces(file);
        return faces.isEmpty() ? null : faces.get(0).familyName;
    }

    @Nullable
    private static Face readFace(RandomAccessFile input, long offset, int index, boolean inCollection)
            throws IOException {
        long length = input.length();
        if (offset < 0 || offset + 12 > length) return null;
        int numTables = readUint16(input, offset + 4);
        if (numTables <= 0 || numTables > 512) return null;
        long nameTableOffset = -1;
        long nameTableLength = 0;
        for (int i = 0; i < numTables; i++) {
            long entry = offset + 12L + 16L * i;
            if (entry + 16 > length) return null;
            long tableTag = readUint32(input, entry);
            if (tableTag == 0x6E616D65L) { // 'name'
                nameTableOffset = readUint32(input, entry + 8);
                nameTableLength = readUint32(input, entry + 12);
                break;
            }
        }
        if (nameTableOffset < 0 || nameTableLength < 6 || nameTableLength > MAX_NAME_TABLE_BYTES
                || nameTableOffset + nameTableLength > length) {
            return null;
        }
        byte[] table = new byte[(int) nameTableLength];
        input.seek(nameTableOffset);
        input.readFully(table);
        String family = preferredName(table, 16, 1);
        if (family == null || family.isBlank()) return null;
        String style = preferredName(table, 17, 2);
        return new Face(index, inCollection, family.strip(),
                style == null || style.isBlank() ? null : style.strip());
    }

    @Nullable
    private static String preferredName(byte[] table, int preferredId, int fallbackId) {
        String name = readName(table, preferredId);
        return name != null ? name : readName(table, fallbackId);
    }

    @Nullable
    private static String readName(byte[] table, int nameId) {
        int count = uint16(table, 2);
        int stringOffset = uint16(table, 4);
        if (count > MAX_NAME_RECORDS) return null;
        String best = null;
        int bestScore = -1;
        for (int i = 0; i < count; i++) {
            int record = 6 + 12 * i;
            if (record + 12 > table.length) break;
            int platformId = uint16(table, record);
            int encodingId = uint16(table, record + 2);
            int languageId = uint16(table, record + 4);
            int recordNameId = uint16(table, record + 6);
            int recordLength = uint16(table, record + 8);
            int recordOffset = uint16(table, record + 10);
            if (recordNameId != nameId) continue;
            int start = stringOffset + recordOffset;
            if (start < 0 || start + recordLength > table.length || recordLength == 0) continue;
            Charset charset;
            int score;
            if (platformId == 3 && (encodingId == 1 || encodingId == 10)) {
                charset = StandardCharsets.UTF_16BE;
                score = languageId == 0x0409 ? 40 : 30;
            } else if (platformId == 0) {
                charset = StandardCharsets.UTF_16BE;
                score = 20;
            } else if (platformId == 1 && encodingId == 0) {
                charset = StandardCharsets.ISO_8859_1;
                score = languageId == 0 ? 10 : 5;
            } else {
                continue;
            }
            if (score <= bestScore) continue;
            String value = new String(table, start, recordLength, charset).replace("\u0000", "");
            if (value.isBlank()) continue;
            best = value;
            bestScore = score;
        }
        return best;
    }

    private static int uint16(byte[] data, int offset) {
        return (data[offset] & 0xFF) << 8 | data[offset + 1] & 0xFF;
    }

    private static int readUint16(RandomAccessFile input, long offset) throws IOException {
        input.seek(offset);
        return input.readUnsignedShort();
    }

    private static long readUint32(RandomAccessFile input, long offset) throws IOException {
        input.seek(offset);
        return input.readInt() & 0xFFFFFFFFL;
    }
}
