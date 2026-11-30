# Triple Recorder: user guide

<img src="images/screen_ready.png" width="220" alt="Ready"> <img src="images/screen_recording.png" width="220" alt="Recording"> <img src="images/screen_saved.png" width="220" alt="Saved">

## Before a field test

1. Switch on the 13 Yost sensors and keep them within a few metres of the phone while connecting.
2. Put the ring on (off its charger). Close the QRing app (it holds the ring) and the old Modal Ring and
   TSS-3 Recorder apps.
3. Open Triple Recorder. The ring needs no scan result: Scan (or Connect) lists it from the phone's paired devices.
4. Press **Scan** (8 s): the Yost sensors appear in the blue card.
5. Press **Connect**: every chosen device is checked and held. Wait until all chips show "ready"
   (about 20 s for 13 Yost sensors). The ring chip shows its battery; "on charger" means lift it off.
6. Optional: tap **Test** at the top to name the test (e.g. `bridge1_walk`); the run number counts up by
   itself after each recording. The same dialog takes a **note** (site, set-up, weather, who walks): it is
   written into `session.txt` of every recording until you change it, and shows in one line under the test name.

## Recording

Press **Record** once. With a start countdown set (below), the count runs first. Then, in this order,
automatically:

- the phone's sensors start at once (t = 0 is this moment: the press, or the end of the countdown);
- the 13 Yost sensors get their clocks set to the same time and start recording into their own memory
  (about 2 s); then 12 of them are let go and only the charted one stays connected;
- the ring's 100 Hz stream starts (its Bluetooth link then has the radio almost to itself);
- the header shows "Recording" once every device records.

The three charts show, live: one Yost sensor (hold a Yost chip before Record to choose which; tap a chart
to remove its mean), the ring, and the phone. Chips: a red dot = recording; "recording (onboard)" = a Yost
sensor recording into its memory without a link; a tick = the sensor confirmed it is still recording.

Press **Stop** (or let the duration in Settings stop it). The ring and the phone stop first; then the
Yost sensors are reconnected one at a time, stopped and downloaded ("reconnecting 5 / 12",
"downloading 45 %"). Saving takes about two minutes per minute recorded with 13 sensors at 100 Hz (measured: a 60 s recording 2.3-2.7 min from Stop to saved, 120 s about 3.7 min). The links stay held
afterwards, so the next Record starts just as fast. Do not switch the Yost sensors off before the
download is done: their data are still on them.

The result card says per device type whether every sample was kept ("lossless") or what was lost. Its
**Files** line gives the synchronized files ("synced: 6001 rows from t = 0 · 100 Hz", plus "· 2 problems" when
something was found while they were written) or, in amber, why they were not written ("synced files: not
written: ..."), and the number of marks. Tap the card for every detail. **Share** sends the last session (see
*Sharing* below).

### Start countdown

Settings > General > Start > **Countdown after Record**: Off, 3, 5 or 10 s. Record then shows a big number
that counts down with a tick each second (a short beep too when *Start and stop beeps* is on, a vibration
always), then starts every device: time to put the phone down or step away. The end of the count and the moment
every device records each have their own sound (see *Beeps* below). The count goes on with the screen off or in
a pocket (the app keeps the phone awake for it).

Only a deliberate tap cancels it: the **Cancel** button or the big number (Back works too). Taps in the first
half second after Record are ignored (a double tap on Record does not cancel its own start), and a touch
anywhere else on the screen does nothing, so a pocket cannot cancel it. A cancel vibrates twice and the log says
"Start cancelled: nothing recorded".

### Mark

While recording, the bar shows **Lock**, **Mark** and **Stop**. **Mark** writes the moment your finger touches
it (not when it lets go) to `raw/markers.csv` (and, with its sample number, to `synced/markers.csv`): a hammer
tap, the start or end of a walk. The count of marks shows beside "Mark" on the button. The narrow part on its
right chooses the label of the next marks: mark, tap (hammer tap), walk start, walk end, or your own text (at
most 32 characters; commas become spaces). The label is kept for the next recordings.

### Touch lock

**Lock** on the bar blocks every tap while the charts keep running, so nothing is stopped or marked by mistake
in a pocket. Hold the lock button for 1.5 s to unlock. With Settings > General > *Lock the touch screen while
recording* on, it comes on by itself once per recording (unlocking by hand is not undone). It always comes off
at Stop.

### Lock screen

The recording never needs the screen: it goes on with the screen off or locked (the notification shows it).
With Settings > General > *Show over the lock screen while recording* on (the default), the main screen shows
without unlocking, with its charts, Mark and Stop, from the start countdown until saving ends: also when the
count ended or the recording started with the screen off. Between recordings the lock screen protects the app
as usual.

