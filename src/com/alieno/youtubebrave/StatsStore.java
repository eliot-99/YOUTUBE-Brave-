package com.alieno.youtubebrave;
import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Locale;

/**
 * Local-only usage summary: ads blocked + watch/listen time.
 * Stored in SharedPreferences on the phone. Nothing leaves the device.
 * "Today" counters reset at local midnight; the finished day is archived
 * into a 7-day history for the mini chart. All-time totals never reset.
 */
public class StatsStore {
    private static final String PREFS = "stats";
    private final SharedPreferences prefs;
    private long adsToday, adsTotal, watchTodayMs, watchTotalMs;
    private int videosToday;
    private JSONObject songsToday = new JSONObject();
    private String dayKey;
    private long lastFlush = 0;
    private boolean dirty = false;

    public StatsStore(Context ctx) {
        prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        dayKey = todayKey();
        try {
            dayKey = prefs.getString("day", todayKey());
            adsToday = prefs.getLong("adsToday", 0);
            adsTotal = prefs.getLong("adsTotal", 0);
            watchTodayMs = prefs.getLong("watchTodayMs", 0);
            watchTotalMs = prefs.getLong("watchTotalMs", 0);
            videosToday = prefs.getInt("videosToday", 0);
            try { songsToday = new JSONObject(prefs.getString("songsToday", "{}")); } catch (Exception e2) { songsToday = new JSONObject(); }
        } catch (Exception e) {
            // Corrupt/wrong-typed prefs: reset stats, never crash the app.
            try { prefs.edit().clear().apply(); } catch (Exception ignored) {}
            dayKey = todayKey(); adsToday = adsTotal = watchTodayMs = watchTotalMs = 0; videosToday = 0; songsToday = new JSONObject();
        }
        try { rolloverIfNeeded(); } catch (Exception ignored) {}
    }

