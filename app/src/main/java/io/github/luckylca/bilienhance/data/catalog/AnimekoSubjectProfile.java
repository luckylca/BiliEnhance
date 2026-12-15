package io.github.luckylca.bilienhance.data.catalog;

import android.os.Bundle;
import android.os.CancellationSignal;

import io.github.luckylca.bilienhance.data.media.CatalogCoverProxy;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/** Anonymous, bounded read model for the detail panel. */
final class AnimekoSubjectProfile {
    private static final int PAGE_SIZE = 12;
    private static final String[] COLLECTION_KEYS = {"wish", "doing", "done", "onHold", "dropped"};
    private static final String[] COLLECTION_LABELS = {"想看", "在看", "看过", "搁置", "抛弃"};

    private AnimekoSubjectProfile() {}

    static Bundle load(CatalogIdentity subject, String section, int offset, CancellationSignal signal)
            throws IOException, JSONException {
        if (offset < 0 || offset > 10000) throw new IllegalArgumentException("profile offset");
        AnimekoCatalogSource.ProfileDocument document =
                AnimekoCatalogSource.profileDocument(subject, section, signal);
        Bundle result = new Bundle();
        if ("overview".equals(section)) {
            encodeOverview(result, document.object, subject.remoteId);
        } else {
            JSONArray rows = document.array;
            if ("relation-graph".equals(section)) rows = graphRows(document.object);
            if (rows == null) throw new IOException("Animeko profile section is absent");
            ArrayList<Bundle> cards = new ArrayList<>();
            int end = Math.min(offset + PAGE_SIZE, rows.length());
            for (int index = offset; index < end; index++) {
                if (signal != null) signal.throwIfCanceled();
                JSONObject row = rows.optJSONObject(index);
                if (row == null) continue;
                Bundle card = card(row, section, subject.remoteId);
                if (card != null) cards.add(card);
            }
            result.putParcelableArrayList("rows", cards);
            result.putInt("total", rows.length());
            if (end < rows.length()) result.putInt("next", end);
        }
        result.putBoolean(CatalogProvider.KEY_OK, true);
        return result;
    }

    private static void encodeOverview(Bundle result, JSONObject item, long subjectId) {
        result.putString("original", value(item, "name", 160));
        result.putString("summary", value(item, "summary", 12000));
        result.putString("air_date", value(item, "airDate", 24));
        result.putString("platform", platform(item));
        result.putString("score", score(item));
        result.putInt("rank", Math.max(0, item.optInt("rank", 0)));
        result.putStringArrayList("aliases", strings(item.optJSONArray("aliases"), 32));
        int[] scores = new int[10];
        JSONObject details = item.optJSONObject("scoreDetails");
        if (details != null) for (int index = 0; index < scores.length; index++)
            scores[index] = Math.max(0, details.optInt(Integer.toString(index + 1)));
        result.putIntArray("scores", scores);

        JSONObject favorite = item.optJSONObject("favorite");
        ArrayList<String> collections = new ArrayList<>();
        if (favorite != null) for (int i = 0; i < COLLECTION_KEYS.length; i++) {
            int count = favorite.optInt(COLLECTION_KEYS[i], -1);
            if (count >= 0) collections.add(COLLECTION_LABELS[i] + " " + count);
        }
        result.putStringArrayList("collections", collections);

        JSONArray episodes = item.optJSONArray("episodes");
        int mainCount = 0;
        if (episodes != null) for (int i = 0; i < episodes.length(); i++) {
            JSONObject episode = episodes.optJSONObject(i);
            if (episode != null && episode.optLong("subjectId", -1) == subjectId
                    && "MAIN".equals(episode.optString("type"))) mainCount++;
        }
        result.putInt("main_episodes", mainCount);
        JSONObject airing = item.optJSONObject("airingInfo");
        if (airing != null) {
            result.putString("air_begin", value(airing, "begin", 40));
            result.putString("air_end", value(airing, "end", 40));
        }
        JSONArray tags = item.optJSONArray("tags");
        ArrayList<String> tagNames = new ArrayList<>();
        if (tags != null) for (int i = 0; i < tags.length() && tagNames.size() < 48; i++) {
            String name = value(tags.optJSONObject(i), "name", 80);
            if (!name.isEmpty()) tagNames.add(name);
        }
        result.putStringArrayList("tags", tagNames);

        JSONObject art = item.optJSONObject("tmdbArt");
        JSONObject posters = art == null ? null : art.optJSONObject("posters");
        JSONArray backdrops = art == null ? null : art.optJSONArray("backdrops");
        JSONObject poster = posters == null ? null : posters.optJSONObject("zh");
        String posterUrl = value(poster, "medium", 2048);
        if (posterUrl.isEmpty()) posterUrl = value(item, "imageLarge", 2048);
        result.putString("poster", image(posterUrl));
        result.putString("backdrop", image(value(
                backdrops == null ? null : backdrops.optJSONObject(0), "medium", 2048)));
    }

