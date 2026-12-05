package com.douyinclip.mobile;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.net.URLStreamHandlerFactory;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Queue;

/** Offline JVM regression suite. Requires standalone org.json, never the android.jar stubs. */
public final class TestExtractor {
    private static final String ID = "7715137957770968511";
    private static int assertions;
    private static final Queue<Plan> plans = new ArrayDeque<Plan>();
    private static final byte[] MP4 = new byte[100003];
    private interface Throwing { void run() throws Exception; }
    private static void equal(Object expected, Object actual) {
        assertions++;
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + " but got " + actual);
    }
    private static void yes(boolean value) {
        assertions++;
        if (!value) throw new AssertionError("Assertion " + assertions + " failed");
    }
    private static void fails(String message, Throwing action) throws Exception {
        assertions++;
        try { action.run(); } catch (IOException e) {
            if (e.getMessage().contains(message)) return;
            throw new AssertionError("Expected friendly error containing " + message + ", got " + e, e);
        }
        throw new AssertionError("Expected IOException containing " + message);
    }
    private static JSONObject detail(String id) throws Exception {
        return new JSONObject().put("aweme_id", id).put("desc", "中文 + 标题 {\\\"}")
                .put("author", new JSONObject().put("nickname", "作者"))
                .put("video", new JSONObject().put("duration", 12345).put("width", 1920).put("height", 1080)
                        .put("play_addr", address("https://cdn.example.com/a.mp4", 1920, 1080)));
    }
    private static JSONObject address(String url, int width, int height) throws Exception {
        return new JSONObject().put("url_list", new JSONArray().put(url)).put("width", width).put("height", height);
    }
    private static void links() throws Exception {
        equal("https://v.douyin.com/ABC123/", DouyinExtractor.extractShareUrl("3.21 复制打开抖音 看视频 https://v.douyin.com/ABC123/，复制此链接！"));
        equal("https://v.douyin.com/abc/", DouyinExtractor.extractShareUrl("v.douyin.com/abc/"));
        equal("https://www.douyin.com/video/" + ID, DouyinExtractor.extractShareUrl(ID));
        equal("https://v.douyin.com/a/", DouyinExtractor.extractShareUrl("http://v.douyin.com/a/ https://v.douyin.com/a/"));
        equal("https://v.douyin.com/a/", DouyinExtractor.extractShareUrl("https://v.douyin.com/a/ https://v.douyin.com/a/"));
        fails("多个", () -> DouyinExtractor.extractShareUrl("https://v.douyin.com/a/ https://v.douyin.com/b/"));
        for (String bad : new String[]{"https://douyin.com.evil.test/video/" + ID,
                "https://www.douyin.com@127.0.0.1/video/" + ID, "https://www.douyin.com:1234/video/" + ID,
                "https://localhost/a", "file:///a.mp4"}) {
            fails("链接", () -> DouyinExtractor.extractShareUrl(bad));
        }
        fails("图文", () -> DouyinExtractor.extractShareUrl("https://www.douyin.com/note/" + ID));
        fails("主页", () -> DouyinExtractor.extractShareUrl("https://www.douyin.com/user/person"));
        for (String url : new String[]{"https://www.douyin.com/video/" + ID,
                "https://www.iesdouyin.com/share/video/" + ID + "/?x=1",
                "https://www.douyin.com/jingxuan?modal_id=" + ID,
                "https://www.douyin.com/?vid=" + ID}) equal(ID, DouyinExtractor.videoIdFromUrl(url));
        yes(DouyinExtractor.videoIdFromUrl("https://evil.example/video/" + ID) == null);
        yes(DouyinExtractor.videoIdFromUrl("https://www.douyin.com/user/person") == null);
    }
    private static void metadata() throws Exception {
        DouyinExtractor.VideoInfo info = DouyinExtractor.infoFromDetail(detail(ID), ID);
        equal(12345L, info.durationMs); equal(1920, info.width); equal(1080, info.height); equal("作者", info.author);
        fails("不一致", () -> DouyinExtractor.infoFromDetail(detail("7777777777777777777"), ID));
        JSONObject photo = detail(ID).put("images", new JSONArray().put(new JSONObject()));
        fails("图文", () -> DouyinExtractor.infoFromDetail(photo, ID));
        JSONObject value = detail(ID);
        JSONObject video = value.getJSONObject("video");
        video.put("play_addr", address("https://cdn.example.com/default.mp4", 1280, 720));
        video.put("bit_rate", new JSONArray()
                .put(new JSONObject().put("is_h265", 1).put("bit_rate", 9000000).put("play_addr", address("https://cdn.example.com/hevc.mp4", 3840, 2160)))
                .put(new JSONObject().put("bit_rate", 1000000).put("play_addr", address("https://cdn.example.com/low.mp4", 1920, 1080)))
                .put(new JSONObject().put("bit_rate", 3000000).put("play_addr", address("https://cdn.example.com/best.mp4", 1920, 1080)))
                .put(new JSONObject().put("bit_rate", 9999999).put("play_addr", address("https://cdn.example.com/bytevc2.mp4", 3840, 2160).put("url_key", "bytevc2"))));
        info = DouyinExtractor.infoFromDetail(value, ID);
        equal("https://cdn.example.com/best.mp4", info.urls.get(0)); equal(4, info.urls.size());
        equal(1920, info.width); equal(1080, info.height);
        value.put("author", new JSONArray());
        video.put("duration", "NaN").put("width", "Infinity").put("height", -10).put("bit_rate", 42);
        info = DouyinExtractor.infoFromDetail(value, ID);
        equal(0L, info.durationMs); equal("未知作者", info.author);
        for (int duration : new int[]{50, 100, 120000}) {
            value.getJSONObject("video").put("duration", duration);
            equal((long) duration, DouyinExtractor.infoFromDetail(value, ID).durationMs);
        }
        try { info.urls.add("anything"); throw new AssertionError("Mutable urls"); }
        catch (UnsupportedOperationException expected) { assertions++; }
    }
    private static void wrappers() throws Exception {
        String signed = "https://cdn.example.com/video.mp4?signature=a&amp;b+c&key=%26amp%3B";
        JSONObject target = detail(ID);
        target.getJSONObject("video").put("play_addr", address(signed, 1920, 1080));
        JSONObject wrapper = new JSONObject().put("recommendations", new JSONArray().put(detail("7777777777777777777")))
                .put("loaderData", new JSONObject().put("target", target));
        String raw = wrapper.toString();
        String html = "<script>window._ROUTER_DATA = \n" + raw + "; var unrelated = {}; </script>";
        equal(signed, DouyinExtractor.infoFromDetail(DouyinExtractor.detailFromHtml(html, ID), ID).urls.get(0));
        yes(DouyinExtractor.detailFromHtml(html, "8888888888888888888") == null);
        String encoded = URLEncoder.encode(raw, "UTF-8").replace("+", "%20");
        String entities = raw.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;");
        for (String scriptId : new String[]{"RENDER_DATA", "__NEXT_DATA__"}) {
            for (String content : new String[]{raw, encoded, entities}) {
                JSONObject parsed = DouyinExtractor.detailFromHtml("<script nonce='a' id='" + scriptId + "'>" + content + "</script>", ID);
                yes(parsed != null);
                equal(signed, DouyinExtractor.infoFromDetail(parsed, ID).urls.get(0));
                equal("中文 + 标题 {\\\"}", parsed.getString("desc"));
            }
        }
        equal("中文+a+b", DouyinExtractor.percentDecode("%E4%B8%AD%E6%96%87+a%2Bb"));
        equal("%xx+", DouyinExtractor.percentDecode("%xx+"));
        yes(DouyinExtractor.detailFromHtml("<script>_ROUTER_DATA = {broken</script>", ID) == null);
    }
    private static void endpoints() throws Exception {
        for (String url : new String[]{"http://example.com/a.mp4", "https://127.0.0.1/a.mp4",
                "https://user:pass@v.douyin.com/a.mp4", "https://v.douyin.com:8443/a.mp4", "file:///a.mp4",
                "https://198.18.6.212/a.mp4", "https://127.1/a.mp4", "https://2130706433/a.mp4",
                "https://0x7f000001/a.mp4", "https://0177.0.0.1/a.mp4", "https://example.local/a.mp4",
                "https://[::1]/a.mp4", "https://[fc00::1]/a.mp4", "https://[::ffff:127.0.0.1]/a.mp4"})
            yes(DouyinExtractor.validateMediaUrl(url) == null);
        equal("https://cdn.example.com/video.mp4?a+b=%2B&amp;x=1", DouyinExtractor.validateMediaUrl("https://cdn.example.com/video.mp4?a+b=%2B&amp;x=1"));
        equal("https://cdn.example.com/a.mp4", DouyinExtractor.validateMediaUrl("//cdn.example.com/a.mp4"));
        for (String address : new String[]{"127.0.0.1", "10.0.0.1", "192.168.0.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "224.0.0.1", "::1", "fe80::1", "2001:db8::1"})
            yes(!DouyinExtractor.publicAddress(InetAddress.getByName(address).getAddress(), true));
        for (String address : new String[]{"198.18.6.212", "198.19.255.254"}) {
            byte[] bytes = InetAddress.getByName(address).getAddress();
            yes(DouyinExtractor.publicAddress(bytes, true)); yes(!DouyinExtractor.publicAddress(bytes, false));
        }
        yes(DouyinExtractor.publicAddress(InetAddress.getByName("8.8.8.8").getAddress(), false));
        yes(DouyinExtractor.publicAddress(InetAddress.getByName("2606:4700:4700::1111").getAddress(), false));
    }
    private static final class Plan {
        final byte[] bytes;
        final long length;
        final int status;
        final String redirect;
        boolean closed, disconnected;
        Plan(byte[] bytes, long length) { this(bytes, length, 200, null); }
        Plan(byte[] bytes, long length, int status, String redirect) {
            this.bytes = bytes; this.length = length; this.status = status; this.redirect = redirect;
        }
    }
    private static final class FakeConnection extends HttpURLConnection {
        final Plan plan;
        FakeConnection(URL url, Plan plan) { super(url); this.plan = plan; }
        @Override public void connect() { }
        @Override public void disconnect() { plan.disconnected = true; }
        @Override public boolean usingProxy() { return false; }
        @Override public int getResponseCode() {
            yes(!getInstanceFollowRedirects()); equal("", getRequestProperty("Cookie"));
            return plan.status;
        }
        @Override public long getContentLengthLong() { return plan.length; }
        @Override public String getContentType() { return "video/mp4"; }
        @Override public String getHeaderField(String name) { return "Location".equals(name) ? plan.redirect : null; }
        @Override public InputStream getInputStream() {
            return new ByteArrayInputStream(plan.bytes) {
                @Override public synchronized int read(byte[] b, int off, int len) { return super.read(b, off, Math.min(7, len)); }
                @Override public void close() throws IOException { plan.closed = true; super.close(); }
            };
        }
    }
    private static DouyinExtractor.VideoInfo downloadInfo(String... urls) {
        return new DouyinExtractor.VideoInfo(ID, "测试", "作者", 0, 0, 0, Arrays.asList(urls));
    }
    private static void downloads(File directory) throws Exception {
        URL.setURLStreamHandlerFactory(new URLStreamHandlerFactory() {
            @Override public URLStreamHandler createURLStreamHandler(String protocol) {
                if (!"https".equals(protocol)) return null;
                return new URLStreamHandler() {
                    @Override protected URLConnection openConnection(URL url) throws IOException {
                        Plan plan = plans.poll();
                        if (plan == null) throw new AssertionError("Unexpected network operation: " + url);
                        return new FakeConnection(url, plan);
                    }
                };
            }
        });
        MP4[3] = 24; MP4[4] = 'f'; MP4[5] = 't'; MP4[6] = 'y'; MP4[7] = 'p';
        Arrays.fill(MP4, 8, MP4.length, (byte) 123);
        File target = new File(directory, "download.part");
        Plan complete = new Plan(MP4, MP4.length);
        plans.add(complete);
        new DouyinExtractor(null).download(downloadInfo("https://8.8.8.8/a.mp4"), target);
        equal((long) MP4.length, target.length()); yes(complete.closed && complete.disconnected);
        byte[] actual = java.nio.file.Files.readAllBytes(target.toPath()); yes(Arrays.equals(MP4, actual));
        Plan truncated = new Plan(MP4, MP4.length + 1);
        Plan fallback = new Plan(MP4, -1);
        plans.add(truncated); plans.add(fallback);
        new DouyinExtractor(null).download(downloadInfo("https://8.8.8.8/bad.mp4", "https://8.8.4.4/good.mp4"), target);
        equal((long) MP4.length, target.length()); yes(truncated.closed && fallback.closed);
        Plan invalid = new Plan("<html>error</html>".getBytes(StandardCharsets.UTF_8), 18);
        plans.add(invalid);
        fails("下载失败", () -> new DouyinExtractor(null).download(downloadInfo("https://8.8.8.8/html"), target));
        yes(!target.exists() || target.length() == 0); yes(invalid.closed);
        plans.add(new Plan(MP4, 2L * 1024 * 1024 * 1024 + 1));
        fails("下载失败", () -> new DouyinExtractor(null).download(downloadInfo("https://8.8.8.8/huge"), target));
        plans.add(new Plan(MP4, 0, 302, "https://127.0.0.1/private"));
        fails("下载失败", () -> new DouyinExtractor(null).download(downloadInfo("https://8.8.8.8/redirect"), target));
        yes(plans.isEmpty());
        final DouyinExtractor[] cancelling = new DouyinExtractor[1];
        cancelling[0] = new DouyinExtractor(new DouyinExtractor.Events() {
            @Override public void onStatus(String message) { }
            @Override public void onProgress(long downloaded, long total) { cancelling[0].cancel(); }
        });
        Plan cancelled = new Plan(MP4, MP4.length);
        plans.add(cancelled);
        fails("取消", () -> cancelling[0].download(downloadInfo("https://8.8.8.8/cancel"), target));
        yes(cancelled.closed && cancelled.disconnected); yes(!target.exists() || target.length() == 0);
        DouyinExtractor beforeStart = new DouyinExtractor(null); beforeStart.cancel();
        fails("取消", () -> beforeStart.resolve(ID));
        fails("取消", () -> beforeStart.download(downloadInfo("https://8.8.8.8/cancel"), target));
        yes(plans.isEmpty());
    }
    public static void main(String[] args) throws Exception {
        File directory = new File(args.length > 0 ? args[0] : "android/tests/extractor/.build/work");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot create test workspace");
        links(); metadata(); wrappers(); endpoints(); downloads(directory);
        System.out.println("PASS: " + assertions + " assertions; source, metadata, wrappers, endpoint policy, byte-identical download, fallback, truncation, MP4, redirect, size and cancellation; no network used.");
    }
}
