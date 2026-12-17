"""Pure-Python muse.ai WSS + Noise_XX_25519_AESGCM_SHA256 + Protobuf RPC client."""
from __future__ import annotations

import base64
import concurrent.futures
import hashlib
import hmac
import http.client
import json
import logging
import os
import queue
import re
import socket
import ssl
import struct
import threading
import time
import urllib.parse
import uuid
from typing import Any, Iterator

import requests
import websocket
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

logger = logging.getLogger(__name__)

try:
    from services import proxy_shield_bridge as _shield
except ImportError:
    import proxy_shield_bridge as _shield  # type: ignore[no-redef]

USER_AGENT = _shield.CHROME_USER_AGENT
MAX_NOISE_CHUNK = 65489


def _install_http_interim_1xx_fix() -> None:
    """RFC 8297: skip 103 Early Hints / 102 Processing interim responses in Python http.client."""
    orig_begin = http.client.HTTPResponse.begin
    if getattr(orig_begin, "_muse_1xx_patched", False):
        return

    def _begin_skip_interim(self: http.client.HTTPResponse) -> None:
        for _ in range(10):
            orig_begin(self)
            status = getattr(self, "status", 0)
            if 100 <= status < 200 and status != http.client.SWITCHING_PROTOCOLS:
                self.headers = None
                self.msg = None
                continue
            return

    _begin_skip_interim._muse_1xx_patched = True  # type: ignore[attr-defined]
    http.client.HTTPResponse.begin = _begin_skip_interim  # type: ignore[method-assign]


_install_http_interim_1xx_fix()


class MuseAuthError(RuntimeError):
    """Raised when session cookies or auth tokens are invalid/expired."""


class MuseWSSError(RuntimeError):
    """Raised on WebSocket, Noise, or RPC transport failure."""


def format_exc_message(exc: BaseException) -> str:
    """Return a non-empty diagnostic description for exceptions with blank str(exc)."""
    msg = str(exc).strip()
    return msg if msg else type(exc).__name__


def mask_proxy_url(proxy_url: str) -> str:
    """Redact credentials while keeping scheme, host, and port readable."""
    p = (proxy_url or "").strip()
    if not p:
        return ""
    try:
        parsed = urllib.parse.urlparse(p)
        host = parsed.hostname or ""
        port = parsed.port
        scheme = parsed.scheme or "http"
        hp = f"{host}:{port}" if port else host
        if parsed.username is not None:
            return f"{scheme}://***:***@{hp}"
        return f"{scheme}://{hp}" if hp else p
    except Exception:
        return p


def _create_target_ssl_context() -> ssl.SSLContext:
    """Prefer OS trust store when available so Windows CAs validate without disabling TLS."""
    try:
        import truststore

        return truststore.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    except Exception:
        return ssl.create_default_context()


# --- Minimal Protobuf Helpers ---
def pb_varint(n: int) -> bytes:
    if n < 0:
        n &= (1 << 64) - 1
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            break
    return bytes(out)


def pb_bytes(field_no: int, data: bytes) -> bytes:
    return pb_varint((field_no << 3) | 2) + pb_varint(len(data)) + data


def pb_str(field_no: int, s: str) -> bytes:
    return pb_bytes(field_no, s.encode("utf-8"))


def pb_int(field_no: int, val: int) -> bytes:
    return pb_varint((field_no << 3) | 0) + pb_varint(val)


def pb_decode_fields(buf: bytes) -> dict[int, list[Any]]:
    pos = 0
    fields: dict[int, list[Any]] = {}
    while pos < len(buf):
        tag = 0
        shift = 0
        while True:
            b = buf[pos]
            pos += 1
            tag |= (b & 0x7F) << shift
            if not (b & 0x80):
                break
            shift += 7
        fno = tag >> 3
        wtype = tag & 7
        if wtype == 0:
            val = 0
            shift = 0
            while True:
                b = buf[pos]
                pos += 1
                val |= (b & 0x7F) << shift
                if not (b & 0x80):
                    break
                shift += 7
            fields.setdefault(fno, []).append(val)
        elif wtype == 2:
            ln = 0
            shift = 0
            while True:
                b = buf[pos]
                pos += 1
                ln |= (b & 0x7F) << shift
                if not (b & 0x80):
                    break
                shift += 7
            val = buf[pos : pos + ln]
            pos += ln
            fields.setdefault(fno, []).append(val)
        elif wtype == 5:
            fields.setdefault(fno, []).append(buf[pos : pos + 4])
            pos += 4
        elif wtype == 1:
            fields.setdefault(fno, []).append(buf[pos : pos + 8])
            pos += 8
        else:
            raise MuseWSSError(f"Unsupported protobuf wire type: {wtype}")
    return fields


# --- Noise_XX_25519_AESGCM_SHA256 ---
def _hmac_sha256(key: bytes, data: bytes) -> bytes:
    return hmac.new(key, data, hashlib.sha256).digest()


def _hkdf2(chaining_key: bytes, ikm: bytes) -> tuple[bytes, bytes]:
    temp_key = _hmac_sha256(chaining_key, ikm)
    out1 = _hmac_sha256(temp_key, b"\x01")
    out2 = _hmac_sha256(temp_key, out1 + b"\x02")
    return out1, out2


class CipherState:
    def __init__(self, key: bytes | None = None):
        self.aes = AESGCM(key) if key is not None else None
        self.nonce = 0
        self._lock = threading.Lock()

    def encrypt_with_ad(self, ad: bytes, pt: bytes) -> bytes:
        if self.aes is None:
            return pt
        with self._lock:
            iv = b"\x00\x00\x00\x00" + struct.pack(">Q", self.nonce)
            self.nonce += 1
            return self.aes.encrypt(iv, pt, ad)

    def decrypt_with_ad(self, ad: bytes, ct: bytes) -> bytes:
        if self.aes is None:
            return ct
        with self._lock:
            iv = b"\x00\x00\x00\x00" + struct.pack(">Q", self.nonce)
            self.nonce += 1
            return self.aes.decrypt(iv, ct, ad)


class NoiseXX:
    def __init__(self):
        proto = b"Noise_XX_25519_AESGCM_SHA256"
        self.h = proto.ljust(32, b"\x00")
        self.ck = self.h
        self.cs = CipherState(None)
        self.h = hashlib.sha256(self.h).digest()
        self.e_priv: X25519PrivateKey | None = None
        self.s_priv: X25519PrivateKey | None = None
        self.re_pub: bytes | None = None
        self.rs_pub: bytes | None = None

    def mix_hash(self, data: bytes) -> None:
        self.h = hashlib.sha256(self.h + data).digest()

    def mix_key(self, ikm: bytes) -> None:
        self.ck, k = _hkdf2(self.ck, ikm)
        self.cs = CipherState(k)

    def encrypt_and_hash(self, pt: bytes) -> bytes:
        ct = self.cs.encrypt_with_ad(self.h, pt)
        self.mix_hash(ct)
        return ct

    def decrypt_and_hash(self, ct: bytes) -> bytes:
        pt = self.cs.decrypt_with_ad(self.h, ct)
        self.mix_hash(ct)
        return pt

    def write_message_1(self, payload: bytes = b"") -> bytes:
        self.e_priv = X25519PrivateKey.generate()
        e_pub = self.e_priv.public_key().public_bytes(Encoding.Raw, PublicFormat.Raw)
        self.mix_hash(e_pub)
        return e_pub + self.encrypt_and_hash(payload)

    def read_message_2(self, msg: bytes) -> bytes:
        if len(msg) < 96:
            raise MuseWSSError(f"Noise message 2 too short ({len(msg)} < 96)")
        self.re_pub = msg[:32]
        self.mix_hash(self.re_pub)
        dh1 = self.e_priv.exchange(X25519PublicKey.from_public_bytes(self.re_pub))
        self.mix_key(dh1)
        self.rs_pub = self.decrypt_and_hash(msg[32:80])
        dh2 = self.e_priv.exchange(X25519PublicKey.from_public_bytes(self.rs_pub))
        self.mix_key(dh2)
        return self.decrypt_and_hash(msg[80:])

    def write_message_3(self, payload: bytes = b"") -> bytes:
        self.s_priv = X25519PrivateKey.generate()
        s_pub = self.s_priv.public_key().public_bytes(Encoding.Raw, PublicFormat.Raw)
        enc_s = self.encrypt_and_hash(s_pub)
        dh3 = self.s_priv.exchange(X25519PublicKey.from_public_bytes(self.re_pub))
        self.mix_key(dh3)
        return enc_s + self.encrypt_and_hash(payload)

    def split(self) -> tuple[CipherState, CipherState]:
        k1, k2 = _hkdf2(self.ck, b"")
        return CipherState(k1), CipherState(k2)


