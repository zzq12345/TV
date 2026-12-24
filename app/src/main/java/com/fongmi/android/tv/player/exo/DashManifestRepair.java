package com.fongmi.android.tv.player.exo;

import androidx.annotation.Nullable;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Repairs the XML faults sloppy MPD generators actually ship; null when
 * nothing was changed. The reported failure is "Manifest Malformed /
 * XmlPullParserException: unterminated entity ref": segment URLs carry a
 * raw {@code &} ({@code …?token=…&expires=…}) instead of {@code &amp;},
 * and Media3's strict XML parser refuses the whole manifest. Only
 * manifests that fail to parse as-is would need this, so
 * {@link MpdRepairDataSource} applies it to DASH manifest responses and
 * a well-formed manifest comes back byte-identical (null).
 */
final class DashManifestRepair {

    private static final Set<String> XML_ENTITIES = Set.of("amp", "lt", "gt", "quot", "apos");
    private static final Pattern ENCODING = Pattern.compile("encoding\\s*=\\s*[\"']([\\w.-]+)[\"']");
    // Root element, optionally namespace-prefixed (<mpd:MPD ...>), with a
    // name boundary so <MPDX> does not match.
    private static final Pattern ROOT_START = Pattern.compile("<(?:[A-Za-z_][\\w.-]*:)?MPD(?=[\\s/>])");
    private static final Pattern ROOT_END = Pattern.compile("</(?:[A-Za-z_][\\w.-]*:)?MPD\\s*>");
    private static final Pattern ENTITY_DECL = Pattern.compile("<!ENTITY\\s+([A-Za-z_][\\w.-]*)\\s");

    private DashManifestRepair() {
    }

    @Nullable
    static byte[] repair(byte[] bytes) {
        Charset charset = charsetOf(bytes);
        String text = new String(bytes, charset);
        String fixed = repair(text);
        if (fixed.equals(text)) return null;
        byte[] body = fixed.getBytes(charset);
        // Keep a BOM the manifest arrived with: the parser uses it to
        // recognise UTF-16.
        int bom = bomLength(bytes);
        if (bom == 0) return body;
        byte[] result = new byte[bom + body.length];
        System.arraycopy(bytes, 0, result, 0, bom);
        System.arraycopy(body, 0, result, bom, body.length);
        return result;
    }

    private static int bomLength(byte[] bytes) {
        if (bytes.length >= 3 && bytes[0] == (byte) 0xEF && bytes[1] == (byte) 0xBB && bytes[2] == (byte) 0xBF) return 3;
        // A lone 0xFF/0xFE first byte is junk, not a BOM: only the
        // matched pair counts, otherwise two junk bytes would be
        // prepended to the repaired manifest.
        if (bytes.length >= 2 && ((bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xFE)
                || (bytes[0] == (byte) 0xFE && bytes[1] == (byte) 0xFF))) return 2;
        return 0;
    }

    /** The declared encoding (or BOM), so titles in e.g. ISO-8859-1 survive the round trip. */
    private static Charset charsetOf(byte[] bytes) {
        if (bytes.length >= 3 && bytes[0] == (byte) 0xEF && bytes[1] == (byte) 0xBB && bytes[2] == (byte) 0xBF) {
            return StandardCharsets.UTF_8;
        }
        if (bytes.length >= 2 && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xFE) return StandardCharsets.UTF_16LE;
        if (bytes.length >= 2 && bytes[0] == (byte) 0xFE && bytes[1] == (byte) 0xFF) return StandardCharsets.UTF_16BE;
        // UTF-16 without a BOM is recognised by the NUL pattern of the
        // opening "<" (XML spec appendix F), exactly as the parser does.
        // Without this a valid UTF-16 manifest was decoded as UTF-8,
        // its NULs stripped and "&amp;" mangled to "&amp;amp;", then
        // re-served as UTF-8 bytes still declaring encoding="UTF-16".
        if (bytes.length >= 2 && bytes[0] == '<' && bytes[1] == 0) return StandardCharsets.UTF_16LE;
        if (bytes.length >= 2 && bytes[0] == 0 && bytes[1] == '<') return StandardCharsets.UTF_16BE;
        String head = new String(bytes, 0, Math.min(bytes.length, 256), StandardCharsets.ISO_8859_1);
        Matcher matcher = ENCODING.matcher(head);
        if (matcher.find()) {
            String declared = matcher.group(1);
            // The bytes here are ASCII-compatible (no UTF-16 pattern
            // above), so a UTF-16/32 declaration is a mislabel: trust
            // the bytes, not the declaration, or the round trip garbles
            // an otherwise readable manifest.
            String upper = declared.toUpperCase(java.util.Locale.ROOT);
            if (upper.startsWith("UTF-16") || upper.startsWith("UTF-32")) return StandardCharsets.UTF_8;
            try {
                return Charset.forName(declared);
            } catch (RuntimeException ignored) {
                // Unknown declared encoding: fall through to UTF-8.
            }
        }
        return StandardCharsets.UTF_8;
    }

