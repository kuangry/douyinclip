package com.douyinclip.mobile;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.LinkedHashMap;
import java.util.Map;

/** A phone-sized theme gallery. Browsing never changes the saved theme. */
public final class ThemePickerActivity extends Activity {
    private final Map<Integer, FrameLayout> tiles = new LinkedHashMap<>();
    private ThemeCatalog.Theme current;
    private int selected;
    private LinearLayout root, grid, footer;
    private ScrollView scroll;
    private TextView selectedName, selectedDetail;
    private Button apply;
    private final int background = Color.rgb(244, 243, 239);
    private final int foreground = Color.rgb(34, 40, 37);
    private final int secondary = Color.rgb(99, 108, 100);
    private final int highlight = Color.rgb(48, 81, 62);

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        current = ThemeCatalog.get(getIntent().getIntExtra("current_theme", 0));
        selected = state == null ? current.index : ThemeCatalog.get(state.getInt("selected", current.index)).index;
        build();
        if (state != null) scroll.post(() -> scroll.scrollTo(0, state.getInt("scroll", 0)));
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private GradientDrawable rounded(int color, float radius, int stroke, int strokeColor) {
        GradientDrawable drawable = new GradientDrawable(); drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        if (stroke > 0) drawable.setStroke(dp(stroke), strokeColor);
        return drawable;
    }
    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this); view.setText(value); view.setTextSize(size); view.setTextColor(color);
        view.setFontFeatureSettings("kern");
        view.setTypeface(Typeface.create(bold ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return view;
    }
    private LinearLayout.LayoutParams linear(int width, int height) { return new LinearLayout.LayoutParams(width, height); }
    private Button action(String value, boolean primary) {
        Button button = new Button(this); button.setText(value); button.setAllCaps(false); button.setTextSize(14);
        button.setMinHeight(dp(48)); button.setMinimumHeight(dp(48)); button.setMinWidth(0); button.setMinimumWidth(0);
        button.setTextColor(primary ? Color.WHITE : foreground);
        button.setBackground(rounded(primary ? highlight : Color.WHITE, 14, primary ? 0 : 1, 0xFFDADFD7));
        button.setSingleLine(true); button.setEllipsize(android.text.TextUtils.TruncateAt.END);
        button.setStateListAnimator(null); button.setPadding(dp(14), dp(6), dp(14), dp(6));
        return button;
    }

    private void build() {
        getWindow().setStatusBarColor(background); getWindow().setNavigationBarColor(Color.WHITE);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setBackgroundColor(background);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            } else view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        LinearLayout header = new LinearLayout(this); header.setOrientation(LinearLayout.VERTICAL); header.setPadding(dp(20), dp(8), dp(20), dp(12));
        LinearLayout top = new LinearLayout(this); top.setGravity(Gravity.CENTER_VERTICAL);
        TextView brand = text("TENFOLD  /  MOBILE", 10, secondary, true); brand.setLetterSpacing(.12f);
        top.addView(brand, new LinearLayout.LayoutParams(0, dp(44), 1)); brand.setGravity(Gravity.CENTER_VERTICAL);
        TextView close = text("关闭", 14, secondary, false); close.setTag("theme_cancel_top"); close.setGravity(Gravity.CENTER);
        close.setContentDescription("取消主题选择"); close.setOnClickListener(view -> finish()); top.addView(close, linear(dp(48), dp(44)));
        header.addView(top);
        LinearLayout titleLine = new LinearLayout(this); titleLine.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("主题风格", 28, foreground, true); titleLine.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView count = text("10 种风格", 11, secondary, false); count.setBackground(rounded(0xFFE5E8DF, 20, 0, 0)); count.setPadding(dp(10), dp(6), dp(10), dp(6)); titleLine.addView(count);
        header.addView(titleLine);
        TextView sub = text("把 PC 上喜欢的气质，带到手机里。", 13, secondary, false); sub.setPadding(0, dp(7), 0, 0); header.addView(sub);
        root.addView(header);

        scroll = new ScrollView(this); scroll.setTag("theme_scroll"); scroll.setFillViewport(false); scroll.setClipToPadding(false);
        scroll.setPadding(dp(20), dp(4), dp(20), dp(12));
        grid = new LinearLayout(this); grid.setTag("theme_grid"); grid.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(grid, new ScrollView.LayoutParams(-1, -2)); root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        int width = getResources().getConfiguration().screenWidthDp;
        int fontScaledColumns = getResources().getConfiguration().fontScale >= 1.35f ? 1 : 2;
        int columns = width >= 840 ? 4 : width >= 600 ? 3 : width < 330 ? 1 : fontScaledColumns;
        int[] order = ThemeCatalog.displayOrder();
        LinearLayout row = null;
        for (int i = 0; i < order.length; i++) {
            if (i % columns == 0) { row = new LinearLayout(this); row.setBaselineAligned(false); grid.addView(row, linear(-1, -2)); }
            ThemeCatalog.Theme theme = ThemeCatalog.get(order[i]);
            FrameLayout tile = tile(theme);
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1); size.bottomMargin = dp(14);
            if (i % columns < columns - 1) size.setMarginEnd(dp(12));
            row.addView(tile, size); tiles.put(theme.index, tile);
        }
        int remainder = order.length % columns;
        if (remainder > 0 && row != null) for (int i = remainder; i < columns; i++) row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));

        footer = new LinearLayout(this); footer.setOrientation(LinearLayout.VERTICAL); footer.setPadding(dp(20), dp(12), dp(20), dp(16)); footer.setBackgroundColor(Color.WHITE); footer.setElevation(dp(8));
        selectedName = text("", 15, foreground, true); selectedName.setTag("theme_selected_name"); footer.addView(selectedName);
        selectedDetail = text("", 12, secondary, false); selectedDetail.setTag("theme_selected_description"); selectedDetail.setMaxLines(2); selectedDetail.setMinLines(2); selectedDetail.setPadding(0, dp(4), 0, dp(9)); footer.addView(selectedDetail);
        LinearLayout actions = new LinearLayout(this); actions.setGravity(Gravity.CENTER_VERTICAL);
        Button cancel = action("取消", false); cancel.setTag("theme_cancel"); cancel.setOnClickListener(view -> finish());
        LinearLayout.LayoutParams cancelSize = linear(dp(84), dp(48)); cancelSize.setMarginEnd(dp(12)); actions.addView(cancel, cancelSize);
        apply = action("应用主题", true); apply.setTag("theme_apply"); apply.setOnClickListener(view -> applySelection()); actions.addView(apply, new LinearLayout.LayoutParams(0, dp(48), 1));
        footer.addView(actions); root.addView(footer);
        setContentView(root); refreshSelection();
        root.post(() -> {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController bars = getWindow().getInsetsController();
                int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                if (bars != null) bars.setSystemBarsAppearance(light, light);
            }
            root.requestApplyInsets();
        });
        // In landscape, keep the gallery usable without a tall description footer.
        if (getResources().getConfiguration().screenHeightDp < 450) {
            sub.setVisibility(View.GONE); title.setTextSize(21); header.setPadding(dp(20), 0, dp(20), dp(4));
            top.setVisibility(View.GONE);
            selectedDetail.setVisibility(View.GONE); footer.setPadding(dp(20), dp(6), dp(20), dp(8));
            selectedName.setTextSize(12);
        }
    }

    private FrameLayout tile(ThemeCatalog.Theme theme) {
        FrameLayout tile = new FrameLayout(this); tile.setTag("theme_card_" + theme.id); tile.setPadding(dp(3), dp(3), dp(3), dp(3));
        tile.setClickable(true); tile.setFocusable(true); tile.setOnClickListener(view -> selectTheme(theme.index));
        LinearLayout content = new LinearLayout(this); content.setOrientation(LinearLayout.VERTICAL); content.setPadding(dp(5), dp(5), dp(5), dp(9));
        FrameLayout preview = new FrameLayout(this); preview.setBackground(rounded(theme.bg, 10, 0, 0)); preview.setClipToOutline(true);
        ThemeArtView art = new ThemeArtView(this, theme, true); art.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        preview.addView(art, new FrameLayout.LayoutParams(-1, -1));
        int previewHeight = getResources().getConfiguration().screenHeightDp < 450 ? 88 : 128;
        content.addView(preview, linear(-1, dp(previewHeight)));
        if (theme.index == current.index) {
            TextView badge = text("使用中", 10, theme.accentText, true); badge.setPadding(dp(7), dp(4), dp(7), dp(4)); badge.setBackground(rounded(theme.accent, 9, 0, 0));
            FrameLayout.LayoutParams badgeSize = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END); badgeSize.setMargins(dp(5), dp(5), dp(5), dp(5)); preview.addView(badge, badgeSize);
        }
        LinearLayout caption = new LinearLayout(this); caption.setPadding(dp(5), dp(10), dp(3), 0); caption.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(theme.name, 15, foreground, true); name.setMaxLines(1); name.setEllipsize(android.text.TextUtils.TruncateAt.END); caption.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        TextView checked = text("✓", 13, Color.WHITE, true); checked.setTag("theme_check_" + theme.id); checked.setGravity(Gravity.CENTER); checked.setBackground(rounded(highlight, 12, 0, 0)); caption.addView(checked, linear(dp(20), dp(20)));
        content.addView(caption);
        TextView tagline = text(theme.tagline, 10, secondary, false); tagline.setMaxLines(2); tagline.setMinLines(2); tagline.setPadding(dp(5), dp(5), dp(3), 0); content.addView(tagline);
        tile.addView(content, new FrameLayout.LayoutParams(-1, -2)); return tile;
    }

    public void selectTheme(int index) { selected = ThemeCatalog.get(index).index; refreshSelection(); }
    private void refreshSelection() {
        for (Map.Entry<Integer, FrameLayout> entry : tiles.entrySet()) {
            boolean chosen = entry.getKey() == selected;
            FrameLayout tile = entry.getValue(); ThemeCatalog.Theme theme = ThemeCatalog.get(entry.getKey());
            tile.setSelected(chosen); tile.setBackground(rounded(Color.WHITE, 17, chosen ? 2 : 1, chosen ? highlight : 0xFFDDE1D9));
            tile.setContentDescription(theme.name + "，" + theme.tagline + (theme.index == current.index ? "，当前使用" : "") + (chosen ? "，已选中" : ""));
            tile.findViewWithTag("theme_check_" + theme.id).setVisibility(chosen ? View.VISIBLE : View.INVISIBLE);
        }
        ThemeCatalog.Theme theme = ThemeCatalog.get(selected);
        selectedName.setText(theme.name + "  /  " + theme.english);
        selectedDetail.setText(theme.description);
        apply.setText(selected == current.index ? "继续使用 · " + theme.name : "应用 · " + theme.name);
        apply.setContentDescription("应用主题 " + theme.name);
    }
    public void applySelection() { setResult(RESULT_OK, new Intent().putExtra("theme_index", selected)); finish(); }
    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("selected", selected); state.putInt("scroll", scroll.getScrollY()); super.onSaveInstanceState(state);
    }
}
