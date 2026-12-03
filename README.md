# Triple Recorder

Triple Recorder is a single Android application that records three types of devices with **one Record
button**, on one common clock and at 100 Hz. It is intended for field tests in structural dynamics (modal
identification of decks, calibration of human motion). The three device types are the following:

- **13 Yost Labs TSS-3 inertial measurement units (IMUs)**, connected over Bluetooth Low Energy (BLE). Each
  sensor records into its own memory while the test runs, because the Bluetooth link cannot carry 13 live
  streams. The files are downloaded and verified after Stop.
- **The COLMI Ring 2** accelerometer, streamed live at 100 Hz (with the patched ring firmware 1.01.15,
  described below).
- **The phone's own sensors**: accelerometer, gyroscope and orientation (the magnetometer is optional).

Every comma-separated values (CSV) file in its recorded form (`raw/`) has a `t_s` column counting seconds from
the start of the recording, on the phone's clock. The start of the recording is the moment at which Record
starts the devices, which comes after the countdown when one is set. The three devices are therefore aligned in
time without any manual synchronization. The synchronized files (`synced/`) place every device on one uniform
time grid. Sample k lies at t = k / rate from sample 0 and refers to the same instant in every file (at 100 Hz,
sample 100 corresponds to 1.00 s). The synchronized device files, `all_accel.csv` and `all_data.csv` all have
the same number of rows. A grid point at which a device's samples do not cover the resampling window (because
of a gap, or because it lies before or after that device's data) holds the value NaN (not a number) and is
never filled in. Integer-valued columns are the exception: they take the nearest sample when one lies within
the half-width of the resampling filter. The file `synced/all_data.csv` places every column of every
synchronized device file side by side on the rows of the same time grid. These columns are every selected Yost
channel except the time stamp, the ring x, y and z acceleration and its magnitude, and every value column of
the phone files. Examples are the Yost orientation quaternion (q), corrected acceleration (cA) and corrected
angular rate (cG), the ring x/y/z acceleration, and the phone accelerometer, gyroscope and orientation. The
actual sample times (`t_s`) of each device, the Yost time stamp and the optional ring files `optical.csv` and
`packets.csv` remain only in `raw/`. The same holds for the other columns of the ring's `accel.csv`: wall-clock
times, tilt angles, stillness flag, raw counts, link, sample and slot numbers, and arrival times. During a test,
three live charts (one Yost sensor at a time, the ring and the phone) show that all devices are running.

The application provides several features for field use. A **Mark** button registers events such as hammer
taps and the start or end of a walk, and each mark receives its sample number in the synchronized files.
Further features are a start **countdown**, a **touch lock** for use in a pocket, and **recording with the
screen locked** (with the screen shown over the lock screen). The application also offers a **light / dark
theme**, a note per test, start and stop beeps, a **Recordings** screen with **ZIP** sharing, and access to
every device setting.

<img src="docs/images/screen_ready.png" width="230" alt="Ready: 13 Yost sensors, the ring and the phone connected"> <img src="docs/images/screen_recording.png" width="230" alt="Recording: three live charts"> <img src="docs/images/screen_saved.png" width="230" alt="Saved: verdict per device type">

## Download and installation

