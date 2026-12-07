package com.douyinclip.mobile.tests;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;
import com.douyinclip.mobile.DouyinOnlineActivity;
import com.douyinclip.mobile.LibraryStore;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Account-free native-shell checks, installed only in the separate device-test APK.
 * Run only on an isolated test installation: confirming session removal intentionally
 * clears that installation's WebView cookies, WebStorage and ordinary cache.
 * Never reads an official-site cookie/account or asserts real third-party playback.
 * After the explicit open click, stop loading and block network requests; all later
 * pages are inline, synthetic HTML with no remote resources. Library data is read-only.
 */
public final class OnlineChecks extends Instrumentation {
    private static final long TIMEOUT_MS = 10000;
    private final String token = UUID.randomUUID().toString();
    private final String siteOrigin = "https://online-checks-" + token + ".douyin.com";
    private final String cookieOrigin = "https://online-checks-" + token + ".invalid/";
    private final String fixtureKey = "OnlineChecks-" + token;
    private final String cookieName = "online_checks_" + token.replace("-", "");
    private final List<DouyinOnlineActivity> activities = new ArrayList<>();
    private final StringBuilder details = new StringBuilder();
    private DouyinOnlineActivity online;
    private Context target;
    private Map<String, Object> originalPreferences;
    private String originalPreferenceFile;
    private String originalLibrary;
    private Map<String, String> originalVideos;
    private SharedPreferences onlinePreferences;
    private boolean hadDesktopPreference;
    private boolean originalDesktopPreference;
    private int checks;

