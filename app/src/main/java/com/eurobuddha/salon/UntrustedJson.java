package com.eurobuddha.salon;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * The one parser for JSON that arrives from outside the app: hosted profiles, relay and
 * mesh manifests, sealed DM payloads, and token names from the chain. Android's org.json
 * recurses once per nesting level, so about 3,000 levels of {@code [} or {@code {} overflow a
 * 1 MiB thread stack with a StackOverflowError that the usual {@code catch (Exception)}
 * misses, which crashes the app. Nesting deeper than {@link #MAX_DEPTH} is refused before
 * parsing. So is a shallow but very wide document with more than {@link #MAX_CONTAINERS}
 * objects and arrays: each costs a JSONObject or JSONArray plus its backing collection, so a
 * 1 MiB profile of {@code [],[],...} would expand to hundreds of MB. Likewise more than
 * {@link #MAX_MEMBERS} values (counted by their separators): a 1 MiB {@code ["ab","ab",...]}
 * retains ~19 MB on ART. With all three caps, the worst 4 MiB profile measured 17 MB retained
 * on the JVM (about 32 MB on ART, scaling by the 1.9x ART/JVM ratio of that leaf case).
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
    static final int MAX_CONTAINERS = 20_000;
    static final int MAX_MEMBERS = 100_000;

    static JSONObject object(String text) throws JSONException {
        if (text == null || !shallow(text))
            throw new JSONException("JSON nested deeper than " + MAX_DEPTH + ", or over " + MAX_CONTAINERS
                    + " objects and arrays or " + MAX_MEMBERS + " values");
        try {
            return new JSONObject(text);
        } catch (StackOverflowError backstop) {   // unreachable if the scan above is right
            throw new JSONException("JSON nested too deeply");
        }
    }

    static boolean shallow(String s) { return items(s) >= 0; }

    /** Objects, arrays and values in {@code s} (containers plus separators), as the viewer
     *  limits count them; -1 if any limit is exceeded. ProfileCache weighs entries by it. */
    static long items(String s) {
        int depth = 0, containers = 0, members = 0;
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
                if (end < 0) break;              // org.json rejects an unterminated comment
                i = end + 1;
                continue;
            }
            if ((c == '"' || c == '\'') && tokenStart) {
                for (i++; i < n && s.charAt(i) != c; i++) if (s.charAt(i) == '\\') i++;
                tokenStart = false;
                continue;
            }
            if (c == '{' || c == '[') {
                if (++depth > MAX_DEPTH || ++containers > MAX_CONTAINERS) return -1;
                tokenStart = true;
            } else if (c == '}' || c == ']') {
                depth--;
                tokenStart = false;
            } else {   // JSONTokener also takes "=>" as a key separator, '>' straight after '='
                if ((c == ',' || c == ';') && ++members > MAX_MEMBERS) return -1;
                tokenStart = c == ',' || c == ':' || c == '=' || c == ';' || (c == '>' && i > 0 && s.charAt(i - 1) == '=');
            }
        }
        return (long) containers + members;
    }

    private UntrustedJson() {}
}
