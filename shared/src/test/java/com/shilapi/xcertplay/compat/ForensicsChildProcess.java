package com.shilapi.xcertplay.compat;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Portable child process for the real subprocess runner tests (instead of /usr/bin/yes, /bin/sleep, /bin/sh,
 * which do not exist on a Windows host): "flood" writes until the pipe closes, "sleep" blocks, "exit N" exits.
 */
public final class ForensicsChildProcess {
    private ForensicsChildProcess() { }

    public static void main(String[] arguments) throws Exception {
        if ("flood".equals(arguments[0])) {
            OutputStream out = System.out;
            byte[] line = "y\n".getBytes("US-ASCII");
            try { for (;;) out.write(line); } catch (IOException closed) { System.exit(0); }
        } else if ("sleep".equals(arguments[0])) {
            Thread.sleep(Long.parseLong(arguments[1]));
        } else if ("exit".equals(arguments[0])) {
            System.exit(Integer.parseInt(arguments[1]));
        }
    }

    /** Command line that runs this class in a new JVM. */
    static String[] command(String... arguments) {
        boolean windows = System.getProperty("os.name", "").startsWith("Windows");
        String java = new java.io.File(System.getProperty("java.home"), "bin/java" + (windows ? ".exe" : "")).getPath();
        String[] command = new String[4 + arguments.length];
        command[0] = java;
        command[1] = "-cp";
        command[2] = System.getProperty("java.class.path");
        command[3] = ForensicsChildProcess.class.getName();
        System.arraycopy(arguments, 0, command, 4, arguments.length);
        return command;
    }

    /** True if this host's default file system has POSIX semantics (permission bits, unlink of open files). */
    static boolean posixHost() {
        return java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }
}
