# Triple Recorder: software design and rationale

The application is written in Kotlin. It uses no libraries beyond the Kotlin standard library and the JetBrains
Java Annotations library on which that library depends (see [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)). It
is built with minSdk 29 and targetSdk 34, creates its user interface (UI) programmatically, and uses the package
`triple.recorder`.

## Source code organization

| Path | Content |
|---|---|
| `Contracts.kt` | `DeviceEngine` (the operations that every device type provides), `DeviceStatus`, `LiveSource`, `SessionContext`, `EngineReport`, and the types that an engine passes to the synchronizer (`SyncSource`, `ColSpec`, `ColMode`) |
| `Synchronizer.kt` | A step of saving, run when the synchronized files are switched on. It runs after every engine has finished, and before session.txt is written for the last time and the session is copied to Documents. It places the files of every engine on one uniform time grid that starts at sample 0 (`synced/`) |
| `History.kt` | The list of previous recordings (Recordings screen) |
| `Hub.kt` | The single coordinator: scanning, connection, recording, the start sequence, automatic stop, the stop sequence, session.txt, and export to Documents |
| `SoundsActivity.kt` | The screen Settings > Hear the sounds: every cue with its vibration, a complete start and end sequence in real time, and warnings when the phone would silence the cues (`SoundDemo` in this file contains only pure logic and is covered by unit tests. These warnings come from `SoundCheck` in `Cues.kt`: its function `problems` is pure and covered by unit tests, whereas `problemsNow` and `volumeText` read the current state of the phone.) |
| `Countdown.kt`, `Cues.kt` | The start countdown, and the start and stop sounds. Each cue is rendered as one clip of notes made of dual-tone multi-frequency (DTMF) pairs and is played as one AudioTrack on the notification stream. Its note lengths and gaps are therefore preserved even when the audio output wakes late |
| `Radio.kt` | The application-wide Bluetooth connection lock (Android fails parallel connection attempts with status 133) |
| `FieldService.kt` | The foreground service and the wake lock. On Android 14 and later, the service runs with the types connectedDevice and health when the Bluetooth permission is granted, and with the type health alone without it. On earlier versions it runs with the type connectedDevice. If this start fails, the service is started again without a type argument |
| `MainActivity.kt`, `SettingsActivity.kt`, `Ui.kt`, `Views.kt` | The screens of the UI |
| `yost/` | The TSS-3 protocol (`Tss3.kt`), onboard recording and validated download (`Recorder.kt`, `Download.kt`), the clock fit (`Clock.kt`), the engine (`YostEngine.kt`), and the settings with the option catalog (`YostSettings.kt`). Adapted from the TSS-3 Recorder application |
| `ring/` | The Colmi protocol, the held link (`Hold.kt`), the recording session and re-timing (`RingSession.kt`, `Retime.kt`), and the engine (`RingEngine.kt`). Adapted from Modal Ring 1.9 |
| `phone/` | A lock-free sample buffer, the writer thread, the comma-separated values (CSV) formats, timing statistics, rotation mathematics, and the engine |
| `tools/` | `field_run.py` controls a recording over the Android Debug Bridge (adb) and verifies it. `make_all_data.py` writes `synced/all_data.csv` for sessions recorded before 1.3.4. The folder also contains `check_session.py` and `ring_lag.py` |

Debug builds accept commands over adb (`Debug.kt`), for example
`adb shell am start -n triple.recorder/.MainActivity --es cmd record --es duration 60`. The application's own
messages use the logcat tag `TRIPLE`. The Bluetooth link layers log under `RING` (ring links) and `TSS3` (Yost
links).

## Start and stop sequence and its rationale (measured on 2026-11-27 with the Galaxy A26)

The ring streams its samples at 100 Hz over Bluetooth and has a send queue of only about 2.5 s. Every other
Bluetooth activity competes with this stream for the phone's radio:

| Configuration during the ring stream | Ring result |
|---|---|
| No other link | Lossless, steady 100 samples/s |
| 13 Yost sensors switched on but not connected | Lossless |
| One Yost link polled 10 times per second for the live chart | Lossless |
| 13 Yost links held (balanced or low-power connection priority) | Stream starved, then stalled, with samples lost |
| 13 Yost sensors connected one by one during the stream (batch start, 34 s) | Backlog exceeded the queue, not lossless |

