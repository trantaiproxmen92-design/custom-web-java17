"""Tests for 6-Layer Proxy Shield protection on cookie-based Muse video generation."""
from __future__ import annotations

import json
import os
import socket
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import patch

import requests

BACKEND_DIR = Path(__file__).resolve().parents[1]
if str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))

from config import Config
from db import Database
import muse_wss
from services import proxy_shield_bridge as bridge
from services.wss_pool import ProxyShieldBlockedError, WSSPool


def _write_shield_state(path: Path, settings: dict, scan_cache: list[dict]) -> None:
    payload = {"settings": settings, "scanCache": scan_cache}
    path.write_text(json.dumps(payload), encoding="utf-8")


class ProxyShieldBridgeTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.state_file = Path(self.tmp.name) / "proxy_shield.json"
        self.prev_env = os.environ.get("PROXY_SHIELD_STATE_FILE")
        os.environ["PROXY_SHIELD_STATE_FILE"] = str(self.state_file)
        bridge.reset_cache_for_test()

    def tearDown(self) -> None:
        if self.prev_env is None:
            os.environ.pop("PROXY_SHIELD_STATE_FILE", None)
        else:
            os.environ["PROXY_SHIELD_STATE_FILE"] = self.prev_env
        bridge.reset_cache_for_test()
        self.tmp.cleanup()

    def test_remote_dns_auto_upgrade_for_requests_and_websocket(self) -> None:
        self.assertEqual(
            bridge.normalize_remote_dns_proxy_url("socks5://u:p@1.2.3.4:1080"),
            "socks5h://u:p@1.2.3.4:1080",
        )
        self.assertEqual(
            bridge.normalize_remote_dns_proxy_url("socks4://1.2.3.4:1080"),
            "socks4a://1.2.3.4:1080",
        )
        rp = muse_wss.requests_proxies("socks5://u:p@1.2.3.4:1080")
        assert rp is not None
        self.assertEqual(rp["https"], "socks5h://u:p@1.2.3.4:1080")

        ws_kw = muse_wss.websocket_proxy_kwargs("socks5://u:p@1.2.3.4:1080")
        self.assertEqual(ws_kw["proxy_type"], "socks5h")
        ws_kw4 = muse_wss.websocket_proxy_kwargs("socks4://1.2.3.4:1080")
        self.assertEqual(ws_kw4["proxy_type"], "socks4a")

    def test_geo_aligned_headers_and_rpc_locale(self) -> None:
        _write_shield_state(
            self.state_file,
            {"gatekeeperMode": "region_clean", "allowedCountries": "US,CA", "killSwitch": True, "spoofLanguage": True},
            [
                {
                    "key": "http://u:p@116.118.3.19:31443",
                    "ok": True,
                    "latencyMs": 420,
                    "geo": {
                        "ip": "205.185.192.19",
                        "countryCode": "CA",
                        "rdapCountry": "CA",
                        "edgeCountry": "CA",
                        "timezone": "America/Toronto",
                        "locale": "en-CA",
                        "acceptLanguage": "en-CA,en;q=0.9,fr-CA;q=0.8",
                        "ipType": "residential",
                        "riskLevel": "low",
                        "riskFlags": [],
                    },
                }
            ],
        )
        hdrs = bridge.build_shielded_headers("http://u:p@116.118.3.19:31443")
        self.assertEqual(hdrs["Accept-Language"], "en-CA,en;q=0.9,fr-CA;q=0.8")
        self.assertIn("Chrome/135.0.0.0", hdrs["User-Agent"])
        self.assertIn('"135"', hdrs["sec-ch-ua"])
        self.assertEqual(bridge.get_rpc_locale("http://u:p@116.118.3.19:31443"), "en-CA")

        ws_hdrs = bridge.build_wss_handshake_headers("hatch_sess=abc", "http://u:p@116.118.3.19:31443")
        self.assertTrue(any("Accept-Language: en-CA,en;q=0.9,fr-CA;q=0.8" == h for h in ws_hdrs))
        self.assertTrue(any("Chrome/135.0.0.0" in h for h in ws_hdrs))

        audit = bridge.build_shield_audit("http://u:p@116.118.3.19:31443")
        self.assertEqual(audit["layers"], "6/6")
        self.assertTrue(audit["gatekeeperPassed"])
        self.assertEqual(audit["country"], "CA")
        self.assertEqual(audit["rdapCountry"], "CA")
        self.assertEqual(audit["edgeCountry"], "CA")
        self.assertTrue(audit["remoteDns"])
        self.assertTrue(audit["webrtcZeroUdp"])

    def test_kill_switch_and_gatekeeper_block_unsafe_cookie_video(self) -> None:
        _write_shield_state(
            self.state_file,
            {
                "gatekeeperMode": "region_clean",
                "allowedCountries": "US,CA",
                "maxLatencyMs": 3500,
                "killSwitch": True,
            },
            [
                {
                    "key": "http://bad-rdap:8080",
                    "ok": True,
                    "latencyMs": 300,
                    "geo": {
                        "ip": "45.10.20.30",
                        "countryCode": "US",
                        "rdapCountry": "VN",
                        "edgeCountry": "US",
                        "ipType": "hosting",
                        "riskLevel": "high",
                        "riskFlags": ["rdap_vn_registrant", "rdap_country_mismatch"],
                    },
                },
                {
                    "key": "http://bad-edge:8080",
                    "ok": True,
                    "latencyMs": 300,
                    "geo": {
                        "ip": "45.10.20.31",
                        "countryCode": "US",
                        "rdapCountry": "US",
                        "edgeCountry": "SG",
                        "ipType": "residential",
                        "riskLevel": "medium",
                        "riskFlags": ["edge_country_mismatch"],
                    },
                },
                {
                    "key": "http://clean-us:8080",
                    "ok": True,
                    "latencyMs": 280,
                    "geo": {
                        "ip": "73.15.20.1",
                        "countryCode": "US",
                        "rdapCountry": "US",
                        "edgeCountry": "US",
                        "locale": "en-US",
                        "acceptLanguage": "en-US,en;q=0.9",
                        "ipType": "residential",
                        "riskLevel": "low",
                        "riskFlags": [],
                    },
                },
            ],
        )

        # 1. Direct (no proxy) video MUST be blocked by Kill-Switch
        ok_direct, err_direct = bridge.check_cookie_video_shield("", "video")
        self.assertFalse(ok_direct)
        self.assertIn("Kill-Switch", err_direct)

        # 2. Direct image is NOT blocked (image remains direct)
        ok_img, _ = bridge.check_cookie_video_shield("", "image")
        self.assertTrue(ok_img)

        # 3. RDAP=VN proxy blocked by Gatekeeper
        ok_rdap, err_rdap = bridge.check_cookie_video_shield("http://bad-rdap:8080", "video")
        self.assertFalse(ok_rdap)
        self.assertIn("RDAP=VN", err_rdap)

        # 4. CF Edge mismatch proxy blocked by Gatekeeper
        ok_edge, err_edge = bridge.check_cookie_video_shield("http://bad-edge:8080", "video")
        self.assertFalse(ok_edge)
        self.assertIn("CF Edge", err_edge)

        # 5. Clean US proxy passes
        ok_clean, err_clean = bridge.check_cookie_video_shield("http://clean-us:8080", "video")
        self.assertTrue(ok_clean, err_clean)

    def test_wss_pool_enforces_6layer_fail_closed_for_video(self) -> None:
        _write_shield_state(
            self.state_file,
            {"gatekeeperMode": "region_clean", "allowedCountries": "US,CA", "killSwitch": True},
            [
                {
                    "key": "http://vn-proxy:8080",
                    "ok": True,
                    "latencyMs": 120,
                    "geo": {
                        "ip": "113.160.1.1",
                        "countryCode": "VN",
                        "rdapCountry": "VN",
                        "edgeCountry": "VN",
                        "ipType": "residential",
                        "riskLevel": "low",
                        "riskFlags": [],
                    },
                }
            ],
        )
        cfg = Config(data_dir=self.tmp.name)
        os.makedirs(cfg.media_dir, exist_ok=True)
        db = Database(cfg)
        pool = WSSPool(cfg, db)
        try:
            db.create_account(
                "acc_noproxy",
                "no-proxy-acc",
                {"hatch_sess": "dummy"},
                supported_models=["chat", "image", "video"],
            )
            db.update_account("acc_noproxy", status="healthy", enabled=1)

            db.create_proxy("prx_vn", "http://vn-proxy:8080", "http")
            db.create_account(
                "acc_vnproxy",
                "vn-proxy-acc",
                {"hatch_sess": "dummy"},
                proxy_id="prx_vn",
                supported_models=["chat", "image", "video"],
            )
            db.update_account("acc_vnproxy", status="healthy", enabled=1)

            with patch.object(muse_wss.MuseWSSClient, "connect") as mock_connect:
                with self.assertRaises(ProxyShieldBlockedError) as ctx1:
                    pool._acquire_client_for_kind("acc_noproxy", "video")
                self.assertIn("Kill-Switch", str(ctx1.exception))

                with self.assertRaises(ProxyShieldBlockedError) as ctx2:
                    pool._acquire_client_for_kind("acc_vnproxy", "video")
                self.assertIn("Gatekeeper", str(ctx2.exception))

                # MUST NEVER attempt socket/bootstrap connect when blocked!
                mock_connect.assert_not_called()
        finally:
            pool.close_all()
            db.close()

    def test_http_103_early_hints_skipped_cleanly_to_200(self) -> None:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.bind(("127.0.0.1", 0))
        srv.listen(1)
        port = srv.getsockname()[1]

        def _serve() -> None:
            conn, _ = srv.accept()
            try:
                conn.recv(4096)
                payload = (
                    b"HTTP/1.1 103 Early Hints\r\n"
                    b"Link: </_next/static/app.js>; rel=preload; as=script\r\n\r\n"
                    b"HTTP/1.1 200 OK\r\n"
                    b"Content-Type: text/plain\r\n"
                    b"Content-Length: 11\r\n"
                    b"Connection: close\r\n\r\n"
                    b"BOOTSTRAPOK"
                )
                conn.sendall(payload)
            finally:
                conn.close()
                srv.close()

        t = threading.Thread(target=_serve, daemon=True)
        t.start()
        r = requests.get(f"http://127.0.0.1:{port}/thread/new", timeout=5.0)
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.text, "BOOTSTRAPOK")

    def test_video_waits_for_delayed_delta_presentation_after_delivery_text(self) -> None:
        cfg = Config(data_dir=self.tmp.name)
        os.makedirs(cfg.media_dir, exist_ok=True)
        db = Database(cfg)
        pool = WSSPool(cfg, db)
        try:
            acc = db.create_account("acc_v1", "v1", {"hatch_sess": "x"}, supported_models=["video"])
            db.update_account(acc["id"], status="healthy", enabled=1)

            hist_calls = {"n": 0}
            deleted = {"n": 0}

            class DelayedPresClient:
                proxy_url = "http://clean-us:8080"
                _connected = True

                def request(self, verb, path, body_dict=None, **_kw):
                    if path == "/chat/stream":
                        return 200, b"{}"
                    if path.startswith("/chat/history"):
                        hist_calls["n"] += 1
                        events = [
                            {
                                "role": "assistant",
                                "event_name": "message.assistant",
                                "display_text": "Đây Daniel, video mèo cam lông xù **8 giây, 1280×720 (16:9 ngang)** có âm thanh.",
                                "resources": [],
                                "payload": {
                                    "status": "completed",
                                    "metadata": {"message_kind": "message"},
                                },
                            }
                        ]
                        if hist_calls["n"] >= 4:
                            events.append(
                                {
                                    "role": "assistant",
                                    "event_name": "delta.presentation",
                                    "resources": [],
                                    "payload": {
                                        "data": {
                                            "videos": [
                                                {
                                                    "mime": "video/mp4",
                                                    "path": "sandbox://workspace/video-projects/abc/cat-final.mp4",
                                                }
                                            ]
                                        }
                                    },
                                }
                            )
                        return 200, json.dumps({"result": {"chat_events": events}}).encode("utf-8")
                    if path == "/media/raw/workspace/video-projects/abc/cat-final.mp4":
                        return 200, b"\x00\x00\x00\x18ftypmp42CATVIDEO"
                    if path == "/session/delete":
                        deleted["n"] += 1
                        return 200, b'{"deleted":true}'
                    return 404, b"{}"

                def stream_rpc(self, _verb, _path, _body=None, **_kw):
                    yield 200, (json.dumps({"event": "task.status", "payload": {"status": "completed"}}) + "\n").encode("utf-8")

                def close(self):
                    self._connected = False

            cli = DelayedPresClient()
            pool._acquire_client_for_kind = lambda _aid, _kind: cli  # type: ignore[method-assign]
            with patch("services.wss_pool.time.sleep", return_value=None):
                res = pool.generate_media("Cat video", expect_kind="video", timeout=120.0)
            self.assertEqual(hist_calls["n"], 4)
            self.assertEqual(deleted["n"], 1)
            self.assertTrue(os.path.isfile(os.path.join(cfg.media_dir, res["filename"])))
        finally:
            pool.close_all()
            db.close()

    def test_video_waits_past_in_progress_ack_for_background_delivery(self) -> None:
        cfg = Config(data_dir=self.tmp.name)
        os.makedirs(cfg.media_dir, exist_ok=True)
        db = Database(cfg)
        pool = WSSPool(cfg, db)
        try:
            acc = db.create_account("acc_v2", "v2", {"hatch_sess": "x"}, supported_models=["video"])
            db.update_account(acc["id"], status="healthy", enabled=1)

            hist_calls = {"n": 0}

            class AsyncSubagentClient:
                proxy_url = "http://clean-us:8080"
                _connected = True

                def request(self, verb, path, body_dict=None, **_kw):
                    if path == "/chat/stream":
                        return 200, b"{}"
                    if path.startswith("/chat/history"):
                        hist_calls["n"] += 1
                        if hist_calls["n"] == 1:
                            events = [
                                {
                                    "role": "assistant",
                                    "event_name": "message.assistant",
                                    "display_text": "Đang tạo video con mèo cam 8 giây, 16:9 cho bạn đây.",
                                    "resources": [],
                                    "payload": {"status": "completed", "metadata": {"message_kind": "message"}},
                                }
                            ]
                        else:
                            events = [
                                {
                                    "role": "assistant",
                                    "event_name": "delta.presentation",
                                    "resources": [],
                                    "payload": {
                                        "fallback_text": "![Video](sandbox://workspace/video-projects/xyz/bg-final.mp4)"
                                    },
                                }
                            ]
                        return 200, json.dumps({"result": {"chat_events": events}}).encode("utf-8")
                    if path == "/media/raw/workspace/video-projects/xyz/bg-final.mp4":
                        return 200, b"\x00\x00\x00\x18ftypmp42BGVIDEO"
                    if path == "/session/delete":
                        return 200, b'{"deleted":true}'
                    return 404, b"{}"

                def stream_rpc(self, _verb, _path, _body=None, **_kw):
                    yield 200, (json.dumps({"event": "task.status", "payload": {"status": "completed"}}) + "\n").encode("utf-8")
                    yield 200, (json.dumps({"event": "task.status", "payload": {"status": "completed"}}) + "\n").encode("utf-8")

                def close(self):
                    self._connected = False

            cli = AsyncSubagentClient()
            pool._acquire_client_for_kind = lambda _aid, _kind: cli  # type: ignore[method-assign]
            with patch("services.wss_pool.time.sleep", return_value=None):
                res = pool.generate_media("Background cat video", expect_kind="video", timeout=120.0)
            self.assertEqual(hist_calls["n"], 2)
            self.assertTrue(os.path.isfile(os.path.join(cfg.media_dir, res["filename"])))
        finally:
            pool.close_all()
            db.close()


if __name__ == "__main__":
    unittest.main()
