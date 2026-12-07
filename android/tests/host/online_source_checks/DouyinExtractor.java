package com.douyinclip.mobile;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Offline seam for OnlineMediaSource's four extractor dependencies.
 * This verifies call order, rejection propagation and cancellation only; it
 * deliberately does not claim to test the production DNS/SSRF implementation.
 */
public final class DouyinExtractor {
    interface Events { }
    interface GuardHook { void run(String url) throws IOException; }
    static final List<String> events = Collections.synchronizedList(new ArrayList<>());
    static volatile GuardHook guardHook;
    static volatile String deniedHost;
    static int cancelCalls;
    private volatile boolean cancelled;

    public DouyinExtractor(Events ignored) { }

    static void reset() {
        events.clear();
        guardHook = null;
        deniedHost = null;
        cancelCalls = 0;
    }

    static String validateMediaUrl(String value) {
        events.add("validate:" + value);
        if (value == null) return null;
        value = value.trim();
        if (value.startsWith("//")) value = "https:" + value;
        for (int i = 0; i < value.length(); i++)
            if (value.charAt(i) <= 32 || value.charAt(i) == 127) return null;
        try {
            URI uri = new URI(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getHost().indexOf('.') < 0 || uri.getRawUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443)) return null;
            return value;
        } catch (Exception ignored) {
            return null;
        }
    }

    void requirePublic(String url) throws IOException {
        events.add("guard:" + url);
        if (cancelled || Thread.currentThread().isInterrupted()) throw new IOException("guard cancelled");
        if (guardHook != null) guardHook.run(url);
        if (deniedHost != null && deniedHost.equals(URI.create(url).getHost()))
            throw new IOException("guard denied host");
    }

    public static Map<String, String> mediaRequestHeaders() {
        Map<String, String> result = new LinkedHashMap<>();
        result.put("User-Agent", "OnlineMediaSource-host-checks");
        result.put("Referer", "https://www.iesdouyin.com/");
        result.put("Accept-Encoding", "identity");
        result.put("Cookie", "");
        return Collections.unmodifiableMap(result);
    }

    public void cancel() {
        cancelled = true;
        cancelCalls++;
    }
}
