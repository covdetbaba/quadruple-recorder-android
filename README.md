# Modal Field

One Android app that records, with one Record button and on one clock:

- **13 Yost Labs TSS-3 IMUs** (Bluetooth LE; each records onboard, downloaded after Stop),
- **the COLMI Ring 2** (patched firmware 1.01.13: lossless 100 Hz accelerometer stream),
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

Two more 30 s recordings right after (the second one started on the links still held): Yost 13 x ~3450 rows
and the phone lossless both times; the ring lost 10 samples in each. Cause: about 15 s into its stream the
ring asks for a slow (120 ms) link; the app asks for the fast one back at once, but Android sometimes takes
~4 s to switch, and the ring's firmware sends only about as fast as it samples, so that backlog never drains
and the 2.5 s send queue later overflows. The app reports it ("queue overflowed"). The fix is in the ring's
firmware (stop asking for the slow link; let the sender drain a backlog), not yet done.

## Build

JDK 17 and the Android SDK (platform 34). `local.properties` holds `sdk.dir`; `keystore.properties` and
`keystore/` hold the signing key (both git-ignored). On this PC strip the stray quote from PATH first:

```powershell
$env:Path = ($env:Path -replace '"',''); $env:JAVA_HOME = "C:\Users\12345\AndroidDev\jdk17"; .\gradlew.bat assembleRelease testDebugUnitTest
```

Phone tests: `python tools/field_run.py 60` (installs the debug build, scans, connects, records, pulls the
session and checks every file); `python tools/check_session.py <session folder> [--lag]`.
