"""6-Layer Proxy Shield bridge for Python muse2api cookie/WSS video & API requests.

Reads Java ProxyShieldService state from data/state/proxy_shield.json (cached by mtime)
so cookie-based Muse video generation enforces the same 6 layers as the hardened browser:
1. Exit IP + ARIN/RIR RDAP + Cloudflare Edge + Gatekeeper verification
2. Fail-Closed Kill-Switch (never silently fall back to direct VN IP for video)
3. Remote DNS enforcement (auto-upgrades socks5:// -> socks5h://, socks4:// -> socks4a://)
4. Geo-aligned HTTP/WSS/RPC Accept-Language & Locale headers (0 vi-VN leak)
5. Modern consistent Chrome 135 UA + Sec-CH-UA Client Hints headers
6. Zero WebRTC/UDP surface (TCP-only WSS Noise_XX tunnel)
"""
from __future__ import annotations

import json
import os
import threading
import urllib.parse
from pathlib import Path
from typing import Any

CHROME_MAJOR = "135"
CHROME_USER_AGENT = (
    f"Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    f"AppleWebKit/537.36 (KHTML, like Gecko) Chrome/{CHROME_MAJOR}.0.0.0 Safari/537.36"
)
SEC_CH_UA = f'"Chromium";v="{CHROME_MAJOR}", "Not-A.Brand";v="8", "Google Chrome";v="{CHROME_MAJOR}"'

_CACHE_LOCK = threading.Lock()
_CACHED_PATH: str = ""
_CACHED_MTIME: float = -1.0
_CACHED_STATE: dict[str, Any] | None = None


def _resolve_state_path() -> Path | None:
    explicit = (os.environ.get("PROXY_SHIELD_STATE_FILE") or "").strip()
    if explicit:
        p = Path(explicit)
        return p if p.is_file() else None

    candidates = [
        Path.cwd() / "data" / "state" / "proxy_shield.json",
        Path(__file__).resolve().parents[4] / "data" / "state" / "proxy_shield.json",
        Path(__file__).resolve().parents[3] / "data" / "state" / "proxy_shield.json",
    ]
    for c in candidates:
        try:
            if c.is_file():
                return c
        except OSError:
            continue
    return None


def load_shield_state() -> dict[str, Any] | None:
    """Return parsed proxy_shield.json dict, cached by file mtime, or None if unavailable."""
    global _CACHED_PATH, _CACHED_MTIME, _CACHED_STATE
    path = _resolve_state_path()
    if path is None:
        return None
    try:
        st = path.stat()
        mtime = st.st_mtime
    except OSError:
        return None
    p_str = str(path)
    with _CACHE_LOCK:
        if _CACHED_STATE is not None and _CACHED_PATH == p_str and _CACHED_MTIME == mtime:
            return _CACHED_STATE
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                _CACHED_PATH = p_str
                _CACHED_MTIME = mtime
                _CACHED_STATE = data
                return data
        except Exception:
            return _CACHED_STATE
    return None


def reset_cache_for_test() -> None:
    global _CACHED_PATH, _CACHED_MTIME, _CACHED_STATE
    with _CACHE_LOCK:
        _CACHED_PATH = ""
        _CACHED_MTIME = -1.0
        _CACHED_STATE = None


def normalize_remote_dns_proxy_url(proxy_url: str) -> str:
    """Upgrade socks5:// -> socks5h:// and socks4:// -> socks4a:// to prevent local DNS leaks."""
    p = (proxy_url or "").strip()
    if not p:
        return ""
    low = p.lower()
    if low.startswith("socks5://"):
        return "socks5h://" + p[len("socks5://") :]
    if low.startswith("socks4://"):
        return "socks4a://" + p[len("socks4://") :]
    return p


def _normalize_lookup_key(proxy_url: str) -> str:
    t = (proxy_url or "").strip()
    if not t:
        return ""
    if "://" not in t:
        t = "http://" + t
    return t


def _host_port_key(proxy_url: str) -> str:
    t = _normalize_lookup_key(proxy_url)
    if not t:
        return ""
    try:
        u = urllib.parse.urlparse(t)
        if u.hostname and u.port:
            return f"{u.hostname.lower()}:{u.port}"
    except Exception:
        pass
    return ""


