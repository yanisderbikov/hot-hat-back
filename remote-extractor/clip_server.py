"""Isolated, private Railway clip source. No public video links or account credentials."""
import base64
import binascii
import hmac
import json
import os
import re
import select
import signal
import sys
import subprocess
import tempfile
import threading
import time
import urllib.request
from collections import OrderedDict
from concurrent.futures import Future
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ID = re.compile(r"^[A-Za-z0-9_-]{11}$")
TOKEN = os.environ.get("HOT_HAT_CLIP_SOURCE_TOKEN", "")
SEM = threading.BoundedSemaphore(2)
MAX_BYTES = 24 * 1024 * 1024
CACHE_MAX_BYTES = 24 * 1024 * 1024
CACHE_TTL_SECONDS = 240
_CACHE = OrderedDict()
_PENDING = {}
# The serving process caches only short pieces of media. No signed links or credentials.
_WINDOWS = OrderedDict()
_LOADING = {}
WINDOW_MS = 28000
WINDOW_MEMORY = 36 * 1024 * 1024
WINDOWS_ENABLED = os.environ.get("HOT_HAT_CLIP_WINDOWS", "1") != "0"
_LENGTHS = OrderedDict()
_LAST_PLAYER = float('-inf')
_CACHE_LOCK = threading.Lock()
_MONITOR_LOCK = threading.Lock()
_MONITOR = {"state": "NOT_CHECKED", "consecutiveFailures": 0, "lastCheckedUtc": None, "lastSuccessUtc": None, "installedVersion": None, "latestStable": None, "updateAvailable": None, "lastErrorCode": None}


# Optional age-verified SESSION AUTH for restricted videos, NOT an OAuth login.
# A secure Railway service variable holds a Netscape cookie jar as base64.
# Never expose credentials through HTTP, browser JavaScript, logs, or Git.
AUTH_COOKIES_ENV = "HOT_HAT_YOUTUBE_COOKIES_B64"
AUTH_COOKIE_MAX_BYTES = 128 * 1024

# Inspect session metadata only. Expiry is not proof of authentication: the
# provider can revoke a cookie before its nominal expiry. No name/value pairs,
# cookie contents, user identifiers or tokens are returned or logged.
def _cookie_session_summary(lines, now=None):
    now = int(time.time()) if now is None else int(now)
    login_names = {"SID", "HSID", "SSID", "APISID", "SAPISID",
                   "__Secure-1PSID", "__Secure-3PSID",
                   "__Secure-1PAPISID", "__Secure-3PAPISID"}
    result = {"total": 0, "expired": 0, "session": 0, "login": 0,
              "loginExpired": 0, "loginUnexpired": 0, "loginSession": 0,
              "invalidExpiry": 0}
    expiry = []
    for line in lines:
        fields = line.split("\t")
        if len(fields) != 7:
            continue
        result["total"] += 1
        login = fields[5] in login_names
        if login:
            result["login"] += 1
        try:
            expires = int(fields[4])
            if expires < 0:
                raise ValueError("negative expiry")
        except ValueError:
            result["invalidExpiry"] += 1
            continue
        if expires == 0:
            result["session"] += 1
            if login:
                result["loginSession"] += 1
        elif expires <= now:
            result["expired"] += 1
            if login:
                result["loginExpired"] += 1
        elif login:
            result["loginUnexpired"] += 1
            expiry.append(expires)
    result["nextLoginExpiryUtc"] = (
        time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(min(expiry)))
        if expiry else None
    )
    if not result["login"]:
        result["state"] = "NO_RECOGNIZED_LOGIN_COOKIES"
    elif not (result["loginUnexpired"] or result["loginSession"]):
        result["state"] = "NO_UNEXPIRED_LOGIN_COOKIES"
    else:
        result["state"] = "LOGIN_COOKIES_PRESENT_NOT_VERIFIED"
    return result

