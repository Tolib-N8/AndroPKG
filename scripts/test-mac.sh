#!/bin/sh
# Runs the macOS regression set: plain-Java tests on ART, then APKs through andropkg's system
# services (lifecycle, first rendered frame). Exits non-zero on the first failure.
#   scripts/test-mac.sh            (expects build/runtime-macos built; builds Java parts)
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
"$root/scripts/build-java.sh" >/dev/null
J=${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}
sdk="$HOME/Library/Android/sdk/platforms/android-37.0/android.jar"
for t in tests/*/; do
  ls "$t"*.java >/dev/null 2>&1 || continue
  out="build/tests/$(basename "$t")"; mkdir -p "$out"
  "$J/bin/javac" --release 8 -nowarn -cp "$sdk" -d "$out" "$t"*.java 2>/dev/null
  JAVA_HOME=$J "$HOME/Library/Android/sdk/build-tools/36.0.0/d8" --min-api 34 --lib "$sdk" --output "$out" "$out"/*.class
done
# Compiled and with the boot image, as they are on the iPhone (ANDROPKG_NO_AOT=1: everything interpreted).
if [ -z "${ANDROPKG_NO_AOT:-}" ]; then
  scripts/boot-image.sh --if-changed >/dev/null
  scripts/aot-app.sh "$root/build/services/services.dex" "$root/build/services" >/dev/null
  for a in "$root"/build/apps/*.apk; do scripts/aot-app.sh "$a" "$root/build/apps" >/dev/null; done
fi
log=$(mktemp -d)
fail() { echo "FAIL: $1 (log: $log/$2.log)"; exit 1; }
run() {  # run <name> <expected-regex> <dalvikvm args...>
  name=$1; want=$2; shift 2
  ANDROPKG_BCP=full timeout 300 scripts/run-dalvikvm-mac.sh "$@" >"$log/$name.log" 2>&1 || true
  # POSIX sh: "VAR=x run ..." assignments outlive the function call; reset them per test.
  unset ANDROPKG_TEST_TAP ANDROPKG_TEST_TYPE ANDROPKG_TEST_SWIPE ANDROPKG_TEST_BACK ANDROPKG_TEST_BACKGROUND \
        ANDROPKG_TEST_SCRIPT ANDROPKG_FRAME_PNG ANDROPKG_DEBUG_IME ANDROPKG_LOG_MEMORY ANDROPKG_VDEX_DELAY_MS ANDROPKG_VDEX_CACHE \
        ANDROPKG_TEST_CAMERA ANDROPKG_TEST_MIC ANDROPKG_TEST_CAPTURE ANDROPKG_TEST_HOST ANDROPKG_TEST_DEVICE ANDROPKG_TEST_KEYBOARD ANDROPKG_TEST_NSD ANDROPKG_TEST_BLUETOOTH ANDROPKG_TEST_SPEECH \
        ANDROPKG_TEST_CONTACTS ANDROPKG_TEST_CALENDAR ANDROPKG_RAN \
        ANDROPKG_TEST_NOTIFICATIONS ANDROPKG_TEST_LAYERS ANDROPKG_LINK ANDROPKG_NO_GPU
  grep -qE "$want" "$log/$name.log" || fail "$name" "$name"
  echo "ok   $name"
}
run hello "^done" -cp build/tests/hello/classes.dex Hello
if [ -z "${ANDROPKG_NO_AOT:-}" ]; then
  # The boot image: with the machine code it was finished for, without any, and in ART's
  # portable interpreter. It must not hold paths of this Mac. The other tests run on it, one without.
  run image "Adding image space took" -verbose:class -cp build/tests/hello/classes.dex Hello
  grep -q "^done" "$log/image.log" || fail "the boot image" image
  ! grep -q "andropkg: .*boot\.\(art\|odex\)" "$log/image.log" || fail "the boot image does not fit" image
  ! grep -aq "$root" build/android-root/system/framework/arm64/boot.art || fail "the boot image has paths of this Mac" image
  (export ANDROPKG_NO_AOT=1; run image-interpreted "^gc ok" -Xhidden-api-policy:disabled -cp build/tests/gc/classes.dex GcTest 2)
  (export ANDROPKG_NO_NTERP=1; run image-switch "^done" -cp build/tests/hello/classes.dex Hello)
  (export ANDROPKG_NO_IMAGE=1; run no-image "WidgetsTest.*onCreate done" -Xhidden-api-policy:disabled -Dandropkg.test.autofinish=1 \
    -cp build/services/services.dex dev.andropkg.system.AndroPkgSystem "$root/build/apps/widgets.apk" "$root/build/android-root/data/app/widgets")
fi
# The same program interpreted and compiled ahead of time (tests/aot): the output must be the same.
(export ANDROPKG_NO_AOT=1; run aot-interpreted "^aot ok" -cp build/tests/aot/classes.dex AotTest)
if [ -z "${ANDROPKG_NO_AOT:-}" ]; then  # (scripts/aot-profile.sh runs all of this interpreted)
  mkdir -p build/tests/aot-compiled
  cp build/tests/aot/classes.dex build/tests/aot-compiled/classes.dex
  ANDROPKG_BCP=full scripts/aot-compile.sh -o build/tests/aot-compiled/oat/arm64 "$root/build/tests/aot-compiled/classes.dex"
  run aot-compiled "^aot ok" -verbose:oat -cp "$root/build/tests/aot-compiled/classes.dex" AotTest checks 10
  grep -q "classes.odex is kOatUpToDate" "$log/aot-compiled.log" || fail "aot: the compiled code was not used" aot-compiled
  for f in interpreted compiled; do grep "^check " "$log/aot-$f.log" | sort -u >"$log/aot-$f.txt"; done
  cmp -s "$log/aot-interpreted.txt" "$log/aot-compiled.txt" || fail "aot: the results differ" aot-compiled
  echo "ok   aot results"
  mkdir -p build/tests/gc-compiled
  cp build/tests/gc/classes.dex build/tests/gc-compiled/classes.dex
  ANDROPKG_BCP=full scripts/aot-compile.sh -o build/tests/gc-compiled/oat/arm64 "$root/build/tests/gc-compiled/classes.dex"
  run gc-compiled "^gc ok" -Xhidden-api-policy:disabled -cp "$root/build/tests/gc-compiled/classes.dex" GcTest 5
  # As on the iPhone: the compiler, then the app, in one process (runtime/aot/compiler.cc).
  run compile-and-run "WidgetsTest.*onCreate done" --compile "$root/build/apps/widgets.apk" widgets.apk "$log/one.odex" 10000000 \
    -Xhidden-api-policy:disabled -Dandropkg.test.autofinish=1 -cp build/services/services.dex \
    dev.andropkg.system.AndroPkgSystem "$root/build/apps/widgets.apk" "$root/build/android-root/data/app/widgets"
  [ -s "$log/one.odex" ] || fail "compile-and-run: no code" compile-and-run
  # Of a large app (here: any), what its baseline profile names is compiled; without one, nothing.
  cp build/apps/library.apk "$log/large.apk"
  ANDROPKG_AOT_LIMIT=1 scripts/aot-app.sh "$log/large.apk" "$log" >"$log/profile.log"
  grep -q "left to the interpreter: no baseline profile" "$log/profile.log" || fail "no baseline profile" profile
  hot=$(python3 tests/aot/baseline_profile.py "$log/large.apk")
  ANDROPKG_AOT_LIMIT=1 scripts/aot-app.sh "$log/large.apk" "$log" >"$log/profile.log"
  grep -q "compiled in part: ${hot% hot methods} methods of its baseline profile" "$log/profile.log" || fail "baseline profile ($hot)" profile
  [ -s "$log/oat/arm64/large.odex" ] || fail "baseline profile: no code" profile
  echo "ok   baseline profile"
  # And the methods that ran before, which the runtime records (runtime/art/method_profile.cc).
  dir="$log/used"; ran="$dir/oat/arm64/large.ran"; mkdir -p "$dir/oat/arm64"; cp build/apps/storage.apk "$dir/large.apk"
  large="-Xhidden-api-policy:disabled -Dandropkg.test.autofinish=1 -verbose:oat -cp build/services/services.dex
    dev.andropkg.system.AndroPkgSystem $dir/large.apk $root/build/android-root/data/app/storage"
  ANDROPKG_RAN=$ran run used-before "\[storage\] done" $large
  n=$(($(wc -c <"$ran") / 8))
  ANDROPKG_RAN=$ran ANDROPKG_AOT_LIMIT=1 scripts/aot-app.sh "$dir/large.apk" "$dir" >"$log/ran.log"
  [ "$n" -gt 10 ] && grep -q "no baseline profile, $n that ran" "$log/ran.log" || fail "compiled by use ($n methods)" ran
  ANDROPKG_RAN=$ran run used-after "\[storage\] done" $large
  grep -q "large.odex is kOatUpToDate" "$log/used-after.log" || fail "used-after: the code was not used" used-after
  later=$(($(wc -c <"$ran") / 8 - n))
  [ "$later" -lt 5 ] || fail "used-after: $later more methods were interpreted" used-after
  echo "ok   compiled by use ($n methods)"
fi
# Threads allocate while the app goes to the background and back, where the collector gives memory to iOS.
run gc "^gc ok" -Xhidden-api-policy:disabled -cp build/tests/gc/classes.dex GcTest 3
run looper "looper done" -cp build/tests/looper/classes.dex LooperTest
run resources "resources ok" -cp build/tests/resources/classes.dex ResourcesTest
apk() { echo -Xhidden-api-policy:disabled -Dandropkg.test.autofinish=1 -cp build/services/services.dex \
  dev.andropkg.system.AndroPkgSystem "$root/build/apps/$1.apk" "$root/build/android-root/data/app/$1"; }
run lifecycle "\[lifecycle\] onDestroy" $(apk lifecycle)
frame="$log/hello-frame.png"
# The banner sits at 24..120 dp (63..315 px at 420 dpi): a tap there is a click.
ANDROPKG_TEST_TAP=540,190 ANDROPKG_FRAME_PNG=$frame run hello-apk "HelloTest.*banner tapped 1" $(apk hello)
[ -s "$frame" ] || fail "hello-apk frame" hello-apk
echo "ok   hello-apk frame ($frame)"
# Stock widgets + action bar + system bar insets; a swipe scrolls (and flings) the list.
ANDROPKG_TEST_SWIPE=540,2000,540,600 run widgets "WidgetsTest.*onCreate done" $(apk widgets)
grep -q "Fatal signal" "$log/widgets.log" && fail "widgets crashed" widgets
echo "ok   widgets swipe"
# Own Application + ContentProvider, startActivityForResult, back stack order.
run multi "\[multi\] Main.onDestroy" $(apk multi)
grep -q "picked=second note" "$log/multi.log" || fail "multi result" multi
grep -q "provider rows: first note;second note;" "$log/multi.log" || fail "multi provider" multi
echo "ok   multi result+provider"
# Host keyboard: a tap focuses the EditText (keyboard shown), typed text reaches it.
ANDROPKG_DEBUG_IME=1 ANDROPKG_TEST_TAP=400,680 ANDROPKG_TEST_TYPE="typed" \
  run ime "ime: keyboard shown" $(apk widgets)
# SQLite (CursorWindow), SharedPreferences, files, HTTP over loopback (okhttp + sockets).
run storage "\[storage\] done" $(apk storage)
for want in "sqlite 1 rows: alpha;гамма;" "prefs name=andropkg" "http 200 body=hello" "roundtrip=true ec=true" \
    "paths true true /storage/emulated/0/Download /storage/emulated/0 /system/framework true"; do
  grep -q "$want" "$log/storage.log" || fail "storage: $want" storage
done
echo "ok   storage checks"
# What ActivityManager tells of the process, the task and memory; what the app gives back when it is hidden.
ANDROPKG_TEST_SCRIPT="wait 1000; bg; wait 2500; fg; wait 1000; lowmem; wait 6000; exit" \
  run memory "\[memory\] first destroyed" $(apk memory)
grep -q "FAILED\|false.*activities\|FATAL" "$log/memory.log" && fail "memory" memory
for want in "class 256 large 512 low ram false" "phone total>1GB true available true threshold>0 true low false" \
    "process dev.andropkg.test.memory mine true importance 100 packages \[dev.andropkg.test.memory\]" \
    "pss>10MB true java>1MB true native>1MB true summary>0 true" "own pss>10MB true" \
    "task top dev.andropkg.test.memory/.MainActivity base .MainActivity activities 1 id is mine true" \
    "services 1" "service true started true foreground true mine true" "app trim 20" "activity trim 20, importance 400" \
    "hidden, importance 400, gave back 50 MB true" "resumed 2, importance 100" "activity trim 15, importance 100" \
    "app low memory" "second called by .MainActivity of dev.andropkg.test.memory" \
    "second finished for 7 canceled true, to back true, root true" "second called by null of null" "app tasks 1" \
    "app task: 2 activities, base .MainActivity, top .SecondActivity, intent android.intent.action.MAIN, id is mine true, running true" \
    "second destroyed"; do
  grep -q "\[memory\] $want" "$log/memory.log" || fail "memory: $want" memory
done
ANDROPKG_TEST_SCRIPT="wait 1000; lowmem; wait 6000; exit" run exit "\[memory\] first destroyed" $(apk memory)
echo "ok   memory checks"
# BACK (the iOS edge swipe) finishes the root activity when asked to (pre-Android-12 rule).
ANDROPKG_TEST_BACK=1 run back "last activity gone" -Dandropkg.back.finishesRoot=1 $(apk widgets)
# Windows: a centered dialog takes the tap on its button; a tap outside cancels the next one.
ANDROPKG_TEST_SCRIPT="wait 800; tap 540,1200; wait 1200; tap 30,2300" \
  run windows "\[windows\] second dialog cancelled by outside touch" $(apk windows)
grep -q "\[windows\] dialog button clicked" "$log/windows.log" || fail "windows dialog tap" windows
echo "ok   windows dialog tap"
# The task: an activity without history, one moved to the front, results of finish(); the order of the windows
# of activities and their dialogs. (The app is debuggable.)
ANDROPKG_TEST_SCRIPT="until early dialog; wait 700; pixel 540,1200; pixel 540,300; back; until over; wait 2000; pixel 300,1201; pixel 800,1200; \
pixel 800,300; back; wait 1500; pixel 300,1202" run stack "\[stack\] Main destroy" $(apk stack)
was=$(sed -n 's/.*\[stack\] //p' "$log/stack.log" | tr '\n' ';')
for want in "Splash create;Splash resume;Main stop;Splash pause;First create;First resume;Splash stop;Splash destroy;" \
    "First stop;Second pause;First restart;First new intent 7;First resume;Second stop;First pause;Second restart;Second resume;First stop;First destroy;" \
    "Second pause;Main restart;Main resume;Second stop;Second destroy;main in front, 2;" \
    "Over create;Over resume;Over pause;Main resume;Over stop;Over destroy;"; do
  case "$was" in *"$want"*) ;; *) fail "stack: not $want" stack ;; esac
done
for want in "540,1200 = ff0000" "540,300 = ff00ff" "300,1201 = 00ffff" "800,1200 = ffff00" "800,300 = 808080" "300,1202 = ffff00"; do
  grep -q "test: pixel $want" "$log/stack.log" || fail "stack: pixel $want" stack
done
echo "ok   stack checks"
# App components: services, broadcasts, pending intents, toasts, WebView.
# (From the start: a run that was cut short leaves components switched on or off.)
rm -f "$root/build/android-root/data/app/components/andropkg_components"
run components "\[components\] bound service destroyed" $(apk components)
for want in "service started n=7 id=1" "service destroyed" "bound: pong" "dynamic receiver got dev.andropkg.test.PING" \
    "manifest receiver got dev.andropkg.test.PING" "manifest receiver got PI" "webview page finished" \
    "ordered, all: 44 from 7 3 manifest -5" "ordered, aborted: 41 from 3" \
    "setting content://settings/system/screen_off_timeout is 45000"; do
  grep -q "\[components\] $want" "$log/components.log" || fail "components: $want" components
done
grep -q "toast: hello from components" "$log/components.log" || fail "components: toast" components
# Components that are off, switched on and off by the app; again over the same data: that lasts.
for want in "started from .MainActivity, set are 00000" "found \[\]\[\]false\[MainActivity\].MainActivity" \
    "with those that are off \[OffReceiver\]\[OffService\]true\[MainActivity,OtherIcon\].MainActivity" "service null, type null" \
    "now found \[OffReceiver\]\[OffService\]true\[OtherIcon\].OtherIcon" "now service true, type text/off" \
    "not set: IllegalArgumentException" "not set: SecurityException" "the service got an intent" "the receiver got a broadcast" \
    "changed package:dev.andropkg.test.components 1 OtherIcon true"; do
  grep -q "\[components\] states: $want" "$log/components.log" || fail "components' states: $want" components
done
grep -q "got too early" "$log/components.log" && fail "components: one that is off was started" components
run components-again "\[components\] states: at last \[\]\[\]false\[MainActivity\].MainActivity" $(apk components)
grep -q "states: started from .OtherIcon, set are 11112" "$log/components-again.log" || fail "components' states are not kept" components-again
echo "ok   components checks"
# Platform services: connectivity, notification channels, asset fds, sensors, startActivities.
ANDROPKG_TEST_SCRIPT="wait 300; accel 1,2,9.8" run platform "\[platform\] done" $(apk platform)
for want in "network internet=true" "network callback available" "channel Channel one importance=2" \
    "asset fd length=25" "accelerometer Accelerometer" "accel 1,2,10" "second created n=1" "second new intent n=2" "hardware bitmap pixel=ff00ff00" "parcel bitmap 4x4 pixel=ff00ff00" "software renderNode ffff0000,ff0000ff" "renderNode layer effect ff00ff00" "nsd manager=true" "nsd discover=true" "debug heap>0=true pss>0=true" "notification posted=true" "cache zip entries>0=true" "imagedecoder file=8x6 bytes=8x6" "proc status tracer=0 threads>0=true" "webview package=com.google.android.webview" "webview storage ok" \
    "shared memory cafebeef 10000 closed truetrue" "memory file 5000 read 4 2340 stream 4001 3 purged false" "faces in grey 0 null"; do
  grep -q "\[platform\] $want" "$log/platform.log" || fail "platform: $want" platform
done
# (The package manager: this app as far as it is asked, Android's own package, permissions, certificates, an APK in a file.)
for want in "package asked for nothing: null null null null, times true" \
    "package 2 activities, services null, 1 signature, features android.hardware.camera 0, defines dev.andropkg.test.platform.OWN 2" \
    "package permissions [ACCESS_NETWORK_STATE=true, READ_PHONE_STATE=true, READ_MEDIA_IMAGES=true, WRITE_SECURE_SETTINGS=false, OWN=true, NOBODYS=false, READ_MEDIA_VISUAL_USER_SELECTED=true]" \
    "signatures 0 -3 -4 -3, certificate true true false" 'archive dev.andropkg.test.platform 2 "Platform" signed true, assets of ' \
    "android 14 34 uid 1000=1000 system true, 911 permissions, signed 1 c8a2e9, says OK, of 1000: [android]" \
    'permission camera 1 "take pictures and videos" in "Camera", own 2 of dev.andropkg.test.platform, none, 16 groups' \
    "permissions ACCESS_NETWORK_STATE+ READ_PHONE_STATE+ WRITE_SECURE_SETTINGS- VIBRATE- OWN+ NOBODYS- READ_MEDIA_VISUAL_USER_SELECTED+" "asked 77 [0, -1]"; do
  grep -qF -- "[platform] $want" "$log/platform.log" || fail "platform: $want" platform
done
# (DnsResolver: an answer, or an error where there is no network; never for the question that was cancelled.)
for want in "example.com \(answered, addresses code 0\|failed: \)" "no-such-name.invalid \(answered, nothing code 3\|failed: \)" \
    "raw \(answered true code 0\|failed: \)"; do
  grep -q "\[platform\] dns $want" "$log/platform.log" || fail "platform: dns $want" platform
done
grep -q "dns cancelled" "$log/platform.log" && fail "platform: a cancelled dns question was answered" platform
echo "ok   platform checks"
# Sound: MediaPlayer (raw resource, file + prepareAsync + seek, Ogg Opus), SoundPool (WAV + Ogg
# Vorbis), streaming/static AudioTrack, MediaMetadataRetriever, audio focus, MediaSession.
ANDROPKG_TEST_SCRIPT="wait 500; mediacmd pause" run media "\[media\] done" $(apk media)
for want in "focus=1 max=15 rate=48000" "raw duration=600" "raw completed" "file prepared" "file seek done at 300" \
    "retriever duration=600 mime=audio/x-wav audio=yes" \
    "file completed" "track played true timestamp=true clock=true" "static marker reached" \
    "codec audio/vorbis 22050x2 ok=true signal=true async audio/vorbis 22050x2 ok=true signal=true" \
    "codec audio/opus 48000x1 ok=true signal=true" "codec audio/mp4a-latm 22050x1 ok=true signal=true" \
    "codec audio/mpeg 22050x1 ok=true signal=true" "codec audio/raw 22050x1 ok=true signal=true" \
    "router selected=true router2 routes=1 system=true" "metrics session=true" "session active controller=Tone" "session onPause" "soundpool loaded 2 status=0" "soundpool playing true true" \
    "opus duration=600" "opus completed at 600" "vorbis retriever duration=600 mime=audio/ogg"; do
  grep -q "\[media\] $want" "$log/media.log" || fail "media: $want" media
done
echo "ok   media checks"
# Audio effects: a tone measured before and after each of them, by a Visualizer; who controls an effect;
# files that loop without a gap, faster ones; sound pools, films. (The app compares; WRONG is a difference.)
run effects "\[fx\] done" $(apk effects)
grep -q "\[fx\] WRONG" "$log/effects.log" && fail "effects" effects
for want in "tone_aac loops: without a gap" "tone_opus loops: without a gap" "lower priority: no control"; do
  grep -q "\[fx\] $want" "$log/effects.log" || fail "effects: $want" effects
done
echo "ok   effects checks"
# The audio service: focus, calls and other apps' sound, headphones, volume, who plays and who records; the phone's
# part is played by the app itself.
ANDROPKG_TEST_MIC=1 run audio "\[audio\] done" $(apk audio)
grep -q "\[audio\] WRONG" "$log/audio.log" && fail "audio" audio
for want in "both pause for c: \[a -2, b -2\]" "a call: \[a -2\]" "but later: 2" "after the call: \[c 1\]" \
    "headphones: \[HEADSET_PLUG 1 Blue ones 0, added 4, to 4\]" "pulled out: \[AUDIO_BECOMING_NOISY, " \
    "the phone's button: \[VOLUME_CHANGED_ACTION 3 5>12, volume_music_speaker\]" "a game: \[plays 14\]" \
    "starts: \[records 6 16000\]" "media keys: \[next, pause\]"; do
  grep -q "\[audio\] $want" "$log/audio.log" || fail "audio: $want" audio
done
echo "ok   audio checks"
# NDK: Android arm64 ELF libraries (C + C++ on libc++_shared) through the converter + NDK layer.
scripts/prepare-native-libs.sh build/apps/ndk.apk build/android-root/data/app/ndk/lib macos >/dev/null
run ndk "\[ndk\] done" $(apk ndk)
for want in "hello: n=42 d=2.50 hex=0x2a str=ok big=1099511627776" "callback: 36" "threads: 10000" \
    "files: stat=0 size=27 reg=1 entries>0=1 enoent=1 fallocate=0 grown=65536 mmap=1" \
    "direct: cap=16 sum=136 written=11223344 setjmp=42 count=2" \
    "stackargs: 1 2 3 4 5 6 7 8 9 10 -11 12 65 1.5 2.5" \
    "aaudio: open=0,0 start=0 callbacks>0=1 frames>0=1 state=STOPPED rate=48000 write=4800" \
    "opensl: results=00000 callbacks>0=1 played>0=1 volume=-300 recorder=2" \
    "aaudio heard: -5[345] dB" "opensl heard: -\(59\|60\|61\) dB" \
    "mic: aaudio open=0,0 start=0 callback=1000 read=1000 counted=1 opensl=0 heard=1000" \
    "net: opt=0 bind=0 connect=0 accept>0=1 peer=2 idle=0 events=3 recv=ping/4 eventfd=5 so_error=0 gai=0 127.0.0.1:443 fam=2" \
    "platform: asset=asset read by native code(25) density>0=1 looper=1 bitmap=4x3 fmt=1 pixel=ffff0000" "cpp: static-init caught=\[too big: 5\] threads=15 seen=5 sum=15" \
    "page4k: counter=8 table=6 bss=523776 names=alpha,beta fns=10,15 catch=Custom(42),logic_error(range)" \
    "exec1: argc=2 arg1=hello stdin=from java counter=1 stderr=to stderr exit=3" \
    "exec2: argc=2 arg1=hello stdin=from java counter=1 stderr=to stderr exit=3"; do
  grep -q "\[ndk\] $want" "$log/ndk.log" || fail "ndk: $want" ndk
done
grep -q "unimplemented NDK function" "$log/ndk.log" && fail "ndk: unimplemented function called" ndk
echo "ok   ndk checks"
# What native code asks the platform itself, and the sensors (a script moves them).
scripts/prepare-native-libs.sh build/apps/native.apk build/android-root/data/app/native/lib macos >/dev/null
ANDROPKG_TEST_SENSORS=1 ANDROPKG_TEST_SCRIPT="wait 1500; sensor 1 1,2,3; sensor 2 10,20,-30 1; sensor 8 5; sensor 11 0.1,0.2,0.3,0.9,-1; sensor 19 1234; sensor 18 1; sensor 1 4,5,6; wait 2000; sensor 1 7,8,9" \
  run native "\[native\] done" $(apk native)
for want in "java sensors 1 4 2 9 10 11 15 20 3 16 14 6 8w/1 19/1 18/3" "native sensors 15: .* mode=0 | proximity wakes=1 light=0" \
    "native heard polled=1 | 1 n=2 4.00,5.00,6.00,3.00 version=1 | 11 n=1 0.10,0.20,0.30,0.90 version=1 | 19 n=1 steps=1234 version=1" \
    "java heard 1 n=2 4.00,5.00,6.00 accuracy=3" "java heard 2 n=1 10.00,20.00,-30.00 accuracy=1" "java heard 19 n=1 1234.00" \
    "late listener 5.00" "by callback polled=0 | 1 n=1 7.00,8.00,9.00" \
    "frames frames=31 wrong=0 period ok=1 delayed=7 after 200ms=1 vsync=1 rate told=1 hz=60" \
    "fences extension=1 without context=1 waited here=10 elsewhere=10 red=1 gl=0 egl=0x3000" \
    "pictures compress=0 png=1 buffer=0 8x4 image/png fmt=1 srgb=1 animated=0 crop=0 stride=8 .* decode=0 pixel=ffff0000 | gif=0 animated=1 repeat=1 \[0 ff0000ff 50ms\] \[0 ffff0000 100ms\] end=ANDROID_IMAGE_DECODER_FINISHED junk=ANDROID_IMAGE_DECODER_UNSUPPORTED_FORMAT" \
    "fonts some=1 all readable=1 bold: Roboto-Regular.ttf weight=700" \
    "phone thermal=1 told=1 listeners=0,22,0 headroom=nan | permissions 0,0 internet=0 contacts=-1 | hints rate=-1 session=0 | obb state=21 mounted=0 info=0" \
    "networks handle=1 set=0 same=1 gai=0 family=2 socket=0 tag=0,0" \
    "timers posix=0,0 ticks ok=1 value=7 left ok=1 stopped=1 | timerfd none=-1,1 woken=1 after ok=1 read=8,1 several=1 | itimer=0 alarms=1 left=1 Alarm clock" \
    "threads count=4000 results=10 once=1 dtors=4 recursive=1 timed out=1" \
    "texts a b o=out.txt o=value flag long300=3 ? rest,file1,file2,-n verbose=1 | getopt a -1 at 2 | glob \[0 g/a1.txt g/a2.txt\] \[0 g/a2.txt g/b.txt\] \[0 g/sub/c.txt\] \[0 g/sub/\] \[-3\] | nftw 0 c.txt:0@1 sub:3@0 | statx 0 dir=1 time=1 | regex 0 6-8 fnmatch=0 | iconv 0 160431 c16 4,-3 d83dde00 back 0,4 1" \
    "sockets bind=0 again=-1,1 listen=0 name=@andropkg.name connect=0 from=none to=@andropkg.name cred=0,1 fd=1,1! inside gone=-1,1 free=0 | box=0 any=0 of 8 hi same=1 | long bind=0 file=1 connect=0 name=1 closed=-1,1 unlinked=-1,1$" \
    "system ifaddrs=0 loopback=1 v6=1 any=1 host_r=0 127.0.0.1 small=1 mmsg=2,2 one four 4 | ram ok=1 free ok=1 up=1 rss ok=1 cpu ok=1 cpus=1 api=34 target=34 props>5=1 fdsan=sqlite,1234 | vm=4 4242 bad=-1,1 mremap=kept memfd=4 abcd | wait=-1,1 spawn=1 trace=0 tty=-1,1 setuid=0,-1 | logged=2 min=1 info=0 error=1 | tree=3 fenv=1,1 ns=a.bc,1 b64=YWJj long=-1.00 ntohs=3412 wide=Ж-9"; do
  grep -q "\[native\] $want" "$log/native.log" || fail "native: $want" native
done
grep -q "test: sensor 1 on 20000" "$log/native.log" && grep -q "test: sensor 1 off" "$log/native.log" || fail "native: sensors run as fast as asked, and stop" native
grep -q "unimplemented NDK function" "$log/native.log" && fail "native: unimplemented function called" native
echo "ok   native platform checks"
# Linux signals and raw system calls: collectors that stop threads (Unity, Mono), Go's runtime, crash reporters;
# thread-local variables of libraries built for Android 10 and later.
scripts/prepare-native-libs.sh build/apps/signals.apk build/android-root/data/app/signals/lib macos >/dev/null
ANDROPKG_TEST_SCRIPT="wait 6000; exit" run signals "reporter: signal 11 code 1 at 0x123450" -Dandropkg.test.crash=1 $(apk signals)
for want in "actions set=62 same=62 refused=28 out of range=1,1 crash handler=1 flags=1 signal=1,1,1" \
    "delivery right=59 wrong=0 queued=1,1,77 1,1,78 blocked=0,1,1,1 blocked=0,1,1,1 ignored=0 once=1 nobody=0,1" \
    "world rounds=200 stood still=200 own stack=1200 let go=1200" \
    "waiting timeout=-1,1,1 queue=0 wait=1 code=1 value=4321 inherited=11 sigwait=0,1 0,1 suspend=-1,1,1" \
    "faults null=11,1,1 none=11,2,1 read only=11,2,1 not code=11,2,1 ill=4,1 trap=5,1 abort=6,1 again=1000" \
    "context fault: x9=7 d1=1.0 result=49 2.5 | spin: 0x77 | mask left: 1 1" \
    "stacks own=0,1 on it=1,1 own big=1,1 on it=1,1 own big=1,1 small=0,1,1 off=0,2" \
    "locals threads=20 here=5,1.25 at the end=777" "timers create=0 set=0 to thread=1 value=99" \
    "small stack pipe=0 write=5 read=5,hello clock=0 maps=1,1 bad=-9,-2 errno=5 stack used=1 below=0 kept=0" \
    "calls getdents 30/465/31 in one again=0 30/465/31 in several small=-22 | fstatat=0,1 access=0,-2 chmod=0,400 cwd=1 cwd small=-34 | affinity=8,1 mincore=0,-22 priority=1 prlimit=0,1 uname=0,Linux,aarch64 ids=1,1 | futex=-110,-11 sleep=0,0 epoll=0,0,1,1 pselect=1,1 again=-11 | sigaction=0,1,0,1 | libc=-1,1 pid=1 random=16 unknown=-1,1" \
    "memory dontneed=0,1,1,1 written=1 rights=0,1,1,1 unaligned=-1,1 hole=-1,1 malloc=0,1 shared=0,1"; do
  grep -qF "[signals] $want" "$log/signals.log" || fail "signals: $want" signals
done
[ "$(grep -c "\[signals\] java null overflow" "$log/signals.log")" = 2 ] || fail "signals: Java's own faults" signals
grep -q "Fatal signal 11 (SIGSEGV).*0x123450" "$log/signals.log" || fail "signals: the crash report after the app's" signals
echo "ok   signals checks"
# NativeActivity (android_native_app_glue): ANativeWindow software frames (RGB_565, scaled), AInputQueue.
scripts/prepare-native-libs.sh build/apps/nativeact.apk build/android-root/data/app/nativeact/lib macos >/dev/null
ANDROPKG_TEST_TAP=200,300 run nativeact "\[nat\] exit" $(apk nativeact)
for want in "android_main sdk=34 internal=yes" "window 1080x2400 -> buffer 160x120" "first frame 160x120 fmt=4" \
    "touch 200,300 pointers=1" "destroy"; do
  grep -q "\[nat\] $want" "$log/nativeact.log" || fail "nativeact: $want" nativeact
done
grep -q "unimplemented NDK function" "$log/nativeact.log" && fail "nativeact: unimplemented function called" nativeact
echo "ok   nativeact checks"
# EGL + GLES 2.0 (macOS: OpenGL 2.1 stand-in): shaders, client arrays, framebuffer 0 readback, 60 Hz pacing.
scripts/prepare-native-libs.sh build/apps/gles.apk build/android-root/data/app/gles/lib macos >/dev/null
ANDROPKG_TEST_SCRIPT="wait 3000; tap 540,1200" run gles "\[gl\] exit" $(apk gles)
for want in "egl 1.4 configs=1 surface 1080x2400" "program linked=1" "center=ff8000 corner=0000ff error=0x0" \
    "fps=(5[5-9]|6[0-5])"; do
  grep -qE "\[gl\] $want" "$log/gles.log" || fail "gles: $want" gles
done
grep -q "unimplemented NDK function" "$log/gles.log" && fail "gles: unimplemented function called" gles
echo "ok   gles checks"
# SurfaceView: a child layer composed below the window (seen through the hole it punches),
# a view over it; GLSurfaceView: EGL10 + GLES20 from Java through the same layers.
ANDROPKG_TEST_SCRIPT="wait 2500; pixel 540,200; pixel 50,520; pixel 540,1500; pixel 1000,2300" \
  run surfaceview "test: script done" $(apk surfaceview)
for want in "540,200 = ffffff" "50,520 = 00ff00" "540,1500 = ff0000" "1000,2300 = ffff00"; do
  grep -q "test: pixel $want" "$log/surfaceview.log" || fail "surfaceview: pixel $want" surfaceview
done
echo "ok   surfaceview checks"
# What views draw is recorded once (RenderNode) and played by the runtime: who draws again, shadows,
# outlines, ripples, vector drawables, layers, effects, holes, textures, animated images, frame
# callbacks; the same without a GPU. Then old picture APIs of the same library.
renderer_checks() {  # renderer_checks <log name> <what moved while the app was busy>
  for want in "views: hardware=true canvas=RecordingCanvas ffff0000,ff00ff00 -> ff0000ff,ff00ff00 drawn=1,0 moved: ffffffff,ff(80ff80|7fff7f) drawn=0" \
      "scrolling: ffff0000 -> ff0000ff drawn again=0" "shadow: under it darker=true far=255 without=255" "clip: ffff0000,ffffffff" \
      "reveal: ff0000ff,ffffffff ended=true in time=true then ff0000ff" "ripple: ff00ff00 pressed darker=true after=ff00ff00" \
      "vector: ff00ff00,ffffffff -> ffffffff,ff00ff00 ended=true events=11 running=false" \
      "layers: ffff0000,ffffffff moved ffffffff,ffff(8080|7f7f) drawn=0 changed ff(8080|7f7f)ff software ff0000ff hardware=false" \
      "effect: edge=true outside=true without=ffff0000,ffffffff" "node: ffff0000 -> ff0000ff,ffffffff drawn=0" \
      "surface canvas hardware=true" "surface moved to 500" "surface view: 0,ffffffff" \
      "texture view: ffff0000 ff0000ff scaled ff0000ff,ffffffff updates=2" \
      "animated image: ffff0000>ff00ff00>ff0000ff ends=1 running=false" "storm: rounds>50=true then ffffffff" \
      "movie: 8x8 900 ms ffff0000 ff00ff00 ff0000ff ffff0000 stream=900 bad=null" \
      "region: PNG 400x200 part 100x50 red=true blue=true; JPEG 400x200 part 100x50 red=true blue=true" \
      "callbacks: commits=1 metrics>1=true total>0=true after=0" "sync group: added=true done=true" \
      "window: accelerated=true canvas=true" "speed: "; do
    grep -qE "\[renderer\] $want" "$log/$1.log" || fail "$1: $want" "$1"
  done
  # The app's thread is busy: the render thread goes on by itself (a vector, an animated image), or
  # nothing moves until it is not, without a GPU.
  grep -q "\[renderer\] busy: ff00ff00,ffff0000 meanwhile $2 busy=true ended=true" "$log/$1.log" || fail "$1: busy" "$1"
  echo "ok   $1 checks"
}
ANDROPKG_TEST_SCRIPT="wait 60000; exit" run renderer "\[renderer\] done" $(apk renderer)
renderer_checks renderer ffffffff,ff0000ff
ANDROPKG_NO_GPU=1 ANDROPKG_TEST_SCRIPT="wait 60000; exit" run renderer-cpu "\[renderer\] done" $(apk renderer)
renderer_checks renderer-cpu ff00ff00,ffff0000
# Video: MediaCodec (VideoToolbox) H.264 with B-frames and HEVC onto two SurfaceViews, H.264
# through a TextureView's SurfaceTexture, an MP4 (H.264 + AAC) demuxed by MediaExtractor, and
# an MP4 played by MediaPlayer in a VideoView (which keeps 4:3, at the left).
ANDROPKG_TEST_SCRIPT="wait 3500; pixel 540,300; pixel 540,690; pixel 540,1080; pixel 540,1850; pixel 200,2150; exit" \
  run video "test: script done" $(apk video)
for want in "video/avc units=30 rendered=30 format=320x240" "video/hevc units=30 rendered=30 format=320x240" \
            "video/avc (texture) units=30 rendered=30 format=320x240" "backpressure bounded=true" \
            "extractor tracks=video/avc audio/mp4a-latm size=320x240 csd=true samples=30 sync=2 rendered=30" \
            "videoview prepared 320x240 duration=2000" "videoview completed" \
            "codec c2.android.avc.decoder video/avc 1080p=true profiles=3 adaptive=true" \
            "codec c2.android.hevc.decoder video/hevc 1080p=true profiles=2 adaptive=true"; do
  grep -qF "[video] $want" "$log/video.log" || fail "video: $want" video
done
grep -qE "test: pixel 540,300 = 0[0-9a-f]f[0-9a-f]0[0-9a-f]" "$log/video.log" || fail "video: AVC frame not green" video
grep -qE "test: pixel 540,690 = f[0-9a-f]0[0-9a-f]0[0-9a-f]" "$log/video.log" || fail "video: HEVC frame not red" video
grep -qE "test: pixel 540,1080 = 0[0-9a-f]0[0-9a-f]f[0-9a-f]" "$log/video.log" || fail "video: TextureView frame not blue" video
grep -qE "test: pixel 540,1850 = f[0-9a-f]f[0-9a-f]0[0-9a-f]" "$log/video.log" || fail "video: MP4 frame not yellow" video
grep -qE "test: pixel 200,2150 = f[0-9a-f]0[0-9a-f]f[0-9a-f]" "$log/video.log" || fail "video: VideoView frame not magenta" video
echo "ok   video checks"
# Camera2 on the test camera (red, green, blue, white quarters clockwise from the sensor's top
# left): the permission, the camera app's intents, a preview on a TextureView (left) and a scaled
# SurfaceView (right), YUV frames, focus, a JPEG saved to the gallery; a tap switches to the front
# camera, whose preview is mirrored.
ANDROPKG_TEST_CAMERA=ask ANDROPKG_TEST_CAPTURE="$frame" \
ANDROPKG_TEST_SCRIPT="wait 4000; pixel 135,480; pixel 405,480; pixel 405,840; pixel 135,840; pixel 675,480; pixel 945,480; pixel 945,840; pixel 675,840; tap 540,1300; wait 2500; pixel 136,480; pixel 406,480; pixel 406,840; pixel 136,840; exit" \
  run camera "test: script done" $(apk camera)
for want in "features back=true any=true front=true nfc=false" "camera app=true" "allowed before=false" \
            "permissions code=7 [android.permission.CAMERA, android.permission.RECORD_AUDIO]=[0, 0] allowed after=true" \
            "capture result=-1 thumbnail=" "capture result=-1 output=1080x" "ids=[0, 1]" \
            "camera 0 facing=1 orientation=90 level=0 array=Rect(0, 0 - 4032, 3024) flash=true preview=15 yuv=15 jpeg=20" \
            "camera 1 facing=0 orientation=270" "torch 0 on=true" "0 yuv 640x480 planes=3 R G B RGB" \
            "0 preview 10 frames monotonic=true ae=2" "focus states=[2, 3, 4]" "photo completed orientation=90" \
            "photo sequence completed" "photo 1920x1440 decoded 1920x1440 exif=6 R G B RGB" \
            "saved updated=1 found=true DCIM/AndropkgTest/andropkg-camera-test.jpg complete=true 1920x1440 pending=0 orientation=90 deleted=1" \
            "closed 0" "opened 1" "1 preview 10 frames monotonic=true ae=2"; do
  grep -qF "[camera] $want" "$log/camera.log" || fail "camera: $want" camera
done
for want in 135,480=ffffff 405,480=ff0000 405,840=00ff00 135,840=0000ff \
            675,480=ffffff 945,480=ff0000 945,840=00ff00 675,840=0000ff \
            136,480=0000ff 406,480=00ff00 406,840=ff0000 136,840=ffffff; do
  grep -qF "test: pixel ${want%=*} = ${want#*=}" "$log/camera.log" || fail "camera: pixel $want" camera
done
echo "ok   camera checks"
# android.hardware.Camera on the test camera: the back camera's preview in an OpenGL texture (left;
# right: a bitmap's), preview callbacks, focus, a photo; then the front camera's on a SurfaceView.
ANDROPKG_TEST_CAMERA=ask ANDROPKG_TEST_SCRIPT="wait 5000; pixel 135,480; pixel 405,480; pixel 405,840; pixel 135,840; pixel 810,600; tap 540,2000; wait 2500; pixel 135,1280; pixel 405,1280; pixel 405,1640; pixel 135,1640; exit" \
  run oldcamera "test: script done" $(apk oldcamera)
for want in "cameras=2" "0 facing=0 orientation=90" "1 facing=1 orientation=270" "without permission: Fail to connect" \
            "bad size: setParameters failed" "set 640x480 area=Rect(-100, -100 - 100, 100) format=17" \
            "external extension=true" "bindings apart=true" "nv21 460800 RGBW" "texture WRGB error=0" "texture fps=" \
            "focused=true" "shutter" "photo 1920x1440 orientation=6 RGBW" "back camera done" "after release: Camera is being used" \
            "yv12 460800 RGBW"; do
  grep -qF "[oldcam] $want" "$log/oldcamera.log" || fail "oldcamera: $want" oldcamera
done
grep -qF "[oldcam] WRONG" "$log/oldcamera.log" && fail "oldcamera: $(grep -F "[oldcam] WRONG" "$log/oldcamera.log" | head -1)" oldcamera
for want in 135,480=ffffff 405,480=ff0000 405,840=00ff00 135,840=0000ff 810,600=ffff00 \
            135,1280=0000ff 405,1280=00ff00 405,1640=ff0000 135,1640=ffffff; do
  grep -qF "test: pixel ${want%=*} = ${want#*=}" "$log/oldcamera.log" || fail "oldcamera: pixel $want" oldcamera
done
echo "ok   oldcamera checks"
# Recording, on the test microphone (a 1 kHz tone) and the test camera: AudioRecord, the encoders from
# buffers, a Canvas and OpenGL, MediaMuxer, MediaRecorder. Every file is read back.
ANDROPKG_TEST_CAMERA=ask ANDROPKG_TEST_MIC=ask run recorder "\[rec\] done" $(apk recorder)
aac="audio/mp4a-latm"; tone="tone=1000 peak=0.5"
for want in "features mic=true touch=true tv=false listed=true" "without permission: state=0" \
            "without permission: setAudioSource failed." "permissions [0, 0]" \
            "audiorecord 44100x1 state=1 realtime=true $tone timestamp=true" \
            "audiorecord 48000x2 state=1 realtime=true $tone timestamp=true" \
            "audiorecord events marker=1 periods=true without waiting=true" \
            "encoders c2.android.avc.encoder c2.android.hevc.encoder c2.android.aac.encoder c2.android.opus.encoder null encoder=true surface=true flexible=true 1080p=true" \
            "avc buffers end=true packets=30 keys=true config=1 video/avc 320x240 rotation=90 location=null key first=true frames=ok seconds=ok top=R bottom=B" \
            "hevc canvas end=true problem=none video/hevc 640x480 rotation=0 location=null key first=true frames=ok start=G later=B" \
            "gl transcode end=true faster than real time=true $aac 44100x2 $tone seconds=ok top=R bottom=W" \
            "opus end=true audio/opus 48000x1 $tone" "remux tracks=2 $aac 44100x2 $tone seconds=ok top=R" \
            "voice voice.m4a amplitude=true $aac 44100x1 $tone seconds=ok" \
            "voice voice.3gp amplitude=true $aac 8000x1 $tone seconds=ok" \
            "voice voice.aac amplitude=true $aac 44100x1 $tone seconds=ok" \
            "voice voice.ogg amplitude=true audio/opus 48000x1 $tone seconds=ok" \
            "nothing recorded: stop failed: -1007" "limit told=true seconds=ok" \
            "screen video/avc 640x360 rotation=0 location=+41.3111-069.2796/ key first=true frames=ok $aac 44100x1 $tone start=G end=R seconds=ok" \
            "camera video/avc 720x480 rotation=90 location=null key first=true frames=ok $aac 48000x1 $tone quarters=W,R,G,B seconds=ok"; do
  grep -qF "[rec] $want" "$log/recorder.log" || fail "recorder: $want" recorder
done
grep -qF "[rec] WRONG" "$log/recorder.log" && fail "recorder: $(grep -F "[rec] WRONG" "$log/recorder.log" | head -1)" recorder
echo "ok   recorder checks"
# The phone itself, played by ANDROPKG_TEST_DEVICE: clipboard, vibration, power, battery, alarms
# (also one set by the last run), Face ID, location, the geocoder. Then a user who cancels, and a
# phone without any of it.
device() { ANDROPKG_TEST_DEVICE=$2 run "$1" "\[device\] destroyed" $(apk device); }
device device0 "battery=80"
device device "battery=42,charging;biometry=ok;location=41.3111,69.2797;location-ask=1;clip=from another app"
for want in "[device] location not allowed yet" "permissions [0, 0]" "alarm from the last run: hello again" \
    'clip from outside: has=true text=true text/plain "from another app"' "clip own: a label, own text" \
    "clip html: <b>bold</b> true" "device: copied pass sensitive" "clip uri: https://example.com/a" \
    "type of a picture image/png at once=true" "clip picture: image/png true" "device: copied - image" \
    "clip cleared: has=false told=6" "vibrator has=true amplitude=true effects=[1, 1] primitives=true" \
    "device: vibrate tap@0*0.70" "device: vibrate buzz@0+300*0.50" "vibrate buzz@0+100*0.70 buzz@150+200*0.70" \
    "vibrate buzz@500+500*0.70 loop 0-1000" "device: vibration cancelled" "haptic feedback true" \
    "power interactive=true save=false unrestricted=true proximity=true" "device: screen stays on" \
    "device: brightness 0.25" "device: brightness -1.00" "battery 42/100 status=2 plugged=2 capacity=42 charging=true" \
    "alarm listener true in time=true exact=true" "alarm intent second" "alarm repeating count=3" "alarm clock true" \
    "alarm clock cancelled true more=0" "biometrics strong=0 weak=0 passcode=0 secure=truetrue locked=false" \
    "prompt succeeded by 2" "prompt with passcode succeeded by 2" "location last network 41.31,69.28 accurate=true recent=true" \
    "location updates gps 41.31,69.28 accurate=true recent=true more=true" "location removed true" \
    "location current fused 41.31,69.28" "location intent gps 41.31,69.28" "geocoder true UZ, City: Street 1, City"; do
  grep -qF -- "$want" "$log/device.log" || fail "device: $want" device
done
device device2 "battery=9;biometry=cancel;location=41.3111,69.2797;location-coarse=1"
for want in "permissions [0, -1]" "prompt password" "prompt with passcode error 10" "location on precise=0"; do
  grep -qF -- "$want" "$log/device2.log" || fail "device: $want" device2
done
device device3 "biometry=none;location=denied"
for want in "permissions [-1, -1]" "biometrics strong=12 weak=12 passcode=14 secure=falsefalse" "prompt error 12" \
    "location refused"; do
  grep -qF -- "$want" "$log/device3.log" || fail "device: $want" device3
done
for l in device0 device device2 device3; do
  grep -qF "[device] WRONG" "$log/$l.log" && fail "device: $(grep -F "[device] WRONG" "$log/$l.log" | head -1)" $l
done
echo "ok   device checks"
# Notifications as the host gets them (ANDROPKG_TEST_NOTIFICATIONS: allowed once asked), what the
# user does with them, links from other iOS apps, an alarm clock's time while the app is in the
# back. Then the app started by a link, and answers to what its last run had shown.
n=dev.andropkg.test.notify; rm -rf build/android-root/data/app/notify
ANDROPKG_TEST_NOTIFICATIONS=ask ANDROPKG_TEST_SCRIPT="wait 2300; notify last 0 See you at 5; wait 500; notify last 2; wait 700; notify $n::2 open; wait 700; link ANDROPKG-notify://page/7?x=1; wait 600; link andropkg-inner://a; wait 300; link nobody:1; wait 300; bg; wait 300; fg; wait 300; link andropkg-notify://page/8; wait 500; exit" \
  run notify "test: script done" $(apk notify)
for want in "created allowed=false enabled=false" "asked 7 [0] enabled=true" \
    '{"actions":[],"badge":1,"body":"of the day","key":"dev.andropkg.test.notify::2","passive":true,"picture":"320x200","sound":false,"subtitle":"News","thread":"news","title":"Picture"}' \
    '"body":"a much longer text"' '"badge":2,"body":"one\ntwo\nthree"' '"passive":false,"sound":true,"subtitle":"","thread":"unseen","title":"Mail"' \
    '"actions":[{"answer":"Your answer","deletes":false,"locked":false,"opens":false,"title":"Reply"},' '"opens":true,"title":"Open"}]' \
    '"badge":3,"body":"Hello?"' '"picture":"48x48","sound":true,"subtitle":"","thread":"ann","title":"Ann"' \
    "active now: null/2 null/3 null/4 null/5 null/6 chat/1" "active later: null/2 null/3 null/5 null/6 chat/1" \
    "answer reply text=See you at 5" '"body":"me: See you at 5"' '"sound":false,"subtitle":"","thread":"ann"' \
    "page created from button root=false" "notification $n::2 gone, badge 2" "page told from news" \
    "page told andropkg-notify://page/7?x=1 android.intent.action.VIEW {android.intent.category.BROWSABLE}" \
    "link nobody: nothing opens it" "scheduled notification alarm: " "page told andropkg-notify://page/8"; do
  grep -qF -- "$want" "$log/notify.log" || fail "notify: $want" notify
done
ANDROPKG_LINK="https://notify.example/start" ANDROPKG_TEST_SCRIPT="wait 500; notify $n:chat:1 0 Late; wait 600; notify $n:chat:1 dismiss; wait 500; exit" \
  run notify-again "test: script done" $(apk notify)
for want in "page created https://notify.example/start android.intent.action.VIEW {android.intent.category.BROWSABLE} root=true" \
    "answer reply text=Late" "answer swiped text=none"; do
  grep -qF -- "$want" "$log/notify-again.log" || fail "notify: $want" notify-again
done
grep -qF "[notify] created" "$log/notify-again.log" && fail "notify: a link opened the launcher activity, too" notify-again
ANDROPKG_TEST_NOTIFICATIONS=denied ANDROPKG_TEST_SCRIPT="wait 500; exit" run notify-denied "asked 7 \[-1\] enabled=false" $(apk notify)
grep -q "\[notify\] active now:$" "$log/notify-denied.log" || fail "notify: shown though denied" notify-denied
for l in notify notify-again notify-denied; do
  grep -qF "[notify] WRONG" "$log/$l.log" && fail "notify: $(grep -F "[notify] WRONG" "$log/$l.log" | head -1)" $l
done
echo "ok   notify checks"
# The display turned: by the device, by what activities ask for; created again or told, with state,
# results, a SurfaceView, the whole screen and a dialog; then with an iPhone's cutout.
ANDROPKG_TEST_SCRIPT="wait 800; turn 90; wait 1200; pixel 50,1030; pixel 2350,1030; tap 2300,1000; wait 1200; pixel 1200,600; turn 270; wait 700; turn 0; wait 1000; pixel 540,1200; tap 100,1200; wait 1200; pixel 50,50; pixel 1200,600; tap 100,500; wait 1200; tap 1800,620; wait 800; tap 100,500; wait 1500; tap 500,1200; wait 1200; tap 1200,500; wait 1200; turn 90; wait 1200; tap 1200,500; wait 1200; turn 0; wait 600; turn 90; wait 600; tap 500,1200; wait 1200; tap 1200,500" \
  run rotation "\[rotation\] main destroyed for good" $(apk rotation)
for want in "main created 0 portrait upright rotation=0 real=1080x2400 size=1080x2400 window=1080x2400 metrics=1080 dp=411x890 sw=411 app=portrait" \
    "main created 1 landscape sideways rotation=1 real=2400x1080 size=2400x1080 window=2400x1080 metrics=2400 dp=914x387 sw=411 app=landscape" \
    "main drawn 2400x1017 at 0,63" "display changed: rotation 1" "display changed: rotation 3" "display changed: rotation 0" \
    "pixel 50,1030 = 0000ff" "pixel 2350,1030 = ffff00" "main touched 2300,937" "surface 1800x417" "pixel 1200,600 = ff00ff" \
    "player told portrait upright rotation=0" "surface 480x1737" "pixel 540,1200 = 00ffff" "player asks for 0" \
    "player told landscape sideways rotation=1" "system bars: status hidden, navigation hidden" \
    "player drawn 2400x1080 at 0,0 bars=0,0,0,0 status=false" "pixel 50,50 = ff0000" "dialog answered" \
    "main created 2 portrait" "main result 1 played" "landscape created landscape" "main result 2 sideways" \
    "main created 3 landscape" "portrait created portrait" "main result 3 upright"; do
  grep -qF -- "$want" "$log/rotation.log" || fail "rotation: $want" rotation
done
grep -qE "created AGAIN|main created 4|was not drawn" "$log/rotation.log" && fail "rotation: created or waited for too often" rotation
ANDROPKG_TEST_SCRIPT="wait 800; turn 90; wait 1200; tap 1200,500; wait 1000; tap 800,500; wait 1000; tap 800,500; wait 1200; tap 1810,560; wait 700; tap 800,500; wait 1200; tap 800,500; wait 1200; exit" \
  run rotation-cutout "test: script done" -Dandropkg.display.insetTop=155 -Dandropkg.display.insetBottom=89 -Dandropkg.display.cutout=155 \
    -Dandropkg.display.landscapeInsetTop=0 -Dandropkg.display.landscapeInsetBottom=55 $(apk rotation)
for want in "size=1080x2156 window=1080x2400 metrics=1080 dp=411x821" "main drawn 1080x2156 at 0,155 bars=0,155,0,89 status=true cutout=0,155,0,0" \
    "size=2245x1025 window=2400x1080 metrics=2245 dp=855x390" "main drawn 2245x1025 at 155,0 bars=0,0,0,55 status=false cutout=none" \
    "landscape drawn 2400x1080 at 0,0 bars=0,0,0,55 status=false cutout=155,0,0,0"; do
  grep -qF -- "$want" "$log/rotation-cutout.log" || fail "rotation: $want" rotation-cutout
done
echo "ok   rotation checks"
# The phone's settings (languages, time zone, 12/24 hours, dark mode, text size, bold text) at the
# start and changed later: activities created again or told, broadcasts, the app's own language and
# night mode, kept for the next run; content observers; an android_id of its own.
rm -rf build/android-root/data/app/settings build/android-root/data/app/settings_android_id
phone="-Dandropkg.phone=locales=ru-RU,en-US zone=Asia/Tashkent hour24=1 night=0 font=1.00 bold=0"
ANDROPKG_TEST_SCRIPT="wait 800; phone night=1; wait 700; phone locales=ar-EG,en-US zone=Asia/Tokyo hour24=0; wait 800; phone font=1.30 bold=1; wait 700; tap 500,300; wait 800; phone locales=en-GB night=0 font=1.00 bold=0; wait 700; bg; wait 300; phone night=1; wait 200; fg; wait 500; tap 500,1200; wait 900; tap 500,1200; wait 900; phone night=0; wait 700; tap 500,2100; wait 900; exit" \
  run settings "test: script done" "$phone" $(apk settings)
for want in "main 0 Привет ru-RU,en-US default=ru-RU ltr light ffffffff mode=1 font=1.0 16sp=16.0dp bold=0 Asia/Tashkent 24h=true 03:13 / 03:13" \
    "id ok" "agent Dalvik/2.1.0 (Linux; U; Android 14; arm64 Build/UE1A" "build UE1A.230829.036.A1 Apple/andropkg/andropkg:14/UE1A" \
    "observer list: [content://dev.andropkg.test.settings.notes/notes] flags=8" "observer tree: [content://dev.andropkg.test.settings.notes/notes/0] flags=1" \
    "observer row 0: [content://dev.andropkg.test.settings.notes/notes] flags=8" "cursor changed: 1 note(s)" \
    "main 1 Привет ru-RU,en-US default=ru-RU ltr dark ff101010 mode=2" "main 2 مرحبا ar-EG,en-US default=ar-EG rtl dark" \
    "told TIMEZONE_CHANGED Asia/Tokyo" "told TIME_SET" "told LOCALE_CHANGED" "font=1.3 16sp=20.2dp bold=300" "kept created" \
    "kept told Hello en-GB default=en-GB ltr light ffffffff mode=1 font=1.0" "view told en-GB font=1.0" \
    "kept told Hello en-GB default=en-GB ltr dark" "main 4 Hello en-GB default=en-GB ltr dark" "7:13 am / 7:13 am" \
    "own language fr-CA of the phone's en-GB" "main 5 Bonjour fr-CA,en-GB default=fr-CA" "main 6 Bonjour fr-CA,en-GB default=fr-CA ltr light" \
    "main 7 Bonjour fr-CA,en-GB default=fr-CA ltr dark ff101010 mode=1"; do
  grep -qF -- "$want" "$log/settings.log" || fail "settings: $want" settings
done
grep -qE "observer other|observer list: .*notes/0|main 8|WRONG" "$log/settings.log" && fail "settings: told too much" settings
ANDROPKG_TEST_SCRIPT="wait 500; exit" run settings-again "test: script done" "$phone" $(apk settings)
grep -qF "main 0 Bonjour fr-CA,ru-RU,en-US default=fr-CA ltr dark" "$log/settings-again.log" || fail "settings: the app's own are lost" settings-again
[ "$(grep -o "id ok .*" "$log/settings.log")" = "$(grep -o "id ok .*" "$log/settings-again.log")" ] || fail "settings: another android_id" settings-again
echo "ok   settings checks"
# The network as the host tells of it (lost, cellular, Low Data Mode); DownloadManager: names,
# redirects, errors, going on after a cut and in the next run; jobs and downloads that wait for a
# network; installing and removing a downloaded APK.
rm -rf build/android-root/data/app/downloads
wifi="net=wifi,if=en0,ip=192.168.1.5/24,ip=fe80::1/64,gw=192.168.1.1,dns=192.168.1.1,dns=1.1.1.1"
host="install=yes;installed=;install-failed=;uninstall=yes;open="
ANDROPKG_TEST_HOST="$host" ANDROPKG_TEST_NOTIFICATIONS=1 ANDROPKG_TEST_SCRIPT="wait 15000; phone net=none; wait 1500; phone net=cell,if=pdp_ip0,ip=10.1.2.3/32,tech=nr; wait 2000; phone $wifi; wait 1500; phone $wifi,low; wait 500; phone $wifi; wait 3500; exit" \
  run downloads "\[downloads\] done" "-Dandropkg.phone=$wifi" $(apk downloads)
for want in "network WIFI wifi=true cell=false validated=true metered=false saver=1" "interface there: true addresses=true dns=true route=true" \
    "wifi on=true ssid=<unknown ssid> ip=truetrue mask=24 gateway=true" "wifi: link 2 address(es), 2 dns, 1 route(s)" "bluetooth: unavailable" \
    "plain 8/0 10 of 10, text/plain, привет.txt, content://downloads/all_downloads/1 = plain text text/plain true" "GET /plain X-Test=a: b" \
    "agent AndroidDownloadManager/14 (Linux; U; Android 14; arm64 Build/UE1A" "GET /plain?after=redirect" "moved 8/0 10 of 10, text/plain, Moved" \
    "missing 16/404 0 of -1" "loop 16/1005" "file:///storage/emulated/0/Download/andropkg-test.dat true" "Download/andropkg-test-1.dat true" \
    "changes true" "cut 4/1 450000 of 900001" "GET /cut bytes=450000- if \"v1\"" "cut 8/0 900001 of 900001 true" "remove 2 1 gone file=false" \
    "failed ones 2" "added 8/0 3 of 3, text/plain, Own" "default: lost" "wifi: lost" "CONNECTIVITY_CHANGE (sticky) WIFI CONNECTED none=false" "CONNECTIVITY_CHANGE WIFI DISCONNECTED none=true" \
    "network none" "job 1 waits for a network" "waits 4/2" "default: capabilities other metered" "CONNECTIVITY_CHANGE MOBILE CONNECTED none=false" \
    "job started, network=true" "network MOBILE/NR wifi=false cell=true validated=true metered=true" "waits 4/3" "network WIFI wifi=true cell=false validated=true metered=false saver=1; waits 8/0" \
    "job stopped" "wifi: capabilities wifi metered" "apk application/vnd.android.package-archive application/vnd.android.package-archive" \
    "installer ComponentInfo{com.android.packageinstaller/com.android.packageinstaller.InstallStart} may=true" "before none" \
    "host request install label=Inner app version=1.3" "host request installed label=Inner app path=" "PACKAGE_ADDED package:dev.andropkg.test.inner" \
    "install -1 -> 1.3" "again -1 1 -> 1.3" "PACKAGE_REPLACED package:dev.andropkg.test.inner" "bad 1 -2" "uninstall -1 -> none" "nothing to uninstall 1" \
    "\"title\":\"inner.apk\"" "left 2/0"; do
  grep -qF -- "$want" "$log/downloads.log" || fail "downloads: $want" downloads
done
grep -q "WRONG" "$log/downloads.log" && fail "downloads" downloads
[ "$(grep -c "default: lost" "$log/downloads.log")" = 1 ] || fail "downloads: the default network lost more than once" downloads
ANDROPKG_TEST_SCRIPT="wait 25000; exit" run downloads-again "\[downloads\] done" $(apk downloads)
for want in "goes on at" "left 8/0 900001 of 900001 true" "cleared true true"; do
  grep -qF -- "$want" "$log/downloads-again.log" || fail "downloads: $want" downloads-again
done
echo "ok   downloads checks"
# A keyboard, a game controller, a mouse and a pen, as devices and events: typing, shortcuts, focus,
# key repeat and long presses, keys that fall back to others, sticks, hover, wheel, context click.
rm -rf build/android-root/data/app/input
ANDROPKG_TEST_DEVICE=1 ANDROPKG_TEST_SCRIPT="wait 800; phone kbd=1; wait 500; tap 500,190; wait 400; hwkey 36; hwkey 37,1; hwkey 21; hwkey 29; hwkey 29,0x3000; hwkey 67; hwkey 30,0,900; wait 200; hwkey 61; wait 200; hwkey 66; hwkey 22; hwkey 62; hwkey 47,0x3000; hwkey 111; wait 300; hwkey 44,0,300; wait 500; hwkey 66; wait 500; hwkey 44,0,300; wait 400; device id=10 kind=gamepad vendor=1118 product=736 battery=80 rumble=1 name=Xbox Wireless Controller; wait 400; pad 96; wait 400; pad 97; pad 108; stick 0=0.4 1=-0.25 11=0.1 14=0 15=0 16=0 17=0.7 18=0; wait 200; stick 15=-1; wait 100; stick 15=0; wait 200; pad 96; wait 200; phone mouse=1; wait 300; mouse 7,500,1900; wait 50; mouse 7,510,1910; wait 100; click 500,1900; wait 100; click 500,1900,2; wait 100; mouse 7,500,1000; mouse 8,500,1000,0,0,-5; wait 500; mouse 8,500,1900,0,0,1; wait 100; mouse 10,0,0; stylus 0,500,1900,0.6; wait 50; stylus 1,500,1900,0; wait 200; tap 500,1900; wait 200; device id=10; wait 200; phone kbd=0 mouse=0; wait 400; exit" \
  run input "test: script done" $(apk input)
for want in "devices \[-1, 2\]" "added device 3 \"Keyboard\" sources=101 keyboard=2" "config changed: keyboard=2 hidden=1" \
    "text \"haI\" at 0-3" "text \"\" at 0-0" "key down B 'b' device=3 long" "text \"b{5,}\" at .* repeated=true" "A focus true" "clicked A" "clicked B" \
    "shortcut KEYCODE_S" "key down BACK device=3 fallback" "key up P 'p' device=3 cancelled" "resumed" \
    "added device 10 \"Xbox Wireless Controller\" sources=1000511 .* vendor=045e product=02e0 number=1 keys=\[true, true, false\] battery=true 0.80 rumble=true" \
    "device: vibrate 10 buzz@0\+200\*0.50" "key down BUTTON_B device=10" "key down BACK device=10 fallback" "key down DPAD_CENTER device=10 fallback" \
    "stick device=10 x=0.40 y=-0.25 z=0.10 rz=0.00 hat=0,0 triggers=0.70,0.00" "key down DPAD_LEFT device=10 fallback" \
    "added device 4 \"Mouse\" sources=2002" "hover ACTION_HOVER_ENTER .* tool=3 .* device=4" "hover ACTION_HOVER_EXIT" \
    "touch ACTION_DOWN .* tool=3 buttons=1 device=4" "generic ACTION_BUTTON_PRESS .* button=2 device=4" "pad context click" \
    "generic ACTION_SCROLL 500,137" "first row [1-9]" "touch ACTION_DOWN .* tool=2 buttons=0 device=2 pressure=0.6 tilt=0.5" \
    "touch ACTION_DOWN .* tool=1 buttons=0 device=2 pressure=1.0" "removed 10" "removed 3" "removed 4" "config changed: keyboard=1 hidden=2"; do
  grep -qE -- "$want" "$log/input.log" || fail "input: $want" input
done
grep -q "\[input\].*WRONG" "$log/input.log" && fail "input" input
echo "ok   input checks"
# The iOS keyboard as the input method (a pretend text view that edits as iOS's does): typing, a
# correction as one replacement, emoji, marked text, selections, the app's own changes, the kinds of
# fields and their actions, showing and hiding (InputMethodManager, insets controller, back, the
# user, a dialog), and the window that makes room for it.
rm -rf build/android-root/data/app/keyboard
ANDROPKG_TEST_DEVICE=1 ANDROPKG_DEBUG_IME=1 ANDROPKG_TEST_KEYBOARD=900 ANDROPKG_TEST_SCRIPT="wait 600; phone kbd=1; wait 300; hwkey 131; wait 700; hwkey 139; ime type teh; ime type  ; wait 200; ime correct 4,the ; ime type 😀x; ime back 1; ime back 2; wait 300; hwkey 139; ime mark n; ime mark ni; ime mark 你; wait 200; hwkey 139; ime unmark; ime select 0,3; ime type A; wait 300; hwkey 139; hwkey 135; wait 300; hwkey 136; wait 300; ime type !; wait 200; hwkey 139; ime enter; wait 400; ime type 12; wait 200; ime type .5; ime enter; wait 500; hwkey 139; hwkey 131; wait 500; hwkey 131; wait 500; ime type secret; ime enter; wait 300; hwkey 131; wait 300; ime type a@b.c; wait 200; hwkey 131; wait 300; ime type 2; ime type 0; ime type 2; ime type 5; ime type 5; ime type 5; wait 300; ime type 0; wait 300; hwkey 139; hwkey 131; wait 300; ime type 1234567; wait 300; ime type 8; wait 300; hwkey 139; hwkey 131; wait 300; ime type ab; ime back 1; ime back 1; ime enter; wait 300; hwkey 131; wait 500; ime type Hi; ime enter; wait 300; ime type more; wait 300; hwkey 139; hwkey 131; wait 400; ime type Hello; ime enter; wait 300; ime type again; wait 300; hwkey 139; hwkey 138; wait 300; hwkey 132; wait 700; hwkey 139; hwkey 133; wait 700; hwkey 139; back; wait 700; hwkey 139; hwkey 133; wait 700; hwkey 134; wait 700; hwkey 139; hwkey 133; wait 700; ime away; wait 700; hwkey 139; hwkey 137; wait 800; ime type Bob; wait 200; ime enter; wait 700; hwkey 139; hwkey 133; wait 700; hwkey 137; wait 800; ime type Ann; wait 200; ime enter; wait 700; hwkey 139; hwkey 132; wait 500; back; wait 500; exit" \
  run keyboard "test: script done" $(apk keyboard)
for want in "shown: kind=text corrects=1 caps=sentences action=next label=Next" "window 1437 message bottom 1500 ime=true" \
    "text \"the \" at 1: 3 -> 3" "text \"the 😀x\" at 4: 0 -> 3" "text \"the \" at 4: 2 -> 0" "text \"the 你\" 5-5 composing 4-5" \
    "text \"A 你\" 1-1 composing -1--1" "text 2 \"from the app\" 0-0" "text 3 \"from the app\" 4-4" "text \"from! the app\" 5-5" \
    "text action 5" "shown: kind=decimal caps=none action=done label=Done" "decimal \"12.5\" at 2: 0 -> 2" "decimal action 6" \
    "window 2337 message bottom 2400 ime=false" "shown: kind=ascii secret=1 .* action=go content=passwordAuto label=Go" "password action 2$" \
    "shown: kind=email .* content=username" "shown: kind=phone .* action=search" "phone \"202-5550\" 8-8" "text 13 \"12345\" 5-5" \
    "keys \"ab\"" "keys KEYCODE_DEL" "keys KEYCODE_ENTER" "shown: kind=text corrects=1 caps=none action=newline" "sent \"Hello\"" \
    "hide true" "insets ime false 0" "animation from 0 to 900" "animation over at 900, steps: many" "message back before the keyboard, 1" \
    "dialog bottom 1027" "named \"Bob\"" "named \"Ann\"" "hide false" "\[keyboard\] back$"; do
  grep -qE -- "$want" "$log/keyboard.log" || fail "keyboard: $want" keyboard
done
[ "$(grep -c "\[keyboard\] back$" "$log/keyboard.log")" = 1 ] || fail "keyboard: back went to the app" keyboard
echo "ok   keyboard checks"
# NsdManager on Bonjour, within this Mac only: a service announced, found, resolved, connected to,
# followed, a second one of the same name, and both gone.
ANDROPKG_TEST_NSD=local ANDROPKG_TEST_SCRIPT="wait 6000; exit" run nearby "\[nearby\] done" $(apk nearby)
for want in "resolver resolved .* attributes={empty=, path=/a b, raw=..ф} host=true network=true" "connected: hello from the service" \
    "second announced Тест 1 – кухня \(2\)" "follower lost" "bad start failed http error=6" "patient stopped" "\[nearby\] quiet"; do
  grep -qE -- "$want" "$log/nearby.log" || fail "nearby: $want" nearby
done
grep -qE "\[nearby\] (WRONG|FAILED)" "$log/nearby.log" && fail "nearby: see WRONG/FAILED" nearby
echo "ok   nearby checks"
# Speech: iOS's voices as TextToSpeech's engine (their words as they are said, a stop, files that are
# shorter when they speak faster), without a sound; SpeechRecognizer and the dialog of
# RecognizerIntent with a pretend recognizer, and when nobody says anything. What an app finds of its
# own services and receivers through the package manager.
ANDROPKG_TEST_SPEECH="hello big world" ANDROPKG_TEST_SCRIPT="wait 60000; exit" run speech "\[speech\] done" $(apk speech)
for want in 'queries: Parts\$High0,Parts\$Low-500 best=Parts\$High0 meta=low receivers=Parts\$Heard0 by name=Parts\$Low0 none=0 elsewhere=0' \
    "engine: status=0 engines=1 default=true voices>5=true voice=true" "languages: 1,1,0,0,-2, set=0 ru_RU set=1 en_GB voice=0 true english=1" \
    "speak: start a, range 0-5, range 6-9, range 10-15, done a, start b, done b speaking=true" \
    "stop: began=true stopped=true speaking=false" "file: seconds=true twice as fast=true" "old check: result=1 eng-USA=true" \
    "recognizer: available=true dialog=1 heard: ready, sound, begins, .*\[hello big world\], ends, results \[hello big world, HELLO BIG WORLD\] 2" \
    "one result: ready, sound, begins, ends, results \[hello big world\] 1" "no such language: error 12" "cancelled: ready, sound(, begins)?$" \
    "from a file: ready, .*results \[hello big world, HELLO BIG WORLD\] 2" "dialog: result=-1 \[hello big world, HELLO BIG WORLD\]"; do
  grep -qE "\[speech\] $want" "$log/speech.log" || fail "speech: $want" speech
done
ANDROPKG_TEST_SPEECH="" ANDROPKG_TEST_SCRIPT="wait 90000; exit" run speech-silence "\[speech\] done" $(apk speech)
for want in "recognizer: .* heard: ready, sound, error 6" "from a file: ready, sound, error 6" "dialog: result=1 null"; do
  grep -qE "\[speech\] $want" "$log/speech-silence.log" || fail "speech: $want" speech-silence
done
echo "ok   speech checks"
# ContactsContract on (pretend) contacts of iOS: lists, numbers, who calls, search, photos, business
# cards; a contact made, changed and deleted; one picked, and a number. Then without the permission:
# only the contact that the user picks, until iOS has asked.
ANDROPKG_TEST_HOST="pick-contact=A1,+1 415 555 0102;new-contact=C3" ANDROPKG_TEST_SCRIPT="wait 30000; exit" \
  run contacts "\[contacts\] done" $(apk contacts)
for want in "list: Ada Lovelace/1/Lovelace, Ada/40/A \| Pizza Place/1/Pizza Place/30/P \| Юрий Алексеевич Гагарин/1/Гагарин, Юрий/40/Ю" \
    "numbers: .*Ada Lovelace/\+1 415 555 0102/3/null/\+14155550102 \| .*/8 \(916\) 555-01-08/0/Звёздный/" "one's: \+1 415 555 0102$" \
    "name: Юрий/Алексеевич/Гагарин" "birthdays: Ada Lovelace/1815-12-10" "address: Ленинский пр., 1~Москва/Москва/Ленинский пр., 1" \
    "who calls: Ada Lovelace/2; Ada Lovelace/3; Pizza Place/12; ; $" \
    "search: Ada Lovelace; Юрий Алексеевич Гагарин; Ada Lovelace; Pizza Place; Pizza Place; ; .*0101 \| .*0102; ada@example.com; Ada Lovelace" \
    "photo: 8x8 ffff0000, 8x8 ffff0000, 8x8 ffff0000, 8x8 ffff0000, 74 bytes, none=null" \
    "card: vnd.android.cursor.item/contact true true true same=true" "sections: \[A, P, Ю\]\[1, 1, 1\]" "limits: .* \| .*; groups ; me ; directories 0" \
    "new: 5 Grace Brewster Hopper 4x4 ff00ff00 Grace Brewster Hopper \| \+1 212 555 0133 \| grace@example.com" "told: change" \
    "changed: 1 1 1 1 Grace Brewster Murray \| \+1 212 555 0134; starred Grace Brewster Murray" "gone: 1  3" "pick: Ada Lovelace" \
    "pick a number: vnd.android.cursor.item/phone_v2 \+1 415 555 0102/Ada Lovelace" "add: Pizza Place"; do
  grep -qE "\[contacts\] $want" "$log/contacts.log" || fail "contacts: $want" contacts
