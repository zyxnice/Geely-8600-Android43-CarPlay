package com.shilapi.xcertplay.compat;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One pre-session CSA, never an in-session monitor or a hotspot restart/recovery loop. */
public final class GeelyFiveGhzPolicy {
    private GeelyFiveGhzPolicy() { }

    interface Port {
        State read() throws Exception;
        void guard() throws Exception;
        void switchOnce() throws Exception;
        void settle() throws Exception;
    }

    static final class State {
        final int channel;
        final boolean healthy;
        final boolean targetAllowed;
        final String identity;

        State(int channel, boolean healthy, boolean targetAllowed, String identity) {
            this.channel = channel;
            this.healthy = healthy;
            this.targetAllowed = targetAllowed;
            this.identity = identity;
        }
    }

    static String prepare(Port port) throws Exception {
        port.guard();
        State before = port.read();
        if (!before.healthy) return "UNSAFE:baseline";
        if (isFiveGhz(before.channel)) return "READY:" + before.channel;
        if (!isTwoGhz(before.channel)) return "UNSAFE:channel";
        if (!before.targetAllowed) return "FALLBACK:" + before.channel + ":not_allowed";
        port.guard();
        // Revalidate AP ownership immediately before the ONLY possible wireless write.
        State checked = port.read();
        if (!same(before, checked)) return "UNSAFE:ap_changed";
        port.guard();
        try { port.switchOnce(); }
        catch (IOException failure) {
            // A rejected/failed command can still have changed the radio. Only a fresh oracle decides.
        }
        port.settle();
        State after = port.read();
        if (!after.healthy || !before.identity.equals(after.identity)) return "UNSAFE:ap_changed";
        if (after.channel == 149) return "READY:149";
        if (after.channel == before.channel) return "FALLBACK:" + after.channel + ":switch_failed";
        return "UNSAFE:unexpected_channel";
    }

    private static boolean same(State first, State second) {
        return second.healthy && first.channel == second.channel && second.targetAllowed
                && first.identity.equals(second.identity);
    }

    static boolean isTwoGhz(int channel) { return channel >= 1 && channel <= 13; }
    static boolean isFiveGhz(int channel) {
        return channel == 149 || channel == 153 || channel == 157 || channel == 161 || channel == 165;
    }

    /** Live wl output only. A service's cached freq/channel is deliberately not accepted. */
    static int channel(String raw) throws IOException {
        Matcher match = Pattern.compile("(?m)^\\s*current mac channel\\s+([0-9]{1,3})\\s*$").matcher(raw);
        if (!match.find()) throw new IOException("radio_unknown");
        int channel = Integer.parseInt(match.group(1));
        if (match.find() || !(isTwoGhz(channel) || isFiveGhz(channel))) throw new IOException("radio_unknown");
        return channel;
    }

    static boolean allowed(String country, String channels) {
        // This candidate was validated only in CN/0. Never change the country to obtain a channel.
        return country.trim().matches("CN \\(CN/0\\)(?: .*)?")
                && channels.trim().matches("[0-9]+(?:\\s+[0-9]+)*")
                && Pattern.compile("(?:^|\\s)149(?:\\s|$)").matcher(channels.trim()).find();
    }

    static boolean chanspecMatches(int channel, String raw) {
        return raw.trim().matches(channel + " \\(0x[0-9a-fA-F]{4}\\)");
    }
}
