package com.amitbharat.keyboard.engine;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 100% On-Device Context & Next-Word AI Engine.
 * Learns bigram word transitions locally on the device (never in password fields,
 * zero network calls, zero third-party APIs).
 */
public final class LocalContextAiEngine {

    private static final String PREFS_NAME = "indic_kb_local_ai";
    private static final String KEY_BIGRAMS = "bigrams_json";
    private static final int MAX_ENTRIES = 180;

    private static final Map<String, Map<String, Integer>> BIGRAMS = new LinkedHashMap<>();
    private static boolean loaded = false;

    private LocalContextAiEngine() {
    }

    private static synchronized void ensureLoaded(Context context) {
        if (loaded || context == null) return;
        loaded = true;
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String raw = prefs.getString(KEY_BIGRAMS, "{}");
            JSONObject root = new JSONObject(raw);
            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String prev = keys.next();
                JSONObject nextObj = root.optJSONObject(prev);
                if (nextObj == null) continue;
                Map<String, Integer> counts = new LinkedHashMap<>();
                Iterator<String> nKeys = nextObj.keys();
                while (nKeys.hasNext()) {
                    String next = nKeys.next();
                    counts.put(next, nextObj.optInt(next, 1));
                }
                BIGRAMS.put(prev, counts);
            }
        } catch (Exception ignored) {
        }
    }

    public static synchronized void recordWord(Context context, String previousWord, String currentWord) {
        if (context == null || previousWord == null || currentWord == null) return;
        String prev = previousWord.trim().toLowerCase(Locale.ROOT);
        String curr = currentWord.trim();
        if (prev.length() < 2 || curr.length() < 2 || prev.length() > 32 || curr.length() > 32) return;

        ensureLoaded(context);
        Map<String, Integer> nextMap = BIGRAMS.get(prev);
        if (nextMap == null) {
            if (BIGRAMS.size() >= MAX_ENTRIES) {
                Iterator<String> it = BIGRAMS.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            nextMap = new LinkedHashMap<>();
            BIGRAMS.put(prev, nextMap);
        }
        Integer old = nextMap.get(curr);
        nextMap.put(curr, (old == null ? 0 : old) + 1);
        persistAsync(context.getApplicationContext());
    }

    public static synchronized List<String> predictNextWords(Context context, String previousWord, String lang) {
        if (context == null) return Collections.emptyList();
        ensureLoaded(context);

        List<String> results = new ArrayList<>();
        if (previousWord != null && !previousWord.trim().isEmpty()) {
            String key = previousWord.trim().toLowerCase(Locale.ROOT);
            Map<String, Integer> nextMap = BIGRAMS.get(key);
            if (nextMap != null && !nextMap.isEmpty()) {
                List<Map.Entry<String, Integer>> entries = new ArrayList<>(nextMap.entrySet());
                entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
                for (int i = 0; i < Math.min(3, entries.size()); i++) {
                    results.add(entries.get(i).getKey());
                }
            }
        }

        if (results.isEmpty()) {
            if ("EN".equalsIgnoreCase(lang)) {
                results.add("the");
                results.add("please");
                results.add("thanks");
            } else if ("HN".equalsIgnoreCase(lang)) {
                results.add("है");
                results.add("हैं");
                results.add("धन्यवाद");
            }
        }
        return results;
    }

    private static void persistAsync(Context appContext) {
        if (appContext == null) return;
        final String jsonSnapshot;
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<String, Map<String, Integer>> entry : BIGRAMS.entrySet()) {
                JSONObject child = new JSONObject();
                for (Map.Entry<String, Integer> sub : entry.getValue().entrySet()) {
                    child.put(sub.getKey(), sub.getValue());
                }
                root.put(entry.getKey(), child);
            }
            jsonSnapshot = root.toString();
        } catch (Exception e) {
            return;
        }
        new Thread(() -> {
            try {
                appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_BIGRAMS, jsonSnapshot)
                        .apply();
            } catch (Exception ignored) {
            }
        }).start();
    }
}
