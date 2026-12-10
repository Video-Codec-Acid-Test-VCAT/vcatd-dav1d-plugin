# DIFF_SUMMARY

Running summary of notable changes to `vcatd-dav1d-plugin`, newest first.

---

## 2026-12-09 — Media3: plugin 0.2.0, plugin API 2.0.0 (branch `media3`)

vcat-d moved from ExoPlayer 2.19.1 to AndroidX Media3 1.11.1 (vcat-d 0.4.0). This plugin follows:

- Dependencies: `vcatd-decoder-plugin-api` **2.0.0** and Media3 1.11.1 (exoplayer, decoder, extractor,
  common), all `compileOnly`; tests use `media3-test-utils`. `UnsafeOptInUsageError` lint disabled
  (the decoder/renderer surface is `@UnstableApi`).
- All ExoPlayer references rewritten to their Media3 classes (resolved one by one against the 1.11.1
  sources).
- The local `MultiOutputDecoder` copy is removed; the decoder extends the plugin API's shared one,
  which also implements Media3's `setOutputStartTimeUs()` (pictures before the start time are
  skipped, not dropped).
- `assets/plugin-manifest.json` gains `"pluginApi": "2.0.0"`. vcat-d 0.4.0 refuses plugins without
  it, and ExoPlayer builds of vcat-d cannot load this plugin.
- Version **0.2.0**.

Builds; IVF parser tests pass (9). Not yet run through the on-device A/B (vcat-d `analysis/media3_test_plan.md`).

---

## 2026-12-05 — Emit only real pictures, drain at end of stream; version 0.1.1

**Theme:** Exactly 2 frames per clip were mis-accounted at 2 threads: 2 empty buffers booked as
dropped at every clip start, and the last 2 decoded pictures never shown.

### What was wrong

`Dav1dDecoder` extended ExoPlayer's `SimpleDecoder`, which pairs every input buffer with one output
buffer and queues that output whether or not the decoder produced a picture. With frame threading
the decoder holds pictures back while its pipeline fills (2 at threads=2), so the first 2 inputs
of every clip came back empty and the renderer counted each as a dropped frame. `SimpleDecoder`
also never calls `decode()` for the end-of-stream buffer -- it flags the output itself
(`SimpleDecoder.java:236-237`, ExoPlayer 2.19.1) -- so the plugin's end-of-stream drain never ran
and the 2 pictures still inside the decoder at the end of each clip were discarded.

Measured with dav1d on SM-S938U1 by logcat across two clip boundaries: `CLOSE stats decoded=3600
displayed=3598 pics_out=3598` per clip, all 3,598 output pictures rendered, and both "drops" inside
the first second. Every AV1 benchmark log at 2 threads shows exactly 2.000 drops per clip on both
phones, independent of bitrate and build; the 1-thread run shows 0 drops and 3,600 rendered.

### The change

- `Dav1dDecoder` now extends `MultiOutputDecoder`, the drain-all decoder from vcatd-dav2d-plugin
  (copied into this package; it prefers draining over feeding and emits only real pictures).
  `decode()` is split into `sendInput()` (hand a packet over, or signal end of stream) and
  `fillOutput()` (take the next ready picture). End of stream is reported only once the decoder
  has nothing left.
- **Native code is unchanged.** It already drained every ready picture into its queue and handed
  out one per call; the Java side now takes all of them. The decoder's own call pattern, and so its
  CPU and power, is the same as in the runs already measured.
- `FLAG_DECODE_ONLY` is no longer applied, matching dav2d: the renderer drops late pictures by
  timestamp, and VCAT playback never seeks.
- Plugin version **0.1.0 -> 0.1.1** in `plugin.json` (both platforms carry it; the iOS build is
  otherwise untouched).

### Verified, and not yet

Builds; the IVF parser unit tests pass (9). **Not yet run on device.** Expected: 3,600 rendered and
0 dropped per 120 s clip, CLOSE stats `pics_out` equal to `decoded`, and CPU / power unchanged
against the 0.1.0 build.

