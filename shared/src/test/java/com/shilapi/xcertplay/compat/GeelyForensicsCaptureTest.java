package com.shilapi.xcertplay.compat;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** S7 capture launcher: fixed protocol, in-place lease, check-then-detached-launch sequencing. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 28)
public class GeelyForensicsCaptureTest {
    private static final String NONCE = "0123456789abcdef0123456789abcdef";
    private static final String BOOT = "01234567-89ab-cdef-0123-456789abcdef";
    private static final String LIBRARY = "/data/app-lib/" + GeelyForensicsPolicy.PACKAGE + "-1/libdiplay_forensics.so";
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private static String[] valid() {
        return new GeelyForensicsPolicy.Capture(GeelyForensicsPolicy.Capture.RUN, NONCE, BOOT, 10036, "wlan0",
                24L << 20, new File(LIBRARY), 12L * 3600 * 1000).arguments();
    }

    @Test public void captureProtocolAcceptsOnlyTheFixedForm() throws Exception {
        GeelyForensicsPolicy.Capture parsed = GeelyForensicsPolicy.Capture.parse(valid());
        assertEquals(GeelyForensicsPolicy.APP_FILES + "/forensics/capture/capture-" + NONCE, parsed.directory.getPath());
        assertEquals(GeelyForensicsPolicy.PRIVATE_DIRECTORY + "/capture-" + NONCE + ".lease", parsed.lease.getPath());
        assertRejected("forensics_arguments", replace(valid(), 0, "snapshot"));
        assertRejected("forensics_lease_path", replace(valid(), 1, GeelyForensicsPolicy.PRIVATE_DIRECTORY + "/snapshot-" + NONCE + ".lease"));
        assertRejected("forensics_interface", replace(valid(), 5, "rmnet0"));
        assertRejected("forensics_interface", replace(valid(), 5, "lo"));
        assertRejected("forensics_interface", replace(valid(), 5, "wlan0;id"));
        assertRejected("forensics_output_path", replace(valid(), 6, GeelyForensicsPolicy.APP_FILES
                + "/forensics/capture/capture-ffffffffffffffffffffffffffffffff"));
        assertRejected("forensics_segment", replace(valid(), 7, "1024"));
        assertRejected("forensics_segment", replace(valid(), 7, Long.toString((128L << 20) + 1)));
        assertRejected("forensics_library_path", replace(valid(), 8, "/data/data/" + GeelyForensicsPolicy.PACKAGE + "/files/libdiplay_forensics.so"));
        assertRejected("forensics_library_path", replace(valid(), 8, "/data/app-lib/other.pkg-1/libdiplay_forensics.so"));
        assertRejected("forensics_lifetime", replace(valid(), 9, Long.toString(24L * 3600 * 1000 + 1)));
        assertRejected("forensics_app_uid", replace(valid(), 4, "0"));
    }