def _authorized_cookie_file(temp_dir, *, report=False):
    encoded = os.environ.get(AUTH_COOKIES_ENV, "").strip()
    if not encoded:
        if report:
            print("CLIP_AUTH_METADATA {\"state\":\"NOT_CONFIGURED\"}", flush=True)
        return None
    try:
        if len(encoded) > AUTH_COOKIE_MAX_BYTES * 2:
            raise ValueError("too large")
        raw = base64.b64decode(encoded, validate=True)
        if not raw or len(raw) > AUTH_COOKIE_MAX_BYTES:
            raise ValueError("invalid size")
        source = raw.decode("utf-8")
        if not (source.startswith("# Netscape HTTP Cookie File") or
                source.startswith("# HTTP Cookie File")):
            raise ValueError("invalid Netscape header")
        filtered = []
        for line in source.splitlines()[1:]:
            if not line or line.startswith("#") and not line.startswith("#HttpOnly_"):
                continue
            fields = line.split("\t")
            if len(fields) != 7:
                continue
            domain = fields[0].removeprefix("#HttpOnly_").strip().lower().lstrip(".")
            if domain not in ("youtube.com", "google.com") and not (
                    domain.endswith(".youtube.com") or domain.endswith(".google.com")):
                continue
            filtered.append(line)
        if not filtered:
            raise ValueError("no valid YouTube login cookies")
        if report:
            print("CLIP_AUTH_METADATA " + json.dumps(_cookie_session_summary(filtered), sort_keys=True), flush=True)
        dest = Path(temp_dir) / "age-verified-youtube-cookies.txt"
        dest.write_text("# Netscape HTTP Cookie File\n" + "\n".join(filtered) + "\n",
                        encoding="utf-8")
        dest.chmod(0o600)
        return dest
    except (UnicodeError, ValueError, binascii.Error):
        # Never echo even a prefix of an account cookie into service logs.
        print("CLIP_AGE_AUTH_CONFIGURATION_INVALID", flush=True)
        return None

def _is_age_gate(log):
    message = str(log).lower()
    return ("confirm your age" in message or "age-restricted" in message
            or "age restricted" in message)

def _is_bot_gate(log):
    message = str(log).lower()
    return ("not a bot" in message and ("sign in" in message or
            "confirm" in message))

# Private workers preload the library. The only protocol is a trusted local
# argument list in and a fixed status code out. No source URL comes back.
_RESIDENT = os.environ.get("HOT_HAT_CLIP_RESIDENT") == "1"
_WORKERS = []
_POOL = threading.Condition()


