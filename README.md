# YouTube Brave (unofficial)

Sudhu YouTube khole emon halka Android app — Brave-er moto subidha: ad-block, background play, PiP.

> Unofficial personal project. Not affiliated with YouTube, Google or Brave. YouTube majhe majhe ad system bodlay, tai 100% ad-free guarantee nei.

## Download
Phone browser diye direct install: **GitHub Release** theke `YouTube-Brave.apk` download koro.
Website: https://youtube-brave-app.pages.dev

## Features
- Khullei sudhu `m.youtube.com`, bairer link browser-e jay
- **Ad-block (most important):** ad domain request intercept + page ad slot hide/remove + skip auto-click + unskippable ad mute kore 16x
- **Remote filter updates:** app protibar start-e `filters/filters.json` fetch kore cache kore — notun ad rule APK update charai chole ashe
- Background play: foreground service + notification Play/Pause, screen off-eo chole
- PiP chhoto window, fullscreen, login cookie persist

## Ad-block rules update
`filters/filters.json` edit kore push korlei sob app notun rule peye jabe. Daily scheduled check YouTube/ad changes dekhe rules update + dorkar hole APK rebuild kore Release dey.

## Build
```bash
./build.sh   # dist/YouTube-Brave.apk, Android 8.0+
```
JDK + Android SDK build-tools 34 lagbe.

## Honest limits
- Eta asol Brave na — phone-er WebView engine
- Google login WebView-te majhe majhe block hote pare
- Battery saver background play bondho korte pare — app-ke battery optimization theke exempt koro
- Install-e "unknown app" allow korte hobe
