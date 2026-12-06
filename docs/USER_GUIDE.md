# Quadruple Recorder: user guide

<img src="images/screen_ready.png" width="220" alt="Ready"> <img src="images/screen_recording.png" width="220" alt="Recording"> <img src="images/screen_saved.png" width="220" alt="Saved">

This guide describes the operation of Quadruple Recorder (named Triple Recorder up to version 1.3.5) in a
field test, the files that it writes and its settings. The application records 13 Yost Labs TSS-3 inertial
measurement units (IMUs), referred to below as the Yost sensors, together with the COLMI Ring 2 (the ring), the
phone's own sensors and a Samsung Galaxy Watch (the watch). The watch runs a companion application of the same
name, described in [Galaxy Watch](#galaxy-watch).

## Preparation for a field test

1. Switch on the 13 Yost sensors and keep them within a few metres of the phone during the connection.
2. Put the ring on (it must be off its charger). Close the QRing application, which otherwise holds the
   connection to the ring, and the earlier Modal Ring and TSS-3 Recorder applications.
3. Put the watch on and open Quadruple Recorder on the watch. The watch application must be open before
   **Record**. The phone finds the watch through Google Play services, without Scan.
4. Open Quadruple Recorder on the phone. The ring does not need to appear in a scan result: Scan (or Connect)
   lists it from the phone's paired devices.
5. Press **Scan** (8 s). The Yost sensors appear in the blue card.
6. Press **Connect**. Every selected device is checked, and its link is held. Wait until all chips show
   "ready" (about 20 s for 13 Yost sensors). The ring chip shows the ring's battery level, and "on charger"
   indicates that the ring must be lifted off its charger. The watch chip shows "ready" when the watch
   application answers. When the watch takes part, only the charted Yost sensor stays connected. The other
   Yost sensors are checked and released, and their chips show "checked (batch)", which also means ready.
   In the tests, this reduced the interruptions of the watch's Bluetooth link (see
   [The watch and the Yost links](#the-watch-and-the-yost-links)).
7. Optionally, tap **Test** at the top to name the test (for example, `bridge1_walk`). The run number is
   incremented automatically after each recording. The same dialog accepts a **note** (site, set-up,
   weather, walking person). The note is written into `session.txt` of every recording until it is changed,
   and it is displayed on one line under the test name.

## Recording

Press **Record** once. If a start countdown is set (see below), the countdown runs first. The following
steps then take place automatically, in this order:

- The phone's sensors start immediately. Time t = 0 is this moment, that is, the press of **Record** or the
  end of the countdown.
- The clocks of the 13 Yost sensors are set to the same time, and the sensors start recording into their own
  memory (about 2 s). The links to 12 of them are then released, and only the charted sensor remains
  connected. When the watch takes part, the 12 released sensors are first connected again, set up and
  started, at most 12 at a time, and every device records after 26 to 34 s instead of about 5 s.
- The watch receives its start message and records into its own memory. The phone then measures the offset
  between the watch clock and its own clock.
- The ring's 100 Hz stream starts once the Yost sensors and the watch have started. Its Bluetooth link then
  has almost exclusive use of the radio.
- The header shows "Recording" once every device is recording.

The four charts display live data from one Yost sensor, the ring, the phone and the watch. To select the Yost
sensor that is charted, press and hold its chip before **Record**. When the watch takes part, do this before
**Connect**, because only the charted sensor stays connected. A choice made after Connect takes effect at the
next Connect, and the message under the charts states this. Tapping a chart removes its mean. On the
chips, a pulsing red dot indicates recording, and a steady red dot indicates an error, for example a Yost sensor
that failed, a ring that cannot be reached or a phone sensor that is missing. The label "recording (onboard)"
indicates a Yost sensor that records into its memory without a link. A tick indicates that the sensor has
confirmed that it is still recording.

Press **Stop**, or let the duration set in Settings end the recording. The ring, the phone and the watch stop
first. The phone then measures the watch clock again, fetches the watch's file and checks it ("fetching 45 %").
Only then is the charted Yost sensor, whose link remained open, stopped. The other Yost sensors are reconnected
one at a time and stopped, and all Yost sensors are downloaded ("reconnecting 5 / 12", "downloading 45 %").
With 13 sensors at 100 Hz, saving takes about two minutes per minute recorded. The measured time from Stop to
the saved state was 2.3-2.7 min for a 60 s recording and about 3.7 min for a 120 s recording. The links remain
held afterwards, so the next **Record** starts equally quickly. When the watch takes part, only the charted
sensor's link remains held, and the next **Record** again takes 26 to 34 s to start every device. Do not switch the Yost sensors off before the
download is complete, because their data are still stored on them.

The result card states, for each device type, whether every sample was kept ("lossless") or which data were
lost. Its **Files** line reports the synchronized files ("synced: 6001 rows from t = 0 · 100 Hz", with
"· 2 problems" appended when problems were found while the files were written). Otherwise, it gives in amber
the reason why they were not written ("synced files: not written:" followed by the reason). The line also
gives the number of marks. Tapping the card displays every detail. **Share** sends the last session (see
*Sharing* below).

### Start countdown

The countdown is set in Settings > General > Start > **Countdown after Record**: Off, 3, 5 or 10 s. **Record**
then displays a large number that counts down with a tick each second (also a short beep when *Start and stop
beeps* is on, and a vibration in every case). All devices then start. The countdown provides time to put the
phone down or to step away. The end of the count and the moment at which every device records each have a
distinct sound (see *Acoustic cues* below). The count continues with the screen off or with the phone in a
pocket, because the application keeps the phone awake for this purpose.

Only a deliberate tap cancels the countdown: the **Cancel** button or the large number (Back also cancels
it). Taps within the first half second after **Record** are ignored, so a double tap on **Record** does not
cancel its own start. A touch anywhere else on the screen has no effect, so contact in a pocket cannot cancel
the countdown. A cancellation produces two vibrations, and the log reports "Start cancelled: nothing
recorded".

### Event marks

During a recording, the bar shows **Lock**, **Mark** and **Stop**. **Mark** writes the moment at which the
finger touches the button (not the moment of release) to `raw/markers.csv`, and, together with its sample
number, to `synced/markers.csv`. Typical marks are a hammer tap and the start or end of a walk. The number of
marks is shown beside "Mark" on the button. The narrow segment at the right end of the **Mark** button
selects the label of the following marks: mark, tap (hammer tap), walk start, walk end, or a user-defined
text (at most 32 characters, with commas converted to spaces). The label is retained for subsequent
recordings.

### Touch lock

**Lock** on the bar blocks every tap while the charts continue to run, so that nothing is stopped or marked
by accident in a pocket. Hold the lock button for 1.5 s to release the lock. When Settings > General > *Lock
the touch screen while recording* is on, the lock engages automatically once per recording (a manual release
is not reversed). The lock is always released at **Stop**.

### Recording with the screen locked

A recording never requires the screen. It continues with the screen off or locked, and the notification
indicates that it is running. When Settings > General > *Show over the lock screen while recording* is on
(the default), the main screen is displayed without unlocking, with its charts, **Mark** and **Stop**, from
the start countdown until saving ends. This also applies when the countdown ended, or the recording started,
with the screen off. Between recordings, the lock screen protects the application as usual.

### Acoustic cues

*Start and stop beeps* (Settings > General > Start, on by default) assigns a distinct sound to each moment,
so that each moment can be identified by ear with the phone in a pocket. The sounds also serve as audible
marks for notes and video:

- Each countdown second: one short beep (0.12 s), with a light tick.
- End of the countdown: a quick falling two-note "dee-doo" (0.3 s), with a heavy click. The devices are being
  started at this point, and no device is recording yet.
- Every device recording: one long high beep (0.8 s), without vibration. This is the go cue. It occurs a few
  seconds after the end of the countdown (3.4 to 4.2 s in the phone tests with 13 Yost sensors and the ring).
  When the watch takes part, the Yost sensors are started at most 12 at a time, and the go cue occurs 26 to
  34 s after the end of the countdown (see [Recording](#recording)). The 5.32 s measured with the watch in
  version 1.4.0 predates this start order. With the phone alone, the go cue follows the end-of-count cue
  after a quarter of a second.
- Stop: two beeps (0.18 s each, 0.18 s apart).

The beeps play at the phone's notification volume. Turn this volume up, and do not set the phone to silent or
vibrate mode. With *Start and stop beeps* off, no beeps are played, and the countdown only vibrates.

**Hear the sounds** (Settings > General > Start, under *Start and stop beeps*) allows the sounds to be learned
before a trial. Nothing is recorded, and no device is accessed. Each sound has a card with its meaning and a
**Play** button: countdown second, end of countdown (NOT GO yet), GO, Stop and alert. Each is played with the
same sound and vibration as in a recording. **Play a start, as in a record** plays 10 countdown beeps 1 s
apart, the dee-doo, about 4 s of silence and the long GO beep. When the watch takes part, the silence in a
recording lasts 26 to 34 s instead. A large caption accompanies each step
("countdown 10" through "countdown 1", "devices starting: NOT GO", "wait", "GO"). **Play the end** plays the
two Stop beeps ("stopped"). The sounds use the same notification volume as a recording, and the volume keys
adjust it on this screen. Place the phone in a pocket and verify that the sounds are audible. The top card
shows the volume. It warns in red when silent mode, vibrate mode, Do Not Disturb or a volume of 0 would
prevent the actual cues from being heard. It warns in amber when *Start and stop beeps* or *Beep and vibrate*
is off. The demonstration does not play during a recording.

*Beep and vibrate* (Screen and alerts) is a separate setting. It alerts the user with a quick double chirp and
two long buzzes when a device requires attention: the ring is on its charger, or the ring cannot be reached for
at least the time set as *Charger alert after* in the Ring settings. It also alerts when a Yost sensor stops
recording or was switched off and on during a recording, when the ring stream cannot start, and when a start
at the end of the countdown fails. It also alerts when Android does not allow the application to run in the
background. For the watch, it alerts when the start command does not reach the watch, when the watch does not
start or stops recording, and when the watch is not recording 10 s after Record. A lost Yost link and a Yost
sensor that cannot be started are reported in the log without an alert.

## Galaxy Watch

The watch records its accelerometer, gyroscope and orientation into its own memory through a second
application, also named Quadruple Recorder. After **Stop**, the phone fetches the file and checks its length
and its cyclic redundancy check (CRC-32), so a weak Bluetooth link loses no samples. The application was
tested with a Galaxy Watch7 (model SM-L300) and requires Wear OS 3 or later. The watch must be paired to the
phone (the Galaxy Watch7 was paired through Galaxy Wearable), and Bluetooth must be on. The phone reaches the
watch application through Google Play services. This requires no application permission and no Scan.

### Installation (once)

Wear OS installs an application from outside the Play Store only over the Android Debug Bridge (adb), and
the Galaxy Watch7 has no Universal Serial Bus (USB) data port. The watch application
(`Quadruple_Recorder_Watch_1.4.2.apk`) is therefore installed from a personal computer (PC) over Wi-Fi, with
adb and the tool `tools/watch_adb.py`. The steps are given in
[Download and installation](../README.md#download-and-installation) in the README. Pairing the PC with the
watch is required once per PC.

### Preparation before each recording

Open Quadruple Recorder on the watch before **Record**. Opening it starts a service that keeps the
application running with the watch screen off. The watch screen shows the state ("Ready for the phone",
"Recording" with the elapsed time, "Stopping" or "Failed" with the reason), the streams with their rates and
sample counts, the battery, the time since the phone's last message, and the recordings kept on the watch.
The phone controls the recording, and the watch has only a **Close** button. **Close** is disabled while a
recording runs or a file is being sent. While the last recording is still kept on the watch, a first tap only
warns, and a second tap within 5 s closes the application.

When the watch application is closed and the phone sends a request to it, the watch shows the notification
"The phone app is asking for the watch. Tap to open Quadruple Recorder." Android may not allow the application
to start by itself, so tap the notification or open the application.

### The watch card on the main screen

The watch card shows one chip for the watch and a detail line with the selected streams and rates (for
example "accel 100 Hz · gyro 100 Hz · orient 100 Hz"). Between recordings, the chip shows one of the
following states:

| Chip | Meaning and action |
|---|---|
| ready | The watch application answers, and every selected sensor exists. |
| checking | The watch was found, or the screen became visible, within the last few seconds. The first response may not yet have arrived. Wait a few seconds. |
| open the app on the watch | The watch application does not answer or is closed. Open Quadruple Recorder on the watch. |
| watch app not installed | The watch is connected, but the watch application is missing. Install it (see above). |
| update the watch app | The phone application and the watch application use different protocol versions. Install the same version on both. |
| `no <sensor>` | The watch has no sensor of a selected type, for example "no uncalibrated accelerometer" on the Galaxy Watch7. Switch that option off in Settings > Watch. |
| no sensor chosen | No watch sensor is switched on in Settings > Watch. |
| busy | The watch is still recording or closing an earlier session. The phone asks it to stop. Try again in a moment. |
| left out | The watch chip was tapped to exclude the watch from the recording. Tap the chip again to include the watch. |
| out of reach | The watch was found before, but its Bluetooth link to the phone is down (see below). |
| fetching | The phone is fetching recordings kept on the watch. The chip may show the current step instead (for example "1 of 2: fetching 45 %"). Record waits until the fetch ends. |

During a recording, the chip shows "starting", "recording", "not answering" or, for example, "accel silent"
when the watch's status shows no new samples of a stream for 2 s. After **Stop**, it shows "saving" and
"fetching" with the percentage. "failed" indicates that the watch refused the start, stopped recording or did
not receive the start command. If the watch is not recording 10 s after **Record**, the phone alerts, and the
other devices no longer wait for the watch.

When no watch is connected to the phone, the card reads "no watch connected · check the pairing in Galaxy
Wearable". Tapping this line opens Settings on the Watch tab. **Record** refuses to start while the watch
takes part and is not ready, and the screen displays the reason with the prefix "Watch:", for example
"Watch: Open Quadruple Recorder on the watch."

### Settings > Watch

The switch *Galaxy Watch* in Settings > General > *Take part in Record* includes or excludes the watch (on by
default). The Watch tab holds the following cards:

- **Watch app**: how the watch takes part, how the file is checked, and the files that it produces.
- **Recordings kept on the watch**: the number of recordings that the watch keeps, and the row **Fetch
  recordings kept on the watch** (see below).
- **Sensors**: Accelerometer (`accel.csv`), Gyroscope (`gyro.csv`) and Orientation (`orientation.csv`, from the
  watch's rotation-vector sensor). All three are on by default.
- **Rate**: 25, 50 or 100 Hz (default 100 Hz), requested from Android on the watch for each sensor. A sensor
  whose maximum rate is lower runs at its maximum rate. The maximum rate of every motion sensor of the Galaxy
  Watch7 is 100 Hz.
- **Calibration**: *Uncalibrated accelerometer* and *Uncalibrated gyroscope* (off by default). Android then
  removes no bias or drift, and its estimate is written in extra columns. The Galaxy Watch7 has no
  uncalibrated accelerometer.
- **Orientation type**: *Game · no compass* (the default) uses the accelerometer and gyroscope only, so the
  heading does not change abruptly near steel. *Rotation · compass* adds the compass and gives the heading
  from north.
- **Chart shows**: Accel, Gyro or Orientation. The chart shows a thinned stream that the watch sends live,
  whereas the file holds every sample. During a recording, the watch chart keeps the stream chosen at
  **Record**.
- **This watch's sensors**: the model, the Android version, the version of the watch application, the battery,
  and each sensor with its top rate and its hardware buffer. The card asks the watch again every 2 s while the
  tab is shown.

### Recordings kept on the watch

The watch keeps a recording until the phone has fetched it completely and confirmed it, and it keeps at most
its 20 newest recordings. A recording stays on the watch when the fetch after **Stop** failed, or when the
phone application was closed while the recording ran. After a failed fetch, `raw/watch/info.txt` of the
session states that the recording remains on the watch. To retrieve such a recording, open Quadruple Recorder
on the watch and select Settings > Watch > **Fetch recordings kept on the watch** on the phone, between
recordings. Record waits while the fetch runs. Each recording is fetched and checked as at **Stop**, and the
row then reports the result of each recording:

- When the phone holds the clock record of the session, the comma-separated values (CSV) files and `info.txt`
  are written into `raw/watch/` of that session in Documents. The new `info.txt` retains the content of the
  `info.txt` written at **Stop**.
- Otherwise, the watch's own file `watch.trw` and a short `info.txt` are written into
  `Documents/<folder>/<name>_watch/`, without CSV files. This applies to a recording made with another phone
  or an older version of the application, to one whose clock record was lost, and to one whose clock was not
  measured.

Every file is read back from Documents and checked before the watch deletes its copy. The synchronized files
and `session.txt` of the session are not rebuilt.

### The watch and the Yost links

The watch uses classic Bluetooth, while the Yost sensors and the ring use Bluetooth Low Energy. The Yost
sensors keep every connection at a 30 ms interval, and no sensor setting changes this. In the tests of
2026-12-03 on the Galaxy A26, the phone's link to the watch timed out while all 13 Yost links and the ring
were held: in 2 of 6 idle periods of two minutes after Connect, and during the Yost download after **Stop**
in all 7 recordings. After some of these recordings, the watch link remained interrupted for minutes. With
only the charted Yost sensor held, and the other sensors started, stopped and downloaded at most 12 at a time,
the watch link remained connected after every save and during the download in 6 of 7 recordings. In the
seventh, a 60 s recording, the link was interrupted for less than a minute during the download and was
restored before the saving ended (see `docs/TESTS.md`).

The application therefore applies this rule automatically when the watch is included. The rule is decided at
**Connect**. If the watch is included in or excluded from the recording after Connect, the next recording uses
the configuration set at Connect, and a message in the log instructs the user to press **Disconnect** and then
**Connect**. The cost is a slower start, 26 to 34 s instead of about 5 s for 13 sensors. The ring, the Yost
sensors and the watch keep every sample either way.

### Interruption of the watch link after the Yost download

The phone's Bluetooth link to the watch can still drop for a short time while the Yost sensors download after
**Stop**. The watch's file is fetched before the Yost sensors are reconnected, so this interruption does not
affect the recording, and the watch link is restored after the download ends. A **Record** pressed while the
watch is out of reach is refused with a reason instead of leaving the watch out. In that case, either wait
until the watch chip shows "ready", or press **Disconnect** and then **Connect**, or tap the watch chip to
leave the watch out of the next recording.

## Recordings screen

<img src="images/screen_recordings.png" width="220" alt="Recordings: share a recording again as one ZIP or as files"> <img src="images/screen_light.png" width="220" alt="The light theme">

The list button at the top (left of the gear icon) opens **Recordings**. This screen lists the newest 100
recordings made with the application, newest first, with the date, duration, number of files, the verdict for
each device type, the number of synchronized rows and the marks of each. Older recordings leave the list, and
their files remain in Documents. A note in amber gives the reason why the synchronized files were not
written, or what was found while they were written. Tapping a card displays the details. **Share ZIP** and
**Files** share that recording again (see below). **Forget** removes the recording from the list only, and its
files remain in Documents. A recording whose copy to Documents failed is marked as such. Its files remain
inside the application. They are copied to Documents as `..._recovered` between recordings when the main
screen or the Recordings screen opens or returns to the foreground, or when the Settings screen opens (at most
every 20 s), or when the application next starts.

## Sharing

**Share** (on the bar between recordings, in the result details, or for each recording in Recordings) offers
two options:

- **One ZIP file**: the whole session is packed into `<session>.zip` with its folder structure preserved
  (`session.txt`, `raw/yost/...`, `raw/ring/...`, `raw/phone/...`, `raw/watch/...`, `synced/...`), and the
  phone's share sheet then opens. This option is intended for sending a session by e-mail, by chat or to a drive. The
  folder structure remains correct even when the session folder was renamed or moved in My Files. A dialog
  shows the packing progress. **Cancel** stops it at any moment, and nothing is then shared. If the screen is
  rebuilt in the meantime (a dark mode switch, a font size change) or turned off, the packing continues, and
  the share sheet opens when the application returns to the foreground within 10 minutes of the end of the
  packing. After that time, the ZIP file must be requested again with **Share** > **One ZIP file** or with
  **Share ZIP** in Recordings, and the session is packed again.
- **The files, each on its own**: every file of the session as a separate attachment (no folders).

Files that are no longer in Documents (moved or deleted in My Files) are omitted, and the application reports
how many were omitted.

## Output files

The files are stored on the phone in `Documents/Quadruple_Recorder/<date_time>[_<test>_runNN]/`, which is
accessible through My Files or over USB. A phone that saved settings under an earlier
version keeps the folder set there (by default `Documents/Triple_Recorder`). The folder is set in Settings >
General.

| File | Content |
|---|---|
| `synced/` | **Recommended starting point**: every device on one uniform time grid (see below) |
| `session.txt` | Start time, the time at which every device was recording, the stop, the verdict for each device type, the synchronized files and the marks, followed by the details for each type |
| `log.txt` | Every message that the application reported during the session |
| `raw/yost/YL-TSS-07xx.csv` | Data as recorded: `t_s`, the sensor's own time stamp in microseconds (`time64`), then the channels selected in Settings (default: tared orientation quaternion `qx,qy,qz,qw`, corrected acceleration in g `cAx,cAy,cAz`, corrected angular rate in rad/s `cGx,cGy,cGz`), at the logging rate |
| `raw/yost/info.txt` | For each sensor: firmware, battery, rows, clock offsets at start and stop, drift, download checks, and the settings written and restored |
| `raw/ring/<ring>/accel.csv` | Data as recorded: `time_iso`, `unix_ms`, `t_s`, x/y/z in g (chip axes), magnitude, tilt (`roll_deg`, `pitch_deg`), `still` (1 when the magnitude lies within 0.1 g of 1 g, the condition under which the tilt is valid), raw counts, `link`, `seq` (sample number), `slot`, `rx_t_s` (arrival time of its packet) |
| `raw/ring/<ring>/info.txt` | Segments, rate, missed samples, link quality and the verdict |
| `raw/phone/accel.csv`, `gyro.csv`, `orientation.csv` (`mag.csv`) | Data as recorded: `t_s`, then x/y/z in g (accelerometer) or in rad/s (gyroscope), the quaternion and yaw/pitch/roll in degrees (orientation), and uT (magnetometer) |
| `raw/phone/info.txt` | For each sensor: name, maximum rate, measured rate, gaps, axes and units |
| `raw/watch/accel.csv`, `gyro.csv`, `orientation.csv` | Data as recorded by the watch, with the same columns as the phone's files: `t_s,x_g,y_g,z_g`, `t_s,x_rad_s,y_rad_s,z_rad_s` and `t_s,qw,qx,qy,qz,yaw_deg,pitch_deg,roll_deg` (with extra columns for the uncalibrated sensors and the rotation vector with compass). Each watch time is mapped onto the phone's clock |
| `raw/watch/info.txt` | The watch and its sensors, the requested and measured rates, gaps, the clock measurements and the mapping with its uncertainty, the transfer (length and CRC-32 check, number of attempts) and the status of the watch's own copy |
| `raw/watch/clock.txt` | The mapping of watch time to `t_s`, in a form that a program can read |
| `raw/watch/watch.trw` | Present only when the check of the fetched file did not pass: the watch's own recording file as fetched |
| `raw/markers.csv` | The marks made during the recording (**Mark** button): number, label, `t_s` |

### Synchronized files (`synced/`)

The devices do not start at the same instant. The phone starts immediately, the Yost sensors after about
1 s, and the ring after about 4 s. The devices also do not sample synchronously, because each runs on its own
clock at its own rate (`info.txt` lists the measured rate of each device). The `synced/` folder places all of
them on one uniform time grid:

- Every data file (the device files listed below, `all_accel.csv` and `all_data.csv`) starts at `sample` 0,
  `t_s` 0.00, and all of these files have the same number of rows.
- Sample 0 is the same instant in every file: the first moment at which the data of every device fill the
  whole window of the resampling filter (see *Method* below). It lies at the first sample of the device that
  sets it, plus that device's filter half-width and one of its sample intervals (0.17 s for a 100 Hz device on
  a 100 Hz grid). A device that started more than 15 s late or stopped more than 10 s early does not set it
  (see below). `info.txt` names the device that set this instant, and the device that set the last row.
- At 100 Hz, sample 100 is at 1.00 s, sample 200 at 2.00 s, and so on (the rate is set in Settings: 50, 100
  or 200 Hz).
- `yost_YL-TSS-07xx.csv`, `ring.csv` (with two rings: `ring_<its raw folder>.csv`), `phone_accel.csv`,
  `phone_gyro.csv` and `phone_orientation.csv` (and `phone_mag.csv` when the magnetometer is on),
  `watch_accel.csv`, `watch_gyro.csv` and `watch_orientation.csv` contain the values of each device on that
  grid. The Yost time stamp column is omitted.
- `all_accel.csv` contains the acceleration of every device side by side in g (columns such as
  `yost_YL-TSS-0711_x`, `ring_x`, `phone_accel_x` and `watch_accel_x`), ready for a cross-check or for an
  alignment by a hammer tap.
- `all_data.csv` combines the synchronized device files in one file. It holds every column of every device
  file listed above, side by side on the same rows, each named `<file>_<column>`. Examples are
  `yost_YL-TSS-0711_qx` to `_qw`, then `yost_YL-TSS-0711_cAx`, `yost_YL-TSS-0711_cGx`, `ring_x_g`,
  `phone_accel_x_g`, `phone_gyro_x_rad_s`, `phone_orientation_qw`, `phone_orientation_yaw_deg`,
  `watch_accel_x_g`, `watch_gyro_x_rad_s` and `watch_orientation_qw`, each followed by the related columns.
  With the three default watch files, the watch contributes 13 columns, from `watch_accel_x_g` to
  `watch_orientation_roll_deg`. Every channel selected for each sensor is therefore included, with the
  same values as in that device's own file. The file is about as large as all the device files together. A
  recording made before version 1.3.4 has no such file. On a PC,
  `python tools/make_all_data.py <session folder>` writes it from that recording's `synced/` files. Only
  `raw/` contains the actual sample times of each device, the Yost time stamp and the ring's optional check
  files (`optical.csv`, `packets.csv`). The same holds for the following columns of the ring's `accel.csv`:
  the wall-clock times (`time_iso`, `unix_ms`), the tilt (`roll_deg`, `pitch_deg`, derived from its x, y and z
  values), the `still` flag, the raw counts and the packet columns (`link`, `seq`, `slot`, `rx_t_s`). If the
  phone has insufficient free storage to write `all_data.csv`, the application omits it, reports this in
  `info.txt` and keeps every other synced file. The same command then creates the file on a PC.
- `markers.csv` contains, for each mark, the session time, the synced time, the sample number and
  `in_synced` (1 means that the sample is in the files, and 0 means that the mark was made before sample 0
  or after the last row). `info.txt` describes how the files were made, the rate of each device, its data
  span and empty values, and any problems.

**Method:** each column is resampled from its actual sample times onto the grid with a band-limited
(windowed-sinc) filter. The filter extends over 16 sample intervals on each side at the lower of the device's
rate and the grid rate, and its cutoff is 0.9 times half of that rate. It therefore has the same length in
time for every device that samples at least as fast as the grid. A slower device, for example a ring at 12.5,
25 or 50 Hz or the phone at 50 Hz on a 100 Hz grid, receives a longer filter with a lower cutoff. On a 100 Hz
grid, the amplitude response is flat up to 35 Hz (0.96 at 40 Hz). This response is the same for a 100, 125 or
500 Hz device, so modal content is not changed, and a faster device cannot alias. Quaternions retain unit
length, angles are unwrapped, and integer-valued columns take the nearest sample. A value of a continuous
signal, an angle or a quaternion is computed only where the device's samples cover the whole window of the
filter (0.16 s on each side at 100 Hz). Around a gap in a device's file, and before or after its data, such
values are left empty as not a number (`NaN`) and are never filled in. An integer-valued column takes the
nearest sample when one lies within the half-width of the filter (0.16 s at 100 Hz), also near a gap or the
ends of the data, and is `NaN` otherwise. A device with a rate below 5 Hz (a ring on stock firmware) is
excluded from `synced/`, and the application reports the exclusion. The synchronization does not change the
files in `raw/`, which remain the reference. When the Yost files in `raw/yost/` are written, however, they are
cut to the stretch that the Yost sensors recorded together: from the latest first sample of all Yost sensors
to the earliest last sample of those that recorded until they were stopped. Their row counts are then made
equal when they differ by at most 5 rows. The complete recording remains on each sensor in `/DATA`.

**A device that stops early or starts late** (for example, a Yost sensor whose battery is depleted, or a
ring whose link is permanently lost) is treated as follows. If it started more than 15 s after the median
first sample of all devices or stopped more than 10 s before their median last sample, it does not shorten
the synchronized files of the other devices. Its file then contains `NaN` outside its data, and `info.txt`
and session.txt name the device with its data span. The normal stagger (the ring starting a few seconds
after the Yost sensors) is not such a case. A device that starts or stops within these limits can set
sample 0 or the last row of every synchronized file. `info.txt` and session.txt name it when its data start
more than 8 s after the median first sample or end more than 5 s before the median last sample. A Yost
sensor that starts late also moves the first row of every file in `raw/yost/`, because these files are cut
to the stretch that all Yost sensors recorded.

If the synchronized files cannot be written (because the devices recorded together for too short a time, or
because of an error), no `synced/` folder is written. The reason is given in session.txt and log.txt. Apart
from the omission of `all_data.csv` described above, a partial `synced/` folder is never written: the files
are written into a working folder, which becomes `synced/` only after every file has been written. The `raw/`
folder is complete in either case.

**Hammer tap:** press **Mark** at the moment of the tap (or perform the tap with the phone in view of the
Yost sensors' charts). The mark's sample number in `synced/markers.csv` identifies the corresponding position
in every file. Check `in_synced`: a mark made while the devices were still starting lies before sample 0 and
appears in no synced file, although its time remains in `raw/markers.csv`.

**Time:** every raw `t_s` value counts seconds from the start of the recording (the press of **Record**, or
the end of its countdown) on the phone's elapsed-time clock. Phone samples carry the time stamps of the
sensor driver. Ring samples are evenly spaced at the measured rate of the chip and fitted to their arrival
times (written to a resolution of 1 µs). Yost samples use the sensor's microsecond clock, which is set at
**Record** and measured again at **Stop**. The drift between these two measurements is corrected linearly.
`raw/yost/info.txt` gives the measurement round-trip time for each sensor, which bounds its offset error.
Watch samples carry the time stamps of the watch's sensor driver on the watch's own clock. The phone measures
the offset between the two clocks with 20 pings after the start and 20 after the stop, keeps the shortest round
trip of each burst, and maps every watch time linearly onto the phone's clock. `raw/watch/info.txt` gives both
measurements and the stated bound, which is half the larger of the two round trips. The round trips measured
in the tests were 38.7 to 68.5 ms.

**Phone orientation** is the output of Android's own sensor fusion (about 125 Hz), which occasionally skips
an update. Such skips are reported but not counted as data loss, because the accelerometer and gyroscope
data from which the orientation is computed are complete. In `synced/phone_orientation.csv`, each skip
leaves about 0.3 s empty (`NaN`), and `info.txt` reports the number of these rows. The watch orientation comes
from Samsung's sensor fusion and is treated in the same way. In the second test recording of 2026-12-03 (all
four device types, 60 s), 4 skipped updates of the watch orientation left 124 rows of
`synced/watch_orientation.csv` empty. In the retest after the review fixes, 3 skipped updates left 93 rows
empty.

## Settings (gear icon at the top right)

<img src="images/settings_general.png" width="200" alt="General"> <img src="images/settings_yost.png" width="200" alt="Yost: rate and channels"> <img src="images/settings_yost_sensors.png" width="200" alt="Yost: live chart and sensor settings"> <img src="images/settings_ring.png" width="200" alt="Ring"> <img src="images/settings_phone.png" width="200" alt="Phone"> <img src="images/settings_watch.png" width="200" alt="Watch: sensors, rate and the recordings kept on the watch"> <img src="images/settings_sync_lock.png" width="200" alt="General: note, synchronized files, recording with the screen locked">

Changes are saved immediately. Most changes made during a recording apply to the next recording. Changes to
the charts, the alerts, the display over the lock screen, the touch lock, keeping the screen on and the theme
take effect during the recording. The stream of the watch chart is the exception: it is fixed at **Record**.

- **General:** the participating device types (including the switch *Galaxy Watch*), the duration (until
  **Stop** or a set number of seconds), the start countdown, the start and stop beeps, and the test name, run
  number, folder and note. This page also contains the synchronized files (on or off, 50 / 100 / 200 Hz),
  display over the lock screen, the touch lock, alerts (beep and vibrate), keeping the screen on, the chart
  width, the theme, and **About and license**.
- **Yost:** the logging rate, the number of links held at once, the channels (for all sensors, or for each
  sensor), the live chart channel and reads per second, and a catalogue of TSS-3 sensor settings. These
  settings are range, sample rate, oversampling and smoothing for each of the accelerometer, gyroscope and
  magnetometer, and the primary components. They also include magnetometer bias calibration, orientation
  filter, orientation smoothing, the use of each component in the orientation, axis and Euler order, power
  mode, and light-emitting diode (LED) mode and colour. "Other settings" accepts further settings as
  `key=value;key=value`. The application does not write the following keys, which belong to the
  application, would change the sensor permanently or would start streaming: `timestamp`, `commit`,
  `default`, `pts_default`, `reboot`, `restart`, `bootloader`, and keys that begin with `header`, `log_`,
  `stream_` or `debug_`. It names such keys in a warning in the log. An empty field keeps the sensor's own
  value. Nothing is saved to the sensors' flash memory, and their own settings are restored at Disconnect
  when "Restore after" is on. Tare at Record is optional.
- **Ring:** the rate (12.5 / 25 / 50 / 100 Hz), the pause of the ring's heart-rate log while recording (it
  must be on for lossless acquisition at 100 Hz), the watchdog, alerts and decoding. Only accel.csv is
  written by default. The optical files, which hold photoplethysmography (PPG) and peripheral oxygen
  saturation (SpO2) data, and the packet files can be switched on for checks.
- **Phone:** the sensors used, the rate (50-500 Hz), uncalibrated accelerometer and gyroscope data,
  orientation with or without the compass, the content of the phone chart, and the phone's sensor list.
- **Watch:** the watch sensors, their rate (25 / 50 / 100 Hz), uncalibrated accelerometer and gyroscope data,
  the orientation type, the content of the watch chart, the watch's sensor list, and **Fetch recordings kept on
  the watch** (see [Settings > Watch](#settings--watch)).

**Theme** (General > Theme): Dark (the default, for work at night and reduced glare), Light (more legible in
sunlight) or Follow phone (follows the phone's dark mode setting). The screens change immediately.

<img src="images/screen_about.png" width="200" alt="About and license">

**About and license** (at the end of General) displays the version, the copyright notice, the license terms
followed by the list of contributors, and the third-party notices (the same texts as `LICENSE`,
`CONTRIBUTORS.md` and `THIRD_PARTY_NOTICES.md` in the repository).

## Troubleshooting

- If a Yost sensor does not respond at Connect, move it closer or charge it, press Disconnect, and then press
  Connect (the button reads Disconnect while any device is held). Alternatively, tap its chip to exclude it.
  At Connect, the application makes up to three connection attempts to each sensor. A sensor that has not
  answered after these attempts is tried again in a second round, again with up to three attempts, after a
  pause of 2 s.
- If the ring shows "on charger", lift it off the charger. If it shows "not reachable", touch it briefly to
  its charger. The application then reconnects automatically.
- A Yost sensor that cannot be reached at **Stop** keeps its recording in its memory (`/DATA`). The
  application reports this and stops that unfinished onboard recording the next time that it configures the
  sensor.
- An unfinished session (the application was closed during saving), or a session whose copy to Documents
  failed, is copied to Documents as `..._recovered`. The copy takes place between recordings when the main
  screen or the Recordings screen opens or returns to the foreground, or when the Settings screen opens (at
  most every 20 s), or when the application next starts. While such a copy is in progress, **Record** does not
  start a recording. It displays `Copying an earlier recording to Documents. Try again in a moment.`, and
  **Record** must be pressed again after the copy has finished.
- If the result card or the Recordings screen reports in amber that the synchronized files were not written,
  the raw files are still complete. The reason is given in the card's details and in `log.txt`.
- Only **Cancel**, the large number or Back cancels a start countdown, and each cancellation produces two
  vibrations. Two short buzzes felt in the pocket therefore indicate that nothing is recording.
- If **Record** reports "Watch: Open Quadruple Recorder on the watch.", open the watch application and press
  **Record** again. If the watch card reads "no watch connected", check the pairing in Galaxy Wearable and
  that Bluetooth is on. If it reads "out of reach", see
  [Interruption of the watch link after the Yost download](#interruption-of-the-watch-link-after-the-yost-download).
- If the watch file was not received completely at **Stop**, the recording remains on the watch. Fetch it with
  Settings > Watch > **Fetch recordings kept on the watch** while the watch application is open (see
  [Recordings kept on the watch](#recordings-kept-on-the-watch)).
