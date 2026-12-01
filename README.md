# Triple Recorder

A single Android app that records three kinds of devices with **one Record button**, all on one clock and at
100 Hz, for field tests in structural dynamics (modal identification of decks, calibration of human
motion):

- **13 Yost Labs TSS-3 IMUs** over Bluetooth LE. Each sensor records into its own memory while the test
  runs (the Bluetooth link cannot carry 13 live streams); the files are downloaded and checked after Stop.
- **The COLMI Ring 2** accelerometer, streamed live at 100 Hz (patched ring firmware 1.01.15, see below).
- **The phone's own sensors**: accelerometer, gyroscope and orientation (magnetometer optional).

Every file as recorded (`raw/`) has a `t_s` column counting seconds from the start of the recording (the
moment Record starts the devices, after the countdown when one is set), on the phone's clock, so the three
devices line up without any manual sync. The synchronized files (`synced/`) put every device on one grid:
sample k at t = k / rate from sample 0, the same instant in every file (at 100 Hz: sample 100 = 1.00 s), all
files the same length, a gap left empty rather than filled in. `synced/all_data.csv` holds everything that
was recorded in one file: every ticked channel of every device side by side on those rows (Yost q, cA, cG,
ring x/y/z, phone accelerometer, gyroscope and orientation ...). Three live charts (one Yost sensor at a time,
the ring, the phone) show that everything is running while the test is on.

Field-tool features: a **Mark** button (hammer taps, walk start / end: each mark gets its sample number in
the synchronized files), a start **countdown**, a **touch lock** for the pocket, **recording with the screen
locked** (and the screen shown over the lock screen), **light / dark theme**, a note per test, start and stop
beeps, a **Recordings** list with **ZIP** sharing, and every device setting.

<img src="docs/images/screen_ready.png" width="230" alt="Ready: 13 Yost sensors, the ring and the phone connected"> <img src="docs/images/screen_recording.png" width="230" alt="Recording: three live charts"> <img src="docs/images/screen_saved.png" width="230" alt="Saved: verdict per device type">

## Download

