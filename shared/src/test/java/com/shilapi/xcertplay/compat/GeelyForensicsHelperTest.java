package com.shilapi.xcertplay.compat;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** S6 forensics root helper: fixed protocol, writer-enforced limits, bounded single-flight bridge. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 28)
public class GeelyForensicsHelperTest {
    private static final String NONCE = "0123456789abcdef0123456789abcdef";
    private static final String BOOT = "01234567-89ab-cdef-0123-456789abcdef";
    private static final String OUTPUT = GeelyForensicsPolicy.APP_FILES
            + "/forensics/incidents/.tmp-incident-1796400000000-123456/early/helper";
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private static String[] valid(long now) {
        return new GeelyForensicsPolicy.Snapshot(now + 5_000, NONCE, BOOT, 10036, 4321, new int[] {4321, 4400},
                new File(OUTPUT), 4L * 1024 * 1024, 32).arguments();
    }

    // ---- fixed argument protocol ------------------------------------------------------------

    @Test public void validRequestRoundTripsThroughTheWireForm() throws Exception {
        GeelyForensicsPolicy.Snapshot parsed = GeelyForensicsPolicy.Snapshot.parse(valid(1_000), 1_000);
        assertEquals(10036, parsed.appUid);
        assertArrayEquals(new int[] {4321, 4400}, parsed.tids);
        assertEquals(GeelyForensicsPolicy.PRIVATE_DIRECTORY + "/snapshot-" + NONCE + ".lease", parsed.lease.getPath());
        assertEquals(OUTPUT, parsed.output.getPath());
    }

    @Test public void everyArgumentOutsideTheFixedFormIsRejectedWithItsReason() {
        assertRejected("forensics_arguments", replace(valid(1_000), 0, "capture"));
        assertRejected("forensics_arguments", Arrays.copyOf(valid(1_000), 10));
        assertRejected("forensics_expired", replace(valid(1_000), 1, "999"));
        assertRejected("forensics_expired", replace(valid(1_000), 1, Long.toString(1_000 + 10_001)));
        assertRejected("forensics_nonce", replace(valid(1_000), 3, "ABCDEF"));
        assertRejected("forensics_lease_path", replace(valid(1_000), 2, "/data/local/tmp/snapshot-" + NONCE + ".lease"));
        assertRejected("forensics_boot_id", replace(valid(1_000), 4, "not-a-boot"));
        assertRejected("forensics_app_uid", replace(valid(1_000), 5, "0"));
        assertRejected("forensics_app_uid", replace(valid(1_000), 5, "1000"));
        assertRejected("forensics_pid", replace(valid(1_000), 6, "1"));
        assertRejected("forensics_tids", replace(valid(1_000), 7, "1,1"));
        assertRejected("forensics_tids", replace(valid(1_000), 7, "0"));
        assertRejected("forensics_tids", replace(valid(1_000), 7, "1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17"));
        assertRejected("forensics_tids", replace(valid(1_000), 7, "1;2"));
        assertRejected("forensics_max_bytes", replace(valid(1_000), 9, Long.toString(4L * 1024 * 1024 + 1)));
        assertRejected("forensics_max_bytes", replace(valid(1_000), 9, "100"));
        assertRejected("forensics_max_files", replace(valid(1_000), 10, "33"));
        for (String output : new String[] {
                GeelyForensicsPolicy.APP_FILES + "/forensics/incidents/incident-1796400000000-1/early/helper", // committed
                GeelyForensicsPolicy.APP_FILES + "/forensics/incidents/.tmp-incident-1796400000000-1/early/helper/x",
                GeelyForensicsPolicy.APP_FILES + "/forensics/incidents/.tmp-incident-1796400000000-1/late/helper",
                GeelyForensicsPolicy.APP_FILES + "/forensics/incidents/.tmp-incident-1796400000000-1/../../../../x/early/helper",
                "/data/local/tmp/forensics/incidents/.tmp-incident-1796400000000-1/early/helper",
                OUTPUT + "/",
        }) assertRejected("forensics_output_path", replace(valid(1_000), 8, output));
    }

