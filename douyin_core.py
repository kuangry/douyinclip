"""Local single-video extractor. No public parsing service or browser-cookie access.

The optional yt-dlp fallback is used through its public Python API.
See THIRD_PARTY_NOTICES.md for upstream information.
"""
from __future__ import annotations

import html
import http.client
import http.cookiejar
import ipaddress
import json
import math
import os
import re
import socket
import tempfile
import threading
import time

import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable


MOBILE_UA = (
    "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) "
    "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 "
    "Mobile/15E148 Safari/604.1"
)
DESKTOP_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)
SOURCE_HOSTS = frozenset({
    "douyin.com", "www.douyin.com", "v.douyin.com", "m.douyin.com",
    "iesdouyin.com", "www.iesdouyin.com",
})
URL_RE = re.compile(
    r"(?:https?://|(?<![\w.])(?:v\.|www\.)?(?:ies)?douyin\.com/)"
    r"[^\s<>\"'，。！？；【】（）《》“”‘’\u4e00-\u9fff]+", re.I
)
MAX_PAGE = 12 * 1024 * 1024
READ_TIMEOUT_SECONDS = 2.0


class ExtractionError(Exception):
    """An actionable user-facing failure."""


class Cancelled(ExtractionError):
    pass


@dataclass
class VideoInfo:
    video_id: str
    title: str
    author: str
    duration: float
    width: int
    height: int
    urls: list[str] = field(repr=False)
    source: str = ""
    headers: dict[str, str] = field(default_factory=dict, repr=False)


def default_download_dir() -> Path:
    return Path.home() / "Downloads" / "抖音视频"


def validate_source_url(url: str) -> str:
    if not re.match(r"^https?://", url, re.I):
        url = "https://" + url
    try:
        parts = urllib.parse.urlsplit(url)
        host = (parts.hostname or "").lower()
        valid = (
            parts.scheme.lower() in {"http", "https"}
            and host in SOURCE_HOSTS
            and parts.port in {None, 80, 443}
            and not parts.username and not parts.password
            and is_public_host(host)
        )
    except ValueError:
        valid = False
    if not valid:
        raise ExtractionError("请输入抖音视频分享链接，例如 https://v.douyin.com/…")
    return urllib.parse.urlunsplit(("https", host, parts.path or "/", parts.query, ""))


def extract_share_url(text: str) -> str:
    text = text.strip()
    if not text:
        raise ExtractionError("请先粘贴抖音分享链接或完整分享文字。")
    if re.fullmatch(r"\d{15,22}", text):
        return f"https://www.douyin.com/video/{text}"
    urls = []
    for match in URL_RE.finditer(text):
        raw = html.unescape(match.group(0)).rstrip(".,;!?:)]}，。；！：）】、")
        try:
            url = validate_source_url(raw)
        except ExtractionError:
            continue
        if url not in urls:
            urls.append(url)
    if not urls:
        raise ExtractionError("没有找到抖音链接。请在抖音中点“分享 → 复制链接”，再粘贴到这里。")
    if len(urls) != 1:
        raise ExtractionError("检测到多个不同链接。此版本一次提取一个视频，请只保留一个分享链接。")
    return urls[0]


def video_id_from_url(url: str) -> str | None:
    parts = urllib.parse.urlsplit(url)
    if parts.hostname and not is_public_host(parts.hostname):
        return None
    match = re.search(r"/(?:share/)?video/(\d{15,22})(?:/|$)", parts.path)
    if match:
        return match.group(1)
    query = urllib.parse.parse_qs(parts.query)
    for key in ("modal_id", "aweme_id", "item_id", "vid"):
        value = query.get(key, [""])[0]
        if re.fullmatch(r"\d{15,22}", value):
            return value
    return None


WINDOWS_RESERVED = frozenset({
    "CON", "PRN", "AUX", "NUL",
    *(f"COM{n}" for n in range(1, 10)),
    *(f"LPT{n}" for n in range(1, 10)),
})


