"""Tests for WSS reference image compaction and MuseWSSClient close/send safety."""
import base64
import os
import struct
import sys
import time
import unittest
import zlib
from unittest.mock import MagicMock, patch

_BACKEND_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _BACKEND_DIR not in sys.path:
    sys.path.insert(0, _BACKEND_DIR)

from config import Config
from db import Database
from muse_wss import CipherState, MuseWSSClient, MuseWSSError
from services.image_optimize import optimize_image_for_wss
from services.wss_pool import MuseNoMediaError, WSSPool


def _make_detailed_png(width: int, height: int) -> bytes:
    """Create a valid high-resolution PNG exceeding 260KB using smooth/edge patterns."""
    rows = []
    for y in range(height):
        row = bytearray([0])
        gy = (y * 255 // max(1, height)) ^ ((y // 11) * 13)
        for x in range(width):
            gx = (x * 255 // max(1, width)) ^ ((x // 13) * 7)
            row.append(gx & 0xFF)
            row.append(gy & 0xFF)
            row.append(((gx ^ gy) + (y % 29) * 5) & 0xFF)
        rows.append(bytes(row))
    raw = b"".join(rows)

    def _chunk(tag: bytes, data: bytes) -> bytes:
        crc = zlib.crc32(tag + data) & 0xFFFFFFFF
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    idat = zlib.compress(raw, level=1)
    return b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", ihdr) + _chunk(b"IDAT", idat) + _chunk(b"IEND", b"")


class ImageOptimizeTests(unittest.TestCase):
    def test_small_image_passes_through_untouched(self):
        tiny = b"\x89PNG\r\n\x1a\nfake-small-png"
        out_bytes, out_mime = optimize_image_for_wss(tiny, "image/png")
        self.assertEqual(out_bytes, tiny)
        self.assertEqual(out_mime, "image/png")

    def test_oversized_png_compacts_to_jpeg(self):
        big_png = _make_detailed_png(1400, 1400)
        self.assertGreater(len(big_png), 260_000)
        out_bytes, out_mime = optimize_image_for_wss(big_png, "image/png", max_bytes=260_000, max_edge=1280)
        self.assertEqual(out_mime, "image/jpeg")
        self.assertLess(len(out_bytes), len(big_png))
        self.assertLessEqual(len(out_bytes), 260_000)
        self.assertTrue(out_bytes.startswith(b"\xff\xd8\xff"))

    def test_ffmpeg_failure_falls_back_gracefully(self):
        big_stub = b"\x89PNG\r\n\x1a\n" + (b"x" * 300_000)
        with patch("subprocess.run", side_effect=OSError("no ffmpeg")):
            out_bytes, out_mime = optimize_image_for_wss(big_stub, "image/png", max_bytes=260_000)
        self.assertEqual(out_bytes, big_stub)
        self.assertEqual(out_mime, "image/png")


class WSSPoolImageOptimizeTests(unittest.TestCase):
    def test_build_chat_items_optimizes_oversized_image(self):
        import shutil
        import tempfile

        tmp = tempfile.mkdtemp(prefix="wss_opt_test_")
        try:
            cfg = Config(data_dir=tmp)
            db = Database(cfg)
            pool = WSSPool(cfg, db)
            big_png = _make_detailed_png(1400, 1400)
            items = pool._build_chat_items("Animate this", [(big_png, "image/png")], skip_system_prompt=True)
            self.assertEqual(len(items), 2)
            self.assertEqual(items[0]["type"], "image")
            self.assertEqual(items[0]["mime_type"], "image/jpeg")
            decoded = base64.b64decode(items[0]["data_base64"])
            self.assertLess(len(decoded), len(big_png))
            self.assertEqual(items[1], {"type": "text", "text": "Animate this"})
            db._reset_conn()
        finally:
            shutil.rmtree(tmp, ignore_errors=True)


class MuseWSSSendAndCloseTests(unittest.TestCase):
    def _make_connected_stub_client(self) -> MuseWSSClient:
        c = MuseWSSClient({"session": "abc"})
        c._connected = True
        c.send_cs = CipherState(None)
        mock_ws = MagicMock()
        mock_sock = MagicMock()
        mock_sock.gettimeout.return_value = 25.0
        mock_ws.sock = mock_sock
        c.ws = mock_ws
        return c

    def test_close_detaches_ws_before_closing_socket(self):
        c = self._make_connected_stub_client()
        observed = {}

        def _on_ws_close():
            observed["ws_during_close"] = c.ws

        c.ws.close.side_effect = _on_ws_close
        c.close()
        self.assertIn("ws_during_close", observed)
        self.assertIsNone(observed["ws_during_close"])
        self.assertIsNone(c.ws)
        self.assertFalse(c._connected)

    def test_open_stream_preserves_prior_read_error_on_socket_drop(self):
        c = self._make_connected_stub_client()

        def _drop_on_send(*_args, **_kwargs):
            c._last_read_error = "Remote or proxy closed WebSocket EOF"
            c._connected = False
            raise OSError(10038, "An operation was attempted on something that is not a socket")

        c.ws.send.side_effect = _drop_on_send
        with self.assertRaises(MuseWSSError) as ctx:
            c._open_stream("POST", "/chat/stream", b"hello")
        self.assertIn("Remote or proxy closed WebSocket EOF", str(ctx.exception))
        self.assertEqual(c._last_read_error, "Remote or proxy closed WebSocket EOF")

    def test_open_stream_aborts_when_send_timeout_exceeded(self):
        c = self._make_connected_stub_client()
        sent = [0]

        def _slow_send(*_args, **_kwargs):
            sent[0] += 1
            time.sleep(0.08)

        c.ws.send.side_effect = _slow_send
        t0 = time.time()
        with self.assertRaises(TimeoutError) as ctx:
            c._open_stream("POST", "/chat/stream", b"A" * 400_000, send_timeout=0.14)
        elapsed = time.time() - t0
        self.assertIn("WSS send timed out", str(ctx.exception))
        self.assertLess(sent[0], 6)
        self.assertLess(elapsed, 0.8)

    def test_keepalive_ping_fires_only_when_idle_and_handles_failure(self):
        c = self._make_connected_stub_client()
        c._last_tx_at = time.time()
        self.assertTrue(c._maybe_send_keepalive_ping(idle_interval=18.0))
        c.ws.ping.assert_not_called()

        c._last_tx_at = time.time() - 25.0
        self.assertTrue(c._maybe_send_keepalive_ping(idle_interval=18.0))
        c.ws.ping.assert_called_once_with(b"kp")

        c._last_tx_at = time.time() - 25.0
        c.ws.ping.side_effect = OSError("broken pipe")
        self.assertFalse(c._maybe_send_keepalive_ping(idle_interval=18.0))
        self.assertIn("broken pipe", c._last_read_error)


class WSSPoolSubscribeResumeTests(unittest.TestCase):
    def _setup_pool(self):
        import shutil
        import tempfile

        tmp = tempfile.mkdtemp(prefix="wss_resume_test_")
        cfg = Config(data_dir=tmp)
        db = Database(cfg)
        acc = db.create_account(
            account_id="acc_vid1",
            label="vid-acc",
            cookies={"session": "tok"},
            status="healthy",
            supported_models=["video"],
        )
        pool = WSSPool(cfg, db)
        return tmp, db, pool, acc

    def test_generate_media_resumes_same_session_after_subscribe_disconnect(self):
        import json
        import shutil

        tmp, db, pool, acc = self._setup_pool()
        try:
            seen_sids = []
            c1 = MagicMock()
            c1.proxy_url = "http://u:p@103.116.39.156:8297"
            c1.request.return_value = (200, b'{"ok":true}')

            def _drop_subscribe(_verb, _path, body_dict=None, **_kwargs):
                seen_sids.append(body_dict["session_id"])
                raise MuseWSSError("WSS disconnected during stream POST /chat/subscribe: Connection to remote host was lost.")

            c1.stream_rpc.side_effect = _drop_subscribe

            c2 = MagicMock()
            c2.proxy_url = "http://u:p@103.116.39.156:8297"

            def _ok_subscribe(_verb, _path, body_dict=None, **_kwargs):
                seen_sids.append(body_dict["session_id"])
                yield 200, (json.dumps({"event": "task.status", "payload": {"status": "completed"}}) + "\n").encode("utf-8")

            c2.stream_rpc.side_effect = _ok_subscribe
            clients = [c1, c2]

            pool._acquire_client_for_kind = MagicMock(side_effect=lambda *_args, **_kw: clients.pop(0))
            pool.close_account = MagicMock()
            expected_res = {
                "account_id": acc["id"],
                "session_id": "placeholder",
                "filename": "vid_recovered.mp4",
                "mime_type": "video/mp4",
                "size_bytes": 123456,
            }
            fetch_calls = [0]

            def _mock_fetch(client, aid, sid, kind, expected_output_filename=None):
                fetch_calls[0] += 1
                self.assertIs(client, c2)
                self.assertEqual(aid, acc["id"])
                self.assertEqual(sid, seen_sids[0])
                if fetch_calls[0] == 1:
                    raise MuseWSSError("No video resource produced. Assistant replied: ")
                return dict(expected_res, session_id=sid)

            pool._fetch_media_from_history = MagicMock(side_effect=_mock_fetch)
            out = pool.generate_media("Animate candle", expect_kind="video", timeout=120.0)
            self.assertEqual(out["filename"], "vid_recovered.mp4")
            self.assertEqual(len(seen_sids), 2)
            self.assertEqual(seen_sids[0], seen_sids[1])
            self.assertEqual(fetch_calls[0], 2)
            c1.request.assert_called_once()
            pool.close_account.assert_called_once_with(acc["id"])
            acc_after = db.get_account(acc["id"])
            self.assertEqual(acc_after["status"], "healthy")
            db._reset_conn()
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    def test_generate_media_subscribe_auth_error_marks_expired_without_resume(self):
        import shutil
        from muse_wss import MuseAuthError

        tmp, db, pool, acc = self._setup_pool()
        try:
            c1 = MagicMock()
            c1.proxy_url = "http://u:p@103.116.39.156:8297"
            c1.request.return_value = (200, b'{"ok":true}')
            c1.stream_rpc.side_effect = MuseAuthError("session unauthorized")
            pool._acquire_client_for_kind = MagicMock(return_value=c1)
            pool.close_account = MagicMock()

            with self.assertRaises(MuseWSSError):
                pool.generate_media("Animate candle", expect_kind="video", timeout=60.0)
            pool._acquire_client_for_kind.assert_called_once()
            acc_after = db.get_account(acc["id"])
            self.assertEqual(acc_after["status"], "expired")
            db._reset_conn()
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    def test_fetch_media_fast_fails_terminal_service_error_and_auto_retries_without_cooldown(self):
        import json
        import shutil

        tmp, db, pool, acc = self._setup_pool()
        try:
            seen_sids = []
            c = MagicMock()
            c.proxy_url = "http://u:p@103.116.39.156:8297"

            def _request(verb, path, body_dict=None, **_kwargs):
                if verb == "POST" and path == "/chat/stream":
                    seen_sids.append(body_dict["session_id"])
                    return 200, b'{"ok":true}'
                if verb == "GET" and path.startswith("/chat/history?session_id="):
                    sid = path.split("session_id=", 1)[1]
                    if len(seen_sids) == 1 and sid == seen_sids[0]:
                        return 200, json.dumps({
                            "result": {
                                "chat_events": [
                                    {
                                        "role": "assistant",
                                        "event_name": "message.assistant",
                                        "status": "completed",
                                        "display_text": "Generating your 5-second 9:16 video...",
                                        "metadata": {"message_kind": "commentary"},
                                    },
                                    {
                                        "role": "assistant",
                                        "event_name": "message.assistant",
                                        "status": "completed",
                                        "display_text": "The video generation failed on the service side, so no clip was produced this time. Please send the brief again and I'll retry it.",
                                        "metadata": {"message_kind": "message"},
                                    },
                                ]
                            }
                        }).encode("utf-8")
                    return 200, json.dumps({
                        "result": {
                            "chat_events": [
                                {
                                    "role": "assistant",
                                    "event_name": "message.assistant",
                                    "status": "completed",
                                    "resources": [{"kind": "video", "metadata": {"path": "workspace/imagine_media/ok.mp4"}}],
                                }
                            ]
                        }
                    }).encode("utf-8")
                if verb == "GET" and path == "/media/raw/workspace/imagine_media/ok.mp4":
                    return 200, b"FAKE_MP4_DATA"
                raise AssertionError(f"Unexpected RPC {verb} {path}")

            c.request.side_effect = _request
            c.stream_rpc.side_effect = lambda *_a, **_kw: iter([
                (200, (json.dumps({"event": "task.status", "payload": {"status": "completed"}}) + "\n").encode("utf-8"))
            ])

            pool._acquire_client_for_kind = MagicMock(return_value=c)
            pool.close_account = MagicMock()

            out = pool.generate_media("Animate red sector", expect_kind="video", timeout=360.0)
            self.assertTrue(out["filename"].endswith(".mp4"))
            # 2 POST /chat/stream calls (attempt 1 failed fast + retry attempt 2), and ONLY 1 history call on attempt 1!
            self.assertEqual(len(seen_sids), 2)
            self.assertNotEqual(seen_sids[0], seen_sids[1])
            history_calls = [call for call in c.request.call_args_list if call.args[1].startswith("/chat/history")]
            self.assertEqual(len(history_calls), 2)
            pool.close_account.assert_not_called()
            self.assertEqual(db.get_account(acc["id"])["status"], "healthy")
            db._reset_conn()
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    def test_geo_block_no_media_does_not_retry_same_account_or_mark_cooldown(self):
        import json
        import shutil

        tmp, db, pool, acc = self._setup_pool()
        try:
            c = MagicMock()
            c.proxy_url = "http://u:p@103.116.39.156:8297"

            def _request(verb, path, _body_dict=None, **_kwargs):
                if verb == "POST" and path == "/chat/stream":
                    return 200, b'{"ok":true}'
                if verb == "GET" and path.startswith("/chat/history?session_id="):
                    return 200, json.dumps({
                        "result": {
                            "chat_events": [
                                {
                                    "role": "assistant",
                                    "event_name": "message.assistant",
                                    "status": "completed",
                                    "display_text": "Video generation isn't available in your country or region.",
                                    "metadata": {"message_kind": "message"},
                                }
                            ]
                        }
                    }).encode("utf-8")
                raise AssertionError(f"Unexpected RPC {verb} {path}")

            c.request.side_effect = _request
            c.stream_rpc.side_effect = lambda *_a, **_kw: iter([
                (200, (json.dumps({"event": "task.status", "payload": {"status": "completed"}}) + "\n").encode("utf-8"))
            ])
            pool._acquire_client_for_kind = MagicMock(return_value=c)
            pool.close_account = MagicMock()

            with self.assertRaises(MuseWSSError) as ctx:
                pool.generate_media("Animate candle", expect_kind="video", timeout=360.0)
            self.assertIn("country or region", str(ctx.exception))
            stream_calls = [call for call in c.request.call_args_list if call.args[1] == "/chat/stream"]
            self.assertEqual(len(stream_calls), 1)
            pool.close_account.assert_not_called()
            self.assertEqual(db.get_account(acc["id"])["status"], "healthy")
            db._reset_conn()
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    def test_subscribe_disconnect_on_terminal_no_media_does_not_loop_sub_attempts(self):
        import json
        import shutil

        tmp, db, pool, acc = self._setup_pool()
        try:
            seen_sids = []
            sub_sids = []
            c = MagicMock()
            c.proxy_url = "http://u:p@103.116.39.156:8297"

            def _request(verb, path, body_dict=None, **_kwargs):
                if verb == "POST" and path == "/chat/stream":
                    seen_sids.append(body_dict["session_id"])
                    return 200, b'{"ok":true}'
                if verb == "GET" and path.startswith("/chat/history?session_id="):
                    return 200, json.dumps({
                        "result": {
                            "chat_events": [
                                {
                                    "role": "assistant",
                                    "event_name": "message.assistant",
                                    "status": "completed",
                                    "display_text": "The video generation failed on the service side, so no clip was produced this time. Please send the brief again and I'll retry it.",
                                    "metadata": {"message_kind": "message"},
                                }
                            ]
                        }
                    }).encode("utf-8")
                raise AssertionError(f"Unexpected RPC {verb} {path}")

            def _sub(_verb, _path, body_dict=None, **_kwargs):
                sub_sids.append(body_dict["session_id"])
                raise MuseWSSError("WSS disconnected during stream POST /chat/subscribe")

            c.request.side_effect = _request
            c.stream_rpc.side_effect = _sub
            pool._acquire_client_for_kind = MagicMock(return_value=c)
            pool.close_account = MagicMock()

            with self.assertRaises(MuseWSSError):
                pool.generate_media("Animate red sector", expect_kind="video", timeout=360.0)
            # Only 2 POST /chat/stream calls (round 0 + 1 auto retry), and 1 /chat/subscribe per session (never 5 resumes!)
            self.assertEqual(len(seen_sids), 2)
            self.assertEqual(sub_sids, seen_sids)
            db._reset_conn()
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    def test_vietnamese_pronoun_ack_waits_for_async_presentation(self):
        import json
        import shutil
        from services.wss_pool import _classify_assistant_reply_from_events

        # 1. Classifier unit checks across pronouns & specs + negative question/error checks
        ack_txt = (
            "Anh tạo ngay cảnh 5/9 này cho em — giữ nguyên khung tím sương làm điểm nối, "
            "9:16 dọc 8 giây, Tô Tuyết Nhi dìu Lăng Dạ Hàn bị thương qua hành lang vách đá."
        )
        _, st_ack = _classify_assistant_reply_from_events([{
            "role": "assistant", "event_name": "message.assistant",
            "status": "completed", "display_text": ack_txt, "metadata": {"message_kind": "message"},
        }])
        self.assertEqual(st_ack, "in_progress")

        _, st_spec = _classify_assistant_reply_from_events([{
            "role": "assistant", "event_name": "message.assistant",
            "status": "completed", "display_text": "Ok luôn, cảnh 3/6 khung 9:16 5 giây nối liền mạch nhé.",
            "metadata": {"message_kind": "message"},
        }])
        self.assertEqual(st_spec, "in_progress")

        _, st_q = _classify_assistant_reply_from_events([{
            "role": "assistant", "event_name": "message.assistant",
            "status": "completed", "display_text": "Bạn muốn tạo video 9:16 8 giây theo phong cách nào?",
            "metadata": {"message_kind": "message"},
        }])
        self.assertEqual(st_q, "unknown")

        # 2. Full generate_media flow: Turn 1 returns "Anh tạo ngay..." -> Turn 2 delivers delta.presentation mp4
        tmp, db, pool, acc = self._setup_pool()
        try:
            history_calls = {"n": 0}
            c = MagicMock()
            c.proxy_url = "http://u:p@103.51.120.98:56249"

            def _request(verb, path, body_dict=None, **_kwargs):
                if verb == "POST" and path == "/chat/stream":
                    return 200, b'{"ok":true}'
                if verb == "GET" and path.startswith("/chat/history?session_id="):
                    history_calls["n"] += 1
                    events = [{
                        "role": "assistant", "event_name": "message.assistant",
                        "status": "completed", "display_text": ack_txt,
                        "metadata": {"message_kind": "message"},
                    }]
                    if history_calls["n"] >= 2:
                        events.append({
                            "role": "assistant",
                            "event_name": "delta.presentation",
                            "payload": {"data": {"videos": [{"path": "workspace/out_scene5.mp4", "mime_type": "video/mp4"}]}},
                        })
                    return 200, json.dumps({"result": {"chat_events": events}}).encode("utf-8")
                if verb == "GET" and path == "/media/raw/workspace/out_scene5.mp4":
                    return 200, b"\x00\x00\x00\x18ftypmp42scene5"
                if verb == "POST" and path == "/session/delete":
                    return 200, b'{"deleted":true}'
                raise AssertionError(f"Unexpected RPC {verb} {path}")

            c.request.side_effect = _request
            c.stream_rpc.side_effect = lambda *_a, **_kw: iter([
                (200, (json.dumps({"event": "task.status", "payload": {"status": "completed"}}) + "\n").encode("utf-8")),
                (200, (json.dumps({"event": "delta.presentation", "payload": {"data": {"videos": [{"path": "workspace/out_scene5.mp4", "mime_type": "video/mp4"}]}}}) + "\n").encode("utf-8")),
            ])
            pool._acquire_client_for_kind = MagicMock(return_value=c)

            res = pool.generate_media("Scene 5", expect_kind="video", timeout=120.0)
            self.assertGreater(res["size_bytes"], 10)
            self.assertGreaterEqual(history_calls["n"], 1)
            db._reset_conn()
        finally:
            shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    unittest.main()
