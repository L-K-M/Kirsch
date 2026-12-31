# Kirsch Android App

Kirsch captures an immutable Camera2 acquisition package, processes accepted YUV packages locally, and records every output in a scan-level derivative graph. It does not upload data and the base manifest has no network permission.

## Scanning Flow

Frame the entire print, tap the shutter and hold still for the first shot. Follow the direction shown below the viewfinder. Stop when Kirsch says to hold still and wait for the next move prompt. The count advances and the phone gives haptic feedback as each shot is taken. Kirsch starts processing after five shots. **Finish early** uses the shots already taken and can leave reflections in the scan.

The review screen opens automatically. Open **Scans** to find earlier photos or retry a failed scan. Capture overrides are in **Settings > Debug > Capture mode**.

## Capture Profiles

- **Guided glare removal** is the default. Kirsch keeps a centered shot and one shot on each side of the starting position. It estimates phone movement from successive subsampled frames, accounts for sensor orientation and checks steadiness and detail at each stop. A hold requires at least three samples over at least 250 ms. You can cancel before the first shot. The ring marks completed sides. There is no time limit on movement between shots. A watchdog detects a stalled camera or analysis stream.
- **Fixed 9-frame burst** remains available in Settings as the benchmark comparator.
- **RAW acquisition only** records a nine-frame DNG package when supported and falls back to YUV otherwise. RAW packages are retained but are not converted into product derivatives because Phase 0 did not verify a DNG demosaic, black-level, or color pipeline.
- **Quick single frame** records one YUV frame and uses the same review/export path without claiming glare reduction.

The controller prefers AWB lock over replaying result-reported gains, waits for successful focus, retains the lens lock when focus-distance metadata is missing, and limits RAW/YUV capture sizes to a 12–16 MP processing envelope. On manual-sensor devices, guided scans normally target 8.333 ms (1/120 second). Explicit Camera2 detection of 50 Hz lighting selects 10 ms (1/100 second); missing, NONE, and 60 Hz detection retain 8.333 ms. Already shorter exposures are preserved, ISO compensates for the shutter change, and post-RAW sensitivity boost is retained. When available ISO cannot preserve brightness, the controller lengthens exposure and records a low-light warning if it exceeds the selected budget. Devices without manual sensor control retain automatic exposure. With the sweep profile selected, their preview, lock and sweep requests use the auto-exposure frame-rate range with the highest lower bound that the preview and capture outputs sustain, so the locked exposure converged under the same cap. The cap is one frame at that lower bound, 33 ms on a camera with a 30 fps range; the preview may look noisier in dim light. A locked exposure above the motion budget is recorded as a warning. Kept frames record accumulated sweep position, analysis width, and sharpness. Sweep packages record the deliverable frame count as `requested_frame_count`, fixed at the moment the sweep stops.

This shutter adjustment targets detected 50 Hz mains lighting. General PWM lighting and anti-flicker period quantization of longer ISO-limited exposures remain outside this adjustment.

Capture records the rear-camera sensor orientation and display rotation at shutter time. When supported, preview and capture requests disable automatic rotate-and-crop so working pixels and calibration share the sensor coordinate system. Finished images and confidence/failure maps are rotated after rectification, and later edits and exports retain that orientation. The stable rear-camera path is verified on an emulator; dynamic fold and physical-camera orientation switches still need device verification. Older packages without capture orientation retain their original behavior.

The shutter reserves the latest capture identity before camera work is queued. Older scans still finish and remain in the library, but their delayed completion cannot replace that identity or open review during a newer capture. Automatic review opens only for the latest requested scan while capture is idle.

If a kept view is evicted before its `CaptureResult` arrives — the reader holds only six full-resolution buffers, so a slow write path can exhaust them — the loss is recorded as a warning and the deliverable count follows it down. A sweep degrades to a shorter stack rather than failing the whole capture, and the shortfall is visible in the manifest as the gap between `extensions.warnings` and the kept count.

The `extensions.sweep_outcome` record identifies guided scans, early finishes and motion estimates for diagnostics. Travel between shots is expected. Only a blur rejection during registration combined with failed fusion triggers blur advice. Review also flags an early finish.

## Processing

Accepted YUV acquisitions enter a process-death-recoverable single-worker queue. Processing:

