package com.shilapi.xcertplay.compat;

import java.io.IOException;
import java.security.MessageDigest;
import java.util.Arrays;

/** Exact, reversible H53 netd change. No OEM executable is shipped in the APK or repository. */
public final class GeelyStockHotspotPatch {
    public static final int SIZE = 71300;
    public static final String ORIGINAL = "0159a6954584f35596ef1657cdef48680d18c8f90d6728bce6ff9c0894ac6454";
    public static final String FIVE_GHZ = "8f3d84677ff205dd23132a938a8aec595411b1be46e61f32fa6dde1e36825e2b";
    private static final byte[] TEMPLATE = ascii("max_num_sta=%s\ninterface=%s\ndriver=nl80211\n"
            + "ctrl_interface=/data/misc/wifi/hostapd\nssid=%s\nchannel=149\nieee80211n=1\nhw_mode=a\n\0");

    private GeelyStockHotspotPatch() { }

    /** Idempotent in-memory transformation; unknown input is refused before changing any bytes. */
    public static byte[] transform(byte[] input, boolean fiveGhz) throws IOException {
        String before = digest(input);
        if (input.length != SIZE || !(ORIGINAL.equals(before) || FIVE_GHZ.equals(before)))
            throw new IOException("unknown_netd");
        String target = fiveGhz ? FIVE_GHZ : ORIGINAL;
        byte[] output = input.clone();
        if (!target.equals(before)) {
            word(output, 0x84, fiveGhz ? 0x1055e : 0x104e0);
            word(output, 0x88, fiveGhz ? 0x1055e : 0x104e0);
            word(output, 0xb668, fiveGhz ? 0x500a : 0x49b7);
            if (fiveGhz) System.arraycopy(TEMPLATE, 0, output, 0x104e0, TEMPLATE.length);
            else Arrays.fill(output, 0x104e0, 0x1055e, (byte) 0);
        }
        if (!target.equals(digest(output))) throw new IOException("candidate_hash");
        return output;
    }

    public static String digest(byte[] data) throws IOException {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
            char[] text = new char[hash.length * 2];
            String hex = "0123456789abcdef";
            for (int i = 0; i < hash.length; i++) {
                text[i * 2] = hex.charAt((hash[i] & 255) >>> 4);
                text[i * 2 + 1] = hex.charAt(hash[i] & 15);
            }
            return new String(text);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IOException("sha256_unavailable");
        }
    }

    private static byte[] ascii(String value) {
        try {
            return value.getBytes("US-ASCII");
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void word(byte[] output, int offset, int value) {
        for (int i = 0; i < 4; i++) output[offset + i] = (byte) (value >>> (8 * i));
    }
}
