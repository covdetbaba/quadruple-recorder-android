# Triple Recorder: how it is built and why

Kotlin. No libraries beyond the Kotlin standard library (see [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)).
minSdk 29, targetSdk 34, programmatic UI. Package `triple.recorder`.

## Layout

| Path | What |
|---|---|
| `Contracts.kt` | `DeviceEngine` (what every device type offers), `DeviceStatus`, `LiveSource`, `SessionContext`, `EngineReport`, and what an engine hands the synchronizer (`SyncSource`, `ColSpec`, `ColMode`) |
| `Synchronizer.kt` | after the save: every engine's files onto one grid from sample 0 (`synced/`) |
| `History.kt` | the list of past recordings (Recordings screen) |
| `Hub.kt` | the one coordinator: scan, connect, record, the start order, auto-stop, stop order, session.txt, export to Documents |
| `SoundsActivity.kt` | Settings > Hear the sounds: every cue with its vibration, a whole start and end in time, warnings when the phone would silence the cues (`SoundDemo` and `SoundCheck` are pure and tested) |
| `Countdown.kt`, `Cues.kt` | the start countdown; the start and stop sounds (each cue rendered as one clip of DTMF-pair notes and played as one AudioTrack on the notification stream, so its lengths and gaps hold even when the audio output wakes late) |
| `Radio.kt` | the app-wide Bluetooth connect lock (Android fails parallel connects with status 133) |
| `FieldService.kt` | foreground service (connectedDevice, or health without the Bluetooth permission) and the wake lock |
| `MainActivity.kt`, `SettingsActivity.kt`, `Ui.kt`, `Views.kt` | the screens |
| `yost/` | TSS-3 protocol (`Tss3.kt`), onboard recording and validated download (`Recorder.kt`, `Download.kt`), clock fit (`Clock.kt`), the engine (`YostEngine.kt`), settings and the option catalog (`YostSettings.kt`). From the TSS-3 Recorder app, adapted |
| `ring/` | Colmi protocol, held link (`Hold.kt`), recording session and re-timing (`RingSession.kt`, `Retime.kt`), the engine (`RingEngine.kt`). From Modal Ring 1.9, adapted |
| `phone/` | lock-free sample buffer, writer thread, CSV formats, timing statistics, rotation math, the engine |
| `tools/` | `field_run.py` (drives a recording over adb and checks it), `check_session.py`, `ring_lag.py`, `make_all_data.py` (`synced/all_data.csv` for sessions made before 1.3.4) |

Debug builds take commands over adb (`Debug.kt`), e.g.
`adb shell am start -n triple.recorder/.MainActivity --es cmd record --es duration 60`; logcat tag `TRIPLE`.

## The start and stop order, and why (measured 2026-11-27 on the Galaxy A26)

The ring streams 100 Hz over Bluetooth and has only a ~2.5 s send queue. Every other Bluetooth activity
competes with it for the phone's radio:

| Setup during the ring stream | Ring result |
|---|---|
| no other link | lossless, steady 100 samples/s |
| 13 Yost sensors switched on but not connected | lossless |
| one Yost link polled 10x/s for the live chart | lossless |
| 13 Yost links held (balanced or low-power interval) | stream starved, then stalled: samples lost |
| 13 Yost sensors connected one by one during the stream (batch start, 34 s) | backlog over the queue: not lossless |

So: Yost links are held between recordings (fast start, settings ready). At Record the Yost sensors set
their clocks and start (~2 s, high priority), then every Yost link except the charted one is closed, and
only then does the ring stream start (`DeviceEngine.radioQuiet`). At Stop the ring and the phone stop and
finish first; the Yost sensors are then reconnected one at a time, stopped and downloaded, and held again.

Ring firmware Stage H (1.01.15, 2026-11-27; builder and notes in the Modal Ring repo, docs/FIRMWARE.md): with
1.01.13 the ring asked for a 120 ms / latency 4 link after 15 s without a phone command (its idle timer), and its
sender blocked 20 ms after every refused packet, so it never sent faster than it sampled and a backlog never
drained (two 30 s runs lost 10 samples each). Stage H skips the link request while streaming and drops that
blocking wait: the link stays at 15 ms and the ring catches up after a Bluetooth pause.