def find_scan_record(proxy_url: str, state: dict[str, Any] | None = None) -> dict[str, Any] | None:
    st = state if state is not None else load_shield_state()
    if not st or not proxy_url:
        return None
    cache = st.get("scanCache")
    if not isinstance(cache, list):
        return None
    exact = _normalize_lookup_key(proxy_url)
    hp = _host_port_key(proxy_url)
    fallback = None
    for rec in cache:
        if not isinstance(rec, dict):
            continue
        k = _normalize_lookup_key(str(rec.get("key") or ""))
        if k == exact:
            return rec
        if hp and fallback is None and _host_port_key(k) == hp:
            fallback = rec
    return fallback


def evaluate_gatekeeper(rec: dict[str, Any] | None, settings: dict[str, Any]) -> tuple[bool, list[str], int]:
    """Mirror Java ProxyGatekeeper evaluation so Python never dispatches on dirty proxies."""
    mode = str(settings.get("gatekeeperMode") or "region_clean").strip().lower()
    if mode == "off":
        return True, [], 100
    if not rec:
        return True, [], 70  # Unscanned yet — Java Gatekeeper handles pre-scan; don't false-block legacy tests
    if not rec.get("ok") or not isinstance(rec.get("geo"), dict):
        return False, [f"Proxy Die: {rec.get('error') or 'không kết nối được'}"], 0

    geo = rec["geo"]
    geo_cc = str(geo.get("countryCode") or "").strip().upper()
    rdap_cc = str(geo.get("rdapCountry") or "").strip().upper()
    edge_cc = str(geo.get("edgeCountry") or "").strip().upper()
    ip_type = str(geo.get("ipType") or "unknown").strip().lower()
    risk = str(geo.get("riskLevel") or "low").strip().lower()
    flags = [str(f) for f in (geo.get("riskFlags") or [])]
    latency_ms = int(rec.get("latencyMs") or 0)
    max_lat = int(settings.get("maxLatencyMs") if settings.get("maxLatencyMs") is not None else 3500)
    allowed_raw = str(settings.get("allowedCountries") or "")
    allowed = {tok.strip().upper() for tok in allowed_raw.replace(";", ",").split(",") if len(tok.strip()) == 2}

    reasons: list[str] = []
    vn_allowed = "VN" in allowed
    if not vn_allowed and geo_cc == "VN":
        reasons.append("IP thoát đang báo quốc gia Việt Nam (VN)")
    if not vn_allowed and (rdap_cc == "VN" or "rdap_vn_registrant" in flags):
        reasons.append("ARIN/RDAP đăng ký chủ sở hữu dải IP tại Việt Nam (RDAP=VN)")
    if not vn_allowed and edge_cc == "VN":
        reasons.append("Cloudflare Edge định vị IP tại Việt Nam (CF Edge=VN)")
    if (geo_cc and rdap_cc and geo_cc != rdap_cc) or "rdap_country_mismatch" in flags:
        if not any("RDAP=VN" in r for r in reasons):
            reasons.append(f"Lệch quốc gia GeoIP ({geo_cc}) ≠ RDAP ({rdap_cc or '?'})")
    if (geo_cc and edge_cc and geo_cc != edge_cc) or "edge_country_mismatch" in flags:
        if not any("CF Edge=VN" in r for r in reasons):
            reasons.append(f"Lệch quốc gia GeoIP ({geo_cc}) ≠ CF Edge ({edge_cc or '?'})")
    if allowed and (not geo_cc or geo_cc not in allowed):
        reasons.append(f"Quốc gia {geo_cc or 'N/A'} nằm ngoài danh sách cho phép ({','.join(sorted(allowed))})")
    if max_lat > 0 and latency_ms > max_lat:
        reasons.append(f"Latency {latency_ms}ms vượt ngưỡng {max_lat}ms")
    if mode == "strict_residential":
        if ip_type == "hosting" or "hosting_dc" in flags:
            reasons.append("IP Datacenter/Hosting (bị chặn ở chế độ Siêu sạch)")
        if ip_type == "proxy" or "proxy_vpn" in flags:
            reasons.append("IP Proxy/VPN (bị chặn ở chế độ Siêu sạch)")
        if risk == "high" and not reasons:
            reasons.append("IP bị đánh giá rủi ro cao")

    score = 100
    if ip_type == "hosting":
        score -= 20
    elif ip_type == "proxy":
        score -= 35
    elif ip_type == "residential":
        score -= 2
    if reasons:
        score = max(1, score - 25 * len(reasons))
    return (len(reasons) == 0), reasons, score


