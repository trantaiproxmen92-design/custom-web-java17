package com.museportal;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Resolves exit IP, city, country, timezone, GPS coordinates, IP reputation/risk metadata
 * (ASN, org, residential/mobile/hosting/proxy classification, ARIN/APNIC/RIPE RDAP registrant country,
 * and Cloudflare /cdn-cgi/trace Edge country cross-check) strictly THROUGH the configured upstream proxy.
 */
public final class ProxyGeoIpResolver {

    public record ResolveOutcome(ProxyGeoProfile geoProfile, String detectedProtocol, long latencyMs) {}
    public record IpRiskAssessment(String ipType, String riskLevel, List<String> flags, String summary) {}
    public record RdapInfo(String countryCode, String registrantSummary) {}
    private record EnrichmentBundle(Map<String, Object> ipApi, RdapInfo rdap, String edgeCountry) {}
    private record TunnelResult(Socket socket, String resolvedProtocol) {}
    private record HttpFetchResult(String body, String detectedProtocol) {}

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 12_000;
    private static final int RISK_ENRICH_TIMEOUT_MS = 3_500;
    private static final SSLSocketFactory PERMISSIVE_PROXY_SSL = createPermissiveSslFactory();
    private static final AtomicInteger ENRICH_THREAD_SEQ = new AtomicInteger(0);
    private static final ExecutorService ENRICH_POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "proxy-geo-enrich-" + ENRICH_THREAD_SEQ.incrementAndGet());
        t.setDaemon(true);
        return t;
    });

    private static final List<String> HOSTING_KEYWORDS = List.of(
            "digitalocean", "amazon", "aws", "google cloud", "microsoft azure", "hetzner",
            "ovh", "linode", "akamai", "vultr", "choopa", "contabo", "datacamp", "m247",
            "ddps", "hosting", "datacenter", "data center", "vps", "cloud", "server",
            "leaseweb", "cogent", "psychz", "sharktech", "tzulo", "colocrossing",
            "packethub", "quadranet", "zenlayer", "alibaba", "tencent", "oracle",
            "cloudflare", "fastly", "scaleway", "kamatera", "ionos", "rackspace", "serverius"
    );
    private static final List<String> PROXY_VPN_KEYWORDS = List.of(
            "vpn", "proxy", "tor exit", "anonymizer", "nordvpn", "expressvpn", "surfshark",
            "mullvad", "proton", "private internet access"
    );

    private ProxyGeoIpResolver() {}

    public static ResolveOutcome resolveThroughProxy(String rawProxyUrl) throws IOException {
        return resolveThroughProxy(LocalProxyRelay.parseUpstream(rawProxyUrl), CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
    }

    public static ResolveOutcome resolveThroughProxy(
            LocalProxyRelay.UpstreamSpec spec,
            int connectTimeoutMs,
            int readTimeoutMs
    ) throws IOException {
        long start = System.nanoTime();
        StringBuilder errors = new StringBuilder();
        int connMs = connectTimeoutMs > 0 ? connectTimeoutMs : CONNECT_TIMEOUT_MS;
        int readMs = readTimeoutMs > 0 ? readTimeoutMs : READ_TIMEOUT_MS;
        int enrichMs = Math.min(RISK_ENRICH_TIMEOUT_MS, Math.max(2_000, readMs / 2));

        // Provider 1: ipwho.is
        try {
            HttpFetchResult res = fetchThroughProxy(spec, "https", "ipwho.is", 443, "/", connMs, readMs);
            long lat = elapsedMs(start);
            Map<String, Object> json = LocalJson.parseObject(res.body());
            if (Boolean.TRUE.equals(json.get("success"))) {
                String exitIp = LocalJson.getString(json, "ip", "");
                LocalProxyRelay.UpstreamSpec resolvedSpec = withDetectedScheme(spec, res.detectedProtocol());
                EnrichmentBundle enrich = fetchParallelEnrichment(resolvedSpec, exitIp, true, enrichMs);
                return new ResolveOutcome(parseIpWhoIs(json, enrich), res.detectedProtocol(), lat);
            }
            errors.append("ipwho.is: ").append(json.get("message")).append("; ");
        } catch (Exception e) {
            errors.append("ipwho.is: ").append(e.getMessage()).append("; ");
        }

        // Provider 2: ip-api.com
        try {
            long p2Start = System.nanoTime();
            HttpFetchResult res = fetchThroughProxy(spec, "http", "ip-api.com", 80,
                    "/json/?fields=status,message,country,countryCode,regionName,city,lat,lon,timezone,offset,isp,org,as,mobile,proxy,hosting,query",
                    connMs, readMs);
            long lat = elapsedMs(p2Start);
            Map<String, Object> json = LocalJson.parseObject(res.body());
            if ("success".equalsIgnoreCase(LocalJson.getString(json, "status", ""))) {
                String exitIp = LocalJson.getString(json, "query", "");
                LocalProxyRelay.UpstreamSpec resolvedSpec = withDetectedScheme(spec, res.detectedProtocol());
                EnrichmentBundle enrich = fetchParallelEnrichment(resolvedSpec, exitIp, false, enrichMs);
                return new ResolveOutcome(parseIpApiCom(json, enrich), res.detectedProtocol(), lat);
            }
            errors.append("ip-api.com: ").append(json.get("message")).append("; ");
        } catch (Exception e) {
            errors.append("ip-api.com: ").append(e.getMessage()).append("; ");
        }

        // Provider 3: ipapi.co
        try {
            long p3Start = System.nanoTime();
            HttpFetchResult res = fetchThroughProxy(spec, "https", "ipapi.co", 443, "/json/", connMs, readMs);
            long lat = elapsedMs(p3Start);
            Map<String, Object> json = LocalJson.parseObject(res.body());
            if (!Boolean.TRUE.equals(json.get("error")) && !LocalJson.getString(json, "ip", "").isBlank()) {
                String exitIp = LocalJson.getString(json, "ip", "");
                LocalProxyRelay.UpstreamSpec resolvedSpec = withDetectedScheme(spec, res.detectedProtocol());
                EnrichmentBundle enrich = fetchParallelEnrichment(resolvedSpec, exitIp, true, enrichMs);
                return new ResolveOutcome(parseIpApiCo(json, enrich), res.detectedProtocol(), lat);
            }
            errors.append("ipapi.co: ").append(json.get("reason")).append("; ");
        } catch (Exception e) {
            errors.append("ipapi.co: ").append(e.getMessage()).append("; ");
        }

        throw new IOException("Không thể kết nối hoặc tra cứu GeoIP qua proxy "
                + spec.host() + ":" + spec.port() + " (" + errors + ")");
    }

    private static LocalProxyRelay.UpstreamSpec withDetectedScheme(LocalProxyRelay.UpstreamSpec spec, String detected) {
        String s = detected == null ? spec.scheme() : detected.toLowerCase(Locale.ROOT);
        if ("socks5".equals(s)) s = "socks5h";
        return new LocalProxyRelay.UpstreamSpec(spec.rawUrl(), s, spec.host(), spec.port(), spec.username(), spec.password());
    }

    private static EnrichmentBundle fetchParallelEnrichment(
            LocalProxyRelay.UpstreamSpec spec, String exitIp, boolean includeIpApi, int enrichTimeoutMs) {
        CompletableFuture<Map<String, Object>> ipApiFut = includeIpApi
                ? CompletableFuture.supplyAsync(() -> fetchIpApiRiskBestEffort(spec, enrichTimeoutMs), ENRICH_POOL)
                : CompletableFuture.completedFuture(null);
        CompletableFuture<RdapInfo> rdapFut = CompletableFuture.supplyAsync(
                () -> fetchRdapBestEffort(spec, exitIp, enrichTimeoutMs), ENRICH_POOL);
        CompletableFuture<String> edgeFut = CompletableFuture.supplyAsync(
                () -> fetchCloudflareLocBestEffort(spec, enrichTimeoutMs), ENRICH_POOL);

        Map<String, Object> ipApi = null;
        RdapInfo rdap = new RdapInfo("", "");
        String edge = "";
        try { ipApi = ipApiFut.get(enrichTimeoutMs + 500L, TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
        try {
            RdapInfo r = rdapFut.get(enrichTimeoutMs + 500L, TimeUnit.MILLISECONDS);
            if (r != null) rdap = r;
        } catch (Exception ignored) {}
        try {
            String e = edgeFut.get(enrichTimeoutMs + 500L, TimeUnit.MILLISECONDS);
            if (e != null) edge = e;
        } catch (Exception ignored) {}
        return new EnrichmentBundle(ipApi, rdap, edge);
    }

    private static Map<String, Object> fetchIpApiRiskBestEffort(LocalProxyRelay.UpstreamSpec spec, int timeoutMs) {
        try {
            HttpFetchResult res = fetchThroughProxy(spec, "http", "ip-api.com", 80,
                    "/json/?fields=status,mobile,proxy,hosting,as,org,isp", timeoutMs, timeoutMs);
            Map<String, Object> json = LocalJson.parseObject(res.body());
            if ("success".equalsIgnoreCase(LocalJson.getString(json, "status", ""))) {
                return json;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String fetchCloudflareLocBestEffort(LocalProxyRelay.UpstreamSpec spec, int timeoutMs) {
        try {
            HttpFetchResult res = fetchThroughProxy(spec, "https", "www.cloudflare.com", 443,
                    "/cdn-cgi/trace", timeoutMs, timeoutMs);
            for (String line : res.body().split("\\r?\\n")) {
                if (line.startsWith("loc=")) {
                    String cc = line.substring(4).trim().toUpperCase(Locale.ROOT);
                    if (cc.length() == 2 && cc.matches("^[A-Z]{2}$")) return cc;
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static RdapInfo fetchRdapBestEffort(LocalProxyRelay.UpstreamSpec spec, String exitIp, int timeoutMs) {
        if (exitIp == null || exitIp.isBlank() || !exitIp.matches("^[0-9a-fA-F.:]+$")) {
            return new RdapInfo("", "");
        }
        String[][] rirs = {
                {"rdap.arin.net", "/registry/ip/" + exitIp},
                {"rdap.apnic.net", "/ip/" + exitIp},
                {"rdap.db.ripe.net", "/ip/" + exitIp}
        };
        for (String[] rir : rirs) {
            try {
                HttpFetchResult res = fetchThroughProxy(spec, "https", rir[0], 443, rir[1], timeoutMs, timeoutMs);
                Map<String, Object> json = LocalJson.parseObject(res.body());
                RdapInfo parsed = parseRdapRegistrant(json);
                if (!parsed.countryCode().isBlank() || !parsed.registrantSummary().isBlank()) {
                    return parsed;
                }
            } catch (Exception ignored) {}
        }
        return new RdapInfo("", "");
    }

    @SuppressWarnings("unchecked")
    public static RdapInfo parseRdapRegistrant(Map<String, Object> rdapJson) {
        if (rdapJson == null || rdapJson.isEmpty()) return new RdapInfo("", "");
        String topCountry = normalizeCountryNameOrCode(LocalJson.getString(rdapJson, "country", ""));
        String registrantName = "";
        String registrantAdr = "";
        String vcardCountry = "";

        if (rdapJson.get("entities") instanceof List<?> entities) {
            for (Object item : entities) {
                if (!(item instanceof Map<?, ?> em)) continue;
                Map<String, Object> entity = (Map<String, Object>) em;
                boolean isRegistrant = false;
                if (entity.get("roles") instanceof List<?> roles) {
                    for (Object r : roles) {
                        if ("registrant".equalsIgnoreCase(String.valueOf(r))) {
                            isRegistrant = true;
                            break;
                        }
                    }
                }
                if (!isRegistrant && !registrantName.isBlank()) continue;

                Object rawVcard = entity.get("vcardArray");
                if (rawVcard instanceof List<?> vcardArr && vcardArr.size() >= 2 && vcardArr.get(1) instanceof List<?> props) {
                    for (Object pObj : props) {
                        if (!(pObj instanceof List<?> prop) || prop.size() < 4) continue;
                        String field = String.valueOf(prop.get(0)).toLowerCase(Locale.ROOT);
                        if ("fn".equals(field) && registrantName.isBlank()) {
                            registrantName = String.valueOf(prop.get(3)).trim();
                        } else if ("adr".equals(field)) {
                            String label = "";
                            if (prop.get(1) instanceof Map<?, ?> params) {
                                Object lbl = params.get("label");
                                if (lbl != null) label = String.valueOf(lbl).trim();
                            }
                            if (label.isBlank() && prop.get(3) instanceof List<?> adrParts) {
                                List<String> nonEmpty = new ArrayList<>();
                                for (Object ap : adrParts) {
                                    String s = ap == null ? "" : String.valueOf(ap).trim();
                                    if (!s.isBlank()) nonEmpty.add(s);
                                }
                                label = String.join(", ", nonEmpty);
                            }
                            if (!label.isBlank()) {
                                String cleaned = label.replaceAll("\\r?\\n+", ", ").replaceAll(",\\s*,+", ", ").trim();
                                if (registrantAdr.isBlank() || isRegistrant) registrantAdr = cleaned;
                                String detected = extractCountryFromAddress(label);
                                if (!detected.isBlank() && (vcardCountry.isBlank() || isRegistrant)) {
                                    vcardCountry = detected;
                                }
                            }
                        }
                    }
                }
            }
        }
        String finalCountry = !vcardCountry.isBlank() ? vcardCountry : topCountry;
        String summary = registrantName;
        if (!registrantAdr.isBlank()) {
            summary = summary.isBlank() ? registrantAdr : (summary + " (" + registrantAdr + ")");
        }
        return new RdapInfo(finalCountry, summary);
    }

    public static String extractCountryFromAddress(String rawAddress) {
        if (rawAddress == null || rawAddress.isBlank()) return "";
        String[] lines = rawAddress.split("[\\r\\n,]+");
        for (int i = lines.length - 1; i >= 0; i--) {
            String cc = normalizeCountryNameOrCode(lines[i]);
            if (!cc.isBlank()) return cc;
        }
        return "";
    }

    private static String normalizeCountryNameOrCode(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.trim();
        String up = s.toUpperCase(Locale.ROOT);
        if (up.length() == 2 && up.matches("^[A-Z]{2}$")) return up;
        String lower = s.toLowerCase(Locale.ROOT).replaceAll("[^a-z\\s]", "").replaceAll("\\s+", " ").trim();
        return switch (lower) {
            case "viet nam", "vietnam", "socialist republic of viet nam" -> "VN";
            case "united states", "united states of america", "usa", "us" -> "US";
            case "canada" -> "CA";
            case "united kingdom", "great britain", "uk", "england" -> "GB";
            case "singapore" -> "SG";
            case "japan" -> "JP";
            case "germany", "deutschland" -> "DE";
            case "france" -> "FR";
            case "australia" -> "AU";
            case "netherlands", "holland" -> "NL";
            case "south korea", "korea", "republic of korea" -> "KR";
            case "china", "peoples republic of china" -> "CN";
            case "hong kong" -> "HK";
            case "taiwan" -> "TW";
            case "india" -> "IN";
            case "russia", "russian federation" -> "RU";
            case "thailand" -> "TH";
            case "indonesia" -> "ID";
            case "malaysia" -> "MY";
            case "philippines" -> "PH";
            case "brazil" -> "BR";
            case "mexico" -> "MX";
            case "ireland" -> "IE";
            case "switzerland" -> "CH";
            case "sweden" -> "SE";
            case "poland" -> "PL";
            case "italy" -> "IT";
            case "spain" -> "ES";
            default -> "";
        };
    }

    public static IpRiskAssessment classifyIpRisk(
            String isp, String org, String asn,
            Boolean apiHosting, Boolean apiProxy, Boolean apiMobile,
            String geoCountryCode, String rdapCountry, String edgeCountry
    ) {
        List<String> flags = new ArrayList<>();
        boolean isHosting = Boolean.TRUE.equals(apiHosting);
        boolean isProxy = Boolean.TRUE.equals(apiProxy);
        boolean isMobile = Boolean.TRUE.equals(apiMobile);

        String combined = ((isp == null ? "" : isp) + " " + (org == null ? "" : org) + " " + (asn == null ? "" : asn))
                .toLowerCase(Locale.ROOT);
        if (isProxy) flags.add("proxy_vpn");
        if (isHosting) flags.add("hosting_dc");
        if (isMobile) flags.add("mobile_carrier");

        for (String kw : PROXY_VPN_KEYWORDS) {
            if (combined.contains(kw)) {
                if (!flags.contains("proxy_vpn")) flags.add("proxy_vpn");
                isProxy = true;
                break;
            }
        }
        for (String kw : HOSTING_KEYWORDS) {
            if (combined.contains(kw)) {
                if (!flags.contains("hosting_dc")) flags.add("hosting_dc");
                isHosting = true;
                break;
            }
        }

        String geoCc = geoCountryCode == null ? "" : geoCountryCode.trim().toUpperCase(Locale.ROOT);
        String rdapCc = rdapCountry == null ? "" : rdapCountry.trim().toUpperCase(Locale.ROOT);
        String edgeCc = edgeCountry == null ? "" : edgeCountry.trim().toUpperCase(Locale.ROOT);

        boolean rdapMismatch = !geoCc.isBlank() && !rdapCc.isBlank() && !geoCc.equalsIgnoreCase(rdapCc);
        boolean edgeMismatch = !geoCc.isBlank() && !edgeCc.isBlank() && !geoCc.equalsIgnoreCase(edgeCc);
        if (rdapMismatch) {
            flags.add("rdap_country_mismatch");
            if ("VN".equalsIgnoreCase(rdapCc)) flags.add("rdap_vn_registrant");
        }
        if (edgeMismatch) flags.add("edge_country_mismatch");

        String ipType = isProxy ? "proxy" : (isHosting ? "hosting" : (isMobile ? "mobile" : "residential"));
        if (rdapMismatch) {
            String msg = "VN".equalsIgnoreCase(rdapCc)
                    ? ("Rủi ro cao: GeoIP báo " + geoCc + " nhưng ARIN/RDAP đăng ký chủ IP tại VN")
                    : ("Rủi ro cao: Lệch quốc gia GeoIP (" + geoCc + ") ≠ RDAP/WHOIS (" + rdapCc + ")");
            return new IpRiskAssessment(ipType, "high", flags, msg);
        }
        if (edgeMismatch) {
            return new IpRiskAssessment(ipType, "high", flags,
                    "Rủi ro cao: Lệch quốc gia GeoIP (" + geoCc + ") ≠ Cloudflare Edge (" + edgeCc + ")");
        }
        if (isProxy) {
            return new IpRiskAssessment("proxy", "high", flags,
                    isHosting ? "Rủi ro cao: Proxy/VPN + Hosting" : "Rủi ro cao: Proxy / VPN / Exit Node");
        }
        if (isHosting) {
            return new IpRiskAssessment("hosting", "medium", flags, "Cảnh báo: IP Datacenter / Hosting");
        }
        if (isMobile) {
            return new IpRiskAssessment("mobile", "low", flags, "Rất sạch (Mobile / 4G-5G Carrier)");
        }
        if (apiHosting != null && apiProxy != null) {
            return new IpRiskAssessment("residential", "low", flags, "Sạch (Residential / ISP dân cư)");
        }
        return new IpRiskAssessment("residential", "low", flags, "ISP dân cư (chưa có cờ hosting/proxy)");
    }

    private static String normalizeAsn(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String t = raw.trim();
        int sp = t.indexOf(' ');
        String head = sp > 0 ? t.substring(0, sp) : t;
        return head.matches("^\\d+$") ? ("AS" + head) : head.toUpperCase(Locale.ROOT);
    }

    @SuppressWarnings("unchecked")
    private static ProxyGeoProfile parseIpWhoIs(Map<String, Object> json, EnrichmentBundle enrich) {
        String ip = LocalJson.getString(json, "ip", "");
        String country = LocalJson.getString(json, "country", "");
        String countryCode = LocalJson.getString(json, "country_code", "US");
        String region = LocalJson.getString(json, "region", "");
        String city = LocalJson.getString(json, "city", "");
        double rawLat = asDouble(json.get("latitude"), 0.0);
        double rawLon = asDouble(json.get("longitude"), 0.0);

        String timezone = "UTC";
        int offsetSec = 0;
        if (json.get("timezone") instanceof Map<?, ?> tzMap) {
            Map<String, Object> tz = (Map<String, Object>) tzMap;
            timezone = LocalJson.getString(tz, "id", "UTC");
            offsetSec = asInt(tz.get("offset"), computeOffsetSeconds(timezone));
        } else {
            offsetSec = computeOffsetSeconds(timezone);
        }

        String isp = "";
        String org = "";
        String asn = "";
        if (json.get("connection") instanceof Map<?, ?> connMap) {
            Map<String, Object> conn = (Map<String, Object>) connMap;
            isp = LocalJson.getString(conn, "isp", LocalJson.getString(conn, "org", ""));
            org = LocalJson.getString(conn, "org", "");
            if (conn.get("asn") != null) asn = normalizeAsn(String.valueOf(conn.get("asn")));
        }

        Boolean apiHosting = null;
        Boolean apiProxy = null;
        Boolean apiMobile = null;
        Map<String, Object> riskExtra = enrich != null ? enrich.ipApi() : null;
        if (riskExtra != null) {
            if (riskExtra.get("hosting") instanceof Boolean b) apiHosting = b;
            if (riskExtra.get("proxy") instanceof Boolean b) apiProxy = b;
            if (riskExtra.get("mobile") instanceof Boolean b) apiMobile = b;
            if (asn.isBlank()) asn = normalizeAsn(LocalJson.getString(riskExtra, "as", ""));
            if (org.isBlank()) org = LocalJson.getString(riskExtra, "org", "");
            if (isp.isBlank()) isp = LocalJson.getString(riskExtra, "isp", "");
        }

        String rdapCc = enrich != null && enrich.rdap() != null ? enrich.rdap().countryCode() : "";
        String rdapOrg = enrich != null && enrich.rdap() != null ? enrich.rdap().registrantSummary() : "";
        String edgeCc = enrich != null ? enrich.edgeCountry() : "";

        IpRiskAssessment risk = classifyIpRisk(isp, org, asn, apiHosting, apiProxy, apiMobile, countryCode, rdapCc, edgeCc);
        return buildGeoProfile(ip, country, countryCode, region, city, isp, timezone, offsetSec, rawLat, rawLon,
                riskExtra != null ? "ipwho.is+ip-api+rdap" : "ipwho.is+rdap", asn, org, risk, rdapCc, rdapOrg, edgeCc);
    }

    private static ProxyGeoProfile parseIpApiCom(Map<String, Object> json, EnrichmentBundle enrich) {
        String ip = LocalJson.getString(json, "query", "");
        String country = LocalJson.getString(json, "country", "");
        String countryCode = LocalJson.getString(json, "countryCode", "US");
        String region = LocalJson.getString(json, "regionName", "");
        String city = LocalJson.getString(json, "city", "");
        String isp = LocalJson.getString(json, "isp", "");
        String org = LocalJson.getString(json, "org", "");
        String asn = normalizeAsn(LocalJson.getString(json, "as", ""));
        String timezone = LocalJson.getString(json, "timezone", "UTC");
        int offsetSec = asInt(json.get("offset"), computeOffsetSeconds(timezone));
        double rawLat = asDouble(json.get("lat"), 0.0);
        double rawLon = asDouble(json.get("lon"), 0.0);

        Boolean apiHosting = json.get("hosting") instanceof Boolean b ? b : null;
        Boolean apiProxy = json.get("proxy") instanceof Boolean b ? b : null;
        Boolean apiMobile = json.get("mobile") instanceof Boolean b ? b : null;
        String rdapCc = enrich != null && enrich.rdap() != null ? enrich.rdap().countryCode() : "";
        String rdapOrg = enrich != null && enrich.rdap() != null ? enrich.rdap().registrantSummary() : "";
        String edgeCc = enrich != null ? enrich.edgeCountry() : "";

        IpRiskAssessment risk = classifyIpRisk(isp, org, asn, apiHosting, apiProxy, apiMobile, countryCode, rdapCc, edgeCc);
        return buildGeoProfile(ip, country, countryCode, region, city, isp, timezone, offsetSec, rawLat, rawLon,
                "ip-api.com+rdap", asn, org, risk, rdapCc, rdapOrg, edgeCc);
    }

    private static ProxyGeoProfile parseIpApiCo(Map<String, Object> json, EnrichmentBundle enrich) {
        String ip = LocalJson.getString(json, "ip", "");
        String country = LocalJson.getString(json, "country_name", "");
        String countryCode = LocalJson.getString(json, "country_code", "US");
        String region = LocalJson.getString(json, "region", "");
        String city = LocalJson.getString(json, "city", "");
        String isp = LocalJson.getString(json, "org", "");
        String asn = normalizeAsn(LocalJson.getString(json, "asn", ""));
        String timezone = LocalJson.getString(json, "timezone", "UTC");
        int offsetSec = computeOffsetSeconds(timezone);
        double rawLat = asDouble(json.get("latitude"), 0.0);
        double rawLon = asDouble(json.get("longitude"), 0.0);

        Boolean apiHosting = null;
        Boolean apiProxy = null;
        Boolean apiMobile = null;
        Map<String, Object> riskExtra = enrich != null ? enrich.ipApi() : null;
        if (riskExtra != null) {
            if (riskExtra.get("hosting") instanceof Boolean b) apiHosting = b;
            if (riskExtra.get("proxy") instanceof Boolean b) apiProxy = b;
            if (riskExtra.get("mobile") instanceof Boolean b) apiMobile = b;
        }
        String rdapCc = enrich != null && enrich.rdap() != null ? enrich.rdap().countryCode() : "";
        String rdapOrg = enrich != null && enrich.rdap() != null ? enrich.rdap().registrantSummary() : "";
        String edgeCc = enrich != null ? enrich.edgeCountry() : "";

        IpRiskAssessment risk = classifyIpRisk(isp, isp, asn, apiHosting, apiProxy, apiMobile, countryCode, rdapCc, edgeCc);
        return buildGeoProfile(ip, country, countryCode, region, city, isp, timezone, offsetSec, rawLat, rawLon,
                "ipapi.co+rdap", asn, isp, risk, rdapCc, rdapOrg, edgeCc);
    }

    private static ProxyGeoProfile buildGeoProfile(
            String ip, String country, String countryCode, String region, String city,
            String isp, String timezone, int offsetSec, double rawLat, double rawLon,
            String provider, String asn, String org, IpRiskAssessment risk,
            String rdapCountry, String rdapOrg, String edgeCountry
    ) {
        double distanceMeters = 150.0 + RANDOM.nextDouble() * 250.0;
        double bearingRad = RANDOM.nextDouble() * 2.0 * Math.PI;
        double deltaLat = (distanceMeters * Math.cos(bearingRad)) / 111_320.0;
        double cosLat = Math.max(0.1, Math.cos(Math.toRadians(rawLat)));
        double deltaLon = (distanceMeters * Math.sin(bearingRad)) / (111_320.0 * cosLat);

        double jitterLat = roundCoord(rawLat + deltaLat);
        double jitterLon = roundCoord(rawLon + deltaLon);
        double accuracy = Math.round((18.0 + RANDOM.nextDouble() * 35.0) * 10.0) / 10.0;

        ProxyLocaleMapper.LocaleSpec localeSpec = ProxyLocaleMapper.forCountry(countryCode);
        int resolvedOffset = offsetSec != 0 ? offsetSec : computeOffsetSeconds(timezone);

        return new ProxyGeoProfile(
                ip, country, countryCode, region, city, isp,
                timezone, resolvedOffset, jitterLat, jitterLon, rawLat, rawLon, accuracy,
                localeSpec.primaryLocale(), localeSpec.languages(), localeSpec.acceptLanguage(),
                provider, Instant.now().toString(), false,
                asn, org, risk.ipType(), risk.riskLevel(), risk.flags(), risk.summary(),
                rdapCountry, rdapOrg, edgeCountry
        );
    }

    private static HttpFetchResult fetchThroughProxy(
            LocalProxyRelay.UpstreamSpec spec,
            String targetScheme,
            String targetHost,
            int targetPort,
            String path,
            int connectTimeoutMs,
            int readTimeoutMs
    ) throws IOException {
        TunnelResult tunnel = openTunnel(spec, targetHost, targetPort, connectTimeoutMs, readTimeoutMs);
        Socket rawSocket = tunnel.socket();
        Socket ioSocket = rawSocket;
        try {
            if ("https".equalsIgnoreCase(targetScheme)) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(rawSocket, targetHost, targetPort, true);
                ssl.setSoTimeout(readTimeoutMs);
                ssl.startHandshake();
                ioSocket = ssl;
            }
            String req = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + targetHost + "\r\n"
                    + "User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/134.0.0.0 Safari/537.36\r\n"
                    + "Accept: application/json\r\n"
                    + "Accept-Encoding: identity\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream out = ioSocket.getOutputStream();
            out.write(req.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            InputStream in = ioSocket.getInputStream();
            String headerBlock = readHttpHeaderBlock(in);
            if (headerBlock.isEmpty()) throw new IOException("Empty HTTP response from " + targetHost);
            String[] lines = headerBlock.split("\r\n");
            String[] parts = lines[0].split(" ", 3);
            int status = parts.length >= 2 ? Integer.parseInt(parts[1].trim()) : 0;
            if (status < 200 || status >= 300) {
                throw new IOException("HTTP " + status + " from " + targetHost);
            }
            boolean chunked = false;
            int contentLength = -1;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    String k = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String v = lines[i].substring(colon + 1).trim().toLowerCase(Locale.ROOT);
                    if ("transfer-encoding".equals(k) && v.contains("chunked")) chunked = true;
                    else if ("content-length".equals(k)) {
                        try { contentLength = Integer.parseInt(v); } catch (NumberFormatException ignored) {}
                    }
                }
            }
            byte[] bodyBytes = chunked ? readChunked(in) : readBody(in, contentLength);
            return new HttpFetchResult(new String(bodyBytes, StandardCharsets.UTF_8), tunnel.resolvedProtocol());
        } finally {
            closeQuietly(ioSocket);
            closeQuietly(rawSocket);
        }
    }

    static TunnelResult openTunnel(
            LocalProxyRelay.UpstreamSpec spec,
            String targetHost,
            int targetPort,
            int connectTimeoutMs,
            int readTimeoutMs
    ) throws IOException {
        String s = spec.scheme() == null ? "http" : spec.scheme().toLowerCase(Locale.ROOT);
        if ("socks5".equals(s) || "socks5h".equals(s)) {
            return new TunnelResult(openViaSocks5(spec, targetHost, targetPort, connectTimeoutMs, readTimeoutMs), "SOCKS5");
        }
        if ("https".equals(s)) {
            return new TunnelResult(openViaHttpConnect(spec, true, targetHost, targetPort, connectTimeoutMs, readTimeoutMs), "HTTPS");
        }
        // HTTP or AUTO: try HTTP CONNECT first, fallback to SOCKS5 on protocol mismatch
        IOException httpErr;
        try {
            return new TunnelResult(openViaHttpConnect(spec, false, targetHost, targetPort, connectTimeoutMs, readTimeoutMs), "HTTP");
        } catch (IOException e) {
            httpErr = e;
        }
        try {
            return new TunnelResult(openViaSocks5(spec, targetHost, targetPort, connectTimeoutMs, readTimeoutMs), "SOCKS5");
        } catch (IOException socksErr) {
            throw new IOException("Upstream proxy failed (HTTP: " + httpErr.getMessage()
                    + " | SOCKS5: " + socksErr.getMessage() + ")", socksErr);
        }
    }

    private static Socket openViaHttpConnect(
            LocalProxyRelay.UpstreamSpec spec,
            boolean tlsToProxy,
            String targetHost,
            int targetPort,
            int connectTimeoutMs,
            int readTimeoutMs
    ) throws IOException {
        Socket raw = new Socket();
        Socket sock = raw;
        try {
            raw.setTcpNoDelay(true);
            raw.connect(new InetSocketAddress(spec.host(), spec.port()), connectTimeoutMs);
            raw.setSoTimeout(readTimeoutMs);
            if (tlsToProxy) {
                SSLSocket ssl = (SSLSocket) PERMISSIVE_PROXY_SSL.createSocket(raw, spec.host(), spec.port(), true);
                ssl.setSoTimeout(readTimeoutMs);
                ssl.startHandshake();
                sock = ssl;
            }
            String authority = targetHost.contains(":") && !targetHost.startsWith("[")
                    ? ("[" + targetHost + "]:" + targetPort)
                    : (targetHost + ":" + targetPort);
            StringBuilder req = new StringBuilder();
            req.append("CONNECT ").append(authority).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(authority).append("\r\n");
            req.append("Proxy-Connection: keep-alive\r\n");
            if (spec.username() != null && !spec.username().isEmpty()) {
                String cred = spec.username() + ":" + (spec.password() != null ? spec.password() : "");
                req.append("Proxy-Authorization: Basic ")
                        .append(Base64.getEncoder().encodeToString(cred.getBytes(StandardCharsets.UTF_8)))
                        .append("\r\n");
            }
            req.append("\r\n");
            OutputStream out = sock.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            String header = readHttpHeaderBlock(sock.getInputStream());
            if (header.isEmpty()) throw new IOException("Upstream HTTP proxy closed without response");
            int lineEnd = header.indexOf("\r\n");
            String statusLine = lineEnd > 0 ? header.substring(0, lineEnd) : header;
            if (!statusLine.startsWith("HTTP/")) throw new IOException("Not HTTP proxy response: " + statusLine);
            String[] parts = statusLine.split(" ", 3);
            int code = parts.length >= 2 ? asInt(parts[1], 0) : 0;
            if (code == 407) throw new IOException("Upstream proxy rejected credentials (407)");
            if (code < 200 || code >= 300) throw new IOException("HTTP CONNECT failed: " + statusLine);
            return sock;
        } catch (IOException e) {
            closeQuietly(sock);
            closeQuietly(raw);
            throw e;
        }
    }

    private static Socket openViaSocks5(
            LocalProxyRelay.UpstreamSpec spec,
            String targetHost,
            int targetPort,
            int connectTimeoutMs,
            int readTimeoutMs
    ) throws IOException {
        Socket sock = new Socket();
        try {
            sock.setTcpNoDelay(true);
            sock.connect(new InetSocketAddress(spec.host(), spec.port()), connectTimeoutMs);
            sock.setSoTimeout(readTimeoutMs);
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();

            boolean hasAuth = spec.username() != null && !spec.username().isEmpty();
            if (hasAuth) out.write(new byte[]{0x05, 0x02, 0x00, 0x02});
            else out.write(new byte[]{0x05, 0x01, 0x00});
            out.flush();

            byte[] mResp = readExactly(in, 2);
            if (mResp[0] != 0x05) throw new IOException("Invalid SOCKS5 version: " + (mResp[0] & 0xFF));
            int method = mResp[1] & 0xFF;
            if (method == 0xFF) throw new IOException("SOCKS5 proxy rejected auth methods");
            if (method == 0x02) {
                byte[] u = spec.username().getBytes(StandardCharsets.UTF_8);
                byte[] p = (spec.password() != null ? spec.password() : "").getBytes(StandardCharsets.UTF_8);
                ByteArrayOutputStream auth = new ByteArrayOutputStream();
                auth.write(0x01);
                auth.write(u.length);
                auth.write(u);
                auth.write(p.length);
                auth.write(p);
                out.write(auth.toByteArray());
                out.flush();
                byte[] aResp = readExactly(in, 2);
                if (aResp[1] != 0x00) throw new IOException("SOCKS5 auth failed (status=" + (aResp[1] & 0xFF) + ")");
            } else if (method != 0x00) {
                throw new IOException("Unsupported SOCKS5 auth method: " + method);
            }

            // ATYP = 0x03 (DOMAINNAME) -> remote DNS at proxy exit (prevents local DNS leak!)
            byte[] hb = targetHost.getBytes(StandardCharsets.US_ASCII);
            ByteArrayOutputStream req = new ByteArrayOutputStream();
            req.write(0x05);
            req.write(0x01);
            req.write(0x00);
            req.write(0x03);
            req.write(hb.length);
            req.write(hb);
            req.write((targetPort >> 8) & 0xFF);
            req.write(targetPort & 0xFF);
            out.write(req.toByteArray());
            out.flush();

            byte[] head = readExactly(in, 4);
            if (head[0] != 0x05 || (head[1] & 0xFF) != 0x00) {
                throw new IOException("SOCKS5 CONNECT rejected (rep=0x" + Integer.toHexString(head[1] & 0xFF) + ")");
            }
            int atyp = head[3] & 0xFF;
            if (atyp == 0x01) readExactly(in, 6);
            else if (atyp == 0x04) readExactly(in, 18);
            else if (atyp == 0x03) {
                int len = in.read();
                if (len < 0) throw new IOException("Unexpected EOF in SOCKS5 bound host");
                readExactly(in, len + 2);
            }
            return sock;
        } catch (IOException e) {
            closeQuietly(sock);
            throw e;
        }
    }

    private static String readHttpHeaderBlock(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
        int state = 0;
        int b;
        while ((b = in.read()) != -1) {
            baos.write(b);
            if (baos.size() > 65536) throw new IOException("HTTP header too large");
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = (b == '\r') ? 1 : 0;
        }
        return baos.toString(StandardCharsets.ISO_8859_1);
    }

    private static byte[] readExactly(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new IOException("Unexpected EOF from proxy");
            off += n;
        }
        return buf;
    }

    private static byte[] readBody(InputStream in, int contentLength) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        if (contentLength >= 0) {
            int rem = contentLength;
            while (rem > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, rem));
                if (n < 0) break;
                baos.write(buf, 0, n);
                rem -= n;
            }
        } else {
            int n;
            while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) break;
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            if (hex.isEmpty()) continue;
            int size = Integer.parseInt(hex, 16);
            if (size == 0) break;
            byte[] chunk = readExactly(in, size);
            out.write(chunk);
            readLine(in);
        }
        return out.toByteArray();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        int prev = -1;
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] arr = baos.toByteArray();
                int len = (prev == '\r' && arr.length > 0) ? arr.length - 1 : arr.length;
                return new String(arr, 0, len, StandardCharsets.ISO_8859_1);
            }
            baos.write(b);
            prev = b;
        }
        return baos.size() == 0 ? null : baos.toString(StandardCharsets.ISO_8859_1);
    }

    private static SSLSocketFactory createPermissiveSslFactory() {
        try {
            TrustManager[] tm = new TrustManager[]{new X509TrustManager() {
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                public void checkClientTrusted(X509Certificate[] c, String a) {}
                public void checkServerTrusted(X509Certificate[] c, String a) {}
            }};
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, tm, new SecureRandom());
            return sc.getSocketFactory();
        } catch (Exception e) {
            return (SSLSocketFactory) SSLSocketFactory.getDefault();
        }
    }

    private static int computeOffsetSeconds(String tz) {
        try { return ZoneId.of(tz).getRules().getOffset(Instant.now()).getTotalSeconds(); }
        catch (Exception e) { return 0; }
    }

    private static double roundCoord(double v) {
        return Math.round(v * 1_000_000.0) / 1_000_000.0;
    }

    private static int asInt(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) { try { return Integer.parseInt(s.trim()); } catch (Exception ignored) {} }
        return def;
    }

    private static double asDouble(Object v, double def) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) { try { return Double.parseDouble(s.trim()); } catch (Exception ignored) {} }
        return def;
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static void closeQuietly(Socket s) {
        if (s != null) { try { s.close(); } catch (IOException ignored) {} }
    }
}
