# Detecting a Pixel Camera video recording: decision and measurements

Issue #1500: while Pixel Camera records a video, it puts a pause control where its gallery button sits, and GB4PC's button covers it.
This file records how GB4PC is to tell that a recording is under way, and every measurement taken while deciding.
It keeps measurements that the decision did not need, for later decisions about Pixel Camera's behavior.

Measured 2026-12-29 to 2026-12-31.
Code citations are to commit `ae9bc0d`.
"10.4" and "9.0" are versions of the Pixel Camera app: 10.4.119 as shipped on a Pixel 11 with Android 17, and 9.0.115 as shipped on a Pixel 8 with Android 14.

## Decision

GB4PC suppresses its button while either of two signals says Pixel Camera is recording.
A suppressed button is not drawn and takes no touches, and the overlay stays active.

1. **Microphone.**
   `AudioManager` reports an active recording whose client audio source is `CAMCORDER`.
2. **File.**
   MediaStore holds a pending video row owned by `com.google.android.GoogleCamera` whose file has any space allocated, that is, `st_blocks > 0`.
   (`st_blocks` counts 512-byte units, so 8 blocks are 4 KB.)
   The signal lasts until that row is published or deleted.

The button returns when neither signal holds.

Reading another app's video row needs `READ_MEDIA_VIDEO` on API 33 and later.
The maintainer approved asking for it.

### Why two signals

Seconds from the record tap until each signal turns on, on the two physical Pixels:

| Mode                     | Microphone | File                               |
| ------------------------ | ---------- | ---------------------------------- |
| Video, Blur, Slow Motion | 0.3 to 0.5 | 0.8 to 2.5                         |
| Long-press video         | about 0.5  | 3.2 to 3.5                         |
| Pan                      | not used   | 1.3                                |
| Time Lapse               | not used   | 0.1 to 0.6 on 10.4; about 7 on 9.0 |

Through a pause the row stays pending, so the file signal holds; the microphone also stayed on in the modes that use it.
After the stop tap, the row's publish notification, the later of the two signals to clear, came within 0.04 to 1.0 s.

### Options rejected

- **Microphone alone.**
  Pan and Time Lapse never opened the microphone, in any run.
- **File alone.**
  It lags the microphone by 0.5 to 3 s in every mode with sound, and it needs the new permission.
- **A new pending row means a recording.**
  Entering Video mode inserts the row; in two runs it then sat empty for 13 and 14 s until the record tap.
  The button would vanish on entering Video mode.
- **A size threshold above zero.**
  On 10.4 a time lapse took 11 s to pass 64 blocks (32 KB) in one run, and had not passed it after 7 s in two others.
  It took 3.9 to 5.8 s to pass 16 blocks (8 KB), the highest reading of an idle file on the emulators (see "Limits").
- **Growth since the first reading, in place of an absolute threshold.**
  In two of three 10.4 time lapses the first reading already showed 8 blocks.
  It was taken 0.1 s after the row appeared in one and 0.5 s in the other, and the next increase came 4.4 s and 3.4 s after it.
  Detection would come at about 4 s, not within 0.6 s.
- **Stalled growth as the sign of a pause or a stop.**
  Growth is uneven while recording: video on 9.0 was written about once a second, and a time lapse showed no growth for seconds at a time.
- **The file's size, from `st_size` or the `_size` column.**
  Both lag or stand still while the file grows.
- **Reading the file.**
  MediaProvider refuses to open another app's pending file.
- **Two rows inserted together as the sign of a time lapse.**
  It held in all six time lapses, but it rests on an unexplained habit of the app, and only the 7 s delay on 9.0 would need it.
- **More audio sources (`MIC`, `VOICE_COMMUNICATION`), with a record of the captures already running when the camera opened.**
  Every recording measured used `CAMCORDER`.
  With `CAMCORDER` alone, a phone call during camera use does not suppress the button, and a recording that used another source is still caught by the file signal.
- **An accessibility service that reads Pixel Camera's controls.**
  It would be exact (the controls have stable ids; see "Controls"), but SPEC.md Appendix A3 already weighs that permission as too heavy.
