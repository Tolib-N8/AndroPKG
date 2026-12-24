#!/bin/sh
# Renews runtime/aot/methods.txt: the methods of the Android boot class path that our test apps run
# and that Android's own boot image profiles leave out. scripts/aot-boot.sh compiles both.
#   scripts/aot-profile.sh             runs scripts/test-mac.sh interpreted and records (15 minutes)
#   scripts/aot-profile.sh <file>...   adds the methods of files recorded with ANDROPKG_METHOD_PROFILE
#                                      (any app, run with ANDROPKG_NO_AOT=1) to the list
set -eu
root=$(cd "$(dirname "$0")/.." && pwd); cd "$root"
work="$root/build/aot/profiles"; mkdir -p "$work" runtime/aot
list=runtime/aot/methods.txt
if [ $# -eq 0 ]; then
  raw="$work/run.txt"; rm -f "$raw"
  ANDROPKG_METHOD_PROFILE="$raw" ANDROPKG_NO_AOT=1 scripts/test-mac.sh
  set -- "$raw"
  : >"$work/before.txt"
else
  grep -vE '^#' "$list" >"$work/before.txt" || true
fi
aosp=third_party/aosp
# (class initializers run once: dex2oat leaves them to the interpreter)
cat "$work/before.txt" "$@" | grep -v -e '-><clinit>' -e '^HLdev/andropkg/' | sort -u >"$work/candidates.txt"
cat $aosp/frameworks/base/config/boot-image-profile.txt $aosp/frameworks/base/config/boot-image-profile-extra.txt \
    $aosp/art/build/boot/boot-image-profile.txt | grep -E '^[SP]*H.*->' | sed -E 's/^[HSP]*/H/; s/\+.*//' | sort -u >"$work/aosp.txt"
comm -23 "$work/candidates.txt" "$work/aosp.txt" >"$work/new.txt"
# Only what the boot class path has (the tests ran methods of their apps, too).
while read -r jar; do
  [ -n "$jar" ] || continue
  fs="$root/build/android-root"; prof="$work/check.prof"; rm -f "$prof"
  build/runtime-macos/profman --create-profile-from="$work/new.txt" --apk="$fs$jar" --dex-location="$fs$jar" \
    --reference-profile-file="$prof" 2>/dev/null
  build/runtime-macos/profman --dump-classes-and-methods --profile-file="$prof" --apk="$fs$jar" --dex-location="$fs$jar" 2>/dev/null |
    grep '^H' || true
done <prebuilts/out/android-14/bootclasspath.txt | sort -u >"$work/found.txt"
{
  echo "# Methods of the boot class path that andropkg's test apps run, without those of Android's own"
  echo "# profiles. Made by scripts/aot-profile.sh; scripts/aot-boot.sh compiles them."
  cat "$work/found.txt"
} >"$list"
echo "$list: $(wc -l <"$work/found.txt" | tr -d ' ') methods"