This section applies only to persons whom the author has given written permission to use the application
(see [License](#license)). Download the Android application package (APK) **`Triple_Recorder_<version>.apk`**
from the [Releases](../../releases) page, open it on the phone and allow the installation. The application
requires Android 10 or later with BLE.

## Validation status (2026-11-28, version 1.3)

A release candidate of version 1.3 was tested on the Galaxy A26 with the full setup (13 Yost sensors, the ring
and the phone) in a 60 s recording with two marks. The candidate contained the fixes of the first review pass
but not those of the second. Its session.txt file identifies the build as "Triple Recorder 1.2 (3)". The
acquisition was lossless for every device: 13 x 6589 rows for the Yost sensors, 6096 ring samples numbered 1 to
6096, and no gaps in the phone data. The `synced/` folder held 18 files of 6040 rows each, starting at
sample 0 = 0.00 s, with no empty values. Both marks lay inside the files. The final code of version 1.3
(identified as "Triple Recorder 1.3 (4)") was tested in a 40 s recording, which was also lossless:
13 x 4548 rows for the Yost sensors, 4078 ring samples, and 18 synchronized files of 4031 rows each. The
findings of two independent review passes (39 and 9 findings) were fixed before release. The version had 218
unit tests.

Development builds that preceded version 1.1 (their session.txt files identify the build as
"Modal Field 1.0 (1)") were tested in four full-setup recordings with ring firmware 1.01.15 (2 x 120 s and
2 x 60 s, each pair recorded back to back). All four recordings were lossless. A 45 s verification recording
of the renamed 1.2 build was also lossless (start at 4.2 s, 13 x 5059 rows, 4576 ring samples, 0 missed). The
results of the four recordings were as follows:

| Device | Result |
|---|---|
| Yost, 13 sensors | 12605 / 12545 / 6598 / 6515 rows per sensor, no gaps, 100.00 Hz |
| Ring | 12094 / 12116 / 6096 / 6098 samples, sample numbers 1 to N without a jump, 0 missed, one segment, connection interval held at 15 ms throughout |
| Phone | No gaps. The rate was 498 Hz in the two 120 s runs at 500 Hz and 124.9 Hz in the two 60 s runs. In the latter, 100 Hz was requested, but the sensor chip of this phone has no 100 Hz setting. |
| Start | Every device was recording 3.4-4.0 s after Record (6.3 s in the second 120 s run, measured before the renewed set-up of the Yost sensors after Stop was moved to the background). |

Every recording made during development, together with what was learned from each, is documented in
[docs/TESTS.md](docs/TESTS.md).

## Operating procedure (summary)

1. Switch on the Yost sensors, put on the ring (removed from its charger) and open the application.
2. Press **Scan**, then **Connect**. All device status chips on the screen then show "ready", which takes
   about 20 s for 13 sensors.
3. Press **Record** (optionally after a countdown). The phone starts immediately. The Yost sensors then set
   their clocks and start (about 2 s), followed by the ring. Press **Mark** at each hammer tap.
4. Press **Stop**. The ring and the phone stop first. The Yost sensors are then stopped, those with a released
   link after being reconnected one at a time, and all of them are downloaded. The files are saved to
   `Documents/Triple_Recorder/<date_time>[_<test>_runNN]/` (`raw/`, `synced/`), and `session.txt` gives the
   verdict per device type.

The complete operating instructions are given in [docs/USER_GUIDE.md](docs/USER_GUIDE.md). The settings cover
every option of each device: the Yost logging rate, channels and all sensor settings, the ring sampling rate,
and the phone sensors and their rate.

## Design rationale

Measurements on the phone showed that the ring's 100 Hz stream loses samples whenever many other Bluetooth
links are active. The Yost links are therefore held only between recordings. At Record, the Yost sensors are
started within about 2 s and their links are released (except the link of the charted sensor) before the ring
begins to stream. At Stop, the Yost sensors are reconnected only after the ring has finished, or after at most
20 s. The ring firmware also had to be modified (Stage H, 1.01.15). It no longer requests a slow link while
streaming, and its sender catches up after a Bluetooth pause. The design, the timing and every check that
gives the term "lossless" a defined meaning are described in [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md).

## Related software by the same author

| Project | Description |
|---|---|
| [modal-ring-android](https://github.com/covdetbaba/modal-ring-android) | Modal Ring: the ring-only application, together with the ring firmware study and the firmware builders (Stage H: `firmware/stage_c.py --tick100 --keep-queue --stage-h`, docs/FIRMWARE.md) |
| [tss3-recorder-android](https://github.com/covdetbaba/tss3-recorder-android) | TSS-3 Recorder: the Yost-only application (record-on-sensor mode) and the fixes to the TSS-3 Suite for Windows |

The Yost and ring code in this repository was derived from these two applications and adapted (see
[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)).

## Building from source

This section applies only to persons whom the author has given written permission (see [License](#license)).
Cloning, building or running the code requires that permission.

The build requires the Java Development Kit (JDK) 17 and the Android software development kit (SDK), platform
34. The file `local.properties` holds `sdk.dir`. The file `keystore.properties` and the folder `keystore/` hold
the signing key. Both are excluded from git, and a template is provided in `keystore.properties.example`.
Without a key, debug builds use the Android debug key and release builds are unsigned.

```powershell
.\gradlew.bat assembleRelease testDebugUnitTest
```

If the Windows PATH contains a stray double quote, the Java virtual machine (JVM) that Gradle starts for the
tests fails. In that case, run `$env:Path = ($env:Path -replace '"','')` first. Continuous integration (CI) on
GitHub Actions builds both APKs and runs the 238 unit tests on every push.

Tests on the phone over Universal Serial Bus (USB) require the debug APK (`.\gradlew.bat assembleDebug`), the
Android Debug Bridge (adb) and Python 3 with numpy. The command `python tools/field_run.py 60` installs the
application, scans, connects, records, pulls the session to `phone_runs/` and verifies every file. The tools
`check_session.py` and `ring_lag.py` are invoked as `python tools/check_session.py <folder> [--lag]` and
`python tools/ring_lag.py <ring accel.csv>`. For a recording made before version 1.3.4, `python tools/make_all_data.py
<session folder>` writes its `synced/all_data.csv`, which is the same file that the application now writes.
This tool requires only Python 3.

The application is written in Kotlin. It uses no libraries beyond the Kotlin standard library and the JetBrains
Java Annotations library on which that library depends (see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)).

## License

Copyright (c) 2026 Jovdat Babazade. All rights reserved. The software is proprietary. Its terms are given in
[LICENSE](LICENSE).

The repository is public so that anyone can read and check the code. Forks on GitHub are permitted, as GitHub's
terms require. Nothing else is permitted. Using, copying, modifying, decompiling or sharing the code or the APK
requires the author's written permission. Public access to this repository or to an APK does not constitute a
license.

Data recorded with a permitted copy belong to the person who records them. That person may publish the data,
and results and methods sections based on them, without further permission.
Cite the application as "Triple Recorder, J. Babazade, 2026".

The application includes the Kotlin standard library and the small JetBrains annotations library on which the
standard library depends (both by JetBrains, Apache License 2.0). The Gradle wrapper files belong to the Gradle
authors (Apache License 2.0). The application, and the ring firmware it expects, were written from information
that the following authors published about the devices. Their work remains theirs, under their own licenses:
Yost Labs Inc. ([3-Space Suite](https://github.com/YostLabs/3SpaceSuite-Python) and
[3-Space API](https://github.com/YostLabs/3SpacePythonPackage), MIT), Wesley Ellis
([colmi_r02_client](https://github.com/tahnok/colmi_r02_client), MIT), Edge Impulse Inc.
([example-data-collection-colmi-r02](https://github.com/edgeimpulse/example-data-collection-colmi-r02), Clear BSD),
Devan Metz ([colmi-r12-zwift](https://github.com/DevanMetz/colmi-r12-zwift), MIT) and atc1441
([ATC_RF03_Ring](https://github.com/atc1441/ATC_RF03_Ring), GPL v3.0). No code from these authors is copied. See
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
