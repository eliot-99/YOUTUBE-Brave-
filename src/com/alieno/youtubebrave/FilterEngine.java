package com.alieno.youtubebrave;
import android.content.*;
import org.json.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** Remote-updatable ad-block rules. Built-in fallback + cached remote filters.json from GitHub. */
public class FilterEngine {
    // Pages mirror first: GitHub account suspension must not freeze ad-block updates.
    public static final String[] FILTER_URLS = {
        "https://youtube-brave-app.pages.dev/filters/filters.json",
        "https://raw.githubusercontent.com/Alieno-99/youtube-brave-app/main/filters/filters.json"
    };
    private static final String PREFS = "filters";
    private volatile List<String> hosts = new CopyOnWriteArrayList<>();
    private volatile List<String> paths = new CopyOnWriteArrayList<>();
    private volatile List<String> hide = new CopyOnWriteArrayList<>();
    private volatile List<String> remove = new CopyOnWriteArrayList<>();
    private volatile List<String> skip = new CopyOnWriteArrayList<>();
    public volatile int version = 1;
    private volatile java.util.Set<String> hostSet = java.util.Collections.emptySet();
    private volatile String cachedInject = null;

    private static final String BUILTIN =
      "{\"version\":7,\"hosts\":[\"doubleclick.net\",\"googlesyndication.com\",\"googleadservices.com\"," +
      "\"googletagservices.com\",\"googletagmanager.com\",\"adservice.google.com\",\"ads.youtube.com\"," +
      "\"fundingchoicesmessages.google.com\"],\"paths\":[\"/pagead/\",\"/api/stats/ads\",\"/ptracking\"," +
      "\"/get_midroll_info\",\"/youtubei/v1/player/ad_break\"],\"hideSelectors\":[\"ytm-promoted-video-renderer\"," +
      "\"ytm-companion-ad-renderer\",\".ad-slot-renderer\",\"ytm-in-feed-ad-layout-renderer\"," +
      "\"ytm-display-ad-renderer\",\".ytp-ad-overlay-container\",\".ytp-ad-text-overlay\",\"ytm-ad-slot-renderer\"]," +
      "\"removeSelectors\":[\"ytm-promoted-video-renderer\",\"ytm-companion-ad-renderer\",\".ad-slot-renderer\"," +
      "\"ytm-in-feed-ad-layout-renderer\"],\"skipSelectors\":[\".ytp-ad-skip-button\",\".ytp-skip-ad-button\"," +
      "\".ytp-ad-skip-button-modern\",\".ytp-ad-overlay-close-button\"]}";

