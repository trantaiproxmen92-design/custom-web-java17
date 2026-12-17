"""Proxy parsing, normalization, and ipinfo.io health checking."""
from __future__ import annotations

import time
import urllib.parse
from typing import Any

import requests

import muse_wss
from muse_wss import requests_proxies


def parse_proxy_line(raw: str) -> tuple[str, str]:
    """Parse URL, host:port, host:port:user:pass, or user:pass@host:port into (proxy_url, scheme)."""
    s = (raw or "").strip()
    if not s or s.startswith("#"):
        raise ValueError("Empty or comment line")

    if "://" in s:
        p = urllib.parse.urlparse(s)
        scheme = (p.scheme or "").lower()
        if scheme not in ("http", "https", "socks5", "socks5h", "socks4") or not p.hostname or not p.port:
            raise ValueError(f"Invalid proxy URL: {s}")
        return s, scheme

    if "@" in s:
        url = f"http://{s}"
        p = urllib.parse.urlparse(url)
        if not p.hostname or not p.port:
            raise ValueError(f"Invalid proxy format: {s}")
        return url, "http"

    parts = s.split(":")
    if len(parts) == 2:
        host, port_str = parts
        port = int(port_str)
        return f"http://{host.strip()}:{port}", "http"
    if len(parts) == 4:
        host, port_str, user, pwd = parts
        port = int(port_str)
        u = urllib.parse.quote(user.strip(), safe="")
        pw = urllib.parse.quote(pwd.strip(), safe="")
        return f"http://{u}:{pw}@{host.strip()}:{port}", "http"

    raise ValueError(f"Unsupported proxy format: {s}")


def _fetch_ip_meta(proxy_url: str, timeout: float, verify: bool) -> tuple[int, dict[str, Any]]:
    proxies = requests_proxies(proxy_url)
    r = (
        muse_wss._http_get("https://ipinfo.io/json", proxy_url=proxy_url, proxies=proxies, timeout=timeout, verify=verify)
        if verify
        else requests.get("https://ipinfo.io/json", proxies=proxies, timeout=timeout, verify=False)
    )
    if r.status_code == 200:
        d = r.json()
        return 200, {
            "ip": d.get("ip", ""),
            "country": d.get("country", ""),
            "city": d.get("city", ""),
            "org": d.get("org", ""),
        }
    if r.status_code == 429:
        r2 = (
            muse_wss._http_get("http://ip-api.com/json", proxy_url=proxy_url, proxies=proxies, timeout=timeout, verify=verify)
            if verify
            else requests.get("http://ip-api.com/json", proxies=proxies, timeout=timeout, verify=False)
        )
        if r2.status_code == 200:
            d2 = r2.json()
            if d2.get("status") == "success":
                return 200, {
                    "ip": d2.get("query", ""),
                    "country": d2.get("countryCode", "") or d2.get("country", ""),
                    "city": d2.get("city", ""),
                    "org": d2.get("org", "") or d2.get("isp", ""),
                }
        return r2.status_code, {}
    return r.status_code, {}


def _try_check_single(proxy_url: str, timeout: float) -> tuple[bool, int, dict[str, Any], str]:
    try:
        code, meta = _fetch_ip_meta(proxy_url, timeout, verify=True)
        return code == 200, code, meta, ("" if code == 200 else f"ipinfo HTTP {code}")
    except (requests.exceptions.SSLError, requests.exceptions.ProxyError) as ssl_exc:
        if proxy_url.lower().startswith("https://") and (
            isinstance(ssl_exc, requests.exceptions.SSLError)
            or "CERTIFICATE_VERIFY_FAILED" in str(ssl_exc)
            or "SSLError" in str(ssl_exc)
        ):
            try:
                import urllib3
                urllib3.disable_warnings(urllib3.exceptions.InsecureRequestWarning)
                code, meta = _fetch_ip_meta(proxy_url, timeout, verify=False)
                return code == 200, code, meta, ("" if code == 200 else f"ipinfo HTTP {code}")
            except Exception as exc2:
                return False, 0, {}, str(exc2)[:300]
        return False, 0, {}, str(ssl_exc)[:300]
    except Exception as exc:
        return False, 0, {}, str(exc)[:300]


