package io.github.luckylca.bilienhance.data.catalog;

import android.content.Context;
import android.util.Log;

import androidx.test.platform.app.InstrumentationRegistry;

import io.github.luckylca.bilienhance.data.danmaku.ThirdPartyDanmaku;
import io.github.luckylca.bilienhance.data.comments.AniListAvatarProxy;
import io.github.luckylca.bilienhance.data.media.AnimekoMediaFormatPreference;

import org.junit.Assume;
import org.junit.Test;

import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Read-only device smoke tests for the isolated catalog ContentProvider. */
public final class CatalogProviderDeviceTest {
    private static final String TAG = "BiliCacheFix/CatalogDeviceTest";
    private static final String KEYWORD = "葬送的芙莉莲";

    @Test public void animekoProfileReadsOfficialDetailSectionsThroughProvider() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "386809");
        android.os.Bundle overview =
                CatalogProviderClient.animekoProfile(context, subject, "overview", 0, null);
        assertEquals("【推しの子】", overview.getString("original"));
        assertEquals("2023-04-12", overview.getString("air_date"));
        assertEquals(11, overview.getInt("main_episodes"));
        assertTrue(overview.getStringArrayList("aliases").contains("Oshi no Ko"));
        assertEquals(10, overview.getIntArray("scores").length);
        String poster = overview.getString("poster", "");
        assertTrue(io.github.luckylca.bilienhance.data.media.CatalogCoverProxy.isCoverLoopbackUrl(poster));
        HttpURLConnection image = (HttpURLConnection) new URL(poster).openConnection();
        image.setConnectTimeout(8000);
        image.setReadTimeout(12000);
        try {
            assertEquals(200, image.getResponseCode());
            try (InputStream input = image.getInputStream()) {
                assertTrue(input.read() >= 0);
            }
        } finally {
            image.disconnect();
        }
        android.os.Bundle characters =
                CatalogProviderClient.animekoProfile(context, subject, "characters", 0, null);
        ArrayList<android.os.Bundle> cast = characters.getParcelableArrayList("rows");
        assertTrue(cast.stream().anyMatch(row -> row.getString("title", "").contains("星野爱")
                && row.getString("secondary", "").contains("高桥李依")));
        android.os.Bundle staff = CatalogProviderClient.animekoProfile(context, subject, "staff", 0, null);
        assertTrue(staff.getInt("total") > staff.getInt("next"));
        assertFalse(CatalogProviderClient.animekoProfile(context, subject, "staff",
                staff.getInt("next"), null).getParcelableArrayList("rows").isEmpty());
        for (String section : new String[]{"related-subjects", "relation-graph"}) {
            ArrayList<android.os.Bundle> related = CatalogProviderClient.animekoProfile(
                    context, subject, section, 0, null).getParcelableArrayList("rows");
            assertTrue(related.stream().anyMatch(row -> row.getLong("id") == 443428));
        }
    }

    @Test public void animekoSearchDetailEpisodesAndPaginationStayNamespaced()
            throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogModels.Page<CatalogModels.Subject> first = CatalogProviderClient.search(
                context, "animeko", KEYWORD, 0, null);
        assertFalse("Animeko returned no catalog results", first.items.isEmpty());

        // Select an explicit identity from the real response rather than assuming its position.
        CatalogModels.Subject selected = null;
        for (CatalogModels.Subject subject : first.items) {
            if ("400602".equals(subject.identity.remoteKey)) {
                selected = subject;
                break;
            }
        }
        assertNotNull("Expected Animeko subject 400602 was not in the response", selected);
        assertEquals("animeko", selected.identity.provider);
        assertEquals("subject", selected.identity.kind);

        CatalogModels.Subject detail = CatalogProviderClient.detail(
                context, selected.identity, null);
        assertEquals(selected.identity, detail.identity);
        CatalogModels.Page<CatalogModels.Episode> episodes = CatalogProviderClient.episodes(
                context, detail.identity, 0, null);
        assertFalse("Selected Animeko work returned no episodes", episodes.items.isEmpty());
        Set<String> episodeKeys = new HashSet<>();
        for (CatalogModels.Episode episode : episodes.items) {
            assertEquals("animeko", episode.identity.provider);
            assertEquals("episode", episode.identity.kind);
            assertEquals(detail.identity, episode.subjectIdentity);
            assertTrue("Duplicate Animeko episode identity", episodeKeys.add(episode.identity.key));
        }

        assertTrue("Animeko first page did not expose a next page", first.hasMore);
        CatalogModels.Page<CatalogModels.Subject> second = CatalogProviderClient.search(
                context, "animeko", KEYWORD, first.nextOffset(), null);
        assertEquals(20, second.offset);
        assertFalse("Animeko next page returned no results", second.items.isEmpty());
        Log.i(TAG, "animekoFlowSucceeded rows=" + first.items.size()
                + " selected=" + selected.identity.key + " episodes=" + episodes.items.size()
                + " uniqueEpisodeIds=" + episodeKeys.size()
                + " page2Rows=" + second.items.size());
    }

    @Test public void bangumiSearchReturnsResults() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try {
            CatalogModels.Page<CatalogModels.Subject> page = CatalogProviderClient.search(
                    context, "bangumi", KEYWORD, 0, null);
            Log.i(TAG, "searchSucceeded provider=bangumi rows=" + page.items.size()
                    + " totalKnown=" + page.totalKnown + " hasMore=" + page.hasMore);
            assertFalse("Bangumi returned no catalog results", page.items.isEmpty());
        } catch (IOException | JSONException error) {
            String message = error.getMessage();
            String types = safeTypeChain(error);
            boolean networkUnavailable = (message != null
                    && (message.contains("SocketTimeoutException")
                    || message.contains("SocketException")
                    || message.contains("ConnectException")
                    || message.contains("UnknownHostException")
                    || message.contains("NoRouteToHostException")))
                    || types.contains("SocketTimeoutException")
                    || types.contains(SocketException.class.getSimpleName())
                    || types.contains("ConnectException")
                    || types.contains("UnknownHostException")
                    || types.contains("NoRouteToHostException");
            if (!(error instanceof BangumiCatalogSource.CatalogHttpException)
                    && networkUnavailable) {
                Log.w(TAG, "searchBlocked provider=bangumi reason=network_unavailable");
                Assume.assumeTrue("Official Bangumi API is unreachable from this device", false);
            }
            Log.e(TAG, "searchFailed provider=bangumi types=" + safeTypeChain(error));
            throw error;
        }
    }

    @Test public void aniListReviewPagesStayBoundToAnimekoSubject() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogProviderClient.AniListReviewPage first;
        try {
            first = CatalogProviderClient.fetchAniListReviews(context, subject, 1, null);
        } catch (IOException error) {
            assumeNetworkReachable("AniList", error);
            throw error;
        }
        assertEquals(subject, first.catalogSubject);
        assertEquals(1, first.page);
        assertTrue("AniList review first page was empty", !first.reviews.isEmpty());
        assertTrue("Expected another public review page for this mapped work", first.hasMore);

        CatalogProviderClient.AniListReviewPage second;
        try {
            second = CatalogProviderClient.fetchAniListReviews(context, subject, 2, null);
        } catch (IOException error) {
            assumeNetworkReachable("AniList", error);
            throw error;
        }
        assertEquals(subject, second.catalogSubject);
        assertEquals(first.anilistMediaId, second.anilistMediaId);
        assertEquals(2, second.page);
        assertTrue("AniList review second page was empty", !second.reviews.isEmpty());
        Set<Integer> firstIds = new HashSet<>();
        for (CatalogProviderClient.AniListReview review : first.reviews)
            assertTrue("Duplicate review identity on first page", firstIds.add(review.id));
        for (CatalogProviderClient.AniListReview review : second.reviews)
            assertFalse("AniList page cursor returned a first-page row again",
                    firstIds.contains(review.id));
        Log.i(TAG, "aniListReviewPagingSucceeded firstRows=" + first.reviews.size()
                + " secondRows=" + second.reviews.size() + " subjectNamespace=animeko");
    }

    @Test public void kitsuMediaReactionPagesStayBoundToAnimekoSubject() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogProviderClient.PublicReviewPage first;
        try {
            first = CatalogProviderClient.fetchKitsuMediaReactions(context, subject, 1, null);
        } catch (IOException error) {
            assumeNetworkReachable("Kitsu", error);
            throw error;
        }
        assertEquals(subject, first.catalogSubject);
        assertEquals("kitsu", first.sourceProvider);
        assertTrue("Kitsu review identity left its provider namespace",
                first.sourceMediaIdentity.startsWith("kitsu:anime:"));
        assertEquals(1, first.page);
        assertTrue("Kitsu first media-reaction page was empty", !first.reviews.isEmpty());
        assertTrue("Kitsu media-reaction pagination unexpectedly ended on page 1",
                first.hasMore);

        CatalogProviderClient.PublicReviewPage second;
        try {
            second = CatalogProviderClient.fetchKitsuMediaReactions(context, subject, 2, null);
        } catch (IOException error) {
            assumeNetworkReachable("Kitsu", error);
            throw error;
        }
        assertEquals(subject, second.catalogSubject);
        assertEquals(first.sourceMediaIdentity, second.sourceMediaIdentity);
        assertEquals(2, second.page);
        Set<String> firstIds = new HashSet<>();
        for (CatalogProviderClient.PublicReview review : first.reviews) {
            assertTrue(review.id.startsWith("kitsu:media-reaction:"));
            assertTrue("Duplicate Kitsu media-reaction identity on first page",
                    firstIds.add(review.id));
        }
        for (CatalogProviderClient.PublicReview review : second.reviews)
            assertFalse("Kitsu page cursor returned a first-page row again",
                    firstIds.contains(review.id));
        Log.i(TAG, "kitsuMediaReactionPagingSucceeded firstRows=" + first.reviews.size()
                + " secondRows=" + second.reviews.size()
                + " subjectNamespace=animeko sourceIdentity=kitsu");
    }

    @Test public void publicReviewFallbackKeepsTheChosenProviderAcrossPages() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogProviderClient.PublicReviewPage first;
        try {
            first = CatalogProviderClient.fetchPublicReviews(context, subject, 1, "", null);
        } catch (IOException error) {
            assumeNetworkReachable("public review sources", error);
            throw error;
        }
        assertEquals(subject, first.catalogSubject);
        assertTrue("Unknown public review provider",
                "animeko".equals(first.sourceProvider)
                        || "anilist".equals(first.sourceProvider) || "kitsu".equals(first.sourceProvider));
        String reviewPrefix = "animeko".equals(first.sourceProvider) ? "animeko:review:"
                : "kitsu".equals(first.sourceProvider)
                ? "kitsu:media-reaction:" : "anilist:review:";
        for (CatalogProviderClient.PublicReview review : first.reviews)
            assertTrue("Public review identity lost its provider namespace",
                    review.id.startsWith(reviewPrefix));

        if (first.hasMore) {
            CatalogProviderClient.PublicReviewPage second;
            try {
                second = CatalogProviderClient.fetchPublicReviews(context, subject, 2,
                        first.sourceProvider, null);
            } catch (IOException error) {
                assumeNetworkReachable(first.sourceName, error);
                throw error;
            }
            assertEquals(first.sourceProvider, second.sourceProvider);
            assertEquals(first.sourceMediaIdentity, second.sourceMediaIdentity);
        }
        Log.i(TAG, "publicReviewProviderPagingSucceeded source=" + first.sourceProvider
                + " firstRows=" + first.reviews.size() + " hasMore=" + first.hasMore);
    }

    @Test public void animekoReviewsAndEpisodePagesPreserveTheUpstreamScope() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogProviderClient.PublicReviewPage reviews =
                CatalogProviderClient.fetchPublicReviews(context, subject, 1, "", null);
        assertEquals("animeko", reviews.sourceProvider);
        assertEquals(subject.key, reviews.sourceMediaIdentity);
        assertFalse(reviews.reviews.isEmpty());
        for (CatalogProviderClient.PublicReview review : reviews.reviews)
            assertTrue(review.id.startsWith("animeko:review:"));

        CatalogIdentity episode = CatalogIdentity.fromSource("animeko", "episode", "1227087");
        CatalogProviderClient.PublicReviewPage first =
                CatalogProviderClient.fetchAnimekoEpisodeComments(context, episode, "", null);
        assertEquals(episode.key, first.sourceMediaIdentity);
        assertTrue(first.hasMore);
        assertFalse(first.nextCursor.isEmpty());
        CatalogProviderClient.PublicReviewPage second =
                CatalogProviderClient.fetchAnimekoEpisodeComments(context, episode, first.nextCursor, null);
        assertEquals(episode.key, second.sourceMediaIdentity);
        assertFalse(second.reviews.isEmpty());
        Set<String> ids = new HashSet<>();
        for (CatalogProviderClient.PublicReview comment : first.reviews) {
            assertTrue(comment.id.startsWith("animeko:comment:"));
            assertTrue(ids.add(comment.id));
        }
        for (CatalogProviderClient.PublicReview comment : second.reviews)
            assertTrue(ids.add(comment.id));
        int replyRows = 0;
        for (CatalogProviderClient.PublicReview comment : first.reviews) {
            if (comment.replyCount == 0) continue;
            CatalogProviderClient.PublicReviewPage replies = CatalogProviderClient
                    .fetchAnimekoEpisodeComments(context, episode, "", comment.id, null);
            assertEquals(episode.key, replies.sourceMediaIdentity);
            assertFalse(replies.reviews.isEmpty());
            replyRows = replies.reviews.size();
            break;
        }
        assertTrue("Expected one root comment with replies in the first page", replyRows > 0);
        Log.i(TAG, "animekoCommentsRead reviews=" + reviews.reviews.size()
                + " episodeFirst=" + first.reviews.size() + " episodeNext=" + second.reviews.size()
                + " replyRows=" + replyRows + " bangumiUnavailable=" + first.bangumiUnavailable);
    }

    @Test public void kitsuReviewAvatarBytesComeFromCatalogLoopbackProxy() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogProviderClient.PublicReviewPage page;
        try {
            page = CatalogProviderClient.fetchKitsuMediaReactions(context, subject, 1, null);
        } catch (IOException error) {
            assumeNetworkReachable("Kitsu", error);
            throw error;
        }
        CatalogProviderClient.PublicReview review = null;
        for (CatalogProviderClient.PublicReview candidate : page.reviews) {
            if (!candidate.avatarUrl.isEmpty()) {
                review = candidate;
                break;
            }
        }
        Assume.assumeTrue("Kitsu returned no safe avatar on this page", review != null);
        assertTrue("Kitsu avatar escaped the opaque loopback route",
                AniListAvatarProxy.isLoopbackUrl(review.avatarUrl));
        try {
            RawProxyResponse response = readLocalProxy(new URL(review.avatarUrl), null,
                    128 * 1024);
            assertEquals("Kitsu avatar proxy did not return HTTP 200",
                    HttpURLConnection.HTTP_OK, response.status);
            String mime = response.headers.get("content-type");
            assertNotNull("Kitsu avatar proxy omitted its image media type", mime);
            assertTrue("Kitsu avatar proxy returned non-image content",
                    mime.toLowerCase(java.util.Locale.ROOT).startsWith("image/"));
            assertTrue("Kitsu avatar proxy returned an empty image", response.body.length > 0);
            Log.i(TAG, "kitsuAvatarProxySucceeded mime=" + mime.split(";", 2)[0]
                    + " bytes=" + response.body.length + " subjectNamespace=animeko");
        } catch (IOException error) {
            assumeNetworkReachable("Kitsu avatars", error);
            throw error;
        }
    }

    @Test public void aniListReviewAvatarBytesComeFromCatalogLoopbackProxy() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogProviderClient.AniListReviewPage page;
        try {
            page = CatalogProviderClient.fetchAniListReviews(context, subject, 1, null);
        } catch (IOException error) {
            assumeNetworkReachable("AniList", error);
            throw error;
        }
        CatalogProviderClient.AniListReview review = null;
        for (CatalogProviderClient.AniListReview candidate : page.reviews) {
            if (!candidate.avatarUrl.isEmpty()) {
                review = candidate;
                break;
            }
        }
        Assume.assumeTrue("AniList returned no safe avatar for this page", review != null);
        assertTrue("Avatar URL escaped the opaque loopback route",
                AniListAvatarProxy.isLoopbackUrl(review.avatarUrl));
        try {
            RawProxyResponse response = readLocalProxy(new URL(review.avatarUrl), null,
                    128 * 1024);
            int status = response.status;
            String mime = response.headers.get("content-type");
            assertEquals("Catalog avatar proxy did not return HTTP 200",
                    HttpURLConnection.HTTP_OK, status);
            assertNotNull("Catalog avatar proxy omitted its image media type", mime);
            assertTrue("Catalog avatar proxy returned non-image content",
                    mime.toLowerCase(java.util.Locale.ROOT).startsWith("image/"));
            byte[] bytes = response.body;
            assertTrue("Catalog avatar proxy returned an empty image", bytes.length > 0);
            Log.i(TAG, "aniListAvatarProxySucceeded mime=" + mime.split(";", 2)[0]
                    + " bytes=" + bytes.length + " subjectNamespace=animeko");
        } catch (IOException error) {
            assumeNetworkReachable("AniList avatars", error);
            throw error;
        }
    }

    private static void assumeNetworkReachable(String provider, IOException error) {
        String types = safeTypeChain(error);
        boolean networkUnavailable = types.contains("SocketTimeoutException")
                || types.contains("ConnectException") || types.contains("UnknownHostException")
                || types.contains("NoRouteToHostException")
                || types.contains("SSLHandshakeException") || types.contains("GaiException")
                || containsSafeNetworkReason(error.getMessage());
        String upstreamUnavailable = safeExternalUnavailableReason(error.getMessage());
        if (networkUnavailable || upstreamUnavailable != null) {
            String reason = networkUnavailable ? "network_unavailable" : upstreamUnavailable;
            Log.w(TAG, "reviewPageSkipped provider=" + provider
                    + " reason=" + reason + " types=" + types);
            Assume.assumeTrue(provider + " API is unreachable from this device", false);
        }
    }

    private static boolean containsSafeNetworkReason(String message) {
        return message != null && (message.contains("network_timeout")
                || message.contains("network_dns") || message.contains("network_connect")
                || message.contains("network_route") || message.contains("network_tls")
                || message.contains("network_socket"));
    }

    private static String safeExternalUnavailableReason(String message) {
        if (message == null) return null;
        for (String status : new String[]{"403", "429"})
            if (message.contains("http_" + status)) return "upstream_http_" + status;
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("http_(5[0-9]{2})").matcher(message);
        if (matcher.find()) return "upstream_http_" + matcher.group(1);
        return null;
    }

    @Test public void animekoEpisodeStreamsReturnAnonymousMediaBytes() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogModels.Subject subject = CatalogProviderClient.detail(context,
                CatalogIdentity.fromSource("animeko", "subject", "400602"), null);
        CatalogModels.Page<CatalogModels.Episode> page = CatalogProviderClient.episodes(
                context, subject.identity, 0, null);
        CatalogModels.Episode firstEpisode = null;
        for (CatalogModels.Episode episode : page.items) {
            if (episode.type == 0 && Math.abs(episode.sort - 1.0) < 0.0001) {
                firstEpisode = episode;
                break;
            }
        }
        assertNotNull("Animeko main episode 1 was not found", firstEpisode);

        java.util.List<CatalogProviderClient.ResolvedMedia> streams =
                CatalogProviderClient.resolveAnimekoMedia(context, subject.identity,
                        firstEpisode.identity, null);
        assertFalse("Animeko source returned no exact episode streams", streams.isEmpty());
        int usableStreams = 0;
        for (int index = 0; index < streams.size(); index++) {
            CatalogProviderClient.ResolvedMedia stream = streams.get(index);
            HttpURLConnection connection = null;
            int status = -1;
            int bytesRead = 0;
            long contentLength = -1;
            long totalLength = -1;
            String mime = "unknown";
            boolean contentRange = false;
            byte[] prefix = new byte[1024];
            try {
                URL url = new URL(stream.url);
                Assume.assumeTrue("Source returned a non-HTTPS media URL",
                        "https".equalsIgnoreCase(url.getProtocol()));
                connection = (HttpURLConnection) url.openConnection();
                connection.setConnectTimeout(10000);
                connection.setReadTimeout(10000);
                connection.setUseCaches(false);
                connection.setInstanceFollowRedirects(true);
                connection.setRequestProperty("Range", "bytes=0-1023");
                connection.setRequestProperty("Accept-Encoding", "identity");
                if (!stream.userAgent.isEmpty())
                    connection.setRequestProperty("User-Agent", stream.userAgent);
                if (!stream.referer.isEmpty())
                    connection.setRequestProperty("Referer", stream.referer);
                status = connection.getResponseCode();
                contentLength = connection.getContentLengthLong();
                String responseMime = connection.getContentType();
                if (responseMime != null) {
                    String normalized = responseMime.split(";", 2)[0].trim().toLowerCase();
                    mime = "video/mp4".equals(normalized)
                            || "application/octet-stream".equals(normalized)
                            || "application/vnd.apple.mpegurl".equals(normalized)
                            ? normalized : "other";
                }
                String range = connection.getHeaderField("Content-Range");
                contentRange = range != null && range.matches("(?i)bytes [0-9]+-[0-9]+/[0-9]+");
                if (contentRange) totalLength = contentRangeTotal(range);
                else if (status == 200) totalLength = contentLength;
                InputStream input = status >= 400 ? connection.getErrorStream()
                        : connection.getInputStream();
                if (input != null) {
                    byte[] buffer = new byte[256];
                    while (bytesRead < 1024) {
                        int read = input.read(buffer, 0, Math.min(buffer.length, 1024 - bytesRead));
                        if (read < 0) break;
                        int prefixBytes = Math.min(read, Math.max(0, prefix.length - bytesRead));
                        if (prefixBytes > 0)
                            System.arraycopy(buffer, 0, prefix, bytesRead, prefixBytes);
                        bytesRead += read;
                    }
                    input.close();
                }
            } catch (IOException error) {
                Log.w(TAG, "animekoStreamProbeFailed index=" + index + " error="
                        + error.getClass().getSimpleName());
            } finally {
                if (connection != null) connection.disconnect();
            }
            boolean mp4Signature = bytesRead >= 8 && prefix[4] == 'f' && prefix[5] == 't'
                    && prefix[6] == 'y' && prefix[7] == 'p';
            boolean hlsSignature = bytesRead >= 7 && prefix[0] == '#'
                    && prefix[1] == 'E' && prefix[2] == 'X' && prefix[3] == 'T'
                    && prefix[4] == 'M' && prefix[5] == '3' && prefix[6] == 'U';
            Log.i(TAG, "animekoStreamProbe index=" + index + " status=" + status
                    + " mime=" + mime + " contentLength=" + contentLength
                    + " contentRange=" + contentRange + " totalLength=" + totalLength
                    + " bytesRead=" + bytesRead
                    + " mp4Signature=" + mp4Signature + " hlsSignature=" + hlsSignature);
            if (mp4Signature && "animeko".equals(subject.identity.provider)) {
                if (totalLength > 16 * 1024 * 1024L)
                    probeAuthorizedMp4RandomAccess(stream, totalLength, index);
                probeAuthorizedMp4Proxy(context, subject.identity, firstEpisode.identity, stream,
                        index);
            }
            if (hlsSignature) {
                try {
                    String hlsSummary = probeHls(new URL(stream.url), stream.userAgent,
                            stream.referer, 0);
                    Log.i(TAG, "animekoHlsProbe index=" + index + " " + hlsSummary);
                    if ("animeko".equals(subject.identity.provider))
                        probeAuthorizedHlsProxy(context, subject.identity,
                                firstEpisode.identity, stream, index);
                } catch (IOException error) {
                    Log.w(TAG, "animekoHlsProbeFailed index=" + index + " error="
                            + error.getClass().getSimpleName());
                }
            }
            if ((status == 200 || status == 206) && bytesRead > 0
                    && ("video/mp4".equals(mime) || "application/octet-stream".equals(mime)
                    || mp4Signature || hlsSignature)) {
                usableStreams++;
            }
        }
        assertTrue("No Animeko candidate returned a valid anonymous video response",
                usableStreams > 0);
    }

    @Test public void animekoNativePlaybackResolutionReturnsPreferredOpaqueRoute() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogModels.Page<CatalogModels.Episode> page = CatalogProviderClient.episodes(
                context, subject, 0, null);
        CatalogModels.Episode episode = null;
        for (CatalogModels.Episode item : page.items) {
            if (item.type == 0 && Math.abs(item.sort - 1.0) < 0.0001) {
                episode = item;
                break;
            }
        }
        assertNotNull("Animeko main episode 1 was not found", episode);
        CatalogProviderClient.ResolvedPlayback playback =
                CatalogProviderClient.resolveAnimekoNativePlayback(context, subject,
                        episode.identity, -1, null);
        assertTrue(playback.durationMs > 0L);
        assertTrue(playback.sourceCount > 0);
        boolean selectedSourceIndexPresent = false;
        for (CatalogProviderClient.PlaybackVariant variant : playback.variants) {
            if (variant.sourceIndex == playback.sourceIndex) {
                selectedSourceIndexPresent = true;
                break;
            }
        }
        assertTrue("Selected source index was not present in this resolver response",
                selectedSourceIndexPresent);
        // Animeko source indexes are response-local IDs, not dense list positions. A resolver
        // response may contain (for example) two usable options whose original indexes are
        // sparse; membership in the returned options is the meaningful invariant.
        assertTrue("Animeko source variants were not exposed as safe native options",
                playback.variants.size() >= 2);
        if (playback.jsonApiStreamCount > 0) {
            assertEquals("Fast native playback should not wait for selector scans",
                    0, playback.webSelectorStreamCount);
            if (playback.jsonApiStreamCount < 4)
                assertTrue("Fast-path selector scan was not reported",
                        playback.selectorScanSkipped);
        }
        java.util.HashSet<String> formats = new java.util.HashSet<>();
        ArrayList<String> candidateFormats = new ArrayList<>();
        URL hlsUrl = null;
        CatalogProviderClient.PlaybackVariant mp4Variant = null;
        for (CatalogProviderClient.PlaybackVariant variant : playback.variants) {
            formats.add(variant.format);
            candidateFormats.add(variant.format);
            URL variantUrl = new URL(variant.playbackUrl);
            assertEquals("127.0.0.1", variantUrl.getHost());
            assertTrue(variantUrl.getPath().matches("/[0-9a-f]{32}/(?:media\\.mp4|index\\.m3u8)"));
            assertFalse(variant.displayLabel.trim().isEmpty());
            if ("m3u8".equals(variant.format)) hlsUrl = variantUrl;
            if ("mp4".equals(variant.format)) mp4Variant = variant;
        }
        assertTrue("Expected both authorized MP4 and HLS variants", formats.contains("mp4")
                && formats.contains("m3u8"));
        int preferredVariantIndex = AnimekoMediaFormatPreference.preferredVariantIndex(
                candidateFormats);
        assertTrue("No preferred native format matched the returned variants",
                preferredVariantIndex >= 0);
        assertEquals("Default resolver did not choose its preferred native format",
                candidateFormats.get(preferredVariantIndex), playback.format);
        assertNotNull("Authorized MP4 alternate was not exposed", mp4Variant);
        assertTrue("MP4 alternate did not preserve its Content-Range total",
                mp4Variant.bytes > 0L);
        // Source selectors can rotate their candidate list between independent resolves, so
        // sourceIndex is only meaningful within this response. The native player switches
        // among the opaque routes returned together here; verify that route directly instead
        // of re-resolving a stale numeric index against a new, volatile provider snapshot.
        RawProxyResponse mp4Response = readLocalProxy(new URL(mp4Variant.playbackUrl),
                "bytes=0-4095", 8192);
        assertTrue("Authorized MP4 route returned an unsuccessful range response",
                mp4Response.status == HttpURLConnection.HTTP_PARTIAL
                        || mp4Response.status == HttpURLConnection.HTTP_OK);
        assertTrue("Authorized MP4 route returned no media bytes", mp4Response.body.length > 0);
        assertTrue("MP4 alternate did not preserve its Content-Range total",
                mp4Variant.bytes > 0L);
        URL selectedUrl = new URL(playback.playbackUrl);
        assertEquals("127.0.0.1", selectedUrl.getHost());
        String selectedPathSuffix = "mp4".equals(playback.format)
                ? "/media.mp4" : "/index.m3u8";
        assertTrue(selectedUrl.getPath().matches(
                "/[0-9a-f]{32}/(?:media\\.mp4|index\\.m3u8)"));
        assertTrue("Selected route path did not match its format",
                selectedUrl.getPath().endsWith(selectedPathSuffix));
        assertNotNull("Authorized HLS alternate was not exposed", hlsUrl);
        URL localUrl = hlsUrl;

        int status = -1;
        int bytesRead = 0;
        byte[] prefix = new byte[4096];
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(localUrl.getHost(), localUrl.getPort()), 5000);
            socket.setSoTimeout(15000);
            BufferedOutputStream output = new BufferedOutputStream(socket.getOutputStream());
            BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
            String request = "GET " + localUrl.getFile() + " HTTP/1.1\r\nHost: 127.0.0.1:"
                    + localUrl.getPort() + "\r\nAccept-Encoding: identity\r\n"
                    + "Connection: close\r\n\r\n";
            output.write(request.getBytes(StandardCharsets.US_ASCII));
            output.flush();
            String statusLine = readAsciiLine(input);
            if (statusLine != null) {
                String[] fields = statusLine.split(" ", 3);
                if (fields.length >= 2) status = Integer.parseInt(fields[1]);
            }
            while (true) {
                String line = readAsciiLine(input);
                if (line == null || line.isEmpty()) break;
            }
            while (bytesRead < prefix.length) {
                int read = input.read(prefix, bytesRead, prefix.length - bytesRead);
                if (read < 0) break;
                bytesRead += read;
            }
        }
        assertTrue("Opaque local route returned no media bytes", bytesRead > 0);
        assertEquals("Animeko HLS proxy did not return a playlist",
                HttpURLConnection.HTTP_OK, status);
        String playlistPrefix = new String(prefix, 0, bytesRead, StandardCharsets.UTF_8);
        assertTrue("Animeko HLS proxy returned no playlist signature",
                playlistPrefix.startsWith("#EXTM3U"));
        assertTrue("Animeko HLS proxy did not rewrite media URIs to loopback",
                playlistPrefix.contains("127.0.0.1") && playlistPrefix.contains("/r/"));
        Log.i(TAG, "animekoNativePlaybackMetadataReady format=" + playback.format
                + " durationMs=" + playback.durationMs + " sourceIndex="
                + playback.sourceIndex + " sourceCount=" + playback.sourceCount
                + " jsonApiStreamCount=" + playback.jsonApiStreamCount
                + " webSelectorStreamCount=" + playback.webSelectorStreamCount
                + " selectorScanSkipped=" + playback.selectorScanSkipped
                + " videoCodec=" + playback.videoCodec
                + " proxyStatus=" + status + " playlistBytesRead=" + bytesRead);
    }

    @Test public void animekoPlaybackAndDanmakuResolveTheSameExactEpisode()
            throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogModels.Page<CatalogModels.Episode> page = CatalogProviderClient.episodes(
                context, subject, 0, null);
        CatalogModels.Episode mainEpisode = null;
        for (CatalogModels.Episode item : page.items) {
            if (item.type == 0 && Math.abs(item.sort - 1.0) < 0.0001) {
                mainEpisode = item;
                break;
            }
        }
        assertNotNull("Animeko main episode 1 was not found", mainEpisode);
        assertEquals("Animeko episode must retain its selected subject identity",
                subject, mainEpisode.subjectIdentity);

        CatalogProviderClient.ResolvedPlayback playback =
                CatalogProviderClient.resolveAnimekoNativePlayback(context, subject,
                        mainEpisode.identity, -1, null);
        assertTrue("Playback resolution returned no opaque route",
                playback.playbackUrl.startsWith("http://127.0.0.1:"));
        assertTrue("Playback duration was missing", playback.durationMs > 0L);
        String expectedFormat = null;
        for (String preferredFormat : AnimekoMediaFormatPreference.defaultOrder()) {
            for (CatalogProviderClient.PlaybackVariant variant : playback.variants) {
                if (preferredFormat.equals(variant.format)) {
                    expectedFormat = preferredFormat;
                    break;
                }
            }
            if (expectedFormat != null) break;
        }
        assertNotNull("No supported native media variant was returned", expectedFormat);
        assertEquals("Provider default did not honor the current Animeko format preference",
                expectedFormat, playback.format);

        List<ThirdPartyDanmaku> danmaku = CatalogProviderClient.fetchAnimekoDanmaku(
                context, mainEpisode.identity, null);
        assertFalse("Exact Animeko episode returned no real danmaku", danmaku.isEmpty());
        long previousTimeMs = -1L;
        for (ThirdPartyDanmaku item : danmaku) {
            assertNotNull("Danmaku row was null", item);
            assertFalse("Danmaku text was empty", item.text.trim().isEmpty());
            assertTrue("Danmaku time was negative", item.playTimeMillis >= 0L);
            assertTrue("Animeko danmaku rows were not time-ordered",
                    item.playTimeMillis >= previousTimeMs);
            previousTimeMs = item.playTimeMillis;
        }
        Log.i(TAG, "animekoPlaybackDanmakuIdentityChainReady sourceCount="
                + playback.sourceCount + " format=" + playback.format
                + " danmakuCount=" + danmaku.size());
    }

    @Test public void animekoDanmakuWindowKeepsSnapshotAndReportsLimits() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogModels.Page<CatalogModels.Episode> episodes = CatalogProviderClient.episodes(
                context, subject, 0, null);
        CatalogModels.Episode first = null;
        for (CatalogModels.Episode episode : episodes.items)
            if (episode.type == 0 && Math.abs(episode.sort - 1) < .0001) { first = episode; break; }
        assertNotNull(first);
        CatalogProviderClient.DanmakuWindowPage page = CatalogProviderClient.fetchDanmakuWindowPage(
                context, first.identity, 0, -1, "", 0, null);
        assertFalse("Known episode returned no danmaku", page.items.isEmpty());
        CatalogProviderClient.DanmakuWindowPage repeat = CatalogProviderClient.fetchDanmakuWindowPage(
                context, first.identity, 0, -1, page.snapshotToken, 0, null);
        assertEquals(page.totalItems, repeat.totalItems);
        assertEquals(page.items.size(), repeat.items.size());
        for (int i = 0; i < page.items.size(); i++)
            assertEquals(page.items.get(i).sourceId, repeat.items.get(i).sourceId);
        int count = page.items.size();
        int next = page.nextOffset;
        while (next >= 0) {
            page = CatalogProviderClient.fetchDanmakuWindowPage(context, first.identity,
                    0, -1, repeat.snapshotToken, next, null);
            count += page.items.size();
            next = page.nextOffset;
        }
        assertEquals(repeat.totalItems, count);
        try {
            CatalogProviderClient.fetchDanmakuWindowPage(context, first.identity, 0, -1,
                    "00000000000000000000000000000000", 0, null);
            org.junit.Assert.fail("unknown snapshot must not silently restart");
        } catch (IOException expected) { }
        Log.i(TAG, "danmakuWindow total=" + count + " filtered=" + repeat.filteredCount
                + " mayBeTruncated=" + repeat.mayBeTruncated);
    }

    @Test public void authorizedAnimekoSelectorSourceReturnsNativeProxyBytes() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogModels.Page<CatalogModels.Episode> page = CatalogProviderClient.episodes(
                context, subject, 0, null);
        CatalogModels.Episode episode = null;
        for (CatalogModels.Episode item : page.items) {
            if (item.type == 0 && Math.abs(item.sort - 1.0) < 0.0001) {
                episode = item;
                break;
            }
        }
        assertNotNull("Animeko main episode 1 was not found", episode);

        CatalogProviderClient.ResolvedPlayback playback;
        try {
            playback = CatalogProviderClient.resolveAnimekoNativePlayback(context, subject,
                    episode.identity,
                    CatalogProviderClient.MEDIA_INDEX_FIRST_WEB_SELECTOR, null);
        } catch (IOException unavailable) {
            if (unavailable.getMessage() != null
                    && unavailable.getMessage().contains("no_range_capable_selector")) {
                Log.i(TAG, "authorizedSelectorRangeProbeSkipped reason=no_seekable_selector");
                Assume.assumeTrue("No current CSS1 selector stream supports native MP4 ranges",
                        false);
            }
            throw unavailable;
        }
        Assume.assumeTrue("No exact CSS1 selector stream was available in this source pass",
                playback.webSelectorStreamCount > 0);
        assertEquals("Source kind counts did not match the native variants",
                playback.sourceCount,
                playback.jsonApiStreamCount + playback.webSelectorStreamCount);
        CatalogProviderClient.PlaybackVariant selected = null;
        for (CatalogProviderClient.PlaybackVariant variant : playback.variants) {
            if (variant.sourceIndex == playback.sourceIndex) {
                selected = variant;
                break;
            }
        }
        assertNotNull("Selected web-selector variant was not returned", selected);
        assertEquals("Source-kind request fell back to the JSON API variant",
                "web-selector", selected.sourceKind);
        assertNotNull("No loopback variant for the resolved CSS1 source was returned", selected);
        assertTrue("Selected source did not preserve exact episode duration",
                selected.durationMs > 0L);
        URL playbackUrl = new URL(selected.playbackUrl);
        assertEquals("Native media route escaped the catalog loopback proxy",
                "127.0.0.1", playbackUrl.getHost());
        RawProxyResponse proxy = readLocalProxy(playbackUrl, "bytes=0-4095", 512 * 1024);
        assertTrue("Native proxy returned an unsuccessful range response",
                proxy.status == HttpURLConnection.HTTP_PARTIAL
                        || proxy.status == HttpURLConnection.HTTP_OK);
        assertTrue("Native proxy returned no third-party media bytes", proxy.body.length > 0);
        if ("m3u8".equals(selected.format)) {
            String manifest = new String(proxy.body, StandardCharsets.UTF_8).trim();
            assertTrue("Native proxy did not return an HLS manifest",
                    manifest.startsWith("#EXTM3U"));
            String segmentPath = firstMediaUri(manifest);
            assertNotNull("Selector HLS manifest had no media segment", segmentPath);
            URL segmentUrl = new URL(playbackUrl, segmentPath);
            assertEquals("Selector HLS media escaped the catalog loopback proxy",
                    "127.0.0.1", segmentUrl.getHost());
            assertTrue("Selector HLS media did not use an opaque proxy route",
                    segmentUrl.getPath().matches("/[0-9a-f]{32}/r/[0-9]+(?:\\.[a-zA-Z0-9]{1,8})?"));
            RawProxyResponse segment = readLocalProxy(segmentUrl, "bytes=0-1023", 4096);
            assertEquals("Selector HLS segment did not support a byte range",
                    HttpURLConnection.HTTP_PARTIAL, segment.status);
            assertTrue("Selector HLS segment range returned no bytes", segment.body.length > 0);
            Log.i(TAG, "authorizedSelectorRandomAccessSucceeded format=m3u8 segmentBytes="
                    + segment.body.length + " status=" + segment.status);
        } else if ("mp4".equals(selected.format)) {
            assertTrue("Selector MP4 did not expose a usable total length", selected.bytes > 4096L);
            long rangeStart = selected.bytes / 2L;
            long rangeEnd = Math.min(selected.bytes - 1L, rangeStart + 1023L);
            RawProxyResponse randomAccess = readLocalProxy(playbackUrl,
                    "bytes=" + rangeStart + "-" + rangeEnd, 4096);
            assertEquals("Selector MP4 mid-file seek did not return HTTP 206",
                    HttpURLConnection.HTTP_PARTIAL, randomAccess.status);
            assertEquals("Selector MP4 proxy returned the wrong Content-Range",
                    "bytes " + rangeStart + "-" + rangeEnd + "/" + selected.bytes,
                    randomAccess.headers.get("content-range"));
            assertEquals("Selector MP4 mid-file range was incomplete",
                    (int) (rangeEnd - rangeStart + 1L), randomAccess.body.length);
            Log.i(TAG, "authorizedSelectorRandomAccessSucceeded format=mp4 rangeBytes="
                    + randomAccess.body.length + " status=" + randomAccess.status);
        }
        Log.i(TAG, "authorizedSelectorNativeProxySucceeded sourceIndex="
                + selected.sourceIndex + " sourceCount=" + playback.sourceCount
                + " webSelectorCount=" + playback.webSelectorStreamCount
                + " format=" + selected.format + " bytes=" + proxy.body.length);
    }

    @Test public void animekoHlsLaterSegmentsRemainReachableThroughAuthorizedProxy()
            throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogModels.Page<CatalogModels.Episode> page = CatalogProviderClient.episodes(
                context, subject, 0, null);
        CatalogModels.Episode episode = null;
        for (CatalogModels.Episode item : page.items) {
            if (item.type == 0 && Math.abs(item.sort - 1.0) < 0.0001) {
                episode = item;
                break;
            }
        }
        assertNotNull("Animeko main episode 1 was not found", episode);
        CatalogProviderClient.ResolvedPlayback playback =
                CatalogProviderClient.resolveAnimekoNativePlayback(context, subject,
                        episode.identity, -1, null);
        CatalogProviderClient.PlaybackVariant hls = null;
        for (CatalogProviderClient.PlaybackVariant variant : playback.variants)
            if ("m3u8".equals(variant.format)) hls = variant;
        assertNotNull("Authorized Animeko HLS variant was not exposed", hls);

        URL playlistUrl = new URL(hls.playbackUrl);
        RawProxyResponse playlistResponse = readLocalProxy(playlistUrl, null, 256 * 1024);
        assertEquals("Authorized HLS playlist was not rewritten by the loopback proxy",
                HttpURLConnection.HTTP_OK, playlistResponse.status);
        String playlist = new String(playlistResponse.body, StandardCharsets.UTF_8);
        assertTrue("Authorized HLS playlist signature is missing",
                playlist.startsWith("#EXTM3U"));
        ArrayList<URL> mediaSegments = new ArrayList<>();
        double durationSeconds = 0d;
        for (String raw : playlist.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.startsWith("#EXTINF:")) {
                int comma = line.indexOf(',');
                String value = line.substring("#EXTINF:".length(),
                        comma < 0 ? line.length() : comma);
                try { durationSeconds += Double.parseDouble(value); }
                catch (NumberFormatException ignored) { }
            } else if (!line.isEmpty() && !line.startsWith("#")) {
                URL localSegment = new URL(playlistUrl, line);
                assertEquals("HLS media URL escaped the loopback proxy", "127.0.0.1",
                        localSegment.getHost());
                assertTrue("HLS media URL did not use an opaque proxy asset path",
                        localSegment.getPath().matches("/[0-9a-f]{32}/r/[0-9]+(?:\\.[a-zA-Z0-9]{1,8})?"));
                mediaSegments.add(localSegment);
            }
        }
        assertTrue("HLS playlist did not expose a meaningful media segment list",
                mediaSegments.size() >= 100);
        assertTrue("HLS playlist duration was unexpectedly short", durationSeconds > 300d);

        int[] indexes = {0, mediaSegments.size() / 2, mediaSegments.size() - 1};
        for (int index : indexes) {
            RawProxyResponse segment = readLocalProxy(mediaSegments.get(index),
                    "bytes=0-65535", 128 * 1024);
            Log.i(TAG, "animekoHlsSegmentProbe index=" + index + " of="
                    + mediaSegments.size() + " status=" + segment.status
                    + " bytes=" + segment.body.length);
            assertEquals("Authorized HLS segment range failed at index " + index,
                    HttpURLConnection.HTTP_PARTIAL, segment.status);
            assertTrue("Authorized HLS segment returned no bytes at index " + index,
                    segment.body.length > 0);
        }
        Log.i(TAG, "animekoHlsPlaylistShape segments=" + mediaSegments.size()
                + " durationBucket=" + (durationSeconds < 1800d ? "5m_30m" : "ge_30m")
                + " endList=" + playlist.contains("#EXT-X-ENDLIST"));
    }

    /** Test sparse and final-byte ranges without logging media bytes or the source URL. */
    private static void probeAuthorizedMp4RandomAccess(
            CatalogProviderClient.ResolvedMedia stream, long totalLength, int sourceIndex) {
        long[] offsets = {totalLength / 4L, (totalLength / 4L) * 3L,
                Math.max(0L, totalLength - 1024L)};
        String[] labels = {"quarter", "threeQuarter", "tail"};
        for (int index = 0; index < offsets.length; index++) {
            long start = offsets[index];
            long end = Math.min(totalLength - 1L, start + 1023L);
            HttpURLConnection connection = null;
            int status = -1;
            long bytesRead = 0L;
            boolean exactRange = false;
            try {
                connection = (HttpURLConnection) new URL(stream.url).openConnection();
                connection.setConnectTimeout(10000);
                connection.setReadTimeout(10000);
                connection.setUseCaches(false);
                connection.setInstanceFollowRedirects(true);
                connection.setRequestProperty("Range", "bytes=" + start + "-" + end);
                connection.setRequestProperty("Accept-Encoding", "identity");
                if (!stream.userAgent.isEmpty())
                    connection.setRequestProperty("User-Agent", stream.userAgent);
                if (!stream.referer.isEmpty())
                    connection.setRequestProperty("Referer", stream.referer);
                status = connection.getResponseCode();
                String range = connection.getHeaderField("Content-Range");
                exactRange = range != null && range.matches("(?i)bytes " + start + "-[0-9]+/"
                        + totalLength);
                InputStream input = status >= 400 ? connection.getErrorStream()
                        : connection.getInputStream();
                if (input != null) {
                    byte[] buffer = new byte[1024];
                    int read;
                    while (bytesRead < buffer.length
                            && (read = input.read(buffer, 0,
                            (int) Math.min(buffer.length - bytesRead, end - start + 1L))) > 0)
                        bytesRead += read;
                    input.close();
                }
            } catch (IOException error) {
                Log.w(TAG, "animekoMp4RandomAccessProbe sourceIndex=" + sourceIndex
                        + " offset=" + labels[index] + " error="
                        + error.getClass().getSimpleName());
                continue;
            } finally {
                if (connection != null) connection.disconnect();
            }
            Log.i(TAG, "animekoMp4RandomAccessProbe sourceIndex=" + sourceIndex
                    + " offset=" + labels[index] + " status=" + status
                    + " bytesRead=" + bytesRead + " exactRange=" + exactRange
                    + " rangeSupported=" + (status == 206 && exactRange));
            if ("tail".equals(labels[index]))
                assertTrue("Animeko MP4 did not serve the final random-access range",
                        status == 206 && exactRange && bytesRead >= 512L);
        }
    }

    private static long contentRangeTotal(String value) {
        if (value == null) return -1L;
        int slash = value.lastIndexOf('/');
        if (slash < 0 || slash + 1 >= value.length()) return -1L;
        try {
            return Long.parseLong(value.substring(slash + 1).trim());
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private static String firstMediaUri(String manifest) {
        if (manifest == null) return null;
        for (String raw : manifest.split("\\r?\\n")) {
            String line = raw.trim();
            if (!line.isEmpty() && !line.startsWith("#")) return line;
        }
        return null;
    }

    private static void probeAuthorizedMp4Proxy(Context context, CatalogIdentity subject,
            CatalogIdentity episode, CatalogProviderClient.ResolvedMedia stream, int sourceIndex)
            throws Exception {
        String proxyUrl = CatalogProviderClient.createAnimekoMediaProxy(context, subject,
                episode, stream, "mp4", null);
        assertTrue("Catalog provider returned a non-loopback playback route",
                proxyUrl.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/media\\.mp4"));
        int status = -1;
        int bytesRead = 0;
        boolean contentRange = false;
        boolean mp4Signature = false;
        byte[] prefix = new byte[64 * 1024];
        URL local = new URL(proxyUrl);
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(local.getHost(), local.getPort()), 5000);
            socket.setSoTimeout(15000);
            BufferedOutputStream output = new BufferedOutputStream(socket.getOutputStream());
            BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
            String path = local.getFile();
            String request = "GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + local.getPort()
                    + "\r\nRange: bytes=0-65535\r\nAccept-Encoding: identity\r\n"
                    + "Connection: close\r\n\r\n";
            output.write(request.getBytes(StandardCharsets.US_ASCII));
            output.flush();
            String statusLine = readAsciiLine(input);
            if (statusLine != null) {
                String[] parts = statusLine.split(" ", 3);
                if (parts.length >= 2) status = Integer.parseInt(parts[1]);
            }
            while (true) {
                String line = readAsciiLine(input);
                if (line == null || line.isEmpty()) break;
                int colon = line.indexOf(':');
                if (colon > 0 && "content-range".equalsIgnoreCase(
                        line.substring(0, colon).trim())) {
                    String range = line.substring(colon + 1).trim();
                    contentRange = range.matches("(?i)bytes 0-[0-9]+/[0-9]+");
                }
            }
            while (bytesRead < prefix.length) {
                int read = input.read(prefix, bytesRead, prefix.length - bytesRead);
                if (read < 0) break;
                bytesRead += read;
            }
            mp4Signature = bytesRead >= 8 && prefix[4] == 'f' && prefix[5] == 't'
                    && prefix[6] == 'y' && prefix[7] == 'p';
        }
        Log.i(TAG, "animekoLocalProxyProbe sourceIndex=" + sourceIndex + " status=" + status
                + " bytesRead=" + bytesRead + " contentRange=" + contentRange
                + " mp4Signature=" + mp4Signature);
        assertEquals("Loopback proxy did not preserve upstream Range status", 206, status);
        assertTrue("Loopback proxy did not preserve Content-Range", contentRange);
        assertTrue("Loopback proxy did not return MP4 bytes", bytesRead >= 8 && mp4Signature);
    }

    private static void probeAuthorizedHlsProxy(Context context, CatalogIdentity subject,
            CatalogIdentity episode, CatalogProviderClient.ResolvedMedia stream, int sourceIndex)
            throws Exception {
        String proxyUrl = CatalogProviderClient.createAnimekoMediaProxy(context, subject,
                episode, stream, "m3u8", null);
        assertTrue("Catalog provider returned a non-loopback HLS route",
                proxyUrl.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/index\\.m3u8"));
        URL current = new URL(proxyUrl);
        boolean rewritten = false;
        RawProxyResponse response = null;
        for (int depth = 0; depth < 4; depth++) {
            response = readLocalProxy(current, "bytes=0-1023");
            if (response.body.length >= 7 && response.body[0] == '#'
                    && response.body[1] == 'E' && response.body[2] == 'X'
                    && response.body[3] == 'T' && response.body[4] == 'M'
                    && response.body[5] == '3' && response.body[6] == 'U') {
                String playlist = new String(response.body, StandardCharsets.UTF_8);
                String reference = firstPlaylistReference(playlist);
                assertNotNull("Proxied HLS playlist has no media URI", reference);
                assertTrue("HLS child URI was not rewritten to a loopback route",
                        reference.contains("127.0.0.1") && reference.contains("/r/"));
                rewritten = true;
                current = new URL(current, reference);
                continue;
            }
            break;
        }
        assertNotNull("HLS proxy returned no response", response);
        boolean tsSync = response.body.length >= 377 && (response.body[0] & 0xff) == 0x47
                && (response.body[188] & 0xff) == 0x47
                && (response.body[376] & 0xff) == 0x47;
        String firstBox = response.body.length >= 8
                ? new String(response.body, 4, 4, StandardCharsets.US_ASCII) : "";
        boolean mp4Fragment = "styp".equals(firstBox) || "moof".equals(firstBox)
                || "ftyp".equals(firstBox) || "mdat".equals(firstBox);
        Log.i(TAG, "animekoHlsProxyProbe sourceIndex=" + sourceIndex
                + " status=" + response.status + " bytes=" + response.body.length
                + " rewritten=" + rewritten + " tsSync=" + tsSync
                + " mp4Fragment=" + mp4Fragment);
        assertTrue("HLS proxy did not rewrite a local segment route", rewritten);
        assertEquals("HLS proxy did not preserve a readable segment response", 206,
                response.status);
        assertTrue("HLS proxy returned no valid MPEG-TS or fMP4 segment",
                tsSync || mp4Fragment);
        try {
            probeCompleteHlsOpenRange(current, sourceIndex);
        } catch (IOException error) {
            Log.w(TAG, "animekoHlsOpenRangeProbeFailed sourceIndex=" + sourceIndex
                    + " errorTypes=" + safeTypeChain(error));
            throw new AssertionError("HLS open-ended segment request failed", error);
        }
    }

    /** Ensure an open-ended HLS segment range is not silently truncated at the proxy cap. */
    private static void probeCompleteHlsOpenRange(URL segment, int sourceIndex)
            throws IOException {
        RawProxyResponse response = readLocalProxy(segment, "bytes=0-", 64 * 1024 * 1024);
        long expectedBytes = -1L;
        long totalBytes = -1L;
        String contentRange = response.headers.get("content-range");
        if (contentRange != null && contentRange.matches("(?i)bytes 0-[0-9]+/[0-9]+")) {
            int dash = contentRange.indexOf('-');
            int slash = contentRange.lastIndexOf('/');
            expectedBytes = Long.parseLong(contentRange.substring(dash + 1, slash)) + 1L;
            totalBytes = Long.parseLong(contentRange.substring(slash + 1));
        }
        long contentLength = -1L;
        try { contentLength = Long.parseLong(response.headers.getOrDefault("content-length", "-1")); }
        catch (NumberFormatException ignored) { }
        long bytesRead = response.body.length;
        assertEquals("HLS segment open range did not return 206", 206, response.status);
        assertTrue("HLS segment open range omitted a complete Content-Range",
                expectedBytes > 0L && expectedBytes == totalBytes);
        boolean complete = bytesRead == expectedBytes
                && (contentLength < 0L || contentLength == expectedBytes);
        Log.i(TAG, "animekoHlsOpenRangeProbe sourceIndex=" + sourceIndex
                + " status=" + response.status + " expectedBytes=" + expectedBytes
                + " bytesRead=" + bytesRead + " complete=" + complete);
        assertTrue("HLS open-ended segment response was truncated", complete);
    }

    private static String firstPlaylistReference(String playlist) {
        for (String raw : playlist.split("\\r?\\n")) {
            String line = raw.trim();
            if (!line.isEmpty() && !line.startsWith("#")) return line;
        }
        return null;
    }

    private static RawProxyResponse readLocalProxy(URL url, String range) throws IOException {
        return readLocalProxy(url, range, 1024 * 1024);
    }

    private static RawProxyResponse readLocalProxy(URL url, String range, int maxBodyBytes)
            throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(url.getHost(), url.getPort()), 5000);
            socket.setSoTimeout(30000);
            BufferedOutputStream output = new BufferedOutputStream(socket.getOutputStream());
            BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
            StringBuilder request = new StringBuilder("GET ").append(url.getFile())
                    .append(" HTTP/1.1\r\nHost: 127.0.0.1:").append(url.getPort())
                    .append("\r\nAccept-Encoding: identity\r\n");
            if (range != null) request.append("Range: ").append(range).append("\r\n");
            request.append("Connection: close\r\n\r\n");
            output.write(request.toString().getBytes(StandardCharsets.US_ASCII));
            output.flush();
            String statusLine = readAsciiLine(input);
            if (statusLine == null) throw new IOException("loopback response missing status");
            String[] statusParts = statusLine.split(" ", 3);
            if (statusParts.length < 2) throw new IOException("invalid loopback status line");
            int status = Integer.parseInt(statusParts[1]);
            Map<String, String> headers = new HashMap<>();
            while (true) {
                String line = readAsciiLine(input);
                if (line == null || line.isEmpty()) break;
                int colon = line.indexOf(':');
                if (colon > 0) headers.put(line.substring(0, colon).trim().toLowerCase(),
                        line.substring(colon + 1).trim());
            }
            int contentLength = -1;
            try { contentLength = Integer.parseInt(headers.getOrDefault("content-length", "-1")); }
            catch (NumberFormatException ignored) { }
            if (contentLength > maxBodyBytes)
                throw new IOException("loopback response exceeds probe limit");
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((contentLength < 0 || body.size() < contentLength)
                    && (read = input.read(buffer, 0, contentLength < 0
                    ? buffer.length : Math.min(buffer.length, contentLength - body.size()))) >= 0) {
                if (body.size() + read > maxBodyBytes)
                    throw new IOException("loopback response exceeds probe limit");
                body.write(buffer, 0, read);
            }
            return new RawProxyResponse(status, headers, body.toByteArray());
        }
    }

    private static final class RawProxyResponse {
        final int status;
        final Map<String, String> headers;
        final byte[] body;

        RawProxyResponse(int status, Map<String, String> headers, byte[] body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }
    }

    private static String readAsciiLine(InputStream input) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int previous = -1;
        while (line.size() < 8192) {
            int current = input.read();
            if (current < 0) return line.size() == 0 ? null
                    : new String(line.toByteArray(), StandardCharsets.US_ASCII);
            if (previous == '\r' && current == '\n') {
                byte[] bytes = line.toByteArray();
                int size = bytes.length > 0 && bytes[bytes.length - 1] == '\r'
                        ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, size, StandardCharsets.US_ASCII);
            }
            line.write(current);
            previous = current;
        }
        throw new IOException("loopback proxy response header exceeded limit");
    }

    private static String probeHls(URL url, String userAgent, String referer, int depth)
            throws IOException {
        RangeResponse manifest = readRange(url, userAgent, referer);
        String text = new String(manifest.body, StandardCharsets.UTF_8);
        if (!text.startsWith("#EXTM3U"))
            return "manifestStatus=" + manifest.status + " manifest=false";

        boolean master = text.contains("#EXT-X-STREAM-INF");
        boolean initMap = text.contains("#EXT-X-MAP:");
        String keyMethod = "NONE";
        for (String line : text.split("\\r?\\n")) {
            if (!line.startsWith("#EXT-X-KEY:")) continue;
            int start = line.indexOf("METHOD=");
            if (start >= 0) {
                start += "METHOD=".length();
                int end = line.indexOf(',', start);
                String candidate = (end < 0 ? line.substring(start) : line.substring(start, end))
                        .trim().toUpperCase(java.util.Locale.ROOT);
                keyMethod = "NONE".equals(candidate) || "AES-128".equals(candidate)
                        || "SAMPLE-AES".equals(candidate) || "SAMPLE-AES-CTR".equals(candidate)
                        ? candidate : "OTHER";
            }
        }
        String firstAsset = null;
        for (String rawLine : text.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (!line.isEmpty() && !line.startsWith("#")) {
                firstAsset = line;
                break;
            }
        }
        if (firstAsset == null)
            return "manifestStatus=" + manifest.status + " master=" + master
                    + " keyMethod=" + keyMethod + " initMap=" + initMap + " asset=none";

        URL child = new URL(url, firstAsset);
        if (depth < 2 && (master || child.getPath().toLowerCase(
                java.util.Locale.ROOT).endsWith(".m3u8"))) {
            return "master=" + master + " keyMethod=" + keyMethod + " initMap=" + initMap
                    + " child{" + probeHls(child, userAgent, referer, depth + 1) + "}";
        }

        RangeResponse segment = readRange(child, userAgent, referer);
        boolean tsSync = segment.body.length >= 377 && (segment.body[0] & 0xff) == 0x47
                && (segment.body[188] & 0xff) == 0x47
                && (segment.body[376] & 0xff) == 0x47;
        String firstBox = segment.body.length >= 8
                ? new String(segment.body, 4, 4, StandardCharsets.US_ASCII) : "";
        boolean mp4Fragment = "styp".equals(firstBox) || "moof".equals(firstBox)
                || "ftyp".equals(firstBox) || "mdat".equals(firstBox);
        return "manifestStatus=" + manifest.status + " master=" + master
                + " keyMethod=" + keyMethod + " initMap=" + initMap
                + " segmentStatus=" + segment.status + " segmentMime=" + segment.mime
                + " segmentBytes=" + segment.body.length + " tsSync=" + tsSync
                + " mp4Fragment=" + mp4Fragment;
    }

    private static RangeResponse readRange(URL url, String userAgent, String referer)
            throws IOException {
        Assume.assumeTrue("Source returned a non-HTTPS HLS child URL",
                "https".equalsIgnoreCase(url.getProtocol()));
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(10000);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("Range", "bytes=0-1023");
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (userAgent != null && !userAgent.isEmpty())
                connection.setRequestProperty("User-Agent", userAgent);
            if (referer != null && !referer.isEmpty())
                connection.setRequestProperty("Referer", referer);
            int status = connection.getResponseCode();
            InputStream input = status >= 400 ? connection.getErrorStream()
                    : connection.getInputStream();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            if (input != null) {
                byte[] buffer = new byte[256];
                while (output.size() < 1024) {
                    int read = input.read(buffer, 0, Math.min(buffer.length, 1024 - output.size()));
                    if (read < 0) break;
                    output.write(buffer, 0, read);
                }
                input.close();
            }
            String contentType = connection.getContentType();
            String mime = "unknown";
            if (contentType != null) {
                String normalized = contentType.split(";", 2)[0].trim().toLowerCase(
                        java.util.Locale.ROOT);
                if (normalized.equals("video/mp2t") || normalized.equals("video/mp4")
                        || normalized.equals("application/octet-stream")
                        || normalized.equals("application/vnd.apple.mpegurl")) mime = normalized;
                else mime = "other";
            }
            return new RangeResponse(status, mime, output.toByteArray());
        } finally {
            connection.disconnect();
        }
    }

    private static final class RangeResponse {
        final int status;
        final String mime;
        final byte[] body;

        RangeResponse(int status, String mime, byte[] body) {
            this.status = status;
            this.mime = mime;
            this.body = body;
        }
    }

    private static String safeTypeChain(Throwable error) {
        StringBuilder result = new StringBuilder();
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 4 && result.length() < 120) {
            if (result.length() > 0) result.append("->");
            result.append(current.getClass().getSimpleName());
            current = current.getCause();
        }
        return result.length() > 120 ? result.substring(0, 120) : result.toString();
    }
}
