package com.douyinclip.mobile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/** Public-page extraction only. Each instance belongs to one cancellable operation. */
public final class DouyinExtractor {
    public static final class VideoInfo {
        public final String id, title, author;
        public final long durationMs;
        public final int width, height;
        public final List<String> urls;

        public VideoInfo(String id, String title, String author, long durationMs,
                         int width, int height, List<String> urls) {
            this.id = id;
            this.title = title;
            this.author = author;
            this.durationMs = durationMs;
            this.width = width;
            this.height = height;
            this.urls = Collections.unmodifiableList(new ArrayList<String>(urls));
        }
    }

    public interface Events {
        void onStatus(String message);
        void onProgress(long downloaded, long total);
    }

    private static final Set<String> SOURCE_HOSTS = new HashSet<String>(Arrays.asList(
            "douyin.com", "www.douyin.com", "v.douyin.com", "m.douyin.com",
            "iesdouyin.com", "www.iesdouyin.com"));
    private static final Pattern LINKS = Pattern.compile(
            "(?:https?://|(?<![\\w.])(?:v\\.|www\\.|m\\.)?(?:ies)?douyin\\.com/)"
            + "[^\\s<>\"'，。！？；【】（）《》“”‘’\\u4e00-\\u9fff]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern ID = Pattern.compile("[0-9]{15,22}");
    private static final Pattern VIDEO_PATH = Pattern.compile("/(?:share/)?video/([0-9]{15,22})(?:/|$)");
    private static final Pattern ROUTER = Pattern.compile("(?:window\\.)?_ROUTER_DATA\\s*=\\s*");
    private static final Pattern SCRIPT = Pattern.compile(
            "<script\\b[^>]*\\bid\\s*=\\s*[\"'](?:RENDER_DATA|__NEXT_DATA__)[\"'][^>]*>(.*?)</script\\s*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final int MAX_PAGE = 12 * 1024 * 1024;
    private static final long MAX_VIDEO = 2L * 1024 * 1024 * 1024;
    private static final String UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) "
            + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1";
    private final Events events;
    private final Object activeLock = new Object();
    private volatile boolean cancelled;
    private HttpURLConnection activeConnection;

    public DouyinExtractor(Events events) { this.events = events; }

    /** Shared anonymous request headers for extraction and in-memory streaming. */
    public static java.util.Map<String, String> mediaRequestHeaders() {
        java.util.Map<String, String> headers = new java.util.LinkedHashMap<String, String>();
        headers.put("User-Agent", UA);
        headers.put("Referer", "https://www.iesdouyin.com/");
        headers.put("Accept-Encoding", "identity");
        headers.put("Cookie", "");
        return java.util.Collections.unmodifiableMap(headers);
    }

    public void cancel() {
        HttpURLConnection connection;
        synchronized (activeLock) {
            cancelled = true;
            connection = activeConnection;
            activeConnection = null;
        }
        // Cancel transport only; the operation thread owns and closes its stream.
        if (connection != null) connection.disconnect();
    }

    private void check() throws IOException {
        if (cancelled || Thread.currentThread().isInterrupted()) throw new IOException("已取消操作。");
    }

    private void status(String value) { if (events != null) events.onStatus(value); }
    private void progress(long downloaded, long total) {
        if (events != null) events.onProgress(downloaded, total);
    }

    public static String extractShareUrl(String text) throws IOException {
        text = text == null ? "" : text.trim();
        if (text.length() == 0) throw new IOException("请先粘贴抖音分享链接或完整分享文字。");
        if (ID.matcher(text).matches()) return "https://www.douyin.com/video/" + text;
        LinkedHashSet<String> links = new LinkedHashSet<String>();
        Matcher matcher = LINKS.matcher(text);
        while (matcher.find()) {
            String raw = unescapeHtml(matcher.group());
            while (raw.length() > 0 && ".,;!?:)]}，。；！：）】、".indexOf(raw.charAt(raw.length() - 1)) >= 0)
                raw = raw.substring(0, raw.length() - 1);
            links.add(raw);
        }
        if (links.size() > 1) {
            // Normalize repeated http/https copies, but never silently discard another link.
            LinkedHashSet<String> normalized = new LinkedHashSet<String>();
            for (String link : links) normalized.add(validateSourceUrl(link));
            if (normalized.size() != 1) throw new IOException("检测到多个不同链接，请只保留一个视频分享链接。");
            return normalized.iterator().next();
        }
        if (links.isEmpty()) throw new IOException("没有找到抖音链接。请在抖音中点“分享 → 复制链接”。");
        return validateSourceUrl(links.iterator().next());
    }

    static String validateSourceUrl(String value) throws IOException {
        if (!value.matches("(?i)^https?://.*")) value = "https://" + value;
        try {
            URI uri = new URI(value);
            String host = uri.getHost();
            host = host == null ? "" : host.toLowerCase(Locale.ROOT);
            String scheme = uri.getScheme();
            int port = uri.getPort();
            if (!("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                    || !SOURCE_HOSTS.contains(host) || uri.getRawUserInfo() != null
                    || (port != -1 && port != 80 && port != 443)) throw new URISyntaxException(value, "source");
            String path = uri.getRawPath();
            if (path != null && (path.startsWith("/note/") || path.startsWith("/share/note/")))
                throw new IOException("这个链接是图文作品。此版本支持视频作品。");
            if (path != null && (path.startsWith("/user/") || path.startsWith("/share/user/")
                    || path.startsWith("/live/"))) throw new IOException("请复制单个视频的分享链接，主页和直播链接暂不支持。");
            return "https://" + host + (path == null || path.isEmpty() ? "/" : path)
                    + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        } catch (URISyntaxException e) {
            throw new IOException("请输入有效的抖音视频分享链接。", e);
        }
    }

    public static String videoIdFromUrl(String value) {
        try {
            URI uri = new URI(validateSourceUrl(value));
            Matcher path = VIDEO_PATH.matcher(uri.getPath());
            if (path.find()) return path.group(1);
            String query = uri.getRawQuery();
            if (query != null) {
                for (String part : query.split("&")) {
                    int equal = part.indexOf('=');
                    if (equal < 0) continue;
                    String key = percentDecode(part.substring(0, equal));
                    String id = percentDecode(part.substring(equal + 1));
                    if (("modal_id".equals(key) || "aweme_id".equals(key) || "item_id".equals(key)
                            || "vid".equals(key)) && ID.matcher(id).matches()) return id;
                }
            }
        } catch (IOException | URISyntaxException ignored) { }
        return null;
    }

    public VideoInfo resolve(String share) throws IOException {
        check();
        String source = extractShareUrl(share);
        status("正在识别分享链接…");
        String id = videoIdFromUrl(source);
        Page initial = null;
        if (id == null) {
            try {
                initial = page(source);
                id = videoIdFromUrl(initial.url);
                if (id == null) {
                    Matcher canonical = Pattern.compile("(?:https?:)?//(?:www\\.)?(?:ies)?douyin\\.com/(?:share/)?video/([0-9]{15,22})(?:/|[?\"'\\s<])")
                            .matcher(initial.body);
                    if (canonical.find()) id = canonical.group(1);
                }
            } catch (IOException e) {
                check();
                throw new IOException("无法打开分享链接，请检查网络；若使用代理，请确认可访问抖音。", e);
            }
        }
        if (id == null) throw new IOException("没有识别到视频编号。请复制单个视频的分享链接，主页、直播和图文暂不支持。");
        status("已识别作品 " + id + "，正在获取视频信息…");
        // The public endpoint is attempted before parsing the share-page fallback.
        JSONObject publicDetail = null;
        try {
            Page api = page("https://www.iesdouyin.com/web/api/v2/aweme/slidesinfo/?reflow_source=reflow_page&aweme_ids=%5B" + id + "%5D");
            publicDetail = findDetail(new JSONObject(api.body), id, 0, new int[]{100000});
        } catch (JSONException ignored) {
        } catch (IOException e) { check(); }
        if (publicDetail != null) return infoFromDetail(publicDetail, id);
        status("正在尝试分享页面解析…");
        if (initial != null) {
            JSONObject detail = detailFromHtml(initial.body, id);
            if (detail != null) return infoFromDetail(detail, id);
        }
        JSONObject pageDetail = null;
        try {
            Page sharePage = page("https://www.iesdouyin.com/share/video/" + id + "/");
            pageDetail = detailFromHtml(sharePage.body, id);
        } catch (IOException e) { check(); }
        check();
        if (pageDetail != null) return infoFromDetail(pageDetail, id);
        throw new IOException("暂时无法解析这个视频。请确认它仍可公开播放；如抖音要求登录或验证，当前手机版暂不支持，请稍后重试。");
    }

    private static final class Variant {
        final int compatible, width, height;
        final double bitrate;
        final List<String> urls;
        Variant(int compatible, int width, int height, double bitrate, List<String> urls) {
            this.compatible = compatible; this.width = width; this.height = height;
            this.bitrate = bitrate; this.urls = urls;
        }
    }

    public static VideoInfo infoFromDetail(JSONObject detail, String id) throws IOException {
        if (detail == null || !id.equals(firstText(detail, "aweme_id", "awemeId", "id")))
            throw new IOException("返回的作品编号与分享链接不一致，已停止提取。");
        JSONArray images = detail.optJSONArray("images");
        if ((images != null && images.length() > 0) || detail.optJSONObject("image_post_info") != null)
            throw new IOException("这个链接是图文作品。此版本支持视频作品。");
        JSONObject video = detail.optJSONObject("video");
        if (video == null) throw new IOException("这个作品没有可用的视频信息。");
        ArrayList<Variant> variants = new ArrayList<Variant>();
        for (String key : new String[]{"play_addr_h264", "play_addr", "playAddr", "play_addr_bytevc1"}) {
            JSONObject addr = video.optJSONObject(key);
            List<String> urls = mediaUrls(addr);
            if (!urls.isEmpty()) {
                int compat = "play_addr_h264".equals(key) ? 1
                        : ("play_addr_bytevc1".equals(key) || truthy(video.opt("is_h265")) ? 0 : 1);
                variants.add(variant(video, addr, compat, 0, urls));
            }
        }
        JSONArray rates = video.optJSONArray("bit_rate");
        if (rates == null) rates = video.optJSONArray("bitRate");
        if (rates != null) for (int i = 0; i < rates.length(); i++) {
            JSONObject rate = rates.optJSONObject(i);
            if (rate == null) continue;
            JSONObject addr = rate.optJSONObject("play_addr");
            if (addr == null) addr = rate.optJSONObject("playAddr");
            if (addr == null || addr.optString("url_key", "").contains("bytevc2")) continue;
            List<String> urls = mediaUrls(addr);
            if (!urls.isEmpty()) variants.add(variant(video, addr,
                    truthy(rate.opt("is_h265")) || truthy(rate.opt("is_bytevc1")) ? 0 : 1,
                    number(first(rate, "bit_rate", "bitRate")), urls));
        }
        if (variants.isEmpty()) {
            JSONObject addr = video.optJSONObject("download_addr");
            if (addr == null) addr = video.optJSONObject("downloadAddr");
            List<String> urls = mediaUrls(addr);
            if (!urls.isEmpty()) variants.add(variant(video, addr, 0, 0, urls));
        }
        if (variants.isEmpty()) throw new IOException("没有找到可下载的视频地址，作品可能已下架、设为私密或需要登录。");
        Collections.sort(variants, new Comparator<Variant>() {
            @Override public int compare(Variant a, Variant b) {
                int result = Integer.compare(b.compatible, a.compatible);
                if (result == 0) result = Integer.compare(b.height, a.height);
                if (result == 0) result = Double.compare(b.bitrate, a.bitrate);
                return result;
            }
        });
        LinkedHashSet<String> urls = new LinkedHashSet<String>();
        for (Variant variant : variants) urls.addAll(variant.urls);
        JSONObject author = detail.optJSONObject("author");
        String name = author == null ? "" : firstText(author, "nickname", "unique_id");
        String title = firstText(detail, "desc", "title");
        Variant chosen = variants.get(0);
        return new VideoInfo(id, title.isEmpty() ? "抖音视频" : title,
                name.isEmpty() ? "未知作者" : name,
                (long) number(first(video, "duration") == null ? detail.opt("duration") : video.opt("duration")),
                chosen.width, chosen.height, new ArrayList<String>(urls));
    }

    private static Variant variant(JSONObject video, JSONObject addr, int compat, double rate, List<String> urls) {
        int width = (int) Math.min(Integer.MAX_VALUE, number(first(addr, "width")));
        int height = (int) Math.min(Integer.MAX_VALUE, number(first(addr, "height")));
        if (width == 0) width = (int) Math.min(Integer.MAX_VALUE, number(video.opt("width")));
        if (height == 0) height = (int) Math.min(Integer.MAX_VALUE, number(video.opt("height")));
        return new Variant(compat, width, height, rate, urls);
    }

    private static Object first(JSONObject object, String... keys) {
        if (object != null) for (String key : keys) {
            Object value = object.opt(key);
            if (value != null && value != JSONObject.NULL && !"".equals(value)) return value;
        }
        return null;
    }
    private static String firstText(JSONObject object, String... keys) {
        Object value = first(object, keys);
        return value == null ? "" : String.valueOf(value);
    }
    private static double number(Object value) {
        if (value == null || value instanceof Boolean) return 0;
        try {
            double n = Double.parseDouble(String.valueOf(value));
            return Double.isNaN(n) || Double.isInfinite(n) || n < 0 ? 0 : n;
        } catch (NumberFormatException ignored) { return 0; }
    }
    private static boolean truthy(Object value) {
        return Boolean.TRUE.equals(value) || number(value) > 0 || "true".equalsIgnoreCase(String.valueOf(value));
    }
    private static List<String> mediaUrls(JSONObject address) {
        ArrayList<String> urls = new ArrayList<String>();
        Object values = first(address, "url_list", "urlList");
        if (values instanceof String) {
            String valid = validateMediaUrl((String) values);
            if (valid != null) urls.add(valid);
        } else if (values instanceof JSONArray) {
            JSONArray array = (JSONArray) values;
            for (int i = 0; i < array.length(); i++) {
                Object value = array.opt(i);
                String valid = value instanceof String ? validateMediaUrl((String) value) : null;
                if (valid != null) urls.add(valid);
            }
        }
        return urls;
    }

    public static JSONObject detailFromHtml(String html, String id) {
        if (html == null || id == null || html.length() > MAX_PAGE) return null;
        Matcher router = ROUTER.matcher(html);
        while (router.find()) {
            String raw = balancedJson(html, router.end());
            if (raw == null) continue;
            try {
                JSONObject found = findDetail(new JSONObject(raw), id, 0, new int[]{100000});
                if (found != null) return found;
            } catch (JSONException ignored) { }
        }
        Matcher script = SCRIPT.matcher(html);
        while (script.find()) {
            String raw = script.group(1).trim();
            LinkedHashSet<String> candidates = new LinkedHashSet<String>();
            candidates.add(raw);
            candidates.add(percentDecode(raw));
            candidates.add(unescapeHtml(raw));
            candidates.add(percentDecode(unescapeHtml(raw)));
            for (String candidate : candidates) {
                try {
                    JSONObject parsed = new JSONObject(candidate);
                    JSONObject found = findDetail(parsed, id, 0, new int[]{100000});
                    if (found != null) return found;
                    // A valid JSON wrapper must never have its signed URL strings decoded again.
                    break;
                } catch (JSONException ignored) { }
            }
        }
        return null;
    }

    private static JSONObject findDetail(Object value, String id, int depth, int[] budget) {
        if (depth > 14 || --budget[0] < 0) return null;
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            if (id.equals(firstText(object, "aweme_id", "awemeId", "id"))
                    && (object.has("video") || object.has("images") || object.has("image_post_info"))) return object;
            Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                JSONObject found = findDetail(object.opt(keys.next()), id, depth + 1, budget);
                if (found != null) return found;
                if (budget[0] < 0) break;
            }
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length() && budget[0] >= 0; i++) {
                JSONObject found = findDetail(array.opt(i), id, depth + 1, budget);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static String balancedJson(String text, int start) {
        while (start < text.length() && Character.isWhitespace(text.charAt(start))) start++;
        if (start >= text.length() || text.charAt(start) != '{') return null;
        int depth = 0;
        boolean quoted = false, escaped = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') quoted = false;
            } else if (c == '"') quoted = true;
            else if (c == '{' || c == '[') { if (++depth > 128) return null; }
            else if (c == '}' || c == ']') {
                if (--depth == 0) return text.substring(start, i + 1);
            }
        }
        return null;
    }

