package androidx.media3.extractor.text;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Compatibility shim (added for the 5.9.8 port): decodes subtitle
 * script bytes of unknown encoding, new in upstream 5.9.8. Public
 * media3 1.11.2 has no such type.
 *
 * <p>Real implementation: BOMs select UTF-8 / UTF-16LE / UTF-16BE;
 * otherwise strict UTF-8 is tried, then GB18030 (the common
 * legacy encoding for Chinese ASS/SRT scripts), then ISO-8859-1
 * as the never-failing fallback.
 */
public final class CharsetDetector {

    private CharsetDetector() {
    }

    /** Decodes {@code data} to a string, detecting its charset. */
    public static String decode(byte[] data) {
        if (data == null || data.length == 0) return "";
        if (startsWith(data, 0xEF, 0xBB, 0xBF)) {
            return new String(data, 3, data.length - 3, StandardCharsets.UTF_8);
        }
        if (startsWith(data, 0xFF, 0xFE)) {
            return new String(data, 2, data.length - 2, StandardCharsets.UTF_16LE);
        }
        if (startsWith(data, 0xFE, 0xFF)) {
            return new String(data, 2, data.length - 2, StandardCharsets.UTF_16BE);
        }
        String utf8 = decodeStrict(data, StandardCharsets.UTF_8);
        if (utf8 != null) return utf8;
        String gb18030 = decodeStrict(data, Charset.forName("GB18030"));
        if (gb18030 != null) return gb18030;
        return new String(data, StandardCharsets.ISO_8859_1);
    }

    private static String decodeStrict(byte[] data, Charset charset) {
        try {
            CharBuffer decoded = charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data));
            return decoded.toString();
        } catch (CharacterCodingException error) {
            return null;
        }
    }

    private static boolean startsWith(byte[] data, int... prefix) {
        if (data.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if ((data[i] & 0xFF) != prefix[i]) return false;
        }
        return true;
    }
}
