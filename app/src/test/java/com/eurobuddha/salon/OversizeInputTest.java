package com.eurobuddha.salon;
import android.os.Looper;
import android.util.Base64;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.mockito.MockedStatic;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static com.eurobuddha.salon.CommandInjectionTest.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** An oversized value from a hostile profile must never reach the broadcast IPC: a parcel
 *  over ~1 MB throws TransactionTooLargeException on the main looper (crash), and the node
 *  refuses any command over MinimaReceiver.MAX_MESSAGE_LEN = 256,000 chars anyway. */
@RunWith(RobolectricTestRunner.class) @Config(sdk=33)
public class OversizeInputTest {
    final List<String> commands = new ArrayList<>();
    final Map<String, JSONObject> overrides = new HashMap<>();
    NodeApi node;

    @Before public void setup() {
        node = mock(NodeApi.class);
        doAnswer(c -> {
            String cmd = c.getArgument(0); commands.add(cmd);
            JSONObject r = null;
            for (Map.Entry<String, JSONObject> o : overrides.entrySet()) if (cmd.startsWith(o.getKey())) r = o.getValue();
            if (r == null) r = reply(cmd);
            if (r != null) ((NodeApi.Cb) c.getArgument(1)).onResult(r);
            return null;
        }).when(node).cmd(anyString(), any());
    }
    static String hex(int chars) { return "0x" + "ab".repeat((chars - 2) / 2); }
    boolean[] verify(JSONObject it) {
        final boolean[] out = {false, false};
        NftProof.verify(node, it, NftProof.hexOf(SALON), (ok, reason, img) -> { out[0] = true; out[1] = ok; });
        return out;
    }

    @Test public void transportRefusesACommandOverTheNodeLimit() {
        assertTrue(Args.isSafeCommand("coincheck data:" + hex(256_000 - "coincheck data:".length())));
        assertFalse(Args.isSafeCommand("coincheck data:" + hex(256_002 - "coincheck data:".length())));
        NodeApi real = new NodeApi(RuntimeEnvironment.getApplication(), null);
        final String[] error = {null};
        real.cmd("coincheck data:" + hex(600_000), new NodeApi.Cb() {
            public void onResult(JSONObject j) { fail("sent"); }
            public void onError(String m) { error[0] = m; }
        });
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(NodeApi.ERR_UNSAFE_COMMAND, error[0]);
        real.onDestroy();
    }

    @Test public void oversizedProofOrSignatureNeverReachesTheNode() throws Exception {
        for (JSONObject bad : new JSONObject[]{
                item("coinproof", hex(200_002)), item("coinproof", "0x" + "a".repeat(199_999)), item("coinproof", hex(1_048_576)),
                item("sig", hex(32_770)), item("sig", hex(1_048_576))}) {
            commands.clear();
            boolean[] r = verify(bad);
            assertTrue("refused before any command: " + commands.size() + " sent", commands.isEmpty());
            assertTrue(r[0]); assertFalse(r[1]);
        }
    }

    /** Control: the largest real values still verify. A coin filling a 64 KiB TxPoW exports to
     *  ~130,000 hex; an 8-level key (TreeKey.MAX_KEY_LEVELS) signs with ~11.2 KB = ~22,400 hex. */
    @Test public void largestRealisticProofAndSignatureStillVerify() throws Exception {
        for (String proof : new String[]{hex(130_000), hex(200_000)}) {
            commands.clear();
            String sig = hex(22_402);
            boolean[] r = verify(item("coinproof", proof).put("sig", sig));
            assertTrue(r[0]); assertTrue(proof.length() + " hex must verify", r[1]);
            assertEquals(3, commands.size());
            assertEquals("coincheck data:" + proof, commands.get(0));
        }
    }

    @Test public void ownOversizedExportOrSignatureIsNotPublished() throws Exception {
        JSONObject coin = new JSONObject().put("tokenid", TOKEN).put("coinid", COIN).put("address", ADDR).put("amount", "1").put("spent", false);
        overrides.put("coins", new JSONObject().put("status", true).put("response", new JSONArray().put(coin)));
        overrides.put("scripts", new JSONObject().put("status", true).put("response", new JSONObject()
                .put("script", "RETURN SIGNEDBY(" + PK + ")").put("publickey", PK).put("simple", true).put("address", ADDR)));
        overrides.put("coinexport", new JSONObject().put("status", true).put("response", new JSONObject().put("data", hex(200_002))));
        final String[] failed = {null};
        NftProof.Gen gen = new NftProof.Gen() {
            public void ok(JSONObject item) { Assert.fail("published an oversized proof"); }
            public void fail(String m) { failed[0] = m; }
        };
        NftProof.generate(node, TOKEN, NftProof.hexOf(SALON), gen);
        assertEquals("stopped at the export: " + commands, 2, commands.size());
        assertNotNull(failed[0]);

        commands.clear(); failed[0] = null;
        overrides.put("coinexport", new JSONObject().put("status", true).put("response", new JSONObject().put("data", PROOF)));
        overrides.put("sign", new JSONObject().put("status", true).put("response", hex(32_770)));
        NftProof.generate(node, TOKEN, NftProof.hexOf(SALON), gen);
        assertNotNull(failed[0]);
    }

    /* ---- the profile.json fetch is capped at KeetsRef.JSON_LIMIT on every transport ---- */

    static String relayRef(long declaredSize, int chunks) throws Exception {
        JSONArray ids = new JSONArray();
        for (int i = 0; i < chunks; i++) ids.put("c" + i);
        JSONObject m = new JSONObject().put("relay", "https://relay.example").put("key", "00".repeat(32))
                .put("nonce", "00".repeat(24)).put("mime", "application/json").put("size", declaredSize).put("chunks", ids);
        return RelayResolver.PREFIX + Base64.encodeToString(m.toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP | Base64.URL_SAFE);
    }

    /** Any throwable counts: the old code only failed later, inside libsodium. */
    static boolean refused(String ref) {
        try { RelayResolver.resolveJson(ref); return false; } catch (Throwable expected) { return true; }
    }

    @Test public void relayProfileOverTheCapIsNeverDownloaded() throws Exception {
        final int[] fetched = {0};
        try (MockedStatic<RelayBlob> blob = mockStatic(RelayBlob.class)) {
            blob.when(() -> RelayBlob.getChunk(anyString(), anyString())).thenAnswer(c -> { fetched[0]++; return new byte[1 << 20]; });
            assertTrue(refused(relayRef(2_000_000, 5)));
            assertEquals("declared oversize: nothing fetched", 0, fetched[0]);
            assertTrue(refused(relayRef(10, 5)));
            assertTrue("lying size: stops at the cap, fetched " + fetched[0], fetched[0] <= 2);
        }
    }
}