---

## 2026-11-09 — The host's drop policy (plugin API 1.1.0); license headers

### One drop policy for all decoders

This plugin's renderer hard-coded its own frame-drop thresholds: drop a frame more than 50 ms
late, skip to a keyframe at 500 ms. Six plugins each did the same, out of reach of any run
condition and free to drift apart. Dropping and skipping are now the host's single policy:

- The renderer extends the plugin API's `VcatDecoderVideoRenderer` (API **1.1.0**, Maven Local).
  Its `shouldDropOutputBuffer` / `shouldDropBuffersToKeyframe` overrides are removed; the base
  class's are final.
- The plugin implements `createVideoRenderer(..., RendererConfig)` and passes the config through
  the provider to the renderer. Threads come from it.
- Thresholds are in **frame intervals**, from vcat-d's Conditions > Max Delay (default 1.5 frames,
  the old 50 ms at 30 fps; skip at 15 frames, the old 500 ms), converted with the stream's frame
  rate. A fixed 50 ms was 1.2 frames at 24 fps but 3 at 60.

Verified on CPH2625: the base renderer logs the policy it applied per clip
(`maxFrameDelay=1.5 (50.0 ms)` at 30 fps, `3.0 (100.0 ms)` at 3 frames).

### License headers

Every tracked source file now carries the GPL-3.0-or-later header, copyright **2020-2026**, naming
the project it belongs to: **vcat-d** for the Android sources in `app/`, **vcat-d-ios** (with its
wording) for the iOS sources in `ios/` and `native/`. 2 added where missing, 20
existing ones replaced with the canonical text (Gradle files keep the short SPDX-only form).
Comments only: clean Android builds pass and the iOS build script parses.

### Commits

`d6f0d92`, `0f134d3`

---

## 2026-11-03 — Version 0.1.0, from one place

The plugin version moves from 0.0.1 to **0.1.0**, for the first release that builds for both
platforms. It now lives in `plugin.json` (`version`), the same file that already holds the id
and the pinned decoder source:
- **Android:** `app/build.gradle` reads it (`version`, which is also the Maven publication
  version). It used to be a hard-coded `'0.0.1'`.
- **iOS:** `ios/build_xcframework.sh` writes it into the framework's `CFBundleShortVersionString`
  and `CFBundleVersion`, and adds `"version"` to the embedded manifest. Previously the framework
  carried the *decoder's* version there and had no plugin version at all.

Verified: Gradle reports `version: 0.1.0` for the plugin project, and `./gradlew dist` builds.
The rebuilt XCFramework's `Info.plist` and embedded manifest both say 0.1.0. vcat-d-ios validates
it and its plugin tests pass with it embedded (13/13).

### Commits

Branch `vcatd-ios-plugin-model` (this commit).

---

## 2026-11-03 — iOS output is now a self-describing dynamic library

The iOS plugin changed from a prelinked static library to **one dynamic library**,
`vcatd_dav1d.framework`, in the XCFramework. This follows vcat-d-ios's plugin API v2.

- **No more symbol hiding.** Each dynamic library has its own symbol namespace, so the
  `ld -r -exported_symbols_list` prelink, the namespaced entry symbol and the `-fno-common` build
  of dav1d are all gone. Two plugins wrapping dav1d now coexist by construction: verified in
  vcat-d-ios with this plugin and a second build of it under another id, both embedded and both
  decoding.
- **One entry name.** The library exports only `vcat_plugin_entry`, the same name in every
  plugin.
- **Self-describing.** The build generates `vcat_plugin_manifest.h` from `plugin.json`. It
  carries the identity and the manifest JSON, which is placed in `__TEXT,__vcat_manifest` and
  returned by `manifest_json()`. `vcat-plugin.json` is no longer a separate file in the
  XCFramework. The build checks that the embedded bytes read back with `segedit`; `otool -s` was
  tried first and prints target-endian words.
