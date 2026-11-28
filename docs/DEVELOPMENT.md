# Modal Field: how it is built and why

Kotlin, no third-party libraries, minSdk 29, targetSdk 34, programmatic UI. Package `modal.field`.

## Layout

| Path | What |
|---|---|
| `Contracts.kt` | `DeviceEngine` (what every device type offers), `DeviceStatus`, `LiveSource`, `SessionContext`, `EngineReport` |
| `Hub.kt` | the one coordinator: scan, connect, record, the start order, auto-stop, stop order, session.txt, export to Documents |
| `Radio.kt` | the app-wide Bluetooth connect lock (Android fails parallel connects with status 133) |
| `FieldService.kt` | foreground service (connectedDevice, or health without the Bluetooth permission) and the wake lock |
| `MainActivity.kt`, `SettingsActivity.kt`, `Ui.kt`, `Views.kt` | the screens |
| `yost/` | TSS-3 protocol (`Tss3.kt`), onboard recording and validated download (`Recorder.kt`, `Download.kt`), clock fit (`Clock.kt`), the engine (`YostEngine.kt`), settings and the option catalog (`YostSettings.kt`). From the TSS-3 Recorder app, adapted |
| `ring/` | Colmi protocol, held link (`Hold.kt`), recording session and re-timing (`RingSession.kt`, `Retime.kt`), the engine (`RingEngine.kt`). From Modal Ring 1.9, adapted |
| `phone/` | lock-free sample buffer, writer thread, CSV formats, timing statistics, rotation math, the engine |
| `tools/` | `field_run.py` (drives a recording over adb and checks it), `check_session.py`, `ring_lag.py` |

Debug builds take commands over adb (`Debug.kt`), e.g.
`adb shell am start -n modal.field/.MainActivity --es cmd record --es duration 60`; logcat tag `FIELD`.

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

Still open (ring firmware): about 15 s into its stream the ring asks for a 120 ms / latency 4 link. The app
asks for 15 ms again at once, but the switch takes 0.5-4 s. The ring's sender manages only ~50 packets/s
(one retry every 20 ms), barely more than it produces, so a backlog never drains: two later 30 s runs lost
10 samples each ("queue overflowed"); the 60 s run before them did not. A firmware change (no slow-link
request, faster sender) would remove it.

Yost onboard recording was lossless in every run (13 sensors x ~6400 rows, no gaps), also with one link
polled during logging.

## Checks that make "lossless" mean something

- Yost: every downloaded chunk is checked against the timestamp step and re-read if damaged; a timestamp
  step over 1.5x the interval counts as a gap; a sensor with no data, left out or not downloaded is a loss.
- Ring: sample numbers (82-slot buffer), link drops, segments (arrival pauses over 1.3 s), and the arrival
  delay behind the fitted timeline: over the queue's ~2.4 s means the queue overflowed (a lost lap leaves
  no jump in the sample numbers).
- Phone: driver timestamps; an interval over 1.8x the median is a gap. Orientation (Android's fusion)
  skips are reported, not counted.

## Clock

One clock: `SystemClock.elapsedRealtimeNanos()`; t = 0 is the Record press. Yost clocks are set to session
time at Record and measured NTP-style (best of 5 round trips) after the start and before the stop; times
are corrected linearly between the two. The TSS-3's command round trip over Bluetooth is about 84 ms even
at high priority (the sensor's own relay), so the stated bound is +-42 ms; the offsets measured at start
and stop of a 64 s run agreed within -8..+3 ms, so the real scatter is a few ms. A tap test with the
devices held together (`check_session.py --lag`) gives the actual cross-device offset.

## Build notes

- `-Xjvm-default=all`: interface defaults are Java default methods (an incremental build once left a class
  without a new default member: AbstractMethodError on the phone). Make release builds clean.
- This PC's PATH has a stray quote that breaks Gradle's test JVM: strip it in the process (README).
- Signing: `keystore.properties` + `keystore/modalfield.jks` (git-ignored); same key for debug and release.
