package com.fongmi.android.tv.player.exo;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Conservative HLS media-playlist ad filter (app-layer replacement for the
 * private MediaItem adblock flag, which public media3 does not have).
 *
 * <p>Design rule: rather miss an ad than delete content. A segment group is
 * removed only when ALL of these hold:
 * <ul>
 *   <li>the playlist is VOD ({@code #EXT-X-ENDLIST} present) and is a media
 *       playlist (master playlists are returned untouched);</li>
 *   <li>the group is separated from its neighbours by
 *       {@code #EXT-X-DISCONTINUITY};</li>
 *   <li>every segment in the group is hosted on a different host than the
 *       majority host of the playlist (or matches a known ad host/path);</li>
 *   <li>the group's total duration is at most {@link #MAX_AD_GROUP_SECONDS};</li>
 *   <li>removing it keeps at least half of the total duration, and the group
 *       carries no {@code #EXT-X-KEY}/{@code #EXT-X-MAP} state that later
 *       segments might rely on.</li>
 * </ul>
 * Anything ambiguous returns the original playlist unchanged. Live playlists
 * are not filtered: removing segments there would shift
 * {@code #EXT-X-MEDIA-SEQUENCE} numbering (and implicit IVs), so they are
 * passed through as-is.
 */
final class HlsAdFilter {

    static final double MAX_AD_GROUP_SECONDS = 60.0;

    /** Hosts that only serve advertising; a segment from one is an ad. */
    private static final String[] AD_HOSTS = {
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "adservice.google.com", "amazon-adsystem.com", "adsrvr.org",
            "adnxs.com", "rubiconproject.com", "pubmatic.com", "openx.net",
            "smartadserver.com", "criteo.com", "taboola.com", "outbrain.com",
    };

    /** Path fragments that unambiguously mark an ad segment. */
    private static final String[] AD_PATH_MARKERS = {
            "/ads/", "/adserver/", "/ad-server/", "/advertisement/",
            "/vast/", "/vpaid/",
    };

    private HlsAdFilter() {
    }

    private static final class Segment {
        final List<String> tags = new ArrayList<>();
        String uri;
        double duration;
        String host;
        boolean adMarked;
    }

    private static final class Group {
        final List<Segment> segments = new ArrayList<>();
        double duration;
        boolean hasKeyOrMap;
    }

    /**
     * Returns the filtered playlist, or {@code playlist} unchanged when no
     * group qualifies (the common case).
     */
    static String filter(String playlist, String playlistUrl) {
        if (playlist == null || !playlist.contains("#EXTINF")) return playlist;
        if (playlist.contains("#EXT-X-STREAM-INF")) return playlist; // master
        if (!playlist.contains("#EXT-X-ENDLIST")) return playlist; // live
        if (!playlist.contains("#EXT-X-DISCONTINUITY") && !containsAdMarker(playlist)) return playlist;

        String[] lines = playlist.split("\\r?\\n", -1);
        List<String> header = new ArrayList<>();
        List<Group> groups = new ArrayList<>();
        List<String> trailer = new ArrayList<>();
        Group group = new Group();
        groups.add(group);
        Segment pending = new Segment();
        boolean seenSegment = false;
        boolean inTrailer = false;

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (inTrailer) {
                trailer.add(line);
                continue;
            }
            if (line.equals("#EXT-X-ENDLIST")) {
                inTrailer = true;
                trailer.add(line);
                continue;
            }
            if (line.equals("#EXT-X-DISCONTINUITY")) {
                if (!group.segments.isEmpty()) {
                    group = new Group();
                    groups.add(group);
                }
                continue;
            }
            if (line.startsWith("#")) {
                if (!seenSegment && pending.tags.isEmpty() && isHeaderTag(line)) {
                    header.add(line);
                } else {
                    pending.tags.add(line);
                    if (line.startsWith("#EXTINF")) pending.duration = parseDuration(line);
                    if (line.startsWith("#EXT-X-KEY") || line.startsWith("#EXT-X-MAP")) group.hasKeyOrMap = true;
                }
                continue;
            }
            // Segment URI.
            pending.uri = line;
            pending.host = hostOf(resolve(playlistUrl, line));
            pending.adMarked = isAdMarked(pending.host, line);
            group.segments.add(pending);
            group.duration += pending.duration;
            seenSegment = true;
            pending = new Segment();
        }
        if (!seenSegment || groups.size() < 2 && !anyAdMarked(groups)) return playlist;

        String mainHost = majorityHost(groups);
        if (mainHost == null) mainHost = hostOf(playlistUrl);

        double total = 0;
        for (Group g : groups) total += g.duration;
        if (total <= 0) return playlist;

        List<Group> kept = new ArrayList<>();
        double removed = 0;
        for (Group g : groups) {
            if (isAdGroup(g, mainHost, groups.size())) {
                removed += g.duration;
            } else {
                kept.add(g);
            }
        }
        if (removed <= 0 || kept.isEmpty()) return playlist;
        // Safety net: never remove half or more of the programme.
        if (removed >= total / 2) return playlist;
        // A removed group must not carry key/map state later segments need.
        for (Group g : groups) {
            if (!kept.contains(g) && g.hasKeyOrMap) return playlist;
        }

        StringBuilder out = new StringBuilder();
        for (String line : header) out.append(line).append('\n');
        for (int i = 0; i < kept.size(); i++) {
            if (i > 0) out.append("#EXT-X-DISCONTINUITY\n");
            for (Segment segment : kept.get(i).segments) {
                for (String tag : segment.tags) out.append(tag).append('\n');
                out.append(segment.uri).append('\n');
            }
        }
        for (String line : trailer) out.append(line).append('\n');
        return out.toString();
    }

    private static boolean isAdGroup(Group group, String mainHost, int groupCount) {
        if (group.segments.isEmpty() || group.duration > MAX_AD_GROUP_SECONDS) return false;
        if (groupCount < 2 && !allAdMarked(group)) return false;
        for (Segment segment : group.segments) {
            boolean foreign = segment.host != null && mainHost != null && !segment.host.equals(mainHost);
            if (!foreign && !segment.adMarked) return false;
        }
        return true;
    }

    private static boolean allAdMarked(Group group) {
        for (Segment segment : group.segments) if (!segment.adMarked) return false;
        return !group.segments.isEmpty();
    }

    private static boolean anyAdMarked(List<Group> groups) {
        for (Group g : groups) for (Segment s : g.segments) if (s.adMarked) return true;
        return false;
    }

    private static boolean isHeaderTag(String line) {
        return line.startsWith("#EXTM3U")
                || line.startsWith("#EXT-X-VERSION")
                || line.startsWith("#EXT-X-TARGETDURATION")
                || line.startsWith("#EXT-X-MEDIA-SEQUENCE")
                || line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE")
                || line.startsWith("#EXT-X-PLAYLIST-TYPE")
                || line.startsWith("#EXT-X-INDEPENDENT-SEGMENTS")
                || line.startsWith("#EXT-X-START");
    }

    private static double parseDuration(String extinf) {
        int colon = extinf.indexOf(':');
        int comma = extinf.indexOf(',', colon);
        try {
            return Double.parseDouble(extinf.substring(colon + 1, comma < 0 ? extinf.length() : comma).trim());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static boolean containsAdMarker(String playlist) {
        String lower = playlist.toLowerCase(Locale.ROOT);
        for (String host : AD_HOSTS) if (lower.contains(host)) return true;
        for (String marker : AD_PATH_MARKERS) if (lower.contains(marker)) return true;
        return false;
    }

    private static boolean isAdMarked(String host, String uri) {
        if (host != null) {
            for (String adHost : AD_HOSTS) {
                if (host.equals(adHost) || host.endsWith("." + adHost)) return true;
            }
        }
        String lower = uri.toLowerCase(Locale.ROOT);
        for (String marker : AD_PATH_MARKERS) if (lower.contains(marker)) return true;
        return false;
    }

    private static String majorityHost(List<Group> groups) {
        Map<String, Integer> counts = new HashMap<>();
        int total = 0;
        for (Group g : groups) {
            for (Segment s : g.segments) {
                if (s.host == null) continue;
                counts.merge(s.host, 1, Integer::sum);
                total++;
            }
        }
        String best = null;
        int bestCount = 0;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > bestCount) {
                best = entry.getKey();
                bestCount = entry.getValue();
            }
        }
        return bestCount * 2 > total ? best : null;
    }

    private static String resolve(String base, String uri) {
        try {
            return URI.create(base).resolve(uri).toString();
        } catch (RuntimeException e) {
            return uri;
        }
    }

    private static String hostOf(String url) {
        if (url == null) return null;
        try {
            String host = URI.create(url).getHost();
            return host == null ? null : host.toLowerCase(Locale.ROOT);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
