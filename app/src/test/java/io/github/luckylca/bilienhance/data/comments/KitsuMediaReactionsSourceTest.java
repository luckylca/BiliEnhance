package io.github.luckylca.bilienhance.data.comments;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public final class KitsuMediaReactionsSourceTest {
    @Test
    public void exactTitleAndKnownYearMatchKitsuAliases() throws Exception {
        KitsuMediaReactionsSource.MediaMatch match = KitsuMediaReactionsSource.parseMedia(
                new JSONObject().put("type", "anime").put("id", "46474")
                        .put("attributes", new JSONObject()
                                .put("canonicalTitle", "Sousou no Frieren")
                                .put("startDate", "2023-09-29")
                                .put("slug", "sousou-no-frieren")
                                .put("titles", new JSONObject()
                                        .put("en", "Frieren: Beyond Journey’s End")
                                        .put("ja_jp", "葬送のフリーレン"))));
        assertNotNull(match);
        assertTrue(KitsuMediaReactionsSource.titleMatches(
                Collections.singletonList("Frieren: Beyond Journey’s End"), match.titles));
        assertTrue(KitsuMediaReactionsSource.yearMatches(2023, match.year));
        assertFalse(KitsuMediaReactionsSource.yearMatches(2024, match.year));
        assertFalse(KitsuMediaReactionsSource.titleMatches(
                Collections.singletonList("Frieren"), match.titles));
        assertEquals("kitsu.app", java.net.URI.create(match.url).getHost());
    }

    @Test
    public void mediaReactionRequiresExactAnimeIdentityAndSanitizesText() throws Exception {
        KitsuMediaReactionsSource.MediaMatch match = KitsuMediaReactionsSource.parseMedia(
                new JSONObject().put("type", "anime").put("id", "46474")
                        .put("attributes", new JSONObject()
                                .put("canonicalTitle", "Sousou no Frieren")
                                .put("startDate", "2023-09-29")));
        JSONObject user = new JSONObject().put("type", "users").put("id", "12205")
                .put("attributes", new JSONObject().put("name", "Reviewer")
                        .put("avatar", new JSONObject().put("large",
                                "https://media.kitsu.app/user/12205/avatar/large-file.jpeg")));
        Map<String, JSONObject> users = new LinkedHashMap<>();
        users.put("users:12205", user);
        JSONObject row = new JSONObject().put("type", "mediaReactions").put("id", "319994")
                .put("attributes", new JSONObject()
                        .put("reaction", "Readable <b>text</b> https://bad.example/path")
                        .put("upVotesCount", 7)
                        .put("createdAt", "2024-04-05T12:30:00.000Z"))
                .put("relationships", new JSONObject()
                        .put("anime", new JSONObject().put("data", new JSONObject()
                                .put("type", "anime").put("id", "46474")))
                        .put("user", new JSONObject().put("data", new JSONObject()
                                .put("type", "users").put("id", "12205"))));

        KitsuMediaReactionsSource.Review review =
                KitsuMediaReactionsSource.parseReaction(row, match, users);
        assertNotNull(review);
        assertEquals("kitsu:media-reaction:319994", review.id);
        assertEquals("Reviewer", review.authorName);
        assertEquals("Readable text [外部链接]", review.body);
        assertEquals(7, review.likes);
        assertEquals(1712320200L, review.createdAt);
        assertTrue(KitsuMediaReactionsSource.isAllowedAvatarUrl(review.avatarUrl));
    }

    @Test
    public void avatarAndFailureClassificationAreHostAndValueBounded() throws Exception {
        assertTrue(KitsuMediaReactionsSource.isAllowedAvatarUrl(
                "https://media.kitsu.app/user/12/avatar/large-image.jpeg"));
        assertFalse(KitsuMediaReactionsSource.isAllowedAvatarUrl(
                "https://evil.media.kitsu.app/user/12/avatar/image.jpeg"));
        assertFalse(KitsuMediaReactionsSource.isAllowedAvatarUrl(
                "http://media.kitsu.app/user/12/avatar/image.jpeg"));
        assertFalse(KitsuMediaReactionsSource.isAllowedAvatarUrl(
                "https://media.kitsu.app/other/image.jpeg"));
        assertEquals("http_403", KitsuMediaReactionsSource.safeFailureReason(
                new java.io.IOException("Kitsu API HTTP 403")));
        assertEquals("io_error", KitsuMediaReactionsSource.safeFailureReason(
                new java.io.IOException("https://private.example/token=secret")));
    }

    @Test
    public void reactionForAnotherAnimeIsDropped() throws Exception {
        KitsuMediaReactionsSource.MediaMatch match = KitsuMediaReactionsSource.parseMedia(
                new JSONObject().put("type", "anime").put("id", "46474")
                        .put("attributes", new JSONObject()
                                .put("canonicalTitle", "Sousou no Frieren")
                                .put("startDate", "2023-09-29")));
        JSONObject row = new JSONObject().put("type", "mediaReactions").put("id", "319994")
                .put("attributes", new JSONObject().put("reaction", "wrong work"))
                .put("relationships", new JSONObject()
                        .put("anime", new JSONObject().put("data", new JSONObject()
                                .put("type", "anime").put("id", "99999"))));
        assertNull(KitsuMediaReactionsSource.parseReaction(row, match,
                Collections.emptyMap()));
    }
}
