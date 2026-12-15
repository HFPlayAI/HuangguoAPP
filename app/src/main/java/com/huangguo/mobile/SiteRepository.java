package com.huangguo.mobile;

import android.content.Context;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class SiteRepository {
    private static final int COVER_CONNECT_MS = 1_500;
    private static final int COVER_READ_MS = 2_500;
    private static final int COVER_CRONET_TIMEOUT_MS = 3_500;
    private static final long COVER_TOTAL_BUDGET_MS = 6_000;
    private static final long COVER_HEDGE_DELAY_MS = 650;
    private static final long COVER_RACE_BUDGET_MS = 4_500;
    private static final long COVER_SOURCE_TTL_MS = 30_000L;
    private static final long COVER_SOURCE_MAX_BYTES = 8L * 1024L * 1024L;
    private static final Object[] COVER_WRITE_LOCKS = createLocks();
    private static final ConcurrentHashMap<String, CompletableFuture<byte[]>> COVER_FETCHES =
            new ConcurrentHashMap<>();
    private static final LinkedHashMap<String, CachedCoverSource> COVER_SOURCE_CACHE =
            new LinkedHashMap<>(16, 0.75f, true);
    private static final Semaphore COVER_REFRESH_PERMITS = new Semaphore(2, true);
    private static final ConcurrentHashMap<String, RefreshedCover> COVER_REFRESH_RESULTS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, RefreshFailure> COVER_REFRESH_FAILURES =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, CompletableFuture<String>> COVER_REFRESH_INFLIGHT =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, CoverLocator> COVER_LOCATORS =
            new ConcurrentHashMap<>();
    private static volatile CoverDelivery latestCoverDelivery;
    private static final long COVER_REFRESH_SUCCESS_TTL_MS = 60_000L;
    private static final long COVER_REFRESH_FAILURE_MS = 30_000L;
    private static final long COVER_PROTOCOL_TTL_MS = 10L * 60L * 1000L;
    private static final long COVER_DELIVERY_TTL_MS = 10L * 60L * 1000L;
    private static final ConcurrentHashMap<String, CoverProtocol> COVER_PROTOCOLS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, CompletableFuture<CoverProtocol>> COVER_PROTOCOL_FETCHES =
            new ConcurrentHashMap<>();
    private static final Set<String> COVER_OPTIMIZATIONS = ConcurrentHashMap.newKeySet();
    private static final Semaphore COVER_OPTIMIZE_PERMITS = new Semaphore(16);
    private static final ExecutorService COVER_OPTIMIZER = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            task.run();
        }, "cover-optimize");
        thread.setDaemon(true);
        return thread;
    });
    private static final ExecutorService COVER_PROTOCOL_WARMER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "cover-protocol");
        thread.setDaemon(true);
        return thread;
    });
    private static final ExecutorService COVER_ATTEMPT_EXECUTOR = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "cover-attempt");
        thread.setDaemon(true);
        return thread;
    });
    private static long coverSourceCacheBytes;

    private static Object[] createLocks() {
        Object[] locks = new Object[32];
        for (int i = 0; i < locks.length; i++) locks[i] = new Object();
        return locks;
    }

    private static final class CachedCoverSource {
        final byte[] bytes;
        final long expiresAt;
        CachedCoverSource(byte[] bytes, long expiresAt) {
            this.bytes = bytes;
            this.expiresAt = expiresAt;
        }
    }

    private static final class CoverLocator {
        final String kind;
        final String key;
        CoverLocator(String kind, String key) {
            this.kind = kind;
            this.key = key;
        }
    }

    interface CoverSourceLoader {
        byte[] load() throws Exception;
    }

    private static final class CoverAttempt {
        final byte[] bytes;
        final Exception error;
        CoverAttempt(byte[] bytes, Exception error) {
            this.bytes = bytes;
            this.error = error;
        }
    }

    private static final class CoverHttpException extends IOException {
        final int status;
        CoverHttpException(int status) {
            super("封面签名失效（" + status + "）");
            this.status = status;
        }
    }

    private static final class RefreshedCover {
        final String url;
        final long expiresAt;
        RefreshedCover(String url, long expiresAt) {
            this.url = url;
            this.expiresAt = expiresAt;
        }
    }

    private static final class RefreshFailure {
        final String message;
        final long expiresAt;
        RefreshFailure(String message, long expiresAt) {
            this.message = message;
            this.expiresAt = expiresAt;
        }
    }

    private static final class CoverProtocol {
        final String key;
        final String iv;
        final long expiresAt;
        CoverProtocol(String key, String iv, long expiresAt) {
            this.key = key;
            this.iv = iv;
            this.expiresAt = expiresAt;
        }
    }

    private static final class CoverDelivery {
        final String pageOrigin;
        final String base;
        final JSONArray hosts;
        final long expiresAt;
        CoverDelivery(String pageOrigin, String base, JSONArray hosts, long expiresAt) {
            this.pageOrigin = pageOrigin;
            this.base = base;
            this.hosts = hosts;
            this.expiresAt = expiresAt;
        }
    }

    private static final ExecutorService HOME_SECTIONS = Executors.newFixedThreadPool(3, task -> {
        Thread thread = new Thread(task, "home-sections");
        thread.setDaemon(true);
        return thread;
    });

    private final SiteProfile profile;
    private final SiteRuntime runtime;
    private final File coverDir;
    private final Context appContext;
    private volatile long requestDeadlineElapsed;

    SiteRepository(Context context) { this(context, SiteRuntime.get(context)); }

    SiteRepository(Context context, SiteRuntime runtime) {
        this(context, runtime.activeProfile(), runtime, true);
    }

    SiteRepository(Context context, SiteProfile profile) {
        this(context, profile, null, true);
    }

    private SiteRepository(Context context, SiteProfile profile, SiteRuntime runtime, boolean initialize) {
        this.profile = profile;
        this.runtime = runtime;
        appContext = context.getApplicationContext();
        ensureMappingStore(appContext);
        File legacyCovers = new File(context.getCacheDir(), "covers");
        if (initialize && legacyCovers.exists()) deleteTree(legacyCovers);
        coverDir = new File(context.getCacheDir(), "covers-v2");
        if (!coverDir.exists()) coverDir.mkdirs();
    }

    /** Active site origin, used by the player to send a matching Referer header. */
    String origin() { return runtime == null ? profile.origin : runtime.activeOrigin(); }

    private SiteRepository bind(SiteProfile bound, long deadlineElapsed) {
        SiteRepository child = new SiteRepository(appContext, bound, null, false);
        child.requestDeadlineElapsed = deadlineElapsed;
        return child;
    }

    private <T> T executeSite(SiteRuntime.Capability capability,
            SiteRepositoryOperation<T> operation) throws Exception {
        return executeSite(capability, true, operation);
    }

    private <T> T executeSite(SiteRuntime.Capability capability, boolean hedged,
            SiteRepositoryOperation<T> operation) throws Exception {
        if (runtime == null) return operation.run(this);
        return runtime.execute(capability, hedged, (bound, deadline) ->
                operation.run(bind(bound, deadline)));
    }

    private interface SiteRepositoryOperation<T> {
        T run(SiteRepository repository) throws Exception;
    }

    /** Hosts whose native stack failed recently go straight to the WebView channel for a while. */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> NATIVE_COOLDOWN = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long NATIVE_COOLDOWN_MS = 300_000;

    /** Filtered front-door host -> real host discovered behind its redirects. */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> RESOLVED_HOSTS = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile android.content.SharedPreferences mappingStore;

    private static void ensureMappingStore(Context context) {
        if (mappingStore == null) {
            synchronized (SiteRepository.class) {
                if (mappingStore == null) {
                    android.content.SharedPreferences prefs =
                            context.getApplicationContext().getSharedPreferences("site_host_map", Context.MODE_PRIVATE);
                    for (java.util.Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                        RESOLVED_HOSTS.put(entry.getKey(), String.valueOf(entry.getValue()));
                    }
                    mappingStore = prefs;
                }
            }
        }
    }

    /** Records that {@code fromUrl} actually lands on {@code toUrl} after redirects. */
    static void noteResolution(Context context, String fromUrl, String toUrl) {
        try {
            String from = new URL(fromUrl).getHost();
            String to = new URL(toUrl).getHost();
            if (from != null && to != null && !from.equals(to)) {
                RESOLVED_HOSTS.put(from, to);
                ensureMappingStore(context);
                if (mappingStore != null) mappingStore.edit().putString(from, to).apply();
            }
        } catch (Exception ignored) { }
    }

    /** The real host discovered behind {@code url}'s host, or null when unresolved. */
    static String resolvedHostFor(String url) {
        try { return RESOLVED_HOSTS.get(new URL(url).getHost()); } catch (Exception error) { return null; }
    }

    /** All persisted front-door → real-host mappings, loading the store on first use. */
    static java.util.Map<String, String> persistedResolutions(Context context) {
        ensureMappingStore(context.getApplicationContext());
        return new java.util.LinkedHashMap<>(RESOLVED_HOSTS);
    }

    /** Origins that have actually served site content (verified or probed), newest first. */
    private static final java.util.List<String> KNOWN_ORIGINS = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static volatile android.content.SharedPreferences knownStore;

    private static void ensureKnownStore(Context context) {
        if (knownStore == null) {
            synchronized (SiteRepository.class) {
                if (knownStore == null) {
                    android.content.SharedPreferences prefs = context.getApplicationContext()
                            .getSharedPreferences("site_known_origins", Context.MODE_PRIVATE);
                    try {
                        org.json.JSONArray array = new org.json.JSONArray(prefs.getString("origins", "[]"));
                        for (int i = 0; i < array.length(); i++) {
                            String value = array.optString(i);
                            if (!value.isEmpty()) KNOWN_ORIGINS.add(value);
                        }
                    } catch (Exception ignored) { }
                    knownStore = prefs;
                }
            }
        }
    }

    /** Records that {@code origin} (a bare host or https://host) actually served content. */
    static void noteKnownOrigin(Context context, String origin) {
        try {
            String value = origin.replaceAll("(?i)^https?://", "").replaceFirst("/.*$", "")
                    .trim().toLowerCase(java.util.Locale.ROOT);
            if (!value.matches("[a-z0-9.-]+\\.[a-z]{2,}")) return;
            value = "https://" + value + "/";
            ensureKnownStore(context.getApplicationContext());
            synchronized (KNOWN_ORIGINS) {
                if (!KNOWN_ORIGINS.isEmpty() && KNOWN_ORIGINS.get(0).equals(value)) return;
                KNOWN_ORIGINS.remove(value);
                KNOWN_ORIGINS.add(0, value);
                while (KNOWN_ORIGINS.size() > 8) KNOWN_ORIGINS.remove(KNOWN_ORIGINS.size() - 1);
                org.json.JSONArray array = new org.json.JSONArray();
                for (String entry : KNOWN_ORIGINS) array.put(entry);
                if (knownStore != null) knownStore.edit().putString("origins", array.toString()).apply();
            }
        } catch (Exception ignored) { }
    }

    /** All origins known to have served site content, newest first. */
    static java.util.List<String> knownOrigins(Context context) {
        ensureKnownStore(context.getApplicationContext());
        return new java.util.ArrayList<>(KNOWN_ORIGINS);
    }

    /**
     * 整条链路的预算。原生、Cronet、WebView 三级回退各自的超时累加会到一两分钟，
     * 而 JS 那边只等 20~30 秒，于是必然报"请求超时"。这里统一用截止时间兜住。
     */
    private static final long FETCH_BUDGET_MS = 25_000;

    private byte[] fetch(String url) throws Exception {
        URL parsed = new URL(url);
        if (!"https".equals(parsed.getProtocol())) throw new IllegalArgumentException("仅支持 HTTPS");
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("请求已取消");
        String host = parsed.getHost();
        long now = android.os.SystemClock.elapsedRealtime();
        long deadline = now + FETCH_BUDGET_MS;
        if (requestDeadlineElapsed > 0L) {
            if (requestDeadlineElapsed <= now + 300L) throw new IOException("站点连接超时");
            deadline = Math.min(deadline, requestDeadlineElapsed);
        }
        boolean nativeTried = false;
        boolean cronetTried = false;
        // Built-in CloudFront origins have already been identified as reliable
        // over Cronet. Going there first avoids the Java stack occasionally
        // stalling on a new TCP handshake for the full connect timeout.
        if (prefersCronetFirst(profile, parsed)) {
            cronetTried = true;
            try {
                return cronetFetch(parsed, host, deadline);
            } catch (IllegalArgumentException invalid) {
                throw invalid;
            } catch (IllegalStateException rejected) {
                throw rejected;
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception error) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("请求已取消");
                // Fall through to native/WebView so a transient Cronet failure
                // does not make an otherwise healthy site unavailable.
            }
        }
        // 1. A front door we already resolved: go straight to the real host natively.
        String mapped = RESOLVED_HOSTS.get(host);
        if (mapped != null && !mapped.equals(host)
                && deadline - android.os.SystemClock.elapsedRealtime() > 900L) {
            nativeTried = true;
            try { return nativeFetch(rewriteHost(parsed, mapped), deadline); }
            catch (Exception error) {
                RESOLVED_HOSTS.remove(host, mapped);
                if (mappingStore != null) mappingStore.edit().remove(host).apply();
            }
        }
        // 2. Fast path: native stack. 上一步已经用同一台主机试过就不再重复，省掉一次 20 秒。
        long left = deadline - android.os.SystemClock.elapsedRealtime();
        try {
            if (!nativeTried && left > 2_000
                    && System.currentTimeMillis() >= NATIVE_COOLDOWN.getOrDefault(host, 0L)) {
                nativeTried = true;
                byte[] body = nativeFetch(parsed, deadline);
                NATIVE_COOLDOWN.remove(host);
                return body;
            }
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (IllegalStateException rejected) {
            throw rejected;
        } catch (Exception error) {
            // Some CDNs drop non-browser TLS handshakes; remember and retry later natively.
            NATIVE_COOLDOWN.put(host, System.currentTimeMillis() + NATIVE_COOLDOWN_MS);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("请求已取消");
        }
        // 3. Chromium (Cronet) channel: genuine Chrome TLS fingerprint passes the
        //    JA3 filtering natively — far lighter than spinning up a WebView. A
        //    redirect chain landing on a different host is recorded, so later
        //    requests go straight to the real host over the fast native stack.
        if (!cronetTried) {
            try {
                return cronetFetch(parsed, host, deadline);
            } catch (IllegalArgumentException error) {
                throw error;
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception error) {
                if (error instanceof IllegalStateException) throw error;
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("请求已取消");
                // fall through to the WebView
            }
        }
        // 4. Last resort: discover the host behind the filtered front door with
        //    the browser engine, then serve everything else from the fast native stack.
        long remaining = deadline - android.os.SystemClock.elapsedRealtime();
        if (remaining < 8_000) {
            throw new IOException("站点连接超时（已尝试原生与浏览器通道）");
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("请求已取消");
        WebViewFetcher web = WebViewFetcher.get(appContext);
        try {
            // 只在剩余预算内导航一次，避免又用满 30 秒。
            String finalUrl = web.resolve(url, 1, 1_500, Math.min(8_000, remaining - 3_000));
            if (finalUrl != null && finalUrl.startsWith("https://")) {
                String finalHost = new URL(finalUrl).getHost();
                if (finalHost != null && !finalHost.equals(host)) {
                    RESOLVED_HOSTS.put(host, finalHost);
                    try { return nativeFetch(rewriteHost(parsed, finalHost), deadline); }
                    catch (Exception ignored) { /* real host unreachable natively; pull via WebView */ }
                }
                return web.fetch(url);
            }
        } catch (Exception error) {
            if (error instanceof IOException) throw error;
        }
        throw new IOException("站点连接失败（原生与浏览器通道均未连通）");
    }

    private byte[] cronetFetch(URL parsed, String host, long deadline) throws Exception {
        long remaining = deadline - android.os.SystemClock.elapsedRealtime();
        if (remaining < 1_000L) throw new IOException("站点连接超时");
        long cronetBudget = Math.max(1_000, Math.min(15_000, remaining - 200L));
        CronetFetcher.Response response = CronetFetcher.get(appContext)
                .fetch(parsed.toString(), profileHeaders(), cronetBudget);
        if (response.status < 200 || response.status >= 300) {
            throw new IllegalStateException("站点请求失败（" + response.status + "）");
        }
        String finalHost = new URL(response.finalUrl).getHost();
        if (finalHost != null && !finalHost.equals(host)) {
            noteResolution(appContext, parsed.toString(), response.finalUrl);
        }
        return response.body;
    }

    static boolean prefersCronetFirst(SiteProfile profile, URL url) {
        if (profile == null || url == null) return false;
        String host = url.getHost();
        if (host == null) return false;
        if (host.toLowerCase(java.util.Locale.ROOT).endsWith(".cloudfront.net")) return true;
        for (String origin : profile.defaultOrigins()) {
            try {
                if (host.equalsIgnoreCase(new URL(origin).getHost())) return true;
            } catch (Exception ignored) { }
        }
        return false;
    }

    private static URL rewriteHost(URL parsed, String newHost) throws Exception {
        return new URL("https", newHost, parsed.getFile());
    }

    /** Site profile request headers with the {@code {origin}} placeholder resolved. */
    private java.util.Map<String, String> profileHeaders() throws Exception {
        SiteProfile headersProfile = profile;
        JSONObject source = headersProfile.object("headers");
        java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
        for (java.util.Iterator<String> keys = source.keys(); keys.hasNext();) {
            String key = keys.next();
            headers.put(key, source.getString(key).replace("{origin}", headersProfile.origin));
        }
        return headers;
    }

    private byte[] nativeFetch(URL parsed) throws Exception {
        return nativeFetch(parsed, 8_000, 12_000);
    }

    private byte[] nativeFetch(URL parsed, long deadline) throws Exception {
        long remaining = deadline - android.os.SystemClock.elapsedRealtime();
        if (remaining < 700L) throw new IOException("站点连接超时");
        int connect = (int) Math.max(600L, Math.min(8_000L, remaining / 3L));
        int read = (int) Math.max(600L, Math.min(12_000L, remaining - connect - 150L));
        return nativeFetch(parsed, connect, read);
    }

    private byte[] nativeFetch(URL parsed, int connectMs, int readMs) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) parsed.openConnection();
        connection.setConnectTimeout(connectMs);
        connection.setReadTimeout(readMs);
        for (java.util.Map.Entry<String, String> header : profileHeaders().entrySet()) {
            connection.setRequestProperty(header.getKey(), header.getValue());
        }
        connection.setUseCaches(false);
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new IllegalStateException("站点请求失败（" + status + "）");
            try (InputStream stream = connection.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = stream.read(buffer)) != -1) bytes.write(buffer, 0, count);
                return bytes.toByteArray();
            }
        } catch (IOException error) {
            throw new IOException("站点连接失败", error);
        } finally {
            connection.disconnect();
        }
    }

    private Document page(String path) throws Exception {
        if (!path.startsWith("/") || path.startsWith("//")) throw new IllegalArgumentException("无效路径");
        byte[] body = fetch(profile.origin + path);
        if (body.length < 1000) throw new IllegalStateException("站点暂时返回空页面");
        // This origin just served real site content — bank it for discovery's
        // known-origin sweep. No user action (save/test) should be required.
        noteKnownOrigin(appContext, profile.origin);
        return Jsoup.parse(new String(body, StandardCharsets.UTF_8), profile.origin);
    }

    /** Absolute-URL variant of {@link #page(String)}; rejects foreign hosts. */
    private Document pageAbsolute(String url) throws Exception {
        URL parsed = new URL(url);
        String expected = new URL(profile.origin).getHost();
        if (parsed.getHost() == null || !parsed.getHost().equalsIgnoreCase(expected)) {
            throw new IllegalArgumentException("无效路径");
        }
        byte[] body = fetch(url);
        if (body.length < 1000) throw new IllegalStateException("站点暂时返回空页面");
        noteKnownOrigin(appContext, profile.origin);
        return Jsoup.parse(new String(body, StandardCharsets.UTF_8), profile.origin);
    }

    /**
     * POST JSON to the site API using the same browser-ish header set as page
     * fetches. The 2026-11 redesign moved playback behind
     * {@code POST /api/videos/{id}/episodes/{n}/playback}: the episode HTML now
     * ships an EMPTY videoSrc, so the signed manifest URL only exists in this
     * response.
     */
    private byte[] postJson(String path, String payload) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(profile.origin + path).openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(8_000);
        connection.setReadTimeout(12_000);
        connection.setDoOutput(true);
        connection.setUseCaches(false);
        for (java.util.Map.Entry<String, String> header : profileHeaders().entrySet()) {
            connection.setRequestProperty(header.getKey(), header.getValue());
        }
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("X-Requested-With", "XMLHttpRequest");
        try {
            byte[] body = payload.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(body.length);
            try (java.io.OutputStream out = connection.getOutputStream()) { out.write(body); }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new IllegalStateException("播放接口请求失败（" + status + "）");
            try (InputStream stream = connection.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = stream.read(buffer)) != -1) bytes.write(buffer, 0, count);
                return bytes.toByteArray();
            }
        } finally {
            connection.disconnect();
        }
    }

    /** Resolves the signed manifest for one episode. Returns the inner data object. */
    private JSONObject playbackPayload(String id, int number) throws Exception {
        byte[] body = postJson("/api/videos/" + id + "/episodes/" + number + "/playback", "{}");
        JSONObject root = new JSONObject(new String(body, StandardCharsets.UTF_8));
        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            String message = root.optString("msg", "");
            throw new IllegalStateException(message.isEmpty() ? "播放接口返回异常" : message);
        }
        return data;
    }

    private static String text(Element element) {
        return element == null ? "" : element.text().replaceAll("\\s+", " ").trim();
    }

    /** selectFirst that tolerates a missing selector (older/hot-updated profile). */
    private static Element first(Element root, String selector) {
        return root == null || selector == null || selector.isEmpty() ? null : root.selectFirst(selector);
    }

    private static String attr(Element element, String name) {
        return element == null ? "" : element.attr(name);
    }

    private String cover(Element card) {
        Element image = card.selectFirst(profile.selector("cover"));
        String value = attr(image, profile.attribute("cover"));
        return value.isEmpty() ? attr(image, profile.attribute("coverFallback")) : value;
    }

    private JSONArray cards(Element document, String category) throws Exception {
        JSONArray items = new JSONArray();
        Set<String> ids = new HashSet<>();
        for (Element card : document.select(profile.selector("cards"))) {
            String id = card.attr(profile.attribute("id"));
            if (!id.matches("\\d+") || !ids.add(id)) continue;
            Element titleNode = card.selectFirst(profile.selector("title"));
            if (titleNode != null) titleNode = titleNode.clone();
            if (titleNode != null) titleNode.select(profile.selector("removeTitle")).remove();
            String title = text(titleNode);
            if (title.isEmpty()) title = card.attr(profile.attribute("title"));
            if (title.isEmpty()) title = "剧集 " + id;
            JSONObject item = new JSONObject();
            String coverValue = cover(card);
            registerCoverLocator(coverValue, "detail", id);
            item.put("id", id);
            item.put("title", title);
            item.put("cover", coverValue);
            item.put("description", text(card.selectFirst(profile.selector("description"))));
            item.put("score", text(card.selectFirst(profile.selector("score"))));
            item.put("episodeLabel", text(card.selectFirst(profile.selector("episodeLabel"))));
            String mappedCategory = category;
            if (mappedCategory.isEmpty()) {
                mappedCategory = profile.object("categoryMap").optString(card.attr(profile.attribute("type")));
            }
            if (!mappedCategory.isEmpty()) item.put("category", mappedCategory);
            JSONArray tags = new JSONArray();
            for (Element tag : card.select(profile.selector("tags"))) {
                if (tags.length() >= 3) break;
                Element clean = tag.clone();
                clean.select(profile.selector("removeTag")).remove();
                String value = text(clean);
                if (!value.isEmpty()) tags.put(value);
            }
            item.put("tags", tags);
            items.put(item);
        }
        return items;
    }

    private JSONObject listing(Document document, int currentPage, String category) throws Exception {
        JSONObject result = new JSONObject();
        result.put("items", cards(document, category));
        // ".hg-page-header__extra" reads "共1697部": the site-wide total for this
        // listing, not the number of cards on this page.
        String totalText = text(first(document, profile.selector("pageTotal")));
        java.util.regex.Matcher totalMatch = java.util.regex.Pattern.compile("([0-9]+)").matcher(totalText);
        int total = totalMatch.find() ? Integer.parseInt(totalMatch.group(1)) : 0;
        if (total == 0) {
            Element panel = first(document, profile.selector("panelTotal"));
            String rawTotal = attr(panel, profile.attribute("panelTotal"));
            java.util.regex.Matcher panelMatch = java.util.regex.Pattern.compile("([0-9]+)").matcher(rawTotal);
            total = panelMatch.find() ? Integer.parseInt(panelMatch.group(1)) : 0;
        }
        result.put("total", total);
        int next = Integer.MAX_VALUE;
        for (Element link : document.select(profile.selector("pager"))) {
            String href = link.attr("href");
            java.util.regex.Matcher match = profile.pattern("page", null).matcher(href);
            if (!match.find()) continue;
            int page = Integer.parseInt(match.group(1));
            if (page > currentPage && page < next) next = page;
        }
        result.put("nextPage", next == Integer.MAX_VALUE ? JSONObject.NULL : next);
        return result;
    }

    JSONObject home() throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.CATALOG, false,
                repository -> repository.home());
        warmCoverProtocol();
        Document root = page(profile.route("home"));
        captureCoverDelivery(root);
        JSONArray featured = new JSONArray();
        Element heroData = root.selectFirst(profile.selector("hero"));
        if (heroData != null) {
            try {
                JSONArray slides = new JSONArray(heroData.data().isEmpty() ? heroData.text() : heroData.data());
                for (int i = 0; i < slides.length(); i++) {
                    JSONObject slide = slides.optJSONObject(i);
                    if (slide == null) continue;
                    slide = profile.mapJson(slide, "hero");
                    if (slide.optBoolean("isAd") || slide.optInt("adId") != 0) continue;
                    String href = slide.optString("href");
                    java.util.regex.Matcher match = profile.pattern("heroId", null).matcher(profile.relative(href));
                    if (!match.find()) continue;
                    JSONObject item = new JSONObject();
                    String coverValue = slide.optString("cover");
                    registerCoverLocator(coverValue, "detail", match.group(1));
                    item.put("id", match.group(1));
                    item.put("title", slide.optString("title"));
                    item.put("cover", coverValue);
                    item.put("description", slide.optString("desc"));
                    item.put("score", slide.optString("score"));
                    item.put("episodeLabel", slide.optString("episode"));
                    featured.put(item);
                }
            } catch (Exception ignored) { /* 无轮播时展示推荐目录 */ }
        }
        JSONArray homeItems = cards(root, "");
        JSONObject result = new JSONObject();
        result.put("featured", featured);
        result.put("items", homeItems);
        result.put("homepageOriginal", new JSONArray());
        result.put("homepageOriginalTitle", "");
        result.put("homepageOriginalPath", "");
        for (Element section : root.select(profile.selector("sections"))) {
            String heading = text(section.selectFirst(profile.selector("sectionTitle")));
            if (profile.object("sectionNames").optString("recommend").equals(heading)) result.put("homepageRecommend", cards(section, ""));
            if (profile.object("sectionNames").optString("newest").equals(heading)) result.put("homepageNewest", cards(section, ""));
            if (profile.object("sectionNames").optString("hot").equals(heading)) result.put("homepageHotSection", cards(section, ""));
            if (profile.object("sectionNames").optString("original").equals(heading)) {
                result.put("homepageOriginal", cards(section, ""));
                result.put("homepageOriginalTitle", heading);
                String morePath = relativePath(attr(
                        first(section, profile.selector("sectionMore")), "href"));
                if (!morePath.isEmpty()) result.put("homepageOriginalPath", morePath);
            }
        }
        final JSONArray hotFallback = result.optJSONArray("homepageHotSection") == null
                ? new JSONArray() : result.optJSONArray("homepageHotSection");
        CompletableFuture<JSONArray> hotFuture = CompletableFuture.supplyAsync(() -> {
            try { return rank("hot").getJSONArray("items"); }
            catch (Exception error) { return hotFallback; }
        }, HOME_SECTIONS);
        CompletableFuture<JSONObject> recommendFuture = CompletableFuture.supplyAsync(() -> {
            try { return listing(page(profile.route("recommend")), 1, ""); }
            catch (Exception error) { return fallbackListing(homeItems); }
        }, HOME_SECTIONS);
        CompletableFuture<JSONObject> newestFuture = CompletableFuture.supplyAsync(() -> {
            try { return listing(page(profile.route("newest")), 1, ""); }
            catch (Exception error) { return fallbackListing(new JSONArray()); }
        }, HOME_SECTIONS);
        result.put("homepageHot", hotFuture.join());
        result.put("recommend", recommendFuture.join());
        result.put("newest", newestFuture.join());
        if (featured.length() == 0 && result.getJSONArray("items").length() == 0) throw new IllegalStateException("首页内容暂时不可用");
        return result;
    }

    private void warmCoverProtocol() {
        String origin = profile.origin;
        CoverProtocol cached = COVER_PROTOCOLS.get(origin);
        if (cached != null && cached.expiresAt > System.currentTimeMillis()) return;
        if (COVER_PROTOCOL_FETCHES.containsKey(origin)) return;
        COVER_PROTOCOL_WARMER.execute(() -> {
            try {
                coverProtocol(false);
            } catch (Exception ignored) {
                // Bundled rules still work when the auxiliary protocol script is unavailable.
            }
        });
    }

    void captureCoverDelivery(Document root) {
        try {
            Element node = root.selectFirst("#crypto-image-config");
            if (node == null) return;
            String raw = node.data();
            if (raw == null || raw.isEmpty()) raw = node.text();
            JSONObject cdn = new JSONObject(raw).optJSONObject("cdn");
            JSONObject webp = cdn == null ? null : cdn.optJSONObject("webp");
            if (webp == null || !webp.optBoolean("enabled", false)) return;
            String base = webp.optString("base").trim().replaceAll("/+$", "");
            JSONArray hosts = webp.optJSONArray("hosts");
            if (base.isEmpty() || hosts == null || hosts.length() == 0) return;
            URI target = new URI(base);
            if (!"https".equals(target.getScheme()) || target.getHost() == null
                    || target.getUserInfo() != null || target.getQuery() != null || target.getFragment() != null) {
                return;
            }
            JSONArray normalized = new JSONArray();
            for (int i = 0; i < hosts.length(); i++) {
                String host = hosts.optString(i).trim().toLowerCase(java.util.Locale.ROOT);
                if (!host.isEmpty()) normalized.put(host);
            }
            if (normalized.length() > 0) {
                latestCoverDelivery = new CoverDelivery(profile.origin, base, normalized,
                        System.currentTimeMillis() + COVER_DELIVERY_TTL_MS);
            }
        } catch (Exception ignored) { }
    }

    private static String preferCoverDelivery(String value) {
        CoverDelivery delivery = latestCoverDelivery;
        if (delivery == null || delivery.expiresAt <= System.currentTimeMillis()) return value;
        return webpDeliveryUrl(value, delivery.base, delivery.hosts, delivery.pageOrigin);
    }

    static String webpDeliveryUrl(String value, String base, JSONArray hosts, String pageOrigin) {
        if (value == null || value.isEmpty() || base == null || base.isEmpty() || hosts == null) return value;
        try {
            URI source = new URI(value);
            if (!"https".equals(source.getScheme()) || source.getHost() == null
                    || source.getUserInfo() != null) return value;
            String host = source.getHost().toLowerCase(java.util.Locale.ROOT);
            boolean allowed = false;
            for (int i = 0; i < hosts.length(); i++) {
                if (host.equals(hosts.optString(i, "").toLowerCase(java.util.Locale.ROOT))) {
                    allowed = true;
                    break;
                }
            }
            if (!allowed) return value;
            String path = source.getRawPath();
            if (path == null || path.startsWith("/static/")
                    || !path.matches("(?i).*\\.(jpe?g|png|bmp)$")) return value;
            if (pageOrigin != null && !pageOrigin.isEmpty()) {
                URI page = new URI(pageOrigin);
                if (host.equalsIgnoreCase(page.getHost()) && path.startsWith("/upload/")) return value;
            }
            URI target = new URI(base.replaceAll("/+$", "") + path + ".webp");
            if (!"https".equals(target.getScheme()) || target.getHost() == null
                    || target.getUserInfo() != null || target.getQuery() != null || target.getFragment() != null) {
                return value;
            }
            return target.toString();
        } catch (Exception ignored) {
            return value;
        }
    }

    private static JSONObject fallbackListing(JSONArray items) {
        try {
            return new JSONObject().put("items", items).put("nextPage", JSONObject.NULL);
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }

    /** Topic hub: /topics/ renders one `a.hg-topic-card` per collection. */
    JSONObject topics() throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.CATALOG, repository -> repository.topics());
        String cardSelector = profile.selector("topicCards");
        if (cardSelector.isEmpty()) throw new IllegalStateException("当前站点配置不支持专题");
        Document document = page(profile.route("topics"));
        JSONArray items = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (Element card : document.select(cardSelector)) {
            java.util.regex.Matcher match = java.util.regex.Pattern.compile("/topics/([^/\"]+)/").matcher(card.attr("href"));
            if (!match.find()) continue;
            String slug = match.group(1);
            if (!seen.add(slug)) continue;
            Element image = card.selectFirst("img");
            String cover = image == null ? "" : (image.hasAttr("data-src") ? image.attr("data-src") : image.attr("src"));
            String title = text(first(card, profile.selector("topicTitle")));
            if (title.isEmpty()) {
                Element alt = card.selectFirst("img[alt]");
                title = alt == null ? "专题" : alt.attr("alt");
            }
            String meta = text(first(card, profile.selector("topicMeta")));
            java.util.regex.Matcher countMatch = java.util.regex.Pattern.compile("([0-9]+)").matcher(meta);
            JSONObject item = new JSONObject();
            registerCoverLocator(cover, "topic", slug);
            item.put("slug", slug);
            item.put("title", title);
            item.put("cover", cover);
            item.put("count", countMatch.find() ? Integer.parseInt(countMatch.group(1)) : 0);
            item.put("description", text(first(card, profile.selector("topicDesc"))));
            items.put(item);
        }
        JSONObject result = new JSONObject();
        result.put("items", items);
        result.put("total", items.length());
        return result;
    }

    /** One topic's drama list; paginated at /topics/{slug}/{page}/. */
    JSONObject topic(String slug, int pageNumber) throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.CATALOG,
                repository -> repository.topic(slug, pageNumber));
        if (slug == null || !slug.matches("[A-Za-z0-9%_.-]{1,80}") || pageNumber < 1 || pageNumber > 50) {
            throw new IllegalArgumentException("无效专题");
        }
        String path = pageNumber == 1
                ? profile.route("topic", "slug", slug)
                : profile.route("topicPage", "slug", slug, "page", String.valueOf(pageNumber));
        if (path.isEmpty()) throw new IllegalStateException("当前站点配置不支持专题");
        Document document = page(path);
        JSONObject result = listing(document, pageNumber, "");
        String title = text(document.selectFirst(".hg-breadcrumb__current"));
        if (title.isEmpty()) title = text(document.selectFirst("h1"));
        result.put("title", title.replaceAll("介绍$", "").trim());
        result.put("slug", slug);
        if (result.getJSONArray("items").length() == 0) throw new IllegalStateException("专题内容暂时不可用");
        return result;
    }

    private static final Set<String> RANK_KINDS = new HashSet<>(Arrays.asList("hot", "recommend", "potential"));

    /**
     * Original works are a navigable channel rather than a fixed ranking route.
     * The entry path comes from the home section's "more" link, and tabs and
     * next-page links come from the fetched DOM, so the same logic follows a
     * different active origin or a renamed channel path.
     */
    JSONObject original(String requestedPath, int pageNumber) throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.CATALOG,
                repository -> repository.original(requestedPath, pageNumber));
        if (pageNumber < 1 || pageNumber > 100) throw new IllegalArgumentException("无效页码");
        String currentPath = relativePath(requestedPath);
        if (currentPath.isEmpty()) {
            currentPath = pageNumber == 1
                    ? profile.route("original")
                    : profile.route("originalPage", "page", String.valueOf(pageNumber));
        }
        if (currentPath.isEmpty()) throw new IllegalStateException("当前站点配置不支持黄果原创");
        Document document = page(currentPath);
        return parseOriginal(document, currentPath, pageNumber);
    }

    JSONObject parseOriginal(Document document, String currentPath, int pageNumber) throws Exception {
        JSONObject result = listing(document, pageNumber, "");
        JSONArray tabs = channelTabs(document, currentPath);
        String activePath = "";
        for (int i = 0; i < tabs.length(); i++) {
            JSONObject tab = tabs.optJSONObject(i);
            if (tab != null && tab.optBoolean("active")) {
                activePath = tab.optString("path");
                break;
            }
        }
        result.put("path", currentPath);
        result.put("tab", activePath);
        result.put("tabs", tabs);
        String nextPath = nextListingPath(document, pageNumber);
        if (!nextPath.isEmpty() && result.isNull("nextPage")) result.put("nextPage", pageNumber + 1);
        result.put("nextPath", nextPath.isEmpty() ? JSONObject.NULL : nextPath);
        return result;
    }

    private String relativePath(String link) {
        if (link == null || link.trim().isEmpty()) return "";
        return profile.relative(link.trim());
    }

    private JSONArray channelTabs(Document document, String currentPath) throws Exception {
        JSONArray tabs = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (Element link : document.select(profile.selector("channelTabs"))) {
            String path = relativePath(link.attr("href"));
            if (path.isEmpty() || !seen.add(path)) continue;
            String title = text(link);
            if (title.isEmpty()) continue;
            boolean active = link.hasClass("is-active")
                    || "page".equalsIgnoreCase(link.attr("aria-current"))
                    || sameListingPath(path, currentPath);
            tabs.put(new JSONObject().put("path", path).put("title", title).put("active", active));
        }
        return tabs;
    }

    private String nextListingPath(Document document, int currentPage) {
        int next = Integer.MAX_VALUE;
        String nextPath = "";
        for (Element link : document.select(profile.selector("pager"))) {
            String href = link.attr("href");
            java.util.regex.Matcher match = profile.pattern("page", null).matcher(href);
            if (!match.find()) continue;
            int page = Integer.parseInt(match.group(1));
            if (page <= currentPage || page >= next) continue;
            String path = relativePath(href);
            if (path.isEmpty()) continue;
            next = page;
            nextPath = path;
        }
        if (!nextPath.isEmpty()) return nextPath;
        for (Element link : document.select(profile.selector("pager") + "[rel~=next]")) {
            String path = relativePath(link.attr("href"));
            if (!path.isEmpty()) return path;
        }
        return "";
    }

    private static boolean sameListingPath(String first, String second) {
        return first != null && second != null
                && first.replaceAll("/+$", "").equals(second.replaceAll("/+$", ""));
    }

    /** /ranks/{hot|recommend|potential}/ — a single page of ranked dramas. */
    JSONObject rank(String kind) throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.CATALOG, repository -> repository.rank(kind));
        if (kind == null || !RANK_KINDS.contains(kind)) throw new IllegalArgumentException("无效榜单");
        String cardSelector = profile.selector("rankCards");
        if (cardSelector.isEmpty()) throw new IllegalStateException("当前站点配置不支持榜单");
        Document document = page(profile.route("ranks", "kind", kind));
        JSONArray items = new JSONArray();
        Set<String> ids = new HashSet<>();
        for (Element card : document.select(cardSelector)) {
            String id = card.attr("data-track-id");
            if (!id.matches("\\d+") || !ids.add(id)) continue;
            Element image = card.selectFirst("img");
            String cover = image == null ? "" : (image.hasAttr("data-src") ? image.attr("data-src") : image.attr("src"));
            String title = text(first(card, profile.selector("rankTitle")));
            if (title.isEmpty()) title = card.attr("data-track-title");
            if (title.isEmpty()) title = "剧集 " + id;
            JSONObject item = new JSONObject();
            registerCoverLocator(cover, "detail", id);
            item.put("id", id);
            item.put("title", title);
            item.put("cover", cover);
            item.put("episodeLabel", text(first(card, profile.selector("rankEpisode"))));
            // ".hg-rank-item__score" renders "9.5分" (star icon + text); keep the
            // raw text so rank cards look identical to every other listing card.
            item.put("score", text(first(card, profile.selector("rankScore"))));
            items.put(item);
        }
        JSONObject result = new JSONObject();
        result.put("items", items);
        result.put("total", items.length());
        result.put("nextPage", JSONObject.NULL);
        result.put("kind", kind);
        return result;
    }

    /** Pool for the vertical recommendation feed: hot ranking first, then the
     *  newest page, de-duplicated. Order matters — it is the swipe order. */
    JSONObject feedPool() throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.CATALOG, false,
                repository -> repository.feedPool());
        JSONArray out = new JSONArray();
        Set<String> seen = new HashSet<>();
        try { appendUnique(out, seen, rank("hot").optJSONArray("items")); } catch (Exception ignored) { }
        try { appendUnique(out, seen, recommend(1, true).optJSONArray("items")); } catch (Exception ignored) { }
        if (out.length() == 0) throw new IllegalStateException("推荐池暂时不可用");
        JSONObject result = new JSONObject();
        result.put("items", out);
        return result;
    }

    private static void appendUnique(JSONArray out, Set<String> seen, JSONArray items) throws Exception {
        if (items == null) return;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String id = item.optString("id");
            if (id.isEmpty() || !seen.add(id)) continue;
            JSONObject slim = new JSONObject();
            slim.put("id", id);
            slim.put("title", item.optString("title"));
            slim.put("cover", item.optString("cover"));
            slim.put("episodeLabel", item.optString("episodeLabel"));
            slim.put("score", item.optString("score"));
            out.put(slim);
        }
    }

    JSONObject category(String id, int pageNumber) throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.CATALOG,
                repository -> repository.category(id, pageNumber));
        if (!profile.categoryAllowed(id) || pageNumber < 1 || pageNumber > 100) throw new IllegalArgumentException("无效分类");
        String path = profile.route(pageNumber == 1 ? "category" : "categoryPage", "category", id, "page", String.valueOf(pageNumber));
        JSONObject result = listing(page(path), pageNumber, id);
        if (result.getJSONArray("items").length() == 0) throw new IllegalStateException("分类内容暂时不可用");
        return result;
    }

    JSONObject tags() throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.CATALOG, repository -> repository.tags());
        JSONArray bundled;
        try (InputStream input = appContext.getAssets().open("tags.json"); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
            bundled = new JSONArray(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        }
        JSONArray items = new JSONArray();
        try {
            String xml = new String(fetch(profile.origin + profile.route("tagSitemap")), StandardCharsets.UTF_8);
            Document sitemap = Jsoup.parse(xml, "", Parser.xmlParser());
            Set<String> current = new LinkedHashSet<>();
            for (Element loc : sitemap.select("loc")) {
                java.util.regex.Matcher match = profile.pattern("tag", null).matcher(profile.relative(text(loc)));
                if (match.matches()) current.add(match.group(1));
            }
            if (!current.isEmpty()) {
                for (int i = 0; i < bundled.length(); i++) {
                    JSONObject tag = bundled.optJSONObject(i);
                    if (tag != null && current.remove(tag.optString("slug"))) items.put(tag);
                }
                for (String slug : current) {
                    String name = slug;
                    try { name = text(page(profile.route("tag", "slug", slug)).selectFirst(profile.selector("tagTitle"))).replaceFirst("短剧在线观看$", "").trim(); }
                    catch (Exception ignored) { /* 新标签暂用链接名称，仍可进入列表 */ }
                    items.put(new JSONObject().put("slug", slug).put("name", name).put("group", "other"));
                }
            }
        } catch (Exception ignored) { /* 离线时沿用内置标签 */ }
        if (items.length() == 0) items = bundled;
        return new JSONObject().put("items", items);
    }

    JSONObject tagListing(String slug, int pageNumber) throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.CATALOG,
                repository -> repository.tagListing(slug, pageNumber));
        if (slug == null || !slug.matches("[a-z0-9-]{1,80}") || pageNumber < 1 || pageNumber > 500) {
            throw new IllegalArgumentException("无效标签或页码");
        }
        String path = profile.route(pageNumber == 1 ? "tag" : "tagPage", "slug", slug, "page", String.valueOf(pageNumber));
        return listing(page(path), pageNumber, "");
    }

    JSONObject recommend(int pageNumber, boolean newest) throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.CATALOG,
                repository -> repository.recommend(pageNumber, newest));
        if (pageNumber < 1) throw new IllegalArgumentException("无效页码");
        String name = newest ? "newest" : "recommend";
        return listing(page(profile.route(pageNumber == 1 ? name : name + "Page", "page", String.valueOf(pageNumber))), pageNumber, "");
    }

    JSONObject search(String term) throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.CATALOG, repository -> repository.search(term));
        String query = term.trim();
        if (query.length() > 80) query = query.substring(0, 80);
        if (query.isEmpty()) return new JSONObject().put("items", new JSONArray()).put("nextPage", JSONObject.NULL);
        return listing(page(profile.route("search", "query", java.net.URLEncoder.encode(query, StandardCharsets.UTF_8))), 1, "");
    }

    JSONObject detail(String id) throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.DETAIL, repository -> repository.detail(id));
        if (!id.matches("\\d+")) throw new IllegalArgumentException("无效剧集");
        Document document = page(profile.route("detail", "id", id));
        JSONObject data = contentData(document, id);
        JSONObject result = new JSONObject();
        String coverValue = data.optString("coverSrc", data.optString("posterSrc"));
        registerCoverLocator(coverValue, "detail", id);
        result.put("id", id);
        result.put("title", data.optString("title"));
        result.put("cover", coverValue);
        result.put("description", data.optString("description"));
        result.put("score", text(document.selectFirst(profile.selector("detailScore"))));
        JSONArray tags = new JSONArray();
        JSONArray siteTags = data.optJSONArray("tags");
        for (int i = 0; siteTags != null && i < siteTags.length(); i++) {
            if (tags.length() >= 5) break;
            String value = siteTags.optString(i).trim();
            if (!value.isEmpty()) tags.put(value);
        }
        result.put("tags", tags);
        JSONArray episodes = new JSONArray();
        Set<Integer> seenEpisodes = new HashSet<>();
        for (Element link : document.select(profile.selector("episodeLinks"))) {
            String href = link.attr("href");
            java.util.regex.Matcher match = profile.pattern("episode", id).matcher(profile.relative(href));
            if (!match.matches()) continue;
            int number = match.group(1) == null ? 1 : Integer.parseInt(match.group(1));
            if (!seenEpisodes.add(number)) continue;
            episodes.put(new JSONObject().put("number", number).put("url", profile.origin + href));
        }
        if (episodes.length() == 0) throw new IllegalStateException("未找到选集列表");
        result.put("episodeLabel", "共 " + episodes.length() + " 集");
        result.put("episodes", episodes);
        return result;
    }

    private JSONObject contentData(Document document, String id) throws Exception {
        Element node = document.selectFirst(profile.selector("content"));
        if (node == null) throw new IllegalStateException("未找到剧集详情");
        JSONObject data = profile.mapJson(new JSONObject(node.data().isEmpty() ? node.text() : node.data()), "content");
        if (!id.equals(String.valueOf(data.opt("id")))) throw new IllegalStateException("剧集详情不匹配");
        return data;
    }

    private String workCoverUrl(String id) throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.DETAIL,
                repository -> repository.workCoverUrl(id));
        if (!id.matches("\\d+")) throw new IllegalArgumentException("无效刷新作品编号");
        JSONObject data = contentData(page(profile.route("detail", "id", id)), id);
        String cover = data.optString("coverSrc", data.optString("posterSrc"));
        if (cover.isEmpty()) throw new IllegalStateException("详情页未返回封面地址");
        registerCoverLocator(cover, "detail", id);
        return cover;
    }

    JSONObject episode(String id, int number) throws Exception {
        return episode(id, number, "");
    }

    /**
     * @param pageUrl real episode page URL taken from the detail payload's episode
     *                list. Preferred over the route template: when the site changes
     *                its URL scheme, the template silently points at a 404 while the
     *                links on the detail page are still correct.
     */
    JSONObject episode(String id, int number, String pageUrl) throws Exception {
        if (runtime != null) return executeSite(SiteRuntime.Capability.EPISODE,
                repository -> repository.episode(id, number, pageUrl));
        if (!id.matches("\\d+") || number < 1) throw new IllegalArgumentException("无效选集");
        String path = profile.route(number == 1 ? "episodeFirst" : "episode", "id", id, "episode", String.valueOf(number));
        java.util.List<String> candidates = new java.util.ArrayList<>();
        if (pageUrl != null && pageUrl.startsWith("https://")) {
            try {
                URL parsed = new URL(pageUrl);
                String boundHost = new URL(profile.origin).getHost();
                if (parsed.getHost() != null && parsed.getHost().equalsIgnoreCase(boundHost)) {
                    candidates.add(pageUrl);
                } else {
                    candidates.add(profile.origin + parsed.getFile());
                }
            } catch (Exception ignored) { }
        }
        candidates.add(profile.origin + path);

        Exception failure = null;
        for (String url : candidates) {
            try {
                Document document = pageAbsolute(url);
                JSONObject result = readEpisode(document, id, number);
                if (result != null) {
                    result.put("origin", profile.origin);
                    return result;
                }
                failure = new IllegalStateException("未取得有效播放地址");
            } catch (Exception error) {
                failure = error;
            }
        }
        // Final attempt: the CDN sometimes answers the native stack with a
        // challenge/empty shell while the browser channel gets the real document.
        try {
            byte[] body = WebViewFetcher.get(appContext).fetch(candidates.get(0));
            if (body.length >= 1000) {
                JSONObject result = readEpisode(
                        Jsoup.parse(new String(body, StandardCharsets.UTF_8), profile.origin), id, number);
                if (result != null) {
                    result.put("origin", profile.origin);
                    return result;
                }
            }
        } catch (Exception ignored) { }
        throw failure != null ? failure : new IllegalStateException("未取得播放地址");
    }

    /** Parses one episode page; null when no playable URL could be recovered. */
    private JSONObject readEpisode(Document document, String id, int number) throws Exception {
        Element node = document.selectFirst(profile.selector("content"));
        // The inline JSON block is the primary source, but it is the most volatile
        // part of the page: a renamed key or a wrapped payload used to surface as
        // "加载失败" with no way to recover. Parse defensively and fall back to a
        // raw scan of the HTML before giving up.
        String raw = node == null ? "" : (node.data().isEmpty() ? node.text() : node.data());
        JSONObject data = null;
        String json = raw.trim();
        // Tolerate a JS wrapper (window.__DATA__ = {...};) by trimming to the
        // outermost object literal before parsing.
        if (!json.startsWith("{")) {
            int start = json.indexOf('{');
            int end = json.lastIndexOf('}');
            if (start >= 0 && end > start) json = json.substring(start, end + 1);
        }
        if (!json.trim().isEmpty()) {
            try { data = profile.mapJson(new JSONObject(json), "content"); }
            catch (Exception ignored) { /* structure changed — fall back below */ }
        }
        String source = data == null ? "" : data.optString("videoSrc").trim();
        if (source.startsWith("//")) source = "https:" + source;
        if (!source.startsWith("https://")) source = extractVideoSource(document.html());

        // 2026-11 redesign: the page ships videoSrc="" and the signed manifest
        // lives behind POST /api/videos/{id}/episodes/{n}/playback. Without this
        // call every episode fails with "未取得有效播放地址" even though the page
        // loaded fine.
        String cdnKey = data == null ? "" : data.optString("cdnAuthKey");
        String cdnValue = data == null ? "" : data.optString("cdnAuthValue");
        String cdnApp = data == null ? "" : data.optString("cdnApp");
        if (!source.startsWith("https://")) {
            JSONObject payload = playbackPayload(id, number);
            JSONObject streams = payload.optJSONObject("streams");
            source = streams == null ? "" : streams.optString("main", "").trim();
            if (source.isEmpty() && streams != null) source = streams.optString("preview", "").trim();
            if (source.startsWith("//")) source = "https:" + source;
            JSONObject cdn = payload.optJSONObject("cdn");
            if (cdn != null) {
                cdnKey = cdn.optString("authKey", cdnKey);
                cdnValue = cdn.optString("authValue", cdnValue);
                cdnApp = cdn.optString("app", cdnApp);
            }
        }
        if (!source.startsWith("https://")) return null;
        // The id check is only a sanity guard; some redesigns change how the id is
        // rendered (string vs number, or a different field). A valid playable URL
        // wins over a strict mismatch, otherwise playback dies on every rotation.
        JSONObject result = new JSONObject();
        result.put("id", id);
        result.put("episode", number);
        result.put("title", data == null ? "剧集 " + id : data.optString("title", "剧集 " + id));
        result.put("source", source);
        if (!cdnKey.isEmpty() && !cdnValue.isEmpty()) {
            result.put("cdnAuthKey", cdnKey);
            result.put("cdnAuthValue", cdnValue);
            result.put("cdnApp", cdnApp);
        }
        String coverValue = data == null ? "" : data.optString("coverSrc", data.optString("posterSrc"));
        registerCoverLocator(coverValue, "detail", id);
        result.put("cover", coverValue);
        result.put("nextUrl", attr(document.selectFirst(profile.selector("next")), "href"));
        return result;
    }

    /** Last-resort search for a playable URL when the structured JSON block moves.
     *  Covers renamed keys, JSON-escaped slashes and bare m3u8 links in scripts. */
    private static String extractVideoSource(String html) {
        if (html == null || html.isEmpty()) return "";
        String[] patterns = {
                "\"videoSrc\"\\s*:\\s*\"([^\"]+)\"",
                "\"video_src\"\\s*:\\s*\"([^\"]+)\"",
                "\"playUrl\"\\s*:\\s*\"([^\"]+)\"",
                "\"play_url\"\\s*:\\s*\"([^\"]+)\"",
                "\"url\"\\s*:\\s*\"([^\"]+\\.(?:m3u8|mp4)[^\"]*)\"",
                "(https?://[^\"'\\s\\\\]+\\.(?:m3u8|mp4)[^\"'\\s\\\\]*)"
        };
        for (String pattern : patterns) {
            java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(pattern).matcher(html);
            if (!matcher.find()) continue;
            String value = matcher.group(1).replace("\\/", "/").replace("\\u0026", "&").trim();
            if (value.startsWith("//")) value = "https:" + value;
            if (value.startsWith("http://")) value = "https://" + value.substring(7);
            if (value.startsWith("https://")) return value;
        }
        return "";
    }

    /** 列表卡用的封面宽度：3x 屏上卡片约 342px，360 足够。 */
    private static final int COVER_CARD_WIDTH = 360;
    /** 详情/轮播大图宽度。 */
    private static final int COVER_HERO_WIDTH = 720;

    /**
     * 封面入口。
     * @param inline true 返回 base64 data URI（首屏轮播要读像素做配色，canvas 需要同源）；
     *               false 返回本地 https URL，由 WebViewAssetLoader 流式读取，省掉 base64 的 33% 膨胀。
     */
    String coverUrl(String value, boolean inline) throws Exception {
        return coverUrl(value, inline, inline ? COVER_HERO_WIDTH : COVER_CARD_WIDTH);
    }

    String coverUrl(String value, boolean inline, int requestedWidth) throws Exception {
        return coverUrl(value, inline, requestedWidth, "", "");
    }

    String coverUrl(String value, boolean inline, int requestedWidth, String refreshKind, String refreshKey)
            throws Exception {
        int width = requestedWidth >= 600 ? COVER_HERO_WIDTH : COVER_CARD_WIDTH;
        File file = ensureCover(value, width, refreshKind, refreshKey);
        if (file == null) return "";
        if (inline) {
            try {
                byte[] bytes = java.nio.file.Files.readAllBytes(file.toPath());
                return "data:" + mimeOf(file.getName()) + ";base64," + Base64.encodeToString(bytes, Base64.NO_WRAP);
            } catch (java.io.IOException missing) {
                return "";
            }
        }
        return "https://appassets.androidplatform.net/cover/" + file.getName();
    }

    /** 供 WebViewAssetLoader 读取的封面文件；名字做白名单校验，避免路径穿越。 */
    File coverFile(String name) {
        if (name == null || !name.matches("[0-9a-f]{32}\\.(webp|gif|png|jpg)")) return null;
        File file = new File(coverDir, name);
        if (file.isFile()) CoverDiskCache.touch(file);
        return file.isFile() ? file : null;
    }

    InputStream openCover(String name) throws IOException {
        return CoverDiskCache.open(coverDir, name);
    }

    /** 缓存分区吃紧时系统会整个删掉 cache 子目录；每次读写前都要能自愈。 */
    private void ensureCoverDir() {
        if (!coverDir.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            coverDir.mkdirs();
        }
    }

    private long freeCacheBytes() {
        try {
            return coverDir.getUsableSpace();
        } catch (Exception error) {
            return Long.MAX_VALUE;
        }
    }

    private static String mimeOf(String name) {
        if (name.endsWith(".webp")) return "image/webp";
        if (name.endsWith(".gif")) return "image/gif";
        if (name.endsWith(".png")) return "image/png";
        return "image/jpeg";
    }

    private File ensureCover(String value, int width, String refreshKind, String refreshKey) throws Exception {
        ensureCoverDir();
        String original = profile.coverUrl(value);
        if (original.isEmpty()) {
            // blob:/data:/不在白名单 等无法取数或已被放行为空的情况：
            // 上层 UI 会回退到文字占位符，这里不再抛错，避免一张坏图卡死整屏。
            return null;
        }
        URL url = new URL(original);
        String path = url.getPath();
        String extension = path.substring(path.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
        if (profile.object("cover").optBoolean("checkExtension", true)
                && !Arrays.asList("jpg", "jpeg", "png", "webp", "gif").contains(extension)) {
            throw new IllegalArgumentException("不支持的封面格式");
        }
        String sourceKey = coverHash(profile.coverFingerprint + ":" + url.getHost() + path);
        String base = coverHash(profile.coverFingerprint + ":" + url.getHost() + path + ":w" + width);
        CoverLocator locator = coverLocator(original, refreshKind, refreshKey);
        File cached = cachedCover(base);
        if (cached != null) return cached;

        // 同一张图经常同时被 Hero(720) 和卡片(360)请求。共享一次下载结果，
        // 避免两个线程各自走完整网络回退；结果只短暂留在内存中供另一宽度复用。
        String preferred = preferCoverDelivery(original);
        byte[] decoded;
        if (preferred.equals(original)) {
            decoded = coverSource(original, sourceKey, locator);
        } else {
            decoded = raceCoverSources(
                    () -> coverSource(preferred, sourceKey, locator),
                    () -> coverSource(original, sourceKey, locator),
                    COVER_HEDGE_DELAY_MS, COVER_RACE_BUDGET_MS);
        }
        Object lock = COVER_WRITE_LOCKS[Math.floorMod(base.hashCode(), COVER_WRITE_LOCKS.length)];
        synchronized (lock) {
            File raced = cachedCover(base);
            if (raced != null) return raced;
            return writeCover(base, decoded, width);
        }
    }

    private File cachedCover(String base) {
        // 命中：同名不同扩展都算命中（转码后是 .webp，动图保留原扩展）。
        for (String suffix : new String[]{".webp", ".gif", ".png", ".jpg"}) {
            File hit = new File(coverDir, base + suffix);
            if (!hit.isFile()) continue;
            byte[] header = new byte[16];
            int read;
            try (java.io.FileInputStream input = new java.io.FileInputStream(hit)) {
                read = input.read(header);
            }
            catch (java.io.IOException missing) { continue; }
            if (!validImageHeader(header, read)) { CoverDiskCache.delete(hit); continue; }
            CoverDiskCache.touch(hit);
            return hit;
        }
        return null;
    }

    private CoverLocator coverLocator(String resolvedUrl, String refreshKind, String refreshKey) {
        if (refreshKind != null && refreshKey != null && !refreshKind.isEmpty() && !refreshKey.isEmpty()) {
            return new CoverLocator(refreshKind, refreshKey);
        }
        return COVER_LOCATORS.get(coverIdentity(resolvedUrl));
    }

    private void registerCoverLocator(String rawCover, String kind, String key) {
        if (rawCover == null || rawCover.isEmpty() || key == null || key.isEmpty()) return;
        try {
            String resolved = profile.coverUrl(rawCover);
            if (resolved.isEmpty()) return;
            COVER_LOCATORS.put(coverIdentity(resolved), new CoverLocator(kind, key));
            if (COVER_LOCATORS.size() > 4096) COVER_LOCATORS.clear();
        } catch (Exception ignored) { }
    }

    private static String coverIdentity(String resolvedUrl) {
        try {
            URL url = new URL(resolvedUrl);
            return url.getHost().toLowerCase(java.util.Locale.ROOT) + url.getPath();
        } catch (Exception ignored) {
            return resolvedUrl;
        }
    }

    private byte[] coverSource(String url, String sourceKey, CoverLocator locator) throws Exception {
        byte[] memory = cachedCoverSource(sourceKey);
        if (memory != null) return memory;
        String fetchKey = sourceKey + "@" + coverIdentity(url);
        CompletableFuture<byte[]> created = new CompletableFuture<>();
        CompletableFuture<byte[]> existing = COVER_FETCHES.putIfAbsent(fetchKey, created);
        if (existing != null) return existing.get();
        try {
            memory = cachedCoverSource(sourceKey);
            if (memory != null) {
                created.complete(memory);
                return memory;
            }
            byte[] decoded = fetchCoverDecodedWithRefresh(url, locator);
            rememberCoverSource(sourceKey, decoded);
            created.complete(decoded);
            return decoded;
        } catch (Exception error) {
            created.completeExceptionally(error);
            throw error;
        } finally {
            COVER_FETCHES.remove(fetchKey, created);
        }
    }

    static byte[] raceCoverSources(CoverSourceLoader preferred, CoverSourceLoader fallback,
                                   long hedgeDelayMs, long budgetMs) throws Exception {
        if (preferred == null) throw new IllegalArgumentException("缺少主封面加载器");
        if (fallback == null) throw new IllegalArgumentException("缺少备用封面加载器");
        if (budgetMs <= 0L) throw new IllegalArgumentException("封面竞速预算无效");

        ExecutorCompletionService<CoverAttempt> completion =
                new ExecutorCompletionService<>(COVER_ATTEMPT_EXECUTOR);
        ArrayList<Future<CoverAttempt>> active = new ArrayList<>(2);
        Exception failure = null;
        boolean fallbackStarted = false;
        long startedAt = android.os.SystemClock.elapsedRealtime();
        long deadline = startedAt + budgetMs;
        long hedgeAt = startedAt + Math.max(0L, hedgeDelayMs);
        active.add(completion.submit(() -> runCoverSource(preferred)));
        try {
            while (!active.isEmpty()) {
                long now = android.os.SystemClock.elapsedRealtime();
                if (now >= deadline) break;
                long waitMs = deadline - now;
                if (!fallbackStarted && hedgeAt < deadline) {
                    waitMs = Math.min(waitMs, Math.max(1L, hedgeAt - now));
                }
                Future<CoverAttempt> done = completion.poll(waitMs, TimeUnit.MILLISECONDS);
                if (done == null) {
                    if (!fallbackStarted && android.os.SystemClock.elapsedRealtime() >= hedgeAt) {
                        fallbackStarted = true;
                        active.add(completion.submit(() -> runCoverSource(fallback)));
                    }
                    continue;
                }
                active.remove(done);
                CoverAttempt outcome;
                try {
                    outcome = done.get();
                } catch (ExecutionException execution) {
                    Throwable cause = execution.getCause() == null ? execution : execution.getCause();
                    Exception error = cause instanceof Exception
                            ? (Exception) cause : new IOException("封面加载失败", cause);
                    outcome = new CoverAttempt(null, error);
                }
                if (outcome.bytes != null) {
                    cancelCoverAttempts(active);
                    return outcome.bytes;
                }
                Exception error = outcome.error == null
                        ? new IOException("封面加载失败") : outcome.error;
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
                if (!fallbackStarted) {
                    fallbackStarted = true;
                    active.add(completion.submit(() -> runCoverSource(fallback)));
                }
            }
        } catch (InterruptedException interrupted) {
            cancelCoverAttempts(active);
            Thread.currentThread().interrupt();
            throw interrupted;
        } finally {
            cancelCoverAttempts(active);
        }
        if (failure != null) throw failure;
        throw new IOException("封面请求超时");
    }

    private static CoverAttempt runCoverSource(CoverSourceLoader loader) {
        try {
            byte[] bytes = loader.load();
            if (bytes == null || bytes.length == 0) {
                return new CoverAttempt(null, new IOException("封面内容为空"));
            }
            return new CoverAttempt(bytes, null);
        } catch (Exception error) {
            return new CoverAttempt(null, error);
        }
    }

    private static void cancelCoverAttempts(ArrayList<Future<CoverAttempt>> active) {
        for (Future<CoverAttempt> future : active) future.cancel(true);
        active.clear();
    }

    private byte[] fetchCoverDecoded(String url) throws Exception {
        byte[] fetched = fetchCover(url);
        CoverProtocol cachedProtocol = COVER_PROTOCOLS.get(profile.origin);
        if (cachedProtocol != null && cachedProtocol.expiresAt > System.currentTimeMillis()) {
            try {
                byte[] decoded = decryptWithProtocol(fetched, cachedProtocol);
                if (validImage(decoded)) return decoded;
            } catch (Exception ignored) { }
        }
        String mode = profile.object("cover").optString("mode");
        if (validImage(fetched)) return fetched;
        if (!"plain".equals(mode)) {
            Cipher cipher = Cipher.getInstance(profile.object("cover").getString("transformation"));
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(profile.keyBytes("key"), "AES"),
                    new IvParameterSpec(profile.keyBytes("iv")));
            try {
                byte[] decoded = cipher.doFinal(fetched);
                repairConfiguredHeader(decoded);
                if (validImage(decoded)) return decoded;
            } catch (Exception ignored) { }
        }
        byte[] repaired = decodeWithRemoteProtocol(fetched);
        if (repaired != null) return repaired;
        throw new IllegalStateException("封面解密结果无效");
    }

    private byte[] decodeWithRemoteProtocol(byte[] fetched) {
        try {
            CoverProtocol protocol = coverProtocol(false);
            if (protocol == null) return null;
            byte[] decoded = decryptWithProtocol(fetched, protocol);
            if (validImage(decoded)) return decoded;
            if (COVER_PROTOCOLS.remove(profile.origin, protocol)) {
                protocol = coverProtocol(true);
                if (protocol == null) return null;
                decoded = decryptWithProtocol(fetched, protocol);
                if (validImage(decoded)) return decoded;
            }
        } catch (Exception ignored) { }
        return null;
    }

    private byte[] decryptWithProtocol(byte[] fetched, CoverProtocol protocol) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,
                new SecretKeySpec(protocol.key.getBytes(StandardCharsets.UTF_8), "AES"),
                new IvParameterSpec(protocol.iv.getBytes(StandardCharsets.UTF_8)));
        byte[] decoded = cipher.doFinal(fetched);
        repairConfiguredHeader(decoded);
        return decoded;
    }

    private CoverProtocol coverProtocol(boolean force) throws Exception {
        String origin = profile.origin;
        long now = System.currentTimeMillis();
        CoverProtocol cached = COVER_PROTOCOLS.get(origin);
        if (!force && cached != null && cached.expiresAt > now) return cached;
        if (cached != null && cached.expiresAt <= now) COVER_PROTOCOLS.remove(origin, cached);

        CompletableFuture<CoverProtocol> created = new CompletableFuture<>();
        CompletableFuture<CoverProtocol> existing = COVER_PROTOCOL_FETCHES.putIfAbsent(origin, created);
        if (existing != null) {
            try {
                return existing.get();
            } catch (ExecutionException failure) {
                Throwable cause = failure.getCause();
                if (cause instanceof Exception) throw (Exception) cause;
                throw new IOException("封面协议读取失败", cause);
            }
        }
        try {
            String route = profile.route("coverProtocol");
            if (route.isEmpty()) throw new IllegalStateException("当前站点未配置封面协议");
            byte[] script = fetchCover(origin + route);
            String[] pair = parseCoverProtocol(new String(script, StandardCharsets.UTF_8));
            if (pair == null) throw new IllegalStateException("封面协议已更新或无法解析");
            CoverProtocol protocol = new CoverProtocol(pair[0], pair[1],
                    System.currentTimeMillis() + COVER_PROTOCOL_TTL_MS);
            COVER_PROTOCOLS.put(origin, protocol);
            created.complete(protocol);
            return protocol;
        } catch (Exception error) {
            created.completeExceptionally(error);
            throw error;
        } finally {
            COVER_PROTOCOL_FETCHES.remove(origin, created);
        }
    }

    JSONObject coverFastConfig(boolean refresh) throws Exception {
        long now = System.currentTimeMillis();
        CoverProtocol protocol = COVER_PROTOCOLS.get(profile.origin);
        if (refresh) {
            protocol = coverProtocol(true);
        } else if (protocol == null || protocol.expiresAt <= now) {
            JSONObject cover = profile.object("cover");
            String key = cover.optString("key");
            String iv = cover.optString("iv");
            int keyBytes = key.getBytes(StandardCharsets.UTF_8).length;
            int ivBytes = iv.getBytes(StandardCharsets.UTF_8).length;
            if ((keyBytes == 16 || keyBytes == 24 || keyBytes == 32) && ivBytes == 16) {
                protocol = new CoverProtocol(key, iv, now + 30_000L);
            } else {
                protocol = coverProtocol(false);
            }
            warmCoverProtocol();
        }

        JSONObject result = new JSONObject();
        result.put("key", protocol.key);
        result.put("iv", protocol.iv);
        result.put("origin", profile.origin);
        CoverDelivery delivery = latestCoverDelivery;
        if (delivery != null && delivery.expiresAt > now) {
            result.put("origin", delivery.pageOrigin);
            result.put("webpBase", delivery.base);
            result.put("webpHosts", delivery.hosts);
        } else {
            result.put("webpBase", "");
            result.put("webpHosts", new JSONArray());
        }
        return result;
    }

    static String[] parseCoverProtocol(String script) {
        if (script == null || script.isEmpty()) return null;
        try {
            java.util.regex.Matcher object = java.util.regex.Pattern.compile(
                    "CryptoImageProtocol\\s*=\\s*Object\\.freeze\\(\\s*(\\{[\\s\\S]*?\\})\\s*\\)")
                    .matcher(script);
            if (!object.find()) return null;
            JSONObject config = new JSONObject(object.group(1));
            if (!config.optBoolean("decryptEnabled", false)) return null;
            String key = config.optString("decryptKey");
            String iv = config.optString("decryptIV");
            int keyBytes = key.getBytes(StandardCharsets.UTF_8).length;
            int ivBytes = iv.getBytes(StandardCharsets.UTF_8).length;
            if (!(keyBytes == 16 || keyBytes == 24 || keyBytes == 32) || ivBytes != 16) return null;
            return new String[]{key, iv};
        } catch (Exception ignored) {
            return null;
        }
    }

    private byte[] fetchCoverDecodedWithRefresh(String url, CoverLocator locator) throws Exception {
        try {
            return fetchCoverDecoded(url);
        } catch (CoverHttpException expired) {
            if (locator == null) throw new IOException("封面签名失效，缺少可刷新来源", expired);
            String refreshed = refreshCoverUrl(locator);
            if (refreshed == null || refreshed.isEmpty() || refreshed.equals(url)) {
                throw new IOException("封面签名刷新未返回新地址", expired);
            }
            try {
                return fetchCoverDecoded(refreshed);
            } catch (CoverHttpException second) {
                throw new IOException("封面签名刷新后仍失效（" + second.status + "）", second);
            }
        }
    }

    private String refreshCoverUrl(CoverLocator locator) throws Exception {
        String refreshKey = locator.kind + ":" + locator.key;
        return coordinateCoverRefresh(refreshKey, () -> {
            String refreshed;
            if ("detail".equals(locator.kind)) {
                refreshed = workCoverUrl(locator.key);
            } else if ("topic".equals(locator.kind)) {
                refreshed = topicCover(locator.key);
            } else {
                throw new IllegalArgumentException("不支持的封面刷新类型");
            }
            if (refreshed == null || refreshed.isEmpty()) {
                throw new IllegalStateException("内容页未返回新封面地址");
            }
            refreshed = profile.coverUrl(refreshed);
            if (refreshed.isEmpty()) throw new IllegalStateException("内容页返回的封面地址无效");
            return refreshed;
        });
    }

    interface CoverRefreshLoader {
        String load() throws Exception;
    }

    static String coordinateCoverRefresh(String refreshKey, CoverRefreshLoader loader) throws Exception {
        long now = System.currentTimeMillis();
        RefreshedCover cached = COVER_REFRESH_RESULTS.get(refreshKey);
        if (cached != null && cached.expiresAt > now) return cached.url;
        if (cached != null) COVER_REFRESH_RESULTS.remove(refreshKey, cached);
        RefreshFailure failed = COVER_REFRESH_FAILURES.get(refreshKey);
        if (failed != null && failed.expiresAt > now) throw new IOException(failed.message);
        if (failed != null) COVER_REFRESH_FAILURES.remove(refreshKey, failed);

        CompletableFuture<String> created = new CompletableFuture<>();
        CompletableFuture<String> existing = COVER_REFRESH_INFLIGHT.putIfAbsent(refreshKey, created);
        if (existing != null) return awaitCoverRefresh(existing);
        boolean acquired = false;
        try {
            COVER_REFRESH_PERMITS.acquire();
            acquired = true;
            now = System.currentTimeMillis();
            cached = COVER_REFRESH_RESULTS.get(refreshKey);
            if (cached != null && cached.expiresAt > now) {
                created.complete(cached.url);
                return cached.url;
            }
            failed = COVER_REFRESH_FAILURES.get(refreshKey);
            if (failed != null && failed.expiresAt > now) throw new IOException(failed.message);

            String refreshed = loader.load();
            if (refreshed == null || refreshed.isEmpty()) {
                throw new IllegalStateException("封面签名刷新未返回新地址");
            }
            long expiresAt = System.currentTimeMillis() + COVER_REFRESH_SUCCESS_TTL_MS;
            COVER_REFRESH_RESULTS.put(refreshKey, new RefreshedCover(refreshed, expiresAt));
            COVER_REFRESH_FAILURES.remove(refreshKey);
            created.complete(refreshed);
            return refreshed;
        } catch (Exception error) {
            if (!(error instanceof IllegalArgumentException) && !(error instanceof InterruptedException)) {
                COVER_REFRESH_FAILURES.put(refreshKey, new RefreshFailure(
                        error.getMessage() == null ? "封面签名刷新失败" : error.getMessage(),
                        System.currentTimeMillis() + COVER_REFRESH_FAILURE_MS));
            }
            created.completeExceptionally(error);
            throw error;
        } finally {
            if (acquired) COVER_REFRESH_PERMITS.release();
            COVER_REFRESH_INFLIGHT.remove(refreshKey, created);
        }
    }

    private static String awaitCoverRefresh(CompletableFuture<String> future) throws Exception {
        try {
            return future.get();
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException("封面签名刷新失败", cause);
        }
    }

    private String topicCover(String slug) throws Exception {
        JSONArray items = topics().optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && slug.equals(item.optString("slug"))) return item.optString("cover");
        }
        return "";
    }

    /**
     * 封面 CDN 是独立静态资源域名，不应该复用页面的 25 秒三级回退。
     * 这里只走快路径：原生 HTTP → Cronet，单次 5 秒上限，绝不排队等 WebView。
     */
    private byte[] fetchCover(String url) throws Exception {
        URL parsed = new URL(url);
        if (!"https".equals(parsed.getProtocol())) throw new IllegalArgumentException("仅支持 HTTPS");
        long deadline = android.os.SystemClock.elapsedRealtime() + COVER_TOTAL_BUDGET_MS;
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("封面请求已取消");
        String host = parsed.getHost();

        // 图片 CDN 普遍启用 HTTP/2 与浏览器 TLS 指纹。Cronet 可直接复用连接，
        // 比每张图先等一次 Java 连接超时再回退快一个数量级。
        try {
            CronetFetcher.Response response = CronetFetcher.get(appContext)
                    .fetch(url, profileHeaders(), COVER_CRONET_TIMEOUT_MS);
            if (response.status == 403 || response.status == 410) throw new CoverHttpException(response.status);
            if (response.status < 200 || response.status >= 300) {
                throw new IllegalStateException("封面请求失败（" + response.status + "）");
            }
            try {
                String finalHost = new URL(response.finalUrl).getHost();
                if (finalHost != null && !finalHost.equals(host)) {
                    noteResolution(appContext, url, response.finalUrl);
                }
            } catch (Exception ignored) { }
            return response.body;
        } catch (CoverHttpException expired) {
            throw expired;
        } catch (IllegalStateException httpError) {
            throw httpError;
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception ignored) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("封面请求已取消");
        }

        long remaining = deadline - android.os.SystemClock.elapsedRealtime();
        if (remaining < 900) throw new IOException("封面请求超时");
        int connect = (int) Math.min(COVER_CONNECT_MS, Math.max(450, remaining / 2));
        int read = (int) Math.max(450, Math.min(COVER_READ_MS, remaining - connect));
        String mapped = RESOLVED_HOSTS.get(host);
        if (mapped != null && !mapped.equals(host)) {
            try { return nativeCoverFetch(rewriteHost(parsed, mapped), connect, read); }
            catch (CoverHttpException expired) { throw expired; }
            catch (Exception error) {
                RESOLVED_HOSTS.remove(host, mapped);
                if (mappingStore != null) mappingStore.edit().remove(host).apply();
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("封面请求已取消");
            }
        }
        return nativeCoverFetch(parsed, connect, read);
    }

    private byte[] nativeCoverFetch(URL parsed, int connectMs, int readMs) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) parsed.openConnection();
        connection.setConnectTimeout(connectMs);
        connection.setReadTimeout(readMs);
        for (java.util.Map.Entry<String, String> header : profileHeaders().entrySet()) {
            connection.setRequestProperty(header.getKey(), header.getValue());
        }
        connection.setUseCaches(false);
        try {
            int status = connection.getResponseCode();
            if (status == 403 || status == 410) throw new CoverHttpException(status);
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("封面请求失败（" + status + "）");
            }
            try (InputStream stream = connection.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = stream.read(buffer)) != -1) bytes.write(buffer, 0, count);
                return bytes.toByteArray();
            }
        } catch (CoverHttpException expired) {
            throw expired;
        } catch (IOException error) {
            throw new IOException("封面连接失败", error);
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] cachedCoverSource(String key) {
        synchronized (COVER_SOURCE_CACHE) {
            CachedCoverSource entry = COVER_SOURCE_CACHE.get(key);
            if (entry == null) return null;
            if (entry.expiresAt < System.currentTimeMillis()) {
                COVER_SOURCE_CACHE.remove(key);
                coverSourceCacheBytes -= entry.bytes.length;
                return null;
            }
            return entry.bytes;
        }
    }

    private static void rememberCoverSource(String key, byte[] bytes) {
        synchronized (COVER_SOURCE_CACHE) {
            CachedCoverSource previous = COVER_SOURCE_CACHE.remove(key);
            if (previous != null) coverSourceCacheBytes -= previous.bytes.length;
            COVER_SOURCE_CACHE.put(key, new CachedCoverSource(bytes, System.currentTimeMillis() + COVER_SOURCE_TTL_MS));
            coverSourceCacheBytes += bytes.length;
            java.util.Iterator<Map.Entry<String, CachedCoverSource>> iterator =
                    COVER_SOURCE_CACHE.entrySet().iterator();
            while (coverSourceCacheBytes > COVER_SOURCE_MAX_BYTES && iterator.hasNext()) {
                Map.Entry<String, CachedCoverSource> oldest = iterator.next();
                coverSourceCacheBytes -= oldest.getValue().bytes.length;
                iterator.remove();
            }
        }
    }

    private static String coverHash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder key = new StringBuilder();
            for (int i = 0; i < 16; i++) key.append(String.format("%02x", hash[i] & 0xff));
            return key.toString();
        } catch (Exception error) {
            return String.format(java.util.Locale.ROOT, "%032x", (long) value.hashCode());
        }
    }

    /** 首屏只落盘解密后的原图，WebP 缩略图在后台生成，避免压缩阻塞图片显示。 */
    private File writeCover(String base, byte[] raw, int width) throws Exception {
        if (raw == null || raw.length < 16) throw new IllegalArgumentException("封面数据为空");
        boolean gif = raw.length > 3 && raw[0] == 'G' && raw[1] == 'I' && raw[2] == 'F';
        String suffix = gif ? ".gif"
                : raw[0] == (byte) 0x89 ? ".png"
                : raw[0] == (byte) 0xff ? ".jpg"
                : raw.length > 11 && raw[0] == 'R' && raw[1] == 'I' && raw[2] == 'F' && raw[3] == 'F'
                        && raw[8] == 'W' && raw[9] == 'E' && raw[10] == 'B' && raw[11] == 'P'
                ? ".webp" : "";
        if (suffix.isEmpty()) throw new IllegalArgumentException("封面格式无效");
        File file = new File(coverDir, base + suffix);
        if (!writeCoverBytes(file, raw)) return null;
        if (!gif && !".webp".equals(suffix)) scheduleCoverOptimization(base, raw, width);
        return file;
    }

    private void scheduleCoverOptimization(String base, byte[] raw, int width) {
        if (!COVER_OPTIMIZE_PERMITS.tryAcquire()) return;
        if (!COVER_OPTIMIZATIONS.add(base)) {
            COVER_OPTIMIZE_PERMITS.release();
            return;
        }
        try {
            COVER_OPTIMIZER.execute(() -> {
                try {
                    optimizeCoverToWebp(base, raw, width);
                } catch (Throwable ignored) {
                } finally {
                    COVER_OPTIMIZATIONS.remove(base);
                    COVER_OPTIMIZE_PERMITS.release();
                }
            });
        } catch (RuntimeException error) {
            COVER_OPTIMIZATIONS.remove(base);
            COVER_OPTIMIZE_PERMITS.release();
        }
    }

    private void optimizeCoverToWebp(String base, byte[] raw, int width) throws Exception {
        File optimized = new File(coverDir, base + ".webp");
        if (optimized.isFile()) return;
        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
        if (bounds.outWidth <= 0) return;
        int sample = 1;
        while (bounds.outWidth / (sample * 2) > width) sample *= 2;
        android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
        options.inSampleSize = sample;
        android.graphics.Bitmap bitmap = android.graphics.BitmapFactory
                .decodeByteArray(raw, 0, raw.length, options);
        if (bitmap == null) return;
        if (bitmap.getWidth() > width) {
            int height = Math.max(1, Math.round(bitmap.getHeight() * width / (float) bitmap.getWidth()));
            android.graphics.Bitmap scaled = android.graphics.Bitmap
                    .createScaledBitmap(bitmap, width, height, true);
            if (scaled != bitmap) bitmap.recycle();
            bitmap = scaled;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        bitmap.compress(android.graphics.Bitmap.CompressFormat.WEBP, 82, out);
        bitmap.recycle();
        byte[] encoded = out.toByteArray();
        if (encoded.length > 0 && encoded.length < raw.length) writeCoverBytes(optimized, encoded);
    }

    /**
     * 写封面。缓存分区被写满时系统会清空 cache 目录，这里重建目录并释放自己占的视频缓存后重试一次；
     * 仍然失败就返回 false，让 UI 走文字占位，不再反复抛 ENOENT。
     */
    private boolean writeCoverBytes(File file, byte[] bytes) {
        for (int attempt = 0; attempt < 2; attempt++) {
            ensureCoverDir();
            try {
                if (CoverDiskCache.write(coverDir, file, bytes)) return true;
                if (attempt == 1) return false;
            } catch (java.io.IOException error) {
                if (attempt == 1) return false;
                if (freeCacheBytes() < 128L * 1024 * 1024) {
                    try { VideoPlaybackCache.clear(appContext); }
                    catch (Exception ignored) { }
                }
            }
        }
        return false;
    }

    private static void deleteTree(File target) {
        if (target == null || !target.exists()) return;
        File[] children = target.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        //noinspection ResultOfMethodCallIgnored
        target.delete();
    }

    private boolean repairConfiguredHeader(byte[] bytes) throws Exception {
        boolean repaired = "legacy-xor".equals(profile.object("cover").optString("headerRepair")) && repairCoverHeader(bytes);
        boolean patched = profile.patchHeader(bytes);
        return repaired || patched;
    }

    private static boolean repairCoverHeader(byte[] bytes) {
        // Current CDN payloads differ from the valid Windows cache at byte offset 6 by XOR 0x0E.
        // Check the surrounding format signature so an already-normalized cache is not changed twice.
        if (bytes.length < 12) return false;
        boolean png = bytes[0] == (byte) 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G' &&
                bytes[4] == 0x0d && bytes[5] == 0x0a && bytes[6] == 0x14 && bytes[7] == 0x0a;
        boolean jpeg = bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xd8 && bytes[2] == (byte) 0xff;
        boolean jfif = jpeg && bytes[3] == (byte) 0xe0 && bytes[6] == 'D' &&
                bytes[7] == 'F' && bytes[8] == 'I' && bytes[9] == 'F' && bytes[10] == 0;
        boolean dqt = jpeg && bytes[3] == (byte) 0xdb && (bytes[6] & 0xfc) == 0x0c;
        boolean exif = jpeg && bytes[3] == (byte) 0xe1 && bytes[6] == 'K' &&
                bytes[7] == 'x' && bytes[8] == 'i' && bytes[9] == 'f';
        boolean icc = jpeg && bytes[3] == (byte) 0xe2 && bytes[6] == 'G' &&
                bytes[7] == 'C' && bytes[8] == 'C' && bytes[9] == '_';
        if (!(png || jfif || dqt || exif || icc)) return false;
        bytes[6] ^= 0x0e;
        return true;
    }

    private static boolean validImage(byte[] bytes) {
        return validImageHeader(bytes, bytes.length);
    }

    private static boolean validImageHeader(byte[] bytes, int length) {
        if (length < 16 || bytes.length < 16) return false;
        return (bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xd8) ||
                (bytes[0] == (byte) 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G' &&
                        bytes[4] == 0x0d && bytes[5] == 0x0a && bytes[6] == 0x1a && bytes[7] == 0x0a) ||
                (bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F' &&
                        bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') ||
                (bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F');
    }

    long coversSize() {
        return CoverDiskCache.size(coverDir);
    }

    void clearCovers() {
        CoverDiskCache.clear(coverDir);
        COVER_FETCHES.clear();
        COVER_REFRESH_INFLIGHT.clear();
        COVER_REFRESH_RESULTS.clear();
        COVER_REFRESH_FAILURES.clear();
        synchronized (COVER_SOURCE_CACHE) {
            COVER_SOURCE_CACHE.clear();
            coverSourceCacheBytes = 0;
        }
    }
}
