
package com.alieno.youtubebrave;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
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
    private TextView pullIndicator;
    private boolean loopEnabled = false;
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
                if (filters != null) js(filters.reassertJs());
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
            runOnUiThread(() -> fetchDownloadFormats(videoId, title, apiKey));
        }
        private long lastStateSent = 0; private boolean lastPlaying = false;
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
            if (svc != null) svc.updateState(playing, posMs, durMs);
            else startPlaybackService();
        }
        @JavascriptInterface public void setMedia(final String title, final String videoId) {
            if (title == null || videoId == null || videoId.isEmpty()) return;
            if (videoId.equals(lastVideoId) && title.equals(lastTitle)) return;
            boolean newVideo = !videoId.equals(lastVideoId);
            lastVideoId = videoId; lastTitle = title;
            if (newVideo && stats != null) { stats.addVideo(); stats.noteSongPlay(title); }
            PlaybackService svc = PlaybackService.instance;
            if (svc != null) svc.updateMedia(title, videoId);
            else startPlaybackService();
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
                if (filters != null) v.evaluateJavascript(filters.reassertJs(), null);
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
            } else if (kind == 3) { // bar chart (summary)
                c.drawLine(4*u, 20*u, 20*u, 20*u, paint);
                paint.setStyle(Paint.Style.FILL);
                c.drawRoundRect(new RectF(6*u, 13*u, 9.5f*u, 19*u), 1.2f*u, 1.2f*u, paint);
                c.drawRoundRect(new RectF(10.8f*u, 8*u, 14.3f*u, 19*u), 1.2f*u, 1.2f*u, paint);
                c.drawRoundRect(new RectF(15.6f*u, 11*u, 19.1f*u, 19*u), 1.2f*u, 1.2f*u, paint);
                paint.setStyle(Paint.Style.STROKE);
            } else if (kind == 4) { // reload
                c.drawArc(new RectF(5*u, 5*u, 19*u, 19*u), -35, 290, false, paint);
                Path ah = new Path(); ah.moveTo(19.4f*u, 4.2f*u); ah.lineTo(19.2f*u, 9.4f*u); ah.lineTo(14.2f*u, 8.2f*u);
                c.drawPath(ah, paint);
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
            } else if (kind == 8) { // loop arrows
                c.drawArc(new RectF(5*u, 5*u, 19*u, 19*u), -60, 240, false, paint);
                Path a1 = new Path(); a1.moveTo(18.6f*u, 3.4f*u); a1.lineTo(18.8f*u, 8.6f*u); a1.lineTo(13.8f*u, 7.2f*u);
                c.drawPath(a1, paint);
                c.drawArc(new RectF(5*u, 5*u, 19*u, 19*u), 120, 240, false, paint);
                Path a2 = new Path(); a2.moveTo(5.4f*u, 20.6f*u); a2.lineTo(5.2f*u, 15.4f*u); a2.lineTo(10.2f*u, 16.8f*u);
                c.drawPath(a2, paint);
            } else if (kind == 9) { // download arrow
                c.drawLine(12*u, 4*u, 12*u, 15*u, paint);
                Path ah = new Path(); ah.moveTo(6.5f*u, 10.5f*u); ah.lineTo(12*u, 16.5f*u); ah.lineTo(17.5f*u, 10.5f*u);
                c.drawPath(ah, paint);
                c.drawLine(5*u, 20*u, 19*u, 20*u, paint);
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
        logo.setScaleType(ImageView.ScaleType.CENTER_CROP);
        logo.setContentDescription("TubeMitra");
        logo.setClipToOutline(true);
        logo.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(9));
            }
        });
        bar.addView(logo, new LinearLayout.LayoutParams(dp(34), dp(34)));
        TextView ver = new TextView(this);
        ver.setText("v3.8");
        ver.setTextColor(0xFFF2F2F2);
        ver.setTextSize(14);
        ver.setTypeface(Typeface.DEFAULT_BOLD);
        ver.setLetterSpacing(0.03f);
        LinearLayout.LayoutParams verLp = new LinearLayout.LayoutParams(-2, -2);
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

        View menu = iconButton(2, "Settings");
        menu.setOnClickListener(v -> showSettings());
        bar.addView(menu, new LinearLayout.LayoutParams(dp(40), dp(40)));
        return bar;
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
            if (filters != null) js(filters.reassertJs());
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
        // and stealing it on minimise is what paused the video (v3.2). Call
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
        LinearLayout sheet = sheetShell(title, "TubeMitra v3.8");
        TextView body = tv(message, 0xFFD8D8D8, 14.5f, false);
        body.setLineSpacing(dp(3), 1.15f);
        body.setPadding(dp(4), dp(2), dp(4), dp(6));
        sheet.addView(body);
        TextView ok = tv("Got it", 0xFFFFFFFF, 15, true);
        ok.setGravity(Gravity.CENTER);
        ok.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
            rounded(0xFFE62117, 16), rounded(0xFFFFFFFF, 16)));
        ok.setClickable(true);
        ok.setOnClickListener(v -> closeSettings());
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
        String label, url, ext; long size; boolean hasAudio;
    }
    private void startDownloadPicker() {
        if (web == null) return;
        Toast.makeText(this, "Fetching resolutions...", Toast.LENGTH_SHORT).show();
        js("(function(){try{var m=location.href.match(/[?&]v=([A-Za-z0-9_-]{6,})/)||location.pathname.match(/\\/(?:shorts|live)\\/([A-Za-z0-9_-]{6,})/);" +
           "var k='';try{k=(window.ytcfg&&ytcfg.get&&ytcfg.get('INNERTUBE_API_KEY'))||'';}catch(e){}" +
           "var t=(document.title||'').replace(/\\s*-\\s*YouTube\\s*$/,'').trim();" +
           "AndroidBridge.onDownloadInfo(m?m[1]:'',t,k);}catch(e){AndroidBridge.onDownloadInfo('','','');}})();");
    }
    private void fetchDownloadFormats(final String videoId, final String title, final String apiKey) {
        if (videoId == null || videoId.isEmpty()) {
            Toast.makeText(this, "Open a video first, then Download", Toast.LENGTH_LONG).show(); return;
        }
        new Thread(() -> {
            try {
                String key = (apiKey == null || apiKey.isEmpty())
                    ? "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w" : apiKey;
                JSONObject client = new JSONObject()
                    .put("clientName", "ANDROID").put("clientVersion", "20.10.38")
                    .put("androidSdkVersion", 30).put("osName", "Android").put("osVersion", "11")
                    .put("hl", "en").put("gl", "IN");
                JSONObject body = new JSONObject()
                    .put("context", new JSONObject().put("client", client))
                    .put("videoId", videoId);
                HttpURLConnection c = (HttpURLConnection) new URL(
                    "https://www.youtube.com/youtubei/v1/player?key=" + key + "&prettyPrint=false").openConnection();
                c.setRequestMethod("POST"); c.setConnectTimeout(12000); c.setReadTimeout(12000);
                c.setRequestProperty("Content-Type", "application/json");
                c.setRequestProperty("User-Agent", "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip");
                c.setDoOutput(true);
                OutputStream os = c.getOutputStream(); os.write(body.toString().getBytes(StandardCharsets.UTF_8)); os.close();
                BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder(); String line;
                while ((line = r.readLine()) != null) sb.append(line);
                JSONObject sd = new JSONObject(sb.toString()).optJSONObject("streamingData");
                final List<DlFormat> out = new ArrayList<>();
                if (sd != null) {
                    Map<Integer, DlFormat> byHeight = new TreeMap<>(Collections.reverseOrder());
                    JSONArray muxed = sd.optJSONArray("formats");
                    if (muxed != null) for (int i = 0; i < muxed.length(); i++) {
                        JSONObject f = muxed.getJSONObject(i);
                        if (!f.has("url")) continue;
                        DlFormat d = new DlFormat(); d.hasAudio = true; d.ext = "mp4";
                        d.url = f.getString("url"); d.size = f.optLong("contentLength", 0);
                        int h = f.optInt("height", 0);
                        d.label = (h > 0 ? h + "p" : f.optString("qualityLabel", "Video")) + " · MP4 · with audio";
                        byHeight.put(h, d);
                    }
                    JSONArray ad = sd.optJSONArray("adaptiveFormats");
                    DlFormat bestAudio = null; long bestAudioBr = 0;
                    if (ad != null) for (int i = 0; i < ad.length(); i++) {
                        JSONObject f = ad.getJSONObject(i);
                        if (!f.has("url")) continue;
                        String mime = f.optString("mimeType", "");
                        if (mime.startsWith("audio/mp4")) {
                            long br = f.optLong("bitrate", 0);
                            if (br > bestAudioBr) { bestAudioBr = br; bestAudio = new DlFormat();
                                bestAudio.hasAudio = true; bestAudio.ext = "m4a"; bestAudio.url = f.getString("url");
                                bestAudio.size = f.optLong("contentLength", 0);
                                bestAudio.label = "Audio only · M4A · " + Math.round(br / 1000.0) + " kbps"; }
                            continue;
                        }
                        if (!mime.startsWith("video/mp4") || !mime.contains("avc1")) continue;
                        int h = f.optInt("height", 0);
                        if (h <= 0 || byHeight.containsKey(h)) continue;
                        DlFormat d = new DlFormat(); d.hasAudio = false; d.ext = "mp4";
                        d.url = f.getString("url"); d.size = f.optLong("contentLength", 0);
                        d.label = h + "p · MP4 · video only (no audio)";
                        byHeight.put(h, d);
                    }
                    out.addAll(byHeight.values());
                    if (bestAudio != null) out.add(bestAudio);
                }
                runOnUiThread(() -> showDownloadSheet(title, out));
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                    "Could not fetch resolutions. Try again on the video page.", Toast.LENGTH_LONG).show());
            }
        }).start();
    }
    private void showDownloadSheet(String title, List<DlFormat> formats) {
        if (root == null) return;
        if (formats.isEmpty()) {
            Toast.makeText(this, "No downloadable formats for this video", Toast.LENGTH_LONG).show(); return;
        }
        LinearLayout sheet = sheetShell("Download video",
            (title == null || title.isEmpty() ? "Choose resolution" : title));
        for (final DlFormat d : formats) {
            String size = d.size > 0 ? String.format(Locale.ENGLISH, "%.1f MB", d.size / 1048576.0) : "size unknown";
            sheet.addView(settingsRow(9, 0xFF14231A, 0xFF4ADE80, d.label, size + " · saves to Downloads/TubeMitra",
                chevron(), v -> { closeSettings(); enqueueDownload(title, d); }));
        }
    }
    private void enqueueDownload(String title, DlFormat d) {
        try {
            if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 2);
            String name = (title == null || title.isEmpty() ? "TubeMitra-video" : title)
                .replaceAll("[\\\\/:*?\"<>|]", "_");
            if (name.length() > 80) name = name.substring(0, 80);
            name = name + " [" + d.label.split(" ")[0] + "]." + d.ext;
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(d.url));
            req.setTitle(name); req.setDescription("TubeMitra download");
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "TubeMitra/" + name);
            req.addRequestHeader("User-Agent", "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip");
            DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
            dm.enqueue(req);
            Toast.makeText(this, "Download started: " + name, Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "Download failed to start", Toast.LENGTH_LONG).show();
        }
    }

    private void showSettings() {
        if (root == null) return;
        LinearLayout sheet = sheetShell("Settings", "Ad-block ON  ·  v3.8");
        sheet.addView(settingsRow(3, 0xFF2A2410, 0xFFFFD02E,
            "Today's summary", "Ads blocked, watch time, last 7 days", chevron(),
            v -> { closeSettings(); showStats(); }));
        sheet.addView(settingsRow(9, 0xFF14231A, 0xFF4ADE80,
            "Download video", "Choose resolution for current video", chevron(),
            v -> { closeSettings(); startDownloadPicker(); }));
        sheet.addView(settingsRow(4, 0xFF262626, 0xFFF2F2F2,
            "Reload page", "Refresh YouTube", chevron(),
            v -> { closeSettings(); if (web != null) web.reload(); }));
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
                closeSettings();
                CookieManager.getInstance().removeAllCookies(null);
                if (web != null) { web.clearCache(true); web.loadUrl("https://m.youtube.com/"); }
                Toast.makeText(this, "Cookies and cache cleared", Toast.LENGTH_SHORT).show();
            }));
        sheet.addView(settingsRow(7, 0xFF262626, 0xFFF2F2F2,
            "About TubeMitra", "Version 3.8 · open source", chevron(),
            v -> showInfo("About",
                "TubeMitra v3.8\n\nAn unofficial, open-source Android app for YouTube only: ad blocking and background play.\n\nNot affiliated with YouTube, Google, or Brave Software.")));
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
        if (web != null && shared != null) { web.loadUrl(shared); autoplaySoon(); }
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
        if (settingsOverlay != null) { closeSettings(); return; }
        if (statsOverlay != null) { closeStats(); return; }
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