- **New descriptor entry.** `end_of_stream` is a no-op here, since dav1d drains via
  `dav1d_get_picture` on its own.
- **Framework identity.** The framework's `Info.plist` carries `VCATDecoderPlugin = true` and
  bundle id `com.roncatech.vcat.dav1d`. The library depends only on `libSystem`.
- **README:** the iOS section is rewritten for the dynamic form. Install is now drop in and build;
  vcat-d-ios no longer needs `xcodegen generate` for a plugin change.

Android output is unchanged (`./gradlew dist` still builds).

### Commits

Branch `vcatd-ios-plugin-model` (this commit).

---

## 2026-11-03 — README: build instructions for both platforms

The README now reads as one project with two outputs: separate **Android** and **iOS** sections,
each with its own prerequisites, build steps and instructions for using the result. A shared
section explains the pinned dav1d source in `plugin.json`.

The iOS section is new in full:
- **Prerequisites.** Full Xcode with `xcode-select` pointing at it (the Command Line Tools alone
  fail), meson ≥ 1.2 and ninja, and vcat-d-ios checked out next to this repo for the plugin API
  header.
- **Build.** The expected output, the layout of the XCFramework, and what the script does per
  slice.
- **Overrides.** A table: `DAV1D_REF`, `DAV1D_REMOTE`, `DAV1D_SRC`, `VCAT_PLUGIN_API_DIR`,
  `IPHONEOS_DEPLOYMENT_TARGET`.
- **Verify and install.** An `nm` check, then the drop-in steps for vcat-d-ios, including removing
  the old copy first: `cp -R` merges into an existing directory and can leave stale files.
- **Troubleshooting.** Covers the errors actually hit in practice, such as `xcode-select`
  pointing at the Command Line Tools or at a wrong Xcode path.

Every iOS command was run as written before committing. The build output, XCFramework layout,
`nm` result and vcat-d-ios pickup all match what the README shows.

### Commits

Branch `vcatd-ios-plugin-model` (this commit).

---

## 2026-11-02 — iOS output: the same plugin now builds for vcat-d-ios

**Theme:** One plugin project, two platforms. `ios/build_xcframework.sh` produces
`build/dist/vcatd-dav1d-plugin.xcframework`, a single drop-in for vcat-d-ios's
`decoder-plugins/`, alongside the existing `.aar`. vcat-d-ios no longer builds dav1d itself.

### Shared, not copied

`plugin.json` holds the id, MIME type and the pinned dav1d source. Gradle now reads `dav1dRef` /
`dav1dRemote` defaults from it (`-Pdav1dRef` etc. still override), and so does the iOS script.
Before this, vcat-d-ios carried its own copy of the pin with a "keep in sync" comment. Gradle
only includes `app/`, and the iOS script needs no Android SDK, so each side ignores the other.

### The iOS plugin

- **`native/vcat_plugin_dav1d.c`** implements vcat-d-ios's C ABI
  (`plugin-api/vcat_decoder_plugin.h`) over dav1d. Its behavior matches `dav1d_jni.cc` where
  they overlap: default settings, `max_frame_delay` left at the default per the 2026-10-10
  revert, version truncated at `-`, and `decoder_name` = `vcat-dav1d-1.5.3`. So iOS and Android
  logs carry the same decoder string.
- **The only exported symbol is `_vcatd_dav1d_plugin_entry`.** The shim and `libdav1d.a` are
  prelinked with `ld -r -exported_symbols_list '_vcatd_dav1d_*'`, making all 869 dav1d symbols
  non-external. The namespace comes from the id, and the build fails if anything else is
  exported. Proven by linking two copies of this plugin under different namespaces, each with
  its own full dav1d, into one simulator binary: both open decoders and report their own names.
- **`-fno-common` for dav1d** (iOS build only). The first build failed its own export check:
  `_dav1d_masks` and `_dav1d_qm_tbl` were still global. They're tentative definitions, emitted
  as common symbols, which the export list doesn't localize. Two plugins' commons would also
  *merge* silently instead of colliding. Xcode 27's ld no longer has `-d` to force definitions,
  so the fix is at compile time.

