package top.tobyprime.mcedia_mtv_plugin.bilibili;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 服务端 B 站多 P 视频解析与缓存服务。
 * <p>
 * 特性：
 * 1. 独立守护线程池异步请求（绝不阻塞 Paper/Folia 主线程或区域线程）；
 * 2. 自动获取并缓存 buvid3/buvid4 设备指纹（支持 config.yml 可选配置 Cookie）；
 * 3. 多端点降级：/x/web-interface/view -> 刷新 buvid 重试 -> /x/player/pagelist -> WBI /x/web-interface/wbi/view；
 * 4. 支持接收客户端住宅 IP 上报的分 P 元数据（彻底绕开云服务器机房 IP 412 风控）；
 * 5. LRU + TTL 缓存与并发去重，插件卸载时即时关闭。
 */
public final class BilibiliMultiPartService {
    private static final Logger LOGGER = LoggerFactory.getLogger(BilibiliMultiPartService.class);

    public static final int MAX_IMPORT_PARTS = 500;

    private static final long VIEW_CACHE_TTL_MS = 10 * 60_000L;
    private static final int VIEW_CACHE_MAX_SIZE = 256;
    private static final long SHORT_URL_CACHE_TTL_MS = 30 * 60_000L;
    private static final int SHORT_URL_CACHE_MAX_SIZE = 128;

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5L);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8L);
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    private static final String FINGER_SPI_API = "https://api.bilibili.com/x/frontend/finger/spi";
    private static final String NAV_API = "https://api.bilibili.com/x/web-interface/nav";

    private static final int[] MIXIN_KEY_ENC_TAB = {
            46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
            27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
    };

    private static final Pattern BVID_PATTERN = Pattern.compile("(BV[a-zA-Z0-9]{6,})");
    private static final Pattern PAGE_PARAM_PATTERN = Pattern.compile("[?&]p=(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern B23_SHORT_URL_PATTERN = Pattern.compile(
            "https?://(?:[\\w-]+\\.)?b23\\.tv/\\S+", Pattern.CASE_INSENSITIVE);
    private static final Pattern LIVE_OR_BANGUMI_PATTERN = Pattern.compile(
            "(?:live\\.bilibili\\.com/|bilibili\\.com/bangumi/play/)", Pattern.CASE_INSENSITIVE);

    public record PartInfo(int page, long cid, String partTitle, int durationSec) {
        public String formattedDuration() {
            int sec = Math.max(0, durationSec);
            int hours = sec / 3600;
            int minutes = (sec % 3600) / 60;
            int seconds = sec % 60;
            if (hours > 0) {
                return String.format("%d:%02d:%02d", hours, minutes, seconds);
            }
            return String.format("%d:%02d", minutes, seconds);
        }

        public String displayLabel() {
            if (partTitle == null || partTitle.isBlank()) {
                return "P" + page;
            }
            return "P" + page + " " + partTitle;
        }
    }

    public record VideoPartsInfo(String bvid, String title, String owner, List<PartInfo> parts, long fetchedAtMs) {
        public VideoPartsInfo {
            parts = parts == null ? List.of() : List.copyOf(parts);
        }

        public int totalPages() {
            return parts.size();
        }

        public boolean isMultiPart() {
            return parts.size() > 1;
        }

        public PartInfo partAt(int pageNumber) {
            if (parts.isEmpty()) {
                return null;
            }
            for (var part : parts) {
                if (part.page() == pageNumber) {
                    return part;
                }
            }
            int idx = Math.max(0, Math.min(pageNumber - 1, parts.size() - 1));
            return parts.get(idx);
        }

        public String partUrl(int pageNumber) {
            int clamped = Math.max(1, Math.min(pageNumber, Math.max(1, parts.size())));
            return buildPartUrl(bvid, clamped);
        }

        public List<String> allPartUrls() {
            int limit = Math.min(parts.size(), MAX_IMPORT_PARTS);
            var urls = new ArrayList<String>(limit);
            for (int i = 0; i < limit; i++) {
                urls.add(buildPartUrl(bvid, parts.get(i).page()));
            }
            return urls;
        }
    }

    private record CachedShortUrl(String resolvedUrl, long fetchedAtMs) {
    }

    @FunctionalInterface
    public interface HttpFetcher {
        HttpResponse<String> get(URI uri, String cookie) throws Exception;
    }

    @FunctionalInterface
    public interface RedirectResolver {
        String resolve(String shortUrl) throws Exception;
    }

    private final ExecutorService executor;
    private final HttpClient httpClient;
    private final HttpFetcher httpFetcher;
    private final RedirectResolver redirectResolver;
    private final Map<String, VideoPartsInfo> viewCache;
    private final Map<String, CachedShortUrl> shortUrlCache;
    private final ConcurrentHashMap<String, CompletableFuture<VideoPartsInfo>> inFlight = new ConcurrentHashMap<>();
    private final Object buvidLock = new Object();
    private final Object wbiLock = new Object();

    private volatile String configuredCookie = "";
    private volatile String buvid3;
    private volatile String buvid4;
    private volatile String wbiMixinKey;
    private volatile long wbiMixinDay = -1L;
    private volatile Consumer<String> partsUpdatedListener = bvid -> {};
    private volatile boolean closed;

    public BilibiliMultiPartService() {
        this("");
    }

    public BilibiliMultiPartService(String configuredCookie) {
        this.configuredCookie = configuredCookie == null ? "" : configuredCookie.trim();
        var threadCounter = new AtomicInteger(1);
        this.executor = Executors.newFixedThreadPool(2, runnable -> {
            var thread = new Thread(runnable, "McediaMTV-BiliParts-" + threadCounter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        });
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .executor(executor)
                .build();
        this.httpFetcher = this::defaultFetch;
        this.redirectResolver = this::defaultResolveRedirect;
        this.viewCache = createLruMap(VIEW_CACHE_MAX_SIZE);
        this.shortUrlCache = createLruMap(SHORT_URL_CACHE_MAX_SIZE);
    }

    /** 仅供单元测试注入假网络传输。 */
    BilibiliMultiPartService(HttpFetcher httpFetcher, RedirectResolver redirectResolver) {
        this.executor = Executors.newSingleThreadExecutor(r -> {
            var t = new Thread(r, "McediaMTV-BiliParts-Test");
            t.setDaemon(true);
            return t;
        });
        this.httpClient = null;
        this.httpFetcher = httpFetcher;
        this.redirectResolver = redirectResolver;
        this.viewCache = createLruMap(VIEW_CACHE_MAX_SIZE);
        this.shortUrlCache = createLruMap(SHORT_URL_CACHE_MAX_SIZE);
    }

    private static <K, V> Map<K, V> createLruMap(int maxSize) {
        return Collections.synchronizedMap(new LinkedHashMap<>(32, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > maxSize;
            }
        });
    }

    public void setConfiguredCookie(String cookie) {
        this.configuredCookie = cookie == null ? "" : cookie.trim();
    }

    public void setPartsUpdatedListener(Consumer<String> listener) {
        this.partsUpdatedListener = listener == null ? bvid -> {} : listener;
    }

    // ─────────────────────────────────────────────────────────
    //  Pure URL utilities
    // ─────────────────────────────────────────────────────────

    public static String extractBvid(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }
        if (LIVE_OR_BANGUMI_PATTERN.matcher(input).find()) {
            return null;
        }
        var matcher = BVID_PATTERN.matcher(input);
        return matcher.find() ? matcher.group(1) : null;
    }

    public static String extractB23ShortUrl(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }
        var matcher = B23_SHORT_URL_PATTERN.matcher(input);
        return matcher.find() ? matcher.group() : null;
    }

    public static boolean isB23ShortUrl(String input) {
        return extractB23ShortUrl(input) != null;
    }

    public static boolean isSupportedBilibiliVideoInput(String input) {
        return extractBvid(input) != null || isB23ShortUrl(input);
    }

    public static int parsePageNumber(String input) {
        if (input == null || input.isBlank()) {
            return 1;
        }
        var matcher = PAGE_PARAM_PATTERN.matcher(input);
        if (matcher.find()) {
            try {
                return Math.max(1, Integer.parseInt(matcher.group(1)));
            } catch (NumberFormatException ignored) {
                return 1;
            }
        }
        return 1;
    }

    public static boolean hasExplicitPageNumber(String input) {
        return input != null && PAGE_PARAM_PATTERN.matcher(input).find();
    }

    public static String buildPartUrl(String bvid, int page) {
        return "https://www.bilibili.com/video/" + bvid + "?p=" + Math.max(1, page);
    }

    /** 判断两条 URL 是否指向同一个 B 站视频的同一个分 P。 */
    public static boolean sameVideoPart(String urlA, String urlB) {
        String bvidA = extractBvid(urlA);
        String bvidB = extractBvid(urlB);
        if (bvidA == null || bvidB == null) {
            return false;
        }
        return bvidA.equals(bvidB) && parsePageNumber(urlA) == parsePageNumber(urlB);
    }

    /** 生成适合 GUI 显示的 B 站链接摘要；非 B 站视频返回 null，由调用方回退到默认截断。 */
    public String summarizeBilibiliUrl(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String resolvedUrl = resolveCachedShortUrl(url);
        String bvid = extractBvid(resolvedUrl);
        if (bvid == null) {
            return null;
        }
        int page = parsePageNumber(resolvedUrl);
        VideoPartsInfo cached = getCachedByBvid(bvid);
        return formatSummary(bvid, page, hasExplicitPageNumber(resolvedUrl), cached);
    }

    public static String formatSummary(String bvid, int page, boolean hasExplicitPage, VideoPartsInfo info) {
        if (info != null && bvid.equals(info.bvid())) {
            if (info.isMultiPart()) {
                var part = info.partAt(page);
                int effectivePage = part != null ? part.page() : page;
                String partTitle = part != null ? part.partTitle() : "";
                if (partTitle != null && !partTitle.isBlank()) {
                    return "P" + effectivePage + "/" + info.totalPages() + " " + partTitle;
                }
                return "P" + effectivePage + "/" + info.totalPages() + " " + info.title();
            }
            if (info.title() != null && !info.title().isBlank()) {
                return info.title();
            }
        }
        return hasExplicitPage ? bvid + " P" + page : bvid;
    }

    // ─────────────────────────────────────────────────────────
    //  Cache, Client Relay & Async API
    // ─────────────────────────────────────────────────────────

    /**
     * 接收客户端（住宅 IP）上报的 B 站分 P 元数据并写入服务端缓存。
     * 仅在缓存中尚无该 BV 或上报的分 P 更完整时覆盖，彻底规避云服务器 IP 的 412 限流。
     */
    public boolean acceptClientReportedParts(VideoPartsInfo reported) {
        if (closed || reported == null || reported.bvid() == null || reported.parts().isEmpty()) {
            return false;
        }
        String bvid = extractBvid(reported.bvid());
        if (bvid == null || !bvid.equals(reported.bvid())) {
            return false;
        }
        VideoPartsInfo existing = getCachedByBvid(bvid);
        // If existing already has rich metadata (title != bvid) and >= part count, keep fresher/richer copy
        if (existing != null
                && existing.totalPages() >= reported.totalPages()
                && !bvid.equals(existing.title())
                && System.currentTimeMillis() - existing.fetchedAtMs() < 60_000L) {
            return false;
        }
        VideoPartsInfo normalized = new VideoPartsInfo(
                bvid,
                reported.title() == null || reported.title().isBlank() ? bvid : reported.title().trim(),
                reported.owner() == null ? "" : reported.owner().trim(),
                reported.parts(),
                System.currentTimeMillis()
        );
        viewCache.put(bvid, normalized);
        LOGGER.debug("Cached client-reported Bilibili parts: bvid={}, parts={}", bvid, normalized.totalPages());
        partsUpdatedListener.accept(bvid);
        return true;
    }

    public VideoPartsInfo getCached(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String resolvedUrl = resolveCachedShortUrl(url);
        String bvid = extractBvid(resolvedUrl);
        if (bvid == null) {
            return null;
        }
        return getCachedByBvid(bvid);
    }

    public int resolveCurrentPageNumber(String url) {
        if (url == null || url.isBlank()) {
            return 1;
        }
        return parsePageNumber(resolveCachedShortUrl(url));
    }

    public String resolveBvidSync(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        return extractBvid(resolveCachedShortUrl(url));
    }

    private String resolveCachedShortUrl(String url) {
        String shortUrl = extractB23ShortUrl(url);
        if (shortUrl == null) {
            return url;
        }
        CachedShortUrl cached = shortUrlCache.get(shortUrl);
        if (cached != null && System.currentTimeMillis() - cached.fetchedAtMs() <= SHORT_URL_CACHE_TTL_MS) {
            return cached.resolvedUrl();
        }
        return url;
    }

    private VideoPartsInfo getCachedByBvid(String bvid) {
        VideoPartsInfo cached = viewCache.get(bvid);
        if (cached == null) {
            return null;
        }
        if (System.currentTimeMillis() - cached.fetchedAtMs() > VIEW_CACHE_TTL_MS) {
            viewCache.remove(bvid);
            return null;
        }
        return cached;
    }

    /** 静默预拉取分 P 信息以预热缓存（不会抛异常）。 */
    public void prefetch(String url) {
        if (closed || !isSupportedBilibiliVideoInput(url)) {
            return;
        }
        fetchPartsAsync(url).exceptionally(ex -> null);
    }

    /** 异步拉取 B 站视频的分 P 列表；相同 BV 的并发请求自动去重。 */
    public CompletableFuture<VideoPartsInfo> fetchPartsAsync(String url) {
        if (closed) {
            return CompletableFuture.failedFuture(new IllegalStateException("服务已关闭"));
        }
        if (url == null || url.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("当前未播放任何链接"));
        }

        String directBvid = extractBvid(resolveCachedShortUrl(url));
        if (directBvid != null) {
            return fetchByBvidAsync(directBvid);
        }

        String shortUrl = extractB23ShortUrl(url);
        if (shortUrl == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("当前链接不是 B 站普通视频（仅支持 BV / b23.tv 视频分P）"));
        }

        return CompletableFuture.supplyAsync(() -> {
            try {
                String resolved = redirectResolver.resolve(shortUrl);
                if (resolved != null && !resolved.isBlank()) {
                    shortUrlCache.put(shortUrl, new CachedShortUrl(resolved, System.currentTimeMillis()));
                }
                String bvid = extractBvid(resolved);
                if (bvid == null) {
                    throw new IllegalArgumentException("短链未指向 B 站普通视频（可能是直播或番剧）");
                }
                return bvid;
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("解析 b23.tv 短链失败: " + e.getMessage(), e);
            }
        }, executor).thenCompose(this::fetchByBvidAsync);
    }

    public CompletableFuture<VideoPartsInfo> fetchByBvidAsync(String bvid) {
        if (closed) {
            return CompletableFuture.failedFuture(new IllegalStateException("服务已关闭"));
        }
        if (bvid == null || bvid.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("无效的 BV 号"));
        }

        VideoPartsInfo cached = getCachedByBvid(bvid);
        if (cached != null) {
            return CompletableFuture.completedFuture(cached);
        }

        return inFlight.computeIfAbsent(bvid, key -> {
            CompletableFuture<VideoPartsInfo> future = CompletableFuture.supplyAsync(() -> fetchWithFallback(key), executor);
            future.whenComplete((res, err) -> inFlight.remove(key, future));
            return future;
        });
    }

    private VideoPartsInfo fetchWithFallback(String bvid) {
        // Re-check cache in case a client report arrived while queued
        VideoPartsInfo alreadyCached = getCachedByBvid(bvid);
        if (alreadyCached != null) {
            return alreadyCached;
        }

        String cookie = buildCombinedCookie(false);
        Exception lastError = null;
        boolean hit412 = false;

        // Attempt 1: /x/web-interface/view (with buvid3/buvid4 + optional configured cookie)
        try {
            URI viewUri = URI.create("https://api.bilibili.com/x/web-interface/view?bvid=" + bvid);
            HttpResponse<String> response = httpFetcher.get(viewUri, cookie);
            if (isRiskControl(response)) {
                hit412 = true;
                String refreshed = buildCombinedCookie(true);
                if (!refreshed.isBlank() && !refreshed.equals(cookie)) {
                    cookie = refreshed;
                    response = httpFetcher.get(viewUri, cookie);
                }
            }
            if (!isRiskControl(response) && response.statusCode() / 100 == 2) {
                VideoPartsInfo parsed = parseViewResponse(response.body(), System.currentTimeMillis());
                viewCache.put(parsed.bvid(), parsed);
                return parsed;
            }
            if (isRiskControl(response)) {
                hit412 = true;
            } else {
                lastError = new IllegalStateException("B站接口返回 HTTP " + response.statusCode());
            }
        } catch (Exception e) {
            lastError = e;
        }

        // Attempt 2: Lightweight /x/player/pagelist (frequently succeeds even when /view 412s on cloud IPs)
        try {
            URI pagelistUri = URI.create("https://api.bilibili.com/x/player/pagelist?bvid=" + bvid + "&jsonp=jsonp");
            HttpResponse<String> response = httpFetcher.get(pagelistUri, cookie);
            if (!isRiskControl(response) && response.statusCode() / 100 == 2) {
                VideoPartsInfo parsed = parsePagelistResponse(bvid, response.body(), System.currentTimeMillis());
                viewCache.put(parsed.bvid(), parsed);
                return parsed;
            }
            if (isRiskControl(response)) {
                hit412 = true;
            }
        } catch (Exception e) {
            if (lastError == null) {
                lastError = e;
            }
        }

        // Attempt 3: WBI-signed /x/web-interface/wbi/view
        try {
            String signedQuery = signWbiQuery(bvid, cookie);
            if (signedQuery != null) {
                URI wbiUri = URI.create("https://api.bilibili.com/x/web-interface/wbi/view?" + signedQuery);
                HttpResponse<String> response = httpFetcher.get(wbiUri, cookie);
                if (!isRiskControl(response) && response.statusCode() / 100 == 2) {
                    VideoPartsInfo parsed = parseViewResponse(response.body(), System.currentTimeMillis());
                    viewCache.put(parsed.bvid(), parsed);
                    return parsed;
                }
                if (isRiskControl(response)) {
                    hit412 = true;
                }
            }
        } catch (Exception e) {
            if (lastError == null) {
                lastError = e;
            }
        }

        // Final check: client report may have arrived while server attempts were in flight
        VideoPartsInfo clientReported = getCachedByBvid(bvid);
        if (clientReported != null) {
            return clientReported;
        }

        if (hit412) {
            throw new IllegalStateException("B站对当前服务器IP限流(412)");
        }
        if (lastError instanceof RuntimeException re) {
            throw re;
        }
        throw new IllegalStateException("请求 B 站分P信息失败: " + (lastError != null ? lastError.getMessage() : "未知错误"), lastError);
    }

    public void shutdown() {
        if (closed) {
            return;
        }
        closed = true;
        inFlight.clear();
        viewCache.clear();
        shortUrlCache.clear();
        executor.shutdownNow();
    }

    // ─────────────────────────────────────────────────────────
    //  Buvid & WBI helpers
    // ─────────────────────────────────────────────────────────

    private String buildCombinedCookie(boolean forceRefreshBuvid) {
        String buvid = ensureBuvid(forceRefreshBuvid);
        String custom = configuredCookie;
        if (custom == null || custom.isBlank()) {
            return buvid;
        }
        if (buvid.isBlank()) {
            return custom;
        }
        if (custom.contains("buvid3=")) {
            return custom;
        }
        return custom + "; " + buvid;
    }

    private String ensureBuvid(boolean forceRefresh) {
        synchronized (buvidLock) {
            if (!forceRefresh && buvid3 != null && !buvid3.isBlank() && buvid4 != null && !buvid4.isBlank()) {
                return "buvid3=" + buvid3 + "; buvid4=" + buvid4;
            }
            if (forceRefresh) {
                buvid3 = null;
                buvid4 = null;
            }
            try {
                HttpResponse<String> response = httpFetcher.get(URI.create(FINGER_SPI_API), "");
                if (response != null && response.statusCode() / 100 == 2 && response.body() != null) {
                    JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
                    JsonObject data = optObject(root, "data");
                    if (data != null) {
                        String b3 = optString(data, "b_3", "");
                        String b4 = optString(data, "b_4", "");
                        if (!b3.isBlank() && !b4.isBlank()) {
                            buvid3 = b3;
                            buvid4 = b4;
                            return "buvid3=" + b3 + "; buvid4=" + b4;
                        }
                    }
                }
            } catch (Exception e) {
                LOGGER.debug("Failed to obtain Bilibili buvid fingerprint: {}", e.getMessage());
            }
            return "";
        }
    }

    private String signWbiQuery(String bvid, String cookie) {
        try {
            String mixinKey = getWbiMixinKey(cookie);
            if (mixinKey == null || mixinKey.isBlank()) {
                return null;
            }
            String wts = String.valueOf(System.currentTimeMillis() / 1000L);
            String base = "bvid=" + URLEncoder.encode(bvid, StandardCharsets.UTF_8) + "&wts=" + wts;
            MessageDigest md = MessageDigest.getInstance("MD5");
            String wRid = HexFormat.of().formatHex(md.digest((base + mixinKey).getBytes(StandardCharsets.UTF_8)));
            return base + "&w_rid=" + wRid;
        } catch (Exception e) {
            LOGGER.debug("Failed to sign WBI query: {}", e.getMessage());
            return null;
        }
    }

    private String getWbiMixinKey(String cookie) {
        long today = System.currentTimeMillis() / 86_400_000L;
        if (wbiMixinDay == today && wbiMixinKey != null) {
            return wbiMixinKey;
        }
        synchronized (wbiLock) {
            if (wbiMixinDay == today && wbiMixinKey != null) {
                return wbiMixinKey;
            }
            try {
                HttpResponse<String> response = httpFetcher.get(URI.create(NAV_API), cookie);
                if (response == null || response.statusCode() / 100 != 2 || response.body() == null) {
                    return null;
                }
                JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
                JsonObject data = optObject(root, "data");
                JsonObject wbiImg = data != null ? optObject(data, "wbi_img") : null;
                if (wbiImg == null) {
                    return null;
                }
                String imgKey = extractFileName(optString(wbiImg, "img_url", ""));
                String subKey = extractFileName(optString(wbiImg, "sub_url", ""));
                String raw = imgKey + subKey;
                if (raw.length() < 64) {
                    return null;
                }
                char[] chars = new char[MIXIN_KEY_ENC_TAB.length];
                for (int i = 0; i < MIXIN_KEY_ENC_TAB.length; i++) {
                    chars[i] = raw.charAt(MIXIN_KEY_ENC_TAB[i]);
                }
                wbiMixinKey = new String(chars);
                wbiMixinDay = today;
                return wbiMixinKey;
            } catch (Exception e) {
                LOGGER.debug("Failed to fetch WBI mixin key: {}", e.getMessage());
                return null;
            }
        }
    }

    private static String extractFileName(String url) {
        int lastSlash = url.lastIndexOf('/');
        int dot = url.lastIndexOf('.');
        if (lastSlash >= 0 && dot > lastSlash) {
            return url.substring(lastSlash + 1, dot);
        }
        return url;
    }

    // ─────────────────────────────────────────────────────────
    //  JSON Parsing (pure, unit-testable)
    // ─────────────────────────────────────────────────────────

    public static VideoPartsInfo parseViewResponse(String json, long nowMs) {
        if (json == null || json.isBlank()) {
            throw new IllegalStateException("B站接口返回空响应");
        }
        JsonObject root;
        try {
            root = JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IllegalStateException("B站接口返回非 JSON 内容（可能触发限流）", e);
        }
        int code = optInt(root, "code", -1);
        if (code == -412) {
            throw new IllegalStateException("B站对当前服务器IP限流(412)");
        }
        if (code != 0) {
            throw new IllegalStateException(optString(root, "message", "获取视频分P信息失败 (code=" + code + ")"));
        }
        JsonObject data = optObject(root, "data");
        if (data == null) {
            throw new IllegalStateException("B站响应缺少视频数据");
        }
        String bvid = optString(data, "bvid", null);
        if (bvid == null || bvid.isBlank()) {
            throw new IllegalStateException("B站响应缺少 BV 号");
        }
        String title = optString(data, "title", bvid);
        JsonObject ownerObj = optObject(data, "owner");
        String owner = ownerObj != null ? optString(ownerObj, "name", "") : "";

        var parts = parsePagesArray(optArray(data, "pages"));
        if (parts.isEmpty()) {
            parts.add(new PartInfo(1, optLong(data, "cid", 0L), title, Math.max(0, optInt(data, "duration", 0))));
        }
        return new VideoPartsInfo(bvid, title, owner, parts, nowMs);
    }

    public static VideoPartsInfo parsePagelistResponse(String bvid, String json, long nowMs) {
        if (json == null || json.isBlank()) {
            throw new IllegalStateException("B站 pagelist 返回空响应");
        }
        JsonObject root;
        try {
            root = JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IllegalStateException("B站 pagelist 返回非 JSON 内容", e);
        }
        int code = optInt(root, "code", -1);
        if (code == -412) {
            throw new IllegalStateException("B站对当前服务器IP限流(412)");
        }
        if (code != 0) {
            throw new IllegalStateException(optString(root, "message", "获取视频分P列表失败 (code=" + code + ")"));
        }
        var parts = parsePagesArray(optArray(root, "data"));
        if (parts.isEmpty()) {
            throw new IllegalStateException("B站 pagelist 返回空分P列表");
        }
        return new VideoPartsInfo(bvid, bvid, "", parts, nowMs);
    }

    private static List<PartInfo> parsePagesArray(JsonArray pages) {
        var parts = new ArrayList<PartInfo>();
        if (pages == null || pages.isEmpty()) {
            return parts;
        }
        int fallbackPage = 1;
        for (JsonElement el : pages) {
            if (el == null || !el.isJsonObject()) {
                continue;
            }
            JsonObject pageObj = el.getAsJsonObject();
            int page = Math.max(1, optInt(pageObj, "page", fallbackPage));
            fallbackPage = page + 1;
            long cid = optLong(pageObj, "cid", 0L);
            String partTitle = optString(pageObj, "part", "");
            int duration = Math.max(0, optInt(pageObj, "duration", 0));
            parts.add(new PartInfo(page, cid, partTitle, duration));
        }
        return parts;
    }

    // ─────────────────────────────────────────────────────────
    //  Default HTTP transport
    // ─────────────────────────────────────────────────────────

    private HttpResponse<String> defaultFetch(URI uri, String cookie) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://www.bilibili.com/")
                .header("Origin", "https://www.bilibili.com")
                .header("Accept", "application/json, text/plain, */*")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .GET();
        if (cookie != null && !cookie.isBlank()) {
            builder.header("Cookie", cookie);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String defaultResolveRedirect(String shortUrl) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(shortUrl))
                .timeout(REQUEST_TIMEOUT)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://www.bilibili.com/")
                .GET()
                .build();
        HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
        return response.uri() != null ? response.uri().toString() : shortUrl;
    }

    private static boolean isRiskControl(HttpResponse<String> response) {
        if (response == null) {
            return false;
        }
        if (response.statusCode() == 412) {
            return true;
        }
        return isRiskControlBody(response.body());
    }

    private static boolean isRiskControlBody(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        String trimmed = body.trim();
        return body.contains("\"code\":-412")
                || body.contains("\"code\": -412")
                || (trimmed.startsWith("<!DOCTYPE html") && body.contains("bilibili"))
                || body.contains("错误号: 412");
    }

    private static JsonObject optObject(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
    }

    private static JsonArray optArray(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonArray() ? el.getAsJsonArray() : null;
    }

    private static String optString(JsonObject obj, String key, String def) {
        JsonElement el = obj.get(key);
        return el != null && !el.isJsonNull() ? el.getAsString() : def;
    }

    private static int optInt(JsonObject obj, String key, int def) {
        JsonElement el = obj.get(key);
        return el != null && !el.isJsonNull() ? el.getAsInt() : def;
    }

    private static long optLong(JsonObject obj, String key, long def) {
        JsonElement el = obj.get(key);
        return el != null && !el.isJsonNull() ? el.getAsLong() : def;
    }
}