# --- Proxy & Cookie Helpers ---
def cookies_to_header(cookies: dict[str, str]) -> str:
    return "; ".join(f"{k}={v}" for k, v in cookies.items())


def requests_proxies(proxy_url: str) -> dict[str, str] | None:
    p = _shield.normalize_remote_dns_proxy_url(proxy_url)
    if not p:
        return None
    return {"http": p, "https": p}


def _is_https_proxy(proxy_url: str) -> bool:
    return (proxy_url or "").strip().lower().startswith("https://")


class _LenientHttpsProxyAdapter(requests.adapters.HTTPAdapter):
    """Disable TLS cert/hostname check on the HTTPS proxy hop while keeping target TLS verified."""

    def __init__(self, *args: Any, use_system_truststore: bool = False, **kwargs: Any) -> None:
        self._use_system_truststore = use_system_truststore
        super().__init__(*args, **kwargs)

    def init_poolmanager(self, *args: Any, **kwargs: Any) -> Any:
        if self._use_system_truststore and "ssl_context" not in kwargs:
            kwargs["ssl_context"] = _create_target_ssl_context()
        return super().init_poolmanager(*args, **kwargs)

    def proxy_manager_for(self, proxy: str, **proxy_kwargs: Any) -> Any:
        if self._use_system_truststore and "ssl_context" not in proxy_kwargs:
            proxy_kwargs["ssl_context"] = _create_target_ssl_context()
        if proxy and proxy.lower().startswith("https://") and "proxy_ssl_context" not in proxy_kwargs:
            ctx = ssl.create_default_context()
            ctx.check_hostname = False
            ctx.verify_mode = ssl.CERT_NONE
            proxy_kwargs["proxy_ssl_context"] = ctx
            proxy_kwargs.setdefault("proxy_assert_hostname", False)
        return super().proxy_manager_for(proxy, **proxy_kwargs)


def _request_with_truststore_fallback(method: str, url: str, *, proxy_url: str = "", **kwargs: Any) -> requests.Response:
    if _is_https_proxy(proxy_url):
        sess = requests.Session()
        try:
            adapter = _LenientHttpsProxyAdapter()
            sess.mount("https://", adapter)
            sess.mount("http://", adapter)
            try:
                return sess.get(url, **kwargs) if method == "GET" else sess.post(url, **kwargs)
            except requests.exceptions.SSLError:
                sess_ts = requests.Session()
                try:
                    ts_adapter = _LenientHttpsProxyAdapter(use_system_truststore=True)
                    sess_ts.mount("https://", ts_adapter)
                    sess_ts.mount("http://", ts_adapter)
                    return sess_ts.get(url, **kwargs) if method == "GET" else sess_ts.post(url, **kwargs)
                finally:
                    sess_ts.close()
        finally:
            sess.close()
    try:
        return requests.get(url, **kwargs) if method == "GET" else requests.post(url, **kwargs)
    except requests.exceptions.SSLError:
        sess = requests.Session()
        try:
            adapter = _LenientHttpsProxyAdapter(use_system_truststore=True)
            sess.mount("https://", adapter)
            sess.mount("http://", adapter)
            return sess.get(url, **kwargs) if method == "GET" else sess.post(url, **kwargs)
        finally:
            sess.close()


def _http_get(url: str, *, proxy_url: str = "", **kwargs: Any) -> requests.Response:
    return _request_with_truststore_fallback("GET", url, proxy_url=proxy_url, **kwargs)


def _http_post(url: str, *, proxy_url: str = "", **kwargs: Any) -> requests.Response:
    return _request_with_truststore_fallback("POST", url, proxy_url=proxy_url, **kwargs)


def _open_https_proxy_wss_socket(
    proxy_url: str,
    target_host: str,
    target_port: int,
    *,
    timeout: float = 25.0,
) -> ssl.SSLSocket:
    """Open a TLS-over-HTTPS-proxy CONNECT tunnel socket for websocket-client."""
    parsed = urllib.parse.urlparse(proxy_url.strip())
    proxy_host = parsed.hostname
    proxy_port = parsed.port or 443
    if not proxy_host:
        raise MuseWSSError(f"Invalid HTTPS proxy URL: {proxy_url}")

    raw_sock = socket.create_connection((proxy_host, proxy_port), timeout=timeout)
    proxy_sock: ssl.SSLSocket | None = None
    try:
        proxy_ctx = ssl.create_default_context()
        proxy_ctx.check_hostname = False
        proxy_ctx.verify_mode = ssl.CERT_NONE
        proxy_sock = proxy_ctx.wrap_socket(raw_sock, server_hostname=proxy_host)

        req_lines = [
            f"CONNECT {target_host}:{target_port} HTTP/1.1",
            f"Host: {target_host}:{target_port}",
            "Proxy-Connection: keep-alive",
        ]
        if parsed.username is not None:
            user = urllib.parse.unquote(parsed.username)
            pwd = urllib.parse.unquote(parsed.password or "")
            tok = base64.b64encode(f"{user}:{pwd}".encode("utf-8")).decode("ascii")
            req_lines.append(f"Proxy-Authorization: Basic {tok}")
        proxy_sock.sendall(("\r\n".join(req_lines) + "\r\n\r\n").encode("ascii"))

        buf = bytearray()
        while b"\r\n\r\n" not in buf:
            chunk = proxy_sock.recv(4096)
            if not chunk:
                raise MuseWSSError("HTTPS proxy closed socket during WSS CONNECT")
            buf.extend(chunk)
            if len(buf) > 32768:
                raise MuseWSSError("HTTPS proxy CONNECT response too large")
        status_line = bytes(buf).split(b"\r\n", 1)[0].decode("latin-1", errors="replace")
        if " 200 " not in status_line:
            raise MuseWSSError(f"HTTPS proxy CONNECT failed: {status_line.strip()}")

        target_ctx = _create_target_ssl_context()
        return target_ctx.wrap_socket(proxy_sock, server_hostname=target_host)
    except Exception:
        try:
            if proxy_sock is not None:
                proxy_sock.close()
            else:
                raw_sock.close()
        except Exception:
            pass
        raise


def websocket_proxy_kwargs(proxy_url: str, *, timeout: float = 25.0) -> dict[str, Any]:
    p = _shield.normalize_remote_dns_proxy_url(proxy_url)
    if not p:
        return {}
    parsed = urllib.parse.urlparse(p)
    scheme = (parsed.scheme or "http").lower()
    if scheme in ("socks5h", "socks5"):
        ptype = "socks5h"
    elif scheme in ("socks4a", "socks4"):
        ptype = "socks4a"
    else:
        ptype = "http"
    kw: dict[str, Any] = {
        "proxy_type": ptype,
        "http_proxy_host": parsed.hostname,
        "http_proxy_port": parsed.port or (1080 if "socks" in ptype else 8080),
        "http_proxy_timeout": max(15.0, min(float(timeout), 45.0)),
    }
    if parsed.username is not None:
        kw["http_proxy_auth"] = (
            urllib.parse.unquote(parsed.username),
            urllib.parse.unquote(parsed.password or ""),
        )
    return kw


