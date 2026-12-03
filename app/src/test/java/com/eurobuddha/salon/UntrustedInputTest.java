package com.eurobuddha.salon;
import android.content.Context;
import android.util.Base64;
import com.goterl.lazysodium.LazySodium;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.mockito.MockedStatic;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Review findings N1-N3 for 0.11.47. Untrusted input must not crash the viewer by deep JSON
 *  nesting (StackOverflowError), oversized media (OutOfMemoryError) or a stalled relay, and
 *  relay fetches must not reach the phone's own network. Parsing runs on a thread with a
 *  realistic 1 MiB stack, where about 3,000 levels of nesting already overflow org.json. */
@RunWith(RobolectricTestRunner.class) @Config(sdk=33)
public class UntrustedInputTest {
    static final int DEEP = 5_000;
    static String deep(int n) { return "[".repeat(n) + "]".repeat(n); }

    /** Runs {@code body} on a 1 MiB-stack thread; returns its result, or the Throwable it threw. */
    static Object onSmallStack(Callable<Object> body) throws Exception {
        final Object[] out = {null};
        Thread t = new Thread(null, () -> { try { out[0] = body.call(); } catch (Throwable x) { out[0] = x; } }, "probe-1MiB", 1 << 20);
        t.setDaemon(true); t.start(); t.join(30_000);
        assertFalse("probe still running", t.isAlive());
        return out[0];
    }
    static void assertNoError(Object r) {
        if (r instanceof Error) throw new AssertionError("escaped the parse site: " + r.getClass().getName(), (Error) r);
    }
    static String b64(String json) { return Base64.encodeToString(json.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP | Base64.URL_SAFE); }
    static String relayRef(String manifestJson) { return RelayResolver.PREFIX + b64(manifestJson); }
    static String relayManifest(long size, int chunks, String extra) throws Exception {
        JSONArray ids = new JSONArray(); for (int i = 0; i < chunks; i++) ids.put("c" + i);
        String m = new JSONObject().put("relay", "https://relay.example").put("key", "00".repeat(32)).put("nonce", "00".repeat(24))
                .put("mime", "image/png").put("size", size).put("chunks", ids).toString();
        return extra == null ? m : m.substring(0, m.length() - 1) + "," + extra + "}";
    }
    /** Mocks every ImageLoader.openChecked overload on this thread (other methods run for real). */
    static MockedStatic<ImageLoader> opening(org.mockito.stubbing.Answer<HttpURLConnection> conn) {
        return mockStatic(ImageLoader.class, inv -> inv.getMethod().getName().equals("openChecked") ? conn.answer(inv) : inv.callRealMethod());
    }
    /** Intercepts every RelayBlob.getChunk overload (0.11.46 has one, 0.11.47 two) on this thread. */
    static MockedStatic<RelayBlob> chunks(Callable<byte[]> each, int[] count) {
        return mockStatic(RelayBlob.class, inv -> {
            if (!inv.getMethod().getName().equals("getChunk")) return inv.callRealMethod();
            count[0]++; return each.call();
        });
    }

    /* ---------------- N1: nesting ---------------- */

    /** Separator tricks JSONTokener honours: each hides the deep part from a scan that does
     *  not lex like org.json does. Every one must be refused, and none may overflow. */
    static String[] bypasses() {
        String d = deep(DEEP);
        return new String[]{
                "{\"a\":" + d + "}",
                "{\"a\":[1/*,\"*/," + d + ",\"x\"]}",            // block comment hides a quote
                "{\"a\":[1#,\"\n," + d + "]}",                   // # comment
                "{\"a\":[1//,\"\n," + d + "]}",                  // // comment
                "{'a\"':" + d + "}",                              // single-quoted key holding a "
                "{\"k\\\"\":" + d + "}",                          // escaped quote in a key
                "{\"a\":[a\"," + d + "]}",                        // a literal containing a "
                "{\"a\"=" + d + "}",                              // = separator
                "{\"x\"=>\"" + "]".repeat(DEEP) + "\",\"y\":" + "[".repeat(DEEP + 60) + "]".repeat(DEEP + 60) + "}",   // => then string closers
        };
    }