class _Worker:
    def __init__(self):
        self.video = None
        self.busy = False
        self.process = None

    def start(self):
        self.process = subprocess.Popen(
            ["/opt/yt-dlp/bin/python", "-u", str(Path(__file__).resolve()), "--window-worker"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            start_new_session=True, text=True)

    def discard(self):
        process, self.process = self.process, None
        self.video = None
        if process is not None:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            process.wait()
            process.stdin.close()
            process.stdout.close()

    def request(self, command, video_id, start, *, init_only=False):
        try:
            if self.process is None:
                self.start()
            child = self.process
            child.stdin.write(json.dumps([video_id, start, command[1:], init_only]) + "\n")
            child.stdin.flush()
            if not select.select([child.stdout], [], [], 65)[0]:
                raise subprocess.TimeoutExpired("clip worker", 65)
            reply = json.loads(child.stdout.readline())
            code = reply["code"]
            if code == "READY":
                if not init_only:
                    raise ValueError("unexpected reply")
                print("CLIP_PLAYER_READY cached=%d elapsedMs=%d" %
                      (reply["count"], reply["resolve"]), flush=True)
                return
            if code == "OK":
                print("CLIP_WINDOW_SOURCE kind=%s players=%d/%d reuse=%s reusable=%s resolveMs=%d readMs=%d" %
                      (reply["kind"], reply["players"], reply["count"], reply["reuse"], reply["reusable"],
                       reply["resolve"], reply["read"]), flush=True)
                return
            if code in ("YOUTUBE_AGE_CONFIRMATION_REQUIRED", "YOUTUBE_BOT_CONFIRMATION_REQUIRED",
                        "YOUTUBE_SOURCE_RESTRICTED"):
                raise RuntimeError(code)
            raise RuntimeError("YOUTUBE_IMPORT_UNAVAILABLE")
        except (OSError, ValueError, KeyError, subprocess.TimeoutExpired):
            self.discard()
            raise RuntimeError("YOUTUBE_IMPORT_UNAVAILABLE") from None


def _resident_window(command, video_id, start, *, init_only=False):
    # Keep two independent players parallel, serialize competing seeks of one
    # video so the second reuses the resolution already in progress.
    with _POOL:
        def available():
            affinity = next((w for w in _WORKERS if w.video == video_id), None)
            if affinity:
                return None if affinity.busy else affinity
            return next((w for w in _WORKERS if not w.busy), None)
        worker = _POOL.wait_for(available, timeout=55)
        if not worker:
            raise ClipBusy()
        worker.busy, worker.video = True, None if init_only else video_id
        _WORKERS.remove(worker)
        _WORKERS.append(worker)
    try:
        worker.request(command, video_id, start, init_only=init_only)
    finally:
        with _POOL:
            worker.busy = False
            _POOL.notify_all()


class _SilentLog:
    def debug(self, *args, **kwargs):
        pass
    info = warning = error = debug


def _track(info):
    if (info.get("has_drm") or info.get("is_live") or info.get("protocol") not in
            ("https", "m3u8", "m3u8_native") or not str(info.get("url", "")).startswith("https://")):
        return None
    return _selected_fields(info)


def _selected_fields(info):
    keys = ("id", "title", "extractor", "extractor_key", "duration", "availability",
            "url", "ext", "format_id", "format", "protocol", "vcodec", "acodec",
            "available_at", "height", "width", "audio_ext", "video_ext", "fps")
    selected = {k: info[k] for k in keys if isinstance(info.get(k), (str, int, float))}
    selected["http_headers"] = {k: v for k, v in (info.get("http_headers") or {}).items()
                               if k.lower() in ("user-agent", "accept", "accept-language", "sec-fetch-mode")}
    return selected


def _public_format(info):
    # One public VOD, one or two selected tracks. No cookie jar, callbacks,
    # unselected formats, extractor instance or account headers.
    if (info.get("availability") != "public" or info.get("is_live")
            or info.get("has_drm") or (info.get("age_limit") or 0) >= 18):
        return None
    tracks = info.get("requested_formats")
    if not tracks:
        return _track(info)
    if len(tracks) != 2:
        return None
    pair = [_track(track) for track in tracks]
    if not all(pair):
        return None
    selected = _selected_fields(info)
    selected.pop("url", None)
    selected["requested_formats"] = pair
    return selected


def _enable_player_cache():
    # The pinned release can cache the preprocessed static player between
    # different videos. Keep it opt-out and bounded on this ephemeral service.
    if os.environ.get("HOT_HAT_PLAYER_CACHE", "1") == "0":
        return
    try:
        from yt_dlp.extractor.youtube.jsc._builtin.ejs import EJSBaseJCP
        if hasattr(EJSBaseJCP, "_ENABLE_PREPROCESSED_PLAYER_CACHE"):
            EJSBaseJCP._ENABLE_PREPROCESSED_PLAYER_CACHE = True
    except ImportError:
        pass


def _trim_player_cache(client):
    try:
        folder = Path(client.cache._get_root_dir()) / "challenge-solver"
        # Only files for versioned player code. Library components stay intact.
        files = sorted(folder.glob("player,3A*.json"), key=lambda p: p.stat().st_mtime, reverse=True)
        for i, path in enumerate(files):
            if i >= 2 or path.stat().st_size > 16 * 1024 * 1024:
                path.unlink(missing_ok=True)
        return min(len(files), 2)
    except (OSError, AttributeError, TypeError):
        return 0


def _read_window(yt, video_id, start, argv, previous, *, init_only=False):
    started = time.monotonic()
    parsed = yt.parse_options(argv)
    options = dict(parsed.ydl_opts, logger=_SilentLog(), quiet=True, ignoreerrors=False)
    reuse = not init_only and previous is not None and previous["id"] == video_id
    with yt.YoutubeDL(options) as client:
        players = _trim_player_cache(client)
        info = dict(previous) if reuse else client.extract_info(parsed.urls[0], download=False)
        if (not info or info.get("id") != video_id or info.get("extractor_key") != "Youtube"
                or info.get("_type", "video") != "video" or info.get("has_drm")
                or info.get("availability") not in ("public", "unlisted", "needs_auth")):
            raise RuntimeError("YOUTUBE_SOURCE_RESTRICTED")
        if init_only:
            # The player code cache is shared; no sample video, resolver
            # result, cookie jar or signed media URL is carried into a game.
            return None, dict(code="READY", count=_trim_player_cache(client),
                              resolve=round(1000 * (time.monotonic() - started)))
        source = previous if reuse else _public_format(info)
        resolved = time.monotonic()
        end = min(start + WINDOW_MS / 1000, float(info.get("duration") or float("inf")))
        if end <= start:
            raise ValueError("outside video")
        # Same FFmpeg section downloader and filter as --download-sections.
        # Use a fresh client and per-request cookie file even for a reused format.
        client.process_info(dict(info, section_start=start, section_end=end))
        count = _trim_player_cache(client)
    kind = ("restricted" if info.get("availability") != "public" or (info.get("age_limit") or 0) >= 18
            else "separate" if info.get("requested_formats") else "direct" if info.get("protocol") == "https"
            else "playlist" if info.get("protocol") in ("m3u8", "m3u8_native") else "other")
    return source, dict(code="OK", reuse=reuse, reusable=source is not None,
                        resolve=round(1000 * (resolved - started)), kind=kind, players=players, count=count,
                        read=round(1000 * (time.monotonic() - resolved)))


def _worker_main():
    # Isolate all third-party output, including native child-process output.
    pipe = os.fdopen(os.dup(1), "w", buffering=1)
    os.dup2(2, 1)
    import yt_dlp
    import gc
    _enable_player_cache()
    source, expires = None, 0
    while True:
        if source and not select.select([sys.stdin], [], [], max(0, expires - time.monotonic()))[0]:
            source = None
            gc.collect()
        line = sys.stdin.readline()
        if not line:
            return
        if time.monotonic() >= expires:
            source = None
        try:
            video_id, start, argv, init_only = json.loads(line)
            source, result = _read_window(yt_dlp, video_id, start, argv, source, init_only=init_only)
            if source and not result["reuse"]:
                expires = time.monotonic() + 120
        except Exception as exc:
            source = None
            code = ("YOUTUBE_BOT_CONFIRMATION_REQUIRED" if _is_bot_gate(exc)
                    else "YOUTUBE_AGE_CONFIRMATION_REQUIRED" if _is_age_gate(exc)
                    else "YOUTUBE_SOURCE_RESTRICTED" if str(exc) == "YOUTUBE_SOURCE_RESTRICTED"
                    else "YOUTUBE_IMPORT_UNAVAILABLE")
            result = {"code": code}
        print(json.dumps(result), file=pipe)
        gc.collect()


def prepare_uncached(video_id, start_seconds, session_first=False, window=False, *, init_only=False):
    if not ID.fullmatch(str(video_id)):
        raise ValueError("invalid YouTube ID")
    start = float(start_seconds)
    if not (0 <= start <= 7200) or start != start:
        raise ValueError("invalid start seconds")
    with tempfile.TemporaryDirectory(prefix="hat-youtube-") as temp:
        command = [
            "/opt/yt-dlp/bin/yt-dlp",
            "--ignore-config", "--no-playlist", "--force-ipv4",
            # The service account must never publish private or subscription-only videos.
            "--match-filter", "availability=public", "--match-filter", "availability=unlisted",
            "--match-filter", "availability=needs_auth",
            "--no-progress", "--no-part", "--socket-timeout", "10",
            "--retries", "1", "--fragment-retries", "1",
            "--concurrent-fragments", "1", "--js-runtimes", "node",
            "--extractor-args", "youtube:skip=translated_subs",
            "--download-sections", "*%.3f-%.3f" % (start, start + (WINDOW_MS / 1000 if window else 10)),
            # Source windows use stream copy. Only the ten seconds actually requested are encoded.
            *([] if window else ["--force-keyframes-at-cuts"]), "--no-simulate",
            "--print-to-file", "before_dl:%(duration)s", str(Path(temp) / "duration.txt"),
            # Keep exact cuts. Preserve the explicit fast and opt-out modes.
            *(["--downloader-args", "ffmpeg_o:-preset ultrafast" if
               os.environ.get("HOT_HAT_CLIP_FAST_ENCODING") == "1" else
               "ffmpeg_o:-preset veryfast -crf 21"]
              if not window and os.environ.get("HOT_HAT_CLIP_FAST_ENCODING") != "0" else []),
            "--format", "b[ext=mp4][height<=480]/b[height<=480]/bv*[height<=480]+ba/b",
            "--merge-output-format", "mp4", "--recode-video", "mp4",
            "--limit-rate", "2M",
            "--output", str(Path(temp) / "clip.%(ext)s"),
            "https://www.youtube.com/watch?v=" + video_id
        ]
        # A provisioned session avoids paying for a rejected anonymous run on every seek.
        session = _authorized_cookie_file(temp) if session_first else None
        if session:
            command[-1:-1] = ["--cookies", str(session)]
        if init_only:
            return _resident_window(command, video_id, start, init_only=True)
        if _RESIDENT and window and session_first:
            _resident_window(command, video_id, start)
            finished = subprocess.CompletedProcess([], 0, "")
        else:
            finished = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                      timeout=70, check=False, text=True)
        # The optional anonymous-first path can use one normal signed-in request.
        # A challenge on an authenticated request is final.
        challenge = None
        if finished.returncode:
            if _is_age_gate(finished.stdout):
                challenge = "AGE"
            elif _is_bot_gate(finished.stdout):
                challenge = "BOT"
        if challenge and not session:
            cookie_file = _authorized_cookie_file(temp, report=True)
            if cookie_file:
                print("CLIP_%s_AUTH_RETRY videoId=%s" % (challenge, video_id), flush=True)
                authenticated = command[:-1] + ["--cookies", str(cookie_file), command[-1]]
                finished = subprocess.run(authenticated, stdout=subprocess.PIPE,
                                          stderr=subprocess.STDOUT, timeout=70,
                                          check=False, text=True)
                if finished.returncode == 0:
                    print("CLIP_%s_AUTH_SUCCESS videoId=%s" % (challenge, video_id), flush=True)
                else:
                    print("CLIP_%s_AUTH_REFUSED videoId=%s" % (challenge, video_id), flush=True)
        if finished.returncode:
            message = finished.stdout[-1300:]
            code = ("YOUTUBE_BOT_CONFIRMATION_REQUIRED" if "not a bot" in message
                    else "YOUTUBE_AGE_CONFIRMATION_REQUIRED" if _is_age_gate(message)
                    else "YOUTUBE_IMPORT_UNAVAILABLE")
            raise RuntimeError(code + ": " + message[-350:])
        clips = sorted(Path(temp).glob("clip*.mp4"), key=lambda p: p.stat().st_size, reverse=True)
        if not clips:
            if "does not pass filter" in finished.stdout:
                raise RuntimeError("YOUTUBE_SOURCE_RESTRICTED: not a public clip")
            raise RuntimeError("YOUTUBE_IMPORT_UNAVAILABLE: no mp4 generated")
        clip = clips[0].read_bytes()
        if len(clip) < 2048 or len(clip) > MAX_BYTES:
            raise RuntimeError("YOUTUBE_IMPORT_UNAVAILABLE: invalid mp4 size")
        try:
            ms = round(float((Path(temp) / "duration.txt").read_text().strip()) * 1000)
            if 400 <= ms <= 2_147_483_647:
                with _CACHE_LOCK:
                    _LENGTHS[video_id] = ms
                    if len(_LENGTHS) > 512:
                        _LENGTHS.popitem(last=False)
        except (OSError, ValueError, OverflowError):
            pass  # Missing optional source length must not invalidate a valid cut.
        return clip