The application therefore holds the Yost links between recordings, which gives a fast start with the settings
already in place. At Record, the Yost sensors set their clocks and start (about 2 s, high priority). Every Yost
link except the charted one is then closed, and only then does the ring stream start (`DeviceEngine.radioQuiet`).
At Stop, the ring and the phone are asked to stop first, and both begin to finish. When a ring takes part, the
Yost sensors are asked to stop only after the ring has finished, or after at most 20 s. The phone finishes in
parallel. The charted Yost sensor, whose link is still open, is stopped at once. The other Yost links are opened
again one at a time, and each sensor is then stopped, downloaded and held again. This sequence applies to the
default settings. When *Chart while recording* is off, every Yost link is closed at Record and opened again at
Stop. When more Yost sensors are chosen than *Links held at once* allows (16 by default), only the charted
sensor is held, and the others are started, stopped and downloaded in batches of that size.

The ring runs firmware Stage H (1.01.15, 2026-11-27). Its builder and notes are in the Modal Ring repository
(docs/FIRMWARE.md). With firmware 1.01.13, the ring requested a link with a 120 ms connection interval and
latency 4 after 15 s without a command from the phone (its idle timer). Its sender also blocked for 20 ms after
every refused packet. The ring therefore never sent faster than it sampled, and a backlog never drained (two 30 s
runs lost 10 samples each). Stage H omits the link request while streaming and removes that blocking wait. The
connection interval therefore stays at 15 ms, and the ring catches up after a Bluetooth pause.

Ring timing in the application works as follows. Each sample keeps the arrival time of its own packet (a catch-up
burst was once assigned the time of its first packet). At Stop, the samples are re-timed on one straight line per
segment. This line represents the chip's clock, fitted to the least-delayed packets. A segment ends where the
sample numbers jump, or at an arrival pause longer than 1.3 s after which the timeline is shifted later by more
than 0.25 s (samples lost at the source). A segment also ends at a pause that cannot be assessed (fewer than 500
samples after it, which is 5 s at 100 Hz, or no timeline that can be fitted to the samples either before or after
it). A Bluetooth pause during which the samples are queued and sent afterwards is not a gap.

Yost onboard recording was lossless in every run (13 sensors x about 6400 rows, no gaps). It remained lossless
with one link polled during logging.

## Verification criteria for lossless acquisition

- Yost: every downloaded chunk is checked against the time stamp step and read again if it is damaged. A time
  stamp step longer than 1.5 times the interval counts as a gap. A sensor with no data, a sensor left out, or a
  sensor not downloaded counts as a loss.
- Ring: the checks cover the sample numbers (82-slot buffer), link drops, segments, and the arrival delay behind
  the fitted timeline. A segment boundary is a jump in the sample numbers, or an arrival pause longer than 1.3 s
  after which the timeline shifts later by more than 0.25 s or which cannot be assessed (see above). An arrival
  delay over 3.6 s (send queue 2.56 s + the 82-slot buffer 0.82 s + one tick) means that the queue overflowed.
- Phone: the checks use the driver time stamps. An interval longer than 1.8 times the median is a gap. Skipped
  updates of the orientation (the Android sensor fusion) are reported but not counted.

## Time base and clock synchronization

The session uses one reference clock, `SystemClock.elapsedRealtimeNanos()`. The time t = 0 is the start of the
recording (the Record press, or the end of the countdown). The Yost clocks are set to session time at Record.
Their offsets are measured in the manner of the Network Time Protocol (NTP), as the best of 5 round trips, after
the start and before the stop. The times are corrected linearly between these two measurements. The TSS-3's command
round trip over Bluetooth is about 84 ms even at high priority (the sensor's own relay). The stated
bound is therefore ±42 ms. The offsets measured at the start and the stop of a 64 s run agreed within -8 to +3 ms,
so the actual scatter is a few milliseconds. A tap test with the devices held together (`check_session.py --lag`)
gives the actual offset between devices.

## Synchronized output

The engines write their files as recorded to `raw/<kind>/` and pass each CSV file to the synchronizer as a
`SyncSource`. A `SyncSource` names the file and its time column and assigns each column a `ColMode`: SIGNAL,
ANGLE_DEG / ANGLE_RAD, QUAT or NEAREST. The `accel` flag marks the columns that go into `all_accel.csv`. Yost
columns are identified by position because two channels can share a name. After every engine has finished,
`Synchronizer.run(sc, reports, marks, hz, log, warn)` performs the following steps:

1. It reads the times of each file: the number of rows, the data span (minimum and maximum `t_s`) and the
   file's own rate (1 / median interval). A source slower than 5 Hz (a ring on stock firmware streams at about
   1 Hz) or a source with fewer than 2 readable rows is left out with a warning.
