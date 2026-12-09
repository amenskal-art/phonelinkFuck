# IQScanner Link (Android)

Streams the 3D scanner plugged into an Android phone to **IQScanner** on the PC
over Wi-Fi. The phone follows the scanner's own motion from its frames, runs the
PC's aim assist and decides when to scan a new segment. While linked, the PC keeps
the scan and its settings; the phone's own settings screen changes them through the
PC (1.1.9). The app looks like IQScanner on the PC (the Midnight theme, the Scanner
panel, the live-view HUD), and it speaks of scanning: *segments*, never views,
photos or shots.

Without a PC at hand, the phone scans on its own: the scan is kept on the phone,
then built in the cloud from the phone (its 3D model comes back to the phone's own
viewer) or sent to the PC later.

## New in 1.1.9.4

- **No more freezing in front of detailed things (the Honor's lag, part two).** On the
  Honor the live picture ran at about 6 frames a second and froze for up to 3.5 s while
  the scanner moved over a carpet or a marble floor, and ran smoothly on plain walls; the
  MediaTek phone never did. The phone's USB loses a video packet now and then, and a
  frame that lost one was thrown away whole: the JPEG decoder refuses it. The more detail,
  the bigger the frame, the more packets it needs, the likelier one of them is lost. The
  MediaTek phone's USB loses none, so it never showed there.
  - **Every frame moves the picture on.** The USB library now notes where in a frame data
    was lost (a packet that came back with an error, the scanner's own error flag, a frame
    over its size), and the frame still gives the rows decoded from the data before the
    loss; the rows below stay as the frames before showed them, and a whole frame renews
    all of it. Never a wrong row: nothing after a loss is shown.
  - Frames are decoded straight at the live picture's size (half at 1080p: a quarter of
    the pixels to copy and hand on) with the same settings as before. The full size is
    decoded only for a segment, and only from a frame that came whole.
  - 48 USB transfers on their way instead of 16 (MediaTek phones: as before); a transfer
    that came back with an error is sent again instead of dropped for good; the USB thread
    no longer stops to call into Java for the scanner's status messages; the USB device
    check runs once a second instead of every 150 ms.
  - The tracking follows only pictures with at least 85% of their rows from their own
    frame; the others are shown with the last pose.
  - If, at 1080 lines or more, most frames still lose data for 10 s, the scanner steps
    down one resolution, once per plugging in, and says so (*lost data on this phone's
    USB in 70% of its frames*): smaller frames need fewer packets. A resolution picked in
    the settings afterwards is kept.
  - **Developer menu**: *Over USB: 30 frames a second · 41% lost data on the way (3.2
    packets a second) · 38% shown in part · 3% not at all · 0% skipped · decoding 6.1 ms*.
    The PC's log gets the same (`cam_damaged`, `cam_partial`, `cam_failed`,
    `cam_lost_pkts` in the phone's status). If it still stutters, this line says why.
  - The library's changes and host tests: `uvccamera/README.md`.

## New in 1.1.9.3

- **The lag on fast phones, found and fixed: the Resolution setting was ignored.**
  The app asked the USB library for the scanner's list of resolutions before the
  scanner was open. The library has that list only once it is open, so the answer was
  empty, and the library then opened the scanner at its **largest mode** (4K or more)
  whatever the setting said: four times the work on every frame. With no list, the
  settings showed no Resolution choice at all (as on the Honor). Picking 4K on another
  phone and restarting brought it there too.
  - Now the mode is picked from the scanner's own list while the library opens it
    (`UVCParam.SizeChooser`, uvccamera/README.md): 1080 lines unless chosen otherwise,
    from the very first moment. The Resolution choice always shows, with the mode
    running now (*Running at 1920 × 1080 · 30 fps*).
  - A resolution a phone can't take steps down by itself, one step at a time, and says
    so (*4K sent nothing on this phone, so it runs at 1440p*): one that sends nothing,
    keeps stopping or won't start, or that runs at under half its rate for 8 s. Up to
    1.1.9.2 the app kept trying it and then gave up with an error.
  - Uncompressed modes only at a rate USB 2 can carry; MJPEG first, as before. Picking
    the same resolution again opens the scanner at it again (it did nothing before).
- **Build 3D without the PC.** Scanning on the phone alone, *Build 3D* now builds:
  the scan is saved and built in IQScanner Cloud right away, the steps show on the
  build card from the first moment (*Saving the scan*, *Uploading to IQScanner Cloud*,
  *Reconstructing in 3D*, *Receiving the 3D model*, *Ready on this phone*: tap it to
  open the model). *Just save* keeps it for later. With no cloud yet, the app says how
  to set it up once (on the PC, then link the phone once).
