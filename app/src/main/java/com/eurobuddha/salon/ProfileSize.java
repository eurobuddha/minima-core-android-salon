package com.eurobuddha.salon;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

/**
 * The one size limit shared by the profile.json writer (publish) and every reader.
 * Viewers accept at most {@link #MAX_BYTES}; Salon's own publisher refuses to write more,
 * naming the section that is too big and by how much, so the owner removes items
 * (nothing is ever cut or dropped silently). Keets device hosting keeps its own 1 MiB
 * profile limit ({@link KeetsRef#JSON_LIMIT}).
 *
 * <p>Why 4 MiB: per holding the app writes a coinproof (~22,000 hex for a URL-mode collection,
 * ~50,000 for embedded art, up to ~130,000), a signature (~8,400 hex) and up to 120 editions
 * (~70 chars each), so 30,000 to 70,000 chars. 1 MiB held only 15 to 26 holdings, and 4 MiB
 * holds about 60 to 100.
 */
final class ProfileSize {
    static final int MAX_BYTES = 4 * 1024 * 1024;
    /** The first this-many bytes of any profile download are read freely. Past that, a download
     *  needs the single large-download permit, so only one large body is in memory at a time. */
    static final int LARGE_BYTES = 1024 * 1024;
    /** Longest wait for that permit before giving up. */
    static final long LARGE_WAIT_MS = 10_000;
    /** Hard total time for one profile read, connect to last byte. Not final: tests shorten it. */
    static long readBudgetMs = 30_000;
    private static final java.util.concurrent.Semaphore LARGE = new java.util.concurrent.Semaphore(1);
    private static final ThreadLocal<Boolean> HOLDS_LARGE = ThreadLocal.withInitial(() -> false);

    /** The System.nanoTime deadline for a profile read starting now. */
    static long deadline() { return System.nanoTime() + readBudgetMs * 1_000_000L; }

    /** Takes this thread's large-download permit, waiting at most {@link #LARGE_WAIT_MS} or the
     *  time left; false if another large download still holds it. */
    static boolean takeLarge(long deadline) throws java.io.InterruptedIOException {
        if (HOLDS_LARGE.get()) return true;
        long wait = Math.max(0, ImageLoader.leftMs(deadline, LARGE_WAIT_MS));
        try {
            if (!LARGE.tryAcquire(wait, java.util.concurrent.TimeUnit.MILLISECONDS)) return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("profile read stopped");
        }
        HOLDS_LARGE.set(true);
        return true;
    }

