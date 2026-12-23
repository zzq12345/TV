package com.fongmi.android.tv.player.exo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

public class DashManifestRepairTest {

    @Test
    public void bareAmpersandInSegmentUrlIsEscaped() {
        String mpd = "<MPD><Period><AdaptationSet><Representation>"
                + "<SegmentTemplate media=\"seg-$Number$.m4s?token=abc&expires=123\"/>"
                + "</Representation></AdaptationSet></Period></MPD>";
        assertEquals(mpd.replace("&expires", "&amp;expires"), DashManifestRepair.repair(mpd));
    }

    @Test
    public void bareAmpersandInTextIsEscaped() {
        assertEquals("<MPD><ProgramInformation><Title>Tom &amp; Jerry</Title>"
                        + "</ProgramInformation></MPD>",
                DashManifestRepair.repair("<MPD><ProgramInformation><Title>Tom & Jerry</Title>"
                        + "</ProgramInformation></MPD>"));
    }

    @Test
    public void wellFormedManifestIsUnchanged() {
        String mpd = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<MPD><BaseURL>https://cdn.example.com/a?x=1&amp;y=2</BaseURL></MPD>";
        assertNull(DashManifestRepair.repair(mpd.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    public void htmlEntityAndJunkAroundManifest() {
        assertEquals("<MPD><Title>a&#160;b</Title></MPD>",
                DashManifestRepair.repair("Warning: something\n<MPD><Title>a&nbsp;b</Title></MPD>trailing"));
    }

    @Test
    public void commentAndCdataAreUntouched() {
        String mpd = "<MPD><!-- a & b --><Title><![CDATA[x & y]]></Title></MPD>";
        assertEquals(mpd, DashManifestRepair.repair(mpd));
    }
}
