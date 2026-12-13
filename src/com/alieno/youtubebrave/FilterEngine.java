package com.alieno.youtubebrave;
import android.content.*;
import org.json.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** Remote-updatable ad-block rules. Built-in fallback + cached remote filters.json from GitHub. */
public class FilterEngine {
    public static final String FILTER_URL =
        "https://raw.githubusercontent.com/Alieno-99/youtube-brave-app/main/filters/filters.json";
    private static final String PREFS = "filters";
    private volatile List<String> hosts = new CopyOnWriteArrayList<>();
    private volatile List<String> paths = new CopyOnWriteArrayList<>();
    private volatile List<String> hide = new CopyOnWriteArrayList<>();
    private volatile List<String> remove = new CopyOnWriteArrayList<>();
    private volatile List<String> skip = new CopyOnWriteArrayList<>();
    public volatile int version = 1;

    private static final String BUILTIN =
      "{\"version\":1,\"hosts\":[\"doubleclick.net\",\"googlesyndication.com\",\"googleadservices.com\"," +
      "\"googletagservices.com\",\"googletagmanager.com\",\"adservice.google.com\",\"ads.youtube.com\"," +
      "\"fundingchoicesmessages.google.com\"],\"paths\":[\"/pagead/\",\"/api/stats/ads\",\"/ptracking\"," +
      "\"/get_midroll_info\",\"/youtubei/v1/player/ad_break\"],\"hideSelectors\":[\"ytm-promoted-video-renderer\"," +
      "\"ytm-companion-ad-renderer\",\".ad-slot-renderer\",\"ytm-in-feed-ad-layout-renderer\"," +
      "\"ytm-display-ad-renderer\",\".ytp-ad-overlay-container\",\".ytp-ad-text-overlay\",\"ytm-ad-slot-renderer\"]," +
      "\"removeSelectors\":[\"ytm-promoted-video-renderer\",\"ytm-companion-ad-renderer\",\".ad-slot-renderer\"," +
      "\"ytm-in-feed-ad-layout-renderer\"],\"skipSelectors\":[\".ytp-ad-skip-button\",\".ytp-skip-ad-button\"," +
      "\".ytp-ad-skip-button-modern\",\".ytp-ad-overlay-close-button\"]}";

    public FilterEngine(Context ctx) {
        String cached = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("json", null);
        if (!apply(cached)) apply(BUILTIN);
        refresh(ctx);
    }
    private List<String> arr(JSONObject o, String k) throws Exception {
        List<String> out = new ArrayList<>();
        JSONArray a = o.optJSONArray(k);
        if (a != null) for (int i = 0; i < a.length(); i++) {
            String s = a.optString(i, "").trim().toLowerCase();
            if (!s.isEmpty() && s.length() < 200) out.add(s);
        }
        return out;
    }
    private List<String> arrRaw(JSONObject o, String k) throws Exception {
        List<String> out = new ArrayList<>();
        JSONArray a = o.optJSONArray(k);
        if (a != null) for (int i = 0; i < a.length(); i++) {
            String s = a.optString(i, "").trim();
            if (!s.isEmpty() && s.length() < 200 && !s.contains("'") && !s.contains("\\")) out.add(s);
        }
        return out;
    }
    public synchronized boolean apply(String json) {
        if (json == null || json.isEmpty()) return false;
        try {
            JSONObject o = new JSONObject(json);
            List<String> h = arr(o, "hosts"), p = arr(o, "paths");
            List<String> hi = arrRaw(o, "hideSelectors"), rm = arrRaw(o, "removeSelectors"), sk = arrRaw(o, "skipSelectors");
            if (h.isEmpty() || hi.isEmpty()) return false;
            hosts = new CopyOnWriteArrayList<>(h); paths = new CopyOnWriteArrayList<>(p);
            hide = new CopyOnWriteArrayList<>(hi); remove = new CopyOnWriteArrayList<>(rm);
            skip = new CopyOnWriteArrayList<>(sk); version = o.optInt("version", version);
            return true;
        } catch (Exception e) { return false; }
    }
    public void refresh(final Context ctx) {
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(FILTER_URL).openConnection();
                c.setConnectTimeout(8000); c.setReadTimeout(8000);
                c.setRequestProperty("Cache-Control", "no-cache");
                if (c.getResponseCode() != 200) return;
                BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
                StringBuilder sb = new StringBuilder(); String line;
                while ((line = r.readLine()) != null) sb.append(line);
                String json = sb.toString();
                if (apply(json)) ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString("json", json).putLong("fetched", System.currentTimeMillis()).apply();
            } catch (Exception ignored) {}
        }).start();
    }
    public boolean isAd(String host, String url) {
        if (host != null) for (String h : hosts) if (host.equals(h) || host.endsWith("." + h)) return true;
        if (url != null) for (String p : paths) if (url.contains(p)) return true;
        return false;
    }
    private String join(List<String> l) {
        StringBuilder sb = new StringBuilder();
        for (String s : l) { if (sb.length() > 0) sb.append(","); sb.append(s); }
        return sb.toString();
    }
    public String injectJs() {
        return "(function(){if(window.__ytb)return;window.__ytb=1;" +
          "try{Object.defineProperty(document,'hidden',{get:function(){return false}});" +
          "Object.defineProperty(document,'visibilityState',{get:function(){return 'visible'}});" +
          "document.addEventListener('visibilitychange',function(e){e.stopImmediatePropagation()},true);}catch(e){}" +
          "var s=document.createElement('style');s.textContent='" + join(hide) + "{display:none!important}';" +
          "(document.head||document.documentElement).appendChild(s);" +
          "setInterval(function(){try{" +
          "var skip=document.querySelector('" + join(skip) + "');if(skip)skip.click();" +
          "var player=document.querySelector('.html5-video-player');var v=document.querySelector('video');" +
          "if(player&&player.classList.contains('ad-showing')&&v){v.muted=true;v.playbackRate=16;}" +
          "else if(v&&v.playbackRate>2){v.playbackRate=1;v.muted=false;}" +
          "document.querySelectorAll('" + join(remove) + "').forEach(function(el){el.remove()});" +
          "if(window.AndroidBridge&&v)AndroidBridge.setPlaying(!v.paused&&!v.ended);" +
          "}catch(e){}},400);})();";
    }
}