done
grep -qF 'new-contact json={"name":{"given":"Alan","family":"Turing"},"phones":[{"v":"+44 20 7946 0000","t":3}]}' "$log/contacts.log" ||
  fail "contacts: what the new contact's screen is given" contacts
ANDROPKG_TEST_CONTACTS=ask ANDROPKG_TEST_HOST="pick-contact=A1,+1 415 555 0102;new-contact=C3" ANDROPKG_TEST_SCRIPT="wait 30000; exit" \
  run contacts-ask "\[contacts\] done" $(apk contacts)
for want in "denied: SecurityException" "picked without it: Ada Lovelace" "permissions \[0, 0\]" "list: Ada Lovelace.*Pizza Place.*Гагарин"; do
  grep -qE "\[contacts\] $want" "$log/contacts-ask.log" || fail "contacts: $want" contacts-ask
done
echo "ok   contacts checks"
# CalendarContract on (pretend) calendars of iOS, after iOS has asked: calendars, an event with its
# reminders and guests, a series and its occurrences, whole days, search; events made, changed and
# deleted, a series with exceptions, other years, a calendar of the app's own; iOS's screens.
ANDROPKG_TEST_CALENDAR=ask ANDROPKG_TEST_HOST="new-event=E1|;show-event=;open=" ANDROPKG_TEST_SCRIPT="wait 60000; exit" \
  run calendar "\[calendar\] done" $(apk calendar)
