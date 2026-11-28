# Triple Recorder

One Android app that records three kinds of devices with **one Record button**, all on one clock and at
100 Hz, for field tests in structural dynamics (modal identification of decks, calibration of human
motion):

- **13 Yost Labs TSS-3 IMUs** over Bluetooth LE. Each sensor records into its own memory while the test
  runs (the Bluetooth link cannot carry 13 live streams); the files are downloaded and checked after Stop.
- **The COLMI Ring 2** accelerometer, streamed live at 100 Hz (patched ring firmware 1.01.15, see below).
- **The phone's own sensors**: accelerometer, gyroscope and orientation (magnetometer optional).

Every file's `t_s` column counts seconds from the moment Record was pressed, on the phone's clock, so the
three devices line up without any manual sync. Three live charts (one Yost sensor at a time, the ring,
the phone) show that everything is running while the test is on.

<img src="docs/images/screen_ready.png" width="230" alt="Ready: 13 Yost sensors, the ring and the phone"> <img src="docs/images/screen_recording.png" width="230" alt="Recording: three live charts"> <img src="docs/images/screen_saved.png" width="230" alt="Saved: verdict per device type">

## Download

Get **`Triple_Recorder_<version>.apk`** from the [Releases](../../releases) page, open it on the phone and
allow the install. Android 10 or later with Bluetooth LE.

## Status (2026-11-27)

Tested on a Samsung Galaxy A26 (Android 16) with the full setup. The last four recordings (2 x 120 s and
2 x 60 s, each pair back to back) were all lossless:

| Device | Result |
|---|---|
| Yost, 13 sensors | 12605 / 12545 / 6598 / 6515 rows each, no gaps, 100.00 Hz |
| Ring | 12094 / 12116 / 6096 / 6098 samples, sample numbers 1..N without a jump, 0 missed, one segment, link at 15 ms throughout |
| Phone | no gaps (asked 100 Hz; this phone's chip runs 125 Hz, it has no 100 Hz setting) |
| Start | every device recording 3.4-4.0 s after Record |

Every recording made while building it, with what each one taught, is in [docs/TESTS.md](docs/TESTS.md).

## How to use it (short)

1. Switch on the Yost sensors, put the ring on (off its charger), open the app.
2. **Scan**, then **Connect**: all chips turn "ready" (about 20 s for 13 sensors).
3. **Record**: the phone starts at once, the Yost sensors set their clocks and start (~2 s), then the ring.
4. **Stop**: the ring and the phone stop, the Yost sensors are reconnected one at a time and downloaded.
   The files go to `Documents/Triple_Recorder/<date_time>[_<test>_runNN]/`, with `session.txt` giving the
   verdict per device type.

The full guide: [docs/USER_GUIDE.md](docs/USER_GUIDE.md). Settings cover every option of each device
(Yost logging rate, channels and all sensor settings; ring rate; phone sensors and rate).

## Why it works the way it does

Measured on the phone, the ring's 100 Hz stream loses samples whenever many other Bluetooth links are busy.
So the Yost links are held only between recordings: at Record they are started in ~2 s and let go (except
the charted one) before the ring streams, and at Stop the ring stops before they are reconnected. The ring
firmware also had to change (Stage H, 1.01.15): it no longer asks for a slow link while streaming, and its
sender catches up after a Bluetooth pause. Design, timing and every check that makes "lossless" mean
something: [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md).

## Related projects (same author)

| Project | What |
|---|---|
| [colmi-ring-recorder-android](https://github.com/covdetbaba/colmi-ring-recorder-android) (private) | Modal Ring: the ring-only app, and the ring firmware study and builders (Stage H: `firmware/stage_c.py --tick100 --keep-queue --stage-h`, docs/FIRMWARE.md) |
| [tss3-recorder-android](https://github.com/covdetbaba/tss3-recorder-android) | TSS-3 Recorder: the Yost-only app (record on sensor) and the TSS-3 Suite fixes for Windows |

The Yost and ring code here started from those two apps and was adapted (see DEVELOPMENT.md).

## Build

JDK 17 and the Android SDK (platform 34). `local.properties` holds `sdk.dir`; `keystore.properties` and
`keystore/` hold the signing key (git-ignored; template in `keystore.properties.example`). Without a key,
debug builds use the Android debug key and release builds are unsigned.

```powershell
.\gradlew.bat assembleRelease testDebugUnitTest
```

On the development PC the PATH has a stray quote that breaks Gradle's test JVM: run
`$env:Path = ($env:Path -replace '"','')` first. CI (GitHub Actions) builds both APKs and runs the
129 unit tests on every push.

Phone tests over USB (debug build): `python tools/field_run.py 60` installs, scans, connects, records,
pulls the session to `phone_runs/` and checks every file; `python tools/check_session.py <folder> [--lag]`;
`python tools/ring_lag.py <ring accel.csv>`.

All rights reserved (no license is granted). Kotlin, no third-party libraries.
