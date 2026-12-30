package com.fongmi.android.tv.player.exo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HlsAdFilterTest {

    private static final String BASE = "https://cdn.example.com/video/index.m3u8";

    private static String segments(String uriPrefix, int count, double duration) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < count; i++) {
            out.append("#EXTINF:").append(duration).append(",\n");
            out.append(uriPrefix).append(i).append(".ts\n");
        }
        return out.toString();
    }

    private static String playlist(String body) {
        return "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:15\n"
                + body + "#EXT-X-ENDLIST\n";
    }

    @Test
    public void sameHostDifferentPrefixPrerollOver60SecondsRemoved() {
        // 90s same-host pre-roll from a different path prefix: the old
        // foreign-host/60s rules both missed this.
        String playlist = playlist(
                segments("https://cdn.example.com/pre/seg-", 6, 15)
                        + segments("https://cdn.example.com/video/movie/seg-", 20, 10));
        String result = HlsAdFilter.filter(playlist, BASE);
        assertFalse(result.contains("/pre/"));
        assertTrue(result.contains("/video/movie/seg-0.ts"));
        assertTrue(result.contains("/video/movie/seg-19.ts"));
    }

    @Test
    public void cueOutBlockRemoved() {
        String playlist = playlist(
                segments("https://cdn.example.com/video/seg-", 10, 10)
                        + "#EXT-X-CUE-OUT:30\n"
                        + segments("https://cdn.example.com/video/cueseg-", 3, 10)
                        + "#EXT-X-CUE-IN\n"
                        + segments("https://cdn.example.com/video/part2-", 10, 10));
        String result = HlsAdFilter.filter(playlist, BASE);
        assertFalse(result.contains("cueseg-"));
        assertFalse(result.contains("#EXT-X-CUE"));
        assertTrue(result.contains("part2-0.ts"));
    }

    @Test
    public void scte35BlockRemoved() {
        String playlist = playlist(
                segments("https://cdn.example.com/video/seg-", 10, 10)
                        + "#EXT-X-SCTE35-OUT\n"
                        + segments("https://cdn.example.com/video/scteseg-", 2, 15)
                        + "#EXT-X-SCTE35-IN\n"
                        + segments("https://cdn.example.com/video/part2-", 10, 10));
        String result = HlsAdFilter.filter(playlist, BASE);
        assertFalse(result.contains("scteseg-"));
        assertTrue(result.contains("part2-0.ts"));
    }

    @Test
    public void adTitleSegmentsRemoved() {
        String playlist = playlist(
                segments("https://cdn.example.com/video/seg-", 10, 10)
                        + "#EXTINF:15,广告\nhttps://cdn.example.com/video/tseg-0.ts\n"
                        + "#EXTINF:15,广告\nhttps://cdn.example.com/video/tseg-1.ts\n"
                        + segments("https://cdn.example.com/video/part2-", 10, 10));
        String result = HlsAdFilter.filter(playlist, BASE);
        assertFalse(result.contains("tseg-"));
        assertTrue(result.contains("part2-0.ts"));
    }

    @Test
    public void explicitBreakOver180SecondsKept() {
        String playlist = playlist(
                "#EXT-X-CUE-OUT:200\n"
                        + segments("https://cdn.example.com/video/cueseg-", 10, 20)
                        + "#EXT-X-CUE-IN\n"
                        + segments("https://cdn.example.com/video/seg-", 30, 10));
        assertEquals(playlist, HlsAdFilter.filter(playlist, BASE));
    }

    @Test
    public void normalSamePrefixPlaylistUnchanged() {
        String playlist = playlist(
                segments("https://cdn.example.com/video/seg-", 10, 10)
                        + "#EXT-X-DISCONTINUITY\n"
                        + segments("https://cdn.example.com/video/part2-", 10, 10));
        assertEquals(playlist, HlsAdFilter.filter(playlist, BASE));
    }

    @Test
    public void sameHostDifferentPrefixMidrollSameDurationKept() {
        // Different prefix alone, mid-playlist, same segment durations,
        // no other signal: not enough evidence, keep the content.
        String playlist = playlist(
                segments("https://cdn.example.com/video/seg-", 10, 10)
                        + segments("https://cdn.example.com/insert/seg-", 3, 10)
                        + segments("https://cdn.example.com/video/part2-", 10, 10));
        assertEquals(playlist, HlsAdFilter.filter(playlist, BASE));
    }

    @Test
    public void sameHostDifferentPrefixUniformShortMidrollRemoved() {
        String playlist = playlist(
                segments("https://cdn.example.com/video/seg-", 10, 10)
                        + segments("https://cdn.example.com/insert/seg-", 6, 2)
                        + segments("https://cdn.example.com/video/part2-", 10, 10));
        String result = HlsAdFilter.filter(playlist, BASE);
        assertFalse(result.contains("/insert/"));
        assertTrue(result.contains("part2-0.ts"));
    }

    @Test
    public void foreignHostDiscontinuityGroupRemoved() {
        String playlist = playlist(
                segments("https://cdn.example.com/video/seg-", 10, 10)
                        + "#EXT-X-DISCONTINUITY\n"
                        + segments("https://other.example.net/x/seg-", 3, 10)
                        + "#EXT-X-DISCONTINUITY\n"
                        + segments("https://cdn.example.com/video/part2-", 10, 10));
        String result = HlsAdFilter.filter(playlist, BASE);
        assertFalse(result.contains("other.example.net"));
        assertTrue(result.contains("part2-0.ts"));
    }

    @Test
    public void rotatingCdnPrefixesKept() {
        // A foreign prefix recurring all through the playlist is CDN
        // rotation (content), not a series of ad breaks.
        StringBuilder body = new StringBuilder();
        for (int block = 0; block < 8; block++) {
            body.append(segments("https://cdn.example.com/video/b" + block + "-", 4, 10));
            body.append(segments("https://cdn2.example.com/video/b" + block + "-", 1, 10));
        }
        String playlist = playlist(body.toString());
        assertEquals(playlist, HlsAdFilter.filter(playlist, BASE));
    }

    @Test
    public void adPathBoundaryDoesNotMatchAdventure() {
        String playlist = playlist(
                segments("https://cdn.example.com/adventure/movie-", 20, 10));
        assertEquals(playlist, HlsAdFilter.filter(playlist, BASE));
    }

    @Test
    public void keyAndMapInheritedByFirstKeptSegment() {
        String key = "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\",IV=0x00000000000000000000000000000001";
        String map = "#EXT-X-MAP:URI=\"init.mp4\"";
        String playlist = playlist(
                key + "\n" + map + "\n"
                        + segments("https://cdn.example.com/pre/seg-", 3, 10)
                        + segments("https://cdn.example.com/video/movie/seg-", 20, 10));
        String result = HlsAdFilter.filter(playlist, BASE);
        assertFalse(result.contains("/pre/"));
        assertTrue(result.contains(key));
        assertTrue(result.contains(map));
        assertTrue(result.indexOf(key) < result.indexOf("/video/movie/seg-0.ts"));
        assertTrue(result.indexOf(map) < result.indexOf("/video/movie/seg-0.ts"));
        assertFalse(result.contains("#EXT-X-MEDIA-SEQUENCE"));
    }

    @Test
    public void ambiguousKeyRunKeptWhileOtherAdRemoved() {
        String keyA = "#EXT-X-KEY:METHOD=AES-128,URI=\"a.bin\",IV=0x00000000000000000000000000000001";
        String keyB = "#EXT-X-KEY:METHOD=AES-128,URI=\"b.bin\",IV=0x00000000000000000000000000000002";
        String playlist = playlist(
                segments("https://cdn.example.com/pre/seg-", 2, 10)
                        + keyA + "\n"
                        + segments("https://cdn.example.com/video/seg-", 10, 10)
                        + "#EXT-X-DISCONTINUITY\n" + keyB + "\n"
                        + segments("https://cdn.example.com/insert/seg-", 5, 2)
                        + "#EXT-X-DISCONTINUITY\n"
                        + segments("https://cdn.example.com/video/part2-", 10, 10));
        String result = HlsAdFilter.filter(playlist, BASE);
        // Head pre-roll goes; the mid run stays because the following
        // content has no key of its own and earlier key state differs.
        assertFalse(result.contains("/pre/"));
        assertTrue(result.contains("/insert/seg-0.ts"));
        assertTrue(result.contains(keyB));
    }

    @Test
    public void implicitIvHeadRemovalBumpsMediaSequence() {
        String key = "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"";
        String playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:15\n#EXT-X-MEDIA-SEQUENCE:5\n"
                + key + "\n"
                + segments("https://cdn.example.com/pre/seg-", 2, 10)
                + segments("https://cdn.example.com/video/movie/seg-", 20, 10)
                + "#EXT-X-ENDLIST\n";
        String result = HlsAdFilter.filter(playlist, BASE);
        assertFalse(result.contains("/pre/"));
        assertTrue(result.contains("#EXT-X-MEDIA-SEQUENCE:7"));
        assertTrue(result.contains(key));
    }

    @Test
    public void implicitIvMidrollKept() {
        String key = "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"";
        String playlist = playlist(
                key + "\n"
                        + segments("https://cdn.example.com/video/seg-", 10, 10)
                        + segments("https://cdn.example.com/insert/seg-", 6, 2)
                        + segments("https://cdn.example.com/video/part2-", 10, 10));
        assertEquals(playlist, HlsAdFilter.filter(playlist, BASE));
    }

    @Test
    public void removalOfHalfOrMoreReturnsOriginal() {
        String playlist = playlist(
                "#EXT-X-CUE-OUT:100\n"
                        + segments("https://cdn.example.com/video/cueseg-", 5, 20)
                        + "#EXT-X-CUE-IN\n"
                        + segments("https://cdn.example.com/video/seg-", 9, 10));
        assertEquals(playlist, HlsAdFilter.filter(playlist, BASE));
    }

    @Test
    public void livePlaylistUnchanged() {
        String playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXT-X-CUE-OUT:30\n"
                + segments("https://cdn.example.com/video/cueseg-", 3, 10)
                + "#EXT-X-CUE-IN\n"
                + segments("https://cdn.example.com/video/seg-", 3, 10);
        assertEquals(playlist, HlsAdFilter.filter(playlist, BASE));
    }

    private static final String LIANGZI_BASE = "https://vip.lz-cdn.example.com/video/index.m3u8";
    private static final String LIANGZI_SEG = "https://vip.lz-cdn.example.com/video/";

    private static String liangziMidroll(double firstAdDuration) {
        return playlist(
                segments(LIANGZI_SEG + "seg-", 20, 10)
                        + "#EXT-X-DISCONTINUITY\n"
                        + "#EXTINF:" + firstAdDuration + ",\n" + LIANGZI_SEG + "adseg-0.ts\n"
                        + segments(LIANGZI_SEG + "adsegx-", 2, 6)
                        + "#EXT-X-DISCONTINUITY\n"
                        + segments(LIANGZI_SEG + "part2-", 20, 10));
    }

    @Test
    public void liangziSamePrefixAdBreaksRemoved() {
        for (double first : new double[]{6.433333, 6.666667, 15.5}) {
            String result = HlsAdFilter.filter(liangziMidroll(first), LIANGZI_BASE);
            assertFalse("first=" + first, result.contains("adseg"));
            assertTrue(result.contains("part2-0.ts"));
            assertTrue(result.contains("seg-0.ts"));
        }
    }

    @Test
    public void liangziHeadAdBreakRemoved() {
        String playlist = playlist(
                "#EXTINF:6.433333,\n" + LIANGZI_SEG + "adseg-0.ts\n"
                        + segments(LIANGZI_SEG + "adsegx-", 2, 6)
                        + "#EXT-X-DISCONTINUITY\n"
                        + segments(LIANGZI_SEG + "seg-", 30, 10));
        String result = HlsAdFilter.filter(playlist, LIANGZI_BASE);
        assertFalse(result.contains("adseg"));
        assertTrue(result.contains("seg-0.ts"));
    }

    @Test
    public void nonLiangziSameDurationKept() {
        String playlist = playlist(
                segments("https://cdn.example.com/video/seg-", 20, 10)
                        + "#EXT-X-DISCONTINUITY\n"
                        + "#EXTINF:6.433333,\nhttps://cdn.example.com/video/adseg-0.ts\n"
                        + segments("https://cdn.example.com/video/adsegx-", 2, 6)
                        + "#EXT-X-DISCONTINUITY\n"
                        + segments("https://cdn.example.com/video/part2-", 20, 10));
        assertEquals(playlist, HlsAdFilter.filter(playlist, BASE));
    }

    @Test
    public void liangziNonSignatureDurationKept() {
        String playlist = liangziMidroll(8.0);
        assertEquals(playlist, HlsAdFilter.filter(playlist, LIANGZI_BASE));
    }

    @Test
    public void liangziBreakOver120SecondsKept() {
        String playlist = playlist(
                segments(LIANGZI_SEG + "seg-", 30, 10)
                        + "#EXT-X-DISCONTINUITY\n"
                        + "#EXTINF:6.433333,\n" + LIANGZI_SEG + "adseg-0.ts\n"
                        + segments(LIANGZI_SEG + "adsegx-", 12, 10)
                        + "#EXT-X-DISCONTINUITY\n"
                        + segments(LIANGZI_SEG + "part2-", 30, 10));
        assertEquals(playlist, HlsAdFilter.filter(playlist, LIANGZI_BASE));
    }

    // Auto-detection: no host/signature needed, shape alone decides.
    // Content parts are 300s, breaks are same host/prefix as content.

    private static String autoBreakPlaylist(double... breakSeconds) {
        StringBuilder body = new StringBuilder();
        body.append(segments("https://cdn.example.com/video/seg-", 30, 10));
        for (int i = 0; i < breakSeconds.length; i++) {
            body.append("#EXT-X-DISCONTINUITY\n");
            body.append("#EXTINF:").append(breakSeconds[i]).append(",\n");
            body.append("https://cdn.example.com/video/break").append(i).append(".ts\n");
            body.append("#EXT-X-DISCONTINUITY\n");
            body.append(segments("https://cdn.example.com/video/part" + i + "-", 30, 10));
        }
        return playlist(body.toString());
    }

    @Test
    public void autoRepeatedSmallDiscontinuityBreaksRemoved() {
        String result = HlsAdFilter.filter(autoBreakPlaylist(25, 40), BASE);
        assertFalse(result.contains("break0.ts"));
        assertFalse(result.contains("break1.ts"));
        assertTrue(result.contains("seg-0.ts"));
        assertTrue(result.contains("part1-29.ts"));
    }

    @Test
    public void autoSingleShortDiscontinuityBreakRemoved() {
        String result = HlsAdFilter.filter(autoBreakPlaylist(20), BASE);
        assertFalse(result.contains("break0.ts"));
        assertTrue(result.contains("part0-0.ts"));
    }

    @Test
    public void autoSingleLongerBreakKeptWithoutRepetition() {
        // A lone 50s chunk may be a scene; repetition would remove it.
        String playlist = autoBreakPlaylist(50);
        assertEquals(playlist, HlsAdFilter.filter(playlist, BASE));
    }

    @Test
    public void autoHeadBreakRemoved() {
        String playlist = playlist(
                "#EXTINF:15,\nhttps://cdn.example.com/video/break0.ts\n"
                        + "#EXT-X-DISCONTINUITY\n"
                        + segments("https://cdn.example.com/video/seg-", 90, 10));
        String result = HlsAdFilter.filter(playlist, BASE);
        assertFalse(result.contains("break0.ts"));
        assertTrue(result.contains("seg-0.ts"));
    }

    @Test
    public void autoBreakInShortProgrammeKept() {
        String playlist = playlist(
                segments("https://cdn.example.com/video/seg-", 20, 10)
                        + "#EXT-X-DISCONTINUITY\n"
                        + "#EXTINF:20,\nhttps://cdn.example.com/video/break0.ts\n"
                        + "#EXT-X-DISCONTINUITY\n"
                        + segments("https://cdn.example.com/video/part2-", 20, 10));
        assertEquals(playlist, HlsAdFilter.filter(playlist, BASE));
    }

    @Test
    public void autoBreakWithoutDiscontinuityKept() {
        // Same prefix and no discontinuity: indistinguishable from content.
        String playlist = playlist(
                segments("https://cdn.example.com/video/seg-", 30, 10)
                        + "#EXTINF:20,\nhttps://cdn.example.com/video/break0.ts\n"
                        + segments("https://cdn.example.com/video/part2-", 30, 10));
        // No discontinuity anywhere, so it is all one run: unchanged.
        assertEquals(playlist, HlsAdFilter.filter(playlist, BASE));
    }

    @Test
    public void masterPlaylistUnchanged() {
        String playlist = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\n"
                + "https://cdn.example.com/video/index.m3u8\n#EXT-X-ENDLIST\n";
        assertEquals(playlist, HlsAdFilter.filter(playlist, BASE));
    }
}