    // URLDecoder applies form rules and corrupts literal '+' in JSON wrappers.
    static String percentDecode(String text) {
        StringBuilder result = new StringBuilder(text.length());
        for (int i = 0; i < text.length();) {
            if (text.charAt(i) != '%' || i + 2 >= text.length()
                    || Character.digit(text.charAt(i + 1), 16) < 0 || Character.digit(text.charAt(i + 2), 16) < 0) {
                result.append(text.charAt(i++));
                continue;
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            while (i + 2 < text.length() && text.charAt(i) == '%') {
                int a = Character.digit(text.charAt(i + 1), 16), b = Character.digit(text.charAt(i + 2), 16);
                if (a < 0 || b < 0) break;
                bytes.write((a << 4) | b);
                i += 3;
            }
            result.append(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        }
        return result.toString();
    }

    private static String unescapeHtml(String value) {
        Matcher matcher = Pattern.compile("&(#(?:[xX][0-9a-fA-F]+|[0-9]+)|amp|quot|apos|lt|gt|nbsp);").matcher(value);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            String entity = matcher.group(1), decoded = matcher.group();
            if ("amp".equals(entity)) decoded = "&";
            else if ("quot".equals(entity)) decoded = "\"";
            else if ("apos".equals(entity)) decoded = "'";
            else if ("lt".equals(entity)) decoded = "<";
            else if ("gt".equals(entity)) decoded = ">";
            else if ("nbsp".equals(entity)) decoded = "\u00a0";
            else try {
                boolean hex = entity.startsWith("#x") || entity.startsWith("#X");
                int point = Integer.parseInt(entity.substring(hex ? 2 : 1), hex ? 16 : 10);
                if (Character.isValidCodePoint(point)) decoded = new String(Character.toChars(point));
            } catch (IllegalArgumentException ignored) { }
            matcher.appendReplacement(result, Matcher.quoteReplacement(decoded));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    static String validateMediaUrl(String value) {
        if (value == null) return null;
        value = value.trim();
        if (value.startsWith("//")) value = "https:" + value;
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) <= 32 || value.charAt(i) == 127) return null;
        try {
            URI uri = new URI(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443) || !publicHostSyntax(uri.getHost())) return null;
            return value;
        } catch (URISyntaxException ignored) { return null; }
    }

