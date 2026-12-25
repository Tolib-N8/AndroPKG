# Roadmap

andropkg runs Android 14 apps on iOS by porting the Android runtime and framework, not by
virtualizing Android. The milestones below track that work, from the first feasibility spikes
to running real apps quickly.

**Legend:** ✅ done · 🔄 in progress · ⏳ planned

---

## ✅ M0: Feasibility spikes (iPhone, no JIT)

These questions decided whether the approach could work at all.

- ✅ ELF code from an Android `.so` runs after being wrapped into a signed Mach-O and loaded with
  `dlopen`.
- ✅ Relocations work: RELA, Android's packed APS2 and RELR, with `init_array`.
- ✅ `svc #0` is rewritten into syscall trampolines (about 22 ns per call, all registers kept).
- ✅ Thread-local storage works. XNU owns `TPIDR_EL0`, so `mrs tpidr_el0` is rewritten into a
  load from a Darwin TSD slot.
- ✅ A SIGSEGV handler with PC redirection works, which ART's implicit null checks need.

## ✅ M1: ART and libcore on iOS

- ✅ Android 14 ART builds for iOS without Soong (`Android.bp` → CMake).
- ✅ **Base-relative compressed references.** iOS has no memory below 4 GB, so ART uses a 4 GB
  reference arena.
- ✅ ART's ELF assembly is ported to Mach-O at build time.
- ✅ A Linux compatibility layer: futex, epoll on kqueue, 16 KB pages, signals.
- ✅ The concurrent copying GC with read barriers, ICU, tzdata and BoringSSL/Conscrypt.

## ✅ M2: The framework in one process

- ✅ `framework.jar` and `framework-res` load from Android 14's own image.
- ✅ In-process system services replace binder IPC: activities, windows, packages, input,
  display, audio, connectivity, notifications, accounts, storage and more.
- ✅ `ActivityThread` starts the app, and activities render through hwui.

## ✅ M3: Interactive apps

- ✅ Touch input with batched move history (multi-touch since), and the iOS keyboard as the IME.
- ✅ Activity lifecycle with results, translucent activities, recreation, and back gestures.
- ✅ Resources and configuration (density, dark theme), SharedPreferences, SQLite and networking.
- ✅ Android paths are mapped into the iOS sandbox.
- ✅ An AndroidKeyStore (software provider) and AccountManager.

## ✅ M4: Native code (NDK)

- ✅ Unmodified NDK libraries run: libc, libm, libdl, liblog, libandroid, libz, jnigraphics.
- ✅ Libraries built for 4 KB pages are relaid out for 16 KB pages. Code addressing is fixed up
  (ADRP, ADR, literal loads) along with unwind tables.
- ✅ EGL and GLES 2/3 for NativeActivity and `GLSurfaceView`. Who asks for ES 2 gets ES 3 with ES 2's
  extensions, as from Android's drivers: ETC1 textures, textures of any size, half floats. Frames go
  to the screen, to encoders and to `ImageReader`s on the GPU, without being read back.
- ✅ `AHardwareBuffer`/`HardwareBuffer` on IOSurface: shared by Java, native code, bitmaps, the camera,
  video decoders and OpenGL (EGL images).
- ✅ What native code asks of the platform besides: `AChoreographer`, `ASensorManager`,
  `AImageDecoder`, system fonts, EGL fences, thermal state, networks, permissions.
- ✅ Nearly all of bionic's public functions (POSIX and `timerfd` timers, C11 threads, `glob`,
  `getifaddrs`, wide text, `iconv`, resolver messages, ...). What iOS doesn't allow (processes,
  terminals, other users) fails with Linux's error codes, as on a locked-down Android.
- ✅ All 64 Linux signals, with registers that a handler reads and changes, alternate stacks, and
  faults that ART sees first: what Go's runtime, the garbage collectors of Unity and Mono, and crash
  reporters live on. System calls by their numbers, also from a goroutine's 2 KB stack.