### Not changed

Android behavior: `./gradlew dist` produces the same `.aar` contents. One difference stays as it
was: for `threads <= 0`, Android's JNI uses 1, while the iOS shim keeps dav1d's own default, as
vcat-d-ios always has. Worth unifying deliberately, since it changes measurements.

Verified: `./gradlew dist` builds. In vcat-d-ios with this plugin dropped in, 232 unit + 13 UI
tests pass, including AV1 playback and AV1 seek-resume, and a device build links.
Run on a Galaxy S25 Ultra (SM-S938U1, Android 17), clean-built (`./gradlew clean dist`, dav1d
fetched at the `plugin.json` pin): vcat built with this branch's `.aar` registered `vcat.dav1d`
and played a 1080p30 AV1 clip with `Video decoder initialized: vcat-dav1d-1.5.3`, 442 frames
rendered, 2 dropped, no decode errors.

### Packaging detail

The manifest travels inside the XCFramework as `vcat-plugin.json`, so the iOS plugin is one
drop-in, the same as the `.aar` with its `assets/plugin-manifest.json`. Xcode ignores extra
top-level files in an XCFramework, and vcat-d-ios's pickup links the slice `.a` files directly.

### Commits

Branch `vcatd-ios-plugin-model` (this commit). The app side is on vcat-d-ios branch
`plugin-model`.

---

## 2026-10-10 — Revert `max_frame_delay = 1`; it cost throughput and bought nothing

Ported from `vcatd-dav2d-plugin` along with two other decode-path fixes, then measured and backed
out. Same clip and conditions, opening ~30 s on device:

| setting | rendered | dropped |
|---|---|---|
| before the port | 896 frames (29.4 fps) | 3.3% |
| `max_frame_delay = 1` | 519 frames (17.1 fps) | **42.4%** |

CPU sat at 13.8%, about one core. Low delay confines the thread pool to tile parallelism inside a
single frame, so on a stream with few tiles the second thread has nothing to do and throughput
collapses. dav2d carried that setting to dodge an alt-ref defect dav1d does not have, so the cost
bought nothing here.

**The other two ports stay:** draining every ready picture rather than one per `decode()`, and
never refusing input. Both address real defects and neither constrains parallelism.

### Later note (2026-10-20)

`vcatd-dav2d-plugin` has since removed `max_frame_delay = 1` as well — the alt-ref EINVAL it was
working around turned out to be the one-picture-per-`decode()` drain bug, which that plugin had
already fixed. So both plugins now run at dav2d/dav1d's default frame delay, for the same reason
this revert gives.

Worth knowing for this plugin: `Dav1dDecoder` still extends `SimpleDecoder`, which emits at most
one output buffer per input and whose `dequeueOutputBuffer()` is `final`. On AV1 content where a
temporal unit yields more than one shown picture, that caps output at the input rate — the defect
that cost roughly half the frames on AV2 and produced the `-22` Ittiam reported. Not observed
here, but the fix, if ever needed, is `MultiOutputDecoder` in `vcatd-dav2d-plugin`.

### Commits

`4c38d1a`

---

## 2026-10-10 — Port the three dav2d decode-path fixes; a constant 12.7% of frames were being dropped

A 21 h dav1d run on `f1080p-p7-crf48-av1-fd2.mp4` dropped **12.7% of frames in every single
telemetry row** — min 12.5%, max 12.8%, standard deviation **0.03** across 437 rows — at 15%
CPU, with zero skip-to-keyframe events and the device cool. Load varies, scene complexity
varies, the device heats and cools, and the number did not move. That is a fixed ratio, which
means a mechanism, not a decoder struggling.

The accounting ruled out miscounting: 209 iterations x 10,790 frames = 2,255,110 expected
against 2,265,900 counted (the excess being the in-progress iteration), at 99.4% of realtime.
The frames existed and were genuinely discarded.