def wake_vm_http(
    cookies: dict[str, str],
    vm_id: str,
    proxy_url: str = "",
    retry_count: int = 0,
    timeout: float = 15.0,
) -> dict[str, Any]:
    """Wake sleeping muse.ai VM with required same-origin headers."""
    headers = _shield.build_shielded_headers(
        proxy_url,
        {
            "Cookie": cookies_to_header(cookies),
            "Accept": "*/*",
            "Content-Type": "application/json",
            "Origin": "https://muse.ai",
            "Referer": "https://muse.ai/thread/new",
            "sec-fetch-site": "same-origin",
            "sec-fetch-mode": "cors",
            "sec-fetch-dest": "empty",
        },
    )
    proxies = requests_proxies(proxy_url)
    r = _http_post(
        "https://muse.ai/api/hatch/vm/wake",
        proxy_url=proxy_url,
        headers=headers,
        json={"vm_id": vm_id, "retry_count": retry_count},
        proxies=proxies,
        timeout=timeout,
    )
    if r.status_code == 401:
        raise MuseAuthError("Session expired (/api/hatch/vm/wake HTTP 401)")
    if not r.ok:
        raise MuseWSSError(f"/api/hatch/vm/wake HTTP {r.status_code}: {r.text[:150]}")
    try:
        return r.json()
    except Exception:
        return {"status": r.text}


_EPHEMERAL_AUTH_COOKIES: frozenset[str] = frozenset(
    {
        "hatch_native_auth_csrf",
        "hatch_native_auth_state",
        "hatch_native_auth_temp",
        "hatch_native_auth_save_login",
        "hatch_native_auth_provider_sso",
        "hatch_native_auth_provider_completion",
        "hatch_native_auth_provider_disclosure",
        "oauth_csrf_token",
        "oauth_pkce_verifier",
        "hatch_post_login_intent",
        "hatch_post_login_oauth_url",
        "hatch_checkpoint_oidc_return",
    }
)


def extract_set_cookie_headers(resp: requests.Response) -> list[str]:
    """Extract all Set-Cookie header lines in order from a requests.Response."""
    raw_headers = getattr(getattr(resp, "raw", None), "headers", None)
    if raw_headers is not None and hasattr(raw_headers, "getlist"):
        return list(raw_headers.getlist("Set-Cookie"))
    hdrs = getattr(resp, "headers", None) or {}
    val = hdrs.get("Set-Cookie")
    if isinstance(val, list):
        return [str(x) for x in val if x]
    if isinstance(val, str) and val:
        return [val]
    return []


def apply_set_cookies(
    cookies: dict[str, str],
    resp: requests.Response,
    *,
    skip_ephemeral: bool = True,
) -> tuple[dict[str, str], bool]:
    """Apply ordered Set-Cookie headers onto a flat cookie dict.

    Returns (updated_cookies, changed). Processes headers sequentially so a
    delete (Max-Age=0) followed by a fresh Set-Cookie for the same name keeps
    the new value.
    """
    updated = dict(cookies)
    for sc in extract_set_cookie_headers(resp):
        parts = [p.strip() for p in sc.split(";")]
        nv = parts[0] if parts else ""
        if "=" not in nv:
            continue
        name, value = nv.split("=", 1)
        name = name.strip()
        if not name:
            continue

        is_delete = value == ""
        for attr in parts[1:]:
            low = attr.lower()
            if low.startswith("max-age="):
                try:
                    if int(low.split("=", 1)[1].strip()) <= 0:
                        is_delete = True
                except ValueError:
                    pass

        if skip_ephemeral and name in _EPHEMERAL_AUTH_COOKIES:
            updated.pop(name, None)
            continue
        if is_delete:
            updated.pop(name, None)
        else:
            updated[name] = value

    return updated, updated != cookies


def _masked_contact_matches(masked: str, label: str) -> bool:
    """Check if a masked contact (e.g. 'd***7@h***.online') matches account label."""
    m = (masked or "").strip().lower()
    lbl = (label or "").strip().lower()
    if not m or not lbl:
        return False
    segments = [re.escape(seg) for seg in re.split(r"\*+", m)]
    pattern = "^" + ".*".join(segments) + "$"
    return re.match(pattern, lbl) is not None


def _pick_one_tap_account(saved_accounts: list[dict[str, Any]], account_label: str = "") -> dict[str, Any]:
    """Select an eligible One-Tap saved account, preferring a masked_contact match with label."""
    eligible = [
        item
        for item in saved_accounts
        if isinstance(item, dict) and item.get("saved_account_id") and item.get("one_tap_available") is not False
    ]
    if not eligible:
        raise MuseAuthError("One-Tap re-login unavailable (no eligible saved accounts)")
    if len(eligible) > 1 and (account_label or "").strip():
        for item in eligible:
            if _masked_contact_matches(item.get("masked_contact") or "", account_label) or _masked_contact_matches(
                item.get("display_label") or "", account_label
            ):
                return item
    return eligible[0]


