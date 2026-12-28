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
