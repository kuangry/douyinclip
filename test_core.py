"""Offline regression tests for link handling and reliable file downloads."""
import json
import socket
import tempfile
import threading
import time
import unittest
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from douyin_core import (
    Cancelled, ExtractionError, Extractor, VideoInfo, _MediaRedirects, _SourceRedirects,
    detail_from_html, extract_share_url, info_from_detail, is_public_host, safe_filename,
    validate_media_url, validate_source_url, video_id_from_url,
)

VID = "7714822280282475810"
PAYLOAD = b"\x00\x00\x00\x18ftypisom\x00\x00\x02\x00isommp42" + b"x" * (300 * 1024)


def detail(vid=VID):
    return {"aweme_id": vid, "desc": "中文测试 / 视频", "author": {"nickname": "作者"},
            "video": {"duration": 12345, "width": 1920, "height": 1080,
                      "play_addr": {"url_list": ["https://example.com/video.mp4"]}}}


class LinkTests(unittest.TestCase):
    def test_full_share_text_with_chinese_punctuation(self):
        self.assertEqual(extract_share_url("3.21 复制打开抖音 看视频 https://v.douyin.com/ABC123/，复制此链接！"),
                         "https://v.douyin.com/ABC123/")

    def test_without_scheme_and_bare_id(self):
        self.assertEqual(extract_share_url("v.douyin.com/abc/"), "https://v.douyin.com/abc/")
        self.assertEqual(extract_share_url(VID), f"https://www.douyin.com/video/{VID}")

    def test_same_link_can_appear_twice(self):
        self.assertEqual(extract_share_url("https://v.douyin.com/a/ https://v.douyin.com/a/"),
                         "https://v.douyin.com/a/")

    def test_multiple_videos_are_not_silently_dropped(self):
        with self.assertRaisesRegex(ExtractionError, "多个"):
            extract_share_url("https://v.douyin.com/a/ https://v.douyin.com/b/")

    def test_invalid_and_deceptive_hosts(self):
        for url in ("https://douyin.com.evil.test/video/" + VID,
                    "https://www.douyin.com@127.0.0.1/video/" + VID,
                    "file:///c:/test.mp4", "https://www.douyin.com:1234/video/" + VID):
            with self.subTest(url=url), self.assertRaises(ExtractionError):
                validate_source_url(url)

    def test_id_variants(self):
        for url in (f"https://www.douyin.com/video/{VID}",
                    f"https://www.iesdouyin.com/share/video/{VID}/?x=1",
                    f"https://www.douyin.com/jingxuan?modal_id={VID}"):
            self.assertEqual(video_id_from_url(url), VID)
        self.assertIsNone(video_id_from_url("https://www.douyin.com/user/someone"))

    def test_external_redirect_is_refused(self):
        with self.assertRaises(ExtractionError):
            _SourceRedirects().redirect_request(None, None, 302, "", {}, "http://localhost/private")

    def test_mobile_metadata(self):
        info = info_from_detail(detail(), VID, "test")
        self.assertEqual(info.duration, 12.345)
        self.assertEqual((info.width, info.height), (1920, 1080))
        self.assertEqual(info.author, "作者")

    def test_mismatched_and_photo_posts_rejected(self):
        with self.assertRaisesRegex(ExtractionError, "不一致"):
            info_from_detail(detail("7777777777777777777"), VID, "test")
        value = detail()
        value["images"] = [{"url_list": ["https://example.com/a.jpg"]}]
        with self.assertRaisesRegex(ExtractionError, "图文"):
            info_from_detail(value, VID, "test")

    def test_embedded_html_only_selects_requested_video(self):
        data = {"recommendations": [detail("7777777777777777777")], "loaderData": {"target": detail()}}
        page = '<script>window._ROUTER_DATA = ' + json.dumps(data) + ';</script>'
        self.assertEqual(detail_from_html(page, VID)["aweme_id"], VID)
        self.assertIsNone(detail_from_html(page, "8888888888888888888"))

    def test_short_link_redirect_then_api(self):
        extractor = Extractor()
        calls = []
        def fake_page(url, timeout=15):
            calls.append(url)
            if "v.douyin.com" in url:
                return "<html>share</html>", f"https://www.iesdouyin.com/share/video/{VID}/"
            return json.dumps({"aweme_details": [detail()]}), url
        extractor._page = fake_page
        info = extractor.resolve("分享 https://v.douyin.com/abc/")
        self.assertEqual(info.video_id, VID)
        self.assertEqual(len(calls), 2)

    def test_filename_does_not_contain_windows_reserved_chars(self):
        name = safe_filename('CON<>:"/\\|?*\n .', VID)
        self.assertNotRegex(name, r'[<>:"/\\|?*\x00-\x1f]')
        self.assertTrue(name.endswith(VID + ".mp4"))

    def test_public_host_checks(self):
        for value in ("127.0.0.1", "localhost", "10.0.0.5", "192.168.1.1",
                      "169.254.169.254", "::1", "0.0.0.0"):
            with self.subTest(host=value):
                self.assertFalse(is_public_host(value))
        for value in ("douyin.com", "www.iesdouyin.com", "8.8.8.8"):
            with self.subTest(host=value):
                self.assertTrue(is_public_host(value))

    def test_media_url_requires_https_public_host(self):
        for value in ("http://example.com/a.mp4", "https://127.0.0.1/a.mp4",
                      "https://user:pass@v.douyin.com/a.mp4", "https://v.douyin.com:8443/a.mp4",
                      "file:///c:/a.mp4", "//127.0.0.1/a.mp4", 123):
            with self.subTest(url=value):
                self.assertIsNone(validate_media_url(value))
        self.assertEqual(validate_media_url("//v.douyin.com/a.mp4"),
                         "https://v.douyin.com/a.mp4")

    def test_media_redirect_does_not_forward_cookies(self):
        handler = _MediaRedirects(check_public=False)
        request = urllib.request.Request("https://v.douyin.com/a.mp4")
        request.add_header("Cookie", "session=secret")
        with patch.object(urllib.request.HTTPRedirectHandler, "redirect_request",
                          return_value=request):
            redirected = handler.redirect_request(request, None, 302, "", {},
                                                  "https://cdn.douyin.com/b.mp4")
        self.assertIsNone(redirected.get_header("Cookie"))

    def test_media_redirect_refuses_private_host(self):
        handler = _MediaRedirects()
        with self.assertRaises(ExtractionError):
            handler.redirect_request(None, None, 302, "", {}, "http://127.0.0.1/admin")

    def test_duration_uses_api_milliseconds_even_for_small_values(self):
        for milliseconds in (50, 100, 12.345, 120000):
            with self.subTest(value=milliseconds):
                value = detail()
                value["video"]["duration"] = milliseconds
                self.assertEqual(info_from_detail(value, VID, "test").duration, milliseconds / 1000)

    def test_nonfinite_metadata_and_unexpected_optional_shapes_are_safe(self):
        value = detail()
        value["video"].update(duration="NaN", width="Infinity", height=-10, bit_rate=42)
        value["author"] = ["unexpected"]
        info = info_from_detail(value, VID, "test")
        self.assertEqual((info.duration, info.width, info.height), (0, 0, 0))
        self.assertEqual(info.author, "未知作者")

    def test_signed_url_is_not_html_decoded_again(self):
        url = "https://cdn.example.com/file.mp4?signature=a&amp;b&key=%26amp%3B"
        self.assertEqual(validate_media_url(url), url)
        value = detail()
        value["video"]["play_addr"]["url_list"] = [url]
        self.assertEqual(info_from_detail(value, VID, "test").urls, [url])

    def test_json_script_wrappers_preserve_signed_media_urls(self):
        import html
        import urllib.parse
        value = detail()
        url = "https://cdn.example.com/video.mp4?signature=a&amp;b&key=%26amp%3B"
        value["video"]["play_addr"]["url_list"] = [url]
        raw = json.dumps({"target": value})
        for script_id in ("RENDER_DATA", "__NEXT_DATA__"):
            for encoded in (raw, urllib.parse.quote(raw), html.escape(raw)):
                with self.subTest(script_id=script_id, encoded=encoded[:30]):
                    page = f'<script id="{script_id}">{encoded}</script>'
                    parsed = detail_from_html(page, VID)
                    self.assertIsNotNone(parsed)
                    self.assertEqual(info_from_detail(parsed, VID, "test").urls, [url])

    def test_broken_http_response_uses_fallback_parser(self):
        import http.client
        extractor = Extractor()
        expected = info_from_detail(detail(), VID, "fixture")
        with patch.object(extractor, "_page", side_effect=http.client.IncompleteRead(b"")) as pages, \
                patch.object(extractor, "_resolve_ytdlp", return_value=expected) as fallback:
            self.assertIs(extractor.resolve(VID), expected)
        self.assertEqual(pages.call_count, 2)
        fallback.assert_called_once_with(VID)

    def test_original_vid_query_is_still_supported(self):
        self.assertEqual(video_id_from_url(f"https://www.douyin.com/?vid={VID}"), VID)

    def test_numeric_loopback_aliases_are_rejected_without_dns(self):
        with patch("douyin_core.socket.getaddrinfo", side_effect=AssertionError("unexpected DNS")):
            for host in ("127.1", "2130706433", "0x7f000001", "0177.0.0.1", "example.local"):
                with self.subTest(host=host):
                    self.assertFalse(is_public_host(host))
            self.assertIsNotNone(validate_media_url("https://cdn.example.com/file.mp4"))

    def test_dns_must_resolve_only_to_public_addresses(self):
        private = [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("10.0.0.5", 443))]
        public = [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("8.8.8.8", 443))]
        for answers, expected in ((private, False), (private + public, False), ([], False), (public, True)):
            with self.subTest(answers=answers), patch("douyin_core.socket.getaddrinfo", return_value=answers):
                self.assertEqual(is_public_host("cdn.example.com", resolve=True), expected)
        with patch("douyin_core.socket.getaddrinfo", side_effect=socket.gaierror()):
            self.assertFalse(is_public_host("cdn.example.com", resolve=True))

    def test_fake_ip_dns_answers_are_allowed_only_for_hostnames(self):
        from douyin_core import _require_public_endpoint
        for addresses in (("198.18.6.212",), ("198.19.255.254", "8.8.8.8")):
            answers = [(socket.AF_INET, socket.SOCK_STREAM, 6, "", (address, 443))
                       for address in addresses]
            with self.subTest(addresses=addresses), \
                    patch("douyin_core.socket.getaddrinfo", return_value=answers):
                _require_public_endpoint("https://v.douyin.com/abc/")
                _require_public_endpoint("https://cdn.example.com/video.mp4")
        for address in ("198.18.6.212", "198.19.255.254"):
            with self.subTest(address=address), self.assertRaises(ExtractionError):
                _require_public_endpoint(f"https://{address}/video.mp4")
            self.assertIsNone(validate_media_url(f"https://{address}/video.mp4"))

    def test_fake_ip_dns_mixed_with_private_address_is_rejected(self):
        from douyin_core import _require_public_endpoint
        for address in ("10.0.0.5", "127.0.0.1", "169.254.169.254"):
            answers = [(socket.AF_INET, socket.SOCK_STREAM, 6, "", (ip, 443))
                       for ip in ("198.18.6.212", address)]
            with self.subTest(address=address), \
                    patch("douyin_core.socket.getaddrinfo", return_value=answers), \
                    self.assertRaises(ExtractionError):
                _require_public_endpoint("https://v.douyin.com/abc/")

    def test_fake_ip_proxy_redirects_keep_hostname_and_strip_cookies(self):
        answers = [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("198.18.6.212", 443))]
        target = "https://cdn.example.com/video.mp4?signature=a%2Fb"
        request = urllib.request.Request("https://media.example.com/start",
                                         headers={"Cookie": "must-not-forward"})
        with patch("douyin_core.socket.getaddrinfo", return_value=answers):
            redirected = _MediaRedirects().redirect_request(request, None, 302, "", {}, target)
            self.assertEqual(redirected.full_url, target)
            self.assertIsNone(redirected.get_header("Cookie"))
            shared = _SourceRedirects().redirect_request(request, None, 302, "", {},
                                                        f"https://www.iesdouyin.com/share/video/{VID}/")
            self.assertEqual(shared.host, "www.iesdouyin.com")

    def test_dns_lookup_failure_reports_network_error_instead_of_private_host(self):
        from douyin_core import _require_public_endpoint
        with patch("douyin_core.socket.getaddrinfo", side_effect=socket.gaierror()):
            with self.assertRaisesRegex(ExtractionError, "无法解析服务器域名"):
                _require_public_endpoint("https://v.douyin.com/abc/")

    def test_media_redirect_rejects_hostname_resolving_to_private_address(self):
        answers = [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("127.0.0.1", 443))]
        with patch("douyin_core.socket.getaddrinfo", return_value=answers), self.assertRaises(ExtractionError):
            _MediaRedirects().redirect_request(None, None, 302, "", {}, "https://private.example.com/file.mp4")

    def test_initial_download_rejects_private_dns_before_opening(self):
        answers = [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("192.168.1.3", 443))]
        extractor = Extractor()
        info = info_from_detail(detail(), VID, "test")
        with tempfile.TemporaryDirectory() as temp, \
                patch("douyin_core.socket.getaddrinfo", return_value=answers), \
                patch.object(extractor.media_opener, "open") as opener:
            with self.assertRaises(ExtractionError):
                extractor.download(info, temp)
            opener.assert_not_called()
            self.assertEqual(list(Path(temp).iterdir()), [])

    def test_cookie_directory_and_oversized_file_are_rejected_in_core(self):
        with tempfile.TemporaryDirectory() as temp:
            with self.assertRaises(ExtractionError):
                Extractor(cookie_file=temp)
            path = Path(temp) / "oversized.txt"
            with path.open("wb") as stream:
                stream.truncate(2 * 1024 * 1024 + 1)
            with self.assertRaises(ExtractionError):
                Extractor(cookie_file=str(path))

    def test_cookie_input_is_never_rewritten(self):
        with tempfile.TemporaryDirectory() as temp:
            original = Path(temp) / "cookies.txt"
            original.write_text("# Netscape HTTP Cookie File\n.douyin.com\tTRUE\t/\tFALSE\t2147483647\ttest\tabc\n", encoding="utf-8")
            before = original.read_bytes()
            cookie_paths = []
            class FakeYDL:
                def __init__(self, options):
                    self.options = options
                def __enter__(self):
                    cookie_paths.append(Path(self.options["cookiefile"]))
                    Path(self.options["cookiefile"]).write_text("changed by upstream")
                    return self
                def __exit__(self, *args):
                    return False
                def extract_info(self, url, download):
                    return {"id": VID, "url": "https://example.com/a.mp4", "protocol": "https"}
            with patch.dict("sys.modules", {"yt_dlp": SimpleNamespace(YoutubeDL=FakeYDL)}):
                Extractor(cookie_file=str(original))._resolve_ytdlp(VID)
            self.assertEqual(original.read_bytes(), before)
            self.assertTrue(cookie_paths)
            self.assertFalse(cookie_paths[0].exists())