def _read_json_safe(resp: requests.Response) -> dict[str, Any]:
    try:
        data = resp.json()
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def one_tap_relogin_http(
    cookies: dict[str, str],
    *,
    account_label: str = "",
    proxy_url: str = "",
    timeout: float = 25.0,
) -> dict[str, str]:
    """Re-authenticate an expired muse.ai session via One-Tap using __Host-hatch_one_tap."""
    if not (cookies.get("__Host-hatch_one_tap") or "").strip():
        raise MuseAuthError("One-Tap re-login unavailable (missing __Host-hatch_one_tap)")

    session = requests.Session()
    if _is_https_proxy(proxy_url):
        adapter = _LenientHttpsProxyAdapter()
        session.mount("https://", adapter)
        session.mount("http://", adapter)
    proxies = requests_proxies(proxy_url)
    if proxies:
        session.proxies = proxies
    for k, v in cookies.items():
        session.cookies.set(k, v, domain="muse.ai", path="/")

    merged = dict(cookies)
    base_headers = _shield.build_shielded_headers(
        proxy_url,
        {
            "Origin": "https://muse.ai",
            "Referer": "https://muse.ai/",
            "Content-Type": "application/json",
            "Accept": "*/*",
            "sec-fetch-site": "same-origin",
            "sec-fetch-mode": "cors",
            "sec-fetch-dest": "empty",
        },
    )

    # Step 1: restart native auth flow
    r1 = session.post(
        "https://muse.ai/api/auth/native/restart",
        headers=base_headers,
        data="{}",
        timeout=timeout,
        allow_redirects=False,
    )
    if not r1.ok:
        raise MuseAuthError(f"One-Tap restart failed (HTTP {r1.status_code})")
    merged, _ = apply_set_cookies(merged, r1, skip_ephemeral=True)
    j1 = _read_json_safe(r1)
    csrf_token = j1.get("csrf_token")
    if not isinstance(csrf_token, str) or not csrf_token:
        raise MuseAuthError("One-Tap restart did not return csrf_token")

    csrf_headers = {**base_headers, "X-Hatch-CSRF-Token": csrf_token}

    # Step 2: start flow when flow_state == "new"
    if j1.get("flow_state") == "new":
        r2 = session.post(
            "https://muse.ai/api/auth/native/start",
            headers=csrf_headers,
            data="{}",
            timeout=timeout,
            allow_redirects=False,
        )
        if not r2.ok:
            raise MuseAuthError(f"One-Tap start failed (HTTP {r2.status_code})")
        merged, _ = apply_set_cookies(merged, r2, skip_ephemeral=True)
        j2 = _read_json_safe(r2)
    else:
        j2 = {}

    # Step 3: get saved accounts
    saved_accounts = j1.get("saved_accounts")
    if not isinstance(saved_accounts, list) or not saved_accounts:
        saved_accounts = j2.get("saved_accounts")
    if not isinstance(saved_accounts, list) or not saved_accounts:
        r3 = session.post(
            "https://muse.ai/api/auth/native/saved-accounts",
            headers=csrf_headers,
            data="{}",
            timeout=timeout,
            allow_redirects=False,
        )
        if not r3.ok:
            raise MuseAuthError(f"One-Tap saved-accounts failed (HTTP {r3.status_code})")
        merged, _ = apply_set_cookies(merged, r3, skip_ephemeral=True)
        j3 = _read_json_safe(r3)
        saved_accounts = j3.get("saved_accounts") or []

    target = _pick_one_tap_account(saved_accounts if isinstance(saved_accounts, list) else [], account_label=account_label)

    # Step 4: perform one-tap-login
    r4 = session.post(
        "https://muse.ai/api/auth/native/one-tap-login",
        headers=csrf_headers,
        json={
            "saved_account_id": target["saved_account_id"],
            "return_to": "/",
            "security_key_related_origins": False,
        },
        timeout=timeout,
        allow_redirects=False,
    )
    j4 = _read_json_safe(r4)
    if r4.status_code == 403:
        if j4.get("type") == "checkpointRequired":
            raise MuseAuthError("One-Tap login requires checkpoint verification")
        detail = j4.get("detail") or j4.get("type") or "forbidden"
        raise MuseAuthError(f"One-Tap login HTTP 403 ({detail})")
    if r4.status_code not in (200, 301, 302, 303, 307, 308):
        detail = j4.get("detail") or j4.get("type") or r4.text[:150]
        raise MuseAuthError(f"One-Tap login HTTP {r4.status_code}: {detail}")

    if r4.status_code == 200 and j4:
        if j4.get("one_tap") == "unavailable":
            raise MuseAuthError(f"One-Tap unavailable ({j4.get('reason') or 'unknown'})")
        if j4.get("reactivation_required") is True:
            raise MuseAuthError("One-Tap login requires account reactivation")
        if j4.get("registration_state") == "two_factor_required":
            raise MuseAuthError("One-Tap login requires two-factor authentication")

    merged, _ = apply_set_cookies(merged, r4, skip_ephemeral=True)

    if r4.status_code in (301, 302, 303, 307, 308):
        loc = (r4.headers.get("Location") or "").strip()
        if loc.startswith("/") or loc.startswith("https://muse.ai/"):
            next_url = loc if loc.startswith("http") else f"https://muse.ai{loc}"
            r_red = session.get(
                next_url,
                headers=_shield.build_shielded_headers(proxy_url),
                timeout=timeout,
                allow_redirects=False,
            )
            merged, _ = apply_set_cookies(merged, r_red, skip_ephemeral=True)

    if not (merged.get("hatch_sess") or "").strip():
        raise MuseAuthError("One-Tap login did not issue hatch_sess")

    for k in _EPHEMERAL_AUTH_COOKIES:
        merged.pop(k, None)
    return merged


def check_auth_session_http(
    cookies: dict[str, str],
    proxy_url: str = "",
    timeout: float = 20.0,
) -> tuple[dict[str, Any], dict[str, str], bool]:
    """Proactively validate & slide-renew hatch_sess/hatch_gw via POST /api/auth/check."""
    headers = _shield.build_shielded_headers(
        proxy_url,
        {
            "Cookie": cookies_to_header(cookies),
            "Origin": "https://muse.ai",
            "Referer": "https://muse.ai/",
            "Content-Type": "application/json",
            "Accept": "application/json",
            "sec-fetch-site": "same-origin",
            "sec-fetch-mode": "cors",
            "sec-fetch-dest": "empty",
        },
    )
    r = _http_post(
        "https://muse.ai/api/auth/check",
        proxy_url=proxy_url,
        headers=headers,
        data="{}",
        proxies=requests_proxies(proxy_url),
        timeout=timeout,
        allow_redirects=False,
    )
    if r.status_code == 401:
        raise MuseAuthError("Session expired (/api/auth/check HTTP 401)")
    if r.status_code == 403:
        j = _read_json_safe(r)
        if j.get("type") == "checkpointRequired":
            raise MuseAuthError("Checkpoint required (/api/auth/check HTTP 403)")
        raise MuseAuthError("/api/auth/check HTTP 403")
    if r.status_code != 200:
        raise MuseWSSError(f"/api/auth/check HTTP {r.status_code}")

    data = _read_json_safe(r)
    if data.get("ok") is not True:
        raise MuseAuthError(f"/api/auth/check failed (outcome={data.get('outcome')!r})")

    merged, changed = apply_set_cookies(cookies, r, skip_ephemeral=True)
    return data, merged, changed


def renew_session_http(
    cookies: dict[str, str],
    proxy_url: str = "",
    timeout: float = 20.0,
    *,
    out_cookies: dict[str, str] | None = None,
) -> dict[str, Any]:
    """Call muse.ai/api/session and wake VM if sleeping."""
    headers = _shield.build_shielded_headers(
        proxy_url,
        {
            "Cookie": cookies_to_header(cookies),
            "Accept": "application/json",
        },
    )
    proxies = requests_proxies(proxy_url)
    r = _http_get("https://muse.ai/api/session", proxy_url=proxy_url, headers=headers, proxies=proxies, timeout=timeout)
    if r.status_code == 401:
        raise MuseAuthError("Session expired (/api/session HTTP 401)")
    if r.status_code != 200:
        raise MuseWSSError(f"/api/session HTTP {r.status_code}")
    data = r.json()
    if data.get("status") != "assigned":
        raise MuseAuthError(f"/api/session status={data.get('status')!r}")

    merged, changed = apply_set_cookies(cookies, r, skip_ephemeral=True)
    if out_cookies is not None and changed:
        out_cookies.clear()
        out_cookies.update(merged)

    vm_state = data.get("vm_state", "")
    vm_id = data.get("vm_id") or ""
    if vm_id and vm_state and vm_state.upper() != "RUNNING":
        try:
            wake_vm_http(merged, vm_id, proxy_url=proxy_url, retry_count=0, timeout=timeout)
        except Exception:
            pass
    return data


_QUOTA_NEXT_ACTION_ID = "406cd44441421b58cea8309747129141947de9f499"
_UPDATE_USER_PREFERENCES_NEXT_ACTION_ID = "40518ddfdf9b262afd43b4bcfc047a530bf6081ee7"

_NEXT_ACTION_LOCK = threading.Lock()
_NEXT_ACTION_CACHE: dict[str, str] = {
    "fetchSubscriptionAction": _QUOTA_NEXT_ACTION_ID,
    "updateUserPreferencesAction": _UPDATE_USER_PREFERENCES_NEXT_ACTION_ID,
}
_NEXT_ACTION_FAILED_AT: dict[tuple[str, str], float] = {}
_NEXT_ACTION_FAIL_COOLDOWN_S = 60.0
_SERVER_ACTION_REF_RE = re.compile(
    r'createServerReference\)\s*\(\s*["\']([0-9a-f]{40,42})["\'][^)]{0,200}["\']([A-Za-z0-9_]+)["\']'
)
_NEXT_CHUNK_URL_RE = re.compile(r'/_next/static/[^"\'\s<>\\]+\.js')
_NEXT_CHUNK_REF_RE = re.compile(r'static/(?:immutable/)?chunks/[A-Za-z0-9_.-]+\.js')


def _is_action_not_found_response(resp: requests.Response) -> bool:
    return resp.status_code == 409 or resp.headers.get("x-nextjs-action-not-found") == "1"


def get_next_action_id(action_name: str, default: str = "") -> str:
    with _NEXT_ACTION_LOCK:
        return _NEXT_ACTION_CACHE.get(action_name) or default


