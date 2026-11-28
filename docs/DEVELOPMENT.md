# Triple Recorder: how it is built and why

Kotlin, no third-party libraries, minSdk 29, targetSdk 34, programmatic UI. Package `triple.recorder`.

## Layout

| Path | What |
|---|---|
| `Contracts.kt` | `DeviceEngine` (what every device type offers), `DeviceStatus`, `LiveSource`, `SessionContext`, `EngineReport`, and what an engine hands the synchronizer (`SyncSource`, `ColSpec`, `ColMode`) |
| `Synchronizer.kt` | after the save: every engine's files onto one grid from sample 0 (`synced/`) |
| `History.kt` | the list of past recordings (Recordings screen) |
| `Hub.kt` | the one coordinator: scan, connect, record, the start order, auto-stop, stop order, session.txt, export to Documents |
| `Radio.kt` | the app-wide Bluetooth connect lock (Android fails parallel connects with status 133) |
| `FieldService.kt` | foreground service (connectedDevice, or health without the Bluetooth permission) and the wake lock |
| `MainActivity.kt`, `SettingsActivity.kt`, `Ui.kt`, `Views.kt` | the screens |
| `yost/` | TSS-3 protocol (`Tss3.kt`), onboard recording and validated download (`Recorder.kt`, `Download.kt`), clock fit (`Clock.kt`), the engine (`YostEngine.kt`), settings and the option catalog (`YostSettings.kt`). From the TSS-3 Recorder app, adapted |
| `ring/` | Colmi protocol, held link (`Hold.kt`), recording session and re-timing (`RingSession.kt`, `Retime.kt`), the engine (`RingEngine.kt`). From Modal Ring 1.9, adapted |
| `phone/` | lock-free sample buffer, writer thread, CSV formats, timing statistics, rotation math, the engine |
| `tools/` | `field_run.py` (drives a recording over adb and checks it), `check_session.py`, `ring_lag.py` |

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

One clock: `SystemClock.elapsedRealtimeNanos()`; t = 0 is the Record press. Yost clocks are set to session
time at Record and measured NTP-style (best of 5 round trips) after the start and before the stop; times
are corrected linearly between the two. The TSS-3's command round trip over Bluetooth is about 84 ms even
at high priority (the sensor's own relay), so the stated bound is +-42 ms; the offsets measured at start
and stop of a 64 s run agreed within -8..+3 ms, so the real scatter is a few ms. A tap test with the
devices held together (`check_session.py --lag`) gives the actual cross-device offset.

## Synchronized output

Engines write their files as recorded to `raw/<kind>/` and hand each CSV to the synchronizer as a
`SyncSource` (file, time column, and per column a `ColMode`: SIGNAL, ANGLE_DEG / ANGLE_RAD, QUAT, NEAREST;
`accel` marks the columns that go into `all_accel.csv`; Yost columns are taken by position because two
channels can share a name). After every engine finished, `Synchronizer.run`:

1. reads each file's span (min and max `t_s`) and its own rate (1 / median interval);
2. sets the grid: start = the latest first sample + 17 input samples of the slowest source (the kernel is
   full there), end = the earliest last sample - the same margin; sample k at start + k / rate;
3. per source, one at a time: windowed sinc (Blackman, +-16 input samples, cutoff 0.9 x the lower Nyquist
   rate, weights normalized), evaluated over the real sample times, so uneven timing and different rates
   are handled the same way. Angles are unwrapped first and wrapped back; the four quaternion parts are
   made sign-continuous, resampled and normalized; NEAREST takes the closest sample; a window with no
   sample (a gap) gives NaN;
4. writes `sample,t_s,...` (t_s from integers, so sample 100 at 100 Hz is exactly 1.00; values with a
   hand-written fixed-decimal formatter), then `all_accel.csv` by reading the synced files back row by row
   (memory stays at one source), `markers.csv` and `info.txt`.

Response (100 Hz grid): 1.000 to 35 Hz, 0.96 at 40 Hz, 0.5 at 45 Hz, for 100 Hz and 125 Hz sources alike
(`SynchronizerTest`). Checked on the 2026-11-27 20:38 recording (13 Yost + ring + phone, 45 s): 17 files,
4528 rows each, sample 0 at session time 3.82 s, no NaN.

## Build notes

- `-Xjvm-default=all`: interface defaults are Java default methods (an incremental build once left a class
  without a new default member: AbstractMethodError on the phone). Make release builds clean.
- This PC's PATH has a stray quote that breaks Gradle's test JVM: strip it in the process (README).
- Signing: `keystore.properties` (template `keystore.properties.example`) names the key file in `keystore/` (both git-ignored); same key for debug and release. The developer's own key keeps its first-build name, `keystore/modalfield.jks`.

## Versions

| Version | Date | What |
|---|---|---|
| 1.0 | 2026-11-27 | First build, named "Modal Field": one Record button for 13 Yost IMUs, the ring and the phone; three live charts; all settings |
| 1.1 | 2026-11-27 | Yost links let go while the ring streams (only the charted one kept), ring started after the Yost start and stopped first; ring queue check; review fixes; phone 100 Hz default; ring accelerometer file only; one more connect round for a Yost sensor Android refused (status 133); Yost set up again in the background after saving |
| 1.2 | 2026-11-27 | Renamed **Triple Recorder** (package `triple.recorder`, files in `Documents/Triple_Recorder`, log tag `TRIPLE`); a new app id, so it installs next to an old "Modal Field" (which can be removed) |

Ring firmware used: Stage H `RT12CR2_1.01.15` (Modal Ring repo). Each ring sample keeps the arrival time of its
own packet and the re-timing treats a Bluetooth pause as a gap only if the timeline shifts after it (1.1).