- ✅ Thread-local variables of libraries built for Android 10 and later (TLS descriptors).
- ✅ AAudio and OpenSL ES on Core Audio.
- ✅ `libmediandk`: codecs with buffers, surfaces and callbacks, extractors (files, descriptors, an
  app's own data source), the muxer, `AImageReader`. No DRM.
- ✅ `libcamera2ndk`: cameras and their characteristics, preview, frames and photos for native code, on
  the service that Camera2 uses.

## ✅ M5: Media, web and delivery

- ✅ Layers of an app's own: `SurfaceControl` with transactions that show at once, and
  `ASurfaceControl`: buffers, places, crops, order, colors, callbacks, buffers that come back, times
  to come. Closed windows give their GPU memory back.
- ✅ `MediaCodec` audio decoders (AAC in all its kinds, also when radio stations don't say that it is
  HE-AAC; MP3, Opus, Vorbis, FLAC, ALAC, AC-3, E-AC-3, G.711), `MediaExtractor` and `MediaPlayer`.
  ExoPlayer/Media3 play. Films' surround sound comes out of two speakers with all of its channels.
- ⏳ AMR (old voice messages) on the iPhone: macOS decodes it, iOS doesn't, so there it isn't offered.
- ✅ **`MediaExtractor` on readers of our own** (`runtime/media/demuxer_*.cc`): MP4 (also in fragments),
  WebM/Matroska (also live streams), Ogg, MP3, ADTS, AMR; FLAC, WAV and AIFF as PCM. They read piece
  by piece, so a film of many gigabytes opens at once, from a file, the app's `MediaDataSource` or
  the network. Packets, times and key frames agree with ffprobe's; tens of thousands of broken files
  do no harm.
- ✅ **`MediaPlayer`** with an engine of our own beside AVPlayer: WebM, Matroska, Ogg, an app's own
  `MediaDataSource`, servers that know no parts of files. Exact seeks, loops and a next player without a
  gap, tracks to choose from, subtitles, speeds, buffering; states and errors as Android's.
  `MediaMetadataRetriever` has frames of all these, and HEIC pictures.
- ✅ **Video:** H.264 and HEVC through VideoToolbox, VP9 and AV1 (8 and 10 bits) where the chip decodes
  them, shown on `SurfaceView`, `TextureView` (`SurfaceTexture`) and `VideoView`, zero-copy as Metal
  textures. ⏳ VP8, and VP9 on older chips, need a decoder of our own.
- ✅ `WebView` on WKWebView, with a JavaScript bridge and cookies.
- ✅ An iOS host app that runs an APK; the runner bundles the APK, the runtime and the
  framework into it (`scripts/runner-ios.sh`).

## ✅ Performance, phase 1

- ✅ **nterp.** ART's assembly interpreter is ported to Mach-O with compressed references. It is
  2–7× faster than the C++ switch interpreter.
- ✅ **GPU rendering.**
  - Skia Ganesh on Metal, with windows composed into a `CAMetalLayer`.
  - Double-buffered window targets with no per-frame copies.
  - `RenderNode` layers on the GPU.
- ✅ **Render scale.** Android renders at 2 px/pt on 3× screens.
- ✅ **GPU memory.** Metal objects on ART threads are released in autorelease pools, and a
  regression test guards against leaks.
- ✅ **Memory goes back to iOS**, which ends the largest apps first. ART zeroed what it had collected
  and kept it; now it keeps 16 MB for what the app allocates next, and nothing in the background.
  A small app: 264 MB before, 151 now, 75 in the background (iPhone 16 Pro; 57 of the 151 are
  Metal's own while something moves).
  - An app hears of it when it is hidden and when iOS warns that memory is short
    (`onTrimMemory`, `onLowMemory`), and then the GPU's copies of pictures and glyphs go, too.
  - `ActivityManager` tells it the truth: a heap of 256 MB, or 512 (it was 16, so apps kept tiny
    caches), the memory that iOS still lets it have, its processes, services and tasks.
- ✅ **Verification cache and preverification.** Without dex2oat, every class an app or the
  framework used was verified on each launch (79% of Spotify's main thread at startup).
  `scripts/preverify.sh` now verifies every class of the framework and of the app ahead of
  time on the Mac, and the vdex files ship in the bundle; launches also record what they
  verify. Spotify reaches its first frame in about 1.3 s instead of 2.8 s on an iPhone 16 Pro,
  from the first launch on.
- ✅ **A JNI race.** Threads created while the JNI table for Android code was being installed
  kept ART's own table, and Android code on them passed its variadic arguments in the wrong
  calling convention: stack garbage became objects. Faster startups made it frequent.
- ✅ The framework's own dex files are no longer structurally re-verified on every launch.
- ✅ Native libraries load faster: NDK symbol lookups are cached and search only the right
  image (RTLD_FIRST), instead of every image in the process.

## 🔄 Real-world compatibility

Real apps drive this work. Each app's failures turn into general fixes and regression tests.

| App | State |
|---|---|
| **Yandex Music** | ✅ Sign-in (WebView), persisted session, Compose UI, playback, video covers. |
| **Spotify** | ✅ Launch (about 2 s to first frame) and sign-in. Content depends on the account region. |

- 🔄 Build a corpus of popular APKs (messengers, social, media, games, utilities) and fix the
  shared gaps. All 25 apps so far reach their first frame (`scripts/corpus-mac.sh`), among
  them Element, NewPipe, AntennaPod, Conversations, and the libGDX games Shattered Pixel
  Dungeon and Mindustry.
- ✅ libffi closures without JIT (JNA, Element's Matrix crypto): the converter redirects an
  image's `ffi_closure_alloc`/`ffi_closure_free` to an allocator whose trampolines are
  pre-signed, and replaces reads of `CTR_EL0` (forbidden on Apple) with a constant.
- ✅ Multi-touch: pointer down/up, moves with every finger, batched history. Moves come once a frame,
  resampled to its time (Android's `InputConsumer`), with the times and the places in between that iOS
  gives. In a test, a finger that glides evenly moves as evenly from frame to frame at 120 Hz though
  its touches come 2 to 12 ms late; without this, its speed is off by 90 %.
- ✅ JobScheduler: apps' background work (WorkManager) runs, as Yandex Music's library sync.
- ✅ Video decoders hold back input when their output piles up (no runaway memory).
- ✅ Hardware keyboards (typing in the user's layout, shortcuts with ⌘ as Ctrl, focus by Tab and
  arrows, key repeat, long presses), mice and trackpads (hover, buttons, wheel), Apple Pencil
  (pressure, tilt), and game controllers (buttons, sticks, triggers, rumble, battery), all as
  Android `InputDevice`s that come and go. Checked on the iPhone with iOS's virtual controller;
  not yet with real devices.
- ✅ The iOS keyboard as a real input method: a hidden iOS text view holds the text around the
  cursor, so autocorrection, dictation, marked text (Chinese, Japanese) and codes from messages
  work; the kind of field picks the keyboard (numbers, email, passwords on iOS's own secure one),
  its action is on the return key; windows resize or get the insets, with their animation; back
  closes it first.
- ✅ Notifications as iOS notifications: the text of each style (messages, inbox, long text),
  pictures, buttons, an answer typed into one (`RemoteInput`), groups, the badge, channels'
  importance, iOS's permission behind `POST_NOTIFICATIONS`. What the user does with one reaches
  the app also when iOS has ended it meanwhile. An alarm clock's time is shown by iOS while the
  app is suspended.
- ✅ Playback controls on the lock screen and in Control Center (MediaSession → Now Playing).
- ✅ Camera: Camera2 on AVCaptureSession (previews, YUV analysis, photos, focus, zoom, torch),
  "take a photo" intents on the iOS camera screen, saving to the gallery, and the photo picker.
- ✅ `ImageWriter`, opaque (`PRIVATE`) images and `HardwareBufferRenderer`; copies of what is on the
  screen: `PixelCopy`, `TextureView.getBitmap`.
- ✅ The old `android.hardware.Camera` API (previews, NV21/YV12 callbacks, autofocus, photos).
- ✅ Camera and video frames as OpenGL textures (`SurfaceTexture.updateTexImage`,
  `samplerExternalOES`), zero-copy on iOS; `GLUtils` and ETC1 textures.
- ✅ Intents for Android's system apps, on iOS's own screens: links (Safari, or the iOS app they
  belong to), sign-in pages that return through the app's URL scheme (AppAuth, Custom Tabs),
  sharing, viewing files, mail, phone, maps, and the Storage Access Framework on Files: open,
  create, folders, access kept between launches.
- ✅ Links from other iOS apps into a converted app: `scripts/convert-ipa.sh` puts the schemes of
  its intent filters into Info.plist. (`https` App Links need the website's owner: iOS opens
  them only in apps that the site names.)
- ✅ Sign-in pages that return through an `https` App Link. iOS would not give such a link back to
  the app, so these pages open in a browser of AndroPkg's own, which shows the site's name and
  whether the connection is safe. (Google shows no sign-in page in browsers inside of apps.)
- ✅ The iPhone's network as it is, instead of "Wi-Fi, connected" always: `ConnectivityManager`
  callbacks, broadcasts, addresses, DNS and router, metered networks, Low Data Mode as Data
  Saver, `WifiManager`. Jobs (WorkManager) wait for the network and the charger they ask for.
- ✅ UDP (`DatagramSocket`, `MulticastSocket`, `DatagramChannel`) and the options of sockets with
  Linux's numbers and meanings on Darwin's, for Java, NIO, `Os` and native code. Sending multicast
  and broadcast on the Wi-Fi needs an entitlement of Apple's.
- ✅ `DownloadManager`: redirects, going on after a cut and in the next launch, waiting for
  Wi-Fi, notifications, the list that apps query. A download goes on for a while after the app
  leaves the screen (what iOS allows).
- ✅ Installing an APK that an app downloaded (`ACTION_VIEW`, `INSTALL_PACKAGE`,
  `PackageInstaller`) and removing apps, each after asking the user. (With the native libraries
  that such an APK may have, signing works as for any import.)
- ✅ Recording: the microphone (`AudioRecord`, AAudio and OpenSL ES input) behind iOS's own
  permission, `MediaRecorder` with sound, a Surface or the camera (pause, limits, next files),
  and `MediaMuxer`: MP4, 3GP, Ogg, ADTS. (Voice "as AMR" is AAC: iOS has no AMR encoder.)
- ✅ `Surface.lockHardwareCanvas` and `HardwareRenderer` on any Surface, through the GPU.
- ✅ `MediaMetadataRetriever` frames (video thumbnails), rotation, location, date.
- ✅ The phone itself, instead of empty answers: the clipboard (iOS's pasteboard, text, HTML,
  pictures), vibration and haptic feedback (Core Haptics), wake locks, "keep the screen on" and a
  window's brightness, the battery, power saving and thermal state.
- ✅ Sensors on Core Motion's fusion: accelerometer, gyroscope, compass (with and without their
  bias), gravity, linear acceleration, the rotation vectors, proximity, pressure and steps (these
  two behind iOS's Motion & Fitness permission), for Java and native code, at the rates asked for.
- ✅ The phone's settings as Android's: languages and region, time zone, 12/24 hours, dark mode,
  text size, bold text. A change reaches running apps as on Android (activities are created again
  or told, broadcasts). Per-app language (`LocaleManager`) and night mode (`UiModeManager`).
- ✅ Content observers (`ContentResolver.notifyChange`, `Cursor.setNotificationUri`), which lists
  backed by an app's own provider need to update; `ACTION_TIME_TICK`; an `ANDROID_ID` for each app.
- ✅ `AlarmManager`: alarms go off while the app runs, and those due while iOS had it suspended or
  closed go off when it is back (they are kept between launches).
- ✅ Face ID, Touch ID and the passcode as `BiometricPrompt`, `FingerprintManager` and the
  keyguard; location (`LocationManager` on Core Location, behind iOS's permission, precise or
  not) and the `Geocoder`.
- ✅ The screen turns with the device and with what the app asks for (`screenOrientation`,
  `setRequestedOrientation`): activities are created again with their state or get
  `onConfigurationChanged`, and iOS's screen turns once the app has drawn itself for it. The
  Dynamic Island is Android's display cutout; iOS's status bar and home indicator follow the
  app's system bars (immersive mode, light or dark icons).
- ✅ `NsdManager` on Bonjour: printers, speakers and other devices in the local network found,
  resolved and followed, the app's own services announced. iOS asks the user first, and looks only
  for the kinds of services in Info.plist: common ones, and for a converted app those its code
  names. (Apps with an mDNS stack of their own need multicast sockets, which iOS keeps for apps
  with an entitlement.)
- ✅ Bluetooth Low Energy on CoreBluetooth: scanning (filters, batches, results to a `PendingIntent`),
  discovery, GATT connections with notifications, descriptors and MTU, `autoConnect`. iOS tells no
  device addresses, so each device gets one that stays the same; pairing is iOS's own.
- ✅ `WebView` as apps expect it: pages from the APK's assets, resources and files, requests that
  the app answers itself (`shouldInterceptRequest`, also for POST and for every resource), its
  headers and cookies, redirects, downloads, JavaScript dialogs, new windows, passwords,
  certificates, errors with Android's codes, history that can be saved, `wrap_content`, zoom, find
  in page. Each app has its own cookies and storage. (Missing: video that the app itself answers
  for.)
- ✅ Apps and web pages talk: `postWebMessage`, `createWebMessageChannel`, and through
  `androidx.webkit` `WebMessageListener`, scripts at the start of documents and messages of bytes.
- ✅ What an app draws over a web page is seen over it: buttons, menus, dialogs, a dimmed screen.
  The page lies below Android's picture, which has a hole there. Its touches reach Android too, so
  a list or "pull to refresh" around a page scrolls, and listeners of the app's work.
- ✅ Being a Bluetooth device oneself: `BluetoothGattServer` (reads, long and prepared writes,
  notifications) and advertising of services, the name or an iBeacon, which is all that iOS sends.
  Classic Bluetooth is not open to iOS apps.
- ✅ Speech: `TextToSpeech` with iOS's voices (each language and voice, speed and pitch, words as
  they are said, files), `SpeechRecognizer` and `RecognizerIntent`'s dialog on iOS's recognizer,
  behind iOS's permission.
- ✅ Apps find their own services and receivers through the package manager
  (`queryIntentServices`, `resolveService`, `queryBroadcastReceivers`), which libraries such as
  Firebase's and media sessions' look for.
- ✅ Contacts: `ContactsContract` on iOS's contacts, behind iOS's permission: lists, numbers, who
  calls, search, photos and business cards; contacts that apps make, change and delete; picking
  one, or a number, in iOS's own screen, which needs no permission.
- ✅ Calendars: `CalendarContract` on iOS's calendars, behind iOS's permission: events, series and
  their exceptions, reminders, guests, search; events and calendars that apps make, change and
  delete; a new event, an event or a day in iOS's own screens, which need no permission.
- ✅ App shortcuts, the manifest's and those that apps make, as quick actions of the icon on iOS's
  home screen.
- ✅ Printing (`PrintManager`, a `WebView`'s pages) in iOS's own screen, which also saves or shares
  the PDF; PDFs written (`PdfDocument`) and shown (`PdfRenderer`, on CoreGraphics).
- ✅ The media library for gallery and music apps: items being written, the trash, favorites, the
  questions before an app changes or deletes something (`MediaStore.createDeleteRequest` ...),
  scans, thumbnails and album covers. Playlists are `.m3u` files next to the music.
- ✅ Audio effects: equalizer, bass boost, virtualizer, loudness, dynamics, reverbs and the visualizer
  (`android.media.audiofx`), on whatever plays the app's sound.
- ✅ The audio service: focus (calls, other apps' sound, the app's own players by turns), headphones
  and speakers that come and go, communication devices, volumes, volume shapers, who plays and who
  records. ⏳ To be tried on the iPhone with real calls and headsets.
- ✅ Ringtones, notification and alarm sounds, and the system's list to choose one from.
- ✅ RenderScript's built-in kernels (blur, color matrices, convolutions, blending, tables, histograms,
  scaling, YUV) and groups of them. An app's own scripts are LLVM bitcode, which nothing on iOS
  compiles: they can't be loaded.
- ✅ The SDK, called getter by getter (30,000 calls, `tests/apps/sdk`): services answer as on a phone,
  and those for hardware that iOS keeps to itself (SIM, USB, NFC, content protection) as on one
  without it.
- ⏳ A microG-style replacement for common Google Play Services APIs.

## 🔄 M6: Performance, phase 2

- ✅ **AOT compilation.** Machine code instead of the interpreter, with no JIT.
  - ✅ The optimizing compiler knows andropkg's object references (32-bit offsets into an arena
    above 4 GB), and dex2oat runs on the Mac without a boot image.
  - ✅ `scripts/aot-compile.sh` compiles a dex, jar or APK; its output is wrapped and signed like
    native `.so` files, and ART loads it through dyld. On the Mac, compiled loops, arithmetic and
    calls run 3 to 18 times faster than in the interpreter.
  - ✅ The Java library (a jar of the boot class path is compiled on its own, with no boot image):
    30 MB of code; a hash map test runs 23 times faster.
  - ✅ The Android framework and andropkg's services (`scripts/aot-boot.sh`). Only what apps use is
    compiled, as on a phone: the methods of Android's own boot image profiles and 9,200 more that
    our test apps ran (`scripts/aot-profile.sh`): 23 MB in one file (opening 12 took iOS 15 ms);
    all 35 jars whole are 146 MB and no faster.
  - ✅ On the iPhone, by default (`ANDROPKG_NO_AOT=1` builds without): a test app shows its first
    frame in 0.24 s instead of 0.37 (release build), scrolling a list takes 1.0 ms of the main thread
    for a frame instead of 2.0; loops, arithmetic and maps run 5 to 37 times faster, strings twice.
  - ✅ In AndroPkg.ipa (the framework: 11 MB more to download) and in the IPAs of converted apps. If
    a tool that signs the IPA leaves the machine code out, the app starts all the same, interpreted.
  - ✅ Large apps (more than 10 MB of dex code) by the baseline profile in their APK, not whole
    (`scripts/aot-app.sh`). Without such a profile they stay interpreted.
  - ✅ Apps compiled where they are installed: AndroPkg has the compiler, and uses it the first
    time an app opens (8.5 MB of dex code: 1.5 s on an iPhone 16 Pro), with the certificate that
    signs native libraries there. An app is compiled again after an update of its own or of
    AndroPkg; if the compiler fails on one, it is interpreted.
  - ✅ Of large apps also the methods that ran: the runtime records what it had to interpret, and
    the app is compiled again when there is enough of it.
  - ✅ Third-party code tried with it: D8, Google's dexer, gives the same output as on a computer,
    10 times faster than interpreted. Seven apps from F-Droid (AntennaPod, NewPipe, Feeder, Loop
    Habit Tracker, Shattered Pixel Dungeon, Mindustry, Element) run compiled on the Mac and on the
    iPhone: first frame after 0.3 to 1.9 s.
- ✅ **A boot image** (`scripts/boot-image.sh`): the framework's classes, methods, strings and
  objects as they are after loading, 21 MB that the start maps instead of making them anew.
  - ✅ It holds data only, at a fixed address in the reference arena; the machine code stays in its
    signed library. Where in the library a method is gets written into the image at build time, and
    the start adds the library's address: 2 ms for 200,000 methods. One image fits iPhone and Mac.
  - ✅ Loop Habit Tracker's first frame on an iPhone 16 Pro: 0.17 s, without the image 0.21, and
    0.31 before this work (which also stopped the start from parsing the fonts' list, resolving paths
    again and again, and counting network traffic on the main thread). The first start after an
    installation: 0.3 to 0.5 s instead of 1.0.
  - ⏳ App images: the same for an app's own classes, 1,000 in a small app.
- ✅ **120 Hz** (ProMotion). One clock for `Choreographer`, `AChoreographer`, the render thread and
  `eglSwapBuffers` (`runtime/graphics/vsync.cc`), which on the iPhone is the screen's, through a
  `CADisplayLink` that stops when nobody waits for a frame.
  - ✅ On an iPhone 16 Pro a scrolled list, Shattered Pixel Dungeon and Mindustry show 120 frames a
    second, each 8.3 ms after the one before. The processor's load stays small: 0.05 W for the list
    (0.02 at 60 Hz), 0.06 for the game (0.03).
  - ✅ Games draw a frame when the last one is shown, not when the screen's queue has room: 15 ms from
    there to the screen, 31 at 60 Hz.
  - ✅ Apps see the modes 60 and 120 Hz, and choose with `preferredRefreshRate`,
    `preferredDisplayModeId` or `setFrameRate`; low power mode is 60, and they are told.
- ✅ **A hardware renderer.** Views record what they draw into display lists once; a frame plays
  them on the GPU and draws only what changed: elevation shadows, outlines, reveals, ripples and
  animated vectors, hardware layers, animated images, frame callbacks and metrics. Drawing a
  scrolled list costs the main thread less than half of what it did.
- ✅ **A render thread.** The UI thread only brings the lists up to date; a frame is drawn, composed
  and shown on another one, as on Android, while the views go on with the next. (On the Mac, where
  each frame is also copied back for the tests: 1.5 ms of the UI thread instead of 6.) Ripples,
  spinners, animated vectors and images go on by themselves while the app's thread is busy.
- ✅ **An encoder side.** `MediaCodec` encoders: H.264 and HEVC (VideoToolbox) from buffers,
  images or a Surface, AAC and Opus. Frames drawn with OpenGL get there without a copy in memory.

## 🔄 Delivery

- ✅ Convert APKs to IPAs from the command line (`scripts/convert-ipa.sh app.apk -o app.ipa
  [--install]`): one app per IPA, with its name and launcher icon (drawn by the framework,
  adaptive icons too), native libraries converted and signed, classes verified and compiled.
- ✅ A launcher in the host app: APKs open in AndroPkg (Files, the share sheet, a picker) and
  run without a computer; each app shows its own name and icon.
- ✅ **A way home to the launcher.** A small draggable button over an app opened from the
  launcher: the app is paused and stopped (it saves its state), AndroPkg goes to the home
  screen and ends; opened again, it shows the list. (One ART per process: iOS apps cannot
  relaunch themselves.)
- ✅ Convert and sign native libraries on the device: an app with native code (from a store or
  a file) is prepared the first time it opens, with the certificate AndroPkg was signed with
  (imported once as a .p12). The converter's own code signer (CodeDirectory + CMS, no
  codesign) signs them, as AndroPkg's identifier: amfid checks a developer-signed library
  outside the bundle against the app's provisioning profile.
- 🔄 **App stores inside AndroPkg.** A `PackageInstaller` bridge: an APK (or split APKs) a
  store installs lands in the launcher, and the store sees it as installed. The F-Droid client
  browses, searches and installs on the Mac; RuStore is next.
- ✅ Packaging for AltStore/SideStore (`scripts/package-ipa.sh`): an IPA that these tools sign, with
  nothing of its builder's in it, and the source they read to install and update it. For apps with
  native code the launcher asks the store for its certificate. (Not yet tried with the stores.)
