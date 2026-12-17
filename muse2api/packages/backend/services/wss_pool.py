"""Persistent WSS connection pool with LRU scheduling and failover."""
from __future__ import annotations

from contextlib import contextmanager
import json
import logging
import os
import re
import secrets
import threading
import time
import uuid
from typing import Any, Callable, Iterator

from config import Config
from db import Database, parse_supported_models
from muse_wss import MuseAuthError, MuseWSSError, MuseWSSClient, format_exc_message, mask_proxy_url
from services.proxy_shield_bridge import build_shield_audit, check_cookie_video_shield

logger = logging.getLogger(__name__)


def _format_transport_error(exc: BaseException, proxy_url: str = "") -> str:
    msg = format_exc_message(exc)
    masked = mask_proxy_url(proxy_url)
    if masked and "via " not in msg and masked not in msg:
        return f"{msg} [via {masked}]"
    return msg


def _chat_stream_timeout(items: list[dict[str, Any]], has_proxy: bool, remaining: float | None = None) -> float:
    total_chars = 0
    for it in items or []:
        if isinstance(it, dict):
            total_chars += len(it.get("data_base64") or it.get("text") or "")
    payload_mb = total_chars / (1024.0 * 1024.0)
    base = 75.0 if has_proxy else 60.0
    per_mb = 18.0 if has_proxy else 6.0
    t = max(60.0, min(210.0, base + payload_mb * per_mb))
    if remaining is not None:
        return max(5.0, min(t, float(remaining)))
    return t

_EXPECT_KIND_TO_CAPABILITY: dict[str, str] = {
    "chat": "chat",
    "image": "image",
    "video": "video",
    "audio": "speech",
    "speech": "speech",
}


def _as_dict(val: Any) -> dict[str, Any]:
    """Coerce a dict or JSON-encoded dict string to a dict, else empty dict."""
    if isinstance(val, dict):
        return val
    if isinstance(val, str):
        try:
            parsed = json.loads(val)
            if isinstance(parsed, dict):
                return parsed
        except json.JSONDecodeError:
            pass
    return {}


def _iter_media_items(raw: Any) -> list[Any]:
    """Normalize a media collection (list, dict, or single string path) into a list."""
    if isinstance(raw, list):
        return raw
    if isinstance(raw, (dict, str)) and raw:
        return [raw]
    return []


class NoCandidateAccountError(MuseWSSError):
    """Raised when no enabled healthy account can serve the requested capability."""


class AccountResettingError(MuseWSSError):
    """Raised when an account is reserved for reset before a request can start."""


class ProxyShieldBlockedError(MuseWSSError):
    """Raised when 6-layer Proxy Shield (Kill-Switch or Gatekeeper) blocks an unsafe cookie video request."""


class MuseNoMediaError(MuseWSSError):
    """Raised when Muse finishes without producing the requested media resource."""

    def __init__(
        self,
        message: str,
        *,
        assistant_reply: str = "",
        retryable: bool = False,
        session_done: bool = False,
    ) -> None:
        super().__init__(message)
        self.assistant_reply = assistant_reply
        self.retryable = retryable
        self.session_done = session_done


class MuseMediaPendingError(MuseWSSError):
    """Raised when Muse acknowledged a background video render (e.g. 'Đang tạo video...') that is still in flight."""


_SANDBOX_MEDIA_RE = re.compile(
    r"sandbox://([^\s)\]'\"<>]+\.(?:mp4|webm|mov|png|jpg|jpeg|webp|mp3|wav|ogg|m4a))",
    re.IGNORECASE,
)
_MEDIA_RAW_URL_RE = re.compile(
    r"/media/raw/([^\s)\]'\"<>]+)",
    re.IGNORECASE,
)

_HARD_NO_MEDIA_ERROR_TOKENS = (
    "failed on the service side",
    "country or region",
    "isn't available",
    "is not available",
    "not available",
    "unavailable",
    "couldn't create",
    "couldn't generate",
    "could not generate",
    "cannot generate",
    "can't generate",
    "unable to generate",
    "unable to create",
    "policy",
    "rejected",
    "not allowed",
    "prohibited",
    "copyright",
    "quota",
    "limit reached",
    "insufficient credit",
    "khả dụng",
    "không thể tạo",
    "không thể dựng",
    "không tạo được",
    "chưa tạo được",
    "không hỗ trợ",
    "thất bại",
    "bị lỗi",
    "từ chối",
    "lỗi khi tạo",
    "vi phạm",
    "no file was created",
    "no clip was produced",
    "failed on the service side",
)

_IN_PROGRESS_ACK_TOKENS = (
    "đang tạo",
    "đang dựng",
    "đang làm",
    "đang xử lý",
    "đang render",
    "đang xuất",
    "đang chạy",
    "đang thực hiện",
    "đang tiến hành",
    "tạo ngay",
    "dựng ngay",
    "làm ngay",
    "render ngay",
    "xuất ngay",
    "sinh ngay",
    "khởi chạy",
    "bắt đầu tạo",
    "bắt đầu dựng",
    "bắt đầu render",
    "tiến hành tạo",
    "tiến hành dựng",
    "sẽ tạo",
    "sẽ dựng",
    "bắt tay vào",
    "chờ một chút",
    "đợi một chút",
    "chờ chút",
    "đợi chút",
    "một lát",
    "ngay bây giờ",
    "generating",
    "creating your",
    "working on",
    "rendering",
    "kick off",
    "kicking off",
    "right away",
    "please wait",
    "one moment",
    "give me a moment",
    "i'll generate",
    "i'll create",
    "i will generate",
    "i will create",
    "let me generate",
    "let me create",
    "making your",
    "producing your",
)

_VIDEO_SPEC_RE = re.compile(
    r"(?:\b(?:9:16|16:9|1:1|4:3|3:4)\b|\b\d{1,2}\s*(?:giây|s\b|sec(?:ond)?s?)\b)",
    re.IGNORECASE,
)
_VIDEO_CREATE_CUE_TOKENS = (
    "tạo",
    "dựng",
    "render",
    "video",
    "clip",
    "cảnh",
    "khung",
    "điểm nối",
    "scene",
    "shot",
    "frame",
)

_DELIVERY_ANNOUNCEMENT_TOKENS = (
    "đây ",
    "đây,",
    "here's",
    "here’s",
    "here is",
    "1280×720",
    "1280x720",
    "720×1280",
    "720x1280",
    "1920×1080",
    "1080×1920",
    "có âm thanh",
    "with audio",
    "video đã xong",
    "video mới",
)


def _clean_sandbox_media_path(raw_path: str) -> str:
    p = (raw_path or "").strip()
    if not p:
        return ""
    if p.startswith("sandbox://"):
        p = p[len("sandbox://"):]
    elif "://" in p:
        m = _MEDIA_RAW_URL_RE.search(p)
        if m:
            p = m.group(1)
    return p.lstrip("/")


def _extract_media_candidates_from_event(
    ev: dict[str, Any],
    expect_kind: str,
) -> list[tuple[str, str, str]]:
    """Return list of (kind_or_key, clean_path, mime_type) from a Muse event (history or live stream)."""
    found: list[tuple[str, str, str]] = []
    seen: set[str] = set()

    def _add(k: str, raw_p: str, m: str = "") -> None:
        cp = _clean_sandbox_media_path(raw_p)
        if cp and cp not in seen:
            seen.add(cp)
            found.append((k, cp, m))

    for res in _iter_media_items(ev.get("resources")):
        if isinstance(res, str):
            _add("", res, "")
        elif isinstance(res, dict):
            kind = str(res.get("kind") or "")
            meta = _as_dict(res.get("metadata"))
            m = str(res.get("mime_type") or meta.get("mime_type") or "")
            p = str(meta.get("path") or res.get("uri") or res.get("path") or "")
            if not p:
                variants = _as_dict(meta.get("variants")) or _as_dict(res.get("variants"))
                p = str(variants.get("original") or "")
            _add(kind, p, m)

    payload = _as_dict(ev.get("payload"))
    containers = [
        _as_dict(payload.get("data")),
        payload,
        _as_dict(ev.get("data")),
    ]
    if expect_kind == "audio":
        keys_to_check = ("audios", "audio", "files", "media", "images", "videos")
    elif expect_kind == "image":
        keys_to_check = ("images", "image", "files", "media", "videos")
    else:
        keys_to_check = ("videos", "video", "video_url", "files", "media", "images")

    for box in containers:
        if not box:
            continue
        for key in keys_to_check:
            for item in _iter_media_items(box.get(key)):
                if isinstance(item, str):
                    _add(key, item, "")
                elif isinstance(item, dict):
                    m = str(item.get("mime") or item.get("mime_type") or "")
                    p = str(item.get("path") or item.get("uri") or "")
                    if not p:
                        variants = _as_dict(item.get("variants"))
                        p = str(variants.get("original") or "")
                    _add(key, p, m)

    # Fallback: extract sandbox://...media links embedded in fallback_text / display_text / content
    text_blobs = [
        payload.get("fallback_text"),
        _as_dict(payload.get("data")).get("fallback_text"),
        ev.get("fallback_text"),
        ev.get("display_text"),
        payload.get("content"),
    ]
    for blob in text_blobs:
        if isinstance(blob, str) and "sandbox://" in blob:
            for m_obj in _SANDBOX_MEDIA_RE.finditer(blob):
                p_rel = m_obj.group(1)
                low_p = p_rel.lower()
                k = "video" if low_p.endswith((".mp4", ".webm", ".mov")) else (
                    "audio" if low_p.endswith((".mp3", ".wav", ".ogg", ".m4a")) else "image"
                )
                _add(k, p_rel, "")

    return found


