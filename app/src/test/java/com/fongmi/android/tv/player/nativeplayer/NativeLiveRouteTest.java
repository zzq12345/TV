package com.fongmi.android.tv.player.nativeplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

public class NativeLiveRouteTest {

    @Test
    public void whitelistNamesTheCodecInTheLink() {
        assertEquals("avs2", NativeLiveRoute.whitelistKind("http://host/avs2/cctv4k.ts"));
        assertEquals("avs2", NativeLiveRoute.whitelistKind("http://host/live/cctv4k-avs2.ts?token=x"));
        assertEquals("avs3", NativeLiveRoute.whitelistKind("http://host/live_avs3.m3u8"));
        assertEquals("avs2", NativeLiveRoute.whitelistKind("http://host/play?codec=avs2&id=1"));
        assertEquals("avs3", NativeLiveRoute.whitelistKind("http://host/play?vcodec=video/avs3"));
        assertEquals("avs2", NativeLiveRoute.whitelistKind("http://host/play?id=1&avs2=1"));
        assertEquals("avs2", NativeLiveRoute.whitelistKind("rtp://239.1.1.1:5146?codec=cavs2"));
    }

    @Test
    public void whitelistStaysNarrow() {
        // Ordinary m3u8/TS: codec-first, no native probe.
        assertNull(NativeLiveRoute.whitelistKind("http://host/live/cctv1.m3u8"));
        assertNull(NativeLiveRoute.whitelistKind("http://host/live/channel1.ts"));
        // Hostname naming avs2 says nothing about the stream.
        assertNull(NativeLiveRoute.whitelistKind("http://avs2.example.com/live/cctv1.m3u8"));
        // Random id merely containing the letters.
        assertNull(NativeLiveRoute.whitelistKind("http://host/live/xavs2y.ts"));
        assertNull(NativeLiveRoute.whitelistKind("http://host/live/avs22.ts"));
        // Token value naming avs2 is not a codec declaration.
        assertNull(NativeLiveRoute.whitelistKind("http://host/live/cctv1.ts?token=avs2abc"));
        assertNull(NativeLiveRoute.whitelistKind(null));
    }

    @Test
    public void originalMulticastRestoresTheGroup() {
        assertEquals("rtp://239.77.1.16:5146",
                NativeLiveRoute.originalMulticast("http://192.168.1.1:5140/rtp/239.77.1.16:5146"));
        assertEquals("udp://239.1.1.1:1234",
                NativeLiveRoute.originalMulticast("http://host/udp/239.1.1.1:1234?token=x"));
        assertNull(NativeLiveRoute.originalMulticast("http://host/live/cctv1.ts"));
        // Unicast target is not a multicast group.
        assertNull(NativeLiveRoute.originalMulticast("http://host/rtp/192.168.1.2:5146"));
        assertNull(NativeLiveRoute.originalMulticast("http://host/rtp/239.1.1.1:99999"));
        assertNull(NativeLiveRoute.originalMulticast("rtp://239.1.1.1:5146"));
        assertNull(NativeLiveRoute.originalMulticast(null));
    }

    @Test
    public void fingerprintSurvivesTokenRotationAndTwinForms() {
        String a = NativeLiveRoute.fingerprint("http://host:80/live/cctv4k.ts?token=aaa&id=7");
        String b = NativeLiveRoute.fingerprint("http://user:pass@host/live/cctv4k.ts?id=7&token=bbb&expires=123");
        assertEquals(a, b);
        // rtp2http unicast and its raw group are one stream.
        assertEquals(NativeLiveRoute.fingerprint("rtp://239.77.1.16:5146"),
                NativeLiveRoute.fingerprint("http://192.168.1.1:5140/rtp/239.77.1.16:5146?token=x"));
        // A different channel selector is a different stream.
        assertNotEquals(a, NativeLiveRoute.fingerprint("http://host/live/cctv4k.ts?id=8"));
        assertNotEquals(a, NativeLiveRoute.fingerprint("http://host/live/cctv1.ts?id=7"));
        assertNull(NativeLiveRoute.fingerprint("not-a-url"));
        assertNull(NativeLiveRoute.fingerprint(null));
    }

    @Test
    public void mtkMStarSocRecognisedFromBuildFields() {
        // Thunderbird Peng7 2025: MT9653, platform mt5879.
        assertTrue(NativeLiveRoute.isMtkMStarSoc("mt9653", null, null, null));
        assertTrue(NativeLiveRoute.isMtkMStarSoc(null, null, "mt5879", null));
        assertTrue(NativeLiveRoute.isMtkMStarSoc("MT9652", "x", "y", "z"));
        assertFalse(NativeLiveRoute.isMtkMStarSoc("amlogic", "s905l3a", null, null));
        assertFalse(NativeLiveRoute.isMtkMStarSoc(null, null, null, null));
    }
}