def _should_probe_alternate_scheme(proxy_url: str, err_msg: str) -> bool:
    if not proxy_url.lower().startswith("http://"):
        return False
    low = (err_msg or "").lower()
    if "407" in low or "timed out" in low or "refused" in low or "name or service not known" in low:
        return False
    return any(tok in low for tok in (
        "badstatusline",
        "remotedisconnected",
        "protocolerror",
        "connection aborted",
        "unexpected eof",
        "wrong version number",
        "connection reset",
    ))


def _swap_proxy_scheme(proxy_url: str, new_scheme: str) -> str:
    parsed = urllib.parse.urlparse(proxy_url)
    return parsed._replace(scheme=new_scheme).geturl()


def _is_valid_muse_session_probe(status_code: int, body: str) -> bool:
    txt = (body or "").strip()
    if status_code == 200:
        return '"status"' in txt or "assigned" in txt or txt.startswith("{")
    if status_code == 401:
        return "Authentication required" in txt or txt.startswith("{")
    return False


def _check_muse_reachable(proxy_url: str, timeout: float = 10.0) -> tuple[bool, int, str]:
    t0 = time.time()
    try:
        r = muse_wss._http_get(
            "https://muse.ai/api/session",
            proxy_url=proxy_url,
            proxies=requests_proxies(proxy_url),
            timeout=timeout,
            allow_redirects=False,
            headers={"User-Agent": muse_wss.USER_AGENT, "Accept": "application/json"},
        )
        lat = int((time.time() - t0) * 1000)
        if _is_valid_muse_session_probe(r.status_code, r.text):
            return True, lat, ""
        return False, lat, f"Muse HTTP {r.status_code}"
    except Exception as exc:
        return False, int((time.time() - t0) * 1000), str(exc)[:220]


def check_proxy_ipinfo(proxy_url: str, timeout: float = 15.0) -> dict[str, Any]:
    t0 = time.time()
    effective_url = proxy_url
    detected_url = ""
    detected_scheme = ""
    ok, code, meta, err_msg = _try_check_single(proxy_url, timeout)

    if not ok and _should_probe_alternate_scheme(proxy_url, err_msg):
        probe_timeout = min(timeout, 8.0)
        for alt_scheme in ("socks5h", "https", "socks4"):
            alt_url = _swap_proxy_scheme(proxy_url, alt_scheme)
            t_alt = time.time()
            alt_ok, _, alt_meta, _ = _try_check_single(alt_url, probe_timeout)
            if alt_ok:
                ok = True
                meta = alt_meta
                effective_url = alt_url
                detected_url = alt_url
                detected_scheme = alt_scheme
                t0 = t_alt
                break
        if not ok:
            err_msg = f"Sai giao thức hoặc cổng proxy trả dữ liệu nhị phân ({err_msg[:180]}) — hãy kiểm tra xem cổng có phải socks5:// hay đúng port HTTP không."

    if not ok:
        return {
            "ok": False,
            "status": "dead",
            "latency_ms": int((time.time() - t0) * 1000),
            "error": err_msg[:300],
        }

    # Buoc 2: Verify proxy thong thang vao Muse AI (/api/session)
    muse_ok, muse_lat, muse_err = _check_muse_reachable(effective_url, timeout=min(timeout, 10.0))
    if not muse_ok:
        return {
            "ok": False,
            "status": "dead",
            "ip": meta.get("ip", ""),
            "country": meta.get("country", ""),
            "city": meta.get("city", ""),
            "org": meta.get("org", ""),
            "latency_ms": int((time.time() - t0) * 1000),
            "error": f"ipinfo OK nhưng không vào được Muse AI: {muse_err}"[:300],
        }

    res: dict[str, Any] = {
        "ok": True,
        "status": "alive",
        "ip": meta.get("ip", ""),
        "country": meta.get("country", ""),
        "city": meta.get("city", ""),
        "org": meta.get("org", ""),
        "latency_ms": muse_lat or int((time.time() - t0) * 1000),
        "error": "",
    }
    if detected_url and detected_scheme:
        res["detected_proxy_url"] = detected_url
        res["detected_scheme"] = detected_scheme
    return res
