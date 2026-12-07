package com.douyinclip.mobile;

import android.media.MediaDataSource;
import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

/** Keeps HTTPS reads off the platform player's native callback threads. */
public final class OnlineMediaDispatcher extends MediaDataSource {
    private final OnlineMediaSource source;
    private final ExecutorService network = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "online-media-network");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean closed;

    public OnlineMediaDispatcher(OnlineMediaSource source) {
        if (source == null) throw new NullPointerException("source");
        this.source = source;
    }

    private <T> T invoke(Callable<T> operation) throws IOException {
        if (closed) throw new IOException("在线视频数据源已关闭。");
        Future<T> pending;
        try { pending = network.submit(operation); }
        catch (RejectedExecutionException error) { throw new IOException("在线视频数据源已关闭。", error); }
        try { return pending.get(); }
        catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            close();
            throw new IOException("已取消在线视频读取。", error);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof IOException) throw (IOException)cause;
            if (cause instanceof RuntimeException) throw (RuntimeException)cause;
            throw new IOException("在线视频读取失败。", cause);
        }
    }

    @Override public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
        return invoke(() -> source.readAt(position, buffer, offset, size));
    }
    @Override public long getSize() throws IOException { return invoke(source::getSize); }
    @Override public void close() {
        closed = true;
        source.close();
        // Queued calls must run and see the closed source so their waiting callers finish.
        network.shutdown();
    }
}
