# Quadruple Recorder

Quadruple Recorder records four types of devices with **one Record button**, on one common clock and at
100 Hz. It consists of an Android application for the phone and a companion application for the watch. It is
intended for field tests in structural dynamics (modal identification of decks, calibration of human motion).
The application was named Triple Recorder up to version 1.3.5. Version 1.4.0 added the fourth device type and
the new name. The current version is 1.4.1 (2026-12-04, see [Releases](../../releases)). It revised the texts of
both applications and added the contributors to the license, and it records as version 1.4.0 does. The four
device types are the following:

- **13 Yost Labs TSS-3 inertial measurement units (IMUs)**, connected over Bluetooth Low Energy (BLE). Each
  sensor records into its own memory while the test runs, because the Bluetooth link cannot carry 13 live
  streams. The files are downloaded and verified after Stop.
- **The COLMI Ring 2** accelerometer, streamed live at 100 Hz (with the patched ring firmware 1.01.15,
  described below).
- **The phone's own sensors**: accelerometer, gyroscope and orientation (the magnetometer is optional).
- **A Samsung Galaxy Watch** (tested with the Galaxy Watch7): accelerometer, gyroscope and orientation at up
  to 100 Hz. A second application on the watch records every sensor event into the watch's own memory, so the
  Bluetooth link cannot cause a loss of samples. After Stop, the phone fetches the file over the Wearable Data
  Layer of Google Play services, checks its length and its cyclic redundancy check (CRC-32), and converts it
  into the same comma-separated values (CSV) files as the phone's own sensors. The watch application must be
  open on the watch before Record.

Every CSV file in its recorded form (`raw/`) has a `t_s` column counting seconds from
the start of the recording, on the phone's clock. The start of the recording is the moment at which Record
starts the devices, which comes after the countdown when one is set. The four devices are therefore aligned in
time without any manual synchronization. The watch stamps its samples on its own clock, and the phone maps
every watch time onto the session clock from clock measurements after the start and after the stop. The
synchronized files (`synced/`) place every device on one uniform time grid. Sample k lies at t = k / rate from
sample 0 and refers to the same instant in every file (at 100 Hz, sample 100 corresponds to 1.00 s). The
synchronized device files, `all_accel.csv` and `all_data.csv` all have the same number of rows. A grid point
at which a device's samples do not cover the resampling window (because of a gap, or because it lies before or
after that device's data) holds the value NaN (not a number) and is never filled in. Integer-valued columns are
the exception: they take the nearest sample when one lies within the half-width of the resampling filter. The
file `synced/all_data.csv` places every column of every synchronized device file side by side on the rows of
the same time grid. These columns are every selected Yost channel except the time stamp, the ring x, y and z
acceleration and its magnitude, and every value column of the phone files and of the watch files. Examples are
the Yost orientation quaternion (q), corrected acceleration (cA) and corrected angular rate (cG), the ring
x/y/z acceleration, the phone accelerometer, gyroscope and orientation, and, with the default watch settings,
the 13 watch columns from `watch_accel_x_g` to `watch_orientation_roll_deg`. The watch files as recorded are
`raw/watch/accel.csv`, `gyro.csv` and `orientation.csv`, with the same columns as the phone's files. Their
synchronized versions are
`synced/watch_accel.csv`, `watch_gyro.csv` and `watch_orientation.csv`, and the watch accelerometer appears in
`synced/all_accel.csv` as the columns `watch_accel_x`, `watch_accel_y` and `watch_accel_z`. The actual sample
times (`t_s`) of each device, the Yost time stamp and the optional ring files `optical.csv` and `packets.csv`
remain only in `raw/`. The same holds for the other columns of the ring's `accel.csv`: wall-clock times, tilt
angles, stillness flag, raw counts, link, sample and slot numbers, and arrival times. During a test, four live
charts (one Yost sensor at a time, the ring, the phone and the watch) show that all devices are running.

The application provides several features for field use. A **Mark** button registers events such as hammer
taps and the start or end of a walk, and each mark receives its sample number in the synchronized files.
Further features are a start **countdown**, a **touch lock** for use in a pocket, and **recording with the
screen locked** (with the screen shown over the lock screen). The application also offers a **light / dark
theme**, a note per test, start and stop beeps, a **Recordings** screen with **ZIP** sharing, and access to
every device setting.

