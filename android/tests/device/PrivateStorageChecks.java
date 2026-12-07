package com.douyinclip.mobile.tests;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.BaseColumns;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import com.douyinclip.mobile.DouyinExtractor;
import com.douyinclip.mobile.LibraryStore;
import com.douyinclip.mobile.PrivateVideoProvider;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Offline storage regression suite; install only in the separate device-test APK.
 * ShareProbeActivity must run in the test package's own UID, not the target UID.
 * No library preferences are cleared, and only this run's fixtures are removed.
 */
public final class PrivateStorageChecks extends Instrumentation {
    private static final String AUTHORITY = "com.douyinclip.mobile.privatevideos";
    private static final String UUID_MP4 = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.mp4";
    private final String prefix = "PrivateStorageChecks-" + UUID.randomUUID();
    private final StringBuilder details = new StringBuilder();
    private final List<File> fixtures = new ArrayList<>();
    private final List<Uri> publicFixtures = new ArrayList<>();
    private Context target;
    private ContentResolver resolver;
    private LibraryStore store;
    private File videos;
    private Map<String, Long> originalFiles;
    private String originalLibrary;
    private PublicSnapshot originalMedia;
    private int checks;

    @Override public void onCreate(Bundle arguments) { super.onCreate(arguments); start(); }
    private void check(boolean valid, String description) {
        if (!valid) throw new AssertionError(description);
        checks++; details.append("PASS ").append(description).append('\n');
    }
    private byte[] digest(InputStream stream) throws Exception {
        if (stream == null) throw new IOException("Missing fixture stream");
        try (InputStream input = stream) {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536]; int count;
            while ((count = input.read(buffer)) != -1) hash.update(buffer, 0, count);
            return hash.digest();
        }
    }
    private byte[] digest(Uri uri) throws Exception { return digest(resolver.openInputStream(uri)); }
    private String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder();
        for (byte b : bytes) value.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return value.toString();
    }
    private File fixture(String name, long minimumBytes) throws Exception {
        File file = new File(target.getCacheDir(), prefix + "-" + name + ".mp4"); fixtures.add(file);
        try (OutputStream output = new FileOutputStream(file)) {
            do {
                long copied = 0;
                try (InputStream input = getContext().getAssets().open("sample.mp4")) {
                    byte[] data = new byte[65536]; int count;
                    while ((count = input.read(data)) != -1) { output.write(data, 0, count); copied += count; }
                }
                if (copied == 0) throw new IOException("sample.mp4 is empty");
            } while (file.length() < minimumBytes);
        }
        return file;
    }
    private DouyinExtractor.VideoInfo info(String suffix) {
        return new DouyinExtractor.VideoInfo("7715137957770968511", prefix + suffix, "本地存储回归", 19967,
                576, 1024, Arrays.asList("https://example.invalid/not-requested"));
    }
    private String librarySnapshot() {
        List<String> rows = new ArrayList<>();
        for (LibraryStore.Item item : store.all()) rows.add(item.uri + "\n" + item.title + "\n" + item.author
                + "\n" + item.durationMs + "\n" + item.size + "\n" + item.added + "\n" + item.favorite);
        Collections.sort(rows); return rows.toString();
    }
    private LibraryStore.Item find(String uri) {
        for (LibraryStore.Item item : new LibraryStore(target).all()) if (item.uri.equals(uri)) return item;
        return null;
    }
    private Map<String, Long> privateSnapshot() throws Exception {
        Map<String, Long> entries = new HashMap<>(); inventory(videos, "", entries); return entries;
    }
    private void inventory(File directory, String path, Map<String, Long> entries) throws Exception {
        if (!directory.exists()) return;
        File[] children = directory.listFiles();
        if (children == null) throw new IOException("Cannot list private videos: " + directory);
        for (File file : children) {
            String key = path + file.getName();
            if (file.isDirectory()) { entries.put(key + "/", -1L); inventory(file, key + "/", entries); }
            else entries.put(key, file.length());
        }
    }
    private Set<Long> ids(Uri collection) throws Exception {
        Bundle arguments = new Bundle();
        Uri queried = collection;
        if (Build.VERSION.SDK_INT >= 30) arguments.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        else queried = MediaStore.setIncludePending(collection);
        Set<Long> result = new HashSet<>();
        boolean files = collection.equals(MediaStore.Files.getContentUri("external"));
        String[] projection = files ? new String[]{BaseColumns._ID, "format"}
                : new String[]{BaseColumns._ID};
        try (Cursor cursor = resolver.query(queried, projection, arguments, null)) {
            if (cursor == null) throw new IOException("Cannot query MediaStore: " + collection);
            while (cursor.moveToNext()) {
                // First export may create directory association rows; these are not public video/file copies.
                if (!files || cursor.isNull(1) || cursor.getInt(1) != android.mtp.MtpConstants.FORMAT_ASSOCIATION)
                    result.add(cursor.getLong(0));
            }
        }
        return result;
    }
    private final class PublicSnapshot {
        final Set<Long> video, files, downloads;
        PublicSnapshot() throws Exception {
            video = ids(MediaStore.Video.Media.EXTERNAL_CONTENT_URI);
            files = ids(MediaStore.Files.getContentUri("external"));
            downloads = ids(MediaStore.Downloads.EXTERNAL_CONTENT_URI);
        }
        boolean same(PublicSnapshot other) {
            return video.equals(other.video) && files.equals(other.files) && downloads.equals(other.downloads);
        }
    }
    private File privateFile(LibraryStore.Item item) throws Exception {
        Uri uri = Uri.parse(item.uri); String name = uri.getLastPathSegment();
        check("content".equals(uri.getScheme()) && AUTHORITY.equals(uri.getAuthority()), "Saved item uses the private provider authority");
        check(name != null && name.matches(UUID_MP4) && ("/" + name).equals(uri.getEncodedPath())
                && uri.getQuery() == null && uri.getFragment() == null, "Saved URI has exactly one UUID.mp4 path segment");
        File file = new File(videos, name);
        check(file.getCanonicalFile().getParentFile().equals(videos.getCanonicalFile()) && file.isFile()
                && file.length() == item.size, "Saved bytes persist in internal files/videos, outside cache and public storage");
        return file;
    }
    private interface Task { void run() throws Exception; }
    private void cancelled(Task task, String description) throws Exception {
        try { task.run(); }
        catch (IOException expected) { check(true, description); return; }
        throw new AssertionError(description + ": unexpectedly succeeded");
    }
    private void denyMutation(Task task, String description) throws Exception {
        try { task.run(); }
        catch (SecurityException | IllegalArgumentException | UnsupportedOperationException expected) {
            check(true, description); return;
        }
        throw new AssertionError(description + ": unexpectedly accepted");
    }
    private void noChanges(String library, Map<String, Long> files, PublicSnapshot media, String description) throws Exception {
        check(library.equals(librarySnapshot()), description + " preserves every library field");
        check(files.equals(privateSnapshot()), description + " leaves no private partial file");
        check(media.same(new PublicSnapshot()), description + " leaves no public Video/Files/Downloads row, including pending rows");
    }
    private void denyOpen(Uri uri, String mode) throws Exception {
        try (ParcelFileDescriptor descriptor = resolver.openFileDescriptor(uri, mode)) {
            if (descriptor != null) throw new AssertionError("Provider accepted " + mode + " for " + uri);
        } catch (IOException | SecurityException | IllegalArgumentException | UnsupportedOperationException expected) {
            check(true, "Provider rejects " + mode + " for " + uri); return;
        }
        check(true, "Provider supplies no descriptor for " + mode + " at " + uri);
    }
    private void providerChecks(LibraryStore.Item saved, byte[] expected) throws Exception {
        ProviderInfo provider = target.getPackageManager().getProviderInfo(
                new ComponentName(target.getPackageName(), "com.douyinclip.mobile.PrivateVideoProvider"), 0);
        check(AUTHORITY.equals(provider.authority) && !provider.exported && provider.grantUriPermissions,
                "Private provider is nonexported and supports explicit temporary URI grants");
        Uri uri = Uri.parse(saved.uri);
        check("video/mp4".equals(resolver.getType(uri)), "Private provider reports video/mp4");
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            check(cursor != null && cursor.moveToFirst() && cursor.getColumnCount() == 2,
                    "Private provider exposes the requested DISPLAY_NAME and SIZE projection");
            String name = cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME));
            check(name != null && name.endsWith(".mp4") && cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE)) == saved.size
                    && !cursor.moveToNext(), "Private provider returns one named video with the exact byte size");
        }
        try (Cursor cursor = resolver.query(uri, null, null, null, null)) {
            check(cursor != null && cursor.moveToFirst()
                    && cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME) >= 0 && cursor.getColumnIndex(OpenableColumns.SIZE) >= 0,
                    "Default provider query includes openable metadata");
        }
        ContentValues mutation = new ContentValues(); mutation.put(OpenableColumns.DISPLAY_NAME, "renamed.mp4");
        denyMutation(() -> resolver.insert(uri, mutation), "Private provider rejects insert operations");
        denyMutation(() -> resolver.update(uri, mutation, null, null), "Private provider rejects metadata updates");
        denyMutation(() -> resolver.delete(uri, null, null), "Private provider rejects deletion operations");
        for (String mode : new String[]{"w", "wa", "wt", "rw", "rwt"}) denyOpen(uri, mode);
        String base = "content://" + AUTHORITY;
        File sentinel = new File(target.getFilesDir(), prefix + "-outside.txt"); fixtures.add(sentinel);
        try (OutputStream output = new FileOutputStream(sentinel)) { output.write(new byte[]{11, 22, 33, 44}); }
        String name = uri.getLastPathSegment();
        for (String path : new String[]{"/../" + sentinel.getName(), "/%2e%2e/" + sentinel.getName(),
                "/%2e%2e%2f" + sentinel.getName(), "/videos/" + name, "/" + name + "/extra",
                "/not-a-uuid.mp4", "/" + name.replace(".mp4", ".MP4"), "/" + name + ".bak",
                "/" + UUID.randomUUID() + ".mp4", "/" + name + "?other=1", "/" + name + "#other"}) {
            denyOpen(Uri.parse(base + path), "r");
        }
        // Android's ContentProvider transport normalizes duplicate slashes before openFile.
        // Exercise the provider directly as well, so its original-form validation is tested.
        PrivateVideoProvider direct = new PrivateVideoProvider();
        direct.attachInfo(target, provider);
        Uri duplicateSlash = Uri.parse(base + "//" + name);
        denyMutation(() -> {
            try (ParcelFileDescriptor ignored = direct.openFile(duplicateSlash, "r")) { }
        }, "Provider itself rejects an unnormalized duplicate-slash URI");
        check(Arrays.equals(expected, digest(duplicateSlash)),
                "Framework-normalized duplicate slash resolves only to the same permitted private video");
        check(Arrays.equals(expected, digest(uri)) && sentinel.isFile() && sentinel.length() == 4,
                "Rejected provider access neither changes the saved video nor reaches an outside file");
        Intent denied = probe(uri, false);
        check(denied.getIntExtra("uid", -1) > 0 && denied.getIntExtra("uid", -1) != Process.myUid(),
                "Share probe executes in a genuinely different application UID");
        check(!denied.getBooleanExtra("read_ok", false) && denied.getBooleanExtra("read_security_denied", false),
                "Another app cannot read a private URI without a grant: " + denied.getStringExtra("error"));
        Intent granted = probe(uri, true);
        check(granted.getIntExtra("uid", -1) != Process.myUid() && granted.getBooleanExtra("read_ok", false)
                && hex(expected).equals(granted.getStringExtra("sha256")), "Explicit read grant lets another app read exactly the shared bytes");
        check(!granted.getBooleanExtra("write_ok", false), "Read-only sharing never grants another app write access");
    }
    private Intent probe(Uri uri, boolean grant) throws Exception {
        String action = target.getPackageName() + ".storageprobe." + UUID.randomUUID();
        CountDownLatch ready = new CountDownLatch(1); AtomicReference<Intent> reply = new AtomicReference<>();
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) { reply.set(intent); ready.countDown(); }
        };
        if (Build.VERSION.SDK_INT >= 33) target.registerReceiver(receiver, new IntentFilter(action), Context.RECEIVER_EXPORTED);
        else target.registerReceiver(receiver, new IntentFilter(action));
        try {
            // ACTION_SEND with EXTRA_STREAM is automatically granted read access by Android.
            // For the denied case, pass only a string using a custom action, outside URI migration.
            Intent intent = new Intent(grant ? Intent.ACTION_SEND : target.getPackageName() + ".PROBE_NO_GRANT")
                    .setComponent(new ComponentName(getContext().getPackageName(),
                    "com.douyinclip.mobile.tests.ShareProbeActivity")).setType("video/mp4")
                    .putExtra("reply_action", action).putExtra("reply_package", target.getPackageName())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (grant) {
                intent.putExtra(Intent.EXTRA_STREAM, uri);
                intent.setClipData(ClipData.newRawUri("private video", uri));
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else intent.putExtra("probe_uri", uri.toString());
            target.startActivity(intent);
            if (!ready.await(15, TimeUnit.SECONDS)) throw new AssertionError("Timed out waiting for separate-UID ShareProbeActivity");
            return reply.get();
        } finally { target.unregisterReceiver(receiver); }
    }
    private boolean privateCopyStarted(Map<String, Long> before, long total) {
        try {
            for (Map.Entry<String, Long> entry : privateSnapshot().entrySet())
                if (!before.containsKey(entry.getKey()) && entry.getValue() > 0 && entry.getValue() < total) return true;
            return false;
        } catch (Exception error) { throw new RuntimeException(error); }
    }
    private boolean publicCopyStarted(Set<Long> before, long total) {
        try {
            for (long id : ids(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
                if (before.contains(id)) continue;
                Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                try (ParcelFileDescriptor file = resolver.openFileDescriptor(uri, "r")) {
                    if (file != null && file.getStatSize() > 0 && file.getStatSize() < total) return true;
                }
            }
            return false;
        } catch (Exception error) { throw new RuntimeException(error); }
    }
    private void exportChecks(LibraryStore.Item saved, byte[] expected, File largeSource) throws Exception {
        String library = librarySnapshot(); Map<String, Long> files = privateSnapshot(); PublicSnapshot before = new PublicSnapshot();
        Uri exported = store.exportToGallery(saved, () -> false); publicFixtures.add(exported);
        check("content".equals(exported.getScheme()) && "media".equals(exported.getAuthority())
                && exported.getPath().contains("/video/media/"), "Explicit export returns a public MediaStore.Video URI");
        try (Cursor cursor = resolver.query(exported, new String[]{MediaStore.Video.Media.RELATIVE_PATH,
                MediaStore.Video.Media.MIME_TYPE, MediaStore.Video.Media.IS_PENDING, OpenableColumns.SIZE}, null, null, null)) {
            check(cursor != null && cursor.moveToFirst(), "Exported public video is queryable");
            String path = cursor.getString(0);
            check((Environment.DIRECTORY_MOVIES + "/DouyinClip").equals(path == null ? null : path.replaceAll("/+$", ""))
                    && "video/mp4".equals(cursor.getString(1)) && cursor.getInt(2) == 0 && cursor.getLong(3) == saved.size,
                    "Export is finalized in public Movies/DouyinClip with exact size and MIME type");
        }
        check(Arrays.equals(expected, digest(exported)), "Export SHA-256 matches the original private video");
        PublicSnapshot after = new PublicSnapshot(); long id = ContentUris.parseId(exported);
        Set<Long> video = new HashSet<>(before.video); video.add(id);
        Set<Long> mediaFiles = new HashSet<>(before.files); mediaFiles.add(id);
        check(video.equals(after.video) && mediaFiles.equals(after.files) && before.downloads.equals(after.downloads),
                "Only explicit export adds one public video/file and adds nothing to Downloads");
        check(library.equals(librarySnapshot()) && files.equals(privateSnapshot()) && find(saved.uri) != null
                && Arrays.equals(expected, digest(Uri.parse(saved.uri))), "Export preserves the private item, bytes, favorite and all library records");

        LibraryStore.Item large = store.publish(largeSource, info("-large"), () -> false);
        check(after.same(new PublicSnapshot()), "Even a large private download adds no public media row");
        String stableLibrary = librarySnapshot(); Map<String, Long> stableFiles = privateSnapshot(); PublicSnapshot stableMedia = new PublicSnapshot();
        AtomicBoolean startChecked = new AtomicBoolean();
        cancelled(() -> store.exportToGallery(large, () -> { startChecked.set(true); return true; }), "Export can be cancelled before copying");
        check(startChecked.get(), "Export observes an already-cancelled supplier");
        noChanges(stableLibrary, stableFiles, stableMedia, "Cancellation before export");
        AtomicBoolean partial = new AtomicBoolean();
        cancelled(() -> store.exportToGallery(large, () -> {
            if (publicCopyStarted(stableMedia.video, large.size)) partial.set(true);
            return partial.get();
        }), "Export can be cancelled after bytes have reached MediaStore");
        check(partial.get(), "Mid-export cancellation is triggered by a real partially written public file");
        noChanges(stableLibrary, stableFiles, stableMedia, "Cancellation during export");
        LibraryStore.Item missing = new LibraryStore.Item("content://" + AUTHORITY + "/" + UUID.randomUUID() + ".mp4",
                prefix + "-missing", "本地存储回归", 1, 100, 1, false);
        cancelled(() -> store.exportToGallery(missing, () -> false), "Export of an unreadable private source fails cleanly");
        noChanges(stableLibrary, stableFiles, stableMedia, "Failed export");
    }
    private void legacyImportChecks(File source, byte[] expected) throws Exception {
        ContentValues values = new ContentValues(); values.put(OpenableColumns.DISPLAY_NAME, prefix + "-legacy.mp4");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DouyinClip");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri legacy = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (legacy == null) throw new IOException("Cannot create legacy content fixture"); publicFixtures.add(legacy);
        try (InputStream input = new FileInputStream(source); OutputStream output = resolver.openOutputStream(legacy, "w")) {
            if (output == null) throw new IOException("Cannot write legacy content fixture");
            byte[] data = new byte[65536]; int count; while ((count = input.read(data)) != -1) output.write(data, 0, count);
        }
        ContentValues complete = new ContentValues(); complete.put(MediaStore.MediaColumns.IS_PENDING, 0);
        if (resolver.update(legacy, complete, null, null) != 1) throw new IOException("Cannot publish legacy fixture");
        String library = librarySnapshot(); Map<String, Long> files = privateSnapshot(); int count = store.all().size();
        LibraryStore.Item imported = store.importVideo(legacy);
        check(legacy.toString().equals(imported.uri) && imported.size == source.length() && imported.durationMs > 0
                && "本地导入".equals(imported.author), "Legacy public content URI is imported by reference with real metadata");
        store.favorite(imported.uri, true); store.importVideo(legacy);
        check(store.all().size() == count + 1 && find(imported.uri).favorite, "Reimporting a legacy URI avoids duplicate records and preserves its favorite");
        check(files.equals(privateSnapshot()) && Arrays.equals(expected, digest(legacy)), "Importing legacy content neither copies nor changes the source");
        store.removeFromLibrary(imported.uri);
        check(library.equals(librarySnapshot()) && Arrays.equals(expected, digest(legacy)), "Removing an imported legacy item leaves the public source intact");
    }
    private void runChecks() throws Exception {
        File source = fixture("source", 1); byte[] expected = digest(new FileInputStream(source));
        DouyinExtractor.VideoInfo metadata = info("-video");
        int initialCount = store.all().size(); PublicSnapshot before = new PublicSnapshot();
        LibraryStore.Item first = store.publish(source, metadata, () -> false); File firstFile = privateFile(first);
        check(Arrays.equals(expected, digest(Uri.parse(first.uri))) && Arrays.equals(expected, digest(new FileInputStream(firstFile))),
                "Private provider bytes and internal persistent file SHA-256 match the downloaded MP4");
        LibraryStore.Item reopened = find(first.uri);
        check(reopened != null && store.all().size() == initialCount + 1 && metadata.title.equals(reopened.title)
                && metadata.author.equals(reopened.author) && reopened.durationMs == metadata.durationMs
                && reopened.size == source.length() && reopened.added > 0 && !reopened.favorite,
                "Private download records title, author, duration, size and timestamp exactly once across reopen");
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(target, Uri.parse(first.uri));
            check(Long.parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)) > 0
                    && Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)) > 0
                    && Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)) > 0,
                    "Native decoder reads real duration and dimensions through the private content URI");
        } finally { retriever.release(); }
        Bitmap thumbnail = store.thumbnail(first, 144, 256);
        check(thumbnail != null && thumbnail.getWidth() > 0 && thumbnail.getHeight() > 0, "Private download supplies a real decoded thumbnail");
        if (thumbnail != null) thumbnail.recycle();
        check(source.delete() && firstFile.isFile() && Arrays.equals(expected, digest(Uri.parse(first.uri))),
                "Deleting the staging cache fixture cannot remove the persistent private video");
        check(before.same(new PublicSnapshot()), "Private download creates no MediaStore Video, Files or Downloads row");
        store.favorite(first.uri, true);
        providerChecks(first, expected);

        File duplicate = fixture("duplicate", 1);
        try (OutputStream output = new FileOutputStream(duplicate, true)) { output.write(0x5a); }
        byte[] duplicateHash = digest(new FileInputStream(duplicate));
        LibraryStore.Item second = store.publish(duplicate, metadata, () -> false); File secondFile = privateFile(second);
        check(!first.uri.equals(second.uri) && !firstFile.equals(secondFile) && store.all().size() == initialCount + 2,
                "Repeated download of the same video gets a distinct UUID file and its own record");
        check(!Arrays.equals(expected, duplicateHash) && Arrays.equals(expected, digest(Uri.parse(first.uri)))
                && Arrays.equals(duplicateHash, digest(Uri.parse(second.uri))) && find(first.uri).favorite
                && find(first.uri).added == first.added, "Repeated download never overwrites prior bytes, timestamp or favorite");
        check(before.same(new PublicSnapshot()), "Repeated private download still creates no public media row");
        File large = fixture("large", 4L * 1024 * 1024);
        String stableLibrary = librarySnapshot(); Map<String, Long> stableFiles = privateSnapshot(); PublicSnapshot stableMedia = new PublicSnapshot();
        AtomicBoolean startChecked = new AtomicBoolean();
        cancelled(() -> store.publish(large, info("-cancel-start"), () -> { startChecked.set(true); return true; }), "Private save can be cancelled before copying");
        check(startChecked.get(), "Private save observes an already-cancelled supplier");
        noChanges(stableLibrary, stableFiles, stableMedia, "Cancellation before private save");
        AtomicBoolean partial = new AtomicBoolean();
        cancelled(() -> store.publish(large, info("-cancel-mid"), () -> {
            if (privateCopyStarted(stableFiles, large.length())) partial.set(true);
            return partial.get();
        }), "Private save can be cancelled after persistent bytes have been written");
        check(partial.get(), "Mid-save cancellation is triggered by a real partially written private file");
        noChanges(stableLibrary, stableFiles, stableMedia, "Cancellation during private save");
        File missing = new File(target.getCacheDir(), prefix + "-does-not-exist.mp4");
        cancelled(() -> store.publish(missing, info("-missing-source"), () -> false), "Private save of a missing source fails cleanly");
        noChanges(stableLibrary, stableFiles, stableMedia, "Failed private save");
        exportChecks(find(first.uri), expected, large);
        File legacySource = fixture("legacy", 1); legacyImportChecks(legacySource, expected);
        check(find(first.uri) != null && find(first.uri).favorite && firstFile.isFile(), "Exports and legacy imports keep the original private favorite available");
    }
    private void cleanup() throws Exception {
        if (store == null || originalFiles == null) return;
        for (LibraryStore.Item item : store.all()) if (item.title.startsWith(prefix)) store.removeFromLibrary(item.uri);
        // Include pending rows, so even a deliberately failed cleanup assertion leaves no fixture behind.
        for (long id : ids(MediaStore.Files.getContentUri("external"))) {
            Uri uri = ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), id);
            try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst() && cursor.getString(0) != null && cursor.getString(0).startsWith(prefix)) {
                    publicFixtures.add(uri);
                }
            }
        }
        for (Uri uri : publicFixtures) resolver.delete(uri, null, null);
        List<String> paths = new ArrayList<>(privateSnapshot().keySet()); Collections.sort(paths, Collections.reverseOrder());
        for (String path : paths) if (!originalFiles.containsKey(path)) {
            File file = new File(videos, path);
            if (file.exists() && !file.delete()) throw new IOException("Cannot clean private test fixture: " + path);
        }
        for (File file : fixtures) if (file.exists() && !file.delete()) throw new IOException("Cannot clean test fixture: " + file.getName());
        check(originalLibrary.equals(librarySnapshot()) && originalFiles.equals(privateSnapshot()), "Storage checks restore all pre-existing library records and private files");
        check(originalMedia != null && originalMedia.same(new PublicSnapshot()), "Storage checks remove their public fixtures and restore the original MediaStore rows");
    }
    @Override public void onStart() {
        Bundle answer = new Bundle(); Throwable failure = null;
        try {
            target = getTargetContext(); resolver = target.getContentResolver(); store = new LibraryStore(target);
            videos = new File(target.getFilesDir(), "videos"); originalFiles = privateSnapshot(); originalLibrary = librarySnapshot();
            originalMedia = new PublicSnapshot();
            runChecks();
        } catch (Throwable error) { failure = error; }
        try { cleanup(); } catch (Throwable cleanup) { if (failure == null) failure = cleanup; else failure.addSuppressed(cleanup); }
        answer.putInt("checks", checks); answer.putString("details", details.toString());
        if (failure == null) { answer.putString("result", "PASS"); finish(Activity.RESULT_OK, answer); }
        else {
            answer.putString("result", "FAIL"); answer.putString("error", failure.toString());
            java.io.StringWriter stack = new java.io.StringWriter(); failure.printStackTrace(new java.io.PrintWriter(stack));
            answer.putString("stack", stack.toString()); finish(Activity.RESULT_CANCELED, answer);
        }
    }
}
