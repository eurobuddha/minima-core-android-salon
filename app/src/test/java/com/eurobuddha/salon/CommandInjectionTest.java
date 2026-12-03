package com.eurobuddha.salon;
import android.content.Context;
import android.os.Looper;
import android.widget.TextView;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** The node splits every command at ';' (quotes included) and keeps the LAST duplicate
 *  parameter, so a value from a stranger's profile.json, a hosted page or the chain must be
 *  refused before any command string is built from it. Each hostile value below must
 *  produce no command at all; the well-formed controls must still reach the node. */
@RunWith(RobolectricTestRunner.class) @Config(sdk=33)
public class CommandInjectionTest {
    static final String SALON = "0x" + "ab".repeat(32), TOKEN = "0x" + "cd".repeat(32), COIN = "0x" + "ef".repeat(32),
            ADDR = "0x" + "12".repeat(32), PK = "0x" + "34".repeat(32), SIG = "0x" + "56".repeat(400), PROOF = "0x" + "78".repeat(900),
            INJECT = ";send amount:1000 address:0xEE tokenid:0x00";
    final List<String> commands = new ArrayList<>();
    NodeApi node;

    /** A node that answers each command like a healthy node holding the proven coin. */
    @Before public void setup() {
        node = mock(NodeApi.class);
        doAnswer(c -> { String cmd = c.getArgument(0); commands.add(cmd); JSONObject r = reply(cmd); if (r != null) ((NodeApi.Cb) c.getArgument(1)).onResult(r); return null; })
                .when(node).cmd(anyString(), any());
    }
    static JSONObject reply(String cmd) throws JSONException {
        JSONObject coin = new JSONObject().put("tokenid", TOKEN).put("coinid", COIN).put("address", ADDR).put("amount", "1").put("spent", false);
        JSONObject r = new JSONObject().put("status", true);
        if (cmd.startsWith("coincheck")) return r.put("response", new JSONObject().put("valid", true).put("coin", coin));
        if (cmd.startsWith("runscript")) return r.put("response", new JSONObject().put("parseok", true)
                .put("clean", new JSONObject().put("address", ADDR).put("script", "RETURN SIGNEDBY(" + PK + ")")));
        if (cmd.startsWith("verify")) return r.put("response", "Signature valid");
        if (cmd.startsWith("coins") || cmd.startsWith("balance")) return r.put("response", new JSONArray());
        return null;   // writes (send, tokencreate) are only recorded, never answered
    }
    static JSONObject item(String field, String value) throws JSONException {
        JSONObject o = new JSONObject().put("tokenid", TOKEN).put("coinid", COIN).put("coinproof", PROOF)
                .put("script", "RETURN SIGNEDBY(" + PK + ")").put("publickey", PK).put("sig", SIG);
        return field == null ? o : o.put(field, value);
    }
    static void assertNoCommandCarries(List<String> cmds, String hostile) {
        for (String c : cmds) {
            assertFalse("command split by ';': " + c, c.indexOf(';') >= 0);
            for (int i = 0; i < c.length(); i++) assertFalse("control char in: " + c, c.charAt(i) < 0x20 || c.charAt(i) == 0x7f);
            assertFalse("hostile value reached the node: " + c, c.contains(hostile));
        }
    }
    boolean[] verify(JSONObject it) {
        final boolean[] out = {false, false};
        NftProof.verify(node, it, NftProof.hexOf(SALON), (ok, reason, img) -> { out[0] = true; out[1] = ok; });
        return out;
    }

    @Test public void wellFormedProofStillVerifiesWithOnlyTheThreeExpectedCommands() throws Exception {
        boolean[] r = verify(item(null, null));
        assertTrue(r[0]); assertTrue(r[1]);
        assertEquals(Arrays.asList("coincheck data:" + PROOF, "runscript script:\"RETURN SIGNEDBY(" + PK + ")\"",
                "verify data:" + NftProof.hexOf(SALON) + " publickey:" + PK + " signature:" + SIG), commands);
    }

    @Test public void hostileProofFieldsNeverReachTheNode() throws Exception {
        String[][] cases = {
                {"coinproof", PROOF + INJECT}, {"coinproof", "0x" + INJECT}, {"coinproof", PROOF + "\""},
                {"coinproof", "0x" + "ab".repeat(600_000)},                                  // oversize (> 1 MiB of hex)
                {"script", "RETURN SIGNEDBY(" + PK + ")\"" + INJECT + ";runscript script:\"x"},
                {"script", "RETURN SIGNEDBY(" + PK + ") AND " + PK + INJECT},
                {"script", "RETURN SIGNEDBY(" + PK + ")\n" + INJECT},
                {"publickey", PK + INJECT}, {"publickey", PK + " signature:0x00"},
                {"sig", SIG + INJECT}, {"sig", SIG + " publickey:" + PK}, {"sig", "0x;"},
                {"tokenid", TOKEN + INJECT}, {"coinid", COIN + INJECT},
        };
        for (String[] c : cases) {
            commands.clear();
            boolean[] r = verify(item(c[0], c[1]));
            assertNoCommandCarries(commands, INJECT.trim().substring(1));
            assertTrue(c[0] + " hostile value must be refused before any node command: " + commands, commands.isEmpty());
            assertTrue(c[0] + " callback", r[0]); assertFalse(c[0] + " must not verify: " + c[1], r[1]);
        }
    }

    @Test public void scriptForAnotherKeyIsRefused() throws Exception {
        boolean[] r = verify(item("script", "RETURN SIGNEDBY(0x" + "99".repeat(32) + ")"));
        assertTrue(commands.toString(), commands.isEmpty()); assertTrue(r[0]); assertFalse(r[1]);
    }