def cut_window(data, offset_ms, min_ms):
    # An MP4 edit list hides the keyframe preroll. Accurate decoding seeks relative to
    # the presentation timeline; stream-copying here would move non-keyframe cuts.
    with tempfile.TemporaryDirectory(prefix="hat-slice-") as temp:
        src, out = Path(temp) / "window.mp4", Path(temp) / "selection.mp4"
        src.write_bytes(data)
        if offset_ms == 0:
            # First frame of the original video is a clean cut. Preserve its
            # pixels, and fall back to encoding on a non-browser codec or bad cut.
            try:
                subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-i", str(src),
                                "-map", "0:v:0", "-map", "0:a:0?", "-t", "10", "-c", "copy",
                                "-movflags", "+faststart", str(out)], timeout=4, check=True,
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                streams = json.loads(subprocess.check_output([
                    "ffprobe", "-v", "error", "-show_entries",
                    "stream=codec_type,codec_name,pix_fmt,duration,start_time", "-of", "json", str(out)],
                    stderr=subprocess.DEVNULL, timeout=3))["streams"]
                video = next(s for s in streams if s["codec_type"] == "video")
                if (video["codec_name"] == "h264" and video.get("pix_fmt") == "yuv420p"
                        and abs(float(video["start_time"])) < .05
                        and all(s["codec_name"] == "aac" for s in streams if s["codec_type"] == "audio")
                        and min_ms - 100 <= float(video["duration"]) * 1000 <= 10085
                        and 2048 <= out.stat().st_size <= MAX_BYTES):
                    print("CLIP_FIRST_COPY", flush=True)
                    return out.read_bytes()
            except (ValueError, KeyError, StopIteration, subprocess.SubprocessError, OSError):
                pass
            out.unlink(missing_ok=True)
        subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-threads", "1",
                        "-ss", "%.3f" % (offset_ms / 1000), "-i", str(src),
                        "-map", "0:v:0", "-map", "0:a:0?", "-t", "10",
                        "-c:v", "libx264", "-preset", "veryfast", "-crf", "21",
                        "-pix_fmt", "yuv420p", "-threads", "2", "-c:a", "aac", "-b:a", "128k",
                        "-movflags", "+faststart", str(out)], timeout=16, check=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        probe = subprocess.check_output(["ffprobe", "-v", "error", "-select_streams", "v:0",
                                        "-show_entries", "stream=duration", "-of", "csv=p=0", str(out)],
                                       stderr=subprocess.DEVNULL, timeout=3)
        duration_ms = round(float(probe.strip()) * 1000)
        if not (min_ms - 120 <= duration_ms <= 10120 and 2048 <= out.stat().st_size <= MAX_BYTES):
            raise ValueError("incomplete window")
        return out.read_bytes()


