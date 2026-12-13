package com.alieno.youtubebrave;
import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.*;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.widget.RemoteViews;
import java.net.HttpURLConnection;
import java.net.URL;

public class PlaybackService extends Service {
    // Direct reference: background startService() is illegal on Android 8+,
    // so the activity talks to the running service directly, no intents.
    static volatile PlaybackService instance;
    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wake;
    private MediaSession session;
    private String mediaTitle = "TubeMitra";
    private String mediaVideoId = "";
    private String artworkUri = "";
    private Bitmap artwork;
    private boolean playing = true;
    private long positionMs = 0;
    private long durationMs = 0;
    private StatsStore summaryStats;
    private final Runnable summaryTick = new Runnable() {
        @Override public void run() { refreshSummary(); main.postDelayed(this, 30000); }
    };

    @Override public IBinder onBind(Intent i) { return null; }

    // Direct call into the activity: broadcasts to a NOT_EXPORTED runtime
    // receiver were unreliable from the lock screen, so controls never landed.
    private void command(String cmd, long pos) {
        MainActivity a = MainActivity.instance;
        if (a != null) a.mediaCommand(cmd, pos);
        else sendBroadcast(new Intent("com.alieno.youtubebrave." + cmd)
                .setPackage(getPackageName()).putExtra("pos", pos));
    }

    public void updateState(final boolean p, final long pos, final long dur) {
        main.post(() -> {
            boolean changed = p != playing;
            boolean metaChanged = false;
            if (dur > 0 && dur != durationMs) { durationMs = dur; metaChanged = true; }
            if (metaChanged) updateMetadata();
            setState(p, pos);
            if (changed || metaChanged) refreshNotification();
        });
    }

