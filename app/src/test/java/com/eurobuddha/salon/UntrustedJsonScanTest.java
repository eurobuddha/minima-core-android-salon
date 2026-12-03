package com.eurobuddha.salon;
import org.junit.Test;
import static org.junit.Assert.*;

/** The pre-scan itself, not the StackOverflowError backstop behind it, must refuse every
 *  input that makes org.json recurse past 64 levels, and must leave real JSON alone. */
public class UntrustedJsonScanTest {
    @Test public void scanRefusesEveryBypass() {
        for (String s : UntrustedInputTest.bypasses()) assertFalse(s.substring(0, 24), UntrustedJson.shallow(s));
    }
    @Test public void scanAcceptsDepth64AndBracketsInStrings() {
        assertTrue(UntrustedJson.shallow("[".repeat(64) + "]".repeat(64)));
        assertFalse(UntrustedJson.shallow("[".repeat(65) + "]".repeat(65)));
        assertTrue(UntrustedJson.shallow("{\"bio\":\"" + "[".repeat(500) + "\\\"" + "{".repeat(500) + "\",'q':'" + "]".repeat(80) + "','u':\"https://x/a#b//c\"}"));
        assertTrue(UntrustedJson.shallow("{\"a\":1 /* [[[[ */, \"b\":[2] # [[[\n}"));
    }
}
