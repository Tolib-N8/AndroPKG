#!/bin/sh
# Copies the files the runtime needs into <out>/android-root (real files, for an app bundle):
# the full Android 14 BOOTCLASSPATH at its device paths (+ bootclasspath.txt), framework-res,
# ICU + tzdata, CA roots, and the test dex files.
#   scripts/stage-android-root.sh <out-dir>
# With machine code of the framework (scripts/aot-boot.sh, kept in build/aot/), the services and the
# apps (scripts/aot-app.sh), unless ANDROPKG_NO_AOT=1. It is signed with the first Apple Development
# identity, or with none (ANDROPKG_ADHOC=1), for tools that sign everything themselves.
# ANDROPKG_PLATFORM=ios-sim: for the simulator.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
pb="$root/prebuilts/out/android-14"
out="$1/android-root"
platform=${ANDROPKG_PLATFORM:-ios}
code="$root/build/aot/$platform-root"
[ -n "${ANDROPKG_NO_AOT:-}" ] || "$root/scripts/aot-boot.sh" --if-changed --platform "$platform" --sign - -o "$code"
rm -rf "$out"
mkdir -p "$out/apex/com.android.i18n/etc/icu" "$out/apex/com.android.tzdata/etc" "$out/test" \
         "$out/system/framework"
while read -r dev; do
  [ -n "$dev" ] || continue
  mkdir -p "$out$(dirname "$dev")"
  cp "$pb/bootclasspath/$(basename "$dev")" "$out$dev"
  # Preverified classes (scripts/preverify.sh boot): <dir>/oat/arm64/<jar>.vdex. (boot.vdex has them, too.)
  v="$root/build/android-root$(dirname "$dev")/oat/arm64/$(basename "$dev" .jar).vdex"
  if [ -n "${ANDROPKG_NO_AOT:-}" ] && [ -z "${ANDROPKG_NO_PREVERIFY:-}" ] && [ -f "$v" ]; then
    mkdir -p "$out$(dirname "$dev")/oat/arm64"; cp "$v" "$out$(dirname "$dev")/oat/arm64/"
  fi
done < "$pb/bootclasspath.txt"
cp "$pb/bootclasspath.txt" "$out/bootclasspath.txt"
if [ -z "${ANDROPKG_NO_AOT:-}" ]; then
  mkdir -p "$out/system/framework/oat/arm64"
  cp "$code"/system/framework/oat/arm64/boot.*dex "$out/system/framework/oat/arm64/"
fi
# The boot image: the framework's classes, ready to use (ANDROPKG_NO_IMAGE=1: without it).
if [ -z "${ANDROPKG_NO_IMAGE:-}" ]; then
  "$root/scripts/boot-image.sh" --if-changed
  mkdir -p "$out/system/framework/arm64"
  cp -c "$root/build/android-root/system/framework/arm64/boot.art" "$out/system/framework/arm64/"
fi
cp "$pb/framework-res.apk" "$out/system/framework/"
cp "$pb/build.prop" "$out/system/build.prop"
mkdir -p "$out/system/etc" "$out/system/fonts"
cp "$pb/fonts.xml" "$out/system/etc/fonts.xml"
rsync -a --delete "$pb/fonts/" "$out/system/fonts/"
mkdir -p "$out/system/usr/keychars" "$out/data"
cp "$root/third_party/aosp/frameworks/base/data/keyboards/Virtual.kcm" "$out/system/usr/keychars/"
python3 "$root/tools/system_sounds.py" "$out/system/media/audio"
cp "$pb/apex-etc/com.android.i18n/icu/"*.dat "$out/apex/com.android.i18n/etc/icu/"
cp -R "$pb/apex-etc/com.android.tzdata/." "$out/apex/com.android.tzdata/etc/"
[ -d "$pb/cacerts" ] || "$root/prebuilts/make-cacerts.sh" >/dev/null
mkdir -p "$out/apex/com.android.conscrypt"
cp -R "$pb/cacerts" "$out/apex/com.android.conscrypt/cacerts"
cp "$root/build/services/services.dex" "$out/system/framework/andropkg-services.dex"
# compile <file> <dir> [name]: its machine code, into <dir>/oat/arm64
compile() {
  [ -z "${ANDROPKG_NO_AOT:-}" ] || return 0
  n=${3:-$(basename "$1")}
  "$root/scripts/aot-app.sh" "$1" "$2" --as "$n" --platform "$platform" --sign - || {
    echo "$n: could not be compiled, it will be interpreted" >&2; rm -f "$2/oat/arm64/${n%.*}.odex"; }
}
compile "$root/build/services/services.dex" "$out/system/framework" andropkg-services.dex
"$root/scripts/start-files.sh" "$out"
# ANDROPKG_STAGE_ONLY=<name>: only that app (an IPA of one app, scripts/convert-ipa.sh; the
# runner's --apk). ANDROPKG_STAGE_ONLY=- : no apps (the runner's plain-Java tests). Unset: all.
# The apps of an earlier staging are removed: the iPhone gets what is asked for, nothing more.
only="${ANDROPKG_STAGE_ONLY:-}"
rm -rf "$out/test" "$out/native"
mkdir -p "$out/test"
for a in "$root"/build/apps/*.apk "$root"/build/apps-ext/*.apk; do
  [ -f "$a" ] || continue
  [ -z "$only" ] || [ "$(basename "$a" .apk)" = "$only" ] || continue
  cp "$a" "$out/test/"
  v="$(dirname "$a")/oat/arm64/$(basename "$a" .apk).vdex"  # (scripts/preverify.sh <apk>)
  if [ -z "${ANDROPKG_NO_PREVERIFY:-}" ] && [ -f "$v" ]; then mkdir -p "$out/test/oat/arm64"; cp "$v" "$out/test/oat/arm64/"; fi
  compile "$a" "$out/test"
done
# Split packages (scripts/unpack-bundle.sh): directories with a base.apk.
for d in "$root"/build/apps-ext/*/; do
  [ -f "$d/base.apk" ] || continue
  [ -z "$only" ] || [ "$(basename "$d")" = "$only" ] || continue
  n=$(basename "$d"); rm -rf "$out/test/$n"; mkdir -p "$out/test/$n"; cp "$d"*.apk "$out/test/$n/"
  if [ -z "${ANDROPKG_NO_PREVERIFY:-}" ] && [ -d "$d/oat" ]; then cp -R "$d/oat" "$out/test/$n/"; fi
  compile "$d/base.apk" "$out/test/$n"
done
for t in "$root"/build/tests/*/classes.dex; do
  [ -z "$only" ] || [ "$only" = - ] || break
  n=$(basename "$(dirname "$t")").dex
  cp "$t" "$out/test/$n"
  compile "$t" "$out/test" "$n"
done
if [ -z "${ANDROPKG_NO_AOT:-}" ] && [ "$platform" = ios ] && [ -z "${ANDROPKG_ADHOC:-}" ]; then
  identity=$(security find-identity -v -p codesigning | sed -n 's/.*"\(Apple Development[^"]*\)".*/\1/p' | head -1)
  # (Xcode makes one with the first build. Without it, iOS refuses the code and the app is interpreted.)
  if [ -z "$identity" ]; then echo "no Apple Development identity yet: this build runs without machine code" >&2
  else find "$out" -name '*.odex' -exec codesign --force --timestamp=none --sign "$identity" {} + 2>/dev/null; fi
fi
du -sh "$out"
