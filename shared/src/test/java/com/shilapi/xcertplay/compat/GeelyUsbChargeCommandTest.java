package com.shilapi.xcertplay.compat;

import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** Runs real child processes; these checks concern process ownership, not simulated USB hardware. */
public class GeelyUsbChargeCommandTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void successfulChildIsReaped() throws Exception {
        Process child = child("ok", temporary.newFolder());
        GeelyUsbChargeCommand.run(child, 5000);
        assertEquals(0, child.exitValue());
    }

    @Test public void timeoutReapsChildBeforeAnyDelayedMutation() throws Exception {
        File directory = temporary.newFolder();
        Process child = child("delayed", directory);
        awaitReady(directory);
        try { GeelyUsbChargeCommand.run(child, 30); fail(); }
        catch (IOException expected) { assertEquals("charge_mount_timeout", expected.getMessage()); }
        child.exitValue();
        assertFalse(new File(directory, "late").exists());
    }

    @Test public void outputOverflowTerminatesAndReapsChild() throws Exception {
        Process child = child("overflow", temporary.newFolder());
        try { GeelyUsbChargeCommand.run(child, 5000); fail(); }
        catch (IOException expected) { assertEquals("charge_mount_output_limit", expected.getMessage()); }
        child.exitValue();
    }

    @Test public void outputReadFailureAlsoTerminatesAndReapsChild() throws Exception {
        File directory = temporary.newFolder();
        final Process child = child("delayed", directory);
        awaitReady(directory);
        Process brokenStream = new Process() {
            @Override public InputStream getInputStream() {
                return new FilterInputStream(child.getInputStream()) {
                    @Override public int read(byte[] bytes) throws IOException { throw new IOException("test_read_failure"); }
                };
            }
            @Override public InputStream getErrorStream() { return child.getErrorStream(); }
            @Override public OutputStream getOutputStream() { return child.getOutputStream(); }
            @Override public int waitFor() throws InterruptedException { return child.waitFor(); }
            @Override public int exitValue() { return child.exitValue(); }
            @Override public void destroy() { child.destroy(); }
        };
        try { GeelyUsbChargeCommand.run(brokenStream, 5000); fail(); }
        catch (IOException expected) { assertEquals("test_read_failure", expected.getMessage()); }
        child.exitValue();
        assertFalse(new File(directory, "late").exists());
    }

    private static Process child(String operation, File directory) throws Exception {
        String executable = new File(System.getProperty("java.home"), "bin/java").getPath();
        String classes = new File(Probe.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getPath();
        return new ProcessBuilder(executable, "-cp", classes, Probe.class.getName(), operation,
                directory.getPath()).redirectErrorStream(true).start();
    }

    private static void awaitReady(File directory) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!new File(directory, "ready").isFile() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(new File(directory, "ready").isFile());
    }

    public static final class Probe {
        public static void main(String[] arguments) throws Exception {
            if ("ok".equals(arguments[0])) return;
            if ("overflow".equals(arguments[0])) {
                System.out.write(new byte[16384]);
                System.out.flush();
            } else Files.write(new File(arguments[1], "ready").toPath(), new byte[] {1});
            Thread.sleep(10000);
            Files.write(new File(arguments[1], "late").toPath(), new byte[] {1});
        }
    }
}
