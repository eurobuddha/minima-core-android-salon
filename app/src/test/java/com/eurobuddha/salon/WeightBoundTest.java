package com.eurobuddha.salon;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.mockito.MockedStatic;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import java.io.ByteArrayInputStream;
import java.lang.reflect.*;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 0.11.48 review of N5: memory is bounded by weight, not just count. The profile cache holds
 *  at most 4 MiB of source text (512 KB per profile), Discover card text is limited, the
 *  showcase renders and verifies 200 holdings at a time, and oversized town-square pointers
 *  are refused. A realistic large profile must still parse and display. */
@RunWith(RobolectricTestRunner.class) @Config(sdk=33)
public class WeightBoundTest {
    MainActivity activity;
    final List<String> commands = new ArrayList<>();
    int fetches;
    Field field(String name) throws Exception { Field f = MainActivity.class.getDeclaredField(name); f.setAccessible(true); return f; }
    Object call(String name, Class<?>[] types, Object... args) throws Exception {
        Method m = MainActivity.class.getDeclaredMethod(name, types); m.setAccessible(true);
        try { return m.invoke(activity, args); } catch (InvocationTargetException e) { throw (Exception) e.getCause(); }
    }

    @Before public void open() throws Exception {
        activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        NodeApi node = mock(NodeApi.class);
        doAnswer(i -> { commands.add(i.getArgument(0)); return null; }).when(node).cmd(anyString(), any());
        field("node").set(activity, node); field("nodeUp").set(activity, true);
        for (String pool : new String[]{"io", "discoverIo"}) {   // run background work inline (discoverIo: 0.11.48+)
            Field f;
            try { f = field(pool); } catch (NoSuchFieldException absent) { continue; }
            ((ExecutorService) f.get(activity)).shutdownNow();
            f.set(activity, inline());
        }
    }
    static ExecutorService inline() {
        return new AbstractExecutorService() {
            boolean down;
            public void execute(Runnable r) { r.run(); }
            public void shutdown() { down = true; }
            public List<Runnable> shutdownNow() { down = true; return new ArrayList<>(); }
            public boolean isShutdown() { return down; }
            public boolean isTerminated() { return down; }
            public boolean awaitTermination(long t, TimeUnit u) { return true; }
        };
    }

    /** Serves {@code body} for every http(s) fetch while {@code run} executes. */
    <T> T served(String body, Callable<T> run) throws Exception {
        try (MockedStatic<ImageLoader> img = UntrustedInputTest.opening(i -> {
                fetches++;
                HttpURLConnection c = mock(HttpURLConnection.class);
                when(c.getResponseCode()).thenReturn(200);
                when(c.getInputStream()).thenAnswer(x -> new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
                return c;
            })) {
            T r = run.call();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            return r;
        }
    }
    Object get(String url, String body) throws Exception { return served(body, () -> call("httpGetJson", new Class<?>[]{String.class}, url)); }
    static String profileOfChars(int chars) { return "{\"bio\":\"" + "x".repeat(chars - 10) + "\"}"; }

    /* ---- 1. the profile cache is bounded by source text ---- */

    @Test public void profileOver512KbIsNeverCached() throws Exception {
        String big = profileOfChars(600 * 1024);
        assertTrue(get("https://host.example/big.json", big) instanceof JSONObject);
        assertTrue(get("https://host.example/big.json", big) instanceof JSONObject);
        assertEquals("fetched both times", 2, fetches);
    }

    @Test public void cacheHoldsAtMost2MibOfProfiles() throws Exception {
        String p = profileOfChars(500 * 1024);
        for (int i = 0; i < 5; i++) get("https://host.example/" + i + ".json", p);
        assertEquals(5, fetches);
        get("https://host.example/1.json", p); get("https://host.example/4.json", p);
        assertEquals("four 500 KB profiles fit in 2 MiB", 5, fetches);
        get("https://host.example/0.json", p);
        assertEquals("the fifth pushed the eldest out", 6, fetches);
    }

    /* ---- 2. Discover cards limit display text, never identifiers ---- */

    static List<TextView> texts(View v, List<TextView> out) {
        if (v instanceof TextView) out.add((TextView) v);
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) texts(((ViewGroup) v).getChildAt(i), out);
        return out;
    }

    @Test public void discoverCardLimitsNameAndBio() throws Exception {
        String tid = "0x" + "ab".repeat(32);
        field("mRegistryCache").set(activity, new ArrayList<>(Collections.singletonList(new SalonRegistry.Entry(tid, "https://host.example/p.json", "artist"))));
        field("mRegistryCacheTs").set(activity, System.currentTimeMillis());
        String prof = new JSONObject().put("name", "N".repeat(5_000)).put("bio", "B".repeat(50_000)).toString();
        Class<?> screens = Class.forName("com.eurobuddha.salon.MainActivity$Screen");
        for (Object s : screens.getEnumConstants()) if (s.toString().equals("DISCOVER")) field("screen").set(activity, s);
        served(prof, () -> call("render", new Class<?>[0]));
        int names = 0, bios = 0;
        for (TextView t : texts((View) field("body").get(activity), new ArrayList<>())) {
            String s = t.getText().toString();
            if (s.startsWith("NNNN")) { names++; assertTrue("name " + s.length(), s.length() <= 81); }
            if (s.startsWith("BBBB")) { bios++; assertTrue("bio " + s.length(), s.length() <= 301); }
            if (s.startsWith("@")) assertEquals("handle shown whole", "@artist", s);
        }
        assertEquals(1, names); assertEquals(1, bios);
    }

