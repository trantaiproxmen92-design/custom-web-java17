"""Compact oversized raster reference images before pushing over encrypted WSS tunnels."""
from __future__ import annotations

import logging
import subprocess

logger = logging.getLogger(__name__)

_DEFAULT_MAX_BYTES = 260_000
_DEFAULT_MAX_EDGE = 1280


def optimize_image_for_wss(
    raw: bytes,
    mime: str,
    *,
    max_bytes: int = _DEFAULT_MAX_BYTES,
    max_edge: int = _DEFAULT_MAX_EDGE,
) -> tuple[bytes, str]:
    """Shrink oversized raster images into bounded JPEGs to avoid slow-proxy WSS timeouts.

    Small images (<= max_bytes), non-image payloads, animated GIFs, or unreadable
    bytes are returned unchanged so unit-test fixtures and tiny refs keep zero overhead.
    """
    if not raw or not mime or not mime.startswith("image/"):
        return raw, mime
    low_mime = mime.lower()
    if low_mime == "image/gif" or low_mime == "image/svg+xml":
        return raw, mime
    if len(raw) <= max_bytes:
        return raw, mime

    try:
        import imageio_ffmpeg  # type: ignore

        ffmpeg_exe = imageio_ffmpeg.get_ffmpeg_exe()
    except Exception:
        return raw, mime

    if not ffmpeg_exe:
        return raw, mime

    best_bytes = raw
    best_mime = mime
    attempts = (
        (max_edge, 4),
        (min(max_edge, 1024), 6),
        (min(max_edge, 896), 8),
        (min(max_edge, 768), 10),
    )
    for edge, qscale in attempts:
        vf = f"scale='min({edge},iw)':'min({edge},ih)':force_original_aspect_ratio=decrease"
        cmd = [
            ffmpeg_exe,
            "-y",
            "-hide_banner",
            "-loglevel",
            "error",
            "-i",
            "pipe:0",
            "-vf",
            vf,
            "-frames:v",
            "1",
            "-q:v",
            str(qscale),
            "-f",
            "image2pipe",
            "-vcodec",
            "mjpeg",
            "pipe:1",
        ]
        try:
            proc = subprocess.run(cmd, input=raw, capture_output=True, timeout=15)
        except Exception:
            break
        out = proc.stdout or b""
        if proc.returncode == 0 and out.startswith(b"\xff\xd8\xff") and len(out) < len(best_bytes):
            best_bytes = out
            best_mime = "image/jpeg"
            if len(best_bytes) <= max_bytes:
                break

    if best_bytes is not raw:
        logger.debug(
            "Compacted WSS ref image (%s -> %s): %dB -> %dB",
            mime,
            best_mime,
            len(raw),
            len(best_bytes),
        )
    return best_bytes, best_mime