def from_window(video_id, start_ms):
    now = time.monotonic()
    with _CACHE_LOCK:
        for key, (expires, _) in list(_WINDOWS.items()):
            if expires <= now:
                del _WINDOWS[key]
        def covers(key):
            return key[0] == video_id and 0 <= start_ms - key[1] <= WINDOW_MS - 10000
        key = next((k for k in reversed(_WINDOWS) if covers(k)), None)
        if key:
            data = _WINDOWS[key][1]
            _WINDOWS.move_to_end(key)
            producer = False
        else:
            data = None
            key = next((k for k in _LOADING if covers(k)), None)
            producer = key is None
            if producer:
                key = (video_id, max(0, start_ms - 4000))
                task = _LOADING[key] = Future()
            else:
                task = _LOADING[key]
    if producer:
        try:
            data = prepare_uncached(video_id, key[1] / 1000, True, window=True)
            with _CACHE_LOCK:
                _WINDOWS[key] = (time.monotonic() + CACHE_TTL_SECONDS, data)
                while len(_WINDOWS) > 10 or sum(len(v[1]) for v in _WINDOWS.values()) > WINDOW_MEMORY:
                    _WINDOWS.popitem(last=False)
            task.set_result(data)
        except BaseException as exc:
            task.set_exception(exc)
            raise
        finally:
            with _CACHE_LOCK:
                del _LOADING[key]
    elif data is None:
        data = task.result()
    with _CACHE_LOCK:
        total = _LENGTHS.get(video_id)
    expected = min(10000, max(400, total - start_ms)) if total else 400
    clip = cut_window(data, start_ms - key[1], expected)
    print("CLIP_WINDOW_%s startMs=%s baseMs=%s" %
          ("NEW" if producer else "HIT", start_ms, key[1]), flush=True)
    return clip


