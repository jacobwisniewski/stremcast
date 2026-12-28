# Playback tests after v0.2.16

The Android 15 ARM64 emulator ran two Media3 players. The 40-second test video contained 1080p H.264 at a target of 16 Mbps, AAC audio and one text cue at 1 second. The source stopped for 4 seconds after it sent 60% of the file. Times are in milliseconds from relay startup.

| Settings | Relay ready | First TV frame | First phone frame | Result |
|---|---:|---:|---:|---|
| v0.2.16 | 6219 | 6603 | 6884 | Pass |
| 2 s segments only | 4828 | 5504 | 4983 | Pass |
| 0.5 s input scan with 1 MiB limit only | 6321 | 6992 | 6574 | Pass |
| 1 s interleave limit only | 3050 | 3635 | 3252 | Two phone stalls |
| 2 s segments and 1 s limit | 2377 | 3036 | 2593 | Passed once. Two of three repeats failed. |
| 4 s interleave limit only | 4143 | 4876 | 4427 | Median of three repeats. All passed. |
| 4 s interleave limit and explicit start | 4132 | 4904 | 4435 | Pass |

Each row gives one run unless specified. One repeat of the combined experiment had a playlist error. Another had a phone stall. The release keeps 4 s segments and the full input scan. The interleave limit applies only when captions are active.

The separate 360p test used the 4 s limit. Without an explicit start, the TV player missed the first caption in two of three runs. With a zero offset in both playlists, it displayed the caption and 959 frames in all three runs.

Use the [test commands](../README.md#streaming-test) to repeat the experiments. The comparison uses the current relay for every FFmpeg configuration. These timings exclude device discovery, Stremio, source inspection and Cast setup. The test uses a local source and simulated receiver. It does not measure Wi-Fi, hardware conversion or a physical Chromecast.

## Storage and recovery after v0.2.17

Each row measures a different operation. Times for a local Media3 player exclude Cast commands and network latency to the TV.

| Test | Observation |
|---|---|
| 30 minutes of HLS packaging | Final files decreased from 155,121,410 to 4,055,333 bytes. |
| 3 hours of HLS packaging | Final files decreased from 930,733,401 to 4,125,485 bytes. The relay kept 12 video files and 12 caption files. |
| Automatic deletion without source pacing | The simulated receiver fell behind the playlist. |
| Deletion with source pacing | Both players completed 120 seconds with 2,878 frames each and no stalls. The final cue was 91 and 93 ms late. |
| Android storage pressure | Android removed a cache file during HD playback. After the change to private session files, both players rendered 959 frames without stalls. Storage pressure was not controlled. |
| HD startup | TV 4,836 ms. Phone 4,461 ms. One run with a 4-second interruption. |
| Local seek | Six seeks took 60 to 156 ms to reach the ready state. The test uses a paused Media3 player. |
| Reload with a different voice and caption | The second load took 282 ms. The player displayed the new cue. Separate tests check decoded audio frequencies. |
| 512 KiB transfer | Normal 17 ms. Disconnect after 64 KiB and exact range recovery 267 ms. Delayed response 311 ms. Invalid range rejected after two retries. Expired link rejected after one request. |
| 3-second synthetic 4K HEVC HDR clip | DTS conversion and checks took 3,250 ms. TrueHD took 2,743 ms. The test checks H.264 and AAC output. It does not check colour accuracy. |
| Activity lifecycle | A test caller supplied 3,500 ms. Android stopped and resumed the activity. The caller received 3,500 ms on return. |

Run `python3 scripts/endurance.py 1800` and `python3 scripts/endurance.py 10800` for accelerated packaging. These tests use a low-bitrate source. File sizes are final sizes, not peak usage. The app checks the buffer every half second and attempts conversion above 440 MB. A large segment can exceed this threshold between checks.

Run `scripts/window-test.sh` for two minutes of real-time playback. Optional arguments 1800 and 10800 select longer runs. Allow space for the generated test APK and the source file. Run `./gradlew testDebugUnitTest connectedDebugAndroidTest` for the full ARM64 suite.

Physical checks remain necessary for actual Stremio progress, Cast seeks, reconnection, screen lock, battery saver, temperature, Wi-Fi and Blu-ray sources. The automated tests do not establish a three-hour device playback result.
