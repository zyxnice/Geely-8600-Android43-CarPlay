package com.shilapi.xcertplay.compat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Mount ownership checks for the one charging-mode path controlled by DiPlay. */
final class GeelyUsbChargeMounts {
    static final String TARGET = "/sys/class/otg_peripheral/charging_mode";
    static final String DIRECTORY = "/data/data/com.shihab.diplay.repair1.geely8600/files/geely-usb";
    final List<Entry> entries = new ArrayList<Entry>();

    GeelyUsbChargeMounts(String text) throws IOException {
        for (String line : text.split("\n")) {
            if (line.trim().isEmpty()) continue;
            String[] fields = line.trim().split(" +");
            int separator = Arrays.asList(fields).indexOf("-");
            if (separator < 6 || fields.length < separator + 4) throw new IOException("charge_mountinfo");
            entries.add(new Entry(fields[0], fields[2], decode(fields[3]), decode(fields[4]),
                    fields[5], fields[separator + 1], decode(fields[separator + 2]), fields[separator + 3]));
        }
    }

    Entry cover() throws IOException {
        Entry found = null;
        for (Entry entry : entries) {
            if (!TARGET.equals(entry.path)) continue;
            if (found != null) throw new IOException("charge_stacked_mounts");
            found = entry;
        }
        return found;
    }

    Entry containing(String path) throws IOException {
        Entry found = null;
        for (Entry entry : entries) {
            if (path.equals(entry.path) || path.startsWith(entry.path.endsWith("/") ? entry.path : entry.path + "/")) {
                if (found == null || entry.path.length() > found.path.length()) found = entry;
            }
        }
        if (found == null) throw new IOException("charge_mount_parent");
        return found;
    }

    String ownedSource(Entry cover) throws IOException {
        if ("tmpfs".equals(cover.type)) {
            String nonce = cover.source.startsWith("geely-usb-charge-")
                    ? cover.source.substring("geely-usb-charge-".length()) : "";
            if (!nonce.matches("[a-f0-9]{32}") || !"/mode".equals(cover.root))
                throw new IOException("charge_foreign_mount");
            String directory = DIRECTORY + "/charge-" + nonce;
            Entry source = privateSource(directory);
            if (source == null || !source.device.equals(cover.device))
                throw new IOException("charge_foreign_mount");
            return directory + "/mode";
        }
        // Earlier candidates used a regular /data file. Recognize it only for
        // owned-orphan cleanup; new protection always uses a private tmpfs.
        Entry data = containing(DIRECTORY);
        String prefix = data.rootFor(DIRECTORY + "/charge-");
        if (!data.device.equals(cover.device) || !data.type.equals(cover.type)
                || !cover.root.startsWith(prefix)) throw new IOException("charge_foreign_mount");
        String suffix = cover.root.substring(prefix.length());
        if (!suffix.matches("[a-f0-9]{32}/mode")) throw new IOException("charge_foreign_mount");
        return DIRECTORY + "/charge-" + suffix;
    }

    Entry mountedAt(String path) throws IOException {
        Entry found = null;
        for (Entry entry : entries) {
            if (!path.equals(entry.path)) continue;
            if (found != null) throw new IOException("charge_stacked_mounts");
            found = entry;
        }
        return found;
    }

    Entry privateSource(String path) throws IOException {
        Entry entry = mountedAt(path);
        if (entry == null) return null;
        String prefix = DIRECTORY + "/charge-";
        String nonce = path.startsWith(prefix) ? path.substring(prefix.length()) : "";
        if (!nonce.matches("[a-f0-9]{32}") || !"tmpfs".equals(entry.type)
                || !"/".equals(entry.root) || !("geely-usb-charge-" + nonce).equals(entry.source))
            throw new IOException("charge_foreign_mount");
        return entry;
    }

    List<Entry> privateSources() throws IOException {
        List<Entry> sources = new ArrayList<Entry>();
        for (Entry entry : entries) {
            if (entry.path.startsWith(DIRECTORY + "/charge-")) sources.add(privateSource(entry.path));
        }
        return sources;
    }

    static boolean same(Entry left, Entry right) {
        return left != null && right != null && left.device.equals(right.device)
                && left.root.equals(right.root) && left.type.equals(right.type) && left.source.equals(right.source)
                && TARGET.equals(left.path) && TARGET.equals(right.path) && left.readOnly() && right.readOnly();
    }

    private static String decode(String value) {
        return value.replace("\\040", " ").replace("\\011", "\t")
                .replace("\\012", "\n").replace("\\134", "\\");
    }

    static final class Entry {
        final String id;
        final String device;
        final String root;
        final String path;
        final String options;
        final String type;
        final String source;
        final String superOptions;

        Entry(String id, String device, String root, String path, String options, String type,
                String source, String superOptions) {
            this.id = id;
            this.device = device;
            this.root = root;
            this.path = path;
            this.options = options;
            this.type = type;
            this.source = source;
            this.superOptions = superOptions;
        }

        boolean superReadOnly() { return Arrays.asList(superOptions.split(",")).contains("ro"); }

        boolean readOnly() { return Arrays.asList(options.split(",")).contains("ro") || superReadOnly(); }

        String rootFor(String file) throws IOException {
            if (!file.startsWith(path.endsWith("/") ? path : path + "/"))
                throw new IOException("charge_source_parent");
            String relative = file.substring("/".equals(path) ? 0 : path.length());
            return ("/".equals(root) ? "" : root) + relative;
        }
    }
}
