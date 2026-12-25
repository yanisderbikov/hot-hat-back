import base64
import importlib.util
import os
import tempfile
import unittest
from subprocess import CompletedProcess
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location(
    "clip_server", Path(__file__).with_name("clip_server.py"))
clip_server = importlib.util.module_from_spec(spec)
spec.loader.exec_module(clip_server)

class AgeVerifiedSessionTests(unittest.TestCase):
    def test_missing_cookie_secret_keeps_anonymous_path(self):
        with patch.dict(os.environ, {}, clear=True), tempfile.TemporaryDirectory() as d:
            self.assertIsNone(clip_server._authorized_cookie_file(d))

    def test_filters_foreign_domains_and_sets_strict_private_permissions(self):
        txt = ("# Netscape HTTP Cookie File\n"
               ".youtube.com\tTRUE\t/\tTRUE\t2100000000\tSAPISID\tfake-test-value\n"
               "example.com\tFALSE\t/\tFALSE\t2100000000\tSID\tignore-this\n"
               ".google.com\tTRUE\t/\tTRUE\t2100000000\tSID\tfake-test-value2\n")
        with patch.dict(os.environ, {
                clip_server.AUTH_COOKIES_ENV: base64.b64encode(txt.encode()).decode()
            }), tempfile.TemporaryDirectory() as d:
            f = clip_server._authorized_cookie_file(d)
            self.assertIsNotNone(f)
            result = f.read_text()
            self.assertIn(".youtube.com",result)
            self.assertIn(".google.com",result)
            self.assertNotIn("example.com",result)
            self.assertEqual(f.stat().st_mode & 0o777, 0o600)

    def test_rejects_invalid_base64_or_non_netscape_file(self):
        for value in ("%%%not-base64", base64.b64encode(b"no header\n").decode()):
            with self.subTest(value=value), patch.dict(os.environ, {
                clip_server.AUTH_COOKIES_ENV:value
            }), tempfile.TemporaryDirectory() as d:
                self.assertIsNone(clip_server._authorized_cookie_file(d))
                self.assertEqual(list(Path(d).glob("*")), [])

    def test_session_summary_reports_only_counts_and_expiry_metadata(self):
        lines = [
            ".youtube.com\tTRUE\t/\tTRUE\t900\tSID\tDO_NOT_LOG_EXPIRED",
            ".youtube.com\tTRUE\t/\tTRUE\t2000\tSAPISID\tDO_NOT_LOG_VALID",
            ".youtube.com\tTRUE\t/\tTRUE\t0\tHSID\tDO_NOT_LOG_SESSION",
            ".youtube.com\tTRUE\t/\tTRUE\tbad\tSSID\tDO_NOT_LOG_INVALID",
        ]
        summary = clip_server._cookie_session_summary(lines, now=1000)
        self.assertEqual(summary["total"], 4)
        self.assertEqual(summary["loginExpired"], 1)
        self.assertEqual(summary["loginUnexpired"], 1)
        self.assertEqual(summary["loginSession"], 1)
        self.assertEqual(summary["invalidExpiry"], 1)
        self.assertEqual(summary["state"], "LOGIN_COOKIES_PRESENT_NOT_VERIFIED")
        self.assertNotIn("DO_NOT_LOG", str(summary))
        self.assertEqual(clip_server._cookie_session_summary(lines[:1], now=1000)["state"],
                         "NO_UNEXPIRED_LOGIN_COOKIES")
        self.assertEqual(clip_server._cookie_session_summary([], now=1000)["state"],
                         "NO_RECOGNIZED_LOGIN_COOKIES")

    def test_age_gate_recognition(self):
        self.assertTrue(clip_server._is_age_gate("Sign in to confirm your age"))
        self.assertTrue(clip_server._is_age_gate("ERROR: This video is age-restricted"))
        self.assertFalse(clip_server._is_age_gate("Sign in to confirm you're not a bot"))

    def test_bot_sign_in_challenge_is_separate_from_age_gate(self):
        self.assertTrue(clip_server._is_bot_gate(
            "Sign in to confirm you're not a bot. This helps protect our community."))
        self.assertTrue(clip_server._is_bot_gate(
            "Sign in to confirm you’re not a bot"))
        self.assertFalse(clip_server._is_bot_gate("Sign in to confirm your age"))
        self.assertFalse(clip_server._is_bot_gate("Could not connect to YouTube"))

    def test_bot_challenge_retries_once_with_private_session_and_no_public_cookie_leak(self):
        from unittest.mock import Mock
        from subprocess import CompletedProcess
        from pathlib import Path
        video_id = "hAmi3ddwJIg"
        public_message = "ERROR: Sign in to confirm you're not a bot"
        cookie_text = ("# Netscape HTTP Cookie File\n"
                       ".youtube.com\tTRUE\t/\tTRUE\t2100000000\tSAPISID\tsecret-test-token\n")
        calls = []
        def fake_run(args, **kwargs):
            calls.append(args)
            if len(calls) == 1:
                self.assertNotIn("--cookies",args)
                return CompletedProcess(args,1,public_message)
            self.assertIn("--cookies",args)
            self.assertIn("secret-test-token",Path(args[args.index("--cookies")+1]).read_text())
            output = Path(args[args.index("--output")+1].replace("%(ext)s","mp4"))
            output.write_bytes(b"fakemp4" * 500)
            return CompletedProcess(args,0,"Video processed")
        with patch.dict(os.environ, {
            clip_server.AUTH_COOKIES_ENV:base64.b64encode(cookie_text.encode()).decode()
            }), patch.object(clip_server.subprocess,"run",side_effect=fake_run):
            data=clip_server.prepare_uncached(video_id,0)
        self.assertGreater(len(data),2048)
        self.assertEqual(len(calls),2)
        self.assertIn("--cookies",calls[1])
        self.assertNotIn("--cookies",calls[0])
        self.assertFalse(Path(calls[1][calls[1].index("--cookies")+1]).exists(),
                         "temporary authenticated cookie file is always deleted")

    def test_bot_challenge_without_auth_does_not_retry(self):
        from subprocess import CompletedProcess
        calls=[]
        def fake_run(args,**kwargs):
            calls.append(args)
            return CompletedProcess(args,1,"Sign in to confirm you're not a bot")
        with patch.dict(os.environ,{},clear=True), patch.object(
            clip_server.subprocess,"run",side_effect=fake_run):
            with self.assertRaisesRegex(RuntimeError,"YOUTUBE_BOT_CONFIRMATION_REQUIRED"):
                clip_server.prepare_uncached("hAmi3ddwJIg",0)
        self.assertEqual(len(calls),1)

    def test_monitor_stable_versions_and_failure_recovery(self):
        self.assertLess(clip_server._version_tuple("2026.10.26"),
                        clip_server._version_tuple("2026.12.12"))
        self.assertIsNone(clip_server._version_tuple("2026.12.13.dev0"))
        with patch.dict(clip_server._MONITOR, {"consecutiveFailures": 0}, clear=False):
            first = clip_server._record_monitor("2026.10.26", "2026.12.12", True,
                                               "YOUTUBE_IMPORT_UNAVAILABLE")
            self.assertEqual(first["state"], "UPDATE_AVAILABLE")
            second = clip_server._record_monitor("2026.10.26", "2026.12.12", True,
                                                "YOUTUBE_IMPORT_UNAVAILABLE")
            self.assertEqual(second["consecutiveFailures"], 2)
            third = clip_server._record_monitor("2026.12.12", "2026.12.12", False)
            self.assertEqual(third["state"], "OK")
            self.assertEqual(third["consecutiveFailures"], 0)
            self.assertIsNotNone(third["lastSuccessUtc"])

    def test_monitor_checks_uncached_and_does_not_log_raw_error(self):
        with patch.dict(os.environ, {"HOT_HAT_CLIP_SOURCE_SMOKE_ID": "abcdefghijk"}), \
                patch.object(clip_server, "_release_status", return_value=("2026.12.12", "2026.12.12", False)), \
                patch.object(clip_server, "prepare_uncached", side_effect=RuntimeError(
                    "YOUTUBE_AGE_CONFIRMATION_REQUIRED: secret-url")), \
                patch.object(clip_server, "prepare") as cached, \
                patch("builtins.print") as output:
            clip_server.smoke()
            cached.assert_not_called()
            self.assertNotIn("secret-url", str(output.call_args_list))
            self.assertIn("YOUTUBE_AGE_CONFIRMATION_REQUIRED", str(output.call_args_list))

