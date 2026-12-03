package com.eurobuddha.salon;

import android.app.Activity;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Web-validation check (matches the official Minima wallet and NFTwallet's WebValidate): a
 * StateNFT token is web-validated when the file at its {@code token.webvalidate} URL contains the
 * token's id — proving whoever set it controls that domain. Result is cached per tokenid and
 * fetched once on a worker thread. Client-side by design (no dependence on a node tokenvalidate
 * command, which some nodes don't expose).
 */
public final class WebValidate {

    private static final ConcurrentHashMap<String, Boolean> CACHE = new ConcurrentHashMap<>();
    private static final Set<String> INFLIGHT = Collections.synchronizedSet(new HashSet<>());
    /** Longest webvalidate URL checked; longer ones count as not validated. */
    static final int MAX_URL_CHARS = 2_048;
    static final int MAX_QUEUED = 32;
    /** Two workers, at most {@link #MAX_QUEUED} waiting. On overflow the OLDEST waiting check
     *  is dropped (and may be asked for again), so a page full of strangers can't grow it. */
    static final ThreadPoolExecutor EXEC = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(MAX_QUEUED), (task, pool) -> {
                if (pool.isShutdown()) return;
                Runnable oldest = pool.getQueue().poll();
                if (oldest instanceof Check) INFLIGHT.remove(((Check) oldest).key);
                pool.execute(task);
            });

    private WebValidate() {}

    /** TRUE validated, FALSE not / failed, null not checked yet. */
    public static Boolean status(String tokenid) { return CACHE.get(norm(tokenid)); }

    private static final class Check implements Runnable {
        final String key; final Runnable body;
        Check(String key, Runnable body) { this.key = key; this.body = body; }
        @Override public void run() { body.run(); }
    }

    /** Kick off a check if we haven't already; runs onDone on the UI thread when a fresh result lands. */
    public static void ensure(final Activity act, final String tokenid,
                              final String webvalidateUrl, final Runnable onDone) {
        final String k = norm(tokenid);
        if (CACHE.containsKey(k)) return;
        if (webvalidateUrl == null || webvalidateUrl.trim().isEmpty() || webvalidateUrl.length() > MAX_URL_CHARS) {
            CACHE.put(k, Boolean.FALSE); return;
        }
        if (!INFLIGHT.add(k)) return;
        EXEC.execute(new Check(k, () -> {
            boolean ok = fetchContains(webvalidateUrl.trim(), tokenid);
            CACHE.put(k, ok);
            INFLIGHT.remove(k);
            if (onDone != null) act.runOnUiThread(() -> { if (!act.isDestroyed()) onDone.run(); });
        }));
    }

    /** True if the page at {@code url} contains the token id. Every redirect hop is host-checked
     *  (ImageLoader.openChecked), the body is capped at 256 KB, and the whole check ends within
     *  20 s even against a host that drips bytes. */
    private static boolean fetchContains(String url, String tokenid) {
        HttpURLConnection c = null;
        java.util.concurrent.ScheduledFuture<?> dog = null;
        try {
            if (!url.startsWith("http")) return false;
            long deadline = System.nanoTime() + 20_000_000_000L;
            c = ImageLoader.openChecked(url, 3, deadline);
            if (c == null || c.getResponseCode() != 200) return false;
            dog = ImageLoader.disconnectAt(c, deadline);
            String body;
            try (InputStream in = c.getInputStream()) {
                body = new String(KeetsLink.read(in, 262_144, deadline), StandardCharsets.UTF_8).toLowerCase(Locale.US);
            }
            String tid = tokenid.toLowerCase(Locale.US);
            String bare = tid.startsWith("0x") ? tid.substring(2) : tid;
            return body.contains(tid) || body.contains(bare);
        } catch (Throwable t) {
            return false;
        } finally {
            if (dog != null) dog.cancel(false);
            if (c != null) c.disconnect();
        }
    }

    private static String norm(String t) {
        if (t == null) return "";
        String s = t.trim().toLowerCase(Locale.US);
        return s.startsWith("0x") ? s.substring(2) : s;
    }
}