    @Test public void tokenNameNestingIsCappedAt64() {
        String ok = "{\"a\":" + "[".repeat(63) + "]".repeat(63) + "}", over = "{\"a\":" + "[".repeat(64) + "]".repeat(64) + "}";
        assertNotNull("64 levels parse", Util.asObject(ok));
        assertNull("65 levels refused", Util.asObject(over));
        assertNotNull("brackets inside strings are not nesting",
                Util.asObject("{\"bio\":\"" + "[".repeat(500) + "\",\"x\":\"" + "]".repeat(500) + "\",'y':'{{{{'}"));
    }

    @Test public void everyBypassIsRefusedOnASmallStack() throws Exception {
        for (String s : bypasses()) {
            Object r = onSmallStack(() -> Util.asObject(s));
            assertNoError(r);
            assertNull(s.substring(0, 20), r);
        }
    }

    @Test public void deepTokenNameInBalanceDoesNotCrashAdoption() throws Exception {
        JSONObject reply = new JSONObject().put("status", true).put("response", new JSONArray()
                .put(new JSONObject().put("tokenid", "0x" + "ab".repeat(32)).put("token", "{\"salon\":\"1\",\"x\":" + deep(DEEP) + "}")));
        Object r = onSmallStack(() -> IdentityBalance.find(reply, null));
        assertNoError(r); assertNull(r);
    }

    @Test public void deepRelayOrMeshManifestIsRefused() throws Exception {
        String relay = relayRef(relayManifest(10, 1, "\"x\":" + deep(DEEP)));
        Object r = onSmallStack(() -> RelayResolver.resolveJson(relay));
        assertNoError(r); assertTrue(String.valueOf(r), r instanceof Exception);

        String mesh = MaximaLink.MEDIA_PREFIX + b64("{\"mime\":\"image/png\",\"x\":" + deep(DEEP) + "}");
        Method m = ImageLoader.class.getDeclaredMethod("relayBytes", String.class); m.setAccessible(true);
        Object img = onSmallStack(() -> m.invoke(null, mesh));
        if (img instanceof InvocationTargetException) img = ((InvocationTargetException) img).getCause();
        assertNoError(img); assertNull(img);
    }

    MainActivity activity;
    @After public void closeActivity() throws Exception {
        if (activity == null) return;
        Field f = MainActivity.class.getDeclaredField("io"); f.setAccessible(true); ((ExecutorService) f.get(activity)).shutdownNow();
    }
    Object fetchProfile(byte[] body) throws Exception {
        if (activity == null) { activity = Robolectric.buildActivity(MainActivity.class).get(); activity.setTheme(R.style.Theme_StateNFT); }
        Method raw = MainActivity.class.getDeclaredMethod("httpGetJsonRaw", String.class); raw.setAccessible(true);
        Object r = onSmallStack(() -> {
            HttpURLConnection c = mock(HttpURLConnection.class);
            when(c.getResponseCode()).thenReturn(200);
            when(c.getInputStream()).thenReturn(new ByteArrayInputStream(body));
            try (MockedStatic<ImageLoader> img = opening(i -> c)) {
                return raw.invoke(activity, "https://host.example/profile.json");
            }
        });
        return r instanceof InvocationTargetException ? ((InvocationTargetException) r).getCause() : r;
    }

    @Test public void deepHostedProfileDoesNotCrashDiscovery() throws Exception {
        Object r = fetchProfile(("{\"handle\":\"x\",\"posts\":" + deep(DEEP) + "}").getBytes(StandardCharsets.UTF_8));
        assertNoError(r); assertNull(r);
    }

    /** The HTTP cap is the viewer limit the publisher also keeps to: over it is refused, not cut. */
    @Test public void httpProfileCapIsTheViewerLimit() throws Exception {
        String head = "{\"a\":\"", tail = "\"}";
        byte[] atCap = (head + "x".repeat(ProfileSize.MAX_BYTES - head.length() - tail.length()) + tail).getBytes(StandardCharsets.UTF_8);
        byte[] over = (head + "x".repeat(ProfileSize.MAX_BYTES + 1 - head.length() - tail.length()) + tail).getBytes(StandardCharsets.UTF_8);
        assertEquals(ProfileSize.MAX_BYTES, atCap.length);
        assertTrue(fetchProfile(atCap) instanceof JSONObject);
        assertNull(fetchProfile(over));
    }

