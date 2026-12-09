# uvccamera — UVCAndroid 1.0.13, patched for IQScanner Link

The USB video library the app reads the scanner with:
[UVCAndroid](https://github.com/shiyinghan/UVCAndroid) **1.0.13** (tag `1.0.13`,
commit `6018c7f`), its `libuvccamera` module, Apache-2.0 (`LICENSE`; libjpeg-turbo,
libusb, libuvc, libyuv and rapidjson under `src/main/jni` keep their own licenses). It is
built here from source instead of coming from Maven Central, with the small patch below.
Everything else is the release as published: the same Java API, the same ndk-build files.

## Why (IQScanner Link 1.1.9.2)

The live picture stuttered and froze on a Snapdragon phone (Honor, Snapdragon 7 Gen 3)
while a much slower MediaTek phone (Helio G95) ran smoothly with the same scanner.

- **1.0.13 cut the USB video buffering to 8 ms, for every phone.** Its only change from
  1.0.12 was `LIBUVC_PACKETS_PER_TRANSFER_MAX` 32 → 4, to fix a black picture on MediaTek
  hosts ("Fix black screen issue of MediaTek-based Android devices"). With 16 transfers
  that is 64 isochronous packets on their way: 8 ms of video at one packet per 125 µs
  micro-frame (1.0.12: 64 ms), and 8 times the interrupts and wake-ups (about 2000 a
  second). Isochronous video is never sent again: whenever the USB thread waits more than
  8 ms for the CPU, the camera's data of that moment is lost, the frame is broken or
  dropped, and the picture stutters or freezes. MediaTek hosts, which the value was tuned
  on, coped; the Snapdragon phone did not.
- **Every frame was copied whole into a preview surface nobody saw** (8 MB a frame at
  1080p, 33 MB at 4K), for a GL thread that only drew it into the app's hidden 2 × 2 px
  view. The app draws the picture itself from the frame callback.
- The USB and decoder threads ran at the default priority, behind the screen's threads.

## Why (IQScanner Link 1.1.9.4)

On the same Snapdragon phone the live picture still ran at about 6 frames a second and
froze for up to 3.5 s while the scanner moved over detailed things (it ran smoothly on
plain walls); the MediaTek phone, with the same scanner, never did.

- **A frame that lost one USB packet was thrown away.** `UVCPreview` decoded each MJPEG
  frame with TurboJPEG, which fails on any warning, and libuvc hands on a frame whose
  packets came back with errors as if it were whole. The more detail, the bigger the
  frame (450 KB at 1080p in front of a carpet), the more packets it needs, the likelier
  one of them is lost: about one packet in a hundred lost drops most detailed frames, and
  a run of them is a freeze. (After a small loss the decoder often gets back in step
  without a warning: such a frame was shown, with a few wrong blocks.)
- Every frame was decoded at full size (8 MB of pixels at 1080p) and handed to Java whole,
  for a 1280-wide live picture.
- The USB event thread attached to Java for every status interrupt of the scanner, which
  nobody listens to.

Now libuvc notes where a frame lost data, and `MjpegLive` makes the frames into a live
picture kept from frame to frame: a frame gives the rows decoded from its bytes before the
loss (never one after it, warning or not), the rows below stay; a whole frame renews all of
it. The full size is decoded only when asked for (a segment), from a frame that came whole.
Whether this phone's packets come back with errors or go missing unseen, and how often, is
in the app's developer menu (*Over USB: …*); a loss nobody reports can only be placed in a
frame with restart markers (or one cut short), else that frame is still dropped.

## The patch

All of it is marked `IQScanner Link` in the sources.

