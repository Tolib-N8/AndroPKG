<div align="center">

# andropkg

**Run Android apps on iPhone natively: no virtual machine, no JIT, no emulated kernel.**

![Platform](https://img.shields.io/badge/runs%20on-iOS%20%7C%20macOS%20(arm64)-black?logo=apple)
![Android](https://img.shields.io/badge/Android-14%20(API%2034)-3DDC84?logo=android&logoColor=white)
![ART](https://img.shields.io/badge/ART-ahead--of--time%20%2B%20nterp-4285F4)
![Graphics](https://img.shields.io/badge/graphics-Skia%20on%20Metal-8A2BE2)
![Status](https://img.shields.io/badge/status-experimental-orange)

*An APK is a set of arm64 machine code and dex bytecode. So is an iPhone app. andropkg keeps
only the parts of Android an app actually talks to and puts iOS underneath.*

[How it works](#how-it-works) · [What works](#what-works-today) · [Performance](#performance) ·
[Build it](#build-and-run) · [Roadmap](docs/ROADMAP.md)

</div>

---

## Why

Other ways of running Android apps on an iPhone boot a whole Android (Linux kernel, init,
zygote, system_server, SurfaceFlinger) inside a virtual machine. That means one app costs a
whole OS, it runs only in the foreground, and it needs a JIT that iOS doesn't really allow.

andropkg is closer to **Wine for Android**:

- The app's **dex bytecode** runs on the real **Android 14 ART**, compiled for iOS. The framework
  and converted apps are compiled to machine code ahead of time, on the Mac; ART's assembly
  interpreter (nterp) runs the rest, so no JIT is involved.
- The app's **native `.so` libraries** run as they are. Android and iOS are both arm64, so the
  ELF code is wrapped into signed Mach-O images and linked by our own ELF loader.
- The real **Android framework** (`framework.jar`, hwui, Skia, androidfw, minikin) runs in the
  app's own process.
- **Everything below the framework is iOS:**
  - Activities, windows and input are handled by lightweight system services in the app itself,
    so binder is not needed.
  - Rendering goes to Metal, audio to Core Audio, video to VideoToolbox, and WebView to WKWebView.

Each Android app becomes an ordinary, signed iOS app. A small one shows its first frame 0.17 s after
ART starts, and uses the memory of a native app.

## What works today

| Area | Status |
|---|---|
| **Runtime** | Android 14 ART + libcore on iOS. Machine code compiled ahead of time (dex2oat), nterp assembly interpreter for the rest, a boot image of the framework, concurrent copying GC with read barriers, JNI, threads, ICU, tzdata. |
| **Framework** | `framework.jar` and `framework-res` in one process. Activities, fragments, services, broadcasts, content providers, settings, accounts, keystore, notifications. |
| **UI** | Views and Jetpack Compose. Up to 120 frames a second on iPhones with ProMotion. Multi-touch, resampled to the time of each frame, the iOS keyboard as the input method (autocorrection, dictation, marked text, password and number fields, windows that make room for it), hardware keyboards, mice and trackpads, Apple Pencil, game controllers, dialogs and popups, multi-window composition, `RenderNode`, `RenderEffect` blur, RenderScript's built-in kernels. |
| **Graphics** | Views record display lists (`RenderNode`), and hwui plays what changed through **Skia Ganesh on Metal**, double-buffered per window, into a `CAMetalLayer`: elevation shadows, outlines, ripples, animated vectors and images, hardware layers. GLES 2/3 for NDK and `GLSurfaceView` (with ETC1), frames shown without a copy in memory. `SurfaceView`, `TextureView`, `SurfaceControl` layers, `SurfaceTexture` as an external texture, and `HardwareBuffer`s as EGL images. |
| **Native code** | Unmodified NDK `.so` files: ELF in Mach-O, bionic ABI on Darwin, TLS, Linux system calls and signals (Go, Unity, Mono), libraries built for 4 KB pages relaid out for 16 KB pages. The NDK's media and camera libraries (`AMediaCodec`, `AImageReader`, `ACameraManager`, ...) on the same codecs and cameras as Java's. |
| **Media** | `MediaCodec`:<br>• AAC (LC to xHE), MP3, Opus, Vorbis, FLAC, ALAC, Dolby (AC-3, E-AC-3), G.711.<br>• **H.264 and HEVC, and VP9 and AV1 where the chip has them, through VideoToolbox**, zero-copy to the GPU.<br>• Encoders: H.264, HEVC, AAC, Opus.<br><br>`MediaExtractor` for MP4 (also in fragments), WebM/Matroska, Ogg, MP3, AAC, AMR, FLAC and WAV, from files, the app's own sources and the network, piece by piece; `MediaPlayer`/`VideoView` for all of these.<br><br>**Recording:** `AudioRecord`, `MediaRecorder` and `MediaMuxer` (MP4, 3GP, Ogg).<br><br>AudioTrack, AAudio and OpenSL ES on Core Audio, with audio effects, audio focus, calls, headphones and the volume.<br><br>ExoPlayer/Media3 work.<br><br>**Camera2** and the old `Camera` API on AVCaptureSession: previews (also as OpenGL textures), YUV analysis, photos. |
| **Web** | `android.webkit.WebView` on WKWebView: JavaScript bridge, message channels (also through `androidx.webkit`), pages from the APK, requests answered by the app, cookies, downloads, dialogs, new windows, errors, saved history. |
| **System apps** | Intents for Android's system apps open iOS's screens: links in Safari, browser sign-in (AppAuth, Custom Tabs), the share sheet, Quick Look, Photos, Camera, and the Storage Access Framework on Files. Other iOS apps open a converted app by its links. |
| **Notifications** | Android's notifications as iOS's: buttons, an answer typed into one, pictures, groups, the badge; they reach the app also after iOS has ended it. |
| **Settings** | The iPhone's languages, region, time zone, 12/24 hours, dark mode, text size and bold text, also when they change; an app's own language and night mode. |
| **Device** | Clipboard, vibration, Face ID (`BiometricPrompt`), location and geocoder, alarms, wake locks, battery, sensors, screen rotation, Bluetooth Low Energy (as a central and as a device), printing and PDFs. |
| **Speech** | `TextToSpeech` with iOS's voices, `SpeechRecognizer` on iOS's recognizer. |
| **Personal data** | Contacts, calendars and the media library through Android's providers, each behind iOS's own permission. |
| **Storage & net** | Android paths mapped into the iOS sandbox. SQLite, SharedPreferences, TCP and UDP sockets (Linux's options and abstract names, too), TLS (Conscrypt/BoringSSL). The iPhone's real network state (Wi-Fi, cellular, Low Data Mode), `DownloadManager`, service discovery (`NsdManager`), and installing the APKs that apps download. |
| **Getting apps onto the iPhone** | An APK as its own signed iOS app (`scripts/convert-ipa.sh`), or opened on the phone in AndroPkg, a launcher that installs APKs from Files and the share sheet without a computer. |

### Real apps

- **Yandex Music.** Works end to end:
  - sign-in through its WebView flow, and the sign-in persists;
  - Compose home screen, search and profile;
  - music playback through ExoPlayer;
  - video track covers through `TextureView`.
- **Spotify.** Reaches its first frame in about 2 s and signs in.
- **From F-Droid**, compiled, on an iPhone 16 Pro: AntennaPod, NewPipe, Feeder, Loop Habit Tracker, Shattered Pixel Dungeon and
  Mindustry; Element up to its sign-in.

A corpus of 55 test apps (`tests/apps/`) covers lifecycle, widgets, input, the keyboard, multi-touch, multi-window, storage,
media, video, camera, recording, refresh rates, system intents, notifications, settings, the network, downloads, service discovery, Bluetooth, contacts, calendars, speech, printing, NDK, signals, GLES, WebView and GPU memory, and one of them calls every getter of the Android SDK. It runs on every change.

## How it works

```mermaid
flowchart TB
    subgraph APK["Android app (unchanged APK)"]
        DEX["dex bytecode"]
        SO["native .so (arm64 ELF)"]
        RES["resources, assets"]
    end

    subgraph RT["andropkg runtime: one iOS process"]
        ART["ART (Android 14)<br/>machine code · nterp · CC GC"]
        FW["framework.jar · hwui · androidfw · minikin"]
        SVC["in-process system services<br/>activities · windows · input · packages"]
        LDR["ELF loader + bionic shim<br/>(ELF wrapped in signed Mach-O)"]
    end

    subgraph IOS["iOS"]
        MTL["Metal<br/>Skia Ganesh · CAMetalLayer"]
        AV["Core Audio · VideoToolbox · AVFoundation"]
        WK["WKWebView"]
        UIK["UIKit: touches · keyboard · lifecycle"]
    end

    DEX --> ART --> FW
    FW <--> SVC
    SO --> LDR
    FW --> MTL
    FW --> AV
    FW --> WK
    UIK --> SVC
```

Some of the less obvious pieces:

- **No memory below 4 GB.**
  - ART stores object references as 32-bit values, but iOS maps nothing below 4 GB.
  - andropkg reserves a 4 GB reference arena pinned at `0x7000000000`. A reference is the
    pointer's low 32 bits, and turning it back into a pointer is a single
    `orr xN, xN, #0x7000000000`, an AArch64 logical immediate. This is how nterp's hand-written
    assembly runs unchanged in spirit.
- **Machine code without a JIT.**
  - iOS runs only signed code, so ART's own compiler (dex2oat) works ahead of time: on the Mac for
    the framework and converted apps, and inside AndroPkg for apps installed on the iPhone, the
    first time they open. Its ELF output is wrapped into a signed Mach-O library, like an app's
    `.so` files, and ART loads it through dyld.
  - Of the framework, only what apps use is compiled, as on a phone: by Android's own profiles and
    one recorded from the test apps. That is 23 MB instead of 146, and no slower.
  - Apps are compiled whole up to 10 MB of dex code; an iPhone 16 Pro needs 1.5 s for 8.5 MB.
    Of larger ones, the methods in the baseline profile of their APK are, and those that the
    runtime saw running when the app was used.
  - If iOS refuses the machine code, for example because it wasn't signed again, the app still
    runs, interpreted.
- **A boot image without code.**
  - Android starts an app from an image: the framework's classes, methods, strings and objects as
    they are in memory after loading, in one file. Android's image also has the machine code, which
    iOS would not run, and needs memory below 4 GB.
  - andropkg's (21 MB) has data only, at a fixed address in the reference arena. The machine code of
    all framework jars is in one signed library. When the app is built, each method in the image
    learns where in that library its code is; at the start, one pass over the 200,000 methods adds the
    address at which iOS loaded it. That takes 2 ms.
  - The same image fits the iPhone and the Mac. Without it, or if it doesn't match the jars, the
    framework's classes are loaded one by one, as before.
- **The screen's own clock.**
  - Everything that draws frame by frame waits for the same tick: `Choreographer`, the NDK's, the
    render thread's own animations, and games in `eglSwapBuffers`. On the iPhone the tick is the
    screen's (`CADisplayLink`), 120 times a second with ProMotion, and it stops when nobody waits for a
    frame. In the background a timer takes over, because Android's clock never stops.
  - Apps see a display with modes of 60 and 120 Hz. It changes to 60 in low power mode, and when the
    app wants that: for its window, or with `Surface.setFrameRate`.
  - A finger's moves are collected until the frame, and its place is worked out for the time of the
    frame, as Android does it. How far back that time lies follows how late touches come. So a list
    moves evenly however touches and frames fall.
- **nterp on Mach-O.**
  - ART's assembly interpreter is generated from its templates and ported from ELF/GNU-as to
    Apple's assembler at build time (`tools/nterp_macho.py`).
  - Every dereferenced reference is decompressed.
  - The card-marking write barrier is fixed to use full addresses.
- **ELF inside Mach-O.**
  - The converter re-packs ELF segments into a signed Mach-O dylib at the same relative
    addresses, so ADRP and GOT addressing keep working.
  - Before signing it rewrites `svc #0` into syscall trampolines and `mrs tpidr_el0` into loads
    of the bionic thread pointer. XNU owns `TPIDR_EL0`, so the instruction cannot be left as is.
- **ART method overrides.** A short table makes selected framework methods native, so the
  runtime can supply behaviour that Android lacks or does elsewhere, for example
  `Canvas.drawRenderNode` on software canvases and `TextureView.draw`.
- **Build without Soong.** `tools/bp.py` reads `Android.bp` and `tools/gen_cmake.py` writes
  CMake. AOSP changes live as patches in `runtime/patches/`.

The original design document (in Russian) is [docs/PLAN.md](docs/PLAN.md).

## Performance

Measured on an iPhone 16 Pro. Machine code against ART's assembly interpreter (nterp), which
itself is 2 to 7 times faster than ART's portable one:

| | Interpreted | Machine code |
|---|---|---|
| Method calls (`fib`) | 4.3 ms | **0.20 ms** (~21×) |
| Virtual calls | 11.6 ms | **1.0 ms** (~11×) |
| Loops over arrays | 4.5 ms | **0.12 ms** (~37×) |
| `HashMap` | 21.3 ms | **1.1 ms** (~19×) |
| Sorting | 8.7 ms | **2.6 ms** (~3×) |
| Building strings | 34.5 ms | **16.6 ms** (~2×) |
| Main thread, one frame of a scrolling list | 2.0 ms | **1.0 ms** |
| D8, Google's dexer (8.5 MB of dex code), on 640 KB of classes | 16.0 s | **1.6 s** (~10×) |

From the start of ART to an app's first frame (compiled apps, medians of a few starts):

| | Without the boot image | With it |
|---|---|---|
| Loop Habit Tracker | 0.21 s | **0.17 s** |
| AntennaPod | 0.42 s | **0.33 s** |
| Shattered Pixel Dungeon | 0.37 s | **0.33 s** |

The first start after an installation takes 0.3 to 0.9 s.

Frames, with the screen at 120 Hz and held at 60 (compiled apps; the frames come evenly at both):

| | 60 Hz | 120 Hz |
|---|---|---|
| Shattered Pixel Dungeon: from drawing a frame to the screen | 31 ms | **15 ms** |
| ... the processor's power for it | 0.03 W | 0.06 W |
| Scrolling a list: the processor's power for it | 0.02 W | 0.05 W |
| The GPU's part of a frame | 1.5 to 2.7 ms | 1.5 to 2.7 ms |

While nothing moves, no frames are drawn and the clock stands still.

A small app uses about 150 MB of memory, and 75 MB in the background.

Real apps, measured before there was machine code:

| | |
|---|---|
| Spotify, first frame | ~2 s |
| Yandex Music, memory while browsing | ~400 MB, stable |

Android renders at 2 px/pt on 3× screens and iOS scales the result (`ANDROPKG_RENDER_SCALE`
overrides this).

## Build and run

**Requirements**
- An Apple silicon Mac (macOS 14.4 or later) with Xcode.
- Homebrew: `brew install lld xcodegen ffmpeg openjdk@17`.
- The Android SDK with build-tools 36 and a platform `android.jar`, used to build the Java
  parts and the test APKs. See `scripts/build-java.sh` for the paths it expects.
- An iPhone with iOS 17.4 or later. A free Apple developer account is enough.

```sh
# 1. Sources and Android 14's Java side (about 450 MB of AOSP, plus the emulator image's jars)
scripts/fetch-aosp.sh
prebuilts/extract-android14.sh

# 2. Your signing identity (gitignored)
cp Config/Local.xcconfig.example Config/Local.xcconfig   # DEVELOPMENT_TEAM, bundle id prefix

# 3. The runtime for the Mac (the fast development loop) and the test corpus
cmake -S runtime -B build/runtime-macos -G Ninja && ninja -C build/runtime-macos
scripts/build-java.sh
scripts/test-mac.sh              # every test app, with pixel checks

# 4. On the iPhone (the runner configures and builds the iOS runtime, then installs and launches)
scripts/runner-ios.sh --apk hello                    # a test app
ANDROPKG_INTERACTIVE=1 scripts/runner-ios.sh --apk <name>
#   ^ your own APK: build/apps-ext/<name>.apk (gitignored)
scripts/runner-sim.sh hello                          # a test app in the iOS Simulator: iOS's own screens

# 5. One Android app as its own iOS app: name, launcher icon, compiled classes
scripts/convert-ipa.sh path/to/app.apk -o app.ipa --install

# 6. AndroPkg.ipa and source.json for AltStore, SideStore and other signing tools
scripts/package-ipa.sh --version 1.0
```

<details>
<summary><b>Debugging switches</b> (environment variables, passed through to the iPhone by the runner)</summary>

| Variable | Effect |
|---|---|
| `ANDROPKG_NO_AOT=1` | Build and run without machine code: everything interpreted. |
| `ANDROPKG_NO_IMAGE=1` | Build and run without the boot image: the framework's classes are loaded one by one. |
| `ANDROPKG_AOT=all` | Compile apps whole at any size (over 10 MB of dex code: by their baseline profile). |
| `ANDROPKG_VM_OPTIONS="-verbose:oat"` | More options for ART (on the iPhone). |
| `ANDROPKG_NO_NTERP=1` | Use ART's C++ switch interpreter instead of nterp. |
| `ANDROPKG_NO_GPU=1` | Rasterize on the CPU instead of Metal. |
| `ANDROPKG_NO_RENDER_THREAD=1` | Draw and show frames on the UI thread. |
| `ANDROPKG_SOFTWARE_VIEWS=1` | Let views draw every frame anew instead of recording display lists. |
| `ANDROPKG_REDRAW_ALL=1` | Draw whole windows, not only what changed. |
| `ANDROPKG_RENDER_SCALE=3` | Render at native resolution. |
| `ANDROPKG_LOG_THROWS=<lines>` | Log every thrown exception, with stack depth `<lines>`. |
| `ANDROPKG_LOG_MEDIA=1` | Trace MediaCodec, MediaExtractor and MediaPlayer. |
| `ANDROPKG_LOG_MEMORY=1` | Log the app footprint, what it consists of, GPU memory, and the load of the processor. |
| `ANDROPKG_LOG_FRAMES=1` | Log how evenly frames come on the screen, and what a game's frames are spent on (iPhone). |
| `ANDROPKG_HZ=60` | Hold a 120 Hz screen at 60, to compare. |
| `ANDROPKG_NO_RESAMPLING=1` | Give apps a finger's moves as they come, not as of the time of the frame. |
| `ANDROPKG_LOG_RENDERNODES=1` | Dump the RenderNode trees drawn by software canvases. |
| `ANDROPKG_NO_VDEX_CACHE=1` | Use the verification caches read-only (`=2`: not at all). |
| `ANDROPKG_NO_PREVERIFY=1` | Build without verifying classes ahead of time. |
| `ANDROPKG_CHECK_REFS=1` | Check every JNI reference argument (finds bad decoding). |
| `ANDROPKG_LOG_JNI=<class prefix>` | Trace JNI calls into matching classes. |
| `ANDROPKG_LOG_NDKFS=1` | Trace NDK file system calls. |
| `ANDROPKG_LOG_NDKNET=1` | Trace NDK network calls. |
| `ANDROPKG_TEST_SCRIPT="wait 2000; tap x,y; pixel x,y"` | Script input and check pixels. |

</details>

## Repository layout

```
runtime/        CMake build of ART, libcore, the framework's native side and andropkg's bridges
  art/            Darwin pieces of ART (native stacks, in-process JNI invocation)
  android_runtime/, graphics/, media/, opengl/, webview/   framework JNI on iOS
  aot/            which framework methods are compiled ahead of time, and classes for the boot image
  compat/         Linux compatibility: futex, epoll, paths, the reference arena
  patches/        changes to AOSP, applied on fetch
services/       Java: the in-process system services (activities, windows, packages, ...)
ndk-libs/       the NDK's public libraries on Darwin (libc, libandroid, AAudio, OpenSL ES, ...)
loader/         ELF loader for wrapped images
converter/      Swift: ELF to Mach-O wrapping, instruction rewriting, 4 KB to 16 KB relayout
host-app/       the iOS app that hosts the runtime
shim/           syscall and TLS trampolines
tools/          Android.bp to CMake, ELF assembly to Mach-O, nterp port
tests/apps/     the test corpus
scripts/        build, run and test helpers
docs/           design notes and roadmap
```

## Roadmap

The full list with milestones is in [**docs/ROADMAP.md**](docs/ROADMAP.md). In short:

**Legend:** ✅ done · 🔄 in progress · ⏳ planned

- ✅ **M0–M5:** ART on iOS without JIT, the framework in one process, interactive apps, native code
  (NDK), media, WebView, video, and installing APKs.
- 🔄 **M6, speed:**
  - ✅ nterp, a hardware renderer on the GPU with a thread of its own, 2× render scale;
  - ✅ machine code compiled ahead of time: the framework, converted apps, and apps on the iPhone
    itself, the first time they open;
  - ✅ memory that goes back to iOS when it asks for it;
  - ✅ a boot image: the framework's classes ready to use, a small app's first frame after 0.17 s;
  - ✅ 120 frames a second on iPhones with ProMotion, for apps and games, and touches in step with them;
  - ⏳ the same for the classes of the app itself.
- 🔄 **Real apps:**
  - ✅ iOS's side of Android's services: notifications, camera, recording, contacts, calendars, Bluetooth LE,
    printing, speech, Face ID, network state, service discovery, jobs;
  - ✅ sound as on Android: every codec the iPhone has, `MediaExtractor` and `MediaPlayer` of our own,
    effects, audio focus, headphones, volume;
  - ✅ Linux's system calls, signals and socket options (TCP and UDP) for Go, Unity and Mono;
  - ✅ every getter of the Android SDK answers as on a phone;
  - ✅ seven apps from F-Droid, compiled, on the iPhone;
  - 🔄 a larger corpus of popular APKs, and the gaps they share;
  - ⏳ decoders that iOS lacks: VP8, AMR;
  - ⏳ a replacement for common Google Play Services APIs.
- 🔄 **Delivery:**
  - ✅ an APK as its own signed IPA, and AndroPkg, the launcher, with a way home from every app;
  - ✅ native libraries converted and signed on the iPhone;
  - ✅ a package for AltStore and SideStore (not yet tried with them);
  - 🔄 Android's app stores inside AndroPkg: F-Droid's client installs apps on the Mac, RuStore is next.

## Limitations

- **Experimental.** Many apps will hit unimplemented corners.
- **Machine code needs a certificate.** An app opened in AndroPkg on the iPhone is compiled there if
  the certificate that signed AndroPkg has been imported (a `.p12`, once). Without it, the app is
  interpreted, on a compiled framework.
- **No multicast or broadcast on the Wi-Fi.** iOS keeps sending them for apps with an entitlement of
  Apple's. (Android's own service discovery, `NsdManager`, works: through Bonjour.)
- **No Google Play Services.** Apps that require them won't sign in or will degrade.
- **No anti-tamper apps.** Apps that issue raw syscalls from encrypted code can't be supported:
  the code can't be rewritten before signing.
- **Distribution is sideloading only.** Use a free Apple developer account, AltStore/SideStore,
  or a similar tool.

## Legal

andropkg isn't affiliated with Google, Apple or the makers of any app mentioned here.
- **Trademarks.** Android is a trademark of Google LLC.
- **AOSP code.** The AOSP sources it builds on are under their own licenses (mostly
  Apache 2.0); see `third_party/` after fetching.
- **Apps.** You need the rights to the APKs you run.
- **This project's license.** andropkg's own code is under the **GNU General Public License
  v3.0** (see [`LICENSE`](LICENSE)). Anyone who distributes a modified version must release its
  source under the same license. The AOSP code under `third_party/` keeps its own licenses.
