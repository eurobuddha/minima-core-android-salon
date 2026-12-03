package com.eurobuddha.salon;

import android.content.Context;
import android.util.Base64;

import com.goterl.lazysodium.interfaces.SecretBox;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Resolves "relay1:" content refs produced by {@link RelayUploader}: fetch the
 * ciphertext chunks from the relay named in the ref, reassemble, decrypt. All
 * methods are SYNCHRONOUS and MUST be called off the main thread.
 */
final class RelayResolver {

    static final String PREFIX = "relay1:";
    private static final int MAX_MEDIA_CHUNKS = 512;
    private static final long MAX_MEDIA_BYTES = 80L * 1024 * 1024;   // covers Salon's 60MB video cap

    static boolean isRelayRef(String s) { return s != null && s.startsWith(PREFIX); }

    /** Any resolvable media ref: the legacy MaxLite relay OR the Maxima mesh. */
    static boolean isMediaRef(String s) {
        return isRelayRef(s) || MaximaLink.isMediaRef(s) || KeetsRef.isRef(s);
    }

    static final class Media { final byte[] bytes; final String mime; Media(byte[] b, String m) { bytes = b; mime = m; } }

    private static JSONObject manifest(String ref) throws Exception {
        byte[] json = Base64.decode(ref.substring(PREFIX.length()), Base64.NO_WRAP | Base64.URL_SAFE);
        return UntrustedJson.object(new String(json, StandardCharsets.UTF_8));
    }

    /** Total time one relay resolve may take: a slow-drip relay cannot hold a worker for
     *  long. Media over {@link KeetsRef#IMAGE_LIMIT} (video) gets five times as long.
     *  Not final so tests can shorten it. */
    static long relayBudgetMs = 60_000;

    /** Fetch + decrypt a ref to bytes + mime. Handles both schemes. */
    static Media resolveBytes(String ref) throws Exception { return resolveBytes(ref, MAX_MEDIA_BYTES); }

    /** As above, refusing anything over {@code cap} bytes before or while downloading it. */
    static Media resolveBytes(String ref, long cap) throws Exception {
        return resolveBytes(ref, cap, System.nanoTime() + 1_000_000L * (cap > KeetsRef.IMAGE_LIMIT ? 5 * relayBudgetMs : relayBudgetMs));
    }

    /** As above, finishing by {@code deadline} (System.nanoTime). */
    static Media resolveBytes(String ref, long cap, long deadline) throws Exception {
        if (KeetsRef.isRef(ref)) {
            KeetsRef k = KeetsRef.parse(ref);
            if (k.size > cap) throw new Exception("media too large");
            return new Media(KeetsLink.fetch(ref, deadline), k.mime);
        }
        // Maxima mesh: the transport does the fetch/verify/decrypt; we just read
        // the mime out of the (base64url) manifest for display.
        if (ref.startsWith(MaximaLink.MEDIA_PREFIX)) {
            if (!MaximaLink.isMediaRef(ref)) throw new Exception("mesh link too long");
            String json = new String(Base64.decode(
                    ref.substring(MaximaLink.MEDIA_PREFIX.length()),
                    Base64.NO_WRAP | Base64.URL_SAFE), StandardCharsets.UTF_8);
            String mime = UntrustedJson.object(json).optString("mime", "application/octet-stream");
            return new Media(MaximaLink.getMedia(ref, cap, deadline), mime);
        }
        JSONObject m = manifest(ref);
        String base = m.getString("relay");
        byte[] key = Hex.from(m.getString("key"));
        byte[] nonce = Hex.from(m.getString("nonce"));
        String mime = m.optString("mime", "application/octet-stream");
        JSONArray chunkids = m.getJSONArray("chunks");
        if (chunkids.length() > MAX_MEDIA_CHUNKS || m.optLong("size", 0) > cap)
            throw new Exception("relay media too large");
        ByteArrayOutputStream cipher = new ByteArrayOutputStream();
        for (int i = 0; i < chunkids.length(); i++) {
            if (System.nanoTime() > deadline) throw new Exception("relay media timed out");
            byte[] c = RelayBlob.getChunk(base, chunkids.optString(i), deadline);
            cipher.write(c, 0, c.length);
            if (cipher.size() > cap + 4096) throw new Exception("relay media exceeded cap");
        }
        byte[] c = cipher.toByteArray();
        if (c.length < SecretBox.MACBYTES) throw new Exception("relay media too short");
        byte[] out = new byte[c.length - SecretBox.MACBYTES];
        if (!Sodium.get().cryptoSecretBoxOpenEasy(out, c, c.length, nonce, key))
            throw new Exception("relay decrypt failed");
        return new Media(out, mime);
    }

