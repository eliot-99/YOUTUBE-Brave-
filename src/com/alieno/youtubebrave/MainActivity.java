
package com.alieno.youtubebrave;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.*;
import android.util.Rational;
import android.view.*;
import android.webkit.*;
import android.widget.FrameLayout;
import android.widget.Toast;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private WebView web;
    private FrameLayout root;
    private View customView;
    private WebChromeClient.CustomViewCallback customCb;
    private volatile boolean videoPlaying = false;
    private FilterEngine filters;
    private final BroadcastReceiver mediaReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if ("com.alieno.youtubebrave.PLAY".equals(a)) js("var v=document.querySelector('video');if(v)v.play();");
            else if ("com.alieno.youtubebrave.PAUSE".equals(a)) js("var v=document.querySelector('video');if(v)v.pause();");
        }
    };

    public class Bridge {
        @JavascriptInterface public void setPlaying(boolean p) { videoPlaying = p; }
    }

    private void js(String code) { if (web != null) web.post(() -> web.evaluateJavascript(code, null)); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        filters = new FilterEngine(this);
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0F0F0F);
        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);

        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        String ua = ws.getUserAgentString().replace("; wv", "");
        ws.setUserAgentString(ua);
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);
        web.setWebContentsDebuggingEnabled(false);
        web.addJavascriptInterface(new Bridge(), "AndroidBridge");

        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                String url = req.getUrl().toString().toLowerCase();
                String host = req.getUrl().getHost() == null ? "" : req.getUrl().getHost().toLowerCase();
                if (filters.isAd(host, url)) return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                return null;
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                String host = req.getUrl().getHost() == null ? "" : req.getUrl().getHost().toLowerCase();
                if (host.endsWith("youtube.com") || host.equals("youtu.be") ||
                    host.endsWith("google.com") || host.endsWith("google.co.in") ||
                    host.endsWith("gstatic.com") || host.endsWith("ytimg.com") ||
                    host.endsWith("googlevideo.com")) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, req.getUrl())); } catch (Exception ignored) {}
                return true;
            }
            @Override public void onPageFinished(WebView v, String url) {
                v.evaluateJavascript(filters.injectJs(), null);
                CookieManager.getInstance().flush();
            }
            @Override public void onPageStarted(WebView v, String url, Bitmap f) {
                v.evaluateJavascript(filters.injectJs(), null);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onShowCustomView(View view, CustomViewCallback cb) {
                if (customView != null) { cb.onCustomViewHidden(); return; }
                customView = view; customCb = cb;
                root.addView(view, new FrameLayout.LayoutParams(-1, -1));
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                hideSystemUi();
            }
            @Override public void onHideCustomView() {
                if (customView == null) return;
                root.removeView(customView); customView = null;
                if (customCb != null) customCb.onCustomViewHidden();
                customCb = null;
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                showSystemUi();
            }
            @Override public boolean onJsAlert(WebView v, String url, String msg, JsResult r) { r.confirm(); return true; }
        });

        registerReceiver(mediaReceiver, new IntentFilter("com.alieno.youtubebrave.PLAY"));
        registerReceiver(mediaReceiver, new IntentFilter("com.alieno.youtubebrave.PAUSE"));

        String start = "https://m.youtube.com/";
        Intent in = getIntent();
        if (in != null && Intent.ACTION_VIEW.equals(in.getAction()) && in.getData() != null) {
            String u = in.getData().toString();
            if (u.contains("youtu.be/")) start = "https://m.youtube.com/watch?v=" + in.getData().getLastPathSegment();
            else start = u.replace("www.youtube.com", "m.youtube.com");
        }
        if (b != null) web.restoreState(b); else web.loadUrl(start);
        startPlaybackService();
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }
    private void showSystemUi() { getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE); }

    private void startPlaybackService() {
        Intent i = new Intent(this, PlaybackService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
    }

    @Override protected void onNewIntent(Intent in) {
        super.onNewIntent(in); setIntent(in);
        if (in != null && in.getData() != null) web.loadUrl(in.getData().toString().replace("www.youtube.com","m.youtube.com"));
    }

    @Override public void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (videoPlaying && Build.VERSION.SDK_INT >= 26) {
            try {
                PictureInPictureParams p = new PictureInPictureParams.Builder()
                    .setAspectRatio(new Rational(16, 9)).build();
                enterPictureInPictureMode(p);
            } catch (Exception ignored) {}
        }
    }

    @Override protected void onPause() {
        super.onPause();
        // Background play: WebView pause kori na, resume rekhe di
        if (web != null) web.onResume();
    }
    @Override protected void onResume() {
        super.onResume();
        if (web != null) { web.onResume(); web.evaluateJavascript(filters.injectJs(), null); }
    }
    @Override protected void onSaveInstanceState(Bundle out) { super.onSaveInstanceState(out); web.saveState(out); }
    @Override public void onBackPressed() {
        if (customView != null) { web.getWebChromeClient().onHideCustomView(); return; }
        if (web.canGoBack()) web.goBack(); else moveTaskToBack(true);
    }
    @Override protected void onDestroy() {
        try { unregisterReceiver(mediaReceiver); } catch (Exception ignored) {}
        CookieManager.getInstance().flush();
        super.onDestroy();
    }
}