    static final String FROM = "aa".repeat(64);
    LocalEcCryptoProvider crypto(byte[] plaintext) {
        LocalEcCryptoProvider c = mock(LocalEcCryptoProvider.class);
        when(c.open(anyString())).thenReturn(new Opened(true, FROM, plaintext));
        return c;
    }
    List<MinimaMail.Msg> scan(byte[] plaintext) throws Exception {
        NodeApi node = mock(NodeApi.class);
        JSONObject coin = new JSONObject().put("coinid", "0x" + "cd".repeat(32))
                .put("state", new JSONArray().put(new JSONObject().put("port", 99).put("data", "0xabcd")));
        doAnswer(i -> { ((NodeApi.Cb) i.getArgument(1)).onResult(new JSONObject().put("status", true).put("response", new JSONArray().put(coin))); return null; })
                .when(node).cmd(anyString(), any());
        LocalEcCryptoProvider c = crypto(plaintext);
        final List<MinimaMail.Msg> got = new ArrayList<>();
        Object r = onSmallStack(() -> { MinimaMail.scan(node, c, "0x" + "12".repeat(32), got::addAll); return null; });
        assertNoError(r);
        return got;
    }

    @Test public void deepSealedDmOnChainIsDropped() throws Exception {
        assertTrue(scan(("{\"from\":\"x\",\"body\":" + deep(DEEP) + "}").getBytes(StandardCharsets.UTF_8)).isEmpty());
        assertEquals("control: a normal DM still arrives", 1, scan("{\"from\":\"x\",\"body\":\"hi\"}".getBytes(StandardCharsets.UTF_8)).size());
    }

    @Test public void deepSealedDmFromNotifyIsDropped() throws Exception {
        Field f = SalonComms.class.getDeclaredField("CRYPTO"); f.setAccessible(true);
        Object before = f.get(null);
        f.set(null, crypto(("{\"from\":\"x\",\"body\":" + deep(DEEP) + "}").getBytes(StandardCharsets.UTF_8)));
        try {
            Context ctx = RuntimeEnvironment.getApplication();
            Object r = onSmallStack(() -> SalonNotifyReceiver.intakeDm(ctx, "0xabcd", "coin1"));
            assertNoError(r); assertEquals(false, r);
        } finally { f.set(null, before); }
    }

    @Test public void deepPayloadInsideTheSealIsDropped() throws Exception {
        byte[] payload = ("{\"f\":" + deep(DEEP) + "}").getBytes(StandardCharsets.UTF_8);
        LazySodium ls = mock(LazySodium.class);
        when(ls.cryptoBoxSealOpen(any(byte[].class), any(byte[].class), anyLong(), any(), any())).thenAnswer(i -> {
            byte[] out = i.getArgument(0); System.arraycopy(payload, 0, out, 0, out.length); return true;
        });
        LocalEcCryptoProvider p = new LocalEcCryptoProvider(ls, mock(CommsIdentity.class));
        String sealed = "00".repeat(payload.length + com.goterl.lazysodium.interfaces.Box.SEALBYTES);
        Object r = onSmallStack(() -> p.open(sealed));
        assertNoError(r); assertNull(r);
    }

    /* ---------------- N2: image size ---------------- */

    Object relayImage(String ref, Callable<byte[]> each, int[] count) throws Exception {
        Method m = ImageLoader.class.getDeclaredMethod("relayBytes", String.class); m.setAccessible(true);
        Object r = onSmallStack(() -> { try (MockedStatic<RelayBlob> b = chunks(each, count)) { return m.invoke(null, ref); } });
        return r instanceof InvocationTargetException ? ((InvocationTargetException) r).getCause() : r;
    }

    @Test public void relayImageOverTheImageLimitIsNeverDownloaded() throws Exception {
        int[] fetched = {0};
        Object r = relayImage(relayRef(relayManifest(20L << 20, 5, null)), () -> new byte[1 << 20], fetched);
        assertEquals("declared 20 MiB image: nothing fetched", 0, fetched[0]);
        assertNoError(r); assertNull(r);
    }

    @Test public void outOfMemoryLoadingAnImageIsContained() throws Exception {
        int[] fetched = {0};
        Object r = relayImage(relayRef(relayManifest(10, 1, null)), () -> { throw new OutOfMemoryError("probe"); }, fetched);
        assertNoError(r); assertNull(r);

        Method cached = ImageLoader.class.getDeclaredMethod("fetchCached", Context.class, String.class); cached.setAccessible(true);
        Object r2 = onSmallStack(() -> {
            HttpURLConnection c = mock(HttpURLConnection.class);
            when(c.getInputStream()).thenThrow(new OutOfMemoryError("probe"));
            try (MockedStatic<ImageLoader> img = opening(i -> c)) {
                return cached.invoke(null, null, "https://host.example/a.png");
            }
        });
        if (r2 instanceof InvocationTargetException) r2 = ((InvocationTargetException) r2).getCause();
        assertNoError(r2); assertNull(r2);
    }

