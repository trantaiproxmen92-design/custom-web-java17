"""Tests for automatic deletion of Muse video chat sessions after response/error."""
from __future__ import annotations

import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any

BACKEND_DIR = Path(__file__).resolve().parents[1]
if str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))

from config import Config
from db import Database
from services.wss_pool import WSSPool


class FakeWSSClient:
    """Deterministic in-memory MuseWSSClient stub for unit testing video chat cleanup."""

    def __init__(self, handler):
        self.handler = handler
        self._connected = True
        self.proxy_url = ""
        self.calls: list[tuple[str, str, Any]] = []

    def request(self, verb: str, path: str, body_dict: dict[str, Any] | None = None,
                service: int = 0, timeout: float = 60.0) -> tuple[int, bytes]:
        self.calls.append((verb, path, body_dict))
        return self.handler(verb, path, body_dict)

    def stream_rpc(self, verb: str, path: str, body_dict: dict[str, Any] | None = None,
                   service: int = 0, timeout: float = 210.0, idle_timeout: float | None = None):
        self.calls.append((verb, path, body_dict))
        yield 200, (json.dumps({"event": "task.status", "payload": {"status": "completed"}}) + "\n").encode("utf-8")

    def close(self) -> None:
        self._connected = False


class VideoChatAutoDeleteTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.cfg = Config(data_dir=self.tmp.name)
        os.makedirs(self.cfg.media_dir, exist_ok=True)
        self.db = Database(self.cfg)
        self.acc = self.db.create_account(
            "acc_vid_test_1",
            "test-video-acc",
            {"hatch_sess": "dummy", "hatch_vml": "dummy"},
            supported_models=["chat", "image", "video", "speech"],
        )
        self.db.update_account(self.acc["id"], status="healthy", enabled=1)
        self.pool = WSSPool(self.cfg, self.db)

    def tearDown(self) -> None:
        self.pool.close_all()
        self.db.close()
        self.tmp.cleanup()

    def _inject_client(self, cli: FakeWSSClient) -> None:
        self.pool._clients[self.acc["id"]] = cli  # type: ignore[assignment]
        self.pool._acquire_client_for_kind = lambda aid, kind: cli  # type: ignore[method-assign]

    def test_default_setting_enabled_and_task_columns(self) -> None:
        settings = self.db.get_settings()
        self.assertTrue(settings["auto_delete_video_chat"]["enabled"])

        self.db.update_setting("auto_delete_video_chat", {"enabled": False})
        self.assertFalse(self.db.get_settings()["auto_delete_video_chat"]["enabled"])

        self.db.create_task("vid_test01", "video", status="queued", prompt_preview="hello")
        self.db.update_task("vid_test01", status="completed", chat_deleted=True, chat_delete_note="deleted")
        t = self.db.get_task("vid_test01")
        assert t is not None
        self.assertIs(t["chat_deleted"], True)
        self.assertEqual(t["chat_delete_note"], "deleted")

        self.db.update_task("vid_test01", chat_deleted=False, chat_delete_note="http_500")
        t2 = self.db.get_task("vid_test01")
        assert t2 is not None
        self.assertIs(t2["chat_deleted"], False)
        self.assertEqual(t2["chat_delete_note"], "http_500")

    def test_video_success_downloads_mp4_then_deletes_session(self) -> None:
        order: list[str] = []

        def handler(verb: str, path: str, body: Any):
            if path == "/chat/stream":
                order.append("stream")
                return 200, b"{}"
            if path.startswith("/chat/history"):
                order.append("history")
                payload = {
                    "result": {
                        "chat_events": [
                            {
                                "role": "assistant",
                                "resources": [
                                    {"kind": "video", "mime_type": "video/mp4", "metadata": {"path": "out/clip.mp4"}}
                                ],
                            }
                        ]
                    }
                }
                return 200, json.dumps(payload).encode("utf-8")
            if path == "/media/raw/out/clip.mp4":
                order.append("download_mp4")
                return 200, b"\x00\x00\x00\x18ftypmp42FAKEVIDEO"
            if path == "/session/delete":
                order.append("session_delete")
                self.assertEqual(body["method"], "/api/session/delete")
                self.assertTrue(bool(body["session_id"]))
                return 200, b'{"deleted": true}'
            return 404, b'{"error":{"code":"not_found"}}'

        cli = FakeWSSClient(handler)
        self._inject_client(cli)

        cb_events: list[tuple[bool | None, str]] = []
        res = self.pool.generate_media(
            "A glowing sword",
            expect_kind="video",
            on_chat_cleanup=lambda d, n: cb_events.append((d, n)),
        )
        self.assertIs(res["chat_deleted"], True)
        self.assertEqual(res["chat_delete_note"], "deleted")
        self.assertEqual(order, ["stream", "history", "download_mp4", "session_delete"])
        self.assertEqual(cb_events, [(True, "deleted")])
        self.assertTrue(os.path.isfile(os.path.join(self.cfg.media_dir, res["filename"])))

    def test_video_delete_retries_with_cancel_on_409_conflict(self) -> None:
        delete_attempts = {"n": 0}
        cancel_calls = {"n": 0}

        def handler(verb: str, path: str, body: Any):
            if path == "/chat/stream":
                return 200, b"{}"
            if path.startswith("/chat/history"):
                return 200, json.dumps({
                    "result": {"chat_events": [{"role": "assistant", "resources": [{"kind": "video", "metadata": {"path": "v.mp4"}}]}]}
                }).encode("utf-8")
            if path == "/media/raw/v.mp4":
                return 200, b"\x00\x00\x00\x18ftypmp42BYTES"
            if path == "/chat/cancel":
                cancel_calls["n"] += 1
                return 200, b'{"cancelled": true}'
            if path == "/session/delete":
                delete_attempts["n"] += 1
                if delete_attempts["n"] == 1:
                    return 409, b'{"error":{"code":"active_run","message":"active run"}}'
                return 200, b'{"deleted": true}'
            return 404, b"{}"

        cli = FakeWSSClient(handler)
        self._inject_client(cli)
        res = self.pool.generate_media("Retry delete test", expect_kind="video")
        self.assertIs(res["chat_deleted"], True)
        self.assertEqual(delete_attempts["n"], 2)
        self.assertEqual(cancel_calls["n"], 1)

    def test_video_delete_failure_is_best_effort_and_preserves_mp4(self) -> None:
        def handler(verb: str, path: str, body: Any):
            if path == "/chat/stream":
                return 200, b"{}"
            if path.startswith("/chat/history"):
                return 200, json.dumps({
                    "result": {"chat_events": [{"role": "assistant", "resources": [{"kind": "video", "metadata": {"path": "ok.mp4"}}]}]}
                }).encode("utf-8")
            if path == "/media/raw/ok.mp4":
                return 200, b"\x00\x00\x00\x18ftypmp42KEEPME"
            if path == "/chat/cancel":
                return 200, b'{"cancelled": true}'
            if path == "/session/delete":
                return 500, b'{"error":{"code":"internal","message":"server busy"}}'
            return 404, b"{}"

        cli = FakeWSSClient(handler)
        self._inject_client(cli)
        res = self.pool.generate_media("Best effort test", expect_kind="video")
        self.assertIs(res["chat_deleted"], False)
        self.assertIn("http_500", res["chat_delete_note"])
        self.assertTrue(os.path.isfile(os.path.join(self.cfg.media_dir, res["filename"])))

    def test_video_no_media_error_still_deletes_failed_chat(self) -> None:
        deleted_sids: list[str] = []
        cancelled_sids: list[str] = []

        def handler(verb: str, path: str, body: Any):
            if path == "/chat/stream":
                return 200, b"{}"
            if path.startswith("/chat/history"):
                return 200, json.dumps({
                    "result": {
                        "chat_events": [
                            {"role": "assistant", "event_name": "message.assistant", "display_text": "Policy rejected this prompt."}
                        ]
                    }
                }).encode("utf-8")
            if path == "/chat/cancel":
                cancelled_sids.append(body["session_id"])
                return 200, b'{"cancelled": true}'
            if path == "/session/delete":
                deleted_sids.append(body["session_id"])
                return 200, b'{"deleted": true}'
            return 404, b"{}"

        cli = FakeWSSClient(handler)
        self._inject_client(cli)
        cb_events: list[tuple[bool | None, str]] = []
        with self.assertRaises(Exception):
            self.pool.generate_media(
                "Bad prompt",
                expect_kind="video",
                on_chat_cleanup=lambda d, n: cb_events.append((d, n)),
            )
        self.assertEqual(len(cancelled_sids), 1)
        self.assertEqual(len(deleted_sids), 1)
        self.assertEqual(cb_events, [(True, "deleted")])

    def test_disabled_setting_and_non_video_skip_delete(self) -> None:
        delete_calls = {"n": 0}

        def handler(verb: str, path: str, body: Any):
            if path == "/chat/stream":
                return 200, b"{}"
            if path.startswith("/chat/history"):
                return 200, json.dumps({
                    "result": {"chat_events": [{"role": "assistant", "resources": [{"kind": "video", "metadata": {"path": "x.mp4"}}, {"kind": "image", "metadata": {"path": "x.png"}}]}]}
                }).encode("utf-8")
            if path == "/media/raw/x.mp4":
                return 200, b"\x00\x00\x00\x18ftypmp42"
            if path == "/media/raw/x.png":
                return 200, b"\x89PNG\r\n\x1a\n"
            if path == "/session/delete":
                delete_calls["n"] += 1
                return 200, b'{"deleted": true}'
            return 404, b"{}"

        cli = FakeWSSClient(handler)
        self._inject_client(cli)

        # 1. Image request with auto-delete ON must NOT delete chat (video-only scope)
        img_res = self.pool.generate_media("An image", expect_kind="image")
        self.assertNotIn("chat_deleted", img_res)
        self.assertEqual(delete_calls["n"], 0)

        # 2. Video request with setting turned OFF must skip delete
        self.db.update_setting("auto_delete_video_chat", {"enabled": False})
        vid_res = self.pool.generate_media("A video", expect_kind="video")
        self.assertIsNone(vid_res["chat_deleted"])
        self.assertEqual(vid_res["chat_delete_note"], "disabled")
        self.assertEqual(delete_calls["n"], 0)

        # 3. Image request with EXPLICIT auto_delete_chat=True MUST delete chat session
        img_del_res = self.pool.generate_media("An image to clean", expect_kind="image", auto_delete_chat=True)
        self.assertTrue(img_del_res["chat_deleted"])
        self.assertEqual(img_del_res["chat_delete_note"], "deleted")
        self.assertEqual(delete_calls["n"], 1)


if __name__ == "__main__":
    unittest.main()
