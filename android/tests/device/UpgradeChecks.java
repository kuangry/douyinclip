package com.douyinclip.mobile.tests;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import com.douyinclip.mobile.DouyinExtractor;
import com.douyinclip.mobile.LibraryStore;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;

/** Seeds 0.3.2 public content, then verifies it after an in-place APK upgrade. */
public final class UpgradeChecks extends Instrumentation {
    private boolean seed;
    private int checks;
    private final StringBuilder details = new StringBuilder();
    @Override public void onCreate(Bundle args) { super.onCreate(args); seed = args != null && "seed".equals(args.getString("phase")); start(); }
    private void check(boolean valid, String label) { if (!valid) throw new AssertionError(label); checks++; details.append("PASS ").append(label).append('\n'); }
    private String hash(InputStream stream) throws Exception {
        try (InputStream input = stream) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256"); byte[] data = new byte[65536]; int n;
            while ((n = input.read(data)) != -1) digest.update(data, 0, n);
            StringBuilder value = new StringBuilder(); for (byte b : digest.digest()) value.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
            return value.toString();
        }
    }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            Context target = getTargetContext(); LibraryStore library = new LibraryStore(target);
            SharedPreferences baseline = target.getSharedPreferences("upgrade-check-baseline", 0);
            SharedPreferences preferences = target.getSharedPreferences("MainActivity", 0);
            int version = target.getPackageManager().getPackageInfo(target.getPackageName(), 0).versionCode;
            if (seed) {
                check(version == 5, "Upgrade fixture is created by installed 0.3.2");
                File source = new File(target.getCacheDir(), "upgrade-source.mp4");
                try (InputStream input = getContext().getAssets().open("sample.mp4"); FileOutputStream output = new FileOutputStream(source)) {
                    byte[] data = new byte[65536]; int n; while ((n = input.read(data)) != -1) output.write(data, 0, n);
                }
                LibraryStore.Item item;
                try { item = library.publish(source, new DouyinExtractor.VideoInfo("upgrade-fixture", "旧版覆盖安装保留测试", "本地回归", 19967, 576, 1024, Arrays.asList("https://example.invalid/unused")), () -> false); }
                finally { source.delete(); }
                check("media".equals(Uri.parse(item.uri).getAuthority()), "Old version saves fixture in public MediaStore");
                library.favorite(item.uri, true); preferences.edit().putInt("theme", 3).commit();
                check(baseline.edit().putString("uri", item.uri).putString("sha256", hash(target.getContentResolver().openInputStream(Uri.parse(item.uri))))
                        .putString("items", target.getSharedPreferences("douyinclip-library", 0).getString("items", "[]")).putLong("added", item.added).commit(), "Public URI, library metadata and theme baseline recorded");
            } else {
                check(version == 6, "Same-package update installs version 0.4.0");
                String uri = baseline.getString("uri", ""); check(!uri.isEmpty(), "Private preferences survive the APK update");
                check(baseline.getString("items", "").equals(target.getSharedPreferences("douyinclip-library", 0).getString("items", "[]")), "All pre-update library metadata survives unchanged");
                LibraryStore.Item found = null; for (LibraryStore.Item item : library.all()) if (uri.equals(item.uri)) found = item;
                check(found != null && found.favorite && found.added == baseline.getLong("added", -1), "Old public video keeps its favorite and timestamp");
                check(baseline.getString("sha256", "").equals(hash(target.getContentResolver().openInputStream(Uri.parse(uri)))), "Existing public video bytes remain readable and unchanged");
                check(preferences.getInt("theme", -1) == 3, "Selected theme survives the APK update");
            }
            result.putString("result", "PASS"); result.putInt("checks", checks); result.putString("details", details.toString()); finish(Activity.RESULT_OK, result);
        } catch (Throwable error) {
            result.putString("result", "FAIL"); result.putString("error", error.toString()); result.putString("details", details.toString()); finish(Activity.RESULT_CANCELED, result);
        }
    }
}