def safe_filename(title: str, video_id: str) -> str:
    title = re.sub(r'[<>:"/\\|?*\x00-\x1f\x7f]', "_", title)
    title = re.sub(r"\s+", " ", title).strip(" ._")[:70].rstrip(" .")
    if not title or title.split(".")[0].rstrip().upper() in WINDOWS_RESERVED:
        title = "抖音视频"
    # The numeric suffix also prevents Windows reserved device names.
    return f"{title}_{video_id}.mp4"


def _number(value: object) -> float:
    try:
        number = float(value or 0) if not isinstance(value, bool) else 0.0
        return number if math.isfinite(number) and number >= 0 else 0.0
    except (TypeError, ValueError, OverflowError):
        return 0.0


def is_public_host(host: str, *, resolve: bool = False) -> bool:
    """Check host syntax offline; resolve=True also rejects private DNS answers.

    Request and redirect boundaries resolve the host. The connection still uses
    urllib and environment proxies, so this is not DNS/IP pinning.
    """
    host = (host or "").strip().lower().rstrip(".")
    if not host or host == "localhost" or host.endswith((".localhost", ".local")):
        return False
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        # Reject numeric IPv4 aliases such as 127.1, 2130706433 and 0x7f000001.
        try:
            socket.inet_aton(host)
        except OSError:
            pass
        else:
            return False
        try:
            host = host.encode("idna").decode("ascii")
        except UnicodeError:
            return False
        if len(host) > 253 or "." not in host or not all(
            re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", label)
            for label in host.split(".")
        ):
            return False
        if not resolve:
            return True
        try:
            answers = socket.getaddrinfo(host, 443, type=socket.SOCK_STREAM)
        except OSError:
            return False
        return bool(answers) and all(is_public_host(answer[4][0]) for answer in answers)
    return ip.is_global and not (ip.is_multicast or ip.is_unspecified)


def _require_public_endpoint(url: str) -> None:
    host = urllib.parse.urlsplit(url).hostname or ""
    if not is_public_host(host):
        raise ExtractionError("网络地址无法确认为公网目标，已停止请求。")
    try:
        ipaddress.ip_address(host)
    except ValueError:
        try:
            answers = socket.getaddrinfo(host, 443, type=socket.SOCK_STREAM)
        except OSError as error:
            raise ExtractionError("无法解析服务器域名，请检查网络或代理设置。") from error
        # TUN proxies such as FlClash resolve public names into this benchmark
        # range and route those synthetic addresses themselves. Keep the name
        # for urllib/TLS, and allow it only as a DNS answer, never a URL literal.
        fake_ip_range = ipaddress.ip_network("198.18.0.0/15")
        if answers and all(
            is_public_host(answer[4][0])
            or ipaddress.ip_address(answer[4][0]) in fake_ip_range
            for answer in answers
        ):
            return
        raise ExtractionError("网络地址无法确认为公网目标，已停止请求。")



def validate_media_url(value: object) -> str | None:
    """Accept only HTTPS media URLs on public hosts, without embedded credentials."""
    if not isinstance(value, str):
        return None
    value = value.strip()
    if any(ord(char) <= 32 or ord(char) == 127 for char in value):
        return None
    if value.startswith("//"):
        value = "https:" + value
    try:
        parts = urllib.parse.urlsplit(value)
        host = (parts.hostname or "").lower()
        if (
            parts.scheme != "https"
            or not host
            or parts.username or parts.password
            or parts.port not in {None, 443}
            or not is_public_host(host)
        ):
            return None
        return value
    except ValueError:
        return None


def _http_url(value: object) -> str | None:
    """Compatibility shim retained for callers that only need a well-formed URL."""
    if not isinstance(value, str):
        return None
    value = html.unescape(value)
    if value.startswith("//"):
        value = "https:" + value
    try:
        parts = urllib.parse.urlsplit(value)
        if parts.scheme in {"http", "https"} and parts.hostname and not parts.username:
            return value
    except ValueError:
        pass
    return None


def _urls(addr: object) -> list[str]:
    if not isinstance(addr, dict):
        return []
    values = addr.get("url_list") or addr.get("urlList") or []
    if isinstance(values, str):
        values = [values]
    if not isinstance(values, (list, tuple)):
        return []
    return [u for value in values if (u := validate_media_url(value))]


