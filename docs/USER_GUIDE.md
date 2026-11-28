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
   itself after each recording.

## Recording

Press **Record** once. In this order, automatically:

- the phone's sensors start at once (t = 0 is the press);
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

The result card says per device type whether every sample was kept ("lossless") or what was lost.
**Share** sends the last session's files.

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
  `phone_gyro.csv`, `phone_orientation.csv`: each device's values on that grid (the Yost timestamp column is
  left out);
- `all_accel.csv`: the acceleration of every device side by side in g (`yost_YL-TSS-0711_x`, ...,
  `ring_x`, ..., `phone_accel_x`, ...), ready for a cross-check or a hammer-tap alignment;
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

**Time:** every raw `t_s` counts seconds from the Record press on the phone's elapsed-time clock. Phone
samples carry the sensor driver's own timestamps. Ring samples are evenly spaced at the chip's measured
rate, fitted to their arrival times (written to 1 us). Yost samples use the sensor's microsecond clock, set
at Record and measured again at Stop; the drift between the two is corrected linearly. `raw/yost/info.txt`
gives each sensor's measurement round trip (the bound on its offset error).

**Phone orientation** is Android's own sensor fusion (about 125 Hz); it sometimes skips an update. That is
reported, not counted as a loss: the accelerometer and gyroscope it is computed from are complete. In
`synced/phone_orientation.csv` each skip leaves about 0.3 s empty (`NaN`), and `info.txt` counts the rows.

## Settings (gear at the top right)

<img src="images/settings_general.png" width="200" alt="General"> <img src="images/settings_yost.png" width="200" alt="Yost: rate and channels"> <img src="images/settings_yost_sensors.png" width="200" alt="Yost: live chart and sensor settings"> <img src="images/settings_ring.png" width="200" alt="Ring"> <img src="images/settings_phone.png" width="200" alt="Phone">

Changes save as you make them. During a recording they apply to the next one.

- **General:** which device types take part, duration (until Stop or a number of seconds), test name, run
  number, folder, alerts (beep and vibrate), keep the screen on, chart width.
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

## If something goes wrong

- A Yost sensor that does not answer at Connect: move it closer or charge it, press Disconnect, then Connect (the button reads Disconnect while anything is held), or tap its chip to leave it out. A sensor Android refuses at first is tried once more by itself.
- The ring "on charger": lift it off. "Not reachable": touch it to its charger for a moment; the app
  reconnects by itself.
- A Yost sensor that cannot be reached at Stop keeps its recording in its memory (`/DATA`); the app
  says so and stops that leftover recording the next time it sets the sensor up.
- An unfinished session (app closed during saving) is copied to Documents as `..._recovered` the next
  time the app opens.