The cause was that this plugin never received the fixes `vcatd-dav2d-plugin` got during the AV2
alt-ref investigation. All three applied here too.

### One picture per `decode()`, with the surplus stranded

`nativeDequeueFrame` called `dav1d_get_picture()` exactly once. `SimpleDecoder`'s contract is one
output per `decode()` call, but dav1d can have several pictures ready at once, and the surplus
stayed inside the decoder to be handed out on later calls. Output therefore ran permanently
behind input, and the renderer charged the lag as dropped frames — a fixed fraction, independent
of load, with the CPU barely busy, which is exactly the signature observed.

Now drains to `EAGAIN` into a `std::deque<PictureHolder*> ready` on the context and hands out one
per call. Parked pictures are released on flush and close.

### Frame-parallel decoding added output latency

`max_frame_delay` was left at dav1d's default, so with `n_threads = 2` the decoder kept several
frames in flight. Each frame of delay is a frame interval of output latency that the renderer
sees as lateness. Now forced to `1`, using the thread pool for tile parallelism within a frame
instead — matching `vcatd-dav2d-plugin`.

### Declined input was discarded, not retried

A 16-packet cap made `nativeQueueInput` return `-EAGAIN`, and the Java side then drained one
frame and returned **without re-enqueueing the input**. `SimpleDecoder` removes the buffer from
its queue before calling `decode()`, so a declined packet is lost. That is silent bitstream loss,
not back-pressure — the same defect as dav2d's `605640e`. Input is now never refused; the backlog
is unbounded and only logged past a soft threshold of 64 packets.

**Unverified.** This is the diagnosis the evidence points to, built and confirmed present in both
ABIs, but not yet run. If correct, the next dav1d run should show the constant 12.7% collapse to
something small and load-dependent. If it does not, the pipeline theory is wrong and the
`earlyUs` diagnostic already in the vvdec renderer should be added here to measure the lateness
directly.

---

## 2026-10-04 — Hold the native frame rate: stop force-rendering late frames

**Theme:** A benchmark that lets playback slow down rewards the decoder that cannot keep up. This
removes the override that made that possible.

### The defect

```java
protected boolean shouldForceRenderOutputBuffer(long earlyUs, long elapsedRealtimeUs) {
    return earlyUs <= 0;          // "render when due or slightly late"
}
```

`DecoderVideoRenderer.processOutputBuffer` runs the force-render check **before** the drop
checks, so any frame that was due *or late* was rendered unconditionally and the
`shouldDropOutputBuffer` override below it (−50 ms) was unreachable dead code. No frame could
ever be dropped: when the decoder fell behind, the timeline stretched instead.

Removed rather than retuned, so ExoPlayer's default applies — force-render only when late **and**
more than 100 ms since the last render, which keeps the stall guard and leaves
`shouldDropOutputBuffer` to decide, with `shouldDropBuffersToKeyframe` (−500 ms) for falling far
behind.

### Why it matters, measured elsewhere

The clearest evidence came from the vvdec plugin, which carried an identical override. On
CPH2625 against a 604.8 s / 29.97 fps 1080p VVC stream, where realtime is 5.95 loops/hour:

```
vvdec 3.0.0   3.8 loops/hour = 0.64x realtime, frames_dropped = 0, 8.00 h battery
vvdec 3.2.0   5.8 loops/hour = 0.97x realtime, frames_dropped = 0, 6.57 h battery
```

3.0.0 was playing in slow motion while reporting no drops, so it looked like the better battery
result despite never delivering the content at its frame rate. That is the failure mode this
removes: with the fix, a decoder that cannot sustain the content reports it as dropped frames at
native rate rather than as a stretched timeline.

The same override was present in all four software decoder plugins, so `video.frames_dropped` had
been structurally zero for every one of them — which is why historical telemetry shows a maximum
of 0 or 1 dropped frames across every run.

### Effect on dav1d specifically — not yet established