### Beeps

*Start and stop beeps* (Settings > General > Start, on by default) gives each moment its own sound, so it can
be told by ear with the phone in a pocket. An audible mark for notes and video:

- each countdown second: one short beep (0.12 s), with a light tick;
- the end of the countdown: a quick falling two-note "dee-doo" (0.3 s), with a heavy click. The devices are
  being started. Nothing records yet;
- every device records: one long high beep (0.8 s), no vibration. This is the go cue. It comes a few seconds
  after the end of the countdown (3.4 to 4.2 s in the phone tests with 13 Yost sensors and the ring). With the
  phone alone it follows the end-of-count cue after a quarter second;
- Stop: two beeps (0.18 s each, 0.18 s apart).

The beeps play at the phone's notification volume: turn it up, and keep the phone off silent and vibrate
mode. Off: no beeps, the countdown only vibrates.

**Hear the sounds** (Settings > General > Start, under *Start and stop beeps*) lets you learn them before a
trial. Nothing records and no device is touched. Each sound has a card with its meaning and a **Play** button:
countdown second, end of countdown (NOT GO yet), GO, Stop and alert, each with the same sound and vibration as
in a record. **Play a start, as in a record** plays 10 countdown beeps 1 s apart, the dee-doo, about 4 s of
quiet and the long GO beep, with a big caption for each step ("countdown 10" ... "countdown 1", "devices
starting: NOT GO", "wait", "GO"). **Play the end** plays the two Stop beeps ("stopped"). The sounds use the
same notification volume as a record, and the volume keys set it on this screen: put the phone in a pocket and
check that you hear them. The top card shows the volume and warns, in red, when silent mode, vibrate mode, Do
Not Disturb or a volume of 0 would keep the real cues from being heard, and in amber when *Start and stop
beeps* or *Beep and vibrate* is off. The demo does not play during a recording. *Beep and vibrate* (Screen and alerts) is separate: it calls
you when a device needs you (ring on its charger, a link lost, a start that failed) with a quick double chirp
and two long buzzes.

## Recordings

<img src="images/screen_recordings.png" width="220" alt="Recordings: share a recording again as one ZIP or as files"> <img src="images/screen_light.png" width="220" alt="The light theme">

The list button at the top (left of the gear) opens **Recordings**: every recording made with the app, newest
first, with its date, length, file count, each device type's verdict, the synchronized rows and the marks. A
note in amber says why the synchronized files were not written, or what was found while they were. Tap a card
for the details. **Share ZIP** and **Files** share that recording again (see below); **Forget** takes it off the
list only, its files stay in Documents. A recording whose copy to Documents failed says so: its files wait inside
the app and are copied to Documents as `..._recovered` when one of the app's screens opens or comes back to the
front between recordings (at most every 20 s), or when the app next starts.

## Sharing

**Share** (on the bar between recordings, in the result details, or per recording in Recordings) offers:

- **One ZIP file**: the whole session packed into `<session>.zip` with its folders kept (`session.txt`,
  `raw/yost/...`, `raw/ring/...`, `raw/phone/...`, `synced/...`), then the phone's share sheet. This is the way
  to send a session by mail or chat or to a drive. The folders stay right even when the session folder was
  renamed or moved in My Files. A dialog shows the packing; **Cancel** stops it at any moment and then nothing
  is shared. If the screen is rebuilt meanwhile (dark mode switching, a font size change) or turned off, the
  packing goes on and the share sheet opens when the app is in front again (within 10 minutes; later, tap
  Share ZIP again).
- **The files, each on its own**: every file of the session as a separate attachment (no folders).

Files that are no longer in Documents (moved or deleted in My Files) are left out, and the app says how many.

## Files

`Documents/Triple_Recorder/<date_time>[_<test>_runNN]/` on the phone (My Files, or over USB):

| File | Content |
|---|---|
| `synced/` | **start here**: every device on one grid (see below) |
| `session.txt` | start time, when every device recorded, the stop, the verdict per device type, the synchronized files, the marks, then each type's details |
| `log.txt` | everything the app said during the session |
| `raw/yost/YL-TSS-07xx.csv` | as recorded: `t_s`, the sensor's own timestamp in microseconds (`time64`), then the channels chosen in Settings (default: tared orientation quaternion `qx,qy,qz,qw`, corrected accel in g `cAx,cAy,cAz`, corrected gyro in rad/s `cGx,cGy,cGz`), at the logging rate |
| `raw/yost/info.txt` | per sensor: firmware, battery, rows, clock offsets at start and stop, drift, download checks, settings written and restored |
| `raw/ring/<ring>/accel.csv` | as recorded: `time_iso`, `unix_ms`, `t_s`, x/y/z in g (chip axes), magnitude, tilt, raw counts, `link`, `seq` (sample number), `slot`, `rx_t_s` (arrival of its packet) |
| `raw/ring/<ring>/info.txt` | segments, rate, missed samples, link quality, the verdict |
| `raw/phone/accel.csv`, `gyro.csv`, `orientation.csv` (`mag.csv`) | as recorded: `t_s`, x/y/z in g, rad/s; quaternion + yaw/pitch/roll in degrees; uT |
| `raw/phone/info.txt` | each sensor's name, top rate, measured rate, gaps, axes and units |
| `raw/markers.csv` | the marks made during the recording (Mark button): number, label, `t_s` |

### Synchronized files (`synced/`)

The devices do not start at the same instant (the phone at once, the Yost sensors after about 1 s, the
ring after about 4 s) and they do not tick together (each runs on its own clock at its own rate; `info.txt`
lists each device's measured rate). The `synced/` folder puts all of them on ONE grid:

- every file starts at `sample` 0, `t_s` 0.00, and all files have the same number of rows;
- sample 0 is the same instant in every file: the first moment every device had recorded (`info.txt` names
  the device that set it, and the one that set the last row);
- at 100 Hz, sample 100 is 1.00 s, sample 200 is 2.00 s, and so on (rate in Settings: 50, 100 or 200 Hz);
- `yost_YL-TSS-07xx.csv`, `ring.csv` (with two rings: `ring_<its raw folder>.csv`), `phone_accel.csv`,
  `phone_gyro.csv`, `phone_orientation.csv` (and `phone_mag.csv` when the magnetometer is on): each device's values on that grid (the Yost timestamp column is
  left out);
- `all_accel.csv`: the acceleration of every device side by side in g (`yost_YL-TSS-0711_x`, ...,
  `ring_x`, ..., `phone_accel_x`, ...), ready for a cross-check or a hammer-tap alignment;
- `all_data.csv`: everything that was recorded, in one file. Every column of every device file above, side
  by side on the same rows, each named `<file>_<column>`: `yost_YL-TSS-0711_qx` ... `_qw`,
  `yost_YL-TSS-0711_cAx` ..., `yost_YL-TSS-0711_cGx` ..., `ring_x_g` ..., `phone_accel_x_g` ...,
  `phone_gyro_x_rad_s` ..., `phone_orientation_qw` ..., `phone_orientation_yaw_deg` .... So whatever was ticked
  for each sensor is in it, with the same values as in that device's own file. It is about as large as all
  the device files together. A recording made before 1.3.4 has none: on a PC,
  `python tools/make_all_data.py <session folder>` writes it from that recording's `synced/` files. Only
  `raw/` has the Yost timestamp, the ring's tilt (worked out from its x, y, z) and the ring's check files. If the
  phone is too full to write `all_data.csv`, the app leaves it out, says so in `info.txt` and keeps every other
  synced file, and the same command makes it on a PC;
- `markers.csv`: each mark's session time, synced time, sample number and `in_synced` (1 = that sample is in
  the files; 0 = the mark was made before sample 0 or after the last row); `info.txt`: how it was made, each
  device's rate, data span and empty values, and any problems.

