package com.museportal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Quan ly tap tai khoan Google Flow Web (Chrome Profile + CDP port + Proxy tuy chon)
 * va Google Veo API Keys (Gemini API), ho tro persistence runtime, lock tung profile,
 * va phan bo song song theo so luong tai khoan ranh.
 */
public final class GoogleFlowAccountService {
    public static final String PROVIDER_MUSE = "muse";
    public static final String PROVIDER_FLOW = "google_flow";
    public static final String PROVIDER_VEO = "google_veo";

    public static final int DEFAULT_BASE_CDP_PORT = 9322;
    public static final int RESERVED_MUSE_PORT_MIN = 9222;
    public static final int RESERVED_MUSE_PORT_MAX = 9299;
    public static final int MAX_CONCURRENT_PER_VEO_KEY = 2;

    public static boolean isReservedMusePort(int port) {
        return port >= RESERVED_MUSE_PORT_MIN && port <= RESERVED_MUSE_PORT_MAX;
    }

    public static final class FlowProfile {
        public String id;
        public String label;
        public int cdpPort;
        public String proxyId;
        public String proxyUrl;
        public String defaultModel;
        public boolean enabled;
        public String status;
        public String lastError;
        public long lastUsedAt;
        public long createdAt;

        public FlowProfile copy() {
            FlowProfile p = new FlowProfile();
            p.id = id;
            p.label = label;
            p.cdpPort = cdpPort;
            p.proxyId = proxyId;
            p.proxyUrl = proxyUrl;
            p.defaultModel = defaultModel;
            p.enabled = enabled;
            p.status = status;
            p.lastError = lastError;
            p.lastUsedAt = lastUsedAt;
            p.createdAt = createdAt;
            return p;
        }
    }

    public static final class GeminiKey {
        public String id;
        public String label;
        public String apiKey;
        public String defaultModel;
        public boolean enabled;
        public String status;
        public String lastError;
        public long lastUsedAt;
        public long createdAt;

        public GeminiKey copy() {
            GeminiKey k = new GeminiKey();
            k.id = id;
            k.label = label;
            k.apiKey = apiKey;
            k.defaultModel = defaultModel;
            k.enabled = enabled;
            k.status = status;
            k.lastError = lastError;
            k.lastUsedAt = lastUsedAt;
            k.createdAt = createdAt;
            return k;
        }
    }

    private final Path stateFile;
    private final Object stateLock = new Object();
    private final List<FlowProfile> flowProfiles = new ArrayList<>();
    private final List<GeminiKey> geminiKeys = new ArrayList<>();
    private final ConcurrentHashMap<String, ReentrantLock> profileLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> activeJobs = new ConcurrentHashMap<>();
    private boolean autoDeleteVideoChat = true;
    private volatile Runnable onChangeCallback;

    public GoogleFlowAccountService() {
        this(Paths.get("data", "state", "google_flow_accounts.json"));
    }

    public GoogleFlowAccountService(Path stateFile) {
        this.stateFile = stateFile;
        loadFromDisk();
    }

    public void setOnChangeCallback(Runnable callback) {
        this.onChangeCallback = callback;
    }

    public boolean isAutoDeleteVideoChat() {
        synchronized (stateLock) {
            return autoDeleteVideoChat;
        }
    }

    public boolean setAutoDeleteVideoChat(boolean enabled) {
        synchronized (stateLock) {
            this.autoDeleteVideoChat = enabled;
            saveLocked();
            notifyChanged();
            return this.autoDeleteVideoChat;
        }
    }

