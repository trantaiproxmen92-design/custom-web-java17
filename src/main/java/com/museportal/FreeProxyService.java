package com.museportal;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Quan ly lay proxy mien phi tu DEFAULT_PUBLIC_SOURCES, kiem tra song/chet, do do tre
 * va day proxy song co do tre thap nhat len Muse2API.
 */
public final class FreeProxyService {

    public record PublicSource(
            String name,
            String defaultProtocol,
            String format,
            String countryHint,
            boolean optional,
            String url) {}

    public static final List<PublicSource> DEFAULT_PUBLIC_SOURCES = List.of(
            new PublicSource("ProxyScrape v4 JSON", "auto", "proxyscrape_v4_json", "", false,
                    "https://api.proxyscrape.com/v4/free-proxy-list/get?request=display_proxies&proxy_format=protocolipport&format=json&timeout=5000"),
            new PublicSource("Proxifly US", "auto", "text", "US", false,
                    "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/countries/US/data.txt"),
            new PublicSource("Proxifly CA", "auto", "text", "CA", false,
                    "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/countries/CA/data.txt"),
            new PublicSource("ProxyScrape HTTP US/CA", "http", "text", "US", false,
                    "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=5000&country=US,CA&ssl=all&anonymity=all"),
            new PublicSource("ProxyScrape SOCKS5 US/CA", "socks5", "text", "US", false,
                    "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=socks5&timeout=5000&country=US,CA&ssl=all&anonymity=all"),
            new PublicSource("Geonode", "auto", "geonode_json", "", false,
                    "https://proxylist.geonode.com/api/proxy-list?limit=300&page=1&sort_by=lastChecked&sort_type=desc"),
            new PublicSource("Proxifly GB", "auto", "text", "GB", true,
                    "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/countries/GB/data.txt"),
            new PublicSource("Proxifly DE", "auto", "text", "DE", true,
                    "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/countries/DE/data.txt"),
            new PublicSource("Proxifly SG", "auto", "text", "SG", true,
                    "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/countries/SG/data.txt"),
            new PublicSource("Proxifly JP", "auto", "text", "JP", true,
                    "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/countries/JP/data.txt"),
            new PublicSource("Proxifly ALL", "auto", "text", "", true,
                    "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/all/data.txt"),
            new PublicSource("ProxyScrape v2 HTTP ALL", "http", "text", "", true,
                    "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=5000&country=all&ssl=all&anonymity=all"),
            new PublicSource("ProxyScrape v2 SOCKS5 ALL", "socks5", "text", "", true,
                    "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=socks5&timeout=5000&country=all&ssl=all&anonymity=all"),
            new PublicSource("Monosans HTTP", "http", "text", "", true,
                    "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt"),
            new PublicSource("Monosans SOCKS5", "socks5", "text", "", true,
                    "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt")
    );

    private static final int CHECK_THREADS = 400;
    private static final int BATCH_SIZE = 100;
    private static final int CHECK_TIMEOUT_MS = 3000;
    private static final int TABLE_RENDER_LIMIT = 500;

    public static final class FreeProxyItem {
        public final String proxyUrl;
        public final String protocol;
        public final String host;
        public final int port;
        public volatile String country;
        public final String source;
        public volatile String status; // unchecked, alive, dead
        public volatile int latencyMs;
        public volatile String lastError;
        public volatile boolean isNew;
        public volatile boolean promoted;
        public final long fetchedAt;

        public FreeProxyItem(String proxyUrl, String protocol, String host, int port, String country, String source) {
            this.proxyUrl = proxyUrl;
            this.protocol = protocol;
            this.host = host;
            this.port = port;
            this.country = country == null ? "" : country;
            this.source = source;
            this.status = "unchecked";
            this.latencyMs = -1;
            this.lastError = "";
            this.isNew = true;
            this.promoted = false;
            this.fetchedAt = System.currentTimeMillis();
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("proxyUrl", proxyUrl);
            m.put("protocol", protocol);
            m.put("host", host);
            m.put("port", port);
            m.put("country", country);
            m.put("source", source);
            m.put("status", status);
            m.put("latencyMs", latencyMs);
            m.put("lastError", lastError);
            m.put("isNew", isNew);
            m.put("promoted", promoted);
            return m;
        }
    }

    private final HttpClient httpClient;
    private final PortalConfig config;
    private final ConcurrentHashMap<String, FreeProxyItem> pool = new ConcurrentHashMap<>();
    private final AtomicBoolean checking = new AtomicBoolean(false);
    private final AtomicBoolean oneForAllRunning = new AtomicBoolean(false);
    private final AtomicInteger checkDone = new AtomicInteger(0);
    private final AtomicInteger checkTotal = new AtomicInteger(0);
    private final Path runtimeCacheFile = Paths.get("data", "state", "free_proxies_runtime.json").toAbsolutePath();
    private final Object diskLock = new Object();
    private volatile String lastMessage = "Chưa lấy danh sách proxy miễn phí.";
    private volatile Runnable onChangeCallback;
    private volatile long lastNotifyAt = 0L;