    public FilterEngine(Context ctx) {
        try {
            String cached = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("json", null);
            boolean ok = false;
            try { ok = cached != null && new JSONObject(cached).optInt("version", 0) >= 4 && apply(cached); } catch (Exception ignored) {}
            if (!ok) apply(BUILTIN);
        } catch (Exception e) { apply(BUILTIN); }
        try { refresh(ctx); } catch (Exception ignored) {}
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
            if (o.optInt("version", 0) < 4) return false; // v3 blanked feed, never re-apply
            List<String> h = arr(o, "hosts"), p = arr(o, "paths");
            List<String> hi = arrRaw(o, "hideSelectors"), rm = arrRaw(o, "removeSelectors"), sk = arrRaw(o, "skipSelectors");
            if (h.isEmpty() || hi.isEmpty()) return false;
            hosts = new CopyOnWriteArrayList<>(h); hostSet = new java.util.HashSet<>(h); paths = new CopyOnWriteArrayList<>(p); cachedInject = null;
            hide = new CopyOnWriteArrayList<>(hi); remove = new CopyOnWriteArrayList<>(rm);
            skip = new CopyOnWriteArrayList<>(sk); version = o.optInt("version", version);
            return true;
        } catch (Exception e) { return false; }
    }
    public void refresh(final Context ctx) {
        new Thread(() -> {
            for (String url : FILTER_URLS) {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(8000); c.setReadTimeout(8000);
                    c.setRequestProperty("Cache-Control", "no-cache");
                    if (c.getResponseCode() != 200) continue;
                    BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
                    StringBuilder sb = new StringBuilder(); String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                    String json = sb.toString();
                    if (apply(json)) {
                        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                            .edit().putString("json", json).putLong("fetched", System.currentTimeMillis()).apply();
                        return;
                    }
                } catch (Exception ignored) {}
            }
        }).start();
    }
    public boolean isAd(String host, String url) {
        // Safety: content must never be blocked (v3 blanked the feed).
        if (host != null && (host.endsWith("googlevideo.com") || host.endsWith("ytimg.com")
                || host.endsWith("gstatic.com") || host.equals("www.youtube.com")
                || host.equals("m.youtube.com") || host.equals("youtubei.googleapis.com"))) {
            if (url == null || !(url.contains("/pagead/") || url.contains("/api/stats/ads")
                    || url.contains("/get_midroll_info") || url.contains("/player/ad_break"))) return false;
        }
        if (host != null) { String s = host; java.util.Set<String> hs = hostSet;
            while (true) { if (hs.contains(s)) return true; int i = s.indexOf('.'); if (i < 0) break; s = s.substring(i + 1); } }
        if (url != null) for (String p : paths) if (url.contains(p)) return true;
        return false;
    }
    private String join(List<String> l) {
        StringBuilder sb = new StringBuilder();
        for (String s : l) { if (sb.length() > 0) sb.append(","); sb.append(s); }
        return sb.toString();
    }
    /** Light re-assert for watchdog/media commands: no 50KB logo script re-parse. */
    public String reassertJs() {
        return "(function(){try{if(window.__ytbEnsureLogo)window.__ytbEnsureLogo();if(window.__ytbStartTick)window.__ytbStartTick();}catch(e){}})();";
    }
    public String injectJs() {
        String c = cachedInject; if (c != null) return c;
        String js = "(function(){try{if(!window.__ytbRealHidden){var d=Object.getOwnPropertyDescriptor(Document.prototype,'hidden');" +
          "window.__ytbRealHidden=d&&d.get?function(){try{return d.get.call(document)}catch(e){return false}}:function(){return false};}}catch(e){}" +
          "try{Object.defineProperty(document,'hidden',{get:function(){return false},configurable:true});" +
          "Object.defineProperty(document,'visibilityState',{get:function(){return 'visible'},configurable:true});" +
          "document.hasFocus=function(){return true};}catch(e){}" +
          "try{if(!window.__ytbPrune){window.__ytbPrune=1;" +
          "var __del=function(n,d){if(!n||typeof n!=='object'||d>6)return;delete n.adPlacements;delete n.playerAds;delete n.adSlots;delete n.adBreaks;delete n.adBreakParams;delete n.adBreakHeartbeatParams;try{if(n.auxiliaryUi&&n.auxiliaryUi.messageRenderers)delete n.auxiliaryUi.messageRenderers.enforcementMessageViewModel;}catch(e){}for(var k in n)__del(n[k],d+1);};" +
          "var __jp=JSON.parse;JSON.parse=function(x,r){var o=__jp(x,r);try{if(typeof x!=='string'||x.indexOf('adPlacements')>-1||x.indexOf('playerAds')>-1||x.indexOf('adSlots')>-1||x.indexOf('adBreak')>-1||x.indexOf('enforcementMessage')>-1)__del(o,0);}catch(e){}return o;};" +
          "try{if(window.Response&&Response.prototype.json){var __rj=Response.prototype.json;Response.prototype.json=function(){return __rj.apply(this,arguments).then(function(o){try{__del(o,0);}catch(e){}return o;});};}}catch(e){}" +
          "try{var __js=JSON.stringify;JSON.stringify=function(v){var out=__js.apply(this,arguments);try{if(typeof out==='string'&&out.indexOf('\"videoId\"')>-1&&out.indexOf('contentPlaybackContext\":{')>-1&&out.indexOf('isInlinePlaybackNoAd')<0)out=out.replace('contentPlaybackContext\":{','contentPlaybackContext\":{\"isInlinePlaybackNoAd\":true,');}catch(e){}return out;};}catch(e){}" +
          "}}catch(e){}" +
          // Hide the YouTube header logo with CSS only (no overlay rectangle).
          // visibility (not display) keeps the header layout/space intact so
          // Gurudev's own logo can be placed there later. Idempotent and run
          // before the __ytb guard so every inject re-asserts it after SPA nav.
          "try{if(!document.getElementById('__ytbLogoHide')){var __ls=document.createElement('style');__ls.id='__ytbLogoHide';" +
          "__ls.textContent='ytm-home-logo>*:not(.__ytbBraveLogo),.mobile-topbar-logo>*:not(.__ytbBraveLogo),ytm-mobile-topbar-renderer a[aria-label=\"YouTube Home\"]>*:not(.__ytbBraveLogo),ytd-topbar-logo-renderer>*:not(.__ytbBraveLogo),a#logo>*:not(.__ytbBraveLogo){visibility:hidden!important;opacity:0!important}img.__ytbBraveLogo{visibility:visible!important;opacity:1!important}ytm-open-app-button,.mobile-topbar-open-app,a[href^=\"youtube://\"],a[href*=\"play.google.com/store/apps/details?id=com.google.android.youtube\"]{display:none!important}';" +
          "(document.head||document.documentElement).appendChild(__ls);}}catch(e){}" +
          "try{window.__ytbEnsureLogo=function(){try{var host=document.querySelector('ytm-home-logo')||document.querySelector('.mobile-topbar-logo')||document.querySelector('a#logo');if(!host)return;" +
          // Exact YouTube logo slot: same header row as the search icon,
          // left-aligned and vertically centred (20px tall like the original).
          // Absolute inside the header row so it can never flow down over chips.
          "var header=host.closest? (host.closest('.mobile-topbar-header')||host.parentElement):host.parentElement;if(!header)return;" +
          "try{if(getComputedStyle(header).position==='static')header.style.position='relative';}catch(e){}" +
          "var img=document.querySelector('img.__ytbBraveLogo');" +
          "if(!img){img=document.createElement('img');img.className='__ytbBraveLogo';img.alt='BraveTube';" +
          "img.onclick=function(){location.href='/'};img.src='" + BraveLogo.DATA_URI + "';}" +
          "img.style.cssText='position:absolute;left:12px;top:50%;transform:translateY(-50%);height:20px;width:auto;max-width:112px;z-index:5;display:block;visibility:visible!important;opacity:1!important;cursor:pointer';" +
          "if(img.parentNode!==header)header.appendChild(img);" +
          // Never show over the search bar: hide on search results and
          // whenever a visible search input/box is open.
          "img.onclick=function(ev){if(ev){ev.preventDefault();ev.stopPropagation();}location.href='https://m.youtube.com/';};img.style.pointerEvents='auto';" +
          "try{var __oa=document.querySelectorAll('a,button,ytm-button-renderer,[role=\"button\"]');for(var j=0;j<__oa.length;j++){var __t=(__oa[j].textContent||'').trim();if(__t==='Open App'||__t==='OPEN APP')__oa[j].style.setProperty('display','none','important');}}catch(e){}" +
          "var searching=location.pathname.indexOf('/results')===0;" +
          "if(!searching){var ins=document.querySelectorAll('input[type=\"search\"],input[name=\"search_query\"],ytm-searchbox input,.searchbox-input input');" +
          "for(var i=0;i<ins.length;i++){var r=ins[i].getBoundingClientRect();var cs=getComputedStyle(ins[i]);" +
          "if(r.width>40&&r.height>10&&cs.display!=='none'&&cs.visibility!=='hidden'){searching=true;break;}}}" +
          "img.style.display=searching?'none':'block';}catch(e){}};window.__ytbEnsureLogo();" +
          "if(!window.__ytbLogoClick){window.__ytbLogoClick=1;document.addEventListener('click',function(){setTimeout(window.__ytbEnsureLogo,60);setTimeout(window.__ytbEnsureLogo,350);},true);}}catch(e){}" +
          "if(window.__ytb)return;window.__ytb=1;window.__ytbKeep=false;window.__ytbUserPause=false;" +
          "var __ytbPlaying=function(){var v=document.querySelector('video');return !!(v&&!v.paused&&!v.ended)};" +
          "['visibilitychange','pagehide','blur'].forEach(function(ev){" +
          "document.addEventListener(ev,function(e){if(window.__ytbKeep||__ytbPlaying())e.stopImmediatePropagation()},true);" +
          "window.addEventListener(ev,function(e){if(window.__ytbKeep||__ytbPlaying())e.stopImmediatePropagation()},true);});" +
          // If an unwanted pause still lands while really hidden, undo it at once.
          "document.addEventListener('pause',function(e){var v=e.target;" +
          "if(v&&v.tagName==='VIDEO'&&!v.ended){" +
          "if(window.__ytbRealHidden&&window.__ytbRealHidden()){" +
          "if(!window.__ytbUserPause)setTimeout(function(){if(!window.__ytbUserPause&&v.paused&&!v.ended){var r=v.play();if(r&&r.catch)r.catch(function(){});}},60);}" +
          "else{window.__ytbUserPause=true;window.__ytbKeep=false;" +
          "if(window.AndroidBridge&&AndroidBridge.userPause)AndroidBridge.userPause();}}},true);" +
          "document.addEventListener('play',function(e){if(e.target&&e.target.tagName==='VIDEO'){window.__ytbKeep=true;window.__ytbUserPause=false;" +
          "if(window.AndroidBridge&&AndroidBridge.userPlay)AndroidBridge.userPlay();}},true);" +
          "try{window.__ytbRealPause=HTMLMediaElement.prototype.pause;" +
          "HTMLMediaElement.prototype.pause=function(){" +
          "if(!window.__ytbUserPause&&this.tagName==='VIDEO'&&window.__ytbRealHidden&&window.__ytbRealHidden())return;" +
          "return window.__ytbRealPause.apply(this,arguments)};}catch(e){}" +
          "try{if(navigator.mediaSession){var ms=navigator.mediaSession;" +
          "ms.setActionHandler('play',function(){window.__ytbUserPause=false;window.__ytbKeep=true;var v=document.querySelector('video');if(v)v.play()});" +
          "ms.setActionHandler('pause',function(){window.__ytbUserPause=true;window.__ytbKeep=false;var v=document.querySelector('video');if(v&&window.__ytbRealPause)window.__ytbRealPause.call(v)});" +
          "ms.setActionHandler('nexttrack',function(){var b=document.querySelector('.ytp-next-button');if(b)b.click()});" +
          "ms.setActionHandler('previoustrack',function(){var b=document.querySelector('.ytp-prev-button');if(b)b.click();else history.back()});" +
          "ms.setActionHandler('seekto',function(d){var v=document.querySelector('video');if(v&&d.seekTime!=null)v.currentTime=d.seekTime});" +
          "ms.setActionHandler('seekforward',function(){var v=document.querySelector('video');if(v)v.currentTime+=10});" +
          "ms.setActionHandler('seekbackward',function(){var v=document.querySelector('video');if(v)v.currentTime-=10});}}catch(e){}" +
          "var s=document.createElement('style');s.textContent='" + join(hide) + "{display:none!important}';" +
          "(document.head||document.documentElement).appendChild(s);" +
          "window.__ytbStartTick=function(){if(window.__ytbTick)return;window.__ytbTick=setInterval(function(){try{" +
          "if(window.__ytbEnsureLogo)window.__ytbEnsureLogo();var blocked=0;try{var __pr=window.ytInitialPlayerResponse;if(__pr){delete __pr.adPlacements;delete __pr.playerAds;delete __pr.adSlots;delete __pr.adBreaks;try{if(__pr.auxiliaryUi&&__pr.auxiliaryUi.messageRenderers)delete __pr.auxiliaryUi.messageRenderers.enforcementMessageViewModel;}catch(e){}}}catch(e){}" +
          "var skip=document.querySelector('" + join(skip) + "');if(skip){skip.click();blocked++;}" +
          "var player=document.querySelector('.html5-video-player');var v=document.querySelector('video');" +
          "if(player&&(player.classList.contains('ad-showing')||player.classList.contains('ad-interrupting'))&&v){v.muted=true;" +
          "v.playbackRate=16;" +
          "if(!window.__ytbAdCounted){window.__ytbAdCounted=1;blocked++;}}" +
          "else{window.__ytbAdCounted=0;if(v&&v.playbackRate>2){v.playbackRate=1;v.muted=false;}}" +
          "if(v&&!v.paused&&!v.ended&&!window.__ytbUserPause)window.__ytbKeep=true;" +
          "if(window.__ytbKeep&&!window.__ytbUserPause&&window.__ytbRealHidden&&window.__ytbRealHidden()&&v&&v.paused&&!v.ended&&v.readyState>2)v.play();" +
          // If a watch video has not started within 3s, reload it.
          // Guard: max 2 reloads per video (sessionStorage), never infinite.
          "try{var __vid=(location.href.match(/[?&]v=([A-Za-z0-9_-]{6,})/)||[])[1];" +
          "if(__vid&&v&&!window.__ytbUserPause){var __started=!v.paused&&!v.ended&&v.readyState>=2;" +
          "if(__started||v.currentTime>0.5){window.__ytbLoadKey=__vid;window.__ytbLoadSince=0;try{sessionStorage.removeItem('__ytbRetry_'+__vid);}catch(e){}}" +
          "else{if(window.__ytbLoadKey!==__vid){window.__ytbLoadKey=__vid;window.__ytbLoadSince=Date.now();}" +
          "else if(window.__ytbLoadSince&&Date.now()-window.__ytbLoadSince>=3000){var __rc=0;try{__rc=parseInt(sessionStorage.getItem('__ytbRetry_'+__vid)||'0',10)||0;}catch(e){}" +
          "window.__ytbLoadSince=0;if(__rc<2){try{sessionStorage.setItem('__ytbRetry_'+__vid,String(__rc+1));}catch(e){}location.reload();}}}}}" +
          "else if(!__vid){window.__ytbLoadKey=null;window.__ytbLoadSince=0;}}catch(e){}" +
          "var rm=document.querySelectorAll('" + join(remove) + "');" +
          "if(rm.length){rm.forEach(function(el){el.remove()});blocked+=rm.length;}" +
          "if(blocked&&window.AndroidBridge&&AndroidBridge.addAdsBlocked)AndroidBridge.addAdsBlocked(blocked);" +
          "if(window.AndroidBridge&&v){AndroidBridge.setPlaying(!v.paused&&!v.ended);" +
          "if(AndroidBridge.setPlayback)AndroidBridge.setPlayback(!v.paused&&!v.ended,Math.round((v.currentTime||0)*1000),isFinite(v.duration)?Math.round(v.duration*1000):0,!!v.ended);}" +
          "try{var m=location.href.match(/[?&]v=([A-Za-z0-9_-]{6,})/)||location.href.match(/youtu.be\\/([A-Za-z0-9_-]{6,})/);" +
          "if(m&&window.AndroidBridge&&AndroidBridge.setMedia){" +
          "var t=(document.title||'').replace(/\\s*-\\s*YouTube\\s*$/,'').trim();" +
          "var k=m[1]+'|'+t;if(window.__ytbMediaKey!==k){window.__ytbMediaKey=k;AndroidBridge.setMedia(t||'YouTube Brave',m[1]);}}}catch(e){}" +
          "}catch(e){}},1000);};window.__ytbStartTick();})();";
        cachedInject = js; return js;
    }
}