- **Build answers at once.** Linked, the build card shows the moment *Build 3D* is
  confirmed (*Asking the PC to build…*); IQScanner on the PC (1.1.9.3) sends its first
  step at once and skips its cloud checks when they found everything ready in the last
  10 minutes. It used to take about half a minute before anything moved. If the PC does
  not answer at all within 45 s, the phone says so.
- **Export PLY.** *Export PLY* in Scans and in the 3D viewer saves the model where you
  choose (Files, Downloads, Drive, ...) as a binary PLY: x y z and colour per point, the
  axes of IQScanner's own PLY files (x right, y down, z ahead of the first segment).
  It is the phone's copy of the model (up to 700,000 points); no storage permission.
- **Walking around scans again.** The tracking follows turns, so walking along a scene
  or around an object while pointing the same way kept the last segment's pin in sight
  and no new segment came. Now the tracker also checks how much of the newest segment
  still moves as one piece from here: walking past things at different depths, or
  around an object, they move apart (and sides turn away), while a turn on the spot or
  a walk along a flat wall keeps it whole. Once that is down to the overlap setting for
  a few steady frames: *NEW VIEWPOINT · SCANNING*. In tests: a segment about every 10°
  around an object 1 m away, every 20 cm walking past an object with a wall behind it,
  none extra turning on the spot or walking along a flat wall. *Walking around* in the
  settings turns it off.
- **No camera words.** Settings: *Light intake* (was exposure), *Sensitivity* (gain),
  *Colour temperature* (white balance), *Working distance* (focus), *Magnification*
  (zoom), group *Distance* (lens); *live view* instead of picture everywhere; the
  pairing code reader's messages; the opening card asks to tick *Always* in Android's
  USB prompt so it is not asked again. Android's own prompts (USB access, with the
  scanner's own product name from its firmware, and the access the USB rule needs) use
  Android's words and can't be changed by an app.
- **Add segment / New spot** stay on one line, the same height (the text shrinks a
  little on a narrow panel instead of breaking). **Scan sounds** is just *Scan sounds*.

## What it does

- **Live stream.**
  - The scanner runs at a 16:9 resolution of up to **1080 lines** unless chosen
    otherwise in the settings (1.1.9; 1440p and 4K can be chosen; from the first
    moment since 1.1.9.3, see above). A 4K frame is
    four times the work for the phone on every frame, and the live picture stalled
    for moments now and then; the 3D build uses at most 768 pixels of a segment
    anyway. Its frames are made small on the scanner's own thread: up to 1280 x 720
    for the phone's screen and the PC (half that to the PC on a slow Wi-Fi), about
    320 x 180 for the tracking.
  - **Lighter on every phone** (1.1.9.2). A Snapdragon phone (Honor, Snapdragon 7
    Gen 3) stuttered and froze where a much slower MediaTek one (Helio G95) ran
    smoothly with the same scanner. These three were fixed then; the main cause, the
    resolution ignored at the first opening, only in 1.1.9.3 (above):
    - **The USB video library kept only 8 ms of video on its way.** UVCAndroid 1.0.13
      cut its isochronous transfers from 32 to 4 packets for every phone, to fix
      MediaTek hosts. Isochronous video is never sent again, so whenever the USB
      thread waited more than 8 ms for the CPU, frames were broken or dropped; and the
      host interrupted 2000 times a second. The library is now built in the project
      (`uvccamera/`, see its README) with 32-packet transfers again (64 ms on their
      way), small ones only on MediaTek phones (exactly as before there) or where the
      host refuses big ones. Its USB thread runs at an audio thread's priority, its
      decoder at a live picture's, and it decodes the newest frame (it worked through
      up to 4 waiting frames once behind, so the picture stayed late).
    - **The live view was drawn at every refresh of the screen** while scanning:
      120 times a second on a 120 Hz phone, with the grid of every segment in sight,
      for 30 frames a second of the scanner. Now each new frame draws it, and the
      animations have a calm pace of their own only when no frame comes.
    - **A hidden 2 x 2 px SurfaceView** received the library's own preview: every
      frame was copied whole into it (8 MB at 1080p), and it made the whole window
      translucent, with a tiny layer the display had to shrink 30-fold. It is gone:
      the library hands the frames over without drawing anywhere.
    - The developer menu shows the USB transfers in use and the updates a second
      reaching the phone's own screen, next to those received from the scanner.
  - **Live view on the PC** (a switch in STATUS, 1.1.9): off, the live view
    stays on the phone; the link, the segments, the settings and the builds go on as
    usual and the PC shows a calm still with the phone's scan state. It spares the
    phone's Wi-Fi and battery.
  - The next frame is made only once the last one has gone out, so the PC always
    gets the freshest frame and no delay builds up. JPEG quality and size follow
    what the Wi-Fi carries.
  - A PC with IQScanner 1.1.5 or newer confirms the frames it has shown. The phone
    then sends at most two frames ahead of it: a slow PC or a busy Wi-Fi is never
    flooded with frames that would only be dropped.
  - While the app is on screen, the phone's Wi-Fi is kept out of its power saving
    (a Wi-Fi lock), which otherwise stalls the stream for moments.
  - The panel shows the frame rate reaching the PC (**FPS TO PC**).
