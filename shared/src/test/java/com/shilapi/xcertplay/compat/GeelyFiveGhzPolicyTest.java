package com.shilapi.xcertplay.compat;

import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public class GeelyFiveGhzPolicyTest {
    private static final class Radio implements GeelyFiveGhzPolicy.Port {
        int channel = 6;
        int writes;
        int reads;
        boolean allowed = true;
        boolean rejected;
        boolean cancelled;
        boolean changeOwner;
        boolean unhealthyAfter;
        @Override public GeelyFiveGhzPolicy.State read() {
            reads++;
            return new GeelyFiveGhzPolicy.State(channel, !(unhealthyAfter && writes > 0), allowed,
                    changeOwner && reads > 1 ? "other" : "boot:if8:pid4576:config");
        }
        @Override public void guard() throws IOException { if (cancelled) throw new IOException("cancelled"); }
        @Override public void switchOnce() throws IOException {
            writes++;
            if (rejected) throw new IOException("rejected");
            channel = 149;
        }
        @Override public void settle() { }
    }

    @Test public void alreadyFiveGhzIsReadOnly() throws Exception {
        Radio radio = new Radio(); radio.channel = 149;
        assertEquals("READY:149", GeelyFiveGhzPolicy.prepare(radio));
        assertEquals(0, radio.writes);
    }
    @Test public void oneSwitchWithoutRoundtripOrRevert() throws Exception {
        Radio radio = new Radio();
        assertEquals("READY:149", GeelyFiveGhzPolicy.prepare(radio));
        assertEquals(1, radio.writes);
        assertEquals(149, radio.channel);
    }
    @Test public void rejectedCommandKeepsHealthyOriginalChannel() throws Exception {
        Radio radio = new Radio(); radio.rejected = true;
        assertEquals("FALLBACK:6:switch_failed", GeelyFiveGhzPolicy.prepare(radio));
        assertEquals(1, radio.writes);
    }
    @Test public void noRegulatoryPermissionMeansNoWrite() throws Exception {
        Radio radio = new Radio(); radio.allowed = false;
        assertEquals("FALLBACK:6:not_allowed", GeelyFiveGhzPolicy.prepare(radio));
        assertEquals(0, radio.writes);
    }
    @Test public void ownershipChangeCannotSwitch() throws Exception {
        Radio radio = new Radio(); radio.changeOwner = true;
        assertEquals("UNSAFE:ap_changed", GeelyFiveGhzPolicy.prepare(radio));
        assertEquals(0, radio.writes);
    }
    @Test public void unknownHealthCannotBeCalledFallback() throws Exception {
        Radio radio = new Radio(); radio.unhealthyAfter = true;
        assertEquals("UNSAFE:ap_changed", GeelyFiveGhzPolicy.prepare(radio));
    }
    @Test public void cancelledBeforeDispatchCannotWrite() throws Exception {
        Radio radio = new Radio(); radio.cancelled = true;
        try { GeelyFiveGhzPolicy.prepare(radio); fail(); } catch (IOException expected) { }
        assertEquals(0, radio.writes);
    }
    @Test public void parseActualVehicleOutputAndRejectCachedOrAmbiguousOutput() throws Exception {
        assertEquals(149, GeelyFiveGhzPolicy.channel("No scan in progress.\ncurrent mac channel    149\ntarget channel 149\n"));
        for (String raw : new String[] {"freq=2437\nchannel=6", "current mac channel 6\ncurrent mac channel 149", "current mac channel 0"}) {
            try { GeelyFiveGhzPolicy.channel(raw); fail(raw); } catch (IOException expected) { }
        }
        assertTrue(GeelyFiveGhzPolicy.chanspecMatches(149, "149 (0xd095)\n"));
        assertFalse(GeelyFiveGhzPolicy.chanspecMatches(149, "6 (0x1006)"));
        assertTrue(GeelyFiveGhzPolicy.allowed("CN (CN/0)", "1 6 149 153 157 161 165"));
        assertFalse(GeelyFiveGhzPolicy.allowed("US (US/0)", "6 149"));
        assertFalse(GeelyFiveGhzPolicy.allowed("CN (CN/0)", "6 1149"));
    }
}