def _classify_assistant_reply_from_events(events: list[dict[str, Any]]) -> tuple[str, str]:
    """Return (latest_assistant_text, state) where state is 'error' | 'in_progress' | 'delivery' | 'unknown'."""
    latest_text = ""
    for ev in reversed(events):
        if not isinstance(ev, dict):
            continue
        payload = _as_dict(ev.get("payload"))
        role = ev.get("role") or payload.get("role")
        ev_name = ev.get("event_name") or ""
        if role != "assistant" or ev_name != "message.assistant":
            continue
        txt = str(ev.get("display_text") or payload.get("display_text") or payload.get("content") or "").strip()
        if not txt:
            continue
        if not latest_text:
            latest_text = txt
        meta = _as_dict(ev.get("metadata")) or _as_dict(payload.get("metadata"))
        msg_kind = str(meta.get("message_kind") or "").lower()
        recipient = str(meta.get("recipient") or "").lower()
        is_commentary = msg_kind == "commentary" or recipient == "commentary"
        if is_commentary:
            continue
        low = txt.lower()
        if any(tok in low for tok in _HARD_NO_MEDIA_ERROR_TOKENS):
            return txt, "error"
        if any(tok in low for tok in _IN_PROGRESS_ACK_TOKENS):
            return txt, "in_progress"
        if any(tok in low for tok in _DELIVERY_ANNOUNCEMENT_TOKENS):
            return txt, "delivery"
        if not txt.rstrip().endswith("?") and _VIDEO_SPEC_RE.search(low) and any(tok in low for tok in _VIDEO_CREATE_CUE_TOKENS):
            return txt, "in_progress"
        ev_status = str(ev.get("status") or payload.get("status") or "").lower()
        if ev_status == "completed" and msg_kind == "message":
            return txt, "unknown"
    return latest_text, "unknown"


def _extract_assistant_reply_from_events(events: list[dict[str, Any]]) -> tuple[str, bool]:
    """Return (latest_assistant_text, is_terminal_reply) from chat_events."""
    txt, state = _classify_assistant_reply_from_events(events)
    return txt, (state == "error")


def _is_retryable_generation_failure(assistant_txt: str) -> bool:
    """True when Muse explicitly reports a transient service-side failure."""
    low = (assistant_txt or "").lower()
    if not low:
        return False
    non_retryable = (
        "country or region",
        "quốc gia",
        "khu vực",
        "quota",
        "limit reached",
        "policy",
        "not allowed",
        "prohibited",
        "copyright",
    )
    if any(tok in low for tok in non_retryable):
        return False
    retryable_tokens = (
        "failed on the service side",
        "send the brief again",
        "please send it again",
        "please retry",
        "try again",
        "temporarily unavailable",
        "service error",
        "internal error",
        "tạm thời",
        "thử lại",
    )
    return any(tok in low for tok in retryable_tokens)


def is_quota_exhausted(quota_raw: str | dict[str, Any] | None) -> bool:
    """Return True only when weekly quota is 100% used and no bonus quota remains."""
    if not quota_raw:
        return False
    if isinstance(quota_raw, str):
        try:
            quota = json.loads(quota_raw)
        except json.JSONDecodeError:
            return False
    else:
        quota = quota_raw
    if not isinstance(quota, dict):
        return False

    weekly_pct = quota.get("weekly_pct")
    extra_pct = quota.get("extra_pct")
    if isinstance(weekly_pct, (int, float)) and float(weekly_pct) >= 100.0:
        if isinstance(extra_pct, (int, float)) and float(extra_pct) < 100.0:
            return False
        return True
    return False