def _discover_next_action_id(
    action_name: str,
    *,
    stale_id: str,
    cookies: dict[str, str],
    proxy_url: str = "",
    page_path: str = "/thread/new",
    seed_html: str = "",
    timeout: float = 15.0,
    max_depth: int = 2,
) -> str | None:
    """Discover a rotated Next.js Server Action ID from muse.ai JS chunks."""
    with _NEXT_ACTION_LOCK:
        global _QUOTA_NEXT_ACTION_ID, _UPDATE_USER_PREFERENCES_NEXT_ACTION_ID
        cached = _NEXT_ACTION_CACHE.get(action_name)
        if cached and cached != stale_id:
            return cached
        last_fail = _NEXT_ACTION_FAILED_AT.get((action_name, stale_id), 0.0)
        if time.time() - last_fail < _NEXT_ACTION_FAIL_COOLDOWN_S:
            return None

        proxies = requests_proxies(proxy_url)
        sess = requests.Session()
        adapter = (
            _LenientHttpsProxyAdapter(pool_connections=12, pool_maxsize=12)
            if _is_https_proxy(proxy_url)
            else requests.adapters.HTTPAdapter(pool_connections=12, pool_maxsize=12)
        )
        sess.mount("https://", adapter)
        sess.mount("http://", adapter)
        try:
            if not seed_html:
                r_page = sess.get(
                    f"https://muse.ai{page_path}",
                    headers=_shield.build_shielded_headers(proxy_url, {"Cookie": cookies_to_header(cookies)}),
                    proxies=proxies,
                    timeout=timeout,
                    allow_redirects=False,
                )
                if r_page.status_code in (401, 403):
                    raise MuseAuthError(f"Next-Action discovery HTTP {r_page.status_code} ({page_path})")
                if r_page.status_code != 200:
                    _NEXT_ACTION_FAILED_AT[(action_name, stale_id)] = time.time()
                    return None
                seed_html = r_page.text

            current_urls = sorted(set(_NEXT_CHUNK_URL_RE.findall(seed_html)))
            seen = set(current_urls)
            discovered: dict[str, str] = {}
            disc_lock = threading.Lock()
            stop_ev = threading.Event()
            chunk_timeout = min(10.0, timeout)

            for depth in range(max_depth):
                if not current_urls or stop_ev.is_set():
                    break
                next_urls: list[str] = []

                def _scan_chunk(chunk_url: str) -> None:
                    if stop_ev.is_set():
                        return
                    try:
                        rc = sess.get(
                            f"https://muse.ai{chunk_url}",
                            headers=_shield.build_shielded_headers(proxy_url),
                            proxies=proxies,
                            timeout=chunk_timeout,
                        )
                    except Exception:
                        return
                    if rc.status_code != 200:
                        return
                    txt = rc.text
                    matches = _SERVER_ACTION_REF_RE.findall(txt)
                    refs: list[str] = []
                    if not stop_ev.is_set() and depth + 1 < max_depth:
                        refs = _NEXT_CHUNK_REF_RE.findall(txt)
                    with disc_lock:
                        for h_val, a_name in matches:
                            discovered[a_name] = h_val
                            if a_name == action_name:
                                stop_ev.set()
                        if not stop_ev.is_set():
                            for ref in refs:
                                full_ref = "/_next/" + ref
                                if full_ref not in seen:
                                    seen.add(full_ref)
                                    next_urls.append(full_ref)

                with concurrent.futures.ThreadPoolExecutor(max_workers=12) as ex:
                    list(ex.map(_scan_chunk, current_urls))
                current_urls = next_urls

            for a_name, h_val in discovered.items():
                if a_name == action_name or a_name in _NEXT_ACTION_CACHE:
                    _NEXT_ACTION_CACHE[a_name] = h_val
                    if a_name == "fetchSubscriptionAction":
                        _QUOTA_NEXT_ACTION_ID = h_val
                    elif a_name == "updateUserPreferencesAction":
                        _UPDATE_USER_PREFERENCES_NEXT_ACTION_ID = h_val

            new_id = discovered.get(action_name)
            if new_id and new_id != stale_id:
                _NEXT_ACTION_FAILED_AT.pop((action_name, stale_id), None)
                logger.info("Discovered rotated Next-Action ID for %s: %s -> %s", action_name, stale_id, new_id)
                return new_id

            _NEXT_ACTION_FAILED_AT[(action_name, stale_id)] = time.time()
            logger.warning("Failed to discover new Next-Action ID for %s (stale=%s)", action_name, stale_id)
            return None
        finally:
            sess.close()


def fetch_live_session_http(cookies: dict[str, str], proxy_url: str = "", timeout: float = 20.0) -> dict[str, Any]:
    """Fetch live muse.ai session inventory via GET /api/session?vm_state=live."""
    headers = _shield.build_shielded_headers(
        proxy_url,
        {
            "Cookie": cookies_to_header(cookies),
            "Accept": "application/json",
        },
    )
    r = _http_get(
        "https://muse.ai/api/session?vm_state=live",
        proxy_url=proxy_url,
        headers=headers,
        proxies=requests_proxies(proxy_url),
        timeout=timeout,
    )
    if r.status_code == 401:
        raise MuseAuthError("Session expired (/api/session?vm_state=live HTTP 401)")
    if r.status_code != 200:
        raise MuseWSSError(f"/api/session?vm_state=live HTTP {r.status_code}")
    data = r.json()
    if data.get("status") != "assigned":
        raise MuseAuthError(f"/api/session?vm_state=live status={data.get('status')!r}")
    return data


def replace_vm_http(
    cookies: dict[str, str],
    source_env_id: str,
    destination_type: str = "standard",
    intent: str = "reset",
    proxy_url: str = "",
    timeout: float = 60.0,
) -> dict[str, Any]:
    """Trigger muse.ai VM replacement (Reset Muse) via POST /api/hatch/replace-vm."""
    headers = _shield.build_shielded_headers(
        proxy_url,
        {
            "Cookie": cookies_to_header(cookies),
            "Accept": "*/*",
            "Content-Type": "application/json",
            "Origin": "https://muse.ai",
            "Referer": "https://muse.ai/settings",
            "sec-fetch-site": "same-origin",
            "sec-fetch-mode": "cors",
            "sec-fetch-dest": "empty",
        },
    )
    r = _http_post(
        "https://muse.ai/api/hatch/replace-vm",
        proxy_url=proxy_url,
        headers=headers,
        json={
            "sourceEnvId": source_env_id,
            "destinationType": destination_type,
            "intent": intent,
        },
        proxies=requests_proxies(proxy_url),
        timeout=timeout,
    )
    if r.status_code == 401:
        raise MuseAuthError("Reset Muse HTTP 401 (session expired)")
    try:
        data = r.json()
    except Exception:
        data = None
    if not r.ok:
        code = data.get("code") if isinstance(data, dict) else None
        if code == "authentication_required":
            raise MuseAuthError("Reset Muse authentication_required")
        detail = code or r.text[:150]
        raise MuseWSSError(f"/api/hatch/replace-vm HTTP {r.status_code}: {detail}")
    if not isinstance(data, dict) or data.get("ok") is not True or not data.get("vmId"):
        code = data.get("code") if isinstance(data, dict) else "invalid_response"
        if code == "authentication_required":
            raise MuseAuthError("Reset Muse authentication_required")
        raise MuseWSSError(f"/api/hatch/replace-vm failed: {code}")
    return data


