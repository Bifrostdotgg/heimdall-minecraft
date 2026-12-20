package com.heimdall.core.feed;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Fetches the feed. An interface so {@link FeedService} is testable without a network.
 *
 * <p>The request carries nothing that identifies the server: no token, no guild, no version.
 */
public interface FeedFetcher {

    /** The official feed. One URL for the whole fleet, whitelabel instances included. */
    String OFFICIAL_URL = "https://api.bifrost.gg/plugin/feed";

    /** What one fetch answered. */
    final class Result {

        /** The kinds of answer. */
        public enum Kind { BODY, NOT_MODIFIED, NOT_PUBLISHED }

        private final Kind kind;
        private final String body;
        private final String etag;

        public Result(Kind kind, String body, String etag) {
            this.kind = kind;
            this.body = body;
            this.etag = etag;
        }

        public Kind kind() {
            return kind;
        }

        public String body() {
            return body;
        }

        public String etag() {
            return etag;
        }
    }

    /**
     * One GET.
     *
     * @param etag the ETag of the copy held, or {@code null}
     * @throws IOException on any failure, which keeps the last good feed in force
     */
    Result fetch(String etag) throws IOException;

    /**
     * The production fetcher: 10 s connect and per-read timeouts, 30 s for the whole body, no
     * redirects, a 64 KiB cap.
     */
    final class Http implements FeedFetcher {

        private static final int TIMEOUT_MS = 10_000;
        /** The whole read, not one socket read: a server dribbling bytes cannot hold a thread. */
        private static final long TOTAL_MS = 30_000;

        private final String url;

        public Http(String url) {
            this.url = url;
        }

        @Override
        public Result fetch(String etag) throws IOException {
            HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(TIMEOUT_MS);
                connection.setReadTimeout(TIMEOUT_MS);
                connection.setUseCaches(false);
                connection.setRequestProperty("User-Agent", "Heimdall");
                connection.setRequestProperty("Accept", "application/json");
                if (etag != null) {
                    connection.setRequestProperty("If-None-Match", etag);
                }
                int code = connection.getResponseCode();
                if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    return new Result(Result.Kind.NOT_MODIFIED, null, etag);
                }
                if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                    return new Result(Result.Kind.NOT_PUBLISHED, null, null);
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw new IOException("the feed answered HTTP " + code);
                }
                return new Result(Result.Kind.BODY, read(connection), connection.getHeaderField("ETag"));
            } finally {
                connection.disconnect();
            }
        }

        private static String read(HttpURLConnection connection) throws IOException {
            InputStream in = connection.getInputStream();
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int total = 0;
                int n;
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(TOTAL_MS);
                while ((n = in.read(buffer)) != -1) {
                    if (System.nanoTime() - deadline > 0) {
                        throw new IOException("the feed took longer than " + TOTAL_MS + " ms to read");
                    }
                    total += n;
                    if (total > SignedFeed.MAX_BYTES) {
                        throw new IOException("the feed is larger than " + SignedFeed.MAX_BYTES + " bytes");
                    }
                    out.write(buffer, 0, n);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            } finally {
                in.close();
            }
        }
    }
}