    private static boolean publicHostSyntax(String host) {
        if (host == null || host.length() == 0) return false;
        host = host.toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        if (host.indexOf(':') >= 0) {
            try { return publicAddress(InetAddress.getByName(host).getAddress(), false); }
            catch (IOException ignored) { return false; }
        }
        if (host.matches("[0-9.]+")) {
            if (!host.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) return false;
            String[] parts = host.split("\\.");
            byte[] address = new byte[4];
            for (int i = 0; i < 4; i++) {
                if ((parts[i].length() > 1 && parts[i].startsWith("0")) || Integer.parseInt(parts[i]) > 255) return false;
                address[i] = (byte) Integer.parseInt(parts[i]);
            }
            return publicAddress(address, false);
        }
        if (host.length() > 253 || host.indexOf('.') < 0 || host.endsWith(".local") || host.endsWith(".localhost")
                || host.substring(host.lastIndexOf('.') + 1).matches("[0-9]+")
                || host.matches("(?i)(?:0x[0-9a-f]+)(?:\\.(?:0x[0-9a-f]+|[0-9]+))*")) return false;
        for (String label : host.split("\\.", -1))
            if (!label.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) return false;
        return true;
    }

    static boolean publicAddress(byte[] address, boolean dnsAnswer) {
        if (address.length == 4) {
            int a = address[0] & 255, b = address[1] & 255, c = address[2] & 255;
            if (a == 198 && (b == 18 || b == 19)) return dnsAnswer;
            return !(a == 0 || a == 10 || a == 127 || a >= 224 || (a == 100 && b >= 64 && b <= 127)
                    || (a == 169 && b == 254) || (a == 172 && b >= 16 && b <= 31)
                    || (a == 192 && (b == 168 || b == 0 || (b == 2)))
                    || (a == 198 && b == 51 && c == 100) || (a == 203 && b == 0 && c == 113));
        }
        if (address.length == 16) {
            int first = address[0] & 255, second = address[1] & 255;
            // Global IPv6 unicast only; reject documentation and special protocol allocations.
            return (first & 0xe0) == 0x20
                    && !(first == 0x20 && second == 0x01 && (address[2] & 255) < 2)
                    && !(first == 0x20 && second == 0x01 && (address[2] & 255) == 0x0d && (address[3] & 255) == 0xb8)
                    && !(first == 0x20 && second == 0x02);
        }
        return false;
    }