    @Override public void onCreate(Bundle arguments) { super.onCreate(arguments); start(); }
    private void check(boolean valid, String description) {
        if (!valid) throw new AssertionError(description);
        checks++; details.append("PASS ").append(description).append('\n');
    }
    private void ui(Runnable task) { runOnMainSync(task); waitForIdleSync(); }
    private Object field(Object owner, String name) {
        try {
            Field value = owner.getClass().getDeclaredField(name);
            value.setAccessible(true); return value.get(owner);
        } catch (Exception error) { throw new RuntimeException(error); }
    }
    private Object invoke(Object owner, String name, Class<?>[] types, Object... arguments) {
        try {
            Method method = owner.getClass().getDeclaredMethod(name, types);
            method.setAccessible(true); return method.invoke(owner, arguments);
        } catch (Exception error) { throw new RuntimeException(error); }
    }
    private WebView browser() { return (WebView)field(online, "browser"); }
    private View tagged(String tag) { return online.getWindow().getDecorView().findViewWithTag(tag); }
    private void click(String tag) {
        ui(() -> {
            View view = tagged(tag);
            if (view == null || !view.isShown() || !view.performClick())
                throw new AssertionError("Missing or unclickable native view: " + tag);
        });
    }
    // Wait helpers do not count assertions; only explicit check() calls do.
    private void waitUi(BooleanSupplier predicate, String description) {
        long end = SystemClock.elapsedRealtime() + TIMEOUT_MS;
        while (SystemClock.elapsedRealtime() < end) {
            AtomicBoolean done = new AtomicBoolean();
            ui(() -> done.set(predicate.getAsBoolean()));
            if (done.get()) return;
            SystemClock.sleep(60);
        }
        throw new AssertionError("Timed out: " + description);
    }
    private String javascript(WebView view, String script) throws Exception {
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        ui(() -> view.evaluateJavascript(script, value -> { result.set(value); completed.countDown(); }));
        if (!completed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            throw new AssertionError("Timed out evaluating local fixture JavaScript");
        return result.get();
    }
    private void waitJavascript(WebView view, String script, String expected, String description) throws Exception {
        long end = SystemClock.elapsedRealtime() + TIMEOUT_MS;
        String actual = null;
        while (SystemClock.elapsedRealtime() < end) {
            actual = javascript(view, script);
            if (expected.equals(actual)) return;
            SystemClock.sleep(60);
        }
        throw new AssertionError("Timed out: " + description + "; local result=" + actual);
    }
    private DouyinOnlineActivity launch() {
        DouyinOnlineActivity activity = (DouyinOnlineActivity)startActivitySync(
                new Intent(target, DouyinOnlineActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        activities.add(activity); online = activity;
        waitUi(() -> tagged("online_open") != null && online.hasWindowFocus(), "native online introduction");
        return activity;
    }
    private WebView openOffline() {
        AtomicReference<WebView> opened = new AtomicReference<>();
        ui(() -> {
            View button = tagged("online_open");
            if (button == null || !button.performClick()) throw new AssertionError("Missing online_open");
            WebView view = browser();
            if (view == null) throw new AssertionError("Explicit open did not create WebView");
            // Stop the user-initiated initial load in this same UI turn. No web-content assertion follows.
            view.stopLoading(); view.getSettings().setBlockNetworkLoads(true); opened.set(view);
        });
        return opened.get();
    }
    private void localPage(WebView view, String page) throws Exception {
        String url = siteOrigin + "/" + page;
        String html = "<!doctype html><html><head><meta charset=\"UTF-8\"><title>Offline OnlineChecks</title></head>"
                + "<body><p id=\"fixture\" data-page=\"" + page + "\">Synthetic local test page; not official content or playback.</p></body></html>";
        ui(() -> { view.stopLoading(); view.loadDataWithBaseURL(url, html, "text/html", "UTF-8", url); });
        waitJavascript(view, "(function(){var p=document.getElementById('fixture');return p?p.getAttribute('data-page'):null;})()",
                "\"" + page + "\"", "inline fixture " + page);
        waitUi(() -> url.equals(view.getUrl()), "inline fixture URL " + page);
    }
    private boolean nativeText(String text, boolean click) {
        AccessibilityNodeInfo root = getUiAutomation().getRootInActiveWindow();
        if (root == null) return false;
        List<AccessibilityNodeInfo> matches = root.findAccessibilityNodeInfosByText(text);
        try {
            if (!target.getPackageName().contentEquals(root.getPackageName() == null ? "" : root.getPackageName())) return false;
            for (AccessibilityNodeInfo node : matches) {
                if (!text.contentEquals(node.getText() == null ? "" : node.getText()) || !node.isVisibleToUser()) continue;
                if (!click) return true;
                android.graphics.Rect bounds = new android.graphics.Rect();
                node.getBoundsInScreen(bounds);
                AccessibilityNodeInfo action = AccessibilityNodeInfo.obtain(node);
                try {
                    while (action != null && !action.isClickable()) {
                        AccessibilityNodeInfo parent = action.getParent(); action.recycle(); action = parent;
                    }
                    if (action != null && action.isEnabled() && action.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                } finally { if (action != null) action.recycle(); }
                // Native ListView rows may expose visible text without ACTION_CLICK in this emulator.
                // Touch the exact visible target-package text bounds rather than bypassing its listener.
                if (!bounds.isEmpty() && node.isEnabled()) {
                    long now = SystemClock.uptimeMillis();
                    android.view.MotionEvent down = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, bounds.centerX(), bounds.centerY(), 0);
                    android.view.MotionEvent up = android.view.MotionEvent.obtain(now, now + 80, android.view.MotionEvent.ACTION_UP, bounds.centerX(), bounds.centerY(), 0);
                    try { sendPointerSync(down); sendPointerSync(up); waitForIdleSync(); return true; }
                    finally { down.recycle(); up.recycle(); }
                }
            }
            return false;
        } finally {
            for (AccessibilityNodeInfo node : matches) node.recycle();
            root.recycle();
        }
    }
    private void waitNativeText(String text) {
        long end = SystemClock.elapsedRealtime() + TIMEOUT_MS;
        while (SystemClock.elapsedRealtime() < end) {
            if (nativeText(text, false)) return;
            SystemClock.sleep(60);
        }
        throw new AssertionError("Timed out waiting for target-package native dialog text: " + text);
    }
    private void describeNativeWindow() {
        AccessibilityNodeInfo node = getUiAutomation().getRootInActiveWindow();
        if (node == null) { details.append("DIAGNOSTIC no active accessibility root\n"); return; }
        List<AccessibilityNodeInfo> queue = new ArrayList<>(); queue.add(node);
        for (int i = 0; i < queue.size() && i < 100; i++) {
            AccessibilityNodeInfo current = queue.get(i);
            details.append("DIAGNOSTIC ").append(current.getPackageName()).append(" | ")
                    .append(current.getClassName()).append(" | ").append(current.getText()).append(" | ")
                    .append(current.isVisibleToUser()).append(" | ").append(current.isClickable()).append('\n');
            for (int child = 0; child < current.getChildCount(); child++) {
                AccessibilityNodeInfo value = current.getChild(child); if (value != null) queue.add(value);
            }
        }
        for (AccessibilityNodeInfo current : queue) current.recycle();
    }
    private void clickNativeText(String text) {
        long end = SystemClock.elapsedRealtime() + TIMEOUT_MS;
        while (SystemClock.elapsedRealtime() < end) {
            if (nativeText(text, true)) return;
            SystemClock.sleep(60);
        }
        describeNativeWindow();
        throw new AssertionError("Timed out clicking target-package native dialog text: " + text);
    }
    private void sessionConfirmation(boolean useButton) {
        if (useButton) click("online_more");
        else ui(() -> invoke(online, "showMenu", new Class<?>[0]));
        clickNativeText("清除网页登录状态");
        waitNativeText("清除网页登录状态？");
    }
    private String fingerprint(File file) throws Exception {
        if (!file.exists()) return "MISSING";
        if (!file.isFile()) throw new IOException("Expected regular file: " + file);
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[65536]; int count;
            while ((count = input.read(buffer)) != -1) hash.update(buffer, 0, count);
        }
        StringBuilder hex = new StringBuilder();
        for (byte value : hash.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return file.length() + ":" + file.lastModified() + ":" + hex;
    }
    private Map<String, Object> preferences() {
        Map<String, Object> snapshot = new TreeMap<>();
        for (Map.Entry<String, ?> entry : target.getSharedPreferences("douyinclip-library", Context.MODE_PRIVATE).getAll().entrySet()) {
            Object value = entry.getValue();
            snapshot.put(entry.getKey(), value instanceof Set<?> ? new HashSet<>((Set<?>)value) : value);
        }
        return snapshot;
    }
    private String preferenceFile() throws Exception {
        return fingerprint(new File(target.getApplicationInfo().dataDir, "shared_prefs/douyinclip-library.xml"));
    }
    private String library() {
        List<String> rows = new ArrayList<>();
        for (LibraryStore.Item item : new LibraryStore(target).all())
            rows.add(item.uri + "\n" + item.title + "\n" + item.author + "\n" + item.durationMs
                    + "\n" + item.size + "\n" + item.added + "\n" + item.favorite);
        Collections.sort(rows); return rows.toString();
    }
    private Map<String, String> videos() throws Exception {
        Map<String, String> files = new TreeMap<>();
        inventory(new File(target.getFilesDir().getCanonicalFile(), "videos"), "", files); return files;
    }
    private void inventory(File file, String path, Map<String, String> files) throws Exception {
        if (!file.getAbsoluteFile().equals(file.getCanonicalFile())) throw new IOException("Unexpected linked video path: " + file);
        if (!file.exists()) { files.put(path, "MISSING"); return; }
        if (!file.isDirectory()) { files.put(path, fingerprint(file)); return; }
        files.put(path + "/", "DIRECTORY:" + file.lastModified());
        File[] children = file.listFiles();
        if (children == null) throw new IOException("Cannot inventory private videos: " + file);
        for (File child : children) inventory(child, path + "/" + child.getName(), files);
    }
    private void unchanged(String phase) throws Exception {
        check(originalPreferences.equals(preferences()), phase + " preserves every LibraryStore preference value");
        check(originalPreferenceFile.equals(preferenceFile()), phase + " does not rewrite the library preferences file");
        check(originalLibrary.equals(library()), phase + " preserves every local library item field");
        check(originalVideos.equals(videos()), phase + " preserves files/videos paths, bytes, lengths and timestamps");
    }
    private void urlChecks() {
        check("https://www.douyin.com/?recommend=1".equals(DouyinOnlineActivity.HOME),
                "Home points to the official video recommendation entry rather than the app-download landing page");
        String[] allowed = {
            DouyinOnlineActivity.HOME, "https://douyin.com", "https://douyin.com:443/",
            "HTTPS://WWW.DOUYIN.COM/video/1", "https://v.douyin.com/share/video/1?next=https%3A%2F%2Fexample.invalid",
            "https://a.b.douyin.com/", "https://www.douyin.com/#https://example.invalid",
            "https://www.douyin.com:443/video/1?x=1#fragment"
        };
        String[] rejected = {
            null, "", "https://", "http://douyin.com/", "//www.douyin.com/", "douyin.com",
            "javascript:alert(1)", "data:text/html,offline", "file:///sdcard/video.mp4",
            "content://com.douyinclip.mobile.privatevideos/test.mp4", "intent://www.douyin.com/#Intent;scheme=https;end",
            "https://example.invalid/", "https://notdouyin.com/", "https://douyin.com.example.invalid/",
            "https://www.douyin.com.evil.invalid/", "https://douyın.com/", "https://www.douyin.com./",
            "https://user@www.douyin.com/", "https://www.douyin.com@evil.invalid/", "https://evil.invalid@www.douyin.com/",
            "https://www.douyin.com:80/", "https://www.douyin.com:444/", "https://www.douyin.com:/",
            "https://www.douyin.com:bad/", "https://www.douyin.com:0443/", "https://www.douyin.com:443:443/",
            "https://.douyin.com/", "https://a..douyin.com/", "https://-a.douyin.com/", "https://a-.douyin.com/",
            "https://www.douyin.com\\@evil.invalid/", "https://%77ww.douyin.com/"
        };
        for (String url : allowed) check(DouyinOnlineActivity.isOfficialPage(url), "HTTPS official boundary accepts " + url);
        for (String url : rejected) check(!DouyinOnlineActivity.isOfficialPage(url), "HTTPS official boundary rejects " + url);
    }
    private WebResourceRequest navigationRequest(String url, boolean mainFrame) {
        Uri destination = Uri.parse(url);
        return new WebResourceRequest() {
            @Override public Uri getUrl() { return destination; }
            @Override public boolean isForMainFrame() { return mainFrame; }
            @Override public boolean isRedirect() { return false; }
            @Override public boolean hasGesture() { return true; }
            @Override public String getMethod() { return "GET"; }
            @Override public Map<String, String> getRequestHeaders() { return Collections.emptyMap(); }
        };
    }
    private void navigationChecks(WebView view) {
        // Invoke the installed production client directly: these requests never load a page.
        ui(() -> {
            WebViewClient client = view.getWebViewClient();
            check(!client.shouldOverrideUrlLoading(view, navigationRequest(DouyinOnlineActivity.HOME, true)),
                    "Real WebViewClient permits an official HTTPS top-level navigation in a synthetic request");
            check(client.shouldOverrideUrlLoading(view, navigationRequest("https://player.example.invalid/embed/1", true)),
                    "Real WebViewClient rejects an external HTTPS top-level navigation in a synthetic request");
            check(!client.shouldOverrideUrlLoading(view, navigationRequest("https://player.example.invalid/embed/1", false)),
                    "Real WebViewClient permits an external HTTPS iframe navigation in a synthetic request");
            check(client.shouldOverrideUrlLoading(view, navigationRequest("http://player.example.invalid/embed/1", false)),
                    "Real WebViewClient rejects an HTTP iframe navigation in a synthetic request");
            check(client.shouldOverrideUrlLoading(view, navigationRequest("intent://player.example.invalid/#Intent;scheme=https;end", false)),
                    "Real WebViewClient rejects an app-intent iframe navigation in a synthetic request");
            check(client.shouldOverrideUrlLoading(view, navigationRequest("file:///sdcard/online-checks.html", false)),
                    "Real WebViewClient rejects a file iframe navigation in a synthetic request");
        });
    }
    private void desktopAgentChecks(WebView view) {
        ui(() -> {
            String agent = view.getSettings().getUserAgentString();
            check(agent.matches("Mozilla/5\\.0 \\(X11; Linux x86_64\\) AppleWebKit/537\\.36 \\(KHTML, like Gecko\\) Chrome/[0-9.]+ Safari/537\\.36"),
                    "Reopened desktop browser uses a regular X11 Chrome user agent without Android WebView tokens");
            Matcher systemChrome = Pattern.compile("\\bChrome/([0-9.]+)").matcher(WebSettings.getDefaultUserAgent(target));
            check(systemChrome.find() && agent.contains(" Chrome/" + systemChrome.group(1) + " "),
                    "Desktop user agent takes its Chrome version from this device's system user agent");
        });
    }
    private void securityChecks(WebView view) {
        ui(() -> {
            WebSettings settings = view.getSettings();
            check(view == tagged("online_webview") && view.getParent() == field(online, "viewport"), "Explicit open attaches the tagged WebView to the native viewport, not evidence of playback");
            check(settings.getJavaScriptEnabled() && settings.getDomStorageEnabled(), "Official-page compatibility enables JavaScript and DOM storage");
            check(!settings.getAllowFileAccess(), "WebView rejects file access");
            check(!settings.getAllowContentAccess(), "WebView rejects content-provider access");
            check(!settings.getAllowFileAccessFromFileURLs() && !settings.getAllowUniversalAccessFromFileURLs(), "File-origin cross-file and universal access remain disabled");
            check(settings.getMixedContentMode() == WebSettings.MIXED_CONTENT_NEVER_ALLOW, "HTTPS WebView forbids mixed content");
            check(settings.getSafeBrowsingEnabled(), "WebView safe browsing is enabled");
            check(settings.getMediaPlaybackRequiresUserGesture(), "Web media requires a user gesture");
            check(!settings.supportMultipleWindows(), "WebView does not support additional windows");
            check(!settings.getJavaScriptCanOpenWindowsAutomatically(), "JavaScript cannot automatically open windows");
            check(settings.getCacheMode() == WebSettings.LOAD_NO_CACHE, "Online entry does not prefer a reusable HTTP cache");
            check(CookieManager.getInstance().acceptCookie(), "First-party cookies remain available for user-operated official login");
            check(!CookieManager.getInstance().acceptThirdPartyCookies(view), "Third-party cookies are disabled for this WebView");
            check(DouyinOnlineActivity.isOfficialPage(DouyinOnlineActivity.HOME), "Official HTTPS boundary accepts the home URL");
            check(!DouyinOnlineActivity.isOfficialPage("https://douyin.com.example.invalid/"),
                    "Official HTTPS boundary rejects a lookalike host before WebView navigation");
            check(!DouyinOnlineActivity.isOfficialPage("intent://douyin/#Intent;scheme=snssdk1128;end"),
                    "Official HTTPS boundary rejects app-intent escapes");
        });
    }
    private void seedCookie() throws Exception {
        CountDownLatch completed = new CountDownLatch(1); AtomicBoolean accepted = new AtomicBoolean();
        ui(() -> CookieManager.getInstance().setCookie(cookieOrigin,
                cookieName + "=fixture; Path=/; Max-Age=3600; Secure; SameSite=Lax", value -> {
                    accepted.set(Boolean.TRUE.equals(value)); completed.countDown();
                }));
        if (!completed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) throw new AssertionError("Timed out seeding synthetic cookie");
        ui(() -> CookieManager.getInstance().flush());
        check(accepted.get(), "Reserved .invalid origin accepts only this run's synthetic cookie fixture");
        waitUi(() -> {
            String cookie = CookieManager.getInstance().getCookie(cookieOrigin);
            return cookie != null && cookie.contains(cookieName + "=fixture");
        }, "synthetic cookie persistence");
        check(true, "Synthetic cookie is observable without reading any official-site cookies");
    }
    private void cleanup() {
        try {
            if (online != null && !online.isDestroyed()) {
                WebView view = browser();
                if (view != null) {
                    AtomicReference<String> url = new AtomicReference<>(); ui(() -> url.set(view.getUrl()));
                    if (url.get() != null && url.get().startsWith(siteOrigin + "/"))
                        javascript(view, "try{localStorage.removeItem('" + fixtureKey + "');}catch(e){}");
                }
            }
        } catch (Throwable error) { details.append("CLEANUP local fixture: ").append(error).append('\n'); }
        try {
            if (onlinePreferences != null) {
                SharedPreferences.Editor restore = onlinePreferences.edit();
                if (hadDesktopPreference) restore.putBoolean("desktop", originalDesktopPreference);
                else restore.remove("desktop");
                if (!restore.commit()) details.append("CLEANUP desktop preference was not saved\n");
            }
        } catch (Throwable error) { details.append("CLEANUP desktop preference: ").append(error).append('\n'); }
        try {
            ui(() -> {
                CookieManager.getInstance().setCookie(cookieOrigin, cookieName + "=; Path=/; Max-Age=0; Secure", null);
                CookieManager.getInstance().flush();
                for (DouyinOnlineActivity activity : activities)
                    if (!activity.isDestroyed() && !activity.isFinishing()) activity.finish();
            });
        } catch (Throwable error) { details.append("CLEANUP native windows: ").append(error).append('\n'); }
    }
    @Override public void onStart() {
        Bundle answer = new Bundle(); Throwable failure = null;
        try {
            target = getTargetContext();
            originalPreferences = preferences(); originalPreferenceFile = preferenceFile();
            originalLibrary = library(); originalVideos = videos();
            urlChecks();
            launch();
            onlinePreferences = online.getPreferences(Context.MODE_PRIVATE);
            hadDesktopPreference = onlinePreferences.contains("desktop");
            originalDesktopPreference = onlinePreferences.getBoolean("desktop", true);
            ui(() -> {
                check(browser() == null, "Launching the native introduction does not instantiate a WebView or login session");
                check(tagged("online_open") != null && tagged("online_webview") == null, "Introduction offers an explicit open action with no hidden tagged browser");
                check(tagged("online_home") != null && tagged("online_more") != null && tagged("online_back") != null
                        && tagged("online_status") instanceof TextView, "Native toolbar and status expose their stable automation tags");
                invoke(online, "load", new Class<?>[]{String.class}, "https://douyin.com.example.invalid/");
                check(browser() == null, "Rejected load cannot implicitly instantiate a WebView before explicit open");
            });
            click("online_more");
            clickNativeText("切换手机网页");
            waitUi(() -> online.hasWindowFocus(), "mobile-mode menu closes on the native introduction");
            ui(() -> {
                check(!((Boolean)field(online, "desktop")), "Native mode menu can switch the current Activity to mobile mode");
                check(!onlinePreferences.getBoolean("desktop", true), "Current Activity saves the mobile-mode preference for the next launch regression check");
            });
            unchanged("Native introduction");
            DouyinOnlineActivity intro = online;
            ui(() -> online.onBackPressed());
            waitUi(intro::isDestroyed, "system back from introduction");
            check(true, "System back closes the introduction without opening a website");

            launch();
            ui(() -> check(((Boolean)field(online, "desktop")), "A new Activity defaults to desktop mode despite the previous Activity's saved mobile preference"));
            WebView first = openOffline(); securityChecks(first); desktopAgentChecks(first); navigationChecks(first);
            unchanged("Explicit online open");
            localPage(first, "seed");
            check("\"fixture\"".equals(javascript(first, "localStorage.setItem('" + fixtureKey + "','fixture');localStorage.getItem('" + fixtureKey + "')")),
                    "Inline synthetic official-subdomain page seeds only this run's DOM-storage key");
            seedCookie();
            sessionConfirmation(true);
            ui(() -> check(browser() == first && !((Boolean)field(online, "clearing")), "Opening session-clear confirmation has not destroyed the browser or started clearing"));
            clickNativeText("取消");
            waitUi(() -> online.hasWindowFocus(), "cancelled confirmation returns focus");
            ui(() -> check(browser() == first && !((Boolean)field(online, "clearing")) && tagged("online_webview") == first,
                    "Cancelling session clear keeps the same attached browser and idle clearing state"));
            check("\"fixture\"".equals(javascript(first, "localStorage.getItem('" + fixtureKey + "')")), "Cancelling session clear preserves the synthetic DOM-storage value");
            waitUi(() -> {
                String cookie = CookieManager.getInstance().getCookie(cookieOrigin);
                return cookie != null && cookie.contains(cookieName + "=fixture");
            }, "cancel preserves synthetic cookie");
            check(true, "Cancelling session clear preserves the synthetic cookie");
            unchanged("Cancelled session clear");

            sessionConfirmation(false);
            clickNativeText("清除");
            waitUi(() -> !((Boolean)field(online, "clearing")) && browser() == null && tagged("online_open") != null,
                    "asynchronous session clear completion and native introduction");
            check(true, "Confirming session clear asynchronously releases the browser and restores the introduction");
            ui(() -> check(tagged("online_webview") == null && first.getParent() == null, "Cleared WebView is detached and no tagged browser remains"));
            waitUi(() -> CookieManager.getInstance().getCookie(cookieOrigin) == null, "synthetic cookie removal after callback");
            check(true, "Session-clear cookie callback eventually removes the synthetic cookie");
            ui(() -> check(((TextView)tagged("online_status")).getText().toString().contains("已清除"), "Completed session clear reports its native success status"));
            unchanged("Confirmed session clear");

            WebView second = openOffline();
            check(second != first, "Explicit reopen creates a fresh browser instead of reusing the destroyed session");
            localPage(second, "after-clear");
            waitJavascript(second, "(function(){try{return localStorage.getItem('" + fixtureKey + "')===null?'cleared':'present';}catch(e){return 'error';}})()",
                    "\"cleared\"", "asynchronous WebStorage removal visible from a fresh WebView");
            check(true, "WebStorage clear eventually removes the synthetic localStorage key in a fresh browser; no IndexedDB/all-storage claim");
            ui(() -> check(!CookieManager.getInstance().acceptThirdPartyCookies(second)
                    && second.getSettings().getMixedContentMode() == WebSettings.MIXED_CONTENT_NEVER_ALLOW,
                    "Fresh browser reapplies third-party-cookie and HTTPS mixed-content restrictions"));

            localPage(second, "media-lifecycle");
            waitJavascript(second, "window.__douyinclipPauseInstalled===true?'ready':'pending'", "\"ready\"",
                    "offline page receives the native media lifecycle guard");
            check("\"ready\"".equals(javascript(second,
                    "(function(){var v=document.createElement('video');window.__onlineChecksMedia=v;"
                    + "window.__onlineChecksPauseCount=0;window.__onlineChecksPlayCount=0;"
                    + "v.pause=function(){window.__onlineChecksPauseCount++;};"
                    + "v.play=function(){window.__onlineChecksPlayCount++;};document.body.appendChild(v);return 'ready';})()")),
                    "Synthetic media element installs pause/play spies without a source or playback");
            ui(() -> invoke(online, "onPause", new Class<?>[0]));
            waitJavascript(second, "window.__douyinclipBackgrounded===true?'paused':'active'", "\"paused\"",
                    "native onPause marks the synthetic page backgrounded");
            check(Integer.parseInt(javascript(second, "window.__onlineChecksPauseCount")) >= 1,
                    "onPause explicitly pauses the synthetic video element");
            check(Integer.parseInt(javascript(second,
                    "(function(){window.__onlineChecksMedia.dispatchEvent(new Event('play',{bubbles:true}));"
                    + "return window.__onlineChecksPauseCount;})()")) >= 2,
                    "Background play event is intercepted and paused by the native lifecycle guard");
            ui(() -> invoke(online, "onResume", new Class<?>[0]));
            waitJavascript(second, "window.__douyinclipBackgrounded===false?'active':'paused'", "\"active\"",
                    "native onResume clears the background flag");
            check("0".equals(javascript(second, "window.__onlineChecksPlayCount")),
                    "onResume does not call play on the synthetic element");
            check(Integer.parseInt(javascript(second,
                    "(function(){var n=window.__onlineChecksPauseCount;window.__onlineChecksMedia.dispatchEvent(new Event('play',{bubbles:true}));"
                    + "return window.__onlineChecksPauseCount-n;})()")) == 0,
                    "Foreground synthetic play event is not blocked as background playback");

            localPage(second, "history-one");
            ui(second::clearHistory);
            waitUi(() -> !second.canGoBack(), "reset local fixture history");
            localPage(second, "history-two");
            waitUi(second::canGoBack, "second local fixture history entry");
            check(true, "Two inline pages provide real WebView history without requiring third-party content");
            ui(() -> online.onBackPressed());
            waitJavascript(second, "document.getElementById('fixture').getAttribute('data-page')", "\"history-one\"", "system back uses local WebView history");
            ui(() -> check(!online.isFinishing() && browser() == second, "System back navigates available browser history without closing the Activity"));

            localPage(second, "history-three");
            waitUi(second::canGoBack, "history exists before toolbar exit");
            DouyinOnlineActivity historyActivity = online;
            click("online_back");
            waitUi(historyActivity::isDestroyed, "toolbar return bypasses browser history");
            check(true, "Top return closes the online Activity even while browser history remains");
            check(field(historyActivity, "browser") == null, "Top return destroys and releases the WebView");
            launch();
            click("online_back");
            waitUi(() -> online.isDestroyed(), "toolbar return from the introduction");
            check(true, "Top return also closes the native introduction directly");
            unchanged("All online entry, media lifecycle, history and session-clear flows");
        } catch (Throwable error) { failure = error; }
        finally { cleanup(); }
        answer.putInt("checks", checks); answer.putString("details", details.toString());
        answer.putString("scope", "Offline native-shell/security/session checks only; no account login, official collection or real third-party playback verified");
        if (failure == null) { answer.putString("result", "PASS"); finish(Activity.RESULT_OK, answer); }
        else {
            answer.putString("result", "FAIL"); answer.putString("error", failure.toString());
            java.io.StringWriter stack = new java.io.StringWriter(); failure.printStackTrace(new java.io.PrintWriter(stack));
            answer.putString("stack", stack.toString()); finish(Activity.RESULT_CANCELED, answer);
        }
    }
}