class FixtureHandler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        if self.path == "/blocked":
            self.send_response(200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Content-Length", str(len(PAYLOAD)))
            self.end_headers()
            self.wfile.write(PAYLOAD[:1024])
            self.wfile.flush()
            self.server.blocked_started.set()
            self.server.release_blocked.wait(3)
            self.close_connection = True
            return
        if self.path == "/bad-chunk":
            self.send_response(200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Transfer-Encoding", "chunked")
            self.end_headers()
            try:
                self.wfile.write(f"{len(PAYLOAD):x}\r\n".encode() + PAYLOAD + b"\r\nbad-size\r\n")
                self.wfile.flush()
            except OSError:
                pass
            self.close_connection = True
            return
        if self.path == "/html":
            payload, content_type, size = b"<html>login needed</html>", "video/mp4", None
        elif self.path == "/truncated":
            payload, content_type, size = PAYLOAD[:1024], "video/mp4", len(PAYLOAD)
        else:
            payload, content_type, size = PAYLOAD, "video/mp4", len(PAYLOAD)
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        if self.path != "/no-length":
            self.send_header("Content-Length", str(size if size is not None else len(payload)))
        self.send_header("Connection", "close")
        self.end_headers()
        try:
            self.wfile.write(payload)
        except (ConnectionError, OSError):
            pass


class DownloadTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), FixtureHandler)
        cls.server.blocked_started = threading.Event()
        cls.server.release_blocked = threading.Event()
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()
        cls.base = f"http://127.0.0.1:{cls.server.server_port}"

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join(timeout=3)

    def extractor(self, **kwargs):
        # The bundled fixture server is a trusted local test target; production
        # still requires HTTPS public hosts via the default validator.
        def local_only(value):
            return value if isinstance(value, str) and value.startswith(self.base + "/") else None
        kwargs.setdefault("media_url_validator", local_only)
        return Extractor(**kwargs)

    def info(self, *paths):
        return VideoInfo(VID, "测试视频", "作者", 1.0, 1080, 1920,
                         [self.base + path for path in paths], "fixture")

    def test_complete_file_and_duplicate_names(self):
        with tempfile.TemporaryDirectory() as temp:
            extractor = self.extractor()
            first = extractor.download(self.info("/ok"), temp)
            second = extractor.download(self.info("/ok"), temp)
            self.assertNotEqual(first, second)
            self.assertEqual(first.read_bytes(), PAYLOAD)
            self.assertEqual(second.read_bytes(), PAYLOAD)
            self.assertFalse(list(Path(temp).glob("*.part")))

    def test_html_response_is_never_saved_as_video(self):
        with tempfile.TemporaryDirectory() as temp:
            with self.assertRaises(ExtractionError):
                self.extractor().download(self.info("/html"), temp)
            self.assertEqual(list(Path(temp).iterdir()), [])

    def test_incomplete_response_does_not_publish_file(self):
        with tempfile.TemporaryDirectory() as temp:
            with self.assertRaises(ExtractionError):
                self.extractor().download(self.info("/truncated"), temp)
            self.assertEqual(list(Path(temp).iterdir()), [])

    def test_fallback_cdn_after_invalid_response(self):
        with tempfile.TemporaryDirectory() as temp:
            path = self.extractor().download(self.info("/html", "/ok"), temp)
            self.assertEqual(path.read_bytes(), PAYLOAD)

    def test_cancel_removes_partial_file(self):
        cancel = threading.Event()
        def emit(event):
            if event["type"] == "progress":
                cancel.set()
        with tempfile.TemporaryDirectory() as temp:
            with self.assertRaises(Cancelled):
                self.extractor(cancel_event=cancel, emit=emit).download(self.info("/ok"), temp)
            self.assertEqual(list(Path(temp).iterdir()), [])

    def test_unknown_content_length_still_finishes(self):
        events = []
        with tempfile.TemporaryDirectory() as temp:
            path = self.extractor(emit=events.append).download(self.info("/no-length"), temp)
            self.assertEqual(path.read_bytes(), PAYLOAD)
        self.assertEqual(events[-1]["message"], "视频已保存。")
        self.assertEqual(events[-2]["downloaded"], len(PAYLOAD))

    def check_blocked_cancel(self, *, page=False):
        extractor = self.extractor()
        failures = []
        self.server.blocked_started.clear()
        self.server.release_blocked.clear()
        with tempfile.TemporaryDirectory() as temp:
            def work():
                try:
                    if page:
                        with patch("douyin_core.validate_source_url", side_effect=lambda url: url), \
                                patch("douyin_core._require_public_endpoint"):
                            extractor._page(self.base + "/blocked")
                    else:
                        extractor.download(self.info("/blocked"), temp)
                except BaseException as error:
                    failures.append(error)

            worker = threading.Thread(target=work, daemon=True)
            worker.start()
            canceller = None
            cancelled = threading.Event()
            try:
                self.assertTrue(self.server.blocked_started.wait(1))
                deadline = time.monotonic() + 1
                while extractor._active_socket is None and time.monotonic() < deadline:
                    time.sleep(0.005)
                self.assertIsNotNone(extractor._active_socket)
                def cancel():
                    extractor.cancel()
                    cancelled.set()
                canceller = threading.Thread(target=cancel, daemon=True)
                canceller.start()
                self.assertTrue(cancelled.wait(0.5), "cancel() blocked on the network read")
                worker.join(timeout=1)
                self.assertFalse(worker.is_alive(), "request did not stop before server release")
            finally:
                self.server.release_blocked.set()
                worker.join(timeout=4)
                if canceller is not None:
                    canceller.join(timeout=4)
            self.assertEqual(len(failures), 1)
            self.assertIsInstance(failures[0], Cancelled)
            self.assertIsNone(extractor._active_response)
            self.assertEqual(list(Path(temp).iterdir()), [])

    def test_cancel_interrupts_blocked_download_without_freezing_caller(self):
        self.check_blocked_cancel()

    def test_cancel_interrupts_blocked_share_page(self):
        self.check_blocked_cancel(page=True)

    def test_broken_chunked_response_tries_next_cdn(self):
        with tempfile.TemporaryDirectory() as temp:
            result = self.extractor().download(self.info("/bad-chunk", "/ok"), temp)
            self.assertEqual(result.read_bytes(), PAYLOAD)
            self.assertFalse(list(Path(temp).glob("*.part")))

    def test_ytdlp_rejects_insecure_media_url(self):
        fake_result = {"id": VID, "url": "http://example.com/a.mp4", "protocol": "https"}
        class FakeYDL:
            def __init__(self, options):
                pass
            def __enter__(self):
                return self
            def __exit__(self, *args):
                return False
            def extract_info(self, url, download):
                return fake_result
        with patch.dict("sys.modules", {"yt_dlp": SimpleNamespace(YoutubeDL=FakeYDL)}):
            with self.assertRaisesRegex(ExtractionError, "地址"):
                Extractor()._resolve_ytdlp(VID)


if __name__ == "__main__":
    unittest.main(verbosity=2)