    /* ---- 3. the showcase renders and verifies 200 holdings at a time ---- */

    static JSONArray holdings(int count, int editions) throws JSONException {
        JSONArray a = new JSONArray();
        for (int i = 0; i < count; i++) {
            JSONArray eds = new JSONArray();
            for (int e = 0; e < editions; e++) eds.put(new JSONObject().put("url", "https://a.io/" + e + ".png").put("caption", "Edition #" + e));
            a.put(new JSONObject().put("tokenid", String.format("0x%064X", i + 1)).put("coinid", String.format("0x%064X", i + 7))
                    .put("coinproof", "0x" + "78".repeat(40)).put("script", "RETURN SIGNEDBY(0x" + "34".repeat(32) + ")")
                    .put("publickey", "0x" + "34".repeat(32)).put("sig", "0x" + "56".repeat(40)).put("name", "Item " + i)
                    .put("image", "https://a.io/i/" + i + ".png").put("editions", eds));
        }
        return a;
    }
    int coinchecks() { int n = 0; for (String c : commands) if (c.startsWith("coincheck")) n++; return n; }
    TextView button(String prefix) throws Exception {
        for (TextView t : texts((View) field("body").get(activity), new ArrayList<>())) if (t.getText().toString().startsWith(prefix)) return t;
        return null;
    }

    @Test public void showcaseVerifies200AtATimeWithShowMore() throws Exception {
        JSONArray nfts = holdings(1_000, 0);
        call("renderNftShowcase", new Class<?>[]{JSONArray.class, String.class}, nfts, "0x" + "ab".repeat(32));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("first page only", 200, coinchecks());
        TextView more = button("SHOW MORE");
        assertNotNull("Show more offered", more);
        commands.clear();
        more.performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        call("renderNftShowcase", new Class<?>[]{JSONArray.class, String.class}, nfts, "0x" + "ab".repeat(32));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("two pages rendered, none of the other 600 checked", 400, coinchecks());
        assertNotNull("more still offered", button("SHOW MORE (600"));
    }

    /* ---- 4. oversized town-square pointers are refused ---- */

    static JSONObject beacon(String tid, String url, String handle) throws JSONException {
        return new JSONObject().put("state", new JSONArray()
                .put(new JSONObject().put("port", 0).put("data", tid))
                .put(new JSONObject().put("port", 1).put("data", SalonRegistry.hex(url)))
                .put(new JSONObject().put("port", 2).put("data", SalonRegistry.hex(handle))));
    }
    @SuppressWarnings("unchecked")
    @Test public void registryRefusesOversizedUrlOrHandle() throws Exception {
        String a = "0x" + "aa".repeat(32), b = "0x" + "bb".repeat(32), c = "0x" + "cc".repeat(32);
        JSONArray coins = new JSONArray()
                .put(beacon(a, "https://h.io/" + "u".repeat(2_048), "alice"))   // newest for a: url too long
                .put(beacon(b, "https://h.io/b.json", "b".repeat(65)))           // handle too long
                .put(beacon(c, "https://h.io/" + "u".repeat(2_048 - 13), "carol"))   // exactly 2,048: kept
                .put(beacon(a, "https://h.io/a.json", "alice"));                  // older, valid record for a
        Method m = SalonRegistry.class.getDeclaredMethod("parseEntries", JSONObject.class); m.setAccessible(true);
        List<SalonRegistry.Entry> out = (List<SalonRegistry.Entry>) m.invoke(null, new JSONObject().put("status", true).put("response", coins));
        Map<String, SalonRegistry.Entry> byId = new HashMap<>();
        for (SalonRegistry.Entry e : out) byId.put(e.tokenid, e);
        assertFalse("handle over 64 refused", byId.containsKey(b));
        assertEquals("oversized newest refused, older valid kept", "https://h.io/a.json", byId.get(a).url);
        assertEquals(2_048, byId.get(c).url.length());
        for (SalonRegistry.Entry e : out) { assertTrue(e.url.length() <= 2_048); assertTrue(e.handle.length() <= 64); }
    }

    /* ---- 5. writer and reader agree on one limit; controls use the shape the app writes ---- */