@patch.object(clip_server, "WINDOWS_ENABLED", False)
class SharedClipTests(unittest.TestCase):
    def test_duplicate_waits_and_cache_hits_do_not_need_free_encoder(self):
        from concurrent.futures import ThreadPoolExecutor
        from threading import Event, BoundedSemaphore
        started, release = Event(), Event()

        def convert(*args):
            started.set()
            self.assertTrue(release.wait(3))
            return b"mp4"

        with patch.object(clip_server, "SEM", BoundedSemaphore(1)), \
                patch.object(clip_server, "prepare_uncached", side_effect=convert) as convert_mock, \
                patch.dict(clip_server._CACHE, {}, clear=True), ThreadPoolExecutor(2) as pool:
            first = pool.submit(clip_server.prepare, "abcdefghijk", 0)
            self.assertTrue(started.wait(2))
            second = pool.submit(clip_server.prepare, "abcdefghijk", 0)
            with self.assertRaises(clip_server.ClipBusy):
                clip_server.prepare("abcdefghijk", 1)
            release.set()
            self.assertEqual(first.result(), second.result())
            with clip_server.SEM:
                self.assertEqual(clip_server.prepare("abcdefghijk", 0), b"mp4")
            convert_mock.assert_called_once()

    def test_failed_cut_can_be_retried(self):
        with patch.dict(clip_server._CACHE, {}, clear=True), \
                patch.object(clip_server, "prepare_uncached", side_effect=[ValueError(), b"ok"]):
            with self.assertRaises(ValueError):
                clip_server.prepare("abcdefghijk", 1)
            self.assertEqual(clip_server.prepare("abcdefghijk", 1), b"ok")

