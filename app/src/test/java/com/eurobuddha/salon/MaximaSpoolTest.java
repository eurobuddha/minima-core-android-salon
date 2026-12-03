package com.eurobuddha.salon;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Maxima DM deliveries are spooled to disk and processed in order; none is dropped, and a full
 *  spool refuses new ones with a log line instead of losing them silently. */
@RunWith(RobolectricTestRunner.class) @Config(sdk=33, shadows = MaximaSpoolTest.SigningCertificatePackageManager.class)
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
        savedFamily = MaximaLinkReceiver.familyCertSha256;
        installMaxima(MaximaLink.MAXIMA_PKG, FAKE_FAMILY_CERT);
        MaximaLinkReceiver.familyCertSha256 = sha256(FAKE_FAMILY_CERT);   // tests can't hold the real family key
    }

    String savedFamily;
    static final byte[] FAKE_FAMILY_CERT = "test family certificate".getBytes(StandardCharsets.UTF_8);
    static final byte[] OTHER_CERT = "someone else's certificate".getBytes(StandardCharsets.UTF_8);
    static String sha256(byte[] b) throws Exception { return Hex.to(java.security.MessageDigest.getInstance("SHA-256").digest(b)); }

    /** Installs {@code owner} as the app that defines USE_MAXIMA, and Maxima signed with {@code cert}. */
    void installMaxima(String owner, byte[] cert) {
        org.robolectric.shadows.ShadowPackageManager pm = org.robolectric.Shadows.shadowOf(ctx.getPackageManager());
        android.content.pm.SigningInfo signing = org.robolectric.shadow.api.Shadow.newInstanceOf(android.content.pm.SigningInfo.class);
        org.robolectric.Shadows.shadowOf(signing).setSignatures(new android.content.pm.Signature[]{new android.content.pm.Signature(cert)});
        android.content.pm.PackageInfo maxima = new android.content.pm.PackageInfo();
        maxima.packageName = MaximaLink.MAXIMA_PKG; maxima.signingInfo = signing;
        maxima.applicationInfo = new android.content.pm.ApplicationInfo(); maxima.applicationInfo.packageName = MaximaLink.MAXIMA_PKG;
        pm.installPackage(maxima);
        android.content.pm.PermissionInfo perm = new android.content.pm.PermissionInfo();
        perm.name = MaximaLinkReceiver.USE_MAXIMA; perm.packageName = owner;
        perm.protectionLevel = android.content.pm.PermissionInfo.PROTECTION_SIGNATURE;
        pm.addPermissionInfo(perm);
    }
    @After public void cleanup() throws Exception {
        hold.countDown();
        Field app = MaximaLink.class.getDeclaredField("sApp"); app.setAccessible(true); app.set(null, null);
        MaximaLink.PENDING_SENDS.clear();
        // FileProvider caches each authority's roots statically, but every test gets a new data dir.
        Field roots = androidx.core.content.FileProvider.class.getDeclaredField("sCache"); roots.setAccessible(true);
        synchronized (roots.get(null)) { ((java.util.Map<?, ?>) roots.get(null)).clear(); }
        ctx.getSharedPreferences("salon_maxima", Context.MODE_PRIVATE).edit().clear().commit();
        MaximaLinkReceiver.familyCertSha256 = savedFamily;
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
        for (int i = 0; i < 12; i++) MaximaLinkReceiver.spool(ctx, delivery(i, big));   // spooled, not yet drained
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

    File spool() { return new File(ctx.getFilesDir(), "maxima-spool"); }
    int spooled() { File[] f = spool().listFiles((d, n) -> n.endsWith(".dm")); return f == null ? 0 : f.length; }

    /** Item 1: a tmp left by a write that was cut off is removed by the next drain. */
    @Test public void drainRemovesOrphanedTmpFiles() throws Exception {
        spool().mkdirs();
        File orphan = new File(spool(), "0000000000000000001-0000000001.tmp");
        java.nio.file.Files.write(orphan.toPath(), "partial".getBytes(StandardCharsets.UTF_8));
        hold.countDown();
        MaximaLinkReceiver.drain(ctx);
        long until = System.currentTimeMillis() + 5_000;
        while (orphan.exists() && System.currentTimeMillis() < until) Thread.sleep(20);
        assertFalse("orphaned tmp removed", orphan.exists());
    }

    /** Items 2 and 3: the broadcast thread never touches the disk, and the broadcast is held
     *  until its DM has been stored and notified (so a cached process isn't frozen first). */
    @Test public void deliveryIsSpooledOffTheMainThreadAndFinishedOnlyWhenStored() throws Exception {
        // the worker is busy with a first delivery whose processing is stalled
        new MaximaLinkReceiver().onReceive(ctx, delivery(0, "0xab01"));
        long until = System.currentTimeMillis() + 5_000;
        while (opened.get() < 1 && System.currentTimeMillis() < until) Thread.sleep(10);
        int before = spooled();
        MaximaLinkReceiver receiver = new MaximaLinkReceiver();
        BroadcastReceiver.PendingResult pr = mock(BroadcastReceiver.PendingResult.class);
        final int[] openedAtFinish = {-1};
        doAnswer(i -> { openedAtFinish[0] = opened.get(); return null; }).when(pr).finish();
        Method set = BroadcastReceiver.class.getDeclaredMethod("setPendingResult", BroadcastReceiver.PendingResult.class);
        set.setAccessible(true); set.invoke(receiver, pr);
        long start = System.nanoTime();
        receiver.onReceive(ctx, delivery(1, "0xab02"));
        assertTrue("onReceive returned at once", (System.nanoTime() - start) / 1_000_000L < 500);
        assertEquals("nothing written on the broadcast thread", before, spooled());
        verify(pr, never()).finish();
        hold.countDown();
        verify(pr, timeout(5_000)).finish();
        assertEquals("finished only after this DM was processed", 2, openedAtFinish[0]);
    }

    /* ---- the DELIVER path only trusts USE_MAXIMA when the family-signed Maxima defined it ---- */

    boolean refusedLogged() {
        for (ShadowLog.LogItem item : ShadowLog.getLogs())
            if (item.msg != null && item.msg.contains("refused a Maxima delivery") && item.msg.contains("is not defined by")) return true;
        return false;
    }
    /** Delivers one DM through a real PendingResult and waits for the broadcast to finish. */
    void deliverAndFinish() throws Exception {
        hold.countDown();
        MaximaLinkReceiver receiver = new MaximaLinkReceiver();
        BroadcastReceiver.PendingResult pr = mock(BroadcastReceiver.PendingResult.class);
        Method set = BroadcastReceiver.class.getDeclaredMethod("setPendingResult", BroadcastReceiver.PendingResult.class);
        set.setAccessible(true); set.invoke(receiver, pr);
        receiver.onReceive(ctx, delivery(7, "0xab07"));
        verify(pr, timeout(5_000)).finish();
    }

    @Test public void refusedWhenAnotherAppDefinedThePermission() throws Exception {
        installMaxima("com.squatter.app", FAKE_FAMILY_CERT);
        deliverAndFinish();
        assertEquals("nothing accepted", 0, opened.get());
        assertEquals(0, spooled());
        assertTrue("refusal logged", refusedLogged());
    }

    @Test public void refusedWhenMaximaHasTheWrongSigner() throws Exception {
        installMaxima(MaximaLink.MAXIMA_PKG, OTHER_CERT);
        deliverAndFinish();
        assertEquals("nothing accepted", 0, opened.get());
        assertTrue("refusal logged", refusedLogged());
    }

    @Test public void acceptedFromFamilySignedMaxima() throws Exception {
        deliverAndFinish();
        assertEquals("delivered", 1, opened.get());
        assertFalse(refusedLogged());
        assertEquals("the real check uses the family release key", "eca1383c9d27683a281fbe6355356267877dc2dd14d963d7cc289ca0700e517f", savedFamily);
    }

    /** A RESPONSE (pairing, DM send or mesh media reply) from a squatter is refused too. */
    @Test public void responseFromANonGenuineOwnerIsRefused() throws Exception {
        for (boolean genuine : new boolean[]{false, true}) {
            installMaxima(genuine ? MaximaLink.MAXIMA_PKG : "com.squatter.app", FAKE_FAMILY_CERT);
            ShadowLog.clear();
            String reqId = "mget-test-" + genuine;
            MaximaLink.MediaWaiter w = new MaximaLink.MediaWaiter();
            MaximaLink.PENDING_MEDIA.put(reqId, w);
            try {
                new MaximaLinkReceiver().onReceive(ctx, new Intent(MaximaLink.ACTION_RESPONSE)
                        .putExtra(MaximaLink.X_REQID, reqId).putExtra(MaximaLink.X_ERROR, "forged"));
                if (genuine) {
                    assertEquals("control: Maxima's reply is handled", 0, w.latch.getCount());
                } else {
                    assertEquals("a squatter's reply never reaches the waiting request", 1, w.latch.getCount());
                    assertNull(w.error);
                    boolean logged = false;
                    for (ShadowLog.LogItem item : ShadowLog.getLogs())
                        if (item.msg != null && item.msg.contains("refused a Maxima response")) logged = true;
                    assertTrue("refusal logged", logged);
                }
            } finally { MaximaLink.PENDING_MEDIA.remove(reqId); }
        }
    }

    @Test public void salonNoLongerDefinesThePermission() throws Exception {
        android.content.pm.PackageInfo own = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), android.content.pm.PackageManager.GET_PERMISSIONS);
        if (own.permissions != null)
            for (android.content.pm.PermissionInfo p : own.permissions) assertNotEquals(MaximaLinkReceiver.USE_MAXIMA, p.name);
    }

    /** Robolectric 4.14 has no hasSigningCertificate. This mirrors the platform
     *  (SigningDetails.hasSha256Certificate / hasCertificate): true when the certificate is one of
     *  the package's signers or in its key-rotation history; false for an unknown package. */
    @org.robolectric.annotation.Implements(className = "android.app.ApplicationPackageManager", isInAndroidSdk = false)
    public static class SigningCertificatePackageManager extends org.robolectric.shadows.ShadowApplicationPackageManager {
        @org.robolectric.annotation.Implementation
        protected boolean hasSigningCertificate(String packageName, byte[] certificate, int type) {
            try {
                android.content.pm.SigningInfo s = getPackageInfo(packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES).signingInfo;
                if (s == null) return false;
                java.util.List<android.content.pm.Signature> certs = new java.util.ArrayList<>();
                if (s.getApkContentsSigners() != null) certs.addAll(java.util.Arrays.asList(s.getApkContentsSigners()));
                if (s.getSigningCertificateHistory() != null) certs.addAll(java.util.Arrays.asList(s.getSigningCertificateHistory()));
                for (android.content.pm.Signature c : certs) {
                    byte[] have = type == android.content.pm.PackageManager.CERT_INPUT_SHA256
                            ? java.security.MessageDigest.getInstance("SHA-256").digest(c.toByteArray())
                            : type == android.content.pm.PackageManager.CERT_INPUT_RAW_X509 ? c.toByteArray() : null;
                    if (have != null && java.util.Arrays.equals(have, certificate)) return true;
                }
                return false;
            } catch (Exception e) {
                return false;
            }
        }
    }

    /** Stands in for Android: records what Salon broadcasts and which URIs it grants, and plays
     *  Maxima's reply to a media put. {@code onStage} runs when putMedia stages its file. */
    static class Recording extends android.content.ContextWrapper {
        final java.util.List<Intent> sent = new CopyOnWriteArrayList<>();
        final java.util.List<String> grants = new CopyOnWriteArrayList<>();
        Runnable onStage;
        Recording(Context base) { super(base); }
        @Override public Context getApplicationContext() { return this; }
        @Override public File getCacheDir() { if (onStage != null) onStage.run(); return super.getCacheDir(); }
        @Override public void grantUriPermission(String pkg, android.net.Uri uri, int flags) { grants.add(pkg + " " + uri); }
        @Override public void sendBroadcast(Intent i) {
            sent.add(i);
            String reqId = i.getStringExtra(MaximaLink.X_REQID);
            MaximaLink.MediaWaiter w = reqId == null ? null : MaximaLink.PENDING_MEDIA.get(reqId);
            if (w != null) { w.resultText = "{\"chunks\":[]}"; w.latch.countDown(); }
        }
    }

    Recording pairedWithMaxima() {
        Recording r = new Recording(ctx);
        r.getSharedPreferences("salon_maxima", Context.MODE_PRIVATE).edit().putBoolean("approved", true).commit();
        MaximaLink.connect(r);
        return r;
    }

    /** Control: the family-signed Maxima gets the handshake, the DM, the media and the URI grant. */
    @Test public void genuineMaximaGetsTheDmTheMediaAndTheGrant() throws Exception {
        Recording r = pairedWithMaxima();
        assertTrue(MaximaLink.isInstalled(r));
        assertTrue(MaximaLink.isReady(r));
        assertEquals(MaximaLink.ACTION_REGISTER, r.sent.get(0).getAction());
        java.util.concurrent.atomic.AtomicReference<String> failed = new java.util.concurrent.atomic.AtomicReference<>();
        MaximaLink.sendDm(r, "MxPEER", "abcd", new MaximaLink.SendCb() {
            @Override public void onSent(String status, boolean pending) { }
            @Override public void onFailed(String why) { failed.set(why); }
        });
        assertNull(failed.get());
        Intent dm = r.sent.get(r.sent.size() - 1);
        assertEquals(MaximaLink.ACTION_SEND, dm.getAction());
        assertEquals(MaximaLink.MAXIMA_PKG, dm.getPackage());
        assertEquals("MxPEER", dm.getStringExtra(MaximaLink.X_TO));
        assertEquals("0xabcd", dm.getStringExtra(MaximaLink.X_DATA));
        String ref = MaximaLink.putMedia(new byte[]{1, 2, 3}, "image/png");
        assertTrue(ref, ref.startsWith(MaximaLink.MEDIA_PREFIX));
        assertEquals(MaximaLink.ACTION_MEDIA, r.sent.get(r.sent.size() - 1).getAction());
        assertEquals(1, r.grants.size());
        assertTrue(r.grants.get(0), r.grants.get(0).startsWith(MaximaLink.MAXIMA_PKG + " content://"));
    }

    /** An app that only carries Maxima's package name (wrong signer) is never sent a DM, media or
     *  a URI grant: not on connect, not in the handshake, not on a send, not on a media put/get. */
    @Test public void aFakeMaximaGetsNoDmNoMediaAndNoGrant() throws Exception {
        installMaxima(MaximaLink.MAXIMA_PKG, OTHER_CERT);
        Recording r = pairedWithMaxima();
        assertFalse(MaximaLink.isInstalled(r));
        assertFalse(MaximaLink.isReady(r));
        MaximaLink.onRegisterResult(r, true);   // SUBSCRIBE + IDENTITY go through the same gate
        java.util.concurrent.atomic.AtomicReference<String> failed = new java.util.concurrent.atomic.AtomicReference<>();
        MaximaLink.sendDm(r, "MxPEER", "abcd", new MaximaLink.SendCb() {
            @Override public void onSent(String status, boolean pending) { }
            @Override public void onFailed(String why) { failed.set(why); }
        });
        assertNotNull("the DM fails over to the coin path at once", failed.get());
        assertTrue(MaximaLink.PENDING_SENDS.isEmpty());
        try { MaximaLink.putMedia(new byte[]{1, 2, 3}, "image/png"); fail("put to a fake Maxima"); } catch (Exception expected) { }
        try { MaximaLink.getMedia("mx1:e30", 1_000); fail("get from a fake Maxima"); } catch (Exception expected) { }
        assertEquals("nothing sent", "[]", r.sent.toString());
        assertEquals("nothing granted", "[]", r.grants.toString());
    }

    /** Genuineness is re-checked at the moment of granting: Maxima swapped for a fake after the
     *  ready check (while the file is staged) gets no grant and no broadcast. */
    @Test public void aMaximaSwappedForAFakeMidPutGetsNoGrant() throws Exception {
        Recording r = pairedWithMaxima();
        r.sent.clear();
        r.onStage = () -> installMaxima(MaximaLink.MAXIMA_PKG, OTHER_CERT);
        String why = null;
        try { MaximaLink.putMedia(new byte[]{1, 2, 3}, "image/png"); } catch (Exception e) { why = e.getMessage(); }
        assertEquals("refused at the grant, not earlier", "Maxima is not the family-signed app", why);
        assertEquals("nothing sent", "[]", r.sent.toString());
        assertEquals("nothing granted", "[]", r.grants.toString());
    }

    /** EVENT is gated too: a fake's EVENT is refused (logged), the genuine one's re-runs the handshake. */
    @Test public void eventFromAFakeMaximaIsRefused() throws Exception {
        for (boolean genuine : new boolean[]{false, true}) {
            installMaxima(MaximaLink.MAXIMA_PKG, genuine ? FAKE_FAMILY_CERT : OTHER_CERT);
            ShadowLog.clear();
            Recording r = new Recording(ctx);
            new MaximaLinkReceiver().onReceive(r, new Intent(MaximaLink.ACTION_EVENT));
            boolean logged = false;
            for (ShadowLog.LogItem item : ShadowLog.getLogs())
                if (item.msg != null && item.msg.contains("refused a Maxima event")) logged = true;
            if (genuine) {
                assertFalse(logged);
                assertEquals(MaximaLink.ACTION_REGISTER, r.sent.get(0).getAction());
            } else {
                assertTrue("refusal logged", logged);
                assertEquals("nothing sent", "[]", r.sent.toString());
            }
        }
    }
}
