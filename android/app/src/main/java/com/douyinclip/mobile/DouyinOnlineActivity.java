package com.douyinclip.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

/** User-operated official website preview; no collection scraping or media extraction. */
public final class DouyinOnlineActivity extends Activity {
    public static final String HOME = "https://www.douyin.com/?recommend=1";
    private WebView browser;
    private LinearLayout root, toolbar;
    private TextView status;
    private ProgressBar progress;
    private FrameLayout viewport;
    private View fullscreen;
    private WebChromeClient.CustomViewCallback fullscreenCallback;
    private boolean clearing;
    private boolean desktop;
    private boolean pageFailed;
    private boolean backgrounded;
    // Lifecycle only: no collection inspection, native bridge or media URL extraction.
    private static final String MEDIA_GUARD = "(function(bg){window.__douyinclipBackgrounded=bg;"
        + "if(!window.__douyinclipPauseInstalled){document.addEventListener('play',function(e){"
        + "if(window.__douyinclipBackgrounded&&e.target&&e.target.pause)e.target.pause();},true);"
        + "window.__douyinclipPauseInstalled=true;}"
        + "if(bg)document.querySelectorAll('video,audio').forEach(function(m){m.pause();});})(";

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private Button action(String title, String tag, Runnable run) {
        Button button = new Button(this);
        button.setText(title); button.setTextSize(12); button.setAllCaps(false); button.setTag(tag);
        button.setPadding(dp(4), 0, dp(4), 0);
        button.setOnClickListener(v -> run.run());
        return button;
    }
    private void toast(String text) { Toast.makeText(this, text, Toast.LENGTH_LONG).show(); }