for want in "refused: SecurityException$" "asked: 2 0 0$" \
    "calendars: \[Home iCloud com.apple.caldav 700 1 1; Holidays Subscribed com.apple.subscribed 200 1 0\]$" \
    "event: Dentist Main St 1 Bring the card Europe/Berlin 0 1 ada@example.com 1 1 Home 1 03-02 09:00 03-02 10:00 ff1badf8 vnd.android.cursor.item/event$" \
    "reminders: \[30 1; 1440 1\]$" "guests: \[Ada ada@example.com 1 2 Dentist; Bob bob@example.com 3 1 Dentist\]$" \
    "series: \[FREQ=WEEKLY;COUNT=6;BYDAY=MO,WE P900S null\]$" \
    "agenda: \[Spring 03-02 00:00, Dentist 03-02 09:00, Стендап 03-02 10:00, Стендап 03-04 10:00, .*, Стендап 03-18 10:00\]$" \
    "whole days: \[Spring 2461102 2461103 0 1440 1\]$" "minutes: true true 60$" "search: \[Dentist\]\[Dentist\]\[\]$" \
    "made: 3 Lunch Café dev.andropkg.test.calendar 1 1 Europe/Berlin \[10; 60\] \[Lunch 03-05 11:00\]$" "told: true$" \
    "changed: 1 1 Long lunch Café 03-05 13:30 \[10\]$" "own things: \[color blue\] 1 \[Eve 1 Long lunch\]$" "removed: 1 \[\] \[\]$" \
    "new series: FREQ=DAILY;UNTIL=20260405T235959Z.* P5400S null \[Gym 04-01 16:00, Gym 04-03 16:00, Gym 04-04 16:00, Gym 04-05 16:00\]$" \
    "one less: true \[Gym 04-01 16:00, Gym 04-04 16:00, Gym 04-05 16:00\]$" \
    "one other: Pool true 04-04 16:00 04-04 18:00 04-04 19:30 \[Gym 04-01 16:00, Pool 04-04 18:00, Gym 04-05 16:00\]$" \
    "series removed: 1 \[\]$" "whole day made: \[Trip 2461162 2461163\] 1$" "long ago: \[Moon 07-20 20:00\] Moon 1$" "read only: null \[\]$" \
    "wrong: Event values must include an eventTimezone; Only sync adapters may write to calendars$" \
    "new calendar: 1 \[Checks Tests LOCAL tests\] Checks ff00ff00 1 \[\]$" "new event's screen: true -1 Dentist$" "closed: true 0 null$" \
    "event's screen: true 0 null$" "day's screen: true 0 null$"; do
  grep -qE "\[calendar\] $want" "$log/calendar.log" || fail "calendar: $want" calendar