def info_from_detail(detail: dict, video_id: str, source: str) -> VideoInfo:
    """Only accept metadata explicitly belonging to the requested video."""
    actual_id = str(detail.get("aweme_id") or detail.get("awemeId") or detail.get("id") or "")
    if actual_id != video_id:
        raise ExtractionError("返回的作品编号与分享链接不一致，已停止提取。")
    if detail.get("images") or detail.get("image_post_info"):
        raise ExtractionError("这个链接是图文作品。此版本支持视频作品，请换一个视频分享链接。")
    video = detail.get("video") or {}
    if not isinstance(video, dict):
        raise ExtractionError("这个作品没有可用的视频信息。")
    raw_duration = video.get("duration")
    if raw_duration is None or raw_duration == "":
        raw_duration = detail.get("duration")
    duration_value = _number(raw_duration)
    # Douyin detail APIs use milliseconds. yt-dlp uses seconds separately.
    seconds = duration_value / 1000
    candidates: list[tuple[tuple[float, ...], list[str], dict]] = []
    for key in ("play_addr_h264", "play_addr", "playAddr", "play_addr_bytevc1"):
        addr = video.get(key)
        if _urls(addr):
            compat = 0.0 if key == "play_addr_bytevc1" or video.get("is_h265") else 1.0
            candidates.append(((compat, _number(video.get("height")), 0.0), _urls(addr), video))
    variants = video.get("bit_rate") or video.get("bitRate") or []
    for variant in variants if isinstance(variants, list) else []:
        if not isinstance(variant, dict):
            continue
        addr = variant.get("play_addr") or variant.get("playAddr") or {}
        urls = _urls(addr)
        if urls and "bytevc2" not in str(addr.get("url_key", "")):
            compatible = not (variant.get("is_h265") or variant.get("is_bytevc1"))
            candidates.append(((float(compatible), _number(addr.get("height") or video.get("height")),
                                _number(variant.get("bit_rate") or variant.get("bitRate"))), urls, addr))
    if not candidates:
        addr = video.get("download_addr") or video.get("downloadAddr")
        if _urls(addr):
            candidates.append(((0.0, 0.0, 0.0), _urls(addr), video))
    if not candidates:
        raise ExtractionError("没有找到可下载的视频地址，作品可能已下架、设为私密或需要登录。")
    candidates.sort(key=lambda entry: entry[0], reverse=True)
    urls = list(dict.fromkeys(url for _, group, _ in candidates for url in group))
    chosen = candidates[0][2]
    author = detail.get("author") or {}
    if not isinstance(author, dict):
        author = {}
    return VideoInfo(
        video_id=video_id,
        title=str(detail.get("desc") or detail.get("title") or "抖音视频"),
        author=str(author.get("nickname") or author.get("unique_id") or "未知作者"),
        duration=seconds,
        width=int(_number(chosen.get("width") or video.get("width"))),
        height=int(_number(chosen.get("height") or video.get("height"))),
        urls=urls,
        source=source,
        headers={"User-Agent": MOBILE_UA, "Referer": "https://www.iesdouyin.com/"},
    )


def _find_detail(data: object, video_id: str, depth: int = 0) -> dict | None:
    # Embedded pages contain recommendation items too; never take the first video.
    if depth > 14:
        return None
    if isinstance(data, dict):
        actual = str(data.get("aweme_id") or data.get("awemeId") or data.get("id") or "")
        if actual == video_id and ("video" in data or "images" in data):
            return data
        for child in data.values():
            found = _find_detail(child, video_id, depth + 1)
            if found:
                return found
    elif isinstance(data, list):
        for child in data:
            found = _find_detail(child, video_id, depth + 1)
            if found:
                return found
    return None