class PlayerPathTest(unittest.TestCase):
    @patch.object(clip_server, "WINDOWS_ENABLED", False)
    def test_single_request_with_provisioned_session_and_duration(self):
        def run(args, **kwargs):
            self.assertIn("--cookies", args)
            self.assertIn("*7.500-17.500", args)
            self.assertIn("availability=public",args)
            self.assertNotIn("availability=private",args)
            Path(args[args.index("--output")+1].replace("%(ext)s","mp4")).write_bytes(b"v"*2500)
            Path(args[args.index("--print-to-file")+2]).write_text("31.2")
            return CompletedProcess(args,0,"")
        with patch.object(clip_server, "_authorized_cookie_file", return_value="test-only"), \
                patch.object(clip_server.subprocess,"run",side_effect=run) as runner:
            self.assertEqual(2500,len(clip_server.prepare("shotTest001",7.5)))
            self.assertEqual(31200,clip_server._LENGTHS["shotTest001"])
            runner.assert_called_once()

    def test_refusal_of_session_is_final(self):
        with patch.object(clip_server, "_authorized_cookie_file", return_value="test-only"), \
                patch.object(clip_server.subprocess,"run",return_value=CompletedProcess([],1,"Sign in to confirm you're not a bot")) as runner:
            with self.assertRaisesRegex(RuntimeError,"YOUTUBE_BOT_CONFIRMATION_REQUIRED"):
                clip_server.prepare("shotTest002",0)
            runner.assert_called_once()


class WindowTests(unittest.TestCase):
    def test_nearby_positions_share_one_copy_and_keep_milliseconds(self):
        with patch.object(clip_server, "WINDOWS_ENABLED", True), \
             patch.dict(clip_server._WINDOWS, {}, clear=True), patch.dict(clip_server._CACHE, {}, clear=True), \
             patch.object(clip_server, "prepare_uncached", return_value=b"source") as download, \
             patch.object(clip_server, "cut_window", side_effect=lambda data, pos, ms: str(pos).encode()):
            for pos in (0, 7750, 13750, 7750):
                self.assertEqual(str(pos).encode(),clip_server.prepare("windowId001", pos/1000))
            download.assert_called_once_with("windowId001",0,True,window=True)
            self.assertEqual(b"4000",clip_server.prepare("windowId001",600.25))
            self.assertEqual(2,download.call_count)

    def test_window_uses_copy_not_transcoding(self):
        def run(args, **kwargs):
            self.assertIn("*0.000-28.000", args)
            self.assertNotIn("--force-keyframes-at-cuts",args)
            self.assertNotIn("--downloader-args",args)
            Path(args[args.index("--output")+1].replace("%(ext)s","mp4")).write_bytes(b"v"*2500)
            return CompletedProcess(args,0,"")
        with patch.object(clip_server.subprocess,"run",side_effect=run):
            self.assertEqual(2500,len(clip_server.prepare_uncached("windowId001",0,window=True)))


