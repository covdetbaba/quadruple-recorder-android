# Triple Recorder

One Android app that records, with one Record button and on one clock:

- **13 Yost Labs TSS-3 IMUs** (Bluetooth LE; each records onboard, downloaded after Stop),
- **the COLMI Ring 2** (patched firmware 1.01.15, Stage H: lossless 100 Hz accelerometer stream; accelerometer file only by default),
- **the phone's own sensors** (accelerometer, gyroscope, orientation; magnetometer optional; up to 500 Hz).

Built for field tests in structural dynamics: modal identification of decks and human-motion calibration.
Every file's `t_s` column counts from the moment Record was pressed, on the phone's clock.

The user guide is [docs/USER_GUIDE.md](docs/USER_GUIDE.md). How it is built and why it works the way it
does is in [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md).

## Tested on the phone (Galaxy A26, Android 16), 2026-11-27

13 Yost sensors + the ring (firmware 1.01.15) + the phone, one Record press, four recordings (2 x 120 s,
2 x 60 s, each pair back to back on the held links), all lossless:

| Device | Result |
|---|---|
| Yost, 13 sensors | 12605 / 12545 / 6598 / 6515 rows each, no gaps, 100.00 Hz |
| Ring | 12094 / 12116 / 6096 / 6098 samples, sample numbers 1..N without a jump, 0 missed, one segment, link at 15 ms throughout, longest arrival pause 0.13 s |
| Phone | no gaps at 500 Hz and at the 100 Hz setting (which this phone runs at 125 Hz: its chip has no 100 Hz) |
| Start | every device recording 3.4-4.0 s after Record (Yost start ~2 s, then the ring) |

Earlier the same day, on ring firmware 1.01.13, two 30 s runs lost 10 ring samples each: about 15 s into
its stream the ring asked for a slow (120 ms) link, Android sometimes took ~4 s to switch back, and the
ring's sender could not send faster than it samples. Fixed in the ring's firmware **Stage H (1.01.15)**:
no slow-link request while streaming, and a sender that catches up after a Bluetooth pause.

## Build

JDK 17 and the Android SDK (platform 34). `local.properties` holds `sdk.dir`; `keystore.properties` and
`keystore/` hold the signing key (both git-ignored). On this PC strip the stray quote from PATH first:

```powershell
$env:Path = ($env:Path -replace '"',''); $env:JAVA_HOME = "C:\Users\12345\AndroidDev\jdk17"; .\gradlew.bat assembleRelease testDebugUnitTest
```

Phone tests: `python tools/field_run.py 60` (installs the debug build, scans, connects, records, pulls the
session and checks every file); `python tools/check_session.py <session folder> [--lag]`.