def detail_from_html(page: str, video_id: str) -> dict | None:
    for match in re.finditer(r"(?:window\.)?_ROUTER_DATA\s*=\s*", page):
        try:
            decoder = json.JSONDecoder()
            data, _ = decoder.raw_decode(page[match.end():].lstrip())
            found = _find_detail(data, video_id)
            if found:
                return found
        except (ValueError, RecursionError):
            pass
    for match in re.finditer(r"<script\b[^>]*\bid=[\"'](?:RENDER_DATA|__NEXT_DATA__)[\"'][^>]*>(.*?)</script>", page, re.S | re.I):
        # Parse the JSON wrapper first; decoding its signed URL values would
        # change percent escapes or literal entity-looking signature bytes.
        raw = match.group(1).strip()
        for candidate in dict.fromkeys((raw, urllib.parse.unquote(raw),
                                         html.unescape(raw),
                                         urllib.parse.unquote(html.unescape(raw)))):
            try:
                data = json.loads(candidate)
            except (ValueError, RecursionError):
                continue
            found = _find_detail(data, video_id)
            if found:
                return found
            break
    return None


class _SourceRedirects(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        try:
            newurl = validate_source_url(newurl)
            _require_public_endpoint(newurl)
        except ExtractionError as exc:
            raise ExtractionError("分享链接跳转到了不支持的地址，请重新从抖音复制视频链接。") from exc
        return super().redirect_request(req, fp, code, msg, headers, newurl)


class _MediaRedirects(urllib.request.HTTPRedirectHandler):
    def __init__(self, validator: Callable[[object], str | None] | None = None,
                 *, check_public: bool = True):
        self.validator = validator or validate_media_url
        self.check_public = check_public

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        target = self.validator(newurl)
        if not target:
            raise ExtractionError("视频地址跳转到了不支持的地址，已停止下载。")
        if self.check_public:
            _require_public_endpoint(target)
        request = super().redirect_request(req, fp, code, msg, headers, target)
        if request is not None:
            # Do not forward the user's Douyin cookies to a video CDN.
            request.remove_header("Cookie")
        return request


class Extractor:
    def __init__(self, cookie_file: str | None = None,
                 cancel_event: threading.Event | None = None,
                 emit: Callable[[dict], None] | None = None,
                 media_url_validator: Callable[[object], str | None] | None = None):
        self.cancel_event = cancel_event or threading.Event()
        self.emit = emit or (lambda event: None)
        self.cookie_file = str(Path(cookie_file).expanduser()) if cookie_file else None
        self._active_response: object | None = None
        self._active_socket: socket.socket | None = None
        self._response_lock = threading.Lock()
        self.jar = http.cookiejar.MozillaCookieJar()
        if self.cookie_file:
            try:
                cookie_path = Path(self.cookie_file)
                if not cookie_path.is_file() or cookie_path.stat().st_size > 2 * 1024 * 1024:
                    raise ValueError("Cookie file must be a regular file of at most 2 MB")
                self.jar.load(self.cookie_file, ignore_discard=True, ignore_expires=False)
            except (OSError, ValueError, http.cookiejar.LoadError, UnicodeError) as exc:
                raise ExtractionError("无法读取 Cookie 文件。请选择 Netscape 格式的 cookies.txt，或清空此选项。") from exc
        self.source_opener = urllib.request.build_opener(_SourceRedirects(), urllib.request.HTTPCookieProcessor(self.jar))
        # The legacy cookie jar is not sent to the media CDN: Douyin's video
        # URLs are signed, and forwarding credentials to a CDN is a leak.
        self._media_validator = media_url_validator or validate_media_url
        self._check_public_media = media_url_validator is None
        self.media_opener = urllib.request.build_opener(
            _MediaRedirects(self._media_validator, check_public=self._check_public_media))

    def _check(self):
        if self.cancel_event.is_set():
            raise Cancelled("任务已取消。")

    def cancel(self) -> None:
        """Interrupt active reads without waiting for the response's read lock."""
        self.cancel_event.set()
        with self._response_lock:
            active_socket = self._active_socket
        if active_socket is not None:
            try:
                active_socket.shutdown(socket.SHUT_RDWR)
            except (OSError, ValueError):
                pass
            if os.name == "nt":
                # Winsock select() on timeout sockets may keep waiting after
                # shutdown. Detach invalidates the Python socket before closing
                # its handle, so buffered readers cannot reuse that handle.
                try:
                    handle = active_socket.detach()
                    if handle != -1:
                        socket.close(handle)
                except (OSError, ValueError):
                    pass
        # The owning worker closes the response in finally. Closing it from
        # the Tk thread could block on a BufferedReader currently in read().

    def _track_response(self, response: object) -> None:
        stream = getattr(response, "fp", None)
        raw = getattr(stream, "raw", None)
        with self._response_lock:
            self._active_response = response
            self._active_socket = getattr(raw, "_sock", None)

    def _status(self, message: str):
        self._check()
        self.emit({"type": "status", "message": message})

    def _page(self, url: str, timeout: int = 15) -> tuple[str, str]:
        self._check()
        url = validate_source_url(url)
        _require_public_endpoint(url)
        self._check()
        req = urllib.request.Request(url, headers={"User-Agent": MOBILE_UA, "Referer": "https://www.iesdouyin.com/"})
        response = self.source_opener.open(req, timeout=timeout)
        self._track_response(response)
        try:
            self._check()
            final_url = validate_source_url(response.geturl())
            raw = response.read(MAX_PAGE + 1)
            self._check()
            if len(raw) > MAX_PAGE:
                raise ExtractionError("页面数据过大，请使用单个视频的分享链接。")
            charset = response.headers.get_content_charset() or "utf-8"
            try:
                return raw.decode(charset, errors="replace"), final_url
            except LookupError:
                return raw.decode("utf-8", errors="replace"), final_url
        except (OSError, ValueError, http.client.HTTPException):
            self._check()
            raise
        finally:
            self._clear_response()
            response.close()

    def resolve(self, share_text: str) -> VideoInfo:
        url = extract_share_url(share_text)
        self._status("正在识别分享链接…")
        video_id = video_id_from_url(url)
        initial_page = ""
        if not video_id:
            try:
                initial_page, final_url = self._page(url)
                video_id = video_id_from_url(final_url)
                if "/note/" in urllib.parse.urlsplit(final_url).path:
                    raise ExtractionError("这个链接是图文作品。此版本支持视频作品。")
                if not video_id:
                    # Mobile redirects sometimes render a canonical URL in HTML.
                    found = re.search(r'(?:https?:)?//(?:www\.)?(?:ies)?douyin\.com/(?:share/)?video/(\d{15,22})', initial_page)
                    video_id = found.group(1) if found else None
            except Cancelled:
                raise
            except ExtractionError:
                raise
            except (OSError, ValueError, http.client.HTTPException) as exc:
                raise ExtractionError("无法打开分享链接，请检查网络；若使用代理，请确认代理可访问抖音。") from exc
        if not video_id:
            raise ExtractionError("没有识别到视频编号。请复制单个视频的分享链接，不要使用主页、直播或图文链接。")
        self._status(f"已识别作品 {video_id}，正在获取视频信息…")
        if initial_page:
            detail = detail_from_html(initial_page, video_id)
            if detail:
                return info_from_detail(detail, video_id, "抖音分享页面")
        query = urllib.parse.urlencode({"reflow_source": "reflow_page", "aweme_ids": f"[{video_id}]"})
        endpoint = f"https://www.iesdouyin.com/web/api/v2/aweme/slidesinfo/?{query}"
        try:
            body, _ = self._page(endpoint)
            data = json.loads(body)
            detail = _find_detail(data, video_id)
            if detail:
                return info_from_detail(detail, video_id, "抖音公开详情")
        except Cancelled:
            raise
        except ExtractionError:
            raise
        except (OSError, ValueError, RecursionError, http.client.HTTPException):
            self._check()
        self._status("正在尝试分享页面解析…")
        try:
            page, _ = self._page(f"https://www.iesdouyin.com/share/video/{video_id}/")
            detail = detail_from_html(page, video_id)
            if detail:
                return info_from_detail(detail, video_id, "抖音分享页面")
        except Cancelled:
            raise
        except ExtractionError:
            raise
        except (OSError, ValueError, http.client.HTTPException):
            self._check()
        return self._resolve_ytdlp(video_id)

    def _resolve_ytdlp(self, video_id: str) -> VideoInfo:
        self._status("正在使用开源 yt-dlp 备用解析…")
        try:
            import yt_dlp
        except ImportError as exc:
            raise ExtractionError("公开接口未返回视频。请稍后重试，或安装 requirements.txt 中的 yt-dlp 后使用 Cookie 备用解析。") from exc
        owner = self

        class QuietLogger:
            def debug(self, message):
                owner._check()
            def warning(self, message):
                owner._check()
            def error(self, message):
                owner._check()

        options = {
            "quiet": True, "no_warnings": True, "noplaylist": True,
            "format": "best[ext=mp4]/best", "socket_timeout": 12,
            "retries": 1, "extractor_retries": 0,
            "logger": QuietLogger(), "cachedir": False,
        }
        # Copy caller-selected cookies to a temporary jar. yt-dlp may rewrite its
        # cookiefile on close; the user's original export must remain untouched.
        cookie_temp = None
        try:
            if self.cookie_file:
                fd, cookie_temp = tempfile.mkstemp(prefix="douyinclip-cookies-", suffix=".txt")
                os.close(fd)
                self.jar.save(cookie_temp, ignore_discard=True, ignore_expires=False)
                options["cookiefile"] = cookie_temp
            with yt_dlp.YoutubeDL(options) as dl:
                result = dl.extract_info(f"https://www.douyin.com/video/{video_id}", download=False)
            self._check()
            if not isinstance(result, dict) or str(result.get("id")) != video_id:
                raise ExtractionError("备用解析返回的作品不匹配，请重新复制链接。")
            url = validate_media_url(result.get("url"))
            if not url or result.get("protocol") not in {None, "https"}:
                raise ExtractionError("该视频未提供可直接保存的 MP4 地址，此版本不支持分段或加密视频。")
            upstream_headers = result.get("http_headers") or {}
            if not isinstance(upstream_headers, dict):
                upstream_headers = {}
            headers = {k: v for k, v in upstream_headers.items()
                       if isinstance(k, str) and isinstance(v, str)
                       and k.lower() in {"user-agent", "referer", "origin", "accept"}}
            headers.setdefault("User-Agent", DESKTOP_UA)
            headers.setdefault("Referer", "https://www.douyin.com/")
            return VideoInfo(video_id, str(result.get("title") or "抖音视频"),
                             str(result.get("uploader") or result.get("channel") or "未知作者"),
                             _number(result.get("duration")), int(_number(result.get("width"))),
                             int(_number(result.get("height"))), [url], "yt-dlp 开源解析", headers)
        except Cancelled:
            raise
        except ExtractionError:
            raise
        except Exception as exc:
            self._check()
            # Deliberately do not expose upstream exceptions containing signed
            # URLs, cookies, or raw HTTP request headers in the GUI or logs.
            raise ExtractionError(
                "暂时无法解析这个视频。请确认它仍可公开播放；若抖音要求登录或验证，"
                "可在“高级选项”选择你导出的 Netscape Cookie 文件后重试。"
                "也可能是平台接口变化，请稍后再试。"
            ) from exc
        finally:
            if cookie_temp:
                try:
                    Path(cookie_temp).unlink(missing_ok=True)
                except OSError:
                    pass

    def _clear_response(self) -> None:
        with self._response_lock:
            self._active_response = None
            self._active_socket = None

    def download(self, info: VideoInfo, folder: str | Path) -> Path:
        self._check()
        folder = Path(folder).expanduser().resolve()
        try:
            folder.mkdir(parents=True, exist_ok=True)
            fd, part_name = tempfile.mkstemp(prefix=".douyinclip-", suffix=".part", dir=folder)
            os.close(fd)
        except OSError as exc:
            raise ExtractionError("无法写入保存目录，请选择其他文件夹。") from exc
        part = Path(part_name)
        try:
            urls = list(dict.fromkeys(u for raw in info.urls if (u := self._media_validator(raw))))
            if not urls:
                raise ExtractionError("视频地址已失效，请重新解析分享链接。")
            for index, url in enumerate(urls[:8]):
                self._check()
                self._status("正在下载视频…" if index == 0 else "正在切换备用视频地址…")
                try:
                    self._download_one(url, info.headers, part)
                    self._check()
                    destination = self._publish(part, folder, safe_filename(info.title, info.video_id))
                    # Publishing is the commit point. A late cancellation must
                    # not report failure after the complete file is already saved.
                    self.emit({"type": "status", "message": "视频已保存。"})
                    return destination
                except Cancelled:
                    raise
                except (OSError, ValueError, ExtractionError, http.client.HTTPException) as exc:
                    if isinstance(exc, ExtractionError) and str(exc).startswith("无法写入"):
                        raise
                    self._check()
                    continue
            raise ExtractionError("下载失败：视频地址可能已过期或网络中断。请重新解析后再试；若使用代理，请检查代理连接。")
        finally:
            self._clear_response()
            try:
                part.unlink(missing_ok=True)
            except OSError:
                pass

    def _download_one(self, url: str, headers: dict[str, str], part: Path):
        request_headers = {"User-Agent": MOBILE_UA, "Referer": "https://www.iesdouyin.com/", "Accept-Encoding": "identity"}
        request_headers.update({k: v for k, v in headers.items()
                                if k.lower() in {"user-agent", "referer", "origin", "accept"}})
        if self._check_public_media:
            _require_public_endpoint(url)
        self._check()
        req = urllib.request.Request(url, headers=request_headers)
        response = self.media_opener.open(req, timeout=15)
        self._track_response(response)
        try:
            self._check()
            if response.status != 200:
                raise ExtractionError("视频服务器没有返回完整文件。")
            content_type = response.headers.get("Content-Type", "").lower()
            if any(t in content_type for t in ("text/", "json", "xml", "mpegurl")):
                raise ExtractionError("视频服务器返回的不是视频文件。")
            try:
                total = int(response.headers.get("Content-Length", "")) or None
            except ValueError:
                total = None
            first = response.read(64 * 1024)
            self._check()
            # MP4/QuickTime ISO BMFF: refuse HTML error pages even if the CDN
            # incorrectly labels them as application/octet-stream.
            if len(first) < 12 or first[4:8] != b"ftyp":
                raise ExtractionError("返回内容不是有效的 MP4 视频。")
            started = time.monotonic()
            last_emit = 0.0
            downloaded = 0
            try:
                with part.open("wb") as stream:
                    block = first
                    while block:
                        self._check()
                        stream.write(block)
                        downloaded += len(block)
                        now = time.monotonic()
                        if now - last_emit >= 0.15:
                            self.emit({"type": "progress", "downloaded": downloaded, "total": total,
                                       "speed": downloaded / max(now - started, 0.001)})
                            last_emit = now
                        block = response.read(256 * 1024)
            except OSError as exc:
                # Network read errors should try another CDN; disk errors should
                # report the actual output problem immediately.
                if getattr(exc, "errno", None) in {13, 28, 30} or getattr(exc, "winerror", None) in {5, 19, 39, 112}:
                    raise ExtractionError("无法写入视频文件：请检查磁盘空间和目录权限。") from exc
                raise
            self._check()
            if total is not None and downloaded != total:
                raise ExtractionError("视频未完整下载，请重试。")
            if downloaded <= 32:
                raise ExtractionError("视频文件为空或不完整。")
            self.emit({"type": "progress", "downloaded": downloaded, "total": total or downloaded,
                       "speed": downloaded / max(time.monotonic() - started, 0.001)})
        finally:
            self._clear_response()
            response.close()

    @staticmethod
    def _publish(part: Path, folder: Path, filename: str) -> Path:
        original = Path(filename)
        for number in range(10000):
            suffix = "" if number == 0 else f" ({number})"
            destination = folder / f"{original.stem}{suffix}{original.suffix}"
            try:
                # Exclusive creation avoids overwriting an existing file even
                # if another app creates it between our checks.
                fd = os.open(destination, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o666)
            except FileExistsError:
                continue
            try:
                os.close(fd)
                os.replace(part, destination)
                return destination
            except OSError as exc:
                destination.unlink(missing_ok=True)
                raise ExtractionError("无法写入最终视频文件，请检查目录权限。") from exc
        raise ExtractionError("同名文件过多，请更换保存目录。")
