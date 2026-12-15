package io.github.luckylca.bilienhance.data.media;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.jsoup.Jsoup;

import java.io.IOException;
import java.net.URI;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** Conservative, offline preflight before a changed source can enter live validation. */
final class SourceProtocolValidator {
    private SourceProtocolValidator() {}

    /** Returns an explicit reason or an empty string. Passing is not a playback result. */
    static String check(AnimekoDefaultMediaSources.SourceConfig source) {
        try {
            if (source == null || !source.isSiteSource()) return "source_identity";
            JSONObject args = new JSONObject(source.argumentsJson);
            if (!known(args, "name", "description", "iconUrl", "tier", "channelTiers", "searchConfig"))
                return "unsupported_source_field";
            JSONObject config = args.optJSONObject("searchConfig");
            if (config == null) return "search_config_missing";
            if ("web-selector".equals(source.factoryId) && source.version == 2)
                return web(config);
            if ("json-api".equals(source.factoryId) && source.version == 1)
                return json(config);
            return "unsupported_factory_or_version";
        } catch (JSONException | IOException | IllegalArgumentException invalid) {
            return "invalid_configuration";
        }
    }

    /**
     * The structural half of {@link #check}: reasons a definition cannot be executed at all.
     *
     * <p>{@code check} also rejects preferences this module deliberately does not implement (auto
     * filters, media selection, shorter-name preference). Those are not structural
     * defects - the module ships and runs its own bundled definitions which carry them - so a
     * promotion decision must not be blocked by them; instead {@link #ignoredPreferences} names them
     * and the review records what will be ignored.
     */
    /** Rejections that describe an unimplemented preference rather than an unusable definition. */
    private static final java.util.Set<String> IGNORABLE = new java.util.HashSet<>(
            java.util.Arrays.asList("unsupported_auto_filter", "unsupported_media_selection",
                    "unsupported_prefer_shorter_name", "unsupported_auto_match"));

    static String structuralIssue(AnimekoDefaultMediaSources.SourceConfig source) {
        try {
            if (source == null || !source.isSiteSource()) return "source_identity";
            JSONObject args = new JSONObject(source.argumentsJson);
            if (!known(args, "name", "description", "iconUrl", "tier", "channelTiers", "searchConfig"))
                return "unsupported_source_field";
            JSONObject config = args.optJSONObject("searchConfig");
            if (config == null) return "search_config_missing";
            if ("web-selector".equals(source.factoryId) && source.version == 2) {
                String issue = webStructural(config);
                if (issue != null) return issue;
            } else if ("json-api".equals(source.factoryId) && source.version == 1) {
                String issue = json(config);
                if (issue != null && !IGNORABLE.contains(issue)) return issue;
            } else {
                return "unsupported_factory_or_version";
            }
            String full = check(source);
            return IGNORABLE.contains(full) || full.isEmpty() ? null : full;
        } catch (JSONException | IOException | IllegalArgumentException invalid) {
            return "invalid_configuration";
        }
    }

    /** Preferences a promoted definition declares that this module does not implement. */
    static java.util.List<String> ignoredPreferences(
            AnimekoDefaultMediaSources.SourceConfig source) {
        java.util.ArrayList<String> ignored = new java.util.ArrayList<>();
        if (source == null) return ignored;
        try {
            JSONObject config = new JSONObject(source.argumentsJson).optJSONObject("searchConfig");
            if (config == null) return ignored;
            if (config.optBoolean("filterByEpisodeSort", false)
                    || config.optBoolean("filterBySubjectName", false))
                ignored.add("auto_filter");
            JSONObject auto = config.optJSONObject("autoMatch");
            if ("json-api".equals(source.factoryId) && auto != null && auto.optBoolean("enabled", false))
                ignored.add("auto_match");
            JSONObject selectMedia = config.optJSONObject("selectMedia");
            if (selectMedia != null && selectMedia.length() > 0) ignored.add("media_selection");
            JSONObject subjectFormat = config.optJSONObject("selectorSubjectFormatA");
            if (subjectFormat != null && subjectFormat.optBoolean("preferShorterName", false))
                ignored.add("prefer_shorter_name");
            return ignored;
        } catch (JSONException invalid) {
            return ignored;
        }
    }

