#!/bin/sh
# Builds andropkg's Java parts and test APKs (needs JDK 17+ and Android SDK build-tools 36).
#   build/services/services.dex          andropkg in-process system services
#   build/apps/<name>.apk                tests/apps/<name>
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
J=${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}
BT=${ANDROID_BUILD_TOOLS:-$HOME/Library/Android/sdk/build-tools/36.0.0}
SDK=${ANDROID_PLATFORM_JAR:-$HOME/Library/Android/sdk/platforms/android-37.0/android.jar}
d8() { JAVA_HOME=$J "$BT/d8" --min-api 34 --lib "$SDK" "$@"; }
javac() { "$J/bin/javac" --release 8 -nowarn -Xlint:-options "$@"; }

out="$root/build/services"; rm -rf "$out"; mkdir -p "$out/classes" "$out/stubs"
javac -cp "$SDK" -d "$out/stubs" $(find "$root/services/stubs" -name '*.java')  # (not in the dex)
javac -cp "$out/stubs:$SDK" -d "$out/classes" $(find "$root/services/src" -name '*.java')
d8 --output "$out" $(find "$out/classes" -name '*.class')
mv "$out/classes.dex" "$out/services.dex"

NDK=${ANDROID_NDK:-$(ls -d "$HOME"/Library/Android/sdk/ndk/*/ 2>/dev/null | sort | tail -1)}
NDK=${NDK%/}
NDK_BIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
NDK_SYSROOT="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/sysroot"
for app in "$root"/tests/apps/*/; do
  name=$(basename "$app"); w="$root/build/apps/$name"; rm -rf "$w"; mkdir -p "$w/classes" "$w/res"
  "$BT/aapt2" compile --dir "$app/res" -o "$w/res.zip"
  assets=""; [ -d "$app/assets" ] && assets="-A $app/assets -0 bin"  # .bin stored: openFd-able
  if [ -f "$app/inner/AndroidManifest.xml" ]; then  # an APK in the APK (no code): assets/inner.apk
    mkdir -p "$w/assets"
    "$BT/aapt2" link -I "$SDK" --manifest "$app/inner/AndroidManifest.xml" -o "$w/assets/inner.apk" \
      --min-sdk-version 24 --target-sdk-version 34
    assets="-A $w/assets"
  fi
  if [ -f "$app/assets.py" ]; then  # assets made from the SDK
    mkdir -p "$w/assets"
    python3 "$app/assets.py" "$SDK" "$w/assets"
    assets="-A $w/assets"
  fi
  "$BT/aapt2" link -I "$SDK" --manifest "$app/AndroidManifest.xml" -o "$w/base.apk" "$w/res.zip" \
    --java "$w/gen" --min-sdk-version 24 --target-sdk-version 34 $assets
  cp "$w/base.apk" "$root/build/apps/$name.apk"
  if [ -d "$app/src" ]; then  # (a NativeActivity app may have no code: android:hasCode="false")
    javac -cp "$SDK" -d "$w/classes" $(find "$app/src" "$w/gen" -name '*.java')
    d8 --output "$w" $(find "$w/classes" -name '*.class')
    (cd "$w" && zip -q -j "$root/build/apps/$name.apk" classes.dex)
  fi
  # jni/<lib>/*.c|*.cpp -> lib/arm64-v8a/lib<lib>.so (real NDK toolchain, 16 KB pages).
  if [ -d "$app/jni" ]; then
    [ -n "$NDK" ] || { echo "build-java: $name needs the Android NDK (set ANDROID_NDK)"; exit 1; }
    mkdir -p "$w/lib/arm64-v8a"
    for lib in "$app"/jni/*/; do
      lname=$(basename "$lib")
      cxx=$(ls "$lib"*.cpp 2>/dev/null | head -1)
      cc="$NDK_BIN/aarch64-linux-android24-clang"; [ -n "$cxx" ] && cc="$NDK_BIN/aarch64-linux-android24-clang++"
      [ -f "$lib/API34" ] && cc=$(echo "$cc" | sed 's/android24/android34/')  # API34 marker: newer functions of the NDK
      kind="-shared -Wl,-soname,lib$lname.so"
      [ -f "$lib/EXECUTABLE" ] && kind="-pie"  # an executable the app runs (shipped as lib<x>.so)
      extra=""  # GLUE marker: an android_native_app_glue NativeActivity; GLES marker: EGL/GLES 2+
      [ -f "$lib/GLUE" ] && extra="-I$NDK/sources/android/native_app_glue $NDK/sources/android/native_app_glue/android_native_app_glue.c -u ANativeActivity_onCreate"
      [ -f "$lib/GLES" ] && extra="$extra -lEGL -lGLESv2"
      [ -f "$lib/MEDIA" ] && extra="$extra -lmediandk -lcamera2ndk"  # MEDIA marker: codecs and cameras
      page=16384; [ -f "$lib/PAGE4K" ] && page=4096  # PAGE4K marker: linked for 4 KB pages (old NDKs)
      "$cc" $kind -fPIC -O2 -fstack-protector-strong -Wl,-z,max-page-size=$page \
        -o "$w/lib/arm64-v8a/lib$lname.so" $(ls "$lib"*.c "$lib"*.cpp 2>/dev/null) $extra -llog -landroid -ljnigraphics -lOpenSLES
      [ -n "$cxx" ] && cp "$NDK_SYSROOT/usr/lib/aarch64-linux-android/libc++_shared.so" "$w/lib/arm64-v8a/"
    done
    (cd "$w" && zip -q -r "$root/build/apps/$name.apk" lib)
  fi
  if [ -f "$app/SIGNED" ]; then  # SIGNED marker: with a key made here (the others have no certificate)
    key="$root/build/test-key.jks"
    [ -f "$key" ] || "$J/bin/keytool" -genkeypair -keystore "$key" -storepass android -keypass android -alias test \
      -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=andropkg test" 2>/dev/null
    JAVA_HOME=$J PATH="$J/bin:$PATH" "$BT/apksigner" sign --ks "$key" --ks-pass pass:android --v4-signing-enabled false \
      "$root/build/apps/$name.apk"
  fi
done
ls -la "$out/services.dex" "$root"/build/apps/*.apk
