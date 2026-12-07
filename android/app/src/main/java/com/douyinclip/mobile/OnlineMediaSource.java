package com.douyinclip.mobile;

import android.media.MediaDataSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLProtocolException;

/** A single player's seekable, memory-only MP4 source (API 24+; MediaDataSource: API 23+).
 * Construction performs a bounded request and must run on a background thread.
 */
public final class OnlineMediaSource extends MediaDataSource {
    private static final int WINDOW_BYTES = 64 * 1024;
    private static final int CACHE_PAGES = 8;
    private static final class Page {
        final byte[] bytes = new byte[WINDOW_BYTES];
        long start = -1;
        int size;
        long used;
    }
    private static final long MAX_MEDIA_BYTES = 2L * 1024 * 1024 * 1024;
    private static final int TIMEOUT_MS = 15000;
    private static final int MAX_REDIRECTS = 8;
    private static final Pattern CONTENT_RANGE = Pattern.compile(
            "bytes ([0-9]+)-([0-9]+)/([0-9]+)", Pattern.CASE_INSENSITIVE);

    private final Object readLock = new Object();
    private final Object stateLock = new Object();
    private final DouyinExtractor guard = new DouyinExtractor(null);
    private final String url;
    private final BooleanSupplier cancelled;
    private long totalSize = -1;
    // Payloads and LRU metadata are accessed only while holding readLock.
    private final Page[] pages = new Page[CACHE_PAGES];
    private long cacheClock;
    private volatile boolean closed;
    // These fields are protected by stateLock, never held across network I/O.
    private HttpURLConnection activeConnection;

    public OnlineMediaSource(String url) throws IOException {
        this(url, () -> false);
    }

    /** The cancellation supplier must be thread-safe and non-blocking (API 24+).
     * During construction it is checked between network operations; a blocked
     * connect/read still has the configured 15-second timeout.
     */
    public OnlineMediaSource(String url, BooleanSupplier cancelled) throws IOException {
        this(url, cancelled, true);
    }

    /** Allocate without I/O so the owner can publish its cancellation handle first. */
    public static OnlineMediaSource unopened(String url, BooleanSupplier cancelled) throws IOException {
        return new OnlineMediaSource(url, cancelled, false);
    }

    private OnlineMediaSource(String url, BooleanSupplier cancelled, boolean eager) throws IOException {
        if (cancelled == null) throw new NullPointerException("cancelled");
        this.cancelled = cancelled;
        this.url = validateUrl(url);
        for (int i = 0; i < pages.length; i++) pages[i] = new Page();
        if (eager) open();
    }

    public void open() throws IOException {
        synchronized (readLock) {
            checkOpen();
            if (totalSize >= 0) return;
            try { totalSize = loadWindow(pages[0], 0, -1); }
            catch (IOException | RuntimeException e) { close(); throw e; }
        }
    }