    @Test public void platformIsOnlyTheVerifiedH53Build() {
        assertTrue(GeelyForensicsPolicy.platform(18, "C3ALFUS", "06.03.08600.H53.00060"));
        assertFalse(GeelyForensicsPolicy.platform(19, "C3ALFUS", "06.03.08600.H53.00060"));
        assertFalse(GeelyForensicsPolicy.platform(18, "C3ALFUS", "06.03.08600.H53.00061"));
        assertFalse(GeelyForensicsPolicy.platform(18, null, null));
    }

    @Test public void realUidIsTheFirstUidField() {
        assertEquals(10036, GeelyForensicsPolicy.realUid("Name:\tdiplay\nUid:\t10036\t0\t10036\t10036\nGid:\t1\n"));
        assertEquals(-1, GeelyForensicsPolicy.realUid("Name:\tx\n"));
        assertEquals(-1, GeelyForensicsPolicy.realUid(null));
    }

    // ---- writer-enforced limits -------------------------------------------------------------

    @Test public void snapshotStaysWithinByteAndFileLimitsAndReportsEveryOutcome() throws Exception {
        File proc = folder.newFolder("proc");
        write(new File(proc, "77/task/77/stack"), "[<c0>] sk_wait_data+0x0\n");
        write(new File(proc, "77/task/77/wchan"), "sk_wait_data");
        // stat/status/syscall absent -> MISSING, never an empty success
        write(new File(proc, "net/tcp"), "  sl  local_address\n");
        FakeEnv env = new FakeEnv(proc);
        env.outputs.put("/system/bin/dmesg", new GeelyForensicsSnapshot.Result("OK", bytes(30_000)));
        env.outputs.put("/system/bin/logcat", new GeelyForensicsSnapshot.Result("TRUNCATED_LIMIT", bytes(60_000)));
        env.outputs.put("/system/bin/dumpsys", new GeelyForensicsSnapshot.Result("TIMEOUT", bytes(10)));
        long maxBytes = 48 * 1024;
        GeelyForensicsSnapshot snapshot = new GeelyForensicsSnapshot(env, maxBytes, 32, Long.MAX_VALUE);
        snapshot.collect(77, new int[] {77});
        File out = folder.newFolder("out");
        String summary = snapshot.persist(out, new ExclusiveWriter(), "pre\n");

        long total = 0;
        for (File file : out.listFiles()) total += file.length();
        assertTrue("total " + total, total <= maxBytes);
        assertTrue(summary, summary.startsWith("files=" + out.listFiles().length + " bytes=" + total));
        String status = new String(Files.readAllBytes(new File(out, "helper-status.txt").toPath()), "UTF-8");
        assertTrue(status, status.startsWith("pre\n"));
        assertTrue(status, status.contains("thread-77.txt PARTIAL"));
        assertTrue(status, status.contains("logcat-main-system.txt TRUNCATED_LIMIT;TRUNCATED_BUDGET"));
        assertTrue(status, status.contains("dumpsys-wifi.txt TIMEOUT"));
        String thread = new String(Files.readAllBytes(new File(out, "thread-77.txt").toPath()), "UTF-8");
        assertTrue(thread, thread.contains("sk_wait_data+0x0"));
        assertTrue(thread, thread.contains("== stat\nSTATUS MISSING"));
        String net = new String(Files.readAllBytes(new File(out, "proc-net.txt").toPath()), "UTF-8");
        assertTrue(net, net.contains("== /proc/net/tcp6\nSTATUS MISSING"));
        // limits passed to the producer shrink with what was already collected
        long before = snapshot.items().get(0).data.length + snapshot.items().get(1).data.length; // thread + proc-net
        assertEquals(maxBytes - GeelyForensicsSnapshot.STATUS_RESERVE - before, (long) env.limits.get(0));
        assertEquals(maxBytes - GeelyForensicsSnapshot.STATUS_RESERVE - before - 30_000, (long) env.limits.get(1));
    }

    @Test public void fileCapKeepsOneSlotForTheStatusFile() throws Exception {
        File proc = folder.newFolder("proc");
        FakeEnv env = new FakeEnv(proc);
        GeelyForensicsSnapshot snapshot = new GeelyForensicsSnapshot(env, 1024 * 1024, 3, Long.MAX_VALUE);
        snapshot.collect(5, new int[] {5, 6, 7, 8});
        File out = folder.newFolder("out");
        String summary = snapshot.persist(out, new ExclusiveWriter(), "");
        assertEquals(3, out.listFiles().length);
        assertTrue(new File(out, "helper-status.txt").isFile());
        String status = new String(Files.readAllBytes(new File(out, "helper-status.txt").toPath()), "UTF-8");
        assertTrue(status, status.contains("thread-7.txt SKIPPED max_files=3"));
        assertTrue(status, status.contains("dmesg.txt SKIPPED max_files=3"));
        assertTrue(status, status.contains("proc-net.txt SKIPPED max_files=3"));
        assertTrue(summary, summary.startsWith("files=3 "));
    }

