package com.museportal;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Resolved geographic, IP reputation, RDAP, Cloudflare Edge, and browser fingerprint alignment profile
 * matched strictly to the proxy exit IP.
 */
public final class ProxyGeoProfile {
    private final String ip;
    private final String country;
    private final String countryCode;
    private final String region;
    private final String city;
    private final String isp;
    private final String timezone;
    private final int utcOffsetSeconds;
    private final double latitude;
    private final double longitude;
    private final double rawLatitude;
    private final double rawLongitude;
    private final double accuracyMeters;
    private final String locale;
    private final List<String> languages;
    private final String acceptLanguage;
    private final String provider;
    private final String resolvedAt;
    private final boolean manualOverride;

    private final String asn;
    private final String org;
    private final String ipType;      // residential, mobile, hosting, proxy, unknown
    private final String riskLevel;   // low, medium, high
    private final List<String> riskFlags;
    private final String riskSummary;
    private final String rdapCountry;
    private final String rdapOrg;
    private final String edgeCountry;

    public ProxyGeoProfile(
            String ip,
            String country,
            String countryCode,
            String region,
            String city,
            String isp,
            String timezone,
            int utcOffsetSeconds,
            double latitude,
            double longitude,
            double rawLatitude,
            double rawLongitude,
            double accuracyMeters,
            String locale,
            List<String> languages,
            String acceptLanguage,
            String provider,
            String resolvedAt,
            boolean manualOverride,
            String asn,
            String org,
            String ipType,
            String riskLevel,
            List<String> riskFlags,
            String riskSummary,
            String rdapCountry,
            String rdapOrg,
            String edgeCountry
    ) {
        this.ip = nonNull(ip);
        this.country = nonNull(country);
        this.countryCode = nonNull(countryCode).trim().toUpperCase(Locale.ROOT);
        this.region = nonNull(region);
        this.city = nonNull(city);
        this.isp = nonNull(isp);
        this.timezone = (timezone == null || timezone.isBlank()) ? "UTC" : timezone.trim();
        this.utcOffsetSeconds = utcOffsetSeconds;
        this.latitude = latitude;
        this.longitude = longitude;
        this.rawLatitude = rawLatitude;
        this.rawLongitude = rawLongitude;
        this.accuracyMeters = accuracyMeters > 0 ? accuracyMeters : 35.0;
        this.locale = (locale == null || locale.isBlank()) ? "en-US" : locale.trim();
        this.languages = (languages == null || languages.isEmpty()) ? List.of(this.locale, "en") : List.copyOf(languages);
        this.acceptLanguage = (acceptLanguage == null || acceptLanguage.isBlank())
                ? this.locale + ",en;q=0.9" : acceptLanguage.trim();
        this.provider = nonNull(provider);
        this.resolvedAt = nonNull(resolvedAt);
        this.manualOverride = manualOverride;
        this.asn = nonNull(asn);
        this.org = nonNull(org);
        this.ipType = (ipType == null || ipType.isBlank()) ? "unknown" : ipType.trim().toLowerCase(Locale.ROOT);
        this.riskLevel = (riskLevel == null || riskLevel.isBlank()) ? "low" : riskLevel.trim().toLowerCase(Locale.ROOT);
        this.riskFlags = riskFlags == null ? List.of() : List.copyOf(riskFlags);
        this.riskSummary = nonNull(riskSummary);
        this.rdapCountry = nonNull(rdapCountry).trim().toUpperCase(Locale.ROOT);
        this.rdapOrg = nonNull(rdapOrg);
        this.edgeCountry = nonNull(edgeCountry).trim().toUpperCase(Locale.ROOT);
    }

    public String getIp() { return ip; }
    public String getCountry() { return country; }
    public String getCountryCode() { return countryCode; }
    public String getRegion() { return region; }
    public String getCity() { return city; }
    public String getIsp() { return isp; }
    public String getTimezone() { return timezone; }
    public int getUtcOffsetSeconds() { return utcOffsetSeconds; }
    public double getLatitude() { return latitude; }
    public double getLongitude() { return longitude; }
    public double getRawLatitude() { return rawLatitude; }
    public double getRawLongitude() { return rawLongitude; }
    public double getAccuracyMeters() { return accuracyMeters; }
    public String getLocale() { return locale; }
    public List<String> getLanguages() { return languages; }
    public String getAcceptLanguage() { return acceptLanguage; }
    public String getProvider() { return provider; }
    public String getResolvedAt() { return resolvedAt; }
    public boolean isManualOverride() { return manualOverride; }
    public String getAsn() { return asn; }
    public String getOrg() { return org; }
    public String getIpType() { return ipType; }
    public String getRiskLevel() { return riskLevel; }
    public List<String> getRiskFlags() { return riskFlags; }
    public String getRiskSummary() { return riskSummary; }
    public String getRdapCountry() { return rdapCountry; }
    public String getRdapOrg() { return rdapOrg; }
    public String getEdgeCountry() { return edgeCountry; }

