#!/bin/sh
# Makes the boot image: Android's framework as it is after it was loaded. Classes, their fields and
# methods, strings and the objects their initializers made, at the addresses they will have, so that an
# app's start maps one file instead of making them all from the jars.
#   scripts/boot-image.sh [--if-changed]
# It goes to build/android-root/system/framework/arm64/boot.art, where the Mac's runtime finds it
# (ANDROPKG_BCP=full); scripts/stage-android-root.sh copies it into the app: it is the same for both.
# ANDROPKG_NO_IMAGE=1 at run time: start without it.
#
# Unlike Android's, it holds no machine code: iOS runs that from signed libraries only, those of
# scripts/aot-boot.sh. The last step writes into the image where in them each method is.
# --if-changed: only if the jars, the class list, the machine code or the runtime are newer.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
fs="$root/build/android-root"
bin="$root/build/runtime-macos"
image="$fs/system/framework/arm64/boot.art"
work="$root/build/aot/boot-image"
classes="$root/runtime/aot/classes.txt"
[ -x "$bin/dex2oat" ] && [ -x "$bin/profman" ] || { echo "no dex2oat: build the runtime for the Mac (build/runtime-macos)"; exit 1; }
"$root/scripts/aot-boot.sh" --if-changed
jars="$root/prebuilts/out/android-14/bootclasspath.txt"
if [ "${1:-}" = --if-changed ] && [ -f "$image" ] &&
   [ -z "$(find "$fs/aot-boot.stamp" "$bin/dex2oat" "$bin/libart.dylib" "$classes" "$0" -type f -newer "$image" | head -1)" ]; then
  exit 0
fi
mkdir -p "$work" "$(dirname "$image")"
rm -f "$image" "$work"/boot.*
set --
while read -r jar; do [ -z "$jar" ] || set -- "$@" --apk="$fs$jar" --dex-location="$fs$jar"; done < "$jars"
# The classes: those of the methods that are compiled, and what else apps load at their start.
cat "$root/build/aot/profiles/methods.txt" "$classes" | grep -v '^#' >"$work/list.txt"
"$bin/profman" --create-profile-from="$work/list.txt" "$@" --output-profile-type=boot \
  --reference-profile-file="$work/boot.prof" 2>"$work/log" || { echo "profman failed (log: $work/log)"; exit 1; }
set --
# (With the paths on Android: the image keeps them, and on an iPhone the jars are not where they are here.)
locations=
while read -r jar; do
  [ -n "$jar" ] || continue
  set -- "$@" --dex-file="$fs$jar" --dex-location="$jar"
  locations="$locations:$jar"
done < "$jars"
set -- "$@" --runtime-arg "-Xbootclasspath-locations$locations"
# The address: in the reference arena (runtime/compat/include/andropkg/ref_arena.h), below the heap.
ANDROPKG_BCP=full ANDROPKG_DEX2OAT=1 "$root/scripts/run-dalvikvm-mac.sh" "$@" --base=0x7005000000 \
  --image="$work/boot.art" --oat-file="$work/boot.oat" --single-image --force-allow-oj-inlines \
  --compiler-filter=verify --profile-file="$work/boot.prof" --no-watch-dog --no-generate-mini-debug-info \
  --avoid-storing-invocation >>"$work/log" 2>&1 || { echo "dex2oat failed (log: $work/log)"; tail -5 "$work/log" | cut -c1-300; exit 1; }
rm -f "$work/boot.oat" "$work/boot.vdex"
mv "$work/boot.art" "$image"
# (The runtime starts with the image, writes it with the methods' code, and ends.)
ANDROPKG_BCP=full ANDROPKG_BAKE_IMAGE="$work/boot.art" "$root/scripts/run-dalvikvm-mac.sh" none >>"$work/log" 2>&1 || true
[ -s "$work/boot.art" ] || { rm -f "$image"; echo "the image does not start (log: $work/log)"; tail -5 "$work/log" | cut -c1-300; exit 1; }
mv "$work/boot.art" "$image"
echo "$image: $(($(wc -c <"$image") / 1024)) KB"