    /** A showcase holding exactly as NftProof.generate + captureEditions write it. URL mode: the
     *  coin carries a ~9.2 KB signed token definition, so the coinproof is ~22,000 hex; a 3-level
     *  wallet signature is ~8,400 hex; up to 120 editions. Embedded art: ~50,000-hex coinproof
     *  (16,000 b64 chars of state art + definition), no publishable editions, and an icon
     *  data: URI up to the 9,000-char art budget. */
    static JSONObject holding(int i, boolean embedded) throws JSONException {
        String tid = String.format("0x%064X", i + 1), base = "https://gallery.example.org/bibeau/";
        JSONArray eds = new JSONArray();
        if (!embedded) for (int e = 0; e < 120; e++) eds.put(new JSONObject().put("url", base + e + ".png").put("caption", "Edition #" + e));
        return new JSONObject().put("tokenid", tid).put("coinid", String.format("0x%064X", i + 100_000))
                .put("coinproof", "0x" + "7A".repeat((embedded ? 50_000 : 22_000) / 2 - 1))
                .put("script", "RETURN SIGNEDBY(0x" + "34".repeat(32) + ")").put("publickey", "0x" + "34".repeat(32))
                .put("sig", "0x" + "56".repeat(8_400 / 2 - 1)).put("name", "Bibeau no. " + i)
                .put("image", embedded ? "data:image/webp;base64," + "QUJD".repeat(2_250) : base + "icon.png").put("editions", eds);
    }
    JSONObject publishedProfile(int count, boolean embedded) throws Exception {
        JSONArray nfts = new JSONArray();
        for (int i = 0; i < count; i++) nfts.put(holding(i, embedded));
        SalonStore.setArr(activity, "nfts", nfts);
        JSONArray posts = new JSONArray();
        for (int i = 0; i < 50; i++) posts.put(new JSONObject().put("ts", 1_700_000_000L + i).put("text", "A post about the collection, number " + i));
        SalonStore.setArr(activity, "posts", posts);
        return (JSONObject) call("buildProfileJson", new Class<?>[0]);
    }

    @Test public void realisticLargeProfileParsesAndDisplays() throws Exception {
        for (Object[] shape : new Object[][]{{100, false}, {60, true}}) {
            commands.clear();
            JSONObject p = publishedProfile((Integer) shape[0], (Boolean) shape[1]);
            String text = p.toString();
            assertNull("publisher accepts " + shape[0] + " holdings, " + text.length() + " chars", ProfileSize.problem(p, ProfileSize.MAX_BYTES));
            JSONObject seen = (JSONObject) get("https://host.example/" + shape[0] + ".json", text);
            assertNotNull("viewer accepts what the publisher wrote: " + text.length() + " chars", seen);
            assertEquals((int) (Integer) shape[0], seen.getJSONArray("nfts").length());
            call("renderNftShowcase", new Class<?>[]{JSONArray.class, String.class}, seen.getJSONArray("nfts"), "0x" + "ab".repeat(32));
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals("every holding rendered and verified", (int) (Integer) shape[0], coinchecks());
        }
    }

    @Test public void viewerAcceptsUpTo4Mib() throws Exception {
        assertTrue("2 MiB profile loads", get("https://host.example/2.json", profileOfChars(2 << 20)) instanceof JSONObject);
        assertNull("over 4 MiB refused", get("https://host.example/5.json", profileOfChars((4 << 20) + 1)));
    }

    @Test public void publisherRefusesAPageViewersWouldRefuseAndSaysWhatToRemove() throws Exception {
        assertNotNull("Keets device hosting keeps its 1 MiB", ProfileSize.problem(publishedProfile(30, false), ProfileSize.limitFor(Hosting.TYPE_KEETS)));
        JSONObject p = publishedProfile(137, false);   // the reviewer's 137 holdings x 120 editions
        String msg = ProfileSize.problem(p, ProfileSize.MAX_BYTES);
        assertNotNull(p.toString().length() + " chars must be refused", msg);
        assertTrue(msg, msg.contains("Holdings take") && msg.contains("remove at least") && msg.contains("holdings"));

        Hosting.Uploader up = mock(Hosting.Uploader.class);
        Hosting.Profile host = new Hosting.Profile(new JSONObject().put("type", Hosting.TYPE_SFTP).put("id", "h1").put("name", "mine"));
        android.widget.TextView status = new android.widget.TextView(activity);
        try (MockedStatic<HostingStore> store = mockStatic(HostingStore.class, CALLS_REAL_METHODS);
             MockedStatic<Hosting> hosting = mockStatic(Hosting.class, CALLS_REAL_METHODS)) {
            store.when(() -> HostingStore.getDefault(any())).thenReturn(host);
            hosting.when(() -> Hosting.forProfile(any())).thenReturn(up);
            call("doHostProfile", new Class<?>[]{android.widget.TextView.class, Runnable.class}, status, null);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }
        verify(up, never()).putFile(any(), anyString(), anyString());
        assertTrue("told why: " + status.getText(), status.getText().toString().startsWith("Not published"));
        assertEquals("nothing dropped from the draft", 137, SalonStore.arr(activity, "nfts").length());
    }

    /** About 520,000 chars: 20,000 small objects, within every viewer limit and under 512 KB,
     *  yet ~9.8 MB once parsed on the JVM. The cache must weigh it by items, not chars. */
    static String denseProfile() {
        StringBuilder b = new StringBuilder("{\"a\":[");
        for (int i = 0; i < 19_990; i++) b.append("{\"k\":1,\"l\":2,\"m\":3,\"n\":4},");
        return b.append("1]}").toString();
    }

    @Test public void denseProfilesCannotPushTheCachePastItsWeight() throws Exception {
        String small = "{\"handle\":\"kept\"}", dense = denseProfile();
        assertTrue(dense.length() <= ProfileCache.MAX_ENTRY_CHARS && UntrustedJson.shallow(dense));
        get("https://host.example/small.json", small);
        for (int i = 0; i < 4; i++) {
            assertTrue(get("https://host.example/dense" + i + ".json", dense) instanceof JSONObject);
            get("https://host.example/dense" + i + ".json", dense);
        }
        assertEquals("each dense profile is fetched every time, never held", 1 + 8, fetches);
        get("https://host.example/small.json", small);
        assertEquals("and none pushed the small profile out", 9, fetches);
    }

