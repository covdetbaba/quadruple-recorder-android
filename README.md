# Modal Field

One Android app that records, with one Record button and on one clock:

- **13 Yost Labs TSS-3 IMUs** (Bluetooth LE; each records onboard, downloaded after Stop),
- **the COLMI Ring 2** (patched firmware 1.01.15, Stage H: lossless 100 Hz accelerometer stream; accelerometer file only by default),
- **the phone's own sensors** (accelerometer, gyroscope, orientation; magnetometer optional; up to 500 Hz).

Built for field tests in structural dynamics: modal identification of decks and human-motion calibration.
Every file's `t_s` column counts from the moment Record was pressed, on the phone's clock.

The user guide is [docs/USER_GUIDE.md](docs/USER_GUIDE.md). How it is built and why it works the way it
does is in [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md).

## Tested on the phone (Galaxy A26, Android 16), 2026-11-27

13 Yost sensors at 100 Hz + the ring at 100 Hz + the phone at 500 Hz, one Record press:

| Device | Result |
|---|---|
| Yost, 13 sensors | 6423 rows each, no gaps, 100.00 Hz |
| Ring | 6073 samples, 0 missed, one unbroken segment, link healthy (largest arrival delay 0.85 s) |
| Phone | 31000 accelerometer and gyroscope rows at 498 Hz, no gaps (screen off too) |
| Start | every device recording 2.3 s after Record |

Two more 30 s recordings right after (on firmware 1.01.13) lost 10 ring samples each: about 15 s into its
stream the ring asked for a slow (120 ms) link, Android sometimes took ~4 s to switch back, and the ring's
sender could not send faster than it samples, so the backlog overflowed. Fixed in the ring's firmware
**Stage H (1.01.15)**: no slow-link request while streaming, and a sender that catches up (up to ~135
samples/s after a pause). See the ring results below.

## Build

JDK 17 and the Android SDK (platform 34). `local.properties` holds `sdk.dir`; `keystore.properties` and
`keystore/` hold the signing key (both git-ignored). On this PC strip the stray quote from PATH first:

```powershell
$env:Path = ($env:Path -replace '"',''); $env:JAVA_HOME = "C:\Users\12345\AndroidDev\jdk17"; .\gradlew.bat assembleRelease testDebugUnitTest
```

Phone tests: `python tools/field_run.py 60` (installs the debug build, scans, connects, records, pulls the
session and checks every file); `python tools/check_session.py <session folder> [--lag]`.
