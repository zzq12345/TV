package androidx.media3.exoplayer.dash.manifest;

import android.net.Uri;
import android.util.Base64;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * Compatibility shim (added for the 5.9.8 port): writes a static
 * single-segment DASH manifest (SegmentBase with initialization /
 * index byte ranges) as a {@code data:} URI, new in upstream
 * 5.9.8. Public media3 1.11.2 has no such type.
 *
 * <p>Real implementation of the 5.9.3 YouTube MPD writer it
 * replaced: one AdaptationSet per representation, BaseURL carrying
 * the (possibly {@code sabr://}) track URL, and SegmentBase ranges
 * so the public DashManifestParser / SegmentBase index handling
 * can seek within the single file. The {@code alternate} flag and
 * audio role flags become DASH Role descriptors, which the public
 * parser maps back to role flags; format labels become Label
 * elements.
 *
 * <p>Degradation: HDR color info is not written (the public parser
 * only derives ColorInfo for Dolby Vision), so HDR representations
 * rely on their label and codec profile for identification.
 */
public final class SingleSegmentDashManifest {

    /** One single-segment representation. Ranges are inclusive byte ranges. */
    public static final class Representation {

        public final Format format;
        public final String url;
        public final long initStart;
        public final long initEnd;
        public final long indexStart;
        public final long indexEnd;
        public final boolean alternate;

        public Representation(Format format, String url, long initStart, long initEnd,
                              long indexStart, long indexEnd, boolean alternate) {
            this.format = format;
            this.url = url;
            this.initStart = initStart;
            this.initEnd = initEnd;
            this.indexStart = indexStart;
            this.indexEnd = indexEnd;
            this.alternate = alternate;
        }
    }

    private SingleSegmentDashManifest() {
    }

    /**
     * Writes the manifest for the given video/audio representations
     * and returns it as a base64 {@code data:} URI.
     */
    public static Uri writeDataUri(long durationSeconds, List<Representation> videos,
                                   List<Representation> audios) throws IOException {
        String xml = writeXml(durationSeconds, videos, audios);
        String encoded = Base64.encodeToString(xml.getBytes(StandardCharsets.UTF_8),
                Base64.NO_WRAP);
        return Uri.parse("data:" + MimeTypes.APPLICATION_MPD + ";base64," + encoded);
    }

    static String writeXml(long durationSeconds, List<Representation> videos,
                           List<Representation> audios) {
        String duration = "PT" + Math.max(0, durationSeconds) + "S";
        StringBuilder xml = new StringBuilder();
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>");
        xml.append("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\"")
                .append(" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"")
                .append(" xsi:schemaLocation=\"urn:mpeg:dash:schema:mpd:2011 DASH-MPD.xsd\"")
                .append(" type=\"static\"")
                .append(" mediaPresentationDuration=\"").append(duration).append('"')
                .append(" minBufferTime=\"PT1.500S\"")
                .append(" profiles=\"urn:mpeg:dash:profile:isoff-on-demand:2011\">");
        xml.append("<Period duration=\"").append(duration).append("\" start=\"PT0S\">");
        for (Representation video : videos) appendRepresentation(xml, video, true);
        for (Representation audio : audios) appendRepresentation(xml, audio, false);
        xml.append("</Period></MPD>");
        return xml.toString();
    }

    private static void appendRepresentation(StringBuilder xml, Representation representation,
                                             boolean video) {
        Format format = representation.format;
        String contentType = video ? "video" : "audio";
        String mimeType = format.containerMimeType != null
                ? format.containerMimeType : format.sampleMimeType;
        xml.append("<AdaptationSet contentType=\"").append(contentType).append('"');
        if (mimeType != null) xml.append(" mimeType=\"").append(escape(mimeType)).append('"');
        if (format.language != null) {
            xml.append(" lang=\"").append(escape(format.language)).append('"');
        }
        xml.append(" subsegmentAlignment=\"true\">");
        xml.append("<ContentComponent contentType=\"").append(contentType).append("\"/>");
        String role = roleValue(representation, video);
        if (role != null) {
            xml.append("<Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"")
                    .append(role).append("\"/>");
        }
        if (format.label != null) {
            xml.append("<Label>").append(escape(format.label)).append("</Label>");
        }
        xml.append("<Representation");
        if (format.id != null) xml.append(" id=\"").append(escape(format.id)).append('"');
        int bandwidth = format.averageBitrate != Format.NO_VALUE
                ? format.averageBitrate : format.bitrate;
        if (bandwidth != Format.NO_VALUE && bandwidth > 0) {
            xml.append(" bandwidth=\"").append(bandwidth).append('"');
        }
        if (format.codecs != null) {
            xml.append(" codecs=\"").append(escape(format.codecs)).append('"');
        }
        if (mimeType != null) xml.append(" mimeType=\"").append(escape(mimeType)).append('"');
        if (video) {
            if (format.width != Format.NO_VALUE) {
                xml.append(" width=\"").append(format.width).append('"');
            }
            if (format.height != Format.NO_VALUE) {
                xml.append(" height=\"").append(format.height).append('"');
            }
            if (format.frameRate != Format.NO_VALUE) {
                xml.append(" frameRate=\"")
                        .append(String.format(Locale.ROOT, "%s", trimFloat(format.frameRate)))
                        .append('"');
            }
            xml.append(" maxPlayoutRate=\"1\" startWithSAP=\"1\"");
        } else if (format.sampleRate != Format.NO_VALUE) {
            xml.append(" audioSamplingRate=\"").append(format.sampleRate).append('"');
        }
        xml.append('>');
        if (!video && format.channelCount != Format.NO_VALUE && format.channelCount > 0) {
            xml.append("<AudioChannelConfiguration")
                    .append(" schemeIdUri=\"urn:mpeg:dash:23003:3:audio_channel_configuration:2011\"")
                    .append(" value=\"").append(format.channelCount).append("\"/>");
        }
        xml.append("<BaseURL>").append(escape(representation.url)).append("</BaseURL>");
        if (isRange(representation.indexStart, representation.indexEnd)
                || isRange(representation.initStart, representation.initEnd)) {
            xml.append("<SegmentBase");
            if (isRange(representation.indexStart, representation.indexEnd)) {
                xml.append(" indexRange=\"").append(representation.indexStart)
                        .append('-').append(representation.indexEnd).append('"');
            }
            xml.append('>');
            if (isRange(representation.initStart, representation.initEnd)) {
                xml.append("<Initialization range=\"").append(representation.initStart)
                        .append('-').append(representation.initEnd).append("\"/>");
            }
            xml.append("</SegmentBase>");
        }
        xml.append("</Representation></AdaptationSet>");
    }

    @Nullable
    private static String roleValue(Representation representation, boolean video) {
        if (representation.alternate) return "alternate";
        int roleFlags = representation.format.roleFlags;
        if ((roleFlags & C.ROLE_FLAG_DUB) != 0) return "dub";
        if ((roleFlags & C.ROLE_FLAG_DESCRIBES_VIDEO) != 0) return "description";
        if ((roleFlags & C.ROLE_FLAG_ALTERNATE) != 0) return "alternate";
        if ((roleFlags & C.ROLE_FLAG_MAIN) != 0) return "main";
        return video ? "main" : null;
    }

    private static boolean isRange(long start, long end) {
        return start >= 0 && end >= start;
    }

    private static String trimFloat(float value) {
        return value == Math.rint(value)
                ? String.valueOf((long) value)
                : String.valueOf(value);
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
