# YouTube Brave (unofficial)

A lightweight Android app that opens YouTube only, with Brave-style benefits: ad blocking, background play, and picture-in-picture.

> Unofficial personal project. Not affiliated with YouTube, Google, or Brave. YouTube changes its ad system from time to time, so 100% ad-free forever is not guaranteed.

## Download
Install directly from the website: https://youtube-brave-app.pages.dev
Direct APK: https://youtube-brave-app.pages.dev/download/YouTube-Brave.apk

## Features
- Opens `m.youtube.com` only; external links go to the browser
- **Ad blocking (the main feature):** ad-domain request interception + page ad-slot removal + skip-button auto-click + unskippable ads muted and fast-forwarded
- **Remote filter updates:** the app fetches `filters/filters.json` on every start and caches it, so new ad rules arrive without an APK update
- Background play: foreground service + notification Play/Pause, works with the screen off
- Picture-in-picture, fullscreen, persistent login cookies
- Premium in-app chrome: top bar with ad-block status, loading progress, PiP and settings

## Ad-block rule updates
Edit `filters/filters.json` and push; every installed app picks up the new rules. A daily scheduled check watches for YouTube/ad-delivery changes, updates rules, and rebuilds the APK when code changes are needed.

## Build
```bash
./build.sh   # dist/YouTube-Brave.apk, Android 8.0+
```
Requires JDK + Android SDK build-tools 34.

## Honest limits
- This is not the real Brave browser; it uses the phone's WebView engine
- Google sign-in inside a WebView is sometimes blocked by Google
- Battery savers can stop background play; exempt the app from battery optimisation
- Installing requires allowing "unknown apps" for your browser