    /** A profile body, read until {@code deadline} and at most {@code maxBytes} (never more than
     *  {@link #MAX_BYTES}): the first {@link #LARGE_BYTES} freely, the rest only with the large
     *  permit (see takeLarge). With {@code maxBytes <= LARGE_BYTES} the permit is never taken.
     *  The caller must call {@link #downloadDone()} once the text is parsed. */
    static byte[] read(java.io.InputStream in, long deadline, int maxBytes) throws java.io.IOException {
        if (in == null) throw new java.io.IOException("profile unavailable");
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (Thread.currentThread().isInterrupted() || System.nanoTime() > deadline)
                throw new java.io.InterruptedIOException("profile read timed out");
            if (out.size() + n > Math.min(maxBytes, MAX_BYTES)) throw new java.io.IOException("profile too large");
            if (out.size() + n > LARGE_BYTES && !takeLarge(deadline))
                throw new java.io.IOException("another large profile is loading; try again");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** The read cap for a relay or mesh profile that declares {@code declared} bytes (0 or less:
     *  unknown). A declared size up to {@link #LARGE_BYTES} is held to that, so a host that
     *  under-declares is refused, not served. Anything else needs the large permit first. */
    static int downloadCap(long declared, long deadline, int maxBytes) throws java.io.IOException {
        if (declared > 0 && declared <= LARGE_BYTES) return LARGE_BYTES;
        if (maxBytes <= LARGE_BYTES) throw new java.io.IOException("profile too large for this view");
        if (!takeLarge(deadline)) throw new java.io.IOException("another large profile is loading; try again");
        return MAX_BYTES;
    }

    /** Releases this thread's large-download permit, if it holds one. Safe to call twice. */
    static void downloadDone() {
        if (HOLDS_LARGE.get()) { HOLDS_LARGE.set(false); LARGE.release(); }
    }

    static int limitFor(String hostingType) {
        return Hosting.TYPE_KEETS.equals(hostingType) ? KeetsRef.JSON_LIMIT : MAX_BYTES;
    }

    private static final String[][] SECTIONS = {
            {"nfts", "Holdings", "holdings"}, {"posts", "Posts", "posts"},
            {"gallery", "Gallery", "gallery items"}, {"links", "Links", "links"}};

    /** null if viewers would accept {@code profile} (at most {@code limit} bytes and within
     *  {@link UntrustedJson}'s item limits); otherwise what to remove. */
    static String problem(JSONObject profile, int limit) {
        String text = profile.toString();
        long total = bytes(text);
        if (total <= limit) return UntrustedJson.shallow(text) ? null : tooManyItems(profile);
        long over = total - limit;
        String name = "Your profile text", unit = null; long biggest = 0; int count = 0;
        for (String[] s : SECTIONS) {
            JSONArray a = profile.optJSONArray(s[0]);
            long size = a == null ? 0 : bytes(a.toString());
            if (size > biggest) { biggest = size; name = s[1]; unit = s[2]; count = a.length(); }
        }
        StringBuilder m = new StringBuilder("Not published: your page is ").append(mb(total))
                .append(", over the ").append(mb(limit)).append(" viewers accept by ").append(mb(over)).append(". ")
                .append(name).append(" take ").append(mb(biggest));
        if (unit != null && count > 0) {
            long each = Math.max(1, biggest / count);
            m.append(" (about ").append(mb(each)).append(" each): remove at least ")
                    .append((over + each - 1) / each).append(' ').append(unit).append(", then publish again.");
        } else m.append(": shorten it, then publish again.");
        return m.toString();
    }

    private static String tooManyItems(JSONObject profile) {
        // The section that breaks a limit on its own (e.g. nesting), else the one with the most items.
        String name = "Your profile text"; long most = 0; boolean alone = false;
        for (String[] s : SECTIONS) {
            Object v = profile.opt(s[0]);
            long n = items(v);
            boolean fails = v != null && !UntrustedJson.shallow(v.toString());
            if ((fails && !alone) || (fails == alone && n > most)) { most = n; name = s[1]; alone = fails; }
        }
        return "Not published: your page has too many items for viewers to open (at most "
                + UntrustedJson.MAX_DEPTH + " levels deep, " + UntrustedJson.MAX_CONTAINERS + " objects and lists, "
                + UntrustedJson.MAX_MEMBERS + " values). " + name + " has the most (" + most
                + " items): remove some, then publish again.";
    }

    /** Objects, lists and values in {@code v}, counted the way viewers limit them. */
    private static long items(Object v) {
        long n = 1;
        if (v instanceof JSONObject) { JSONObject o = (JSONObject) v; for (java.util.Iterator<String> k = o.keys(); k.hasNext(); ) n += items(o.opt(k.next())); }
        else if (v instanceof JSONArray) { JSONArray a = (JSONArray) v; for (int i = 0; i < a.length(); i++) n += items(a.opt(i)); }
        return v == null ? 0 : n;
    }

    private static long bytes(String s) { return s.getBytes(StandardCharsets.UTF_8).length; }

    private static String mb(long bytes) {
        return bytes >= 1024 * 1024 ? String.format(java.util.Locale.US, "%.2f MB", bytes / 1048576.0)
                : String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0);
    }

    private ProfileSize() {}
}