- **Deactivating the overlay while recording.**
  Deactivation ends a locked secure session ([`OverlayServiceLogic.kt:345`](../app/src/main/java/com/gb4pc/service/OverlayServiceLogic.kt#L345)) and discards the thumbnail the button shows.

Other signals were ruled out from Android's source alone, with nothing measured: usage events for foreground services, app-op watchers (they need a privileged permission), `FileObserver`, playback callbacks, and outside-touch events (coordinates are zeroed for another app's window).

### Limits

- Without `READ_MEDIA_VIDEO`, only the microphone signal works, so Pan and Time Lapse recordings are not detected.
- On 9.0, a time lapse is detected about 7 s after it starts.
- Until the first signal arrives the pause control is covered, for the times in the table above.
- A long-press video also suppresses the button, although Pixel Camera shows nothing in that place while one records.
- **`st_blocks > 0` assumes that an empty file occupies nothing.**
  That held on both physical Pixels, where an idle row read 0 blocks for 13 and 14 s.
  On the emulator images an empty pending file read 8 blocks, and 16 once a `MediaRecorder` was prepared on it.
  On a filesystem like that, the rule suppresses the button for as long as an idle row exists, which in Video mode is from entering the mode.
  If a Pixel turns out to behave so, the rule needs replacing; "Options rejected" gives what a threshold or a growth test would cost.
- Reading the disk usage of another app's pending file is not a documented allowance.
  It worked on every release tried: API 30, 33, 35, 36, 37.0, and 37.2 on emulators, and API 34 and 37 on physical Pixels.

## What was measured, and how

Two probes produced the numbers below.

| Label | What ran                                                              | Devices                                                                      | Run                                                                                               | Probe commit |
| ----- | --------------------------------------------------------------------- | ---------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------- | ------------ |
| E1    | Stand-in camera app and observer app                                  | Emulators, API 30, 33, 35, 36                                                | [52609959265](https://github.com/aunger/gallery-button-for-pixel-camera/actions/runs/52609959265) | `6bb2757`    |
| E2    | The same, with an idle recorder and two time lapses                   | Emulators, API 35, 37.0, 37.2                                                | [52610898658](https://github.com/aunger/gallery-button-for-pixel-camera/actions/runs/52610898658) | `a38f95a`    |
| P1    | Instrumentation test driving the real Pixel Camera, then GB4PC on top | Pixel 11, Android 17 (`CD1A.261005.003`), Pixel Camera 10.4.119.918693739.13 | [52918737676](https://github.com/aunger/gallery-button-for-pixel-camera/actions/runs/52918737676) | `35844f6`    |
| P2    | The same test, more modes                                             | Pixel 8, Android 14 (`AP2A.240605.024`), Pixel Camera 9.0.115.554144671.19   | [52919588772](https://github.com/aunger/gallery-button-for-pixel-camera/actions/runs/52919588772) | `103848f`    |
| P3    | The same test, every mode, with a pause                               | Pixel 11, as P1                                                              | [52920415449](https://github.com/aunger/gallery-button-for-pixel-camera/actions/runs/52920415449) | `6cc5808`    |

The emulators were `google_apis` x86_64 images on GitHub's runners, started with `-no-audio`.
The Pixels were physical devices in Firebase Test Lab, with the Pixel Camera each came with.
GitHub keeps run logs for a limited time (90 days by default), and the Test Lab screenshots were uploaded to last 14 days; the numbers here are the durable copy.

**The stand-in (E1, E2)** inserted a pending video row in `DCIM/Camera`, opened it, and recorded into it with `MediaRecorder` (H.264 from a surface at 640x480 and 2 Mbit/s, with `CAMCORDER` audio or none).
A second app, a foreground service holding `READ_MEDIA_VIDEO`, logged what it could see.
Both are in the directory `probe-1500/` at commit [`a38f95a`](https://github.com/aunger/gallery-button-for-pixel-camera/commit/a38f95a).

**The real-camera test (P1 to P3)** ran inside GB4PC's debug build, with `READ_MEDIA_VIDEO` added to it.
It started Pixel Camera by intent, switched modes and pressed controls by tapping the screen positions that the accessibility tree reported, and logged change notifications, microphone callbacks, and each pending row.
It is `app/src/androidTest/java/com/gb4pc/probe/RealPixelCameraProbe.kt` on the branch [`gcloud-test-lab`](https://github.com/aunger/gallery-button-for-pixel-camera/tree/gcloud-test-lab), with its workflow in `.github/workflows/probe-1500.yml`.

Neither probe is reachable from `main`, so both last only as long as a branch or pull request refers to them.

Limits of the timing:

- Rows were read every 0.5 s, and only changes were logged, so a file reading can be up to 0.5 s later than the event.
- Times are counted from the log line written when the tap command returned.
  The touch landed up to 0.1 s before that line: row inserts appear up to 0.08 s ahead of it, which is why some times below are negative.
- A long press was sent as a 7 s hold, and is counted from the moment the command was issued, which is earlier than the touch by an unknown fraction of a second.
- Every mode was recorded once or twice.
  The time lapses are the exception: three on each version.
- The phones faced a dim, still scene.
  Pixel Camera showed "Frame rate reduced to improve video quality", and file growth, above all in a time lapse, depends on the scene.

## Pixel Camera on physical Pixels

### Controls

Bounds are in pixels, as `[left,top][right,bottom]`.
The ids were the same on both versions.

| Control                                                   | Pixel 11, 1080x2424 (10.4) | Pixel 8, 1080x2400 (9.0) |
| --------------------------------------------------------- | -------------------------- | ------------------------ |
| `thumbnail_button`, the gallery button                    | `[141,1725][288,1872]`     | `[151,1729][288,1866]`   |
| `pause_resume_button`, while recording                    | `[141,1725][288,1872]`     | `[151,1729][288,1866]`   |
| `shutter_button`                                          | `[406,1665][674,1933]`     | `[406,1664][674,1932]`   |
| `camera_switch_button`, when idle                         | `[792,1725][939,1872]`     | `[792,1729][929,1866]`   |
| `snapshot_button`, in the switch button's place recording | `[796,1729][935,1868]`     | `[792,1729][929,1866]`   |

- The pause control takes the gallery button's exact bounds in Video, Blur, Pan, Slow Motion, and Time Lapse on 10.4, and in Video, Slow Motion, and Time Lapse on 9.0.
- During a long-press video in Photo mode the place is empty: neither control is present.
- The gallery button is back once the recording has stopped; how soon after the tap was not timed.
- Content descriptions: "Photo gallery"; "Pause recording" and "Resume recording"; on the shutter "Start video", "Stop video", "Start time lapse", "Start slow motion", "Start cinematic blur".
  A Pan recording is also labeled "Start video".
- Timers: `recording_timer` reads "00:07", and "PAUSED 00:08" while paused; a time lapse adds `output_timer`; a long press shows `long_shot_recording_timer`.
- In one run on 10.4 the shutter's id was `ComposeShutter`, after Pixel Camera was started a second time.
- In Video mode on 10.4, the key event `KEYCODE_CAMERA` started a recording.
- Pixel Camera opens with a first-run dialog on each fresh device: a "Done" button (`getting_started_dialog_button` on 10.4, `button1` on 9.0), and on 9.0 an "OK" (`got_it_button`) on entering Video mode.
- The mode strip scrolls, so a mode's label can be off screen (Pan and Blur on 9.0 after Time Lapse was chosen).

The gallery button's center is at 19.9% of the width and 74.2% of the height on the Pixel 11, and at 20.3% and 74.9% on the Pixel 8.
Its side is 13.6% and 12.7% of the width, respectively.
GB4PC's defaults in code are x=20, y=75, size=15 ([`Constants.kt:7`](../app/src/main/java/com/gb4pc/Constants.kt#L7)); SPEC.md PS-02 still says 13.0, 91.5, 11.5.
On the Pixel 11 the code's defaults put GB4PC's button at `[135,1737][297,1899]`, leaving the top 12 px of Pixel Camera's control showing; P1's screenshot shows that strip.

### From the record tap to each signal

Seconds after the record tap; a negative time is an event logged just before the tap line (see "Limits of the timing").
"First allocation" is the first reading with `st_blocks` above zero, with the block count in parentheses.

| Mode             | Version | Run | Row inserted                                     | Microphone on | First allocation | After that                                                    |
| ---------------- | ------- | --- | ------------------------------------------------ | ------------- | ---------------- | ------------------------------------------------------------- |
| Video            | 10.4    | P1  | 13.2 s before the tap, on entering Video mode    | 0.36          | 1.80 (2,160)     | about 5,000 blocks/s                                          |
| Video            | 10.4    | P3  | 0.02; the row from entering the mode was deleted | 0.41          | 1.72 (912)       | about 5,500 blocks/s                                          |
| Video            | 9.0     | P2  | 14.1 s before the tap, on entering Video mode    | 0.34          | 2.49 (5,408)     | about 4,900 blocks once a second, flat in between             |
| Blur             | 10.4    | P3  | 0.01                                             | 0.48          | 1.59 (64)        | about 2,900 blocks/s                                          |
| Pan              | 10.4    | P3  | -0.02                                            | not used      | 1.29 (744)       | about 5,300 blocks/s                                          |
| Slow Motion      | 10.4    | P3  | -0.07                                            | 0.33          | 0.79 (280)       | about 8,200 blocks/s                                          |
| Slow Motion      | 9.0     | P2  | -0.08                                            | 0.31          | 1.22 (4,472)     | about 7,600 blocks/s                                          |
| Time Lapse       | 10.4    | P1  | 0.00 and 0.01 (two rows)                         | not used      | 0.56 (8)         | reached 16 at 4.7 s, 24 at 5.8 s, 56 at 10.0 s, 120 at 11.1 s |
| Time Lapse       | 10.4    | P3  | 0.00 and 0.01 (two rows)                         | not used      | 0.10 (8)         | reached 24 at 4.5 s, 32 at 5.1 s, 56 at 6.8 s                 |
| Time Lapse       | 10.4    | P3  | 0.00 and 0.02 (two rows)                         | not used      | 0.53 (8)         | reached 24 at 3.9 s, 32 at 5.0 s, 48 at 7.3 s                 |
| Time Lapse       | 9.0     | P2  | -0.03 and -0.01 (two rows)                       | not used      | 7.21 (7,296)     | no change in the 1.1 s before the stop                        |
| Time Lapse       | 9.0     | P2  | 0.01 and 0.02 (two rows)                         | not used      | 6.89 (7,192)     | no change in the 1.1 s before the stop                        |
| Time Lapse       | 9.0     | P2  | -0.01 and 0.04 (two rows)                        | not used      | 7.32 (7,200)     | no change in the 1.0 s before the stop                        |
| Long-press video | 10.4    | P3  | 0.48                                             | 0.47          | 3.50 (872)       | about 2,700 blocks/s                                          |
| Long-press video | 9.0     | P2  | 0.46                                             | 0.51          | 3.20 (40)        | about 3,100 blocks once a second, flat in between             |

In both P3 time lapses, the 8 blocks were already there at the first reading of the row.
Pan and Blur were not reached on 9.0: the test did not find their labels, and recorded a time lapse instead (the second and third 9.0 time lapses above).

### When Pixel Camera opens the microphone

- Every microphone entry had client audio source 5 (`CAMCORDER`) and was not silenced.
- No entry appeared while idle, over about 12 s in Photo mode and 13 to 14 s in Video mode, on either version.
  The Pixel 11 was at its default settings.
- The entry stayed through a pause in Video, Blur, and Slow Motion on 10.4.
- "Stopping" gives when it disappeared.

### The pending row

- The owner is `com.google.android.GoogleCamera`, and `is_pending` is 1 until the recording is saved.
- Pending names look like `_PXL_5942bf7886d8482296a6499359656ff6.mp4` on 10.4 and `_PXL_1240011456861_1798700373083_1240011954623.mp4` on 9.0.
- A saved row is renamed to `PXL_20261231_065304554.mp4`: the UTC time at which the row was inserted, not when recording began.
  A long-press video ends in `.LS.mp4`.
- Starting Pixel Camera with the `VIDEO_CAMERA` intent inserted a row 0.04 to 0.08 s after the launch command returned, on both versions.
  It read 0 blocks for as long as Pixel Camera was idle.
- In P1 and P2 the recording went into that row.
  In P3 the tap deleted it and inserted another within 2 ms.
  The cause was not established: P3 had recorded a long-press video first, but so had P2.
- After a recording stopped, no new row appeared while Pixel Camera stayed idle in Video mode (6 to 8 s, three runs).
- Choosing a mode from the mode strip inserted no row; the row came with the record tap.
- Photo mode inserted no video row while idle.
- Of a time lapse's two rows, inserted 5 to 40 ms apart, one received the recording.
  The other stayed at 0 blocks and was deleted at the stop.
  Which of the two received the recording varied.
- Through the file's path, `st_size` moved in steps and lagged `st_blocks`; a reading of 8 blocks with a size of 0 was seen.

### Pausing (10.4 only)

| Mode        | Run | Growth continued after the pause tap for | While paused, after that                                    | Microphone |
| ----------- | --- | ---------------------------------------- | ----------------------------------------------------------- | ---------- |
| Video       | P1  | 1.04 s                                   | not read again until after the resume: 160 more blocks then | stayed on  |
| Video       | P3  | 1.32 s                                   | no change in 2.8 s                                          | stayed on  |
| Blur        | P3  | 1.11 s                                   | no change in 3.0 s                                          | stayed on  |
| Pan         | P3  | 1.00 s                                   | no change in 3.2 s                                          | not used   |
| Slow Motion | P3  | 0.53 s                                   | no change in 3.6 s                                          | stayed on  |
| Time Lapse  | P3  | 0.42 s (8 more blocks)                   | no change in 3.7 s                                          | not used   |
| Time Lapse  | P3  | 0.32 s (16 more blocks)                  | no change in 3.8 s                                          | not used   |

The row stayed pending through every pause.
After a resume (P1 only), growth was read again 1.69 s after the tap.

### Stopping

Seconds after the stop tap.
"Saved" is the change notification for the row; a reading of `is_pending = 0` followed it by 0.1 to 0.5 s.

| Version | Mode        | Stopped while | Microphone off | Saved            |
| ------- | ----------- | ------------- | -------------- | ---------------- |
| 10.4    | Video       | recording     | 0.89           | 1.00             |
| 9.0     | Video       | recording     | 0.71           | 0.97             |
| 9.0     | Slow Motion | recording     | 0.26           | 0.53             |
| 10.4    | Time Lapse  | recording     | not used       | 0.07             |
| 9.0     | Time Lapse  | recording     | not used       | 0.11, 0.12, 0.15 |
| 10.4    | Video       | paused        | 0.06           | 0.14             |
| 10.4    | Blur        | paused        | 0.04           | 0.13             |
| 10.4    | Pan         | paused        | not used       | 0.11             |
| 10.4    | Slow Motion | paused        | 0.08           | 0.16             |
| 10.4    | Time Lapse  | paused        | not used       | 0.04, 0.05       |

- A long-press video was saved 0.86 s (10.4) and 0.88 s (9.0) after the microphone entry disappeared.
- Saving produced three notifications for the row, within 5 ms: two with flags 9 and one with flags 1.
- Deleting a row produced one notification with flags 17.

### GB4PC on the real Pixel Camera

- With usage access, overlay, and photo permissions granted by shell commands, GB4PC's overlay was active when checked 12 s after Pixel Camera started in Video mode (P1).
  How long activation took was not timed.
- It stayed active while recording, covering the pause control, which is issue #1500.
- The button's thumbnail was a screenshot the test had just saved to `Download/`, which is issue #1501.

## Android, measured with the stand-in on emulators

These held on every API level tried (30, 33, 35, 36, 37.0, 37.2) unless a bullet names the levels or the run.

**Notifications**

- A content observer on `MediaStore.Video.Media.EXTERNAL_CONTENT_URI` was told of the insert of another app's pending row, with the row's own URI.
- Flags were 4 for an insert and 8 for an update on API 30, and 5 and 9 from API 33.
- The notifications arrived whether or not the observing app could read the row.

**Reading the row**

- With `READ_MEDIA_VIDEO` (`READ_EXTERNAL_STORAGE` on API 30), a query for the row by its id returned it while pending, with `_data`, `is_pending`, `owner_package_name`, and `_display_name`.
- With `READ_MEDIA_IMAGES` alone (API 33, 35, 36), the same query returned no row.
- While the row was pending, `_size` was null, 0, or a stale value, and `duration` was null.
- `openFileDescriptor` on the pending row failed with `IllegalStateException`, "Only owner is able to interact with pending/trashed item" ("pending item" on API 30).
  Without the video permission it failed with `SecurityException`.

**The file's disk usage**

- `Os.stat` on the `_data` path worked for the observing app, and `st_blocks` rose as the file was written.
- `st_size` did not follow: it stayed 0 until the file was closed, or held one arbitrary value (191,454 on API 33; 5,642 and 4,210 in two E2 time lapses).
- Twice in E2 the first `stat`, straight after the insert, failed with `ENOENT`; the next one, 0.5 s later, worked.
- An empty pending file read 8 blocks.
  It read 16 once `MediaRecorder` was set up on it, and stayed at 16 for about 8 s with the recorder prepared and not started (E2).
- Recording raised it by about 220 blocks a second at 2 Mbit/s.
- A time lapse capturing 5 frames a second raised it by about 40 blocks a second; one capturing a frame every 4 s added 8 blocks every 4 to 12 s (E2).
- After a pause it rose by 30 to 80 blocks in the next half second and then stopped (E1).
- On the images whose mounts were logged (API 35, 37.0, 37.2), `/data` was ext4 and `/storage/emulated` was FUSE.
  The physical Pixels' filesystems were not logged.

**The microphone callback**

- The observing app held no `RECORD_AUDIO` permission.
  It received the stand-in's capture with client audio source 5, within 50 ms of `MediaRecorder.start()` returning.
- The entry stayed through `MediaRecorder.pause()` and disappeared 0.4 to 1.8 s after the stop command.
- It arrived although the emulators ran with `-no-audio`, so the emulator suites can exercise this signal.

## Firebase Test Lab

- Physical Pixels in Test Lab carry the genuine Pixel Camera as a system app (`/product/priv-app/GoogleCamera`), and it starts, shows a live viewfinder, and records with sound.
  The emulator images cannot run it (issue #20).
- An instrumentation test can grant GB4PC its special access there: `appops set com.gb4pc SYSTEM_ALERT_WINDOW allow`, `appops set com.gb4pc GET_USAGE_STATS allow`, and `pm grant` for the runtime permissions, through `UiAutomation.executeShellCommand`.
- It can read Pixel Camera's accessibility tree, ids and bounds included, and tap by coordinates.
  That bears on SPEC.md Appendix A6, which assumes the positions must come from an emulator.
- On 2026-12-31 the catalog listed, among others: Pixel 11, 11 Pro, 11 Pro XL, and 11 Pro Fold on API 37; Pixel 10, 10 Pro, 10 Pro XL, 10 Pro Fold, and 10a on 36; Pixel 9 on 34 to 36; Pixel 8 on 34 to 36; Pixel 8a on 34 and 35; Pixel 7 on 33; Pixel 6 on 31 to 33; Pixel 5 on 30.
  One model is named "Pixel Fold (Camera-enabled)"; the two models used here are not, and their cameras worked.
- A run took 2.5 to 4 minutes on the device, after a wait of under a minute.
- The free plan allows 5 runs a day on physical devices and 10 on virtual ones.
- GitHub signs in to the Firebase project without a stored key, by workload identity federation, limited to the `gcloud-test-lab` branch of this repository; the workflow on that branch shows how.
- Google has announced that Test Lab shuts down on 2027-09-30, in favor of its Developer Device Platform.
- Issue #1504 plans the use of this from here on.

## Not measured

- Pixel 10 and Pixel 10a, which the maintainer named as the next devices to try, and any Pixel Camera version other than 9.0.115 and 10.4.119.
- A pause on 9.0; Pan and Blur on 9.0.
- Night Sight time lapse, the front camera, resolutions and frame rates other than the defaults, and dual-screen recording.
- A recording made from the lock screen.
- A recording with a Bluetooth microphone, with TalkBack on, or with Pixel Camera denied the microphone.
- The audio visualizer in version 11 of Pixel Camera, an optional setting that Google's help page and a third-party teardown describe as showing sound levels before a recording starts.
- Whether an empty pending file occupies nothing on Pixels other than these two.
- A list query for other apps' pending rows; only queries by id were tried.
- Android below API 30, and API 31 and 32.
  `IS_PENDING` does not exist below API 29.
- How GB4PC behaves when its own process restarts during a recording.
- Whether Pixel Camera keeps recording when another window takes the focus, such as the notification shade.
