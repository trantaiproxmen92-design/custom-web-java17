"""Tests for Proxy Enable/Disable toggle (PATCH /admin/proxies/{id})."""
from __future__ import annotations

import asyncio
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock

from fastapi import FastAPI

from config import Config
from db import Database
from routers.accounts import router as accounts_router
from routers.proxies import router as proxies_router


async def _call_asgi(app: FastAPI, method: str, path: str, body: dict | None = None) -> tuple[int, dict]:
    raw = json.dumps(body).encode("utf-8") if body is not None else b""
    headers = [(b"content-type", b"application/json"), (b"content-length", str(len(raw)).encode())]
    scope = {
        "type": "http",
        "asgi": {"version": "3.0"},
        "http_version": "1.1",
        "method": method.upper(),
        "scheme": "http",
        "path": path,
        "raw_path": path.encode("utf-8"),
        "query_string": b"",
        "headers": headers,
        "client": ("127.0.0.1", 12345),
        "server": ("127.0.0.1", 8000),
    }
    sent = False

    async def receive():
        nonlocal sent
        if not sent:
            sent = True
            return {"type": "http.request", "body": raw, "more_body": False}
        return {"type": "http.disconnect"}

    status_code = 500
    chunks: list[bytes] = []

    async def send(msg):
        nonlocal status_code
        if msg["type"] == "http.response.start":
            status_code = msg["status"]
        elif msg["type"] == "http.response.body":
            chunks.append(msg.get("body") or b"")

    await app(scope, receive, send)
    txt = b"".join(chunks).decode("utf-8", "replace")
    return status_code, (json.loads(txt) if txt else {})


class ProxyToggleDisableTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        cfg = Config(data_dir=self._tmp.name)
        self.db = Database(cfg)

        self.pool = MagicMock()
        self.pool.is_connected.return_value = False
        self.pool.test_account.return_value = {"ok": False, "error": "mock"}

        self.app = FastAPI()
        self.app.state.db = self.db
        self.app.state.cfg = cfg
        self.app.state.wss_pool = self.pool
        self.app.include_router(proxies_router)
        self.app.include_router(accounts_router)

    def tearDown(self) -> None:
        self.db.close()
        self._tmp.cleanup()

    def test_disable_proxy_detaches_accounts_and_blocks_selection(self) -> None:
        # 1. Import proxy -> enabled=True by default
        st, imp = asyncio.run(_call_asgi(self.app, "POST", "/admin/proxies/import", {
            "proxies_text": "http://user:pass@1.2.3.4:8080\nhttp://user:pass@5.6.7.8:8080"
        }))
        self.assertEqual(st, 201)
        self.assertEqual(len(imp["proxies"]), 2)
        p1 = imp["proxies"][0]
        self.assertTrue(p1["enabled"])

        # 2. Attach account to p1
        acc = self.db.create_account("acc_1", "Acc 1", {"session": "abc"}, proxy_id=p1["id"])
        self.assertEqual(acc["proxy_id"], p1["id"])

        # 3. Disable p1 via PATCH -> enabled=False, account detached & WSS client closed
        st, patched = asyncio.run(_call_asgi(self.app, "PATCH", f"/admin/proxies/{p1['id']}", {"enabled": False}))
        self.assertEqual(st, 200)
        self.assertFalse(patched["proxy"]["enabled"])
        self.assertEqual(patched["detached_accounts"], 1)
        self.pool.close_account.assert_called_with("acc_1")
        acc_after = self.db.get_account("acc_1")
        self.assertIsNone(acc_after["proxy_id"])
        self.assertEqual(acc_after["effective_proxy_url"], "")

        # 4. Attempting to assign disabled p1 to account via PATCH -> HTTP 400
        st, err = asyncio.run(_call_asgi(self.app, "PATCH", "/admin/accounts/acc_1", {"proxy_id": p1["id"]}))
        self.assertEqual(st, 400)
        self.assertIn("tắt", err["detail"])

        # 5. Re-enable p1 -> can assign again!
        st, reen = asyncio.run(_call_asgi(self.app, "PATCH", f"/admin/proxies/{p1['id']}", {"enabled": True}))
        self.assertEqual(st, 200)
        self.assertTrue(reen["proxy"]["enabled"])

        st, ok_assign = asyncio.run(_call_asgi(self.app, "PATCH", "/admin/accounts/acc_1", {"proxy_id": p1["id"]}))
        self.assertEqual(st, 200)
        self.assertEqual(ok_assign["account"]["proxy_id"], p1["id"])


if __name__ == "__main__":
    unittest.main()
