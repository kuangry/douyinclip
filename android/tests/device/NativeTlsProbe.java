package com.douyinclip.mobile.tests;

import android.app.Instrumentation;
import android.os.Bundle;
import android.os.SystemClock;

import com.douyinclip.mobile.DouyinExtractor;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Anonymous, memory-only TLS comparison; register in the separate instrumentation APK. */
public final class NativeTlsProbe extends Instrumentation {
    private static final int MAX_REQUESTS = 12, TIMEOUT = 15000;
    private int windowBytes = 524288;
    private static final long WORK_MS = 60000, TOTAL_MS = 70000;
    private static final Pattern RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final String[] CHACHA = {
            "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
            "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256"};
    private final DouyinExtractor extractor = new DouyinExtractor(null);
    private final AtomicReference<HttpsURLConnection> active = new AtomicReference<>();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final CountDownLatch done = new CountDownLatch(1);
    private final StringBuilder details = new StringBuilder();
    private Bundle arguments;
    private long started, deadline;
    private volatile int candidates, requests, operations;
    private volatile boolean timedOut;
    private volatile String completion = "RUNNING", error = "NONE", phase = "SETUP";
    private Method validate, requirePublic;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        arguments = args == null ? new Bundle() : new Bundle(args);
        try { windowBytes = Math.max(16384, Math.min(524288,
                Integer.parseInt(arguments.getString("window", "524288")))); }
        catch (NumberFormatException ignored) { windowBytes = 524288; }
        start();
    }

    @Override public void onStart() {
        started = SystemClock.elapsedRealtime();
        deadline = started + WORK_MS;
        daemon("NativeTlsProbe-controller", this::control);
    }

    private void control() {
        Thread worker = new Thread(this::runProbe, "NativeTlsProbe-network");
        worker.setDaemon(true);
        try {
            worker.start();
            if (!await(deadline)) {
                timedOut = true;
                stop(worker);
                await(started + TOTAL_MS - 1000);
            }
        } catch (Throwable failure) {
            error = describe(failure);
            completion = "CONTROLLER_ERROR";
            stop(worker);
        } finally {
            Bundle output = new Bundle();
            output.putString("result", "DIAGNOSTIC_COMPLETE");
            output.putString("completion", timedOut ? "TIMED_OUT" : completion);
            output.putBoolean("timedOut", timedOut);
            output.putBoolean("workerFinished", done.getCount() == 0);
            output.putInt("candidates", candidates);
            output.putInt("requests", requests);
            output.putInt("operations", operations);
            output.putLong("elapsedMs", SystemClock.elapsedRealtime() - started);
            output.putString("error", error);
            synchronized (details) { output.putString("details", details.toString()); }
            output.putString("scope", "Anonymous resolve once; first two candidates; at most 12 media HTTP requests including redirects; no account, cookies or disk; completion is diagnostic only");
            finish(-1, output);
        }
    }

    private boolean await(long end) throws InterruptedException {
        long remaining = end - SystemClock.elapsedRealtime();
        return done.getCount() == 0 || (remaining > 0 && done.await(remaining, TimeUnit.MILLISECONDS));
    }

    private void stop(Thread worker) {
        cancelled.set(true);
        worker.interrupt();
        HttpsURLConnection connection = active.get();
        // Transport cancellation can block; stream close remains owned by the reader.
        if (connection != null) daemon("NativeTlsProbe-cancel-connection", () -> {
            try { connection.disconnect(); } catch (Throwable ignored) { }
        });
        daemon("NativeTlsProbe-cancel-extractor", () -> {
            try { extractor.cancel(); } catch (Throwable ignored) { }
        });
    }

    private static void daemon(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }

    private void check() throws InterruptedIOException {
        if (SystemClock.elapsedRealtime() >= deadline) timedOut = true;
        if (cancelled.get() || timedOut || Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("CANCELLED");
    }

    private void runProbe() {
        byte[] scratch = new byte[16384];
        try {
            check();
            validate = DouyinExtractor.class.getDeclaredMethod("validateMediaUrl", String.class);
            requirePublic = DouyinExtractor.class.getDeclaredMethod("requirePublic", String.class);
            validate.setAccessible(true);
            requirePublic.setAccessible(true);
            long begin = SystemClock.elapsedRealtime();
            phase = "RESOLVE";
            DouyinExtractor.VideoInfo info = extractor.resolve(arguments.getString("share", "7715137957770968511"));
            phase = "TLS_COMPARISON";
            candidates = Math.min(2, info.urls.size());
            note("resolve=COMPLETED candidates=" + candidates + " elapsedMs=" + (SystemClock.elapsedRealtime() - begin));
            check();
            Mode[] modes = modes();
            long[] totals = new long[candidates];
            Arrays.fill(totals, -1);
            // All zero ranges first: a mode whose body fails can still supply a validated total.
            for (int step = 0; step < 2; step++) {
                for (int candidate = 0; candidate < candidates; candidate++) {
                    for (Mode mode : modes) {
                        check();
                        long position = step == 0 ? 0 : totals[candidate] / 2;
                        if (mode.factory == null || (step == 1 && totals[candidate] <= 0)) {
                            record(candidate + 1, mode.name, host(info.urls.get(candidate)), step,
                                    -1, "UNAVAILABLE", totals[candidate], 0, SystemClock.elapsedRealtime(),
                                    mode.factory == null ? "UNSUPPORTED" : "TOTAL_UNAVAILABLE", false);
                            continue;
                        }
                        if (requests >= MAX_REQUESTS) { completion = "REQUEST_LIMIT_REACHED"; return; }
                        totals[candidate] = read(candidate + 1, mode, info.urls.get(candidate), step,
                                position, totals[candidate], scratch);
                    }
                }
            }
            completion = "OBSERVATIONS_RECORDED";
        } catch (Throwable failure) {
            error = describe(failure);
            completion = cancelled.get() || timedOut ? "CANCELLED" : "PROBE_ERROR";
            note("probe phase=" + phase + " error=" + error);
            if ("RESOLVE".equals(phase) && !cancelled.get() && !timedOut) diagnoseResolve();
            for (StackTraceElement frame : failure.getStackTrace()) {
                if (frame.getClassName().startsWith("com.douyinclip."))
                    note("at=" + frame.getClassName() + "." + frame.getMethodName() + ":" + frame.getLineNumber());
            }
        } finally {
            Arrays.fill(scratch, (byte) 0);
            try { extractor.cancel(); }
            catch (Throwable failure) { note("cleanup error=" + describe(failure)); }
            finally { done.countDown(); }
        }
    }

    private void diagnoseResolve() {
        String[] pages = {"https://www.iesdouyin.com/web/api/v2/aweme/slidesinfo/?reflow_source=reflow_page&aweme_ids=%5B7715137957770968511%5D", "https://www.iesdouyin.com/share/video/7715137957770968511/"};
        try {
            Method page = DouyinExtractor.class.getDeclaredMethod("page", String.class);
            page.setAccessible(true);
            for (int i = 0; i < pages.length; i++) {
                check();
                try { invoke(page, extractor, pages[i]); note("resolve-page=" + i + " result=RECEIVED"); }
                catch (Throwable problem) {
                    note("resolve-page=" + i + " error=" + describe(problem));
                    for (Throwable cause = problem; cause != null; cause = cause.getCause()) {
                        String message = cause.getMessage();
                        String marker = message != null && message.contains("域名") ? "DNS" : message != null && message.contains("公网") ? "ADDRESS_POLICY" : "UNCLASSIFIED";
                        note("cause-class=" + cause.getClass().getSimpleName() + " marker=" + marker);
                        if (cause instanceof java.net.UnknownHostException && message != null)
                            note("dns-detail=" + message.replaceAll("[\\r\\n]", " "));
                        for (StackTraceElement frame : cause.getStackTrace()) if (frame.getClassName().startsWith("com.douyinclip.")) note("cause-at=" + frame.getClassName() + "." + frame.getMethodName() + ":" + frame.getLineNumber());
                    }
                }
            }
        } catch (Throwable problem) { note("resolve-diagnostic=" + describe(problem)); }
    }

    private Mode[] modes() throws IOException {
        SSLSocketFactory defaults = HttpsURLConnection.getDefaultSSLSocketFactory();
        SSLSocketFactory tls12 = null, chacha = null;
        // A local, unconnected socket checks capabilities without a handshake or DNS.
        try (Socket socket = defaults.createSocket()) {
            if (socket instanceof SSLSocket) {
                SSLSocket ssl = (SSLSocket) socket;
                if (Arrays.asList(ssl.getSupportedProtocols()).contains("TLSv1.2")) {
                    ssl.setEnabledProtocols(new String[]{"TLSv1.2"});
                    tls12 = new RestrictedFactory(defaults, null);
                    List<String> supported = Arrays.asList(ssl.getSupportedCipherSuites());
                    List<String> selected = new ArrayList<>();
                    for (String cipher : CHACHA) if (supported.contains(cipher)) selected.add(cipher);
                    if (!selected.isEmpty()) {
                        String[] ciphers = selected.toArray(new String[0]);
                        ssl.setEnabledCipherSuites(ciphers);
                        chacha = new RestrictedFactory(defaults, ciphers);
                    }
                }
            }
        } catch (IOException | IllegalArgumentException | UnsupportedOperationException unsupported) {
            note("capability error=UNSUPPORTED");
        }
        if (tls12 == null) note("mode=TLS12_DEFAULT_CIPHERS error=UNSUPPORTED");
        if (chacha == null) note("mode=TLS12_CHACHA20 error=UNSUPPORTED");
        return new Mode[]{new Mode("DEFAULT", defaults), new Mode("TLS12_DEFAULT_CIPHERS", tls12),
                new Mode("TLS12_CHACHA20", chacha)};
    }

    private long read(int candidate, Mode mode, String initial, int step, long position,
                      long knownTotal, byte[] scratch) {
        long begin = SystemClock.elapsedRealtime(), total = knownTotal;
        int code = -1, bytes = 0;
        String current = initial, targetHost = host(initial), cipher = "UNAVAILABLE", failure = "NONE";
        boolean complete = false;
        long requestedEnd = position + windowBytes - 1;
        try {
            for (int hop = 0; hop <= 8; hop++) {
                check();
                if (requests >= MAX_REQUESTS) throw new IOException("REQUEST_LIMIT");
                code = -1;
                cipher = "UNAVAILABLE";
                String valid = (String) invoke(validate, null, current);
                if (valid == null) throw new IOException("URL_REJECTED");
                current = valid;
                invoke(requirePublic, extractor, current);
                check();
                targetHost = host(current);
                if (requests >= MAX_REQUESTS) throw new IOException("REQUEST_LIMIT");
                HttpsURLConnection connection = (HttpsURLConnection) new URL(current).openConnection();
                InputStream input = null;
                active.set(connection);
                try {
                    check();
                    connection.setSSLSocketFactory(mode.factory);
                    connection.setInstanceFollowRedirects(false);
                    connection.setConnectTimeout(TIMEOUT);
                    connection.setReadTimeout(TIMEOUT);
                    connection.setUseCaches(false);
                    for (Map.Entry<String, String> header : DouyinExtractor.mediaRequestHeaders().entrySet())
                        connection.setRequestProperty(header.getKey(), header.getValue());
                    connection.setRequestProperty("Connection", "close");
                    connection.setRequestProperty("Range", "bytes=" + position + "-" + requestedEnd);
                    check();
                    requests++; // Every redirect counts against the global media request cap.
                    code = connection.getResponseCode();
                    cipher = cipher(connection);
                    check();
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        String location = connection.getHeaderField("Location");
                        if (location == null || location.trim().isEmpty() || hop == 8)
                            throw new IOException("REDIRECT_LIMIT");
                        current = new URL(new URL(current), location).toExternalForm();
                        continue;
                    }
                    if (code != 206) throw new IOException("HTTP_STATUS");
                    String encoding = connection.getHeaderField("Content-Encoding");
                    if (encoding != null && !"identity".equalsIgnoreCase(encoding.trim()))
                        throw new IOException("CONTENT_ENCODING");
                    String header = connection.getHeaderField("Content-Range");
                    Matcher range = RANGE.matcher(header == null ? "" : header.trim());
                    if (!range.matches()) throw new IOException("CONTENT_RANGE");
                    long start = Long.parseLong(range.group(1)), end = Long.parseLong(range.group(2));
                    long advertisedTotal = Long.parseLong(range.group(3));
                    if (advertisedTotal <= 0 || start != position || end < start
                            || end != Math.min(requestedEnd, advertisedTotal - 1)
                            || (knownTotal > 0 && advertisedTotal != knownTotal))
                        throw new IOException("RANGE_OR_SIZE_MISMATCH");
                    int expected = (int) (end - start + 1);
                    String length = connection.getHeaderField("Content-Length");
                    if (length != null && Long.parseLong(length.trim()) != expected)
                        throw new IOException("CONTENT_LENGTH");
                    total = advertisedTotal;
                    input = connection.getInputStream();
                    while (bytes < expected) {
                        check();
                        int count = input.read(scratch, 0, Math.min(scratch.length, expected - bytes));
                        if (count < 0) throw new IOException("TRUNCATED_RESPONSE");
                        if (count == 0) throw new IOException("EMPTY_READ");
                        bytes += count;
                    }
                    check();
                    complete = true;
                    break; // The validated length completes the response; never wait for EOF.
                } finally {
                    // Only this I/O worker owns stream close, even after controller cancellation.
                    try { connection.disconnect(); }
                    catch (Throwable cleanup) { note("cleanup error=" + describe(cleanup)); }
                    finally {
                        try { if (input != null) input.close(); }
                        catch (Throwable cleanup) { note("cleanup error=" + describe(cleanup)); }
                        finally { active.compareAndSet(connection, null); }
                    }
                }
            }
        } catch (Throwable problem) {
            complete = false;
            failure = describe(problem);
        } finally {
            Arrays.fill(scratch, (byte) 0);
            record(candidate, mode.name, targetHost, step, code, cipher, total, bytes, begin, failure, complete);
        }
        return total;
    }

    private static Object invoke(Method method, Object owner, String value) throws Exception {
        try { return method.invoke(owner, value); }
        catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw failure;
        }
    }

    private static String cipher(HttpsURLConnection connection) {
        try {
            String value = connection.getCipherSuite();
            if (value != null && value.matches("[A-Z0-9_]{1,128}")) return value;
        } catch (RuntimeException ignored) { }
        return "UNAVAILABLE";
    }

    private void record(int candidate, String mode, String host, int step, int code, String cipher,
                        long total, int bytes, long begin, String failure, boolean complete) {
        operations++;
        note("candidate=" + candidate + " mode=" + mode + " host=" + host
                + " range=" + (step == 0 ? "ZERO" : "MIDPOINT") + " code=" + code
                + " cipher=" + cipher + " total=" + total + " bytes=" + bytes
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - begin)
                + " completed=" + complete + " error=" + failure);
    }

    private void note(String text) {
        synchronized (details) { details.append(text).append('\n'); }
    }

    private static String host(String url) {
        try {
            String value = new URI(url).getHost();
            if (value != null && value.length() <= 253 && value.matches("[A-Za-z0-9.-]+"))
                return value.toLowerCase(Locale.ROOT);
        } catch (Exception ignored) { }
        return "UNAVAILABLE";
    }

    /** Only fixed markers are emitted; exception messages, URLs and headers never escape. */
    private static String describe(Throwable failure) {
        StringBuilder safe = new StringBuilder();
        for (int depth = 0; failure != null && depth < 4; depth++) {
            if (depth > 0) safe.append("|CAUSE=");
            safe.append(failure instanceof SSLException ? "SSL_ERROR"
                    : failure instanceof InterruptedIOException ? "INTERRUPTED_IO"
                    : failure instanceof IOException ? "IO_ERROR"
                    : failure instanceof ReflectiveOperationException ? "REFLECTION_ERROR"
                    : failure instanceof IllegalArgumentException ? "INVALID_ARGUMENT" : "OTHER_ERROR");
            String message = failure.getMessage();
            String upper = message == null ? "" : message.toUpperCase(Locale.ROOT);
            String[] markers = {"BAD_DECRYPT", "DECRYPTION_FAILED_OR_BAD_RECORD_MAC", "BAD_RECORD_MAC",
                    "WRONG_VERSION_NUMBER", "HANDSHAKE_FAILURE", "CERTIFICATE_VERIFY_FAILED",
                    "UNEXPECTED_EOF_WHILE_READING", "UNSUPPORTED", "CANCELLED", "URL_REJECTED",
                    "REQUEST_LIMIT", "REDIRECT_LIMIT", "HTTP_STATUS", "CONTENT_ENCODING", "CONTENT_RANGE",
                    "CONTENT_LENGTH", "RANGE_OR_SIZE_MISMATCH", "TRUNCATED_RESPONSE", "EMPTY_READ"};
            for (String marker : markers) if (upper.contains(marker)) safe.append('|').append(marker);
            if (upper.contains("TIMEOUT") || upper.contains("TIMED OUT")) safe.append("|TIMEOUT");
            if (upper.contains("CONNECTION RESET")) safe.append("|CONNECTION_RESET");
            if (upper.contains("CONNECTION REFUSED")) safe.append("|CONNECTION_REFUSED");
            Throwable next = failure.getCause();
            if (next == failure) break;
            failure = next;
        }
        return safe.toString();
    }

    private static final class Mode {
        final String name;
        final SSLSocketFactory factory;
        Mode(String name, SSLSocketFactory factory) { this.name = name; this.factory = factory; }
    }

    /** Wrap the platform factory; its trust manager and connection hostname verifier are unchanged. */
    private static final class RestrictedFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;
        private final String[] ciphers;
        RestrictedFactory(SSLSocketFactory delegate, String[] ciphers) {
            this.delegate = delegate;
            this.ciphers = ciphers == null ? null : ciphers.clone();
        }
        private Socket restrict(Socket socket) throws IOException {
            try {
                if (!(socket instanceof SSLSocket)) throw new IOException("UNSUPPORTED");
                SSLSocket ssl = (SSLSocket) socket;
                ssl.setEnabledProtocols(new String[]{"TLSv1.2"});
                if (ciphers != null) ssl.setEnabledCipherSuites(ciphers.clone());
                return socket;
            } catch (IOException | RuntimeException failure) {
                try { socket.close(); } catch (IOException ignored) { }
                throw new IOException("UNSUPPORTED", failure);
            }
        }
        @Override public String[] getDefaultCipherSuites() {
            return ciphers == null ? delegate.getDefaultCipherSuites() : ciphers.clone();
        }
        @Override public String[] getSupportedCipherSuites() {
            return ciphers == null ? delegate.getSupportedCipherSuites() : ciphers.clone();
        }
        @Override public Socket createSocket() throws IOException { return restrict(delegate.createSocket()); }
        @Override public Socket createSocket(Socket socket, String host, int port, boolean close) throws IOException {
            return restrict(delegate.createSocket(socket, host, port, close));
        }
        @Override public Socket createSocket(String host, int port) throws IOException {
            return restrict(delegate.createSocket(host, port));
        }
        @Override public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException {
            return restrict(delegate.createSocket(host, port, local, localPort));
        }
        @Override public Socket createSocket(InetAddress host, int port) throws IOException {
            return restrict(delegate.createSocket(host, port));
        }
        @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) throws IOException {
            return restrict(delegate.createSocket(host, port, local, localPort));
        }
    }
}