def sync_vm_selection_best_effort(
    cookies: dict[str, str],
    new_vm_id: str,
    new_gateway_url: str,
    expected_revision: int | None,
    proxy_url: str = "",
    timeout: float = 20.0,
) -> bool:
    """Best-effort sync of vm_selection.override via updateUserPreferencesAction."""
    if expected_revision is None:
        return False
    proxies = requests_proxies(proxy_url)
    cookie_hdr = cookies_to_header(cookies)
    try:
        r_set = _http_get(
            "https://muse.ai/settings",
            proxy_url=proxy_url,
            headers=_shield.build_shielded_headers(proxy_url, {"Cookie": cookie_hdr}),
            proxies=proxies,
            timeout=timeout,
        )
        if r_set.status_code != 200:
            return False
        m_owner = re.search(r'ownerId["\\]*:\s*["\\]*([A-Za-z0-9_-]+)', r_set.text)
        if not m_owner:
            return False
        owner_id = m_owner.group(1)
        payload = [{
            "pawOverrides": json.dumps({"gatewayUrl": new_gateway_url, "vmName": new_vm_id}, separators=(",", ":")),
            "vmOverrideGatewayUrl": new_gateway_url,
            "vmOverrideVmName": new_vm_id,
            "expectedVmSelectionRevision": int(expected_revision),
            "expectedVmSelectionOwnerId": owner_id,
        }]
        def _post_pref(aid: str) -> requests.Response:
            return _http_post(
                "https://muse.ai/settings",
                proxy_url=proxy_url,
                headers=_shield.build_shielded_headers(
                    proxy_url,
                    {
                        "Cookie": cookie_hdr,
                        "Origin": "https://muse.ai",
                        "Referer": "https://muse.ai/settings",
                        "next-action": aid,
                        "Accept": "text/x-component",
                        "Content-Type": "text/plain;charset=UTF-8",
                        "sec-fetch-site": "same-origin",
                        "sec-fetch-mode": "cors",
                        "sec-fetch-dest": "empty",
                    },
                ),
                data=json.dumps(payload),
                proxies=proxies,
                timeout=timeout,
            )

        action_id = get_next_action_id("updateUserPreferencesAction", _UPDATE_USER_PREFERENCES_NEXT_ACTION_ID)
        r_pref = _post_pref(action_id)
        if _is_action_not_found_response(r_pref):
            new_id = _discover_next_action_id(
                "updateUserPreferencesAction",
                stale_id=action_id,
                cookies=cookies,
                proxy_url=proxy_url,
                page_path="/settings",
                seed_html=r_set.text,
                timeout=timeout,
                max_depth=2,
            )
            if new_id:
                r_pref = _post_pref(new_id)
        return r_pref.status_code == 200
    except Exception:
        return False


def fetch_quota_http(cookies: dict[str, str], proxy_url: str = "", timeout: float = 15.0) -> dict[str, Any]:
    """Fetch real subscription & usage quota via muse.ai Next-Action Server Action."""
    proxies = requests_proxies(proxy_url)

    def _post_quota(aid: str) -> requests.Response:
        headers = _shield.build_shielded_headers(
            proxy_url,
            {
                "Cookie": cookies_to_header(cookies),
                "Origin": "https://muse.ai",
                "Referer": "https://muse.ai/thread/new",
                "next-action": aid,
                "Accept": "text/x-component",
                "Content-Type": "text/plain;charset=UTF-8",
                "sec-fetch-site": "same-origin",
                "sec-fetch-mode": "cors",
                "sec-fetch-dest": "empty",
            },
        )
        return _http_post(
            "https://muse.ai/thread/new",
            proxy_url=proxy_url,
            headers=headers,
            data=json.dumps([{"includeAgreement": True}]),
            proxies=proxies,
            timeout=timeout,
        )

    action_id = get_next_action_id("fetchSubscriptionAction", _QUOTA_NEXT_ACTION_ID)
    r = _post_quota(action_id)
    if _is_action_not_found_response(r):
        new_id = _discover_next_action_id(
            "fetchSubscriptionAction",
            stale_id=action_id,
            cookies=cookies,
            proxy_url=proxy_url,
            page_path="/thread/new",
            timeout=timeout,
            max_depth=2,
        )
        if new_id:
            r = _post_quota(new_id)

    if r.status_code == 401:
        raise MuseAuthError("Quota check HTTP 401 (session expired)")
    if _is_action_not_found_response(r):
        raise MuseWSSError(f"Quota check HTTP {r.status_code} (Next-Action ID unavailable)")
    if r.status_code != 200:
        raise MuseWSSError(f"Quota check HTTP {r.status_code}")

    sub: dict[str, Any] | None = None
    action_err = ""
    for line in r.text.splitlines():
        if ":" not in line:
            continue
        _, payload_str = line.split(":", 1)
        try:
            obj = json.loads(payload_str)
        except json.JSONDecodeError:
            continue
        if isinstance(obj, dict):
            if "subscription" in obj and obj.get("subscription"):
                sub = obj.get("subscription") or {}
                break
            if obj.get("success") is False and obj.get("error"):
                action_err = str(obj.get("error"))
    if not sub:
        raise MuseWSSError(f"Quota action failed: {action_err}" if action_err else "Quota payload not found in Next-Action response")

    usage = sub.get("usage") or {}
    tier = sub.get("tier") or {}
    topup_total = sub.get("topupTotal") or 0
    topup_bal = sub.get("topupBalance") or 0
    extra_pct = round((1 - (topup_bal / topup_total)) * 100) if topup_total > 0 else None

    out: dict[str, Any] = {
        "plan": tier.get("name") or sub.get("usageRowLabel") or "Unknown",
        "weekly_pct": usage.get("percentUsed"),
        "weekly_reset": sub.get("statusSubtitle") or "",
        "checked_at": time.time(),
    }
    if extra_pct is not None:
        out["extra_pct"] = extra_pct
    if sub.get("topupRowValueLabel"):
        out["extra_remaining"] = sub["topupRowValueLabel"]
    return out