done
for want in '"title":"Concert","location":"Hall","start":1780336800000,"end":1780344000000,"allDay":false' \
    '"title":"Holiday","start":1780358400000,"end":1780444800000,"allDay":true' 'show-event json={"id":"E1"}' 'open url=calshow:794134800'; do
  grep -qF "$want" "$log/calendar.log" || fail "calendar: the screen's $want" calendar
done
echo "ok   calendar checks"
# ShortcutManager: the manifest's shortcuts and the app's own, as the quick actions of the icon; one
# is chosen (its activities, one over the other), and one that is no more. The next launch has them
# still, and starts with the one chosen.
rm -rf "$root/build/android-root/data/app/shortcuts"
ANDROPKG_TEST_SCRIPT="wait 1500; link andropkg-shortcut:compose; wait 1200; back; wait 800; link andropkg-shortcut:gone; wait 500; exit" \
  run shortcuts "\[shortcuts\] done" $(apk shortcuts)
for want in "before: compose/Compose/0m!, off/Compose/1m-!; $" "set: true a/Alpha/0d, b/Beta/1d$" "add: true c/Gamma/0d, a/Alpha/1d, b/Beta/2d$" \
    "update: true c/Gamma/0d, a/Alef/1d, b/Beta/2d$" "push: 14 true" "too many: IllegalArgumentException" "manifest's: IllegalArgumentException" \
    "no label: IllegalArgumentException" "remove: two/Two/" "pin: false false true 0" "limits: 15 false true" \
    "page dev.andropkg.test.COMPOSE nobody 0"; do
  grep -qE "\[shortcuts\] $want" "$log/shortcuts.log" || fail "shortcuts: $want" shortcuts