The two CPH2625 dav1d runs available both sustained **exactly 10.0 loops/hour** across runs of
very different length (17.72 h and 11.02 h). A decoder-limited rate would be expected to vary
with thermal state, so that stability suggests dav1d was already being paced by renderer
back-pressure on this content and the override was never reached. If so, this change is a
correctness fix for content dav1d *cannot* sustain rather than something that alters the 1080p
AV1 results.

That is inference, not measurement: it depends on the nominal duration of
`av1-1920X1080p29.97fps-fd2`, which was not recorded in telemetry and could not be checked when
this was written. 10.0 loops/hour implies a 360 s clip if the runs were at realtime. Worth
confirming before comparing any dav1d result across this change.

---

## 2026-08-30 — Build dav1d from source; drop the committed prebuilt `.a` libs

**Theme:** Stop carrying a native dependency as a binary in git. With this change all VCAT decoder
plugins (vvdec, dav2d, dav1d) build their native dependency locally.

- **Removed `app/third_party/dav1d/`** — `lib/arm64-v8a/libdav1d.a` (1,141,330 bytes) and
  `lib/armeabi-v7a/libdav1d.a` (979,608 bytes) plus the vendored public headers. A prebuilt in git
  is permanent and adds another copy on every dependency bump.
- **`fetchDav1d` + `buildDav1d_<abi>`** clone dav1d at a pinned release into `app/build/dav1d/src`
  and meson-install a static lib into `app/build/dav1d/install-<abi>`, wired into `preBuild`.
  Overridable with `-Pdav1dRef`, `-Pdav1dRemote`, or `-PDAV1D_SRC` / `DAV1D_SRC` for a local
  checkout.
- dav1d builds with **meson**, not CMake, so the task generates an NDK cross file per ABI
  (`aarch64-linux-android` and `armv7a-linux-androideabi` at minApi 29). meson and ninja join the
  NDK as host prerequisites. `CMakeLists` consumes `DAV1D_INSTALL_<ABI>` instead of the
  `third_party` path, and its missing-library error now names the task that produces it.
- `.gitignore` ignores `*.a` / `*.so` so `git add -A` cannot reintroduce a prebuilt.

### Pinned to 1.5.3, not 1.5.4

1.5.3 is the release whose public headers match the prebuilt this plugin previously shipped, so
moving to a source build did not change decoder behavior. VCAT measures decode performance, so a
dav1d bump should be a deliberate act (`-Pdav1dRef=1.5.4`) rather than a side effect of changing
how the library is obtained. The only public-header delta between the two is an OS/2
`dllexport` branch in `dav1d/common.h`, irrelevant to Android; the bundled copy also carried an
internal `common/attributes.h` differing by an x86-64 `mcmodel` attribute, which the JNI never
includes.

### Verification

- Clean build produces `libdav1d.a` for both ABIs — 1,135,946 and 975,904 bytes vs the old
  prebuilts' 1,141,330 and 979,608 — links each statically into `libvcat_dav1d_jni.so` with 11 JNI
  entry points exported and **no unresolved `dav1d_` symbols**, and emits the AAR with
  `classes.dex` injected. 9 unit tests pass.
- **Not verified on-device:** the AAR built from source has not been exercised against real AV1
  content in the host.

### Outstanding

The prebuilts are gone from the working tree but **remain in the five earlier commits**, where they
were added by the initial commit. Removing them from history requires rewriting those commits
(`git filter-branch --index-filter` over the two `.a` paths) followed by a force-push; until then
the blobs are still reachable in the published history.

---

## 2026-08-15 — AV1-from-IVF confirmed operational end-to-end

- **IVF playback now works end-to-end on-device.** Up to and including the 2026-08-14 work below,
  IVF was **not operational** — only the container framing and AV1 sequence-header parsing were
  implemented and unit-validated, and playback was expected to need further renderer wiring.
- On 2026-08-15, once the host side (`VcatIvfExtractor` + IVF-selectable playlist picker) was in
  place, AV1-from-IVF played back end-to-end through the existing `Dav1dVideoRenderer` with **no
  plugin/renderer changes** — the dav1d renderer accepts IVF-delivered frames as-is.