    @Override public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
        synchronized (readLock) {
            checkOpen();
            if (position < 0) throw new IOException("视频读取位置无效。");
            if (buffer == null) throw new NullPointerException("buffer");
            if (offset < 0 || size < 0 || offset > buffer.length || size > buffer.length - offset)
                throw new IndexOutOfBoundsException("视频读取缓冲区范围无效。");
            if (size == 0) return 0;
            open();
            if (position >= totalSize) return -1;
            long start = position - position % WINDOW_BYTES;
            Page page = null;
            for (Page resident : pages) {
                if (resident.start == start) { page = resident; break; }
            }
            if (page == null) {
                page = pages[0];
                for (Page resident : pages) {
                    if (resident.start < 0) { page = resident; break; }
                    if (resident.used < page.used) page = resident;
                }
                loadWindow(page, start, totalSize);
            }
            page.used = ++cacheClock;
            int index = (int) (position - page.start);
            int count = Math.min(size, page.size - index);
            synchronized (stateLock) {
                checkOpen();
                System.arraycopy(page.bytes, index, buffer, offset, count);
                return count;
            }
        }
    }

    @Override public long getSize() throws IOException {
        synchronized (readLock) {
            open();
            checkOpen();
            return totalSize;
        }
    }

    public void cancel() { close(); }

    @Override public void close() {
        HttpURLConnection connection;
        synchronized (stateLock) {
            if (closed) return;
            closed = true;
            connection = activeConnection;
            activeConnection = null;
        }
        guard.cancel();
        // Cancel transport without concurrently closing OkHttp's stream while it reads.
        // The loadWindow owner closes its local stream in finally after the read exits.
        if (connection != null) connection.disconnect();
    }

    private void checkOpen() throws IOException {
        if (closed) throw new IOException("在线视频数据源已关闭。");
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
            throw new IOException("已取消在线视频读取。");
    }

    private static String validateUrl(String value) throws IOException {
        String valid = DouyinExtractor.validateMediaUrl(value);
        if (valid == null) throw new IOException("视频地址无效或跳转到了不支持的地址。");
        return valid;
    }

    /** Refill one LRU slot; other validated pages survive a failed request. */
    private long loadWindow(Page page, long position, long knownSize) throws IOException {
        checkOpen();
        page.start = -1;
        page.size = 0;
        for (int attempt = 0; ; attempt++) {
            try {
                return loadWindowAttempt(page, position, knownSize);
            } catch (SSLProtocolException e) {
                checkOpen();
                if (attempt != 0) throw e;
            }
        }
    }

    private long loadWindowAttempt(Page page, long position, long knownSize) throws IOException {
        long requestedEnd = position + WINDOW_BYTES - 1;
        if (knownSize >= 0) requestedEnd = Math.min(requestedEnd, knownSize - 1);
        String current = url;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            checkOpen();
            current = validateUrl(current);
            guard.requirePublic(current);
            checkOpen();
            HttpURLConnection connection = (HttpURLConnection) new URL(current).openConnection();
            InputStream stream = null;
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(TIMEOUT_MS);
                connection.setReadTimeout(TIMEOUT_MS);
                connection.setUseCaches(false);
                for (Map.Entry<String, String> header : DouyinExtractor.mediaRequestHeaders().entrySet())
                    connection.setRequestProperty(header.getKey(), header.getValue());
                connection.setRequestProperty("Accept-Encoding", "identity");
                connection.setRequestProperty("Connection", "close");
                connection.setRequestProperty("Range", "bytes=" + position + "-" + requestedEnd);
                synchronized (stateLock) {
                    checkOpen();
                    activeConnection = connection;
                }
                checkOpen();
                int code = connection.getResponseCode();
                checkOpen();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty() || hop == MAX_REDIRECTS)
                        throw new IOException("视频地址跳转次数过多或跳转地址无效，请重新解析。");
                    // URL resolution preserves signed query strings; never percent-decode them.
                    current = new URL(new URL(current), location).toExternalForm();
                    continue;
                }
                if (code == HttpURLConnection.HTTP_OK)
                    throw new IOException("视频服务器不支持 Range 分段读取，无法在线播放，请选择下载后播放。");
                if (code != HttpURLConnection.HTTP_PARTIAL)
                    throw new IOException("视频服务器未返回可定位的视频分段（HTTP " + code + "）。");
                validateContentHeaders(connection);
                String range = connection.getHeaderField("Content-Range");
                Matcher match = CONTENT_RANGE.matcher(range == null ? "" : range.trim());
                if (!match.matches()) throw new IOException("视频分段缺少有效的 Content-Range 和总长度。");
                long start, end, total;
                try {
                    start = Long.parseLong(match.group(1));
                    end = Long.parseLong(match.group(2));
                    total = Long.parseLong(match.group(3));
                } catch (NumberFormatException e) {
                    throw new IOException("视频分段长度无效。", e);
                }
                if (total > MAX_MEDIA_BYTES) throw new IOException("视频超过 2GiB，当前版本暂不支持。");
                if (total <= 0 || start != position || end < start
                        || end != Math.min(requestedEnd, total - 1)
                        || (knownSize >= 0 && total != knownSize))
                    throw new IOException("视频分段范围或总长度不一致，请重新解析。");
                int count = (int) (end - start + 1);
                String contentLength = connection.getHeaderField("Content-Length");
                if (contentLength != null) {
                    try {
                        if (Long.parseLong(contentLength.trim()) != count)
                            throw new IOException("视频分段 Content-Length 与范围不一致。");
                    } catch (NumberFormatException e) {
                        throw new IOException("视频分段 Content-Length 无效。", e);
                    }
                }
                stream = connection.getInputStream();
                checkOpen();
                readFully(stream, page.bytes, count);
                rejectHtml(page.bytes, count);
                if (position == 0) validateMp4(page.bytes, count, total);
                synchronized (stateLock) {
                    checkOpen();
                    page.start = position;
                    page.size = count;
                    page.used = ++cacheClock;
                }
                return total;
            } finally {
                try {
                    connection.disconnect();
                } finally {
                    try {
                        closeQuietly(stream);
                    } finally {
                        synchronized (stateLock) {
                            if (activeConnection == connection) {
                                activeConnection = null;
                            }
                        }
                    }
                }
            }
        }
        throw new IOException("视频地址跳转次数过多，请重新解析。");
    }

    private static void validateContentHeaders(HttpURLConnection connection) throws IOException {
        String encoding = connection.getHeaderField("Content-Encoding");
        if (encoding != null && !"identity".equalsIgnoreCase(encoding.trim()))
            throw new IOException("视频服务器未返回 identity 原始字节，无法分段播放。");
        String contentType = connection.getContentType();
        if (contentType != null) {
            String type = contentType.toLowerCase(Locale.ROOT);
            if (type.contains("text/") || type.contains("html") || type.contains("json")
                    || type.contains("xml") || type.contains("mpegurl") || type.contains("multipart/"))
                throw new IOException("视频服务器返回了网页或其他非 MP4 内容，请重新解析。");
        }
    }

    private void readFully(InputStream stream, byte[] window, int count) throws IOException {
        int filled = 0;
        while (filled < count) {
            checkOpen();
            int read = stream.read(window, filled, Math.min(16 * 1024, count - filled));
            if (read < 0) throw new IOException("视频分段响应被截短，请检查网络后重试。");
            if (read == 0) throw new IOException("视频分段未返回有效数据。");
            filled += read;
        }
        checkOpen();
        // The validated range fixes the body size; do not wait for the connection's EOF.
    }

    private void rejectHtml(byte[] window, int count) throws IOException {
        int start = count >= 3 && (window[0] & 255) == 0xef
                && (window[1] & 255) == 0xbb && (window[2] & 255) == 0xbf ? 3 : 0;
        String prefix = new String(window, start, Math.min(count - start, 256), StandardCharsets.ISO_8859_1)
                .trim().toLowerCase(Locale.ROOT);
        if (prefix.startsWith("<!doctype html") || prefix.startsWith("<html")
                || prefix.startsWith("<head") || prefix.startsWith("<body") || prefix.startsWith("<?xml"))
            throw new IOException("视频服务器返回了网页内容，请重新解析。");
    }

    private void validateMp4(byte[] window, int count, long total) throws IOException {
        int position = 0;
        while (position <= count - 8) {
            long boxSize = unsignedInt(window, position);
            int headerSize = 8;
            if (boxSize == 1) {
                if (position > count - 16 || unsignedInt(window, position + 8) != 0) break;
                boxSize = unsignedInt(window, position + 12);
                headerSize = 16;
            } else if (boxSize == 0) {
                boxSize = total - position;
            }
            if (boxSize < headerSize || boxSize > total - position) break;
            if (window[position + 4] == 'f' && window[position + 5] == 't'
                    && window[position + 6] == 'y' && window[position + 7] == 'p') {
                if (boxSize >= headerSize + 8 && (boxSize - headerSize - 8) % 4 == 0
                        && count - position >= headerSize + 8) return;
                break;
            }
            if (boxSize > count - position) break;
            position += (int) boxSize;
        }
        throw new IOException("返回内容缺少有效的 MP4 ftyp 文件头，无法在线播放。");
    }

    private static long unsignedInt(byte[] bytes, int offset) {
        return ((long) (bytes[offset] & 255) << 24) | ((long) (bytes[offset + 1] & 255) << 16)
                | ((long) (bytes[offset + 2] & 255) << 8) | (bytes[offset + 3] & 255);
    }

    private static void closeQuietly(InputStream stream) {
        if (stream != null) try { stream.close(); } catch (IOException ignored) { }
    }
}