    /**
     * Structural checks for a web-selector definition: the parts whose absence or malformation would
     * make the adapter fail rather than merely behave differently.
     */
    private static String webStructural(JSONObject config) throws IOException {
        if (!known(config, "searchUrl", "rawBaseUrl", "requestInterval", "subjectFormatId",
                "selectorSubjectFormatA", "selectorSubjectFormatIndexed",
                "selectorSubjectFormatJsonPathIndexed", "channelFormatId",
                "selectorChannelFormatFlattened", "selectorChannelFormatNoChannel", "matchVideo",
                "searchRemoveSpecial", "searchUseOnlyFirstWord", "searchUseSubjectNamesCount",
                "filterByEpisodeSort", "filterBySubjectName", "onlySupportsPlayers", "selectMedia",
                "defaultResolution", "defaultSubtitleLanguage", "userAgent"))
            return "unsupported_web_field";
        if (!httpUrl(config.optString("searchUrl", "").replace("{keyword}", "test")))
            return "search_url";
        String base = config.optString("rawBaseUrl", "");
        if (!base.isEmpty() && !httpUrl(base)) return "base_url";
        if (config.optInt("requestInterval", 0) < 0 || config.optInt("requestInterval", 0) > 30000)
            return "request_interval";
        JSONArray players = config.optJSONArray("onlySupportsPlayers");
        if (players != null && players.length() > 0) return "unsupported_player_restriction";
        return null;
    }

    private static String web(JSONObject config) throws IOException {
        if (!known(config, "searchUrl", "rawBaseUrl", "requestInterval", "subjectFormatId",
                "selectorSubjectFormatA", "selectorSubjectFormatIndexed",
                "selectorSubjectFormatJsonPathIndexed", "channelFormatId",
                "selectorChannelFormatFlattened", "selectorChannelFormatNoChannel", "matchVideo",
                "searchRemoveSpecial", "searchUseOnlyFirstWord", "searchUseSubjectNamesCount",
                "filterByEpisodeSort", "filterBySubjectName", "onlySupportsPlayers", "selectMedia",
                "defaultResolution", "defaultSubtitleLanguage", "userAgent"))
            return "unsupported_web_field";
        if (config.optBoolean("filterByEpisodeSort", false)
                || config.optBoolean("filterBySubjectName", false)) return "unsupported_auto_filter";
        JSONObject selectMedia = config.optJSONObject("selectMedia");
        if (selectMedia != null && selectMedia.length() > 0) return "unsupported_media_selection";
        if (!httpUrl(config.optString("searchUrl", "").replace("{keyword}", "test")))
            return "search_url";
        String base = config.optString("rawBaseUrl", "");
        if (!base.isEmpty() && !httpUrl(base)) return "base_url";
        if (config.optInt("requestInterval", 0) < 0 || config.optInt("requestInterval", 0) > 30000)
            return "request_interval";
        JSONArray players = config.optJSONArray("onlySupportsPlayers");
        if (players != null && players.length() > 0) return "unsupported_player_restriction";
        JSONObject video = config.optJSONObject("matchVideo");
        if (video != null) {
            if (!known(video, "addHeadersToVideo", "cookies", "enableNestedUrl", "matchNestedUrl",
                    "matchVideoUrl", "scanDomMediaUrls", "scanInlineScriptUrls"))
                return "unsupported_video_field";
            JSONObject headers = video.optJSONObject("addHeadersToVideo");
            if (headers != null && !known(headers, "referer", "userAgent"))
                return "unsupported_video_header";
            if (video.optBoolean("scanDomMediaUrls", false)
                    || video.optBoolean("scanInlineScriptUrls", false))
                return "unsupported_video_scan_option";
            regex(video.optString("matchVideoUrl", ""));
            regex(video.optString("matchNestedUrl", ""));
        }
        String subjectFormat = config.optString("subjectFormatId", "a");
        JSONObject subject;
        if ("a".equals(subjectFormat)) {
            subject = config.optJSONObject("selectorSubjectFormatA");
            css(subject, "selectLists", true);
        } else if ("indexed".equals(subjectFormat)) {
            subject = config.optJSONObject("selectorSubjectFormatIndexed");
            css(subject, "selectNames", true);
            css(subject, "selectLinks", true);
        } else if ("json-path-indexed".equals(subjectFormat)) {
            subject = config.optJSONObject("selectorSubjectFormatJsonPathIndexed");
            webPath(subject, "selectNames");
            webPath(subject, "selectLinks");
        } else return "unsupported_subject_format";
        if (!known(subject, "selectLists", "selectNames", "selectLinks", "linkTemplate",
                "preferShorterName")) return "unsupported_subject_field";
        if (subject != null && subject.optBoolean("preferShorterName", false))
            return "unsupported_prefer_shorter_name";
        String channelFormat = config.optString("channelFormatId", "no-channel");
        JSONObject channel;
        if ("index-grouped".equals(channelFormat)) {
            channel = config.optJSONObject("selectorChannelFormatFlattened");
            css(channel, "selectChannelNames", true);
            css(channel, "selectEpisodeLists", true);
            css(channel, "selectEpisodesFromList", true);
            css(channel, "selectEpisodeLinksFromList", false);
            regex(channel.optString("matchChannelName", ""));
        } else if ("no-channel".equals(channelFormat)) {
            channel = config.optJSONObject("selectorChannelFormatNoChannel");
            css(channel, "selectEpisodes", true);
            css(channel, "selectEpisodeLinks", false);
        } else return "unsupported_channel_format";
        if (!known(channel, "selectChannelNames", "selectEpisodeLists", "selectEpisodesFromList",
                "selectEpisodeLinksFromList", "matchChannelName", "matchEpisodeSortFromName",
                "selectEpisodes", "selectEpisodeLinks")) return "unsupported_channel_field";
        regex(channel.optString("matchEpisodeSortFromName", ""));
        return "";
    }

