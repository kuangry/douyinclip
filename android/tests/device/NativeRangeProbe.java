package com.douyinclip.mobile.tests;

import android.app.Instrumentation;
import android.os.Bundle;
import android.os.SystemClock;

import com.douyinclip.mobile.DouyinExtractor;
import com.douyinclip.mobile.OnlineMediaSource;

import java.io.InterruptedIOException;
import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Read-only, real-network diagnostic in the target process; no Activity is started.
 * Register this class in the separate instrumentation APK. Optional argument: share.
 * Only the first two resolved candidates are used. No media bytes or URLs are logged
 * or persisted. getSize() necessarily opens the initial window even for a fresh source.
 */
public final class NativeRangeProbe extends Instrumentation {
    private static final String DEFAULT_SHARE = "7715137957770968511";
    private static final long TOTAL_MS = 75000;
    private static final long WORK_MS = 70000;
    private static final long CLEANUP_RESERVE_MS = 1000;
    private static final int READ_BYTES = 1024;

    private final StringBuilder details = new StringBuilder();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicBoolean timedOut = new AtomicBoolean();
    private final AtomicReference<OnlineMediaSource> active = new AtomicReference<>();
    private final CountDownLatch done = new CountDownLatch(1);
    private final DouyinExtractor extractor = new DouyinExtractor(null);
    private volatile String completion = "RUNNING";
    private volatile int candidateCount;
    private volatile int operationCount;
    private volatile String error = "";
    private Bundle arguments;
    private long started;
    private long workDeadline;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        arguments = args == null ? new Bundle() : new Bundle(args);
        start();
    }

    @Override public void onStart() {
        started = SystemClock.elapsedRealtime();
        workDeadline = started + WORK_MS;
        Thread controller = new Thread(this::control, "NativeRangeProbe-controller");
        controller.setDaemon(true);
        controller.start();
    }

    private void control() {
        Thread worker = new Thread(this::runProbe, "NativeRangeProbe-network");
        worker.setDaemon(true);
        try {
            worker.start();
            if (!awaitUntil(workDeadline)) {
                timedOut.set(true);
                note("TIMEOUT work budget reached; requesting source/extractor cancellation");
                stop(worker);
                awaitUntil(started + TOTAL_MS - CLEANUP_RESERVE_MS);
            }
        } catch (Throwable failure) {
            error = describe(failure);
            completion = "CONTROLLER_ERROR";
            note("controller error=" + error);
            stop(worker);
        } finally {
            Bundle output = new Bundle();
            output.putString("result", "DIAGNOSTIC_COMPLETE");
            output.putString("completion", timedOut.get() ? "TIMED_OUT" : completion);
            output.putBoolean("timedOut", timedOut.get());
            output.putBoolean("workerFinished", done.getCount() == 0);
            output.putInt("candidates", candidateCount);
            output.putInt("operations", operationCount);
            output.putLong("elapsedMs", SystemClock.elapsedRealtime() - started);
            output.putString("error", error);
            synchronized (details) { output.putString("details", details.toString()); }
            output.putString("scope", "Real anonymous resolve and memory-only range reads; first two candidates; no Activity, preferences, account, local-library or disk access");
            finish(-1, output);
        }
    }

    private boolean awaitUntil(long end) throws InterruptedException {
        long remaining = end - SystemClock.elapsedRealtime();
        return done.getCount() == 0 || (remaining > 0 && done.await(remaining, TimeUnit.MILLISECONDS));
    }

    private void stop(Thread worker) {
        cancelled.set(true);
        worker.interrupt();
        // disconnect() is transport code and may itself block. Keep both cancellation
        // requests independent and keep the result controller within the 75s budget.
        OnlineMediaSource source = active.get();
        if (source != null) daemon("NativeRangeProbe-cancel-source", () -> {
            try { source.cancel(); } catch (Throwable failure) { note("cancel source error=" + describe(failure)); }
        });
        daemon("NativeRangeProbe-cancel-extractor", () -> {
            try { extractor.cancel(); } catch (Throwable failure) { note("cancel extractor error=" + describe(failure)); }
        });
    }

    private static void daemon(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }

    private boolean isCancelled() {
        return cancelled.get() || SystemClock.elapsedRealtime() >= workDeadline;
    }

    private void checkBudget() throws InterruptedIOException {
        if (isCancelled() || Thread.currentThread().isInterrupted()) {
            if (SystemClock.elapsedRealtime() >= workDeadline) timedOut.set(true);
            throw new InterruptedIOException("Probe cancelled");
        }
    }

    private void runProbe() {
        try {
            checkBudget();
            long begin = SystemClock.elapsedRealtime();
            DouyinExtractor.VideoInfo info;
            try {
                info = extractor.resolve(arguments.getString("share", DEFAULT_SHARE));
                note("resolve elapsedMs=" + (SystemClock.elapsedRealtime() - begin)
                        + " candidatesAvailable=" + info.urls.size());
            } catch (Throwable failure) {
                note("resolve elapsedMs=" + (SystemClock.elapsedRealtime() - begin)
                        + " error=" + describe(failure));
                throw failure;
            }
            for (int i = 0; i < Math.min(2, info.urls.size()); i++) {
                checkBudget();
                candidateCount++;
                String url = info.urls.get(i);
                String host = host(url);
                long size = sequence(i + 1, url, host);
                checkBudget();
                if (size > 0) freshMidpoint(i + 1, url, host, size);
            }
            completion = "OBSERVATIONS_RECORDED";
        } catch (Throwable failure) {
            error = describe(failure);
            completion = isCancelled() ? "CANCELLED" : "PROBE_ERROR";
            note("probe error=" + error);
        } finally {
            // The I/O worker always owns normal cleanup; the controller can also
            // cancel its published source while a network operation is blocked.
            try {
                OnlineMediaSource source = active.get();
                if (source != null) close(source);
            } finally {
                try { extractor.cancel(); }
                catch (Throwable failure) { note("cleanup extractor error=" + describe(failure)); }
                finally { done.countDown(); }
            }
        }
    }

    private OnlineMediaSource create(String url) throws Exception {
        checkBudget();
        OnlineMediaSource source = OnlineMediaSource.unopened(url, this::isCancelled);
        active.set(source); // Publish before getSize/readAt can start any network I/O.
        return source;
    }

    private long sequence(int candidate, String url, String host) throws Exception {
        OnlineMediaSource source = null;
        long size = -1;
        try {
            source = create(url);
            size = size(candidate, "sequence", host, source);
            if (size <= 0) {
                note("candidate=" + candidate + " mode=sequence host=" + host
                        + " reads=SKIPPED reason=SIZE_UNAVAILABLE");
                return size;
            }
            long[] positions = {0, size / 2, Math.max(0, size - 32768), 0};
            String[] steps = {"zero_first", "midpoint", "tail", "zero_again"};
            for (int i = 0; i < positions.length; i++) {
                checkBudget();
                read(candidate, "sequence", host, steps[i], source, size, positions[i]);
            }
            return size;
        } finally {
            if (source != null) close(source);
        }
    }

    private void freshMidpoint(int candidate, String url, String host, long previousSize) throws Exception {
        OnlineMediaSource source = null;
        try {
            source = create(url);
            // Exactly one explicit readAt on this fresh source. Its internal open
            // still validates/loads position zero, as required by OnlineMediaSource.
            long currentSize = size(candidate, "fresh", host, source);
            if (currentSize > 0) {
                note("candidate=" + candidate + " mode=fresh host=" + host
                        + " sameSize=" + (currentSize == previousSize));
                checkBudget();
                read(candidate, "fresh", host, "midpoint", source, currentSize, currentSize / 2);
            }
        } finally {
            if (source != null) close(source);
        }
    }

    private long size(int candidate, String mode, String host, OnlineMediaSource source) throws Exception {
        checkBudget();
        long begin = SystemClock.elapsedRealtime();
        long total = -1;
        String failure = "none";
        try { total = source.getSize(); }
        catch (Exception problem) { failure = describe(problem); }
        finally {
            record(candidate, mode, host, "getSize", -1, 0, 0, total, begin, failure);
        }
        return total;
    }

    private void read(int candidate, String mode, String host, String step,
                      OnlineMediaSource source, long total, long position) {
        byte[] bytes = new byte[READ_BYTES];
        int count = -1;
        String failure = "none";
        long begin = SystemClock.elapsedRealtime();
        try { count = source.readAt(position, bytes, 0, bytes.length); }
        catch (Exception problem) { failure = describe(problem); }
        finally {
            Arrays.fill(bytes, (byte) 0);
            record(candidate, mode, host, "readAt_" + step, position, READ_BYTES,
                    count, total, begin, failure);
        }
    }

    private void close(OnlineMediaSource source) {
        try { source.close(); }
        catch (Throwable failure) { note("close source error=" + describe(failure)); }
        finally { active.compareAndSet(source, null); }
    }

    private void record(int candidate, String mode, String host, String operation,
                        long position, int requested, int count, long total,
                        long begin, String failure) {
        operationCount++;
        note("candidate=" + candidate + " mode=" + mode + " host=" + host
                + " operation=" + operation + " position=" + position
                + " requestedBytes=" + requested + " bytes=" + count + " total=" + total
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - begin) + " error=" + failure);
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
        return "unavailable";
    }

    /** Root exception plus at most three causes; never copy free-form messages. */
    private static String describe(Throwable failure) {
        StringBuilder safe = new StringBuilder();
        Throwable current = failure;
        for (int depth = 0; current != null && depth <= 3; depth++) {
            if (depth > 0) safe.append(" <- cause").append(depth).append('=');
            safe.append(current.getClass().getName()).append('[').append(safeMessage(current.getMessage())).append(']');
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
        }
        return safe.toString();
    }

    /** Only fixed diagnostic tokens may leave an exception message. */
    private static String safeMessage(String message) {
        if (message == null || message.length() == 0) return "NO_MESSAGE";
        String upper = message.toUpperCase(Locale.ROOT);
        StringBuilder safe = new StringBuilder();
        String[] ssl = {"BAD_DECRYPT", "DECRYPTION_FAILED_OR_BAD_RECORD_MAC", "BAD_RECORD_MAC",
                "WRONG_VERSION_NUMBER", "HANDSHAKE_FAILURE", "CERTIFICATE_VERIFY_FAILED",
                "SSLV3_ALERT_BAD_RECORD_MAC", "UNEXPECTED_EOF_WHILE_READING"};
        for (String token : ssl) if (upper.contains(token)) token(safe, token);
        if (upper.contains("TIMEOUT") || upper.contains("TIMED OUT")) token(safe, "TIMEOUT");
        if (upper.contains("CANCEL") || message.contains("取消")) token(safe, "CANCELLED");
        if (upper.contains("CONNECTION RESET")) token(safe, "CONNECTION_RESET");
        if (upper.contains("CONNECTION REFUSED")) token(safe, "CONNECTION_REFUSED");
        if (upper.contains("UNEXPECTED END") || upper.contains("END OF STREAM")) token(safe, "UNEXPECTED_EOF");
        if (message.contains("已关闭") || upper.contains("STREAM CLOSED")) token(safe, "CLOSED");
        if (upper.contains("CONTENT-RANGE")) token(safe, "CONTENT_RANGE");
        if (upper.contains("CONTENT-LENGTH")) token(safe, "CONTENT_LENGTH");
        if (message.contains("不支持 Range")) token(safe, "RANGE_UNSUPPORTED");
        if (message.contains("范围或总长度不一致")) token(safe, "RANGE_OR_SIZE_MISMATCH");
        if (message.contains("被截短")) token(safe, "TRUNCATED_RESPONSE");
        if (upper.contains("FTYP")) token(safe, "MP4_HEADER");
        if (upper.contains("HTTP ")) token(safe, "HTTP_STATUS");
        return safe.length() == 0 ? "MESSAGE_REDACTED" : safe.toString();
    }

    private static void token(StringBuilder text, String value) {
        if (text.length() > 0) text.append('|');
        text.append(value);
    }
}