<img src="docs/images/screen_ready.png" width="230" alt="Ready: 13 Yost sensors, the ring, the phone and the watch"> <img src="docs/images/screen_recording.png" width="230" alt="Recording: four live charts"> <img src="docs/images/screen_saved.png" width="230" alt="Saved: verdict per device type">

## Download and installation

This section applies only to persons whom the owners have given written permission to use the application
(see [License](#license)). The [Releases](../../releases) page provides two Android application packages
(APKs): **`Quadruple_Recorder_1.4.1.apk`** for the phone and **`Quadruple_Recorder_Watch_1.4.1.apk`** for the
watch. Open the phone APK on the phone and allow the installation. The phone application requires Android 10
or later with BLE. Its application ID is still `triple.recorder`, so version 1.4.1 installs over 1.4.0 and 1.3.5 and
keeps its settings. A new installation saves to `Documents/Quadruple_Recorder`, whereas a phone that saved settings
under an earlier version keeps its folder (by default `Documents/Triple_Recorder`).

The watch application requires Wear OS 3 or later, and the watch must be paired to the phone (the Galaxy
Watch7 was paired through Galaxy Wearable). Both applications carry the same application ID and the same
signing key, because the Wearable Data Layer connects only applications that match in both. Wear OS installs
an application from outside the Play Store only over the Android Debug Bridge (adb), and the Galaxy Watch7 has
no Universal Serial Bus (USB) data port, so adb runs over Wi-Fi. The installation requires adb and Python 3 on
a personal computer (PC) and was performed as follows on 2026-12-03:

1. Connect the PC and the watch to one network. A Windows mobile hotspot on the PC was used (PC address
   192.168.137.1).
2. On the watch, open Settings > About watch > Software information and tap Software version 5 times.
3. In Developer options, switch on ADB debugging and Wireless debugging. Set Wi-Fi to Always on during this
   procedure.
4. Select Wireless debugging > Pair new device.
5. On the PC, run `python tools/watch_adb.py`, which prints the current pairing port. Then run
   `adb pair <watch address>:<pairing port>` and type the code that the watch shows.
6. Run `adb connect <watch address>:<connect port>` (the tool also prints the connect port), and then
   `adb install Quadruple_Recorder_Watch_1.4.1.apk`.

The pairing port changes every time Pair new device opens. Pairing is required once per PC. The tool asks for
the multicast Domain Name System (mDNS) announcements of the watch and never opens a connection to it. Its
default PC address is that of the Windows mobile hotspot, and another address is given as its first argument.

## Validation status (2026-12-03, version 1.4.0)

Version 1.4.1 changes only the texts of both applications and the display of the contributors in About, so the
results of this section also apply to it. Two further recordings with all four device types, made on 2026-12-04
with debug builds of the 1.4.1 texts for the screenshots above, were also lossless.

Version 1.4.0 was tested on the Galaxy A26 together with a Galaxy Watch7 (model SM-L300, Android 16, Google
Play services 26.45.31). Four recordings were made, all with debug builds of 1.4.0. The first two preceded the
final review fixes, the third was the retest after the review fixes, and the fourth used the final code with the
new name.

| Recording | Result |
|---|---|
| Phone and watch, 20 s (session 2026-12-03_18-11-31_watchcheck_run01) | Every device was recording 0.24 s after Record. The watch accelerometer and gyroscope gave 2045 samples each at 100.0 Hz and the orientation gave 2044, with 0 gaps. The watch file of 145627 bytes passed the CRC-32 check on the first attempt, in 0.5 s. The `synced/` folder held 8 files of 2000 rows at 100 Hz. The clock round trips were 38.7 and 57.6 ms. |
| All four device types, 60 s (session 2026-12-03_18-13-45_fourkinds_run02) | 13 Yost sensors x 6748 rows, no gaps. Ring: 6059 samples at 100.14 Hz, 0 missed. Phone: 124.8 Hz (100 Hz was requested, but the sensor chip has no 100 Hz setting), 0 gaps. Watch: accelerometer and gyroscope 6705 samples each at 100.0 Hz, 0 gaps, orientation 6700 samples. The watch file of 476370 bytes passed the CRC-32 check in 2.3 s. Every device was recording 5.32 s after Record. The `synced/` folder held 22 files of 6011 rows at 100 Hz, and `all_data.csv` had 162 columns. 49 files were saved. The clock round trips were 41.9 and 68.5 ms, and the drift was -11.2 parts per million (ppm). |

In the second recording, the watch orientation skipped 4 updates (20 ms steps). These skips come from
Samsung's sensor fusion and are not lost measurements, but 124 rows of `synced/watch_orientation.csv` are NaN.
The Bluetooth link between the phone and the watch dropped during the Yost download, after the watch file had
arrived. This observation led to the stop order of version 1.4.0, in which the watch file is fetched before the
Yost sensors are stopped and reconnected (see [Design rationale](#design-rationale)).

The retest after the review fixes (session 2026-12-03_19-25-28_fourkinds_fixed_run03) recorded all four
device types. The Yost sensors gave 13 x 7041 rows with no gaps, the ring gave 6067 samples with 0 missed, and
the phone ran at 124.8 Hz with 0 gaps. The watch accelerometer and gyroscope ran at 99.9 Hz with 0 gaps. The
watch orientation had 3 skipped fusion updates, which left 93 NaN rows in `synced/`. The watch file of
460301 bytes passed the CRC-32 check in 1.4 s. The watch link again dropped during the Yost download, after
the watch file had arrived. The `synced/` folder held 22 files of 6015 rows.

The final check with the final code (session 2026-12-03_19-48-34_final_check_run01) recorded all four device
types for 60 s. The Yost sensors gave 13 x 7055 rows with no gaps, the ring gave 6082 samples with 0 missed, and
the phone ran at 124.8 Hz with 0 gaps. The watch accelerometer and gyroscope ran at 99.8 Hz with 0 gaps, and the
watch orientation had 1 skipped fusion update. The watch file of 460476 bytes passed the CRC-32 check on the
first attempt, in 1.5 s. The `synced/` folder held 22 files of 6035 rows at 100 Hz with no empty value, and its
report listed no problem. The phone data ended at the Stop request and set the last row of the synchronized
files. The log records this as a note. The clock round trips were 53.1 and 52.0 ms.

The clock round trips measured in these recordings were 38.7 to 68.5 ms, so half a round trip is 19 to 34 ms.
The stated bound of the watch times in a recording is half the larger of its two round trips. The true error is
expected to be much smaller, but this expectation has not been verified: the error has not yet been measured
with shared motion. The command `python tools/check_session.py <folder> --lag` measures it on a recording in
which the phone and the watch are tapped together.

Each of the three parts of the new code (the watch application, the phone engine and the screens) was
reviewed independently after it was written, and 12 defects were fixed. A review of the merged code produced
28 findings. Of these, 24 were confirmed by a second reviewer and fixed, and each fix was checked
independently.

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

1. Switch on the Yost sensors, put on the ring (removed from its charger) and open the application. Open
   Quadruple Recorder on the watch as well. The watch application must be open before Record.
2. Press **Scan**, then **Connect**. All device status chips on the screen then show "ready", which takes
   about 20 s for 13 sensors. The phone finds the watch through Google Play services, without Scan.
3. Press **Record** (optionally after a countdown). The phone starts immediately. The Yost sensors then set
   their clocks and start (about 2 s), and the watch receives its start message. The ring follows once the
   Yost sensors and the watch have started. Press **Mark** at each hammer tap.
4. Press **Stop**. The ring, the phone and the watch stop first. The watch's file is then fetched and checked.
   Only after that are the Yost sensors stopped, those with a released link after being reconnected one at a
   time, and all of them are downloaded. The files are saved to
   `Documents/Quadruple_Recorder/<date_time>[_<test>_runNN]/` (`raw/`, `synced/`), and `session.txt` gives
   the verdict per device type.

The complete operating instructions are given in [docs/USER_GUIDE.md](docs/USER_GUIDE.md). The settings cover
every option of each device: the Yost logging rate, channels and all sensor settings, the ring sampling rate,
the phone sensors and their rate, and the watch sensors, their rate (25, 50 or 100 Hz) and the orientation
type.

## Design rationale

Measurements on the phone showed that the ring's 100 Hz stream loses samples whenever many other Bluetooth
links are active. The Yost links are therefore held only between recordings. At Record, the Yost sensors are
started within about 2 s and their links are released (except the link of the charted sensor) before the ring
begins to stream. At Stop, the Yost sensors are reconnected only after the ring has finished, or after at most
20 s. The ring firmware also had to be modified (Stage H, 1.01.15). It no longer requests a slow link while
streaming, and its sender catches up after a Bluetooth pause. The design, the timing and every check that
gives the term "lossless" a defined meaning are described in [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md).

The watch records into its own memory for the same reason as the Yost sensors: a busy or interrupted Bluetooth
link then causes no loss of samples. During a recording, the link carries only a status message per second and a
few chart messages. After Stop, the phone fetches the file over a Data Layer channel (gzip-compressed), checks
its length and CRC-32 and converts every sample into the CSV files. Only then does it tell the watch to delete
its copy. A recording that the phone did not receive completely remains on the watch, and Settings > Watch >
**Fetch recordings kept on the watch** retrieves it later. The watch stamps each sample on its own clock. The
phone measures the offset between the two clocks with 20 ping messages after the start and 20 after the stop and
keeps the shortest round trip of each burst, in the manner of the Network Time Protocol (NTP). It then maps
every watch time linearly (offset and drift) onto the session clock, by the same method as for the Yost sensors.
The start message and the first clock measurement of the watch also use Bluetooth, so the ring stream waits for
them.

The stop order follows a measurement on the Galaxy A26. While the 13 Yost sensors reconnect and download after
Stop, the phone's Bluetooth link to the watch drops. The link is restored only after the Yost links become idle,
about 25 s after they are released. The watch is therefore stopped together with the ring and the phone, and its
file is fetched before the Yost sensors are stopped and reconnected. The Yost sensors record into their own
memory, so stopping them later only makes their files longer. If the link to a watch that was found earlier is
interrupted, Record does not start, and the application states the reason and the options (wait, press
Disconnect and then Connect, or exclude the watch from the recording). In this way, a selected watch is never
excluded without notice.

When the watch takes part, only the charted Yost sensor is held between recordings, and the other Yost sensors
are checked, started, stopped and downloaded at most 12 at a time. This rule also follows a measurement on the
Galaxy A26 (2026-12-03). The Yost firmware keeps every connection at a 30 ms interval. With all 13 Yost links
and the ring held, the watch's classic Bluetooth link timed out at full signal strength, in 2 of 6 idle periods
of two minutes and during the Yost download in all 7 recordings. With the rule, the watch link remained
connected after every save and during the download in 6 of 7 recordings. Record then takes 26 to 34 s instead of
about 5 s to start 13 sensors.

## Related software by the same author

| Project | Description |
|---|---|
| [modal-ring-android](https://github.com/covdetbaba/modal-ring-android) | Modal Ring: the ring-only application, together with the ring firmware study and the firmware builders (Stage H: `firmware/stage_c.py --tick100 --keep-queue --stage-h`, docs/FIRMWARE.md) |
| [tss3-recorder-android](https://github.com/covdetbaba/tss3-recorder-android) | TSS-3 Recorder: the Yost-only application (record-on-sensor mode) and the fixes to the TSS-3 Suite for Windows |

The Yost and ring code in this repository was derived from these two applications and adapted (see
[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)).

## Building from source

This section applies only to persons whom the owners have given written permission (see [License](#license)).
Cloning, building or running the code requires that permission.

The build requires the Java Development Kit (JDK) 17 and the Android software development kit (SDK), platform
34. It has two Gradle modules: `app` (the phone application) and `wear` (the watch application). The folder
`common/` holds the protocol between the two applications (`WatchLink.kt`), which both modules compile from
source. The file `local.properties` holds `sdk.dir`. The file `keystore.properties` and the folder `keystore/`
hold the signing key, which signs both applications. Both are excluded from git, and a template is provided in
`keystore.properties.example`. Without a key, debug builds use the Android debug key and release builds are
unsigned.

```powershell
.\gradlew.bat assembleRelease testDebugUnitTest
```

If the Windows PATH contains a stray double quote, the Java virtual machine (JVM) that Gradle starts for the
tests fails. In that case, run `$env:Path = ($env:Path -replace '"','')` first. Continuous integration (CI) on
GitHub Actions builds the debug and release APKs of both applications on every push. It also runs the
300 unit tests of the phone application and the 8 unit tests of the watch application.

Tests on the phone over USB require the debug APK (`.\gradlew.bat assembleDebug`), adb and Python 3 with
numpy. The command `python tools/field_run.py 60` installs the application, scans, connects, records, pulls the
session to `phone_runs/` and verifies every file. The tools `check_session.py` and `ring_lag.py` are invoked as
`python tools/check_session.py <folder> [--lag]` and `python tools/ring_lag.py <ring accel.csv>`. The first
also checks the watch files in `raw/watch/`. For a recording made before version 1.3.4,
`python tools/make_all_data.py <session folder>` writes its `synced/all_data.csv`, which is the same file that
the application now writes. This tool requires only Python 3. The tool `tools/watch_adb.py` finds the
wireless-debugging ports of the watch (see [Download and installation](#download-and-installation)).

The applications are written in Kotlin. Since version 1.4.0, they use libraries beyond the Kotlin standard
library and the JetBrains Java Annotations library on which that library depends. These are the Google Play
services Wearable library, which links the phone and the watch, and the Google Play services and AndroidX
libraries on which it depends (see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)).

## License

Copyright (c) 2026 Jovdat Babazade and Furkan Luleci. All rights reserved. The software is proprietary. Its
terms are given in [LICENSE](LICENSE). Quadruple Recorder is owned by Jovdat Babazade
([covdetbaba](https://github.com/covdetbaba)) and Furkan Luleci ([furkan-luleci](https://github.com/furkan-luleci)).

The repository is public so that anyone can read and check the code. Forks on GitHub are permitted, as GitHub's
terms require. Nothing else is permitted. Using, copying, modifying, decompiling or sharing the code or the APKs
requires the owners' written permission. Public access to this repository or to an APK does not constitute a
license.

Contributors other than the owners retain the copyright in their own contributions and are credited in
[CONTRIBUTORS.md](CONTRIBUTORS.md). They grant the owners the license set out in LICENSE Section 7. Quadruple Recorder
as a whole remains the owners'.

Data recorded with a permitted copy belong to the person who records them. That person may publish the data,
and results and methods sections based on them, without further permission.
Cite the application as "Quadruple Recorder, J. Babazade and F. Luleci, 2026".

The phone application and the watch application include the Kotlin standard library and the small JetBrains
annotations library on which the standard library depends (both by JetBrains, Apache License 2.0). Both
applications also include the Google Play services client libraries (Wearable 18.1.0 with Base, Basement and
Tasks, by Google LLC, under the Android Software Development Kit License of Google LLC), which link the two
applications. The AndroidX libraries on which these depend (Google LLC) are under the Apache License 2.0.
The Gradle wrapper files belong to the Gradle authors (Apache License 2.0). The application, and the ring
firmware it expects, were written from information that the following authors published about the devices.
Their work remains theirs, under their own licenses:
Yost Labs Inc. ([3-Space Suite](https://github.com/YostLabs/3SpaceSuite-Python) and
[3-Space API](https://github.com/YostLabs/3SpacePythonPackage), MIT), Wesley Ellis
([colmi_r02_client](https://github.com/tahnok/colmi_r02_client), MIT), Edge Impulse Inc.
([example-data-collection-colmi-r02](https://github.com/edgeimpulse/example-data-collection-colmi-r02), Clear BSD),
Devan Metz ([colmi-r12-zwift](https://github.com/DevanMetz/colmi-r12-zwift), MIT) and atc1441
([ATC_RF03_Ring](https://github.com/atc1441/ATC_RF03_Ring), GPL v3.0). No code from these authors is copied. See
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