    private static String json(JSONObject config) throws IOException {
        if (!known(config, "baseUrl", "headers", "requestInterval", "searchCacheTtl",
                "defaultResolution", "defaultSubtitleLanguage", "autoMatch", "search", "subject",
                "play", "userAgent")) return "unsupported_json_field";
        if (!httpUrl(config.optString("baseUrl", ""))) return "base_url";
        if (config.optInt("requestInterval", 0) < 0 || config.optInt("requestInterval", 0) > 30000)
            return "request_interval";
        JSONObject auto = config.optJSONObject("autoMatch");
        if (auto != null && !known(auto, "enabled", "filterByEpisodeSort", "searchUseSubjectNamesCount"))
            return "unsupported_auto_match_field";
        if (auto != null && auto.optBoolean("enabled", false)) return "unsupported_auto_match";
        if (config.optLong("searchCacheTtl", 0) > 0) return "unsupported_search_cache_ttl";
        JSONObject search = config.optJSONObject("search");
        JSONObject subject = config.optJSONObject("subject");
        JSONObject play = config.optJSONObject("play");
        for (JSONObject stage : new JSONObject[]{search, subject, play}) {
            if (stage == null || stage.optJSONObject("request") == null) return "request_missing";
            JSONObject request = stage.optJSONObject("request");
            if (!known(request, "url", "method", "body", "headers")) return "unsupported_request_field";
            String method = request.optString("method", "GET");
            if (!"GET".equalsIgnoreCase(method) && !"POST".equalsIgnoreCase(method))
                return "unsupported_http_method";
            if (request.optString("url", "").trim().isEmpty()) return "request_url_missing";
            if (containsCookie(config.optString("headers", ""))
                    || containsCookie(request.optString("headers", "")))
                return "unsupported_source_cookie";
        }
        if (!known(search, "request", "pageSize", "selectItems", "selectName", "selectId",
                "subjectUrlTemplate", "selectAliases", "selectCover", "selectSummary"))
            return "unsupported_search_field";
        if (!known(subject, "request", "channelFormatId", "channelFormatGrouped", "episodes",
                "selectCover", "selectSummary")) return "unsupported_subject_field";
        if (!known(play, "request", "fallbackToFirstCandidate", "selectCandidates",
                "selectCandidateChannel", "selectVideoUrl", "referer")) return "unsupported_play_field";
        for (String field : new String[]{"selectItems", "selectName", "selectId"})
            jsonPath(search, field, true);
        if (!search.optString("subjectUrlTemplate", "").contains("{id}"))
            return "subject_url_template";
        String format = subject.optString("channelFormatId", "no-channel");
        if ("grouped".equals(format)) {
            JSONObject grouped = subject.optJSONObject("channelFormatGrouped");
            if (!known(grouped, "selectChannels", "selectChannelName")) return "unsupported_channel_field";
            jsonPath(grouped, "selectChannels", true);
            jsonPath(grouped, "selectChannelName", true);
        } else if (!"no-channel".equals(format)) return "unsupported_channel_format";
        JSONObject episodes = subject.optJSONObject("episodes");
        if (!known(episodes, "selectEpisodes", "selectName", "selectId", "selectSort", "selectType",
                "typeMapping", "nameTemplate", "episodeUrlTemplate", "selectVideoUrl"))
            return "unsupported_episode_field";
        if (!episodes.optString("episodeUrlTemplate", "").contains("{id}"))
            return "episode_url_template";
        for (String field : new String[]{"selectEpisodes", "selectName", "selectId"})
            jsonPath(episodes, field, true);
        for (String field : new String[]{"selectSort", "selectType", "selectVideoUrl"})
            jsonPath(episodes, field, false);
        for (String field : new String[]{"selectCandidates", "selectCandidateChannel"})
            jsonPath(play, field, false);
        jsonPath(play, "selectVideoUrl", true);
        return "";
    }