    /** Exact host boundary and HTTPS only. Never accept lookalike hosts or app intents. */
    public static boolean isOfficialPage(String value) {
        if (value == null) return false;
        try {
            java.net.URI uri = new java.net.URI(value);
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null || host == null) return false;
            String authority = uri.getRawAuthority();
            if (!host.equalsIgnoreCase(authority) && !(host + ":443").equalsIgnoreCase(authority)) return false;
            return host.equalsIgnoreCase("douyin.com") || host.toLowerCase(java.util.Locale.ROOT).endsWith(".douyin.com");
        } catch (java.net.URISyntaxException error) { return false; }
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        // A previous mobile-mode trial must not send the next visit to the app-download landing page.
        desktop = true;
        root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setBackgroundColor(Color.WHITE);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        toolbar = new LinearLayout(this); toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.addView(action("返回收藏", "online_back", this::finish), new LinearLayout.LayoutParams(0, dp(48), 1));
        toolbar.addView(action("抖音首页", "online_home", () -> load(HOME)), new LinearLayout.LayoutParams(0, dp(48), 2));
        toolbar.addView(action("刷新", "online_reload", () -> { if (browser != null && !clearing) browser.reload(); }), new LinearLayout.LayoutParams(0, dp(48), 1));
        toolbar.addView(action("更多", "online_more", this::showMenu), new LinearLayout.LayoutParams(0, dp(48), 1));
        root.addView(toolbar);
        status = new TextView(this); status.setTextColor(Color.DKGRAY); status.setTextSize(12); status.setPadding(dp(12), dp(6), dp(12), dp(6)); status.setTag("online_status");
        status.setText("抖音网页试用 · 登录后在官方页面打开“我的 / 收藏”。"); root.addView(status);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); progress.setMax(100); root.addView(progress, new LinearLayout.LayoutParams(-1, dp(3)));
        viewport = new FrameLayout(this); root.addView(viewport, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        showIntro();
    }

    private void showIntro() {
        // No network request or WebView login session until the user opens the website.
        LinearLayout intro = new LinearLayout(this); intro.setOrientation(LinearLayout.VERTICAL); intro.setPadding(dp(22), dp(24), dp(22), dp(12));
        TextView title = new TextView(this); title.setText("抖音收藏 · 网页试用"); title.setTextColor(Color.BLACK); title.setTextSize(24); intro.addView(title);
        TextView help = new TextView(this); help.setTextColor(Color.DKGRAY); help.setTextSize(15); help.setPadding(0, dp(18), 0, dp(18));
        help.setText("尝试在抖音官方网页登录，再进入“我的 / 收藏”联网观看。\n\n本版仅提供官方网页和播放器入口，未接入原生收藏列表。登录、收藏入口和播放尚未验证，取决于抖音网页支持情况。\n\n不会自动保存视频到本地视频库或相册；播放仍消耗流量并可能产生缓存。登录状态保存在本机，可从“更多”清除。验证码、扫码请在官方页面自行完成。\n\n网页不支持时，可从“更多”用外部应用打开，可能唤起抖音；内外登录状态不共享。"); intro.addView(help);
        Button open = action("打开抖音官方网页", "online_open", () -> load(HOME)); intro.addView(open, new LinearLayout.LayoutParams(-1, dp(52)));
        android.widget.ScrollView scroll = new android.widget.ScrollView(this); scroll.addView(intro); viewport.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        progress.setVisibility(View.GONE);
    }

    private void createBrowser() {
        if (browser != null || clearing) return;
        try {
        viewport.removeAllViews(); browser = new WebView(this); browser.setTag("online_webview");
        WebSettings settings = browser.getSettings(); settings.setJavaScriptEnabled(true); settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false); settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW); settings.setSafeBrowsingEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(true); settings.setSupportMultipleWindows(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false); settings.setBuiltInZoomControls(true); settings.setDisplayZoomControls(false);
        settings.setLoadWithOverviewMode(true); settings.setUseWideViewPort(true); settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        CookieManager.getInstance().setAcceptCookie(true); CookieManager.getInstance().setAcceptThirdPartyCookies(browser, false);
        applyMode();
        browser.setDownloadListener((url, userAgent, disposition, mimetype, length) -> toast("在线观看入口不保存下载文件。"));
        browser.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (isOfficialPage(request.getUrl().toString())) return false;
                // Official pages use separate HTTPS origins for embedded verification pages.
                // Keep the top-level boundary without cancelling those child-frame navigations.
                if (!request.isForMainFrame() && "https".equalsIgnoreCase(request.getUrl().getScheme())) return false;
                if (request.isForMainFrame()) status.setText("该跳转未在应用内打开。可从“更多”打开外部应用继续。");
                return true;
            }
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
                if (clearing || view != browser) return;
                if (!isOfficialPage(url)) { view.stopLoading(); return; }
                pageFailed = false;
                progress.setVisibility(View.VISIBLE); status.setText("正在打开抖音官方网页 · " + Uri.parse(url).getHost());
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (clearing || view != browser || !isOfficialPage(url)) return;
                updateMediaState();
                if (pageFailed) return;
                progress.setVisibility(View.GONE); CookieManager.getInstance().flush();
                status.setText("抖音官方网页 · " + Uri.parse(url).getHost() + " · 收藏与播放以网页支持为准");
            }
            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (view == browser && request.isForMainFrame()) showFailure("网页未能加载，请检查网络后刷新，或从“更多”用外部应用打开。");
            }
            @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
                if (view == browser && request.isForMainFrame()) showFailure("网页返回错误（HTTP " + response.getStatusCode() + "），请稍后刷新。");
            }
            @Override public void onReceivedSslError(WebView view, SslErrorHandler handler, android.net.http.SslError error) {
                handler.cancel(); if (view == browser) showFailure("网页证书校验失败，已停止连接。");
            }
            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (view == browser) {
                    leaveFullscreen(); viewport.removeView(view); browser = null; view.destroy();
                    if (!isFinishing() && !isDestroyed()) { viewport.removeAllViews(); showIntro(); showFailure("网页进程已退出，可重新打开，或从“更多”用外部应用打开。"); }
                } else view.destroy();
                return true;
            }
        });
        browser.setWebChromeClient(new WebChromeClient() {
            @Override public void onProgressChanged(WebView view, int value) { if (!clearing) progress.setProgress(value); }
            @Override public void onPermissionRequest(PermissionRequest request) { request.deny(); }
            @Override public void onShowCustomView(View view, CustomViewCallback callback) {
                if (fullscreen != null) { callback.onCustomViewHidden(); return; }
                fullscreen = view; fullscreenCallback = callback; browser.setVisibility(View.GONE);
                toolbar.setVisibility(View.GONE); status.setVisibility(View.GONE); progress.setVisibility(View.GONE);
                viewport.addView(view, new FrameLayout.LayoutParams(-1, -1));
            }
            @Override public void onHideCustomView() { leaveFullscreen(); }
        });
        viewport.addView(browser, new FrameLayout.LayoutParams(-1, -1));
        } catch (RuntimeException error) {
            if (browser != null) { viewport.removeView(browser); browser.destroy(); browser = null; }
            viewport.removeAllViews(); showIntro();
            showFailure("无法启动系统网页组件，请更新 Android System WebView，或从“更多”用外部应用打开。");
        }
    }

    private void showFailure(String message) {
        if (clearing || isFinishing() || isDestroyed()) return;
        pageFailed = true; progress.setVisibility(View.GONE); status.setText(message);
    }
    private void updateMediaState() {
        if (browser != null) browser.evaluateJavascript(MEDIA_GUARD + backgrounded + ")", null);
    }
    private void applyMode() {
        if (browser == null) return;
        String agent = WebSettings.getDefaultUserAgent(this);
        // Keep the installed Chromium version, without mobile/WebView-only UA tokens.
        // This selects a desktop layout; it does not guarantee the site's WebView support.
        if (desktop) {
            java.util.regex.Matcher chrome = java.util.regex.Pattern.compile("Chrome/([0-9.]+)").matcher(agent);
            if (chrome.find()) agent = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/"
                    + chrome.group(1) + " Safari/537.36";
            else agent = agent.replaceAll("\\([^)]*Android[^)]*\\)", "(X11; Linux x86_64)").replace(" Mobile", "").replace("; wv", "").replace(" Version/4.0", "");
        }
        browser.getSettings().setUserAgentString(agent);
    }
    private void load(String url) {
        if (clearing || !isOfficialPage(url)) return;
        createBrowser(); if (browser != null) browser.loadUrl(url);
    }
    private void showMenu() {
        if (clearing) return;
        new AlertDialog.Builder(this).setTitle("在线观看")
            .setItems(new String[]{desktop ? "切换手机网页" : "切换桌面网页", "用外部应用打开", "清除网页登录状态", "使用说明"}, (dialog, which) -> {
                if (which == 0) {
                    desktop = !desktop; getPreferences(MODE_PRIVATE).edit().putBoolean("desktop", desktop).apply(); applyMode();
                    if (browser != null) browser.reload();
                } else if (which == 1) {
                    String url = browser == null ? HOME : browser.getUrl(); if (!isOfficialPage(url)) url = HOME;
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url)); intent.addCategory(Intent.CATEGORY_BROWSABLE);
                    try { startActivity(intent); } catch (android.content.ActivityNotFoundException error) { toast("没有可打开网页的应用。"); }
                } else if (which == 2) {
                    new AlertDialog.Builder(this).setTitle("清除网页登录状态？")
                        .setMessage("删除应用内网页的 Cookie、WebStorage 和常规缓存，并关闭页面。本地视频与收藏不受影响；外部应用的登录状态不会被清除。如仍显示登录，请到抖音官方页面退出账号。")
                        .setNegativeButton("取消", null).setPositiveButton("清除", (d, w) -> clearSession()).show();
                } else new AlertDialog.Builder(this).setTitle("如何查看收藏")
                    .setMessage("在官方网页登录后进入“我的 / 收藏”。若入口未显示，可切换桌面网页或用外部应用。此原型不抓取收藏列表、不提取播放地址、不绕过登录验证；未验证账号登录后的收藏播放。")
                    .setPositiveButton("知道了", null).show();
            }).show();
    }
    private void leaveFullscreen() {
        if (fullscreen == null) return;
        viewport.removeView(fullscreen); fullscreen = null;
        if (browser != null) browser.setVisibility(View.VISIBLE);
        toolbar.setVisibility(View.VISIBLE); status.setVisibility(View.VISIBLE);
        WebChromeClient.CustomViewCallback callback = fullscreenCallback; fullscreenCallback = null;
        if (callback != null) callback.onCustomViewHidden();
    }
    private void clearSession() {
        clearing = true; leaveFullscreen();
        if (browser != null) {
            browser.stopLoading(); browser.clearCache(true); browser.clearHistory();
            viewport.removeView(browser); browser.destroy(); browser = null;
        }
        WebStorage.getInstance().deleteAllData();
        CookieManager.getInstance().removeAllCookies(success -> {
            CookieManager.getInstance().flush(); clearing = false;
            if (!isFinishing() && !isDestroyed()) {
                viewport.removeAllViews(); showIntro(); status.setText("网页登录状态已清除");
            }
        });
    }
    @Override public void onBackPressed() {
        if (fullscreen != null) { leaveFullscreen(); return; }
        if (browser != null && browser.canGoBack() && !clearing) browser.goBack(); else super.onBackPressed();
    }
    @Override protected void onPause() {
        backgrounded = true; updateMediaState(); leaveFullscreen();
        if (browser != null) browser.onPause(); super.onPause();
    }
    @Override protected void onResume() {
        super.onResume(); backgrounded = false;
        if (browser != null) { browser.onResume(); updateMediaState(); }
    }
    @Override protected void onDestroy() {
        backgrounded = true; updateMediaState(); leaveFullscreen();
        if (browser != null) { browser.stopLoading(); viewport.removeView(browser); browser.destroy(); browser = null; }
        super.onDestroy();
    }
}