    /* ---------------- N3: relay host and deadline ---------------- */

    @Test public void relayChunkNeverReachesTheLocalMachine() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(3_000);
            final int[] accepted = {0};
            Thread acceptor = new Thread(() -> { try (Socket s = server.accept()) { accepted[0]++; } catch (IOException ignored) {} });
            acceptor.start();
            try { RelayBlob.getChunk("http://127.0.0.1:" + server.getLocalPort(), "c0"); fail("fetched from loopback"); }
            catch (Exception expected) { }
            acceptor.join(5_000);
            assertEquals("loopback relay was contacted", 0, accepted[0]);
        }
    }

    @Test public void hostCheckBlocksPrivateIpv6Too() {
        for (String h : new String[]{"127.0.0.1", "::1", "0.0.0.0", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.1.1", "fe80::1", "fd12:3456:789a::1", "fc00::1"})
            assertTrue(h, ImageLoader.isBlockedHost(h));
        assertFalse(ImageLoader.isBlockedHost("1.1.1.1"));
        assertFalse(ImageLoader.isBlockedHost("2606:4700:4700::1111"));
    }

    @Test public void relayResolveHasATotalDeadline() throws Exception {
        try { Field f = RelayResolver.class.getDeclaredField("relayBudgetMs"); f.setAccessible(true); f.set(null, 400L); }
        catch (NoSuchFieldException absent) { /* 0.11.46: no budget, the count below shows it */ }
        try { Field f = ProfileSize.class.getDeclaredField("readBudgetMs"); f.setAccessible(true); f.set(null, 400L); }
        catch (NoSuchFieldException | NoClassDefFoundError absent) { /* before 0.11.48 the relay budget governed profiles */ }
        try {
            int[] fetched = {0};
            Object r = onSmallStack(() -> {
                try (MockedStatic<RelayBlob> b = chunks(() -> { Thread.sleep(150); return new byte[16]; }, fetched)) {
                    return RelayResolver.resolveJson(relayRef(relayManifest(10, 10, null)));
                }
            });
            assertTrue("stopped at the deadline, fetched " + fetched[0] + " of 10", fetched[0] <= 4);
            assertNoError(r); assertTrue(String.valueOf(r), r instanceof Exception);
        } finally {
            try { Field f = RelayResolver.class.getDeclaredField("relayBudgetMs"); f.setAccessible(true); f.set(null, 60_000L); }
            catch (NoSuchFieldException absent) { }
            try { Field f = ProfileSize.class.getDeclaredField("readBudgetMs"); f.setAccessible(true); f.set(null, 30_000L); }
            catch (NoSuchFieldException | NoClassDefFoundError absent) { }
        }
    }

    /* ---------------- mesh (mx1:) links ---------------- */

    /** Runs getMedia on its own thread with Maxima reported ready; {@code reply} plays Maxima. */
    Object mesh(String ref, long cap, File reply, long waitMs) throws Exception {
        final Object[] out = {null};
        Thread caller = new Thread(() -> {
            try (MockedStatic<MaximaLink> link = mockStatic(MaximaLink.class, CALLS_REAL_METHODS)) {
                link.when(() -> MaximaLink.isReady(any())).thenReturn(true);
                link.when(() -> MaximaLink.isInstalled(any())).thenReturn(true);   // genuine Maxima: the send gate passes
                out[0] = MaximaLink.getMedia(ref, cap);
            } catch (Throwable t) { out[0] = t; }
        });
        Field app = MaximaLink.class.getDeclaredField("sApp"); app.setAccessible(true); app.set(null, RuntimeEnvironment.getApplication());
        caller.setDaemon(true); caller.start();
        if (reply != null) {
            long until = System.currentTimeMillis() + 5_000;
            while (MaximaLink.PENDING_MEDIA.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(10);
            for (MaximaLink.MediaWaiter w : MaximaLink.PENDING_MEDIA.values()) { w.uri = android.net.Uri.fromFile(reply); w.latch.countDown(); }
        }
        caller.join(waitMs);
        if (caller.isAlive()) { caller.interrupt(); caller.join(2_000); return "still waiting after " + waitMs + " ms"; }
        return out[0];
    }

    @Test public void oversizedMeshLinkIsRefusedBeforeAnyRequest() throws Exception {
        MaximaLink.PENDING_MEDIA.clear();
        String big = MaximaLink.MEDIA_PREFIX + b64("{\"mime\":\"image/png\",\"pad\":\"" + "x".repeat(20_000) + "\"}");
        Object r = mesh(big, KeetsRef.IMAGE_LIMIT, null, 2_000);
        assertTrue("refused at once: " + r, r instanceof Exception);
        assertTrue("no request left pending", MaximaLink.PENDING_MEDIA.isEmpty());
    }

    /** A real mx1: link as Maxima's MediaManifest.encode() writes it, for the largest mesh
     *  file (16 MiB): 86 chunk ids of 0x + 64 hex, two direct addresses and four relays. */
    static String largestRealMeshRef() throws Exception {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < (int) Math.ceil(((16 << 20) + 16) / (192.0 * 1024)); i++) ids.add(String.format("0x%064X", i + 1));
        List<String> src = new ArrayList<>();
        String mx = "MxG18HGG6FJ038614Y8CW46US6G20810K0070CD00Z83282G60G1C0ANS2ENGR3F30";
        for (String host : new String[]{"203.0.113.45:9001", "192.168.1.20:9001", "relay-eu-1.example.org:9001",
                "relay-us-2.example.org:9001", "relay-ap-3.example.org:9001", "relay-eu-4.example.org:9001"}) src.add(mx + "@" + host);
        String manifest = "{\"v\":\"1\",\"mime\":\"video/mp4\",\"size\":\"" + (16 << 20) + "\",\"key\":\"0x" + "AB".repeat(32)
                + "\",\"nonce\":\"0x" + "CD".repeat(12) + "\",\"sha3\":\"0x" + "EF".repeat(32)
                + "\",\"chunks\":\"" + String.join(",", ids) + "\",\"src\":\"" + String.join(",", src) + "\"}";
        return MaximaLink.MEDIA_PREFIX + b64(manifest);
    }

    @Test public void largestRealMeshLinkLoadsAndOneOverTheCapIsRefused() throws Exception {
        String real = largestRealMeshRef();
        assertTrue("realistic size, got " + real.length(), real.length() > 8_000 && real.length() < 10_000);
        assertTrue(MaximaLink.isMediaRef(real));
        MaximaLink.PENDING_MEDIA.clear();
        File f = File.createTempFile("mesh", ".bin"); f.deleteOnExit();
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(new byte[64]); }
        Object loaded = mesh(real, KeetsRef.IMAGE_LIMIT, f, 10_000);
        assertTrue("real link loads: " + loaded, loaded instanceof byte[] && ((byte[]) loaded).length == 64);

        String atCap = MaximaLink.MEDIA_PREFIX + "A".repeat(16_384 - MaximaLink.MEDIA_PREFIX.length());
        String overCap = atCap + "A";
        assertEquals(16_385, overCap.length());
        assertTrue(MaximaLink.isMediaRef(atCap));
        assertFalse(MaximaLink.isMediaRef(overCap));
        Object refused = mesh(overCap, KeetsRef.IMAGE_LIMIT, null, 2_000);
        assertTrue("16,385 refused at once: " + refused, refused instanceof Exception);
        assertTrue(MaximaLink.PENDING_MEDIA.isEmpty());
    }

    /** Coverage for 0.11.46's mesh cap: a Maxima reply over the cap is refused while reading. */
    @Test public void meshReplyOverTheCapIsRefused() throws Exception {
        MaximaLink.PENDING_MEDIA.clear();
        File f = File.createTempFile("mesh", ".bin"); f.deleteOnExit();
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(new byte[1001]); }
        String ref = MaximaLink.MEDIA_PREFIX + b64("{\"mime\":\"application/json\",\"size\":\"1001\"}");
        Object over = mesh(ref, 1000, f, 10_000);
        assertTrue("over cap refused: " + over, over instanceof Exception && String.valueOf(((Exception) over).getMessage()).contains("too large"));
        Object at = mesh(ref, 1001, f, 10_000);
        assertTrue("at cap returned: " + at, at instanceof byte[] && ((byte[]) at).length == 1001);
        assertTrue(MaximaLink.PENDING_MEDIA.isEmpty());
    }
}
