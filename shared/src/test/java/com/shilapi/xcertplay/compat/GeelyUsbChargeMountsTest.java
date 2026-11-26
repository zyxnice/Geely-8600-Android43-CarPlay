package com.shilapi.xcertplay.compat;

import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public class GeelyUsbChargeMountsTest {
    private static final String NONCE = "0123456789abcdef0123456789abcdef";
    private static final String SOURCE = GeelyUsbChargeMounts.DIRECTORY + "/charge-" + NONCE + "/mode";
    private static final String ROOT = "/data/com.shihab.diplay.repair1.geely8600/files/geely-usb/charge-" + NONCE + "/mode";
    private static final String BASE = "1 1 0:1 / / ro - rootfs rootfs ro\n"
            + "20 1 179:4 / /data rw,nosuid - ext4 /dev/block/mmcblk0p4 rw\n"
            + "21 1 0:12 / /sys rw shared:4 - sysfs sysfs rw\n";

    @Test public void mapsBindRootRelativeToDataFilesystemInsteadOfDeviceSource() throws Exception {
        GeelyUsbChargeMounts table = new GeelyUsbChargeMounts(BASE + cover(ROOT, "ro", "179:4"));
        assertEquals(SOURCE, table.ownedSource(table.cover()));
        assertTrue(table.cover().readOnly());
        assertEquals(ROOT, table.containing(SOURCE).rootFor(SOURCE));
    }

    @Test public void recognizesOwnIncompleteReadWriteBindForCleanup() throws Exception {
        GeelyUsbChargeMounts table = new GeelyUsbChargeMounts(BASE + cover(ROOT, "rw", "179:4"));
        assertEquals(SOURCE, table.ownedSource(table.cover()));
        assertFalse(table.cover().readOnly());
    }

    @Test public void rejectsForeignSourceFilesystemAndUnrecognizedNonce() throws Exception {
        for (String row : new String[] {
                cover(ROOT, "ro", "179:5"), cover(ROOT.replace(NONCE, "other"), "ro", "179:4"),
                cover(ROOT.replace("com.shihab.diplay.repair1.geely8600", "other.app"), "ro", "179:4")}) {
            GeelyUsbChargeMounts table = new GeelyUsbChargeMounts(BASE + row);
            try { table.ownedSource(table.cover()); fail(row); }
            catch (IOException expected) { assertEquals("charge_foreign_mount", expected.getMessage()); }
        }
    }

    @Test public void refusesStackedCoversInsteadOfPeelingMounts() throws Exception {
        GeelyUsbChargeMounts table = new GeelyUsbChargeMounts(BASE + cover(ROOT, "ro", "179:4")
                + cover(ROOT, "ro", "179:4"));
        try { table.cover(); fail(); }
        catch (IOException expected) { assertEquals("charge_stacked_mounts", expected.getMessage()); }
    }

    @Test public void checksWriterNamespaceCoverAndReadOnlyFlag() throws Exception {
        GeelyUsbChargeMounts.Entry expected = new GeelyUsbChargeMounts(BASE + cover(ROOT, "ro", "179:4")).cover();
        assertTrue(GeelyUsbChargeMounts.same(expected,
                new GeelyUsbChargeMounts(BASE + cover(ROOT, "ro", "179:4")).cover()));
        assertFalse(GeelyUsbChargeMounts.same(expected,
                new GeelyUsbChargeMounts(BASE + cover(ROOT, "rw", "179:4")).cover()));
        assertFalse(GeelyUsbChargeMounts.same(expected, null));
    }

    private static String cover(String root, String options, String device) {
        return "40 21 " + device + " " + root + " " + GeelyUsbChargeMounts.TARGET + " " + options
                + " - ext4 /dev/block/mmcblk0p4 rw\n";
    }
}
