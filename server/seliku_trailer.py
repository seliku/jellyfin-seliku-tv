"""
YouTube trailers for titles that are not in the library yet (Seliku «Discover» page), served by the Seerr bridge.

The TV player cannot play YouTube itself, so the server fetches the trailer once with yt-dlp (720p H.264/AAC, MP4 with
faststart) into a cache and serves it to the app with the Jellyfin sign-in. Only one download at a time and at most
MAX_PER_HOUR per hour, so YouTube is not hammered. Files not played for CACHE_DAYS days are removed.

  GET /trailer/<youtube-id>       -> {"ready": bool, "failed": bool}   (starts the download if needed)
  GET /trailer/<youtube-id>.mp4   -> the video (supports Range)

Needs yt-dlp (https://github.com/yt-dlp/yt-dlp) and ffmpeg. Cache: $CACHE_DIRECTORY (systemd CacheDirectory=).
"""
import json
import os
import re
import shutil
import subprocess
import threading
import time

CACHE = os.path.join(os.environ.get("CACHE_DIRECTORY", "/var/cache/seliku-seerr"), "trailer")
YTDLP = shutil.which("yt-dlp") or "/usr/local/bin/yt-dlp"
FORMAT = "bv*[height<=720][vcodec^=avc1]+ba[acodec^=mp4a]/b[height<=720][ext=mp4]/b[height<=720]/b"
MAX_PER_HOUR = int(os.environ.get("TRAILER_MAX_PER_HOUR", "40"))
CACHE_DAYS = 60
RETRY_FAILED_AFTER = 6 * 3600
ID = re.compile(r"/trailer/([A-Za-z0-9_-]{11})(\.mp4)?")

_lock = threading.Lock()          # state below
_download = threading.Lock()      # one download at a time
_running: set[str] = set()
_failed: dict[str, float] = {}
_times: list[float] = []


def _file(key: str) -> str:
    return os.path.join(CACHE, key + ".mp4")


def _cleanup():
    limit = time.time() - CACHE_DAYS * 86400
    for n in os.listdir(CACHE):
        p = os.path.join(CACHE, n)
        try:
            if os.path.getmtime(p) < limit or (n.endswith(".part.mp4") and os.path.getmtime(p) < time.time() - 3600):
                os.remove(p)
        except OSError:
            pass


def _fetch(key: str, log):
    try:
        with _download:
            if os.path.exists(_file(key)):
                return
            now = time.time()
            with _lock:
                _times[:] = [t for t in _times if now - t < 3600]
                if len(_times) >= MAX_PER_HOUR:
                    _failed[key] = now - RETRY_FAILED_AFTER + 600   # try again in 10 minutes
                    return
                _times.append(now)
            os.makedirs(CACHE, exist_ok=True)
            part = os.path.join(CACHE, key + ".part.mp4")
            r = subprocess.run([YTDLP, "-q", "--no-warnings", "--no-playlist", "--no-cache-dir", "-f", FORMAT,
                                "--merge-output-format", "mp4", "--postprocessor-args", "Merger+ffmpeg_o:-movflags +faststart",
                                "-o", part, "--", key], capture_output=True, text=True, timeout=240)
            if r.returncode == 0 and os.path.exists(part):
                os.replace(part, _file(key))
            else:
                with _lock:
                    _failed[key] = time.time()
                log(f"trailer {key}: yt-dlp {r.returncode} {r.stderr.strip()[-300:]}")
                if os.path.exists(part):
                    os.remove(part)
            _cleanup()
    except Exception as e:  # noqa: BLE001
        with _lock:
            _failed[key] = time.time()
        log(f"trailer {key}: {e}")
    finally:
        with _lock:
            _running.discard(key)


def status(key: str, log) -> dict:
    if os.path.exists(_file(key)):
        return {"ready": True, "failed": False}
    with _lock:
        if key in _failed and time.time() - _failed[key] < RETRY_FAILED_AFTER:
            return {"ready": False, "failed": True}
        if key not in _running:
            _running.add(key)
            threading.Thread(target=_fetch, args=(key, log), daemon=True).start()
    return {"ready": False, "failed": False}


def handles(path: str) -> bool:
    return path.split("?")[0].startswith("/trailer/")


def serve(h, signed_in: bool, log):
    """h: BaseHTTPRequestHandler. Answers /trailer/… requests."""
    m = ID.fullmatch(h.path.split("?")[0])
    if not m:
        return _json(h, 404, {"message": "not found"})
    if not signed_in:
        return _json(h, 401, {"message": "Jellyfin sign-in missing"})
    key, video = m.group(1), m.group(2)
    if not video:
        return _json(h, 200, status(key, log))
    p = _file(key)
    if not os.path.exists(p):
        return _json(h, 404, {"message": "not ready"})
    os.utime(p)  # played: keep it in the cache
    size = os.path.getsize(p)
    start, end = 0, size - 1
    rng = re.fullmatch(r"bytes=(\d*)-(\d*)", h.headers.get("Range", "").strip())
    if rng and (rng.group(1) or rng.group(2)):
        if rng.group(1):
            start = int(rng.group(1)); end = int(rng.group(2)) if rng.group(2) else size - 1
        else:
            start = max(0, size - int(rng.group(2)))
        end = min(end, size - 1)
        if start > end:
            h.send_response(416); h.send_header("Content-Range", f"bytes */{size}"); h.end_headers(); return
        h.send_response(206); h.send_header("Content-Range", f"bytes {start}-{end}/{size}")
    else:
        h.send_response(200)
    h.send_header("Content-Type", "video/mp4")
    h.send_header("Accept-Ranges", "bytes")
    h.send_header("Content-Length", str(end - start + 1))
    h.end_headers()
    try:
        with open(p, "rb") as f:
            f.seek(start)
            left = end - start + 1
            while left > 0:
                b = f.read(min(256 * 1024, left))
                if not b:
                    break
                h.wfile.write(b)
                left -= len(b)
    except (BrokenPipeError, ConnectionResetError):
        pass


def _json(h, code: int, data: dict):
    b = json.dumps(data).encode()
    h.send_response(code)
    h.send_header("Content-Type", "application/json")
    h.send_header("Content-Length", str(len(b)))
    h.end_headers()
    h.wfile.write(b)
