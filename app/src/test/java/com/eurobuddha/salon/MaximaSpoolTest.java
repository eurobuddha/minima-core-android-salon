package com.eurobuddha.salon;
import android.content.Context;
import android.content.Intent;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Maxima DM deliveries are spooled to disk and processed in order; none is dropped, and a full
 *  spool refuses new ones with a log line instead of losing them silently. */
@RunWith(RobolectricTestRunner.class) @Config(sdk=33)
public class MaximaSpoolTest {
    Context ctx; Field crypto; Object savedCrypto;
    final AtomicInteger opened = new AtomicInteger();
    final CountDownLatch hold = new CountDownLatch(1);

    @Before public void setup() throws Exception {
        ctx = RuntimeEnvironment.getApplication();
        crypto = SalonComms.class.getDeclaredField("CRYPTO"); crypto.setAccessible(true); savedCrypto = crypto.get(null);
        LocalEcCryptoProvider c = mock(LocalEcCryptoProvider.class);
        when(c.open(anyString())).thenAnswer(i -> {
            if (opened.incrementAndGet() == 1) hold.await(10, TimeUnit.SECONDS);   // the first one stalls the worker
            return new Opened(true, "aa".repeat(64), ("{\"from\":\"x\",\"body\":\"hi\",\"id\":\"" + opened.get() + "\"}").getBytes(StandardCharsets.UTF_8));
        });
        crypto.set(null, c);
        ShadowLog.clear();
    }
    @After public void cleanup() throws Exception {
        hold.countDown();
        crypto.set(null, savedCrypto);
        File dir = new File(ctx.getFilesDir(), "maxima-spool");
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) f.delete();
    }
    static Intent delivery(int i, String hex) {
        return new Intent(MaximaLink.ACTION_DELIVER).putExtra(MaximaLink.X_APPLICATION, MaximaLink.APPLICATION)
                .putExtra(MaximaLink.X_MSGID, "m" + i).putExtra(MaximaLink.X_DATA, hex);
    }
    void awaitOpened(int n) throws Exception {
        long until = System.currentTimeMillis() + 15_000;
        while (opened.get() < n && System.currentTimeMillis() < until) Thread.sleep(20);
    }

    @Test public void noDeliveryIsDroppedWhileTheWorkerIsBusy() throws Exception {
        for (int i = 0; i < 200; i++) new MaximaLinkReceiver().onReceive(ctx, delivery(i, "0xabcd" + String.format("%04x", i)));
        hold.countDown();
        awaitOpened(200);
        assertEquals("every delivery processed", 200, opened.get());
    }

    @Test public void aFullSpoolRefusesWithALogLineNeverSilently() throws Exception {
        String big = "0x" + "ab".repeat(450_000);   // ~900 KB each; 12 of them exceed the 8 MiB spool
        for (int i = 0; i < 12; i++) new MaximaLinkReceiver().onReceive(ctx, delivery(i, big));
        boolean logged = false;
        for (ShadowLog.LogItem item : ShadowLog.getLogs())
            if (item.msg != null && item.msg.contains("refused a Maxima delivery") && item.msg.contains("spool full")) logged = true;
        assertTrue("refusal logged", logged);
        long used = 0;
        File[] files = new File(ctx.getFilesDir(), "maxima-spool").listFiles();
        if (files != null) for (File f : files) used += f.length();
        assertTrue("spool within its bound: " + used, used <= 8L * 1024 * 1024);
        hold.countDown();
    }
}