- **Scan segments.**
  - Each segment is the scanner's full frame as a high-quality JPEG, with its pose.
  - Each segment is kept until the PC confirms it and is sent again after a
    reconnect. The PC never stores it twice.
  - **Closer detail** (1.1.9): walking up to a wall, a door or an object scans it
    again from there. The tracking follows turns, so before, moving closer at the
    same angle looked like standing still and nothing new was scanned. Now each
    scanned part's place in the live picture also tells how much bigger it shows:
    once things look 1.4 times bigger (or smaller, stepping back) than from any
    distance already scanned, for a few steady frames, a new segment is scanned.
    So the build gets both the wide shape and the fine detail, step after step
    (3 m, 2.1 m, 1.5 m, 1.1 m from a wall). A turn's own stretching toward the
    picture's sides is taken out, so turning is never taken for a step. Tested on
    the scan video and on walk-closer clips made from its frames (anchor at one
    distance, a segment at 1.25x out and 1.4x in, none on the way back); a plain
    blank wall has nothing to measure and scans nothing extra. It can be turned
    off in the settings.
- **Following the scanner.** The aim assist and the grid follow the scanner,
  not the phone: the scanner can move on its own (another hand, a mount, a pole).
  - Corners in the scanner's frames are followed with optical flow, and the
    scanner's turn is worked out from them.
  - The views already taken are found again in the frames: slow drift is pulled
    back, and the pose is found again after losing track.
  - **The grid stays on the room's surfaces, also when the scanner moves** (along
    a wall, closer to a table), not only when it turns. Like on the PC, each view's
    picture is followed in the live picture: it moves on with the picture's own
    motion every frame and is measured against the view again to stay exact. Each
    view's grid is drawn where that view is now. The oldest view's grid is on top;
    newer views fill in what it leaves, blending in over a soft border.
  - **The grid is drawn on the very frame it was found for**, the PC's way. The
    phone shows each frame the tracking followed, with the grid of that frame, so
    the grid cannot be out of step with the picture. (Up to 1.1.5, the picture came
    straight from the USB library, ahead of the tracking, and the grid was pushed
    after it by guessing the turn: it swam and shook when the scanner moved.)
  - On a plain wall, a view's place comes from the full homography only when at
    least 30 corners spread over the picture agree, else from the turn alone (it
    can't bend the grid). Small wobbles while holding still are ignored.
  - With too few corners (a white wall), the picture's overall shift keeps the
    motion going, to a fraction of a pixel. After a short loss the tracking goes on
    as soon as the motion is followed again; the views put the pose right when
    they come back in sight.
  - A covered scanner shows **TRACKING LOST** with what to do.
  - **The grid costs the phone almost nothing per frame** (1.1.7): each view's grid
    is painted once as a picture on its own thread (the PC's look), and each frame
    only draws one picture per view. The camera picture is prepared on the tracking
    thread. (1.1.6 drew thousands of lines again every frame: the phone slowed down
    and dropped frames as the grid grew.)
- **Aim assist**, the same as on the PC, with the PC's words and look.
  - With aim assist on, rings of targets surround you: turn to the pink target,
    hold steady, and the segment is scanned (only when the frame is sharp).
  - In free mode, a new segment is scanned whenever the overlap with the segments
    so far drops to the PC's threshold.
  - The room grid (lines coloured by distance) shows what has been scanned. It
    lies on the true floor and walls, with points on the things in the room: the
    PC (1.1.4 or newer) finds them in the views and sends them back. The edges of
    the scanned areas are soft, like on the PC.
  - With IQScanner 1.1.7 on the PC, each view's grid is also straightened with
    the view's own lines (the PC's way), and it is fainter on the furniture.
  - One segment is scanned at a time: the count goes up by one for each.
  - The scope shows the overlap; the bar at the bottom shows overlap, sharpness,
    motion and targets (or segments). Its names and values shrink to fit a narrow
    screen instead of running into each other.
- **Pairing.** On the PC, open the Scanner tool and press **Link phone**. On the
  phone, tap **Link to PC** in the panel and point the phone at the code.
  - The code is read inside the app with the phone's own camera: the scanner and
    the link keep running, and the live view is never covered by a card.
  - The phone and the PC must be on the same Wi-Fi.
  - Later the phone reconnects by itself. If the PC's address changed, the app
    finds it again with a local broadcast; only the paired PC answers.
  - If the link drops for a moment (a Wi-Fi blip), the phone links again by itself
    and, with IQScanner 1.1.5 or newer on the PC, the scan goes on where it was.
  - The PC is optional: without it STATUS says *Not connected · optional* calmly (no
    warning sign, no "reconnecting"), and the live view says the scan stays on the
    phone.
- **Controls.**
  - **Start/Pause** (or tap the green button in the middle), **Add segment**,
    **New spot**, **Re-scan** (from scratch) and **Build 3D** all drive the PC's scan.
  - The build card shows the PC's build step by step. The arrow in its header folds
    it to one line (kept for the next builds), the × hides it until the model is
    ready.
- **Settings** (the gear, 1.1.9): everything needed to scan with no PC at hand.
  - **Scanner**: *Lock now* and *Automatic* (as on the PC: the exposure is checked on
    the live picture and searched until the light is as before, a setting that can't
    be held goes back to automatic), every setting the scanner has with its range,
    the exposure on a log scale (each step the same share brighter), **Low-light
    boost** (the scanner may slow its frame rate to expose longer in a dark room),
    the resolution, and a reset per setting. At the top of the exposure range a tip
    says how to get more light (the gain, or automatic exposure with Low-light boost).
  - **Scan**: aim assist on or off, the overlap for a new segment, closer detail,
    the 3D grid, the live picture on the PC.
  - **Sound**: the scan's sound effects (below).
  - **Cloud builds from this phone**: surface refinement.
  - While linked, every change goes through the PC (it keeps the settings, and both
    stay the same); alone, the phone keeps them.
- **Sounds** (1.1.9): short "high-tech" effects made in code (no sound files) — a
  rising sweep when a scan starts, a bright chirp for each segment, a double ping
  for closer detail, an arpeggio when all targets are done, a soft blip when tracking
  is lost. They play on the scanner's own speaker when it has one (it shows up as a
  USB sound output while plugged in), else on the phone. A microphone can't play
  sound: a scanner with only a microphone stays silent itself.
