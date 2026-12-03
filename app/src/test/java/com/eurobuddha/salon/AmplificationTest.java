package com.eurobuddha.salon;
import android.content.Context;
import android.view.View;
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
import static com.eurobuddha.salon.UntrustedInputTest.*;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Review findings N5 and N6 for 0.11.48: a shallow but very wide profile, a cache that only
 *  grows, and an OutOfMemoryError while fetching media must not take the viewer down. */
@RunWith(RobolectricTestRunner.class) @Config(sdk=33)
public class AmplificationTest {
    /** {"a":[ [],[],... ]} with {@code total} containers in all. */
    static String wide(int total) { return "{\"a\":[" + "[],".repeat(total - 3) + "[]]}"; }

    @Test public void containerCountIsCappedAt20000() {
        assertNotNull("20,000 containers parse", Util.asObject(wide(20_000)));
        assertNull("20,001 containers refused", Util.asObject(wide(20_001)));
        assertNotNull("long flat strings are not containers", Util.asObject("{\"a\":\"" + "[]".repeat(50_000) + "\"}"));
    }

    MainActivity activity;
    Field field(String name) throws Exception { Field f = MainActivity.class.getDeclaredField(name); f.setAccessible(true); return f; }
    @Before public void open() { activity = Robolectric.buildActivity(MainActivity.class).get(); activity.setTheme(R.style.Theme_StateNFT); }
    @After public void close() throws Exception { ((ExecutorService) field("io").get(activity)).shutdownNow(); }

    int fetches;
    /** httpGetJson(url) with the network replaced by {@code body}; counts real fetches in {@link #fetches}. */
    Object profile(String url, Callable<java.io.InputStream> body) throws Exception {
        Method m = MainActivity.class.getDeclaredMethod("httpGetJson", String.class); m.setAccessible(true);
        try (MockedStatic<ImageLoader> img = UntrustedInputTest.opening(i -> {
                fetches++;
                HttpURLConnection c = mock(HttpURLConnection.class);
                when(c.getResponseCode()).thenReturn(200);
                when(c.getInputStream()).thenAnswer(x -> body.call());
                return c;
            })) {
            return m.invoke(activity, url);
        } catch (InvocationTargetException e) { return e.getCause(); }
    }

    @Test public void profileCacheIsAnLruOf32() throws Exception {
        Callable<java.io.InputStream> ok = () -> new ByteArrayInputStream("{\"handle\":\"x\"}".getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < 40; i++) {
            assertTrue(profile("https://host.example/" + i + ".json", ok) instanceof JSONObject);
            if (i >= 1) profile("https://host.example/0.json", ok);   // keep the first one in use
        }
        assertEquals("one fetch per profile", 40, fetches);
        profile("https://host.example/0.json", ok); profile("https://host.example/39.json", ok);
        assertEquals("recently used and newest still cached", 40, fetches);
        profile("https://host.example/1.json", ok);
        assertEquals("least recently used was evicted", 41, fetches);
    }

    @Test public void outOfMemoryFetchingAProfileIsContained() throws Exception {
        Object r = profile("https://host.example/big.json", () -> { throw new OutOfMemoryError("probe"); });
        assertFalse("escaped: " + r, r instanceof Error);
        assertNull(r);
    }

    /** Runs the activity's io work inline, so a failure inside the task reaches this thread. */
    void inlineIo() throws Exception {
        ((ExecutorService) field("io").get(activity)).shutdownNow();
        field("io").set(activity, new AbstractExecutorService() {
            boolean down;
            public void execute(Runnable r) { r.run(); }
            public void shutdown() { down = true; }
            public List<Runnable> shutdownNow() { down = true; return new ArrayList<>(); }
            public boolean isShutdown() { return down; }
            public boolean isTerminated() { return down; }
            public boolean awaitTermination(long t, TimeUnit u) { return true; }
        });
    }
    Throwable relayMediaOom(String method, Class<?>[] types, Object... args) throws Exception {
        inlineIo();
        Method m = MainActivity.class.getDeclaredMethod(method, types); m.setAccessible(true);
        int[] fetched = {0};
        try (MockedStatic<RelayBlob> b = chunks(() -> { throw new OutOfMemoryError("probe"); }, fetched)) {
            m.invoke(activity, args);
            assertEquals(1, fetched[0]);
            return null;
        } catch (InvocationTargetException e) { return e.getCause(); }
    }

    @Test public void outOfMemoryDecryptingAVideoIsContained() throws Exception {
        Throwable t = relayMediaOom("openVideo", new Class<?>[]{String.class}, relayRef(relayManifest(10, 1, null)));
        assertNull("escaped: " + t, t);
    }

    @Test public void outOfMemoryDecryptingATrackIsContained() throws Exception {
        for (String name : new String[]{"miniTitle", "miniTime", "miniBar", "miniPlayer"}) {
            Field f = field(name); f.set(activity, f.getType().getConstructor(Context.class).newInstance(activity));
        }
        Throwable t = relayMediaOom("playTrack", new Class<?>[]{String.class, String.class}, relayRef(relayManifest(10, 1, null)), "track");
        assertNull("escaped: " + t, t);
    }
}