    public static String normalizeProvider(String raw) {
        if (raw == null || raw.isBlank()) return PROVIDER_MUSE;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "google_flow", "flow", "google-flow", "googleflow" -> PROVIDER_FLOW;
            case "google_veo", "veo", "google-veo", "googleveo", "gemini_veo" -> PROVIDER_VEO;
            default -> PROVIDER_MUSE;
        };
    }

    public static String maskApiKey(String key) {
        if (key == null || key.isBlank()) return "";
        String t = key.trim();
        if (t.length() <= 8) return "****";
        return t.substring(0, 4) + "..." + t.substring(t.length() - 4);
    }

    public ReentrantLock getProfileLock(String profileId) {
        String key = (profileId == null || profileId.isBlank()) ? "default" : profileId;
        return profileLocks.computeIfAbsent(key, k -> new ReentrantLock(true));
    }

    public int getActiveJobCount(String accountId) {
        if (accountId == null || accountId.isBlank()) return 0;
        AtomicInteger ai = activeJobs.get(accountId);
        return ai != null ? Math.max(0, ai.get()) : 0;
    }

    public void markJobStarted(String accountId) {
        if (accountId == null || accountId.isBlank()) return;
        activeJobs.computeIfAbsent(accountId, k -> new AtomicInteger(0)).incrementAndGet();
        synchronized (stateLock) {
            long now = System.currentTimeMillis();
            for (FlowProfile p : flowProfiles) {
                if (accountId.equals(p.id)) {
                    p.lastUsedAt = now;
                    p.status = "running";
                    saveLocked();
                    notifyChanged();
                    return;
                }
            }
            for (GeminiKey k : geminiKeys) {
                if (accountId.equals(k.id)) {
                    k.lastUsedAt = now;
                    k.status = "running";
                    saveLocked();
                    notifyChanged();
                    return;
                }
            }
        }
    }

    public void markJobFinished(String accountId, boolean ok, String status, String error) {
        if (accountId == null || accountId.isBlank()) return;
        AtomicInteger ai = activeJobs.get(accountId);
        if (ai != null) {
            ai.updateAndGet(v -> Math.max(0, v - 1));
        }
        synchronized (stateLock) {
            long now = System.currentTimeMillis();
            String nextStatus = (status != null && !status.isBlank()) ? status : (ok ? "ready" : "error");
            String nextErr = ok ? "" : (error != null ? error : "");
            for (FlowProfile p : flowProfiles) {
                if (accountId.equals(p.id)) {
                    p.lastUsedAt = now;
                    p.status = nextStatus;
                    p.lastError = nextErr;
                    saveLocked();
                    notifyChanged();
                    return;
                }
            }
            for (GeminiKey k : geminiKeys) {
                if (accountId.equals(k.id)) {
                    k.lastUsedAt = now;
                    k.status = nextStatus;
                    k.lastError = nextErr;
                    saveLocked();
                    notifyChanged();
                    return;
                }
            }
        }
    }

    public void updateRuntimeStatus(String kind, String accountId, String status, String error) {
        if (accountId == null || accountId.isBlank()) return;
        synchronized (stateLock) {
            if ("flow".equalsIgnoreCase(kind) || PROVIDER_FLOW.equalsIgnoreCase(kind)) {
                for (FlowProfile p : flowProfiles) {
                    if (accountId.equals(p.id)) {
                        p.status = status != null ? status : p.status;
                        p.lastError = error != null ? error : "";
                        saveLocked();
                        notifyChanged();
                        return;
                    }
                }
            } else {
                for (GeminiKey k : geminiKeys) {
                    if (accountId.equals(k.id)) {
                        k.status = status != null ? status : k.status;
                        k.lastError = error != null ? error : "";
                        saveLocked();
                        notifyChanged();
                        return;
                    }
                }
            }
        }
    }

    public int countEnabledAccounts(String provider) {
        String p = normalizeProvider(provider);
        synchronized (stateLock) {
            int count = 0;
            if (PROVIDER_FLOW.equals(p)) {
                for (FlowProfile fp : flowProfiles) {
                    if (fp.enabled) count++;
                }
            } else if (PROVIDER_VEO.equals(p)) {
                for (GeminiKey gk : geminiKeys) {
                    if (gk.enabled && gk.apiKey != null && !gk.apiKey.isBlank()) count++;
                }
            }
            return count;
        }
    }

    public int countFreeAccounts(String provider) {
        String p = normalizeProvider(provider);
        synchronized (stateLock) {
            int free = 0;
            if (PROVIDER_FLOW.equals(p)) {
                for (FlowProfile fp : flowProfiles) {
                    if (fp.enabled && getActiveJobCount(fp.id) == 0) free++;
                }
            } else if (PROVIDER_VEO.equals(p)) {
                for (GeminiKey gk : geminiKeys) {
                    if (gk.enabled && gk.apiKey != null && !gk.apiKey.isBlank()) {
                        int active = getActiveJobCount(gk.id);
                        if (active < MAX_CONCURRENT_PER_VEO_KEY) {
                            free += (MAX_CONCURRENT_PER_VEO_KEY - active);
                        }
                    }
                }
            }
            return free;
        }
    }

    public List<FlowProfile> pickFlowCandidates(String explicitId) {
        synchronized (stateLock) {
            List<FlowProfile> list = new ArrayList<>();
            FlowProfile explicit = null;
            for (FlowProfile fp : flowProfiles) {
                if (!fp.enabled) continue;
                if (explicitId != null && !explicitId.isBlank() && explicitId.equals(fp.id)) {
                    explicit = fp.copy();
                } else {
                    list.add(fp.copy());
                }
            }
            list.sort(Comparator
                    .comparingInt((FlowProfile fp) -> getActiveJobCount(fp.id))
                    .thenComparingLong(fp -> fp.lastUsedAt));
            if (explicit != null) {
                list.add(0, explicit);
            }
            return list;
        }
    }

    public List<GeminiKey> pickVeoCandidates(String explicitId) {
        synchronized (stateLock) {
            List<GeminiKey> list = new ArrayList<>();
            GeminiKey explicit = null;
            for (GeminiKey gk : geminiKeys) {
                if (!gk.enabled || gk.apiKey == null || gk.apiKey.isBlank()) continue;
                if (explicitId != null && !explicitId.isBlank() && explicitId.equals(gk.id)) {
                    explicit = gk.copy();
                } else {
                    list.add(gk.copy());
                }
            }
            list.sort(Comparator
                    .comparingInt((GeminiKey gk) -> getActiveJobCount(gk.id))
                    .thenComparingLong(gk -> gk.lastUsedAt));
            if (explicit != null) {
                list.add(0, explicit);
            }
            return list;
        }
    }

    public FlowProfile getFlowProfile(String id) {
        if (id == null || id.isBlank()) return null;
        synchronized (stateLock) {
            for (FlowProfile fp : flowProfiles) {
                if (id.equals(fp.id)) return fp.copy();
            }
            return null;
        }
    }

    public FlowProfile findFlowProfileByPort(int cdpPort) {
        if (cdpPort <= 0) return null;
        synchronized (stateLock) {
            for (FlowProfile fp : flowProfiles) {
                if (fp.enabled && fp.cdpPort == cdpPort) return fp.copy();
            }
            return null;
        }
    }

    public GeminiKey getGeminiKey(String id) {
        if (id == null || id.isBlank()) return null;
        synchronized (stateLock) {
            for (GeminiKey gk : geminiKeys) {
                if (id.equals(gk.id)) return gk.copy();
            }
            return null;
        }
    }

    public FlowProfile addFlowProfile(Map<String, Object> body) {
        synchronized (stateLock) {
            FlowProfile p = new FlowProfile();
            p.id = "gflow_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            String rawLabel = LocalJson.getString(body, "label", "").trim();
            p.label = rawLabel.isEmpty() ? ("Google Flow #" + (flowProfiles.size() + 1)) : rawLabel;
            int requestedPort = parseInt(body != null ? body.get("cdp_port") : null,
                    parseInt(body != null ? body.get("cdpPort") : null, 0));
            if (requestedPort > 0) {
                validateFlowPortLocked(requestedPort, null);
                p.cdpPort = requestedPort;
            } else {
                p.cdpPort = allocateNextCdpPortLocked();
            }
            // Google Flow Web chay truc tiep, KHONG dung proxy
            p.proxyId = "";
            p.proxyUrl = "";
            String rawFlowModel = LocalJson.getString(body, "default_model", LocalJson.getString(body, "defaultModel", "")).trim();
            p.defaultModel = rawFlowModel.isEmpty()
                    ? GoogleVeoApiClient.MODEL_FLOW_OMNI_FLASH
                    : GoogleVeoApiClient.normalizeModel(rawFlowModel);
            p.enabled = body == null || !Boolean.FALSE.equals(body.get("enabled"));
            p.status = "idle";
            p.lastError = "";
            p.lastUsedAt = 0;
            p.createdAt = System.currentTimeMillis();
            flowProfiles.add(p);
            saveLocked();
            notifyChanged();
            return p.copy();
        }
    }

    public GeminiKey addGeminiKey(Map<String, Object> body) {
        String apiKey = LocalJson.getString(body, "api_key", LocalJson.getString(body, "apiKey", "")).trim();
        if (apiKey.isEmpty()) {
            throw new IllegalArgumentException("Thiếu Gemini API Key.");
        }
        synchronized (stateLock) {
            GeminiKey k = new GeminiKey();
            k.id = "gveo_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            String rawLabel = LocalJson.getString(body, "label", "").trim();
            k.label = rawLabel.isEmpty() ? ("Gemini Veo #" + (geminiKeys.size() + 1)) : rawLabel;
            k.apiKey = apiKey;
            k.defaultModel = GoogleVeoApiClient.normalizeModel(
                    LocalJson.getString(body, "default_model", LocalJson.getString(body, "defaultModel", "")));
            k.enabled = body == null || !Boolean.FALSE.equals(body.get("enabled"));
            k.status = "idle";
            k.lastError = "";
            k.lastUsedAt = 0;
            k.createdAt = System.currentTimeMillis();
            geminiKeys.add(k);
            saveLocked();
            notifyChanged();
            return k.copy();
        }
    }

    public Map<String, Object> updateAccount(String kind, String id, Map<String, Object> patch) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Thiếu account id.");
        }
        synchronized (stateLock) {
            if ("flow".equalsIgnoreCase(kind) || PROVIDER_FLOW.equalsIgnoreCase(kind)) {
                for (FlowProfile p : flowProfiles) {
                    if (!id.equals(p.id)) continue;
                    if (patch.containsKey("label")) {
                        String lbl = LocalJson.getString(patch, "label", "").trim();
                        if (!lbl.isEmpty()) p.label = lbl;
                    }
                    if (patch.containsKey("cdp_port") || patch.containsKey("cdpPort")) {
                        int port = parseInt(patch.get("cdp_port"), parseInt(patch.get("cdpPort"), p.cdpPort));
                        if (port != p.cdpPort) {
                            validateFlowPortLocked(port, p.id);
                            p.cdpPort = port;
                        }
                    }
                    // Google Flow Web luon chay truc tiep, khong gan proxy
                    p.proxyId = "";
                    p.proxyUrl = "";
                    if (patch.containsKey("default_model") || patch.containsKey("defaultModel")) {
                        p.defaultModel = GoogleVeoApiClient.normalizeModel(
                                LocalJson.getString(patch, "default_model", LocalJson.getString(patch, "defaultModel", "")));
                    }
                    if (patch.containsKey("enabled") && patch.get("enabled") instanceof Boolean b) {
                        p.enabled = b;
                    }
                    saveLocked();
                    notifyChanged();
                    return flowProfileToUiMap(p);
                }
                throw new IllegalArgumentException("Không tìm thấy Google Flow profile: " + id);
            } else {
                for (GeminiKey k : geminiKeys) {
                    if (!id.equals(k.id)) continue;
                    if (patch.containsKey("label")) {
                        String lbl = LocalJson.getString(patch, "label", "").trim();
                        if (!lbl.isEmpty()) k.label = lbl;
                    }
                    if (patch.containsKey("api_key") || patch.containsKey("apiKey")) {
                        String key = LocalJson.getString(patch, "api_key", LocalJson.getString(patch, "apiKey", "")).trim();
                        if (!key.isEmpty()) k.apiKey = key;
                    }
                    if (patch.containsKey("default_model") || patch.containsKey("defaultModel")) {
                        k.defaultModel = GoogleVeoApiClient.normalizeModel(
                                LocalJson.getString(patch, "default_model", LocalJson.getString(patch, "defaultModel", "")));
                    }
                    if (patch.containsKey("enabled") && patch.get("enabled") instanceof Boolean b) {
                        k.enabled = b;
                    }
                    saveLocked();
                    notifyChanged();
                    return geminiKeyToUiMap(k);
                }
                throw new IllegalArgumentException("Không tìm thấy Gemini Veo API key: " + id);
            }
        }
    }

    public boolean deleteAccount(String kind, String id) {
        if (id == null || id.isBlank()) return false;
        synchronized (stateLock) {
            boolean removed;
            if ("flow".equalsIgnoreCase(kind) || PROVIDER_FLOW.equalsIgnoreCase(kind)) {
                removed = flowProfiles.removeIf(p -> id.equals(p.id));
            } else {
                removed = geminiKeys.removeIf(k -> id.equals(k.id));
            }
            if (removed) {
                profileLocks.remove(id);
                activeJobs.remove(id);
                saveLocked();
                notifyChanged();
            }
            return removed;
        }
    }

    public Map<String, Object> listStateForUi() {
        synchronized (stateLock) {
            List<Map<String, Object>> flows = new ArrayList<>();
            int flowEnabled = 0;
            int flowFree = 0;
            for (FlowProfile p : flowProfiles) {
                flows.add(flowProfileToUiMap(p));
                if (p.enabled) {
                    flowEnabled++;
                    if (getActiveJobCount(p.id) == 0) flowFree++;
                }
            }
            List<Map<String, Object>> keys = new ArrayList<>();
            int veoEnabled = 0;
            int veoFree = 0;
            for (GeminiKey k : geminiKeys) {
                keys.add(geminiKeyToUiMap(k));
                if (k.enabled && k.apiKey != null && !k.apiKey.isBlank()) {
                    veoEnabled++;
                    int active = getActiveJobCount(k.id);
                    if (active < MAX_CONCURRENT_PER_VEO_KEY) {
                        veoFree += (MAX_CONCURRENT_PER_VEO_KEY - active);
                    }
                }
            }
            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("flow_total", flowProfiles.size());
            stats.put("flow_enabled", flowEnabled);
            stats.put("flow_free", flowFree);
            stats.put("veo_total", geminiKeys.size());
            stats.put("veo_enabled", veoEnabled);
            stats.put("veo_free", veoFree);

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("ok", true);
            root.put("flow_profiles", flows);
            root.put("gemini_keys", keys);
            root.put("stats", stats);
            root.put("next_cdp_port", allocateNextCdpPortLocked());
            root.put("auto_delete_video_chat", autoDeleteVideoChat);
            return root;
        }
    }

    public Map<String, Object> flowProfileToUiMap(FlowProfile p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.id);
        m.put("kind", "flow");
        m.put("provider", PROVIDER_FLOW);
        m.put("label", p.label);
        m.put("cdp_port", p.cdpPort);
        m.put("proxy_id", p.proxyId != null ? p.proxyId : "");
        m.put("proxy_url", p.proxyUrl != null ? p.proxyUrl : "");
        m.put("default_model", p.defaultModel);
        m.put("enabled", p.enabled);
        m.put("status", p.status != null ? p.status : "idle");
        m.put("last_error", p.lastError != null ? p.lastError : "");
        m.put("active_jobs", getActiveJobCount(p.id));
        m.put("last_used_at", p.lastUsedAt);
        m.put("created_at", p.createdAt);
        return m;
    }

    public Map<String, Object> geminiKeyToUiMap(GeminiKey k) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", k.id);
        m.put("kind", "veo");
        m.put("provider", PROVIDER_VEO);
        m.put("label", k.label);
        m.put("api_key_masked", maskApiKey(k.apiKey));
        m.put("default_model", k.defaultModel);
        m.put("enabled", k.enabled);
        m.put("status", k.status != null ? k.status : "idle");
        m.put("last_error", k.lastError != null ? k.lastError : "");
        m.put("active_jobs", getActiveJobCount(k.id));
        m.put("last_used_at", k.lastUsedAt);
        m.put("created_at", k.createdAt);
        return m;
    }

    private void validateFlowPortLocked(int port, String ignoreId) {
        if (port < 1024 || port > 65535) {
            throw new IllegalArgumentException("Port CDP phải nằm trong khoảng 1024–65535.");
        }
        if (isReservedMusePort(port)) {
            throw new IllegalArgumentException(
                    "Port " + port + " thuộc dải cổng trình duyệt Muse (" + RESERVED_MUSE_PORT_MIN + "–" + RESERVED_MUSE_PORT_MAX
                            + "). Google Flow dùng cổng riêng từ " + DEFAULT_BASE_CDP_PORT + " trở lên.");
        }
        for (FlowProfile other : flowProfiles) {
            if (ignoreId != null && ignoreId.equals(other.id)) continue;
            if (other.cdpPort == port) {
                throw new IllegalArgumentException("Port " + port + " đang được dùng bởi profile \"" + other.label + "\".");
            }
        }
    }

    private int allocateNextCdpPortLocked() {
        int port = DEFAULT_BASE_CDP_PORT;
        boolean used = true;
        while (used && port < 65000) {
            used = isReservedMusePort(port);
            if (!used) {
                for (FlowProfile p : flowProfiles) {
                    if (p.cdpPort == port) {
                        used = true;
                        break;
                    }
                }
            }
            if (used) port++;
        }
        return port;
    }

    @SuppressWarnings("unchecked")
    private void loadFromDisk() {
        synchronized (stateLock) {
            flowProfiles.clear();
            geminiKeys.clear();
            if (stateFile == null || !Files.isRegularFile(stateFile)) return;
            try {
                String raw = Files.readString(stateFile, StandardCharsets.UTF_8);
                if (raw == null || raw.isBlank()) return;
                Map<String, Object> root = LocalJson.parseObject(raw);
                if (root.containsKey("autoDeleteVideoChat")) {
                    this.autoDeleteVideoChat = !Boolean.FALSE.equals(root.get("autoDeleteVideoChat"));
                } else if (root.containsKey("auto_delete_video_chat")) {
                    this.autoDeleteVideoChat = !Boolean.FALSE.equals(root.get("auto_delete_video_chat"));
                } else {
                    this.autoDeleteVideoChat = true;
                }
                if (root.get("flowProfiles") instanceof List<?> fl) {
                    for (Object o : fl) {
                        if (!(o instanceof Map<?, ?> m)) continue;
                        Map<String, Object> pm = (Map<String, Object>) m;
                        FlowProfile p = new FlowProfile();
                        p.id = LocalJson.getString(pm, "id", "");
                        if (p.id.isBlank()) continue;
                        p.label = LocalJson.getString(pm, "label", p.id);
                        p.cdpPort = parseInt(pm.get("cdpPort"), DEFAULT_BASE_CDP_PORT);
                        if (isReservedMusePort(p.cdpPort)) p.cdpPort = DEFAULT_BASE_CDP_PORT;
                        p.proxyId = "";
                        p.proxyUrl = "";
                        p.defaultModel = GoogleVeoApiClient.normalizeModel(LocalJson.getString(pm, "defaultModel", ""));
                        p.enabled = !Boolean.FALSE.equals(pm.get("enabled"));
                        String st = LocalJson.getString(pm, "status", "idle");
                        p.status = "running".equals(st) ? "idle" : st;
                        p.lastError = LocalJson.getString(pm, "lastError", "");
                        p.lastUsedAt = parseLong(pm.get("lastUsedAt"), 0L);
                        p.createdAt = parseLong(pm.get("createdAt"), System.currentTimeMillis());
                        flowProfiles.add(p);
                    }
                }
                if (root.get("geminiKeys") instanceof List<?> gl) {
                    for (Object o : gl) {
                        if (!(o instanceof Map<?, ?> m)) continue;
                        Map<String, Object> km = (Map<String, Object>) m;
                        GeminiKey k = new GeminiKey();
                        k.id = LocalJson.getString(km, "id", "");
                        k.apiKey = LocalJson.getString(km, "apiKey", "");
                        if (k.id.isBlank() || k.apiKey.isBlank()) continue;
                        k.label = LocalJson.getString(km, "label", k.id);
                        k.defaultModel = GoogleVeoApiClient.normalizeModel(LocalJson.getString(km, "defaultModel", ""));
                        k.enabled = !Boolean.FALSE.equals(km.get("enabled"));
                        String st = LocalJson.getString(km, "status", "idle");
                        k.status = "running".equals(st) ? "idle" : st;
                        k.lastError = LocalJson.getString(km, "lastError", "");
                        k.lastUsedAt = parseLong(km.get("lastUsedAt"), 0L);
                        k.createdAt = parseLong(km.get("createdAt"), System.currentTimeMillis());
                        geminiKeys.add(k);
                    }
                }
            } catch (Exception e) {
                System.err.println("[GoogleFlowAccountService] Loi doc state: " + e.getMessage());
            }
        }
    }

    private void saveLocked() {
        if (stateFile == null) return;
        try {
            if (stateFile.getParent() != null) {
                Files.createDirectories(stateFile.getParent());
            }
            List<Map<String, Object>> fl = new ArrayList<>();
            for (FlowProfile p : flowProfiles) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", p.id);
                m.put("label", p.label);
                m.put("cdpPort", p.cdpPort);
                m.put("proxyId", p.proxyId != null ? p.proxyId : "");
                m.put("proxyUrl", p.proxyUrl != null ? p.proxyUrl : "");
                m.put("defaultModel", p.defaultModel);
                m.put("enabled", p.enabled);
                m.put("status", p.status != null ? p.status : "idle");
                m.put("lastError", p.lastError != null ? p.lastError : "");
                m.put("lastUsedAt", p.lastUsedAt);
                m.put("createdAt", p.createdAt);
                fl.add(m);
            }
            List<Map<String, Object>> gl = new ArrayList<>();
            for (GeminiKey k : geminiKeys) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", k.id);
                m.put("label", k.label);
                m.put("apiKey", k.apiKey);
                m.put("defaultModel", k.defaultModel);
                m.put("enabled", k.enabled);
                m.put("status", k.status != null ? k.status : "idle");
                m.put("lastError", k.lastError != null ? k.lastError : "");
                m.put("lastUsedAt", k.lastUsedAt);
                m.put("createdAt", k.createdAt);
                gl.add(m);
            }
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("version", 1);
            root.put("autoDeleteVideoChat", autoDeleteVideoChat);
            root.put("flowProfiles", fl);
            root.put("geminiKeys", gl);
            Files.writeString(stateFile, LocalJson.stringify(root), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[GoogleFlowAccountService] Loi luu state: " + e.getMessage());
        }
    }

    private void notifyChanged() {
        Runnable cb = this.onChangeCallback;
        if (cb != null) {
            try {
                cb.run();
            } catch (Exception ignored) {
            }
        }
    }

    private static int parseInt(Object v, int fallback) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (Exception ignored) {
            }
        }
        return fallback;
    }

    private static long parseLong(Object v, long fallback) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (Exception ignored) {
            }
        }
        return fallback;
    }
}
