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

    @Test public void mapsPrivateTmpfsCoverToItsExactNonceDirectory() throws Exception {
        GeelyUsbChargeMounts table = new GeelyUsbChargeMounts(BASE + privateSource("ro")
                + tmpfsCover("ro", "ro"));
        assertEquals(SOURCE, table.ownedSource(table.cover()));
    }

    @Test public void acceptsReadOnlySuperblockInPropagatedNamespace() throws Exception {
        GeelyUsbChargeMounts.Entry own = new GeelyUsbChargeMounts(BASE + tmpfsCover("ro", "ro")).cover();
        GeelyUsbChargeMounts.Entry peer = new GeelyUsbChargeMounts(BASE + tmpfsCover("rw", "ro")).cover();
        assertTrue(peer.readOnly());
        assertTrue(GeelyUsbChargeMounts.same(own, peer));
    }

    @Test public void refusesTmpfsCoverWithoutMatchingPrivateSource() throws Exception {
        GeelyUsbChargeMounts table = new GeelyUsbChargeMounts(BASE + tmpfsCover("ro", "ro"));
        try { table.ownedSource(table.cover()); fail(); }
        catch (IOException expected) { assertEquals("charge_foreign_mount", expected.getMessage()); }
    }

    @Test public void findsSourceOnlyOrphanBeforeTargetBind() throws Exception {
        GeelyUsbChargeMounts table = new GeelyUsbChargeMounts(BASE + privateSource("rw"));
        assertNull(table.cover());
        assertEquals(1, table.privateSources().size());
        assertFalse(table.privateSources().get(0).superReadOnly());
    }

    @Test public void rejectsMismatchedDeviceLabelRootAndStackedSource() throws Exception {
        for (String source : new String[] {
                privateSource("ro").replace("0:24", "0:25"),
                privateSource("ro").replace("tmpfs geely-usb-charge-", "tmpfs foreign-"),
                privateSource("ro").replace("0:24 / ", "0:24 /other "),
                privateSource("ro") + privateSource("ro")}) {
            GeelyUsbChargeMounts table = new GeelyUsbChargeMounts(BASE + source + tmpfsCover("ro", "ro"));
            try { table.ownedSource(table.cover()); fail(source); }
            catch (IOException expected) { assertTrue(expected.getMessage().startsWith("charge_")); }
        }
    }

    @Test public void readOnlyBindDoesNotMakeWritableSuperblockImmutable() throws Exception {
        GeelyUsbChargeMounts.Entry entry = new GeelyUsbChargeMounts(BASE + privateSource("rw")
                + tmpfsCover("ro", "rw")).cover();
        assertTrue(entry.readOnly());
        assertFalse(entry.superReadOnly());
    }

    private static String privateSource(String options) {
        return "39 20 0:24 / " + SOURCE.substring(0, SOURCE.length() - 5) + " " + options
                + " shared:19 - tmpfs geely-usb-charge-" + NONCE + " " + options + ",size=4k\n";
    }

    private static String tmpfsCover(String options, String superOptions) {
        return "40 21 0:24 /mode " + GeelyUsbChargeMounts.TARGET + " " + options
                + " - tmpfs geely-usb-charge-" + NONCE + " " + superOptions + ",size=4k\n";
    }

    private static String cover(String root, String options, String device) {
        return "40 21 " + device + " " + root + " " + GeelyUsbChargeMounts.TARGET + " " + options
                + " - ext4 /dev/block/mmcblk0p4 rw\n";
    }
}