class ResidentWindowTests(unittest.TestCase):
    def test_private_worker_only_holds_selected_public_format(self):
        from unittest.mock import MagicMock
        yt = MagicMock()
        yt.parse_options.return_value.ydl_opts = {}
        yt.parse_options.return_value.urls = ["https://www.youtube.com/watch?v=windowId001"]
        client = yt.YoutubeDL.return_value.__enter__.return_value
        raw = dict(id="windowId001", extractor_key="Youtube", availability="public",
                   duration=200, protocol="https", url="https://media.invalid/selected",
                   formats=["other"], cookies="private", http_headers={"Authorization":"private",
                   "Cookie":"private","User-Agent":"test"}, available_at=123)
        client.extract_info.return_value = raw
        held, cold = clip_server._read_window(yt, "windowId001", 0, [], None)
        self.assertFalse(cold["reuse"])
        self.assertNotIn("private",str(held))
        self.assertNotIn("formats",held)
        self.assertEqual(123,held["available_at"])
        self.assertEqual({"User-Agent":"test"},held["http_headers"])
        _, seek = clip_server._read_window(yt, "windowId001",87.25,[],held)
        self.assertTrue(seek["reuse"])
        self.assertEqual(1,client.extract_info.call_count)
        self.assertEqual(2,client.process_info.call_count)
        selected = client.process_info.call_args.args[0]
        self.assertEqual((87.25,115.25),(selected["section_start"],selected["section_end"]))
        self.assertNotIn("section_start",held)
        for flags in [dict(availability="unlisted"),dict(age_limit=18),dict(is_live=True),
                      dict(has_drm=True),dict(availability="needs_auth"),dict(protocol="file")]:
            self.assertIsNone(clip_server._public_format({**raw, **flags}))
        for flags in [dict(availability="private"),dict(availability="subscriber_only"),
                      dict(id="wrongTest01"),dict(has_drm=True)]:
            client.extract_info.return_value = {**raw, **flags}
            with self.assertRaisesRegex(RuntimeError, "YOUTUBE_SOURCE_RESTRICTED"):
                clip_server._read_window(yt,"windowId001",0,[],None)
        self.assertEqual(2,client.process_info.call_count)

    def test_public_https_playlists_and_split_tracks_preserve_no_credentials(self):
        raw = dict(id="windowId001",availability="public",protocol="m3u8_native",
                   url="https://media.invalid/selected",cookies="test-secret",available_at=125)
        self.assertIsNotNone(clip_server._public_format(raw))
        bg = {**raw,"protocol":"https","url":"https://media.invalid/audio"}
        separate = {**raw,"protocol":"m3u8_native+https","requested_formats":[raw,bg]}
        pair = clip_server._public_format(separate)
        self.assertNotIn("test-secret",str(pair))
        self.assertNotIn("url",pair)
        self.assertEqual(125,pair["requested_formats"][0]["available_at"])
        self.assertEqual("https",pair["requested_formats"][1]["protocol"])
        for changes in [dict(has_drm=True),dict(is_live=True),dict(url="file:///private")]:
            self.assertIsNone(clip_server._public_format({**separate,
                              "requested_formats":[raw,{**bg,**changes}]}))

    def test_static_player_initialization_never_reads_sample_media(self):
        from unittest.mock import MagicMock
        yt = MagicMock()
        yt.parse_options.return_value.ydl_opts = {}
        yt.parse_options.return_value.urls = ["https://www.youtube.com/watch?v=windowId001"]
        client = yt.YoutubeDL.return_value.__enter__.return_value
        client.extract_info.return_value = dict(id="windowId001", availability="public",
                                              extractor_key="Youtube",protocol="https",
                                              url="https://media.invalid/selected")
        source, result = clip_server._read_window(yt, "windowId001",0,[],None,init_only=True)
        client.extract_info.assert_called_once_with(yt.parse_options.return_value.urls[0],download=False)
        client.process_info.assert_not_called()
        self.assertIsNone(source)
        self.assertEqual(result["code"],"READY")
        with patch.object(clip_server,"_RESIDENT",True),patch.object(clip_server,"_LAST_PLAYER",0), \
             patch.dict(os.environ,{"HOT_HAT_CLIP_SOURCE_SMOKE_ID":"windowId001"}), \
             patch.object(clip_server,"prepare_uncached") as load:
            with patch.object(clip_server.time,"monotonic",return_value=1000):
                self.assertTrue(clip_server.prime_player())
            load.assert_called_once_with("windowId001",0,True,window=True,init_only=True)
            with patch.object(clip_server.time,"monotonic",return_value=1):
                self.assertFalse(clip_server.prime_player())
            self.assertEqual(1,load.call_count)

    def test_preloaded_workers_route_same_video_and_keep_independent_slot(self):
        from unittest.mock import Mock
        first, second = clip_server._Worker(), clip_server._Worker()
        first.request, second.request = Mock(), Mock()
        with patch.object(clip_server, "_WORKERS", [first,second]):
            for name in ["windowId001","windowId001","windowId002","windowId001"]:
                clip_server._resident_window([],name,0)
        self.assertEqual(3,first.request.call_count)
        self.assertEqual(1,second.request.call_count)
        self.assertFalse(first.busy)

    def test_worker_denial_is_final(self):
        with patch.object(clip_server, "_RESIDENT", True), \
                patch.object(clip_server, "_resident_window", side_effect=RuntimeError(
                    "YOUTUBE_SOURCE_RESTRICTED")), patch.object(clip_server.subprocess,"run") as run:
            with self.assertRaisesRegex(RuntimeError,"YOUTUBE_SOURCE_RESTRICTED"):
                clip_server.prepare("workerTest1",91.25)
            run.assert_not_called()


if __name__ == "__main__":
    unittest.main()
