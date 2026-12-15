package io.github.luckylca.bilienhance.data.media;

import java.util.Locale;

/**
 * One parsed {@code #EXT-X-KEY} directive.
 *
 * <p>The proxy decrypts AES-128 HLS itself, so it needs the key URI and the optional explicit IV.
 * When no IV is given the HLS specification derives it from the segment's media sequence number.
 */
public final class HlsKeyDirective {

    public final String method;
    /** Raw URI attribute value, still relative to the playlist URL. */
    public final String uri;
    /** Explicit {@code IV=0x...} value, or null when the sequence number supplies it. */
    public final byte[] iv;

    private HlsKeyDirective(String method, String uri, byte[] iv) {
        this.method = method;
        this.uri = uri;
        this.iv = iv;
    }

    /** @return the parsed directive, or null when the line carries no usable URI */
    public static HlsKeyDirective parse(String line) {
        if (line == null) return null;
        String body = line.trim();
        int colon = body.indexOf(':');
        if (colon < 0) return null;
        body = body.substring(colon + 1);
        String method = attribute(body, "METHOD");
        String uri = attribute(body, "URI");
        if (method == null || uri == null || uri.isEmpty()) return null;
        return new HlsKeyDirective(method.toUpperCase(Locale.ROOT), uri, parseIv(attribute(body, "IV")));
    }

    /** AES-128 in CBC mode is the only method this module decrypts. */
    public boolean isAes128() {
        return "AES-128".equals(method) && !uri.isEmpty();
    }

    /** Read one attribute from the comma-separated body, respecting a quoted value. */
    private static String attribute(String body, String name) {
        int index = 0;
        while (index < body.length()) {
            int equals = body.indexOf('=', index);
            if (equals < 0) return null;
            String key = body.substring(index, equals).trim();
            int valueStart = equals + 1;
            String value;
            int next;
            if (valueStart < body.length() && body.charAt(valueStart) == '"') {
                int close = body.indexOf('"', valueStart + 1);
                if (close < 0) return null;
                value = body.substring(valueStart + 1, close);
                next = close + 1;
            } else {
                int comma = body.indexOf(',', valueStart);
                if (comma < 0) comma = body.length();
                value = body.substring(valueStart, comma).trim();
                next = comma;
            }
            if (name.equalsIgnoreCase(key)) return value;
            index = next + 1;
        }
        return null;
    }

    /** Parse {@code 0x...} into 16 bytes; anything else yields null so the sequence number wins. */
    private static byte[] parseIv(String raw) {
        if (raw == null) return null;
        String value = raw.trim();
        if (value.regionMatches(true, 0, "0x", 0, 2)) value = value.substring(2);
        if (value.length() != 32) return null;
        byte[] iv = new byte[16];
        for (int index = 0; index < 16; index++) {
            int high = Character.digit(value.charAt(index * 2), 16);
            int low = Character.digit(value.charAt(index * 2 + 1), 16);
            if (high < 0 || low < 0) return null;
            iv[index] = (byte) ((high << 4) | low);
        }
        return iv;
    }
}
