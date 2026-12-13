# YouTube Brave — publish website
Static site deployed to Cloudflare Pages project `youtube-brave-app`
(https://youtube-brave-app.pages.dev).
- index.html / docs.html — pages (animated Iconify line-md icons inlined by ../build_site.py)
- styles.css / script.js — dark premium theme, self-hosted Archivo+Inter
- assets/screen-*.png — phone mockup screenshots rendered from ../mockups.html (headless Chromium, 2x, cropped)
- download/YouTube-Brave.apk — current APK build; replace this file and redeploy to ship a new build
Redeploy: wrangler pages deploy . --project-name youtube-brave-app --branch main
