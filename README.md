# Stremcast

Cast video from Stremio to a Chromecast with an Android phone. Choose an audio track, switch embedded subtitles and preview a scene before you seek.

[Download the latest APK](https://github.com/jacobwisniewski/stremcast/releases/latest) for Android 10 or later on ARM64 devices.

## Playback

1. Connect the phone and Chromecast to the same Wi-Fi network.
2. In Stremio, open a video in an external player and select **Stremcast**.
3. Tap the Cast icon, choose the TV and press Play.

Use **Captions** to select a text track or adjust timing and appearance. Image subtitles such as PGS are unavailable. The phone processes the stream during playback. For best results, choose a 1080p H.264 source.

## Updates

Tap **Check for updates** on the home screen or below the playback controls. Automatic checks run every six hours on an unmetered connection. It downloads the latest APK and verifies its size, checksum and signing certificate. Tap **Install update** when playback has stopped. Android may ask you to allow installs from this app.

## Build

Install JDK 17, Android SDK 35 and FFmpeg. Run `./gradlew testDebugUnitTest assembleDebug`. Run `./gradlew connectedDebugAndroidTest` with an ARM64 emulator for playback tests.
