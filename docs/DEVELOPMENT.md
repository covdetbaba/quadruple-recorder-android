# Quadruple Recorder: software design and rationale

Quadruple Recorder (named Triple Recorder up to version 1.3.5) consists of a phone application and a watch
application, both written in Kotlin. Besides the Kotlin standard library and the JetBrains Java Annotations
library on which that library depends, both use the Google Play services Wearable library 18.1.0, together with
the Google Play services and AndroidX libraries on which it depends (see
[THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)). The phone application is built with minSdk 29 and
targetSdk 34, and the watch application with minSdk 30 (Wear OS 3) and targetSdk 34. Both create their user
interface (UI) programmatically. Both carry the application ID `triple.recorder`, because the Wearable Data
Layer connects only applications with the same application ID and signing key. The Kotlin packages are
`triple.recorder` (phone), `triple.recorder.wear` (watch) and `triple.recorder.link` (the shared protocol).

## Source code organization

The repository contains two Gradle modules and one shared source folder:

- `app/`: the phone application. Its sources are in `app/src/main/java/triple/recorder/` and are listed in the
  table below.
- `wear/`: the watch application (Galaxy Watch, Wear OS 3 and later).
- `common/`: `common/src/main/java/triple/recorder/link/WatchLink.kt`, the protocol between the two
  applications. Both modules compile it from source as an additional source folder, so the two sides always
  use the same protocol. It uses no Android class, so its unit tests run on the personal computer (PC).

| Path | Content |
|---|---|
| `Contracts.kt` | `DeviceEngine` (the operations that every device type provides), `DeviceStatus`, `LiveSource`, `SessionContext`, `EngineReport`, and the types that an engine passes to the synchronizer (`SyncSource`, `ColSpec`, `ColMode`) |
| `Synchronizer.kt` | A step of saving, run when the synchronized files are switched on. It runs after every engine has finished, and before session.txt is written for the last time and the session is copied to Documents. It places the files of every engine on one uniform time grid that starts at sample 0 (`synced/`) |
| `History.kt` | The list of previous recordings (Recordings screen) |
| `Hub.kt` | The single coordinator: scanning, connection, recording, the start sequence, automatic stop, the stop sequence, session.txt, export to Documents, and the fetch of the recordings kept on the watch |
| `SoundsActivity.kt` | The screen Settings > Hear the sounds: every cue with its vibration, a complete start and end sequence in real time, and warnings when the phone would silence the cues (`SoundDemo` in this file contains only pure logic and is covered by unit tests. These warnings come from `SoundCheck` in `Cues.kt`: its function `problems` is pure and covered by unit tests, whereas `problemsNow` and `volumeText` read the current state of the phone.) |
| `Countdown.kt`, `Cues.kt` | The start countdown, and the start and stop sounds. Each cue is rendered as one clip of notes made of dual-tone multi-frequency (DTMF) pairs and is played as one AudioTrack on the notification stream. Its note lengths and gaps are therefore preserved even when the audio output wakes late |
| `Radio.kt` | The application-wide Bluetooth connection lock (Android fails parallel connection attempts with status 133) |
| `FieldService.kt` | The foreground service and the wake lock. On Android 14 and later, the service runs with the types connectedDevice and health when the Bluetooth permission is granted, and with the type health alone without it. On earlier versions it runs with the type connectedDevice. If this start fails, the service is started again without a type argument |
| `MainActivity.kt`, `SettingsActivity.kt`, `Ui.kt`, `Views.kt` | The screens of the UI. `UiLogic.kt` holds their pure logic, including the texts about the watch (`WatchHelp`) and the order of the Settings tabs |
| `yost/` | The TSS-3 protocol (`Tss3.kt`), onboard recording and validated download (`Recorder.kt`, `Download.kt`), the clock fit (`Clock.kt`), the engine (`YostEngine.kt`), and the settings with the option catalog (`YostSettings.kt`). Adapted from the TSS-3 Recorder application |
| `ring/` | The Colmi protocol, the held link (`Hold.kt`), the recording session and re-timing (`RingSession.kt`, `Retime.kt`), and the engine (`RingEngine.kt`). Adapted from Modal Ring 1.9 |
| `phone/` | A lock-free sample buffer, the writer thread, the comma-separated values (CSV) formats, timing statistics, rotation mathematics, and the engine |
| `watch/` | The Galaxy Watch on the phone side: the engine (`WatchEngine.kt`), the clock measurement and mapping (`WatchClock.kt`), the conversion of the watch file into CSV files and the lossless rule (`WatchConvert.kt`), the clock file and the record of a recording that the phone may still fetch (`WatchPending.kt`), the copy of a later fetch into Documents (`WatchDocuments.kt`), the settings (`WatchSettings.kt`), and the texts of the device card, Settings and info.txt (`WatchText.kt`) |
| `link/WatchLink.kt` (in `common/`) | The messages between the two applications, the watch's recording file (format TRW1) and the fetch of that file with its length and cyclic redundancy check (CRC-32) |
| `wear/` | The watch application: its single screen (`MainActivity.kt`), the foreground service (`RecorderService.kt`), the sensor recording (`SensorRecorder.kt`), the listener that answers while the application is closed (`LinkListenerService.kt`), the stored recordings (`Recordings.kt`), the rules of the Close button (`CloseRule.kt`), the notifications (`Notify.kt`), the sensor and status data (`WatchInfo.kt`), and the thinning of the chart points (`Chart.kt`) |
| `tools/` | `field_run.py` controls a recording over the Android Debug Bridge (adb) and verifies it. `make_all_data.py` writes `synced/all_data.csv` for sessions recorded before 1.3.4. `watch_adb.py` finds the wireless-debugging ports of the watch for the installation of the watch application. The folder also contains `check_session.py` and `ring_lag.py` |