    /* ---- review of 17f87c8: R1 image refs, R2 publisher item caps, large downloads ---- */

    static String dataUri(int chars) { String head = "data:image/png;base64,"; return head + "A".repeat(chars - head.length()); }

    @Test public void imageRefOver64000IsRefusedBeforeTagOrQueue() {
        android.widget.ImageView iv = new android.widget.ImageView(activity);
        ImageLoader.loadOver(activity, dataUri(64_001), iv);
        assertNull("the oversized ref is not kept as a tag", iv.getTag());
        String ok = dataUri(64_000);
        ImageLoader.loadOver(activity, ok, iv);
        assertSame("64,000 chars still load", ok, iv.getTag());
    }

    static List<android.widget.ImageView> images(View v, List<android.widget.ImageView> out) {
        if (v instanceof android.widget.ImageView) out.add((android.widget.ImageView) v);
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) images(((ViewGroup) v).getChildAt(i), out);
        return out;
    }

    @Test public void discoverSkipsAnOversizedAvatar() throws Exception {
        String tid = "0x" + "ab".repeat(32);
        field("mRegistryCache").set(activity, new ArrayList<>(Collections.singletonList(new SalonRegistry.Entry(tid, "https://host.example/p.json", "artist"))));
        field("mRegistryCacheTs").set(activity, System.currentTimeMillis());
        String prof = new JSONObject().put("name", "Artist").put("avatar", dataUri(70_000)).toString();
        Class<?> screens = Class.forName("com.eurobuddha.salon.MainActivity$Screen");
        for (Object s : screens.getEnumConstants()) if (s.toString().equals("DISCOVER")) field("screen").set(activity, s);
        served(prof, () -> call("render", new Class<?>[0]));
        for (android.widget.ImageView iv : images((View) field("body").get(activity), new ArrayList<>()))
            assertFalse("oversized avatar reached an image view", iv.getTag() instanceof String && ((String) iv.getTag()).length() > 64_000);
    }

    @Test public void publisherRefusesTooManyItems() throws Exception {
        JSONObject p = publishedProfile(1, false);
        JSONArray posts = new JSONArray();
        for (int i = 0; i < 25_000; i++) posts.put(new JSONObject().put("ts", i).put("text", "hi"));   // ~0.8 MB, 25,000 objects
        p.put("posts", posts);
        assertTrue("small enough by bytes", p.toString().length() < ProfileSize.MAX_BYTES);
        String msg = ProfileSize.problem(p, ProfileSize.MAX_BYTES);
        assertNotNull("a page viewers would refuse is never uploaded", msg);
        assertTrue(msg, msg.contains("too many items") && msg.contains("Posts"));

        JSONObject deep = publishedProfile(1, false);
        Object nest = "x"; for (int i = 0; i < 70; i++) nest = new JSONArray().put(nest);
        deep.put("links", new JSONArray().put(new JSONObject().put("label", "l").put("url", nest)));
        String deepMsg = ProfileSize.problem(deep, ProfileSize.MAX_BYTES);
        assertNotNull(deepMsg);
        assertTrue(deepMsg, deepMsg.contains("too many items") && deepMsg.contains("Links"));
    }

    /** One stream per thread; each blocks at end-of-body until {@code release}. Only one body may
     *  grow past 1 MiB at a time, so two 2 MiB downloads never hold more than 2 MiB + ~1 MiB. */
    @Test public void onlyOneLargeProfileDownloadAtATime() throws Exception {
        final String body = profileOfChars(2 << 20);
        final CountDownLatch release = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicLong inFlight = new java.util.concurrent.atomic.AtomicLong(), maxInFlight = new java.util.concurrent.atomic.AtomicLong();
        Method m = MainActivity.class.getDeclaredMethod("httpGetJson", String.class); m.setAccessible(true);
        final Object[] results = new Object[2];
        Thread[] threads = new Thread[2];
        for (int t = 0; t < 2; t++) {
            final int k = t;
            threads[t] = new Thread(() -> {
                try (MockedStatic<ImageLoader> img = UntrustedInputTest.opening(i -> {
                        HttpURLConnection c = mock(HttpURLConnection.class);
                        when(c.getResponseCode()).thenReturn(200);
                        when(c.getContentLengthLong()).thenReturn(-1L);
                        when(c.getInputStream()).thenAnswer(x -> new java.io.InputStream() {
                            final ByteArrayInputStream in = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
                            long mine; boolean ended;
                            @Override public int read() { throw new UnsupportedOperationException(); }
                            @Override public int read(byte[] b, int off, int len) throws java.io.IOException {
                                int n = in.read(b, off, len);
                                if (n > 0) { mine += n; maxInFlight.accumulateAndGet(inFlight.addAndGet(n), Math::max); }
                                if (n == -1 && !ended) {
                                    ended = true;
                                    try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new java.io.InterruptedIOException(); }
                                    inFlight.addAndGet(-mine);
                                }
                                return n;
                            }
                        });
                        return c;
                    })) {
                    results[k] = m.invoke(activity, "https://host.example/large" + k + ".json");
                } catch (Throwable e) { results[k] = e; }
            });
            threads[t].start();
        }
        Thread.sleep(1_500);
        long peak = maxInFlight.get();
        release.countDown();
        for (Thread t : threads) t.join(20_000);
        assertTrue("bytes in memory together: " + peak, peak <= (2L << 20) + (1L << 20) + 64 * 1024);
        for (Object r : results) assertTrue("both still load: " + r, r instanceof JSONObject);
    }

    /* ---- review of a1e5690: S1 stalls, S2 WebValidate, S3 Discover avatars ---- */

    static void setStatic(Class<?> c, String name, Object v) {
        try { Field f = c.getDeclaredField(name); f.setAccessible(true); f.set(null, v); } catch (NoSuchFieldException absent) { } catch (Exception e) { throw new RuntimeException(e); }
    }
    static java.util.concurrent.Semaphore largePermit() throws Exception {
        Field f = ProfileSize.class.getDeclaredField("LARGE"); f.setAccessible(true); return (java.util.concurrent.Semaphore) f.get(null);
    }

    /** A real local HTTP host: 1.2 MiB at once, then one more byte every 14 s. */
    static ServerSocketHolder dripHost() throws Exception { return dripHost(1_200_000); }
    /** As above with {@code prefix} bytes sent at once. */
    static ServerSocketHolder dripHost(int prefix) throws Exception {
        java.net.ServerSocket server = new java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            try (java.net.Socket s = server.accept(); java.io.OutputStream o = s.getOutputStream()) {
                o.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n{\"bio\":\"").getBytes(StandardCharsets.UTF_8));
                o.write("x".repeat(prefix).getBytes(StandardCharsets.UTF_8)); o.flush();
                while (true) { Thread.sleep(14_000); o.write('x'); o.flush(); }
            } catch (Exception closed) { }
        });
        t.setDaemon(true); t.start();
        return new ServerSocketHolder(server, t);
    }
    static final class ServerSocketHolder implements AutoCloseable {
        final java.net.ServerSocket server; final Thread thread;
        ServerSocketHolder(java.net.ServerSocket s, Thread t) { server = s; thread = t; }
        HttpURLConnection connect() throws Exception {
            HttpURLConnection c = (HttpURLConnection) new java.net.URL("http://127.0.0.1:" + server.getLocalPort() + "/p.json").openConnection();
            c.setReadTimeout(15_000); c.getResponseCode(); return c;
        }
        @Override public void close() throws Exception { thread.interrupt(); server.close(); }
    }
    /** httpGetJson on its own thread with the network replaced; null if still running after {@code waitMs}. */
    Object[] fetchOnThread(String url, org.mockito.stubbing.Answer<HttpURLConnection> conn, long waitMs) throws Exception {
        Method m = MainActivity.class.getDeclaredMethod("httpGetJson", String.class); m.setAccessible(true);
        final Object[] out = {"still running"};
        Thread t = new Thread(() -> {
            try (MockedStatic<ImageLoader> img = UntrustedInputTest.opening(conn)) { out[0] = m.invoke(activity, url); }
            catch (Throwable e) { out[0] = e; }
        });
        t.setDaemon(true); long start = System.nanoTime(); t.start(); t.join(waitMs);
        return new Object[]{out[0], (System.nanoTime() - start) / 1_000_000L};
    }

    @Test public void byteDripHostIsCutAtTheDeadlineAndFreesThePermit() throws Exception {
        setStatic(ProfileSize.class, "readBudgetMs", 2_000L);
        try (ServerSocketHolder host = dripHost()) {
            Object[] r = fetchOnThread("https://drip.example/p.json", i -> host.connect(), 8_000);
            assertNotEquals("worker freed by the deadline, not held by the drip", "still running", r[0]);
            assertNull(r[0]);
            assertTrue("took " + r[1] + " ms", (Long) r[1] < 6_000);
            assertEquals("large permit released", 1, largePermit().availablePermits());
        } finally { setStatic(ProfileSize.class, "readBudgetMs", 30_000L); }
    }

    @Test public void aStuckLargeDownloadMakesOthersGiveUpNotWait() throws Exception {
        java.util.concurrent.Semaphore large = largePermit();
        assertTrue(large.tryAcquire());   // another download holds the large permit and is stuck
        setStatic(ProfileSize.class, "readBudgetMs", 1_500L);
        try {
            String body = profileOfChars(2 << 20);
            Object[] r = fetchOnThread("https://big.example/p.json", i -> {
                HttpURLConnection c = mock(HttpURLConnection.class);
                when(c.getResponseCode()).thenReturn(200);
                when(c.getContentLengthLong()).thenReturn(-1L);
                when(c.getInputStream()).thenAnswer(x -> new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
                return c;
            }, 6_000);
            assertNotEquals("gave up instead of waiting forever", "still running", r[0]);
            assertNull(r[0]);
            JSONObject small = (JSONObject) get("https://small.example/p.json", "{\"handle\":\"s\"}");
            assertNotNull("small profiles never need the permit", small);
        } finally { large.release(); setStatic(ProfileSize.class, "readBudgetMs", 30_000L); }
    }

    static final class Recorder extends AbstractExecutorService {
        final List<Runnable> tasks = new ArrayList<>();
        public void execute(Runnable r) { tasks.add(r); }
        public void shutdown() { }
        public List<Runnable> shutdownNow() { return new ArrayList<>(); }
        public boolean isShutdown() { return false; }
        public boolean isTerminated() { return false; }
        public boolean awaitTermination(long t, TimeUnit u) { return true; }
    }

    @Test public void discoverEnrichmentNeverQueuesOnTheIoPool() throws Exception {
        List<SalonRegistry.Entry> entries = new ArrayList<>();
        for (int i = 0; i < 6; i++) entries.add(new SalonRegistry.Entry(String.format("0x%064X", i + 1), "https://slow" + i + ".example/p.json", "user" + i));
        field("mRegistryCache").set(activity, entries);
        field("mRegistryCacheTs").set(activity, System.currentTimeMillis());
        Recorder io = new Recorder();
        field("io").set(activity, io);
        try { field("discoverIo").set(activity, new Recorder()); } catch (NoSuchFieldException absent) { }
        Class<?> screens = Class.forName("com.eurobuddha.salon.MainActivity$Screen");
        for (Object s : screens.getEnumConstants()) if (s.toString().equals("DISCOVER")) field("screen").set(activity, s);
        call("render", new Class<?>[0]);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("publish/claim/restore/open share io; strangers' hosts must not queue there", 0, io.tasks.size());
    }

    @Test public void webvalidateOver2048IsNeverFetched() {
        String tid = "0x" + "c1".repeat(32);
        WebValidate.ensure(activity, tid, "https://v.example/" + "p".repeat(3_000), null);
        assertEquals("treated as not validated at once", Boolean.FALSE, WebValidate.status(tid));
    }

    @Test public void webvalidateFetchGoesThroughTheHostCheck() throws Exception {
        String tid = "0x" + "c2".repeat(32);
        Method m = WebValidate.class.getDeclaredMethod("fetchContains", String.class, String.class); m.setAccessible(true);
        final int[] opened = {0};
        try (MockedStatic<ImageLoader> img = UntrustedInputTest.opening(i -> {
                opened[0]++;
                HttpURLConnection c = mock(HttpURLConnection.class);
                when(c.getResponseCode()).thenReturn(200);
                when(c.getInputStream()).thenAnswer(x -> new ByteArrayInputStream(("token " + tid).getBytes(StandardCharsets.UTF_8)));
                return c;
            })) {
            assertEquals(true, m.invoke(null, "https://v.example/proof.txt", tid));
        }
        assertEquals("every hop is checked by ImageLoader.openChecked", 1, opened[0]);
    }

    @Test public void webvalidateQueueDropsTheOldest() throws Exception {
        Field f = WebValidate.class.getDeclaredField("EXEC"); f.setAccessible(true);
        java.util.concurrent.ThreadPoolExecutor exec = (java.util.concurrent.ThreadPoolExecutor) f.get(null);
        CountDownLatch hold = new CountDownLatch(1);
        for (int i = 0; i < 2; i++) exec.execute(() -> { try { hold.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { } });
        try {
            for (int i = 0; i < 100; i++) WebValidate.ensure(activity, String.format("0x%064X", 0xD00 + i), "https://unreachable.invalid/v", null);
            assertTrue("queue bounded, holds " + exec.getQueue().size(), exec.getQueue().size() <= 32);
            WebValidate.ensure(activity, String.format("0x%064X", 0xD00), "https://unreachable.invalid/v", null);
            assertTrue("a dropped check can be asked for again", exec.getQueue().size() <= 32);
        } finally { exec.getQueue().clear(); hold.countDown(); }
    }

    @Test public void discoverAvatarsAreCappedAt16000() throws Exception {
        String tid = "0x" + "ab".repeat(32);
        field("mRegistryCache").set(activity, new ArrayList<>(Collections.singletonList(new SalonRegistry.Entry(tid, "https://host.example/p.json", "artist"))));
        field("mRegistryCacheTs").set(activity, System.currentTimeMillis());
        String av = dataUri(20_000);
        String prof = new JSONObject().put("name", "Artist").put("avatar", av).toString();
        Class<?> screens = Class.forName("com.eurobuddha.salon.MainActivity$Screen");
        for (Object s : screens.getEnumConstants()) if (s.toString().equals("DISCOVER")) field("screen").set(activity, s);
        served(prof, () -> call("render", new Class<?>[0]));
        for (android.widget.ImageView iv : images((View) field("body").get(activity), new ArrayList<>()))
            assertNotEquals("a 20,000-char avatar loaded on a Discover card", av, iv.getTag());
    }

    /* ---- review of 8aeeb60: T1 Discover queue, T2 Discover never takes the permit, T3 Keets budget ---- */

    void showDiscover(List<SalonRegistry.Entry> entries, MainActivity a) throws Exception {
        Field cache = MainActivity.class.getDeclaredField("mRegistryCache"); cache.setAccessible(true); cache.set(a, entries);
        Field ts = MainActivity.class.getDeclaredField("mRegistryCacheTs"); ts.setAccessible(true); ts.set(a, System.currentTimeMillis());
        Field scr = MainActivity.class.getDeclaredField("screen"); scr.setAccessible(true);
        for (Object s : Class.forName("com.eurobuddha.salon.MainActivity$Screen").getEnumConstants()) if (s.toString().equals("DISCOVER")) scr.set(a, s);
        Method render = MainActivity.class.getDeclaredMethod("render"); render.setAccessible(true); render.invoke(a);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
    static List<SalonRegistry.Entry> strangers(int n, String host) {
        List<SalonRegistry.Entry> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(new SalonRegistry.Entry(String.format("0x%064X", 0xA000 + i), "https://" + host + i + ".example/p.json", "user" + i));
        return out;
    }

    /** U1: every card on a long Discover list is enriched, top-first, by the render's own two
     *  workers; nothing is dropped and the queue never holds per-card tasks. */
    @Test public void discoverEnrichesEveryCardTopFirst() throws Exception {
        MainActivity real = Robolectric.buildActivity(MainActivity.class).setup().get();   // its own, real pools
        Field nodeF = MainActivity.class.getDeclaredField("node"); nodeF.setAccessible(true); nodeF.set(real, mock(NodeApi.class));
        Field up = MainActivity.class.getDeclaredField("nodeUp"); up.setAccessible(true); up.set(real, true);
        Field pool = MainActivity.class.getDeclaredField("discoverIo"); pool.setAccessible(true);
        java.util.concurrent.ThreadPoolExecutor exec = (java.util.concurrent.ThreadPoolExecutor) pool.get(real);
        CountDownLatch hold = new CountDownLatch(1);
        for (int i = 0; i < 2; i++) exec.execute(() -> { try { hold.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { } });
        List<SalonRegistry.Entry> entries = strangers(100, "card");
        final List<String> order = new ArrayList<>();
        try {
            showDiscover(entries, real);
            List<Runnable> queued = new ArrayList<>(exec.getQueue()); exec.getQueue().clear();
            assertTrue("only workers wait, not one task per card: " + queued.size(), queued.size() <= 2);
            try (MockedStatic<ImageLoader> img = cardHosts(order)) {
                for (Runnable worker : queued) worker.run();   // the two workers, run here in turn
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            List<String> expected = new ArrayList<>();
            for (SalonRegistry.Entry e : entries) expected.add(e.url);
            assertEquals("every card fetched, top-first", expected, order);
            Set<String> shown = new HashSet<>();
            Field body = MainActivity.class.getDeclaredField("body"); body.setAccessible(true);
            for (TextView t : texts((View) body.get(real), new ArrayList<>())) shown.add(t.getText().toString());
            for (int i = 0; i < 100; i++) assertTrue("card " + i + " enriched", shown.contains("Name " + i));
            // a later render fills the cached cards at once and fetches only the rest
            order.clear();
            showDiscover(entries, real);
            queued = new ArrayList<>(exec.getQueue()); exec.getQueue().clear();
            try (MockedStatic<ImageLoader> img = cardHosts(order)) { for (Runnable worker : queued) worker.run(); }
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals("the 32 cached cards need no fetch", 100 - ProfileCache.MAX_ENTRIES, order.size());
            shown.clear();
            for (TextView t : texts((View) body.get(real), new ArrayList<>())) shown.add(t.getText().toString());
            for (int i = 0; i < 100; i++) assertTrue("card " + i + " filled from cache", shown.contains("Name " + i));
        } finally { exec.getQueue().clear(); hold.countDown(); exec.shutdownNow(); ((ExecutorService) field("io").get(real)).shutdownNow(); }
    }

    /** Serves {"name":"Name N"} for https://cardN.example/..., recording the fetch order. */
    static MockedStatic<ImageLoader> cardHosts(List<String> order) {
        return UntrustedInputTest.opening(i -> {
            String url = i.getArgument(0); order.add(url);
            HttpURLConnection c = mock(HttpURLConnection.class);
            when(c.getResponseCode()).thenReturn(200);
            String n = url.replaceAll(".*card(\\d+)\\.example.*", "$1");
            when(c.getInputStream()).thenAnswer(x -> new ByteArrayInputStream(("{\"name\":\"Name " + n + "\"}").getBytes(StandardCharsets.UTF_8)));
            return c;
        });
    }

    /** A 1x1 PNG; leading whitespace (skipped by the Base64 decoder) makes each ref distinct. */
    static final String PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=";
    static String pngRef(int i) { return "data:image/png;base64," + " ".repeat(i) + PNG; }

    /** U1: a 200-row showcase loads its images top-first, and every row is covered across renders. */
    @Test public void showcaseImagesLoadTopFirstAndAllEventually() throws Exception {
        Field f = ImageLoader.class.getDeclaredField("EXEC"); f.setAccessible(true);
        java.util.concurrent.ThreadPoolExecutor exec = (java.util.concurrent.ThreadPoolExecutor) f.get(null);
        CountDownLatch hold = new CountDownLatch(1);
        for (int i = 0; i < exec.getCorePoolSize(); i++) exec.execute(() -> { try { hold.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { } });
        JSONArray nfts = new JSONArray();
        for (int i = 0; i < 200; i++) nfts.put(new JSONObject().put("tokenid", String.format("0x%064X", i + 1)).put("name", "N" + i).put("image", pngRef(i)));
        try {
            List<android.widget.ImageView> rows = null;
            for (int pass = 1; pass <= 4; pass++) {
                ((ViewGroup) field("body").get(activity)).removeAllViews();
                call("renderNftShowcase", new Class<?>[]{JSONArray.class, String.class}, nfts, "0x" + "ab".repeat(32));
                List<Runnable> queued = new ArrayList<>(exec.getQueue()); exec.getQueue().clear();
                for (Runnable load : queued) load.run();
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                rows = images((View) field("body").get(activity), new ArrayList<>());
                assertEquals(200, rows.size());
                if (pass == 1) {
                    assertNotNull("the top row loads first", rows.get(0).getDrawable());
                    assertNotNull(rows.get(63).getDrawable());
                }
            }
            for (int i = 0; i < 200; i++) assertNotNull("row " + i + " loaded by the fourth render", rows.get(i).getDrawable());
        } finally { exec.getQueue().clear(); hold.countDown(); }
    }

    @Test public void aFailedProfileIsNotRetriedOnEveryRender() throws Exception {
        served("this is not a profile", () -> { showDiscover(strangers(1, "broken"), activity); return null; });
        served("this is not a profile", () -> { showDiscover(strangers(1, "broken"), activity); return null; });
        assertEquals("fetched once, remembered as failed", 1, fetches);
    }

    @Test public void discoverCardsNeverTakeTheLargePermitAndCapAt1Mib() throws Exception {
        String big = new JSONObject().put("name", "Big Name").put("bio", "x".repeat(2 << 20)).toString();
        final int[] minPermits = {1};
        final java.util.concurrent.Semaphore large = largePermit();
        try (MockedStatic<ImageLoader> img = UntrustedInputTest.opening(i -> {
                HttpURLConnection c = mock(HttpURLConnection.class);
                when(c.getResponseCode()).thenReturn(200);
                when(c.getInputStream()).thenAnswer(x -> new java.io.InputStream() {
                    final ByteArrayInputStream in = new ByteArrayInputStream(big.getBytes(StandardCharsets.UTF_8));
                    @Override public int read() { throw new UnsupportedOperationException(); }
                    @Override public int read(byte[] b, int off, int len) {
                        minPermits[0] = Math.min(minPermits[0], large.availablePermits());
                        return in.read(b, off, len);
                    }
                });
                return c;
            })) {
            showDiscover(strangers(1, "huge"), activity);
        }
        assertEquals("a Discover card took the large-download permit", 1, minPermits[0]);
        for (TextView t : texts((View) field("body").get(activity), new ArrayList<>()))
            assertNotEquals("an over-1 MiB profile filled a card", "Big Name", t.getText().toString());
    }

    @Test public void ownHydrateSucceedsWhileDiscoverIsFedHugeDripProfiles() throws Exception {
        Recorder cards = new Recorder();
        field("discoverIo").set(activity, cards);
        showDiscover(strangers(2, "drip"), activity);
        assertEquals(2, cards.tasks.size());
        List<ServerSocketHolder> hosts = new ArrayList<>();
        List<Thread> runners = new ArrayList<>();
        try {
            for (Runnable card : cards.tasks) {
                ServerSocketHolder host = dripHost(); hosts.add(host);
                Thread t = new Thread(() -> { try (MockedStatic<ImageLoader> img = UntrustedInputTest.opening(i -> host.connect())) { card.run(); } catch (Throwable ignored) { } });
                t.setDaemon(true); t.start(); runners.add(t);
            }
            Thread.sleep(800);   // the cards are now reading past 1 MiB, then dripping
            String mine = new JSONObject().put("bio", "b".repeat(4_000_000)).toString();
            Method hydrate = MainActivity.class.getDeclaredMethod("hydrateFromHosted", String.class, boolean.class); hydrate.setAccessible(true);
            long start = System.nanoTime();
            served(mine, () -> hydrate.invoke(activity, "https://me.example/p.json", false));
            long ms = (System.nanoTime() - start) / 1_000_000L;
            assertEquals("own 4 MB page restored in " + ms + " ms", 4_000_000, SalonStore.me(activity).optString("bio").length());
        } finally { for (ServerSocketHolder h : hosts) h.close(); for (Thread t : runners) t.join(5_000); }
    }

    @Test public void keetsProfileReadsHonourTheTotalBudget() throws Exception {
        Field session = KeetsLink.class.getDeclaredField("session"); session.setAccessible(true);
        setStatic(ProfileSize.class, "readBudgetMs", 1_500L);
        String drive = "ab".repeat(32);
        try (ServerSocketHolder host = dripHost(10)) {
            session.set(null, new KeetsLink.Session(host.server.getLocalPort(), "cd".repeat(32), drive));
            final Object[] out = {"still running"};
            Thread t = new Thread(() -> { try { out[0] = RelayResolver.resolveJson("keets://" + drive + "/salon/someone/profile.json"); } catch (Throwable e) { out[0] = e; } });
            t.setDaemon(true); long start = System.nanoTime(); t.start(); t.join(6_000);
            assertNotEquals("a Keets host dripping bytes held the read past the budget", "still running", out[0]);
            assertTrue("gave up: " + out[0], out[0] instanceof Exception);
            assertTrue((System.nanoTime() - start) / 1_000_000L < 5_000);
        } finally { session.set(null, null); setStatic(ProfileSize.class, "readBudgetMs", 30_000L); }
    }
}
