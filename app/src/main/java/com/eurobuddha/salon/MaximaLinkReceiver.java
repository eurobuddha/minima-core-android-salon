package com.eurobuddha.salon;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

/**
 * The Maxima transport talks back here: RESPONSE (replies to our requests),
 * DELIVER (an inbound Salon DM), EVENT (host/contact changes — our cue to
 * refresh our published addresses).
 *
 * Guarded in the manifest by Maxima's own signature-level USE_MAXIMA
 * permission, so only the family-signed transport can feed us. An inbound DM's
 * payload is the same libsodium-sealed blob as the coin path; it funnels into
 * {@link SalonNotifyReceiver#intakeDm} where the sender's msgpk signature is
 * verified before anything is stored — the pipe changed, the trust check did not.
 */
public class MaximaLinkReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String action = intent.getAction();
        if (action == null) {
            return;
        }
        final Context app = ctx.getApplicationContext();
        switch (action) {
            case MaximaLink.ACTION_RESPONSE:
                handleResponse(app, intent);
                return;
            case MaximaLink.ACTION_DELIVER:
                // Spooled to disk now (never dropped), processed in order by one worker:
                // libsodium + SQLite would blow the broadcast ANR budget here.
                if (spool(app, intent)) drain(app);
                return;
            case MaximaLink.ACTION_EVENT:
                // Hosts changed = our reachable addresses may have moved.
                MaximaLink.connect(app);
                return;
            default:
        }
    }

    private void handleResponse(Context ctx, Intent i) {
        String reqId = i.getStringExtra(MaximaLink.X_REQID);
        String error = i.getStringExtra(MaximaLink.X_ERROR);
        String result = i.getStringExtra(MaximaLink.X_RESULT);

        // A pending blocking media call (put/get)?
        if (reqId != null && (reqId.startsWith("mput-") || reqId.startsWith("mget-"))) {
            MaximaLink.MediaWaiter w = MaximaLink.PENDING_MEDIA.get(reqId);
            if (w != null) {
                if (error != null) {
                    w.error = error;
                } else if (reqId.startsWith("mput-")) {
                    w.resultText = result;   // the manifest JSON
                } else {
                    w.uri = i.getParcelableExtra(MaximaLink.X_DATA_URI);
                    if (w.uri == null) {
                        w.error = "no media returned";
                    }
                }
                w.latch.countDown();
            }
            return;
        }

        // A pending DM send?
        if (reqId != null && reqId.startsWith("dm-")) {
            MaximaLink.SendCb cb = MaximaLink.PENDING_SENDS.remove(reqId);
            if (cb == null) {
                return;   // already timed out and failed over
            }
            // UNKNOWN = the relay HELD it for an offline peer. Sent-pending.
            if ("OK".equals(result)) {
                cb.onSent("OK", false);
            } else if ("UNKNOWN".equals(result)) {
                cb.onSent("UNKNOWN", true);
            } else {
                cb.onFailed(error != null ? error : String.valueOf(result));
            }
            return;
        }

        // Handshake replies (register/subscribe/identity) have no reqId routing;
        // classify by payload shape.
        if (i.hasExtra(MaximaLink.X_ENABLED)) {
            MaximaLink.onRegisterResult(ctx, i.getBooleanExtra(MaximaLink.X_ENABLED, false));
            return;
        }
        String addresses = i.getStringExtra(MaximaLink.X_ADDRESSES);
        if (addresses != null) {
            MaximaLink.onIdentity(ctx, addresses, i.getStringExtra(MaximaLink.X_PUBLICKEY));
        }
        // subscribe acks need no action; errors here are benign (retried on open)
    }

    // ---- Maxima DM spool: a delivery is written to disk on receipt and processed in order by a
    //      single worker, so none is ever dropped. Bounded: MAX_DELIVERY_BYTES each and
    //      MAX_SPOOL_BYTES in total; one that doesn't fit is refused with a log line. ----
    static final String SPOOL_TAG = "SalonSpool";
    static final int MAX_DELIVERY_BYTES = 1024 * 1024;
    static final long MAX_SPOOL_BYTES = 8L * 1024 * 1024;
    private static final Object SPOOL_LOCK = new Object();
    private static final java.util.concurrent.atomic.AtomicLong SPOOL_SEQ = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicBoolean DRAINING = new java.util.concurrent.atomic.AtomicBoolean();
    /** One thread. At most one drain task is queued at a time (DRAINING), so the queue stays tiny. */
    private static final java.util.concurrent.ExecutorService SPOOL_WORKER = java.util.concurrent.Executors.newSingleThreadExecutor();

    static java.io.File spoolDir(Context ctx) { return new java.io.File(ctx.getFilesDir(), "maxima-spool"); }

    /** Writes one delivery to the spool; false if it is not a Salon DM or was refused. */
    static boolean spool(Context ctx, Intent i) {
        if (!MaximaLink.APPLICATION.equals(i.getStringExtra(MaximaLink.X_APPLICATION))) return false;
        String msgid = i.getStringExtra(MaximaLink.X_MSGID);
        String sealedHex = i.getStringExtra(MaximaLink.X_DATA);
        if (sealedHex == null) {
            // Large payloads arrive as a content:// grant, pruned after ~5 min: copy out now.
            Uri uri = i.getParcelableExtra(MaximaLink.X_DATA_URI);
            if (uri == null) return false;
            try (java.io.InputStream in = ctx.getContentResolver().openInputStream(uri)) {
                sealedHex = "0x" + Hex.to(KeetsLink.read(in, MAX_DELIVERY_BYTES / 2, System.nanoTime() + 10_000_000_000L));
            } catch (Exception e) {
                android.util.Log.w(SPOOL_TAG, "refused a Maxima delivery: unreadable or over " + MAX_DELIVERY_BYTES + " bytes");
                return false;
            }
        }
        byte[] record = ((msgid == null ? "" : msgid.replace('\n', ' ')) + "\n" + sealedHex).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (record.length > MAX_DELIVERY_BYTES) {
            android.util.Log.w(SPOOL_TAG, "refused a Maxima delivery of " + record.length + " bytes (limit " + MAX_DELIVERY_BYTES + ")");
            return false;
        }
        synchronized (SPOOL_LOCK) {
            java.io.File dir = spoolDir(ctx);
            if (!dir.isDirectory() && !dir.mkdirs()) { android.util.Log.w(SPOOL_TAG, "refused a Maxima delivery: no spool directory"); return false; }
            long used = 0;
            java.io.File[] files = dir.listFiles();
            if (files != null) for (java.io.File f : files) used += f.length();
            if (used + record.length > MAX_SPOOL_BYTES) {
                android.util.Log.w(SPOOL_TAG, "refused a Maxima delivery: spool full (" + used + " of " + MAX_SPOOL_BYTES + " bytes waiting)");
                return false;
            }
            String name = String.format(java.util.Locale.ROOT, "%019d-%010d", System.currentTimeMillis(), SPOOL_SEQ.incrementAndGet());
            java.io.File tmp = new java.io.File(dir, name + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) { out.write(record); }
            catch (java.io.IOException e) { tmp.delete(); android.util.Log.w(SPOOL_TAG, "refused a Maxima delivery: spool write failed"); return false; }
            if (!tmp.renameTo(new java.io.File(dir, name + ".dm"))) { tmp.delete(); android.util.Log.w(SPOOL_TAG, "refused a Maxima delivery: spool write failed"); return false; }
        }
        return true;
    }

    /** Processes every spooled delivery, oldest first, on the single spool worker. */
    static void drain(Context ctx) {
        if (!DRAINING.compareAndSet(false, true)) return;
        SPOOL_WORKER.execute(() -> {
            try {
                java.io.File[] files;
                while ((files = spoolDir(ctx).listFiles((d, n) -> n.endsWith(".dm"))) != null && files.length > 0) {
                    java.util.Arrays.sort(files);
                    for (java.io.File f : files) {
                        try { deliver(ctx, f); } catch (Throwable ignored) { }   // one bad record never stalls the rest
                        synchronized (SPOOL_LOCK) { f.delete(); }
                    }
                }
            } finally {
                DRAINING.set(false);
                java.io.File[] left = spoolDir(ctx).listFiles((d, n) -> n.endsWith(".dm"));
                if (left != null && left.length > 0) drain(ctx);   // spooled after the last listing
            }
        });
    }

    private static void deliver(Context ctx, java.io.File f) throws java.io.IOException {
        String record = new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        int nl = record.indexOf('\n');
        if (nl < 0) return;
        String msgid = record.substring(0, nl);
        // Same intake as the coin path: open() verifies the sender's msgpk
        // signature; invalid or duplicate messages die there.
        SalonNotifyReceiver.intakeDm(ctx, record.substring(nl + 1),
                "mx-" + (msgid.isEmpty() ? String.valueOf(System.currentTimeMillis()) : msgid));
    }
}