class WSSPool:
    """Maintains persistent encrypted WSS tunnels per healthy/enabled account."""

    def __init__(self, cfg: Config, db: Database):
        self.cfg = cfg
        self.db = db
        self._lock = threading.Lock()
        self._clients: dict[str, MuseWSSClient] = {}
        self._direct_clients: dict[str, MuseWSSClient] = {}
        self._account_locks: dict[str, threading.Lock] = {}
        self._in_flight: dict[str, int] = {}
        self._last_dispatched_at: dict[str, float] = {}
        self._resetting_accounts: set[str] = set()
        self._reset_cond = threading.Condition(self._lock)
        self._waiters_count: int = 0
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._reauth_fn: Callable[[str], dict[str, Any]] | None = None

    def set_reauth_callback(self, fn: Callable[[str], dict[str, Any]] | None) -> None:
        self._reauth_fn = fn

    def _try_reauth(self, account_id: str) -> bool:
        if self._reauth_fn is None:
            return False
        try:
            res = self._reauth_fn(account_id)
            return isinstance(res, dict) and res.get("ok") is True
        except Exception as exc:
            logger.warning("One-Tap re-auth callback failed for %s: %s", account_id, exc)
            return False

    def in_flight_count(self, account_id: str) -> int:
        with self._lock:
            return self._in_flight.get(account_id, 0)

    def begin_reset(self, account_id: str, *, require_idle: bool = False) -> bool:
        with self._lock:
            if require_idle and (account_id in self._resetting_accounts or self._in_flight.get(account_id, 0) > 0):
                return False
            self._resetting_accounts.add(account_id)
            return True

    def end_reset(self, account_id: str) -> None:
        with self._reset_cond:
            self._resetting_accounts.discard(account_id)
            self._reset_cond.notify_all()

    def is_resetting(self, account_id: str) -> bool:
        with self._lock:
            return account_id in self._resetting_accounts

    def wait_for_in_flight_drain(
        self,
        account_id: str,
        timeout: float,
        stop_event: threading.Event | None = None,
    ) -> bool:
        deadline = time.time() + max(0.0, float(timeout))
        with self._reset_cond:
            while self._in_flight.get(account_id, 0) > 0:
                if (stop_event is not None and stop_event.is_set()) or self._stop.is_set():
                    return False
                remaining = deadline - time.time()
                if remaining <= 0:
                    return False
                wait_s = min(0.5, remaining) if stop_event is not None else remaining
                self._reset_cond.wait(timeout=wait_s)
            return True

    @contextmanager
    def _track_in_flight(self, account_id: str) -> Iterator[None]:
        with self._lock:
            if account_id in self._resetting_accounts:
                raise AccountResettingError(f"Account {account_id} is currently resetting")
            self._in_flight[account_id] = self._in_flight.get(account_id, 0) + 1
        try:
            yield
        finally:
            with self._reset_cond:
                cur = self._in_flight.get(account_id, 0)
                if cur <= 1:
                    self._in_flight.pop(account_id, None)
                    self._reset_cond.notify_all()
                else:
                    self._in_flight[account_id] = cur - 1

    def healthy_available_count(self, capability: str | None = None) -> int:
        cap = capability.strip().lower() if capability else None
        with self._lock:
            resetting = set(self._resetting_accounts)
        return sum(
            1
            for a in self.db.list_accounts()
            if a["enabled"]
            and a["status"] == "healthy"
            and a["id"] not in resetting
            and not is_quota_exhausted(a.get("quota_json"))
            and (not cap or cap in parse_supported_models(a.get("supported_models_json")))
        )

    def can_auto_reset_account(self, acc: dict[str, Any]) -> tuple[bool, str | None]:
        for cap in parse_supported_models(acc.get("supported_models_json")):
            if self.healthy_available_count(cap) < 2:
                return False, f"insufficient_healthy_pool:{cap}"
        return True, None

    def _is_resetting(self, account_id: str) -> bool:
        if self.is_resetting(account_id):
            return True
        acc = self.db.get_account(account_id)
        return bool(acc and acc.get("status") == "resetting")

    def _get_acc_lock(self, account_id: str) -> threading.Lock:
        with self._lock:
            if account_id not in self._account_locks:
                self._account_locks[account_id] = threading.Lock()
            return self._account_locks[account_id]

    def active_count(self) -> int:
        with self._lock:
            return sum(1 for c in self._clients.values() if c.is_connected)

    def is_connected(self, account_id: str) -> bool:
        with self._lock:
            c = self._clients.get(account_id)
            return bool(c and c.is_connected)

    def close_account(self, account_id: str) -> None:
        with self._lock:
            c = self._clients.pop(account_id, None)
            dc = self._direct_clients.pop(account_id, None)
        if c:
            c.close()
        if dc:
            dc.close()

    def close_all(self) -> None:
        with self._lock:
            clients = list(self._clients.values()) + list(self._direct_clients.values())
            self._clients.clear()
            self._direct_clients.clear()
        for c in clients:
            c.close()

    def _connect_or_reuse_client(
        self,
        account_id: str,
        pool_map: dict[str, MuseWSSClient],
        lock_key: str,
        *,
        use_proxy: bool,
        expect_kind: str = "",
    ) -> MuseWSSClient:
        acc = self.db.get_account(account_id)
        if not acc:
            raise MuseWSSError(f"Account {account_id} not found")
        if not acc["enabled"]:
            raise MuseWSSError(f"Account {account_id} is disabled")
        if acc.get("status") == "resetting" or self.is_resetting(account_id):
            raise AccountResettingError(f"Account {account_id} is currently resetting")

        lock = self._get_acc_lock(lock_key)
        with lock:
            proxy = (acc.get("effective_proxy_url") or "") if use_proxy else ""
            if use_proxy and expect_kind == "video":
                ok_shield, shield_err = check_cookie_video_shield(proxy, expect_kind)
                if not ok_shield:
                    raise ProxyShieldBlockedError(shield_err)
            with self._lock:
                client = pool_map.get(account_id)
            if client and client.is_connected:
                if getattr(client, "proxy_url", "") == proxy:
                    return client
                try:
                    client.close()
                except Exception:
                    pass
                with self._lock:
                    if pool_map.get(account_id) is client:
                        pool_map.pop(account_id, None)

            cookies = json.loads(acc["cookies_json"])
            connect_timeout = 35.0 if proxy else 25.0
            client = MuseWSSClient(cookies=cookies, proxy_url=proxy)
            try:
                client.connect(timeout=connect_timeout)
            except MuseAuthError:
                if not self._try_reauth(account_id):
                    raise
                acc = self.db.get_account(account_id)
                if not acc:
                    raise MuseWSSError(f"Account {account_id} not found")
                if not acc["enabled"]:
                    raise MuseWSSError(f"Account {account_id} is disabled")
                if acc.get("status") == "resetting":
                    raise MuseWSSError(f"Account {account_id} is currently resetting")
                cookies = json.loads(acc["cookies_json"])
                proxy = (acc.get("effective_proxy_url") or "") if use_proxy else ""
                if use_proxy and expect_kind == "video":
                    ok_shield, shield_err = check_cookie_video_shield(proxy, expect_kind)
                    if not ok_shield:
                        raise ProxyShieldBlockedError(shield_err)
                connect_timeout = 35.0 if proxy else 25.0
                client = MuseWSSClient(cookies=cookies, proxy_url=proxy)
                client.connect(timeout=connect_timeout)
            with self._lock:
                pool_map[account_id] = client
            return client

    def get_client(self, account_id: str, *, expect_kind: str = "") -> MuseWSSClient:
        return self._connect_or_reuse_client(
            account_id, self._clients, account_id, use_proxy=True, expect_kind=expect_kind
        )

    def get_direct_client(self, account_id: str) -> MuseWSSClient:
        return self._connect_or_reuse_client(
            account_id, self._direct_clients, f"{account_id}:direct", use_proxy=False
        )

    def _acquire_client_for_kind(self, account_id: str, expect_kind: str) -> MuseWSSClient:
        is_patched = getattr(self.get_client, "__func__", None) is not WSSPool.get_client
        if is_patched:
            return self.get_client(account_id)
        if expect_kind != "image":
            return self.get_client(account_id, expect_kind=expect_kind)
        return self.get_direct_client(account_id)

    def test_account(self, account_id: str) -> dict[str, Any]:
        t0 = time.time()
        try:
            self.close_account(account_id)
            acc = self.db.get_account(account_id)
            if not acc:
                raise MuseWSSError("Account not found")
            cookies = json.loads(acc["cookies_json"])
            proxy_url = acc.get("effective_proxy_url") or ""
            connect_timeout = 35.0 if proxy_url else 25.0
            client = MuseWSSClient(cookies=cookies, proxy_url=proxy_url)
            try:
                client.connect(timeout=connect_timeout)
            except MuseAuthError:
                if not self._try_reauth(account_id):
                    raise
                acc = self.db.get_account(account_id)
                if not acc:
                    raise MuseWSSError("Account not found")
                cookies = json.loads(acc["cookies_json"])
                proxy_url = acc.get("effective_proxy_url") or ""
                connect_timeout = 35.0 if proxy_url else 25.0
                client = MuseWSSClient(cookies=cookies, proxy_url=proxy_url)
                client.connect(timeout=connect_timeout)
            status, _ = client.request("GET", "/health", timeout=15.0)
            if status != 200:
                client.close()
                raise MuseWSSError(f"GET /health returned status {status}")
            if acc["enabled"]:
                with self._lock:
                    self._clients[account_id] = client
            else:
                client.close()
            self.db.update_account(account_id, status="healthy", last_error="")
            return {"ok": True, "status": "healthy", "vm_name": client.vm_name, "latency_ms": int((time.time() - t0) * 1000)}
        except MuseAuthError as exc:
            err_msg = _format_transport_error(exc, proxy_url if "proxy_url" in locals() else "")
            self.db.update_account(account_id, status="expired", last_error=err_msg)
            return {"ok": False, "status": "expired", "error": err_msg}
        except Exception as exc:
            err_msg = _format_transport_error(exc, proxy_url if "proxy_url" in locals() else "")
            self.db.update_account(account_id, status="cooldown", last_error=err_msg)
            return {"ok": False, "status": "cooldown", "error": err_msg}

    def _candidate_accounts_with_resetting(
        self,
        capability: str | None,
        resetting: set[str],
        in_flight: dict[str, int] | None = None,
        dispatched: dict[str, float] | None = None,
    ) -> list[dict[str, Any]]:
        cap = capability.strip().lower() if capability else None
        in_f = in_flight if in_flight is not None else {}
        disp = dispatched if dispatched is not None else {}
        accs = [
            a for a in self.db.list_accounts()
            if a["enabled"]
            and a["status"] in ("healthy", "unknown", "cooldown")
            and a["id"] not in resetting
            and not is_quota_exhausted(a.get("quota_json"))
            and (not cap or cap in parse_supported_models(a.get("supported_models_json")))
        ]
        # Prefer free (in_flight == 0) first, then healthy, then LRU dispatched / used time
        accs.sort(key=lambda a: (
            in_f.get(a["id"], 0),
            0 if a["status"] == "healthy" else 1,
            disp.get(a["id"], 0.0) or (a.get("last_used_at") or 0.0),
        ))
        return accs

    def _candidate_accounts(self, capability: str | None = None) -> list[dict[str, Any]]:
        with self._lock:
            resetting = set(self._resetting_accounts)
            in_f = dict(self._in_flight)
            disp = dict(self._last_dispatched_at)
        return self._candidate_accounts_with_resetting(capability, resetting, in_f, disp)

    @contextmanager
    def _claim_next_candidate(
        self,
        capability: str | None,
        fallback_candidates: list[dict[str, Any]],
        tried_ids: set[str],
        preferred_account_id: str | None = None,
    ) -> Iterator[dict[str, Any] | None]:
        claimed_aid: str | None = None
        chosen: dict[str, Any] | None = None
        with self._lock:
            is_wait_patched = getattr(self.wait_for_candidate, "__func__", None) is not WSSPool.wait_for_candidate
            if is_wait_patched:
                pool = sorted(
                    list(fallback_candidates),
                    key=lambda a: (
                        self._in_flight.get(a["id"], 0),
                        0 if a.get("status") == "healthy" else 1,
                        self._last_dispatched_at.get(a["id"], 0.0) or (a.get("last_used_at") or 0.0),
                    ),
                )
            else:
                pool = self._candidate_accounts_with_resetting(
                    capability, self._resetting_accounts, self._in_flight, self._last_dispatched_at
                )
            untried = [a for a in pool if a["id"] not in tried_ids]
            if preferred_account_id:
                for a in untried:
                    if a["id"] == preferred_account_id:
                        chosen = a
                        break
            if chosen is None and untried:
                chosen = untried[0]
            if chosen is not None:
                aid = chosen["id"]
                if aid in self._resetting_accounts:
                    raise AccountResettingError(f"Account {aid} is currently resetting")
                self._in_flight[aid] = self._in_flight.get(aid, 0) + 1
                self._last_dispatched_at[aid] = time.time()
                claimed_aid = aid
        try:
            yield chosen
        finally:
            if claimed_aid is not None:
                with self._reset_cond:
                    cur = self._in_flight.get(claimed_aid, 0)
                    if cur <= 1:
                        self._in_flight.pop(claimed_aid, None)
                        self._reset_cond.notify_all()
                    else:
                        self._in_flight[claimed_aid] = cur - 1

    def _has_resetting_account_with_resetting(
        self,
        capability: str | None,
        resetting: set[str],
    ) -> bool:
        cap = capability.strip().lower() if capability else None
        for a in self.db.list_accounts():
            if not a["enabled"]:
                continue
            if is_quota_exhausted(a.get("quota_json")):
                continue
            if cap and cap not in parse_supported_models(a.get("supported_models_json")):
                continue
            if a.get("status") == "resetting" or a["id"] in resetting:
                return True
        return False

    def has_resetting_account(self, capability: str | None = None) -> bool:
        with self._lock:
            resetting = set(self._resetting_accounts)
        return self._has_resetting_account_with_resetting(capability, resetting)

    def _no_candidate_error(self, capability: str | None = None) -> str:
        cap = capability.strip().lower() if capability else None
        enabled = [a for a in self.db.list_accounts() if a["enabled"]]
        if cap:
            matching = [a for a in enabled if cap in parse_supported_models(a.get("supported_models_json"))]
            if not matching:
                return f"No enabled accounts support '{cap}'"
            if all(is_quota_exhausted(a.get("quota_json")) for a in matching):
                return f"All enabled accounts supporting '{cap}' have exhausted their quota"
            return f"No healthy enabled accounts available for '{cap}'"
        if enabled and all(is_quota_exhausted(a.get("quota_json")) for a in enabled):
            return "All enabled accounts have exhausted their quota"
        return "No healthy enabled accounts available"

    def ensure_candidate(self, capability: str) -> list[dict[str, Any]]:
        """Return candidate accounts for capability or raise NoCandidateAccountError."""
        candidates = self._candidate_accounts(capability)
        if not candidates:
            raise NoCandidateAccountError(self._no_candidate_error(capability))
        return candidates

    def ensure_candidate_or_resetting(self, capability: str) -> None:
        """Allow async tasks to queue if a matching account is currently resetting."""
        if self._candidate_accounts(capability):
            return
        if self.cfg.reset_wait_timeout_seconds > 0 and self.has_resetting_account(capability):
            return
        raise NoCandidateAccountError(self._no_candidate_error(capability))

    def wait_for_candidate(self, capability: str, timeout: float | None = None) -> list[dict[str, Any]]:
        """Return candidates immediately or wait until a resetting account becomes available."""
        try:
            candidates = self.ensure_candidate(capability)
            if candidates:
                return candidates
        except NoCandidateAccountError:
            pass

        cfg_wait = max(0.0, float(self.cfg.reset_wait_timeout_seconds))
        if timeout is not None and float(timeout) > 0:
            effective_wait = min(cfg_wait, float(timeout))
        else:
            effective_wait = cfg_wait

        if effective_wait <= 0 or not self.has_resetting_account(capability):
            raise NoCandidateAccountError(self._no_candidate_error(capability))

        deadline = time.time() + effective_wait
        with self._reset_cond:
            if self._waiters_count >= max(1, int(self.cfg.reset_max_waiters)):
                raise NoCandidateAccountError("Too many requests waiting for account reset")
            self._waiters_count += 1
            try:
                while True:
                    resetting = set(self._resetting_accounts)
                    candidates = self._candidate_accounts_with_resetting(
                        capability, resetting, self._in_flight, self._last_dispatched_at
                    )
                    if candidates:
                        return candidates
                    if self._stop.is_set() or not self._has_resetting_account_with_resetting(capability, resetting):
                        raise NoCandidateAccountError(self._no_candidate_error(capability))
                    remaining = deadline - time.time()
                    if remaining <= 0:
                        raise NoCandidateAccountError(self._no_candidate_error(capability))
                    self._reset_cond.wait(timeout=min(1.0, remaining))
            finally:
                self._waiters_count -= 1

    def start_background(self, interval_seconds: float = 60.0) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(
            target=self._monitor_loop,
            args=(interval_seconds,),
            name="wss-tunnel-monitor",
            daemon=True,
        )
        self._thread.start()

    def stop_background(self) -> None:
        self._stop.set()
        if self._thread:
            self._thread.join(timeout=3.0)

    def _monitor_loop(self, interval_seconds: float) -> None:
        # Short initial delay so FastAPI finishes startup cleanly
        if self._stop.wait(2.0):
            return
        while not self._stop.is_set():
            try:
                self.maintain_tunnels()
            except Exception:
                pass
            self._stop.wait(interval_seconds)

    def maintain_tunnels(self) -> None:
        """Keep WSS tunnels connected & verify health for eligible enabled accounts."""
        for acc in self.db.list_accounts():
            if self._stop.is_set():
                return
            aid = acc["id"]
            if not acc["enabled"] or acc["status"] in ("expired", "resetting") or self.is_resetting(aid) or is_quota_exhausted(acc.get("quota_json")):
                if self.is_connected(aid):
                    self.close_account(aid)
                continue
            if not self.is_connected(aid):
                self.test_account(aid)
                continue
            # Verify existing tunnel with lightweight /health check if lock is free
            lock = self._get_acc_lock(aid)
            if not lock.acquire(blocking=False):
                continue
            try:
                with self._lock:
                    client = self._clients.get(aid)
                if client and client.is_connected:
                    st, _ = client.request("GET", "/health", timeout=10.0)
                    if st != 200:
                        raise MuseWSSError(f"WSS /health returned {st}")
                    if acc["status"] != "healthy":
                        self.db.update_account(aid, status="healthy", last_error="")
            except MuseAuthError as exc:
                self.close_account(aid)
                self.db.update_account(aid, status="expired", last_error=str(exc))
            except Exception as exc:
                self.close_account(aid)
                self.db.update_account(aid, status="cooldown", last_error=str(exc))
            finally:
                lock.release()

    def _apply_system_prompt(self, prompt: str) -> str:
        settings = self.db.get_settings()
        sp = settings.get("system_prompt") or {}
        if sp.get("enabled") and sp.get("prompt"):
            return f"<system>\n{sp['prompt'].strip()}\n</system>\n\n{prompt}"
        return prompt

    def _build_chat_items(self, prompt: str, images: list[tuple[bytes, str]] | None = None,
                          skip_system_prompt: bool = False) -> list[dict[str, Any]]:
        import base64 as _b64
        from services.image_optimize import optimize_image_for_wss

        full_prompt = prompt if skip_system_prompt else self._apply_system_prompt(prompt)
        items: list[dict[str, Any]] = []
        for media_bytes, mime in (images or []):
            if mime.startswith("image/"):
                media_bytes, mime = optimize_image_for_wss(media_bytes, mime)
            b64 = _b64.b64encode(media_bytes).decode("ascii")
            if mime.startswith("image/"):
                items.append({"type": "image", "mime_type": mime, "data_base64": b64})
            else:
                items.append({"type": "file", "mime_type": mime, "data_base64": b64})
        items.append({"type": "text", "text": full_prompt})
        return items

    def execute_chat(self, prompt: str, images: list[tuple[bytes, str]] | None = None,
                     timeout: float = 180.0) -> tuple[str, str, str]:
        """Run non-streaming chat/prompt and return (account_id, session_id, response_text)."""
        items = self._build_chat_items(prompt, images)
        cfg_wait = max(0.0, float(self.cfg.reset_wait_timeout_seconds))
        wait_budget = min(cfg_wait, float(timeout)) if (timeout and timeout > 0) else cfg_wait
        wait_deadline = time.time() + wait_budget
        candidates = self.wait_for_candidate("chat", timeout=timeout)

        last_err: Exception | None = None
        while True:
            saw_resetting = False
            tried: set[str] = set()
            while True:
                try:
                    with self._claim_next_candidate("chat", candidates, tried) as acc:
                        if acc is None:
                            break
                        aid = acc["id"]
                        tried.add(aid)
                        client = None
                        try:
                            client = self.get_client(aid)
                            self.db.update_account(aid, last_used_at=time.time(), status="healthy", last_error="")
                            self.db.increment_requests_since_reset(aid)
                            session_id = str(uuid.uuid4())
                            req_timeout = _chat_stream_timeout(items, bool(getattr(client, "proxy_url", "")))
                            st, raw = client.request(
                                "POST", "/chat/stream",
                                {"items": items, "session_id": session_id},
                                timeout=req_timeout,
                            )
                            if st == 401:
                                raise MuseAuthError("chat.stream returned 401")
                            if st >= 400:
                                raise MuseWSSError(f"chat.stream HTTP {st}: {raw[:200]!r}")

                            for _, chunk in client.stream_rpc("POST", "/chat/subscribe", {"session_id": session_id}, timeout=timeout):
                                txt = chunk.decode("utf-8", errors="replace")
                                for line in txt.splitlines():
                                    if not line.strip():
                                        continue
                                    try:
                                        ev = json.loads(line)
                                    except json.JSONDecodeError:
                                        continue
                                    if not isinstance(ev, dict):
                                        continue
                                    if ev.get("event") == "task.status" and _as_dict(ev.get("payload")).get("status") == "completed":
                                        return aid, session_id, self._extract_latest_assistant_text(client, session_id)
                            return aid, session_id, self._extract_latest_assistant_text(client, session_id)
                        except AccountResettingError as exc:
                            logger.info("execute_chat skipped resetting account %s: %s", aid, exc)
                            saw_resetting = True
                            last_err = exc
                        except MuseAuthError as exc:
                            logger.warning("execute_chat auth error on account %s: %s", aid, exc)
                            self.close_account(aid)
                            err_msg = _format_transport_error(exc, getattr(client, "proxy_url", "") or (acc.get("effective_proxy_url") or ""))
                            if not self._is_resetting(aid):
                                self.db.update_account(aid, status="expired", last_error=err_msg)
                            last_err = MuseAuthError(err_msg)
                        except Exception as exc:
                            logger.exception("execute_chat failed on account %s", aid)
                            self.close_account(aid)
                            err_msg = _format_transport_error(exc, getattr(client, "proxy_url", "") or (acc.get("effective_proxy_url") or ""))
                            if not self._is_resetting(aid):
                                self.db.update_account(aid, status="cooldown", last_error=err_msg)
                            last_err = MuseWSSError(err_msg)
                except AccountResettingError as exc:
                    saw_resetting = True
                    last_err = exc
                    break

            if saw_resetting and self.has_resetting_account("chat"):
                rem_wait = wait_deadline - time.time()
                if rem_wait > 0:
                    candidates = self.wait_for_candidate("chat", timeout=rem_wait)
                    continue
            break

        raise MuseWSSError(f"All accounts failed: {last_err}")

    def stream_chat_events(self, prompt: str, images: list[tuple[bytes, str]] | None = None,
                           timeout: float = 180.0) -> Iterator[tuple[str, str]]:
        """Yield (event_type, text_delta_or_done) for SSE streaming."""
        items = self._build_chat_items(prompt, images)
        cfg_wait = max(0.0, float(self.cfg.reset_wait_timeout_seconds))
        wait_budget = min(cfg_wait, float(timeout)) if (timeout and timeout > 0) else cfg_wait
        wait_deadline = time.time() + wait_budget
        candidates = self.wait_for_candidate("chat", timeout=timeout)

        last_err: Exception | None = None
        while True:
            saw_resetting = False
            sent_len = 0
            tried: set[str] = set()
            while True:
                try:
                    with self._claim_next_candidate("chat", candidates, tried) as acc:
                        if acc is None:
                            break
                        aid = acc["id"]
                        tried.add(aid)
                        client = None
                        try:
                            client = self.get_client(aid)
                            self.db.update_account(aid, last_used_at=time.time(), status="healthy", last_error="")
                            self.db.increment_requests_since_reset(aid)
                            session_id = str(uuid.uuid4())
                            req_timeout = _chat_stream_timeout(items, bool(getattr(client, "proxy_url", "")))
                            st, raw = client.request(
                                "POST", "/chat/stream",
                                {"items": items, "session_id": session_id},
                                timeout=req_timeout,
                            )
                            if st == 401:
                                raise MuseAuthError("chat.stream returned 401")
                            if st >= 400:
                                raise MuseWSSError(f"chat.stream HTTP {st}: {raw[:200]!r}")

                            for _, chunk in client.stream_rpc("POST", "/chat/subscribe", {"session_id": session_id}, timeout=timeout):
                                txt = chunk.decode("utf-8", errors="replace")
                                for line in txt.splitlines():
                                    if not line.strip():
                                        continue
                                    try:
                                        ev = json.loads(line)
                                    except json.JSONDecodeError:
                                        continue
                                    if not isinstance(ev, dict):
                                        continue
                                    ev_name = ev.get("event", "")
                                    payload = _as_dict(ev.get("payload"))
                                    if ev_name in ("message.delta", "delta.text") and isinstance(payload.get("delta"), str):
                                        yield "delta", payload["delta"]
                                        sent_len += len(payload["delta"])
                                    elif ev_name == "task.status" and payload.get("status") == "completed":
                                        if sent_len == 0:
                                            final_txt = self._extract_latest_assistant_text(client, session_id)
                                            if final_txt:
                                                yield "delta", final_txt
                                        yield "done", session_id
                                        return
                            yield "done", session_id
                            return
                        except AccountResettingError as exc:
                            logger.info("stream_chat_events skipped resetting account %s: %s", aid, exc)
                            saw_resetting = True
                            last_err = exc
                        except MuseAuthError as exc:
                            logger.warning("stream_chat_events auth error on account %s: %s", aid, exc)
                            self.close_account(aid)
                            err_msg = _format_transport_error(exc, getattr(client, "proxy_url", "") or (acc.get("effective_proxy_url") or ""))
                            if not self._is_resetting(aid):
                                self.db.update_account(aid, status="expired", last_error=err_msg)
                            last_err = MuseAuthError(err_msg)
                        except Exception as exc:
                            logger.exception("stream_chat_events failed on account %s", aid)
                            self.close_account(aid)
                            err_msg = _format_transport_error(exc, getattr(client, "proxy_url", "") or (acc.get("effective_proxy_url") or ""))
                            if not self._is_resetting(aid):
                                self.db.update_account(aid, status="cooldown", last_error=err_msg)
                            last_err = MuseWSSError(err_msg)
                except AccountResettingError as exc:
                    saw_resetting = True
                    last_err = exc
                    break
                if sent_len > 0:
                    break

            if saw_resetting and sent_len == 0 and self.has_resetting_account("chat"):
                rem_wait = wait_deadline - time.time()
                if rem_wait > 0:
                    candidates = self.wait_for_candidate("chat", timeout=rem_wait)
                    continue
            break

        raise MuseWSSError(f"All accounts failed: {last_err}")

    def _is_auto_delete_video_chat_enabled(self, override: bool | None = None) -> bool:
        if override is not None:
            return bool(override)
        try:
            settings = self.db.get_settings()
            cfg_ad = settings.get("auto_delete_video_chat")
            if isinstance(cfg_ad, dict) and "enabled" in cfg_ad:
                return bool(cfg_ad.get("enabled"))
        except Exception:
            pass
        return bool(getattr(self.cfg, "auto_delete_video_chat", True))

    def delete_chat_session(
        self,
        account_id: str,
        session_id: str,
        *,
        client: MuseWSSClient | None = None,
        cancel_first: bool = False,
        max_attempts: int = 3,
    ) -> tuple[bool, str]:
        """Best-effort delete a Muse chat session via Noise WSS (`POST /session/delete`).

        Mirrors muse.ai frontend: optionally cancels an active run (`POST /chat/cancel`),
        then invokes `POST /session/delete` with `{"method": "/api/session/delete", "session_id": sid}`
        up to `max_attempts` times with short backoff. Never raises.
        """
        sid = (session_id or "").strip()
        if not sid:
            return False, "missing_session_id"

        attempts = max(1, int(max_attempts))
        need_cancel = bool(cancel_first)
        cur_client = client
        last_note = ""

        for attempt in range(attempts):
            try:
                if cur_client is None or not getattr(cur_client, "_connected", True):
                    cur_client = self._acquire_client_for_kind(account_id, "video")

                if need_cancel:
                    try:
                        cur_client.request(
                            "POST",
                            "/chat/cancel",
                            {"session_id": sid},
                            timeout=10.0,
                        )
                    except MuseAuthError:
                        return False, "auth_expired"
                    except Exception:
                        pass

                st, raw = cur_client.request(
                    "POST",
                    "/session/delete",
                    {"method": "/api/session/delete", "session_id": sid},
                    timeout=15.0,
                )
                raw_txt = raw.decode("utf-8", errors="replace") if raw else ""
                data: dict[str, Any] = {}
                if raw_txt.strip():
                    try:
                        parsed = json.loads(raw_txt)
                        if isinstance(parsed, dict):
                            data = parsed
                    except json.JSONDecodeError:
                        data = {}

                if 200 <= st < 300:
                    res_obj = _as_dict(data.get("result"))
                    is_deleted = bool(
                        data.get("deleted") is True
                        or res_obj.get("deleted") is True
                        or (data.get("ok") is True and data.get("deleted") is not False)
                    )
                    if is_deleted:
                        return True, "deleted"
                    last_note = f"not_deleted: {raw_txt[:120]}".strip()
                    need_cancel = True
                elif st == 404:
                    err_obj = _as_dict(data.get("error"))
                    err_code = str(err_obj.get("code") or "").lower()
                    if err_code == "not_found" or "not found" in raw_txt.lower():
                        return True, "already_deleted"
                    last_note = f"http_404: {raw_txt[:120]}".strip()
                elif st == 401:
                    return False, "auth_expired"
                else:
                    err_obj = _as_dict(data.get("error"))
                    err_msg = str(err_obj.get("message") or err_obj.get("code") or raw_txt[:120]).strip()
                    last_note = f"http_{st}: {err_msg}" if err_msg else f"http_{st}"
                    need_cancel = True
            except MuseAuthError:
                return False, "auth_expired"
            except (MuseWSSError, TimeoutError, OSError) as exc:
                last_note = format_exc_message(exc)[:140]
                if not getattr(cur_client, "_connected", True):
                    cur_client = None
                    try:
                        self.close_account(account_id)
                    except Exception:
                        pass
            except Exception as exc:
                last_note = format_exc_message(exc)[:140]
                return False, last_note or "delete_failed"

            if attempt + 1 < attempts:
                time.sleep(0.5 if attempt == 0 else 1.0)

        return False, last_note or "delete_failed"

    def generate_media(self, prompt: str, expect_kind: str = "image",
                       images: list[tuple[bytes, str]] | None = None,
                       timeout: float = 330.0,
                       skip_system_prompt: bool = False,
                       idle_timeout: float | None = None,
                       on_account_selected: Any = None,
                       expected_output_filename: str | None = None,
                       preferred_account_id: str | None = None,
                       auto_delete_chat: bool | None = None,
                       on_chat_cleanup: Any = None) -> dict[str, Any]:
        """Generate or edit image/video/audio via WSS and download binary to data/media/."""
        items = self._build_chat_items(prompt, images, skip_system_prompt=skip_system_prompt)
        capability = _EXPECT_KIND_TO_CAPABILITY.get(expect_kind, expect_kind)
        cfg_wait = max(0.0, float(self.cfg.reset_wait_timeout_seconds))
        wait_budget = min(cfg_wait, float(timeout)) if (timeout and timeout > 0) else cfg_wait
        wait_deadline = time.time() + wait_budget
        candidates = self.wait_for_candidate(capability, timeout=timeout)

        total_deadline = time.time() + max(10.0, float(timeout))
        default_idle = 210.0 if expect_kind == "video" else 150.0
        effective_idle = float(idle_timeout) if (idle_timeout and idle_timeout > 0) else default_idle

        def _cleanup_video_session(
            aid_val: str,
            sid_val: str,
            cli_val: MuseWSSClient | None,
            *,
            cancel_first: bool,
            max_attempts: int = 3,
        ) -> tuple[bool | None, str]:
            if not sid_val:
                return None, ""
            if expect_kind == "video":
                should_clean = self._is_auto_delete_video_chat_enabled(auto_delete_chat)
            elif expect_kind == "image":
                should_clean = auto_delete_chat is True
            else:
                return None, ""
            if not should_clean:
                if callable(on_chat_cleanup):
                    try:
                        on_chat_cleanup(None, "disabled")
                    except Exception:
                        pass
                return None, "disabled"
            deleted, note = self.delete_chat_session(
                aid_val,
                sid_val,
                client=cli_val,
                cancel_first=cancel_first,
                max_attempts=max_attempts,
            )
            if deleted:
                logger.info("Deleted Muse %s chat session (acc=%s, sid=%s, note=%s)", expect_kind, aid_val, sid_val, note)
            else:
                logger.warning("Failed to delete Muse %s chat session (acc=%s, sid=%s, note=%s)", expect_kind, aid_val, sid_val, note)
            if callable(on_chat_cleanup):
                try:
                    on_chat_cleanup(deleted, note)
                except Exception:
                    pass
            return deleted, note

        def _invoke_fetch_history(
            cli_val: MuseWSSClient,
            aid_val: str,
            sid_val: str,
            *,
            hints: list[tuple[str, str, str]] | None = None,
            wait_s: float = 0.0,
            allow_pending: bool = False,
        ) -> dict[str, Any]:
            if getattr(self._fetch_media_from_history, "__func__", None) is WSSPool._fetch_media_from_history:
                return self._fetch_media_from_history(
                    cli_val,
                    aid_val,
                    sid_val,
                    expect_kind,
                    expected_output_filename=expected_output_filename,
                    stream_hint_paths=hints,
                    wait_for_presentation_s=wait_s,
                    allow_in_progress_return=allow_pending,
                )
            return self._fetch_media_from_history(
                cli_val,
                aid_val,
                sid_val,
                expect_kind,
                expected_output_filename=expected_output_filename,
            )

        def _finish_media_result(
            res_dict: dict[str, Any],
            aid_val: str,
            sid_val: str,
            cli_val: MuseWSSClient | None,
        ) -> dict[str, Any]:
            if expect_kind == "video" or (expect_kind == "image" and auto_delete_chat is True):
                c_del, c_note = _cleanup_video_session(
                    aid_val, sid_val, cli_val, cancel_first=False, max_attempts=3
                )
                res_dict["chat_deleted"] = c_del
                res_dict["chat_delete_note"] = c_note
                res_dict["proxy_shield"] = build_shield_audit(getattr(cli_val, "proxy_url", "") or "")
            return res_dict

        last_err: Exception | None = None
        service_retry_rounds = 0
        max_service_retries = 1
        while True:
            saw_resetting = False
            saw_retryable_no_media = False
            tried: set[str] = set()
            while True:
                remaining = total_deadline - time.time()
                if remaining <= 5.0:
                    last_err = last_err or TimeoutError(f"Media generation timed out after {int(timeout)}s")
                    break
                try:
                    with self._claim_next_candidate(
                        capability, candidates, tried, preferred_account_id=preferred_account_id
                    ) as acc:
                        if acc is None:
                            break
                        aid = acc["id"]
                        tried.add(aid)
                        client = None
                        session_id = ""
                        stream_started = False
                        try:
                            for wss_attempt in range(2):
                                rem_now = total_deadline - time.time()
                                if rem_now <= 5.0:
                                    raise TimeoutError(f"Media generation timed out after {int(timeout)}s")
                                client = self._acquire_client_for_kind(aid, expect_kind)
                                self.db.update_account(aid, last_used_at=time.time(), status="healthy", last_error="")
                                self.db.increment_requests_since_reset(aid)
                                session_id = str(uuid.uuid4())
                                if callable(on_account_selected):
                                    try:
                                        on_account_selected(aid, session_id)
                                    except Exception:
                                        pass
                                req_timeout = _chat_stream_timeout(
                                    items,
                                    bool(getattr(client, "proxy_url", "")),
                                    remaining=rem_now,
                                )
                                try:
                                    stream_started = True
                                    st, raw = client.request(
                                        "POST", "/chat/stream",
                                        {"items": items, "session_id": session_id},
                                        timeout=req_timeout,
                                    )
                                    break
                                except (MuseWSSError, TimeoutError, OSError):
                                    if wss_attempt == 0 and expect_kind != "image" and (total_deadline - time.time()) > 30.0:
                                        # Re-open a fresh WSS tunnel on the exact same pinned proxy before giving up
                                        self.close_account(aid)
                                        stream_started = False
                                        continue
                                    raise
                            if st == 401:
                                stream_started = False
                                raise MuseAuthError("chat.stream returned 401")
                            if st >= 400:
                                raise MuseWSSError(f"chat.stream HTTP {st}: {raw[:200]!r}")

                            max_resumes = 4 if expect_kind != "image" else 1
                            last_sub_err: Exception | None = None
                            stream_media_hints: list[tuple[str, str, str]] = []
                            for sub_attempt in range(max_resumes + 1):
                                stream_rem = max(15.0, total_deadline - time.time())
                                stream_idle = (
                                    min(75.0, stream_rem)
                                    if sub_attempt > 0
                                    else min(effective_idle, stream_rem)
                                )
                                try:
                                    for _, chunk in client.stream_rpc(
                                        "POST", "/chat/subscribe",
                                        {"session_id": session_id},
                                        timeout=stream_rem,
                                        idle_timeout=stream_idle,
                                    ):
                                        txt = chunk.decode("utf-8", errors="replace")
                                        for line in txt.splitlines():
                                            if not line.strip():
                                                continue
                                            try:
                                                ev = json.loads(line)
                                            except json.JSONDecodeError:
                                                logger.debug("generate_media non-JSON subscribe line (acc=%s, sid=%s): %r", aid, session_id, line[:200])
                                                continue
                                            if not isinstance(ev, dict):
                                                logger.debug("generate_media non-dict subscribe event (acc=%s, sid=%s): %r", aid, session_id, ev)
                                                continue
                                            ev_type = ev.get("event")
                                            logger.debug("generate_media subscribe event (acc=%s, sid=%s, kind=%s): %s", aid, session_id, expect_kind, ev_type)
                                            live_cands = _extract_media_candidates_from_event(ev, expect_kind)
                                            if live_cands:
                                                stream_media_hints.extend(live_cands)
                                                if expect_kind == "video" and ev_type == "delta.presentation":
                                                    try:
                                                        res = _invoke_fetch_history(
                                                            client, aid, session_id,
                                                            hints=stream_media_hints,
                                                            wait_s=0.0,
                                                        )
                                                        return _finish_media_result(res, aid, session_id, client)
                                                    except MuseNoMediaError:
                                                        pass
                                            if ev_type == "task.status" and _as_dict(ev.get("payload")).get("status") in ("completed", "failed", "error"):
                                                st_val = _as_dict(ev.get("payload")).get("status")
                                                wait_pres = (
                                                    min(28.0, max(3.0, total_deadline - time.time() - 5.0))
                                                    if (expect_kind == "video" and st_val == "completed")
                                                    else 0.0
                                                )
                                                try:
                                                    res = _invoke_fetch_history(
                                                        client, aid, session_id,
                                                        hints=stream_media_hints,
                                                        wait_s=wait_pres,
                                                        allow_pending=(expect_kind == "video" and st_val == "completed"),
                                                    )
                                                    return _finish_media_result(res, aid, session_id, client)
                                                except MuseMediaPendingError as pend_exc:
                                                    logger.info(
                                                        "generate_media video acknowledged & rendering in background (acc=%s, sid=%s): %s",
                                                        aid, session_id, str(pend_exc)[:120],
                                                    )
                                                    continue

                                    # Subscribe stream ended cleanly (EOF); poll if background video is still rendering
                                    while True:
                                        rem_poll = total_deadline - time.time()
                                        wait_pres = min(28.0, max(3.0, rem_poll - 5.0)) if expect_kind == "video" else 0.0
                                        try:
                                            res = _invoke_fetch_history(
                                                client, aid, session_id,
                                                hints=stream_media_hints,
                                                wait_s=wait_pres,
                                                allow_pending=(expect_kind == "video" and rem_poll > 10.0),
                                            )
                                            return _finish_media_result(res, aid, session_id, client)
                                        except MuseMediaPendingError as pend_exc:
                                            if (total_deadline - time.time()) <= 10.0:
                                                raise MuseNoMediaError(
                                                    f"No {expect_kind} resource produced. Assistant replied: {str(pend_exc)[:320]}",
                                                    assistant_reply=str(pend_exc),
                                                    retryable=True,
                                                    session_done=False,
                                                )
                                            time.sleep(min(3.0, max(0.5, total_deadline - time.time() - 8.0)))
                                except (MuseAuthError, MuseNoMediaError):
                                    raise
                                except (MuseWSSError, TimeoutError, OSError) as sub_exc:
                                    last_sub_err = sub_exc
                                    rem_left = total_deadline - time.time()
                                    if sub_attempt >= max_resumes or rem_left <= 15.0:
                                        raise
                                    logger.warning(
                                        "generate_media subscribe interrupted (acc=%s, sid=%s, resume=%d/%d): %s",
                                        aid, session_id, sub_attempt + 1, max_resumes, sub_exc,
                                    )
                                    self.close_account(aid)
                                    client = self._acquire_client_for_kind(aid, expect_kind)
                                    time.sleep(0.4)
                                    try:
                                        res = _invoke_fetch_history(
                                            client, aid, session_id,
                                            hints=stream_media_hints,
                                            wait_s=0.0,
                                            allow_pending=(expect_kind == "video"),
                                        )
                                        return _finish_media_result(res, aid, session_id, client)
                                    except MuseMediaPendingError as pend_exc:
                                        last_sub_err = pend_exc
                                    except MuseAuthError:
                                        raise
                                    except MuseNoMediaError as hist_exc:
                                        if hist_exc.session_done:
                                            raise
                                        last_sub_err = hist_exc
                                    except (MuseWSSError, TimeoutError, OSError) as hist_exc:
                                        last_sub_err = hist_exc
                                        if "resource produced" not in str(hist_exc):
                                            logger.debug(
                                                "generate_media resume history check not ready/transient (acc=%s, sid=%s): %s",
                                                aid, session_id, hist_exc,
                                            )
                            if last_sub_err is not None:
                                raise last_sub_err
                        except AccountResettingError as exc:
                            logger.info("generate_media skipped resetting account %s (kind=%s): %s", aid, expect_kind, exc)
                            saw_resetting = True
                            last_err = exc
                        except ProxyShieldBlockedError as exc:
                            logger.warning("generate_media blocked by 6-layer Proxy Shield (acc=%s, kind=%s): %s", aid, expect_kind, exc)
                            last_err = exc
                        except MuseAuthError as exc:
                            logger.warning("generate_media auth error (acc=%s, kind=%s): %s", aid, expect_kind, exc)
                            self.close_account(aid)
                            err_msg = _format_transport_error(exc, getattr(client, "proxy_url", "") or (acc.get("effective_proxy_url") or ""))
                            if not self._is_resetting(aid):
                                self.db.update_account(aid, status="expired", last_error=err_msg)
                            last_err = MuseAuthError(err_msg)
                        except MuseNoMediaError as exc:
                            # Cookies and WSS tunnel are healthy; delete failed/no-media video chat session best-effort
                            if expect_kind == "video" and stream_started and session_id:
                                _cleanup_video_session(aid, session_id, client, cancel_first=True, max_attempts=3)
                            logger.warning(
                                "generate_media no %s produced (acc=%s, kind=%s, retryable=%s): %s",
                                expect_kind, aid, expect_kind, exc.retryable, exc,
                            )
                            if exc.retryable:
                                saw_retryable_no_media = True
                            err_msg = _format_transport_error(exc, getattr(client, "proxy_url", "") or (acc.get("effective_proxy_url") or ""))
                            last_err = MuseNoMediaError(
                                err_msg,
                                assistant_reply=exc.assistant_reply,
                                retryable=exc.retryable,
                                session_done=exc.session_done,
                            )
                        except Exception as exc:
                            logger.exception("generate_media failed (acc=%s, kind=%s)", aid, expect_kind)
                            if expect_kind == "video" and stream_started and session_id:
                                try:
                                    _cleanup_video_session(aid, session_id, client, cancel_first=True, max_attempts=2)
                                except Exception:
                                    pass
                            self.close_account(aid)
                            err_msg = _format_transport_error(exc, getattr(client, "proxy_url", "") or (acc.get("effective_proxy_url") or ""))
                            if not self._is_resetting(aid):
                                self.db.update_account(aid, status="cooldown", last_error=err_msg)
                            last_err = MuseWSSError(err_msg)
                except AccountResettingError as exc:
                    saw_resetting = True
                    last_err = exc
                    break

            if saw_resetting and (total_deadline - time.time()) > 5.0 and self.has_resetting_account(capability):
                rem_wait = min(wait_deadline - time.time(), total_deadline - time.time() - 5.0)
                if rem_wait > 0:
                    candidates = self.wait_for_candidate(capability, timeout=rem_wait)
                    continue
            min_retry_budget = 135.0 if expect_kind == "video" else 45.0
            rem_budget = total_deadline - time.time()
            if saw_retryable_no_media and service_retry_rounds < max_service_retries and rem_budget >= min_retry_budget:
                service_retry_rounds += 1
                logger.warning(
                    "generate_media retrying after transient service failure (kind=%s, round=%d/%d, rem=%.1fs)",
                    expect_kind, service_retry_rounds, max_service_retries, rem_budget,
                )
                time.sleep(min(2.0, max(0.2, rem_budget - min_retry_budget)))
                candidates = self.wait_for_candidate(capability, timeout=max(5.0, total_deadline - time.time()))
                continue
            break

        raise MuseWSSError(f"All accounts failed: {last_err}")

    def _extract_latest_assistant_text(self, client: MuseWSSClient, session_id: str) -> str:
        st, body = client.request("GET", f"/chat/history?session_id={session_id}", timeout=20.0)
        if st != 200:
            return ""
        data = _as_dict(json.loads(body.decode("utf-8", errors="replace")))
        events = _as_dict(data.get("result")).get("chat_events") or []
        if not isinstance(events, list):
            return ""
        texts = [
            e.get("display_text", "")
            for e in events
            if isinstance(e, dict)
            and e.get("role") == "assistant"
            and e.get("event_name") == "message.assistant"
            and e.get("display_text")
        ]
        return texts[-1] if texts else ""

    def _fetch_media_from_history(self, client: MuseWSSClient, account_id: str,
                                  session_id: str, expect_kind: str,
                                  expected_output_filename: str | None = None,
                                  stream_hint_paths: list[tuple[str, str, str]] | None = None,
                                  wait_for_presentation_s: float = 0.0,
                                  allow_in_progress_return: bool = False) -> dict[str, Any]:
        safe_expected = os.path.basename((expected_output_filename or "").strip())
        expected_lower = safe_expected.lower()
        media_path = ""
        mime_type = ""
        media_bytes = b""
        dl_st = 0
        raw_txt = ""
        events: list[dict[str, Any]] = []
        last_assistant_txt = ""
        terminal_no_media = False

        def _is_match(k: str, m: str, p: str) -> bool:
            kl = (k or "").lower()
            ml = (m or "").lower()
            pl = (p or "").lower()
            if expect_kind == "audio":
                return (
                    "audio" in kl
                    or ml.startswith("audio/")
                    or any(pl.endswith(ext) for ext in (".mp3", ".wav", ".ogg", ".m4a"))
                )
            if expect_kind == "video":
                return (
                    "video" in kl
                    or ml.startswith("video/")
                    or any(pl.endswith(ext) for ext in (".mp4", ".webm", ".mov"))
                )
            if expect_kind == "image":
                return (
                    "image" in kl
                    or ml.startswith("image/")
                    or any(pl.endswith(ext) for ext in (".png", ".jpg", ".jpeg", ".webp"))
                )
            return expect_kind in kl

        def _is_expected_file(p: str) -> bool:
            if not expected_lower:
                return False
            return os.path.basename(p).lower() == expected_lower

        def _pick_best_candidate(cands: list[tuple[str, str, str]]) -> tuple[str, str]:
            first_match_p = ""
            first_match_m = ""
            fb_p = ""
            fb_m = ""
            for k, p_clean, m in cands:
                if not p_clean:
                    continue
                if _is_expected_file(p_clean):
                    return p_clean, m
                if _is_match(k, m, p_clean) and not first_match_p:
                    first_match_p, first_match_m = p_clean, m
                elif not fb_p:
                    fb_p, fb_m = p_clean, m
            if first_match_p:
                return first_match_p, first_match_m
            return fb_p, fb_m

        # 0. Fast-path: download directly if /chat/subscribe already delivered a delta.presentation media hint
        if stream_hint_paths:
            hint_p, hint_m = _pick_best_candidate(list(reversed(stream_hint_paths)))
            if hint_p:
                dl_st, cand_bytes = client.request("GET", f"/media/raw/{hint_p}", timeout=120.0)
                if dl_st == 200 and cand_bytes:
                    media_path, mime_type, media_bytes = hint_p, hint_m, cand_bytes

        pres_deadline = time.time() + max(0.0, float(wait_for_presentation_s or 0.0))
        attempt = 0
        while not media_bytes:
            st, body = client.request("GET", f"/chat/history?session_id={session_id}", timeout=20.0)
            if st != 200:
                raise MuseWSSError(f"GET /chat/history returned {st}")
            raw_txt = body.decode("utf-8", errors="replace")
            data = _as_dict(json.loads(raw_txt))
            events = _as_dict(data.get("result")).get("chat_events") or []
            if not isinstance(events, list):
                events = []
            logger.debug(
                "history fetch (acc=%s, sid=%s, kind=%s, attempt=%d, events=%d)",
                account_id, session_id, expect_kind, attempt + 1, len(events),
            )

            all_cands: list[tuple[str, str, str]] = []
            for ev in reversed(events):
                if not isinstance(ev, dict):
                    continue
                all_cands.extend(_extract_media_candidates_from_event(ev, expect_kind))

            media_path, mime_type = _pick_best_candidate(all_cands)

            if media_path:
                dl_st, cand_bytes = client.request("GET", f"/media/raw/{media_path}", timeout=120.0)
                if dl_st == 200 and cand_bytes:
                    media_bytes = cand_bytes
                    break

            if expect_kind == "audio" and safe_expected and not media_bytes:
                for direct_path in (
                    f"workspace/your_files/{safe_expected}",
                    f"your_files/{safe_expected}",
                ):
                    d_st, d_bytes = client.request("GET", f"/media/raw/{direct_path}", timeout=120.0)
                    if d_st == 200 and d_bytes:
                        logger.info(
                            "Direct audio download fallback succeeded (acc=%s, sid=%s, path=%s, bytes=%d)",
                            account_id, session_id, direct_path, len(d_bytes),
                        )
                        media_path = direct_path
                        media_bytes = d_bytes
                        mime_type = "audio/wav" if expected_lower.endswith(".wav") else "audio/mpeg"
                        break
                if media_bytes:
                    break

            reply_state = "unknown"
            if not media_path:
                last_assistant_txt, reply_state = _classify_assistant_reply_from_events(events)
                if reply_state == "error":
                    terminal_no_media = True
                    break
                if reply_state == "in_progress" and allow_in_progress_return:
                    raise MuseMediaPendingError(last_assistant_txt or "Muse video generation still in progress")

            attempt += 1
            now = time.time()
            # When Muse announced video delivery (e.g. "Đây Daniel, video... 1280×720"),
            # wait longer for the separate delta.presentation event to flush to /chat/history.
            if expect_kind == "video" and reply_state == "delivery" and now < pres_deadline:
                time.sleep(min(1.2, max(0.3, pres_deadline - now)))
                continue
            if attempt >= 3:
                break
            time.sleep(0.8)

        if not media_bytes:
            if not media_path:
                ev_summary = [
                    (
                        ev.get("event_name"),
                        len(ev.get("resources") or []),
                        list(_as_dict(_as_dict(ev.get("payload")).get("data")).keys()),
                    )
                    for ev in events[-6:]
                    if isinstance(ev, dict)
                ]
                logger.warning(
                    "No %s resource produced (acc=%s, sid=%s, events=%s). Raw history snippet: %s",
                    expect_kind, account_id, session_id, ev_summary, raw_txt[:1000],
                )
                assistant_txt = last_assistant_txt or self._extract_latest_assistant_text(client, session_id)
                retryable = _is_retryable_generation_failure(assistant_txt)
                raise MuseNoMediaError(
                    f"No {expect_kind} resource produced. Assistant replied: {assistant_txt[:320]}",
                    assistant_reply=assistant_txt,
                    retryable=retryable,
                    session_done=bool(terminal_no_media or retryable),
                )
            raise MuseWSSError(f"Failed to download /media/raw/{media_path}: status={dl_st}")

        default_ext = ".mp3" if expect_kind == "audio" else (".mp4" if expect_kind == "video" else ".png")
        ext = os.path.splitext(media_path)[1] or default_ext
        prefix = "aud" if expect_kind == "audio" else expect_kind[:3]
        filename = f"{prefix}_{secrets.token_hex(6)}{ext}"
        out_path = os.path.join(self.cfg.media_dir, filename)
        with open(out_path, "wb") as f:
            f.write(media_bytes)

        default_mime = "audio/mpeg" if expect_kind == "audio" else ("video/mp4" if expect_kind == "video" else "image/png")
        return {
            "account_id": account_id,
            "session_id": session_id,
            "filename": filename,
            "mime_type": mime_type or default_mime,
            "size_bytes": len(media_bytes),
        }
