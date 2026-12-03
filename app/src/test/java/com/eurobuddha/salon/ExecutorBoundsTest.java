package com.eurobuddha.salon;
import android.content.BroadcastReceiver;
import android.widget.ImageView;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.util.concurrent.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** Self-audit of 0.11.48: no executor or queue in the app grows with what strangers send. */
@RunWith(RobolectricTestRunner.class) @Config(sdk=33)
public class ExecutorBoundsTest {
    static Object staticField(Class<?> c, String name) throws Exception { Field f = c.getDeclaredField(name); f.setAccessible(true); return f.get(null); }

    /** Item 5: with the decoders busy, 300 loads keep the FIRST 64 queued (the top of the page)
     *  and drop the rest; bf9dc73 kept the last 64, so the top never loaded. */
    @Test public void imageLoadQueueIsBoundedAndKeepsTheTop() throws Exception {
        ThreadPoolExecutor exec = (ThreadPoolExecutor) staticField(ImageLoader.class, "EXEC");
        CountDownLatch hold = new CountDownLatch(1);
        for (int i = 0; i < exec.getCorePoolSize(); i++) exec.execute(() -> { try { hold.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { } });
        android.app.Activity act = Robolectric.buildActivity(android.app.Activity.class).setup().get();
        ImageView[] views = new ImageView[300];
        try {
            for (int i = 0; i < 300; i++) { views[i] = new ImageView(act); ImageLoader.loadOver(act, WeightBoundTest.pngRef(1000 + i), views[i]); }
            assertTrue("image queue holds " + exec.getQueue().size(), exec.getQueue().size() <= 64);
            java.util.List<Runnable> queued = new java.util.ArrayList<>(exec.getQueue()); exec.getQueue().clear();
            for (Runnable load : queued) load.run();
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            assertNotNull("the first image loads", views[0].getDrawable());
            assertNotNull(views[63].getDrawable());
            assertNull("the 65th waits for a later render", views[64].getDrawable());
        } finally { exec.getQueue().clear(); hold.countDown(); }
    }

    @Test public void cancelledDeadlinesLeaveTheWatchdogQueue() throws Exception {
        ScheduledThreadPoolExecutor dog = (ScheduledThreadPoolExecutor) staticField(ImageLoader.class, "WATCHDOG");
        int before = dog.getQueue().size();
        for (int i = 0; i < 100; i++) ImageLoader.disconnectAt(mock(HttpURLConnection.class), System.nanoTime() + 60_000_000_000L).cancel(false);
        assertEquals("cancelled guards (and their connections) are not kept for 60 s", before, dog.getQueue().size());
    }

    @Test public void inboundBroadcastWorkIsBoundedAndAlwaysFinished() throws Exception {
        CountDownLatch hold = new CountDownLatch(1);
        BroadcastReceiver.PendingResult[] results = new BroadcastReceiver.PendingResult[200];
        try {
            for (int i = 0; i < 200; i++) {
                results[i] = mock(BroadcastReceiver.PendingResult.class);
                SalonNotifyReceiver.inBackground(results[i], () -> { try { hold.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { } });
            }
            ThreadPoolExecutor inbound = (ThreadPoolExecutor) staticField(SalonNotifyReceiver.class, "INBOUND");
            assertTrue("no thread per broadcast: " + inbound.getPoolSize(), inbound.getPoolSize() <= 2);
            assertTrue("queue holds " + inbound.getQueue().size(), inbound.getQueue().size() <= 64);
            verify(results[0], never()).finish();   // running
            verify(results[2]).finish();            // dropped from the queue, its broadcast still finished
        } finally { hold.countDown(); }
        Thread.sleep(500);
        for (int i = 200 - 64; i < 200; i++) verify(results[i], timeout(5_000)).finish();
    }
}
