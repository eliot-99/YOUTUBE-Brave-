
package com.alieno.youtubebrave;
import android.app.*;
import android.content.*;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.*;

public class PlaybackService extends Service {
    private PowerManager.WakeLock wake;
    private MediaSession session;
    @Override public IBinder onBind(Intent i) { return null; }
    @Override public void onCreate() {
        super.onCreate();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "YouTubeBrave:playback");
        wake.setReferenceCounted(false);
        wake.acquire();
        session = new MediaSession(this, "YouTubeBrave");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { sendBroadcast(new Intent("com.alieno.youtubebrave.PLAY")); setState(true); }
            @Override public void onPause() { sendBroadcast(new Intent("com.alieno.youtubebrave.PAUSE")); setState(false); }
        });
        session.setMetadata(new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, "YouTube Brave")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "Background play cholche").build());
        setState(true);
        session.setActive(true);
        startForeground(1, buildNotification());
    }
    private void setState(boolean playing) {
        session.setPlaybackState(new PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE)
            .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, 0, 1f).build());
    }
    private Notification buildNotification() {
        String ch = "playback";
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(ch, "Background Play", NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        PendingIntent play = PendingIntent.getBroadcast(this, 1, new Intent("com.alieno.youtubebrave.PLAY"), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent pause = PendingIntent.getBroadcast(this, 2, new Intent("com.alieno.youtubebrave.PAUSE"), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, ch) : new Notification.Builder(this);
        return b.setContentTitle("YouTube Brave")
            .setContentText("Background play cholche — tap kore app kholo")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pi).setOngoing(true)
            .addAction(android.R.drawable.ic_media_play, "Play", play)
            .addAction(android.R.drawable.ic_media_pause, "Pause", pause)
            .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()))
            .build();
    }
    @Override public int onStartCommand(Intent i, int f, int id) { return START_STICKY; }
    @Override public void onDestroy() {
        if (wake != null && wake.isHeld()) wake.release();
        if (session != null) { session.setActive(false); session.release(); }
        super.onDestroy();
    }
}