2. It sets the grid from the sources that cover the run. The grid starts at the largest value, over the sources
   that set the span, of a source's first sample plus its margin. It ends at the smallest value of a source's
   last sample minus its margin. The margin of a source is its kernel half-width plus one of its intervals.
   Sample k lies at start + k / rate. A source that starts more than 15 s after the median first sample, or ends
   more than 10 s before the median last sample, is partial. A partial source does not set the span, its file
   contains not-a-number (NaN) values outside its data, and a problem line names it with its span
   ("yost_YL-TSS-0715 ended 240.1 s early: NaN after sample 6012"). The normal stagger (the ring starting 3-4 s
   after the Yost sensors, and the phone and the ring stopping about 2 s before them) does not make a source
   partial. Sample 0 lies one margin after the first sample of the source that sets it (0.17 s for a 100 Hz
   source on the 100 Hz grid). Every source that sets the span therefore has data at sample 0, whereas a partial
   source may have none there.
3. It processes the sources one at a time. Each source is read into arrays of its exact size, resampled, and
   streamed row by row into its file. Values are held as floats, which is what the devices record. Doubles are
   used for NEAREST columns, which are copied exactly, and for values written with more digits than a float
   holds. The kernel is a Blackman-windowed sinc over ±16 samples of min(source rate, grid rate). On the 100 Hz
   grid it therefore has the same half-width of 0.16 s (a window of 0.32 s) for a 100, 125 or 500 Hz source. The
   cutoff is 0.9 times half of that rate. Each sample is weighted by its share of the time axis (half of its two
   intervals). This weighting is a first-order correction for uneven spacing, not an exact one. The time stamps
   are taken as the true sample times, and a sample that lies d seconds off its regular time leaves a local
   error of the order of 2*pi*f*d at frequency f. The timing irregularity measured on the 2026-11-27 23:17 run
   was as follows. The Yost steps scattered by 0.03-0.04 ms root mean square (rms). This was white time stamp
   noise on a steady clock (lag-1 step correlation -0.5). Rare single steps reached up to 0.9 ms. The phone
   showed 0.1 ms (a slow drift, not noise), and the ring was exact (fitted times). The resulting error was under
   0.5 % of a 20 Hz component on average. A row is computed only where the window is covered, that is, with a
   sample within 1.5 intervals of each window edge and no step over 1.5 intervals inside it. Otherwise the
   SIGNAL, ANGLE and QUAT values are NaN, so a gap is never bridged. Angles are unwrapped inside the window and
   wrapped back. The four quaternion components are made sign-continuous inside the window, normalized, and kept
   sign-continuous from row to row. NEAREST takes the nearest sample within the half-width, or NaN if there is
   none.
4. It writes each synced file with the columns `sample,t_s,...`. The `t_s` values are computed from integers, so
   sample 100 at 100 Hz is exactly 1.00. The values are written with a hand-written fixed-decimal formatter. It
   then writes `all_accel.csv` and `all_data.csv` (every value column of every synced file, named
   `<file>_<column>`) in a single pass. This pass reads the synced files back row by row and copies the values as
   written, so no number is parsed again (`merge`). The merge throws an exception if the files do not hold the
   same sample and time on every row. For older sessions, `tools/make_all_data.py` builds the same bytes, and
   `check_session.py` compares the application's file with it line by line. When at least one mark was made,
   `Synchronizer.run` also writes `markers.csv` (`in_synced` = 0 for a mark before sample 0 or after the last
   row, with a problem line). It always writes `info.txt`. The file `info.txt` lists the measured rate, data
   span, cutoff and NaN count of each source, the source that set sample 0, the source that set the last row,
   and the problems.