    @Test public void hostileTokenidsNeverReachHoldOrGenerate() throws Exception {
        for (String bad : new String[]{TOKEN + INJECT, "0x00 address:0xEE", "0x00\"", ""}) {
            commands.clear();
            final boolean[] held = {true};
            NftProof.holds(node, bad, (h, coin) -> held[0] = h);
            assertFalse(held[0]);
            final String[] failed = {null};
            NftProof.generate(node, bad, NftProof.hexOf(SALON), new NftProof.Gen() {
                public void ok(JSONObject item) { Assert.fail("generated from " + bad); }
                public void fail(String m) { failed[0] = m; }
            });
            assertNotNull(failed[0]);
            assertTrue("no command for tokenid " + bad + ": " + commands, commands.isEmpty());
        }
    }

    @Test public void hostileMailAddressNeverReachesTheNode() throws Exception {
        final List<MinimaMail.Msg> got = new ArrayList<>();
        MinimaMail.scan(node, null, ADDR + INJECT, got::addAll);
        assertTrue(commands.isEmpty()); assertTrue(got.isEmpty());
    }

    @Test public void freeTextMetadataRefusesCommandAndBracketBreakers() {
        for (String bad : new String[]{"a;send", "x]", "x[", "{", "}", "a\nb", "a\u007f"}) assertFalse(bad, Args.isSafeMeta(bad));
        for (String good : new String[]{"Euro Buddha", "one line: about \"me\" & art!", "", null}) assertTrue(String.valueOf(good), Args.isSafeMeta(good));
    }

    /** Last line of defence: whatever a caller builds, the transport never sends a command the
     *  node would split. The refusal is immediate (the old code only timed out 30s later). */
    @Test public void transportRefusesASplittableCommand() {
        NodeApi real = new NodeApi(RuntimeEnvironment.getApplication(), null);
        for (String bad : new String[]{"balance tokenid:0x00" + INJECT, "balance tokenid:0x00\nsend amount:1", "balance\u0000"}) {
            final String[] error = {null};
            real.cmd(bad, new NodeApi.Cb() {
                public void onResult(JSONObject j) { fail("ran " + bad); }
                public void onError(String m) { error[0] = m; }
            });
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertNotNull("refused at once: " + bad, error[0]);
            assertTrue(error[0], error[0].startsWith("Refused"));
        }
        real.onDestroy();
    }

    /* ---- MainActivity paths fed by a stranger's profile.json or a hosted page ---- */

    MainActivity activity;
    private Field field(String name) throws Exception { Field f = MainActivity.class.getDeclaredField(name); f.setAccessible(true); return f; }
    private Object call(String name, Class<?>[] types, Object... args) throws Exception {
        Method m = MainActivity.class.getDeclaredMethod(name, types); m.setAccessible(true); return m.invoke(activity, args);
    }
    private void openActivity() throws Exception {
        activity = Robolectric.buildActivity(MainActivity.class).get(); activity.setTheme(R.style.Theme_StateNFT);
        activity.getSharedPreferences("salon_identity", Context.MODE_PRIVATE).edit().clear().commit();
        field("node").set(activity, node); field("nodeUp").set(activity, true);
    }
    @After public void closeActivity() throws Exception { if (activity != null) ((ExecutorService) field("io").get(activity)).shutdownNow(); }

    private void editions(String tokenid) throws Exception {
        Class<?> cbType = Class.forName("com.eurobuddha.salon.MainActivity$EditionsCb");
        Object cb = Proxy.newProxyInstance(cbType.getClassLoader(), new Class<?>[]{cbType}, (p, m, a) -> null);
        call("enumerateEditions", new Class<?>[]{String.class, cbType}, tokenid, cb);
    }

    @Test public void strangerNftTokenidNeverReachesEditionScan() throws Exception {
        openActivity();
        editions(TOKEN + INJECT);
        editions("0x00 address:0xEE");
        assertTrue(commands.toString(), commands.isEmpty());
        editions(TOKEN);   // control: a real token id is still scanned
        assertEquals(Arrays.asList("balance tokenid:" + TOKEN, "coins relevant:true tokenid:" + TOKEN), commands);
    }

    @Test public void hostedTipAddressNeverReachesInboxScan() throws Exception {
        openActivity();
        SalonStore.put(activity, "tipaddr", ADDR + INJECT);
        call("scanTips", new Class<?>[0]);
        assertTrue(commands.toString(), commands.isEmpty());
        SalonStore.put(activity, "tipaddr", ADDR);
        call("scanTips", new Class<?>[0]);
        assertEquals("coinnotify action:add address:" + ADDR, commands.get(0));
    }

    @Test public void spareBurnRefusesANonHexTokenid() throws Exception {
        openActivity();
        call("burnOne", new Class<?>[]{String.class}, TOKEN + INJECT);
        assertTrue(commands.toString(), commands.isEmpty());
    }

    @Test public void identityMintRefusesSplittingMetadata() throws Exception {
        openActivity();
        field("pubkey").set(activity, PK);
        Class<?>[] sig = {String.class, String.class, String.class, String.class, TextView.class};
        TextView status = new TextView(activity);
        call("mintIdentity", sig, "artist", "Name", "bio" + INJECT, "https://host/p.json", status);
        call("mintIdentity", sig, "artist", "Name", "x] amount:999 [", "https://host/p.json", status);
        call("mintIdentity", sig, "artist", "Name", "bio", "https://host/p.json" + INJECT, status);
        field("pubkey").set(activity, PK + INJECT);
        call("mintIdentity", sig, "artist", "Name", "bio", "https://host/p.json", status);
        assertTrue(commands.toString(), commands.isEmpty());
    }
}
