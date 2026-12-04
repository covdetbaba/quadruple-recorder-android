# Phone tests, 2026-11-27 to 2026-12-04

This document lists every recording made during the development of the application. All recordings were made
on a Samsung Galaxy A26 (SM-A266M, Android 16) with 13 Yost Labs TSS-3 inertial measurement units (IMUs,
YL-TSS-0711 to 071D), a COLMI Ring 2 and the phone's own sensors. Each recording was controlled over Universal
Serial Bus (USB) with `tools/field_run.py` and checked with `tools/check_session.py` and `tools/ring_lag.py`.
The numbers are copied from the `session.txt` file of each session, which holds the application's own verdict.
Times are given in seconds from the press of Record. The column "Start" gives the time at which every device
was recording. The recordings of 2026-12-03 and 2026-12-04 (last two sections) also used a Samsung Galaxy
Watch7.

## Final configuration (ring firmware 1.01.15)

The first four recordings (19-53-47 to 20-17-12) were made with the builds that preceded version 1.1. Their
session.txt files identify the build as "Modal Field 1.0 (1)". Session 20-38-52 was made with version 1.2,
after the application was renamed Triple Recorder. Its session.txt file identifies the build as
"Triple Recorder 1.2 (3)".

| Session | Duration | Start | Yost (13) | Ring | Phone |
|---|---|---|---|---|---|
| 19-53-47 | 120 s | 3.4 s | 12605 rows per sensor, no gaps | 12094 samples, 0 missed, one segment | 498 Hz, no gaps |
| 19-59-44 (immediately after the previous session) | 120 s | 6.3 s | 12545 rows per sensor, no gaps | 12116 samples, 0 missed, one segment | 498 Hz, no gaps |
| 20-13-29 | 60 s | 4.0 s | 6598 rows per sensor, no gaps | 6096 samples, 0 missed, one segment | 124.9 Hz (100 Hz requested), no gaps |
| 20-17-12 (immediately after the previous session) | 60 s | 3.4 s | 6515 rows per sensor, no gaps | 6098 samples, 0 missed, one segment | 124.9 Hz, no gaps |
| 20-38-52 (version 1.2, renamed) | 45 s | 4.2 s | 5059 rows per sensor, no gaps | 4576 samples, 0 missed, one segment | 124.9 Hz, no gaps |

In the first four recordings (19-53-47 to 20-17-12), the ring sample numbers run from 1 to N without a jump.
The connection interval remained at 15 ms throughout, and the ring issued no slow-link request. The longest
pause between packet arrivals was 0.11-0.13 s, and the largest arrival delay was 0.59-0.90 s. The start time
of 6.3 s in session 19-59-44 was caused by the set-up of the Yost sensors, which were configured again after
their reconnection at Stop. The application now performs this set-up again in the background. The set-up
starts 0.5 s after the Yost files have been downloaded and written, while the remaining steps of saving are
still in progress. Session 20-17-12, also recorded immediately after the previous one, started at 3.4 s.

## Development history