    public static String todayKey() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Calendar.getInstance().getTime());
    }

    /** Archive yesterday and zero today's counters when the date changes. */
    public synchronized void rolloverIfNeeded() {
        String today = todayKey();
        if (today.equals(dayKey)) return;
        try {
            JSONObject hist = new JSONObject(prefs.getString("history", "{}"));
            JSONObject d = new JSONObject();
            d.put("ads", adsToday); d.put("watchMs", watchTodayMs); d.put("videos", videosToday);
            String[] top = topSongLocked(); if (top != null) { d.put("topSong", top[0]); d.put("topSongMs", Long.parseLong(top[1])); }
            hist.put(dayKey, d);
            // keep only the last 7 archived days
            Calendar c = Calendar.getInstance(); c.add(Calendar.DAY_OF_YEAR, -7);
            String cutoff = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(c.getTime());
            java.util.Iterator<String> it = hist.keys();
            while (it.hasNext()) { String k = it.next(); if (k.compareTo(cutoff) < 0) it.remove(); }
            prefs.edit().putString("history", hist.toString()).apply();
        } catch (Exception ignored) {}
        dayKey = today; adsToday = 0; watchTodayMs = 0; videosToday = 0; songsToday = new JSONObject();
        dirty = true; flush(true);
    }

    public synchronized void addAdsBlocked(long n) {
        if (n <= 0) return;
        rolloverIfNeeded();
        adsToday += n; adsTotal += n; dirty = true; flush(false);
    }

    public synchronized void addWatchMs(long ms) {
        if (ms <= 0) return;
        rolloverIfNeeded();
        watchTodayMs += ms; watchTotalMs += ms; dirty = true; flush(false);
    }

    public synchronized void addVideo() {
        rolloverIfNeeded();
        videosToday++; dirty = true; flush(false);
    }

    /** Per-song listening history for today (title -> ms + plays), local only. */
    public synchronized void addSongMs(String title, long ms) {
        if (title == null || title.trim().isEmpty() || ms <= 0) return;
        rolloverIfNeeded();
        try {
            String t = title.trim(); if (t.length() > 120) t = t.substring(0, 120);
            JSONObject o = songsToday.optJSONObject(t);
            if (o == null) { o = new JSONObject(); songsToday.put(t, o); }
            o.put("ms", o.optLong("ms", 0) + ms);
            pruneSongsLocked();
            dirty = true; flush(false);
        } catch (Exception ignored) {}
    }
    public synchronized void noteSongPlay(String title) {
        if (title == null || title.trim().isEmpty()) return;
        rolloverIfNeeded();
        try {
            String t = title.trim(); if (t.length() > 120) t = t.substring(0, 120);
            JSONObject o = songsToday.optJSONObject(t);
            if (o == null) { o = new JSONObject(); songsToday.put(t, o); }
            o.put("plays", o.optInt("plays", 0) + 1);
            pruneSongsLocked();
            dirty = true; flush(false);
        } catch (Exception ignored) {}
    }
    private void pruneSongsLocked() {
        while (songsToday.length() > 50) {
            String worst = null; long worstMs = Long.MAX_VALUE;
            java.util.Iterator<String> it = songsToday.keys();
            while (it.hasNext()) { String k = it.next();
                long ms = songsToday.optJSONObject(k) == null ? 0 : songsToday.optJSONObject(k).optLong("ms", 0);
                if (ms < worstMs) { worstMs = ms; worst = k; } }
            if (worst == null) break; songsToday.remove(worst);
        }
    }
    private String[] topSongLocked() {
        String best = null; long bestMs = -1; int bestPlays = 0;
        java.util.Iterator<String> it = songsToday.keys();
        while (it.hasNext()) { String k = it.next(); JSONObject o = songsToday.optJSONObject(k);
            if (o == null) continue; long ms = o.optLong("ms", 0);
            if (ms > bestMs) { bestMs = ms; best = k; bestPlays = o.optInt("plays", 0); } }
        if (best == null || bestMs <= 0) return null;
        return new String[]{best, String.valueOf(bestMs), String.valueOf(bestPlays)};
    }
    /** @return {title, ms, plays} of today's most-listened song, or null. */
    public synchronized String[] topSongToday() { rolloverIfNeeded(); return topSongLocked(); }

    /** Batched writes: at most once every 5s unless forced (pause/destroy/stats open). */
    public synchronized void flush(boolean force) {
        long now = System.currentTimeMillis();
        if (!dirty || (!force && now - lastFlush < 5000)) return;
        lastFlush = now; dirty = false;
        prefs.edit()
            .putString("day", dayKey)
            .putLong("adsToday", adsToday).putLong("adsTotal", adsTotal)
            .putLong("watchTodayMs", watchTodayMs).putLong("watchTotalMs", watchTotalMs)
            .putInt("videosToday", videosToday)
            .putString("songsToday", songsToday.toString())
            .apply();
    }

    public synchronized long adsToday() { rolloverIfNeeded(); return adsToday; }
    public synchronized long adsTotal() { return adsTotal; }
    public synchronized long watchTodayMs() { rolloverIfNeeded(); return watchTodayMs; }
    public synchronized long watchTotalMs() { return watchTotalMs; }
    public synchronized int videosToday() { rolloverIfNeeded(); return videosToday; }

    /** Watch minutes for the last 7 days, oldest first, today last. */
    public synchronized long[] last7WatchMinutes() {
        rolloverIfNeeded();
        long[] out = new long[7];
        try {
            JSONObject hist = new JSONObject(prefs.getString("history", "{}"));
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            for (int i = 0; i < 7; i++) {
                Calendar c = Calendar.getInstance(); c.add(Calendar.DAY_OF_YEAR, i - 6);
                String k = f.format(c.getTime());
                if (k.equals(dayKey)) out[i] = watchTodayMs / 60000;
                else {
                    JSONObject d = hist.optJSONObject(k);
                    out[i] = d == null ? 0 : d.optLong("watchMs", 0) / 60000;
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    public static String fmtDuration(long ms) {
        long min = ms / 60000;
        if (min < 60) return min + "m";
        long h = min / 60, m = min % 60;
        return m == 0 ? h + "h" : h + "h " + m + "m";
    }

    public static String fmtCount(long n) {
        if (n < 1000) return String.valueOf(n);
        if (n < 100000) return String.format(Locale.US, "%,d", n);
        return String.format(Locale.US, "%.1fk", n / 1000.0);
    }
}