    public void updateMedia(final String title, final String vid) {
        main.post(() -> {
            boolean newVideo = vid != null && !vid.isEmpty() && !vid.equals(mediaVideoId);
            if (newVideo) {
                mediaVideoId = vid;
                artwork = null;
                artworkUri = "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg";
                positionMs = 0;
                durationMs = 0;
            }
            // Never let a placeholder overwrite a real song title, and never
            // reset position/duration on a same-video re-assert (self-heal).
            if (title != null && !title.trim().isEmpty()
                    && !title.trim().equals("TubeMitra")
                    && !title.trim().equals("YouTube")) mediaTitle = title.trim();
            if (session != null && !session.isActive()) session.setActive(true);
            updateMetadata(); setState(playing, positionMs); refreshNotification(); refreshSummary();
            if ((newVideo || artwork == null) && vid != null && !vid.isEmpty()) {
                final String want = vid;
                new Thread(() -> {
                    // Thumbnail fallback chain: hq -> mq -> default.
                    for (String size : new String[]{"hqdefault", "mqdefault", "default"}) {
                        try {
                            String uri = "https://i.ytimg.com/vi/" + want + "/" + size + ".jpg";
                            HttpURLConnection c = (HttpURLConnection) new URL(uri).openConnection();
                            c.setConnectTimeout(8000); c.setReadTimeout(8000);
                            c.setRequestProperty("User-Agent", "Mozilla/5.0");
                            if (c.getResponseCode() != 200) continue;
                            Bitmap bmp = BitmapFactory.decodeStream(c.getInputStream());
                            if (bmp != null) {
                                main.post(() -> {
                                    if (!want.equals(mediaVideoId)) return;
                                    artwork = bmp; artworkUri = uri;
                                    updateMetadata(); setState(playing, positionMs);
                                    refreshNotification();
                                });
                                return;
                            }
                        } catch (Exception ignored) {}
                    }
                }).start();
            }
        });
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "YouTubeBrave:playback");
            wake.setReferenceCounted(false);
            wake.acquire();
        } catch (Exception ignored) {}
        session = new MediaSession(this, "YouTubeBrave");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { command("PLAY", -1); setState(true, positionMs); refreshNotification(); }
            @Override public void onPause() { command("PAUSE", -1); setState(false, positionMs); refreshNotification(); }
            @Override public void onSkipToNext() { command("NEXT", -1); }
            @Override public void onSkipToPrevious() { command("PREV", -1); }
            @Override public void onSeekTo(long pos) { command("SEEK", pos); setState(playing, pos); }
            @Override public void onFastForward() { command("FF", -1); }
            @Override public void onRewind() { command("RW", -1); }
            @Override public void onStop() { command("PAUSE", -1); setState(false, positionMs); refreshNotification(); }
        });
        try {
            session.setMediaButtonReceiver(serviceAction("com.alieno.youtubebrave.MEDIA_BUTTON", 6));
            Intent openApp = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            session.setSessionActivity(PendingIntent.getActivity(this, 11, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            // Lock-screen quick controls: declare media-button + transport handling.
            session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                           | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        } catch (Exception ignored) {}
        try { updateMetadata(); setState(true, 0); session.setActive(true); }
        catch (Exception ignored) {}
        // Must reach startForeground quickly or Android kills the app.
        try {
            if (Build.VERSION.SDK_INT >= 29)
                startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else
                startForeground(1, buildNotification());
        } catch (Exception e) {
            try {
                Notification n = new Notification.Builder(this, "playback")
                    .setContentTitle("TubeMitra")
                    .setSmallIcon(R.drawable.ic_notification).build();
                if (Build.VERSION.SDK_INT >= 29)
                    startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                else startForeground(1, n);
            } catch (Exception ignored) { stopSelf(); }
        }
        refreshSummary();
        main.removeCallbacks(summaryTick);
        main.postDelayed(summaryTick, 30000);
    }

    /** Always-on professional summary card: listening today, ads blocked,
     *  videos today and top song. Tap opens the stats sheet. Low importance,
     *  ongoing while the app/service lives; removed when app is closed. */
    private Notification buildSummaryNotification() {
        String ch = "summary";
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel c = new NotificationChannel(ch, "Today's Summary", NotificationManager.IMPORTANCE_LOW);
            c.setShowBadge(false);
            nm.createNotificationChannel(c);
        }
        if (summaryStats == null) { try { summaryStats = new StatsStore(this); } catch (Exception e) { summaryStats = null; } }
        String listening = "0m", ads = "0", videos = "0";
        String top = "Top song: play something to start today's history";
        if (summaryStats != null) {
            try {
                listening = StatsStore.fmtDuration(summaryStats.watchTodayMs());
                ads = StatsStore.fmtCount(summaryStats.adsToday());
                videos = String.valueOf(summaryStats.videosToday());
                String[] t = summaryStats.topSongToday();
                if (t != null) top = "Top song: " + t[0] + "  \u00b7  " + StatsStore.fmtDuration(Long.parseLong(t[1]));
            } catch (Exception ignored) {}
        }
        RemoteViews rv = new RemoteViews(getPackageName(), R.layout.notification_summary);
        rv.setTextViewText(R.id.summary_listening, listening);
        rv.setTextViewText(R.id.summary_ads, ads);
        rv.setTextViewText(R.id.summary_videos, videos);
        rv.setTextViewText(R.id.summary_top, top);
        rv.setTextViewText(R.id.summary_version, "v5.2");
        Intent open = new Intent(this, MainActivity.class)
            .putExtra("open_stats", true)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 10, open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, ch) : new Notification.Builder(this);
        return b.setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Today's summary")
            .setContentText(listening + " listening  \u00b7  " + ads + " ads blocked")
            .setSubText("TubeMitra")
            .setColor(0xFFE62117)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCustomContentView(rv)
            .setCustomBigContentView(rv)
            .setStyle(new Notification.DecoratedCustomViewStyle())
            .build();
    }
    public void refreshSummary() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(2, buildSummaryNotification());
        } catch (Exception ignored) {}
    }

    private void setState(boolean isPlaying, long posMs) {
        if (session == null) return;
        if (!session.isActive()) session.setActive(true);
        playing = isPlaying;
        positionMs = Math.max(0, posMs);
        if (durationMs > 0 && positionMs > durationMs) positionMs = durationMs;
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
            | PlaybackState.ACTION_PLAY_PAUSE
            | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
            | PlaybackState.ACTION_SEEK_TO
            | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND
            | PlaybackState.ACTION_STOP;
        session.setPlaybackState(new PlaybackState.Builder()
            .setActions(actions)
            .setState(isPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                      positionMs, isPlaying ? 1f : 0f,
                      SystemClock.elapsedRealtime())
            .setBufferedPosition(durationMs > 0 ? durationMs : positionMs)
            .build());
    }

    private PendingIntent serviceAction(String action, int code) {
        Intent i = new Intent(this, PlaybackService.class).setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getService(this, code, i, flags);
    }

    private Notification buildNotification() {
        String ch = "playback";
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(ch, "Background Play", NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, ch) : new Notification.Builder(this);
        if (artwork != null) b.setLargeIcon(artwork);
        return b.setContentTitle(mediaTitle)
            .setContentText(playing ? "Playing in the background" : "Paused")
            .setSmallIcon(R.drawable.ic_notification)
            .setSubText("TubeMitra")
            .setColor(0xFFE62117)
            .setContentIntent(pi).setOngoing(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setShowWhen(false).setOnlyAlertOnce(true)
            .setDeleteIntent(serviceAction("com.alieno.youtubebrave.STOP", 7))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "Previous",
                       serviceAction("com.alieno.youtubebrave.PREV", 3))
            .addAction(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                       playing ? "Pause" : "Play",
                       serviceAction(playing ? "com.alieno.youtubebrave.PAUSE"
                                             : "com.alieno.youtubebrave.PLAY", 4))
            .addAction(android.R.drawable.ic_media_next, "Next",
                       serviceAction("com.alieno.youtubebrave.NEXT", 5))
            .setStyle(new Notification.MediaStyle()
                .setMediaSession(session == null ? null : session.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2))
            .build();
    }

    private void updateMetadata() {
        if (session == null) return;
        MediaMetadata.Builder b = new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, mediaTitle)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, mediaTitle)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "TubeMitra")
            .putString(MediaMetadata.METADATA_KEY_ALBUM, "Background play")
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, "TubeMitra · Background play");
        if (durationMs > 0) b.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs);
        if (!mediaVideoId.isEmpty()) b.putString(MediaMetadata.METADATA_KEY_MEDIA_ID, mediaVideoId);
        if (!artworkUri.isEmpty()) {
            b.putString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, artworkUri);
            b.putString(MediaMetadata.METADATA_KEY_ART_URI, artworkUri);
            b.putString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI, artworkUri);
        }
        if (artwork != null) {
            b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artwork);
            b.putBitmap(MediaMetadata.METADATA_KEY_ART, artwork);
            b.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, artwork);
        }
        session.setMetadata(b.build());
    }

    private void refreshNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(1, buildNotification());
    }

    @Override public int onStartCommand(Intent i, int f, int id) {
        if (i != null && i.getAction() != null) {
            String a = i.getAction();
            if (a.equals("com.alieno.youtubebrave.UPDATE_MEDIA")) {
                updateMedia(i.getStringExtra("title"), i.getStringExtra("videoId"));
            } else if (a.equals("com.alieno.youtubebrave.UPDATE_STATE")) {
                updateState(i.getBooleanExtra("playing", playing),
                            i.getLongExtra("pos", positionMs), i.getLongExtra("dur", 0));
            } else if (a.equals("com.alieno.youtubebrave.MEDIA_BUTTON")) {
                android.view.KeyEvent ke = i.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (ke != null && ke.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                    switch (ke.getKeyCode()) {
                        case android.view.KeyEvent.KEYCODE_MEDIA_PLAY:
                            command("PLAY", -1); setState(true, positionMs); refreshNotification(); break;
                        case android.view.KeyEvent.KEYCODE_MEDIA_PAUSE:
                            command("PAUSE", -1); setState(false, positionMs); refreshNotification(); break;
                        case android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                            if (playing) { command("PAUSE", -1); setState(false, positionMs); }
                            else { command("PLAY", -1); setState(true, positionMs); }
                            refreshNotification(); break;
                        case android.view.KeyEvent.KEYCODE_MEDIA_NEXT: command("NEXT", -1); break;
                        case android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS: command("PREV", -1); break;
                    }
                }
            } else if (a.equals("com.alieno.youtubebrave.STOP")) {
                main.removeCallbacks(summaryTick);
                try { ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(2); } catch (Exception ignored) {}
                command("PAUSE", -1);
                try { stopForeground(true); } catch (Exception ignored) {}
                stopSelf();
            } else if (a.startsWith("com.alieno.youtubebrave.")) {
                // Notification action buttons arrive here as service intents.
                String cmd = a.substring("com.alieno.youtubebrave.".length());
                command(cmd, i.getLongExtra("pos", -1));
                if (cmd.equals("PLAY")) setState(true, positionMs);
                if (cmd.equals("PAUSE")) setState(false, positionMs);
                refreshNotification();
            }
        }
        return START_STICKY;
    }

    // User swiped the app away from recents: music must stop, not keep playing.
    @Override public void onTaskRemoved(Intent rootIntent) {
        MainActivity a = MainActivity.instance;
        if (a != null) a.mediaCommand("PAUSE", -1);
        try { stopForeground(true); } catch (Exception ignored) {}
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        if (wake != null && wake.isHeld()) wake.release();
        if (session != null) { session.setActive(false); session.release(); }
        super.onDestroy();
    }
}
