package com.douyinclip.mobile;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLProtocolException;

/** Entirely offline behavioral checks against the production source. */
public final class OnlineMediaSourceChecks {
    private static final int WINDOW = 64 * 1024;
    private static final int CACHE_PAGES = 8;
    private static final long MAX_TOTAL = 2L * 1024 * 1024 * 1024;
    private static final String URL0 = "https://media.test/a/video?sig=a%2Bb%2Fc%3D";
    private static final List<FakeConnection> connections = Collections.synchronizedList(new ArrayList<>());
    private static final List<String> failures = new ArrayList<>();
    private static final List<String> passedNames = new ArrayList<>();
    private static Router router;
    private static int passed;
    private static int checks;
    private static int assertions;
    private static long fakeConnections;
    private static long fakeBytes;
    private static int maxRequestedBytes;
    private static int nonHttpsAttempts;

    interface Action { void run() throws Exception; }
    interface Router { Spec respond(FakeConnection connection) throws IOException; }
    interface Bytes { int get(long position); }

    private static final class Spec {
        int code = 206;
        final Map<String, String> headers = new LinkedHashMap<>();
        long start;
        int bodyLength;
        int chunk = Integer.MAX_VALUE;
        Bytes bytes = OnlineMediaSourceChecks::mediaByte;
        int zeroAt = -1;
        int truncateAt = -1;
        int failAt = -1;
        IOException readFailure;
        Runnable beforeReadFailure;
        Runnable afterRead;
        Runnable afterResponse;
        Runnable afterStream;
        boolean block;
        CountDownLatch releaseReadAfterDisconnect;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch readDisconnected = new CountDownLatch(1);

        Spec header(String name, String value) {
            if (value == null) headers.remove(name); else headers.put(name, value);
            return this;
        }
    }