done
grep -qF 'quick actions [{"id":"compose","title":"Compose a new mail"},{"id":"two","title":"Two"}]' "$log/shortcuts.log" || fail "shortcuts: quick actions" shortcuts
grep -q "no shortcut gone" "$log/shortcuts.log" || fail "shortcuts: one that is gone" shortcuts
ANDROPKG_LINK="andropkg-shortcut:two" ANDROPKG_TEST_SCRIPT="wait 1500; exit" run shortcuts-chosen "\[shortcuts\] page open.two two 1099511627776" $(apk shortcuts)
grep -q "\[shortcuts\] main" "$log/shortcuts-chosen.log" && fail "shortcuts: the main activity came first" shortcuts-chosen
ANDROPKG_TEST_SCRIPT="wait 1500; exit" run shortcuts-again "\[shortcuts\] kept: ntwo .MainActivity Intent" $(apk shortcuts)
echo "ok   shortcuts checks"
# PDFs: written with Skia, read with CoreGraphics (placed, clipped, turned; broken and locked ones).
# Documents printed: laid out for the paper asked for or the country's, shown by the host once made
# (printed, closed, and one that the app cannot lay out); a web page's; an activity for a result
# through its IntentSender.
ANDROPKG_TEST_HOST="print=printed||printed" ANDROPKG_TEST_SCRIPT="wait 60000; exit" run print "\[print\] done" $(apk print)
layout="layout (8270x11690|8500x11000) 300dpi 200 color 2 preview false"
for want in "written: 2 pages, %PDF- small=true$" "read: 2 pages, 0:595x842, 1:400x300, scaled=true$" \
    "shown: red ffff0000 magenta ffff00ff white ffffffff gradient true text true below 0; second ffffff00 ffffffff ffffff00$" \
    "placed: ffff0000 ffff0000 ffffffff; ffffff00 ffffffff; ffffff00 0$" "turned page: 80x160 ffff0000 ffff0000 0 scaled=false$" \
    "not a PDF: IOException$" "locked: SecurityException$" "feature: true true$" \
    "printed: true Report; start; layout 8270x5830 300dpi 200 color 1 preview false; write true; finish; completed=true$" \
    "canceled: start; $layout; write true; finish; canceled=true$" "failed: start; $layout; finish; failed=true; jobs 3 same=true$" \
    "web page: finish; (595x841|612x792) more=true blue=true margin ffffffff; completed=true$" "sender: result 5 -1 yes$"; do
  grep -qE "\[print\] $want" "$log/print.log" || fail "print: $want" print