1. verifies every selected payload and metadata file against its recorded byte count and SHA-256
2. loads all five guided views when available. For longer legacy sweeps it retains the sharpest recorded view, selects directional extrema and fills by displacement diversity, up to five views. When too few views meet the preliminary sharpness cutoff, remaining slots go to the next sharpest for a full-resolution check. Equal sharpness favors the origin and older packages without sweep positions retain time-spaced selection
3. measures nine native-resolution patches across the print, discounts isolated high-contrast outliers and uses the centered view as the guided scan’s alignment reference and fallback to keep the framed edges. Other capture profiles use the sharpest view
4. registers views with ORB and MAGSAC++ homographies, rejecting localized matches, implausible geometry, and excessive reprojection error
5. matches rendered brightness from robust corresponding pixels; sensor exposure products remain evidence, rather than being multiplied into already tone-mapped YUV pixels
6. averages matching views with a tighter color tolerance near fine detail. Glare correction requires two agreeing darker observations and a dense region of brightening. Opposite changes nearby disqualify locally displaced views. Correction tapers at the margins of reflections. Confidence counts actual contributors and validity excludes interpolation across image borders
7. checks both strong and faint print boundaries in grayscale and color, closes small edge gaps, fits supported straight sides around rounded corners, and rectifies the largest quadrilateral using recorded camera geometry where available, including single-axis tilt; manual correction uses the same calibration
8. writes a quality-96 JPEG with 4:4:4 sampling and a 16-bit TIFF container. Edited JPEGs use the same sampling. This avoids another loss of color detail after rectification and can increase file size

Camera crop coordinates start at the selected sensor array's origin, and lens calibration coordinates start at the pre-correction array's origin. Capture metadata records the actual distortion correction mode: OFF uses the pre-correction active array, while FAST and HIGH_QUALITY use the active array. Missing or unknown mode with differing arrays declines intrinsics. Pre-correction calibration is used only when it matches the selected array basis and has valid parameters with negligible skew; otherwise the recorded focal length and physical sensor size provide an estimate where available. Sensor and per-stream aspect cropping are mapped to the full output stream dimensions recorded in characteristics as `capture_size`. The packed `Image.cropRect` origin is then subtracted from the principal point without another rescale. Malformed or out-of-bounds sensor and packed crop metadata declines intrinsics.

The processing report records the source bit depth separately from the TIFF's container depth (`source_bit_depth` and `tiff_container_bit_depth`). An 8-bit YUV acquisition stored in a 16-bit container is not represented as a 16-bit capture.

## Review And Derivatives

Review first shows the actual processed output, with pinch and double-tap zoom and its pixel dimensions. It explains automatic-crop failure and single-frame fallback. Accepted scans reopen the version actually saved. Failed processing appears in the library with a retry action using the retained capture.

The review screen provides draggable print corners (with a magnifier loupe while dragging, and a grab radius so stray taps cannot move a corner), optional archival physical-scale metadata, and explicit restored derivatives:

- descreening
- dust/scratch removal
- fade correction
- classical 2× upscaling

Corner drafts survive screen recreation. Save, rotation, and restoration wait until changed corners are applied, so the displayed draft cannot be silently discarded. Rotating left or right creates a new JPEG and a lossless TIFF companion. Later cropping preserves that orientation, and repeated turns use the lossless companion. Confirmed physical dimensions swap with the output axes.

Review shows the selected output and keeps **Save to Photos** within reach as you scroll. Choose **Corners** to adjust the source image in the same orientation as the preview. The footer switches to **Cancel** and **Apply corners** until you return to the finished scan.

Live edits and saves survive screen recreation without reopening controls early. The replacement screen reloads the committed image before becoming editable, and failed edits preserve the corner draft. Returning to a previously open review also refreshes the saved version. Gallery export uses application context and leaves the source derivative unchanged.

Restorations never overwrite the acquisition-derived master: each is written as a new file and appended to the derivative graph. Creating one does make it the scan's *active* output, so review and **Save to Photos** show what was asked for; **Use original scan** returns the active output to the newest unrestored copy without deleting anything. Every derivative records its path, kind, byte count and hash. One created in review also records its recipe, parent path and hash, and creation time. Accepted scan revisions are immutable.

Recorded physical scale survives edits that change pixel dimensions: the print's confirmed size does not change when the active output does, so sampling frequency is re-derived from the new dimensions rather than dropped. Review shows the recorded size and sampling frequency, the print-size dialog starts with the existing record for editing, and a recorded size can be removed before saving.