    @Test public void collectionStopsAtTheDeadlineAndSaysSo() throws Exception {
        FakeEnv env = new FakeEnv(folder.newFolder("proc"));
        env.now = 10;
        GeelyForensicsSnapshot snapshot = new GeelyForensicsSnapshot(env, 1024 * 1024, 32, 10);
        snapshot.collect(5, new int[] {5});
        assertTrue(env.commands.isEmpty());
        File out = folder.newFolder("out");
        snapshot.persist(out, new ExclusiveWriter(), "");
        String status = new String(Files.readAllBytes(new File(out, "helper-status.txt").toPath()), "UTF-8");
        assertTrue(status, status.contains("thread-5.txt SKIPPED deadline"));
        assertTrue(status, status.contains("proc-net.txt SKIPPED deadline"));
    }

    @Test public void aRefusedCreateIsReportedAndNotCountedAsWritten() throws Exception {
        FakeEnv env = new FakeEnv(folder.newFolder("proc"));
        GeelyForensicsSnapshot snapshot = new GeelyForensicsSnapshot(env, 1024 * 1024, 32, Long.MAX_VALUE);
        snapshot.collect(5, new int[0]);
        File out = folder.newFolder("out");
        write(new File(out, "dmesg.txt"), "planted"); // O_EXCL: an existing entry is never opened
        String summary = snapshot.persist(out, new ExclusiveWriter(), "");
        assertEquals("planted", new String(Files.readAllBytes(new File(out, "dmesg.txt").toPath()), "UTF-8"));
        String status = new String(Files.readAllBytes(new File(out, "helper-status.txt").toPath()), "UTF-8");
        assertTrue(status, status.contains("dmesg.txt OK bytes=0 source_bytes=0 WRITE_ERROR:create_refused"));
        assertTrue(summary, summary.startsWith("files=4 ")); // 2 commands + proc-net + status
    }

    // ---- real subprocess runner (host /bin tools stand in for /system/bin) -------------------

    @Test public void realRunnerTruncatesAtTheLimitAndStopsAtTheDeadline() {
        GeelyForensicsHelper.RealEnv env = new GeelyForensicsHelper.RealEnv();
        GeelyForensicsSnapshot.Result flood = env.run(new String[] {"/usr/bin/yes"}, System.nanoTime() + 5_000_000_000L, 4096);
        assertEquals("TRUNCATED_LIMIT", flood.status);
        assertEquals(4096, flood.output.length);
        long start = System.nanoTime();
        GeelyForensicsSnapshot.Result slow = env.run(new String[] {"/bin/sleep", "20"}, System.nanoTime() + 300_000_000L, 4096);
        assertEquals("TIMEOUT", slow.status);
        assertTrue(System.nanoTime() - start < 2_000_000_000L);
        assertEquals("EXIT_3", env.run(new String[] {"/bin/sh", "-c", "exit 3"}, System.nanoTime() + 5_000_000_000L, 10).status);
        assertEquals("MISSING", env.run(new String[] {"/system/bin/absent-tool"}, System.nanoTime() + 1_000_000_000L, 10).status);
    }

    // ---- app-side bridge -------------------------------------------------------------------

    @Test public void commandIsTheFixedQuotedFormAndFitsTheOemLimitAtMaximumArguments() throws Exception {
        String[] arguments = new GeelyForensicsPolicy.Snapshot(Long.parseLong("9999999999999999"), NONCE, BOOT, 19999, 999999999,
                new int[] {999999999, 999999998, 999999997, 999999996, 999999995, 999999994, 999999993, 999999992,
                        999999991, 999999990, 999999989, 999999988, 999999987, 999999986, 999999985, 999999984},
                new File(OUTPUT), 4194304, 32).arguments();
        String command = GeelyForensicsBridge.command(arguments);
        assertTrue(command.length() + " bytes", command.length() + 1 <= 900);
        assertTrue(command, command.startsWith("ANDROID_DATA='" + GeelyForensicsPolicy.PRIVATE_DIRECTORY + "/runtime' CLASSPATH='"
                + GeelyForensicsPolicy.PRIVATE_DIRECTORY + "/helper.dex' /system/bin/app_process /system/bin "
                + GeelyForensicsHelper.ENTRY_POINT + " 'snapshot' "));
        assertTrue(command.endsWith(" 2>/dev/null"));
        assertFalse(command.contains("geely-usb"));
    }

