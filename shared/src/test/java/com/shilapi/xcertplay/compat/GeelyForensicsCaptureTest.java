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
    private static final String LIBRARY = "/data/app-lib/" + GeelyForensicsPolicy.PACKAGE + "-1/libdiplay_capture.so";
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private static String[] valid() {
        return new GeelyForensicsPolicy.Capture(GeelyForensicsPolicy.Capture.RUN, NONCE, BOOT, 10036, "wlan0",
                4L << 20, new File(LIBRARY), 12L * 3600 * 1000, 7000, 12).arguments();
    }

    @Test public void captureProtocolAcceptsOnlyTheFixedForm() throws Exception {
        GeelyForensicsPolicy.Capture parsed = GeelyForensicsPolicy.Capture.parse(valid());
        assertEquals(GeelyForensicsPolicy.APP_FILES + "/forensics/capture/capture-" + NONCE, GeelyForensicsPolicy.wire(parsed.directory));
        assertEquals(GeelyForensicsPolicy.PRIVATE_DIRECTORY + "/capture-" + NONCE + ".lease", GeelyForensicsPolicy.wire(parsed.lease));
        assertRejected("forensics_arguments", replace(valid(), 0, "snapshot"));
        assertRejected("forensics_lease_path", replace(valid(), 1, GeelyForensicsPolicy.PRIVATE_DIRECTORY + "/snapshot-" + NONCE + ".lease"));
        assertRejected("forensics_interface", replace(valid(), 5, "rmnet0"));
        assertRejected("forensics_interface", replace(valid(), 5, "lo"));
        assertRejected("forensics_interface", replace(valid(), 5, "wlan0;id"));
        assertRejected("forensics_output_path", replace(valid(), 6, GeelyForensicsPolicy.APP_FILES
                + "/forensics/capture/capture-ffffffffffffffffffffffffffffffff"));
        assertRejected("forensics_segment", replace(valid(), 7, "1024"));
        assertRejected("forensics_segment", replace(valid(), 7, Long.toString((128L << 20) + 1)));
        assertRejected("forensics_library_path", replace(valid(), 8, "/data/data/" + GeelyForensicsPolicy.PACKAGE + "/files/libdiplay_capture.so"));
        assertRejected("forensics_library_path", replace(valid(), 8, "/data/app-lib/other.pkg-1/libdiplay_capture.so"));
        assertRejected("forensics_library_path", replace(valid(), 8, "/data/app-lib/" + GeelyForensicsPolicy.PACKAGE + "-1/libdiplay_forensics.so"));
        assertRejected("forensics_lifetime", replace(valid(), 9, Long.toString(24L * 3600 * 1000 + 1)));
        assertRejected("forensics_app_uid", replace(valid(), 4, "0"));
        assertRejected("forensics_control_port", replace(valid(), 10, "0"));
        assertRejected("forensics_control_port", replace(valid(), 10, "70000"));
        assertRejected("forensics_segments", replace(valid(), 11, "1"));
        assertRejected("forensics_segments", replace(valid(), 11, "65"));
        assertRejected("forensics_segments", replace(replace(valid(), 7, Long.toString(128L << 20)), 11, "5")); // > 512 MiB live
        assertRejected("forensics_arguments", java.util.Arrays.copyOf(valid(), 10));
        assertEquals(7000, parsed.controlPort);
        assertEquals(12, parsed.maxSegments);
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
        try { lease.renew(); fail(); } catch (IOException expected) { assertEquals("forensics_cancelled", expected.getMessage()); }
    }

    /**
     * POSIX semantics (Android): cancel also UNLINKS the lease while the helper still holds it open. A Windows host
     * cannot delete a file with an open handle, so this part runs only on a POSIX host (reported as skipped elsewhere).
     */
    @Test public void cancelUnlinksTheLeaseEvenWhileTheHelperHoldsItOpen() throws Exception {
        org.junit.Assume.assumeTrue("needs POSIX unlink-while-open semantics (as on Android)", ForensicsChildProcess.posixHost());
        File directory = folder.newFolder("geely-forensics-unlink");
        GeelyForensicsBridge.CaptureLease lease = new GeelyForensicsBridge.CaptureLease(directory, NONCE);
        lease.renew();
        File file = lease.file();
        try (java.io.FileInputStream helperView = new java.io.FileInputStream(file)) {
            lease.cancel();
            assertFalse("unlinked while still open", file.exists());
            assertEquals(-1, helperView.read());
        }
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
        assertEquals("LAUNCHED", bridge.startCapture(lease, "wlan0", 4L << 20, 12, 7000, LIBRARY, 3_600_000));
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
        assertEquals("FAILED:forensics_library_owner", bridge.startCapture(lease, "wlan0", 4L << 20, 12, 7000, LIBRARY, 3_600_000));
        assertEquals(1, commands.size());
        assertFalse(lease.file().exists());
        assertEquals("ERROR:forensics_interface",
                bridge.startCapture(new GeelyForensicsBridge.CaptureLease(directory, NONCE), "eth0", 4L << 20, 12, 7000, LIBRARY, 3_600_000));
        assertEquals("invalid requests never reach the OEM bridge", 1, commands.size());
    }

    @Test public void captureCommandsFitAtMaximumArgumentLengths() throws Exception {
        String[] arguments = new GeelyForensicsPolicy.Capture(GeelyForensicsPolicy.Capture.CHECK, NONCE, BOOT, 19999, "softap99",
                8L << 20, new File("/data/app-lib/" + GeelyForensicsPolicy.PACKAGE + "-999/libdiplay_capture.so"),
                24L * 3600 * 1000, 65535, 64).arguments();
        GeelyForensicsPolicy.Capture.parse(arguments);
        String launch = GeelyForensicsBridge.captureLaunchCommand(replace(arguments, 0, GeelyForensicsPolicy.Capture.RUN));
        assertTrue(launch.length() + " bytes", launch.length() + 1 <= 900);
        try { GeelyForensicsBridge.command("com.example.Other", arguments, ""); fail(); }
        catch (IOException expected) { assertEquals("helper_entry_point", expected.getMessage()); }
    }

    /** S7 P2: a launch that did not confirm is reported as such (a writer may exist), never as success. */
    @Test public void aLaunchWithoutTheTokenIsUnconfirmedNotFailedOrLaunched() throws Exception {
        File directory = folder.newFolder("geely-forensics");
        GeelyForensicsBridge bridge = bridge(directory, command ->
                command.contains(" 'capture-check' ") ? GeelyForensicsPolicy.CAPTURE_READY_TOKEN : "sh: something\n");
        GeelyForensicsBridge.CaptureLease lease = new GeelyForensicsBridge.CaptureLease(directory, NONCE);
        assertEquals("LAUNCH_UNCONFIRMED:no_token", bridge.startCapture(lease, "wlan0", 4L << 20, 12, 7000, LIBRARY, 3_600_000));
        assertFalse("lease cancelled", lease.file().exists());
    }

    /** Liveness by the run's nonce in /proc/<pid>/cmdline (independent of a pid the shell may not report). */
    @Test public void writerLivenessIsFoundByTheNonceInAnyProcessCommandLine() throws Exception {
        File proc = folder.newFolder("proc");
        File self = new File(proc, "1234");
        self.mkdirs();
        Files.write(new File(self, "cmdline").toPath(), ("/system/bin/app_process\0/system/bin\0"
                + GeelyForensicsCapture.ENTRY_POINT + "\0capture\0" + GeelyForensicsPolicy.PRIVATE_DIRECTORY + "/capture-" + NONCE + ".lease\0").getBytes("UTF-8"));
        new File(proc, "self").mkdirs();
        assertEquals(Boolean.TRUE, GeelyForensicsBridge.writerAlive(proc, NONCE));
        assertEquals(Boolean.FALSE, GeelyForensicsBridge.writerAlive(proc, "ffffffffffffffffffffffffffffffff"));
        assertEquals("unknown is never 'gone'", null, GeelyForensicsBridge.writerAlive(new File(folder.getRoot(), "absent"), NONCE));
        assertEquals(Boolean.FALSE, GeelyForensicsBridge.writerAlive(proc, "not-a-nonce"));
    }

    /** FINAL review item 7: an existing process whose cmdline cannot be read is UNKNOWN, never "no writer". */
    @Test public void anUnreadableCommandLineMakesLivenessUnknownNotGone() throws Exception {
        File proc = folder.newFolder("proc-denied");
        File other = new File(proc, "77");
        other.mkdirs();
        Files.write(new File(other, "cmdline").toPath(), "/system/bin/sh\0".getBytes("UTF-8"));
        final File denied = new File(proc, "4242");
        denied.mkdirs();
        final File cmdline = new File(denied, "cmdline");
        Files.write(cmdline.toPath(), ("app_process\0" + NONCE).getBytes("UTF-8"));
        // Deterministic on every host: the reader is denied for pid 4242 (as an EACCES would be on the device).
        GeelyForensicsBridge.CmdlineReader denying = file -> file.equals(cmdline) ? null : GeelyForensicsBridge.FILE_READER.read(file);
        assertEquals("denied cmdline of a live pid", null, GeelyForensicsBridge.writerAlive(proc, NONCE, denying));
        // a pid that vanished between listing and reading is not a reason for UNKNOWN
        assertTrue(cmdline.delete() && denied.delete());
        assertEquals(Boolean.FALSE, GeelyForensicsBridge.writerAlive(proc, NONCE, denying));
    }

    /** The same through real permission bits (POSIX host only; Windows ACLs are not set by File.setReadable). */
    @Test public void aPermissionDeniedCommandLineIsUnknownOnAPosixHost() throws Exception {
        org.junit.Assume.assumeTrue("needs POSIX permission bits", ForensicsChildProcess.posixHost());
        org.junit.Assume.assumeFalse("root ignores permission bits", "root".equals(System.getProperty("user.name")));
        File proc = folder.newFolder("proc-chmod");
        File denied = new File(proc, "4242");
        denied.mkdirs();
        File cmdline = new File(denied, "cmdline");
        Files.write(cmdline.toPath(), ("app_process\0" + NONCE).getBytes("UTF-8"));
        assertTrue(cmdline.setReadable(false, false));
        try {
            assertEquals(null, GeelyForensicsBridge.writerAlive(proc, NONCE));
        } finally {
            cmdline.setReadable(true, false);
        }
    }

    /** Wire paths are '/'-separated on every host (identity on Android, where File.separator is '/'). */
    @Test public void wirePathsAreSlashSeparatedOnEveryHost() throws Exception {
        assertEquals(LIBRARY, GeelyForensicsPolicy.wire(new File(LIBRARY)));
        for (String argument : valid()) assertFalse(argument, argument.contains("\\"));
        assertEquals(GeelyForensicsPolicy.PRIVATE_DIRECTORY + "/capture-" + NONCE + ".lease", valid()[1]);
        assertEquals(GeelyForensicsPolicy.APP_FILES + "/forensics/capture/capture-" + NONCE, valid()[6]);
        assertEquals(LIBRARY, valid()[8]);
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