    static String repair(String xml) {
        String text = xml.startsWith("\uFEFF") ? xml.substring(1) : xml;
        // Junk a PHP/proxy layer printed before the manifest, or after it.
        // The prolog start is the earliest of the XML declaration, a
        // DOCTYPE (its internal entities must survive, see below) and
        // the root element; only non-blank junk before that is dropped,
        // so a valid prolog is never stripped.
        Matcher root = ROOT_START.matcher(text);
        if (root.find() && root.start() > 0) {
            int start = root.start();
            int declaration = text.lastIndexOf("<?xml", root.start());
            if (declaration >= 0) start = Math.min(start, declaration);
            int doctype = text.lastIndexOf("<!DOCTYPE", root.start());
            if (doctype >= 0) start = Math.min(start, doctype);
            if (!text.substring(0, start).isBlank()) text = text.substring(start);
        }
        Matcher rootEnd = ROOT_END.matcher(text);
        int end = -1;
        int endLength = 0;
        while (rootEnd.find()) {
            end = rootEnd.start();
            endLength = rootEnd.end() - rootEnd.start();
        }
        if (end >= 0 && !text.substring(end + endLength).isBlank()) {
            // Trailing comments/PIs are valid XML misc and are kept;
            // only junk that is not markup is dropped.
            String tail = text.substring(end + endLength).trim();
            if (!tail.startsWith("<!--") && !tail.startsWith("<?")) {
                text = text.substring(0, end + endLength);
            }
        }
        // Entities the manifest itself defines in a DOCTYPE internal
        // subset are valid references, not faults: pass them through
        // instead of escaping them into literal text.
        Set<String> definedEntities = new HashSet<>();
        Matcher entity = ENTITY_DECL.matcher(text);
        while (entity.find()) definedEntities.add(entity.group(1));

        StringBuilder out = new StringBuilder(text.length() + 64);
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (text.startsWith("<!--", i)) {
                i = copyUntil(text, i, "-->", out);
            } else if (text.startsWith("<![CDATA[", i)) {
                i = copyUntil(text, i, "]]>", out);
            } else if (text.startsWith("<?", i)) {
                i = copyUntil(text, i, "?>", out);
            } else if (text.startsWith("<!", i)) {
                i = copyDeclaration(text, i, out);
            } else if (c == '<' && i + 1 < text.length()
                    && (Character.isLetter(text.charAt(i + 1)) || text.charAt(i + 1) == '_' || text.charAt(i + 1) == '/')) {
                i = copyTag(text, i, out, definedEntities);
            } else if (c == '<') {
                out.append("&lt;"); // a stray "<" in a title or URL
                i++;
            } else if (text.startsWith("]]>", i)) {
                out.append("]]&gt;");
                i += 3;
            } else if (c == '&') {
                i = copyAmpersand(text, i, out, definedEntities);
            } else if (isXmlChar(c)) {
                out.append(c);
                i++;
            } else {
                i++; // control characters XML 1.0 forbids
            }
        }
        return out.toString();
    }

    private static int copyUntil(String text, int start, String terminator, StringBuilder out) {
        int end = text.indexOf(terminator, start);
        int stop = end < 0 ? text.length() : end + terminator.length();
        out.append(text, start, stop);
        return stop;
    }

    /** {@code <!DOCTYPE …>} (an internal subset in {@code […]} may itself contain {@code >}). */
    private static int copyDeclaration(String text, int start, StringBuilder out) {
        int brackets = 0;
        char quote = 0;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '[') brackets++;
            else if (c == ']' && brackets > 0) brackets--;
            else if (c == '>' && brackets == 0) {
                out.append(text, start, i + 1);
                return i + 1;
            }
        }
        out.append(text, start, text.length());
        return text.length();
    }

    /** One tag, repairing {@code &} and stray {@code <} inside quoted attribute values (segment URLs live there). */
    private static int copyTag(String text, int start, StringBuilder out, Set<String> definedEntities) {
        char quote = 0;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0 && c == quote) {
                quote = 0;
                out.append(c);
            } else if (quote != 0 && c == '&') {
                i = copyAmpersand(text, i, out, definedEntities) - 1;
            } else if (quote != 0 && c == '<') {
                out.append("&lt;");
            } else if (quote == 0 && (c == '"' || c == '\'')) {
                quote = c;
                out.append(c);
            } else if (quote == 0 && c == '>') {
                out.append(c);
                return i + 1;
            } else if (isXmlChar(c)) {
                out.append(c);
            }
        }
        out.append('>'); // the tag was cut off; close it rather than lose the element
        return text.length();
    }

    /**
     * An {@code &} as XML allows it, or escaped. Valid references pass
     * through; a bare {@code &} in a URL query ({@code &expires=…}, the
     * reported fault) becomes {@code &amp;}, which the parser hands back
     * as {@code &}. HTML entities XML doesn't know ({@code &nbsp;})
     * become their character; unknown names stay literal.
     */
    private static int copyAmpersand(String text, int start, StringBuilder out, Set<String> definedEntities) {
        // Scan the reference name itself rather than searching for the
        // next ';' in a fixed window: a valid reference may be long
        // (&#0000000038;, &CounterClockwiseContourIntegral;) and entity
        // names may contain '-', '.' and '_'. A bare '&' in a URL query
        // stops at '=' (or another non-name character) and is escaped.
        int semi = start + 1;
        while (semi < text.length() && semi <= start + 40) {
            char c = text.charAt(semi);
            if (c == ';') break;
            if (!Character.isLetterOrDigit(c) && c != '#' && c != '-' && c != '.' && c != '_') {
                semi = -1;
                break;
            }
            semi++;
        }
        if (semi >= start + 2 && semi < text.length() && text.charAt(semi) == ';') {
            String name = text.substring(start + 1, semi);
            if (XML_ENTITIES.contains(name) || definedEntities.contains(name)) {
                out.append(text, start, semi + 1);
                return semi + 1;
            }
            if (name.startsWith("#x") || name.startsWith("#X")) {
                return copyNumeric(parseIntOrNull(name.substring(2), 16), text, start, semi, out);
            }
            if (name.startsWith("#")) {
                return copyNumeric(parseIntOrNull(name.substring(1), 10), text, start, semi, out);
            }
            if (!name.isEmpty() && (Character.isLetter(name.charAt(0)) || name.charAt(0) == '_')) {
                Integer code = HTML_ENTITIES.get(name);
                if (code != null) out.append("&#").append(code).append(';');
                else out.append("&amp;").append(name).append(';');
                return semi + 1;
            }
        }
        out.append("&amp;");
        return start + 1;
    }

    private static int copyNumeric(@Nullable Integer code, String text, int start, int semi, StringBuilder out) {
        if (code != null && isXmlCodePoint(code)) out.append(text, start, semi + 1);
        else out.append('\uFFFD'); // &#0; and friends: XML forbids them outright
        return semi + 1;
    }

    @Nullable
    private static Integer parseIntOrNull(String value, int radix) {
        try {
            return Integer.parseInt(value, radix);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isXmlChar(char c) {
        // U+FFFE/U+FFFF are not XML characters either.
        return c == '\t' || c == '\n' || c == '\r' || (c >= 0x20 && c != '\uFFFE' && c != '\uFFFF');
    }

    private static boolean isXmlCodePoint(int code) {
        return code == 0x9 || code == 0xA || code == 0xD
                || (code >= 0x20 && code <= 0xD7FF)
                || (code >= 0xE000 && code <= 0xFFFD)
                || (code >= 0x10000 && code <= 0x10FFFF);
    }

    /** The HTML entities that turn up in programme titles; XML only knows the five above. */
    private static final Map<String, Integer> HTML_ENTITIES = Map.ofEntries(
            Map.entry("nbsp", 160), Map.entry("iexcl", 161), Map.entry("cent", 162),
            Map.entry("pound", 163), Map.entry("curren", 164), Map.entry("yen", 165),
            Map.entry("brvbar", 166), Map.entry("sect", 167), Map.entry("uml", 168),
            Map.entry("copy", 169), Map.entry("ordf", 170), Map.entry("laquo", 171),
            Map.entry("not", 172), Map.entry("shy", 173), Map.entry("reg", 174),
            Map.entry("macr", 175), Map.entry("deg", 176), Map.entry("plusmn", 177),
            Map.entry("sup2", 178), Map.entry("sup3", 179), Map.entry("acute", 180),
            Map.entry("micro", 181), Map.entry("para", 182), Map.entry("middot", 183),
            Map.entry("cedil", 184), Map.entry("sup1", 185), Map.entry("ordm", 186),
            Map.entry("raquo", 187), Map.entry("frac14", 188), Map.entry("frac12", 189),
            Map.entry("frac34", 190), Map.entry("iquest", 191), Map.entry("Agrave", 192),
            Map.entry("Aacute", 193), Map.entry("Acirc", 194), Map.entry("Atilde", 195),
            Map.entry("Auml", 196), Map.entry("Aring", 197), Map.entry("AElig", 198),
            Map.entry("Ccedil", 199), Map.entry("Egrave", 200), Map.entry("Eacute", 201),
            Map.entry("Ecirc", 202), Map.entry("Euml", 203), Map.entry("Igrave", 204),
            Map.entry("Iacute", 205), Map.entry("Icirc", 206), Map.entry("Iuml", 207),
            Map.entry("ETH", 208), Map.entry("Ntilde", 209), Map.entry("Ograve", 210),
            Map.entry("Oacute", 211), Map.entry("Ocirc", 212), Map.entry("Otilde", 213),
            Map.entry("Ouml", 214), Map.entry("times", 215), Map.entry("Oslash", 216),
            Map.entry("Ugrave", 217), Map.entry("Uacute", 218), Map.entry("Ucirc", 219),
            Map.entry("Uuml", 220), Map.entry("Yacute", 221), Map.entry("THORN", 222),
            Map.entry("szlig", 223), Map.entry("agrave", 224), Map.entry("aacute", 225),
            Map.entry("acirc", 226), Map.entry("atilde", 227), Map.entry("auml", 228),
            Map.entry("aring", 229), Map.entry("aelig", 230), Map.entry("ccedil", 231),
            Map.entry("egrave", 232), Map.entry("eacute", 233), Map.entry("ecirc", 234),
            Map.entry("euml", 235), Map.entry("igrave", 236), Map.entry("iacute", 237),
            Map.entry("icirc", 238), Map.entry("iuml", 239), Map.entry("eth", 240),
            Map.entry("ntilde", 241), Map.entry("ograve", 242), Map.entry("oacute", 243),
            Map.entry("ocirc", 244), Map.entry("otilde", 245), Map.entry("ouml", 246),
            Map.entry("divide", 247), Map.entry("oslash", 248), Map.entry("ugrave", 249),
            Map.entry("uacute", 250), Map.entry("ucirc", 251), Map.entry("uuml", 252),
            Map.entry("yacute", 253), Map.entry("thorn", 254), Map.entry("yuml", 255),
            Map.entry("ndash", 8211), Map.entry("mdash", 8212), Map.entry("lsquo", 8216),
            Map.entry("rsquo", 8217), Map.entry("ldquo", 8220), Map.entry("rdquo", 8221),
            Map.entry("bull", 8226), Map.entry("hellip", 8230), Map.entry("prime", 8242),
            Map.entry("Prime", 8243), Map.entry("euro", 8364), Map.entry("trade", 8482),
            Map.entry("larr", 8592), Map.entry("uarr", 8593), Map.entry("rarr", 8594),
            Map.entry("darr", 8595), Map.entry("harr", 8596), Map.entry("minus", 8722),
            Map.entry("lowast", 8727), Map.entry("radic", 8730), Map.entry("infin", 8734),
            Map.entry("cap", 8745), Map.entry("cup", 8746), Map.entry("ne", 8800),
            Map.entry("equiv", 8801), Map.entry("le", 8804), Map.entry("ge", 8805));
}
