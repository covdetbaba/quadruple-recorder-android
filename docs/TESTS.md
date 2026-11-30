# Phone tests, 2026-11-27

Every recording made while the app was built, on a Samsung Galaxy A26 (SM-A266M, Android 16) with
13 Yost TSS-3 sensors (YL-TSS-0711 .. 071D), a COLMI Ring 2 and the phone's own sensors. Driven over
USB with `tools/field_run.py`, checked with `tools/check_session.py` and `tools/ring_lag.py`. The numbers
are copied from each session's `session.txt` (the app's own verdict). Times are seconds from the
Record press. "Start" = when every device was recording.

## The final setup (ring firmware 1.01.15; builds on the way to 1.1, their session.txt reads "Modal Field 1.0 (1)")

| Session | Length | Start | Yost (13) | Ring | Phone |
|---|---|---|---|---|---|
| 19-53-47 | 120 s | 3.4 s | 12605 rows each, no gaps | 12094 samples, 0 missed, one segment | 498 Hz, no gaps |
| 19-59-44 (right after) | 120 s | 6.3 s | 12545 rows each, no gaps | 12116 samples, 0 missed, one segment | 498 Hz, no gaps |
| 20-13-29 | 60 s | 4.0 s | 6598 rows each, no gaps | 6096 samples, 0 missed, one segment | 124.9 Hz (100 asked), no gaps |
| 20-17-12 (right after) | 60 s | 3.4 s | 6515 rows each, no gaps | 6098 samples, 0 missed, one segment | 124.9 Hz, no gaps |
| 20-38-52 (1.2, renamed) | 45 s | 4.2 s | 5059 rows each, no gaps | 4576 samples, 0 missed, one segment | 124.9 Hz, no gaps |

Ring in these four: sample numbers 1..N with no jump, link at 15 ms all the time (no slow-link request),
longest arrival pause 0.11-0.13 s, largest arrival delay 0.59-0.90 s. The 6.3 s start of 19-59-44 was the
Yost sensors being set up again after the reconnect at Stop; the app now does that in the background
after saving (20-17-12, also right after: 3.4 s).

## How it got there

| Session | What was tried | Result |
|---|---|---|
| 17-05-19, 17-09-24 | phone alone, 500 Hz, 30 s and 60 s (screen off) | accelerometer and gyroscope 497.8 Hz, no gaps; orientation (Android's fusion, ~125 Hz) skips a few updates: reported, not counted as a loss (17-05-19's session.txt still says SAMPLES LOST: that first build counted the 3 orientation skips) |
| 17-12-27 | first full run: 13 Yost connected one by one at Record (batch mode), ring 1.01.13 | Yost no gaps; every device only at 34.6 s; ring backlog up to 4 s while the Yost sensors connected: not lossless |
| 17-19-07, 17-24-42 | ring + phone, no Yost | ring lossless (6031, 6037 samples) |
| 17-26-16 | (the app crashed when the first Yost chart appeared: a stale incremental build; release builds are clean builds since) | phone only |
| 17-30-30 | 13 Yost links held during the recording (balanced) | Yost no gaps; ring starved and stalled: 20 missed, 11 segments |
| 17-34-40 | ring + phone, 13 Yost switched on but not connected | ring lossless (6076) |
| 17-40-42 | 13 Yost links held at low power | ring starved again; Yost clock round trip 240 ms |
| 17-44-51 | ring + one Yost link read 10 times a second | ring lossless (6084), that Yost sensor 6161 rows no gaps |
| 18-35-47 | new cycle: Yost started then let go except the charted one | all lossless (13 x 6423, ring 6073) |
| 18-40-32, 18-43-02 | the same, back to back, 30 s | Yost and phone lossless; ring lost 10 each: ~15 s into its stream the ring asked for a 120 ms link and Android took ~4 s to switch back; the ring's sender could not catch up (firmware) |
| 19-37-33 | ring firmware Stage H (1.01.15) | no slow-link request; the ring caught up after a 2.1 s Bluetooth pause; sample numbers 46..12104 without a jump and the timeline the same before and after the pause, so nothing was lost, but the app's re-timing split it into 3 segments (a catch-up burst had taken its first packet's time). Fixed in the app; the four runs above use the fix |
| 20-21 .. 20-22 | phone rate asked 99 / 90 / 80 / 60 / 50 Hz | got 124.9 / 124.8 / 124.9 / 62.4 (gyro 124.8) / 50.0 Hz: the A26's chip has no 100 Hz; Android picks the nearest supported rate at or above the one asked |
| 21-50-11 | synchronized output (build after 1.2), 30 s, two marks over adb 10 s apart | all lossless (13 x 3525 rows, ring 3088 samples 1..3088, phone 124.9 Hz no gaps); `synced/`: 18 files, 3039 rows each from sample 0 = 0.00 s (session 3.462 s), marks at samples 590 and 1590 |
| 23-17-38 | 1.3 candidate after the review fixes, 60 s, marks at 5 s and 40 s | all lossless (13 x 6589 rows, ring 6096 samples 1..6096 with microsecond times, phone 124.8 Hz no gaps); `synced/`: 18 files, 6040 rows each from sample 0 (session 3.848 s, set by the ring), no empty values; marks at samples 580 and 4083 |
| 23-44-37 | 1.3 (final code), 40 s, marks 20 s apart | all lossless (13 x 4548 rows, ring 4078 samples 1..4078, phone 124.8 Hz no gaps); `synced/`: 18 files, 4031 rows each from sample 0 (session 3.727 s, set by the ring), no empty values; marks at samples 565 and 2566 |