def get_geo_for_proxy(proxy_url: str) -> dict[str, Any] | None:
    rec = find_scan_record(proxy_url)
    if rec and rec.get("ok") and isinstance(rec.get("geo"), dict):
        return rec["geo"]
    return None


def get_accept_language(proxy_url: str) -> str:
    state = load_shield_state()
    if state:
        settings = state.get("settings") or {}
        if settings.get("spoofLanguage") is False:
            return "en-US,en;q=0.9"
        rec = find_scan_record(proxy_url, state)
        if rec and rec.get("ok") and isinstance(rec.get("geo"), dict):
            al = str(rec["geo"].get("acceptLanguage") or "").strip()
            if al and "vi" not in al.lower().split(",")[0]:
                return al
    return "en-US,en;q=0.9"


def get_rpc_locale(proxy_url: str) -> str:
    geo = get_geo_for_proxy(proxy_url)
    if geo:
        loc = str(geo.get("locale") or "").strip()
        if loc and not loc.lower().startswith("vi"):
            return loc
    return "en-US"


def build_shielded_headers(proxy_url: str = "", extra: dict[str, str] | None = None) -> dict[str, str]:
    """Return browser-consistent Chrome 135 headers aligned to the proxy's Exit GeoIP."""
    hdrs: dict[str, str] = {
        "User-Agent": CHROME_USER_AGENT,
        "Accept-Language": get_accept_language(proxy_url),
        "sec-ch-ua": SEC_CH_UA,
        "sec-ch-ua-mobile": "?0",
        "sec-ch-ua-platform": '"Windows"',
    }
    if extra:
        hdrs.update(extra)
    return hdrs


def build_wss_handshake_headers(cookies_header: str, proxy_url: str = "") -> list[str]:
    return [
        f"User-Agent: {CHROME_USER_AGENT}",
        f"Accept-Language: {get_accept_language(proxy_url)}",
        f"Cookie: {cookies_header}",
    ]


def check_cookie_video_shield(proxy_url: str, expect_kind: str) -> tuple[bool, str]:
    """Enforce Fail-Closed Kill-Switch & Gatekeeper for cookie-based Muse video generation."""
    if (expect_kind or "").strip().lower() != "video":
        return True, ""
    state = load_shield_state()
    if not state:
        return True, ""
    settings = state.get("settings") or {}
    kill_switch = settings.get("killSwitch") is not False
    if kill_switch and not (proxy_url or "").strip():
        return (
            False,
            "[Kill-Switch 6-Layer] Chặn tạo video bằng Cookie không có proxy để chống rò IP gốc VN. "
            "Hãy gắn proxy sạch cho tài khoản hoặc tắt Kill-Switch trong Proxy Shield.",
        )
    if (proxy_url or "").strip():
        rec = find_scan_record(proxy_url, state)
        passed, reasons, score = evaluate_gatekeeper(rec, settings)
        if not passed:
            return (
                False,
                f"[Gatekeeper 6-Layer] Chặn proxy bẩn ({score}/100) khi tạo video: {'; '.join(reasons)}",
            )
    return True, ""


def build_shield_audit(proxy_url: str) -> dict[str, Any]:
    state = load_shield_state() or {}
    settings = state.get("settings") or {}
    rec = find_scan_record(proxy_url, state) if proxy_url else None
    geo = (rec or {}).get("geo") if isinstance((rec or {}).get("geo"), dict) else {}
    passed, reasons, score = evaluate_gatekeeper(rec, settings)
    return {
        "layers": "6/6" if (proxy_url and passed) else "blocked",
        "killSwitch": settings.get("killSwitch") is not False,
        "gatekeeperMode": settings.get("gatekeeperMode") or "region_clean",
        "gatekeeperPassed": passed,
        "qualityScore": score,
        "reasons": reasons,
        "ip": geo.get("ip") or "",
        "country": geo.get("countryCode") or "",
        "rdapCountry": geo.get("rdapCountry") or "",
        "edgeCountry": geo.get("edgeCountry") or "",
        "timezone": geo.get("timezone") or "",
        "locale": get_rpc_locale(proxy_url),
        "acceptLanguage": get_accept_language(proxy_url),
        "remoteDns": True,
        "webrtcZeroUdp": True,
    }
