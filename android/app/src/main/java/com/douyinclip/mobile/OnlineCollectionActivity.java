package com.douyinclip.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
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

/** A native, user-owned online playlist. No website, login form or automatic account sync. */
public final class OnlineCollectionActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService writes = Executors.newSingleThreadExecutor();
    private OnlineCollectionStore store;
    private ThemeCatalog.Theme theme;
    private LinearLayout root, rows;
    private TextView count, status;
    private EditText input, search;
    private Button add;
    private List<OnlineCollectionStore.Entry> entries = new ArrayList<>();
    private boolean destroyed;
    private int readGeneration;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        theme = ThemeCatalog.get(getIntent().getIntExtra("theme", 0));
        store = new OnlineCollectionStore(this);
        build();
        if (state != null) { input.setText(state.getString("draft", "")); search.setText(state.getString("query", "")); }
    }

    private void build() {
        getWindow().setStatusBarColor(theme.bg); getWindow().setNavigationBarColor(theme.bg);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else getWindow().getDecorView().setSystemUiVisibility(theme.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setBackgroundColor(theme.bg);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        LinearLayout header = new LinearLayout(this); header.setGravity(Gravity.CENTER_VERTICAL); header.setPadding(dp(20), dp(10), dp(20), dp(10));
        Button back = button("返回", false); back.setTag("online_list_back"); back.setOnClickListener(v -> finish()); header.addView(back);
        TextView brand = text("在线片单", 22, theme.text, true); brand.setPadding(dp(16), 0, 0, 0); header.addView(brand, new LinearLayout.LayoutParams(0, -2, 1)); root.addView(header);
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true);
        LinearLayout page = new LinearLayout(this); page.setOrientation(LinearLayout.VERTICAL); page.setPadding(dp(22), dp(6), dp(22), dp(24));
        scroll.addView(page); root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView subtitle = text("你的链接，在这里直接看", 25, theme.text, true); subtitle.setPadding(0, dp(6), 0, dp(12)); page.addView(subtitle);
        LinearLayout notice = new LinearLayout(this); notice.setOrientation(LinearLayout.VERTICAL); notice.setPadding(dp(16), dp(14), dp(16), dp(14)); notice.setBackground(shape(theme.surface));
        notice.addView(text("手动添加 · 应用内播放", 15, theme.text, true));
        TextView boundary = text("这里保存你添加的作品链接，尚未自动同步抖音账号收藏。点播放时联网解析；需要登录或验证的作品可能无法播放。", 13, theme.muted, false); boundary.setPadding(0, dp(7), 0, dp(7)); notice.addView(boundary);
        notice.addView(text("只保存链接与标题，不保存视频文件。播放会使用网络流量。", 12, theme.muted, false)); page.addView(notice); gap(page, 18);
        input = field("粘贴一个抖音视频分享链接或分享文字"); input.setTag("online_share_input"); input.setMinLines(2); input.setMaxLines(4); input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE); input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(12000)}); page.addView(input, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout actions = new LinearLayout(this); actions.setPadding(0, dp(10), 0, dp(14));
        Button paste = button("粘贴", false); paste.setTag("online_paste"); paste.setOnClickListener(v -> paste()); actions.addView(paste);
        add = button("添加到片单", true); add.setTag("online_add"); add.setOnClickListener(v -> addShare()); LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(0, dp(50), 1); ap.setMarginStart(dp(10)); actions.addView(add, ap); page.addView(actions);
        status = text("添加链接不会下载视频。", 12, theme.muted, false); status.setTag("online_list_status"); page.addView(status); gap(page, 18);
        search = field("搜索片单标题、作者或作品编号"); search.setSingleLine(true); search.setTag("online_search"); page.addView(search, new LinearLayout.LayoutParams(-1, dp(48)));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int st, int c, int a) { }
            public void onTextChanged(CharSequence s, int st, int before, int c) { render(); }
            public void afterTextChanged(Editable s) { }
        });
        count = text("正在读取片单…", 12, theme.muted, false); count.setPadding(0, dp(16), 0, dp(12)); page.addView(count);
        rows = new LinearLayout(this); rows.setOrientation(LinearLayout.VERTICAL); rows.setTag("online_rows"); page.addView(rows);
        setContentView(root);
        root.post(() -> {
            if (Build.VERSION.SDK_INT >= 30 && !destroyed) {
                WindowInsetsController controller = getWindow().getInsetsController();
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                if (controller != null) controller.setSystemBarsAppearance(theme.dark ? 0 : mask, mask);
            }
            root.requestApplyInsets();
        });
    }

    private void paste() {
        ClipboardManager manager = (ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
        if (manager == null || !manager.hasPrimaryClip()) { message("剪贴板中没有可粘贴的内容。"); return; }
        ClipData clip = manager.getPrimaryClip();
        if (clip != null && clip.getItemCount() > 0) input.setText(clip.getItemAt(0).coerceToText(this));
    }
    private void addShare() {
        final String draft = input.getText().toString(); add.setEnabled(false);
        writes.execute(() -> {
            try {
                store.addShare(draft);
                ui.post(() -> { if (destroyed) return; input.setText(""); add.setEnabled(true); message("已保存链接。点击作品即可在应用内播放。"); reload(); });
            } catch (Exception error) { ui.post(() -> { if (!destroyed) { add.setEnabled(true); message(error.getMessage()); } }); }
        });
    }
    private void reload() {
        final int token = ++readGeneration;
        writes.execute(() -> {
            try { List<OnlineCollectionStore.Entry> loaded = store.all(); ui.post(() -> { if (!destroyed && token == readGeneration) { entries = loaded; render(); } }); }
            catch (Exception error) { ui.post(() -> { if (!destroyed && token == readGeneration) message(error.getMessage()); }); }
        });
    }
    private void render() {
        if (rows == null || count == null || destroyed) return;
        rows.removeAllViews(); String query = search.getText().toString().trim().toLowerCase(Locale.ROOT); int shown = 0;
        for (OnlineCollectionStore.Entry entry : entries) {
            if (!(entry.title + " " + entry.author + " " + entry.videoId).toLowerCase(Locale.ROOT).contains(query)) continue;
            shown++;
            LinearLayout card = new LinearLayout(this); card.setOrientation(LinearLayout.VERTICAL); card.setPadding(dp(16), dp(15), dp(16), dp(13)); card.setBackground(shape(theme.surface)); card.setTag("online_entry_" + entry.key);
            TextView title = text(entry.title, 17, theme.text, true); title.setMaxLines(3); card.addView(title);
            TextView author = text(entry.author.isEmpty() ? "首次播放时获取作品信息" : entry.author, 12, theme.muted, false); author.setPadding(0, dp(7), 0, dp(12)); card.addView(author);
            LinearLayout tools = new LinearLayout(this);
            Button play = button("在线播放", true); play.setTag("online_play_" + entry.key); play.setOnClickListener(v -> startActivity(OnlinePlayerActivity.intent(this, entry.key))); tools.addView(play, new LinearLayout.LayoutParams(0, dp(48), 1));
            Button more = button("更多", false); more.setContentDescription(entry.title + "，更多操作"); more.setOnClickListener(v -> menu(entry)); LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(dp(78), dp(48)); mp.setMarginStart(dp(10)); tools.addView(more, mp); card.addView(tools);
            rows.addView(card, new LinearLayout.LayoutParams(-1, -2)); gap(rows, 12);
        }
        count.setText(shown + " / " + entries.size() + " 条链接 · 点开时联网播放");
        if (shown == 0) {
            TextView empty = text(query.isEmpty() ? "还没有作品链接\n从抖音复制一个视频分享链接，粘贴到上方添加。" : "没有找到匹配的作品", 16, theme.muted, false);
            empty.setGravity(Gravity.CENTER); empty.setPadding(dp(10), dp(38), dp(10), dp(38)); rows.addView(empty);
        }
    }
    private void menu(OnlineCollectionStore.Entry entry) {
        new AlertDialog.Builder(this).setTitle(entry.title).setItems(new String[]{"分享作品链接", "从片单移除"}, (d, which) -> {
            if (which == 0) startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, entry.shareUrl), "分享作品链接"));
            else new AlertDialog.Builder(this).setTitle("移除链接？").setMessage("仅移除片单中的链接，不会删除本地视频。").setNegativeButton("取消", null).setPositiveButton("移除", (dialog, w) -> writes.execute(() -> {
                try { store.remove(entry.key); ui.post(() -> { if (!destroyed) reload(); }); }
                catch (Exception error) { ui.post(() -> { if (!destroyed) message(error.getMessage()); }); }
            })).show();
        }).show();
    }
    private void message(String value) { status.setText(value == null ? "操作未完成，请重试。" : value); }
    private TextView text(String value, int size, int color, boolean bold) { TextView v = new TextView(this); v.setText(value); v.setTextSize(size); v.setTextColor(color); if (bold) v.setTypeface(Typeface.create(theme.titleFamily, Typeface.BOLD)); return v; }
    private GradientDrawable shape(int color) { GradientDrawable d = new GradientDrawable(); d.setColor(color); d.setCornerRadius(dp(theme.radius)); d.setStroke(dp(1), theme.line); return d; }
    private EditText field(String hint) { EditText v = new EditText(this); v.setHint(hint); v.setTextSize(14); v.setTextColor(theme.text); v.setHintTextColor(theme.muted); v.setPadding(dp(14), dp(10), dp(14), dp(10)); v.setBackground(shape(theme.field)); return v; }
    private Button button(String value, boolean primary) { Button b = new Button(this); b.setText(value); b.setAllCaps(false); b.setTextSize(14); b.setTextColor(primary ? theme.accentText : theme.text); b.setBackground(shape(primary ? theme.accent : theme.surface)); b.setPadding(dp(14), dp(8), dp(14), dp(8)); b.setMinHeight(dp(48)); b.setMinimumHeight(dp(48)); return b; }
    private void gap(LinearLayout parent, int height) { parent.addView(new View(this), new LinearLayout.LayoutParams(1, dp(height))); }
    private int dp(float n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    @Override protected void onResume() { super.onResume(); reload(); }
    @Override protected void onSaveInstanceState(Bundle state) { state.putString("draft", input.getText().toString()); state.putString("query", search.getText().toString()); super.onSaveInstanceState(state); }
    @Override protected void onDestroy() { destroyed = true; readGeneration++; writes.shutdown(); ui.removeCallbacksAndMessages(null); super.onDestroy(); }
}