# --- Persistent Multiplexed WSS Client ---
class MuseWSSClient:
    """Maintains a single encrypted Noise_XX WebSocket tunnel with stream_id multiplexing."""

    def __init__(self, cookies: dict[str, str], proxy_url: str = ""):
        self.cookies = cookies
        self.proxy_url = proxy_url
        self.ws: websocket.WebSocket | None = None
        self.send_cs: CipherState | None = None
        self.recv_cs: CipherState | None = None
        self.vm_name: str = ""
        self._connected = False
        self._write_lock = threading.Lock()
        self._stream_lock = threading.Lock()
        self._next_stream_id = 1
        self._next_chunk_id = 1
        self._streams: dict[int, queue.Queue[dict[str, Any] | None]] = {}
        self._reader_thread: threading.Thread | None = None
        self._last_read_error: str = ""

    @property
    def is_connected(self) -> bool:
        return self._connected and self.ws is not None

    def _bootstrap(self, timeout: float = 20.0) -> dict[str, Any]:
        cookie_hdr = cookies_to_header(self.cookies)
        r = _http_get(
            "https://muse.ai/thread/new",
            proxy_url=self.proxy_url,
            headers=_shield.build_shielded_headers(
                self.proxy_url,
                {
                    "Cookie": cookie_hdr,
                    "Accept": "*/*",
                },
            ),
            proxies=requests_proxies(self.proxy_url),
            timeout=timeout,
            allow_redirects=False,
        )
        if r.status_code in (401, 403) or (r.status_code in (301, 302, 307, 308) and "/thread/" not in r.headers.get("Location", "")):
            raise MuseAuthError(f"Cookie expired or unauthorized (/thread/new HTTP {r.status_code})")
        if r.status_code != 200:
            raise MuseWSSError(f"Bootstrap /thread/new HTTP {r.status_code}")

        all_m = re.findall(r"__HATCH_GATEWAY_INIT__\s*=\s*(\{.*?\});", r.text)
        last_obj: dict[str, Any] | None = None
        for raw in all_m:
            cur = raw
            for _ in range(4):
                try:
                    parsed = json.loads(cur)
                    if isinstance(parsed, dict):
                        last_obj = parsed
                        if parsed.get("vmName") and parsed.get("authToken") and parsed.get("noiseNotaryToken"):
                            return parsed
                        break
                except json.JSONDecodeError:
                    pass
                if cur.startswith("{\\"):
                    cur = cur.replace("\\\\", "\\").replace('\\"', '"')
                else:
                    break

        # Fallback: extract tokens directly from Next.js RSC payload when __HATCH_GATEWAY_INIT__ has null tokens
        vm_m = re.search(r'vmName["\\]*:\s*["\\]*([0-9a-f-]{36})', r.text)
        tok_m = re.search(r"(muse-secret-edge-[A-Za-z0-9_.-]+)", r.text)
        notary_m = re.search(r"(endorsement\.v1\.[A-Za-z0-9_.+/=-]+)", r.text)
        if vm_m and tok_m and notary_m:
            return {
                **(last_obj or {}),
                "vmName": vm_m.group(1),
                "authToken": tok_m.group(1),
                "noiseNotaryToken": notary_m.group(1),
            }

        if not all_m:
            raise MuseAuthError("Missing __HATCH_GATEWAY_INIT__ in /thread/new (not logged in)")
        return last_obj or {}

    def connect(self, timeout: float = 25.0) -> None:
        for attempt in range(3):
            try:
                self._connect_once(timeout=timeout)
                return
            except MuseWSSError as exc:
                if attempt < 2 and "fail_ip_registry_not_found" in str(exc) and self.vm_name:
                    try:
                        wake_vm_http(
                            self.cookies,
                            self.vm_name,
                            proxy_url=self.proxy_url,
                            retry_count=attempt,
                            timeout=10.0,
                        )
                    except Exception:
                        pass
                    time.sleep(3.5)
                    continue
                raise

    def _connect_once(self, timeout: float = 25.0) -> None:
        self.close()
        self._last_read_error = ""
        proxy_tag = mask_proxy_url(self.proxy_url) or "direct"
        try:
            init = self._bootstrap(timeout=timeout)
        except MuseAuthError:
            raise
        except Exception as exc:
            raise MuseWSSError(f"Bootstrap failed via {proxy_tag}: {format_exc_message(exc)}") from exc

        self.vm_name = init.get("vmName") or ""
        auth_token = init.get("authToken")
        notary_token = init.get("noiseNotaryToken")
        if not self.vm_name or not auth_token or not notary_token:
            raise MuseWSSError("VM not ready (missing authToken/noiseNotaryToken)")
        qs = urllib.parse.urlencode(
            {
                "vm_id": self.vm_name,
                "auth_token": auth_token,
                "notary_token": notary_token,
                "app_id": "hatch-web",
                "app_version": "1",
                "request_id": str(uuid.uuid4()),
            }
        )
        ws_url = f"wss://hatch.metaaivm.com/v1/noise?{qs}"
        ws = None
        try:
            ws_kwargs: dict[str, Any] = {}
            if _is_https_proxy(self.proxy_url):
                ws_kwargs["socket"] = _open_https_proxy_wss_socket(
                    self.proxy_url,
                    "hatch.metaaivm.com",
                    443,
                    timeout=timeout,
                )
            else:
                ws_kwargs.update(websocket_proxy_kwargs(self.proxy_url, timeout=timeout))
                ws_kwargs["sslopt"] = {"context": _create_target_ssl_context()}
            ws = websocket.create_connection(
                ws_url,
                origin="https://muse.ai",
                header=_shield.build_wss_handshake_headers(cookies_to_header(self.cookies), self.proxy_url),
                timeout=timeout,
                **ws_kwargs,
            )
            noise = NoiseXX()
            ws.send(noise.write_message_1(pb_bytes(1, os.urandom(32))), opcode=websocket.ABNF.OPCODE_BINARY)
            noise.read_message_2(ws.recv())
            ws.send(noise.write_message_3(b""), opcode=websocket.ABNF.OPCODE_BINARY)
        except MuseAuthError:
            if ws is not None:
                try:
                    ws.close()
                except Exception:
                    pass
            raise
        except websocket.WebSocketBadStatusException as exc:
            if ws is not None:
                try:
                    ws.close()
                except Exception:
                    pass
            headers = getattr(exc, "resp_headers", None) or {}
            res_status = headers.get("x-hatch-resolution-status") or headers.get("X-Hatch-Resolution-Status") or ""
            status_code = getattr(exc, "status_code", 0)
            if status_code == 401:
                raise MuseAuthError("WSS handshake HTTP 401 (unauthorized)") from exc
            detail = f" ({res_status})" if res_status else ""
            raise MuseWSSError(f"WSS handshake HTTP {status_code}{detail} via {proxy_tag}") from exc
        except Exception as exc:
            if ws is not None:
                try:
                    ws.close()
                except Exception:
                    pass
            raise MuseWSSError(f"WSS connect/Noise failed via {proxy_tag}: {format_exc_message(exc)}") from exc

        self.send_cs, self.recv_cs = noise.split()
        try:
            if getattr(ws, "sock", None) is not None:
                ws.sock.settimeout(min(float(timeout), 18.0))
        except Exception:
            pass
        self.ws = ws
        self._last_tx_at = time.time()
        self._connected = True
        self._reader_thread = threading.Thread(target=self._read_loop, daemon=True)
        self._reader_thread.start()

    def _maybe_send_keepalive_ping(self, idle_interval: float = 18.0) -> bool:
        """Send a WebSocket PING frame during idle stream waits so proxies do not drop TCP."""
        now = time.time()
        if now - getattr(self, "_last_tx_at", 0.0) < idle_interval:
            return True
        if not self._write_lock.acquire(blocking=False):
            return True
        try:
            ws = self.ws
            if not self._connected or ws is None:
                return False
            ws.ping(b"kp")
            self._last_tx_at = time.time()
            return True
        except Exception as exc:
            if self._connected and not self._last_read_error:
                self._last_read_error = format_exc_message(exc)
            return False
        finally:
            self._write_lock.release()

    def close(self) -> None:
        self._connected = False
        ws = self.ws
        self.ws = None
        if ws is not None:
            try:
                ws.close()
            except Exception:
                pass
        with self._stream_lock:
            for q in self._streams.values():
                q.put(None)
            self._streams.clear()

    def _read_loop(self) -> None:
        chunks_buf: dict[int, dict[int, bytes]] = {}
        try:
            while self._connected and self.ws is not None:
                try:
                    raw = self.ws.recv()
                except websocket.WebSocketTimeoutException:
                    if not self._maybe_send_keepalive_ping():
                        break
                    continue
                if not raw:
                    if self._connected:
                        self._last_read_error = "Remote or proxy closed WebSocket EOF"
                    break
                pt = self.recv_cs.decrypt_with_ad(b"", raw)
                nt = pb_decode_fields(pt)
                cid = nt.get(1, [0])[0]
                cidx = nt.get(2, [0])[0]
                ctot = nt.get(3, [1])[0]
                payload = nt.get(4, [b""])[0]
                if ctot > 1:
                    chunks_buf.setdefault(cid, {})[cidx] = payload
                    if len(chunks_buf[cid]) < ctot:
                        continue
                    payload = b"".join(chunks_buf[cid][i] for i in range(ctot))
                    del chunks_buf[cid]

                svc_resp = pb_decode_fields(payload)
                sf = pb_decode_fields(svc_resp.get(1, [b""])[0])
                sid = sf.get(1, [0])[0]

                event: dict[str, Any] | None = None
                if 3 in sf:
                    ar = pb_decode_fields(sf[3][0])
                    event = {
                        "kind": "response",
                        "status": ar.get(1, [200])[0],
                        "headers": ar.get(2, []),
                        "body": ar.get(3, [b""])[0],
                        "end_body": bool(ar.get(4, [0])[0]),
                    }
                elif 4 in sf:
                    bc = pb_decode_fields(sf[4][0])
                    event = {
                        "kind": "chunk",
                        "data": bc.get(1, [b""])[0],
                        "end_body": bool(bc.get(2, [0])[0]),
                    }
                elif 5 in sf:
                    rs = pb_decode_fields(sf[5][0])
                    event = {
                        "kind": "reset",
                        "code": rs.get(1, [0])[0],
                        "reason": rs.get(2, [b""])[0].decode("utf-8", errors="replace"),
                    }

                if event is not None:
                    with self._stream_lock:
                        q = self._streams.get(sid)
                    if q is not None:
                        q.put(event)
        except Exception as exc:
            if self._connected and not self._last_read_error:
                self._last_read_error = format_exc_message(exc)
        finally:
            self._connected = False
            with self._stream_lock:
                for q in self._streams.values():
                    q.put(None)

    def _open_stream(self, verb: str, path: str, body_bytes: bytes = b"",
                     content_type: str | None = None, service: int = 0,
                     send_timeout: float | None = None) -> tuple[int, queue.Queue]:
        if not self.is_connected:
            raise MuseWSSError("WSS client is not connected")
        with self._stream_lock:
            sid = self._next_stream_id
            self._next_stream_id += 1
            cid = self._next_chunk_id
            self._next_chunk_id += 1
            q: queue.Queue = queue.Queue()
            self._streams[sid] = q

        hdrs = [
            pb_str(1, "x-request-id") + pb_str(2, str(uuid.uuid4())),
            pb_str(1, "x-app-id") + pb_str(2, "hatch-web"),
            pb_str(1, "Accept-Language") + pb_str(2, _shield.get_rpc_locale(self.proxy_url)),
        ]
        if content_type:
            hdrs.insert(0, pb_str(1, "Content-Type") + pb_str(2, content_type))

        app_req = pb_str(1, verb) + pb_str(2, path)
        for h in hdrs:
            app_req += pb_bytes(3, h)
        app_req += pb_bytes(4, body_bytes) + pb_int(5, 1)

        svc_frame = pb_int(1, sid) + pb_bytes(2, app_req)
        svc_req = pb_int(1, service) + pb_bytes(2, svc_frame)

        total_chunks = max(1, (len(svc_req) + MAX_NOISE_CHUNK - 1) // MAX_NOISE_CHUNK)
        send_deadline = (time.time() + float(send_timeout)) if (send_timeout and send_timeout > 0) else None
        try:
            with self._write_lock:
                for idx in range(total_chunks):
                    if send_deadline is not None and time.time() >= send_deadline:
                        raise TimeoutError(
                            f"WSS send timed out after {int(send_timeout or 0)}s on {verb} {path} "
                            f"({idx}/{total_chunks} chunks, {len(body_bytes)}B)"
                        )
                    ws = self.ws
                    if not self._connected or ws is None:
                        detail = self._last_read_error or "connection closed while sending"
                        raise MuseWSSError(f"WSS disconnected during {verb} {path}: {detail}")
                    part = svc_req[idx * MAX_NOISE_CHUNK : (idx + 1) * MAX_NOISE_CHUNK]
                    nt_frame = pb_int(1, cid) + pb_int(2, idx) + pb_int(3, total_chunks) + pb_bytes(4, part)
                    enc = self.send_cs.encrypt_with_ad(b"", nt_frame)
                    if send_deadline is not None and getattr(ws, "sock", None) is not None:
                        rem_send = max(5.0, send_deadline - time.time())
                        try:
                            cur_to = ws.sock.gettimeout()
                            if cur_to is None or cur_to > rem_send:
                                ws.sock.settimeout(rem_send)
                        except Exception:
                            pass
                    ws.send(enc, opcode=websocket.ABNF.OPCODE_BINARY)
                    self._last_tx_at = time.time()
        except TimeoutError as exc:
            if not self._last_read_error:
                self._last_read_error = format_exc_message(exc)
            self._close_stream(sid)
            self.close()
            raise
        except MuseWSSError:
            self._close_stream(sid)
            self.close()
            raise
        except Exception as exc:
            err_txt = self._last_read_error or format_exc_message(exc)
            if not self._last_read_error:
                self._last_read_error = err_txt
            self._close_stream(sid)
            self.close()
            raise MuseWSSError(
                f"WSS send failed on {verb} {path} ({len(body_bytes)}B): {err_txt}"
            ) from exc
        return sid, q

    def _close_stream(self, sid: int) -> None:
        with self._stream_lock:
            self._streams.pop(sid, None)

    def request(self, verb: str, path: str, body_dict: dict[str, Any] | None = None,
                service: int = 0, timeout: float = 60.0) -> tuple[int, bytes]:
        body_bytes = json.dumps(body_dict).encode("utf-8") if body_dict is not None else b""
        ct = "application/json" if body_dict is not None else None
        deadline = time.time() + timeout
        sid, q = self._open_stream(verb, path, body_bytes, ct, service, send_timeout=timeout)
        buf = bytearray()
        status = 200
        try:
            while True:
                rem = deadline - time.time()
                if rem <= 0:
                    raise TimeoutError(f"RPC {verb} {path} timed out after {timeout:.0f}s (payload={len(body_bytes)}B)")
                try:
                    ev = q.get(timeout=rem)
                except queue.Empty as exc:
                    raise TimeoutError(
                        f"RPC {verb} {path} timed out after {timeout:.0f}s (payload={len(body_bytes)}B)"
                    ) from exc
                if ev is None:
                    detail = f": {self._last_read_error}" if self._last_read_error else ""
                    raise MuseWSSError(f"WSS disconnected during {verb} {path}{detail}")
                if ev["kind"] == "response":
                    status = ev["status"]
                    buf.extend(ev["body"])
                    if ev["end_body"]:
                        break
                elif ev["kind"] == "chunk":
                    buf.extend(ev["data"])
                    if ev["end_body"]:
                        break
                elif ev["kind"] == "reset":
                    raise MuseWSSError(f"Stream reset ({ev['code']}): {ev['reason']}")
            return status, bytes(buf)
        finally:
            self._close_stream(sid)

    def stream_rpc(self, verb: str, path: str, body_dict: dict[str, Any] | None = None,
                   service: int = 0, timeout: float = 210.0,
                   idle_timeout: float | None = None) -> Iterator[tuple[int | None, bytes]]:
        body_bytes = json.dumps(body_dict).encode("utf-8") if body_dict is not None else b""
        ct = "application/json" if body_dict is not None else None
        deadline = time.time() + timeout
        sid, q = self._open_stream(verb, path, body_bytes, ct, service, send_timeout=timeout)
        saw_event = False
        try:
            while True:
                rem = deadline - time.time()
                if rem <= 0:
                    raise TimeoutError(f"Stream {verb} {path} timed out after {int(timeout)}s")
                wait = min(rem, idle_timeout) if (idle_timeout and idle_timeout > 0) else rem
                try:
                    ev = q.get(timeout=wait)
                except queue.Empty:
                    if time.time() >= deadline:
                        raise TimeoutError(f"Stream {verb} {path} timed out after {int(timeout)}s")
                    raise TimeoutError(f"Stream {verb} {path} idle for {int(idle_timeout)}s with no events")
                if ev is None:
                    if self._last_read_error or not saw_event:
                        detail = self._last_read_error or "connection closed before completion"
                        raise MuseWSSError(f"WSS disconnected during stream {verb} {path}: {detail}")
                    break
                saw_event = True
                if ev["kind"] == "response":
                    yield ev["status"], ev["body"]
                    if ev["end_body"]:
                        break
                elif ev["kind"] == "chunk":
                    yield None, ev["data"]
                    if ev["end_body"]:
                        break
                elif ev["kind"] == "reset":
                    raise MuseWSSError(f"Stream reset ({ev['code']}): {ev['reason']}")
        finally:
            self._close_stream(sid)