5. It writes into `synced.incomplete/` and renames this folder to `synced/` when every file is written. The
   function never throws an exception. A failure to write `all_data.csv` (an input/output error, for example on
   a full phone) removes only that file and adds a problem line, and every other synchronized file is still
   written and kept. On any other failure, including an out-of-memory condition, it deletes both folders, calls
   `warn` with the reason and returns null. Problems found while writing are passed to `warn` and to
   `Result.problems`. File names are unique per source, without regard to case. With two rings, the names are
   `ring_<folder>`, where the folder name carries the address digits.

Since this change, the ring's `t_s` is written with a resolution of 1 µs (6 decimals). When it was rounded to 1 ms,
it added up to ±0.5 ms of timing noise to the resampling (-27 dB relative to the signal at 25 Hz).

The amplitude response on the 100 Hz grid (`SynchronizerTest`) is 1.000 up to 35 Hz, 0.96 at 40 Hz and 0.50 at
45 Hz. It is the same for 100, 125 and 500 Hz sources. A 60 Hz component is removed from any source fast enough to
carry it. A sine resampled across gaps of 1, 4 and 100 samples is NaN wherever a missing sample lies in the window,
and it is within 1e-3 of its amplitude everywhere else. Memory use and computation time were assessed with 13 Yost
sensors x 30 min at 100 Hz plus the phone at 500 Hz (263 MB of CSV). These data were synchronized in 6 s on the
personal computer (PC) within a 48 MB heap. The largest single source was the phone, with 0.9 million rows.

The earlier version was verified on the 2026-11-27 20:38 recording (13 Yost + ring + phone, 45 s). It produced
17 files of 4528 rows each, sample 0 at session time 3.82 s, and no NaN. A build of 2026-11-27 that preceded the
1.3 release was verified on the phone with the 2026-11-27 23:17 recording (60 s, 13 Yost + ring + phone, two
marks). The session.txt of this recording reports the application as "Triple Recorder 1.2 (3)". The build
produced 18 files of 6040 rows each, with sample 0 at session time 3.848 s. Sample 0 was set by the ring (data
from 3.678 s + the 0.170 s kernel). The files contained no NaN, and both marks lay inside the files. The file
`all_data.csv`, added in 1.3.4, was verified on the phone only with recordings of the phone alone (see
[TESTS.md](TESTS.md)).

## Build notes

- `-Xjvm-default=all`: interface default members are compiled as Java default methods. An incremental build once
  left a class without a new default member, which caused an AbstractMethodError on the phone. Release builds must
  therefore be clean builds.