    private static Bundle card(JSONObject row, String section, long current) {
        JSONObject entry = row;
        String secondary = "";
        if ("characters".equals(section)) {
            entry = row.optJSONObject("character");
            if (entry == null) return null;
            JSONArray actors = entry.optJSONArray("actors");
            ArrayList<String> names = new ArrayList<>();
            if (actors != null) for (int i = 0; i < actors.length() && names.size() < 8; i++) {
                String actor = title(actors.optJSONObject(i));
                if (!actor.isEmpty()) names.add(actor);
            }
            switch (row.optInt("role")) {
                case 1: secondary = "主角"; break;
                case 2: secondary = "配角"; break;
                case 3: secondary = "客串"; break;
                default: break;
            }
            if (!names.isEmpty()) secondary += (secondary.isEmpty() ? "" : " · ")
                    + "声优 " + String.join(" / ", names);
        } else if ("staff".equals(section)) {
            entry = row.optJSONObject("person");
            if (entry == null) return null;
            secondary = credit(row.optInt("position"));
        } else if ("relation-graph".equals(section)) {
            String role = "SIDE".equals(row.optString("role")) ? "支线" : "主线";
            secondary = role + " · " + value(row, "airDate", 20);
        } else {
            secondary = relation(row.optInt("relation"));
        }
        long id = entry.optLong("id", -1);
        String name = title(entry);
        if (id <= 0 || name.isEmpty()) return null;
        Bundle result = new Bundle();
        result.putLong("id", id);
        result.putBoolean("current", id == current);
        result.putString("title", name);
        result.putString("secondary", secondary);
        String cover = value(entry, "imageMedium", 2048);
        if (cover.isEmpty()) cover = value(entry, "imageLarge", 2048);
        result.putString("image", image(cover));
        return result;
    }

    private static JSONArray graphRows(JSONObject graph) {
        JSONArray nodes = graph.optJSONArray("nodes");
        JSONArray mainline = graph.optJSONArray("mainline");
        Map<Long, JSONObject> byId = new LinkedHashMap<>();
        if (nodes != null) for (int index = 0; index < nodes.length(); index++) {
            JSONObject node = nodes.optJSONObject(index);
            if (node != null) byId.put(node.optLong("id"), node);
        }
        JSONArray ordered = new JSONArray();
        if (mainline != null) for (int index = 0; index < mainline.length(); index++) {
            long id = mainline.optLong(index);
            JSONObject main = byId.remove(id);
            if (main != null) ordered.put(main);
            java.util.Iterator<Map.Entry<Long, JSONObject>> entries = byId.entrySet().iterator();
            while (entries.hasNext()) {
                Map.Entry<Long, JSONObject> entry = entries.next();
                if (entry.getValue().optLong("attachTo", -1) != id) continue;
                ordered.put(entry.getValue());
                entries.remove();
            }
        }
        for (JSONObject remaining : byId.values()) ordered.put(remaining);
        return ordered;
    }

    private static String value(JSONObject item, String key, int max) {
        if (item == null || item.isNull(key)) return "";
        String text = item.optString(key, "").trim();
        return text.length() > max ? text.substring(0, max) : text;
    }

    private static String title(JSONObject item) {
        String localized = value(item, "nameCn", 160);
        return localized.isEmpty() ? value(item, "name", 160) : localized;
    }