    public ProxyGeoProfile withOverrides(
            String newTimezone,
            String newLocale,
            String newAcceptLanguage,
            Double newLat,
            Double newLon,
            Double newAccuracy
    ) {
        String tz = (newTimezone != null && !newTimezone.isBlank()) ? newTimezone.trim() : this.timezone;
        String loc = (newLocale != null && !newLocale.isBlank()) ? newLocale.trim() : this.locale;
        String baseLang = loc.contains("-") ? loc.substring(0, loc.indexOf('-')) : loc;
        List<String> langs = new ArrayList<>();
        langs.add(loc);
        if (!langs.contains(baseLang)) langs.add(baseLang);
        if (!"en".equalsIgnoreCase(baseLang)) langs.add("en");
        String al = (newAcceptLanguage != null && !newAcceptLanguage.isBlank())
                ? newAcceptLanguage.trim()
                : ProxyLocaleMapper.buildAcceptLanguage(langs);
        double lat = newLat != null ? newLat : this.latitude;
        double lon = newLon != null ? newLon : this.longitude;
        double acc = (newAccuracy != null && newAccuracy > 0) ? newAccuracy : this.accuracyMeters;

        int offsetSec = this.utcOffsetSeconds;
        try {
            offsetSec = ZoneId.of(tz).getRules().getOffset(Instant.now()).getTotalSeconds();
        } catch (Exception ignored) {
        }
        return new ProxyGeoProfile(
                ip, country, countryCode, region, city, isp,
                tz, offsetSec, lat, lon, rawLatitude, rawLongitude, acc,
                loc, langs, al, provider, resolvedAt, true,
                asn, org, ipType, riskLevel, riskFlags, riskSummary,
                rdapCountry, rdapOrg, edgeCountry
        );
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("ip", ip);
        map.put("country", country);
        map.put("countryCode", countryCode);
        map.put("region", region);
        map.put("city", city);
        map.put("isp", isp);
        map.put("timezone", timezone);
        map.put("utcOffsetSeconds", utcOffsetSeconds);
        map.put("latitude", latitude);
        map.put("longitude", longitude);
        map.put("rawLatitude", rawLatitude);
        map.put("rawLongitude", rawLongitude);
        map.put("accuracyMeters", accuracyMeters);
        map.put("locale", locale);
        map.put("languages", languages);
        map.put("acceptLanguage", acceptLanguage);
        map.put("provider", provider);
        map.put("resolvedAt", resolvedAt);
        map.put("manualOverride", manualOverride);
        map.put("asn", asn);
        map.put("org", org);
        map.put("ipType", ipType);
        map.put("riskLevel", riskLevel);
        map.put("riskFlags", riskFlags);
        map.put("riskSummary", riskSummary);
        map.put("rdapCountry", rdapCountry);
        map.put("rdapOrg", rdapOrg);
        map.put("edgeCountry", edgeCountry);
        return map;
    }

    public static ProxyGeoProfile fromMap(Map<String, Object> map) {
        if (map == null || map.isEmpty()) return null;
        List<String> langs = new ArrayList<>();
        if (map.get("languages") instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) langs.add(String.valueOf(item));
            }
        }
        List<String> flags = new ArrayList<>();
        if (map.get("riskFlags") instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) flags.add(String.valueOf(item));
            }
        }
        double lat = asDouble(map.get("latitude"), 0.0);
        double lon = asDouble(map.get("longitude"), 0.0);
        return new ProxyGeoProfile(
                LocalJson.getString(map, "ip", ""),
                LocalJson.getString(map, "country", ""),
                LocalJson.getString(map, "countryCode", ""),
                LocalJson.getString(map, "region", ""),
                LocalJson.getString(map, "city", ""),
                LocalJson.getString(map, "isp", ""),
                LocalJson.getString(map, "timezone", "UTC"),
                asInt(map.get("utcOffsetSeconds"), 0),
                lat,
                lon,
                asDouble(map.get("rawLatitude"), lat),
                asDouble(map.get("rawLongitude"), lon),
                asDouble(map.get("accuracyMeters"), 35.0),
                LocalJson.getString(map, "locale", "en-US"),
                langs,
                LocalJson.getString(map, "acceptLanguage", "en-US,en;q=0.9"),
                LocalJson.getString(map, "provider", ""),
                LocalJson.getString(map, "resolvedAt", ""),
                Boolean.TRUE.equals(map.get("manualOverride")),
                LocalJson.getString(map, "asn", ""),
                LocalJson.getString(map, "org", ""),
                LocalJson.getString(map, "ipType", "unknown"),
                LocalJson.getString(map, "riskLevel", "low"),
                flags,
                LocalJson.getString(map, "riskSummary", ""),
                LocalJson.getString(map, "rdapCountry", ""),
                LocalJson.getString(map, "rdapOrg", ""),
                LocalJson.getString(map, "edgeCountry", "")
        );
    }

    private static int asInt(Object val, int def) {
        if (val instanceof Number n) return n.intValue();
        if (val instanceof String s) {
            try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static double asDouble(Object val, double def) {
        if (val instanceof Number n) return n.doubleValue();
        if (val instanceof String s) {
            try { return Double.parseDouble(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }
}