    void requirePublic(String url) throws IOException {
        check();
        String host;
        try { host = new URI(url).getHost(); }
        catch (URISyntaxException e) { throw new IOException("网络地址无效。", e); }
        if (!publicHostSyntax(host)) throw new IOException("网络地址无法确认为公网目标，已停止请求。");
        InetAddress[] answers;
        try { answers = InetAddress.getAllByName(host); }
        catch (IOException e) { check(); throw new IOException("无法解析服务器域名，请检查网络或代理设置。", e); }
        check();
        boolean literal = host.indexOf(':') >= 0 || host.matches("[0-9.]+");
        if (answers.length == 0) throw new IOException("网络地址无法确认为公网目标，已停止请求。");
        for (InetAddress answer : answers) if (!publicAddress(answer.getAddress(), !literal))
            throw new IOException("网络地址无法确认为公网目标，已停止请求。");
    }

    private static final class Response implements Closeable {
        final HttpURLConnection connection;
        final String url;
        final InputStream stream;
        Response(HttpURLConnection connection, String url, InputStream stream) {
            this.connection = connection; this.url = url; this.stream = stream;
        }
        @Override public void close() { connection.disconnect(); closeQuietly(stream); }
    }

    private Response open(String initial, boolean media) throws IOException {
        String current = initial;
        for (int hop = 0; hop <= 8; hop++) {
            check();
            current = media ? validateMediaUrl(current) : validateSourceUrl(current);
            if (current == null) throw new IOException("视频地址跳转到了不支持的地址，已停止下载。");
            requirePublic(current);
            HttpURLConnection connection = (HttpURLConnection) new URL(current).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(15000);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", UA);
            connection.setRequestProperty("Referer", "https://www.iesdouyin.com/");
            connection.setRequestProperty("Accept-Encoding", "identity");
            connection.setRequestProperty("Cookie", "");
            InputStream stream = null;
            try {
                synchronized (activeLock) {
                    check();
                    activeConnection = connection;
                }
                check();
                int code = connection.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || hop == 8) throw new IOException("链接跳转次数过多或地址无效，请重新复制分享链接。");
                    current = new URL(new URL(current), location).toExternalForm();
                    connection.disconnect();
                    clearActive(connection);
                    continue;
                }
                if (code != 200) throw new IOException(media ? "视频服务器没有返回完整文件。" : "抖音页面暂时无法访问，请稍后重试。");
                stream = connection.getInputStream();
                check();
                return new Response(connection, current, stream);
            } catch (IOException | RuntimeException e) {
                connection.disconnect();
                closeQuietly(stream);
                clearActive(connection);
                check();
                throw e;
            }
        }
        throw new IOException("链接跳转次数过多。");
    }

    private void clearActive(HttpURLConnection connection) {
        synchronized (activeLock) {
            if (activeConnection == connection) activeConnection = null;
        }
    }
    private static void closeQuietly(Closeable stream) {
        if (stream != null) try { stream.close(); } catch (IOException ignored) { }
    }
    private static final class Page {
        final String body, url;
        Page(String body, String url) { this.body = body; this.url = url; }
    }
    private Page page(String url) throws IOException {
        Response response = open(url, false);
        try {
            InputStream input = response.stream;
            String encoding = response.connection.getContentEncoding();
            if ("gzip".equalsIgnoreCase(encoding)) input = new GZIPInputStream(input);
            else if (encoding != null && !"identity".equalsIgnoreCase(encoding))
                throw new IOException("页面压缩格式暂不支持，请稍后重试。");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] block = new byte[32768];
            int count;
            while ((count = input.read(block)) != -1) {
                check();
                if (bytes.size() + count > MAX_PAGE) throw new IOException("页面数据过大，请使用单个视频的分享链接。");
                bytes.write(block, 0, count);
            }
            check();
            Charset charset = StandardCharsets.UTF_8;
            String contentType = response.connection.getContentType();
            if (contentType != null) {
                Matcher match = Pattern.compile("charset\\s*=\\s*[\"']?([^;\\s\"']+)", Pattern.CASE_INSENSITIVE).matcher(contentType);
                if (match.find()) try { charset = Charset.forName(match.group(1)); } catch (IllegalArgumentException ignored) { }
            }
            return new Page(new String(bytes.toByteArray(), charset), response.url);
        } finally { response.close(); clearActive(response.connection); }
    }

    public void download(VideoInfo info, File target) throws IOException {
        boolean success = false;
        try {
            check();
            if (target == null) throw new IOException("无法写入视频缓存，请重试。");
            if (info == null || info.urls.isEmpty()) throw new IOException("视频地址已失效，请重新解析分享链接。");
            LinkedHashSet<String> urls = new LinkedHashSet<String>();
            for (String value : info.urls) {
                String valid = validateMediaUrl(value);
                if (valid != null) urls.add(valid);
            }
            int attempt = 0;
            for (String url : urls) {
                if (attempt >= 8) break;
                check();
                status(attempt++ == 0 ? "正在下载视频…" : "正在切换备用视频地址…");
                try {
                    downloadOne(url, target);
                    check();
                    success = true;
                    return;
                } catch (IOException e) {
                    check();
                    if (e.getMessage() != null && e.getMessage().startsWith("无法写入")) throw e;
                }
            }
            throw new IOException("下载失败：视频地址可能已过期或网络中断。请重新解析后再试；若使用代理，请检查代理连接。");
        } finally {
            if (!success && target != null && target.exists() && !target.delete()) {
                // A failed download must never leave bytes for the caller to publish.
                try { new FileOutputStream(target, false).close(); } catch (IOException ignored) { }
            }
        }
    }

    private void downloadOne(String url, File target) throws IOException {
        Response response = open(url, true);
        try {
            String contentType = response.connection.getContentType();
            if (contentType != null) {
                String type = contentType.toLowerCase(Locale.ROOT);
                if (type.contains("text/") || type.contains("json") || type.contains("xml") || type.contains("mpegurl"))
                    throw new IOException("视频服务器返回的不是视频文件。");
            }
            String encoding = response.connection.getContentEncoding();
            if (encoding != null && !"identity".equalsIgnoreCase(encoding))
                throw new IOException("视频服务器没有返回原始视频文件。");
            long total = response.connection.getContentLengthLong();
            if (total > MAX_VIDEO) throw new IOException("视频超过 2GB，当前版本暂不支持。");
            byte[] header = new byte[32];
            int headerSize = 0;
            while (headerSize < header.length) {
                check();
                int read = response.stream.read(header, headerSize, header.length - headerSize);
                if (read == -1) break;
                headerSize += read;
            }
            check();
            if (headerSize < 12 || header[4] != 'f' || header[5] != 't' || header[6] != 'y' || header[7] != 'p')
                throw new IOException("返回内容不是有效的 MP4 视频。");
            FileOutputStream output;
            try { output = new FileOutputStream(target, false); }
            catch (IOException e) { throw new IOException("无法写入视频缓存，请检查存储空间。", e); }
            long downloaded = 0, lastProgress = 0;
            try {
                byte[] block = header;
                int count = headerSize;
                while (count != -1) {
                    check();
                    if (downloaded + count > MAX_VIDEO) throw new IOException("视频超过 2GB，当前版本暂不支持。");
                    try { output.write(block, 0, count); }
                    catch (IOException e) { throw new IOException("无法写入视频文件，请检查存储空间。", e); }
                    downloaded += count;
                    if (total >= 0 && downloaded > total) throw new IOException("视频文件长度异常，请重新解析。");
                    long now = System.nanoTime();
                    if (now - lastProgress >= 150000000L) {
                        progress(downloaded, total > 0 ? total : -1);
                        lastProgress = now;
                    }
                    if (block == header) block = new byte[256 * 1024];
                    check();
                    count = response.stream.read(block);
                }
                check();
                if ((total >= 0 && downloaded != total) || downloaded <= 32)
                    throw new IOException("视频未完整下载，请重新解析后重试。");
                try { output.flush(); }
                catch (IOException e) { throw new IOException("无法写入视频文件，请检查存储空间。", e); }
                progress(downloaded, total > 0 ? total : downloaded);
            } finally { output.close(); }
        } finally { response.close(); clearActive(response.connection); }
    }
}