- Doc-only entry; supersedes the "parsing only / playback deferred" note on the 2026-08-14 entry.

---

## 2026-08-14 — AV1 IVF parsing (`Av1IvfParser`)

- **`Av1IvfParser`** implements **`IvfParserExtension`** (api `1.0.4`): `ivfFourCc()` = `"AV01"`;
  `parseHeader()` peeks the first frame, skips the OBU temporal delimiter, and parses the AV1
  **sequence-header OBU** (from-scratch OBU walker + MSB-first bit-reader + LEB128) for
  width/height/color; sets `VideoConfiguration` + `initializationData` (the seq-header OBU).
  Peek-only (does not consume past the sequence header).
- `VcatDav1dPlugin.getSupportedContainerParsers()` → `[ivfParser]` (stays on `VcatDecoder`; no
  MP4 parser — AV1-in-MP4 uses the standard `av01` path).
- api dep `1.0.2 → 1.0.4`; added test deps (`exoplayer-testutils`).
- **Validated against a real AV1 IVF asset** (`av1_360x640_5s.ivf`, in `src/test/resources`):
  width 360 / height 640, BT.709 limited-range SDR, init data = seq-header OBU, peek-only read.
  **`Av1IvfParserTest` (6) + `Av1IvfIntegrationTest` (3) = 9/9 tests.** The integration test
  reproduces the IVF framing/timebase math (`VcatIvfExtractor` lives in the host repo and isn't
  importable here) and asserts the full field table against the fixture: `DKIF`/`AV01`, timebase
  15360/1, 150 frames, frame 0 @44 (pts 0), frame 1 payload @6868 (pts 33333µs @ 30fps), and the
  parsed `VideoConfiguration` (360×640, BT.709 limited, seq-header OBU init data at offset 2).
- **As of this entry: parsing only** — IVF was not yet operational; end-to-end *playback* was
  expected to need further renderer wiring. _(Resolved 2026-08-15: playback works end-to-end with
  no renderer changes — see the entry above.)_

---

## 2026-08-04 — Migrate to the `VcatDecoder` SPI

- `VcatDav1dPlugin` now implements the non-deprecated **`VcatDecoder`** SPI (was
  `VcatDecoderPlugin`, now deprecated).
- Dropped `getSupportedProfiles()` (not part of `VcatDecoder`). Added
  `getSupportedContainerParsers()` returning empty — AV1-in-MP4 uses the host's standard `av01`
  sample entry / MP4 extractor, so no custom container parser is advertised (IVF support is a
  later step).
- Reports **plugin API `0.1.0`** via the inherited `VcatDecoder.getPluginApiVersion()` default
  (legacy `VcatDecoderPlugin` decoders report `0.0.1`), so the host overlay can distinguish new
  vs. legacy decoders.
- Builds against `com.roncatech.vcat:vcatd-decoder-plugin-api:1.0.2` (`compileOnly`), published
  to Maven Local.
- Verified on-device: `vcat.dav1d` registers and decodes AV1 with no `UnsatisfiedLinkError`.

## Initial — external AV1 (dav1d) decoder plugin

- Extracted dav1d out of `libvcat` into this standalone plugin `.aar`. Package
  `com.roncatech.vcatd_dav1d_decoder`, native lib `libvcat_dav1d_jni.so`, MIME `video/av01`,
  plugin id `vcat.dav1d`.
- dav1d linked from bundled prebuilt static libs (`arm64-v8a`, `armeabi-v7a`) under
  `app/third_party/dav1d`. The `dist` task injects `classes.dex` (D8) into the AAR for the host's
  `DexClassLoader`.
- Dropped into vcat-d's `decoder-plugins/`; bundled by the host's `copyDecoderPluginsToAssets`.
- GPL-3.0-or-later; dav1d is BSD-2-Clause (see `LICENSE` third-party notice).