def prepare(video_id, start_seconds):
    global _LAST_PLAYER
    if not ID.fullmatch(str(video_id)) or not 0 <= float(start_seconds) <= 7200:
        raise ValueError("invalid clip")
    _LAST_PLAYER = time.monotonic()
    # Reuse an exact 10-second MP4 across different rooms and backend pods.
    # Cache no URLs/tokens/account data; bounded by TTL and total byte size.
    key = (str(video_id), round(float(start_seconds) * 1000))
    now = time.monotonic()
    with _CACHE_LOCK:
        for existing, item in list(_CACHE.items()):
            if item[0] <= now:
                del _CACHE[existing]
        hit = _CACHE.get(key)
        if hit is not None:
            _CACHE.move_to_end(key)
            print("CLIP_CACHE_HIT videoId=%s startMs=%s bytes=%s" %
                  (video_id, key[1], len(hit[1])), flush=True)
            return hit[1]
        task = _PENDING.get(key)
        producer = task is None
        if producer:
            if not SEM.acquire(blocking=False):
                raise ClipBusy()
            task = _PENDING[key] = Future()
    if not producer:
        return task.result()
    try:
        try:
            clip = (from_window(video_id, key[1]) if WINDOWS_ENABLED
                    else prepare_uncached(video_id, start_seconds, True))
        except (subprocess.SubprocessError, OSError, ValueError, RuntimeError) as exc:
            if not WINDOWS_ENABLED or (isinstance(exc, RuntimeError) and
                    not str(exc).startswith("YOUTUBE_IMPORT_UNAVAILABLE")):
                raise  # Never retry a refusal or an access challenge.
            print("CLIP_WINDOW_FALLBACK reason=" + type(exc).__name__, flush=True)
            clip = prepare_uncached(video_id, start_seconds, True)
        with _CACHE_LOCK:
            _CACHE[key] = (time.monotonic() + CACHE_TTL_SECONDS, clip)
            _CACHE.move_to_end(key)
            size = sum(len(item[1]) for item in _CACHE.values())
            while len(_CACHE) > 20 or size > CACHE_MAX_BYTES:
                _, removed = _CACHE.popitem(last=False)
                size -= len(removed[1])
        task.set_result(clip)
        return clip
    except BaseException as error:
        task.set_exception(error)
        raise
    finally:
        with _CACHE_LOCK:
            del _PENDING[key]
            SEM.release()


class ClipBusy(Exception):
    pass

