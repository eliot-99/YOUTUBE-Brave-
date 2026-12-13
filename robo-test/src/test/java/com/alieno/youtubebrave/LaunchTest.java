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
  @Test public void pipHidesTopBarAndHomeKeepsBackgroundAudio() throws Exception {
    org.robolectric.android.controller.ActivityController<MainActivity> c =
      Robolectric.buildActivity(MainActivity.class).create().start().resume();
    MainActivity a = c.get();
    java.lang.reflect.Field f = MainActivity.class.getDeclaredField("topBar");
    f.setAccessible(true);
    android.view.View topBar = (android.view.View) f.get(a);
    assertEquals(android.view.View.VISIBLE, topBar.getVisibility());
    a.onPictureInPictureModeChanged(true, a.getResources().getConfiguration());
    assertEquals(android.view.View.GONE, topBar.getVisibility());
    a.onPictureInPictureModeChanged(false, a.getResources().getConfiguration());
    assertEquals(android.view.View.VISIBLE, topBar.getVisibility());
    // Home (user leave) must NOT auto-enter PiP while the toggle is OFF;
    // background audio is the default
    a.onUserLeaveHint();
    assertFalse(a.isInPictureInPictureMode());
    c.pause().stop();
    System.out.println("PIP_BG_OK");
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
    assertEquals("v2.6", ver.getText().toString());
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

  @Test public void autoPipTogglePersistsAndSettingsSheetOpens() throws Exception {
    android.content.Context ctx = org.robolectric.RuntimeEnvironment.getApplication();
    ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().clear().commit();
    MainActivity a = Robolectric.buildActivity(MainActivity.class).create().start().resume().get();
    assertFalse(a.isAutoPip());
    java.lang.reflect.Method toggle = MainActivity.class.getDeclaredMethod("toggleAutoPip");
    toggle.setAccessible(true); toggle.invoke(a);
    assertTrue(a.isAutoPip());
    assertTrue(ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        .getBoolean("auto_pip", false));
    // PiP button is red while ON
    java.lang.reflect.Field pf = MainActivity.class.getDeclaredField("pipButton");
    pf.setAccessible(true);
    android.view.View pip = (android.view.View) pf.get(a);
    assertEquals("Auto picture-in-picture on", pip.getContentDescription().toString());
    // Settings sheet opens and back closes it
    java.lang.reflect.Method show = MainActivity.class.getDeclaredMethod("showSettings");
    show.setAccessible(true); show.invoke(a);
    java.lang.reflect.Field sf = MainActivity.class.getDeclaredField("settingsOverlay");
    sf.setAccessible(true);
    assertNotNull(sf.get(a));
    a.onBackPressed();
    assertNull(sf.get(a));
    // Toggle back off for other tests
    toggle.invoke(a);
    assertFalse(a.isAutoPip());
    System.out.println("AUTO_PIP_SETTINGS_OK");
  }

  @Test public void floatingPopupIsCompactBottomRight() throws Exception {
    // Typical phone: 1080x2400 @ density 2.625 (412x914dp)
    int[] g = MainActivity.floatGeometry(1080, 2400, 2.625f);
    System.out.println("FLOAT w=" + g[0] + " h=" + g[1] + " x=" + g[2] + " y=" + g[3]
        + " wDp=" + (g[0]/2.625f) + " rightGapDp=" + ((1080-g[2]-g[0])/2.625f)
        + " bottomGapDp=" + ((2400-g[3]-g[1])/2.625f));
    assertTrue("width compact <=230dp", g[0] <= 230 * 2.625f + 1);
    assertTrue("width <=60% screen", g[0] <= 1080 * 0.60f);
    assertEquals("right gap 12dp", 12f, (1080 - g[2] - g[0]) / 2.625f, 1f);
    assertEquals("bottom gap 84dp above nav", 84f, (2400 - g[3] - g[1]) / 2.625f, 1f);
    assertTrue("in lower half", g[3] > 1200);
    System.out.println("FLOAT_COMPACT_BOTTOM_RIGHT_OK");
  }
}
