package com.eurobuddha.salon;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * The one parser for JSON that arrives from outside the app: hosted profiles, relay and
 * mesh manifests, sealed DM payloads, and token names from the chain. Android's org.json
 * recurses once per nesting level, so about 3,000 levels of {@code [} or {@code {} overflow a
 * 1 MiB thread stack with a StackOverflowError that the usual {@code catch (Exception)}
 * misses, which crashes the app. Nesting deeper than {@link #MAX_DEPTH} is refused before
 * parsing.
 *
 * <p>The pre-scan follows Android's JSONTokener, which is lenient. Strings may use
 * {@code "} or {@code '} with backslash escapes, and start only where a value or key may
 * start (the text start, or after {@code { [ , : = ; =>}). Comments {@code #}, {@code //} and
 * {@code /* *}{@code /} are skipped, and anything else is a literal. Where the two might
 * disagree, the scan counts a bracket that org.json would not, so it can only refuse too
 * much, never too little.
 */
final class UntrustedJson {

    static final int MAX_DEPTH = 64;

    static JSONObject object(String text) throws JSONException {
        if (text == null || !shallow(text)) throw new JSONException("JSON nested deeper than " + MAX_DEPTH);
        try {
            return new JSONObject(text);
        } catch (StackOverflowError backstop) {   // unreachable if the scan above is right
            throw new JSONException("JSON nested too deeply");
        }
    }

    static boolean shallow(String s) {
        int depth = 0;
        boolean tokenStart = true;
        final int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') continue;
            if (c == '#' || (c == '/' && i + 1 < n && s.charAt(i + 1) == '/')) {
                while (i + 1 < n && s.charAt(i + 1) != '\n' && s.charAt(i + 1) != '\r') i++;
                continue;
            }
            if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                int end = s.indexOf("*/", i + 2);
                if (end < 0) return true;        // org.json rejects an unterminated comment
                i = end + 1;
                continue;
            }
            if ((c == '"' || c == '\'') && tokenStart) {
                for (i++; i < n && s.charAt(i) != c; i++) if (s.charAt(i) == '\\') i++;
                tokenStart = false;
                continue;
            }
            if (c == '{' || c == '[') {
                if (++depth > MAX_DEPTH) return false;
                tokenStart = true;
            } else if (c == '}' || c == ']') {
                depth--;
                tokenStart = false;
            } else {   // JSONTokener also takes "=>" as a key separator, '>' straight after '='
                tokenStart = c == ',' || c == ':' || c == '=' || c == ';' || (c == '>' && i > 0 && s.charAt(i - 1) == '=');
            }
        }
        return true;
    }

    private UntrustedJson() {}
}