Debug builds accept commands over adb (`Debug.kt`), for example
`adb shell am start -n triple.recorder/.MainActivity --es cmd record --es duration 60`. The command `set` also
accepts the watch keys `app.watch=0|1`, `watch.rate`, `watch.accel`, `watch.gyro`, `watch.orientation`,
`watch.acceluncal`, `watch.gyrouncal`, `watch.orient=game|rotation` and `watch.chart=accel|gyro|orientation`.
The application's own messages use the logcat tag `TRIPLE`. The Bluetooth link layers log under `RING` (ring
links) and `TSS3` (Yost links).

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
already in place. At Record, the Yost sensors set their clocks and start (about 2 s, high priority). Every Yost link
except the charted one is then closed, and only then does the ring stream start (`DeviceEngine.radioQuiet`). When a
watch takes part, the ring stream also waits for the watch: its start message and the clock measurement that follows
use Bluetooth as well. The watch counts as quiet when that measurement has ended, when its start has failed, or 15 s
after its start. At Stop, the ring, the phone and the watch are asked to stop first, and the ring and the phone
begin to finish. When a ring takes part, the watch begins to finish (stop confirmation, clock measurement, file
fetch) only after the ring has finished, or after at most 20 s. The Yost sensors are asked to stop only after the
watch has finished (see [Stop order with the watch](#stop-order-with-the-watch-measured-on-2026-12-03)). Without a
watch, they are asked to stop after the ring has finished, or after at most 20 s. The phone finishes in parallel.
The charted Yost sensor, whose link is still open, is stopped at once. The other Yost links are opened again one at
a time, and each sensor is then stopped, downloaded and held again. This sequence applies to the default settings.
When *Chart while recording* is off, every Yost link is closed at Record and opened again at Stop. When more Yost
sensors are chosen than *Links held at once* allows (16 by default), only the charted sensor is held, and the others
are started, stopped and downloaded in batches of that size.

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
- Watch: the whole file must arrive, that is, its length and CRC-32 must match the values that the watch
  computed. The file must end with its end record and hold every sample that this record announces. Every
  stream that the phone asked for must be in it, and every sample must become a row. Each stream is then checked
  by the phone's rule: an interval (rounded to 1 µs) longer than 1.8 times the median of that sensor is a gap,
  and skipped updates of the orientation are reported but not counted (`WatchVerdict.lossless`).

## Time base and clock synchronization

The session uses one reference clock, `SystemClock.elapsedRealtimeNanos()`. The time t = 0 is the start of the
recording (the Record press, or the end of the countdown). The Yost clocks are set to session time at Record.
Their offsets are measured in the manner of the Network Time Protocol (NTP), as the best of 5 round trips, after
the start and before the stop. The times are corrected linearly between these two measurements. The TSS-3's command
round trip over Bluetooth is about 84 ms even at high priority (the sensor's own relay). The stated
bound is therefore ±42 ms. The offsets measured at the start and the stop of a 64 s run agreed within -8 to +3 ms,
so the actual scatter is a few milliseconds. A tap test with the devices held together (`check_session.py --lag`)
gives the actual offset between devices. The watch clock is measured and mapped with the same classes
(`ClockSync`, `ClockFit`), as described in [Time mapping of the watch](#time-mapping-of-the-watch).

## Galaxy Watch

The fourth device type was added in version 1.4.0. A second application runs on the watch (module `wear/`).
The phone reaches it through the Wearable Data Layer of Google Play services. The watch application declares
the capability `triple_recorder_watch`, and the phone selects a reachable watch that has it (a nearby one first).
The watch records every sensor event into its own file, so a busy or interrupted Bluetooth link causes no loss of
samples. The phone only starts the watch, follows its status and fetches the file after Stop. The file is
converted into the same CSV files as the phone's own sensors, through the same writer (`PhoneRecorder`). Nothing
is held between recordings. While the main screen is visible, the phone asks the watch for its status every 2 s
and for chart points of one stream.

The sensors used on the tested Galaxy Watch7 are the accelerometer, the gyroscope and the orientation. The
orientation comes from the game rotation vector (the default, without compass) or from the rotation vector (with
compass). The uncalibrated accelerometer and gyroscope can be selected instead of the calibrated ones, and their
bias or drift estimate is then written in extra columns. The Galaxy Watch7 has no uncalibrated accelerometer,
and the maximum rate of each of its motion sensors is 100 Hz, so Settings offers 25, 50 and 100 Hz. A sensor
whose top rate is lower than the setting is asked for its top rate. Sensors with a hardware first-in, first-out
buffer (FIFO) are registered with a maximum report latency of 100 ms, so that the watch wakes less often.
Sensors without one deliver every event at once.

### Protocol

All numbers are big-endian, and strings are modified UTF-8. Every message begins with the protocol version
(`WatchLink.VERSION` = 1). A peer with another version is refused, and the texts say which application to
update. The messages are the following:

| Path | Direction | Content |
|---|---|---|
| `/rec/ping` | phone to watch | Version and a token (the phone's `elapsedRealtimeNanos()` at sending). The watch answers at once with `/rec/pong` |
| `/rec/pong` | watch to phone | The token, and the watch's `elapsedRealtimeNanos()` when the ping arrived and when the answer was sent |
| `/rec/status_get` | phone to watch | Empty. The watch answers with `/rec/status` |
| `/rec/start` | phone to watch | The session name, the streams (stream number, extra flag, Android sensor type, sampling period in µs), the maximum report latency, and the chart stream and chart rate |
| `/rec/stop` | phone to watch | The session name. The watch stops its sensors, closes its file and answers with `/rec/status` |
| `/rec/preview` | phone to watch | Chart points of one stream while no recording runs (stream -1: none), for a limited number of seconds |
| `/rec/done` | phone to watch | The session name. The phone has the file and has checked it, so the watch deletes its copy |
| `/rec/status` | watch to phone | The application version, model, Android version, battery, state (idle, recording, stopping, failed), session, last problem, the watch time, the sensors, the sample counts per stream, the stored recordings and the free storage. It is sent in answer to `/rec/status_get`, `/rec/start`, `/rec/stop` and `/rec/done`, when the state of the recording changes, and once a second while recording |
| `/rec/live` | watch to phone | Chart points of one stream, about every 200 ms while the phone requests them |
| `/rec/fetch/<session>` | channel opened by the phone | The fetch header, then the file, gzip-compressed (see below) |

The chart points are thinned on the watch to about 25 points per second. Before Record, the watch feeds the
chart from a separate listener at 50 Hz. During a recording, the chart shows the stream fixed in the start
message.

### Recording file and fetch

The watch writes one file per recording, `recordings/<session>.trw` in its application storage. The file
(format TRW1) begins with the magic number "TRW1" and a header. The header holds the version, the session, the
application version, the model, the Android version and the watch time at the start. For each stream, it also
holds the stream number, the extra flag, the sensor type, the sampling period, the report latency and the
sensor's description. Records with a one-byte tag follow:

- 0 to 15: a sample of that stream, with its time stamp (ns on the watch clock) and the stream's values
  (accelerometer and gyroscope 3, or 6 when uncalibrated, orientation 5: x, y, z, w and heading accuracy).
- 0x40 + stream: a change of the sensor's accuracy.
- 0x50 + stream: the clock check of the stream's first event (see
  [Time mapping of the watch](#time-mapping-of-the-watch)).
- 0x7F: the end record, with the watch time at the stop and the sample count of each stream.

A file without the end record (the watch application stopped during the recording) is still read up to its
last whole record. One high-priority thread on the watch receives every sensor event and alone writes the file.
The file is flushed about once a second. At Stop, the watch first drains the FIFOs and waits at most 1.5 s for
them. A recording is refused when the watch has less than 20 MB free.

At Stop, the phone sends `/rec/stop` again every 3 s until the watch reports the session as closed, for at most 20
s. After the stop clock measurement, it opens the channel `/rec/fetch/<session>`. The watch writes a fetch header
(magic "TRF1", a result code, and the length and CRC-32 of the uncompressed file) and then the file,
gzip-compressed. The result code is 0 when the file follows, 1 when the watch has no such recording and 2 when the
watch could not read it. A file that is still open is never sent. The watch answers with code 2 instead, so that the
phone tries again. A fetch of a file that is still recording means that the stop never arrived, so the watch stops
that recording first. The phone decompresses the file, computes its length and CRC-32 and compares both with
the header. It tries at most 3 times, 1 s apart. A watchdog closes the channel when no byte has been transferred
for 30 s.

The phone sends `/rec/done` only when the whole file has arrived, contains its end record with matching counts
and has been converted into rows without loss (`WatchVerdict.delivered`). The watch then deletes its copy, and
the phone deletes its own `watch.trw`. Otherwise the watch keeps its copy, and the phone keeps the fetched
file. The phone writes `raw/watch/accel.csv`, `gyro.csv`, `orientation.csv`, `info.txt` and `clock.txt`, and
`raw/watch/watch.trw` remains when the check did not pass.

### Time mapping of the watch

The watch stamps each sample with the sensor driver's time stamp on its own clock,
`SystemClock.elapsedRealtimeNanos()` of the watch. At the first event of each stream, the watch compares the
event time stamp with its own clock. When the two differ by more than 1 s, the sensor runs on another clock, and
the measured difference is added to every time stamp of that stream. This clock check is written into the file
and reported in `info.txt`.

The phone measures the offset between the two clocks with bursts of 20 pings (`ClockBurst`): one burst after the
watch reports that it records, and one after the stop. The tries start about 50 ms apart, and each waits at
most 1 s for its pong. A burst ends early after 5 consecutive unanswered attempts when no attempt has been
answered. For each try, the round trip is the phone's round trip minus the time the watch held the ping. The
watch time halfway between arrival and answer belongs to the phone time halfway through the round trip. Of each
burst, the try with the shortest round trip is kept, as a `ClockSync` (offset, session time, round trip). `ClockFit`
then maps every watch time linearly (offset and drift k) onto the session clock: session time =
(watch time - o1 + k m1) / (1 + k), with o1 the offset measured at session time m1. The phone writes this mapping
to `raw/watch/clock.txt` in a form that a program reads.

The stop measurement is not used when it lies less than 1 s after the start measurement, or when the offset
changed by more than the clock drift (1e-3 of the span) and the measurement error explain (a restarted clock).
With both measurements, the stated bound is ± half the larger of the two round trips. The interpolated offset
is a weighted mean of the two measured offsets, so its error stays within theirs at every moment of the
recording. The `info.txt` of the watch reports the drift together with its uncertainty, which is the mean of
the two round trips divided by the time between the measurements. It also states that a quartz clock drifts by
several tens of parts per million (ppm) and that a larger value therefore reflects measurement error rather than
the clock rate. It further states that, with a constant drift between the two measurements, the mapping remains
within the stated bound in both cases. With one measurement only, the offset is taken as constant. The stated
bound is then half its round trip at the moment of the measurement, plus 50 ppm of the time to the farthest
sample. Without any answered ping, a rough offset from the status messages (the message with the shortest
delay) is used. Its one-way delay is not measured, so `t_s` may be late by that delay, and the uncertainty is
not known. Without any measurement, the watch file is not converted into CSV files, and it stays on the watch.

In the recordings of 2026-12-03, the round trips were 38.7 to 68.5 ms, so half a round trip was 19 to 34 ms.
The drift measured in the second recording (60 s) was -11.2 ppm. The true error is expected to be much smaller than the
stated bound, but it has not yet been measured with shared motion. The command `check_session.py --lag` on a
recording in which the phone and the watch are tapped together measures it.

### The watch application

The watch application has one screen (`MainActivity`). Opening it starts `RecorderService`, a foreground
service of type health that keeps the process alive with the screen off, listens to the phone and records. On
Android 14 and later it is started with the type health. When that start is refused, it is started with the
type of the manifest. The phone's messages and channels arrive on the service's own thread, never on the main
thread, so a busy screen cannot delay a pong. Answers go to the node that asked, and the pushes (status and
chart points) go to the node of the last start or preview message. The screen shows the state ("Ready for the
phone", "Recording", "Stopping" or "Failed"), the streams with their rates and sample counts, the battery, the
time since the phone's last message and the recordings kept on the watch.

While recording, a partial wake lock keeps the processor awake, because a sleeping processor would hold back
the events of sensors with a FIFO and lose those of sensors without one. The lock has a timeout of 10 min, and
the recording renews it every minute, so the timeout does not limit the duration of a recording.

The listener `LinkListenerService` answers the phone while the application is closed. Google Play services
starts it for a message on a `/rec/` path. It answers a status request, a ping and a start with a status that
says "Open Quadruple Recorder on the watch." (state idle, or failed for a start), posts a notification that
opens the application on a tap, and tries to start `RecorderService`. Android 12 and later may forbid that start
from the background, so the user may still have to open the application. A `/rec/done` that arrives while the
application is closed deletes the copy. While `RecorderService` runs, the listener does nothing.

The Close button ends the service and the screen (`CloseRule`). It is off while a recording runs or stops, and
while a file is being sent. While the file of the last recording is still on the watch, a first tap only warns,
and a second tap within 5 s closes the application. After Close, the listener does not start the service again
until the user opens the application, because Android lets an application start a service from the background
for a few seconds and the phone asks every 2 s.

### Recordings kept on the watch

The watch keeps a recording until the phone has fetched it whole and confirmed it with `/rec/done`. It keeps
at most the 20 newest. A recording stays there when the fetch after Stop failed, when the watch application was
closed, or when the phone application was closed while the recording ran. When the main screen detects that the
watch is still recording a session that the phone application no longer tracks, it sends the watch a stop
request, and the file stays on the watch.

At Record, the phone writes a pending record of the recording outside the session folder
(`watch_pending/` in its application storage). The record holds the session name and folder, t0, the start
message and the clock measurements. It is written again after the start measurement and at the end of saving
while the watch keeps its copy, and it is deleted once the phone holds the recording or the watch no longer has
it. At most 60 records are kept.

Settings > Watch > **Fetch recordings kept on the watch** (`WatchEngine.fetchKept`) runs between recordings
only, and Record waits while it runs. The watch application must be open. Each recording is fetched and checked
with the code that the stop uses. When the phone has its pending record with a clock measurement, the CSV
files, `info.txt` and `clock.txt` go into `raw/watch/` of that session in Documents. The new `info.txt` keeps
what the one written at Stop said. Without such a record, the checked file itself (`watch.trw`) and a short
`info.txt` go into `Documents/<folder>/<session>_watch/`, without CSV files. Every file is read back from
Documents and compared by length and CRC-32. Only then does the watch receive `/rec/done`. The synchronized
files of the session are not rebuilt.

### Stop order with the watch (measured on 2026-12-03)

The second recording of 2026-12-03 (all four device types, 60 s) showed that the phone's Bluetooth link to
the watch drops while the 13 Yost sensors reconnect and download after Stop. The link is restored only after the
Yost links become idle, about 25 s after these links are released. In that recording, the watch file had
already arrived. The stop order was therefore changed. The watch is stopped together with the ring and the
phone, because its stop is one small message. Its finish (stop confirmation, stop clock measurement, file fetch,
conversion and `/rec/done`) runs before the Yost sensors are stopped and reconnected (`Hub.finishAll`). The Hub
waits at most 15 min for it. When the watch does not respond, the watch engine ends the attempt on its own, well
before that limit. The Yost sensors record into their own memory, so stopping them later only makes their files
longer. In the retest after the review fixes, the link again dropped during the Yost download, after the watch
file had arrived.

### Yost links held with the watch (measured on 2026-12-03)

A study of the watch link on the Galaxy A26 (`docs/TESTS.md`) found the cause of the drops. Every drop was a
classic Bluetooth supervision timeout, with Host Controller Interface (HCI) reason 0x08, at -37 to -46 dBm, and every
drop in the Bluetooth log happened while 14 Bluetooth Low Energy links were open: 13 Yost sensors and the ring.
The Yost firmware renegotiates any connection interval above 30 ms back to 30 ms (interval 24, latency 0,
supervision timeout 4 s) within about 4 s, and the TSS-3 has no setting for it. The low-power idle setting
therefore has no lasting effect, and downloads at balanced priority or 4 at a time did not keep the watch link
either. Android also keeps the paired ring's link when the ring is left out.

The code implements the rule as follows. `Hub.setUp` gives `YostEngine.watchTakesPart` the same test as Record
(`enabled(Kind.WATCH) && watch.active`). `YostEngine.connectJob` asks it once and keeps the answer in
`chartOnlyForWatch` until the next Connect or Disconnect. While it is true, the engine uses the existing path
for more sensors than links: only the chart's sensor is held, and the others are checked and released at
Connect, connected again at Record to start, and connected again at Stop to stop and download. The pools of
Connect, Record and Stop then run no more than `watchLinks` (12) sensors at once (`batchCap`). The chart's
held link is not counted, so with 13 sensors up to 13 Yost links can be open temporarily, as in the measured
runs with Links held at once = 12. With 12 at a time the watch link timed out during the download in 1 of 7
recordings (the longest download, 171 s), and with all 13 at once in 9 of 10 (Fisher exact test, p = 0.004).
After the save, the watch link remained connected in every chart-only recording. Two latches are kept from
Connect: `chartOnlyForWatch` (the watch took part, so the cap applies) and `watchIsTheReason` (no more sensors
than links, so the texts name the watch).
`notReady` skips the "all held" rule while the choice is kept, so switching the watch off after Connect does
not block Record. `start` logs a request to Disconnect and Connect when the watch was switched on or off after
Connect, and `info.txt` names the reason for the batch start. When a long press on a Yost chip cannot change
the chart before the next Connect, a message states this (`YostEngine.charts`). The cost is the start time of
the batch path, 26 to 34 s for 13 sensors instead of about 5 s.

When a watch that the application found earlier becomes unreachable, the application keeps it, and the watch
continues to take part. Record then does not start a recording and states the reason in a message. This
message states that the Bluetooth link is disconnected and that heavy Bluetooth traffic, such as the download from
13 Yost sensors after Stop, can interrupt it for one to two minutes. It offers three actions: wait until the
card shows "ready", press Disconnect and then Connect, or tap the watch to exclude it. A selected watch is
therefore not excluded without notice.

## Synchronized output

The engines write their files as recorded to `raw/<kind>/` and pass each CSV file to the synchronizer as a
`SyncSource`. A `SyncSource` names the file and its time column and assigns each column a `ColMode`: SIGNAL,
ANGLE_DEG / ANGLE_RAD, QUAT or NEAREST. The `accel` flag marks the columns that go into `all_accel.csv`. Yost
columns are identified by position because two channels can share a name. The watch files are read as the
phone's, with the labels `watch_accel`, `watch_gyro` and `watch_orientation`: `qw` to `qz` as QUAT, the angles in
degrees as ANGLE_DEG, `heading_accuracy_deg` as NEAREST and every other column as SIGNAL. The watch
accelerometer's `x_g`, `y_g` and `z_g` go into `all_accel.csv`. After every engine has finished,
`Synchronizer.run(sc, reports, marks, hz, log, warn, stopS)` performs the following steps (`stopS` is the
session time of the Stop request):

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
   source may have none there. Since version 1.4.0, when a watch takes part, the Yost sensors are stopped after
   the watch's file has been fetched, so their data end later than those of the other devices. A source that
   sets the last row more than 5 s before the median last sample is reported as a problem. When its data end
   no earlier than 1 s before the Stop request (`AT_STOP_S`), a line in the log replaces the problem, and the
   later data of the other devices remain only in `raw/`.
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
PC within a 48 MB heap. The largest single source was the phone, with 0.9 million rows.

The earlier version was verified on the 2026-11-27 20:38 recording (13 Yost + ring + phone, 45 s). It produced
17 files of 4528 rows each, sample 0 at session time 3.82 s, and no NaN. A build of 2026-11-27 that preceded the
1.3 release was verified on the phone with the 2026-11-27 23:17 recording (60 s, 13 Yost + ring + phone, two
marks). The session.txt of this recording reports the application as "Triple Recorder 1.2 (3)". The build
produced 18 files of 6040 rows each, with sample 0 at session time 3.848 s. Sample 0 was set by the ring (data
from 3.678 s + the 0.170 s kernel). The files contained no NaN, and both marks lay inside the files. The file
`all_data.csv`, added in 1.3.4, was first verified on the phone only with recordings of the phone alone (see
[TESTS.md](TESTS.md)). The second recording of 2026-12-03 (all four device types, 60 s) produced 22 files of
6011 rows, and its `all_data.csv` had 162 columns (see [TESTS.md](TESTS.md)).

## Build notes

- `-Xjvm-default=all`: interface default members are compiled as Java default methods. An incremental build once
  left a class without a new default member, which caused an AbstractMethodError on the phone. Release builds must
  therefore be clean builds.
- A stray double quote in the Windows PATH causes the Gradle test Java virtual machine (JVM) to fail. Remove it in
  the process environment (see [Building from source](../README.md#building-from-source) in the README).
- Signing: `keystore.properties` (template `keystore.properties.example`) names the key file in `keystore/`. Both
  are git-ignored. When `keystore.properties` names an existing key file, debug and release builds are signed
  with that same key. Without it, debug builds use the standard Android debug key and release builds are
  unsigned. The developer's own key keeps the name from its first build, `keystore/modalfield.jks`. The `wear`
  module reads the same file, so the phone application and the watch application are signed with the same key,
  as the Wearable Data Layer requires.
- `gradle.properties` sets `android.useAndroidX=true`, because the Wearable library depends on AndroidX
  libraries.
- The watch application is installed over adb on Wi-Fi. `tools/watch_adb.py` prints the pairing and connect
  ports of the watch (see [Download and installation](../README.md#download-and-installation) in the README).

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
| 1.4.0 | 2026-12-03 | The application is renamed **Quadruple Recorder** and adds a fourth device type, the **Samsung Galaxy Watch**, through a second application on the watch (module `wear/`, Wear OS 3 and later), the shared protocol (`common/`) and the phone engine (`watch/`). The watch records its accelerometer, gyroscope and orientation (25, 50 or 100 Hz) into its own memory, and the phone fetches the file after Stop with a length and CRC-32 check and maps its times with clock pings. New files: `raw/watch/` and `synced/watch_accel.csv`, `watch_gyro.csv` and `watch_orientation.csv`, with the watch columns in `all_accel.csv` and `all_data.csv`. New settings: the General switch *Galaxy Watch* and the Watch tab with **Fetch recordings kept on the watch**. The ring stream also waits for the watch's start, and the watch's file is fetched before the Yost sensors are stopped and reconnected. The application ID `triple.recorder`, the Kotlin packages and the log tag `TRIPLE` are unchanged, so 1.4.0 installs over 1.3.5 and keeps its settings. New installations save to `Documents/Quadruple_Recorder`. The Google Play services Wearable library and the AndroidX libraries on which it depends are new, and LICENSE and THIRD_PARTY_NOTICES.md cover them. `tools/watch_adb.py` is new. `check_session.py` checks the watch files. Its `--lag` estimate sets the first and last 0.5 s of the high-passed signal, where the moving-average baseline is biased, to zero, and it interpolates the correlation peak to a fraction of the 5 ms grid step. |
| 1.4.1 | 2026-12-04 | The texts of both applications follow the academic register of the documentation: help texts, messages, log lines, `info.txt` and `session.txt` lines and code comments. LICENSE has a new Section 7 on contributions, and **About** shows CONTRIBUTORS.md after the license (`AboutActivity`, `NoticesTest`). Apart from this display, a token comparison with 1.4.0 shows that only texts changed. Recording works as in 1.4.0. |
| 1.4.2 | 2026-12-05 | LICENSE names Jovdat Babazade and Furkan Luleci together as the Owners. Permission requests go to either of them, and results are cited as "Quadruple Recorder, J. Babazade and F. Luleci, 2026". CONTRIBUTORS.md names both owners. **About** shows the new copyright line and citation and a link to each owner (`AboutActivity`, `NoticesTest`). Recording works as in 1.4.0. |

The ring firmware in use is Stage H, `RT12CR2_1.01.15` (Modal Ring repository). Each ring sample keeps the arrival
time of its own packet, and the re-timing treats a Bluetooth pause longer than 1.3 s as a gap only if the timeline
is shifted later by more than 0.25 s after it or if the pause cannot be assessed (1.1).
