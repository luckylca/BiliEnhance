package io.github.luckylca.bilienhance.data.media;

import org.json.JSONObject;
import org.json.JSONTokener;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import java.io.IOException;
import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Read the public DM84 player protocol as data; never evaluate page scripts. */
final class Dm84ParserProtocol {
    private Dm84ParserProtocol() { }
    static final String ORIGIN = "https://hhjx.hhplayer.com/";
    private static final Pattern BOOTSTRAP = Pattern.compile("window\\.__HHJX_BOOTSTRAP__\\s*=\\s*");

    static String frame(String html, String pageUrl) {
        for (Element frame : Jsoup.parse(html, pageUrl).select("iframe[src]")) {
            String address = frame.absUrl("src");
            try {
                URI uri = URI.create(address);
                if ("https".equals(uri.getScheme()) && "hhjx.hhplayer.com".equalsIgnoreCase(uri.getHost())
                        && (uri.getPort() == -1 || uri.getPort() == 443) && uri.getUserInfo() == null
                        && "/".equals(uri.getPath()) && uri.getRawQuery() != null
                        && uri.getRawQuery().startsWith("url=") && address.length() <= 4096) return address;
            } catch (IllegalArgumentException ignored) { }
        }
        return "";
    }

    static JSONObject request(String html) throws IOException {
        for (Element script : Jsoup.parse(html).select("script:not([src])")) {
            String text = script.data();
            Matcher marker = BOOTSTRAP.matcher(text);
            if (!marker.find() || text.length() > 32768) continue;
            try {
                Object parsed = new JSONTokener(text.substring(marker.end())).nextValue();
                if (!(parsed instanceof JSONObject)) continue;
                JSONObject boot = (JSONObject) parsed;
                String url = boot.optString("url"), key = boot.optString("key");
                long timestamp = boot.optLong("t");
                if (url.isEmpty() || url.length() > 4096 || !key.matches("[0-9a-fA-F]{32,128}")
                        || timestamp <= 0 || boot.has("error")) throw new IOException("dm84_bootstrap_invalid");
                JSONObject request = new JSONObject().put("url", url).put("t", timestamp)
                        .put("key", key).put("client_fallback", false);
                if (boot.optInt("act") == 99) request.put("act", 99);
                return request;
            } catch (org.json.JSONException bad) { throw new IOException("dm84_bootstrap_invalid", bad); }
        }
        throw new IOException("dm84_bootstrap_missing");
    }

    static String media(JSONObject response) throws IOException {
        // Other ext values need the site's own transformation/fallback; leave them to WebView.
        if (response.optInt("code") != 200) throw new IOException("dm84_parser_rejected");
        if (!response.optString("ext").isEmpty()) return "";
        String address = response.optString("url");
        try {
            URI uri = URI.create(address);
            if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null || address.length() > 4096)
                throw new IOException("dm84_media_invalid");
        } catch (IllegalArgumentException invalid) { throw new IOException("dm84_media_invalid", invalid); }
        return address;
    }
}