- **Cloud account** (1.1.9): STATUS shows this month's figures as on the PC (*$0.72
  used · $29.28 left* of the plan's free credits), from the PC while linked, else as
  the PC last left them in the cloud (with the time they are from).
- **Scanner settings are kept**: the phone applies them and keeps them locked: if
  the scanner changes a value by itself, the phone puts it back.
  - Few USB requests (1.1.8): the ranges are read once per opening, a change reads
    back only its own setting, the values are read again at most every 15 s, and a
    report goes to the PC only when something changed. (1.1.7: the PC answered every
    report with the locked values again and the phone answered every change with a
    full report — an endless loop of USB requests that froze the scanner's picture
    within a minute of linking.)
  - A value put back three times in a row that never stays is left alone for a
    minute: the phone never fights the scanner without end.
  - Automatic exposure is a mode of the scanner, and scanners support different
    ones: switching it back on tries the scanner's own default, then the others, and
    checks that it took.
  - A value is kept as the PC asked, not as read back while the scanner still settles.
- **A frozen picture starts again by itself.** If the scanner stops sending pictures
  while it is plugged in, the phone restarts its stream after 4 s, then reopens it;
  only then does it ask to unplug and plug it in again.
- **Scanning without a PC** (1.1.8).
  - Not linked to a PC, **Start** scans on the phone alone: the aim assist scans the
    segments as usual and they are kept on the phone (full size, plus a copy at the 3D
    engine's size for the cloud). **Save scan** ends it.
  - The cube at the top of the panel opens **Scans on this phone**: for each scan,
    **Build in the cloud**, **Send to PC**, **Open 3D** (once built) and **Delete**.
  - **Build in the cloud** uploads the scan from the phone to the cloud account set up
    on the PC, the same 3D engine builds it, and the 3D model comes back to the
    phone. The phone gets its way into the cloud from the PC the first time it links
    (it makes its key itself from the pairing key, nothing secret travels); **Unpair
    all phones** on the PC takes it away again. A build left running when the app
    closed goes on next time.
  - **Send to PC**: back at the PC, the scan goes over the Wi-Fi (a few segments at a
    time, sent again after a dropped link without doubles), the PC builds it and
    sends the 3D model back to the phone. The PC can also ask for every waiting scan
    (*Build them here* in its Phone link card).
  - Linking to the PC in the middle of a phone scan keeps that scan in Scans.
- **3D viewer.** **Open 3D** shows a built scan's point cloud: drag to turn it,
  pinch to zoom, two fingers to move it, double-tap to see it whole. Just a viewer,
  no tools.
- **Developer menu.** Tap the app's name (top of the panel) 7 times. The password
  is the same as on the PC. The menu can:
  - lock the scanner to this phone (no other scanner is accepted);
  - turn surface refinement on the PC on or off;
  - unpair from the PC.
  - It also shows the scanner mode, the tracking, the live stream's figures, how
    often a scanner setting was put back, how often the picture was restarted and
    the longest wait between two of the scanner's frames in the last 10 s (a stutter
    shows there first; the PC's log notes long ones too).
- **Registered scanner.** The PC accepts the phone's stream only from the
  scanner registered on the PC. If none is registered yet, the PC offers the
  phone's scanner under **Choose your scanner**.

## Building the APK on GitHub

1. Put this folder in a GitHub repository (it is the repository root) and push.
2. **Actions** → *Build the APK* runs on every push. Its run page has the APK
   under **Artifacts** (`IQScannerLink-apk`).
3. A tag such as `v1.1.9` also attaches the APK to a GitHub release.

The build uses JDK 17, Gradle 8.11.1, Android Gradle Plugin 8.7 and Kotlin 2.0,
and the NDK 26.3.11579264 for the USB video library (`uvccamera/`, built with its
own ndk-build files: a few minutes more; the workflow installs the NDK, and a local
build gets it from Android Studio's SDK Manager or by itself).
It runs the unit tests first: the protocol is checked byte for byte against the
PC's code, and the tracking is tested on a synthetic room (turns, tilts, fast
turns, drift, losing and finding the pose, exposure changes, plain walls) and on
a synthetic wall the scanner moves along (each view must stay on the wall, be
found again after the picture was lost, and the oldest view is drawn on top), on
a plain, noisy wall with a few marks (a view must hold still, then follow a
move) and on a nearly blank wall (the tracking must go on). The grid's geometry
is tested too (the PC's room, the points, the soft edges, the way from a view's
picture to the screen, the painted grid: lines on whole cells, the floor meeting
the wall where the room says, fainter on furniture), and one view is taken at a
time even when the screen is slow.  The scanner settings are tested for their USB
requests (a quiet minute costs a few dozen), for keeping what the PC asked and for
never fighting the scanner; the phone's own scans for being kept view by view, sent
to the PC at most three views ahead, and read back by the viewer.

**Signing.** The APK is signed with the project's fixed key in `keystore/`, so
each new build installs over the previous one. To use your own key, add these
repository secrets:

| Secret | Value |
| --- | --- |
| `IQS_KEYSTORE_B64` | The keystore, base64-encoded |
| `IQS_KEYSTORE_PASSWORD` | The keystore password |
| `IQS_KEY_ALIAS` | The key alias |
| `IQS_KEY_PASSWORD` | The key password |

**As a subfolder.** To keep this project inside another repository:

1. Move `.github/workflows/build-apk.yml` to that repository's `.github/workflows/`.
2. Add `defaults: run: working-directory: android` (or the folder's name) to the job.
3. Change the APK path in the "Name the APK" step to match.

## Requirements on the phone

- Android 8.0 or newer with USB host (USB-C OTG), which almost every phone has.
- Nothing else: the tracking needs no extra service. (The app holds a Wi-Fi lock
  while on screen; that needs no permission prompt.)
- The camera permission covers the USB scanner and reading the PC's code.
- With a PC older than IQScanner 1.1.4, start each scan with the scanner level:
  the first view sets the level (a newer PC finds it in the views).

## Libraries

- [UVCAndroid](https://github.com/shiyinghan/UVCAndroid) 1.0.13 (Apache-2.0):
  USB video class devices. Built from source in `uvccamera/` with IQScanner Link's
  patch (1.1.9.2: the USB transfers per host, frames to the app only, thread
  priorities; `uvccamera/README.md`), with its libjpeg-turbo, libusb, libuvc and
  libyuv (their own licenses).
- [ZXing](https://github.com/zxing/zxing) core 3.5.3 (Apache-2.0): reading the
  pairing code.