class Handler(BaseHTTPRequestHandler):
    def answer(self, status, data, mime="application/json", source_ms=None):
        self.send_response(status)
        if source_ms:
            self.send_header("X-Source-Duration-Ms", str(source_ms))
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        self.wfile.write(data)
    def do_GET(self):
        if self.path == "/health":
            return self.answer(200, b'{"ok":true}')
        if self.path == "/internal/monitor":
            received = self.headers.get("X-Hot-Hat-Clip-Token", "")
            if not TOKEN or not hmac.compare_digest(received, TOKEN):
                return self.answer(401, b'{"error":"unauthorized"}')
            with _MONITOR_LOCK:
                data = json.dumps(dict(_MONITOR)).encode()
            return self.answer(200, data)
        return self.answer(404, b'{"error":"not found"}')
    def do_POST(self):
        if self.path != "/clip":
            return self.answer(404, b'{"error":"not found"}')
        received = self.headers.get("X-Hot-Hat-Clip-Token", "")
        if not TOKEN or not hmac.compare_digest(received, TOKEN):
            return self.answer(401, b'{"error":"unauthorized"}')
        try:
            length = int(self.headers.get("Content-Length", "-1"))
            if length < 1 or length > 1000:
                return self.answer(400, b'{"error":"bad request"}')
            payload = json.loads(self.rfile.read(length))
            video_id = payload["videoId"]
            start = payload.get("startSeconds", 0)
            started_at = time.monotonic()
            try:
                clip = prepare(video_id, start)
            except ClipBusy:
                return self.answer(503, b'{"error":"busy"}')
            elapsed_ms = int((time.monotonic() - started_at) * 1000)
            print("CLIP_OK videoId=%s start=%s bytes=%s elapsedMs=%s" %
                  (video_id, start, len(clip), elapsed_ms), flush=True)
            with _CACHE_LOCK:
                duration = _LENGTHS.get(video_id)
            return self.answer(200, clip, "video/mp4", duration)
        except ValueError as e:
            return self.answer(400, json.dumps({"error":str(e)}).encode())
        except subprocess.TimeoutExpired:
            return self.answer(504, b'{"error":"extractor timeout"}')
        except Exception as e:
            msg = str(e)
            code = msg.partition(":")[0]
            if code not in ("YOUTUBE_BOT_CONFIRMATION_REQUIRED", "YOUTUBE_AGE_CONFIRMATION_REQUIRED",
                            "YOUTUBE_IMPORT_UNAVAILABLE", "YOUTUBE_SOURCE_RESTRICTED"):
                code = "YOUTUBE_IMPORT_UNAVAILABLE"
            print("CLIP_FAILED " + code, flush=True)
            return self.answer(422, json.dumps({"code":code,"error":"source unavailable"}).encode())

def _utc_now():
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())

def _version_tuple(value):
    if not re.fullmatch(r"\d{4}\.\d{1,2}\.\d{1,2}(?:\.\d+)?", str(value or "")):
        return None
    return tuple(int(part) for part in value.split("."))

def _release_status():
    installed = None
    latest = None
    try:
        result = subprocess.run(["/opt/yt-dlp/bin/yt-dlp", "--version"],
                                capture_output=True, text=True, timeout=10, check=True)
        candidate = result.stdout.strip()
        if _version_tuple(candidate):
            installed = candidate
    except (OSError, subprocess.SubprocessError):
        pass
    try:
        request = urllib.request.Request("https://pypi.org/pypi/yt-dlp/json",
                                         headers={"User-Agent": "HotHat-DependencyMonitor/1"})
        with urllib.request.urlopen(request, timeout=8) as response:
            data = json.loads(response.read(4 * 1024 * 1024))
        candidate = data.get("info", {}).get("version")
        if _version_tuple(candidate):
            latest = candidate
    except Exception:
        pass
    newer = (_version_tuple(latest) > _version_tuple(installed)
             if installed and latest else None)
    return installed, latest, newer

def _record_monitor(installed, latest, newer, error_code=None):
    with _MONITOR_LOCK:
        _MONITOR.update(installedVersion=installed, latestStable=latest,
                        updateAvailable=newer, lastCheckedUtc=_utc_now(),
                        lastErrorCode=error_code)
        if error_code is None:
            _MONITOR.update(state="OK", consecutiveFailures=0,
                            lastSuccessUtc=_MONITOR["lastCheckedUtc"])
        else:
            _MONITOR["consecutiveFailures"] += 1
            _MONITOR["state"] = ("UPDATE_AVAILABLE" if newer else
                "AUTH_OR_SOURCE_REFUSED" if error_code in (
                    "YOUTUBE_AGE_CONFIRMATION_REQUIRED", "YOUTUBE_BOT_CONFIRMATION_REQUIRED")
                else "IMPORT_FAILED")
        snapshot = dict(_MONITOR)
    print("CLIP_MONITOR " + json.dumps(snapshot, sort_keys=True), flush=True)
    if snapshot["consecutiveFailures"] >= 2:
        print("CLIP_MONITOR_ALERT " + json.dumps(snapshot, sort_keys=True), flush=True)
    return snapshot

