package com.alieno.youtubebrave;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Lock-screen / headset media buttons: system routes MEDIA_BUTTON here,
 *  we forward the key event to the running playback service. Declaring this
 *  receiver in the manifest is what lets Android surface the quick controls
 *  (play/pause/next/previous) on the lock screen. */
public class MediaButtonReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent intent) {
        if (intent == null || !Intent.ACTION_MEDIA_BUTTON.equals(intent.getAction())) return;
        Intent svc = new Intent(ctx, PlaybackService.class)
            .setAction("com.alieno.youtubebrave.MEDIA_BUTTON")
            .putExtra(Intent.EXTRA_KEY_EVENT,
                      (android.os.Parcelable) intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT));
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(svc);
            else ctx.startService(svc);
        } catch (Exception ignored) {}
    }
}
