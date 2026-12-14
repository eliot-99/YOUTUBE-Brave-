
package com.alieno.youtubebrave;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.util.Size;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.view.animation.DecelerateInterpolator;
import android.webkit.*;
import android.widget.*;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Rect;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.provider.MediaStore;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.*;
import org.json.*;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private WebView web;
    private FrameLayout root;
    private ProgressBar progress;
    private TextView statusChip;
    private View topBar;
    private View statsOverlay;
    private View settingsOverlay;
    private View screenOverlay;
    private String currentScreen = "";
    private int downloadsFilter = 0; // 0=All, 1=Videos, 2=Audio
    private int downloadsGen = 0;
    private List<DlItem> downloadsItems = new ArrayList<>();
    private LinearLayout downloadPopupStack;
    private TextView pullIndicator;
    private boolean loopEnabled = false;
    // Sleep timer: pause playback at the chosen time (duration or clock).
    private long sleepEndMs = 0;
    private IconView sleepIcon;
    private final Runnable sleepFire = () -> {
        sleepEndMs = 0;
        getSharedPreferences("settings", MODE_PRIVATE).edit().remove("sleep_end").apply();
        updateSleepIcon();
        mediaCommand("PAUSE", -1);
        Toast.makeText(this, "Sleep timer: playback paused", Toast.LENGTH_LONG).show();
    };
    private LinearLayout column;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private volatile boolean resumeAfterFocusLoss = false;
    private volatile boolean focusLost = false;
    // Call / other-app audio: pause automatically, resume when focus returns.
    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (change == AudioManager.AUDIOFOCUS_LOSS
                || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (MainActivity.this.videoPlaying || MainActivity.this.shouldPlay) {
                resumeAfterFocusLoss = change != AudioManager.AUDIOFOCUS_LOSS;
                focusLost = true;
                mediaCommand("PAUSE", -1);
                // Call pause is not a user pause: keep intent so watchdog can
                // resume after the call, but focusLost gates it during the call.
                if (resumeAfterFocusLoss) { shouldPlay = true; userPaused = false; }
            }
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            focusLost = false;
            if (resumeAfterFocusLoss) { resumeAfterFocusLoss = false; mediaCommand("PLAY", -1); }
        }
    };
    private View customView;
    private WebChromeClient.CustomViewCallback customCb;
    private volatile boolean videoPlaying = false;
    // shouldPlay = user wants playback (playing, or pressed Play). It survives
    // minimise: an unwanted background pause must never clear it, only an
    // explicit user pause (in-page or notification) or video end does.
    private volatile boolean shouldPlay = false;
    private volatile boolean userPaused = false;
    private volatile boolean backgrounded = false;
    private final Handler watchdog = new Handler(Looper.getMainLooper());
    private final Runnable watchdogTick = new Runnable() {
        @Override public void run() {
            // Native watchdog: JS timers can be throttled/frozen in background,
            // the main looper cannot (foreground service keeps the process).
            // Only fight Chromium's hidden-window pause when truly backgrounded.
            if (shouldPlay && !userPaused && backgrounded && !focusLost && !inCall() && web != null) {
                keepWebVisible();
                // Always send the resume check: videoPlaying goes stale when
                // JS timers freeze in background, so gating on it (v3.2) meant
                // the resume never fired after Chromium's hidden pause landed.
                // The JS itself only plays when actually paused.
                js("window.__ytbUserPause=false;window.__ytbKeep=true;" +
                   "var v=document.querySelector('video');" +
                   "if(v&&v.paused&&!v.ended&&v.readyState>1){var r=v.play();if(r&&r.catch)r.catch(function(){});}");
            }
            if (loopEnabled && web != null) applyLoop();
            watchdog.postDelayed(this, 1500);
        }
    };
    private FilterEngine filters;
    private StatsStore stats;
    private long lastWatchTick = 0;
    private final BroadcastReceiver mediaReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (a != null && a.startsWith("com.alieno.youtubebrave."))
                mediaCommand(a.substring("com.alieno.youtubebrave.".length()), i.getLongExtra("pos", -1));
        }
    };

    public class Bridge {
        @JavascriptInterface public void setPlaying(boolean p) {
            videoPlaying = p;
            // No focus request: stealing Chromium focus auto-paused play (v2.8).
            // A foreground paused tick is buffering/ad/user-pause; only the
            // explicit userPause() signal below clears playback intent, so
            // minimising during buffering still keeps background audio.
            if (p) { shouldPlay = true; userPaused = false; }
        }
        @JavascriptInterface public void userPause() { if (!backgrounded) { userPaused = true; shouldPlay = false; } }
        @JavascriptInterface public void userPlay() { userPaused = false; shouldPlay = true; }
        @JavascriptInterface public void addAdsBlocked(int n) { if (stats != null) stats.addAdsBlocked(n); }
        @JavascriptInterface public void onDownloadInfo(String videoId, String title, String apiKey) {
            runOnUiThread(() -> fetchDownloadFormats(videoId, title, apiKey, "", "", 0));
        }
        @JavascriptInterface public void onDownloadInfo(String videoId, String title, String apiKey,
                String streamingJson, String visitorData, int sts) {
            runOnUiThread(() -> fetchDownloadFormats(videoId, title, apiKey, streamingJson, visitorData, sts));
        }
        private long lastStateSent = 0; private long lastMediaSent = 0; private boolean lastPlaying = false;
        @JavascriptInterface public void setPlayback(boolean playing, long posMs, long durMs) {
            setPlayback(playing, posMs, durMs, false);
        }
        @JavascriptInterface public void setPlayback(boolean playing, long posMs, long durMs, boolean ended) {
            // Unwanted pause while minimised: YouTube/Chromium paused us, the
            // user did not. Keep shouldPlay, ask JS to resume, and do not tell
            // the notification we paused (that desynced play/pause controls).
            if (!playing && !ended && shouldPlay && !userPaused && backgrounded) {
                js("window.__ytbUserPause=false;window.__ytbKeep=true;" +
                   "var v=document.querySelector('video');" +
                   "if(v&&v.paused&&!v.ended){var r=v.play();if(r&&r.catch)r.catch(function(){});}");
                playing = true;
            }
            videoPlaying = playing;
            if (playing) { shouldPlay = true; userPaused = false; }
            else if (ended && !loopEnabled) shouldPlay = false;
            // Watch/listen time: JS ticks every 400ms while a video element exists.
            long tickNow = System.currentTimeMillis();
            if (playing && stats != null && lastWatchTick > 0) {
                long delta = tickNow - lastWatchTick;
                if (delta > 0 && delta <= 2000) { stats.addWatchMs(delta); stats.addSongMs(lastTitle, delta); }
            }
            lastWatchTick = playing ? tickNow : 0;
            long now = System.currentTimeMillis();
            if (playing == lastPlaying && now - lastStateSent < 4000) return;
            lastPlaying = playing; lastStateSent = now;
            // Direct call, no intent: startService() from background throws
            // IllegalStateException on Android 8+, so state updates silently
            // never reached the service while minimised (stale notification).
            PlaybackService svc = PlaybackService.instance;
            if (svc != null) {
                svc.updateState(playing, posMs, durMs);
                // Self-heal metadata (title/thumbnail/duration) if an early
                // update was dropped; same-video re-assert resets nothing.
                if (now - lastMediaSent > 10000 && !lastVideoId.isEmpty()) {
                    lastMediaSent = now;
                    svc.updateMedia(lastTitle, lastVideoId);
                }
            } else startPlaybackService();
        }
        @JavascriptInterface public void setMedia(final String title, final String videoId) {
            if (videoId == null || videoId.isEmpty()) return;
            String t = title == null ? "" : title.trim();
            boolean newVideo = !videoId.equals(lastVideoId);
            if (newVideo) { lastVideoId = videoId; if (!t.isEmpty()) lastTitle = t; }
            else if (!t.isEmpty() && !t.equals("TubeMitra")) lastTitle = t;
            if (newVideo && stats != null) { stats.addVideo(); stats.noteSongPlay(lastTitle); }
            PlaybackService svc = PlaybackService.instance;
            if (svc != null) svc.updateMedia(lastTitle, videoId);
            else {
                // Service still starting: queue delivery instead of dropping
                // title/thumbnail forever behind the dedupe above.
                startPlaybackService();
                final String ft = lastTitle;
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                    PlaybackService s2 = PlaybackService.instance;
                    if (s2 != null) s2.updateMedia(ft, videoId);
                }, 600);
            }
        }
    }
    static volatile MainActivity instance;
    private volatile String lastVideoId = "";
    private volatile String lastTitle = "";

    private void js(String code) { if (web != null) web.post(() -> web.evaluateJavascript(code, null)); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        instance = this;
        try { filters = new FilterEngine(this); } catch (Exception e) { filters = null; }
        try { stats = new StatsStore(this); } catch (Exception e) { stats = null; }
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0F0F0F);
        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setBackgroundColor(0xFF0F0F0F);
        topBar = buildTopBar();
        column.addView(topBar, new LinearLayout.LayoutParams(-1, dp(54)));
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.getProgressDrawable().setColorFilter(0xFFE62117, android.graphics.PorterDuff.Mode.SRC_IN);
        column.addView(progress, new LinearLayout.LayoutParams(-1, dp(3)));
        web = new WebView(this);
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        try { web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false); } catch (Exception ignored) {}
        try { ws0(web); } catch (Exception ignored) {}
        column.addView(web, new LinearLayout.LayoutParams(-1, 0, 1f));
        loopEnabled = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("loop", false);
        long savedSleep = getSharedPreferences("settings", MODE_PRIVATE).getLong("sleep_end", 0);
        if (savedSleep > System.currentTimeMillis()) {
            sleepEndMs = savedSleep;
            watchdog.postDelayed(sleepFire, sleepEndMs - System.currentTimeMillis());
        }
        pullIndicator = tv("\u21bb  Release to refresh", 0xFFFFFFFF, 13, true);
        pullIndicator.setGravity(Gravity.CENTER);
        pullIndicator.setPadding(dp(16), dp(9), dp(16), dp(9));
        pullIndicator.setBackground(roundedStroke(0xF01C1C1C, 0xFF3A3A3A, 999));
        pullIndicator.setVisibility(View.GONE);
        FrameLayout.LayoutParams pullLp = new FrameLayout.LayoutParams(-2, -2);
        pullLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        pullLp.setMargins(0, dp(64), 0, 0);
        // added to root below, after root exists in view hierarchy order
        root.addView(column, new FrameLayout.LayoutParams(-1, -1));
        root.addView(pullIndicator, pullLp);
        setContentView(root);
        // Splash: melting-play TubeMitra wordmark logo, fades out.
        final FrameLayout splash = new FrameLayout(this);
        splash.setBackgroundColor(0xFF0F0F0F);
        ImageView splashLogo = new ImageView(this);
        splashLogo.setImageResource(R.drawable.splash_wordmark);
        splashLogo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        splashLogo.setContentDescription("TubeMitra");
        FrameLayout.LayoutParams splashLp = new FrameLayout.LayoutParams(dp(320), dp(77));
        splashLp.gravity = Gravity.CENTER;
        splash.addView(splashLogo, splashLp);
        root.addView(splash, new FrameLayout.LayoutParams(-1, -1));
        splash.postDelayed(() -> splash.animate().alpha(0f).setDuration(350)
            .withEndAction(() -> root.removeView(splash)).start(), 1100);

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
                String rawUrl = req.getUrl().toString();
                String url = (rawUrl.length() > 512 ? rawUrl.substring(0, 512) : rawUrl).toLowerCase();
                String host = req.getUrl().getHost() == null ? "" : req.getUrl().getHost().toLowerCase();
                if (filters != null && filters.isAd(host, url)) {
                    if (stats != null) stats.addAdsBlocked(1);
                    return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                }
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
                if (filters != null) v.evaluateJavascript(filters.injectJs(), null);
                applyLoop();
                CookieManager.getInstance().flush();
            }
            @Override public void onPageStarted(WebView v, String url, Bitmap f) {
                if (filters != null) v.evaluateJavascript(filters.injectJs(), null);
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
            @Override public void onProgressChanged(WebView v, int p) {
                if (progress != null) {
                    progress.setProgress(p);
                    progress.setVisibility(p >= 100 ? View.GONE : View.VISIBLE);
                }
            }
        });

        // Pull-to-refresh: only at very top of page, strong downward pull.
        // Never consumes touches below threshold, so scroll/video controls
        // behave exactly as v3.2.
        web.setOnTouchListener(new View.OnTouchListener() {
            private float downY = -1, downX = -1; private boolean pulling = false;
            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downY = e.getY(); downX = e.getX(); pulling = false; break;
                    case MotionEvent.ACTION_MOVE:
                        if (downY >= 0 && web.getScrollY() <= 0 && customView == null) {
                            float dy = e.getY() - downY;
                            if (dy > dp(110) && Math.abs(e.getX() - downX) < dy * 0.6f) {
                                pulling = true;
                                pullIndicator.setText("\u21bb  Release to refresh");
                                pullIndicator.setVisibility(View.VISIBLE);
                                return true;
                            } else if (dy > dp(55) && Math.abs(e.getX() - downX) < dy * 0.6f) {
                                pullIndicator.setText("\u2193  Pull to refresh");
                                pullIndicator.setVisibility(View.VISIBLE);
                            }
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                        pullIndicator.setVisibility(View.GONE);
                        if (pulling) { pulling = false; downY = -1; web.reload(); return true; }
                        downY = -1; break;
                    case MotionEvent.ACTION_CANCEL:
                        pullIndicator.setVisibility(View.GONE); pulling = false; downY = -1; break;
                }
                return false;
            }
        });

        IntentFilter mediaFilter = new IntentFilter();
        for (String act : new String[]{"PLAY","PAUSE","NEXT","PREV","SEEK","FF","RW"})
            mediaFilter.addAction("com.alieno.youtubebrave." + act);
        // Android 14+ (targetSdk 34) crashes with SecurityException if a runtime
        // receiver for custom actions is registered without an export flag.
        try {
            if (Build.VERSION.SDK_INT >= 33)
                registerReceiver(mediaReceiver, mediaFilter, Context.RECEIVER_NOT_EXPORTED);
            else
                registerReceiver(mediaReceiver, mediaFilter);
        } catch (Exception ignored) { /* media buttons still work via direct service calls */ }

        String start = "https://m.youtube.com/";
        Intent in = getIntent();
        String shared = extractYouTubeUrl(in);
        if (shared != null) start = shared;
        if (b != null && shared == null) web.restoreState(b); else web.loadUrl(start);
        if (shared != null) autoplaySoon();
        if (in != null && in.getBooleanExtra("open_stats", false))
            root.postDelayed(() -> showStats(), 350);
        startPlaybackService();
        watchdog.postDelayed(watchdogTick, 1500);
    }

    private void ws0(WebView w) { w.getSettings().setOffscreenPreRaster(true); }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color); g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private GradientDrawable roundedStroke(int color, int strokeColor, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color); g.setCornerRadius(dp(radiusDp));
        g.setStroke(Math.max(1, dp(1)), strokeColor);
        return g;
    }

    // Hand-drawn premium line icons (no glyph fonts): 0=shield, 1=play, 2=sliders
    private class IconView extends View {
        private final int kind; private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        IconView(int kind, int color) { super(MainActivity.this); this.kind = kind;
            paint.setColor(color); paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND); paint.setStrokeJoin(Paint.Join.ROUND); }
        void setColor(int color) { paint.setColor(color); invalidate(); }
        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), u = Math.min(w, h) / 24f;
            paint.setStrokeWidth(1.9f * u);
            if (kind == 0) { // shield + check
                Path p = new Path();
                p.moveTo(12*u, 3*u); p.lineTo(19*u, 5.5f*u); p.lineTo(19*u, 11*u);
                p.cubicTo(19*u, 16*u, 16*u, 19.5f*u, 12*u, 21*u);
                p.cubicTo(8*u, 19.5f*u, 5*u, 16*u, 5*u, 11*u);
                p.lineTo(5*u, 5.5f*u); p.close(); c.drawPath(p, paint);
                Path chk = new Path(); chk.moveTo(9*u, 11.8f*u); chk.lineTo(11.2f*u, 14*u); chk.lineTo(15.2f*u, 9.6f*u);
                c.drawPath(chk, paint);
            } else if (kind == 1) { // play triangle (videos played)
                paint.setStyle(Paint.Style.FILL);
                Path play = new Path(); play.moveTo(8*u, 5*u); play.lineTo(19*u, 12*u); play.lineTo(8*u, 19*u); play.close();
                c.drawPath(play, paint);
                paint.setStyle(Paint.Style.STROKE);
            } else if (kind == 3) { // Iconify lucide:chart-column-increasing (summary)
                Path axis = new Path();
                axis.moveTo(3.5f*u, 3.5f*u); axis.lineTo(3.5f*u, 20.5f*u); axis.lineTo(20.5f*u, 20.5f*u);
                c.drawPath(axis, paint);
                paint.setStyle(Paint.Style.FILL);
                c.drawRoundRect(new RectF(6.2f*u, 14*u, 8.7f*u, 19.4f*u), 0.8f*u, 0.8f*u, paint);
                c.drawRoundRect(new RectF(10.7f*u, 10.5f*u, 13.2f*u, 19.4f*u), 0.8f*u, 0.8f*u, paint);
                c.drawRoundRect(new RectF(15.2f*u, 7*u, 17.7f*u, 19.4f*u), 0.8f*u, 0.8f*u, paint);
                paint.setStyle(Paint.Style.STROKE);
                Path trend = new Path();
                trend.moveTo(6*u, 11.5f*u); trend.lineTo(10.5f*u, 8.5f*u);
                trend.lineTo(13.5f*u, 10*u); trend.lineTo(19*u, 4.5f*u);
                c.drawPath(trend, paint);
                Path tah = new Path();
                tah.moveTo(15.2f*u, 4.5f*u); tah.lineTo(19*u, 4.5f*u); tah.lineTo(19*u, 8.3f*u);
                c.drawPath(tah, paint);
            } else if (kind == 4) { // Iconify lucide:rotate-cw (proper reload)
                // One open circular arrow: arc ends top-right, arrowhead points clockwise.
                c.drawArc(new RectF(4*u, 4*u, 20*u, 20*u), 20, 285, false, paint);
                Path ah = new Path();
                ah.moveTo(20.5f*u, 4.8f*u); ah.lineTo(20.5f*u, 10.2f*u); ah.lineTo(15.1f*u, 10.2f*u);
                c.drawPath(ah, paint);
                c.drawLine(16.6f*u, 5.5f*u, 20.5f*u, 10.2f*u, paint);
            } else if (kind == 5) { // headphones (background play)
                c.drawArc(new RectF(4.5f*u, 4*u, 19.5f*u, 19*u), 180, 180, false, paint);
                paint.setStyle(Paint.Style.FILL);
                c.drawRoundRect(new RectF(3.5f*u, 12*u, 7.5f*u, 19*u), 2*u, 2*u, paint);
                c.drawRoundRect(new RectF(16.5f*u, 12*u, 20.5f*u, 19*u), 2*u, 2*u, paint);
                paint.setStyle(Paint.Style.STROKE);
            } else if (kind == 6) { // trash (clear)
                c.drawLine(4*u, 6.5f*u, 20*u, 6.5f*u, paint);
                c.drawLine(9.5f*u, 6.5f*u, 9.5f*u, 4.5f*u, paint);
                c.drawLine(14.5f*u, 6.5f*u, 14.5f*u, 4.5f*u, paint);
                c.drawLine(9.5f*u, 4.5f*u, 14.5f*u, 4.5f*u, paint);
                Path bin = new Path(); bin.moveTo(6*u, 6.5f*u); bin.lineTo(7.2f*u, 20*u); bin.lineTo(16.8f*u, 20*u); bin.lineTo(18*u, 6.5f*u);
                c.drawPath(bin, paint);
                c.drawLine(10*u, 10*u, 10.4f*u, 16.5f*u, paint);
                c.drawLine(14*u, 10*u, 13.6f*u, 16.5f*u, paint);
            } else if (kind == 7) { // info
                c.drawCircle(12*u, 12*u, 8.5f*u, paint);
                paint.setStyle(Paint.Style.FILL);
                c.drawCircle(12*u, 8*u, 1.5f*u, paint);
                paint.setStyle(Paint.Style.STROKE);
                c.drawLine(12*u, 11.5f*u, 12*u, 16.5f*u, paint);
            } else if (kind == 8) { // Iconify lucide:repeat
                Path top = new Path();
                top.moveTo(3*u, 11*u); top.lineTo(3*u, 10*u);
                top.cubicTo(3*u, 7.8f*u, 4.8f*u, 6*u, 7*u, 6*u); top.lineTo(21*u, 6*u);
                c.drawPath(top, paint);
                Path a1 = new Path(); a1.moveTo(17*u, 2*u); a1.lineTo(21*u, 6*u); a1.lineTo(17*u, 10*u);
                c.drawPath(a1, paint);
                Path bot = new Path();
                bot.moveTo(21*u, 13*u); bot.lineTo(21*u, 14*u);
                bot.cubicTo(21*u, 16.2f*u, 19.2f*u, 18*u, 17*u, 18*u); bot.lineTo(3*u, 18*u);
                c.drawPath(bot, paint);
                Path a2 = new Path(); a2.moveTo(7*u, 14*u); a2.lineTo(3*u, 18*u); a2.lineTo(7*u, 22*u);
                c.drawPath(a2, paint);
            } else if (kind == 9) { // download arrow
                c.drawLine(12*u, 4*u, 12*u, 15*u, paint);
                Path ah = new Path(); ah.moveTo(6.5f*u, 10.5f*u); ah.lineTo(12*u, 16.5f*u); ah.lineTo(17.5f*u, 10.5f*u);
                c.drawPath(ah, paint);
                c.drawLine(5*u, 20*u, 19*u, 20*u, paint);
            } else if (kind == 10) { // folder (downloads library)
                Path f = new Path();
                f.moveTo(3*u, 7*u); f.lineTo(9*u, 7*u); f.lineTo(11*u, 9.5f*u);
                f.lineTo(21*u, 9.5f*u); f.lineTo(21*u, 18*u);
                f.cubicTo(21*u, 19.7f*u, 19.7f*u, 21*u, 18*u, 21*u);
                f.lineTo(6*u, 21*u);
                f.cubicTo(4.3f*u, 21*u, 3*u, 19.7f*u, 3*u, 18*u);
                f.close(); c.drawPath(f, paint);
                c.drawLine(3*u, 9.5f*u, 21*u, 9.5f*u, paint);
            } else if (kind == 12) { // back triangle, bbox centred on 12,12
                paint.setStyle(Paint.Style.FILL_AND_STROKE);
                paint.setStrokeWidth(1.6f * u);
                Path back = new Path();
                back.moveTo(8*u, 12*u); back.lineTo(16*u, 5*u); back.lineTo(16*u, 19*u); back.close();
                c.drawPath(back, paint);
                paint.setStyle(Paint.Style.STROKE);
            } else if (kind == 11) { // share
                c.drawCircle(6*u, 12*u, 2.6f*u, paint);
                c.drawCircle(17.5f*u, 5.5f*u, 2.6f*u, paint);
                c.drawCircle(17.5f*u, 18.5f*u, 2.6f*u, paint);
                c.drawLine(8.3f*u, 10.8f*u, 15.2f*u, 6.7f*u, paint);
                c.drawLine(8.3f*u, 13.2f*u, 15.2f*u, 17.3f*u, paint);
            } else if (kind == 13) { // moon (sleep timer)
                Path moon = new Path();
                moon.moveTo(20*u, 14.5f*u);
                moon.cubicTo(17.5f*u, 16.5f*u, 14*u, 17*u, 11*u, 15.5f*u);
                moon.cubicTo(7.5f*u, 13.8f*u, 5.5f*u, 10*u, 6.5f*u, 6.5f*u);
                moon.cubicTo(7*u, 4.8f*u, 8*u, 3.8f*u, 9.5f*u, 3.2f*u);
                moon.cubicTo(6*u, 4.5f*u, 3.8f*u, 7.5f*u, 3.8f*u, 11.5f*u);
                moon.cubicTo(3.8f*u, 16.5f*u, 7.8f*u, 20.2f*u, 12.8f*u, 20.2f*u);
                moon.cubicTo(16.2f*u, 20.2f*u, 19.2f*u, 18*u, 20*u, 14.5f*u);
                moon.close(); c.drawPath(moon, paint);
            } else { // sliders (menu)
                c.drawLine(4*u, 8*u, 20*u, 8*u, paint);
                c.drawLine(4*u, 16*u, 20*u, 16*u, paint);
                paint.setStyle(Paint.Style.FILL);
                c.drawCircle(15*u, 8*u, 2.6f*u, paint);
                c.drawCircle(9*u, 16*u, 2.6f*u, paint);
                paint.setStyle(Paint.Style.STROKE);
            }
        }
    }

    private View buildTopBar() {
        // Premium slim bar: app logo + plain version text left (no badge/pill),
        // ad-block chip + menu as one aligned group right.
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(14), 0, dp(12), 0);
        GradientDrawable bg = new GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF171717, 0xFF101010});
        bar.setBackground(bg);

        // App logo + version, plain - no badge, no pill, no background (per Gurudev).
        // Real PNG drawable (never the adaptive-icon XML - that crashed v1.7).
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.splash_icon);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setContentDescription("TubeMitra");
        // No rounded clip: melting drips must stay fully visible.
        bar.addView(logo, new LinearLayout.LayoutParams(dp(34), dp(34)));
        TextView ver = new TextView(this);
        ver.setText("V-5.3");
        ver.setTextColor(0xFFF2F2F2);
        ver.setTextSize(14);
        ver.setTypeface(Typeface.DEFAULT_BOLD);
        ver.setLetterSpacing(0.03f);
        ver.setGravity(Gravity.CENTER_VERTICAL);
        ver.setIncludeFontPadding(false);
        LinearLayout.LayoutParams verLp = new LinearLayout.LayoutParams(-2, dp(34));
        verLp.gravity = Gravity.CENTER_VERTICAL;
        verLp.setMargins(dp(9), 0, 0, 0);
        bar.addView(ver, verLp);

        View spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        // Ad-block status chip: shield icon + label, same 38dp height as buttons
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.HORIZONTAL);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setPadding(dp(11), 0, dp(12), 0);
        chip.setBackground(roundedStroke(0xFF14231A, 0xFF24543A, 999));
        chip.addView(new IconView(0, 0xFF4ADE80), new LinearLayout.LayoutParams(dp(17), dp(17)));
        statusChip = new TextView(this);
        statusChip.setText("Ad-block ON");
        statusChip.setTextColor(0xFF4ADE80);
        statusChip.setTextSize(12);
        statusChip.setTypeface(Typeface.DEFAULT_BOLD);
        statusChip.setPadding(dp(6), 0, 0, 0);
        chip.addView(statusChip);
        chip.setClickable(true);
        chip.setContentDescription("Today's summary");
        chip.setOnClickListener(v -> showStats());
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(-2, dp(38));
        chipLp.setMargins(0, 0, dp(8), 0);
        bar.addView(chip, chipLp);

        FrameLayout sleepBtn = (FrameLayout) iconButton(13, "Sleep timer");
        sleepIcon = (IconView) sleepBtn.getChildAt(0);
        sleepBtn.setOnClickListener(v -> showSleepTimer());
        LinearLayout.LayoutParams sleepLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        sleepLp.setMargins(0, 0, dp(8), 0);
        bar.addView(sleepBtn, sleepLp);
        updateSleepIcon();

        View dlTop = iconButton(9, "Download video");
        dlTop.setOnClickListener(v -> startDownloadPicker());
        LinearLayout.LayoutParams dlLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        dlLp.setMargins(0, 0, dp(8), 0);
        bar.addView(dlTop, dlLp);

        View menu = iconButton(2, "Menu");
        menu.setOnClickListener(v -> showSettings());
        bar.addView(menu, new LinearLayout.LayoutParams(dp(40), dp(40)));
        return bar;
    }

    private void updateSleepIcon() {
        if (sleepIcon != null)
            sleepIcon.setColor(sleepEndMs > System.currentTimeMillis() ? 0xFF8AB4F8 : 0xFFF2F2F2);
    }

    private void setSleepTimer(long endMs, String label) {
        watchdog.removeCallbacks(sleepFire);
        sleepEndMs = endMs;
        getSharedPreferences("settings", MODE_PRIVATE).edit().putLong("sleep_end", endMs).apply();
        watchdog.postDelayed(sleepFire, Math.max(1000, endMs - System.currentTimeMillis()));
        updateSleepIcon();
        closeSettings();
        Toast.makeText(this, "Sleep timer set: pause " + label, Toast.LENGTH_LONG).show();
    }

    private void showSleepTimer() {
        LinearLayout sheet = sheetShell("Sleep timer", "Playback pauses automatically at the time you choose");
        long now = System.currentTimeMillis();
        if (sleepEndMs > now) {
            long mins = Math.max(1, (sleepEndMs - now + 59999) / 60000);
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("h:mm a", java.util.Locale.US);
            TextView active = tv("Active: pauses at " + fmt.format(new java.util.Date(sleepEndMs))
                + "  (" + mins + " min left)", 0xFF8AB4F8, 14, true);
            active.setPadding(dp(4), 0, 0, dp(14));
            sheet.addView(active);
        }
        int[] options = {5, 10, 15, 30, 45, 60, 90, 120};
        for (int r = 0; r < options.length; r += 4) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = r; c < Math.min(r + 4, options.length); c++) {
                final int m = options[c];
                TextView chip = tv(m < 60 ? m + " min" : (m / 60) + (m % 60 == 0 ? " hr" : ".5 hr"),
                    0xFFF2F2F2, 14, true);
                chip.setGravity(Gravity.CENTER);
                chip.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
                    roundedStroke(0xFF242424, 0xFF383838, 14), rounded(0xFFFFFFFF, 14)));
                chip.setClickable(true);
                chip.setContentDescription("Sleep in " + m + " minutes");
                chip.setOnClickListener(v -> setSleepTimer(
                    System.currentTimeMillis() + m * 60000L, "in " + m + " minutes"));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1f);
                lp.setMargins(c == r ? 0 : dp(8), 0, 0, dp(8));
                row.addView(chip, lp);
            }
            sheet.addView(row);
        }
        TextView clock = tv("Pause at a clock time...", 0xFFF2F2F2, 15, true);
        clock.setGravity(Gravity.CENTER);
        clock.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
            roundedStroke(0xFF1A2A44, 0xFF2E4A73, 14), rounded(0xFFFFFFFF, 14)));
        clock.setClickable(true);
        clock.setOnClickListener(v -> {
            java.util.Calendar cal = java.util.Calendar.getInstance();
            new TimePickerDialog(this, (view, hour, minute) -> {
                java.util.Calendar target = java.util.Calendar.getInstance();
                target.set(java.util.Calendar.HOUR_OF_DAY, hour);
                target.set(java.util.Calendar.MINUTE, minute);
                target.set(java.util.Calendar.SECOND, 0);
                if (target.getTimeInMillis() <= System.currentTimeMillis())
                    target.add(java.util.Calendar.DAY_OF_YEAR, 1);
                java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("h:mm a", java.util.Locale.US);
                setSleepTimer(target.getTimeInMillis(), "at " + fmt.format(target.getTime()));
            }, cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE), false).show();
        });
        LinearLayout.LayoutParams clockLp = new LinearLayout.LayoutParams(-1, dp(52));
        clockLp.setMargins(0, dp(4), 0, 0);
        sheet.addView(clock, clockLp);
        if (sleepEndMs > now) {
            TextView off = tv("Turn off sleep timer", 0xFFFF8A7A, 15, true);
            off.setGravity(Gravity.CENTER);
            off.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
                roundedStroke(0xFF2A1A1A, 0xFF4A2E2E, 14), rounded(0xFFFFFFFF, 14)));
            off.setClickable(true);
            off.setOnClickListener(v -> {
                watchdog.removeCallbacks(sleepFire);
                sleepEndMs = 0;
                getSharedPreferences("settings", MODE_PRIVATE).edit().remove("sleep_end").apply();
                updateSleepIcon();
                closeSettings();
                Toast.makeText(this, "Sleep timer off", Toast.LENGTH_SHORT).show();
            });
            LinearLayout.LayoutParams offLp = new LinearLayout.LayoutParams(-1, dp(52));
            offLp.setMargins(0, dp(8), 0, 0);
            sheet.addView(off, offLp);
        }
    }

    private View iconButton(int kind, String desc) {
        FrameLayout btn = new FrameLayout(this);
        btn.setContentDescription(desc);
        btn.setClickable(true);
        btn.setFocusable(true);
        GradientDrawable base = roundedStroke(0xFF1C1C1C, 0xFF2E2E2E, 13);
        btn.setBackground(new RippleDrawable(
            ColorStateList.valueOf(0x33FFFFFF), base, rounded(0xFFFFFFFF, 13)));
        IconView icon = new IconView(kind, 0xFFF2F2F2);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(21), dp(21));
        lp.gravity = Gravity.CENTER;
        btn.addView(icon, lp);
        return btn;
    }

    // Lock screen / notification controls land here directly (no broadcast hop).
    void mediaCommand(final String cmd, final long posMs) {
        if (cmd.equals("PLAY") || cmd.equals("NEXT") || cmd.equals("PREV")) {
            shouldPlay = true; userPaused = false;
        } else if (cmd.equals("PAUSE")) {
            shouldPlay = false; userPaused = true;
        }
        runOnUiThread(() -> {
            if (web == null) return;
            web.onResume(); web.resumeTimers();
            // Repeat play/pause: first evaluateJavascript can land while the
            // renderer is still waking from background and get dropped.
            if (cmd.equals("PLAY") || cmd.equals("PAUSE")) {
                final String again = cmd.equals("PLAY")
                    ? "window.__ytbUserPause=false;window.__ytbKeep=true;var v=document.querySelector('video');if(v&&v.paused&&!v.ended){var r=v.play();if(r&&r.catch)r.catch(function(){});}"
                    : "window.__ytbUserPause=true;window.__ytbKeep=false;var v=document.querySelector('video');if(v&&!v.paused){if(window.__ytbRealPause)window.__ytbRealPause.call(v);else v.pause();}";
                watchdog.postDelayed(() -> { if (web != null) { web.onResume(); web.resumeTimers(); js(again); } }, 450);
                watchdog.postDelayed(() -> { if (web != null) { web.onResume(); web.resumeTimers(); js(again); } }, 1300);
            }
            switch (cmd) {
                case "PLAY":
                    focusLost = false; startPlaybackService();
                    js("window.__ytbUserPause=false;window.__ytbKeep=true;" +
                       "var __p=function(){var v=document.querySelector('video');" +
                       "if(v&&v.paused&&!v.ended){var r=v.play();if(r&&r.catch)r.catch(function(){});}};" +
                       "__p();setTimeout(__p,350);setTimeout(__p,1000);");
                    break;
                case "PAUSE":
                    js("window.__ytbUserPause=true;window.__ytbKeep=false;" +
                       "var v=document.querySelector('video');" +
                       "if(v&&window.__ytbRealPause)window.__ytbRealPause.call(v);else if(v)v.pause();");
                    break;
                case "NEXT":
                    js("window.__ytbUserPause=false;window.__ytbKeep=true;" +
                       "var b=document.querySelector('.ytp-next-button');if(b)b.click();");
                    break;
                case "PREV":
                    js("window.__ytbUserPause=false;window.__ytbKeep=true;" +
                       "var v=document.querySelector('video');" +
                       "if(v&&v.currentTime>4){v.currentTime=0;v.play();}" +
                       "else{var b=document.querySelector('.ytp-prev-button');if(b)b.click();else history.back();}");
                    break;
                case "SEEK":
                    if (posMs >= 0) js("var v=document.querySelector('video');if(v)v.currentTime=" + (posMs / 1000.0) + ";");
                    break;
                case "FF":
                    js("var v=document.querySelector('video');if(v)v.currentTime+=10;");
                    break;
                case "RW":
                    js("var v=document.querySelector('video');if(v)v.currentTime-=10;");
                    break;
            }
        });
    }

    private void applyLoop() {
        js("var v=document.querySelector('video');if(v){v.loop=" + (loopEnabled ? "true" : "false") + ";" +
           (loopEnabled ? "if(v.ended){v.currentTime=0;var r=v.play();if(r&&r.catch)r.catch(function(){});}" : "") + "}");
    }

    // Chromium pauses media when the WebView window goes hidden. Telling the
    // WebView it is still visible (plus onResume/resumeTimers) is what keeps
    // background audio alive on real phones; JS visibility spoofing alone
    // was not enough (v2.1 real-phone fail).
    private void keepWebVisible() {
        if (web == null) return;
        try { web.dispatchWindowVisibilityChanged(View.VISIBLE); } catch (Exception ignored) {}
        try { web.onResume(); web.resumeTimers(); } catch (Exception ignored) {}
    }

    private void requestAudioFocus() {
        try {
            if (audioManager == null) audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusRequest == null) focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setWillPauseWhenDucked(false)
                        .setOnAudioFocusChangeListener(focusListener).build();
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {}
    }

    // Background keep-alive: YouTube visibility dekhlei pause kore, tai pause() patch + watchdog
    private boolean inCall() {
        try {
            if (audioManager == null) audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
            int m = audioManager.getMode();
            return m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION;
        } catch (Exception e) { return false; }
    }

    private void enableKeepPlaying() {
        if (userPaused || (!shouldPlay && !videoPlaying)) return; // user paused: minimise must not resume
        shouldPlay = true;
        // Do NOT request audio focus here: Chromium holds it while playing,
        // and stealing it on minimise is what paused the video (v3.0). Call
        // pause is handled by Chromium's own focus loss + inCall() gate.
        startPlaybackService();
        if (filters != null) js(filters.injectJs());
        js("window.__ytbUserPause=false;window.__ytbKeep=true;" +
           "var v=document.querySelector('video');if(v&&v.paused&&!v.ended){var r=v.play();if(r&&r.catch)r.catch(function(){});}");
        keepWebVisible();
        // Chromium's hidden-window pause can land AFTER we leave; retry.
        for (long d : new long[]{350, 900, 1800}) {
            watchdog.postDelayed(() -> {
                if (backgrounded && shouldPlay && !userPaused && !focusLost && !inCall() && web != null) {
                    keepWebVisible();
                    js("window.__ytbUserPause=false;window.__ytbKeep=true;" +
                       "var v=document.querySelector('video');" +
                       "if(v&&v.paused&&!v.ended){var r=v.play();if(r&&r.catch)r.catch(function(){});}");
                }
            }, d);
        }
    }

    // ---- Settings: premium dark sheet in the app's own design language ----
    private void closeSettings() {
        if (settingsOverlay != null && root != null) root.removeView(settingsOverlay);
        settingsOverlay = null;
    }

    // Drawer background: rounded top corners only, square bottom so the sheet
    // fills left/right/bottom with zero gap (per Gurudev).
    private GradientDrawable sheetBackground() {
        GradientDrawable bg = new GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF1E1E1E, 0xFF121212});
        float r = dp(28);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        bg.setStroke(Math.max(1, dp(1)), 0xFF333333);
        return bg;
    }

    // Smooth bottom-up drawer entrance: backdrop fades, sheet slides up.
    private void presentSheet(View overlay, View scroll) {
        overlay.setAlpha(0f);
        overlay.animate().alpha(1f).setDuration(220).start();
        scroll.post(() -> {
            int h = scroll.getHeight();
            if (h <= 0) h = Math.round(root.getHeight() * 0.6f);
            scroll.setTranslationY(h);
            scroll.animate().translationY(0f).setDuration(340)
                .setInterpolator(new DecelerateInterpolator(1.6f)).start();
        });
    }

    private LinearLayout sheetShell(String title, String subtitle) {
        closeSettings();
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0xCC000000);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> closeSettings());
        ScrollView scroll = new ScrollView(this);
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(18), dp(18), dp(18), dp(30));
        sheet.setBackground(sheetBackground());
        sheet.setClickable(true);
        // grab handle
        View handle = new View(this);
        handle.setBackground(rounded(0xFF3A3A3A, 999));
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(dp(42), dp(4));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.setMargins(0, 0, 0, dp(14));
        sheet.addView(handle, hLp);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout headText = new LinearLayout(this);
        headText.setOrientation(LinearLayout.VERTICAL);
        headText.addView(tv(title, 0xFFFFFFFF, 21, true));
        TextView sub = tv(subtitle, 0xFF9A9A9A, 12.5f, false);
        sub.setPadding(0, dp(2), 0, 0);
        headText.addView(sub);
        head.addView(headText, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView close = tv("\u2715", 0xFFF2F2F2, 15, true);
        close.setGravity(Gravity.CENTER);
        close.setBackground(roundedStroke(0xFF242424, 0xFF383838, 999));
        close.setClickable(true);
        close.setContentDescription("Close settings");
        close.setOnClickListener(v -> closeSettings());
        head.addView(close, new LinearLayout.LayoutParams(dp(38), dp(38)));
        LinearLayout.LayoutParams headLp = new LinearLayout.LayoutParams(-1, -2);
        headLp.setMargins(dp(2), 0, 0, dp(14));
        sheet.addView(head, headLp);
        scroll.addView(sheet, new FrameLayout.LayoutParams(-1, -2));
        FrameLayout.LayoutParams scrollLp = new FrameLayout.LayoutParams(-1, -2);
        scrollLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        scrollLp.setMargins(0, dp(40), 0, 0);
        overlay.addView(scroll, scrollLp);
        settingsOverlay = overlay;
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        presentSheet(overlay, scroll);
        return sheet;
    }


    // ---- Full screens: Menu and Downloads are separate screens with proper
    // back navigation, not bottom drawers (per Gurudev, v5.3). ----
    private void closeScreen() {
        if (screenOverlay != null && root != null) root.removeView(screenOverlay);
        screenOverlay = null;
        currentScreen = "";
    }

    private LinearLayout screenShell(String title, String subtitle, String screen,
                                     final Runnable backAction) {
        closeSettings();
        if (screenOverlay != null && root != null) root.removeView(screenOverlay);
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{0xFF171717, 0xFF0B0B0B}));
        overlay.setClickable(true); // block touches reaching the page behind
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        // Header: back button + title/subtitle + logo mark
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(16), dp(16), dp(16), dp(12));
        FrameLayout back = new FrameLayout(this);
        back.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
            roundedStroke(0xFF242424, 0xFF383838, 999), rounded(0xFFFFFFFF, 999)));
        back.setClickable(true);
        back.setContentDescription("Back");
        back.setOnClickListener(v -> backAction.run());
        IconView backIcon = new IconView(12, 0xFFF2F2F2);
        FrameLayout.LayoutParams backIconLp = new FrameLayout.LayoutParams(dp(22), dp(22));
        backIconLp.gravity = Gravity.CENTER;
        back.addView(backIcon, backIconLp);
        head.addView(back, new LinearLayout.LayoutParams(dp(42), dp(42)));
        LinearLayout headText = new LinearLayout(this);
        headText.setOrientation(LinearLayout.VERTICAL);
        headText.addView(tv(title, 0xFFFFFFFF, 23, true));
        TextView sub = tv(subtitle, 0xFF9A9A9A, 12.5f, false);
        sub.setPadding(0, dp(2), 0, 0);
        headText.addView(sub);
        LinearLayout.LayoutParams htLp = new LinearLayout.LayoutParams(0, -2, 1f);
        htLp.setMargins(dp(14), 0, dp(10), 0);
        head.addView(headText, htLp);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.splash_icon);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setContentDescription("TubeMitra");
        head.addView(logo, new LinearLayout.LayoutParams(dp(40), dp(40)));
        page.addView(head, new LinearLayout.LayoutParams(-1, -2));
        View divider = new View(this);
        divider.setBackgroundColor(0xFF2A2A2A);
        page.addView(divider, new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))));
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(16), dp(18), dp(30));
        scroll.addView(content, new FrameLayout.LayoutParams(-1, -2));
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        overlay.addView(page, new FrameLayout.LayoutParams(-1, -1));
        screenOverlay = overlay;
        currentScreen = screen;
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        overlay.setAlpha(0f);
        overlay.setTranslationX(dp(56));
        overlay.animate().alpha(1f).translationX(0f).setDuration(260)
            .setInterpolator(new DecelerateInterpolator(1.6f)).start();
        return content;
    }

    private View settingsRow(int iconKind, int tileColor, int iconColor,
                             String title, String subtitle, View trailing,
                             View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(11), dp(12), dp(11));
        GradientDrawable base = roundedStroke(0xFF1B1B1B, 0xFF2C2C2C, 18);
        row.setBackground(new RippleDrawable(
            ColorStateList.valueOf(0x22FFFFFF), base, rounded(0xFFFFFFFF, 18)));
        row.setClickable(true);
        row.setContentDescription(title);
        if (click != null) row.setOnClickListener(click);
        FrameLayout tile = new FrameLayout(this);
        tile.setBackground(rounded(tileColor, 13));
        IconView icon = new IconView(iconKind, iconColor);
        FrameLayout.LayoutParams iLp = new FrameLayout.LayoutParams(dp(22), dp(22));
        iLp.gravity = Gravity.CENTER;
        tile.addView(icon, iLp);
        row.addView(tile, new LinearLayout.LayoutParams(dp(42), dp(42)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(tv(title, 0xFFF5F5F5, 15.5f, true));
        TextView sub = tv(subtitle, 0xFF9A9A9A, 12.5f, false);
        sub.setPadding(0, dp(1), 0, 0);
        texts.addView(sub);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, -2, 1f);
        tLp.setMargins(dp(12), 0, dp(8), 0);
        row.addView(texts, tLp);
        if (trailing != null) row.addView(trailing);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, -2);
        rowLp.setMargins(0, 0, 0, dp(8));
        row.setLayoutParams(rowLp);
        return row;
    }

    private TextView chevron() {
        TextView c = tv("\u203A", 0xFF6E6E6E, 22, false);
        c.setGravity(Gravity.CENTER);
        return c;
    }

    private void showInfo(String title, String message) {
        LinearLayout sheet = screenShell(title, "TubeMitra v5.3", "info", () -> showSettings());
        TextView body = tv(message, 0xFFD8D8D8, 14.5f, false);
        body.setLineSpacing(dp(3), 1.15f);
        body.setPadding(dp(4), dp(2), dp(4), dp(6));
        sheet.addView(body);
        TextView ok = tv("Got it", 0xFFFFFFFF, 15, true);
        ok.setGravity(Gravity.CENTER);
        ok.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
            rounded(0xFFE62117, 16), rounded(0xFFFFFFFF, 16)));
        ok.setClickable(true);
        ok.setOnClickListener(v -> showSettings());
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(-1, dp(50));
        okLp.setMargins(0, dp(10), 0, 0);
        sheet.addView(ok, okLp);
    }


    // ---- Share to TubeMitra: ACTION_SEND / VIEW with a YouTube link ----
    private String extractYouTubeUrl(Intent in) {
        if (in == null) return null;
        String text = null;
        if (Intent.ACTION_SEND.equals(in.getAction())) text = in.getStringExtra(Intent.EXTRA_TEXT);
        else if (in.getData() != null) text = in.getData().toString();
        if (text == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
            "(?:youtube\\.com/(?:watch\\?[^\\s]*v=|shorts/|live/|embed/)|youtu\\.be/)([A-Za-z0-9_-]{6,})").matcher(text);
        if (m.find()) return "https://m.youtube.com/watch?v=" + m.group(1);
        if (text.contains("youtube.com")) return text.trim().replace("www.youtube.com", "m.youtube.com");
        return null;
    }
    private void autoplaySoon() {
        shouldPlay = true; userPaused = false;
        for (long d : new long[]{1200, 2500, 4500}) watchdog.postDelayed(() -> {
            if (web != null && !backgrounded) js("window.__ytbUserPause=false;window.__ytbKeep=true;var v=document.querySelector('video');if(v&&v.paused&&!v.ended){var r=v.play();if(r&&r.catch)r.catch(function(){});}");
        }, d);
    }

    // ---- Download: yt-dlp-style Innertube extraction, resolution picker ----
    // (yt-dlp itself is a Python program and cannot run inside this APK;
    // this uses the same player endpoint yt-dlp uses, natively in Java.)
    private static class DlFormat {
        String label, ext, kind; // kind: muxed | video | audio
        long size, bitrate; int height; boolean hasAudio, mergeAudio;
        final List<String> urls = new ArrayList<>();       // fallback sources
        final List<String> audioUrls = new ArrayList<>();  // for mux merge
    }
    private void startDownloadPicker() {
        if (web == null) return;
        Toast.makeText(this, "Fetching resolutions...", Toast.LENGTH_SHORT).show();
        // First jugar: the page's own player response (logged-in WebView
        // session) already carries streamingData; clients below add sources.
        js("(function(){try{var m=location.href.match(/[?&]v=([A-Za-z0-9_-]{6,})/)||location.pathname.match(/\\/(?:shorts|live)\\/([A-Za-z0-9_-]{6,})/);" +
           "var k='',vd='',sts=0,sd='';" +
           "try{k=(window.ytcfg&&ytcfg.get&&ytcfg.get('INNERTUBE_API_KEY'))||'';" +
           "vd=(window.ytcfg&&ytcfg.get&&ytcfg.get('VISITOR_DATA'))||'';" +
           "sts=(window.ytcfg&&ytcfg.get&&ytcfg.get('STS'))||0;}catch(e){}" +
           "try{if(window.ytInitialPlayerResponse&&ytInitialPlayerResponse.streamingData)" +
           "sd=JSON.stringify(ytInitialPlayerResponse.streamingData);}catch(e){}" +
           "var t=(document.title||'').replace(/\\s*-\\s*YouTube\\s*$/,'').trim();" +
           "AndroidBridge.onDownloadInfo(m?m[1]:'',t,k,sd,vd,sts|0);}catch(e){AndroidBridge.onDownloadInfo('','','','', '',0);}})();");
    }

    // Multiple jugar: try several Innertube clients (the same fallback chain
    // yt-dlp uses). Each client that answers adds its URLs as extra sources
    // for the same resolution, so a 403/expired link falls through to the
    // next source instead of failing the download.
    private JSONObject fetchPlayer(String videoId, String key, String[] client, String visitorData, int sts) {
        try {
            JSONObject c = new JSONObject()
                .put("clientName", client[0]).put("clientVersion", client[1])
                .put("hl", "en").put("gl", "IN");
            if (client[0].equals("ANDROID")) c.put("androidSdkVersion", 30).put("osName", "Android").put("osVersion", "11");
            if (client[0].equals("IOS")) c.put("deviceMake", "Apple").put("deviceModel", "iPhone16,2")
                .put("osName", "iPhone").put("osVersion", "18.3.2.22D82");
            if (client[0].equals("ANDROID_VR")) c.put("androidSdkVersion", 32)
                .put("deviceMake", "Oculus").put("deviceModel", "Quest 3").put("osName", "Android").put("osVersion", "12L");
            if (client[0].equals("VISIONOS"))
                c.put("deviceMake", "Apple").put("deviceModel", "RealityDevice17,1")
                 .put("osName", "visionOS").put("osVersion", "26.5.23O471");
            if (visitorData != null && !visitorData.isEmpty()) c.put("visitorData", visitorData);
            JSONObject body = new JSONObject()
                .put("context", new JSONObject().put("client", c))
                .put("videoId", videoId).put("contentCheckOk", true).put("racyCheckOk", true);
            if (sts > 0) body.put("playbackContext", new JSONObject().put(
                "contentPlaybackContext", new JSONObject().put("signatureTimestamp", sts)));
            if (client[0].equals("TVHTML5_SIMPLY_EMBEDDED_PLAYER"))
                body.getJSONObject("context").put("thirdParty",
                    new JSONObject().put("embedUrl", "https://www.youtube.com/"));
            HttpURLConnection conn = (HttpURLConnection) new URL(
                "https://www.youtube.com/youtubei/v1/player?key=" + key + "&prettyPrint=false").openConnection();
            conn.setRequestMethod("POST"); conn.setConnectTimeout(10000); conn.setReadTimeout(10000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("User-Agent", client[2]);
            conn.setRequestProperty("X-YouTube-Client-Name", client[3]);
            conn.setRequestProperty("X-YouTube-Client-Version", client[1]);
            conn.setRequestProperty("Origin", "https://www.youtube.com");
            // yt-dlp smoke test (v4.5): without the visitor-id header the
            // player API answers LOGIN_REQUIRED and returns no formats;
            // with it, VISIONOS returns unciphered adaptive URLs that
            // download with plain GET (200) and Range (206).
            if (visitorData != null && !visitorData.isEmpty())
                conn.setRequestProperty("X-Goog-Visitor-Id", visitorData);
            try {
                String cookies = CookieManager.getInstance().getCookie("https://www.youtube.com");
                if (cookies != null && !cookies.isEmpty())
                    conn.setRequestProperty("Cookie", cookies);
            } catch (Exception ignored) {}
            conn.setDoOutput(true);
            OutputStream os = conn.getOutputStream();
            os.write(body.toString().getBytes(StandardCharsets.UTF_8)); os.close();
            if (conn.getResponseCode() != 200) return null;
            BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(); String line;
            while ((line = r.readLine()) != null) sb.append(line);
            JSONObject root = new JSONObject(sb.toString());
            JSONObject ps = root.optJSONObject("playabilityStatus");
            if (ps != null && !"OK".equals(ps.optString("status", "OK"))
                    && root.optJSONObject("streamingData") == null) return null;
            return root.optJSONObject("streamingData");
        } catch (Exception e) { return null; }
    }

    private void collectFormats(JSONObject sd, Map<String, DlFormat> byKey) {
        JSONArray muxed = sd.optJSONArray("formats");
        if (muxed != null) for (int i = 0; i < muxed.length(); i++) {
            JSONObject f = muxed.optJSONObject(i);
            if (f == null || !f.has("url")) continue;
            String mime = f.optString("mimeType", "");
            String ext = mime.contains("webm") ? "webm" : "mp4";
            int h = f.optInt("height", 0); if (h <= 0) continue;
            String k = "muxed|" + h + "|" + ext;
            DlFormat d = byKey.get(k);
            if (d == null) { d = new DlFormat(); d.kind = "muxed"; d.hasAudio = true;
                d.ext = ext; d.height = h; byKey.put(k, d); }
            if (!d.urls.contains(f.optString("url"))) d.urls.add(f.optString("url"));
            if (d.size == 0) d.size = f.optLong("contentLength", 0);
        }
        JSONArray ad = sd.optJSONArray("adaptiveFormats");
        if (ad != null) for (int i = 0; i < ad.length(); i++) {
            JSONObject f = ad.optJSONObject(i);
            if (f == null || !f.has("url")) continue;
            String mime = f.optString("mimeType", "");
            if (mime.startsWith("audio/")) {
                String ext = mime.contains("webm") ? "webm" : "m4a";
                long br = f.optLong("bitrate", 0);
                long bucket = Math.max(1, Math.round(br / 32000.0));
                String k = "audio|" + ext + "|" + bucket;
                DlFormat d = byKey.get(k);
                if (d == null) { d = new DlFormat(); d.kind = "audio"; d.hasAudio = true;
                    d.ext = ext; d.bitrate = br; byKey.put(k, d); }
                if (br > d.bitrate) d.bitrate = br;
                if (!d.urls.contains(f.optString("url"))) d.urls.add(f.optString("url"));
                if (d.size == 0) d.size = f.optLong("contentLength", 0);
                continue;
            }
            if (!mime.startsWith("video/")) continue;
            boolean avc = mime.contains("avc1");
            String ext = mime.contains("webm") ? "webm" : "mp4";
            if (ext.equals("mp4") && !avc) continue; // av01 mp4 won't mux/play everywhere
            int h = f.optInt("height", 0); if (h <= 0) continue;
            String k = "video|" + h + "|" + ext;
            DlFormat d = byKey.get(k);
            if (d == null) { d = new DlFormat(); d.kind = "video"; d.hasAudio = false;
                d.ext = ext; d.height = h; byKey.put(k, d); }
            if (!d.urls.contains(f.optString("url"))) d.urls.add(f.optString("url"));
            if (d.size == 0) d.size = f.optLong("contentLength", 0);
        }
    }

    private void fetchDownloadFormats(final String videoId, final String title, final String apiKey,
            final String streamingJson, final String visitorData, final int sts) {
        if (videoId == null || videoId.isEmpty()) {
            Toast.makeText(this, "Open a video first, then Download", Toast.LENGTH_LONG).show(); return;
        }
        new Thread(() -> {
            String key = (apiKey == null || apiKey.isEmpty())
                ? "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w" : apiKey;
            String[][] clients = {
                // Trusted extractor first: yt-dlp's current default client.
                // Smoke-tested 2026-12-14: actual merged MP4 download OK.
                {"VISIONOS", "1.02", "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15", "101"},
                {"ANDROID", "20.10.38", "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip", "3"},
                {"IOS", "20.10.4", "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X)", "5"},
                {"ANDROID_VR", "1.65.10", "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; Quest 3) gzip", "28"},
                {"TVHTML5_SIMPLY_EMBEDDED_PLAYER", "2.0", "Mozilla/5.0 (SMART-TV; Linux; Tizen 6.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/6.0 TV Safari/538.1", "85"},
                {"WEB", "2.20251210.01.00", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36", "1"},
            };
            Map<String, DlFormat> byKey = new LinkedHashMap<>();
            int sources = 0;
            if (streamingJson != null && !streamingJson.isEmpty()) {
                try { collectFormats(new JSONObject(streamingJson), byKey); sources++; }
                catch (Exception ignored) {}
            }
            for (String[] client : clients) {
                JSONObject sd = fetchPlayer(videoId, key, client, visitorData, sts);
                if (sd != null) { collectFormats(sd, byKey); sources++; }
                // Enough jugar: 2+ clients answered with a full ladder.
                long heights = 0, audios = 0;
                for (DlFormat d : byKey.values()) {
                    if (!d.kind.equals("audio")) heights++;
                    else audios++;
                }
                if (sources >= 2 && heights >= 5 && audios >= 2) break;
            }
            List<DlFormat> videos = new ArrayList<>(), audios = new ArrayList<>();
            DlFormat bestM4a = null;
            for (DlFormat d : byKey.values()) {
                if (d.kind.equals("audio")) {
                    audios.add(d);
                    if (d.ext.equals("m4a") && (bestM4a == null || d.bitrate > bestM4a.bitrate)) bestM4a = d;
                } else videos.add(d);
            }
            Collections.sort(videos, (a, b) -> a.height != b.height
                ? b.height - a.height
                : (a.kind.equals("muxed") ? -1 : 1) - (b.kind.equals("muxed") ? -1 : 1));
            Collections.sort(audios, (a, b) -> Long.compare(b.bitrate, a.bitrate));
            // Fewer, working options only (v4.5): curated MP4 ladder
            // 1080/720/480/360 (muxed preferred at same height) + best M4A
            // audio. WebM/video-only/4K rows dropped - they were the ones
            // failing or confusing. Fall back to the tallest MP4 available
            // if the video has none of the curated heights.
            {
                List<DlFormat> curated = new ArrayList<>();
                for (int h : new int[]{1080, 720, 480, 360}) {
                    DlFormat pick = null;
                    for (DlFormat d : videos) {
                        if (d.height != h || !d.ext.equals("mp4")) continue;
                        if (pick == null || (d.kind.equals("muxed") && !pick.kind.equals("muxed"))) pick = d;
                    }
                    if (pick != null) curated.add(pick);
                }
                if (curated.isEmpty())
                    for (DlFormat d : videos)
                        if (d.ext.equals("mp4")) { curated.add(d); break; }
                videos = curated;
            }
            audios.removeIf(d -> !d.ext.equals("m4a"));
            if (audios.size() > 1) audios = new ArrayList<>(audios.subList(0, 1));
            for (DlFormat d : videos) {
                if (d.kind.equals("muxed")) {
                    d.label = d.height + "p · " + d.ext.toUpperCase(Locale.ENGLISH) + " · with audio";
                } else if (d.ext.equals("mp4") && bestM4a != null) {
                    // High resolutions come video-only; merge best audio in-app.
                    d.mergeAudio = true; d.audioUrls.addAll(bestM4a.urls);
                    if (bestM4a.size > 0 && d.size > 0) d.size += bestM4a.size;
                    d.label = d.height + "p · MP4 · with audio (merged)";
                } else {
                    d.label = d.height + "p · " + d.ext.toUpperCase(Locale.ENGLISH) + " · video only";
                }
            }
            for (DlFormat d : audios)
                d.label = "Audio · " + d.ext.toUpperCase(Locale.ENGLISH) + " · "
                    + Math.round(d.bitrate / 1000.0) + " kbps";
            final List<DlFormat> out = new ArrayList<>(videos);
            out.addAll(audios);
            // Working links only: probe each candidate with a 1KB Range
            // request (plain GET gets 403 from googlevideo). Dead options
            // are dropped before the sheet ever shows them.
            out.removeIf(d -> !probeWorking(d.urls));
            for (DlFormat d : out)
                if (d.mergeAudio && !probeWorking(d.audioUrls)) {
                    d.mergeAudio = false;
                    d.label = d.height + "p \u00b7 MP4 \u00b7 video only";
                }
            runOnUiThread(() -> showDownloadSheet(videoId, title, out));
        }).start();
    }

    // A link is "working" only if a Range request returns bytes. Working
    // URL is moved to the front so the download starts with it.
    private boolean probeWorking(List<String> urls) {
        for (int i = 0; i < urls.size(); i++) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(urls.get(i)).openConnection();
                c.setConnectTimeout(8000); c.setReadTimeout(8000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent",
                    "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip");
                c.setRequestProperty("Range", "bytes=0-1023");
                int code = c.getResponseCode();
                if (code == 206 || code == 200) {
                    InputStream in = c.getInputStream();
                    int n = in.read(new byte[1024]); in.close(); c.disconnect();
                    if (n > 0) {
                        if (i > 0) urls.add(0, urls.remove(i));
                        return true;
                    }
                }
                c.disconnect();
            } catch (Exception ignored) { /* try next source */ }
        }
        return false;
    }

    private void showDownloadSheet(String videoId, String title, List<DlFormat> formats) {
        if (root == null) return;
        if (formats.isEmpty()) {
            Toast.makeText(this, "No downloadable formats for this video", Toast.LENGTH_LONG).show(); return;
        }
        // Bottom-up menu (sheetShell slides up from the bottom, full width,
        // zero side/bottom gap): every resolution row carries a download icon.
        LinearLayout sheet = sheetShell("Download video",
            (title == null || title.isEmpty() ? "Choose resolution" : title));
        for (final DlFormat d : formats) {
            String size = d.size > 0 ? String.format(Locale.ENGLISH, "%.1f MB", d.size / 1048576.0) : "size unknown";
            String sub = size + " · Downloads/TubeMitra"
                + (d.urls.size() > 1 ? " · " + d.urls.size() + " sources" : "");
            FrameLayout dlBtn = new FrameLayout(this);
            dlBtn.setBackground(roundedStroke(0xFF14231A, 0xFF24543A, 999));
            dlBtn.setContentDescription("Download " + d.label);
            IconView dlIcon = new IconView(9, 0xFF4ADE80);
            FrameLayout.LayoutParams iLp = new FrameLayout.LayoutParams(dp(20), dp(20));
            iLp.gravity = Gravity.CENTER;
            dlBtn.addView(dlIcon, iLp);
            sheet.addView(settingsRow(9, 0xFF14231A, 0xFF4ADE80, d.label, sub,
                dlBtn, v -> { closeSettings(); enqueueDownload(videoId, title, d); }));
            dlBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        }
    }

    // One live download: the popup card, its cancel flag and speed samples.
    // Kept fully inside the download path; playback/background code never
    // reads or writes any of this.
    private class DlJob {
        final String videoId, title, name;
        final DlFormat format;
        final int notifyId;
        volatile boolean cancelled = false;
        volatile HttpURLConnection connection;
        View card;
        TextView statusText, detailText, cancelButton, pctText;
        ProgressBar bar;
        long lastSampleBytes = 0, lastSampleAt = 0, lastUiAt = 0, lastNotifyAt = 0;
        int lastNotifyPct = -1;
        double speedBps = 0;
        DlJob(String videoId, String title, String name, DlFormat format) {
            this.videoId = videoId == null ? "" : videoId;
            this.title = title == null || title.isEmpty() ? "TubeMitra video" : title;
            this.name = name;
            this.format = format;
            this.notifyId = 1000 + Math.abs((name + System.nanoTime()).hashCode() % 10000);
        }
    }

    private String fmtBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ENGLISH, "%.0f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024)
            return String.format(Locale.ENGLISH, "%.1f MB", bytes / 1048576.0);
        return String.format(Locale.ENGLISH, "%.2f GB", bytes / 1073741824.0);
    }

    // Bottom progress popup: thumbnail, title, percent, speed, cancel.
    // Non-modal card above the bottom nav; the page stays usable behind it.
    private void showDownloadPopup(final DlJob job) {
        if (root == null) return;
        if (downloadPopupStack == null) {
            downloadPopupStack = new LinearLayout(this);
            downloadPopupStack.setOrientation(LinearLayout.VERTICAL);
            FrameLayout.LayoutParams stackLp = new FrameLayout.LayoutParams(-1, -2);
            stackLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            stackLp.setMargins(dp(12), 0, dp(12), dp(72));
            root.addView(downloadPopupStack, stackLp);
        }
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(13), dp(14), dp(12));
        GradientDrawable cardBg = new GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{0xFA242424, 0xFA141414});
        cardBg.setCornerRadius(dp(20));
        cardBg.setStroke(Math.max(1, dp(1)), 0xFF3D3D3D);
        card.setBackground(cardBg);
        card.setElevation(dp(14));
        // Red accent strip across the top of the card
        View accent = new View(this);
        GradientDrawable accentBg = new GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            new int[]{0xFFE62117, 0xFFFF6B5E});
        accentBg.setCornerRadius(dp(999));
        accent.setBackground(accentBg);
        LinearLayout.LayoutParams accentLp = new LinearLayout.LayoutParams(dp(44), dp(4));
        accentLp.setMargins(0, 0, 0, dp(11));
        card.addView(accent, accentLp);
        card.setClickable(true);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        final ImageView thumb = new ImageView(this);
        thumb.setImageResource(R.drawable.splash_icon);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setBackground(rounded(0xFF262626, 10));
        thumb.setClipToOutline(true);
        thumb.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(10));
            }
        });
        thumb.setContentDescription("Video thumbnail");
        top.addView(thumb, new LinearLayout.LayoutParams(dp(96), dp(54)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView title = tv(job.title, 0xFFF5F5F5, 14, true);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(title);
        job.statusText = tv("Downloading " + job.format.label, 0xFF9A9A9A, 12, false);
        job.statusText.setPadding(0, dp(3), 0, 0);
        job.statusText.setMaxLines(1);
        job.statusText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(job.statusText);
        LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(0, -2, 1f);
        textsLp.setMargins(dp(11), 0, dp(8), 0);
        top.addView(texts, textsLp);
        job.cancelButton = tv("Cancel", 0xFFFF8A7A, 12.5f, true);
        job.cancelButton.setGravity(Gravity.CENTER);
        job.cancelButton.setPadding(dp(13), dp(8), dp(13), dp(8));
        job.cancelButton.setBackground(roundedStroke(0xFF2E1717, 0xFF6B2A22, 999));
        job.cancelButton.setClickable(true);
        job.cancelButton.setContentDescription("Cancel download");
        job.cancelButton.setOnClickListener(v -> {
            if (job.card != null && "Close".equals(job.cancelButton.getText().toString())) {
                dismissDownloadPopup(job);
                return;
            }
            job.cancelled = true;
            HttpURLConnection c = job.connection;
            if (c != null) c.disconnect();
            job.cancelButton.setText("Cancelling");
            job.cancelButton.setEnabled(false);
            job.statusText.setText("Cancelling download...");
        });
        LinearLayout rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);
        rightCol.setGravity(Gravity.END);
        job.pctText = tv("0%", 0xFFF5F5F5, 20, true);
        job.pctText.setGravity(Gravity.END);
        rightCol.addView(job.pctText);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(-2, -2);
        cancelLp.setMargins(0, dp(6), 0, 0);
        rightCol.addView(job.cancelButton, cancelLp);
        top.addView(rightCol, new LinearLayout.LayoutParams(-2, -2));
        card.addView(top);
        job.bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        job.bar.setMax(100);
        job.bar.setProgress(0);
        job.bar.getProgressDrawable().setColorFilter(0xFFE62117,
            android.graphics.PorterDuff.Mode.SRC_IN);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(-1, dp(6));
        barLp.setMargins(0, dp(11), 0, dp(7));
        card.addView(job.bar, barLp);
        job.detailText = tv("0%  ·  starting...", 0xFFBDBDBD, 12, false);
        card.addView(job.detailText);
        job.card = card;
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.setMargins(0, dp(8), 0, 0);
        downloadPopupStack.addView(card, cardLp);
        card.setAlpha(0f);
        card.setTranslationY(dp(24));
        card.animate().alpha(1f).translationY(0f).setDuration(260)
            .setInterpolator(new DecelerateInterpolator(1.6f)).start();
        if (!job.videoId.isEmpty()) new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(
                    "https://i.ytimg.com/vi/" + job.videoId + "/hqdefault.jpg").openConnection();
                c.setConnectTimeout(8000); c.setReadTimeout(8000);
                final Bitmap bmp = BitmapFactory.decodeStream(c.getInputStream());
                if (bmp != null) runOnUiThread(() -> thumb.setImageBitmap(bmp));
            } catch (Exception ignored) { /* app icon stays as placeholder */ }
        }).start();
    }

    private void dismissDownloadPopup(final DlJob job) {
        if (job.card == null || downloadPopupStack == null) return;
        final View card = job.card;
        job.card = null;
        card.animate().alpha(0f).translationY(dp(18)).setDuration(200)
            .withEndAction(() -> downloadPopupStack.removeView(card)).start();
    }

    // Progress from the download thread: percent + smoothed speed + ETA.
    private void reportDownloadProgress(final DlJob job, String phase,
                                        long downloaded, long total) {
        long now = System.currentTimeMillis();
        if (job.lastSampleAt > 0 && now > job.lastSampleAt && downloaded >= job.lastSampleBytes) {
            double inst = (downloaded - job.lastSampleBytes) * 1000.0 / (now - job.lastSampleAt);
            job.speedBps = job.speedBps <= 0 ? inst : job.speedBps * 0.65 + inst * 0.35;
        }
        job.lastSampleBytes = downloaded;
        job.lastSampleAt = now;
        if (now - job.lastUiAt < 250 && total > 0 && downloaded < total) return;
        job.lastUiAt = now;
        final int pct = total > 0
            ? (int) Math.max(0, Math.min(99, downloaded * 100 / total)) : -1;
        final String detail;
        if (pct >= 0) {
            String eta = "";
            if (job.speedBps > 1024 && total > downloaded) {
                long secs = Math.round((total - downloaded) / job.speedBps);
                eta = secs >= 60 ? "  ·  " + (secs / 60) + "m " + (secs % 60) + "s left"
                                 : "  ·  " + secs + "s left";
            }
            detail = pct + "%  ·  " + fmtBytes(downloaded) + " / " + fmtBytes(total)
                + (job.speedBps > 0 ? "  ·  " + fmtBytes(Math.round(job.speedBps)) + "/s" : "")
                + eta;
        } else {
            detail = fmtBytes(downloaded) + " downloaded"
                + (job.speedBps > 0 ? "  ·  " + fmtBytes(Math.round(job.speedBps)) + "/s" : "");
        }
        final String status = phase + " " + job.format.label;
        runOnUiThread(() -> {
            if (job.card == null) return;
            job.statusText.setText(status);
            job.detailText.setText(detail);
            if (job.pctText != null) job.pctText.setText(pct >= 0 ? pct + "%" : "--%");
            if (pct >= 0) { job.bar.setIndeterminate(false); job.bar.setProgress(pct); }
            else job.bar.setIndeterminate(true);
        });
        if (pct >= 0 && (Math.abs(pct - job.lastNotifyPct) >= 2 || now - job.lastNotifyAt >= 1000)) {
            job.lastNotifyPct = pct; job.lastNotifyAt = now;
            downloadNotify(job.notifyId, job.name, pct, false);
        }
    }

    private void finishDownloadPopup(final DlJob job, String status, String detail,
                                     int color, boolean autoDismiss) {
        runOnUiThread(() -> {
            if (job.card == null) return;
            job.statusText.setText(status);
            job.statusText.setTextColor(color);
            if (job.pctText != null && color == 0xFF4ADE80) job.pctText.setText("100%");
            job.detailText.setText(detail);
            job.bar.setIndeterminate(false);
            if (color == 0xFF4ADE80) {
                job.bar.setProgress(100);
                job.bar.getProgressDrawable().setColorFilter(color,
                    android.graphics.PorterDuff.Mode.SRC_IN);
            }
            job.cancelButton.setText("Close");
            job.cancelButton.setEnabled(true);
            job.cancelButton.setTextColor(0xFFF2F2F2);
            job.cancelButton.setBackground(roundedStroke(0xFF242424, 0xFF3A3A3A, 999));
            if (autoDismiss && job.card != null)
                job.card.postDelayed(() -> dismissDownloadPopup(job), 2500);
        });
    }

    private void enqueueDownload(final String videoId, final String title, final DlFormat d) {
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 2);
        String base = (title == null || title.isEmpty() ? "TubeMitra-video" : title)
            .replaceAll("[\\\\/:*?\"<>|]", "_");
        if (base.length() > 80) base = base.substring(0, 80);
        final String name = base + " [" + d.label.split(" ")[0] + "]."
            + (d.mergeAudio ? "mp4" : d.ext);
        final DlJob job = new DlJob(videoId, title, name, d);
        showDownloadPopup(job);
        new Thread(() -> runDownload(job)).start();
    }
    private void downloadNotify(int id, String title, int pct, boolean done) {
        try {
            String ch = "downloads";
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26)
                nm.createNotificationChannel(new NotificationChannel(ch, "Downloads", NotificationManager.IMPORTANCE_LOW));
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, ch) : new Notification.Builder(this);
            b.setSmallIcon(R.drawable.ic_notification).setContentTitle(title)
             .setContentText(done ? "Saved to Downloads/TubeMitra" : "Downloading " + pct + "%")
             .setOngoing(!done).setOnlyAlertOnce(true);
            if (!done) b.setProgress(100, pct, pct < 0);
            nm.notify(id, b.build());
        } catch (Exception ignored) {}
    }

    // Chunked Range download (v4.5 root-cause fix): googlevideo returns
    // 403 to a plain GET; only Range requests deliver bytes (verified:
    // plain=403, Range=206). 4MB chunks, per-chunk retry, and the byte
    // offset carries across fallback URLs so a dead source resumes on
    // the next one instead of restarting or failing.
    private boolean downloadToFile(DlJob job, List<String> urls, File dest, long expected,
                                   String phase, long baseBytes) {
        final long CHUNK = 4L * 1024 * 1024;
        long total = expected;
        long got = 0;
        int urlIdx = 0;
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(dest))) {
            job.lastSampleBytes = baseBytes;
            job.lastSampleAt = System.currentTimeMillis();
            while (!job.cancelled) {
                if (total > 0 && got >= total) break;
                if (urlIdx >= urls.size()) return false;
                long chunkEnd = total > 0 ? Math.min(total - 1, got + CHUNK - 1) : got + CHUNK - 1;
                boolean chunkOk = false;
                for (int attempt = 0; attempt < 3 && !chunkOk && !job.cancelled; attempt++) {
                    HttpURLConnection c = null;
                    try {
                        c = (HttpURLConnection) new URL(urls.get(urlIdx)).openConnection();
                        job.connection = c;
                        c.setConnectTimeout(15000); c.setReadTimeout(30000);
                        c.setInstanceFollowRedirects(true);
                        c.setRequestProperty("User-Agent",
                            "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip");
                        c.setRequestProperty("Referer", "https://www.youtube.com/");
                        c.setRequestProperty("Range", "bytes=" + got + "-" + chunkEnd);
                        int code = c.getResponseCode();
                        if (code == 200 && got == 0) {
                            // Server ignored Range and sent the whole file.
                            if (total <= 0) total = c.getContentLengthLong();
                            InputStream in = new BufferedInputStream(c.getInputStream());
                            byte[] buf = new byte[65536]; int n;
                            while (!job.cancelled && (n = in.read(buf)) > 0) {
                                out.write(buf, 0, n); got += n;
                                reportDownloadProgress(job, phase, baseBytes + got,
                                    job.format.size > 0 ? job.format.size
                                        : (total > 0 ? baseBytes + total : 0));
                            }
                            in.close();
                            chunkOk = true;
                            break;
                        }
                        if (code == 416 && got > 1024) { total = got; chunkOk = true; break; }
                        if (code != 206) break; // dead source -> next URL
                        String cr = c.getHeaderField("Content-Range");
                        if (cr != null && cr.contains("/")) {
                            try {
                                long t = Long.parseLong(cr.substring(cr.indexOf('/') + 1).trim());
                                if (t > 0) total = t;
                            } catch (Exception ignored) {}
                        }
                        InputStream in = new BufferedInputStream(c.getInputStream());
                        byte[] buf = new byte[65536]; int n; long chunkGot = 0;
                        while (!job.cancelled && (n = in.read(buf)) > 0) {
                            out.write(buf, 0, n); got += n; chunkGot += n;
                            reportDownloadProgress(job, phase, baseBytes + got,
                                job.format.size > 0 ? job.format.size
                                    : (total > 0 ? baseBytes + total : 0));
                        }
                        in.close();
                        chunkOk = chunkGot > 0;
                        if (total > 0 && got >= total) chunkOk = true;
                    } catch (Exception ignored) {
                        if (job.cancelled) return false;
                        // retry same chunk/URL, then fall through to next URL
                    } finally { job.connection = null; if (c != null) c.disconnect(); }
                }
                if (!chunkOk) {
                    if (job.cancelled) return false;
                    urlIdx++; // resume from same offset on next source
                    if (total <= 0 && got > 1024) break; // unknown total, got data
                }
                if (total <= 0 && chunkOk) {
                    // No Content-Range total: a short chunk means EOF.
                    // (chunkEnd-got check handled by next request 416 -> next
                    // URL -> got>1024 break above; keep looping safely.)
                    if (got > 0 && (got % CHUNK) != 0) break;
                }
            }
        } catch (Exception e) { return false; }
        if (job.cancelled) return false;
        return got > 1024 && (total <= 0 || got >= total * 0.98);
    }

    private boolean muxMp4(File video, File audio, File outFile) {
        MediaExtractor vEx = new MediaExtractor(), aEx = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            vEx.setDataSource(video.getAbsolutePath());
            aEx.setDataSource(audio.getAbsolutePath());
            int vTrack = -1, aTrack = -1;
            for (int i = 0; i < vEx.getTrackCount(); i++)
                if (vEx.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith("video/")) vTrack = i;
            for (int i = 0; i < aEx.getTrackCount(); i++)
                if (aEx.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith("audio/")) aTrack = i;
            if (vTrack < 0 || aTrack < 0) return false;
            vEx.selectTrack(vTrack); aEx.selectTrack(aTrack);
            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int vOut = muxer.addTrack(vEx.getTrackFormat(vTrack));
            int aOut = muxer.addTrack(aEx.getTrackFormat(aTrack));
            muxer.start();
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(1024 * 1024);
            android.media.MediaCodec.BufferInfo info = new android.media.MediaCodec.BufferInfo();
            MediaExtractor[] exs = {vEx, aEx}; int[] outs = {vOut, aOut};
            for (int t = 0; t < 2; t++) {
                while (true) {
                    int size = exs[t].readSampleData(buf, 0);
                    if (size < 0) break;
                    info.offset = 0; info.size = size;
                    info.presentationTimeUs = exs[t].getSampleTime();
                    info.flags = (exs[t].getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        ? android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                    muxer.writeSampleData(outs[t], buf, info);
                    exs[t].advance();
                }
            }
            muxer.stop();
            return outFile.length() > 1024;
        } catch (Exception e) { return false; }
        finally {
            try { vEx.release(); } catch (Exception ignored) {}
            try { aEx.release(); } catch (Exception ignored) {}
            if (muxer != null) try { muxer.release(); } catch (Exception ignored) {}
        }
    }

    private boolean publishDownload(File src, String name, String mime) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, mime);
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/TubeMitra");
                cv.put(MediaStore.Downloads.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return false;
                OutputStream out = getContentResolver().openOutputStream(uri);
                InputStream in = new BufferedInputStream(new FileInputStream(src));
                byte[] buf = new byte[65536]; int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close(); out.close();
                cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0);
                getContentResolver().update(uri, cv, null, null);
                return true;
            }
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), "TubeMitra");
            if (!dir.exists()) dir.mkdirs();
            File dest = new File(dir, name);
            InputStream in = new BufferedInputStream(new FileInputStream(src));
            OutputStream out = new BufferedOutputStream(new FileOutputStream(dest));
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close(); out.close();
            return dest.length() > 1024;
        } catch (Exception e) { return false; }
    }

    private void runDownload(DlJob job) {
        String name = job.name;
        DlFormat d = job.format;
        int notifyId = job.notifyId;
        File cache = getCacheDir();
        File vTmp = new File(cache, "dl_v_" + notifyId + ".tmp");
        File aTmp = new File(cache, "dl_a_" + notifyId + ".tmp");
        File mTmp = new File(cache, "dl_m_" + notifyId + ".mp4");
        try {
            downloadNotify(notifyId, name, 0, false);
            reportDownloadProgress(job, "Downloading", 0, d.size);
            if (!downloadToFile(job, d.urls, vTmp, d.mergeAudio ? 0 : d.size,
                    "Downloading", 0)) {
                if (job.cancelled) throw new IOException("cancelled");
                throw new IOException("all sources failed");
            }
            String mime = d.ext.equals("m4a") ? "audio/mp4"
                : d.ext.equals("webm") ? (d.kind.equals("audio") ? "audio/webm" : "video/webm")
                : "video/mp4";
            boolean ok;
            if (d.mergeAudio && downloadToFile(job, d.audioUrls, aTmp, 0,
                    "Downloading audio", vTmp.length())) {
                if (job.cancelled) throw new IOException("cancelled");
                runOnUiThread(() -> {
                    if (job.card != null) {
                        job.statusText.setText("Merging audio + video...");
                        job.detailText.setText("Almost done");
                        job.bar.setIndeterminate(true);
                    }
                });
            }
            boolean merged = d.mergeAudio && aTmp.length() > 1024 && muxMp4(vTmp, aTmp, mTmp);
            if (job.cancelled) throw new IOException("cancelled");
            if (merged) {
                ok = publishDownload(mTmp, name, "video/mp4");
            } else {
                if (d.mergeAudio) runOnUiThread(() -> Toast.makeText(this,
                    "Audio merge failed, saved video only", Toast.LENGTH_LONG).show());
                ok = publishDownload(vTmp, name, mime);
            }
            if (!ok) throw new IOException("publish failed");
            downloadNotify(notifyId, name, 100, true);
            finishDownloadPopup(job, "Download complete",
                "100%  ·  Saved to Downloads/TubeMitra", 0xFF4ADE80, true);
            runOnUiThread(() -> Toast.makeText(this,
                "Download complete: Downloads/TubeMitra/" + name, Toast.LENGTH_LONG).show());
        } catch (Exception e) {
            try { ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(notifyId); }
            catch (Exception ignored) {}
            if (job.cancelled) {
                finishDownloadPopup(job, "Download cancelled",
                    "Partial file deleted", 0xFFFF8A7A, true);
            } else {
                finishDownloadPopup(job, "Download failed",
                    "Try another resolution", 0xFFFF8A7A, false);
                runOnUiThread(() -> Toast.makeText(this,
                    "Download failed. Try another resolution.", Toast.LENGTH_LONG).show());
            }
        } finally {
            vTmp.delete(); aTmp.delete(); mTmp.delete();
        }
    }


    // ---- Downloads library: everything saved to Downloads/TubeMitra ----
    private static class DlItem {
        Uri uri; String name, mime; long size, date;
        boolean isAudio() { return mime != null && mime.startsWith("audio"); }
    }

    private List<DlItem> queryDownloads() {
        List<DlItem> out = new ArrayList<>();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                String[] proj = {MediaStore.Downloads._ID,
                    MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.MIME_TYPE,
                    MediaStore.Downloads.SIZE, MediaStore.Downloads.DATE_MODIFIED};
                try (Cursor cur = getContentResolver().query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj,
                        MediaStore.Downloads.RELATIVE_PATH + " LIKE ?",
                        new String[]{Environment.DIRECTORY_DOWNLOADS + "/TubeMitra%"},
                        MediaStore.Downloads.DATE_MODIFIED + " DESC")) {
                    if (cur != null) while (cur.moveToNext()) {
                        DlItem it = new DlItem();
                        it.uri = ContentUris.withAppendedId(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, cur.getLong(0));
                        it.name = cur.getString(1);
                        it.mime = cur.getString(2);
                        it.size = cur.getLong(3);
                        it.date = cur.getLong(4);
                        if (it.name != null) out.add(it);
                    }
                }
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "TubeMitra");
                File[] files = dir.listFiles();
                if (files != null) {
                    Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                    for (File f : files) {
                        if (!f.isFile()) continue;
                        DlItem it = new DlItem();
                        it.uri = Uri.fromFile(f);
                        it.name = f.getName();
                        it.mime = it.name.endsWith(".m4a") ? "audio/mp4" : "video/mp4";
                        it.size = f.length();
                        it.date = f.lastModified() / 1000;
                        out.add(it);
                    }
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private void showDownloads() {
        if (root == null) return;
        final LinearLayout content = screenShell("Downloads",
            "Videos and audio from TubeMitra", "downloads", () -> showSettings());
        TextView loading = tv("Loading downloads...", 0xFF9A9A9A, 14, false);
        loading.setPadding(dp(4), dp(8), dp(4), dp(12));
        content.addView(loading);
        final int gen = ++downloadsGen;
        new Thread(() -> {
            List<DlItem> items = queryDownloads();
            runOnUiThread(() -> {
                // Stale result: user already navigated away or refreshed.
                if (gen != downloadsGen || !"downloads".equals(currentScreen)) return;
                downloadsItems = items;
                renderDownloads(content);
            });
        }).start();
    }

    private TextView filterChip(String label, boolean selected, View.OnClickListener click) {
        TextView chip = tv(label, selected ? 0xFFFFFFFF : 0xFFBDBDBD, 13.5f, true);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(16), dp(9), dp(16), dp(9));
        chip.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
            selected ? rounded(0xFFE62117, 999)
                     : roundedStroke(0xFF1B1B1B, 0xFF383838, 999),
            rounded(0xFFFFFFFF, 999)));
        chip.setClickable(true);
        chip.setContentDescription(label + (selected ? ", selected" : ""));
        chip.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(0, 0, dp(8), 0);
        chip.setLayoutParams(lp);
        return chip;
    }

    private void renderDownloads(final LinearLayout content) {
        content.removeAllViews();
        int videos = 0, audios = 0;
        for (DlItem it : downloadsItems) { if (it.isAudio()) audios++; else videos++; }
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.addView(filterChip("All  " + downloadsItems.size(), downloadsFilter == 0,
            v -> { downloadsFilter = 0; renderDownloads(content); }));
        chips.addView(filterChip("Videos  " + videos, downloadsFilter == 1,
            v -> { downloadsFilter = 1; renderDownloads(content); }));
        chips.addView(filterChip("Audio  " + audios, downloadsFilter == 2,
            v -> { downloadsFilter = 2; renderDownloads(content); }));
        LinearLayout.LayoutParams chipsLp = new LinearLayout.LayoutParams(-1, -2);
        chipsLp.setMargins(0, 0, 0, dp(14));
        content.addView(chips, chipsLp);
        List<DlItem> shown = new ArrayList<>();
        long total = 0;
        for (DlItem it : downloadsItems) {
            if (downloadsFilter == 1 && it.isAudio()) continue;
            if (downloadsFilter == 2 && !it.isAudio()) continue;
            shown.add(it);
            total += Math.max(0, it.size);
        }
        if (shown.isEmpty()) {
            String msg = downloadsItems.isEmpty()
                ? "No downloads yet.\n\nOpen a video and tap the download button - saved videos and audio will show here."
                : downloadsFilter == 1 ? "No downloaded videos yet."
                : "No downloaded audio yet.";
            TextView empty = tv(msg, 0xFF9A9A9A, 14.5f, false);
            empty.setLineSpacing(dp(3), 1.15f);
            empty.setPadding(dp(4), dp(8), dp(4), dp(14));
            content.addView(empty);
            return;
        }
        TextView head = tv(shown.size() + (shown.size() == 1 ? " item" : " items")
            + "  \u00b7  " + fmtBytes(total), 0xFF9A9A9A, 12.5f, true);
        head.setPadding(dp(4), 0, dp(4), dp(10));
        content.addView(head);
        for (DlItem it : shown) content.addView(downloadItemRow(it));
    }

    private View downloadAction(int kind, int color, String desc, View.OnClickListener click) {
        FrameLayout btn = new FrameLayout(this);
        btn.setContentDescription(desc);
        btn.setClickable(true);
        btn.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
            roundedStroke(0xFF242424, 0xFF383838, 999), rounded(0xFFFFFFFF, 999)));
        IconView icon = new IconView(kind, color);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(18), dp(18));
        lp.gravity = Gravity.CENTER;
        btn.addView(icon, lp);
        btn.setOnClickListener(click);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(38), dp(38));
        blp.setMargins(dp(6), 0, 0, 0);
        btn.setLayoutParams(blp);
        return btn;
    }

    private View downloadItemRow(final DlItem it) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(12), dp(12), dp(12));
        card.setBackground(roundedStroke(0xFF1B1B1B, 0xFF2C2C2C, 18));
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout thumbBox = new FrameLayout(this);
        thumbBox.setBackground(rounded(0xFF262626, 12));
        thumbBox.setClipToOutline(true);
        thumbBox.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(12));
            }
        });
        IconView ph = new IconView(it.isAudio() ? 5 : 1,
            it.isAudio() ? 0xFFB79CFF : 0xFFFF6B5E);
        FrameLayout.LayoutParams phLp = new FrameLayout.LayoutParams(dp(26), dp(26));
        phLp.gravity = Gravity.CENTER;
        thumbBox.addView(ph, phLp);
        final ImageView thumb = new ImageView(this);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbBox.addView(thumb, new FrameLayout.LayoutParams(-1, -1));
        top.addView(thumbBox, new LinearLayout.LayoutParams(dp(96), dp(54)));
        if (!it.isAudio() && Build.VERSION.SDK_INT >= 29) {
            new Thread(() -> {
                try {
                    Bitmap b = getContentResolver().loadThumbnail(it.uri, new Size(320, 180), null);
                    if (b != null) runOnUiThread(() -> thumb.setImageBitmap(b));
                } catch (Exception ignored) {}
            }).start();
        }
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        String title = it.name.replaceFirst("\\.[^.]+$", "");
        TextView name = tv(title, 0xFFF5F5F5, 14.5f, true);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(name);
        String date = it.date > 0 ? new java.text.SimpleDateFormat("d MMM yyyy",
            Locale.ENGLISH).format(new Date(it.date * 1000)) : "";
        TextView meta = tv((it.isAudio() ? "Audio" : "Video") + "  ·  "
            + fmtBytes(it.size) + (date.isEmpty() ? "" : "  ·  " + date),
            0xFF9A9A9A, 12, false);
        meta.setPadding(0, dp(3), 0, 0);
        texts.addView(meta);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, -2, 1f);
        tLp.setMargins(dp(12), 0, 0, 0);
        top.addView(texts, tLp);
        card.addView(top);
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        TextView playLabel = tv("Play", 0xFF4ADE80, 13.5f, true);
        actions.addView(playLabel, new LinearLayout.LayoutParams(0, -2, 1f));
        actions.addView(downloadAction(1, 0xFF4ADE80, "Play " + title, v -> openDownload(it)));
        actions.addView(downloadAction(11, 0xFFF2F2F2, "Share " + title, v -> shareDownload(it)));
        actions.addView(downloadAction(6, 0xFFFF8A7A, "Delete " + title, v -> confirmDeleteDownload(it)));
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(-1, -2);
        aLp.setMargins(0, dp(10), 0, 0);
        card.addView(actions, aLp);
        card.setClickable(true);
        card.setContentDescription(title);
        card.setOnClickListener(v -> openDownload(it));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.setMargins(0, 0, 0, dp(8));
        card.setLayoutParams(cardLp);
        return card;
    }

    private void openDownload(DlItem it) {
        try {
            Intent in = new Intent(Intent.ACTION_VIEW);
            in.setDataAndType(it.uri, it.mime == null ? "*/*" : it.mime);
            in.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(in);
        } catch (Exception e) {
            Toast.makeText(this, "No app found to play this file", Toast.LENGTH_LONG).show();
        }
    }

    private void shareDownload(DlItem it) {
        try {
            Intent in = new Intent(Intent.ACTION_SEND);
            in.setType(it.mime == null ? "*/*" : it.mime);
            in.putExtra(Intent.EXTRA_STREAM, it.uri);
            in.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(in, "Share download"));
        } catch (Exception e) {
            Toast.makeText(this, "Could not share this file", Toast.LENGTH_LONG).show();
        }
    }

    private void confirmDeleteDownload(final DlItem it) {
        new AlertDialog.Builder(this)
            .setTitle("Delete download?")
            .setMessage(it.name)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete", (d, w) -> {
                boolean ok = false;
                try {
                    if ("file".equals(it.uri.getScheme()))
                        ok = new File(it.uri.getPath()).delete();
                    else
                        ok = getContentResolver().delete(it.uri, null, null) > 0;
                } catch (Exception ignored) {}
                Toast.makeText(this, ok ? "Deleted" : "Could not delete",
                    Toast.LENGTH_SHORT).show();
                if (ok) showDownloads();
            })
            .show();
    }

    private void showSettings() {
        if (root == null) return;
        LinearLayout sheet = screenShell("Menu", "Ad-block ON  \u00b7  v5.3", "settings", () -> closeScreen());
        sheet.addView(settingsRow(3, 0xFF2A2410, 0xFFFFD02E,
            "Today's summary", "Ads blocked, watch time, last 7 days", chevron(),
            v -> { showStats(); }));
        sheet.addView(settingsRow(9, 0xFF14231A, 0xFF4ADE80,
            "Download video", "All resolutions, audio, multiple sources", chevron(),
            v -> { closeScreen(); startDownloadPicker(); }));
        sheet.addView(settingsRow(10, 0xFF2A1A10, 0xFFFFB86B,
            "Downloads", "Downloaded videos and audio", chevron(),
            v -> { showDownloads(); }));
        sheet.addView(settingsRow(4, 0xFF262626, 0xFFF2F2F2,
            "Reload page", "Refresh YouTube", chevron(),
            v -> { closeScreen(); if (web != null) web.reload(); }));
        sheet.addView(settingsRow(8, loopEnabled ? 0xFF2E1717 : 0xFF262626, loopEnabled ? 0xFFFF6B5E : 0xFFF2F2F2,
            "Loop video", loopEnabled ? "ON \u00b7 current video repeats" : "OFF \u00b7 tap to repeat current video",
            tv(loopEnabled ? "ON" : "OFF", loopEnabled ? 0xFFFF6B5E : 0xFF8A8A8A, 13, true),
            v -> {
                loopEnabled = !loopEnabled;
                getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("loop", loopEnabled).apply();
                applyLoop();
                Toast.makeText(this, loopEnabled ? "Loop ON" : "Loop OFF", Toast.LENGTH_SHORT).show();
                showSettings();
            }));
        sheet.addView(settingsRow(5, 0xFF1E1730, 0xFFB79CFF,
            "Background play", "How it works, battery tip", chevron(),
            v -> showInfo("Background play",
                "Play a video, then minimise the app, switch apps, or lock the screen. Audio keeps playing in the background and the notification gives you Play and Pause controls.\n\nIf your phone stops playback after a while, exempt TubeMitra from battery optimisation in system settings.")));
        sheet.addView(settingsRow(0, 0xFF14231A, 0xFF4ADE80,
            "Ad-block status", "Three layers active", chevron(),
            v -> showInfo("Ad-block status",
                "Ad blocking is ON.\n\nThree layers are active: network requests to ad hosts are blocked, sponsored slots are removed from the page, and player ads are skipped or muted.\n\nFilter rules version " + (filters == null ? 0 : filters.version) + " (updated remotely).")));
        sheet.addView(settingsRow(6, 0xFF2E1717, 0xFFFF8A7A,
            "Clear cookies and cache", "Signs you out of YouTube", chevron(),
            v -> {
                closeScreen();
                CookieManager.getInstance().removeAllCookies(null);
                if (web != null) { web.clearCache(true); web.loadUrl("https://m.youtube.com/"); }
                Toast.makeText(this, "Cookies and cache cleared", Toast.LENGTH_SHORT).show();
            }));
        sheet.addView(settingsRow(7, 0xFF262626, 0xFFF2F2F2,
            "About TubeMitra", "Version 5.2 \u00b7 open source", chevron(),
            v -> showInfo("About",
                "TubeMitra v5.3\n\nAn unofficial, open-source Android app for YouTube only: ad blocking and background play.\n\nNot affiliated with YouTube, Google, or Brave Software.")));
    }


    // ---- Today's summary: premium card sheet over the player ----
    private TextView tv(String text, int color, float size, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text); t.setTextColor(color); t.setTextSize(size);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout statCard(String label, String value, String sub, int accent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(roundedStroke(0xFF1B1B1B, 0xFF2C2C2C, 20));
        TextView lab = tv(label, 0xFF9A9A9A, 11, true);
        lab.setLetterSpacing(0.12f);
        card.addView(lab);
        TextView val = tv(value, accent, 30, true);
        val.setPadding(0, dp(4), 0, 0);
        card.addView(val);
        TextView s = tv(sub, 0xFFBDBDBD, 12.5f, false);
        s.setPadding(0, dp(2), 0, 0);
        card.addView(s);
        return card;
    }

    private void closeStats() {
        if (statsOverlay != null && root != null) root.removeView(statsOverlay);
        statsOverlay = null;
    }

    private void showStats() {
        if (stats == null || root == null) return;
        stats.flush(true);
        closeStats();
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0xCC000000);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> closeStats());

        ScrollView scroll = new ScrollView(this);
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(20), dp(20), dp(20), dp(34));
        sheet.setBackground(sheetBackground());
        sheet.setClickable(true); // taps on the sheet do not close it

        // Header: title + date + close
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout headText = new LinearLayout(this);
        headText.setOrientation(LinearLayout.VERTICAL);
        headText.addView(tv("Today's summary", 0xFFFFFFFF, 22, true));
        String date = new java.text.SimpleDateFormat("EEEE, d MMMM", java.util.Locale.ENGLISH)
            .format(java.util.Calendar.getInstance().getTime());
        TextView dateTv = tv(date + "  ·  resets at midnight", 0xFF9A9A9A, 12.5f, false);
        dateTv.setPadding(0, dp(2), 0, 0);
        headText.addView(dateTv);
        head.addView(headText, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView close = tv("\u2715", 0xFFF2F2F2, 16, true);
        close.setGravity(Gravity.CENTER);
        close.setBackground(roundedStroke(0xFF242424, 0xFF383838, 999));
        close.setClickable(true);
        close.setContentDescription("Close summary");
        close.setOnClickListener(v -> closeStats());
        head.addView(close, new LinearLayout.LayoutParams(dp(38), dp(38)));
        sheet.addView(head);

        // Two big cards: ads blocked today / watch time today
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, -2);
        rowLp.setMargins(0, dp(18), 0, 0);
        LinearLayout adsCard = statCard("ADS BLOCKED",
            StatsStore.fmtCount(stats.adsToday()),
            "today \u00b7 " + StatsStore.fmtCount(stats.adsTotal()) + " all time", 0xFF4ADE80);
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(0, -2, 1f);
        aLp.setMargins(0, 0, dp(6), 0);
        row.addView(adsCard, aLp);
        LinearLayout watchCard = statCard("WATCHED",
            StatsStore.fmtDuration(stats.watchTodayMs()),
            "today \u00b7 " + StatsStore.fmtDuration(stats.watchTotalMs()) + " all time", 0xFFFFD02E);
        LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(0, -2, 1f);
        wLp.setMargins(dp(6), 0, 0, 0);
        row.addView(watchCard, wLp);
        sheet.addView(row, rowLp);

        // Videos today strip
        LinearLayout strip = new LinearLayout(this);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setPadding(dp(16), dp(13), dp(16), dp(13));
        strip.setBackground(roundedStroke(0xFF1B1B1B, 0xFF2C2C2C, 20));
        strip.addView(new IconView(1, 0xFFFF6B5E), new LinearLayout.LayoutParams(dp(22), dp(22)));
        TextView stripText = tv(stats.videosToday() + (stats.videosToday() == 1 ? " video" : " videos") + " played today",
            0xFFF2F2F2, 15, true);
        stripText.setPadding(dp(10), 0, 0, 0);
        strip.addView(stripText, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView shieldText = tv("Ad-block ON", 0xFF4ADE80, 12.5f, true);
        strip.addView(shieldText);
        LinearLayout.LayoutParams stripLp = new LinearLayout.LayoutParams(-1, -2);
        stripLp.setMargins(0, dp(12), 0, 0);
        sheet.addView(strip, stripLp);

        // Last 7 days watch bars
        TextView chartLab = tv("WATCH TIME · LAST 7 DAYS", 0xFF9A9A9A, 11, true);
        chartLab.setLetterSpacing(0.12f);
        LinearLayout.LayoutParams clLp = new LinearLayout.LayoutParams(-2, -2);
        clLp.setMargins(dp(2), dp(20), 0, dp(10));
        sheet.addView(chartLab, clLp);
        long[] mins = stats.last7WatchMinutes();
        long max = 1;
        for (long m : mins) if (m > max) max = m;
        LinearLayout bars = new LinearLayout(this);
        bars.setOrientation(LinearLayout.HORIZONTAL);
        bars.setGravity(Gravity.BOTTOM);
        String[] dayNames = {"S", "M", "T", "W", "T", "F", "S"};
        java.util.Calendar cal = java.util.Calendar.getInstance();
        for (int i = 0; i < 7; i++) {
            java.util.Calendar c = (java.util.Calendar) cal.clone();
            c.add(java.util.Calendar.DAY_OF_YEAR, i - 6);
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            TextView mv = tv(mins[i] >= 60 ? (mins[i] / 60) + "h" : mins[i] + "m",
                i == 6 ? 0xFFFFD02E : 0xFF8A8A8A, 10.5f, true);
            mv.setGravity(Gravity.CENTER);
            col.addView(mv);
            View bar = new View(this);
            int barH = dp(8) + (int) (dp(56) * mins[i] / (double) max);
            bar.setBackground(rounded(i == 6 ? 0xFFE62117 : 0xFF3A3A3A, 6));
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(dp(26), barH);
            barLp.setMargins(0, dp(5), 0, dp(6));
            col.addView(bar, barLp);
            TextView dl = tv(dayNames[c.get(java.util.Calendar.DAY_OF_WEEK) - 1],
                i == 6 ? 0xFFFFFFFF : 0xFF8A8A8A, 11, true);
            dl.setGravity(Gravity.CENTER);
            col.addView(dl);
            bars.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));
        }
        sheet.addView(bars);

        TextView note = tv("Counted on this phone only. Ads blocked counts ad requests stopped, sponsored slots removed and player ads skipped.",
            0xFF777777, 11.5f, false);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(-1, -2);
        noteLp.setMargins(dp(2), dp(16), dp(2), 0);
        sheet.addView(note, noteLp);

        scroll.addView(sheet, new FrameLayout.LayoutParams(-1, -2));
        FrameLayout.LayoutParams scrollLp = new FrameLayout.LayoutParams(-1, -2);
        scrollLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        scrollLp.setMargins(0, dp(40), 0, 0);
        overlay.addView(scroll, scrollLp);
        statsOverlay = overlay;
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        presentSheet(overlay, scroll);
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }
    private void showSystemUi() { getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE); }

    private void startPlaybackService() {
        try {
            Intent i = new Intent(this, PlaybackService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        } catch (Exception ignored) {
            // Background play is a feature, never a reason to crash on launch.
        }
    }

    @Override protected void onNewIntent(Intent in) {
        super.onNewIntent(in); setIntent(in);
        if (in != null && in.getBooleanExtra("open_stats", false)) { showStats(); return; }
        String shared = extractYouTubeUrl(in);
        if (web != null && shared != null) {
            closeStats(); closeSettings(); closeScreen();
            web.loadUrl(shared); autoplaySoon();
        }
    }

    @Override public void onUserLeaveHint() {
        super.onUserLeaveHint();
        backgrounded = true;
        // Minimise/Home: no popup. Arm background audio before leaving.
        enableKeepPlaying();
    }

    @Override protected void onPause() {
        backgrounded = true;
        if (stats != null) stats.flush(true);
        // Pause howar agei keep-alive bosao, nahole YouTube agei pause kore dey
        enableKeepPlaying();
        super.onPause();
        keepWebVisible();
    }
    @Override protected void onStop() {
        backgrounded = true;
        enableKeepPlaying();
        super.onStop();
        keepWebVisible();
    }
    @Override protected void onResume() {
        super.onResume();
        backgrounded = false;
        if (web != null) { web.onResume(); web.resumeTimers();
            if (filters != null) web.evaluateJavascript(filters.injectJs(), null); }
    }
    @Override protected void onSaveInstanceState(Bundle out) { super.onSaveInstanceState(out); if (web != null) try { web.saveState(out); } catch (Exception ignored) {} }
    @Override public void onBackPressed() {
        if (statsOverlay != null) { closeStats(); return; }
        if (settingsOverlay != null) { closeSettings(); return; }
        if (screenOverlay != null) {
            if ("downloads".equals(currentScreen) || "info".equals(currentScreen)) showSettings();
            else closeScreen();
            return;
        }
        if (customView != null && web != null) { web.getWebChromeClient().onHideCustomView(); return; }
        if (web != null && web.canGoBack()) web.goBack(); else moveTaskToBack(true);
    }
    @Override protected void onDestroy() {
        // App closed for real: stop music, service, wakelock, notification.
        shouldPlay = false; userPaused = true; resumeAfterFocusLoss = false;
        try { js("window.__ytbUserPause=true;window.__ytbKeep=false;var v=document.querySelector('video');if(v){v.pause();v.removeAttribute('src');v.load();}"); } catch (Exception ignored) {}
        try { stopService(new Intent(this, PlaybackService.class)); } catch (Exception ignored) {}
        try {
            if (audioManager != null) {
                if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) audioManager.abandonAudioFocusRequest(focusRequest);
                else audioManager.abandonAudioFocus(focusListener);
            }
        } catch (Exception ignored) {}
        watchdog.removeCallbacks(watchdogTick);
        if (instance == this) instance = null;
        if (stats != null) stats.flush(true);
        try { unregisterReceiver(mediaReceiver); } catch (Exception ignored) {}
        CookieManager.getInstance().flush();
        if (web != null) { try { web.stopLoading(); web.destroy(); } catch (Exception ignored) {} web = null; }
        super.onDestroy();
    }
}
