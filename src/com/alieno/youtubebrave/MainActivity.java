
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
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private WebView web;
    private FrameLayout root;
    private ProgressBar progress;
    private TextView statusChip;
    private View topBar;
    private View statsOverlay;
    private View settingsOverlay;
    private View pipButton;
    private IconView pipIcon;
    private boolean autoPip = false;
    private boolean inPip = false;
    private LinearLayout column;
    private View floatOverlay;
    private WindowManager.LayoutParams floatParams;
    private volatile boolean overlayActive = false;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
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
            // PiP window is VISIBLE: keep-alive churn there only stutters video.
            // Only fight Chromium's hidden-window pause when truly backgrounded.
            if (shouldPlay && !userPaused && backgrounded && !inPip && !overlayActive && web != null) {
                keepWebVisible();
                if (!videoPlaying) js("window.__ytbUserPause=false;window.__ytbKeep=true;" +
                   "var v=document.querySelector('video');" +
                   "if(v&&v.paused&&!v.ended&&v.readyState>1){var r=v.play();if(r&&r.catch)r.catch(function(){});}");
            }
            watchdog.postDelayed(this, 2000);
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
            if (p) { shouldPlay = true; userPaused = false; runOnUiThread(() -> updatePipParams()); }
            else if (!backgrounded && !inPip) shouldPlay = false;
        }
        @JavascriptInterface public void addAdsBlocked(int n) { if (stats != null) stats.addAdsBlocked(n); }
        private long lastStateSent = 0; private boolean lastPlaying = false;
        @JavascriptInterface public void setPlayback(boolean playing, long posMs, long durMs) {
            setPlayback(playing, posMs, durMs, false);
        }
        @JavascriptInterface public void setPlayback(boolean playing, long posMs, long durMs, boolean ended) {
            // Unwanted pause while minimised: YouTube/Chromium paused us, the
            // user did not. Keep shouldPlay, ask JS to resume, and do not tell
            // the notification we paused (that desynced play/pause controls).
            if (!playing && !ended && shouldPlay && !userPaused && (backgrounded || inPip || overlayActive)) {
                js("window.__ytbUserPause=false;window.__ytbKeep=true;" +
                   "var v=document.querySelector('video');" +
                   "if(v&&v.paused&&!v.ended){var r=v.play();if(r&&r.catch)r.catch(function(){});}");
                playing = true;
            }
            videoPlaying = playing;
            if (playing) { shouldPlay = true; userPaused = false; }
            else if (ended || (!backgrounded && !inPip)) shouldPlay = false;
            // Watch/listen time: JS ticks every 400ms while a video element exists.
            long tickNow = System.currentTimeMillis();
            if (playing && !inPip && stats != null && lastWatchTick > 0) {
                long delta = tickNow - lastWatchTick;
                if (delta > 0 && delta <= 2000) stats.addWatchMs(delta);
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
            if (newVideo && stats != null) stats.addVideo();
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
        try { autoPip = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("auto_pip", false); }
        catch (Exception e) { autoPip = false; }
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
        root.addView(column, new FrameLayout.LayoutParams(-1, -1));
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
        if (in != null && Intent.ACTION_VIEW.equals(in.getAction()) && in.getData() != null) {
            String u = in.getData().toString();
            if (u.contains("youtu.be/")) start = "https://m.youtube.com/watch?v=" + in.getData().getLastPathSegment();
            else start = u.replace("www.youtube.com", "m.youtube.com");
        }
        if (b != null) web.restoreState(b); else web.loadUrl(start);
        startPlaybackService();
        watchdog.postDelayed(watchdogTick, 2000); updatePipParams();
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

    // Hand-drawn premium line icons (no glyph fonts): 0=shield, 1=pip, 2=sliders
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
            } else if (kind == 1) { // picture-in-picture
                c.drawRoundRect(new RectF(3*u, 5*u, 21*u, 19*u), 2.5f*u, 2.5f*u, paint);
                paint.setStyle(Paint.Style.FILL);
                c.drawRoundRect(new RectF(12.5f*u, 12*u, 19*u, 17*u), 1.5f*u, 1.5f*u, paint);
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
        // ad-block chip + PiP + menu as one aligned group right.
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
        logo.setContentDescription("YouTube Brave");
        logo.setClipToOutline(true);
        logo.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(9));
            }
        });
        bar.addView(logo, new LinearLayout.LayoutParams(dp(34), dp(34)));
        TextView ver = new TextView(this);
        ver.setText("v2.6");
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

        pipButton = iconButton(1, "Auto picture-in-picture");
        pipIcon = (IconView) ((FrameLayout) pipButton).getChildAt(0);
        pipButton.setOnClickListener(v -> toggleAutoPip());
        stylePipButton();
        LinearLayout.LayoutParams pipLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        pipLp.setMargins(0, 0, dp(8), 0);
        bar.addView(pipButton, pipLp);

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

    // Auto-PiP toggle: ON = button turns red and minimising a playing video
    // pops it into PiP automatically. OFF = background audio (the old default).
    private void stylePipButton() {
        if (pipButton == null) return;
        GradientDrawable base = autoPip
            ? roundedStroke(0xFFE62117, 0xFFFF5A4E, 13)
            : roundedStroke(0xFF1C1C1C, 0xFF2E2E2E, 13);
        pipButton.setBackground(new RippleDrawable(
            ColorStateList.valueOf(0x33FFFFFF), base, rounded(0xFFFFFFFF, 13)));
        if (pipIcon != null) pipIcon.setColor(0xFFFFFFFF);
        pipButton.setContentDescription(autoPip
            ? "Auto picture-in-picture on" : "Auto picture-in-picture off");
    }

    private void toggleAutoPip() {
        autoPip = !autoPip;
        try {
            getSharedPreferences("settings", MODE_PRIVATE).edit()
                .putBoolean("auto_pip", autoPip).apply();
        } catch (Exception ignored) {}
        stylePipButton();
        updatePipParams();
        if (autoPip && !canOverlay()) openOverlaySettings();
        Toast.makeText(this, autoPip
            ? "Floating player ON — minimise korlei smooth video popup hobe"
            : "Auto PiP OFF — minimise korle background audio cholbe",
            Toast.LENGTH_SHORT).show();
    }

    boolean isAutoPip() { return autoPip; }

    private void openPipSettings() {
        try {
            Intent i = new Intent("android.settings.PICTURE_IN_PICTURE_SETTINGS",
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
            Toast.makeText(this, "Allow picture-in-picture for YouTube Brave", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "Settings > Apps > YouTube Brave > Picture-in-picture: Allow",
                    Toast.LENGTH_LONG).show();
        }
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
            if (filters != null) js(filters.injectJs());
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
                    requestAudioFocus(); startPlaybackService();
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

    // Chromium pauses media when the WebView window goes hidden. Telling the
    // WebView it is still visible (plus onResume/resumeTimers) is what keeps
    // background audio alive on real phones; JS visibility spoofing alone
    // was not enough (v2.1 real-phone fail).
    private void keepWebVisible() {
        if (web == null) return;
        try { web.dispatchWindowVisibilityChanged(View.VISIBLE); } catch (Exception ignored) {}
        try { web.onResume(); web.resumeTimers(); } catch (Exception ignored) {}
    }

    private boolean pipAllowed() {
        try {
            AppOpsManager ops = (AppOpsManager) getSystemService(APP_OPS_SERVICE);
            int mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_PICTURE_IN_PICTURE,
                    android.os.Process.myUid(), getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) { return true; }
    }

    // Android 12+ auto-enter PiP only works if params (with auto-enter ON)
    // are set BEFORE the user leaves. v2.1 set them inside enterPip(), i.e.
    // too late, and used the whole tall WebView as source rect, which made
    // enterPictureInPictureMode fail silently on the real phone.
    private void updatePipParams() {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            PictureInPictureParams.Builder b = new PictureInPictureParams.Builder()
                .setAspectRatio(new Rational(16, 9));
            if (Build.VERSION.SDK_INT >= 31)
                b.setAutoEnterEnabled(autoPip && !canOverlay() && (videoPlaying || shouldPlay) && !userPaused);
            if (web != null && web.getWidth() > 0) {
                Rect r = new Rect();
                web.getGlobalVisibleRect(r);
                int h = r.width() * 9 / 16;
                if (h > 0 && h < r.height()) r.bottom = r.top + h;
                if (!r.isEmpty()) b.setSourceRectHint(r);
            }
            setPictureInPictureParams(b.build());
        } catch (Exception ignored) {}
    }

    private boolean enterPip() { return enterPip(false); }

    private boolean enterPip(boolean auto) {
        if (!videoPlaying && !shouldPlay) {
            if (!auto) Toast.makeText(this, "Play a video first, then tap PiP", Toast.LENGTH_SHORT).show();
            return false;
        }
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                if (!pipAllowed()) {
                    if (!auto) openPipSettings();
                    return false;
                }
                updatePipParams();
                PictureInPictureParams.Builder b = new PictureInPictureParams.Builder()
                    .setAspectRatio(new Rational(16, 9));
                if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(autoPip);
                return enterPictureInPictureMode(b.build());
            } catch (Exception e) {
                if (!auto) Toast.makeText(this, "Play a video first, then tap PiP", Toast.LENGTH_SHORT).show();
                return false;
            }
        }
        return false;
    }

    // PiP: sudhu video, top bar/progress hide, page chrome CSS diye sorano
    @Override public void onPictureInPictureModeChanged(boolean isInPip, android.content.res.Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPip, newConfig);
        inPip = isInPip;
        if (topBar != null) topBar.setVisibility(isInPip ? View.GONE : View.VISIBLE);
        if (progress != null && isInPip) progress.setVisibility(View.GONE);
        if (web != null) {
            // Hardware layer on the WebView forces an offscreen copy of every
            // video frame; offscreen pre-raster keeps painting the hidden page.
            // Both stutter PiP. Window stays hardware-accelerated either way.
            web.setLayerType(isInPip ? View.LAYER_TYPE_NONE : View.LAYER_TYPE_HARDWARE, null);
            try { web.getSettings().setOffscreenPreRaster(!isInPip); } catch (Exception ignored) {}
        }
        if (isInPip) {
            // Zero periodic work in PiP: no watchdog, no JS tick, no stats.
            watchdog.removeCallbacks(watchdogTick);
            requestAudioFocus(); startPlaybackService();
        } else {
            watchdog.removeCallbacks(watchdogTick);
            watchdog.postDelayed(watchdogTick, 2000);
        }
        js(isInPip ? PIP_ON_JS : PIP_OFF_JS);
    }

    private static final String PIP_ON_JS =
        "(function(){window.__ytbPip=1;" +
        "try{if(window.__ytbTick){clearInterval(window.__ytbTick);window.__ytbTick=null;}}catch(e){}" +
        "var v=document.querySelector('video');" +
        "try{window.__ytbFrozen=[];var n=v;while(n&&n!==document.body){var par=n.parentNode;if(par){" +
        "for(var i=0;i<par.children.length;i++){var c=par.children[i];" +
        "if(c!==n&&c.tagName!=='SCRIPT'&&c.tagName!=='STYLE'&&c.style.display!=='none'){" +
        "window.__ytbFrozen.push([c,c.style.display]);c.style.display='none';}}}n=par;}" +
        "document.querySelectorAll('video,audio').forEach(function(m){if(m!==v&&!m.paused)m.pause();});}catch(e){}" +
        "var s=document.getElementById('ytb-pip');if(!s){s=document.createElement('style');s.id='ytb-pip';" +
        "s.textContent='html,body{background:#000!important;overflow:hidden!important}" +
        "*{animation-play-state:paused!important;transition:none!important}" +
        "body>*{visibility:hidden!important}.html5-video-player,ytm-player,#player,.player-container,video{visibility:visible!important}" +
        ".html5-video-player,ytm-player,#player,.player-container{position:fixed!important;inset:0!important;width:100vw!important;height:100vh!important;z-index:99999!important;background:#000!important}" +
        "video{position:fixed!important;inset:0!important;width:100vw!important;height:100vh!important;object-fit:contain!important;background:#000!important;z-index:100000!important}';" +
        "(document.head||document.documentElement).appendChild(s);}" +
        "try{if(v){v.playbackRate=1;if(v.paused&&!v.ended&&!window.__ytbUserPause){var r=v.play();if(r&&r.catch)r.catch(function(){});}}}catch(e){}" +
        "})();";
    private static final String PIP_OFF_JS =
        "(function(){window.__ytbPip=0;var s=document.getElementById('ytb-pip');if(s)s.remove();" +
        "try{(window.__ytbFrozen||[]).forEach(function(x){x[0].style.display=x[1];});window.__ytbFrozen=[];}catch(e){}" +
        "try{var pl=document.querySelector('.html5-video-player')||document.getElementById('movie_player');" +
        "if(pl&&pl.setPlaybackQualityRange){pl.setPlaybackQualityRange('tiny','highres');" +
        "if(window.__ytbPrevQ&&pl.setPlaybackQuality)pl.setPlaybackQuality(window.__ytbPrevQ);window.__ytbPrevQ=null;}}catch(e){}" +
        "try{if(window.__ytbStartTick)window.__ytbStartTick();}catch(e){}})();";


    // ---- Floating overlay player (v2.6 fundamental rework) ----
    // Android PiP shrinks the whole WebView into a tiny PiP surface; on the
    // real phone that stuttered badly through v2.2-v2.4 despite zero-tick
    // freezes and quality caps. A floating overlay window keeps the WebView
    // in a normal, visible, hardware-accelerated window at a stable size -
    // the same rendering path as full-screen playback - so video stays smooth.
    // PiP remains only as fallback when overlay permission is not granted.
    private boolean canOverlay() {
        try { return android.provider.Settings.canDrawOverlays(this); }
        catch (Exception e) { return false; }
    }

    private void openOverlaySettings() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
            Toast.makeText(this, "Allow 'Display over other apps' for smooth floating video",
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "Settings > Apps > YouTube Brave > Display over other apps: Allow",
                    Toast.LENGTH_LONG).show();
        }
    }

    boolean isOverlayActive() { return overlayActive; }

    // Compact bottom-right popup geometry: {width, height, x, y} (v2.6)
    static int[] floatGeometry(int screenW, int screenH, float density) {
        int w = Math.min((int) (screenW * 0.56f), Math.round(230 * density));
        int h = Math.round(30 * density) + w * 9 / 16;
        int x = screenW - w - Math.round(12 * density);
        int y = Math.max(Math.round(12 * density), screenH - h - Math.round(84 * density));
        return new int[]{w, h, x, y};
    }

    private boolean showFloating() {
        if (overlayActive) return true;
        if (web == null || column == null || !canOverlay()) return false;
        if (!videoPlaying && !shouldPlay) return false;
        try {
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int screenH = getResources().getDisplayMetrics().heightPixels;
            try {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Rect b = ((WindowManager) getSystemService(WINDOW_SERVICE))
                            .getCurrentWindowMetrics().getBounds();
                    screenW = b.width(); screenH = b.height();
                }
            } catch (Exception ignored) {}
            int[] geo = floatGeometry(screenW, screenH,
                    getResources().getDisplayMetrics().density);
            int w = geo[0];
            int handleH = dp(30);
            int videoH = geo[1] - handleH;

            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setBackground(roundedStroke(0xFF0F0F0F, 0xFF333333, 16));
            box.setClipToOutline(true);
            box.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View v, Outline o) {
                    o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(16));
                }
            });
            box.setElevation(dp(12));

            // Drag handle with expand + close
            LinearLayout handle = new LinearLayout(this);
            handle.setOrientation(LinearLayout.HORIZONTAL);
            handle.setGravity(Gravity.CENTER_VERTICAL);
            handle.setPadding(dp(12), 0, dp(6), 0);
            handle.setBackgroundColor(0xFF171717);
            TextView title = tv("YouTube Brave", 0xFFF2F2F2, 12.5f, true);
            handle.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
            TextView expand = tv("\u2922", 0xFFFFFFFF, 16, true);
            expand.setGravity(Gravity.CENTER);
            expand.setContentDescription("Expand floating player");
            expand.setClickable(true);
            expand.setOnClickListener(v -> {
                hideFloating(false);
                try {
                    Intent i = new Intent(this, MainActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    startActivity(i);
                } catch (Exception ignored) {}
            });
            handle.addView(expand, new LinearLayout.LayoutParams(dp(40), handleH));
            TextView close = tv("\u2715", 0xFFFFFFFF, 15, true);
            close.setGravity(Gravity.CENTER);
            close.setContentDescription("Close floating player");
            close.setClickable(true);
            close.setOnClickListener(v -> {
                shouldPlay = false; userPaused = true;
                js("window.__ytbUserPause=true;window.__ytbKeep=false;" +
                   "var v=document.querySelector('video');if(v&&window.__ytbRealPause)window.__ytbRealPause.call(v);else if(v)v.pause();");
                hideFloating(false);
            });
            handle.addView(close, new LinearLayout.LayoutParams(dp(40), handleH));
            box.addView(handle, new LinearLayout.LayoutParams(-1, handleH));

            // Move the live WebView into the overlay (no reload, no rebuffer)
            column.removeView(web);
            box.addView(web, new LinearLayout.LayoutParams(-1, videoH));
            web.setLayerType(View.LAYER_TYPE_HARDWARE, null);
            try { web.getSettings().setOffscreenPreRaster(true); } catch (Exception ignored) {}

            floatParams = new WindowManager.LayoutParams(w, handleH + videoH,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    android.graphics.PixelFormat.TRANSLUCENT);
            floatParams.gravity = Gravity.TOP | Gravity.START;
            // Bottom-right, sitting above the navigation/gesture bar (v2.6)
            floatParams.x = geo[2];
            floatParams.y = geo[3];
            final int maxX = Math.max(0, screenW - w);
            final int maxY = Math.max(0, screenH - (handleH + videoH) - dp(24));

            // Drag by handle
            final int[] drag = new int[4];
            handle.setOnTouchListener((v, e) -> {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        drag[0] = floatParams.x; drag[1] = floatParams.y;
                        drag[2] = (int) e.getRawX(); drag[3] = (int) e.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        floatParams.x = Math.max(0, Math.min(maxX,
                                drag[0] + (int) e.getRawX() - drag[2]));
                        floatParams.y = Math.max(0, Math.min(maxY,
                                drag[1] + (int) e.getRawY() - drag[3]));
                        try {
                            ((WindowManager) getSystemService(WINDOW_SERVICE))
                                    .updateViewLayout(floatOverlay, floatParams);
                        } catch (Exception ignored) {}
                        return true;
                }
                return false;
            });

            ((WindowManager) getSystemService(WINDOW_SERVICE)).addView(box, floatParams);
            floatOverlay = box;
            overlayActive = true;
            requestAudioFocus(); startPlaybackService();
            js(FLOAT_ON_JS);
            keepWebVisible();
            return true;
        } catch (Exception e) {
            // Never strand the WebView outside the activity
            try {
                if (web != null && web.getParent() == null)
                    column.addView(web, new LinearLayout.LayoutParams(-1, 0, 1f));
            } catch (Exception ignored) {}
            overlayActive = false; floatOverlay = null;
            return false;
        }
    }

    private void hideFloating(boolean destroying) {
        if (!overlayActive && floatOverlay == null) return;
        overlayActive = false;
        try {
            if (floatOverlay != null)
                ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(floatOverlay);
        } catch (Exception ignored) {}
        floatOverlay = null;
        if (!destroying && web != null && column != null && web.getParent() == null) {
            column.addView(web, new LinearLayout.LayoutParams(-1, 0, 1f));
            js(FLOAT_OFF_JS);
        }
    }

    // Like PiP CSS (video only) but the ad-skip/stats tick keeps running and
    // no forced quality switch (that rebuffered). __ytbPip stays 0 on purpose.
    private static final String FLOAT_ON_JS =
        "(function(){window.__ytbFloat=1;" +
        "var v=document.querySelector('video');" +
        "try{window.__ytbFrozen=[];var n=v;while(n&&n!==document.body){var par=n.parentNode;if(par){" +
        "for(var i=0;i<par.children.length;i++){var c=par.children[i];" +
        "if(c!==n&&c.tagName!=='SCRIPT'&&c.tagName!=='STYLE'&&c.style.display!=='none'){" +
        "window.__ytbFrozen.push([c,c.style.display]);c.style.display='none';}}}n=par;}" +
        "document.querySelectorAll('video,audio').forEach(function(m){if(m!==v&&!m.paused)m.pause();});}catch(e){}" +
        "var s=document.getElementById('ytb-pip');if(!s){s=document.createElement('style');s.id='ytb-pip';" +
        "s.textContent='html,body{background:#000!important;overflow:hidden!important}" +
        "body>*{visibility:hidden!important}.html5-video-player,ytm-player,#player,.player-container,video{visibility:visible!important}" +
        ".html5-video-player,ytm-player,#player,.player-container{position:fixed!important;inset:0!important;width:100vw!important;height:100vh!important;z-index:99999!important;background:#000!important}" +
        "video{position:fixed!important;inset:0!important;width:100vw!important;height:100vh!important;object-fit:contain!important;background:#000!important;z-index:100000!important}';" +
        "(document.head||document.documentElement).appendChild(s);}" +
        "try{if(v){v.playbackRate=1;if(v.paused&&!v.ended&&!window.__ytbUserPause){var r=v.play();if(r&&r.catch)r.catch(function(){});}}}catch(e){}" +
        "})();";
    private static final String FLOAT_OFF_JS =
        "(function(){window.__ytbFloat=0;var s=document.getElementById('ytb-pip');if(s)s.remove();" +
        "try{(window.__ytbFrozen||[]).forEach(function(x){x[0].style.display=x[1];});window.__ytbFrozen=[];}catch(e){}" +
        "try{if(window.__ytbStartTick)window.__ytbStartTick();}catch(e){}})();";

    private void requestAudioFocus() {
        try {
            if (audioManager == null) audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusRequest == null) focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setWillPauseWhenDucked(false).build();
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {}
    }

    // Background keep-alive: YouTube visibility dekhlei pause kore, tai pause() patch + watchdog
    private void enableKeepPlaying() {
        if (!shouldPlay && !videoPlaying && lastVideoId.isEmpty()) return;
        shouldPlay = true; userPaused = false;
        requestAudioFocus();
        startPlaybackService();
        if (inPip || overlayActive) return; // popup window is visible; churn only stutters
        if (filters != null) js(filters.injectJs());
        js("window.__ytbUserPause=false;window.__ytbKeep=true;" +
           "var v=document.querySelector('video');if(v&&v.paused&&!v.ended)v.play();");
        keepWebVisible();
    }

    // ---- Settings: premium dark sheet in the app's own design language ----
    private void closeSettings() {
        if (settingsOverlay != null && root != null) root.removeView(settingsOverlay);
        settingsOverlay = null;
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
        sheet.setPadding(dp(18), dp(18), dp(18), dp(18));
        GradientDrawable sheetBg = new GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF1E1E1E, 0xFF121212});
        sheetBg.setCornerRadius(dp(28));
        sheetBg.setStroke(Math.max(1, dp(1)), 0xFF333333);
        sheet.setBackground(sheetBg);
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
        scrollLp.setMargins(dp(14), dp(40), dp(14), dp(14));
        overlay.addView(scroll, scrollLp);
        settingsOverlay = overlay;
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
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

    private View togglePill(boolean on) {
        FrameLayout pill = new FrameLayout(this);
        pill.setBackground(rounded(on ? 0xFFE62117 : 0xFF333333, 999));
        View knob = new View(this);
        knob.setBackground(rounded(0xFFFFFFFF, 999));
        FrameLayout.LayoutParams kLp = new FrameLayout.LayoutParams(dp(20), dp(20));
        kLp.gravity = (on ? Gravity.END : Gravity.START) | Gravity.CENTER_VERTICAL;
        kLp.setMargins(dp(3), 0, dp(3), 0);
        pill.addView(knob, kLp);
        pill.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(26)));
        return pill;
    }

    private void showInfo(String title, String message) {
        LinearLayout sheet = sheetShell(title, "YouTube Brave v2.6");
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

    private void showSettings() {
        if (root == null) return;
        LinearLayout sheet = sheetShell("Settings", "Ad-block ON  ·  v2.6");
        sheet.addView(settingsRow(3, 0xFF2A2410, 0xFFFFD02E,
            "Today's summary", "Ads blocked, watch time, last 7 days", chevron(),
            v -> { closeSettings(); showStats(); }));
        sheet.addView(settingsRow(1, autoPip ? 0xFFE62117 : 0xFF262626, 0xFFFFFFFF,
            "Floating player (auto popup)",
            autoPip ? "On — minimise = smooth floating video"
                    : "Off — minimise = background audio",
            togglePill(autoPip),
            v -> { toggleAutoPip(); showSettings(); }));
        sheet.addView(settingsRow(1, 0xFF14202E, 0xFF7AB8FF,
            "Floating player now", "Smooth floating video over other apps", chevron(),
            v -> { closeSettings(); if (!showFloating()) enterPip(); }));
        sheet.addView(settingsRow(4, 0xFF262626, 0xFFF2F2F2,
            "Reload page", "Refresh YouTube", chevron(),
            v -> { closeSettings(); if (web != null) web.reload(); }));
        sheet.addView(settingsRow(5, 0xFF1E1730, 0xFFB79CFF,
            "Background play", "How it works, battery tip", chevron(),
            v -> showInfo("Background play",
                "Play a video, then lock the screen or switch apps. Audio keeps playing and the notification gives you Play and Pause controls.\n\nIf Auto picture-in-picture is on (red PiP button), minimising pops the video into a floating window instead. Turn it off for audio-only background play.\n\nIf your phone stops playback after a while, exempt YouTube Brave from battery optimisation in system settings.")));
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
            "About YouTube Brave", "Version 2.6 · open source", chevron(),
            v -> showInfo("About",
                "YouTube Brave v2.6\n\nAn unofficial, open-source Android app for YouTube only: ad blocking, background play, and picture-in-picture.\n\nNot affiliated with YouTube, Google, or Brave Software.")));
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
        sheet.setPadding(dp(20), dp(20), dp(20), dp(22));
        GradientDrawable sheetBg = new GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF1E1E1E, 0xFF121212});
        sheetBg.setCornerRadius(dp(28));
        sheetBg.setStroke(Math.max(1, dp(1)), 0xFF333333);
        sheet.setBackground(sheetBg);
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
        scrollLp.setMargins(dp(14), dp(40), dp(14), dp(14));
        overlay.addView(scroll, scrollLp);
        statsOverlay = overlay;
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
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
        if (web != null && in != null && in.getData() != null) web.loadUrl(in.getData().toString().replace("www.youtube.com","m.youtube.com"));
    }

    @Override public void onUserLeaveHint() {
        super.onUserLeaveHint();
        // Auto-PiP ON (lal button) + video cholche: minimise korlei popup.
        // OFF thakle background audio-i cholbe, popup asbe na.
        if (autoPip && (videoPlaying || shouldPlay) && !userPaused && !inPip && !overlayActive) {
            enableKeepPlaying();
            if (showFloating()) return;
            if (enterPip(true)) return;
        }
        enableKeepPlaying();
    }

    @Override protected void onPause() {
        backgrounded = true;
        if (stats != null) stats.flush(true);
        // Pause howar agei keep-alive bosao, nahole YouTube agei pause kore dey
        enableKeepPlaying();
        super.onPause();
        if (!inPip) keepWebVisible();
        updatePipParams();
    }
    @Override protected void onStop() {
        backgrounded = true;
        enableKeepPlaying();
        super.onStop();
        if (!inPip) keepWebVisible();
    }
    @Override protected void onResume() {
        super.onResume();
        backgrounded = false;
        if (overlayActive) hideFloating(false);
        if (web != null) { web.onResume(); web.resumeTimers();
            if (inPip) js(PIP_ON_JS);
            else if (filters != null) web.evaluateJavascript(filters.injectJs(), null); }
    }
    @Override protected void onSaveInstanceState(Bundle out) { super.onSaveInstanceState(out); if (web != null) try { web.saveState(out); } catch (Exception ignored) {} }
    @Override public void onBackPressed() {
        if (settingsOverlay != null) { closeSettings(); return; }
        if (statsOverlay != null) { closeStats(); return; }
        if (customView != null && web != null) { web.getWebChromeClient().onHideCustomView(); return; }
        if (web != null && web.canGoBack()) web.goBack(); else moveTaskToBack(true);
    }
    @Override protected void onDestroy() {
        if (overlayActive) hideFloating(true);
        watchdog.removeCallbacks(watchdogTick);
        if (instance == this) instance = null;
        if (stats != null) stats.flush(true);
        try { unregisterReceiver(mediaReceiver); } catch (Exception ignored) {}
        CookieManager.getInstance().flush();
        super.onDestroy();
    }
}
