"""Unit tests for account test/test-all/keepalive quota refresh, proxy export, and dashboard counts."""
from __future__ import annotations

import asyncio
import concurrent.futures
import json
import os
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

_BACKEND_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _BACKEND_DIR not in sys.path:
    sys.path.insert(0, _BACKEND_DIR)

from config import Config
from db import Database
from main import app
from services.wss_pool import WSSPool
from tests.test_account_supported_models import call_asgi


class _FakeKeepAlive:
    def __init__(self, db: Database):
        self.db = db

    def run_one(self, account_id: str) -> dict:
        acc = self.db.get_account(account_id)
        if not acc:
            return {"ok": False, "account_id": account_id, "status": "unknown", "error": "Not found"}
        self.db.update_account(account_id, status="healthy", last_keepalive_at=1700000000.0, last_error="")
        return {"ok": True, "account_id": account_id, "status": "healthy"}

    def run_all(self) -> list[dict]:
        return [self.run_one(a["id"]) for a in self.db.list_accounts() if a["enabled"]]


class TestRuntimeAccountsProxiesDashboard(unittest.TestCase):
    def setUp(self):
        self._tmpdir = tempfile.TemporaryDirectory()
        self.cfg = Config(project_root=self._tmpdir.name, data_dir=self._tmpdir.name, initial_api_key="m2a_rt_key")
        self.db = Database(self.cfg)
        self.pool = WSSPool(self.cfg, self.db)
        self.ka = _FakeKeepAlive(self.db)

        self._orig_cfg = getattr(app.state, "cfg", None)
        self._orig_db = getattr(app.state, "db", None)
        self._orig_pool = getattr(app.state, "wss_pool", None)
        self._orig_ka = getattr(app.state, "keepalive", None)

        app.state.cfg = self.cfg
        app.state.db = self.db
        app.state.wss_pool = self.pool
        app.state.keepalive = self.ka

        self.db.create_proxy("prx_1", "http://user:pass@1.2.3.4:8080", "http")
        self.db.update_proxy("prx_1", status="alive", latency_ms=55)
        self.acc_on = self.db.create_account(
            account_id="acc_on",
            label="Enabled Acc",
            cookies={"hatch_sess": "s1"},
            proxy_id="prx_1",
            enabled=True,
            status="healthy",
        )
        self.acc_off = self.db.create_account(
            account_id="acc_off",
            label="Disabled Acc",
            cookies={"hatch_sess": "s2"},
            enabled=False,
            status="healthy",
        )

    def tearDown(self):
        app.state.cfg = self._orig_cfg
        app.state.db = self._orig_db
        app.state.wss_pool = self._orig_pool
        app.state.keepalive = self._orig_ka
        self.db.close()
        self._tmpdir.cleanup()

    def test_test_and_keepalive_refresh_quota_and_return_account(self):
        async def _run():
            with (
                patch.object(self.pool, "test_account", return_value={"ok": True, "status": "healthy"}) as mock_test,
                patch("routers.accounts.fetch_quota_http", return_value={"weekly_pct": 12, "five_hour_pct": 4}),
            ):
                st, _, raw = await call_asgi(app, "POST", "/admin/accounts/acc_on/test")
                self.assertEqual(st, 200)
                body = json.loads(raw)
                self.assertTrue(body["ok"])
                self.assertEqual(body["account"]["id"], "acc_on")
                self.assertEqual(body["account"]["quota"]["weekly_pct"], 12)

                st, _, raw = await call_asgi(app, "POST", "/admin/accounts/test-all")
                self.assertEqual(st, 200)
                batch = json.loads(raw)
                self.assertEqual(len(batch["results"]), 1)
                self.assertEqual(batch["results"][0]["account"]["id"], "acc_on")
                self.assertGreaterEqual(mock_test.call_count, 2)

            with patch("routers.accounts.fetch_quota_http", return_value={"weekly_pct": 25, "five_hour_pct": 9}):
                st, _, raw = await call_asgi(app, "POST", "/admin/accounts/acc_on/keepalive")
                self.assertEqual(st, 200)
                ka_one = json.loads(raw)
                self.assertTrue(ka_one["ok"])
                self.assertEqual(ka_one["account"]["quota"]["weekly_pct"], 25)
                self.assertEqual(ka_one["account"]["last_keepalive_at"], 1700000000.0)

                st, _, raw = await call_asgi(app, "POST", "/admin/accounts/keepalive")
                self.assertEqual(st, 200)
                ka_all = json.loads(raw)
                self.assertEqual(len(ka_all["results"]), 1)
                self.assertEqual(ka_all["results"][0]["account"]["id"], "acc_on")

        asyncio.run(_run())

    def test_proxies_export_and_dashboard_counts(self):
        async def _run():
            st, _, raw = await call_asgi(app, "GET", "/admin/proxies/export")
            self.assertEqual(st, 200)
            exp = json.loads(raw)
            self.assertEqual(len(exp["proxies"]), 1)
            self.assertEqual(exp["proxies"][0]["proxy_url"], "http://user:pass@1.2.3.4:8080")

            class _DummyCleanup:
                last_run_at = 0
                last_freed_bytes = 0

                def storage_usage_bytes(self):
                    return 0

            orig_cleanup = getattr(app.state, "cleanup", None)
            app.state.cleanup = _DummyCleanup()
            try:
                st, _, raw = await call_asgi(app, "GET", "/admin/dashboard")
                self.assertEqual(st, 200)
                dash = json.loads(raw)
                self.assertEqual(dash["total_accounts"], 2)
                self.assertEqual(dash["enabled_accounts"], 1)
                self.assertEqual(dash["healthy_accounts"], 1)
                self.assertEqual(dash["proxies"]["total"], 1)
                self.assertEqual(dash["proxies"]["alive"], 1)
                self.assertEqual(dash["tasks"]["total"], 0)
            finally:
                app.state.cleanup = orig_cleanup

        asyncio.run(_run())

    def test_parallel_free_image_accounts_and_no_proxy_for_images(self):
        # Add 2 more enabled healthy accounts (3 total enabled accounts, plus acc_off disabled)
        self.db.create_proxy("prx_2", "http://user:pass@5.6.7.8:8080", "http")
        self.db.update_proxy("prx_2", status="alive", latency_ms=20)
        self.db.create_account(
            account_id="acc_2",
            label="Acc 2",
            cookies={"hatch_sess": "s3"},
            proxy_id="prx_2",
            enabled=True,
            status="healthy",
        )
        self.db.create_account(
            account_id="acc_3",
            label="Acc 3",
            cookies={"hatch_sess": "s4"},
            enabled=True,
            status="healthy",
        )

        # 1. Verify get_direct_client never forwards account proxy_url for images, while get_client keeps proxy for video
        recorded_proxies: list[tuple[str, str]] = []

        class _MockWSSClient:
            def __init__(self, cookies, proxy_url=""):
                self.cookies = cookies
                self.proxy_url = proxy_url
                self.is_connected = False
                self.vm_name = "mock-vm"
                self._sid = None
                recorded_proxies.append((cookies.get("hatch_sess", ""), proxy_url))

            def connect(self, timeout=25.0):
                self.is_connected = True

            def close(self):
                self.is_connected = False

            def request(self, method, path, payload=None, timeout=30.0):
                if path == "/chat/stream":
                    time.sleep(0.15)  # hold slot briefly so 3 workers overlap in flight
                    return 200, b"{}"
                if path.startswith("/chat/history"):
                    return 200, json.dumps({
                        "result": {
                            "chat_events": [{
                                "role": "assistant",
                                "event_name": "message.assistant",
                                "resources": [{
                                    "kind": "image",
                                    "mime_type": "image/png",
                                    "metadata": {"path": "/workspace/your_files/img.png"},
                                }],
                            }]
                        }
                    }).encode()
                if path.startswith("/media/raw/"):
                    return 200, b"\x89PNG\r\n\x1a\nMOCK"
                return 200, b"{}"

            def stream_rpc(self, method, path, payload=None, timeout=30.0, idle_timeout=None):
                yield 200, json.dumps({"event": "task.status", "payload": {"status": "completed"}}).encode()

        with patch("services.wss_pool.MuseWSSClient", _MockWSSClient):
            selected_accounts: list[str] = []
            selected_lock = threading.Lock()

            def _on_sel(aid: str, sid: str) -> None:
                with selected_lock:
                    selected_accounts.append(aid)

            def _run_one(i: int):
                res = self.pool.generate_media(
                    f"prompt {i}",
                    expect_kind="image",
                    on_account_selected=_on_sel,
                )
                return res["account_id"]

            with concurrent.futures.ThreadPoolExecutor(max_workers=3) as ex:
                used = list(ex.map(_run_one, range(3)))

            # Every free account (acc_on, acc_2, acc_3) was claimed cleanly & all image tunnels bypassed proxy!
            self.assertEqual(set(used), {"acc_on", "acc_2", "acc_3"})
            self.assertTrue(all(proxy == "" for _, proxy in recorded_proxies), f"Image used proxy: {recorded_proxies}")

            # Verify proxied client (e.g. for video) still uses effective_proxy_url when requested
            recorded_proxies.clear()
            vid_client = self.pool.get_client("acc_on")
            self.assertEqual(vid_client.proxy_url, "http://user:pass@1.2.3.4:8080")
            self.pool.close_all()


if __name__ == "__main__":
    unittest.main()