How: each column is resampled from its real sample times onto the grid with a band-limited
(windowed-sinc) filter of the same length in time for every device. It is flat up to 35 Hz at 100 Hz (0.96
at 40 Hz), the same for a 100, 125 or 500 Hz device, so modal content is not changed, and a faster device
cannot alias. Quaternions stay unit length, angles are unwrapped, whole numbers take the nearest sample. A
value is computed only where the device's samples cover the filter's whole window (0.16 s each side at
100 Hz). Around a gap in a device's file, and before or after its data, it is left empty (`NaN`), never
filled in. A device slower than 5 Hz (a ring on stock firmware) is left out of `synced/`, and the app says
so. The files in `raw/` are kept exactly as recorded and remain the reference.

**A device that stops early or starts late** (a Yost battery that dies, a ring whose link is lost for good)
does not shorten the others. If it started more than 15 s after the others or stopped more than 10 s before
them, its file is `NaN` outside its data, and `info.txt` and session.txt name it with its span. The normal
stagger (the ring a few seconds after the Yost sensors) is not such a case.

If the synchronized files cannot be written (the devices recorded together for too short a time, or an
error), there is no `synced/` folder at all, never a partial one, and the reason is in session.txt and
log.txt; `raw/` is complete either way.

**Hammer tap:** press **Mark** at the tap (or tap with the phone in view of the Yost sensors' charts):
the mark's sample number in `synced/markers.csv` tells you where to look in every file. Check `in_synced`:
a mark made while the devices were still starting is before sample 0 and in no synced file (its time is
still in `raw/markers.csv`).

**Time:** every raw `t_s` counts seconds from the start of the recording (Record, or the end of its countdown) on the phone's elapsed-time clock. Phone
samples carry the sensor driver's own timestamps. Ring samples are evenly spaced at the chip's measured
rate, fitted to their arrival times (written to 1 us). Yost samples use the sensor's microsecond clock, set
at Record and measured again at Stop; the drift between the two is corrected linearly. `raw/yost/info.txt`
gives each sensor's measurement round trip (the bound on its offset error).

**Phone orientation** is Android's own sensor fusion (about 125 Hz); it sometimes skips an update. That is
reported, not counted as a loss: the accelerometer and gyroscope it is computed from are complete. In
`synced/phone_orientation.csv` each skip leaves about 0.3 s empty (`NaN`), and `info.txt` counts the rows.

## Settings (gear at the top right)

<img src="images/settings_general.png" width="200" alt="General"> <img src="images/settings_yost.png" width="200" alt="Yost: rate and channels"> <img src="images/settings_yost_sensors.png" width="200" alt="Yost: live chart and sensor settings"> <img src="images/settings_ring.png" width="200" alt="Ring"> <img src="images/settings_phone.png" width="200" alt="Phone"> <img src="images/settings_sync_lock.png" width="200" alt="General: note, synchronized files, recording with the screen locked">

Changes save as you make them. During a recording they apply to the next one.

- **General:** which device types take part, duration (until Stop or a number of seconds), the start
  countdown and the start and stop beeps, test name, run number, folder and note, the synchronized files (on or
  off, 50 / 100 / 200 Hz), show over the lock screen, the touch lock, alerts (beep and vibrate), keep the screen
  on, chart width, the theme, and **About and license**.
- **Yost:** logging rate, links held, channels (all sensors, or per sensor), live chart channel and reads
  per second, and every sensor setting the TSS-3 offers (range, sample rate, oversampling and smoothing
  per accelerometer / gyroscope / magnetometer, primary components, orientation filter, axis and Euler
  order, power mode, LED), plus "Other settings" for anything else as `key=value;key=value`. Empty =
  keep the sensor's own value. Nothing is saved to the sensors' flash; their own settings are put back at
  Disconnect when "Restore after" is on. Tare at Record is optional.
- **Ring:** rate (12.5 / 25 / 50 / 100 Hz), pause the ring's heart-rate log while recording (on: needed
  for lossless 100 Hz), watchdog, alerts, decoding. Only accel.csv is written by default; the optical
  (PPG / SpO2) and packet files can be switched on for checks.