Ring timing in the app: each sample keeps the arrival time of its own packet (a catch-up burst once got its
first packet's time). At Stop the samples are re-timed on one straight line per segment (the chip's clock,
fitted to the least-delayed packets). A segment ends where the sample numbers jump, or at an arrival pause
after which the timeline is shifted later by over 0.25 s (samples lost at the source), or at a pause that
cannot be judged (under 5 s of data after it); a Bluetooth pause with the samples queued and sent afterwards
is not a gap.

Yost onboard recording was lossless in every run (13 sensors x ~6400 rows, no gaps), also with one link
polled during logging.

## Checks that make "lossless" mean something

- Yost: every downloaded chunk is checked against the timestamp step and re-read if damaged; a timestamp
  step over 1.5x the interval counts as a gap; a sensor with no data, left out or not downloaded is a loss.
- Ring: sample numbers (82-slot buffer), link drops, segments (a jump in the sample numbers, or an arrival pause over 1.3 s after which the timeline shifts later by over 0.25 s or that cannot be judged, see above), and the arrival delay behind the fitted timeline: over 3.6 s (send queue 2.56 s + the 82-slot buffer 0.82 s + one tick) means the queue overflowed.
- Phone: driver timestamps; an interval over 1.8x the median is a gap. Orientation (Android's fusion)
  skips are reported, not counted.

## Clock

One clock: `SystemClock.elapsedRealtimeNanos()`; t = 0 is the start of the recording (the Record press, or the end of the countdown). Yost clocks are set to session
time at Record and measured NTP-style (best of 5 round trips) after the start and before the stop; times
are corrected linearly between the two. The TSS-3's command round trip over Bluetooth is about 84 ms even
at high priority (the sensor's own relay), so the stated bound is +-42 ms; the offsets measured at start
and stop of a 64 s run agreed within -8..+3 ms, so the real scatter is a few ms. A tap test with the
devices held together (`check_session.py --lag`) gives the actual cross-device offset.

## Synchronized output

Engines write their files as recorded to `raw/<kind>/` and hand each CSV to the synchronizer as a
`SyncSource` (file, time column, and per column a `ColMode`: SIGNAL, ANGLE_DEG / ANGLE_RAD, QUAT, NEAREST;
`accel` marks the columns that go into `all_accel.csv`; Yost columns are taken by position because two
channels can share a name). After every engine finished, `Synchronizer.run(sc, reports, marks, hz, log, warn)`:

1. reads each file's times: rows, data span (min and max `t_s`) and its own rate (1 / median interval). A
   source under 5 Hz (a ring on stock firmware streams about 1 Hz) or one with fewer than 2 readable rows is
   left out with a warning;
2. sets the grid from the sources that cover the run: start = the latest first sample + margin, end = the
   earliest last sample - margin, margin = that source's kernel half-width + one of its intervals; sample k
   at start + k / rate. A source that starts more than 15 s after the median first sample or ends more than
   10 s before the median last sample is partial: it does not set the span, its file is NaN outside its data,
   and a problem line names it with its span ("yost_YL-TSS-0715 ended 240.1 s early: NaN after sample 6012").
   The normal stagger (the ring 3-4 s after the Yost sensors, phone and ring stopping about 2 s before them)
   is not partial: sample 0 is the moment every device has data;
3. per source, one at a time: read into arrays of its exact size (values as floats, what the devices
   record; doubles for NEAREST columns, copied exactly, and for values written with more digits than a float
   holds), resampled, and streamed row by row into its file. Kernel: Blackman-windowed sinc over +-16 samples
   of min(source rate, grid rate), so the same 0.16 s at 100 Hz for a 100, 125 or 500 Hz source; cutoff 0.9 x
   half of that rate; each sample weighted by its share of the time axis (half its two intervals), a first-order
   correction for uneven spacing, not an exact one: the timestamps are taken as the true sample times, and a
   sample d seconds off its regular time leaves a local error of the order of 2*pi*f*d at frequency f. Measured
   on the 2026-11-27 23:17 run: Yost steps 0.03-0.04 ms rms (white timestamp noise on a steady clock, lag-1 step
   correlation -0.5; rare single steps up to 0.9 ms), phone 0.1 ms (a slow drift, not noise), ring exact (fitted
   times): under 0.5 % of a 20 Hz component on average. A row is computed only where the window is covered: a sample within 1.5
   intervals of each window edge and no step over 1.5 intervals inside it. Otherwise SIGNAL, ANGLE and QUAT
   values are NaN: a gap is never bridged. Angles are unwrapped inside the window and wrapped back; the four
   quaternion parts are made sign-continuous inside the window, normalized, and kept sign-continuous from row
   to row; NEAREST takes the nearest sample within the half-width, else NaN;
4. writes `sample,t_s,...` (t_s from integers, so sample 100 at 100 Hz is exactly 1.00; values with a
   hand-written fixed-decimal formatter), then `all_accel.csv` and `all_data.csv` (every value column of
   every synced file, named `<file>_<column>`) in ONE pass that reads the synced files back row by row and
   copies the values as written, no number parsed again (`merge`; it throws if the files do not hold the
   same sample and time on every row; `tools/make_all_data.py` builds the same bytes for older sessions and
   `check_session.py` compares the app's file with it line by line),
   `markers.csv` (`in_synced` = 0 for a mark before sample 0 or after the last row, with a problem line) and
   `info.txt` (each source's measured rate, data span, cutoff and NaN count; which source set sample 0 and
   which the last row; the problems);
5. writes into `synced.incomplete/` and renames it to `synced/` only when everything is written. It never
   throws: on any failure (also out of memory) it deletes both folders, calls `warn` with the reason and
   returns null. Problems found while writing go to `warn` and to `Result.problems`. File names are unique per
   source, without regard to case (two rings: `ring_<folder>`, the folder name carries the address digits).

The ring's `t_s` is written to 1 us (6 decimals) since this change: rounded to 1 ms it put up to +-0.5 ms of
timing noise into the resampling (-27 dB of the signal at 25 Hz).

Response (100 Hz grid, `SynchronizerTest`): 1.000 to 35 Hz, 0.96 at 40 Hz, 0.50 at 45 Hz, the same for 100,
125 and 500 Hz sources; 60 Hz is removed from a source fast enough to carry it. A sine resampled across 1-,
4- and 100-sample gaps is NaN wherever a missing sample lies in the window and within 1e-3 of its amplitude
everywhere else. Memory and time: 13 Yost x 30 min at 100 Hz plus the phone at 500 Hz (263 MB of CSV) were
synchronized in 6 s on the PC within a 48 MB heap (largest single source: the phone, 0.9 M rows). The
earlier version was checked on the 2026-11-27 20:38 recording (13 Yost + ring + phone, 45 s: 17 files, 4528
rows each, sample 0 at session time 3.82 s, no NaN). This version on the phone, 2026-11-27 23:17 (60 s, 13 Yost + ring
+ phone, two marks): 18 files, 6040 rows each, sample 0 at session time 3.848 s (set by the ring: data from 3.678 s +
0.170 s kernel), no NaN, both marks inside the files.

## Build notes

- `-Xjvm-default=all`: interface defaults are Java default methods (an incremental build once left a class
  without a new default member: AbstractMethodError on the phone). Make release builds clean.
- A stray double quote in the Windows PATH breaks Gradle's test JVM: strip it in the process (README).
- Signing: `keystore.properties` (template `keystore.properties.example`) names the key file in `keystore/` (both git-ignored); same key for debug and release. The developer's own key keeps its first-build name, `keystore/modalfield.jks`.

## Versions

| Version | Date | What |
|---|---|---|
| 1.0 | 2026-11-27 | First build, named "Modal Field": one Record button for 13 Yost IMUs, the ring and the phone; three live charts; all settings |
| 1.1 | 2026-11-27 | Yost links let go while the ring streams (only the charted one kept), ring started after the Yost start and stopped first; ring queue check; review fixes; phone 100 Hz default; ring accelerometer file only; one more connect round for a Yost sensor Android refused (status 133); Yost set up again in the background after saving |
| 1.2 | 2026-11-27 | Renamed **Triple Recorder** (package `triple.recorder`, files in `Documents/Triple_Recorder`, log tag `TRIPLE`); a new app id, so it installs next to an old "Modal Field" (which can be removed) |
| 1.3 | 2026-11-28 | **Synchronized files** (`synced/`: every device on one grid from sample 0, t = k / rate, never filled in across a gap); files as recorded move to `raw/<kind>/`; **Mark** button (`raw/markers.csv`, written at once); start **countdown**; **touch lock**; **show over the lock screen**; **light / dark theme**; note; start and stop beeps; **Recordings** screen and **ZIP** sharing; **About and license**; proprietary LICENSE; two review passes (39 + 9 findings fixed) |
| 1.3.1 | 2026-11-29 | Repository made public, for reading only. LICENSE Section 2: reading and GitHub forks only. Section 5: recorded data, and results based on them, may be published without further permission. Section 6: the related work of Yost Labs, Wesley Ellis, Edge Impulse, Devan Metz and atc1441, named and kept in every copy, and the Apache-licensed code (the Kotlin standard library, the JetBrains annotations it brings with it, the Gradle wrapper). THIRD_PARTY_NOTICES.md quotes the MIT, Clear BSD and Apache texts. About screen says so. CI no longer keeps the debug APK. No change to recording. |
| 1.3.2 | 2026-11-30 | Start and stop sounds told apart by ear (`Cues.kt`): up to 1.3.1 every cue was the same ~35 ms PROP_BEEP chirp (Android plays the shorter of the asked and the defined length), so only the vibration differed. Now: countdown tick one short beep (0.12 s, 697 + 1209 Hz), end of the countdown a falling "dee-doo" (0.1 s at 941 + 1633 Hz, 0.2 s at 697 + 1209 Hz), go one long high beep (0.8 s, 941 + 1633 Hz), Stop two beeps (0.18 s, 0.18 s apart). Each cue is one rendered clip (separately timed ToneGenerator notes ran together at Stop: after a few seconds of quiet the first note started ~0.14 s late), at the full notification volume (was 90 %). A cue never runs into the one before it: it waits until 0.25 s after it ends. Alerts and every vibration unchanged. Debug command `cue`. Measured with a microphone on the Galaxy A26 (TESTS.md). |
| 1.3.3 | 2026-11-30 | **Hear the sounds** (Settings > General > Start): each cue with its meaning and its vibration, played through the same code as a record (each cue's vibration now lives with it in `Cue.buzz`, the alert in `AlertCue`); "Play a start, as in a record" (10 ticks, the dee-doo, ~4 s quiet, GO) and "Play the end" with a big caption per step; red warning for silent, vibrate, Do Not Disturb or volume 0, amber when the beeps or alerts are off; volume keys set the notification volume there; nothing plays during a recording. Settings text for *Start and stop beeps* describes the new sounds. No change to recording. |
| 1.3.4 | 2026-11-30 | **`synced/all_data.csv`**: everything recorded, in one file. Every value column of every synced device file side by side (`<file>_<column>`: Yost q / cA / cG and any other ticked channel, ring, phone accelerometer, gyroscope, orientation ...), written with `all_accel.csv` in one read of the synced files, values copied as written. `tools/make_all_data.py` writes it for older sessions; `check_session.py` checks it line by line. |

Ring firmware used: Stage H `RT12CR2_1.01.15` (Modal Ring repo). Each ring sample keeps the arrival time of its
own packet and the re-timing treats a Bluetooth pause as a gap only if the timeline shifts after it (1.1).