**Save to Photos** saves the displayed JPEG to `Pictures/Kirsch` via MediaStore with a dated display name and EXIF capture metadata, including the recorded print resolution when an archival scale exists. Saving locks the scan and records the exported file and source path in the scan manifest's `extensions`. The full-fidelity TIFF and all sources stay in app storage.

**Share scan** stages a temporary copy of the displayed JPEG in app cache with the same EXIF metadata and opens the system share sheet through a non-exported, read-only content provider. Sharing works before or after saving, leaves the scan state and derivative untouched, and keeps a bounded number of recent share copies.

Sampling frequency is labeled PPI only after confirmed dimensions or a traceable coplanar target are recorded. This does not claim delivered SFR resolution.

## Unavailable Capabilities

The capabilities screen gives recorded reasons for unavailable MFSR, learned residual models, curl correction, album splitting, handwriting recognition, learned illuminant estimation, generative restoration, C2PA, and cloud processing. These paths fail closed; the app does not fabricate placeholder results.

## Storage And Export

```text
Android/data/ch.lkmc.kirsch/files/
  captures/capture-.../           # immutable acquisition package
    capture.json                  # counts, camera, device and frame file records
    camera-characteristics.json
    frames/frame-00.i420          # each frame has a frame-00.json of capture results
  scans/product/capture-.../
    scan.json                     # state and derivative graph
    processing-report.json
    working/fused.png
    derivatives/
      acquisition-master.jpg
      acquisition-master.tif
      confidence.png
      failure.png
      restored-*.jpg              # created in review: restorations,
      manual-rectified-*.jpg      # corner corrections and rotations, with
      rotated-*.jpg               # .tif companions
```

Storage Access Framework export (Settings → Export packages) places paired sources under `acquisitions/` and products under `scans/`. In-progress and `.partial` files are excluded.

## Build

```bash
./gradlew testDebugUnitTest assembleDebug lintDebug
./gradlew connectedDebugAndroidTest # running emulator or connected device
```

To build and install the debug APK on a phone connected over adb in one step:

```bash
scripts/install-debug.sh              # single connected device
scripts/install-debug.sh <serial>     # pick one of several (see `adb devices`)
```

The APK bundles OpenCV and the Kotlin standard library. Their license notices, and those of the libraries OpenCV links statically and of the NDK's `libc++_shared.so`, are generated at build time and appear under Settings > Open-source licenses: the AboutLibraries Gradle plugin collects the resolved dependencies, and `app/config/` holds the native components no Maven POM describes. CI fails when the debug APK lacks any of them (`scripts/android_notices.py`, `scripts/check-opencv-notices.py`), so an OpenCV upgrade needs refreshed `app/config/` entries. `benchmark/ARTIFACTS.csv` records tooling provenance; it is not the APK's license inventory.

Before upgrading the OpenCV AAR, run `./gradlew connectedDebugAndroidTest` on ARM64 as well as the x86_64 emulator used in CI. Check that the instrumentation suite finishes on each device. In [#93](https://github.com/L-K-M/Kirsch/pull/93), OpenCV 5.0.0.1 passed the x86_64 suite on API 35 but crashed with `SIGILL` while loading `libopencv_java5.so` on an API 34 ARM64 emulator. OpenCV 4.10.0 passed on the same ARM64 emulator.

Exported scan graphs can be checked without OpenCV:

```bash
python3 benchmark/tools/kirsch_benchmark.py validate-scan /path/to/scan.json
```

`validate-scan` also checks the acquisition that produced the scan. It looks for `acquisitions/<scan_id>/capture.json` beside the `scans/` tree, as a zip export holds it, or for `captures/<scan_id>/capture.json`, paired with `scans/`, `scans/product/` or the internal `product/` fallback as the app's own storage holds it. A scan anywhere else is reported without its acquisition.

Native emulator tests exercise the actual OpenCV registration/fusion pipeline, I420 processing, manual cropping, rotation, visible review pixels, crop drafts, and one-tap saving. CI runs these tests separately from JVM policies. Synthetic moving-glare tests are regression evidence; they do not establish superior quality on physical glossy prints. Use the benchmark capture protocol to compare current Kirsch, the phone camera, and PhotoScan under matched lighting and framing.
