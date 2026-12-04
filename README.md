# Cast Browser

An Android browser (Chromium WebView) that grabs any video you start on a page, opens it in
its own player, and casts it to a Google Cast TV with seeking and subtitles.

Made for an LG OLED65B46LA (2024 B4, Google Cast built in), but it works with any Cast TV or Chromecast.

## How it works

1. **Browse** normally. A script runs in every frame of every page, including the
   cross-site iframes most video sites use.
2. **Press play on the site's video.** The app pauses it and opens its own player with the real
   stream (HLS `.m3u8`, `.mp4`, `.webm`). It finds the stream in two ways: it watches the page's
   network requests, and it reads the `<video>` element, JW Player and hls.js.
3. **Tap the Cast button** (in the browser bar or on the player). The video moves to the TV at
   the same position. You can seek, pause and switch subtitles from the phone.

### What fixes your three problems

| Problem | Cause | What the app does |
|---|---|---|
| Gray "Default Media Receiver" screen | The TV fetched the video without the site's Referer/cookies, or the host sends no CORS headers | The TV loads everything through a small relay on your phone, which adds the site's headers, adds CORS headers, rewrites HLS playlists, fixes segments disguised as images, and strips fake PNG headers |
| Plays like a live stream, no seeking | That was tab/screen mirroring | The app always sends a real Cast load of the file, so the TV plays and seeks it itself |
| No subtitles | The site never sends them to the TV | The app collects `.vtt` / `.srt` / `.ass` files from the page, converts them to WebVTT, and attaches them as Cast text tracks. You can also load a subtitle file from your phone |

### Subtitle menu (CC button on the player)

* Turn subtitles off, or pick a track: every track the site loaded, plus any built into the HLS stream
* **Load subtitle file from phone…**: an `.srt`, `.ass` or `.vtt` you downloaded. Arabic files saved as Windows-1256 are detected.
* **Subtitle size…**: changes the size on the TV and on the phone

### Other things

* ≡ button on the player: switch to another stream found on the page (use it if an ad got picked)
* ⋮ menu in the browser:
  * **Videos found on this page**
  * **Force built-in player**: turn it off to let a site use its own player
  * **Open player**
  * **Home** and **Set this page as home**
* Pop-up windows and common ad networks are blocked
* You can share a link to the app, or open links with it
* While casting, a notification keeps the relay alive with the screen off

## Build the APK

### Option A: GitHub (no computer needed)

1. Create a new **private** repository on github.com and upload this whole folder, keeping the
   folder structure (including `.github/workflows/build.yml`).
2. Open the **Actions** tab. The "Build APK" workflow runs on every push, or you can start it
   with **Run workflow**.
3. When it finishes (about 3–5 min), the APK is on the repo's **Releases** page as
   `CastBrowser.apk`. Open it on your phone to install, and allow "install unknown apps" for your
   browser when asked. (It is also attached to the Actions run as **CastBrowser-apk**.)

### Option B: Android Studio

Open the folder in Android Studio (Ladybug or newer), let Gradle sync, then
**Build → Build App Bundle(s) / APK(s) → Build APK(s)**. From a terminal: `./gradlew assembleDebug`.

## Requirements and limits

* The phone and TV must be on the **same Wi-Fi**. The TV pulls the video from the phone, so
  routers with "AP/client isolation" (some guest networks) block it.
* Keep the app open or in the background while casting. If Android is aggressive about battery,
  set the app's battery use to **Unrestricted**.
* DRM services (Netflix, Shahid, Disney+, etc.) can't work. Their streams are encrypted for their own apps.
* YouTube uses its own player and its own Cast. Use the YouTube app.
* DASH (`.mpd`) streams aren't handled. They're rare on the sites this app is for.