    @Test public void outputTokensAreParsedStrictly() {
        assertEquals("OK:files=3 bytes=10 items=2", GeelyForensicsBridge.parse("x\nGEELY_FORENSICS_OK:files=3 bytes=10 items=2\n"));
        assertEquals("FAILED:forensics_pid_uid", GeelyForensicsBridge.parse("GEELY_FORENSICS_FAILED:forensics_pid_uid\n"));
        assertEquals("FAILED:no_verified_response_empty", GeelyForensicsBridge.parse(""));
        assertEquals("FAILED:no_verified_response_unparsed_9", GeelyForensicsBridge.parse("Segfault\n"));
    }

    @Test public void successfulCallPassesTheLeaseAndRemovesItAfterwards() throws Exception {
        File directory = folder.newFolder("geely-forensics");
        final AtomicReference<String> leaseSeen = new AtomicReference<String>();
        final File[] leaseDir = {directory};
        GeelyForensicsBridge bridge = bridge(directory, new GeelyForensicsBridge.Transport() {
            @Override public String execute(String command) throws IOException {
                File[] leases = leaseDir[0].listFiles();
                assertEquals(1, leases.length);
                leaseSeen.set(new String(Files.readAllBytes(leases[0].toPath()), "US-ASCII"));
                assertTrue(command.contains("snapshot-" + leaseSeen.get() + ".lease"));
                return "GEELY_FORENSICS_OK:files=2 bytes=99 items=1\n";
            }
        });
        assertEquals("OK:files=2 bytes=99 items=1", bridge.snapshot(new File(OUTPUT), 4321, new int[] {4321}, 1 << 20, 5_000));
        assertTrue(leaseSeen.get().matches("[a-f0-9]{32}"));
        assertEquals(0, directory.listFiles().length);
        assertFalse(bridge.inFlightForTest());
    }