| Session | Condition tested | Result |
|---|---|---|
| 17-05-19, 17-09-24 | Phone alone, 500 Hz, 30 s and 60 s (screen off) | Accelerometer and gyroscope at 497.8 Hz without gaps. The orientation output (Android's sensor fusion, about 125 Hz) skips a few updates. These skips are reported but not counted as a loss. The session.txt of 17-05-19 still reports SAMPLES LOST, because that first build counted the 3 orientation skips. |
| 17-12-27 | First full run: 13 Yost sensors connected one by one at Record (batch mode), ring firmware 1.01.13 | Yost data without gaps. All devices were recording only at 34.6 s. The ring backlog reached up to 4 s while the Yost sensors connected, so the ring data were not lossless. |
| 17-19-07, 17-24-42 | Ring and phone, no Yost sensors | Ring data lossless (6031 and 6037 samples) |
| 17-26-16 | (The application crashed when the first Yost chart appeared. The cause was a stale incremental build. Release builds have been clean builds since then.) | Phone data only |
| 17-30-30 | 13 Yost links held during the recording (balanced connection priority) | Yost data without gaps. The ring stream was starved and stalled, with 20 missed samples and 11 segments. |
| 17-34-40 | Ring and phone, with 13 Yost sensors switched on but not connected | Ring data lossless (6076 samples) |
| 17-40-42 | 13 Yost links held at low-power connection priority | The ring stream was starved again. The Yost clock round trip was 240 ms. |
| 17-44-51 | Ring and one Yost link read 10 times per second | Ring data lossless (6084 samples). The polled Yost sensor recorded 6161 rows without gaps. |
| 18-35-47 | New cycle: the Yost sensors were started and then released, except the charted one | All data lossless (13 x 6423 rows, ring 6073 samples) |
| 18-40-32, 18-43-02 | The same cycle, two 30 s recordings back to back | Yost and phone data lossless. The ring lost 10 samples in each recording. About 15 s into its stream, the ring requested a 120 ms link, and Android took about 4 s to switch back. The ring's sender could not catch up. The cause lies in the ring firmware. |
| 19-37-33 | Ring firmware Stage H (1.01.15) | No slow-link request occurred. The ring caught up after a 2.1 s Bluetooth pause. The sample numbers ran from 46 to 12104 without a jump, and the timeline was the same before and after the pause, so no data were lost. The re-timing in the application nevertheless split the stream into 3 segments, because a catch-up burst had taken the arrival time of its first packet. This was corrected in the application, and all five runs in the previous section use the correction. |
| 20-21 to 20-22 | Phone sampling rate requested at 99 / 90 / 80 / 60 / 50 Hz | Delivered rates of 124.9 / 124.8 / 124.9 / 62.4 (gyroscope 124.8) / 50.0 Hz. The sensor chip of the A26 has no 100 Hz setting. Android selects the nearest supported rate at or above the requested one. |
| 21-50-11 | Synchronized output (build after 1.2), 30 s, two marks sent over the Android Debug Bridge (adb) 10 s apart | All data lossless (13 x 3525 rows, ring 3088 samples numbered 1 to 3088, phone 124.9 Hz without gaps). `synced/`: 18 files of 3039 rows each, from sample 0 = 0.00 s (session time 3.462 s), with the marks at samples 590 and 1590. |
| 23-17-38 | Release candidate 1.3 after the review fixes, 60 s, marks at 5 s and 40 s | All data lossless (13 x 6589 rows, ring 6096 samples numbered 1 to 6096 with microsecond time stamps, phone 124.8 Hz without gaps). `synced/`: 18 files of 6040 rows each, from sample 0 (session time 3.848 s, set by the ring), with no empty values. The marks are at samples 580 and 4083. |
| 23-44-37 | Version 1.3 (final code), 40 s, marks 20 s apart | All data lossless (13 x 4548 rows, ring 4078 samples numbered 1 to 4078, phone 124.8 Hz without gaps). `synced/`: 18 files of 4031 rows each, from sample 0 (session time 3.727 s, set by the ring), with no empty values. The marks are at samples 565 and 2566. |

## Findings from these runs

- Onboard recording on the Yost sensors was lossless in every run (13 sensors), including when one link was
  read during logging.
- The ring stream at 100 Hz is lossless only while no other Bluetooth link is active and no large number of
  links is held open. One charted Yost link is acceptable, whereas 13 held links or Yost connections during the
  ring stream are not. This determines the order of operations. At Record, the Yost sensors are started (about
  2 s) and released, and the ring starts afterwards. At Stop, the ring stops first, and the Yost sensors are
  then reconnected.
- The ring firmware required a modification (Stage H). The modified firmware issues no slow-link request
  while streaming, and its sender does not wait 20 ms after each refused packet.
- The accelerometer and gyroscope of the phone have no hardware buffer. The application therefore keeps the
  central processing unit (CPU) awake while recording. No gaps occurred at 50-500 Hz, with the screen on or
  off.

## Start and stop sounds, 2026-11-30 (1.3.2)

The Galaxy A26 lay on the desk near a webcam microphone (16 kHz), with the notification volume at 11 of 15.
Each sound was located in the microphone recording, and three properties were measured: its onset, its
duration (the interval in which the 350-1800 Hz band stands 15 dB above the room level) and its two strongest
tones. Levels are given in dB above the room level at that microphone.

| Sound | Measured sound | Level |
|---|---|---|
| Countdown tick | One beep, 0.115 s, 696 + 1206 Hz. The ticks are 1.00 s apart (0.98-1.02 s). | 33-34 dB |
| End of the countdown | 0.105 s at 941 + 1633 Hz, then 0.205 s at 697 + 1209 Hz without a gap (0.30 s) | 38 dB |
| Go (every device records) | One beep, 0.80 s, 940 + 1632 Hz | 37-39 dB |
| Stop | Two beeps, 0.175 s each, onsets 0.36 s apart | 33-34 dB |
| Alert (unchanged) | Two chirps, 0.04 s each, 400 + 1200 Hz, onsets 0.24 s apart | 31 dB |

- The countdown runs used a 5 s countdown, the phone alone and 6 s recordings (sessions `..._cue_test_run01`
  to `run03`). With the phone alone, every device records 0.24 s after the end of the countdown. In run01,
  made with a build that cut off the cue that was playing, the go beep cut off the end-of-count cue after
  0.26 s, and the two sounds merged. From run02 onward, a cue waits for the cue before it: the go beep starts
  0.24 s after the end-of-count cue ends (logcat `[CUE] GO 800 ms, after the cue before it (+293 ms)`). With
  the full setup, the go beep follows 3.4-4.2 s after the end of the countdown, so this wait does not apply.
- In run02, each note was a separate ToneGenerator call. The Stop beeps merged into one 0.40 s sound, because
  after a few seconds of silence the first note started about 0.14 s late and the second did not. From run03
  onward, each cue is one rendered clip. Stop is then heard as two separate beeps even after 4.6 s of silence,
  and each sound started within about 0.03 s of the command (adb included).
- The phone's own accelerometer does not register the go beep. The root mean square (rms) values are
  0.44 / 0.53 / 0.69 mg (x / y / z) during the beep, against 0.49 / 0.52 / 0.66 mg in the quiet seconds after
  it (run03). The gyroscope signal likewise shows no change beyond its noise.

## Sound demonstration screen, 2026-11-30 (1.3.3)

The same microphone was used, with the notification volume at 15 of 15. The sounds were played through the
application's own buttons (Settings > Hear the sounds).

- "Play a start, as in a record" produced 10 ticks (0.115 s, 696 + 1206 Hz) 1.00 s apart. The end-of-count
  cue (0.105 s high, 0.205 s low) followed 1.02 s after the last tick, and the go beep (0.795 s,
  940 + 1632 Hz) followed 4.05 s after the end-of-count cue. The captions captured on screen were
  "countdown 5", "devices starting: NOT GO", "wait" and "GO".
- "Play the end" produced two 0.175 s beeps 0.36 s apart, with the caption "stopped".
- The individual button of each sound (tick, end of count, go, stop, alert) played the same sound as during a
  recording. The vibration log of the phone (`dumpsys vibrator_manager`) shows TICK for each countdown beep,
  HEAVY_CLICK for the end of the count and the 250 / 150 / 250 ms waveform of the alert, as during a
  recording. It shows no entry for the go beep or for Stop. The countdown vibrations are Android touch effects
  (usage TOUCH, about 20 and 40 ms).

## Combined data file, 2026-11-30 (1.3.4)

The file `synced/all_data.csv` places every column of every synchronized device file side by side.

- The unit test suite comprises 238 tests, five of which are new. The new tests cover the Yost orientation
  quaternion (q), corrected acceleration (cA) and corrected angular rate (cG) columns, a count column, and the
  phone gyroscope and orientation. They further cover a ring that started 20 s late, which has not-a-number
  (NaN) values only in its own columns. They also cover a gyroscope-only session (no all_accel.csv, but
  all_data.csv is still written), clashing column names, files that do not line up (refused), and an
  all_data.csv that cannot be written (omitted with a problem line, with every other synchronized file kept).
- A test on the Galaxy A26 with a debug build used the phone only, because no Yost sensor answered the scan
  and the ring was on its charger. Two 30 s recordings of the accelerometer, gyroscope and orientation at
  124.8 Hz were lossless. The all_data.csv files had 15 columns (sample, t_s, 3 + 3 + 7) and 2993 and 2994
  rows. The check by check_session.py showed that every row equals the 3 device files placed side by side.
- The recording 2026-11-30_15-48-05 (made by version 1.3.3) contains 5 Yost sensors, the ring and the phone.
  For this recording, tools/make_all_data.py wrote 69 columns (5 x q, cA and cG for the Yost sensors, x, y, z
  and magnitude for the ring, and 3 + 3 + 7 for the phone) and 3033 rows, and the check passed. A stray
  comma-separated values (CSV) file in synced/ is ignored, and a device file that info.txt lists but that is
  missing is refused.
- An independent review (4 review perspectives, with each finding checked by a skeptical reviewer) confirmed
  2 findings, and both were fixed: the personal computer (PC) tool accepted any CSV file in the folder, and
  the checker loaded all_data.csv twice. As further hardening, a failure to write all_data.csv no longer
  removes synced/.
- The merge was not run on the phone with the Yost sensors and the ring together. The merge is the same
  code for every device file, and the unit tests above cover the Yost and ring columns.

## Galaxy Watch, 2026-12-03 (1.4.0)

Version 1.4.0 added the Samsung Galaxy Watch as the fourth device type. The tested watch was a Galaxy Watch7
(model SM-L300, Android 16, Google Play services 26.45.31), paired to the Galaxy A26 through Galaxy Wearable.
The watch application was installed over adb on Wi-Fi, with a Windows mobile hotspot on the PC and
`tools/watch_adb.py` to find the pairing and connect ports.

The watch reported the following motion sensors. The accelerometer (LSM6DSV) reaches up to 100 Hz and has a
hardware first-in, first-out buffer (FIFO) of 300 events. The gyroscope (LSM6DSO) reaches up to 100 Hz and has
no FIFO. The orientation (game rotation vector or rotation vector, by Samsung) reaches up to 100 Hz and has no
FIFO. An uncalibrated gyroscope exists, but the watch has no uncalibrated accelerometer. The maximum sampling
rate of every motion sensor of the watch is 100 Hz, so Settings offers 25, 50 and 100 Hz.

All three recordings were made with debug builds of 1.4.0. The first two preceded the final review fixes. The
third recording was the retest after the review fixes.

| Session | Devices | Result |
|---|---|---|
| 2026-12-03_18-11-31_watchcheck_run01 | Phone and watch, 20 s | Every device was recording 0.24 s after Record. Watch accelerometer and gyroscope: 2045 samples each at 100.0 Hz. Watch orientation: 2044 samples. 0 gaps. The watch file (145627 bytes) passed the check of its length and its cyclic redundancy check (CRC-32) on the first attempt, in 0.5 s. `synced/`: 8 files of 2000 rows at 100 Hz. Clock round trips 38.7 and 57.6 ms. |
| 2026-12-03_18-13-45_fourkinds_run02 | All four device types, 60 s | 13 Yost sensors x 6748 rows, no gaps. Ring: 6059 samples at 100.14 Hz, 0 missed. Phone: 124.8 Hz (100 Hz requested, the sensor chip has no 100 Hz setting), 0 gaps. Watch accelerometer and gyroscope: 6705 samples each at 100.0 Hz, 0 gaps. Watch orientation: 6700 samples with 4 skipped fusion updates, so 124 rows of `synced/watch_orientation.csv` are NaN. The watch file (476370 bytes) passed the CRC-32 check in 2.3 s. Every device was recording 5.32 s after Record. `synced/`: 22 files of 6011 rows at 100 Hz, `all_data.csv` with 162 columns. 49 files saved. Clock round trips 41.9 and 68.5 ms, drift -11.2 parts per million (ppm). |
| 2026-12-03_19-25-28_fourkinds_fixed_run03 | All four device types, retest after the review fixes | 13 Yost sensors x 7041 rows, no gaps. Ring: 6067 samples, 0 missed. Phone: 124.8 Hz, 0 gaps. Watch accelerometer and gyroscope: 99.9 Hz, 0 gaps. Watch orientation: 3 skipped fusion updates, which left 93 NaN rows in `synced/`. The watch file (460301 bytes) passed the CRC-32 check in 1.4 s. `synced/`: 22 files of 6015 rows. |
| 2026-12-03_19-48-34_final_check_run01 | All four device types, 60 s, final code with the new name | 13 Yost sensors x 7055 rows, no gaps. Ring: 6082 samples at 100.18 Hz, 0 missed. Phone: 124.8 Hz, 0 gaps. Watch accelerometer and gyroscope: 99.8 Hz, 0 gaps. Watch orientation: 1 skipped fusion update, no NaN row in `synced/`. The watch file (460476 bytes) passed the CRC-32 check on the first attempt, in 1.5 s. `synced/`: 22 files of 6035 rows at 100 Hz, no empty value, no problem listed. The phone data ended at the Stop and set the last row. The log records this as a note. Clock round trips 53.1 and 52.0 ms. `tools/check_session.py`: every file complete, no gaps. |

### Findings from these recordings

- The watch accelerometer and gyroscope were recorded without gaps in all three recordings, and every watch
  file arrived complete and passed the CRC-32 check.
- The skipped updates of the watch orientation come from Samsung's sensor fusion and are not lost
  measurements, as with the phone's orientation. In the second recording, they were 20 ms steps. Each skip
  leaves NaN rows in `synced/watch_orientation.csv` (124 rows for 4 skips, 93 rows for 3 skips).
- In the second recording, the phone's Bluetooth link to the watch dropped while the 13 Yost sensors
  reconnected and downloaded after Stop. The watch file had already arrived. The link was restored only after
  the Yost links became idle, about 25 s after they were released. The stop order was therefore changed: the
  watch is stopped together with the ring and the phone, and its file is fetched before the Yost sensors are
  stopped and reconnected. A watch that was found but is out of reach now blocks Record with a reason.
- In the third recording, the watch link again dropped during the Yost download, after the watch file had
  arrived.
- The clock round trips were 38.7 to 68.5 ms, so half a round trip was 19 to 34 ms. The stated bound of a
  recording is half the larger of its two round trips. The true error is expected to be much smaller, but it
  has not yet been measured with shared motion. `tools/check_session.py <folder> --lag` measures it on a
  recording in which the phone and the watch are tapped together.

## Watch link next to the Yost links, 2026-12-03 and 2026-12-04 (1.4.0)

In the recordings above, the phone's Bluetooth link to the watch dropped while the Yost sensors downloaded.
This study measured when and why. It used debug builds of 1.4.0 and their test hooks (`Debug.kt`). A shell
script, which is not part of the repository, pressed Disconnect, Scan, Connect and Record through the hooks
over USB. Every 2 to 3 s it recorded whether Google Play services listed the watch as connected and whether
Android listed the watch's classic Bluetooth link. In the idle runs, it also recorded the age of the newest
watch preview sample. The conditions were run in turn, not in blocks, and the Bluetooth log of the phone was
kept from 22:25 on 2026-12-03. The received signal strength of the watch was -37 to -46 dBm throughout.

### Idle periods after Connect (120 s, no recording)

| Condition | Runs | Runs with a watch drop |
|---|---|---|
| 13 Yost links and the ring held (default before the change) | 3 | 1 |
| The same, with the idle links at low power | 3 | 1 |
| Only the charted Yost link and the ring held (Links held at once = 12) | 3 | 0 |
| 13 Yost links held, ring left out | 3 | 0 |
| Yost sensors left out | 3 | 0 |

Both drops began 33 to 35 s after Connect, when the 13 sensors finished their set-up, and the watch link was
not restored within the 120 s. A ring that is left out keeps its link, because Android holds the link of a
paired ring by itself. The idle difference (2 of 6 against 0 of 9) is not significant on its own (Fisher exact
test, two-sided, p = 0.14).

### Recordings (all four device types)

Every recording lasted 30 s, except the final one (60 s). "Download" is the time from the start of the Yost
download to the written files. "After saving" gives the share of samples with the watch link up during the
150 s after the files were saved.

| Condition | Recordings | Watch link lost during the download | Start (s) | Download (s) | After saving |
|---|---|---|---|---|---|
| 13 Yost links held, 13 downloads at once at high priority (default before the change) | 3 | 3 | 4.8 to 5.0 | 71 to 94 | 10 %, 100 %, 100 % |
| 13 Yost links held, 4 downloads at a time | 1 | 1 | 5.0 | 132 | 46 % |
| 13 Yost links held, 13 downloads at once at balanced priority | 1 | 1 | 5.2 | 107 | 100 % |
| Only the chart's link held, 12 at a time (Links held at once = 12) | 3 | 0 | 26.1 to 34.2 | 101 to 109 | 100 % |
| Watch rule, first version: only the chart's link held, all 13 at once | 3 | 2 | 26.7 to 30.4 | 98 to 99 | 100 % |
| Watch rule, final version: only the chart's link held, 12 at a time | 3 | 0 | 27.9 to 29.4 | 102 to 127 | 100 % |
| Watch rule, final version, 60 s recording | 1 | 1 | 28.6 | 171 | 100 % |

The two 60 s recordings of 2026-12-03 with all 13 links held (fourkinds_fixed_run03 and final_check_run01)
also lost the watch link during the download. With 13 downloads at once, the link was lost in 9 of 10
recordings. With at most 12 at a time, it was lost in 1 of 7 (p = 0.004). That one was the 60 s recording,
whose download took 171 s. The application reported the watch as out of reach for 40 s, and the watch link was
restored 72 s before the files were saved. With 13 links held, the watch link was disconnected for most of the
150 s after saving in 2 of 5 recordings. With only the chart's link held, the watch link was connected at
every sample after saving in all 10 recordings.

Every recording was lossless. Each wrote 13 Yost files without gaps, the ring missed 0 samples, and the watch
accelerometer and gyroscope had 0 gaps. The watch file was always fetched before the Yost download, so no drop
caused a loss of watch data. Skipped updates of the watch orientation left NaN rows in
`synced/watch_orientation.csv` in some recordings, with and without a drop, as described in the previous
section.

### Findings from the Bluetooth log

- Every drop was a classic Bluetooth supervision timeout, with Host Controller Interface (HCI) reason 0x08,
  at -37 to -46 dBm. The watch was therefore within range, and its link received too little radio time. While
  the Yost links were held, the phone's attempts to page the watch again also timed out.
- Every drop in the log happened while 14 Bluetooth Low Energy links were up (13 Yost sensors and the ring),
  and none happened with 2 or fewer. Fourteen open links did not always cause a drop.
- The Yost firmware renegotiates any connection interval above 30 ms back to 30 ms (interval 24, latency 0,
  supervision timeout 4 s) within about 4 s, 289 times in the log. The TSS-3 settings contain no Bluetooth
  interval setting. The low-power idle setting therefore has no lasting effect.
- The application reports "out of reach" 6 to 9 s after the radio event, because it polls the state of the
  watch.

### Change in the application

When the watch takes part, the application now holds only the charted Yost sensor between recordings. It
checks, starts, stops and downloads the other sensors at most 12 at a time, in addition to the held link of
the charted sensor. The rule is decided at Connect (`YostEngine.watchTakesPart`, see `docs/DEVELOPMENT.md`).
The final recording was `2026-12-04_00-23-39_btstudy_final_run16`.

The sessions are on the phone in `Documents/Triple_Recorder/`. Their names start with
`2026-12-03_22-47-45_btstudy_default_run01` and end with `2026-12-04_00-23-39_btstudy_final_run16`. Run 01
held no Yost sensor, because of an error in the order of the script, and it is not counted.