def smoke():
    # Use a configured, authorized test video. Never remove/evade source checks.
    video_id = os.environ.get("HOT_HAT_CLIP_SOURCE_SMOKE_ID", "").strip()
    installed, latest, newer = _release_status()
    if not ID.fullmatch(video_id):
        with _MONITOR_LOCK:
            _MONITOR.update(state="SMOKE_NOT_CONFIGURED", installedVersion=installed,
                            latestStable=latest, updateAvailable=newer, lastCheckedUtc=_utc_now())
            snapshot = dict(_MONITOR)
        print("CLIP_MONITOR " + json.dumps(snapshot, sort_keys=True), flush=True)
        return
    if not SEM.acquire(blocking=False):
        return
    try:
        # Bypass the local cache only, to verify the live authorized import.
        started = time.monotonic()
        if WINDOWS_ENABLED:
            source = prepare_uncached(video_id, 0, True, window=True)
            with _CACHE_LOCK:
                length = _LENGTHS.get(video_id)
            clip = cut_window(source, 0, min(length or 400, 10000))
            ready = time.monotonic()
            seek_ms = None
            if length and length >= 17750:
                # The nearby seek must use only the local media window.
                cut_window(source, 7750, 10000)
                seek_ms = round(1000 * (time.monotonic() - ready))
            far_ms = None
            if _RESIDENT and length and length >= 101250 and time.monotonic() - _LAST_PLAYER > 120:
                # The configured, authorized monitor sample only. Exercise a distant seek too.
                far = time.monotonic()
                other = prepare_uncached(video_id, 87.25, True, window=True)
                cut_window(other, 4000, 10000)
                far_ms = round(1000 * (time.monotonic() - far))
            print("CLIP_SOURCE_TIMING firstMediaMs=%d localSeekMs=%s farSeekMs=%s" %
                  (round(1000 * (ready - started)), seek_ms, far_ms), flush=True)
        else:
            clip = prepare_uncached(video_id, 0, True)
        print("CLIP_SOURCE_SMOKE_OK id=%s bytes=%s" % (video_id, len(clip)), flush=True)
        _record_monitor(installed, latest, newer)
    except Exception as error:
        # Never log signed media URLs, cookie values or raw extractor output.
        code = str(error).partition(":")[0]
        if code not in ("YOUTUBE_AGE_CONFIRMATION_REQUIRED", "YOUTUBE_BOT_CONFIRMATION_REQUIRED",
                        "YOUTUBE_IMPORT_UNAVAILABLE"):
            code = "EXTRACTOR_TIMEOUT" if isinstance(error, subprocess.TimeoutExpired) else "IMPORT_FAILED"
        print("CLIP_SOURCE_SMOKE_FAILED id=%s code=%s" % (video_id, code), flush=True)
        _record_monitor(installed, latest, newer, code)
    finally:
        SEM.release()

def prime_player():
    # Once per container. Only use the operator's configured test ID.
    # No user query, arbitrary URL, media download or periodic keepalive.
    sample = os.environ.get("HOT_HAT_CLIP_SOURCE_SMOKE_ID", "").strip()
    if (not _RESIDENT or not WINDOWS_ENABLED or not ID.fullmatch(sample)
            or os.environ.get("HOT_HAT_PLAYER_CACHE", "1") == "0"
            or time.monotonic() - _LAST_PLAYER < 120 or not SEM.acquire(blocking=False)):
        return False
    try:
        prepare_uncached(sample, 0, True, window=True, init_only=True)
        return True
    except Exception:
        print("CLIP_PLAYER_INIT_UNAVAILABLE", flush=True)
        return False
    finally:
        SEM.release()


def monitor_loop():
    # Load the static player while the game or internet panel is opening.
    # Measure actual first media access on the other worker, only when idle.
    time.sleep(20 if prime_player() else 120)
    while True:
        with _CACHE_LOCK:
            active = bool(_PENDING) or time.monotonic() - _LAST_PLAYER < 120
        if active:
            time.sleep(120)
            continue
        try:
            smoke()
        except Exception:
            print("CLIP_MONITOR_INTERNAL_ERROR", flush=True)
        time.sleep(12 * 60 * 60)

if __name__ == "__main__":
    if sys.argv[1:] == ["--window-worker"]:
        _worker_main()
        sys.exit(0)
    if _RESIDENT and WINDOWS_ENABLED:
        for _ in range(2):
            worker = _Worker()
            worker.start()
            _WORKERS.append(worker)
    port = int(os.environ.get("PORT", "8080"))
    server = ThreadingHTTPServer(("0.0.0.0",port), Handler)
    # Report metadata at startup even without a video request. The temporary
    # file is private and immediately removed. Never expose diagnostics via HTTP.
    with tempfile.TemporaryDirectory(prefix="hat-auth-check-") as temp:
        _authorized_cookie_file(temp, report=True)
    threading.Thread(target=monitor_loop, daemon=True).start()
    print("CLIP_SOURCE_STARTED port=%s" % port, flush=True)
    server.serve_forever()
