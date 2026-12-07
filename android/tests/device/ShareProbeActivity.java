package com.douyinclip.mobile.tests;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import java.io.InputStream;
import java.security.MessageDigest;

/** Separate-UID recipient used only by the explicitly installed local test APK. */
public final class ShareProbeActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        final Intent incoming = getIntent();
        final Uri uri = incoming.hasExtra("probe_uri") ? Uri.parse(incoming.getStringExtra("probe_uri"))
                : incoming.getParcelableExtra(Intent.EXTRA_STREAM);
        final String action = incoming.getStringExtra("reply_action");
        final String target = incoming.getStringExtra("reply_package");
        if (uri == null || action == null || target == null) { finish(); return; }
        new Thread(() -> {
            Intent answer = new Intent(action).setPackage(target);
            answer.putExtra("uid", android.os.Process.myUid());
            boolean readable = false, denied = false, writable = false;
            String hash = "", error = "";
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                if (input == null) throw new java.io.IOException("Missing input stream");
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                byte[] buffer = new byte[65536]; int count;
                while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
                StringBuilder value = new StringBuilder();
                for (byte part : digest.digest()) value.append(String.format(java.util.Locale.ROOT, "%02x", part & 255));
                hash = value.toString(); readable = true;
            } catch (SecurityException exception) {
                denied = true; error = exception.toString();
            } catch (Exception exception) { error = exception.toString(); }
            try (ParcelFileDescriptor descriptor = getContentResolver().openFileDescriptor(uri, "rw")) {
                writable = descriptor != null;
            } catch (Exception expected) { /* The shared provider must never allow writes. */ }
            answer.putExtra("read_ok", readable);
            answer.putExtra("read_security_denied", denied);
            answer.putExtra("write_ok", writable);
            answer.putExtra("sha256", hash);
            answer.putExtra("error", error);
            sendBroadcast(answer);
            runOnUiThread(this::finish);
        }, "share-probe").start();
    }
}