    private static final class FakeBody extends InputStream {
        final Spec spec;
        final Object lock = new Object();
        int position;
        int readCalls;
        int eofCalls;
        int closeCalls;
        volatile boolean disconnected;
        volatile boolean closed;
        volatile Thread readingThread;
        volatile Thread closeThread;
        volatile boolean closedWhileReading;
        FakeBody(Spec spec) { this.spec = spec; }
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int result = read(one, 0, 1);
            return result < 0 ? -1 : one[0] & 255;
        }
        @Override public int read(byte[] output, int offset, int count) throws IOException {
            readingThread = Thread.currentThread();
            try { return readBody(output, offset, count); }
            finally { readingThread = null; }
        }
        private int readBody(byte[] output, int offset, int count) throws IOException {
            readCalls++;
            if (spec.block) {
                spec.entered.countDown();
                synchronized (lock) {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!disconnected) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) throw new IOException("fake blocked read timed out: disconnect never arrived");
                        try { TimeUnit.NANOSECONDS.timedWait(lock, remaining); }
                        catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("fake blocked read interrupted", e);
                        }
                    }
                }
                spec.readDisconnected.countDown();
                if (spec.releaseReadAfterDisconnect != null) {
                    try {
                        if (!spec.releaseReadAfterDisconnect.await(5, TimeUnit.SECONDS))
                            throw new IOException("fake disconnected read timed out: exit was not released");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("fake disconnected read interrupted", e);
                    }
                }
                throw spec.readFailure != null ? spec.readFailure : new IOException("fake read released by disconnect");
            }
            if (closed) throw new IOException("fake stream closed");
            if (spec.failAt >= 0 && position >= spec.failAt) {
                if (spec.beforeReadFailure != null) spec.beforeReadFailure.run();
                throw spec.readFailure != null ? spec.readFailure : new IOException("fake transport read failure");
            }
            if (spec.zeroAt >= 0 && position >= spec.zeroAt) return 0;
            int available = spec.bodyLength - position;
            if (spec.truncateAt >= 0) available = Math.min(available, spec.truncateAt - position);
            if (available <= 0) { eofCalls++; return -1; }
            int result = Math.min(count, Math.min(available, spec.chunk));
            for (int i = 0; i < result; i++) output[offset + i] = (byte) spec.bytes.get(spec.start + position + i);
            position += result;
            fakeBytes += result;
            if (spec.afterRead != null) spec.afterRead.run();
            return result;
        }
        void disconnect() {
            synchronized (lock) { disconnected = true; lock.notifyAll(); }
        }
        @Override public void close() throws IOException {
            closeThread = Thread.currentThread();
            if (readingThread != null) closedWhileReading = true;
            closeCalls++;
            // If close() waits behind a blocked read, disconnect() must run first.
            if (spec.block && !disconnected) throw new IOException("stream close preceded disconnect");
            closed = true;
        }
    }

    private static final class FakeConnection extends HttpURLConnection {
        volatile Spec spec;
        volatile FakeBody body;
        int responseCalls;
        int streamCalls;
        int disconnectCalls;
        boolean disconnected;
        FakeConnection(URL url) { super(url); }
        @Override public void connect() { connected = true; }
        @Override public boolean usingProxy() { return false; }
        @Override public void disconnect() {
            disconnectCalls++;
            disconnected = true;
            if (body != null) body.disconnect();
        }
        @Override public int getResponseCode() throws IOException {
            responseCalls++;
            spec = router.respond(this);
            if (spec.afterResponse != null) spec.afterResponse.run();
            return spec.code;
        }
        @Override public String getHeaderField(String name) {
            if (spec == null) return null;
            for (Map.Entry<String, String> entry : spec.headers.entrySet())
                if (entry.getKey().equalsIgnoreCase(name)) return entry.getValue();
            return null;
        }
        @Override public String getContentType() { return getHeaderField("Content-Type"); }
        @Override public InputStream getInputStream() throws IOException {
            streamCalls++;
            if (spec == null) throw new IOException("getInputStream before getResponseCode");
            body = new FakeBody(spec);
            if (spec.afterStream != null) spec.afterStream.run();
            return body;
        }
    }

    private static void installFactory() {
        URL.setURLStreamHandlerFactory(protocol -> new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL url) throws IOException {
                if (!"https".equalsIgnoreCase(protocol)) {
                    nonHttpsAttempts++;
                    throw new IOException("No real protocol is permitted in this host suite: " + protocol);
                }
                if (router == null) throw new IOException("No fake response router installed");
                DouyinExtractor.events.add("open:" + url.toExternalForm());
                FakeConnection connection = new FakeConnection(url);
                connections.add(connection);
                fakeConnections++;
                return connection;
            }
            @Override protected URLConnection openConnection(URL url, Proxy ignored) throws IOException {
                return openConnection(url);
            }
        });
    }

    private static Spec valid(FakeConnection connection, long total) {
        String range = connection.getRequestProperty("Range");
        require(range != null && range.matches("bytes=[0-9]+-[0-9]+"), "explicit bounded byte range");
        String[] bounds = range.substring(6).split("-");
        long start = Long.parseLong(bounds[0]);
        long requestedEnd = Long.parseLong(bounds[1]);
        require(start % WINDOW == 0, "request starts at an aligned 64 KiB page");
        require(requestedEnd >= start && requestedEnd - start + 1 <= WINDOW, "request <= 64 KiB");
        maxRequestedBytes = Math.max(maxRequestedBytes, (int) (requestedEnd - start + 1));
        long end = Math.min(requestedEnd, total - 1);
        Spec spec = new Spec();
        spec.start = start;
        spec.bodyLength = (int) Math.max(0, end - start + 1);
        return spec.header("Content-Type", "video/mp4")
                .header("Content-Range", "bytes " + start + "-" + end + "/" + total)
                .header("Content-Length", Integer.toString(spec.bodyLength));
    }

    private static Spec redirect(int code, String location) {
        Spec spec = new Spec();
        spec.code = code;
        return spec.header("Location", location);
    }

    private static void regular(long total) { router = connection -> valid(connection, total); }
    private static FakeConnection last() { return connections.get(connections.size() - 1); }

    private static int mediaByte(long position) {
        byte[] header = {0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm',
                         0, 0, 0, 0, 'i', 's', 'o', 'm', 'm', 'p', '4', '2'};
        return position < header.length ? header[(int) position] & 255
                : (int) ((position * 31 + (position >>> 8) * 17 + (position >>> 16) * 13 + 7) & 255);
    }

    private static Bytes prefix(byte[] bytes) {
        return position -> position < bytes.length ? bytes[(int) position] & 255 : mediaByte(position);
    }

    private static byte[] box(int size, String type, int body) {
        byte[] result = new byte[size];
        result[0] = (byte) (size >>> 24); result[1] = (byte) (size >>> 16);
        result[2] = (byte) (size >>> 8); result[3] = (byte) size;
        byte[] name = type.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(name, 0, result, 4, 4);
        Arrays.fill(result, 8, result.length, (byte) body);
        return result;
    }

    private static void require(boolean value, String message) {
        assertions++;
        if (!value) throw new AssertionError(message);
    }
    private static void equal(long actual, long expected, String message) {
        require(actual == expected, message + ": expected " + expected + ", got " + actual);
    }
    private static void equal(String actual, String expected, String message) {
        require(expected.equals(actual), message + ": expected " + expected + ", got " + actual);
    }
    private static void data(byte[] actual, int offset, long position, int count) {
        for (int i = 0; i < count; i++)
            require((actual[offset + i] & 255) == mediaByte(position + i), "media byte at " + (position + i));
    }

    private static Throwable expect(Class<? extends Throwable> type, String contains, Action action) throws Exception {
        try { action.run(); }
        catch (Throwable error) {
            require(type.isInstance(error), "expected " + type.getSimpleName() + ", got " + error);
            if (contains != null) require(error.getMessage() != null && error.getMessage().contains(contains),
                    "exception message should contain " + contains + ": " + error.getMessage());
            return error;
        }
        throw new AssertionError("expected " + type.getSimpleName() + (contains == null ? "" : ": " + contains));
    }

    private static void requestSettings(FakeConnection connection, String range) {
        for (Map.Entry<String, String> header : DouyinExtractor.mediaRequestHeaders().entrySet())
            equal(connection.getRequestProperty(header.getKey()), header.getValue(), "shared request header " + header.getKey());
        equal(connection.getRequestProperty("Accept-Encoding"), "identity", "identity required");
        equal(connection.getRequestProperty("Connection"), "close", "persistent connection reuse disabled");
        equal(connection.getRequestProperty("Range"), range, "complete bounded range");
        equal(connection.getConnectTimeout(), 15000, "connect timeout");
        equal(connection.getReadTimeout(), 15000, "read timeout");
        require(!connection.getInstanceFollowRedirects(), "automatic redirects disabled");
        require(!connection.getUseCaches(), "URL cache disabled");
    }

    private static void released(FakeConnection connection) {
        require(connection.disconnected, "attempt disconnected before the next attempt");
        equal(connection.disconnectCalls, 1, "attempt disconnects exactly once");
        if (connection.body != null) {
            require(connection.body.closed, "attempt stream closed before the next attempt");
            equal(connection.body.closeCalls, 1, "attempt stream closes exactly once");
            require(!connection.body.closedWhileReading, "stream close follows read exit");
            require(connection.body.closeThread == Thread.currentThread(), "attempt owner closes its stream");
        }
    }

    private static void unchanged(byte[] bytes, int value, String message) {
        for (byte item : bytes) equal(item & 255, value, message);
    }

    private static List<byte[]> payloadBuffers(OnlineMediaSource source) throws Exception {
        List<byte[]> buffers = new ArrayList<>();
        collectPayloadBuffers(source, new IdentityHashMap<>(), buffers);
        return buffers;
    }

    private static void collectPayloadBuffers(Object value, IdentityHashMap<Object, Boolean> seen,
                                              List<byte[]> buffers) throws Exception {
        if (value == null || seen.put(value, Boolean.TRUE) != null) return;
        if (value instanceof byte[]) { buffers.add((byte[]) value); return; }
        if (value instanceof Object[]) {
            for (Object item : (Object[]) value) collectPayloadBuffers(item, seen, buffers);
            return;
        }
        Class<?> type = value.getClass();
        if (type != OnlineMediaSource.class && !type.getName().startsWith(OnlineMediaSource.class.getName() + "$")) return;
        for (Field field : type.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
            field.setAccessible(true);
            collectPayloadBuffers(field.get(value), seen, buffers);
        }
    }

    private static void guardOrder() {
        List<String> events = new ArrayList<>(DouyinExtractor.events);
        for (int i = 0; i < events.size(); i++) {
            String event = events.get(i);
            if (!event.startsWith("open:")) continue;
            String url = event.substring(5);
            require(i >= 2 && events.get(i - 1).equals("guard:" + url)
                    && events.get(i - 2).equals("validate:" + url), "validate + guard immediately precede each open: " + events);
        }
    }

    private static void check(String name, Action action) {
        checks++;
        connections.clear();
        DouyinExtractor.reset();
        router = null;
        try {
            action.run();
            guardOrder();
            for (FakeConnection connection : connections) {
                equal(connection.getRequestProperty("Connection"), "close", "each request disables persistent connection reuse");
                require(connection.disconnected, "connection disconnected: " + connection.getURL());
                if (connection.body != null) require(connection.body.closed, "stream closed: " + connection.getURL());
            }
            passed++;
            passedNames.add(name);
        } catch (Throwable error) {
            failures.add(name + ": " + error.getClass().getSimpleName() + ": " + error.getMessage());
        } finally {
            Thread.interrupted();
            for (FakeConnection connection : connections) {
                connection.disconnect();
                if (connection.body != null) try { connection.body.close(); } catch (IOException ignored) { }
            }
        }
    }

    private static void basicReads() {
        check("getSize, offset copy, cached range reuse", () -> {
            regular(2L * WINDOW + 73);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                equal(source.getSize(), 2L * WINDOW + 73, "total size");
                byte[] bytes = new byte[128]; Arrays.fill(bytes, (byte) 0x55);
                equal(source.readAt(17, bytes, 5, 80), 80, "read result");
                data(bytes, 5, 17, 80);
                equal(bytes[4], 0x55, "prefix unchanged"); equal(bytes[85], 0x55, "suffix unchanged");
                equal(source.readAt(0, bytes, 0, 24), 24, "backward cached read");
                data(bytes, 0, 0, 24);
                equal(connections.size(), 1, "one range reused");
                require(last().body.eofCalls == 0, "does not read past the validated response size");
                equal(last().body.position, WINDOW, "only first window read at construction");
            }
        });
        check("partial read at window edge and next window", () -> {
            regular(3L * WINDOW + 9);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                byte[] buffer = new byte[64];
                equal(source.readAt(WINDOW - 7L, buffer, 0, 64), 7, "short cached read");
                data(buffer, 0, WINDOW - 7L, 7);
                equal(connections.size(), 1, "edge read reuses range");
                equal(source.readAt(WINDOW, buffer, 0, 64), 64, "next range");
                data(buffer, 0, WINDOW, 64);
                equal(last().getRequestProperty("Range"), "bytes=65536-131071", "second range");
            }
        });
        check("complete multiwindow walk with partial network reads", () -> {
            router = connection -> { Spec spec = valid(connection, 2L * WINDOW + 79); spec.chunk = 997; return spec; };
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                byte[] bytes = new byte[65537];
                long position = 0;
                while (position < source.getSize()) {
                    int count = source.readAt(position, bytes, 0, bytes.length);
                    require(count > 0, "forward progress"); data(bytes, 0, position, count); position += count;
                }
                equal(position, 2L * WINDOW + 79, "all bytes delivered");
                equal(connections.size(), 3, "one request per window");
                equal(last().getRequestProperty("Range"), "bytes=131072-131150", "last bounded range");
                equal(source.readAt(position, bytes, 0, 1), -1, "EOF");
            }
        });
        check("nonsequential seek aligns and retains resident pages", () -> {
            regular(4L * WINDOW);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                byte[] bytes = new byte[32];
                equal(source.readAt(WINDOW + 37L, bytes, 0, 32), 32, "seek read"); data(bytes, 0, WINDOW + 37L, 32);
                equal(last().getRequestProperty("Range"), "bytes=65536-131071", "seek fetches its aligned page");
                equal(source.readAt(WINDOW + 71L, bytes, 0, 32), 32, "forward page hit"); data(bytes, 0, WINDOW + 71L, 32);
                equal(source.readAt(WINDOW + 12L, bytes, 0, 32), 32, "backward page hit"); data(bytes, 0, WINDOW + 12L, 32);
                equal(connections.size(), 2, "aligned seek page reused in both directions");
                equal(source.readAt(0, bytes, 0, 24), 24, "seek back"); data(bytes, 0, 0, 24);
                equal(connections.size(), 2, "head page remains resident");
            }
        });
        check("EOF, huge position, zero read and getSize need no range", () -> {
            regular(49);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                byte[] bytes = new byte[64];
                equal(source.readAt(40, bytes, 0, 64), 9, "partial final read"); data(bytes, 0, 40, 9);
                equal(source.readAt(49, bytes, 0, 1), -1, "exact EOF");
                equal(source.readAt(Long.MAX_VALUE, bytes, 0, 1), -1, "huge position EOF");
                equal(source.readAt(0, bytes, bytes.length, 0), 0, "zero with offset at end");
                equal(source.readAt(Long.MAX_VALUE, new byte[0], 0, 0), 0, "zero before EOF check");
                equal(source.getSize(), 49, "size remains stable"); equal(connections.size(), 1, "no new request");
            }
        });
        check("readAt argument validation", () -> {
            regular(100);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                byte[] buffer = new byte[8];
                expect(IOException.class, "位置", () -> source.readAt(-1, buffer, 0, 0));
                expect(NullPointerException.class, "buffer", () -> source.readAt(0, null, 0, 1));
                expect(IndexOutOfBoundsException.class, null, () -> source.readAt(0, buffer, -1, 1));
                expect(IndexOutOfBoundsException.class, null, () -> source.readAt(0, buffer, 0, -1));
                expect(IndexOutOfBoundsException.class, null, () -> source.readAt(0, buffer, 9, 0));
                expect(IndexOutOfBoundsException.class, null, () -> source.readAt(0, buffer, 8, 1));
                expect(IndexOutOfBoundsException.class, null, () -> source.readAt(0, buffer, Integer.MAX_VALUE, Integer.MAX_VALUE));
                equal(connections.size(), 1, "invalid reads do not request");
            }
        });
        check("request headers, timeout, redirect and cache settings", () -> {
            regular(100);
            try (OnlineMediaSource ignored = new OnlineMediaSource(URL0)) {
                requestSettings(last(), "bytes=0-65535");
            }
        });
        check("fixed eight-page 512 KiB payload budget under repeated seeks", () -> {
            regular(32L * WINDOW);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                List<byte[]> original = payloadBuffers(source);
                equal(original.size(), CACHE_PAGES, "eight payload buffers");
                long allocated = 0;
                for (byte[] buffer : original) {
                    equal(buffer.length, WINDOW, "each payload buffer is 64 KiB");
                    allocated += buffer.length;
                }
                equal(allocated, (long) CACHE_PAGES * WINDOW, "total payload budget is 512 KiB");
                byte[] bytes = new byte[32];
                for (int i = 1; i < 96; i++) {
                    long position = (long) (i % 32) * WINDOW + 37;
                    equal(source.readAt(position, bytes, 0, bytes.length), bytes.length, "repeated seek progresses");
                    data(bytes, 0, position, bytes.length);
                }
                List<byte[]> after = payloadBuffers(source);
                equal(after.size(), original.size(), "payload buffer count remains fixed");
                for (byte[] buffer : after) require(original.contains(buffer), "same payload buffers reused after eviction");
            }
        });
    }

    private static void cacheBehaviorChecks() {
        check("head tail head repeatedly uses two resident aligned ranges", () -> {
            long total = 12L * WINDOW + 73;
            regular(total);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                byte[] bytes = new byte[32];
                for (int repeat = 0; repeat < 12; repeat++) {
                    for (long position : new long[]{17, total - bytes.length, 0}) {
                        equal(source.readAt(position, bytes, 0, bytes.length), bytes.length, "head/tail read");
                        data(bytes, 0, position, bytes.length);
                    }
                }
                equal(connections.size(), 2, "head and tail fetched once each");
                equal(last().getRequestProperty("Range"), "bytes=" + 12L * WINDOW + "-" + (total - 1), "tail range is aligned and bounded");
            }
        });
        check("observed unaligned audio and video offsets reuse three pages", () -> {
            regular(6L * WINDOW);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                byte[] bytes = new byte[97];
                for (int repeat = 0; repeat < 20; repeat++) {
                    for (long position : new long[]{17000, 87000, 20000, 183000, 17900, 88000, 17100}) {
                        equal(source.readAt(position, bytes, 0, bytes.length), bytes.length, "interleaved unaligned read");
                        data(bytes, 0, position, bytes.length);
                    }
                }
                equal(connections.size(), 3, "three distinct aligned pages fetched once each");
                equal(connections.get(1).getRequestProperty("Range"), "bytes=65536-131071", "first video region page");
                equal(connections.get(2).getRequestProperty("Range"), "bytes=131072-196607", "second video region page");
            }
        });
        check("all eight resident pages survive backward traversal", () -> {
            regular((CACHE_PAGES + 1L) * WINDOW);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                byte[] bytes = new byte[41];
                for (int page = 0; page < CACHE_PAGES; page++) {
                    long position = (long) page * WINDOW + 37;
                    equal(source.readAt(position, bytes, 0, bytes.length), bytes.length, "fill resident page");
                    data(bytes, 0, position, bytes.length);
                }
                for (int page = CACHE_PAGES - 1; page >= 0; page--) {
                    long position = (long) page * WINDOW + 12;
                    equal(source.readAt(position, bytes, 0, bytes.length), bytes.length, "backward resident read");
                    data(bytes, 0, position, bytes.length);
                }
                equal(connections.size(), CACHE_PAGES, "eight pages retained without replacement");
            }
        });
        check("ninth page evicts the least recently used page and refetches correct bytes", () -> {
            regular((CACHE_PAGES + 2L) * WINDOW);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                byte[] bytes = new byte[32];
                for (int page = 1; page < CACHE_PAGES; page++) {
                    long position = (long) page * WINDOW + 37;
                    equal(source.readAt(position, bytes, 0, bytes.length), bytes.length, "fill cache");
                    data(bytes, 0, position, bytes.length);
                }
                equal(source.readAt(29, bytes, 0, bytes.length), bytes.length, "touch head to make it most recent");
                data(bytes, 0, 29, bytes.length);
                long ninth = (long) CACHE_PAGES * WINDOW + 19;
                equal(source.readAt(ninth, bytes, 0, bytes.length), bytes.length, "load ninth page");
                data(bytes, 0, ninth, bytes.length);
                equal(connections.size(), CACHE_PAGES + 1, "one new range beyond capacity");
                for (int page : new int[]{0, 2, 3, 4, 5, 6, 7}) {
                    long position = (long) page * WINDOW + 43;
                    equal(source.readAt(position, bytes, 0, bytes.length), bytes.length, "nonvictim page remains cached");
                    data(bytes, 0, position, bytes.length);
                }
                equal(connections.size(), CACHE_PAGES + 1, "cache hit updates recency; head was not evicted");
                equal(source.readAt(WINDOW + 11L, bytes, 0, bytes.length), bytes.length, "refetch LRU page one");
                data(bytes, 0, WINDOW + 11L, bytes.length);
                equal(connections.size(), CACHE_PAGES + 2, "only the LRU page requires a refetch");
                equal(last().getRequestProperty("Range"), "bytes=65536-131071", "evicted page refetched at its aligned start");
            }
        });
        check("unaligned final-page reads preserve short reads and true EOF", () -> {
            long total = 2L * WINDOW + 37;
            regular(total);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                byte[] bytes = new byte[70]; Arrays.fill(bytes, (byte) 0x55);
                equal(source.readAt(2L * WINDOW + 13, bytes, 3, 64), 24, "final-page suffix is a short read");
                data(bytes, 3, 2L * WINDOW + 13, 24);
                equal(bytes[2], 0x55, "short-read prefix untouched"); equal(bytes[27], 0x55, "short-read suffix untouched");
                equal(last().getRequestProperty("Range"), "bytes=131072-131108", "complete aligned final page");
                equal(source.readAt(2L * WINDOW + 1, bytes, 0, 32), 32, "backward final-page hit");
                data(bytes, 0, 2L * WINDOW + 1, 32);
                equal(source.readAt(total, bytes, 0, 1), -1, "true EOF only");
                equal(connections.size(), 2, "head plus final page only");
            }
        });
        for (String failure : new String[]{"Content-Range", "truncated", "HTML", "transport", "TLS"})
            check("failed reused-slot " + failure + " preserves other pages and never publishes partial bytes", () -> {
                long total = (CACHE_PAGES + 2L) * WINDOW;
                regular(total);
                try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                    byte[] bytes = new byte[48];
                    for (int page = 1; page < CACHE_PAGES; page++) {
                        long position = (long) page * WINDOW + 31;
                        equal(source.readAt(position, bytes, 0, bytes.length), bytes.length, "fill before failed eviction");
                        data(bytes, 0, position, bytes.length);
                    }
                    router = c -> {
                        Spec spec = valid(c, total);
                        equal(spec.start, (long) CACHE_PAGES * WINDOW, "failed refill targets ninth page");
                        if (failure.equals("Content-Range")) spec.header("Content-Range", "bytes 1-99/100");
                        else if (failure.equals("truncated")) { spec.bytes = p -> mediaByte(p) ^ 0x5a; spec.truncateAt = 17; }
                        else if (failure.equals("HTML")) {
                            byte[] html = "<html>rejected refill".getBytes(StandardCharsets.US_ASCII);
                            spec.bytes = p -> p - spec.start < html.length ? html[(int) (p - spec.start)] & 255 : 32;
                        } else {
                            spec.bytes = p -> mediaByte(p) ^ 0x5a; spec.chunk = 17; spec.failAt = 17;
                            spec.readFailure = failure.equals("TLS") ? new SSLProtocolException("reused-slot TLS failure")
                                    : new IOException("reused-slot transport failure");
                        }
                        return spec;
                    };
                    Arrays.fill(bytes, (byte) 0x55);
                    expect(IOException.class, null, () -> source.readAt((long) CACHE_PAGES * WINDOW + 3, bytes, 1, 32));
                    unchanged(bytes, 0x55, "failed reused-slot read leaves caller unchanged");
                    int afterFailure = CACHE_PAGES + (failure.equals("TLS") ? 2 : 1);
                    equal(connections.size(), afterFailure, "bounded retry policy on reused slot");
                    equal(source.getSize(), total, "validated total retained after failed eviction");
                    if (failure.equals("Content-Range")) equal(last().streamCalls, 0, "invalid header rejected before body");
                    regular(total);
                    for (int page = 1; page < CACHE_PAGES; page++) {
                        long position = (long) page * WINDOW + 17;
                        equal(source.readAt(position, bytes, 0, bytes.length), bytes.length, "nonvictim retained after failure");
                        data(bytes, 0, position, bytes.length);
                    }
                    equal(connections.size(), afterFailure, "failed refill did not invalidate other slots");
                    equal(source.readAt(0, bytes, 0, bytes.length), bytes.length, "evicted victim reloads cleanly");
                    data(bytes, 0, 0, bytes.length);
                    equal(connections.size(), afterFailure + 1, "victim invalidated before failed refill");
                    equal(last().spec.start, 0, "victim requires a fresh head range");
                    long recovered = (long) CACHE_PAGES * WINDOW + 7;
                    equal(source.readAt(recovered, bytes, 0, bytes.length), bytes.length, "failed target refetches cleanly");
                    data(bytes, 0, recovered, bytes.length);
                    equal(connections.size(), afterFailure + 2, "failed target was never published");
                }
            });
        for (boolean cancel : new boolean[]{false, true})
            check((cancel ? "cancel" : "close") + " interrupts refill into a reused full-cache slot", () -> {
                long total = (CACHE_PAGES + 2L) * WINDOW;
                regular(total);
                OnlineMediaSource source = new OnlineMediaSource(URL0);
                try {
                    byte[] bytes = new byte[48];
                    for (int page = 1; page < CACHE_PAGES; page++) {
                        long position = (long) page * WINDOW + 3;
                        equal(source.readAt(position, bytes, 0, bytes.length), bytes.length, "fill before blocked eviction");
                        data(bytes, 0, position, bytes.length);
                    }
                    List<byte[]> original = payloadBuffers(source);
                    router = c -> {
                        Spec spec = valid(c, total);
                        equal(spec.start, (long) CACHE_PAGES * WINDOW, "blocked refill targets ninth page");
                        spec.block = true;
                        spec.readFailure = new SSLProtocolException("cancelled reused-slot TLS read");
                        return spec;
                    };
                    Arrays.fill(bytes, (byte) 0x55);
                    blockedRead(source, () -> source.readAt((long) CACHE_PAGES * WINDOW + 31, bytes, 1, 32), cancel);
                    unchanged(bytes, 0x55, "cancelled reused-slot read leaves caller unchanged");
                    equal(connections.size(), CACHE_PAGES + 1, "close-induced TLS failure never retries");
                    List<byte[]> after = payloadBuffers(source);
                    equal(after.size(), CACHE_PAGES, "close allocates no replacement buffers");
                    for (byte[] buffer : after) require(original.contains(buffer), "cancel retains the fixed buffer allocation");
                } finally { source.close(); }
            });
    }

    private static void closeAndCancel() {
        check("close is idempotent and closes both APIs", () -> {
            regular(100);
            OnlineMediaSource source = new OnlineMediaSource(URL0);
            source.close(); source.close(); source.cancel();
            equal(DouyinExtractor.cancelCalls, 1, "guard cancelled once");
            expect(IOException.class, "关闭", source::getSize);
            expect(IOException.class, "关闭", () -> source.readAt(0, new byte[0], 0, 0));
            equal(connections.size(), 1, "closed source no request");
        });
        check("explicit cancel closes source", () -> {
            regular(100);
            OnlineMediaSource source = new OnlineMediaSource(URL0);
            source.cancel();
            expect(IOException.class, "关闭", source::getSize);
            expect(IOException.class, "关闭", () -> source.readAt(0, new byte[1], 0, 1));
        });
        check("null cancellation supplier rejected before I/O", () -> {
            expect(NullPointerException.class, "cancelled", () -> new OnlineMediaSource(URL0, null));
            equal(connections.size(), 0, "no I/O");
        });
        check("construction cancellation checked before opening", () -> {
            expect(IOException.class, "取消", () -> new OnlineMediaSource(URL0, () -> true));
            equal(connections.size(), 0, "no I/O");
        });
        check("supplier cancellation rejects cached reads and getSize", () -> {
            regular(100); AtomicBoolean stop = new AtomicBoolean();
            try (OnlineMediaSource source = new OnlineMediaSource(URL0, stop::get)) {
                stop.set(true);
                expect(IOException.class, "取消", source::getSize);
                expect(IOException.class, "取消", () -> source.readAt(0, new byte[1], 0, 1));
                equal(connections.size(), 1, "cached cancellation no additional request");
            }
        });
        check("thread interruption before construction", () -> {
            Thread.currentThread().interrupt();
            expect(IOException.class, "取消", () -> new OnlineMediaSource(URL0));
            equal(connections.size(), 0, "no I/O");
        });
        check("thread interruption rejects cached reads", () -> {
            regular(100);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                Thread.currentThread().interrupt();
                expect(IOException.class, "取消", source::getSize);
                expect(IOException.class, "取消", () -> source.readAt(0, new byte[1], 0, 1));
            }
        });
        check("cancel supplier after guard prevents open", () -> {
            AtomicBoolean stop = new AtomicBoolean();
            DouyinExtractor.guardHook = ignored -> stop.set(true);
            expect(IOException.class, "取消", () -> new OnlineMediaSource(URL0, stop::get));
            equal(connections.size(), 0, "cancel checked after guard");
        });
        check("cancel supplier after response closes connection without body", () -> {
            AtomicBoolean stop = new AtomicBoolean();
            router = c -> { Spec spec = valid(c, 100); spec.afterResponse = () -> stop.set(true); return spec; };
            expect(IOException.class, "取消", () -> new OnlineMediaSource(URL0, stop::get));
            equal(last().streamCalls, 0, "body unopened");
        });
        check("cancel supplier after stream acquisition closes stream", () -> {
            AtomicBoolean stop = new AtomicBoolean();
            router = c -> { Spec spec = valid(c, 100); spec.afterStream = () -> stop.set(true); return spec; };
            expect(IOException.class, "取消", () -> new OnlineMediaSource(URL0, stop::get));
            equal(last().body.position, 0, "body unread");
        });
        check("cancel supplier between partial reads closes resources", () -> {
            AtomicBoolean stop = new AtomicBoolean();
            router = c -> { Spec spec = valid(c, 100); spec.chunk = 8; spec.afterRead = () -> stop.set(true); return spec; };
            expect(IOException.class, "取消", () -> new OnlineMediaSource(URL0, stop::get));
            equal(last().body.position, 8, "no next partial read after cancellation");
        });
        for (boolean cancel : new boolean[]{false, true}) check((cancel ? "cancel" : "close") + " interrupts blocked refill", () -> {
            router = c -> { Spec spec = valid(c, 2L * WINDOW); spec.block = connections.size() > 1; return spec; };
            OnlineMediaSource source = new OnlineMediaSource(URL0);
            try { blockedRead(source, () -> source.readAt(WINDOW, new byte[4], 0, 4), cancel); }
            finally { source.close(); }
        });
        check("close returns before read exits and reader owns stream cleanup", () -> {
            CountDownLatch releaseRead = new CountDownLatch(1);
            CountDownLatch refillReady = new CountDownLatch(1);
            AtomicReference<Spec> refill = new AtomicReference<>();
            router = c -> {
                Spec spec = valid(c, 2L * WINDOW);
                if (connections.size() > 1) {
                    spec.block = true;
                    spec.releaseReadAfterDisconnect = releaseRead;
                    refill.set(spec);
                    refillReady.countDown();
                }
                return spec;
            };
            OnlineMediaSource source = new OnlineMediaSource(URL0);
            AtomicReference<Throwable> readFailure = new AtomicReference<>();
            AtomicReference<Throwable> closeFailure = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try { source.readAt(WINDOW, new byte[4], 0, 4); }
                catch (Throwable error) { readFailure.set(error); }
            }, "host-stream-owner-reader");
            Thread closer = new Thread(() -> {
                try { source.close(); }
                catch (Throwable error) { closeFailure.set(error); }
            }, "host-stream-owner-closer");
            worker.setDaemon(true); closer.setDaemon(true);
            try {
                worker.start();
                require(refillReady.await(2, TimeUnit.SECONDS), "refill response ready");
                Spec spec = refill.get();
                require(spec.entered.await(2, TimeUnit.SECONDS), "reader entered InputStream.read");
                FakeBody body = last().body;
                require(body.readingThread == worker, "stream records the active reading thread");
                closer.start(); closer.join(1500);
                require(!closer.isAlive(), "close returns without waiting for read to exit");
                require(closeFailure.get() == null, "close succeeded: " + closeFailure.get());
                require(spec.readDisconnected.await(2, TimeUnit.SECONDS), "reader observed disconnect");
                require(worker.isAlive() && body.readingThread == worker, "read remains active after close returns");
                equal(body.closeCalls, 0, "close must not close the still-reading stream");
                require(body.closeThread == null && !body.closed, "stream cleanup waits for the reader");
                releaseRead.countDown(); worker.join(1500);
                require(!worker.isAlive(), "reader exits after release");
                require(readFailure.get() instanceof IOException, "read failed with IOException: " + readFailure.get());
                equal(body.closeCalls, 1, "reader closes the stream exactly once");
                require(body.closed && body.closeThread == worker, "reading thread owns stream close");
                require(!body.closedWhileReading, "stream close never overlaps InputStream.read");
                expect(IOException.class, "关闭", source::getSize);
            } finally {
                releaseRead.countDown(); source.close();
                worker.join(1500); closer.join(1500);
            }
        });
    }

    private static Throwable blockedRead(OnlineMediaSource source, Action read, boolean cancel) throws Exception {
        AtomicReference<Throwable> readFailure = new AtomicReference<>();
        Thread worker = new Thread(() -> { try { read.run(); } catch (Throwable error) { readFailure.set(error); } }, "host-source-reader");
        worker.setDaemon(true); worker.start();
        Spec spec = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            synchronized (connections) {
                if (!connections.isEmpty() && last().spec != null && last().spec.block) { spec = last().spec; break; }
            }
            Thread.yield();
        }
        require(spec != null && spec.entered.await(2, TimeUnit.SECONDS), "read entered blocking InputStream");
        AtomicReference<Throwable> closeFailure = new AtomicReference<>();
        Thread closer = new Thread(() -> {
            try { if (cancel) source.cancel(); else source.close(); }
            catch (Throwable error) { closeFailure.set(error); }
        }, "host-source-closer");
        closer.setDaemon(true); closer.start(); closer.join(1500); worker.join(1500);
        require(!closer.isAlive(), "close returned while reader held readLock");
        require(!worker.isAlive(), "disconnect unblocked read promptly");
        require(closeFailure.get() == null, "close succeeded: " + closeFailure.get());
        require(readFailure.get() instanceof IOException, "blocked read failed with IOException: " + readFailure.get());
        require(last().body.disconnected && last().body.closed, "disconnect precedes stream close");
        expect(IOException.class, "关闭", source::getSize);
        return readFailure.get();
    }

    private static void rangeFailures() {
        String[][] badRanges = {
            {"missing", null}, {"wildcard total", "bytes 0-99/*"}, {"wildcard range", "bytes */100"},
            {"equals syntax", "bytes=0-99/100"}, {"wrong unit", "items 0-99/100"},
            {"multiple ranges", "bytes 0-99/100, bytes 0-99/100"},
            {"overflow", "bytes 0-99/9223372036854775808"},
            {"zero total", "bytes 0-0/0"}, {"over 2GiB", "bytes 0-65535/2147483649"},
            {"wrong start", "bytes 1-99/100"}, {"reversed", "bytes 1-0/100"},
            {"short declared end", "bytes 0-98/100"}, {"long declared end", "bytes 0-100/100"},
            {"too long window", "bytes 0-65536/131072"}, {"negative start", "bytes -1-99/100"}
        };
        for (String[] item : badRanges) check("206 rejects " + item[0], () -> {
            router = c -> valid(c, 100).header("Content-Range", item[1]);
            expect(IOException.class, null, () -> new OnlineMediaSource(URL0)); equal(last().streamCalls, 0, "bad range body unopened");
        });
        check("206 accepts case-insensitive range and optional Content-Length", () -> {
            router = c -> valid(c, 100).header("Content-Range", "  BYTES 0-99/100  ").header("Content-Length", null);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) { equal(source.getSize(), 100, "size"); }
        });
        check("2GiB inclusive upper bound uses bounded memory", () -> {
            regular(MAX_TOTAL);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                equal(source.getSize(), MAX_TOTAL, "2GiB accepted"); equal(last().body.position, WINDOW, "only first 64KiB read");
            }
        });
        for (String length : new String[]{"99", "101", "-1", "not-a-number", "9223372036854775808"})
            check("206 rejects Content-Length " + length, () -> {
                router = c -> valid(c, 100).header("Content-Length", length);
                expect(IOException.class, "Content-Length", () -> new OnlineMediaSource(URL0)); equal(last().streamCalls, 0, "bad length body unopened");
            });
        check("Content-Length may have surrounding whitespace", () -> {
            router = c -> valid(c, 100).header("Content-Length", " 100 ");
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) { equal(source.getSize(), 100, "size"); }
        });
        check("total length change on refill rejects before consuming body", () -> {
            router = c -> valid(c, connections.size() == 1 ? 3L * WINDOW : 3L * WINDOW + 1);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                expect(IOException.class, "总长度", () -> source.readAt(WINDOW, new byte[1], 0, 1));
                equal(last().streamCalls, 0, "changed-size response unread");
                equal(source.getSize(), 3L * WINDOW, "published size unchanged");
            }
        });
        check("failed refill never publishes partial window", () -> {
            router = c -> { Spec s = valid(c, 2L * WINDOW); if (connections.size() == 2) s.truncateAt = 17; return s; };
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                expect(IOException.class, "截短", () -> source.readAt(WINDOW, new byte[32], 0, 32));
                byte[] bytes = new byte[32]; equal(source.readAt(WINDOW, bytes, 0, 32), 32, "retry loads fresh window");
                data(bytes, 0, WINDOW, 32); equal(connections.size(), 3, "failed cache not reused");
            }
        });
        check("truncated response rejected and resources closed", () -> {
            router = c -> { Spec s = valid(c, 100); s.truncateAt = 31; return s; };
            expect(IOException.class, "截短", () -> new OnlineMediaSource(URL0));
        });
        check("zero-length transport read rejected without looping", () -> {
            router = c -> { Spec s = valid(c, 100); s.zeroAt = 0; return s; };
            expect(IOException.class, "有效数据", () -> new OnlineMediaSource(URL0)); equal(last().body.readCalls, 1, "single zero read");
        });
        check("transport exception closes connection and stream without retry", () -> {
            IOException failure = new IOException("fake transport read failure");
            router = c -> { Spec s = valid(c, 100); s.chunk = 7; s.failAt = 7; s.readFailure = failure; return s; };
            require(expect(IOException.class, "transport", () -> new OnlineMediaSource(URL0)) == failure,
                    "ordinary read IOException propagates unchanged");
            equal(connections.size(), 1, "ordinary read IOException never retries");
            equal(last().body.position, 7, "ordinary failure follows a partial body");
        });
        check("response-code exception closes connection without retry", () -> {
            IOException failure = new IOException("fake response-code failure");
            router = c -> { throw failure; };
            require(expect(IOException.class, "response-code", () -> new OnlineMediaSource(URL0)) == failure,
                    "ordinary response IOException propagates unchanged");
            equal(connections.size(), 1, "ordinary response IOException never retries");
            equal(last().streamCalls, 0, "no stream");
        });
        for (int code : new int[]{200, 204, 403, 404, 416, 500}) check("HTTP " + code + " rejected", () -> {
            router = c -> { Spec s = new Spec(); s.code = code; return s; };
            expect(IOException.class, code == 200 ? "Range" : "HTTP " + code, () -> new OnlineMediaSource(URL0));
            equal(last().streamCalls, 0, "refused response body unopened");
        });
    }

    private static void tlsRetryChecks() {
        check("TLS protocol read failure retries the full initial range on a fresh connection", () -> {
            router = c -> {
                require(connections.size() <= 2, "only one TLS retry");
                requestSettings(c, "bytes=0-65535");
                Spec spec = valid(c, WINDOW + 73L);
                if (connections.size() == 1) {
                    spec.chunk = 17; spec.failAt = 17;
                    spec.readFailure = new SSLProtocolException("first initial TLS read failure");
                    spec.bytes = p -> mediaByte(p) ^ 0x5a;
                } else {
                    FakeConnection failed = connections.get(0);
                    require(c != failed, "retry uses a new connection object");
                    equal(c.getURL().toExternalForm(), URL0, "retry restarts at the original signed URL");
                    equal(failed.body.position, 17, "failure follows a partial initial body");
                    require(c.getRequestProperties().equals(failed.getRequestProperties()), "retry preserves every request header");
                    released(failed);
                    spec.chunk = 997;
                }
                return spec;
            };
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                equal(source.getSize(), WINDOW + 73L, "retry publishes validated total size");
                equal(connections.size(), 2, "exactly one fresh retry");
                equal(last().body.position, WINDOW, "retry consumes the whole initial range");
                byte[] bytes = new byte[WINDOW + 2]; Arrays.fill(bytes, (byte) 0x55);
                equal(source.readAt(0, bytes, 1, WINDOW), WINDOW, "complete recovered cache is readable");
                data(bytes, 1, 0, WINDOW);
                equal(bytes[0], 0x55, "caller prefix unchanged");
                equal(bytes[bytes.length - 1], 0x55, "caller suffix unchanged");
                equal(connections.size(), 2, "complete retry is cached");
                released(last());
            }
        });
        check("TLS retry rereads the identical complete short seek range before publishing", () -> {
            long total = WINDOW + 113L;
            long start = WINDOW + 7L;
            String range = "bytes=" + WINDOW + "-" + (total - 1);
            byte[] bytes = new byte[108]; Arrays.fill(bytes, (byte) 0x55);
            router = c -> {
                require(connections.size() <= 3, "one refill retry only");
                Spec spec = valid(c, total);
                if (connections.size() == 1) return spec;
                requestSettings(c, range);
                if (connections.size() == 2) {
                    spec.chunk = 23; spec.failAt = 23;
                    spec.readFailure = new SSLProtocolException("first seek TLS read failure");
                    spec.bytes = p -> mediaByte(p) ^ 0x5a;
                } else {
                    FakeConnection failed = connections.get(1);
                    require(c != failed, "seek retry uses a fresh connection");
                    equal(failed.body.position, 23, "first seek attempt read a partial prefix");
                    require(c.getRequestProperties().equals(failed.getRequestProperties()), "seek retry preserves all headers");
                    unchanged(bytes, 0x55, "failed half-window was not copied to the caller");
                    released(failed);
                    spec.chunk = 11;
                }
                return spec;
            };
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                equal(source.readAt(start, bytes, 1, 106), 106, "short final seek completes after retry");
                data(bytes, 1, start, 106);
                equal(bytes[0], 0x55, "seek caller prefix unchanged");
                equal(bytes[107], 0x55, "seek caller suffix unchanged");
                equal(connections.size(), 3, "initial range plus two seek attempts");
                equal(last().body.position, 113, "retry consumes the complete aligned final page, not just the caller suffix");
                equal(last().spec.start, WINDOW, "retry starts at the aligned page, not the failed offset");
                equal(source.getSize(), total, "total size stays stable");
                released(last());
            }
        });
        check("TLS retry allowance resets for each independent range", () -> {
            Map<String, Integer> attempts = new LinkedHashMap<>();
            router = c -> {
                String range = c.getRequestProperty("Range");
                int attempt = attempts.getOrDefault(range, 0) + 1;
                attempts.put(range, attempt);
                Spec spec = valid(c, 3L * WINDOW);
                if (spec.start != 0) {
                    require(attempt <= 2, "each range has at most two attempts");
                    requestSettings(c, "bytes=" + spec.start + "-" + (spec.start + WINDOW - 1));
                    if (attempt == 1) {
                        spec.chunk = 31; spec.failAt = 31;
                        spec.readFailure = new SSLProtocolException("first TLS failure for range " + range);
                    } else released(connections.get(connections.size() - 2));
                }
                return spec;
            };
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                byte[] bytes = new byte[64];
                for (long start : new long[]{WINDOW, 2L * WINDOW}) {
                    equal(source.readAt(start, bytes, 0, bytes.length), bytes.length, "later range can retry once");
                    data(bytes, 0, start, bytes.length);
                }
                equal(connections.size(), 5, "both independent refills get one retry");
            }
        });
        check("second initial SSLProtocolException propagates and stops without a third attempt", () -> {
            SSLProtocolException second = new SSLProtocolException("second initial TLS read failure");
            router = c -> {
                require(connections.size() <= 2, "no third initial range attempt");
                requestSettings(c, "bytes=0-65535");
                if (connections.size() == 2) released(connections.get(0));
                Spec spec = valid(c, 100); spec.chunk = 17; spec.failAt = 17;
                spec.readFailure = connections.size() == 1 ? new SSLProtocolException("first initial TLS read failure") : second;
                return spec;
            };
            require(expect(SSLProtocolException.class, "second initial", () -> new OnlineMediaSource(URL0)) == second,
                    "the exact second TLS failure propagates");
            equal(connections.size(), 2, "two failed initial attempts, no third");
            for (FakeConnection c : connections) { equal(c.body.position, 17, "both failures follow partial reads"); released(c); }
        });
        check("second refill SSLProtocolException stops and leaves no partial cached window", () -> {
            SSLProtocolException second = new SSLProtocolException("second refill TLS read failure");
            byte[] bytes = new byte[64]; Arrays.fill(bytes, (byte) 0x55);
            router = c -> {
                require(connections.size() <= 3, "no third refill attempt in one readAt");
                Spec spec = valid(c, 3L * WINDOW);
                if (connections.size() > 1) {
                    requestSettings(c, "bytes=65536-131071");
                    if (connections.size() == 3) released(connections.get(1));
                    spec.chunk = 19; spec.failAt = 19;
                    spec.bytes = p -> mediaByte(p) ^ 0x5a;
                    spec.readFailure = connections.size() == 2 ? new SSLProtocolException("first refill TLS read failure") : second;
                }
                return spec;
            };
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                require(expect(SSLProtocolException.class, "second refill", () -> source.readAt(WINDOW, bytes, 0, 64)) == second,
                        "second refill failure propagates unchanged");
                equal(connections.size(), 3, "readAt stops at the second failed refill");
                unchanged(bytes, 0x55, "failed refill does not modify the caller buffer");
                equal(source.getSize(), 3L * WINDOW, "previously validated total is retained");
                released(connections.get(1)); released(connections.get(2));
                regular(3L * WINDOW);
                equal(source.readAt(WINDOW + 5L, bytes, 0, bytes.length), bytes.length, "later explicit read loads a new complete window");
                equal(connections.size(), 4, "failed half-window is never reused");
                equal(last().getRequestProperty("Range"), "bytes=65536-131071", "recovery reloads the complete aligned page");
                data(bytes, 0, WINDOW + 5L, bytes.length);
            }
        });
        for (boolean responseFailure : new boolean[]{false, true}) {
            IOException[] excluded = {new SSLHandshakeException("fake handshake protocol failure"),
                    new SSLPeerUnverifiedException("fake peer protocol failure"), new SSLException("fake generic TLS protocol failure")};
            for (IOException failure : excluded) check(failure.getClass().getSimpleName()
                    + (responseFailure ? " during response" : " during read") + " is never retried", () -> {
                router = c -> {
                    if (responseFailure) throw failure;
                    Spec spec = valid(c, 100); spec.chunk = 17; spec.failAt = 17; spec.readFailure = failure;
                    return spec;
                };
                require(expect(failure.getClass(), "protocol", () -> new OnlineMediaSource(URL0)) == failure,
                        "excluded exception type propagates unchanged");
                equal(connections.size(), 1, "only SSLProtocolException is retryable, regardless of message text");
                equal(last().streamCalls, responseFailure ? 0 : 1, "body is acquired only for read failure");
                if (!responseFailure) equal(last().body.position, 17, "excluded failure follows partial body bytes");
                released(last());
            });
        }
        for (boolean interrupt : new boolean[]{false, true}) check((interrupt ? "interruption" : "supplier cancellation")
                + " at TLS failure prevents retry", () -> {
            AtomicBoolean stop = new AtomicBoolean();
            router = c -> {
                Spec spec = valid(c, 100); spec.chunk = 17; spec.failAt = 17;
                spec.readFailure = new SSLProtocolException("TLS read failed while cancelled");
                spec.beforeReadFailure = () -> { if (interrupt) Thread.currentThread().interrupt(); else stop.set(true); };
                return spec;
            };
            expect(IOException.class, "取消", () -> new OnlineMediaSource(URL0, stop::get));
            equal(connections.size(), 1, "cancelled TLS failure does not open a retry connection");
            equal(last().body.position, 17, "cancellation coincides with a real partial-read TLS failure");
            released(last());
        });
        for (boolean lazy : new boolean[]{false, true}) check("cancel-induced SSLProtocolException during "
                + (lazy ? "first lazy open" : "refill") + " never retries", () -> {
            router = c -> {
                Spec spec = valid(c, 2L * WINDOW);
                spec.block = lazy || connections.size() > 1;
                if (spec.block) spec.readFailure = new SSLProtocolException("TLS read released by cancel disconnect");
                return spec;
            };
            OnlineMediaSource source = lazy ? unopened(() -> false) : new OnlineMediaSource(URL0);
            try {
                Throwable failure = blockedRead(source, () -> {
                    if (lazy) open(source); else source.readAt(WINDOW, new byte[4], 0, 4);
                }, true);
                require(!(failure instanceof SSLProtocolException), "cancellation takes precedence over its resulting TLS exception");
                require(failure.getMessage().contains("关闭"), "explicit cancellation reports the closed source");
                equal(connections.size(), lazy ? 1 : 2, "disconnect-induced TLS failure opens no retry connection");
                equal(last().body.closeCalls, 1, "cancelled reader closes the stream once");
                require(!last().body.closedWhileReading, "cancel does not close a stream while it is reading");
            } finally { source.close(); }
        });
        tlsRetryValidationChecks();
    }

    private static void tlsRetryValidationChecks() {
        String[][] invalid = {{"HTTP 200", "Range", "headers"}, {"Content-Type", "非 MP4", "headers"},
                {"Content-Encoding", "identity", "headers"}, {"Content-Range", "范围", "headers"},
                {"Content-Length", "Content-Length", "headers"}, {"HTML payload", "网页", "body"},
                {"MP4 ftyp", "ftyp", "body"}, {"truncated payload", "截短", "body"},
                {"zero transport read", "有效数据", "body"}};
        for (String[] item : invalid) check("TLS retry revalidates " + item[0] + " and never retries its rejection", () -> {
            router = c -> {
                require(connections.size() <= 2, "validation rejection must not trigger a third attempt");
                requestSettings(c, "bytes=0-65535");
                Spec spec = valid(c, 100);
                if (connections.size() == 1) {
                    spec.chunk = 17; spec.failAt = 17;
                    spec.readFailure = new SSLProtocolException("first TLS read failure before retry validation");
                    return spec;
                }
                released(connections.get(0));
                switch (item[0]) {
                    case "HTTP 200": spec.code = 200; break;
                    case "Content-Type": spec.header("Content-Type", "text/html"); break;
                    case "Content-Encoding": spec.header("Content-Encoding", "gzip"); break;
                    case "Content-Range": spec.header("Content-Range", "bytes 1-99/100"); break;
                    case "Content-Length": spec.header("Content-Length", "99"); break;
                    case "HTML payload": spec.bytes = prefix("<html>retry is a webpage".getBytes(StandardCharsets.US_ASCII)); break;
                    case "MP4 ftyp": {
                        byte[] head = box(24, "ftyp", 0); head[3] = 4;
                        spec.bytes = prefix(head); break;
                    }
                    case "truncated payload": spec.truncateAt = 17; break;
                    case "zero transport read": spec.zeroAt = 0; break;
                    default: throw new AssertionError("unrecognized retry validation case " + item[0]);
                }
                return spec;
            };
            Throwable failure = expect(IOException.class, item[1], () -> new OnlineMediaSource(URL0));
            require(!(failure instanceof SSLProtocolException), "retry validation failure is preserved");
            equal(connections.size(), 2, "exactly one TLS retry then validation stops");
            equal(last().streamCalls, item[2].equals("headers") ? 0 : 1, "retry retains header-before-body validation order");
            released(connections.get(0)); released(last());
        });
        check("TLS refill retry revalidates the previously published total before opening its body", () -> {
            router = c -> {
                require(connections.size() <= 3, "changed total never causes a third refill attempt");
                Spec spec = valid(c, connections.size() == 3 ? 3L * WINDOW + 1 : 3L * WINDOW);
                if (connections.size() > 1) requestSettings(c, "bytes=65536-131071");
                if (connections.size() == 2) {
                    spec.chunk = 17; spec.failAt = 17;
                    spec.readFailure = new SSLProtocolException("first refill TLS failure before total changes");
                } else if (connections.size() == 3) released(connections.get(1));
                return spec;
            };
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                byte[] bytes = new byte[32]; Arrays.fill(bytes, (byte) 0x55);
                expect(IOException.class, "总长度", () -> source.readAt(WINDOW, bytes, 0, bytes.length));
                equal(connections.size(), 3, "initial range and two refill attempts only");
                equal(last().streamCalls, 0, "retry with changed total is rejected before body acquisition");
                equal(source.getSize(), 3L * WINDOW, "invalid retry total was not published");
                unchanged(bytes, 0x55, "invalid retry did not publish body bytes");
                released(last());
            }
        });
        check("TLS retry restarts the redirect chain with all headers and a guard at every hop", () -> {
            String target = "https://cdn.test/video?sig=a%2Bb%2Fc%3D&x=%252F";
            router = c -> {
                require(connections.size() <= 4, "only two complete redirect chains");
                requestSettings(c, "bytes=0-65535");
                if (connections.size() > 1) released(connections.get(connections.size() - 2));
                if (c.getURL().getHost().equals("media.test")) return redirect(302, target);
                equal(c.getURL().toExternalForm(), target, "retry preserves signed redirect URL");
                Spec spec = valid(c, 100);
                if (connections.size() == 2) {
                    spec.chunk = 17; spec.failAt = 17;
                    spec.readFailure = new SSLProtocolException("TLS failure after redirect");
                }
                return spec;
            };
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                equal(source.getSize(), 100, "redirected retry loads a valid window");
                equal(connections.size(), 4, "both attempts include the guarded redirect");
                equal(connections.get(2).getURL().toExternalForm(), URL0, "TLS retry starts at the original URL");
                equal(connections.get(0).streamCalls, 0, "first redirect body remains unopened");
                equal(connections.get(2).streamCalls, 0, "retry redirect body remains unopened");
                require(connections.get(0).getRequestProperties().equals(connections.get(2).getRequestProperties()),
                        "original-URL retry retains all headers");
                require(connections.get(1).getRequestProperties().equals(connections.get(3).getRequestProperties()),
                        "redirected retry retains all headers");
                byte[] bytes = new byte[100]; equal(source.readAt(0, bytes, 0, bytes.length), bytes.length, "redirected recovered data");
                data(bytes, 0, 0, bytes.length);
            }
        });
        check("TLS retry repeats the public URL guard and stops before opening a denied host", () -> {
            router = c -> {
                Spec spec = valid(c, 100); spec.chunk = 17; spec.failAt = 17;
                spec.readFailure = new SSLProtocolException("TLS failure before guard denial");
                spec.beforeReadFailure = () -> DouyinExtractor.deniedHost = "media.test";
                return spec;
            };
            expect(IOException.class, "guard denied", () -> new OnlineMediaSource(URL0));
            equal(connections.size(), 1, "retry rechecks the guard before creating another connection");
            equal(Collections.frequency(DouyinExtractor.events, "guard:" + URL0), 2, "both initial and retry URL are guarded");
            released(last());
        });
    }

    private static void payloadChecks() {
        for (String type : new String[]{"text/plain", "text/html; charset=utf-8", "application/json", "application/xml",
                "application/vnd.apple.mpegurl", "multipart/byteranges"}) check("non-MP4 Content-Type rejected: " + type, () -> {
            router = c -> valid(c, 100).header("Content-Type", type);
            expect(IOException.class, "非 MP4", () -> new OnlineMediaSource(URL0)); equal(last().streamCalls, 0, "header rejection before body");
        });
        check("compressed bytes rejected", () -> {
            router = c -> valid(c, 100).header("Content-Encoding", "gzip");
            expect(IOException.class, "identity", () -> new OnlineMediaSource(URL0)); equal(last().streamCalls, 0, "encoded body unopened");
        });
        check("identity encoding case and absent content type accepted", () -> {
            router = c -> valid(c, 100).header("Content-Encoding", " IdEnTiTy ").header("Content-Type", null);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) { equal(source.getSize(), 100, "size"); }
        });
        for (String html : new String[]{"<!doctype html>", " \r\n<HTML>", "<head>", "<body>", "<?xml version='1.0'?>", "\u00ef\u00bb\u00bf<html>"})
            check("HTML/XML sniff: " + html.replace("\r", "").replace("\n", ""), () -> {
                router = c -> { Spec s = valid(c, 100); s.bytes = prefix(html.getBytes(StandardCharsets.ISO_8859_1)); return s; };
                expect(IOException.class, "网页", () -> new OnlineMediaSource(URL0));
            });
        check("HTML sniff also guards nonzero refill", () -> {
            router = c -> {
                Spec s = valid(c, 2L * WINDOW);
                if (connections.size() > 1) {
                    byte[] text = " <HTML>".getBytes(StandardCharsets.US_ASCII);
                    long start = s.start; s.bytes = p -> p - start < text.length ? text[(int) (p - start)] & 255 : 32;
                }
                return s;
            };
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                expect(IOException.class, "网页", () -> source.readAt(WINDOW, new byte[1], 0, 1));
            }
        });
        for (int size : new int[]{4, 8, 12, 15, 17, 25, 101}) check("invalid ftyp box size " + size, () -> {
            byte[] head = box(24, "ftyp", 0);
            head[0] = (byte) (size >>> 24); head[1] = (byte) (size >>> 16); head[2] = (byte) (size >>> 8); head[3] = (byte) size;
            router = c -> { Spec s = valid(c, 100); s.bytes = prefix(head); return s; };
            expect(IOException.class, "ftyp", () -> new OnlineMediaSource(URL0));
        });
        check("too-short MP4 response rejected", () -> {
            regular(7); expect(IOException.class, "ftyp", () -> new OnlineMediaSource(URL0));
        });
        check("ftyp text inside payload is not a box", () -> {
            byte[] head = box(40, "mdat", 0); System.arraycopy("ftyp".getBytes(StandardCharsets.US_ASCII), 0, head, 12, 4);
            router = c -> { Spec s = valid(c, 40); s.bytes = prefix(head); return s; };
            expect(IOException.class, "ftyp", () -> new OnlineMediaSource(URL0));
        });
        check("valid leading box before ftyp", () -> {
            byte[] head = new byte[40]; System.arraycopy(box(16, "free", 0), 0, head, 0, 16);
            System.arraycopy(box(24, "ftyp", 0), 0, head, 16, 24);
            router = c -> { Spec s = valid(c, 100); s.bytes = prefix(head); return s; };
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) { equal(source.getSize(), 100, "size"); }
        });
        check("valid extended-size ftyp box", () -> {
            byte[] head = box(32, "ftyp", 0); head[3] = 1; head[15] = 32;
            router = c -> { Spec s = valid(c, 100); s.bytes = prefix(head); return s; };
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) { equal(source.getSize(), 100, "size"); }
        });
        check("overflowing extended-size ftyp rejected", () -> {
            byte[] head = box(32, "ftyp", 0); head[3] = 1; head[11] = 1; head[15] = 32;
            router = c -> { Spec s = valid(c, 100); s.bytes = prefix(head); return s; };
            expect(IOException.class, "ftyp", () -> new OnlineMediaSource(URL0));
        });
        check("truncated extended-size ftyp rejected", () -> {
            byte[] head = box(12, "ftyp", 0); head[3] = 1;
            router = c -> { Spec s = valid(c, 12); s.bytes = prefix(head); return s; };
            expect(IOException.class, "ftyp", () -> new OnlineMediaSource(URL0));
        });
        check("zero-size ftyp extending to total accepted", () -> {
            byte[] head = box(24, "ftyp", 0); head[3] = 0;
            router = c -> { Spec s = valid(c, 24); s.bytes = prefix(head); return s; };
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) { equal(source.getSize(), 24, "size"); }
        });
    }

    private static void redirectChecks() {
        for (int code : new int[]{301, 302, 303, 307, 308}) check("redirect " + code + " guarded and signed relative URL preserved", () -> {
            router = c -> connections.size() == 1 ? redirect(code, "../clip?sig=a%2Bb%2Fc%3D&x=%252F") : valid(c, 100);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                equal(connections.size(), 2, "one redirect");
                equal(last().getURL().toExternalForm(), "https://media.test/clip?sig=a%2Bb%2Fc%3D&x=%252F", "query not decoded");
                equal(last().getRequestProperty("Range"), "bytes=0-65535", "range repeated after redirect");
                equal(connections.get(0).streamCalls, 0, "redirect body never opened");
                equal(source.getSize(), 100, "final content loaded");
            }
        });
        check("each redirect hostname gets its own public guard", () -> {
            router = c -> connections.size() == 1 ? redirect(302, "https://second.test/v")
                    : connections.size() == 2 ? redirect(307, "//third.test/v?key=%2B") : valid(c, 100);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                equal(connections.size(), 3, "three hosts");
                require(DouyinExtractor.events.contains("guard:https://second.test/v"), "second host guarded");
                require(DouyinExtractor.events.contains("guard:https://third.test/v?key=%2B"), "third host guarded");
                equal(source.getSize(), 100, "size");
            }
        });
        check("guard rejection at redirected host prevents opening it", () -> {
            DouyinExtractor.deniedHost = "private.test";
            router = c -> redirect(302, "https://private.test/video");
            expect(IOException.class, "guard denied", () -> new OnlineMediaSource(URL0));
            equal(connections.size(), 1, "forbidden host never opened");
            require(DouyinExtractor.events.contains("guard:https://private.test/video"), "redirect target guarded");
        });
        check("initial guard rejection prevents any opening", () -> {
            DouyinExtractor.deniedHost = "media.test";
            expect(IOException.class, "guard denied", () -> new OnlineMediaSource(URL0)); equal(connections.size(), 0, "no I/O");
        });
        for (String location : new String[]{"http://media.test/video", "https://user:pass@media.test/video", "https://media.test:444/video", "https://bad host/video"})
            check("invalid redirected URL rejected: " + location, () -> {
                router = c -> redirect(302, location);
                expect(IOException.class, null, () -> new OnlineMediaSource(URL0)); equal(connections.size(), 1, "invalid target never opened");
            });
        for (String location : new String[]{"", " ", "<null>"}) check("empty redirect Location rejected: " + location, () -> {
            router = c -> redirect(302, location.equals("<null>") ? null : location);
            expect(IOException.class, "跳转", () -> new OnlineMediaSource(URL0)); equal(connections.size(), 1, "no second connection");
        });
        check("eight redirects allowed", () -> {
            router = c -> connections.size() <= 8 ? redirect(302, "/hop" + connections.size()) : valid(c, 100);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                equal(connections.size(), 9, "eight redirects then content"); equal(source.getSize(), 100, "size");
            }
        });
        check("ninth redirect refused", () -> {
            router = c -> redirect(302, "/hop" + connections.size());
            expect(IOException.class, "跳转", () -> new OnlineMediaSource(URL0)); equal(connections.size(), 9, "bounded hop count");
        });
        check("refill starts at original URL and guards redirected hop again", () -> {
            router = c -> c.getURL().getHost().equals("media.test") ? redirect(302, "https://cdn.test/video?key=%2F") : valid(c, 2L * WINDOW);
            try (OnlineMediaSource source = new OnlineMediaSource(URL0)) {
                equal(source.readAt(WINDOW, new byte[1], 0, 1), 1, "refill"); equal(connections.size(), 4, "two requests per load");
                equal(connections.get(2).getURL().toExternalForm(), URL0, "refill starts original URL");
                equal(connections.get(3).getRequestProperty("Range"), "bytes=65536-131071", "redirect preserves refill range");
            }
        });
    }

    private static OnlineMediaSource unopened(BooleanSupplier cancelled) throws Exception {
        try {
            return (OnlineMediaSource) OnlineMediaSource.class.getDeclaredMethod("unopened", String.class, BooleanSupplier.class)
                    .invoke(null, URL0, cancelled);
        } catch (InvocationTargetException error) {
            if (error.getCause() instanceof Exception) throw (Exception) error.getCause();
            throw error;
        }
    }

    private static void open(OnlineMediaSource source) throws Exception {
        try { OnlineMediaSource.class.getMethod("open").invoke(source); }
        catch (InvocationTargetException error) {
            if (error.getCause() instanceof Exception) throw (Exception) error.getCause();
            throw error;
        }
    }

    private static void lazyOpenChecks() {
        check("unopened performs no I/O and open is idempotent", () -> {
            regular(100);
            try (OnlineMediaSource source = unopened(() -> false)) {
                equal(connections.size(), 0, "unopened has no connection");
                open(source); open(source); equal(connections.size(), 1, "open loads once"); equal(source.getSize(), 100, "opened total size");
            }
        });
        check("getSize lazily opens unopened source", () -> {
            regular(100);
            try (OnlineMediaSource source = unopened(() -> false)) {
                equal(source.getSize(), 100, "lazy total size"); equal(connections.size(), 1, "one lazy request");
            }
        });
        check("readAt lazily opens unopened source", () -> {
            regular(100);
            try (OnlineMediaSource source = unopened(() -> false)) {
                byte[] bytes = new byte[24]; equal(source.readAt(0, bytes, 0, 24), 24, "lazy read"); data(bytes, 0, 0, 24);
                equal(connections.size(), 1, "one lazy request");
            }
        });
        check("close before first open prevents I/O", () -> {
            regular(100); OnlineMediaSource source = unopened(() -> false); source.close();
            expect(IOException.class, "关闭", () -> open(source));
            expect(IOException.class, "关闭", source::getSize); equal(connections.size(), 0, "no connection after close");
        });
        for (boolean cancel : new boolean[]{false, true}) check((cancel ? "cancel" : "close") + " interrupts first blocked lazy open", () -> {
            router = c -> { Spec spec = valid(c, 100); spec.block = true; return spec; };
            OnlineMediaSource source = unopened(() -> false);
            try { blockedRead(source, () -> open(source), cancel); } finally { source.close(); }
        });
    }

    private static String quoted(String text) {
        StringBuilder result = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char value = text.charAt(i);
            if (value == '"' || value == '\\') result.append('\\').append(value);
            else if (value == '\n') result.append("\\n");
            else if (value == '\r') result.append("\\r");
            else if (value < 32) result.append(String.format("\\u%04x", (int) value));
            else result.append(value);
        }
        return result.append('"').toString();
    }
    private static String jsonList(List<String> values) {
        StringBuilder result = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) { if (i > 0) result.append(','); result.append(quoted(values.get(i))); }
        return result.append(']').toString();
    }

    public static void main(String[] args) {
        installFactory();
        basicReads(); cacheBehaviorChecks(); closeAndCancel(); rangeFailures(); tlsRetryChecks(); payloadChecks(); redirectChecks(); lazyOpenChecks();
        System.out.println("{\"suite\":\"OnlineMediaSource\",\"checks\":" + checks + ",\"passed\":" + passed
                + ",\"failed\":" + failures.size() + ",\"assertions\":" + assertions
                + ",\"fake_connections\":" + fakeConnections + ",\"fake_body_bytes\":" + fakeBytes
                + ",\"max_requested_bytes\":" + maxRequestedBytes + ",\"non_https_attempts\":" + nonHttpsAttempts
                + ",\"network_requests\":0,\"video_disk_bytes\":0,\"failures\":" + jsonList(failures)
                + ",\"passed_checks\":" + jsonList(passedNames) + "}");
        if (!failures.isEmpty()) System.exit(1);
    }
}