    /** A profile.json: capped at {@link ProfileSize#MAX_BYTES}, the limit the publisher also keeps to. */
    static JSONObject resolveJson(String ref) throws Exception {
        try { return UntrustedJson.object(resolveJsonText(ref, ProfileSize.deadline())); } finally { ProfileSize.downloadDone(); }
    }

    /** The profile text, unparsed, so a caller can weigh it (ProfileCache). Capped at the
     *  size the link declares if that is 1 MiB or less; otherwise this waits its turn
     *  (ProfileSize.downloadCap) and the caller must call ProfileSize.downloadDone(). */
    static String resolveJsonText(String ref, long deadline) throws Exception { return resolveJsonText(ref, deadline, ProfileSize.MAX_BYTES); }

    /** As above, refusing more than {@code maxBytes}; at most LARGE_BYTES never takes the permit. */
    static String resolveJsonText(String ref, long deadline, int maxBytes) throws Exception {
        int cap = ProfileSize.downloadCap(declaredSize(ref), deadline, maxBytes);
        byte[] json = resolveBytes(ref, cap, deadline).bytes;
        if (json.length > cap) throw new Exception("profile too large");
        return new String(json, StandardCharsets.UTF_8);
    }

    /** The plaintext size a ref declares (Keets link, mesh or relay manifest), or -1 if unknown. */
    private static long declaredSize(String ref) {
        try {
            if (KeetsRef.isRef(ref)) return KeetsRef.parse(ref).size;
            if (MaximaLink.isMediaRef(ref)) return Long.parseLong(UntrustedJson.object(new String(Base64.decode(
                    ref.substring(MaximaLink.MEDIA_PREFIX.length()), Base64.NO_WRAP | Base64.URL_SAFE), StandardCharsets.UTF_8)).optString("size", "-1"));
            return manifest(ref).optLong("size", -1);
        } catch (Exception unknown) { return -1; }
    }

    /** Decrypt to a cache file (VideoView / MediaPlayer need a path/Uri, not bytes). */
    static File resolveToTempFile(Context ctx, String ref) throws Exception {
        Media m = resolveBytes(ref);
        File dir = new File(ctx.getCacheDir(), "relay"); dir.mkdirs();
        String ext = (m.mime.contains("video") || m.mime.contains("mp4")) ? ".mp4"
                   : (m.mime.contains("audio") || m.mime.contains("mpeg")) ? ".mp3"
                   : m.mime.contains("png") ? ".png" : ".jpg";
        File f = new File(dir, Integer.toHexString(ref.hashCode()) + ext);
        if (!f.exists() || f.length() == 0) {
            try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(m.bytes); }
        }
        return f;
    }

    /** Refresh a ref's chunks' TTL (a GET touches them) without decrypting. */
    static void touch(String ref) {
        try {
            JSONObject m = manifest(ref);
            String base = m.getString("relay");
            JSONArray chunkids = m.getJSONArray("chunks");
            for (int i = 0; i < chunkids.length(); i++) RelayBlob.touch(base, chunkids.optString(i));
        } catch (Exception ignored) {}
    }

    private RelayResolver() {}
}