| File | Change |
| --- | --- |
| `jni/libuvc/include/libuvc/libuvc_internal.h` | `LIBUVC_PACKETS_PER_TRANSFER_MAX` back to 32 (1.0.12); `LIBUVC_PACKETS_PER_TRANSFER_SMALL` 4; two quirk bits of the app's own: `UVC_QUIRK_SMALL_ISO_TRANSFERS` (`0x01000000`), `UVC_QUIRK_FRAMES_ONLY` (`0x02000000`). |
| `jni/libuvc/src/stream.c` | Isochronous transfers of 32 packets, or 4 with `UVC_QUIRK_SMALL_ISO_TRANSFERS`. A host that refuses the very first big transfer (MediaTek's ENOMEM) gets the small ones at once, nothing being on its way yet. A host that takes only some goes on with those, as before. The set-up is logged (`libUVCCamera`: "isochronous streaming: 16 of 16 transfers of 32 packets x 3072 bytes"). |
| `jni/libuvc/src/init.c` | The USB event thread is named `uvc_usb_events` and runs at an audio thread's priority (-16): little work, very often, and video is lost while it waits. |
| `jni/UVCCamera/UVCPreview.cpp` | The decoder thread (and the threads it starts: libuvc's frame hand-over, the capture thread to Java) at -8 (`URGENT_DISPLAY`). With `UVC_QUIRK_FRAMES_ONLY` the decoded frame is not drawn into the preview surface. The decoder takes the newest frame waiting and lets older ones go (it took the oldest of up to 4: once behind, the picture stayed up to 4 frames late and the newest frames were dropped). |
| `java/com/serenegiant/usb/UVCCamera.java` | The two quirk constants. 1.1.9.4: `FRAME_INFO_BYTES`, `FRAME_INFO_MAGIC`, `requestFullFrame()`. 1.1.9.3: `open()` asks the param's `SizeChooser` for the mode, with the list it has just read from the device, when no preview size is given. |
| `java/com/serenegiant/usb/UVCParam.java` | 1.1.9.3: `SizeChooser` (an interface, a field, a constructor). The device's list of modes exists only once it is open, so an app asking for it before opening got nothing and the device was opened at its largest MJPEG mode (`getSupportedSizeOne`), whatever the app wanted: the root of the Snapdragon phone's lag (the scanner ran at 4K, not 1080p). |
| `jni/libuvc/include/libuvc/libuvc.h`, `src/frame.c` | 1.1.9.4: `uvc_frame_t` says whether the frame lost data on its way, where (`damage_at`: the first byte missing inside it; 0: lost only before its first byte) and how many packets; `uvc_duplicate_frame` copies them. |
| `jni/libuvc/include/libuvc/libuvc_internal.h` (1.1.9.4) | `LIBUVC_NUM_TRANSFER_BUFS` 48 (was 16): 192 ms of 32-packet transfers on their way; `LIBUVC_NUM_TRANSFER_BUFS_SMALL` 16 for `UVC_QUIRK_SMALL_ISO_TRANSFERS` (exactly as before on MediaTek). The stream handle's damage fields. |
| `jni/libuvc/src/stream.c` (1.1.9.4) | Marks the frame on its way where data is lost: an isochronous packet with an error, a payload with the camera's error bit or a bogus header, a transfer that timed out with data in it, stalled or overflowed, a frame over `dwMaxVideoFrameSize` (cut there; the rest of it skipped, not made into a frame of its own). A transfer that came back with an error is sent again (it was let go: fewer and fewer transfers), up to 500 in a row. Transfer counts follow `num_transfers`; the set-up log says how many. |
| `jni/UVCCamera/MjpegLive.h`, `.cpp` (new, 1.1.9.4) | The live picture from MJPEG frames with libjpeg: decoded straight at the size wanted (1/2, 1/4, 1/8: at most 1280 wide) with TurboJPEG's settings, the rows of a damaged frame up to its loss (restart markers, or a frame cut short, place a loss nobody reported), the full size only from a frame that came whole. |
| `jni/UVCCamera/UVCPreview.h`, `.cpp` (1.1.9.4) | With `UVC_QUIRK_FRAMES_ONLY` and MJPEG: `MjpegLive` instead of TurboJPEG; the frame callback gets the live picture, or the full size once after `requestFullFrame()`, each followed by 64 bytes of frame info (size, full or live, rows fresh, decoding time, the stream's counts: frames, damaged, packets lost, in part, not decoded, skipped). A queued full frame is not replaced by a live one. |
| `jni/UVCCamera/registerUVCCamera.cpp`, `Android.mk` | 1.1.9.4: `nativeRequestFullFrame`; `MjpegLive.cpp` and libjpeg-turbo's headers in the build. |
| `jni/UVCCamera/UVCStatusCallback.cpp`, `UVCButtonCallback.cpp` | 1.1.9.4: no attaching the USB event thread to Java when no callback is set (the app sets none). |
| `java/com/serenegiant/usb/USBMonitor.java` | 1.1.9.4: the device check once a second (every 150 ms: two calls into Android's USB service each time, all the time). |
| `AndroidManifest.xml` | No `package` attribute (the namespace is in `build.gradle.kts`). |

The app (`ScannerSource`) opens the scanner with
`UVCParam(size, UVC_QUIRK_FRAMES_ONLY | (MediaTek ? UVC_QUIRK_SMALL_ISO_TRANSFERS : 0))`:
a MediaTek phone gets exactly the transfers of 1.0.13, every other phone those of 1.0.12.
A scanner that opens with big transfers and sends no picture at all is opened again with
small ones.

The transfer logic is tested on a computer against a mocked libusb (big and small
transfers, a host refusing big ones, taking only a few, refusing all; no leaks). The
patched C and C++ files are type-checked there too; the NDK build itself runs in the
app's build (GitHub Actions).

1.1.9.4: `src/main/jni/tests/run_tests.sh` (Linux or macOS: cmake, a C/C++ compiler, a
JDK) builds the project's libjpeg-turbo for the computer and runs two tests, not part of
the app's build: `mjpeg_live_test.cpp` (MJPEG frames as UVC cameras send them, 720p to
4K, 4:2:2 and 4:2:0, with and without restart markers and Huffman tables; packets of 64
to 3072 bytes taken out of them, the loss reported or not: never a wrong row on screen,
the live picture exactly TurboJPEG's at its size) and `stream_test.c` (stream.c's damage
marks, errored transfers, a frame over its size).

## Build

`build.gradle.kts`: an Android library, `ndkBuild` with the library's own
`src/main/jni/Android.mk` and `Application.mk`, NDK 26.3.11579264 (the r26 of 1.0.13's
build; Gradle installs it if missing), ARM ABIs only (as the app), the same dependencies
as the published 1.0.13.

## Updating

Copy `libuvccamera/src/main` of a newer UVCAndroid over `src/main`, then apply the
changes above again (search the old sources for `IQScanner Link`).
