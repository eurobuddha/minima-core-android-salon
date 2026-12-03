package com.eurobuddha.salon;

import org.json.JSONObject;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Recently fetched profiles, url -> parsed JSON, least recently used first out. Bounded by
 * weight as well as count. An entry weighs its source chars plus {@link #ITEM_WEIGHT} per
 * object, array or value: parsed, each item costs ~41-98 bytes on the JVM (measured: 9.8 MB
 * for 520,000 chars of 20,000 small objects), so weight tracks retained memory, not just
 * text. At most {@link #MAX_WEIGHT} of weight in total. A profile over {@link #MAX_ENTRY_CHARS}
 * chars, or weighing more than the whole cache, is simply not cached, so it can't evict the
 * others. Thread-safe: io workers and the UI thread share it.
 */
final class ProfileCache {
    static final int MAX_ENTRIES = 32;
    static final long MAX_WEIGHT = 2L * 1024 * 1024;
    static final int MAX_ENTRY_CHARS = 512 * 1024;
    static final int ITEM_WEIGHT = 100;

    private static final class Slot {
        final JSONObject json; final long at; final long weight;
        Slot(JSONObject json, long at, long weight) { this.json = json; this.at = at; this.weight = weight; }
    }

    private final LinkedHashMap<String, Slot> map = new LinkedHashMap<>(16, 0.75f, true);
    private long weight;

    /** The cached profile if fetched less than {@code maxAgeMs} ago, else null. */
    synchronized JSONObject get(String url, long maxAgeMs) {
        Slot s = map.get(url);
        return s != null && System.currentTimeMillis() - s.at < maxAgeMs ? s.json : null;
    }

    /** {@code source} is the text {@code json} was parsed from. */
    void put(String url, JSONObject json, String source) {
        long items = source.length() > MAX_ENTRY_CHARS ? -1 : UntrustedJson.items(source);   // scanned outside the lock
        long w = items < 0 ? Long.MAX_VALUE : source.length() + ITEM_WEIGHT * items;
        synchronized (this) {
            remove(url);
            if (w > MAX_WEIGHT) return;
            map.put(url, new Slot(json, System.currentTimeMillis(), w));
            weight += w;
            Iterator<Map.Entry<String, Slot>> eldest = map.entrySet().iterator();
            while ((map.size() > MAX_ENTRIES || weight > MAX_WEIGHT) && eldest.hasNext()) {
                weight -= eldest.next().getValue().weight;
                eldest.remove();
            }
        }
    }

    synchronized void remove(String url) {
        Slot s = map.remove(url);
        if (s != null) weight -= s.weight;
    }

    synchronized void clear() { map.clear(); weight = 0; }
}
