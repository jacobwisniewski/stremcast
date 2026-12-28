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

## Streaming test

With an ARM64 Android emulator running, use `./scripts/stream-test.sh` for a 40-second playback test. Add `--hd` to generate a 1080p H.264 sample at a target of 16 Mbps with FFmpeg.

Two Media3 players read the same HLS relay. The source pauses for four seconds after both players start. The test checks the source request count, caption timing, rendered frames, stalls and playback completion. The log reports times in milliseconds. This tests the media path locally. Cast discovery, Wi-Fi and receiver hardware require a physical device.

Use `RUNS=3 ./scripts/stream-test.sh --hd` to repeat the test with one video. Use `./scripts/stream-test.sh --compare` to compare the v0.2.16 settings with shorter segments, a shorter input scan, a one-second interleave limit, shorter segments with that limit, and the current settings. The test runs all six cases and returns an error if any case fails. Experimental settings can cause playback errors.

In the StreamBench log, `ready` is the time until the relay has two segments. `first` is the time until the player displays the first frame. Both times start when the local relay starts. They exclude Stremio, device selection and the Cast connection.