    public FreeProxyService(PortalConfig config, HttpClient httpClient) {
        this.config = config;
        this.httpClient = httpClient;
        loadRuntimePoolFromDisk();
    }

    public void setOnChangeCallback(Runnable callback) {
        this.onChangeCallback = callback;
    }

    private void notifyChanged(boolean force) {
        Runnable cb = this.onChangeCallback;
        if (cb == null) return;
        long now = System.currentTimeMillis();
        if (!force && (now - lastNotifyAt) < 400L) return;
        lastNotifyAt = now;
        try {
            cb.run();
        } catch (Exception ignored) {
        }
    }

    @SuppressWarnings("unchecked")
    private void loadRuntimePoolFromDisk() {
        synchronized (diskLock) {
            try {
                if (!Files.isRegularFile(runtimeCacheFile)) return;
                Map<String, Object> root = LocalJson.parseObject(Files.readString(runtimeCacheFile, StandardCharsets.UTF_8));
                String msg = LocalJson.getString(root, "message", "");
                if (!msg.isEmpty()) lastMessage = msg;
                if (root.get("proxies") instanceof List<?> list) {
                    for (Object o : list) {
                        if (!(o instanceof Map<?, ?> raw)) continue;
                        Map<String, Object> m = (Map<String, Object>) raw;
                        String url = LocalJson.getString(m, "proxyUrl", "").trim();
                        String proto = LocalJson.getString(m, "protocol", "http").trim();
                        String host = LocalJson.getString(m, "host", "").trim();
                        int port = m.get("port") instanceof Number n ? n.intValue() : 0;
                        if (url.isEmpty() || host.isEmpty() || port <= 0) continue;
                        FreeProxyItem item = new FreeProxyItem(
                                url, proto, host, port,
                                LocalJson.getString(m, "country", ""),
                                LocalJson.getString(m, "source", "Cache"));
                        item.status = LocalJson.getString(m, "status", "unchecked");
                        item.latencyMs = m.get("latencyMs") instanceof Number ln ? ln.intValue() : -1;
                        item.lastError = LocalJson.getString(m, "lastError", "");
                        item.isNew = Boolean.TRUE.equals(m.get("isNew"));
                        item.promoted = Boolean.TRUE.equals(m.get("promoted"));
                        pool.putIfAbsent(url, item);
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    private void saveRuntimePoolToDisk() {
        synchronized (diskLock) {
            try {
                Files.createDirectories(runtimeCacheFile.getParent());
                List<Map<String, Object>> saved = pool.values().stream()
                        .sorted((a, b) -> {
                            int r = Integer.compare(statusRank(a.status), statusRank(b.status));
                            if (r != 0) return r;
                            if ("alive".equals(a.status)) return Integer.compare(a.latencyMs, b.latencyMs);
                            return Long.compare(b.fetchedAt, a.fetchedAt);
                        })
                        .limit(4000)
                        .map(FreeProxyItem::toMap)
                        .toList();
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("message", lastMessage);
                out.put("updatedAt", System.currentTimeMillis());
                out.put("proxies", saved);
                Files.writeString(runtimeCacheFile, LocalJson.stringify(out), StandardCharsets.UTF_8);
            } catch (IOException ignored) {
            }
        }
    }

    public Map<String, Object> fetchNewProxies(boolean includeOptional, String countryFilter) {
        // Danh dau tat ca proxy cu la khong con moi
        for (FreeProxyItem item : pool.values()) {
            item.isNew = false;
        }

        String cf = countryFilter == null ? "" : countryFilter.trim().toUpperCase();
        List<PublicSource> sources = DEFAULT_PUBLIC_SOURCES.stream()
                .filter(s -> includeOptional || !s.optional())
                .filter(s -> cf.isEmpty() || s.countryHint().isEmpty() || cf.equalsIgnoreCase(s.countryHint()))
                .toList();

        ExecutorService ex = Executors.newFixedThreadPool(Math.max(1, sources.size()));
        ExecutorService insertPool = Executors.newFixedThreadPool(32);
        AtomicInteger newlyAdded = new AtomicInteger(0);
        AtomicInteger totalParsed = new AtomicInteger(0);
        AtomicInteger sourceSuccess = new AtomicInteger(0);

        try {
            List<Future<?>> futures = new ArrayList<>();
            for (PublicSource src : sources) {
                futures.add(ex.submit(() -> {
                    try {
                        HttpRequest req = HttpRequest.newBuilder()
                                .uri(URI.create(src.url()))
                                .timeout(Duration.ofSeconds(10))
                                .header("User-Agent", "MusePortal/1.0")
                                .GET()
                                .build();
                        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                        if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null) {
                            sourceSuccess.incrementAndGet();
                            List<FreeProxyItem> parsed = parseSource(src, resp.body());
                            totalParsed.addAndGet(parsed.size());
                            List<Future<?>> batchFutures = new ArrayList<>();
                            for (int i = 0; i < parsed.size(); i += BATCH_SIZE) {
                                int end = Math.min(i + BATCH_SIZE, parsed.size());
                                List<FreeProxyItem> batch = parsed.subList(i, end);
                                batchFutures.add(insertPool.submit(() -> {
                                    for (FreeProxyItem item : batch) {
                                        if (!cf.isEmpty() && !item.country.isEmpty() && !cf.equalsIgnoreCase(item.country)) {
                                            continue;
                                        }
                                        FreeProxyItem prev = pool.putIfAbsent(item.proxyUrl, item);
                                        if (prev == null) {
                                            newlyAdded.incrementAndGet();
                                        }
                                    }
                                }));
                            }
                            for (Future<?> bf : batchFutures) {
                                bf.get();
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception ignored) {
                }
            }
        } finally {
            ex.shutdown();
            insertPool.shutdown();
        }

        // Tu dong nap them cac tep .json / .txt trong data/nap-json-proxy/
        Path localDir = Paths.get("data", "nap-json-proxy").toAbsolutePath();
        if (Files.isDirectory(localDir)) {
            try (var files = Files.list(localDir)) {
                List<Path> localFiles = files.filter(Files::isRegularFile)
                        .filter(p -> {
                            String n = p.getFileName().toString().toLowerCase();
                            return n.endsWith(".json") || n.endsWith(".txt");
                        })
                        .toList();
                for (Path lf : localFiles) {
                    try {
                        String body = Files.readString(lf, StandardCharsets.UTF_8);
                        List<FreeProxyItem> parsed = parseLocalFile(lf.getFileName().toString(), body);
                        for (FreeProxyItem item : parsed) {
                            if (!cf.isEmpty() && !item.country.isEmpty() && !cf.equalsIgnoreCase(item.country)) {
                                continue;
                            }
                            if (pool.putIfAbsent(item.proxyUrl, item) == null) {
                                newlyAdded.incrementAndGet();
                            }
                        }
                        sourceSuccess.incrementAndGet();
                    } catch (Exception ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
        }

        lastMessage = String.format(
                "Đã quét %d/%d nguồn%s: thêm mới %d IP (tổng thật: %d proxy).",
                sourceSuccess.get(), sources.size(),
                cf.isEmpty() ? "" : (" [" + cf + "]"),
                newlyAdded.get(), pool.size());

        saveRuntimePoolToDisk();
        notifyChanged(true);

        Map<String, Object> out = snapshot(null, cf, false);
        out.put("ok", true);
        out.put("newlyAdded", newlyAdded.get());
        out.put("sourcesOk", sourceSuccess.get());
        out.put("sourcesTotal", sources.size());
        out.put("message", lastMessage);
        return out;
    }

    public Map<String, Object> loadFromLocal(
            List<Map<String, String>> uploadedFiles,
            String countryFilter,
            boolean saveUploadedToDisk) {
        String cf = countryFilter == null ? "" : countryFilter.trim().toUpperCase();
        Path localDir = Paths.get("data", "nap-json-proxy").toAbsolutePath();
        int filesLoaded = 0;
        int totalParsed = 0;
        int newlyAdded = 0;
        List<String> loadedNames = new ArrayList<>();

        if (uploadedFiles != null && !uploadedFiles.isEmpty()) {
            try {
                if (saveUploadedToDisk) Files.createDirectories(localDir);
            } catch (IOException ignored) {
            }
            for (Map<String, String> uf : uploadedFiles) {
                if (uf == null) continue;
                String rawName = uf.getOrDefault("name", "local-proxies.json");
                String content = uf.getOrDefault("content", "");
                if (content.isBlank()) continue;
                String safeName = Paths.get(rawName).getFileName().toString().replaceAll("[^a-zA-Z0-9._\\- ()]", "_");
                if (safeName.isBlank()) safeName = "local-proxies.json";
                if (saveUploadedToDisk) {
                    try {
                        Files.writeString(localDir.resolve(safeName), content, StandardCharsets.UTF_8);
                    } catch (IOException ignored) {
                    }
                }
                List<FreeProxyItem> parsed = parseLocalFile(safeName, content);
                totalParsed += parsed.size();
                newlyAdded += mergeLocalParsedItems(parsed, cf);
                filesLoaded++;
                loadedNames.add(safeName);
            }
        } else if (Files.isDirectory(localDir)) {
            try (var files = Files.list(localDir)) {
                List<Path> localFiles = files.filter(Files::isRegularFile)
                        .filter(p -> {
                            String n = p.getFileName().toString().toLowerCase();
                            return n.endsWith(".json") || n.endsWith(".txt");
                        })
                        .sorted((a, b) -> {
                            try {
                                return Files.getLastModifiedTime(b).compareTo(Files.getLastModifiedTime(a));
                            } catch (IOException e) {
                                return a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString());
                            }
                        })
                        .toList();
                for (Path lf : localFiles) {
                    try {
                        String fname = lf.getFileName().toString();
                        String body = Files.readString(lf, StandardCharsets.UTF_8);
                        List<FreeProxyItem> parsed = parseLocalFile(fname, body);
                        totalParsed += parsed.size();
                        newlyAdded += mergeLocalParsedItems(parsed, cf);
                        filesLoaded++;
                        loadedNames.add(fname);
                    } catch (Exception ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
        }

        if (filesLoaded == 0) {
            lastMessage = "Không tìm thấy tệp .json / .txt nào trong data/nap-json-proxy.";
        } else {
            lastMessage = String.format(
                    "Đã nạp từ Local %d file (%s)%s: +%d IP mới / %d đọc được (tổng kho: %d).",
                    filesLoaded,
                    String.join(", ", loadedNames.size() > 3 ? loadedNames.subList(0, 3) : loadedNames)
                            + (loadedNames.size() > 3 ? ", ..." : ""),
                    cf.isEmpty() ? "" : (" [" + cf + "]"),
                    newlyAdded,
                    totalParsed,
                    pool.size());
        }

        saveRuntimePoolToDisk();
        notifyChanged(true);

        Map<String, Object> out = snapshot(null, cf, false);
        out.put("ok", filesLoaded > 0);
        out.put("filesLoaded", filesLoaded);
        out.put("loadedFiles", loadedNames);
        out.put("totalParsed", totalParsed);
        out.put("newlyAdded", newlyAdded);
        out.put("message", lastMessage);
        return out;
    }

    private int mergeLocalParsedItems(List<FreeProxyItem> parsed, String cf) {
        int added = 0;
        for (FreeProxyItem item : parsed) {
            if (!cf.isEmpty() && !item.country.isEmpty() && !cf.equalsIgnoreCase(item.country)) {
                continue;
            }
            FreeProxyItem prev = pool.putIfAbsent(item.proxyUrl, item);
            if (prev == null) {
                added++;
            } else if ("dead".equals(prev.status)) {
                prev.status = "unchecked";
                prev.lastError = "";
                prev.latencyMs = -1;
                prev.isNew = true;
            }
        }
        return added;
    }

    public Map<String, Object> startCheckAll() {
        if (!checking.compareAndSet(false, true)) {
            Map<String, Object> res = snapshot(null, null, false);
            res.put("ok", true);
            res.put("message", "Đang kiểm tra toàn bộ sống/chết trong nền...");
            return res;
        }

        List<FreeProxyItem> targets = new ArrayList<>(pool.values());
        if (targets.isEmpty()) {
            checking.set(false);
            Map<String, Object> res = snapshot(null, null, false);
            res.put("ok", true);
            res.put("message", "Kho proxy đang trống. Hãy bấm 'Cập nhật mới' trước.");
            return res;
        }

        checkDone.set(0);
        checkTotal.set(targets.size());
        lastMessage = "Đang kiểm tra toàn bộ " + targets.size() + " proxy...";

        Thread worker = new Thread(() -> {
            runCheckTargets(targets);
            lastMessage = "Đã kiểm tra xong toàn bộ " + targets.size() + " proxy.";
            saveRuntimePoolToDisk();
            notifyChanged(true);
        }, "free-proxy-checker");
        worker.setDaemon(true);
        worker.start();

        Map<String, Object> res = snapshot(null, null, false);
        res.put("ok", true);
        res.put("started", targets.size());
        res.put("message", lastMessage);
        return res;
    }

    private void runCheckTargets(List<FreeProxyItem> targets) {
        ExecutorService ex = Executors.newFixedThreadPool(CHECK_THREADS);
        try {
            List<Future<?>> futures = new ArrayList<>(targets.size());
            for (FreeProxyItem item : targets) {
                futures.add(ex.submit(() -> {
                    try {
                        checkOneProxy(item);
                    } finally {
                        int done = checkDone.incrementAndGet();
                        if (done % 40 == 0) notifyChanged(false);
                    }
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception ignored) {
                }
            }
        } finally {
            ex.shutdown();
            checking.set(false);
        }
    }

    public Map<String, Object> startOneForAll(boolean includeOptional, String countryFilter) {
        if (!oneForAllRunning.compareAndSet(false, true)) {
            Map<String, Object> res = snapshot(null, countryFilter, false);
            res.put("ok", true);
            res.put("message", "One For All (3 vòng) đang chạy...");
            return res;
        }
        if (checking.get()) {
            oneForAllRunning.set(false);
            Map<String, Object> res = snapshot(null, countryFilter, false);
            res.put("ok", false);
            res.put("message", "Đang có tiến trình kiểm tra khác chạy.");
            return res;
        }

        lastMessage = "[One For All] Đang bắt đầu chu trình 3 vòng lọc proxy khỏe nhất...";
        Thread worker = new Thread(() -> {
            try {
                for (int round = 1; round <= 3; round++) {
                    lastMessage = "[One For All - Vòng " + round + "/3] Đang cập nhật proxy mới...";
                    fetchNewProxies(includeOptional, countryFilter);

                    List<FreeProxyItem> targets = new ArrayList<>(pool.values());
                    if (!targets.isEmpty()) {
                        checking.set(true);
                        checkDone.set(0);
                        checkTotal.set(targets.size());
                        lastMessage = "[One For All - Vòng " + round + "/3] Đang check sống/chết "
                                + targets.size() + " proxy...";
                        runCheckTargets(targets);
                    }

                    lastMessage = "[One For All - Vòng " + round + "/3] Đang xóa proxy chết...";
                    deleteDeadProxies();
                }
                lastMessage = "Hoàn tất One For All (3 vòng): còn lại " + pool.size() + " proxy khỏe nhất!";
                saveRuntimePoolToDisk();
            } finally {
                checking.set(false);
                oneForAllRunning.set(false);
                notifyChanged(true);
            }
        }, "free-proxy-one-for-all");
        worker.setDaemon(true);
        worker.start();

        Map<String, Object> res = snapshot(null, countryFilter, false);
        res.put("ok", true);
        res.put("message", lastMessage);
        return res;
    }

    public Map<String, Object> checkSingleProxy(String proxyUrl) {
        FreeProxyItem item = (proxyUrl != null) ? pool.get(proxyUrl.trim()) : null;
        if (item == null) {
            throw new IllegalArgumentException("Không tìm thấy proxy trong kho: " + proxyUrl);
        }
        checkOneProxy(item);
        saveRuntimePoolToDisk();
        notifyChanged(true);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("proxy", item.toMap());
        res.put("message", "Kiểm tra " + item.proxyUrl + ": "
                + ("alive".equals(item.status) ? ("Sống (" + item.latencyMs + " ms)") : "Chết (" + item.lastError + ")"));
        return res;
    }

    static boolean isValidMuseSessionProbe(int statusCode, String body) {
        if (statusCode == 200) {
            return body != null && (body.contains("\"status\"") || body.contains("assigned") || body.trim().startsWith("{"));
        }
        if (statusCode == 401) {
            return body != null && (body.contains("Authentication required") || body.trim().startsWith("{"));
        }
        return false;
    }

    private static String readConnBodySafe(HttpURLConnection conn, int statusCode) {
        try {
            var stream = statusCode >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (stream == null) return "";
            try (BufferedReader br = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null && sb.length() < 4096) {
                    sb.append(line);
                }
                return sb.toString();
            }
        } catch (Exception ignored) {
            return "";
        }
    }

    private void checkOneProxy(FreeProxyItem item) {
        try {
            Proxy.Type type = item.protocol.startsWith("socks") ? Proxy.Type.SOCKS : Proxy.Type.HTTP;
            Proxy proxy = new Proxy(type, new InetSocketAddress(item.host, item.port));

            // Buoc 1: Check ket noi ra Internet & lay ma quoc gia qua ipinfo.io
            HttpURLConnection conn = (HttpURLConnection) new URL("https://ipinfo.io/json")
                    .openConnection(proxy);
            conn.setConnectTimeout(CHECK_TIMEOUT_MS);
            conn.setReadTimeout(CHECK_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "MusePortal/1.0");
            int code = conn.getResponseCode();
            if (code == 200) {
                String ipBody = readConnBodySafe(conn, code);
                if (!ipBody.isEmpty()) {
                    try {
                        Map<String, Object> json = LocalJson.parseObject(ipBody);
                        String cc = LocalJson.getString(json, "country", "");
                        if (!cc.isEmpty()) item.country = cc;
                    } catch (Exception ignored) {
                    }
                }
            } else if (code != 429) {
                item.status = "dead";
                item.latencyMs = -1;
                item.lastError = (code == 407) ? "407 Proxy Auth Required" : ("ipinfo HTTP " + code);
                return;
            }

            // Buoc 2: Check thong thang vao Muse AI (/api/session) de loai proxy bi chan / loi TLS
            long tMuse = System.currentTimeMillis();
            HttpURLConnection mConn = (HttpURLConnection) new URL("https://muse.ai/api/session")
                    .openConnection(proxy);
            mConn.setConnectTimeout(CHECK_TIMEOUT_MS);
            mConn.setReadTimeout(CHECK_TIMEOUT_MS);
            mConn.setInstanceFollowRedirects(false);
            mConn.setRequestMethod("GET");
            mConn.setRequestProperty("Accept", "application/json");
            mConn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36");
            int mCode = mConn.getResponseCode();
            int mLatency = (int) (System.currentTimeMillis() - tMuse);
            String mBody = readConnBodySafe(mConn, mCode);
            if (isValidMuseSessionProbe(mCode, mBody)) {
                item.status = "alive";
                item.latencyMs = mLatency;
                item.lastError = "";
                return;
            }
            item.status = "dead";
            item.latencyMs = -1;
            item.lastError = (mCode == 407) ? "407 Proxy Auth Required" : ("Muse chặn/lỗi HTTP " + mCode);
        } catch (Exception e) {
            item.status = "dead";
            item.latencyMs = -1;
            String msg = e.getMessage();
            item.lastError = msg != null ? msg : e.getClass().getSimpleName();
        }
    }

    public Map<String, Object> promoteBestProxies(int count, String specificProxyUrl) throws Exception {
        List<FreeProxyItem> candidates;
        if (specificProxyUrl != null && !specificProxyUrl.isBlank()) {
            FreeProxyItem item = pool.get(specificProxyUrl.trim());
            if (item == null || !"alive".equals(item.status)) {
                throw new IllegalArgumentException("Proxy phải ở trạng thái còn sống trước khi thêm lên Quản lý Proxy.");
            }
            candidates = List.of(item);
        } else {
            int limit = Math.max(1, Math.min(count, 20));
            candidates = pool.values().stream()
                    .filter(p -> "alive".equals(p.status) && p.latencyMs > 0)
                    .sorted(Comparator.comparingInt(p -> p.latencyMs))
                    .limit(limit)
                    .toList();
        }

        if (candidates.isEmpty()) {
            throw new IllegalStateException("Chưa có proxy nào còn sống. Hãy bấm 'Check sống / chết' trước.");
        }

        StringBuilder lines = new StringBuilder();
        for (FreeProxyItem p : candidates) {
            lines.append(p.proxyUrl).append('\n');
        }

        String payload = LocalJson.stringify(Map.of("proxies_text", lines.toString().trim()));
        HttpRequest importReq = HttpRequest.newBuilder()
                .uri(URI.create(config.getPythonBaseUrl() + "/admin/proxies/import"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();
        HttpResponse<String> importResp = httpClient.send(importReq, HttpResponse.BodyHandlers.ofString());
        if (importResp.statusCode() < 200 || importResp.statusCode() >= 300) {
            throw new IllegalStateException("Lỗi import vào Muse2API: HTTP " + importResp.statusCode());
        }

        // Tu dong check-all tren Muse2API de cap nhat trang thai alive ngay
        try {
            HttpRequest checkReq = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPythonBaseUrl() + "/admin/proxies/check-all"))
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            httpClient.send(checkReq, HttpResponse.BodyHandlers.ofString());
        } catch (Exception ignored) {
        }

        for (FreeProxyItem p : candidates) {
            p.promoted = true;
        }
        saveRuntimePoolToDisk();
        notifyChanged(true);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("promotedCount", candidates.size());
        res.put("promoted", candidates.stream().map(FreeProxyItem::toMap).toList());
        res.put("message", "Đã thêm " + candidates.size() + " proxy sống có độ trễ thấp nhất lên Quản lý Proxy!");
        return res;
    }

    public Map<String, Object> deleteDeadProxies() {
        int removed = 0;
        var it = pool.entrySet().iterator();
        while (it.hasNext()) {
            if ("dead".equals(it.next().getValue().status)) {
                it.remove();
                removed++;
            }
        }
        lastMessage = "Đã xóa " + removed + " proxy chết khỏi danh sách.";
        saveRuntimePoolToDisk();
        notifyChanged(true);
        Map<String, Object> res = snapshot(null, null, false);
        res.put("ok", true);
        res.put("removedCount", removed);
        return res;
    }

    public void clearPool() {
        pool.clear();
        lastMessage = "Đã xóa danh sách proxy miễn phí.";
        saveRuntimePoolToDisk();
        notifyChanged(true);
    }

    public String getFastestAliveProxyUrl() {
        return pool.values().stream()
                .filter(p -> "alive".equals(p.status) && p.latencyMs > 0)
                .filter(p -> "http".equals(p.protocol) || "https".equals(p.protocol)
                        || "socks5".equals(p.protocol) || "socks5h".equals(p.protocol))
                .sorted(Comparator.comparingInt(p -> p.latencyMs))
                .map(p -> p.proxyUrl)
                .findFirst()
                .orElse("");
    }

    public Map<String, Object> snapshot(String statusFilter, String countryFilter, boolean onlyNew) {
        int total = pool.size();
        int alive = 0;
        int dead = 0;
        int unchecked = 0;
        java.util.Set<String> countrySet = new java.util.TreeSet<>();
        for (FreeProxyItem item : pool.values()) {
            switch (item.status) {
                case "alive" -> alive++;
                case "dead" -> dead++;
                default -> unchecked++;
            }
            if (item.country != null && !item.country.isBlank()) {
                countrySet.add(item.country.toUpperCase());
            }
        }

        String cf = countryFilter == null ? "" : countryFilter.trim().toUpperCase();
        List<FreeProxyItem> matched = pool.values().stream()
                .filter(p -> statusFilter == null || statusFilter.isBlank() || statusFilter.equals(p.status))
                .filter(p -> cf.isEmpty() || cf.equalsIgnoreCase(p.country))
                .filter(p -> !onlyNew || p.isNew)
                .sorted((a, b) -> {
                    int rankA = statusRank(a.status);
                    int rankB = statusRank(b.status);
                    if (rankA != rankB) return Integer.compare(rankA, rankB);
                    if ("alive".equals(a.status)) {
                        return Integer.compare(a.latencyMs, b.latencyMs);
                    }
                    if (a.isNew != b.isNew) return a.isNew ? -1 : 1;
                    return Long.compare(b.fetchedAt, a.fetchedAt);
                })
                .toList();

        List<Map<String, Object>> items = matched.stream()
                .limit(TABLE_RENDER_LIMIT)
                .map(FreeProxyItem::toMap)
                .toList();

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("total", total);
        res.put("filteredTotal", matched.size());
        res.put("aliveCount", alive);
        res.put("deadCount", dead);
        res.put("uncheckedCount", unchecked);
        res.put("checking", checking.get());
        res.put("oneForAllRunning", oneForAllRunning.get());
        res.put("checkDone", checkDone.get());
        res.put("checkTotal", checkTotal.get());
        res.put("countries", new ArrayList<>(countrySet));
        res.put("message", lastMessage);
        res.put("proxies", items);
        return res;
    }

    private static int statusRank(String s) {
        return switch (s) {
            case "alive" -> 0;
            case "unchecked" -> 1;
            default -> 2;
        };
    }

    @SuppressWarnings("unchecked")
    static List<FreeProxyItem> parseLocalFile(String filename, String body) {
        List<FreeProxyItem> out = new ArrayList<>();
        String label = "Local: " + filename;
        String trimmed = body == null ? "" : body.replace("\uFEFF", "").trim();
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            try {
                Object parsed = LocalJson.parse(trimmed);
                List<?> entries = null;
                if (parsed instanceof List<?> arr) {
                    entries = arr;
                } else if (parsed instanceof Map<?, ?> root) {
                    if (root.get("results") instanceof List<?> rl) entries = rl;
                    else if (root.get("proxies") instanceof List<?> pl) entries = pl;
                    else if (root.get("data") instanceof List<?> dl) entries = dl;
                }
                if (entries != null) {
                    for (Object o : entries) {
                        if (o instanceof String s) {
                            addParsedLine(out, s, "auto", "", label);
                            continue;
                        }
                        if (!(o instanceof Map<?, ?> raw)) continue;
                        Map<String, Object> m = (Map<String, Object>) raw;
                        String directProxy = LocalJson.getString(m, "proxy", "").trim();
                        if (!directProxy.isEmpty()) {
                            String cc = "";
                            if (m.get("ip_data") instanceof Map<?, ?> ipm) {
                                cc = LocalJson.getString((Map<String, Object>) ipm, "countryCode", "");
                            }
                            if (cc.isEmpty()) cc = LocalJson.getString(m, "country_code", "").trim();
                            if (cc.isEmpty()) cc = LocalJson.getString(m, "country", "").trim();
                            addParsedLine(out, directProxy, "http", cc, label);
                            continue;
                        }
                        String ip = LocalJson.getString(m, "ip_address", "").trim();
                        if (ip.isEmpty()) ip = LocalJson.getString(m, "ip", "").trim();
                        if (ip.isEmpty()) ip = LocalJson.getString(m, "host", "").trim();
                        String port = LocalJson.getString(m, "port", "").trim();
                        String cc = LocalJson.getString(m, "country_code", "").trim();
                        if (cc.isEmpty()) cc = LocalJson.getString(m, "country", "").trim();
                        if (ip.isEmpty() || port.isEmpty()) continue;
                        if (m.get("protocols") instanceof List<?> protos && !protos.isEmpty()) {
                            for (Object po : protos) {
                                String proto = String.valueOf(po).trim().toLowerCase();
                                addParsedLine(out, proto + "://" + ip + ":" + port, proto, cc, label);
                            }
                        } else {
                            String proto = LocalJson.getString(m, "protocol", "http").toLowerCase();
                            addParsedLine(out, proto + "://" + ip + ":" + port, proto, cc, label);
                        }
                    }
                    return out;
                }
            } catch (Exception ignored) {
            }
        }
        return parseSource(new PublicSource(label, "auto", "text", "", false, ""), trimmed);
    }

    @SuppressWarnings("unchecked")
    private static List<FreeProxyItem> parseSource(PublicSource src, String body) {
        List<FreeProxyItem> out = new ArrayList<>();
        try {
            if ("proxyscrape_v4_json".equals(src.format())) {
                Map<String, Object> root = LocalJson.parseObject(body);
                Object arr = root.get("proxies");
                if (arr instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> m) {
                            String raw = LocalJson.getString((Map<String, Object>) m, "proxy", "");
                            String cc = "";
                            Object ipData = m.get("ip_data");
                            if (ipData instanceof Map<?, ?> ipm) {
                                cc = LocalJson.getString((Map<String, Object>) ipm, "countryCode", "");
                            }
                            addParsedLine(out, raw, src.defaultProtocol(), cc.isEmpty() ? src.countryHint() : cc, src.name());
                        }
                    }
                }
            } else if ("geonode_json".equals(src.format())) {
                Map<String, Object> root = LocalJson.parseObject(body);
                Object arr = root.get("data");
                if (arr instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> m) {
                            String ip = LocalJson.getString((Map<String, Object>) m, "ip", "");
                            String port = LocalJson.getString((Map<String, Object>) m, "port", "");
                            String cc = LocalJson.getString((Map<String, Object>) m, "country", "");
                            String proto = "http";
                            Object protos = m.get("protocols");
                            if (protos instanceof List<?> pl && !pl.isEmpty()) {
                                proto = String.valueOf(pl.get(0)).toLowerCase();
                            }
                            if (!ip.isEmpty() && !port.isEmpty()) {
                                addParsedLine(out, proto + "://" + ip + ":" + port, proto, cc, src.name());
                            }
                        }
                    }
                }
            } else {
                for (String line : body.split("\\R")) {
                    addParsedLine(out, line, src.defaultProtocol(), src.countryHint(), src.name());
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void addParsedLine(List<FreeProxyItem> out, String raw, String defaultProto, String country, String source) {
        if (raw == null) return;
        String s = raw.trim();
        if (s.isEmpty() || s.startsWith("#")) return;

        String proto = (defaultProto == null || "auto".equals(defaultProto)) ? "http" : defaultProto.toLowerCase();
        String hostPort = s;
        int schemeIdx = s.indexOf("://");
        if (schemeIdx > 0) {
            proto = s.substring(0, schemeIdx).toLowerCase();
            hostPort = s.substring(schemeIdx + 3);
        }
        if (!proto.equals("http") && !proto.equals("https")
                && !proto.equals("socks5") && !proto.equals("socks5h") && !proto.equals("socks4")) {
            return;
        }
        if ("socks5h".equals(proto)) proto = "socks5";
        int slash = hostPort.indexOf('/');
        if (slash >= 0) hostPort = hostPort.substring(0, slash);
        int at = hostPort.lastIndexOf('@');
        if (at >= 0) hostPort = hostPort.substring(at + 1);

        int colon = hostPort.lastIndexOf(':');
        if (colon <= 0) return;
        String host = hostPort.substring(0, colon).trim();
        int port;
        try {
            port = Integer.parseInt(hostPort.substring(colon + 1).trim());
        } catch (NumberFormatException e) {
            return;
        }
        if (host.isEmpty() || port < 1 || port > 65535) return;

        String normalizedUrl = proto + "://" + host + ":" + port;
        out.add(new FreeProxyItem(normalizedUrl, proto, host, port, country, source));
    }
}