done
grep -q "host request print file=.*[.]pdf name=Report output=gray landscape=1" "$log/print.log" || fail "print: what the host was told" print
echo "ok   print checks"
# The media library: pending items, the trash, favorites, the questions before changes (each kind
# answered yes, and a deletion refused first), many items at once, scans, thumbnails and covers, a music
# app's lists and playlists, every column that MediaStore names, the system's sounds; and once more, for
# the ids that must have stayed.
rm -rf build/android-root/data/app/library
ANDROPKG_TEST_HOST="media=yes|yes|yes|yes|yes||yes" ANDROPKG_TEST_SCRIPT="wait 60000; exit" run library "\[library\] done" $(apk library)
for want in "pending: \[\] 1 a.png; 1 \[a.png\] 0 64 48$" "observed: yes$" "many: \[a.png b.png c.png\] 2 a renamed$" \
    "renamed: 1 \[a.png b.png d.png\] truefalse$" "not an item: refused$" "write: -1 true$" \
    "trash: -1 true \[d.png\] \[a.png b.png\] \[a.png b.png d.png\] [.]trashed-N-a.png 1 image/png 64 30 days$" \
    "restored: -1 true \[a.png b.png d.png\] \[\] true 0 null$" "favorite: -1 true \[e.png\] 1 0; -1 true \[\]$" \
    "not deleted: 0 false \[a.png d.png e.png\]$" "deleted: -1 true \[d.png\] gone \[d.png\] true$" "scanned: f.png \[d.png f.png\]$" \
    "picture: 32x24 true$" "film: 2000 320 240 320[^ ]*240 0 Movies$" "video: 106x80 true true$" "lists: \[653\] \[1\] \[1\] \[1\]$" \
    "playlists: 3\[1 Library tone.2 andropkg other.3 Library tone\] moved true\[1 andropkg other.2 Library tone.3 Library tone\]" \
    "playlists: .* removed 1 2\[1 andropkg other\] renamed 1\[Andropkg other list\]\[1 Library tone.2 andropkg other\]" \
    "playlists: .* file Andropkg other list.m3u #EXTM3U.andropkg-library-test.mp3.andropkg other.mp3 foreign Andropkg foreign \[1 andropkg other\]" \
    "playlists: .* batch 111 left falsefalsefalse\[\]$" "columns: missing$" "ids: kept$" \
    "system sounds: is_ringtone \[Chimes.*\] is_notification \[Ding.*\] is_alarm \[Beeps.*\] outside \[\]$" \
    "cover: Library tone Library album Library artist 80x80 true 80x80 true 80x80 true$" "cleaned: 3 \[\] 0 true$"; do
  grep -q "\[library\] $want" "$log/library.log" || fail "library: $want" library
done
grep -q "host request media what=delete kind=image count=2 app=Library" "$log/library.log" || fail "library: what the user is asked" library
ANDROPKG_TEST_HOST="media=yes|yes|yes|yes|yes||yes" ANDROPKG_TEST_SCRIPT="wait 60000; exit" run library-again "\[library\] done" $(apk library)
grep -q "\[library\] ids: again true kept.png$" "$log/library-again.log" || fail "library: ids that stay" library-again
echo "ok   library checks"
# What smaller services say (no SIM card, one keyboard, the app's own screens, folders by their Android names),
# jobs in namespaces, sockets with names that are no files, content protection that is not there, EGL 1.5's
# fences, android.media.MediaParser, ringtones.
rm -rf build/android-root/data/app/answers
ANDROPKG_TEST_NOTIFICATIONS=1 ANDROPKG_TEST_SCRIPT="wait 60000; exit" run answers "\[answers\] done" $(apk answers)
for want in "sim: state 1 default -1 data -1 carrier -1 country \[\]\[\] operator \[\] active 0$" "wifi: of 4: 4 3 2 1 0$" \
    "launcher: dev.andropkg.test.answers/.MainActivity Answers true true other 0 enabled truetruefalse Other 34$" \
    "me: bucket 10 admin true name true other null full screen true$" "display: hdr 0 false$" "focus: bf39b500 true$" \
    "keyboard: com.android.inputmethod.latin/.LatinIME true Keyboard 1 \([0-9]*\)/\1 keyboard true voice 0$" \
    "folders: /data /system true true true true /data true$" \
    "namespaces: \[start b/7 job 2, start null/7 job 0\] pending null=job 0 a=job 1 b=job 2; a 1 reasons 9 -1 -2; stop b/7 reason 1 left 2 stop null/7 reason 1 0$" \
    "bad jobs: No such service .*Other}; Scheduled service .*Plain} does not require android.permission.BIND_JOB_SERVICE permission; Requested job cannot be persisted without holding .*RECEIVE_BOOT_COMPLETED permission; .*RUN_USER_INITIATED_JOBS required to schedule user-initiated jobs.; 0$" \
    "keychain: null null null true$" "traffic: true true true -1$" \
    "sockets: second IOException Address already in use, hello truetrue world! end -1 true 5000, quiet IOException Resource temporarily unavailable IOException Connection refused, true closed IOException Connection refused, again$" \
    "sockets in files: true ! after close IOException Connection refused, too long: bound$" \
    "datagrams: /127.0.0.1 back six, connected free false, unreachable, timed out, 3 routed$" \
    "socket options: true false 16 true, 8 true 3 true, true true true 5 16 true, 3 false true$" \
    "datagram channels: one two, 2 false 8 true$" "descriptors: fg 1 the file's text 0$" \
    "egl: 1 true waited 30f6 status true 30f2 destroyed true error 3000$" \
    "drm: false \[\] UnsupportedSchemeException false MediaCryptoException old 0 false \[\]$" \
    "parser: Mp3Parser tracks 1 audio/mpeg 22050 samples 25 to 626 ms; extractor 25 to 626 ms, presentations 0$" \
    "sounds: 1: 3 true .*, 2: 3 true .*, 4: 2 true .*, played true ended true bytes true$" "shutter: played false$" \
    "sound picker: com.android.soundpicker, 5 of Default ringtone/None/Ding checked 1 -> 0 -1 Ding, 5 of Default ringtone/None/Ding checked 2 -> 1 -1 silence, 4 of None/Ding/Drop checked 1 -> 2 0 nothing$"; do
  grep -q "\[answers\] $want" "$log/answers.log" || fail "answers: $want" answers
done
echo "ok   answers checks"
# RenderScript: its own kernels against a calculation in Java, and as groups; memory in all shapes, bitmaps
# and a Surface; messages, errors, a script that can't be loaded.
ANDROPKG_TEST_SCRIPT="wait 60000; exit" run renderscript "\[renderscript\] done" $(apk renderscript)
for want in "create: true same true$" "blur: off by 0 0 0 0 0, in place \[0, 0, 90, 55, 0\]$" "speed: .* fast true$" \
    "matrix: ff000080 00ff00ff 102030ff, grey 4c4c4c80 969696ff 1d1d1dff, negative 00ffff80 ff00ffff efdfcfff, floats 1.0 1.0019608 1.0 1.5$" \
    "convolve: off by 0 0 0$" "blend: 00000000 00000000, 80000080 204060ff, 00ff00ff 40400080, 807f00ff 204060ff, 00ff00ff 506030ff, 80000080 10203080, 00800080 40400080, 00000000 1020307f, 007f007f 00000000, 807f00ff 10203080, 00800080 506030ff, 80ff007f 6000607f, 00000080 08100080, 00ff007f 40400000$" \
    "tables: ef203007 00000001, cube 302010ff 0000ff01$" "histogram: 2 1 1 3 3, red 2 1$" "resize: ff145ac8 ff145ac8 0, slope 50.0 70.0$" \
    "yuv: ffec4d2c ff9c6391 same truetrue$" "groups: true true true 1$" \
    "memory: 28 3 color2 at 20, cells 6 0.25 -2, threes \[1.0, 2.0, 3.0, 4.0, 5.0, 6.0\] 7.0 9.0, box 123580, part \[2, 3, 5, 6\] RSIllegalArgumentException, levels true 46, sampler LINEAR 2 null$" \
    "bitmap: ffff8000 ffff8000, 565 ff00ff00$" "surface: pixel 7,3 is 67$" "messages: 7:12:22, error 3 intrinsic 5: no input" \
    "own script: android.renderscript.RSRuntimeException: Loading of ScriptC script failed.$" "objects: NullPointerException$" "end: true true again 0$"; do
  grep -q "\[renderscript\] $want" "$log/renderscript.log" || fail "renderscript: $want" renderscript
done
echo "ok   renderscript checks"
# Decoders: FLAC, AMR, G.711, Dolby, all kinds of AAC and six channels by the tones that come out, VP9 and AV1 by
# their colors, in memory and on a Surface; tags and covers; surround sound on two speakers.
ANDROPKG_TEST_SCRIPT="wait 60000; exit" run codecs "\[codecs\] done" $(apk codecs)
for want in "list: c2.android.flac c2.android.amrnb c2.android.amrwb c2.android.g711.alaw c2.android.g711.mlaw c2.apple.ac3 c2.apple.eac3 c2.apple.alac c2.android.aac(6)" \
    "flac: 11025 frames of 44100 Hz x2, the same; float 11025 frames of 44100 Hz x2, the same; its file 11025 frames of 44100 Hz x2, the same$" \
    "adts: 1024 a frame, 44100 Hz 440/880 Hz$" "he-aac: 32000 Hz 440/880 Hz, 44100 Hz 440/880 Hz, 44100 Hz 440/880 Hz, v2 44100 Hz x2 440/880 Hz$" \
    "six channels: aac 300/500/700/60/1100/1300 Hz, ac3 300/500/700/60/1100/1300 Hz, eac3 300/500/700/60/1100/1300 Hz, opus 300/500/700/60/1100/1300 Hz$" \
    "amr: 3520 frames of 8000 Hz x1, 6400 frames of 16000 Hz x1$" \
    "g711: alaw -5504 -32256 -8 -848 5504 32256 8 848, mulaw -32124 -5372 -716 0 32124 5372 716 0$" \
    "raw: 3 same 2 same 21 same 22 same 4 same$" "held back: after some, all came true, on true$" \
    "tags: .*|andropkg|.*|3|2026-12-25|2026|Test|null|audio/ogg|yes; Tone|andropkg|Codecs|7|2025|2025|Test|Various|audio/flac|yes|250 ms, cover true$" \
    "center: peak -9 dB$" "played: sound pool 0 300+*/500+*/700+/60+*/1100/1300, player 300+*/500+*/700+/60+*/1100+*/1300+*$"; do
  grep -q "\[codecs\] $want" "$log/codecs.log" || fail "codecs: $want" codecs
done
# (VP9 and AV1 only where the chip decodes them.)
for film in "vp9: video/x-vnd.on2.vp9" "vp9 deep: video/x-vnd.on2.vp9" "av1: video/av01" "av1 deep: video/av01"; do
  grep -q "\[codecs\] list: .*none of ${film#*: }" "$log/codecs.log" && continue
  grep -q "\[codecs\] $film 256x192 25 frames, 81 145 41 126, from the middle 13 at 480, on a surface ok ok ok ok$" "$log/codecs.log" ||
    fail "codecs: $film" codecs
done
echo "ok   codec checks"

# MediaExtractor: films and sound files of all kinds, packet by packet (number/keys, bytes, checksum, last time);
# their formats; the sound without what the encoder added; seeks; one track of two; every kind of source; the
# network; a film of 3 GB; files cut off; mistakes.
ANDROPKG_TEST_SCRIPT="wait 60000; exit" run extractor "\[extractor\] done" $(apk extractor)
film="video/avc 50/2 11410 1732b327" sound="audio/mp4a-latm 95/95 15893 d9584b8a"
web="video/webm 2; video/x-vnd.on2.vp9 50/2 19626 c9e6c739 1960000; audio/opus 101/101 16023 3eba03f7 2001000"
for want in "film: video/mp4 2; $film 1960000; $sound 1984000" "film_frag: video/mp4 2; $film 2040000; $sound 2064000" \
    "film_h264: video/x-matroska 2; $film 1960000; $sound 2005000" "film_vp9: $web" "film_live: $web" \
    "hdr: video/mp4 1; video/hevc 5/1 1191 b4f16250 160000" "tone_mp3: audio/mpeg 1; audio/mpeg 40/40 6194 7caf778b 1018775" \
    "tone_aac: audio/mp4 1; audio/mp4a-latm 45/45 7585 763e7d16 998458" "tone_vorbis: audio/ogg 1; audio/vorbis 45/45 6899 bc7d5874 998458" \
    "tone_opus: audio/ogg 1; audio/opus 51/51 7623 8d171cef 993500" "pcm24_mov: audio/mp4 1; audio/raw 3/3 33075 2667864c 247664" \
    "amr: audio/3gpp 8000 1 180000 -1; audio/amr-wb 16000 1 200000 -1" \
    "film's format: video/avc 1 96 64 90 128 64 4 3 25 2000000 45640 8 1; audio/mp4a-latm 2 rus 48000 2 2026666 62735 2 1024 256" \
    "hdr's format: video/hevc 6 6 2 2 34000 16000 13250 34500 7500 3000 15635 16450 1000 50 1000 400" \
    "sound of tone_mp3: 44100 frames of 44100 Hz from 25056, tone at 4410" "sound of tone_aac: 44100 frames of 44100 Hz from 0, tone at 4410" \
    "sound of tone_vorbis: 44100 frames of 44100 Hz from 0, tone at 4410" "sound of tone_opus: 48648 frames of 48000 Hz from 0, tone at 4800" \
    "sound of film: 96000 frames of 48000 Hz from 0, tone at 4800" "sound of film_h264: 97280 frames of 48000 Hz from 0, tone at 5824" \
    "sound of film_vp9: 96648 frames of 48000 Hz from 0, tone at 4800" \
    "seeks: 0:0/0:0/0:0 0:0/1:405333/0:0 0:0/1:618666/1:597333 0:0/0:1000000/0:1000000 1:981333/0:1000000/0:1000000 1:981333/1:1002666/0:1000000 0:1000000/1:1706666/0:1000000 0:1000000/-1:-1/0:1000000 0:1000000/-1:-1/0:1000000 1:-21333/0:0/0:0" \
    "one track: none -1 -1 -1; sound 1 42666; with pictures 0 0; pictures 50; end -1 -1 -1 -1 -1 false; back 1000000 100 true true" \
    "sources: part of a file true, descriptor true, in the apk true, resource true, file uri true" \
    "app's source: true true true true true true true true true true; wav audio/x-wav 1; audio/raw 3/3 20000 38f92ff1 1024000; Failed to instantiate extractor." \
    "network: true header from the app; true header from the app; not found: IOException" \
    "large: 3054 MB: 1000 at 59000000 #59, sound 16384 true to 3600000000 at 2999296000; at once, in little memory; from the network the same, little of it" \
    "cut off: video/avc 25/1 5660 1040000; audio/mp4a-latm 45/45 7058 997333; video/avc 25/1 5660 960000; audio/mp4a-latm 45/45 7058 938000; video/x-vnd.on2.vp9 25/1 10043 960000; audio/opus 50/50 7470 981000; audio/mpeg 17/17 2968 417959; audio/vorbis 0/0 0 0" \
    "errors: noise IOException, empty IOException, half a film IOException, missing IOException, track IllegalArgumentException, select IllegalArgumentException, small IllegalArgumentException, offset IllegalArgumentException, twice fine, released IllegalStateException"; do
  grep -qF "[extractor] $want" "$log/extractor.log" || fail "extractor: $want" extractor
