package com.fongmi.android.tv.player.exo;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.media3.common.MimeTypes;
import androidx.media3.exoplayer.source.ContentTypeResolvingMediaSource;

import org.junit.Test;

public class FlvManifestMislabelTest {

    @Test
    public void flvPathOverridesManifestLabel() {
        assertTrue(ContentTypeResolvingMediaSource.Factory
                .flvPathOverridesManifestLabel("/live/phoenix.flv", false));
        assertTrue(ContentTypeResolvingMediaSource.Factory
                .flvPathOverridesManifestLabel("/live/PHOENIX.F4V", false));
    }

    @Test
    public void flvOverrideStaysNarrow() {
        // DRM DASH keeps its manifest label untouched.
        assertFalse(ContentTypeResolvingMediaSource.Factory
                .flvPathOverridesManifestLabel("/live/phoenix.flv", true));
        // Other extensions keep the established label-wins behaviour.
        assertFalse(ContentTypeResolvingMediaSource.Factory
                .flvPathOverridesManifestLabel("/live/channel.ts", false));
        assertFalse(ContentTypeResolvingMediaSource.Factory
                .flvPathOverridesManifestLabel("/live/index.mpd", false));
        assertFalse(ContentTypeResolvingMediaSource.Factory
                .flvPathOverridesManifestLabel("/live/flv", false));
        assertFalse(ContentTypeResolvingMediaSource.Factory
                .flvPathOverridesManifestLabel(null, false));
    }

    @Test
    public void manifestMalformedWithFlvEvidenceRetriesProgressive() {
        String dashError = "XmlPullParserException: Unexpected token "
                + "(position:TEXT FLV...@8:251 in java.io.InputStreamReader@ccbc8c0)";
        assertTrue(ExoPlayerEngine.manifestMalformedIsFlv(
                MimeTypes.APPLICATION_MPD, false, dashError));
        assertTrue(ExoPlayerEngine.manifestMalformedIsFlv(
                MimeTypes.APPLICATION_M3U8, false, dashError));
        assertTrue(ExoPlayerEngine.manifestMalformedIsFlv(
                MimeTypes.APPLICATION_M3U8, false,
                "Input does not start with #EXTM3U"));
    }

    @Test
    public void genuineMpdNeverLeavesDashPath() {
        // Malformed real MPD (raw &, truncated XML): no FLV evidence,
        // stays fatal exactly as before; repair gate untouched.
        assertFalse(ExoPlayerEngine.manifestMalformedIsFlv(
                MimeTypes.APPLICATION_MPD, false,
                "XmlPullParserException: unterminated entity ref"));
        assertFalse(ExoPlayerEngine.manifestMalformedIsFlv(
                MimeTypes.APPLICATION_MPD, false,
                "Input does not start with #EXTM3U"));
        // DRM never retries progressive, even with FLV evidence.
        assertFalse(ExoPlayerEngine.manifestMalformedIsFlv(
                MimeTypes.APPLICATION_MPD, true, "position:TEXT FLV"));
        assertFalse(ExoPlayerEngine.manifestMalformedIsFlv(
                null, false, "position:TEXT FLV"));
        assertFalse(ExoPlayerEngine.manifestMalformedIsFlv(
                "video/x-flv", false, "position:TEXT FLV"));
    }
}