- A stray double quote in the Windows PATH causes the Gradle test Java virtual machine (JVM) to fail. Remove it in
  the process environment (see [Building from source](../README.md#building-from-source) in the README).
- Signing: `keystore.properties` (template `keystore.properties.example`) names the key file in `keystore/`. Both
  are git-ignored. When `keystore.properties` names an existing key file, debug and release builds are signed
  with that same key. Without it, debug builds use the standard Android debug key and release builds are
  unsigned. The developer's own key keeps the name from its first build, `keystore/modalfield.jks`.

## Version history

| Version | Date | Changes |
|---|---|---|
| 1.0 | 2026-11-27 | First build, named "Modal Field": one Record button for 13 Yost inertial measurement units (IMUs), the ring and the phone, three live charts, and all settings |
| 1.1 | 2026-11-27 | The Yost links are released while the ring streams (only the charted link is kept). The ring starts after the Yost start and stops first. A ring queue check was added, and review findings were fixed. The phone default is 100 Hz. The ring writes only the accelerometer file. A Yost sensor that Android refused (status 133) receives one additional connection round. After Stop, the Yost sensors are set up again in the background, starting 0.5 s after their files have been written |
| 1.2 | 2026-11-27 | Renamed **Triple Recorder** (package `triple.recorder`, files in `Documents/Triple_Recorder`, log tag `TRIPLE`). The new application ID allows installation next to an old "Modal Field", which can be removed |
| 1.3 | 2026-11-28 | **Synchronized files** (`synced/`: every device on one grid from sample 0, t = k / rate, never filled in across a gap). The files as recorded move to `raw/<kind>/`. New features: the **Mark** button (`raw/markers.csv`, written immediately), the start **countdown**, the **touch lock**, **show over the lock screen**, the **light / dark theme**, a note, start and stop beeps, the **Recordings** screen with **ZIP** sharing, and **About and license**. A proprietary LICENSE was added. The findings of two review passes (39 + 9) were fixed |
| 1.3.1 | 2026-11-29 | The repository was made public, for reading only. LICENSE Section 2 permits reading and GitHub forks only. Section 5 states that recorded data, and results based on them, may be published without further permission. Section 6 covers the related work of Yost Labs, Wesley Ellis, Edge Impulse, Devan Metz and atc1441 (named and kept in every copy) and the Apache-licensed code (the Kotlin standard library, the JetBrains annotations on which it depends, the Gradle wrapper). THIRD_PARTY_NOTICES.md quotes the MIT, Clear BSD and Apache texts. The About screen states this. Continuous integration (CI) no longer keeps the debug Android application package (APK). Recording is unchanged. |
| 1.3.2 | 2026-11-30 | The start and stop sounds are distinguishable by ear (`Cues.kt`). Up to 1.3.1, every cue was the same PROP_BEEP chirp of about 35 ms (Android plays the shorter of the requested and the defined length), so only the vibration differed. The cues are now as follows. The countdown tick is one short beep (0.12 s, 697 + 1209 Hz). The end of the countdown is a falling "dee-doo" (0.1 s at 941 + 1633 Hz, 0.2 s at 697 + 1209 Hz). Go is one long high beep (0.8 s, 941 + 1633 Hz). Stop is two beeps (0.18 s, 0.18 s apart). Each cue is one rendered clip at the full notification volume (previously 90 %). Separately timed ToneGenerator notes had run together at Stop, because after a few seconds of silence the first note started about 0.14 s late. A cue never runs into the preceding one: it waits until 0.25 s after that cue ends. Alerts and every vibration are unchanged. This version also adds the debug command `cue`. The sounds were measured with a microphone on the Galaxy A26 (TESTS.md). |
| 1.3.3 | 2026-11-30 | **Hear the sounds** (Settings > General > Start) presents each cue with its meaning and its vibration, played through the same code as during a recording. The vibration of each cue is now defined together with the cue in `Cue.buzz`, and the alert in `AlertCue`. "Play a start, as in a record" (10 ticks, the dee-doo, about 4 s of silence, GO) and "Play the end" show a large caption for each step. A red warning appears for silent mode, vibrate mode, Do Not Disturb or volume 0, and an amber warning appears when the beeps or alerts are off. On this screen, the volume keys set the notification volume, and the demonstration plays nothing while a recording is running. The Settings text for *Start and stop beeps* describes the new sounds. Recording is unchanged. |
| 1.3.4 | 2026-11-30 | **`synced/all_data.csv`** places every value column of every synced device file side by side in one file (`<file>_<column>`: Yost q / cA / cG and any other ticked channel, the ring x, y, z and magnitude, and the phone accelerometer, gyroscope and orientation, among others). Data that exist only in `raw/`, such as the Yost time stamp and the ring's check files, are not included. It is written together with `all_accel.csv` in one read of the synced files, and the values are copied as written. `tools/make_all_data.py` writes it for older sessions, and `check_session.py` checks it line by line. |
| 1.3.5 | 2026-12-02 | Corrected in-app texts. Each corrected text now states what the code does. They are the `info.txt` of `synced/` (how sample 0 is set, the rule for a device that starts late or ends early, the cut of the files in `raw/yost/` when they were written, and the data that only `raw/` holds), the Settings help of *Synchronized files*, *Beep and vibrate* and *Start and stop beeps*, the message for a ZIP that was ready while the application was away, the messages on when a recording left in the application's storage is copied to Documents, and the rule for a ring pause in the ring's `info.txt` (a count of 500 samples, not 5 s). Comments in the code were corrected in the same way. A token comparison shows that the code of every changed file is unchanged. The README and the documentation were rewritten in an academic register and checked against the code. Recording is unchanged. |

The ring firmware in use is Stage H, `RT12CR2_1.01.15` (Modal Ring repository). Each ring sample keeps the arrival
time of its own packet, and the re-timing treats a Bluetooth pause longer than 1.3 s as a gap only if the timeline
is shifted later by more than 0.25 s after it or if the pause cannot be assessed (1.1).
