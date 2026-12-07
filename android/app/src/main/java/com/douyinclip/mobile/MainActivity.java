package com.douyinclip.mobile;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Native touch UI. Network and media work run outside the main thread. */
public final class MainActivity extends Activity {
    private static final int PICK_VIDEO = 11, PICK_FOLDER = 12, PICK_THEME = 13;
    private ThemeCatalog.Theme theme;
    private ScrollView pageScroll;
    private final android.util.SparseIntArray pagePositions = new android.util.SparseIntArray();
    private int shareSelectionStart, shareSelectionEnd;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService mediaWork = Executors.newFixedThreadPool(2);
    private final LruCache<String, Bitmap> thumbnails = new LruCache<String, Bitmap>(16 * 1024) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getAllocationByteCount() / 1024; }
    };
    private LibraryStore library;
    private List<LibraryStore.Item> items = new ArrayList<>();
    private LinearLayout shell, page, nav;
    private FrameLayout body;
    private EditText shareInput, searchInput;
    private LinearLayout cards;
    private TextView countLabel, statusLabel, taskTitle;
    private ProgressBar downloadProgress;
    private Button startButton, cancelButton;
    private int tab, themeIndex;
    private volatile int generation;
    private volatile boolean destroyed;
    private boolean receiverRegistered, openingFeed, exporting;
    private final java.util.concurrent.atomic.AtomicBoolean exportCancelled = new java.util.concurrent.atomic.AtomicBoolean();
    private AlertDialog exportDialog;
    private String shareText = "", query = "";
    private int bg, surface, text, muted, accent, accentText;
    private final Runnable filter = this::renderCards;
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            updateDownload();
            if (!DownloadService.current().busy) refreshLibrary();
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        library = new LibraryStore(this);
        themeIndex = ThemeCatalog.get(getPreferences(MODE_PRIVATE).getInt("theme", 0)).index;
        if (state != null) {
            tab = state.getInt("tab"); query = state.getString("query", ""); shareText = state.getString("share", "");
            shareSelectionStart = state.getInt("share_start"); shareSelectionEnd = state.getInt("share_end");
            for (int i = 0; i < 4; i++) pagePositions.put(i, state.getInt("scroll_" + i));
        }
        if (state == null) receiveIntent(getIntent());
        buildShell();
        refreshLibrary();
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private LinearLayout.LayoutParams lp(int w, int h) { return new LinearLayout.LayoutParams(w, h); }
    private TextView label(String value, float size, int color, boolean bold) {
        TextView view = new TextView(this); view.setText(value); view.setTextSize(size); view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create(theme == null ? "sans-serif-medium" : theme.titleFamily, Typeface.BOLD));
        return view;
    }
    private GradientDrawable shape(int color, float radius) {
        GradientDrawable drawable = new GradientDrawable(); drawable.setColor(color); drawable.setCornerRadius(dp(radius)); return drawable;
    }
    private int emphasis() {
        double a = Color.luminance(accent), b = Color.luminance(bg);
        return (Math.max(a, b) + .05) / (Math.min(a, b) + .05) >= 4.5 ? accent : text;
    }
    private Button button(String value, boolean primary) {
        Button button = new Button(this); button.setText(value); button.setAllCaps(false); button.setTextSize(14);
        button.setTextColor(primary ? accentText : text);
        GradientDrawable base = shape(primary ? accent : surface, theme.buttonRadius);
        base.setStroke(dp(Math.max(1, theme.borderWidth)), theme.borderWidth > 1 ? text : theme.line);
        int ripple = (text & 0x00FFFFFF) | 0x22000000;
        button.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(ripple), base, null));
        button.setStateListAnimator(null); button.setElevation(dp(theme.shadow));
        if ("pixel".equals(theme.id)) button.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        button.setMinimumHeight(dp(48)); button.setMinHeight(dp(48)); button.setPadding(dp(16), dp(8), dp(16), dp(8));
        return button;
    }
    private void toast(String value) { Toast.makeText(this, value, Toast.LENGTH_LONG).show(); }

    private void buildShell() {
        theme = ThemeCatalog.get(themeIndex);
        bg = theme.bg; surface = theme.surface; text = theme.text;
        muted = theme.muted; accent = theme.accent; accentText = theme.accentText;
        getWindow().setStatusBarColor(bg); getWindow().setNavigationBarColor(surface);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else getWindow().getDecorView().setSystemUiVisibility(theme.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        shell = new LinearLayout(this); shell.setOrientation(LinearLayout.VERTICAL); shell.setBackgroundColor(bg);
        shell.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        LinearLayout header = new LinearLayout(this); header.setGravity(Gravity.CENTER_VERTICAL); header.setPadding(dp(22), dp(14), dp(18), dp(10));
        TextView brand = label("DouyinClip", 23, text, true); header.addView(brand, new LinearLayout.LayoutParams(0, dp(48), 1)); brand.setGravity(Gravity.CENTER_VERTICAL);
        Button themeToggle = button("主题", false); themeToggle.setTag("action_theme"); themeToggle.setOnClickListener(view -> chooseTheme()); header.addView(themeToggle, lp(dp(68), dp(44)));
        shell.addView(header);
        body = new FrameLayout(this); shell.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        nav = new LinearLayout(this); nav.setPadding(dp(8), dp(7), dp(8), dp(8)); nav.setBackgroundColor(surface);
        String[] titles = {"视频库", "收藏", "下载", "设置"};
        for (int i = 0; i < titles.length; i++) {
            final int index = i;
            TextView item = label(titles[i], 14, i == tab ? emphasis() : muted, i == tab); item.setGravity(Gravity.CENTER); item.setTag("nav_" + i);
            item.setBackground(shape(i == tab ? bg : surface, theme.buttonRadius)); item.setOnClickListener(view -> switchTab(index));
            nav.addView(item, new LinearLayout.LayoutParams(0, dp(49), 1));
        }
        shell.addView(nav); setContentView(shell); showPage();
        shell.post(() -> {
            if (destroyed || Build.VERSION.SDK_INT < 30) return;
            WindowInsetsController controller = getWindow().getInsetsController();
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            if (controller != null) controller.setSystemBarsAppearance(theme.dark ? 0 : mask, mask);
            shell.requestApplyInsets();
        });
    }

    private void rememberPage() {
        if (pageScroll != null) pagePositions.put(tab, pageScroll.getScrollY());
        if (tab == 2 && shareInput != null) {
            shareText = shareInput.getText().toString();
            shareSelectionStart = Math.max(0, shareInput.getSelectionStart());
            shareSelectionEnd = Math.max(0, shareInput.getSelectionEnd());
        }
    }
    private void switchTab(int next) {
        rememberPage();
        tab = next;
        for (int i = 0; i < nav.getChildCount(); i++) {
            TextView item = (TextView)nav.getChildAt(i); item.setTextColor(i == tab ? emphasis() : muted); item.setBackground(shape(i == tab ? bg : surface, theme.buttonRadius));
        }
        showPage();
    }
    private void showPage() {
        generation++; body.removeAllViews(); shareInput = null; cards = null;
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true); pageScroll = scroll;
        page = new LinearLayout(this); page.setOrientation(LinearLayout.VERTICAL); page.setPadding(dp(22), dp(10), dp(22), dp(22));
        scroll.addView(page, new ScrollView.LayoutParams(-1, -2)); body.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        if (tab == 0 || tab == 1) buildLibrary(); else if (tab == 2) buildDownload(); else buildSettings();
        int expectedTab = tab;
        scroll.post(() -> { if (!destroyed && pageScroll == scroll && tab == expectedTab) scroll.scrollTo(0, pagePositions.get(expectedTab)); });
    }
    private void heading(String title, String subtitle) {
        TextView titleView = label(title, 28, text, true); page.addView(titleView);
        TextView sub = label(subtitle, 13, muted, false); sub.setPadding(0, dp(8), 0, dp(14)); page.addView(sub);
        ThemeArtView motif = new ThemeArtView(this, theme, false);
        motif.setBackground(shape(theme.bg, theme.radius)); motif.setClipToOutline(true);
        motif.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        page.addView(motif, lp(-1, dp(52))); gap(18);
    }
    private void gap(int height) { page.addView(new View(this), lp(1, dp(height))); }

    private void buildLibrary() {
        heading(tab == 1 ? "我的收藏" : "我的视频", tab == 1 ? "喜欢的片段，随时再看。" : "留住喜欢的每一刻。");
        if (tab == 1) {
            Button online = button("在线片单 · 应用内播放", true);
            online.setTag("action_douyin_online");
            online.setOnClickListener(view -> startActivity(new Intent(this, OnlineCollectionActivity.class).putExtra("theme", themeIndex)));
            page.addView(online, lp(-1, dp(52))); gap(8);
            page.addView(label("手动添加作品链接，直接在应用内播放。尚未同步抖音账号收藏；下方是本地收藏。", 12, muted, false)); gap(16);
        }
        LinearLayout actions = new LinearLayout(this);
        Button add = button("＋ 导入视频", false); add.setTag("action_import"); add.setOnClickListener(view -> importChoice());
        Button download = button("下载视频", true); download.setOnClickListener(view -> switchTab(2));
        LinearLayout.LayoutParams first = new LinearLayout.LayoutParams(0, dp(48), 1); first.setMarginEnd(dp(10));
        actions.addView(add, first); actions.addView(download, new LinearLayout.LayoutParams(0, dp(48), 1)); page.addView(actions); gap(16);
        searchInput = new EditText(this); searchInput.setSingleLine(true); searchInput.setTextColor(text); searchInput.setHintTextColor(muted);
        searchInput.setTextSize(14); searchInput.setPadding(dp(14), 0, dp(12), 0); searchInput.setBackground(shape(theme.field, theme.buttonRadius));
        searchInput.setHint("搜索标题、作者"); searchInput.setText(query); searchInput.setTag("input_search"); page.addView(searchInput, lp(-1, dp(48)));
        searchInput.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int st, int c, int after) { }
            public void onTextChanged(CharSequence s, int st, int before, int count) { query = s.toString(); handler.removeCallbacks(filter); handler.postDelayed(filter, 140); }
            public void afterTextChanged(Editable value) { }
        });
        countLabel = label("", 12, muted, false); countLabel.setPadding(0, dp(15), 0, dp(12)); page.addView(countLabel);
        cards = new LinearLayout(this); cards.setOrientation(LinearLayout.VERTICAL); page.addView(cards); renderCards();
    }

    private void renderCards() {
        if (cards == null || destroyed || tab > 1) return;
        generation++;
        cards.removeAllViews();
        List<LibraryStore.Item> shown = new ArrayList<>();
        String wanted = query.trim().toLowerCase(Locale.ROOT);
        for (LibraryStore.Item item : items) if ((tab != 1 || item.favorite) && (wanted.isEmpty() || (item.title + " " + item.author).toLowerCase(Locale.ROOT).contains(wanted))) shown.add(item);
        countLabel.setText(shown.size() + " 个视频 · 仅显示已导入和下载的内容");
        if (shown.isEmpty()) {
            LinearLayout empty = new LinearLayout(this); empty.setOrientation(LinearLayout.VERTICAL); empty.setGravity(Gravity.CENTER); empty.setPadding(dp(14), dp(48), dp(14), dp(48));
            TextView icon = label("▷", 46, emphasis(), false); icon.setGravity(Gravity.CENTER); icon.setBackground(shape(surface, theme.radius)); empty.addView(icon, lp(dp(88), dp(88)));
            TextView title = label(wanted.isEmpty() ? tab == 1 ? "还没有收藏" : "还没有视频" : "没有找到匹配的视频", 20, text, true);
            title.setGravity(Gravity.CENTER); title.setPadding(0, dp(22), 0, dp(9)); empty.addView(title);
            TextView hint = label(tab == 1 ? "点亮视频卡片的星标，就能在这里找到。" : "导入手机里的视频，或粘贴抖音分享链接。", 13, muted, false); hint.setGravity(Gravity.CENTER); empty.addView(hint); cards.addView(empty); return;
        }
        int columns = getResources().getConfiguration().screenWidthDp >= 600 ? 3 : 2;
        LinearLayout row = null;
        for (int i = 0; i < Math.min(shown.size(), 120); i++) {
            if (i % columns == 0) { row = new LinearLayout(this); cards.addView(row, lp(-1, -2)); }
            LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(0, -2, 1);
            if (i % columns != columns - 1) cardParams.setMarginEnd(dp(12)); cardParams.bottomMargin = dp(20);
            row.addView(card(shown.get(i)), cardParams);
        }
        if (row != null) for (int i = shown.size() % columns; i > 0 && i < columns; i++) row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        if (shown.size() > 120) cards.addView(label("当前显示前 120 个视频，可搜索查找更多内容。", 12, muted, false));
    }

    private View card(LibraryStore.Item item) {
        LinearLayout card = new LinearLayout(this); card.setOrientation(LinearLayout.VERTICAL);
        FrameLayout cover = new FrameLayout(this);
        GradientDrawable coverShape = shape(surface, theme.coverRadius); coverShape.setStroke(dp(theme.borderWidth), theme.line);
        cover.setBackground(coverShape); cover.setPadding(dp(theme.borderWidth), dp(theme.borderWidth), dp(theme.borderWidth), dp(theme.borderWidth)); cover.setClipToOutline(true);
        int width = Math.max(120, (getResources().getConfiguration().screenWidthDp - 56) / (getResources().getConfiguration().screenWidthDp >= 600 ? 3 : 2));
        card.addView(cover, lp(-1, dp(width * 1.28f)));
        ImageView image = new ImageView(this); image.setScaleType(ImageView.ScaleType.CENTER_CROP); cover.addView(image, new FrameLayout.LayoutParams(-1, -1));
        TextView placeholder = label("▷", 32, muted, false); placeholder.setGravity(Gravity.CENTER); cover.addView(placeholder, new FrameLayout.LayoutParams(-1, -1));
        String key = item.uri;
        Bitmap cached = thumbnails.get(key);
        if (cached != null) { image.setImageBitmap(cached); placeholder.setVisibility(View.GONE); }
        else {
            final int requestGeneration = generation;
            mediaWork.execute(() -> {
                if (destroyed || requestGeneration != generation) return;
                Bitmap bitmap = library.thumbnail(item, 288, 384);
                if (bitmap != null) thumbnails.put(key, bitmap);
                handler.post(() -> { if (!destroyed && requestGeneration == generation && image.isAttachedToWindow() && bitmap != null) { image.setImageBitmap(bitmap); placeholder.setVisibility(View.GONE); } });
            });
        }
        if (item.durationMs > 0) {
            TextView duration = label(LibraryStore.time(item.durationMs), 11, Color.WHITE, false); duration.setPadding(dp(6), dp(3), dp(6), dp(3)); duration.setBackground(shape(0xB3000000, 6));
            FrameLayout.LayoutParams corner = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END); corner.setMargins(dp(8), dp(8), dp(8), dp(8)); cover.addView(duration, corner);
        }
        cover.setContentDescription("播放 " + item.title); cover.setOnClickListener(view -> openItem(item)); cover.setOnLongClickListener(view -> { itemMenu(item); return true; });
        TextView title = label(item.title.split("#", 2)[0].replaceAll("_\\d{15,22}$", ""), 14, text, true); title.setMaxLines(2); title.setMinLines(2); title.setEllipsize(android.text.TextUtils.TruncateAt.END); title.setPadding(0, dp(9), 0, 0); card.addView(title);
        LinearLayout line = new LinearLayout(this); line.setGravity(Gravity.CENTER_VERTICAL);
        TextView author = label(item.author.isEmpty() ? "本地视频" : item.author, 11, muted, false); author.setSingleLine(true); author.setEllipsize(android.text.TextUtils.TruncateAt.END); line.addView(author, new LinearLayout.LayoutParams(0, dp(44), 1)); author.setGravity(Gravity.CENTER_VERTICAL);
        TextView star = label(item.favorite ? "★" : "☆", 24, item.favorite ? emphasis() : muted, false); star.setGravity(Gravity.CENTER); star.setContentDescription(item.favorite ? "取消收藏" : "收藏视频");
        star.setOnClickListener(view -> mediaWork.execute(() -> { try { library.favorite(item.uri, !item.favorite); refreshLibrary(); } catch (Exception error) { handler.post(() -> toast("收藏未能保存，请重试。")); } }));
        line.addView(star, lp(dp(44), dp(44))); card.addView(line); return card;
    }

    private List<LibraryStore.Item> visibleItems() {
        List<LibraryStore.Item> visible = new ArrayList<>();
        String wanted = query.trim().toLowerCase(Locale.ROOT);
        for (LibraryStore.Item entry : items) {
            if ((tab != 1 || entry.favorite)
                    && (wanted.isEmpty() || (entry.title + " " + entry.author).toLowerCase(Locale.ROOT).contains(wanted))) {
                visible.add(entry);
            }
        }
        return visible;
    }
    public void openItem(LibraryStore.Item item) {
        if (destroyed || openingFeed || item == null) return;
        openingFeed = true;
        rememberPage();
        List<LibraryStore.Item> queue = visibleItems();
        boolean containsSelected = false;
        for (LibraryStore.Item entry : queue) if (entry.uri.equals(item.uri)) { containsSelected = true; break; }
        if (!containsSelected) queue.add(0, item);
        final String selected = item.uri;
        final String label = tab == 1 ? "我的收藏" : "我的视频";
        mediaWork.execute(() -> {
            try {
                Intent intent = PlaybackQueue.intent(this, queue, selected, label);
                handler.post(() -> {
                    if (!destroyed && !isFinishing() && hasWindowFocus()) startActivity(intent);
                    else openingFeed = false;
                });
            } catch (Exception error) {
                handler.post(() -> { openingFeed = false; if (!destroyed) toast(error.getMessage() == null ? "无法打开此播放列表。" : error.getMessage()); });
            }
        });
    }
    private void itemMenu(LibraryStore.Item item) {
        new AlertDialog.Builder(this).setTitle(item.title).setItems(new String[]{"在应用内播放", item.favorite ? "取消收藏" : "收藏视频", "分享视频", "导出到相册", "移出视频库"}, (dialog, index) -> {
            if (index == 0) openItem(item);
            else if (index == 1) mediaWork.execute(() -> { try { library.favorite(item.uri, !item.favorite); refreshLibrary(); } catch (Exception ignored) { } });
            else if (index == 2) {
                Uri uri = Uri.parse(item.uri);
                Intent share = new Intent(Intent.ACTION_SEND).setType("video/*").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                share.setClipData(ClipData.newRawUri("本地视频", uri));
                try { startActivity(Intent.createChooser(share, "分享视频")); } catch (Exception error) { toast("暂时无法分享，请重新导入视频。"); }
            } else if (index == 3) confirmExport(item);
            else new AlertDialog.Builder(this).setMessage("从本应用列表移除，视频文件会保留。应用内下载的视频请先导出，避免移出后无法从列表找到。").setNegativeButton("取消", null).setPositiveButton("移出", (d, w) -> mediaWork.execute(() -> { try { library.removeFromLibrary(item.uri); refreshLibrary(); } catch (Exception ignored) { } })).show();
        }).show();
    }

    private void confirmExport(LibraryStore.Item item) {
        if (exporting) { toast("正在导出，请稍候。"); return; }
        new AlertDialog.Builder(this).setTitle("导出到相册")
                .setMessage("将复制此视频到 Movies/DouyinClip，相册可以看到。应用内的视频会保留。")
                .setNegativeButton("取消", null).setPositiveButton("导出", (dialog, which) -> exportItem(item)).show();
    }

    private void exportItem(LibraryStore.Item item) {
        if (destroyed || exporting) return;
        exporting = true; exportCancelled.set(false);
        exportDialog = new AlertDialog.Builder(this).setTitle("正在导出到相册")
                .setMessage(item.title).setCancelable(false)
                .setNegativeButton("取消导出", (dialog, which) -> exportCancelled.set(true)).show();
        mediaWork.execute(() -> {
            String message;
            try {
                library.exportToGallery(item, exportCancelled::get);
                message = "已导出到相册 · Movies/DouyinClip";
            } catch (Exception error) {
                message = exportCancelled.get() ? "导出已取消。" : "导出未完成，请检查视频是否可读取和手机剩余空间。";
            }
            final String result = message;
            handler.post(() -> {
                exporting = false;
                if (exportDialog != null) { exportDialog.dismiss(); exportDialog = null; }
                if (!destroyed) toast(result);
            });
        });
    }

    private void importChoice() {
        new AlertDialog.Builder(this).setTitle("导入本地视频").setItems(new String[]{"选择视频文件（可多选）", "选择视频目录"}, (dialog, index) -> {
            if (index == 0) startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), PICK_VIDEO);
            else startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), PICK_FOLDER);
        }).show();
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_THEME) {
            if (result == RESULT_OK && data != null) {
                themeIndex = ThemeCatalog.get(data.getIntExtra("theme_index", themeIndex)).index;
                getPreferences(MODE_PRIVATE).edit().putInt("theme", themeIndex).apply();
                buildShell();
            }
            return;
        }
        if (result != RESULT_OK || data == null || request != PICK_VIDEO && request != PICK_FOLDER) return;
        List<Uri> selected = new ArrayList<>();
        if (data.getData() != null) selected.add(data.getData());
        else if (data.getClipData() != null) for (int i = 0; i < data.getClipData().getItemCount(); i++) selected.add(data.getClipData().getItemAt(i).getUri());
        for (Uri uri : selected) try { getContentResolver().takePersistableUriPermission(uri, data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { }
        toast("正在读取视频，稍后会显示在视频库。");
        mediaWork.execute(() -> {
            int count = 0;
            for (Uri uri : selected) try { if (request == PICK_FOLDER) count += library.importTree(uri); else { library.importVideo(uri); count++; } } catch (Exception ignored) { }
            final int imported = count;
            handler.post(() -> { if (!destroyed) toast(imported > 0 ? "已导入 " + imported + " 个视频" : "没有读取到可用视频，请重新选择。"); }); refreshLibrary();
        });
    }

    private void buildDownload() {
        heading("下载视频", "把喜欢的视频，留在手机里。");
        TextView inputTitle = label("添加分享链接", 16, text, true); page.addView(inputTitle); gap(12);
        shareInput = new EditText(this); shareInput.setTag("input_share"); shareInput.setTextColor(text); shareInput.setHintTextColor(muted); shareInput.setTextSize(14);
        shareInput.setMinLines(4); shareInput.setGravity(Gravity.TOP); shareInput.setHint("粘贴抖音视频链接，或完整分享文案"); shareInput.setText(shareText);
        shareInput.setSelection(Math.min(shareSelectionStart, shareText.length()), Math.min(shareSelectionEnd, shareText.length()));
        shareInput.setPadding(dp(15), dp(15), dp(15), dp(15)); shareInput.setBackground(shape(theme.field, theme.radius)); page.addView(shareInput, lp(-1, dp(138))); gap(10);
        LinearLayout tools = new LinearLayout(this);
        Button paste = button("粘贴", false); paste.setOnClickListener(view -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            if (clipboard.hasPrimaryClip() && clipboard.getPrimaryClip().getItemCount() > 0) shareInput.setText(clipboard.getPrimaryClip().getItemAt(0).coerceToText(this));
        });
        Button clear = button("清空", false); clear.setOnClickListener(view -> { shareInput.setText(""); shareText = ""; });
        tools.addView(paste, lp(dp(92), dp(45))); LinearLayout.LayoutParams clearParams = lp(dp(92), dp(45)); clearParams.setMarginStart(dp(10)); tools.addView(clear, clearParams); page.addView(tools); gap(20);
        TextView location = label("保存位置\n仅保存在应用内，不出现在相册\n长按视频可导出到相册。卸载应用或清除数据会删除应用内下载。", 13, muted, false); location.setPadding(dp(15), dp(14), dp(15), dp(14)); location.setBackground(shape(surface, theme.radius)); page.addView(location, lp(-1, -2)); gap(18);
        startButton = button("解析并下载", true); startButton.setTag("action_download"); startButton.setOnClickListener(view -> beginDownload()); page.addView(startButton, lp(-1, dp(52))); gap(10);
        cancelButton = button("取消任务", false); cancelButton.setTag("action_cancel"); cancelButton.setOnClickListener(view -> startService(new Intent(this, DownloadService.class).setAction(DownloadService.ACTION_CANCEL))); page.addView(cancelButton, lp(-1, dp(48))); gap(23);
        taskTitle = label("", 16, text, true); taskTitle.setMaxLines(2); page.addView(taskTitle);
        downloadProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); downloadProgress.setMax(1000); page.addView(downloadProgress, lp(-1, dp(18))); gap(10);
        statusLabel = label("", 13, muted, false); statusLabel.setTag("download_status"); page.addView(statusLabel); gap(18);
        TextView note = label("支持公开的单个视频。平台要求登录或验证时，解析可能暂时不可用；请稍后重试。", 12, muted, false); page.addView(note);
        updateDownload();
    }
    private void beginDownload() {
        shareText = shareInput.getText().toString().trim();
        try { DouyinExtractor.extractShareUrl(shareText); }
        catch (Exception error) { toast(error.getMessage()); return; }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 21);
        startForegroundService(new Intent(this, DownloadService.class).setAction(DownloadService.ACTION_START).putExtra("share_text", shareText));
        handler.postDelayed(this::updateDownload, 120);
    }
    private void updateDownload() {
        if (destroyed || tab != 2 || startButton == null || shareInput == null) return;
        DownloadService.Status state = DownloadService.current();
        startButton.setEnabled(!state.busy); shareInput.setEnabled(!state.busy);
        cancelButton.setVisibility(state.busy ? View.VISIBLE : View.GONE);
        statusLabel.setText(state.message); taskTitle.setText(state.title);
        downloadProgress.setIndeterminate(state.busy && state.total <= 0);
        downloadProgress.setProgress(state.total > 0 ? (int)Math.min(1000, state.done * 1000 / state.total) : 0);
    }

    private void buildSettings() {
        heading("设置", "你的视频库，留在你的手机。");
        Button themeSetting = button("主题风格 · " + theme.name, false); themeSetting.setOnClickListener(view -> chooseTheme()); page.addView(themeSetting, lp(-1, dp(54))); gap(18);
        page.addView(label("本地保存", 17, text, true)); gap(8);
        page.addView(label("新下载仅保存在应用内，不出现在相册。长按视频选择“导出到相册”可另存到 Movies/DouyinClip。卸载应用或清除应用数据会删除应用内下载，请先导出重要视频。已有下载和导入视频保留在原位置；更新不会自动移动或删除。", 14, muted, false)); gap(24);
        page.addView(label("分享链接导入", 17, text, true)); gap(8);
        page.addView(label("可在抖音中复制链接后粘贴，或通过系统分享菜单将文字发送到 DouyinClip。只在你点击“解析并下载”后开始请求。", 14, muted, false)); gap(24);
        page.addView(label("关于 DouyinClip", 17, text, true)); gap(8);
        page.addView(label("安卓预览版 0.5.0-preview4 · Android 10+\n原生在线片单需手动添加链接，不同步账号收藏；公开单个 MP4 可在应用内在线播放。\n本地解析与保存，使用安卓自带播放器。视频兼容性以系统解码支持为准。", 14, muted, false)); gap(20);
        Button source = button("查看开源手机分支", false); source.setOnClickListener(view -> {
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/kuangry/douyinclip/tree/mobile"))); }
            catch (android.content.ActivityNotFoundException missing) { toast("请在浏览器打开 github.com/kuangry/douyinclip/tree/mobile"); }
        }); page.addView(source, lp(-1, dp(50)));
    }
    private void chooseTheme() {
        rememberPage();
        android.view.inputmethod.InputMethodManager keyboard = getSystemService(android.view.inputmethod.InputMethodManager.class);
        if (keyboard != null && shell != null) keyboard.hideSoftInputFromWindow(shell.getWindowToken(), 0);
        startActivityForResult(new Intent(this, ThemePickerActivity.class).putExtra("current_theme", themeIndex), PICK_THEME);
    }
    private void refreshLibrary() {
        if (destroyed) return;
        final List<LibraryStore.Item> loaded = library.all();
        handler.post(() -> { if (!destroyed) { items = loaded; renderCards(); } });
    }
    private void receiveIntent(Intent intent) {
        if (intent == null) return;
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            CharSequence incomingText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            String incoming = incomingText == null ? null : incomingText.toString();
            if (incoming != null) { shareText = incoming.substring(0, Math.min(incoming.length(), 32768)); tab = 2; }
        } else if (intent.getBooleanExtra("open_download", false)) tab = 2;
    }
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (shareInput != null) shareText = shareInput.getText().toString();
        setIntent(intent); receiveIntent(intent); buildShell();
    }
    @Override protected void onResume() { super.onResume(); openingFeed = false; }
    @Override protected void onStart() {
        super.onStart();
        if (!receiverRegistered) {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, new IntentFilter(DownloadService.ACTION_STATUS), Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(receiver, new IntentFilter(DownloadService.ACTION_STATUS));
            receiverRegistered = true;
        }
        refreshLibrary(); updateDownload();
    }
    @Override protected void onStop() { if (receiverRegistered) { unregisterReceiver(receiver); receiverRegistered = false; } super.onStop(); }
    @Override protected void onSaveInstanceState(Bundle state) {
        rememberPage();
        state.putInt("tab", tab); state.putString("share", shareText); state.putString("query", query);
        state.putInt("share_start", shareSelectionStart); state.putInt("share_end", shareSelectionEnd);
        for (int i = 0; i < 4; i++) state.putInt("scroll_" + i, pagePositions.get(i));
        super.onSaveInstanceState(state);
    }
    @Override protected void onDestroy() {
        destroyed = true; exportCancelled.set(true);
        if (exportDialog != null) { exportDialog.dismiss(); exportDialog = null; }
        handler.removeCallbacksAndMessages(null); mediaWork.shutdownNow(); super.onDestroy();
    }
}
