package io.github.luckylca.bilienhance.data.comments;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.Collections;

public final class AniListReviewsSourceTest {
    @Test
    public void titleMatchingIsNormalizedButNeverSubstringBased() {
        assertTrue(AniListReviewsSource.titleMatches(
                Collections.singletonList("葬送のフリーレン"),
                Arrays.asList("Sousou no Frieren", "葬送のフリーレン")));
        assertTrue(AniListReviewsSource.titleMatches(
                Collections.singletonList("Ｆｒｉｅｒｅｎ"),
                Collections.singletonList("Frieren")));
        assertFalse(AniListReviewsSource.titleMatches(
                Collections.singletonList("Frieren"),
                Collections.singletonList("Frieren: Beyond Journey's End")));
    }

    @Test
    public void knownCatalogYearMustMatchAniListYear() {
        assertTrue(AniListReviewsSource.yearMatches(0, 2023));
        assertTrue(AniListReviewsSource.yearMatches(2023, 2023));
        assertFalse(AniListReviewsSource.yearMatches(2023, 0));
        assertFalse(AniListReviewsSource.yearMatches(2023, 2022));
    }

    @Test
    public void failureDiagnosticsAreAllowlistedAndClassifySafeFailures() {
        assertEquals("network_timeout", AniListReviewsSource.safeFailureReason(
                new IOException("wrapper", new SocketTimeoutException("host and data"))));
        assertEquals("http_429", AniListReviewsSource.safeFailureReason(
                new IOException("AniList API rate limit reached")));
        assertEquals("http_503", AniListReviewsSource.safeFailureReason(
                new IOException("AniList API HTTP 503")));
        assertEquals("http_400", AniListReviewsSource.safeFailureReason(
                new IOException("AniList API HTTP 400")));
        assertEquals("graphql_error", AniListReviewsSource.safeFailureReason(
                new IOException("AniList GraphQL error")));
        assertEquals("exact_media_match_missing", AniListReviewsSource.safeFailureReason(
                new IOException("no unique exact AniList anime mapping")));
        assertEquals("io_error", AniListReviewsSource.safeFailureReason(
                new IOException("https://private.example/token=secret")));
    }

    @Test
    public void reviewParsingKeepsPlainTextAndRejectsUntrustedAvatarHosts() throws Exception {
        JSONObject row = new JSONObject()
                .put("id", 760)
                .put("summary", "A [good](https://untrusted.example/link) review")
                .put("body", "<script>alert(1)</script>Readable **text**")
                .put("rating", 10)
                .put("score", 84)
                .put("createdAt", 1234)
                .put("siteUrl", "https://anilist.co/review/760")
                .put("user", new JSONObject().put("id", 22).put("name", "Reviewer")
                        .put("avatar", new JSONObject().put("large",
                                "https://s4.anilist.co/file/avatar.png")));

        AniListReviewsSource.Review review = AniListReviewsSource.parseReview(row);
        assertEquals("A good review", review.summary);
        assertEquals("alert(1)Readable text", review.body);
        assertEquals("https://s4.anilist.co/file/avatar.png", review.authorAvatarUrl);
        assertEquals("https://anilist.co/review/760", review.sourceUrl);
    }

    @Test
    public void reviewTextUsesReadablePlainTextForMarkdownAndEntities() {
        String supplementaryCharacter = new String(Character.toChars(120328));
        assertEquals("Spoiler-free\nQuoted line\n• List item\n"
                        + supplementaryCharacter + " & <literal>",
                AniListReviewsSource.sanitizeReviewText(
                        "### Spoiler-free\n> Quoted line\n- List item\n"
                                + "&#120328; &amp; &lt;literal&gt;"));
    }

    @Test
    public void reviewTextDoesNotExposeClickableExternalWebLinks() {
        assertEquals("Read [外部链接] and [外部链接] safely.",
                AniListReviewsSource.sanitizeReviewText(
                        "Read https://example.org/review/1 and www.example.net safely."));
    }

    @Test
    public void reviewParsingDropsLookalikeAvatarAndSourceHosts() throws Exception {
        JSONObject row = new JSONObject()
                .put("id", 1)
                .put("body", "Review")
                .put("siteUrl", "https://anilist.co.evil.example/review/1")
                .put("user", new JSONObject().put("name", "Reviewer")
                        .put("avatar", new JSONObject().put("large",
                                "https://s4.anilist.co.evil.example/avatar.png")));

        AniListReviewsSource.Review review = AniListReviewsSource.parseReview(row);
        assertEquals("", review.authorAvatarUrl);
        assertEquals("", review.sourceUrl);
    }

    @Test
    public void commentAvatarTransportAcceptsOnlyOpaqueLoopbackUrls() {
        assertTrue(AniListAvatarProxy.isLoopbackUrl(
                "http://127.0.0.1:43210/0123456789abcdef0123456789abcdef/avatar"));
        assertFalse(AniListAvatarProxy.isLoopbackUrl(
                "https://s4.anilist.co/file/avatar.png"));
        assertFalse(AniListAvatarProxy.isLoopbackUrl(
                "http://127.0.0.1.evil.example:43210/0123456789abcdef0123456789abcdef/avatar"));
        assertFalse(AniListAvatarProxy.isLoopbackUrl(
                "http://127.0.0.1:43210/0123456789abcdef0123456789abcdef/avatar?url=https://s4.anilist.co/x"));
    }
}