For people the author has given written permission to use the app (see [License](#license)): get
**`Triple_Recorder_<version>.apk`** from the [Releases](../../releases) page, open it on the phone and allow the
install. Android 10 or later with Bluetooth LE.

## Status (2026-11-28, version 1.3)

Version 1.3 on the Galaxy A26 with the full setup (13 Yost + ring + phone), 60 s with two marks: every device
lossless (13 x 6589 rows, ring 6096 samples 1..6096, phone no gaps); `synced/` 18 files, 6040 rows each from
sample 0 = 0.00 s, no empty values; both marks inside the files. Two independent review passes (39 and 9
findings) were fixed before release; 218 unit tests.

Earlier (1.1-1.2): four full-setup recordings with ring firmware
1.01.15 (2 x 120 s and 2 x 60 s, each pair back to back) were all lossless, and so was a 45 s check of the
renamed 1.2 build (start 4.2 s, 13 x 5059 rows, ring 4576 samples, 0 missed):

| Device | Result |
|---|---|
| Yost, 13 sensors | 12605 / 12545 / 6598 / 6515 rows each, no gaps, 100.00 Hz |
| Ring | 12094 / 12116 / 6096 / 6098 samples, sample numbers 1..N without a jump, 0 missed, one segment, link at 15 ms throughout |
| Phone | no gaps (498 Hz in the two 120 s runs at 500 Hz; 124.9 Hz in the two 60 s runs: 100 Hz was asked, but this phone's chip has no 100 Hz setting) |
| Start | every device recording 3.4-4.0 s after Record (6.3 s in the second 120 s run, before the Yost set-up after saving moved to the background) |

Every recording made while building it, with what each one taught, is in [docs/TESTS.md](docs/TESTS.md).

## How to use it (short)

1. Switch on the Yost sensors, put the ring on (off its charger), open the app.
2. **Scan**, then **Connect**: all chips turn "ready" (about 20 s for 13 sensors).
3. **Record** (optionally after a countdown): the phone starts at once, the Yost sensors set their clocks and
   start (~2 s), then the ring. Press **Mark** at each hammer tap.
4. **Stop**: the ring and the phone stop, the Yost sensors are reconnected one at a time and downloaded.
   The files go to `Documents/Triple_Recorder/<date_time>[_<test>_runNN]/` (`raw/`, `synced/`), with
   `session.txt` giving the verdict per device type.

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
| [colmi-ring-recorder-android](https://github.com/covdetbaba/colmi-ring-recorder-android) | Modal Ring: the ring-only app, and the ring firmware study and builders (Stage H: `firmware/stage_c.py --tick100 --keep-queue --stage-h`, docs/FIRMWARE.md) |
| [tss3-recorder-android](https://github.com/covdetbaba/tss3-recorder-android) | TSS-3 Recorder: the Yost-only app (record on sensor) and the TSS-3 Suite fixes for Windows |

The Yost and ring code here started from those two apps and was adapted (see DEVELOPMENT.md).

## Build

For people the author has given written permission (see [License](#license)). Cloning, building or running the
code needs that permission.

JDK 17 and the Android SDK (platform 34). `local.properties` holds `sdk.dir`; `keystore.properties` and
`keystore/` hold the signing key (git-ignored; template in `keystore.properties.example`). Without a key,
debug builds use the Android debug key and release builds are unsigned.

```powershell
.\gradlew.bat assembleRelease testDebugUnitTest
```

If the Windows PATH holds a stray double quote, Gradle's test JVM fails: run
`$env:Path = ($env:Path -replace '"','')` first. CI (GitHub Actions) builds both APKs and runs the
238 unit tests on every push.

Phone tests over USB need the debug APK (`.\gradlew.bat assembleDebug`), adb and Python 3 with numpy: `python tools/field_run.py 60` installs, scans, connects, records,
pulls the session to `phone_runs/` and checks every file; `python tools/check_session.py <folder> [--lag]`;
`python tools/ring_lag.py <ring accel.csv>`. For a recording made before 1.3.4, `python tools/make_all_data.py
<session folder>` writes its `synced/all_data.csv` (the same file the app now writes; Python 3 only).

Kotlin. No libraries beyond the Kotlin standard library (see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)).

## License

Copyright (c) 2026 Jovdat Babazade. All rights reserved. Proprietary: see [LICENSE](LICENSE).

The repository is public so that anyone can read and check the code. Forks on GitHub are allowed, as GitHub's
terms require. Nothing else is. Using, copying, changing, decompiling or sharing the code or the APK needs the
author's written permission. Public access to this repository or to an APK is not a license.

Data you record with a permitted copy belong to you. You may publish them, and results and methods sections based
on them, without further permission. Cite the app as "Triple Recorder, J. Babazade, 2026".

The app carries the Kotlin standard library and the small JetBrains annotations library it brings with it (both
JetBrains, Apache License 2.0). The Gradle wrapper files belong to the Gradle authors (Apache License 2.0). The
app, and the ring firmware it expects, were written from what these authors published about the devices. Their
work remains theirs, under their own licenses: Yost Labs Inc.
([3-Space Suite](https://github.com/YostLabs/3SpaceSuite-Python) and
[3-Space API](https://github.com/YostLabs/3SpacePythonPackage), MIT), Wesley Ellis
([colmi_r02_client](https://github.com/tahnok/colmi_r02_client), MIT), Edge Impulse Inc.
([example-data-collection-colmi-r02](https://github.com/edgeimpulse/example-data-collection-colmi-r02), Clear BSD),
Devan Metz ([colmi-r12-zwift](https://github.com/DevanMetz/colmi-r12-zwift), MIT) and atc1441
([ATC_RF03_Ring](https://github.com/atc1441/ATC_RF03_Ring), GPL v3.0). No code from them is copied. See
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