    private static boolean known(JSONObject object, String... allowed) {
        if (object == null) return false;
        java.util.Set<String> names = new java.util.HashSet<>(java.util.Arrays.asList(allowed));
        java.util.Iterator<String> keys = object.keys();
        while (keys.hasNext()) if (!names.contains(keys.next())) return false;
        return true;
    }

    private static boolean containsCookie(String headers) {
        for (String line : headers.split("\\r?\\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && "cookie".equalsIgnoreCase(line.substring(0, colon).trim())) return true;
        }
        return false;
    }

    private static void css(JSONObject object, String key, boolean required) throws IOException {
        String value = field(object, key, required);
        if (!value.isEmpty()) {
            try { Jsoup.parse("").select(value); }
            catch (RuntimeException invalid) { throw new IOException("invalid CSS", invalid); }
        }
    }

    private static void webPath(JSONObject object, String key) throws IOException {
        AnimekoWebSelectorAdapter.evaluateJsonPath(new JSONObject(), field(object, key, true));
    }

    private static void jsonPath(JSONObject object, String key, boolean required) throws IOException {
        String value = field(object, key, required);
        if (!value.isEmpty()) AnimekoJsonApiAdapter.select(new JSONObject(), value);
    }

    private static String field(JSONObject object, String key, boolean required) throws IOException {
        if (object == null) throw new IOException("selector group missing");
        String value = object.optString(key, "").trim();
        if (required && value.isEmpty()) throw new IOException("selector missing");
        return value;
    }

    private static void regex(String value) throws IOException {
        if (value == null || value.isEmpty()) return;
        try { Pattern.compile(value); }
        catch (PatternSyntaxException invalid) { throw new IOException("invalid regex", invalid); }
    }

    private static boolean httpUrl(String value) {
        try {
            URI uri = URI.create(value);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null;
        } catch (IllegalArgumentException invalid) { return false; }
    }
}