done
echo "ok   extractor checks"

# MediaPlayer beyond a song from the resources: WebM, Matroska and a film that is turned, with what is seen of them; tracks,
# every kind of seek, the next player, loops, speeds; an app's own source; a server that knows no parts of files, and one that
# pauses; subtitles; calls at wrong times. MediaMetadataRetriever's frames of the same films, and a HEIC picture.
ANDROPKG_TEST_SCRIPT="wait 120000; exit" run player "\[player\] done" $(apk player)
all="ok YYYY ok MMMM ok YYYY ok MMMM ok YYYY ok" frames="320x240 RGBW YYYY MMMM 100x75 MMMM" turned="240x320 BRWG YYYY MMMM 75x100 MMMM"
events="prepared, info 3, complete]" ise="IllegalStateException"
for want in "webm: 320x240 3 s, 1 und 2 und; played RGBW YYYY MMMM; false at its end; again RGBW [size 320x240, $events" \
    "mkv: 320x240 3 s, 1 und 2 eng 2 deu; played RGBW YYYY MMMM; false at its end; again RGBW [size 320x240, $events" \
    "turned: 240x320 3 s, 1 und 2 und; played BRWG YYYY MMMM; false at its end; again BRWG [size 240x320, $events" \
    "tracks: 0 1, then 2, then 1, plays on" "seeks: $all RGBW goes on; $all RGBW goes on; $all BRWG goes on;" \
    "two seeks: at once, later MMMM 2" "next: changed, at once falsetrue, ended, silent, That player has already been released" \
    "loop: rounds 2, then ended; film MMMM RGBW" "speed: true half as long false stands 0.0; true half as long false stands 0.0;" \
    "app's source: 320x240 closed 01; 320x240 closed 01; 240x320 closed 01; 0x0 closed 01; 0x0 closed 01;" \
    "app's broken source: Prepare failed.: status=0x1" "network: yes 320x240 3 s played; yes 320x240 3 s played; yes 240x320 3 s played;" \
    "runs dry: ready waits there true, goes on to its end; ready waits there true, goes on to its end;" \
    "not found: [error 1 -1004][error 1 -1004]" "words: 4 tracks, type 3, first, second" \
    "wrong times: 0false0 $ise, 0, twice $ise, unprepared 0, twice $ise [error -38 0, error -38 0, error -38 0, error -38 0, complete], released $ise $ise $ise" \
    "errors: IOException Prepare failed.: status=0x1 [error 1 -1010]; $ise; IOException Prepare failed.: status=0x1; FileNotFoundException" \
    "frames: video/webm 320 240 0 yes null 3 s $frames; $frames; video/x-matroska 320 240 0 yes null 3 s $frames; $frames; video/mp4 320 240 90 yes 75 3 s $turned YYYY 10; $turned;" \
    "image: image/heif yes null 1 256 96 256x96 RBRB"; do
  grep -qF "[player] $want" "$log/player.log" || fail "player: $want" player
done
echo "ok   player checks"
# Every getter of the SDK, on all services and what they give, on views and classes: nothing fails or is null
# that isn't on a phone, too (tests/apps/sdk has the list).
ANDROPKG_TEST_CAMERA=1 ANDROPKG_TEST_MIC=1 ANDROPKG_TEST_BLUETOOTH=1 ANDROPKG_TEST_SPEECH=1 ANDROPKG_TEST_CONTACTS="" \
  ANDROPKG_TEST_CALENDAR="" ANDROPKG_TEST_NOTIFICATIONS=1 ANDROPKG_TEST_SCRIPT="wait 240000; exit" \
  run sdk "\[sdk\] done: [0-9]* called, 0 null, 0 failed, 0 hung" $(apk sdk)
# Bluetooth LE with pretend devices: scans (all, first match, batches, an intent), discovery, a bond,
# a connection with everything a GATT client does, a device that hangs up; a later launch knows the
# device and stays with it (autoConnect). The app as a device: it advertises a service of its own,
# which a pretend guest uses. Then without the permission, and with the radio off.
rm -rf "$root/build/android-root/data/app/bluetooth"
ANDROPKG_TEST_SCRIPT="wait 9000; exit" run bluetooth "\[bluetooth\] done" $(apk bluetooth)
ANDROPKG_TEST_SCRIPT="wait 3000; exit" run bluetooth-again "\[bluetooth\] done" $(apk bluetooth)
grep -qE "\[bluetooth\] (WRONG|FAILED)" "$log/bluetooth.log" && fail "bluetooth: see WRONG/FAILED" bluetooth
grep -qE "\[bluetooth\] (WRONG|FAILED)" "$log/bluetooth-again.log" && fail "bluetooth: see WRONG/FAILED" bluetooth-again
for want in "device type=2 bond=10 address true" "discovering true" "broadcast FOUND Pulse 7 rssi=-50" "broadcast BOND_STATE_CHANGED Pulse 7 12" \
    "connected 1 state=2" "service 6e400001-b5a3-f393-e0a9-e50e24dcca9e #[0-9]+ type=0 includes=1" "2a37-0000-1000-8000-00805f9b34fb #[0-9]+ properties=16 2901 2902" \
    "quiet: gatt wrote descriptor 2902 status=0" "broadcast ACL_DISCONNECTED Pulse 7" "server true" \
    "advertiser true multiple=true le audio=11" \
    "data advertising failed 5" "guest executes true a value that is too long for one packet of the guest" "told 3 status=0" \
    "guest state 0 status=0 now=false" "nobody comes"; do
  grep -qE -- "\[bluetooth\] +(characteristic 0000)?$want" "$log/bluetooth.log" || fail "bluetooth: $want" bluetooth
done
for want in 'sees "[^"]+" A1B20001' "0002 is What the notes say, and it takes three packets to say it. \(0\)" "wrote A1B20002.* \(0\)" \
    "wrote A1B20002.* at length \(128\)" "0003 says news 3" 'sees "" 180D'; do
  grep -qE -- "bluetooth guest: .*$want" "$log/bluetooth.log" || fail "bluetooth guest: $want" bluetooth
done
for want in "again Pulse 7 bond=12 bonded=true" "again state 0 status=19" "quiet"; do
  grep -qE -- "\[bluetooth\] $want" "$log/bluetooth-again.log" || fail "bluetooth: $want" bluetooth-again
done
ANDROPKG_TEST_BLUETOOTH=denied ANDROPKG_TEST_SCRIPT="wait 1500; exit" run bluetooth-denied "\[bluetooth\] scan failed 2" $(apk bluetooth)
ANDROPKG_TEST_BLUETOOTH=off ANDROPKG_TEST_SCRIPT="wait 2500; exit" run bluetooth-off "\[bluetooth\] enable -1 enabled=true" $(apk bluetooth)
echo "ok   bluetooth checks"
# Intents for system apps, answered by ANDROPKG_TEST_HOST in the host's place: links, a sign-in
# page that comes back through the app's scheme (the user in another iOS app meanwhile), sharing,
# viewing, mail, maps, and the Storage Access Framework. A second launch still has its document.
docs="$log/docs"; mkdir -p "$docs/folder"; echo "chosen text" >"$docs/chosen.txt"; : >"$docs/notes.txt"; echo x >"$docs/folder/a.txt"
rm -rf "$root/build/android-root/data/app/intents"
host="can-open=tg;auth@1500=dev.andropkg.test.intents:/callback?code=42"
# (A sign-in that returns through a web link: the pages that the browser goes to, up to the app's.)
host="$host;signin=https://login.example.org/next,https://app.example.com/signin/other,https://app.example.com/signin/done?code=77"
host="$host;open-documents=$docs/chosen.txt;create-document=$docs/notes.txt;open-tree=$docs/folder"
ANDROPKG_TEST_HOST="$host" ANDROPKG_TEST_SCRIPT="wait 200; bg; wait 400; fg; wait 4500; exit" \
  run intents "test: script done" $(apk intents)
for want in "[intents] browser full=true signatures=1 label=Safari icon=true" \
            "[intents] resolves mail=true dial=true share=true document=true tg=true market=false whatsapp=false" \
            "[intents] no store: ActivityNotFoundException" "[intents] home=com.android.launcher3 settings=truetrue" "request browse url=https://example.com/page?a=1" \
            "request browse tab=1 url=https://example.com/page?a=1" "request auth scheme=dev.andropkg.test.intents url=" \
            "[intents] redirect android.intent.action.VIEW code=42" "[intents] signin result=0" \
            "request signin url=https://login.example.org/authorize?client_id=x&redirect_uri=https%3A%2F%2Fapp.example.com%2Fsignin%2Fdone&state=1" \
            "the browser at https://login.example.org/next: goes on" "the browser at https://app.example.com/signin/other: goes on" \
            "the browser at https://app.example.com/signin/done?code=77: app" \
            "[intents] redirect android.intent.action.VIEW code=77" "[intents] weblink result=0" \
            "request browse url=https://login.example.org/shared?url=https%3A%2F%2Fapp.example.com%2Fsignin%2Fdone" \
            "request share text=Hello, мир 👋 subject=Тема" "/andropkg-shared/1/Отчёт 2.txt" \
            "[intents] provider read, on main=false" "/andropkg-shared/0/Отчёт 3.txt" \
            "request open url=mailto:a@example.com?subject=Hi%20%26%20bye&body=100%25" \
            "request open url=https://maps.apple.com/?q=Red%20Square" "request open-documents type=text/*" \
            "[intents] opened chosen.txt 12 text/plain document=true \"chosen text\"" \
            "request create-document name=notes.txt" "[intents] created notes.txt 7 text/plain \"written\"" \
            "[intents] tree is=true children=[a.txt]" \
            "[intents] tree file two.txt 11 text/plain \"in the tree\" children=[a.txt, sub/]" \
            "[intents] tree delete=true children=[a.txt]" "[intents] done"; do
  grep -qF "$want" "$log/intents.log" || fail "intents: $want" intents
done
grep -qE "\[intents\] (WRONG|FAILED)" "$log/intents.log" && fail "intents: see WRONG/FAILED" intents
ANDROPKG_TEST_HOST="$host" ANDROPKG_TEST_SCRIPT="wait 500; exit" run intents-again \
  "\[intents\] persisted document read=true write=true \"chosen text\"" $(apk intents)
echo "ok   intents checks"
# WebView (WKWebView, off screen here): the app's own pages, a website served by the app itself, errors.
run web "\[web\] done" $(apk web)
for want in "package com.google.android.webview storage=true database=false scripts default=false" \
    "report typeof=number a\+b looper=true" "report caught Java exception was raised" "console WARNING careful 7 line=6" \
    "console ERROR Uncaught ReferenceError.* line=7" "title sum=5 echo=java:hi é😀" "finished https://andropkg.test/" \
    "inline url=https://history.test/ title=sum=5 echo=java:hi é😀 progress=100" "visited https://history.test/" \
    "data \"100% déjà\" url=data:text/html,<p>100%25" "asset \"asset page,Привет,rgb\(1, 2, 3\),app.js,module,6\"" \
    "next asset \"secondrgb\(1, 2, 3\)\" url=file:///android_asset/www/second.html" "asset again \"asset pageapp.js\"" \
    "asset after a website \"asset pageapp.js\"" \
    "error -1 net::ERR_ACCESS_DENIED main=true file" "file not allowed: Webpage not available" "file read 0" \
    "error -1 net::ERR_FILE_NOT_FOUND main=true file" "own intercepted 201 1 POST b main=false own=yes resources=true" \
    "through the app \"new cookie=moved=1 /new\"" "cookies removed true left=false" \
    "headers \"GET x-app=yes agent=Test/1.0 cookie=app=1\"" "cookie app=1; site=1" "override SITE/new redirect=true main=true" \
    "moved to \"new\" url=SITE/new from=SITE/old" "posted \"POST application/x-www-form-urlencoded a=1&b=%20\"" \
    "http error 404 Not Found main=true" "missing missing" "password for 127.0.0.1 \"the realm\" first=true" "secret secret" \
    "download /file application/octet-stream 10 attachment; filename=\"data.bin\" agent=Test/1.0" \
    "dialog \"sure\?\" OK" "dialogs \"answertrue\"" "certificate of localhost untrusted=true" "not trusted links" "trusted new" \
    "override mailto:a@example.com redirect=false main=true" "error -10 net::ERR_UNKNOWN_URL_SCHEME main=true nobody" \
    "followed to new" "back at links" "window \"new\" SITE/new" "window closed true" \
    "history size>3=true current=links next=new back=true,false forward=true" "restored .* size=true" "cleared back=false" \
    "long content=true up=false down=true" "page at (399|400) view at (399|400) up=true" "view follows to 70[01]" "found 2 done=true" \
    "as high as the page: 123" "no scripts: \"quiet" "error -1 net::ERR_CLEARTEXT_NOT_PERMITTED main=true http" \
    "error -6 net::ERR_CONNECTION_REFUSED main=true http" "session cookies: s=1; k=2 -> k=2 true"; do
  grep -qE "\[web\] $want" "$log/web.log" || fail "web: $want" web
done
echo "ok   web checks"
# An app and its pages talk: ports, and what androidx.webkit looks for in the WebView package.
ANDROPKG_TEST_SCRIPT="wait 9000; exit" run webmessages "\\[webmsg\\] done" $(apk webmessages)
for want in "given: IllegalStateException Port is already closed or transferred; IllegalStateException Port is already transferred; IllegalStateException Port is already closed or transferred; IllegalStateException Port is already started; IllegalStateException Source port cannot be transferred" \
    "port: hello anyone origin=[] ports=1 same=true ports=null main=true" "port: page: before 6" \
    "port: page: Привет 👋 \"q\" \\ | end 21" "port: take this same=true ports=1" "second port: yours: for you" \
    "port: through your port" "without ports: \"this origin -1\"" "closed: IllegalStateException Port is already closed or transferred; again: nothing" \
    "app: early on ports" "app: from it: in the port" "features: true true true false" "converted: true" \
    "compat of a port: from the framework's" "compat port: hello compat" "compat port: bytes:é bytes back" "bytes in the page: \"bytes5\"" \
    "the first page: through yours: a page's port" "rules: IllegalArgumentException allowedOriginRules https:// is invalid;" \
    "listener: threw TypeError origin=https://main.test main=true" "listener: from main.test origin=https://main.test main=true ports=1" \
    "listener: twice origin=https://main.test" "listener: bytes:bytes origin=https://main.test" "listener: port heard a word origin=https://main.test" \
    "listener: from in.example.com origin=https://in.example.com main=false ports=1" "listener: heard one origin=https://in.example.com main=false" \
    "a reply for each frame: true" "title: object,undefined,for all0," "then: undefined,undefined,,"; do
  grep -qF "$want" "$log/webmessages.log" || fail "webmessages: $want" webmessages
done
grep -qE "too late|listener:.*else.test|is not there|a page that is gone" "$log/webmessages.log" && fail "webmessages: something that should not be" webmessages
echo "ok   webmessages checks"
# What the app draws over a page (the page is seen where the picture is "clear"), whose touches are whose.
ANDROPKG_TEST_LAYERS=1 ANDROPKG_TEST_SCRIPT="wait 4000; pixel 450,900; pixel 650,1350; pixel 250,1350; web 450,300; tap 450,300; \
wait 700; web 250,1350; tap 250,1350; wait 500; web 450,900; hold 450,900; wait 400; web 650,1350; tap 650,1350; wait 1200; \
pixel 450,400; pixel 450,1000; web 450,301; tap 450,300; wait 900; pixel 450,901; web off; tap 450,300; wait 1500; pixel 450,902; \
wait 1500; pixel 450,903; wait 2500; pixel 450,904; web 450,1200; swipe 450,1500,450,600" \
  run web-layers "\[web\] layers done" $(apk web)