    @Test public void leaseIsRewrittenInPlaceWithAFixedWidthCounterAndCancelTruncatesFirst() throws Exception {
        File directory = folder.newFolder("geely-forensics");
        GeelyForensicsBridge.CaptureLease lease = new GeelyForensicsBridge.CaptureLease(directory, NONCE);
        lease.renew();
        File file = lease.file();
        Object inode = Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        String first = new String(Files.readAllBytes(file.toPath()), "US-ASCII");
        for (int index = 0; index < 5; index++) lease.renew();
        String later = new String(Files.readAllBytes(file.toPath()), "US-ASCII");
        assertEquals(first.length(), later.length());
        assertTrue(GeelyForensicsPolicy.validCaptureLease(first, NONCE));
        assertTrue(GeelyForensicsPolicy.validCaptureLease(later, NONCE));
        assertEquals(NONCE + " 0000000000000000006\n", later);
        assertEquals("same file (an open helper descriptor sees renewals)", inode,
                Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes.class).fileKey());
        try (java.io.FileInputStream helperView = new java.io.FileInputStream(file)) {
            lease.cancel();
            assertEquals("truncation is visible through an already open descriptor", -1, helperView.read());
        }
        assertFalse(file.exists());
        try { lease.renew(); fail(); } catch (IOException expected) { assertEquals("forensics_cancelled", expected.getMessage()); }
    }

    @Test public void startRunsTheCheckThenTheDetachedLaunch() throws Exception {
        File directory = folder.newFolder("geely-forensics");
        final List<String> commands = new ArrayList<String>();
        GeelyForensicsBridge bridge = bridge(directory, command -> {
            commands.add(command);
            return command.contains(" 'capture-check' ") ? GeelyForensicsPolicy.CAPTURE_READY_TOKEN + "\n"
                    : GeelyForensicsPolicy.CAPTURE_LAUNCHED_TOKEN + "\n";
        });
        GeelyForensicsBridge.CaptureLease lease = new GeelyForensicsBridge.CaptureLease(directory, NONCE);
        assertEquals("LAUNCHED", bridge.startCapture(lease, "wlan0", 24L << 20, LIBRARY, 3_600_000));
        assertEquals(2, commands.size());
        assertTrue(commands.get(0), commands.get(0).contains(GeelyForensicsCapture.ENTRY_POINT + " 'capture-check' "));
        assertTrue(commands.get(0), commands.get(0).endsWith(" 2>/dev/null"));
        assertTrue(commands.get(1), commands.get(1).contains(GeelyForensicsCapture.ENTRY_POINT + " 'capture' "));
        assertTrue(commands.get(1), commands.get(1).endsWith(" 2>/dev/null </dev/null >/dev/null & echo GEELY_FORENSICS_CAPTURE_LAUNCHED"));
        for (String command : commands) assertTrue(command.length() + 1 <= 900);
        assertTrue("lease written before the helper checks it", lease.file().isFile());
        assertEquals(1, lease.counter());
    }

    @Test public void aRefusedCheckNeverLaunchesAndCancelsTheLease() throws Exception {
        File directory = folder.newFolder("geely-forensics");
        final List<String> commands = new ArrayList<String>();
        GeelyForensicsBridge bridge = bridge(directory, command -> {
            commands.add(command);
            return GeelyForensicsPolicy.FAILED_TOKEN + "forensics_library_owner\n";
        });
        GeelyForensicsBridge.CaptureLease lease = new GeelyForensicsBridge.CaptureLease(directory, NONCE);
        assertEquals("FAILED:forensics_library_owner", bridge.startCapture(lease, "wlan0", 24L << 20, LIBRARY, 3_600_000));
        assertEquals(1, commands.size());
        assertFalse(lease.file().exists());
        assertEquals("ERROR:forensics_interface",
                bridge.startCapture(new GeelyForensicsBridge.CaptureLease(directory, NONCE), "eth0", 24L << 20, LIBRARY, 3_600_000));
        assertEquals("invalid requests never reach the OEM bridge", 1, commands.size());
    }

    @Test public void captureCommandsFitAtMaximumArgumentLengths() throws Exception {
        String[] arguments = new GeelyForensicsPolicy.Capture(GeelyForensicsPolicy.Capture.CHECK, NONCE, BOOT, 19999, "softap99",
                128L << 20, new File("/data/app-lib/" + GeelyForensicsPolicy.PACKAGE + "-999/libdiplay_forensics.so"),
                24L * 3600 * 1000).arguments();
        GeelyForensicsPolicy.Capture.parse(arguments);
        String launch = GeelyForensicsBridge.captureLaunchCommand(replace(arguments, 0, GeelyForensicsPolicy.Capture.RUN));
        assertTrue(launch.length() + " bytes", launch.length() + 1 <= 900);
        try { GeelyForensicsBridge.command("com.example.Other", arguments, ""); fail(); }
        catch (IOException expected) { assertEquals("helper_entry_point", expected.getMessage()); }
    }

    private static GeelyForensicsBridge bridge(File directory, GeelyForensicsBridge.Transport transport) {
        return new GeelyForensicsBridge(directory, transport, () -> System.nanoTime() / 1_000_000, BOOT, 10036, "OK");
    }

    private static void assertRejected(String reason, String[] arguments) {
        try {
            GeelyForensicsPolicy.Capture.parse(arguments);
            fail("accepted " + Arrays.toString(arguments));
        } catch (IOException expected) {
            assertEquals(Arrays.toString(arguments), reason, expected.getMessage());
        }
    }

    private static String[] replace(String[] arguments, int index, String value) {
        String[] copy = arguments.clone();
        copy[index] = value;
        return copy;
    }
}
