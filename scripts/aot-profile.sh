#!/bin/sh
# Renews runtime/aot/methods.txt: the methods of the Android boot class path that our test apps run
# and that Android's own boot image profiles leave out. scripts/aot-boot.sh compiles both.
#   scripts/aot-profile.sh             runs scripts/test-mac.sh interpreted and records (15 minutes)
#   scripts/aot-profile.sh <file>...   adds the methods of files recorded with ANDROPKG_METHOD_PROFILE
#                                      (any app, run with ANDROPKG_NO_AOT=1) to the list
#   scripts/aot-profile.sh --classes <log>...   renews runtime/aot/classes.txt: the classes of the boot
#                                      class path that at least two apps load and that the methods of
#                                      the lists don't bring along. For the boot image
#                                      (scripts/boot-image.sh). The logs: of apps run with
#                                      -verbose:class (on the iPhone: ANDROPKG_VM_OPTIONS) and
#                                      ANDROPKG_NO_IMAGE=1.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd); cd "$root"
work="$root/build/aot/profiles"; mkdir -p "$work" runtime/aot
if [ "${1:-}" = --classes ]; then
  shift; [ $# -ge 2 ] || { echo "needs the logs of at least two apps"; exit 2; }
  aosp=third_party/aosp list=runtime/aot/classes.txt
  # (Arrays and proxies are made as they are needed. The holders exist for not being in an image.)
  for log in "$@"; do
    grep -a 'Loaded class L' "$log" | grep -a '/\(apex\|system\)/.*\.jar' | sed -E 's/.*Loaded class (L[^;]*;).*/\1/' |
      grep -vE '^L\$Proxy|NoImagePreloadHolder;' | sort -u
  done | sort | uniq -d >"$work/loaded.txt"
  cat $aosp/frameworks/base/config/boot-image-profile.txt $aosp/frameworks/base/config/boot-image-profile-extra.txt \
      $aosp/art/build/boot/boot-image-profile.txt runtime/aot/methods.txt | grep '^[HSP]*L' | sed -E 's/^[HSP]*L/L/; s/->.*//' |
    sort -u >"$work/listed.txt"
  {
    echo "# Classes of the boot class path that apps load at their start, without those that the lists of"
    echo "# methods name. Made by scripts/aot-profile.sh --classes, for scripts/boot-image.sh."
    comm -23 "$work/loaded.txt" "$work/listed.txt"
  } >"$list"
  echo "$list: $(grep -c '^L' "$list") classes"
  exit 0
fi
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