## What these runs established

- Yost onboard recording was lossless in every run (13 sensors), also with one link read during logging.
- The ring at 100 Hz is lossless only while no other Bluetooth link is busy or held in numbers: one
  charted Yost link is fine, 13 held links or Yost connections during its stream are not. Hence the
  order: Yost start (~2 s) and release, then the ring; at Stop the ring first, then the Yost reconnects.
- The ring firmware had to change (Stage H): no slow-link request while streaming, and a sender that
  does not wait 20 ms after each refused packet.
- The phone's accelerometer and gyroscope have no hardware buffer: the app keeps the CPU awake while
  recording; no gaps at 50-500 Hz, screen on or off.

## Start and stop sounds, 2026-11-30 (1.3.2)

The Galaxy A26 lay on the desk, notification volume 11 of 15, near a webcam microphone (16 kHz). Each sound
was found in the microphone recording: its start, its length (where the 350-1800 Hz band stands 15 dB over the
room) and its two strongest tones. Levels are dB over the room at that microphone.

| Sound | Heard | Level |
|---|---|---|
| countdown tick | one beep, 0.115 s, 696 + 1206 Hz; the ticks 1.00 s apart (0.98-1.02 s) | 33-34 dB |
| end of the countdown | 0.105 s at 941 + 1633 Hz, then 0.205 s at 697 + 1209 Hz, no gap (0.30 s) | 38 dB |
| go (every device records) | one beep, 0.80 s, 940 + 1632 Hz | 37-39 dB |
| Stop | two beeps, 0.175 s each, starts 0.36 s apart | 33-34 dB |
| alert (unchanged) | two chirps, 0.04 s each, 400 + 1200 Hz, starts 0.24 s apart | 31 dB |

- Countdown runs: 5 s countdown, the phone alone, 6 s recordings (sessions `..._cue_test_run01` to `run03`).
  With the phone alone, every device records 0.24 s after the end of the countdown. In run01 (a build that cut
  the cue playing) the go beep cut the end-of-count cue after 0.26 s and the two ran together. Since run02 a
  cue waits for the one before it: the go beep starts 0.24 s after the end-of-count cue ends (logcat
  `[CUE] GO 800 ms, after the cue before it (+293 ms)`). With the full setup the go beep comes 3.4-4.2 s after
  the end of the countdown, so this wait does not apply.
- In run02 each note was a separate ToneGenerator call: the Stop beeps ran together into one 0.40 s sound,
  because after a few seconds of quiet the first note started ~0.14 s late and the second did not. Since
  run03 each cue is one rendered clip: Stop is two beeps also after 4.6 s of quiet, and each sound started
  within ~0.03 s of the command (adb included).
- The phone's own accelerometer does not show the go beep: rms 0.44 / 0.53 / 0.69 mg (x / y / z) during it
  against 0.49 / 0.52 / 0.66 mg in the quiet seconds after it (run03); the gyroscope is the same within its
  noise.

## Hear the sounds, 2026-11-30 (1.3.3)

The same microphone, notification volume 15 of 15. Opened through the app's own buttons (Settings > Hear
the sounds).

- Play a start, as in a record: 10 ticks (0.115 s, 696 + 1206 Hz) 1.00 s apart, the end-of-count cue
  (0.105 s high, 0.205 s low) 1.02 s after the last tick, the go beep (0.795 s, 940 + 1632 Hz) 4.05 s after
  the end-of-count cue. Captions caught on screen: "countdown 5", "devices starting: NOT GO", "wait", "GO".
- Play the end: two 0.175 s beeps 0.36 s apart, caption "stopped".
- Each sound's own button played the same sound as a record (tick, end of count, go, stop, alert). The
  phone's vibration log (`dumpsys vibrator_manager`) shows TICK for each countdown beep, HEAVY_CLICK for the
  end of the count and the alert's 250 / 150 / 250 ms waveform, as in a record; nothing for the go beep and
  Stop. The countdown vibrations are Android touch effects (usage TOUCH, about 20 and 40 ms).

## All data in one file, 2026-11-30 (1.3.4)

`synced/all_data.csv`: every column of every synced device file side by side.

- Unit tests: 238, six of them new. They cover Yost q, cA, cG and a count column, the phone gyroscope and
  orientation, a ring that started 20 s late (NaN only in its own columns), a gyroscope-only session (no
  all_accel.csv, still all_data.csv), clashing column names, files that do not line up (refused), and an
  all_data.csv that cannot be written (left out with a problem line, every other synced file kept).
- Galaxy A26, debug build, phone only: no Yost sensor answered the scan and the ring was on its charger. Two
  30 s recordings, accelerometer, gyroscope and orientation at 124.8 Hz, lossless. all_data.csv had 15 columns
  (sample, t_s, 3 + 3 + 7), 2993 and 2994 rows. check_session.py: every row equals the 3 device files side by side.
- The 5-Yost + ring + phone recording 2026-11-30_15-48-05 (made by 1.3.3): tools/make_all_data.py wrote 69
  columns (5 x q, cA, cG; ring x, y, z, magnitude; phone 3 + 3 + 7), 3033 rows, and the check passed. A stray
  CSV in synced/ is ignored, and a device file that info.txt lists but is missing is refused.
- Independent review (4 lenses, each finding checked by a skeptic): 2 confirmed and fixed (the PC tool took any
  CSV in the folder; the checker loaded all_data.csv twice). Hardening on top: a failed all_data.csv no longer
  removes synced/.
- Not run on the phone with Yost sensors and the ring together. The merge is the same code for every device
  file, and the unit tests above cover the Yost and ring columns.
