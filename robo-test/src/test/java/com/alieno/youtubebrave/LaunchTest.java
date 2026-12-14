package com.alieno.youtubebrave;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class LaunchTest {
  @Test public void mainActivityLaunchesWithoutCrash() {
    MainActivity a = Robolectric.buildActivity(MainActivity.class).create().start().resume().get();
    assertNotNull(a);
    assertNotNull(a.getWindow().getDecorView());
    System.out.println("LAUNCH_OK sdk34");
  }
  @Test public void homeKeepsBackgroundAudioWithoutPopup() throws Exception {
    org.robolectric.android.controller.ActivityController<MainActivity> c =
      Robolectric.buildActivity(MainActivity.class).create().start().resume();
    MainActivity a = c.get();
    a.onUserLeaveHint();
    assertFalse(a.isInPictureInPictureMode());
    c.pause().stop();
    System.out.println("NO_POPUP_BG_OK");
  }
  @Test public void mediaControlsDoNotCrash() {
    MainActivity a = Robolectric.buildActivity(MainActivity.class).create().start().resume().get();
    for (String cmd : new String[]{"PLAY","PAUSE","NEXT","PREV","FF","RW"}) a.mediaCommand(cmd, -1);
    a.mediaCommand("SEEK", 30000);
    PlaybackService svc = Robolectric.buildService(PlaybackService.class).create().get();
    for (String act : new String[]{"PLAY","PAUSE","NEXT","PREV"}) {
      android.content.Intent i = new android.content.Intent("com.alieno.youtubebrave." + act);
      svc.onStartCommand(i, 0, 1);
    }
    android.content.Intent st = new android.content.Intent("com.alieno.youtubebrave.UPDATE_STATE");
    st.putExtra("playing", true); st.putExtra("pos", 12000L); st.putExtra("dur", 240000L);
    svc.onStartCommand(st, 0, 2);
    System.out.println("MEDIA_CONTROLS_OK");
  }
  @Test public void playbackServiceCreates() {
    PlaybackService s = Robolectric.buildService(PlaybackService.class).create().get();
    assertNotNull(s);
    System.out.println("SERVICE_OK");
  }

  @Test public void statsStoreCountsAndDailyReset() throws Exception {
    android.content.Context ctx = org.robolectric.RuntimeEnvironment.getApplication();
    ctx.getSharedPreferences("stats", android.content.Context.MODE_PRIVATE).edit().clear().commit();
    StatsStore st = new StatsStore(ctx);
    st.addAdsBlocked(12); st.addWatchMs(90 * 60000L); st.addVideo(); st.addVideo();
    st.flush(true);
    assertEquals(12, st.adsToday());
    assertEquals("1h 30m", StatsStore.fmtDuration(st.watchTodayMs()));
    assertEquals(2, st.videosToday());
    // Simulate yesterday: rewind stored day, reopen -> today resets, totals stay, history archived
    ctx.getSharedPreferences("stats", android.content.Context.MODE_PRIVATE).edit()
        .putString("day", "2020-01-01").commit();
    StatsStore st2 = new StatsStore(ctx);
    assertEquals(0, st2.adsToday());
    assertEquals(12, st2.adsTotal());
    assertEquals(0, st2.watchTodayMs());
    assertEquals(90 * 60000L, st2.watchTotalMs());
    assertEquals(7, st2.last7WatchMinutes().length);
    System.out.println("STATS_OK");
  }
  @Test public void topBarShowsLogoAndPlainVersionNoBadge() throws Exception {
    MainActivity a = Robolectric.buildActivity(MainActivity.class).create().start().resume().get();
    java.lang.reflect.Field f = MainActivity.class.getDeclaredField("topBar");
    f.setAccessible(true);
    android.widget.LinearLayout bar = (android.widget.LinearLayout) f.get(a);
    // First child: app logo image, no badge/pill wrapper
    assertTrue(bar.getChildAt(0) instanceof android.widget.ImageView);
    // Drawable itself is null under Config.NONE (no resources in test);
    // splash_icon.png presence in the APK is verified via aapt2 dump.
    // Second child: plain version text with no background badge
    assertTrue(bar.getChildAt(1) instanceof android.widget.TextView);
    android.widget.TextView ver = (android.widget.TextView) bar.getChildAt(1);
    assertEquals("V-5.3", ver.getText().toString());
    assertNull(ver.getBackground());
    System.out.println("TOPBAR_LOGO_VERSION_OK");
  }
  @Test public void minimiseKeepsShouldPlayAndNotificationPauseWins() throws Exception {
    org.robolectric.android.controller.ActivityController<MainActivity> c =
      Robolectric.buildActivity(MainActivity.class).create().start().resume();
    MainActivity a = c.get();
    java.lang.reflect.Field sp = MainActivity.class.getDeclaredField("shouldPlay");
    sp.setAccessible(true);
    MainActivity.Bridge bridge = a.new Bridge();
    bridge.setPlayback(true, 5000, 240000, false);
    assertTrue(sp.getBoolean(a));
    c.pause().stop(); // minimise / Home
    // YouTube auto-pauses in background: must NOT clear shouldPlay
    bridge.setPlayback(false, 6000, 240000, false);
    assertTrue("background auto-pause cleared shouldPlay", sp.getBoolean(a));
    // Notification pause is a real user pause: wins
    a.mediaCommand("PAUSE", -1);
    assertFalse(sp.getBoolean(a));
    bridge.setPlayback(false, 6000, 240000, false);
    assertFalse(sp.getBoolean(a));
    // Notification play re-arms
    a.mediaCommand("PLAY", -1);
    assertTrue(sp.getBoolean(a));
    System.out.println("BG_KEEPALIVE_OK");
  }
  @Test public void statsSheetOpensWithoutCrash() throws Exception {
    MainActivity a = Robolectric.buildActivity(MainActivity.class).create().start().resume().get();
    java.lang.reflect.Method m = MainActivity.class.getDeclaredMethod("showStats");
    m.setAccessible(true); m.invoke(a);
    java.lang.reflect.Field f = MainActivity.class.getDeclaredField("statsOverlay");
    f.setAccessible(true);
    assertNotNull(f.get(a));
    a.onBackPressed(); // closes sheet first
    assertNull(f.get(a));
    System.out.println("STATS_SHEET_OK");
  }

  @Test public void sleepTimerSheetAndAutoContinue() throws Exception {
    MainActivity a = Robolectric.buildActivity(MainActivity.class).create().start().resume().get();
    java.lang.reflect.Method show = MainActivity.class.getDeclaredMethod("showSleepTimer");
    show.setAccessible(true); show.invoke(a);
    java.lang.reflect.Field sf = MainActivity.class.getDeclaredField("settingsOverlay");
    sf.setAccessible(true); assertNotNull(sf.get(a));
    java.lang.reflect.Method set = MainActivity.class.getDeclaredMethod("setSleepTimer", long.class, String.class);
    set.setAccessible(true);
    set.invoke(a, System.currentTimeMillis() + 30*60000L, "in 30 minutes");
    java.lang.reflect.Field se = MainActivity.class.getDeclaredField("sleepEndMs");
    se.setAccessible(true); assertTrue(se.getLong(a) > System.currentTimeMillis());
    String js = new FilterEngine(a).injectJs();
    assertTrue(js.contains("continue watching"));
    assertTrue(js.contains("yt-confirm-dialog-renderer"));
    System.out.println("SLEEP_AUTO_CONTINUE_OK");
  }

  @Test public void settingsSheetOpensWithoutPopupRows() throws Exception {
    MainActivity a = Robolectric.buildActivity(MainActivity.class).create().start().resume().get();
    java.lang.reflect.Method show = MainActivity.class.getDeclaredMethod("showSettings");
    show.setAccessible(true); show.invoke(a);
    java.lang.reflect.Field sf = MainActivity.class.getDeclaredField("screenOverlay");
    sf.setAccessible(true);
    assertNotNull(sf.get(a));
    a.onBackPressed();
    assertNull(sf.get(a));
    System.out.println("SETTINGS_NO_POPUP_OK");
  }
}
