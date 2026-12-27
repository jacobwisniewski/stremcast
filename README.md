# Stremcast

Personal Android ARM64 prototype. Build with JDK 17 and Android SDK 35.

    ./gradlew testDebugUnitTest assembleDebug

The integration test uses FFmpeg on the system PATH. It generates a short MKV and serves it locally. No account or external video is required.

## Device test

1. Connect the Pixel and Chromecast to the same Wi-Fi network. Install the debug APK.
2. In Stremio, open a 1080p H.264 video with embedded English text subtitles in an external player. Select Stremcast.
3. Select the TV with the Cast icon. Tap Play. Drag the timeline to preview a new position. Release to seek on the TV.
4. Check the first spoken line against the captions. Open Captions. Select Off and then select the English track again. Each change restarts the stream at the estimated position.
5. Pause, lock the phone, resume and seek. Stop with Stop and return. Check the position in Stremio.
6. Repeat with a 4K HEVC file. Check for stalls, heat and colour errors.

The phone must stay connected. Keep the activity open during the test. A random URL allows devices on the LAN to read the generated segments over HTTP. Do not share the URL. The source link stays on the phone.

## External player handoff

Stremcast accepts Android ACTION_VIEW with an HTTP or HTTPS URI and a video MIME type. Stremio and its configured add-on select the source. Stremcast uses Android HTTP connections for redirects, byte ranges and TLS. No TorBox credentials need to be entered. A link that requires separate cookies, extra request headers or a new login may fail.

Progress is recorded locally during playback. The key uses the supplied title and duration, or a hash of the URL. A changed URL can prevent resume if no title was supplied. The Android result includes the position and duration in milliseconds when the activity finishes. Stremio decides whether to use it. There is no live write to a Stremio account.

Caption settings use Android defaults with optional size, colour, background and outline overrides. Delay is per session. CC Off persists. Text tracks only. The receiver controls final rendering. The Cast SDK manages session reconnection. Stremcast checks for the same receiver and reloads the saved position after a lost session if the receiver is idle.

## Local validation

Use an ARM64 emulator with Google Play services and run the Android instrumented tests with connectedDebugAndroidTest. The three generated fixtures contain synthetic colour frames and a sine tone. Neither the sender tests nor the emulator verify rendering on Chromecast.

## Signed releases

Every push to main and each manual run of Android APK on main builds a signed ARM64 APK after the desktop tests and Android lint pass. Download the APK and SHA-256 checksum from [GitHub Releases](https://github.com/jacobwisniewski/stremcast/releases/latest). The emulator tests run locally, outside the release workflow.

The release number is 0.2.N, where N is the GitHub Actions run number. The Android version code is N + 3. Use a new workflow dispatch for a new release. Keep the workflow and signing identity stable so Android can install updates. Signing uses the STREMCAST_KEYSTORE and STREMCAST_PASSWORD repository secrets. Never commit the key or password.

If you installed the development APK, uninstall it once before installing the first signed release. This removes local playback history and preferences. Later signed releases install over the existing release.

## Tracks and preview

Open Captions to switch between embedded tracks. SDH includes dialogue and sound descriptions. Forced tracks usually cover selected dialogue or signs. The menu shows the file's metadata. Duplicate labels include a track number. Image subtitles such as PGS are unavailable. The language and role preference carry over to other videos. Appearance and timing are inside Captions.

The muted phone preview reads the source separately while the player is visible. This can increase bandwidth and battery use. The TV receives the selected text track. Dragging the timeline previews nearby keyframes. Releasing it starts the TV stream from the requested time.

Choose Audio to switch languages, original audio, dubs or commentary when present. Labels depend on the stream metadata. The app converts the selected track to stereo AAC for the TV. Changing a track restarts the relay at the current playback position. Use the two Media3 skip buttons to move forward or back by ten seconds.