    @Test public void waitIsBoundedCancelsTheLeaseAndStaysSingleFlightUntilTheCallReturns() throws Exception {
        File directory = folder.newFolder("geely-forensics");
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch entered = new CountDownLatch(1);
        GeelyForensicsBridge bridge = bridge(directory, new GeelyForensicsBridge.Transport() {
            @Override public String execute(String command) {
                entered.countDown();
                try { release.await(20, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                return "GEELY_FORENSICS_OK:files=1 bytes=1 items=1";
            }
        });
        long start = System.nanoTime();
        String result = bridge.snapshot(new File(OUTPUT), 4321, new int[0], 1 << 20, 2_000); // window 2 s + 1 s margin
        long waited = (System.nanoTime() - start) / 1_000_000;
        assertEquals("TIMEOUT:bridge_wait", result);
        assertTrue("waited " + waited, waited >= 2_900 && waited < 6_000);
        assertTrue(entered.await(1, TimeUnit.SECONDS));
        assertEquals("lease removed at once so the helper writes nothing", 0, directory.listFiles().length);
        assertTrue(bridge.inFlightForTest());
        assertEquals("SKIPPED:bridge_busy", bridge.snapshot(new File(OUTPUT), 4321, new int[0], 1 << 20, 2_000));
        release.countDown();
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (bridge.inFlightForTest() && System.nanoTime() < deadline) Thread.sleep(10);
        assertFalse(bridge.inFlightForTest());
    }

    @Test public void transportFailureAndLocalValidationAreErrorsNotSuccess() throws Exception {
        File directory = folder.newFolder("geely-forensics");
        GeelyForensicsBridge failing = bridge(directory, new GeelyForensicsBridge.Transport() {
            @Override public String execute(String command) throws IOException { throw new IOException("oem_bridge_denied"); }
        });
        assertEquals("ERROR:oem_bridge_denied", failing.snapshot(new File(OUTPUT), 4321, new int[0], 1 << 20, 5_000));
        assertEquals("ERROR:forensics_output_path",
                failing.snapshot(folder.newFolder("elsewhere"), 4321, new int[0], 1 << 20, 5_000));
        assertEquals(0, directory.listFiles().length);
        assertFalse(failing.inFlightForTest());
        GeelyForensicsBridge unavailable = new GeelyForensicsBridge(directory, null, null, null, 10036, "UNAVAILABLE:not_h53");
        assertEquals("UNAVAILABLE:not_h53", unavailable.snapshot(new File(OUTPUT), 1, new int[0], 1, 1));
    }

    @Test public void assetExtractionAcceptsOnlyABoundedDex035AndRemovesStaleLeases() throws Exception {
        File directory = folder.newFolder("geely-forensics").getCanonicalFile(); // macOS /var -> /private/var
        write(new File(directory, "snapshot-" + NONCE + ".lease"), NONCE);
        final byte[] dex = ("dex\n035\u0000" + "payload").getBytes("ISO-8859-1");
        File installed = GeelyForensicsBridge.prepare(directory, name -> {
            assertEquals("geely-forensics/helper.dex", name);
            return new ByteArrayInputStream(dex);
        });
        assertArrayEquals(dex, Files.readAllBytes(installed.toPath()));
        assertTrue(new File(directory, "runtime/dalvik-cache").isDirectory());
        assertFalse(new File(directory, "snapshot-" + NONCE + ".lease").exists());
        try {
            GeelyForensicsBridge.prepare(directory, name -> new ByteArrayInputStream("PK\u0003\u0004zip".getBytes("ISO-8859-1")));
            fail();
        } catch (IOException expected) { assertEquals("helper_asset_format", expected.getMessage()); }
        assertArrayEquals("a rejected asset never replaces the installed one", dex, Files.readAllBytes(installed.toPath()));
        assertFalse(new File(directory, "helper.dex.tmp").exists());
    }

    // ---- helpers ---------------------------------------------------------------------------

    private static GeelyForensicsBridge bridge(File directory, GeelyForensicsBridge.Transport transport) {
        return new GeelyForensicsBridge(directory, transport, () -> System.nanoTime() / 1_000_000, BOOT, 10036, "OK");
    }

    private static void assertRejected(String reason, String[] arguments) {
        try {
            GeelyForensicsPolicy.Snapshot.parse(arguments, 1_000);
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

    private static byte[] bytes(int count) {
        byte[] data = new byte[count];
        Arrays.fill(data, (byte) 'x');
        return data;
    }

    private static void write(File file, String text) throws IOException {
        file.getParentFile().mkdirs();
        try (FileOutputStream output = new FileOutputStream(file)) { output.write(text.getBytes("UTF-8")); }
    }

    /** Host stand-in for O_CREAT|O_EXCL|O_NOFOLLOW. */
    static final class ExclusiveWriter implements GeelyForensicsSnapshot.Writer {
        @Override public OutputStream create(File file) throws IOException {
            try { return Files.newOutputStream(file.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW,
                    java.nio.file.StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS); }
            catch (java.nio.file.FileAlreadyExistsException exists) { throw new IOException("create_refused"); }
        }
    }

    static final class FakeEnv implements GeelyForensicsSnapshot.Env {
        final File proc;
        final java.util.Map<String, GeelyForensicsSnapshot.Result> outputs = new java.util.HashMap<String, GeelyForensicsSnapshot.Result>();
        final List<String> commands = new ArrayList<String>();
        final List<Integer> limits = new ArrayList<Integer>();
        final List<Long> collectedBefore = new ArrayList<Long>();
        long now;
        long collected;

        FakeEnv(File proc) { this.proc = proc; }
        @Override public File procRoot() { return proc; }
        @Override public long nanoTime() { return now; }
        @Override public GeelyForensicsSnapshot.Result run(String[] command, long deadlineNanos, int limitBytes) {
            commands.add(command[0]);
            limits.add(limitBytes);
            collectedBefore.add(collected);
            GeelyForensicsSnapshot.Result result = outputs.get(command[0]);
            if (result == null) result = new GeelyForensicsSnapshot.Result("OK", new byte[0]);
            collected += Math.min(result.output.length, limitBytes);
            return result;
        }
    }
}