    private static ArrayList<String> strings(JSONArray array, int limit) {
        ArrayList<String> values = new ArrayList<>();
        if (array != null) for (int i = 0; i < array.length() && values.size() < limit; i++) {
            String text = array.optString(i, "").trim();
            if (!text.isEmpty() && text.length() <= 160 && !values.contains(text)) values.add(text);
        }
        return values;
    }

    private static String score(JSONObject item) {
        String value = value(item, "score", 8);
        return value.matches("(?:[0-9](?:\\.[0-9]{1,2})?|10(?:\\.0{1,2})?)")
                && Double.parseDouble(value) > 0 ? value : "";
    }

    private static String image(String url) {
        if (url.isEmpty()) return "";
        try {
            URI address = URI.create(url);
            String host = address.getHost();
            if ("https".equals(address.getScheme()) && address.getUserInfo() == null
                    && address.getPort() == -1
                    && ("static.myani.org".equals(host) || "api.animeko.org".equals(host)
                        || "lain.bgm.tv".equals(host)))
                return CatalogCoverProxy.createCoverLoopbackUrl(url, "", "animeko-detail");
        } catch (IOException | IllegalArgumentException unavailable) {
            android.util.Log.d("BiliCacheFixAnimekoCatalog", "profile artwork route unavailable");
        }
        return "";
    }

    private static String platform(JSONObject item) {
        switch (item.optInt("platform")) {
            case 1: return "TV";
            case 2: return "OVA";
            case 3: return "剧场版";
            case 5: return "WEB";
            default: return "";
        }
    }

    private static String relation(int code) {
        switch (code) {
            case 2: return "前传";
            case 3: return "续集";
            case 6: return "番外篇";
            case 11: return "衍生";
            default: return "";
        }
    }

    private static String credit(int code) {
        switch (code) {
            case 1: return "原作";
            case 2: return "导演";
            case 3: return "脚本";
            case 4: return "分镜";
            case 5: return "演出";
            case 6: return "音乐";
            case 7: return "人物原案";
            case 8: return "人物设定";
            case 9: return "分镜构图";
            case 10: return "系列构成";
            case 11: return "美术监督";
            case 13: return "色彩设计";
            case 14: return "总作画监督";
            case 15: return "作画监督";
            case 16: return "机械设定";
            case 17: return "摄影监督";
            case 18: return "监修";
            case 19: return "道具设计";
            case 20: return "原画";
            case 21: return "第二原画";
            case 22: return "动画检查";
            case 23: return "助理制片人";
            case 24: return "协同制片人";
            case 25: return "背景美术";
            case 26: return "色彩指定";
            case 27: return "数码绘图";
            case 28: return "剪辑";
            case 29: return "原案";
            case 30: return "主题歌编曲";
            case 31: return "主题歌作曲";
            case 32: return "主题歌作词";
            case 33: return "主题歌演出";
            case 34: return "插入歌演出";
            case 35: return "企划";
            case 36: return "企划制片人";
            case 37: return "制作管理";
            case 38: return "宣传";
            case 39: return "录音";
            case 40: return "录音助理";
            case 41: return "系列监督";
            case 42: return "制作";
            case 43: return "设定";
            case 44: return "音响监督";
            case 45: return "音响";
            case 46: return "音效";
            case 47: return "特效";
            case 48: return "配音监督";
            case 49: return "联合导演";
            case 50: return "背景设定";
            case 51: return "补间动画";
            case 52: return "执行制片人";
            case 56: return "助理制片协调";
            case 57: return "演员监督";
            case 58: return "总制片";
            case 59: return "联合制片人";
            case 60: return "台词编辑";
            case 61: return "后期制片协调";
            case 62: return "制作助手";
            case 64: return "制作协调";
            case 65: return "音乐制作";
            case 66: return "友情协力";
            case 67: return "动画制作";
            case 69: return "CG 导演";
            case 70: return "机械作画监督";
            case 71: return "美术设计";
            case 72: return "副导演";
            case 74: return "总导演";
            case 75: return "3DCG";
            case 76: return "制作协力";
            case 77: return "动作作画监督";
            case 80: return "监制";
            case 81: return "协力";
            case 82: return "摄影";
            case 83: return "制作进行协力";
            case 84: return "设定制作";
            case 85: return "音乐制作人";
            default: return "";
        }
    }
}