- **Phone:** which sensors, rate (50-500 Hz), uncalibrated accelerometer / gyroscope, orientation with or
  without the compass, what the phone chart shows, and the phone's sensor list.

**Theme** (General > Theme): Dark (the default, for night work and less glare), Light (reads better in
sunshine) or Follow phone (the phone's dark mode). The screens change at once.

<img src="images/screen_about.png" width="200" alt="About and license">

**About and license** (at the end of General) shows the version, the copyright, the license terms and the
third-party notices (the same texts as `LICENSE` and `THIRD_PARTY_NOTICES.md` in the repository).

## If something goes wrong

- A Yost sensor that does not answer at Connect: move it closer or charge it, press Disconnect, then Connect (the button reads Disconnect while anything is held), or tap its chip to leave it out. A sensor Android refuses at first is tried once more by itself.
- The ring "on charger": lift it off. "Not reachable": touch it to its charger for a moment; the app
  reconnects by itself.
- A Yost sensor that cannot be reached at Stop keeps its recording in its memory (`/DATA`); the app
  says so and stops that leftover recording the next time it sets the sensor up.
- An unfinished session (app closed during saving), or one whose copy to Documents failed, is copied to
  Documents as `..._recovered` when one of the app's screens opens or comes back to the front between
  recordings (at most every 20 s), or when the app next starts. Record waits while such a copy runs.
- The result card or Recordings says in amber that the synchronized files were not written: the raw files are
  complete; the reason is in the card's details and in `log.txt`.
- Only Cancel, the big number or Back cancel a start countdown, and each cancel vibrates twice: two short
  buzzes in the pocket mean nothing is recording.
