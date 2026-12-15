package io.github.luckylca.bilienhance.data.media;

import org.json.JSONObject;
import org.json.JSONException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Declarative WEB metadata, never a measurement of the decoded stream or subtitle tracks. */
public final class SourceMediaProperties {
    public final String resolution;
    public final List<String> languages;
    public final boolean languageFromLabel;

    private SourceMediaProperties(String resolution, List<String> languages, boolean inferred) {
        this.resolution = resolution;
        this.languages = java.util.Collections.unmodifiableList(new ArrayList<>(languages));
        languageFromLabel = inferred;
    }

    public static SourceMediaProperties fromArguments(String arguments, String channel, String episode) {
        JSONObject config = null;
        try { config = new JSONObject(arguments).optJSONObject("searchConfig"); }
        catch (JSONException invalid) { /* Do not invent properties for an invalid definition. */ }
        String resolution = config == null ? "" : normalizeResolution(config.optString("defaultResolution", "1080P"));
        List<String> languages = inferLanguages((channel == null ? "" : channel) + " "
                + (episode == null ? "" : episode));
        boolean inferred = !languages.isEmpty();
        if (!inferred && config != null) {
            String language = config.optString("defaultSubtitleLanguage", "CHS");
            if (java.util.Arrays.asList("CHS", "CHT", "CHC", "JPN", "ENG").contains(language))
                languages.add(language);
        }
        return new SourceMediaProperties(resolution, languages, inferred);
    }

    static String normalizeResolution(String value) {
        String normalized = value.toUpperCase(Locale.ROOT);
        if (normalized.equals("4K")) return "2160P";
        if (normalized.equals("2K")) return "1440P";
        return normalized.matches("(?:240|360|480|560|720|1080|1440|2160)P") ? normalized : "";
    }

    static List<String> inferLanguages(String text) {
        List<String> result = new ArrayList<>();
        if (containsAny(text, "简中", "簡中", "简体", "簡體", "简日", "簡日", "简繁", "簡繁")
                || token(text, "CHS|GB|GBK|ZH[-_]HANS|ZH[-_]CN|简|簡")) result.add("CHS");
        if (containsAny(text, "繁中", "繁體", "繁体", "繁日", "简繁", "簡繁")
                || token(text, "CHT|BIG[ ]?5|ZH[-_]HANT|ZH[-_]TW|繁")) result.add("CHT");
        if (text.contains("粤") || text.contains("粵") || token(text, "CHC|CANTONESE")) result.add("CHC");
        if (text.contains("日字") || text.contains("日文字幕") || text.contains("简日")
                || text.contains("繁日") || token(text, "JPN|JAPANESE")) result.add("JPN");
        if (text.contains("英字") || text.contains("英文字幕") || token(text, "ENG|ENGLISH")) result.add("ENG");
        if (result.isEmpty() && (text.contains("中字") || text.contains("中文字幕"))) result.add("CHS");
        return result;
    }

    private static boolean token(String text, String alternatives) {
        return Pattern.compile("(?i)(?<![\\p{L}\\p{N}])(?:" + alternatives + ")(?![\\p{L}\\p{N}])")
                .matcher(text).find();
    }

    private static boolean containsAny(String text, String... labels) {
        for (String label : labels) if (text.contains(label)) return true;
        return false;
    }

    public static String languageLabel(String id) {
        switch (id) {
            case "CHS": return "简中";
            case "CHT": return "繁中";
            case "CHC": return "粤语";
            case "JPN": return "日文";
            case "ENG": return "英文";
            default: return "未知";
        }
    }
}