for want in "450,900 = 000000 clear" "650,1350 = 0000ff$" "250,1350 = 008000 translucent" "450,300 is the page's" \
    "hit 7 https://layers.test/link" "250,1350 is the page's" "quiet view touched" "long click 0" "650,1350 is the app's" \
    "dialog shown" "450,400 = 000000 translucent" "450,1000 = 00ff00$" "450,301 is the app's" "dialog gone" "450,901 = 000000 clear" \
    "link https://layers.test/link" "translucent over a colour" "450,902 = 000000 clear" "translucent over a view" \
    "450,903 = ffff00$" "picture ffff0000" "450,904 = 000000 clear" "450,1200 is the page's" "the list scrolls"; do
  grep -qE "$want" "$log/web-layers.log" || fail "web layers: $want" web-layers
done
[ "$(grep -c "touches kept from the page" "$log/web-layers.log")" = 3 ] || fail "web layers: touches kept from the page" web-layers
echo "ok   web layers checks"
# Multi-touch: a two-finger pinch (POINTER_DOWN/UP, moves with both fingers, ScaleGestureDetector).
ANDROPKG_TEST_SCRIPT="wait 1500; pinch 540,1200,200,700; wait 500; glide 540,2000,540,500,900; wait 500; glide 540,500,540,2000,900; wait 500; exit" \
  run touch "TouchTest.*pointers=2 pointerDown=1 pointerUp=1 twoFingerMoves=true zoomed=true" \
  "-Dandropkg.phone=locales=en-US zone=GMT hz=120/120" $(apk touch)
# (The first shows how late touches come; from then on a finger's way is even.)
grep "glide: " "$log/touch.log" | tail -1 | grep -q "frames>30=true even=true" || fail "touch: a finger that glides moves unevenly" touch
# A display of 120 Hz (ProMotion), as apps see it and as frames come: the window, then a surface wants less;
# low power mode and back.
ANDROPKG_TEST_SCRIPT="wait 7500; phone hz=60/120; wait 1500; phone hz=120/120; wait 1200; exit" \
  run refresh "\[refresh\] ready" "-Dandropkg.phone=locales=en-US zone=GMT hz=120/120" $(apk refresh)
for want in "at first: 120 frames, display 120 mode 2 of 1=60 2=120" "window wants 60: 60 frames, display 60 mode 1 of 1=60 2=120" \
    "window wants mode 2: 120 frames, display 120 mode 2" "window wants mode 1: 60 frames, display 60 mode 1" \
    "window wants nothing: 120 frames" "surface wants 60: 60 frames, display 120" "a film of 24: 120 frames" \
    "surface wants 30: 30 frames" "surface wants nothing: 120 frames" "told 5: 60 frames, display 60 mode 1" \
    "told 6: 120 frames, display 120 mode 2"; do
  grep -qF "$want" "$log/refresh.log" || fail "refresh: $want" refresh
done
echo "ok   refresh checks"

# GPU memory: a window redrawn as fast as it can (no video) must not grow the Metal allocation
# (autoreleased Metal objects on ART threads once leaked a display-sized texture per frame).
ANDROPKG_LOG_MEMORY=1 ANDROPKG_TEST_SCRIPT="wait 6000; exit" run gpu-memory "test: script done" \
  -Dandropkg.video.soak=anim $(apk video)
first=$(grep -m1 -oE "device [0-9]+ MB" "$log/gpu-memory.log" | grep -oE "[0-9]+")
last=$(grep -oE "device [0-9]+ MB" "$log/gpu-memory.log" | tail -1 | grep -oE "[0-9]+")
[ -n "$first" ] && [ -n "$last" ] && [ $((last - first)) -lt 64 ] || fail "gpu-memory: Metal allocation grew ${first} -> ${last} MB" gpu-memory
echo "ok   gpu memory (${first} -> ${last} MB)"
# Verification cache: a launch records the classes it verified into vdex files (dalvik-cache);
# the next launch uses them. The APK is in a read-only directory, as in an iOS app bundle
# (OatFileAssistant then also looks for an oat file next to the cached vdex).
ro="$root/build/test-readonly"; [ -d "$ro" ] && chmod -R u+w "$ro"; rm -rf "$ro"; mkdir -p "$ro"
cp "$root/build/apps/hello.apk" "$ro/"; chmod a-w "$ro"
rm -f "$root"/build/android-root/data/dalvik-cache/arm64/*test-readonly*
roapk() { echo -Xhidden-api-policy:disabled -cp build/services/services.dex dev.andropkg.system.AndroPkgSystem \
  "$ro/hello.apk" "$root/build/android-root/data/app/hello"; }
ANDROPKG_VDEX_CACHE=1 ANDROPKG_VDEX_DELAY_MS=200 ANDROPKG_TEST_SCRIPT="wait 4000; exit" run vdex-write \
  "verification cache .*test-readonly@hello.apk@classes.vdex" $(roapk)
ANDROPKG_VDEX_CACHE=1 ANDROPKG_TEST_SCRIPT="exit" run vdex-read "test: script done" -verbose:oat $(roapk)
grep -qE "Successfully loaded .*test-readonly@hello.apk@classes.vdex" "$log/vdex-read.log" || fail "vdex-read: cache not used" vdex-read
echo "ok   verification cache used"
# Then textures off screen: GLUtils, ETC1, and SurfaceTexture (a canvas, a video) as external ones.
ANDROPKG_TEST_SCRIPT="wait 5000; pixel 540,1200; pixel 30,1200" run glsurface "test: script done" $(apk glsurface)
for want in "\[glsv\] center=ff00ff error=0" "\[glsv\] fps=(5[5-9]|6[0-5])" "test: pixel 540,1200 = ff00ff" \
    "test: pixel 30,1200 = 00ff00" "\[gltex\] no context: Unable to update" \
    "\[gltex\] bitmap ARGB_8888 RGBW part=RGYW format=true" "\[gltex\] bitmap RGB_565 RGBW part=RGYW format=true" \
    "\[gltex\] etc1 bytes=320 close=true header=true 30x18" \
    "\[gltex\] canvas 100x60 RGBW 2d=YYYY again=RGBW upside down=WBGR bound=true" "\[gltex\] uniform external=true" \
    "\[gltex\] deleted=true" "\[gltex\] attached MMMM" "\[gltex\] rendered RGBW at 12345678" \
    "\[gltex\] video frames=30 timestamps=30 yellow=30" \
    "\[gltex\] done error=0"; do
  grep -qE "$want" "$log/glsurface.log" || fail "glsurface: $want" glsurface
done
echo "ok   glsurface checks"
# Pictures shared by Java, native code and OpenGL: HardwareBuffer (planes, sockets, bitmaps), ImageReader
# and ImageWriter, HardwareBufferRenderer, EGL images, OpenGL frames with alpha in readers and views, and
# copies of the screen (PixelCopy, TextureView.getBitmap). ES 3 and ETC1 only on iOS.
scripts/prepare-native-libs.sh build/apps/frames.apk build/android-root/data/app/frames/lib macos >/dev/null
ANDROPKG_GLES2_ONLY=1 ANDROPKG_TEST_SCRIPT="wait 5000; pixel 100,560; pixel 100,660; pixel 320,560; pixel 320,660; pixel 540,560; pixel 540,660; exit" \
  run frames "test: script done" $(apk frames)
for want in "native buffers: allocated=1 stride=1 fill=0 pixel=302010ff info=0:4:1 socket=0:0 same=1 pixel=302010ff kept=302010ff packets=5:5:hello:5:0 descriptor=x yuv=3 strides=1:1:2 chroma=1 blob=ok empty=1 supported=1" \
    "java buffer: 64x48 format=1 layers=1 usage=true pixel=ff336699 parcel=ff336699 id=true closed=true kept=ff336699 supported=true" \
    "bitmap of a buffer: ARGB_8888 40x30 ffaa5511 same=true drawn=ffaa5511 native=0 aa5511ff" \
    "buffer of a bitmap: 20x10 ff0a141e" "reader: 80x60 ff112233 bitmap ff112233 private ff445566 planes=0" \
    "writer: format=0 max=2 50/100/150@1000 100/100/150@2000 150/100/150@3000 rgba 16x16 11223344" \
    "camera to encoder: taken ff908070" "writer released true" "renderer: status=0 fence=true true ff101010 ffee2211" \
    "es2: es=2 asked=2 npot=1:cc6633ff gray=808080ff bgra=1:cc6633ff vao=1 derivatives=1 error=0" \
    "images 2: egl=111 gl=1 fbo=1 cleared=0000ffff sampled=cc8844ff external=cc8844ff yuv=1 error=0 unbound=502 destroyed=11" \
    "gl to a reader: 60x40 swapped=1 error=0 ff0000ff 80800000" "gl to views: 200x200 swapped=1 error=0 fps=" \
    "gl in a texture view: ffff0000 800000ff" "texture view: 200x100 ffff0000 ff0000ff small ffff0000 ff0000ff" \
    "copy of the window: 0 ff20a040" "copy of a surface: 0 ffff00ff ff00ffff" "copy of a gl view: 0 ffff0000 ff000080" \
    "copy of a part: 0 " "\[frames\] done"; do
  grep -qF "$(echo "$want" | sed 's/\\//g')" "$log/frames.log" || fail "frames: $want" frames
done
for want in "100,560 = ff0000" "100,660 = 000080" "320,560 = ff0000" "320,660 = 7f7f80" "540,560 = ff0000" "540,660 = 7f7f80"; do
  grep -q "test: pixel $want" "$log/frames.log" || fail "frames: pixel $want" frames
done
grep -q "unimplemented NDK function" "$log/frames.log" && fail "frames: unimplemented function called" frames
echo "ok   frames checks"
# The NDK's media library: a film (its frames get brighter, the top quarter is white, turned by 90
# degrees) encoded, written, read and decoded with buffers, surfaces and callbacks.
scripts/prepare-native-libs.sh build/apps/ndkmedia.apk build/android-root/data/app/ndkmedia/lib macos >/dev/null
ANDROPKG_TEST_SCRIPT="wait 9000; exit" run ndkmedia "test: script done" $(apk ndkmedia)
for want in "; all=1 -5 1099511627776 1.5 2.25 7 hello abc 1,2,3,4 wrong type=0 missing=0 cleared=[]" \
    "encode: named=1 configure=0 input=21:320x240 start=0 samples=30 end=1 track=0 of 1 video/avc stop=0,0 delete=0,0 written=1" \
    "video/avc 320x240 rotation=90 duration=10 csd=1 file=video/mp4 none=1 select=0 first=0:1:0 size=1 sync=1 samples=30 after=-1,-1 seek=0 again=30 delete=0 custom=0:30 closed=1 path=0 missing=-10007" \
    "decode: buffers=30 right=30 reader=0 surface=30 images=30 right=30 planes=3" "uv=1,1" "thread=1 rendered=1" \
    "play: frames=30 rendered=30" "view: 240x320 right=true left=false top=false bottom=false" \
    "images: bad=-10004 32x24 format=1 max=2 empty=-30001 next=0 fence=-1 second=0 third=-30002 pixels=ff0000ff,ff00ff00" \
    "latest=0:ff445566 buffer=32x24:1 private=-10002" "done=1 all=1 loud=1 1:44100 formats=1 errors=0 delete=0" \
    "samples=5 config=1 end=1 persistent=0 window=320x240 parameters=0 signal=0 samples=5 config=1 end=1" \
    "wrong: codec=1 type=1 early=1,1 drm=0,0 crypto=2:1:1:40 muxer=1" "[ndkmedia] done"; do
  grep -qF "$want" "$log/ndkmedia.log" || fail "ndkmedia: $want" ndkmedia
done
grep -q "unimplemented NDK function" "$log/ndkmedia.log" && fail "ndkmedia: unimplemented function called" ndkmedia
echo "ok   ndkmedia checks"
# The NDK's cameras on the test camera: preview (upright on the view, as the sensor sees it in YUV), a
# photo, bursts, what is aborted, sessions that replace each other, a camera taken over.
scripts/prepare-native-libs.sh build/apps/ndkcamera.apk build/android-root/data/app/ndkcamera/lib macos >/dev/null
ANDROPKG_TEST_CAMERA=ask ANDROPKG_TEST_SCRIPT="wait 9000; exit" run ndkcamera "test: script done" $(apk ndkcamera)
for want in "list: 0 n=2 [0: 0 facing=1 orientation=90 jpeg=1,4032x3024 yuv=15,1920x1440] tags=1,1 missing=-10004 copy=90 logical=0,0 [1: 0 facing=0 orientation=270" \
    "unknown=-10001,1 available=2" "java: orientation=90 jpeg=1 null" "denied: -10013 null=1" \
    "open: 0 id=0 unavailable=1 unknown=-10001 second=-10010" \
    "requests: 0 intent=2 manual=-10001 set=0,0,0 type=-10001 tag=-10001 copy=90,2.0,1 tags=1 removed=-10004" \
    "preview: 0 supported=0 device=1 ready=1 repeating=0,0 started=1 completed=1 wrong=0 af=4 focal=1 context=1 active=1 yuv=1,RGBW" \
    "view: WRGB" "photo: 0 completed=1 ended=1 same=1 frame=1 format=100 planes=1 jpeg=1 goes on=1 stop=0 ended=1 ready=1 quiet=1" \
    "jpeg: 1920x1440 RGBW" \
    "sessions: prepared=0,1 burst=0,3 ended=1 abort=0 all=60 failed=1 ended=1 wrong=0 next=1 untargeted=-10001 stranger=-10001 new=0 closed=1 old=-10007 draws=0,1,0 ended=1 closed=2" \
    "taken: 0 disconnected=1 errors=0 session=-10002 close=0 again=0 runs=1 closed=0 quiet=1 after=-10007" \
    "close: available=1 open=0 unregistered=1" "[ndkcam] done"; do
  grep -qF "$want" "$log/ndkcamera.log" || fail "ndkcamera: $want" ndkcamera
done
grep -q "unimplemented NDK function" "$log/ndkcamera.log" && fail "ndkcamera: unimplemented function called" ndkcamera
echo "ok   ndkcamera checks"
# An app's own layers (SurfaceControl, the NDK's ASurfaceControl): buffers, places, order, what is let go
# of, callbacks, times to come; and windows that come and go, which leave no memory behind.
scripts/prepare-native-libs.sh build/apps/layers.apk build/android-root/data/app/layers/lib macos >/dev/null
looks="100,60=(2020a0|1f1fa0) 100,140=404040 300,60=ff0000 300,140=00ff00 450,100=00ff00 560,100=ff0000 700,60=ffff00 700,140=0000ff
  840,40=ffff00 900,100=0000ff 960,100=404040 100,300=ff0000 300,260=00ff00 300,340=404040 440,260=00ff00 480,260=ff0000
  540,240=00ff00 540,280=ff0000 500,350=ffff00 700,300=0000ff 900,300=00ff00 100,500=00ffff 200,1200=0000ff"
pixels=""
for at in $looks; do pixels="$pixels pixel ${at%=*};"; done
for how in layers layers-cpu; do
  if [ $how = layers-cpu ]; then export ANDROPKG_NO_GPU=1; fi
  ANDROPKG_LOG_MEMORY=1 ANDROPKG_TEST_SCRIPT="wait 3000;$pixels tap 540,1800; wait 9000; exit" run $how "\[layers\] done" $(apk layers)
  unset ANDROPKG_NO_GPU
  for want in "view at 0,0 1000x1000" "canvas: 160x160 valid=true true" "buffer: committed=true" "released: 0 1" \
      "transactions: valid=false true" "native: committed=1 completed=1 controls=5 known=1 latched=1 again=1" \
      "later: waits=1 in time=1 early=0 both=2 in turn=1" "from java: 1" "on draw: true" "window: true"; do
    grep -qF "$want" "$log/$how.log" || fail "$how: $want" $how
  done
  for at in $looks; do
    grep -qE "pixel ${at%=*} = ${at#*=}" "$log/$how.log" || fail "$how: pixel $at" $how
  done
  grep -q "unimplemented NDK function" "$log/$how.log" && fail "$how: unimplemented function called" $how
done
last=$(grep -oE "device [0-9]+ MB" "$log/layers.log" | tail -1 | grep -oE "[0-9]+")
[ -n "$last" ] && [ "$last" -lt 200 ] || fail "layers: closed windows keep GPU memory ($last MB)" layers
echo "ok   layers checks ($last MB)"
# Host lifecycle: iOS background/foreground pauses+stops and restarts+resumes the activity.
ANDROPKG_TEST_BACKGROUND=1 run background "HelloTest.*onRestart" $(apk hello)
