"""Proxy parsing, normalization, and ipinfo.io health checking."""
from __future__ import annotations

import time
import urllib.parse
from typing import Any

import requests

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
    r = requests.get("https://ipinfo.io/json", proxies=proxies, timeout=timeout, verify=verify)
    if r.status_code == 200:
        d = r.json()
        return 200, {
            "ip": d.get("ip", ""),
            "country": d.get("country", ""),
            "city": d.get("city", ""),
            "org": d.get("org", ""),
        }
    if r.status_code == 429:
        r2 = requests.get("http://ip-api.com/json", proxies=proxies, timeout=timeout, verify=verify)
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


def check_proxy_ipinfo(proxy_url: str, timeout: float = 15.0) -> dict[str, Any]:
    t0 = time.time()
    try:
        try:
            code, meta = _fetch_ip_meta(proxy_url, timeout, verify=True)
        except (requests.exceptions.SSLError, requests.exceptions.ProxyError) as ssl_exc:
            if not proxy_url.lower().startswith("https://") or (
                not isinstance(ssl_exc, requests.exceptions.SSLError)
                and "CERTIFICATE_VERIFY_FAILED" not in str(ssl_exc)
                and "SSLError" not in str(ssl_exc)
            ):
                raise
            import urllib3
            urllib3.disable_warnings(urllib3.exceptions.InsecureRequestWarning)
            code, meta = _fetch_ip_meta(proxy_url, timeout, verify=False)
        latency_ms = int((time.time() - t0) * 1000)
        if code != 200:
            return {"ok": False, "status": "dead", "latency_ms": latency_ms, "error": f"ipinfo HTTP {code}"}
        return {
            "ok": True,
            "status": "alive",
            "ip": meta.get("ip", ""),
            "country": meta.get("country", ""),
            "city": meta.get("city", ""),
            "org": meta.get("org", ""),
            "latency_ms": latency_ms,
            "error": "",
        }
    except Exception as exc:
        return {
            "ok": False,
            "status": "dead",
            "latency_ms": int((time.time() - t0) * 1000),
            "error": str(exc)[:300],
        }
