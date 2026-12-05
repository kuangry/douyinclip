package com.douyinclip.mobile.tests;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;
import com.douyinclip.mobile.LibraryStore;
import com.douyinclip.mobile.MainActivity;
import com.douyinclip.mobile.ThemeArtView;
import com.douyinclip.mobile.ThemeCatalog;
import com.douyinclip.mobile.ThemePickerActivity;
import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/** Theme interaction checks run in a separately signed test package. */
public final class ThemeChecks extends Instrumentation {
    private MainActivity main;
    private ThemePickerActivity picker;
    private int checks, initialTheme;
    private final StringBuilder details = new StringBuilder();
    @Override public void onCreate(Bundle arguments) { super.onCreate(arguments); start(); }
    private void ui(Runnable task) { runOnMainSync(task); waitForIdleSync(); }
    private void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
        checks++; details.append("PASS ").append(message).append('\n');
    }
    private Object field(Object object, String name) {
        try { Field field = object.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(object); }
        catch (Exception exception) { throw new RuntimeException(exception); }
    }
    private int active() { return (Integer)field(main, "themeIndex"); }
    private void waitFor(java.util.function.BooleanSupplier predicate, String message) {
        long until = SystemClock.elapsedRealtime() + 8000;
        while (SystemClock.elapsedRealtime() < until) {
            AtomicReference<Boolean> result = new AtomicReference<>(false);
            ui(() -> result.set(predicate.getAsBoolean()));
            if (result.get()) { check(true, message); return; }
            SystemClock.sleep(40);
        }
        throw new AssertionError("Timed out: " + message);
    }
    private void click(Activity activity, String tag) {
        ui(() -> {
            View view = activity.getWindow().getDecorView().findViewWithTag(tag);
            if (view == null) throw new AssertionError("Missing " + tag);
            view.performClick();
        });
    }
    private void openPicker() {
        ActivityMonitor monitor = addMonitor(ThemePickerActivity.class.getName(), null, false);
        click(main, "action_theme");
        Activity activity = waitForMonitorWithTimeout(monitor, 8000); removeMonitor(monitor);
        check(activity instanceof ThemePickerActivity, "Phone theme button opens the card gallery");
        picker = (ThemePickerActivity)activity;
        waitFor(() -> picker.getWindow().getDecorView().findViewWithTag("theme_apply") != null, "Theme apply action is available");
    }
    private void select(int index) { ui(() -> picker.selectTheme(index)); }
    private static double contrast(int first, int second) {
        double a = Color.luminance(first), b = Color.luminance(second);
        return (Math.max(a, b) + .05) / (Math.min(a, b) + .05);
    }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            main = (MainActivity)startActivitySync(new Intent(getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            initialTheme = active();
            int libraryCount = new LibraryStore(getTargetContext()).all().size();
            check(ThemeCatalog.size() == 10, "Ten PC-related mobile themes are available");
            Set<String> ids = new HashSet<>(); Set<Integer> previews = new HashSet<>();
            for (int i = 0; i < ThemeCatalog.size(); i++) {
                ThemeCatalog.Theme theme = ThemeCatalog.get(i); ids.add(theme.id);
                check(contrast(theme.text, theme.bg) >= 4.5 && contrast(theme.text, theme.surface) >= 4.5, theme.id + " body text is readable");
                check(contrast(theme.accentText, theme.accent) >= 4.5, theme.id + " button text is readable");
                AtomicReference<Integer> drawing = new AtomicReference<>();
                ui(() -> {
                    ThemeArtView art = new ThemeArtView(main, theme, true);
                    art.layout(0, 0, 420, 360);
                    Bitmap image = Bitmap.createBitmap(420, 360, Bitmap.Config.ARGB_8888); art.draw(new Canvas(image));
                    int hash = 1;
                    for (int y = 3; y < image.getHeight(); y += 7) for (int x = 3; x < image.getWidth(); x += 7) hash = hash * 31 + image.getPixel(x, y);
                    drawing.set(hash); image.recycle();
                });
                previews.add(drawing.get());
            }
            check(ids.size() == 10 && previews.size() == 10, "All ten themes render distinct offline previews");
            click(main, "nav_0");
            ui(() -> ((EditText)main.getWindow().getDecorView().findViewWithTag("input_search")).setText("保留搜索"));
            click(main, "nav_2");
            final String draft = "https://www.douyin.com/video/7715137957770968511 主题切换草稿";
            ui(() -> ((EditText)main.getWindow().getDecorView().findViewWithTag("input_share")).setText(draft));
            openPicker();
            int target = (initialTheme + 1) % 10;
            click(picker, "theme_card_" + ThemeCatalog.get(target).id);
            check(active() == initialTheme, "Selecting a preview does not change the active theme");
            ui(() -> check(picker.getWindow().getDecorView().findViewWithTag("theme_card_" + ThemeCatalog.get(target).id).isSelected(), "Selected card has a real selected state"));
            click(picker, "theme_cancel");
            waitFor(() -> picker.isDestroyed(), "Cancel closes the gallery");
            check(active() == initialTheme, "Cancel preserves the original theme");
            ui(() -> check(((EditText)main.getWindow().getDecorView().findViewWithTag("input_share")).getText().toString().equals(draft), "Cancel preserves the download draft"));
            openPicker(); select(target);
            ActivityMonitor monitor = addMonitor(ThemePickerActivity.class.getName(), null, false);
            ui(() -> picker.recreate());
            Activity recreated = waitForMonitorWithTimeout(monitor, 8000); removeMonitor(monitor);
            check(recreated instanceof ThemePickerActivity, "Theme gallery supports Android recreation");
            picker = (ThemePickerActivity)recreated;
            waitFor(() -> picker.getWindow().getDecorView().findViewWithTag("theme_card_" + ThemeCatalog.get(target).id).isSelected(), "Pending choice survives gallery recreation");
            click(picker, "theme_apply");
            waitFor(() -> active() == target && main.hasWindowFocus(), "Applying a choice updates the originating page");
            check(main.getPreferences(0).getInt("theme", -1) == target, "Applied theme is persisted");
            ui(() -> check(((EditText)main.getWindow().getDecorView().findViewWithTag("input_share")).getText().toString().equals(draft), "Applying a theme preserves the download draft"));
            for (int i = 0; i < 10; i++) {
                final int chosen = i;
                openPicker(); select(chosen); click(picker, "theme_apply");
                waitFor(() -> active() == chosen && main.hasWindowFocus(), "Theme " + ThemeCatalog.get(chosen).id + " applies on Android");
            }
            click(main, "nav_0");
            ui(() -> check(((EditText)main.getWindow().getDecorView().findViewWithTag("input_search")).getText().toString().equals("保留搜索"), "All theme changes preserve the library search"));
            check(new LibraryStore(getTargetContext()).all().size() == libraryCount, "Theme browsing never modifies library records");
            openPicker(); select(initialTheme); click(picker, "theme_apply");
            waitFor(() -> active() == initialTheme && main.hasWindowFocus(), "Original theme restored after the checks");
            ui(() -> ((EditText)main.getWindow().getDecorView().findViewWithTag("input_search")).setText(""));
            result.putString("result", "PASS"); result.putInt("checks", checks); result.putString("details", details.toString());
            finish(Activity.RESULT_OK, result);
        } catch (Throwable error) {
            result.putString("result", "FAIL"); result.putString("details", details.toString()); result.putString("error", error.toString());
            java.io.StringWriter stack = new java.io.StringWriter(); error.printStackTrace(new java.io.PrintWriter(stack)); result.putString("stack", stack.toString());
            finish(Activity.RESULT_CANCELED, result);
        }
    }
}
