#!/bin/sh
# Compiles the Android boot class path (the Java library and the framework) ahead of time.
#   scripts/aot-boot.sh [--platform macos|ios|ios-sim] [--sign <identity>] [-o <dir>] [--all]
#                       [--if-changed] [jar name...]
# Without -o, the machine code goes next to the jars of build/android-root, where
# scripts/run-dalvikvm-mac.sh finds it (ANDROPKG_BCP=full); with it, into the same tree under <dir>.
# All jars belong together: code of one is inlined into others. ANDROPKG_NO_AOT=1 turns them off.
#
# Only the methods that apps use are compiled, as on a phone: those of Android's own boot image
# profiles, and runtime/aot/methods.txt, which our test apps ran (scripts/aot-profile.sh). The rest
# is interpreted, like jars of which little is used. --all compiles every method (146 MB).
# --if-changed: only if the jars, the lists or the compiler are newer than what is there.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
fs="$root/build/android-root"
out="$fs" platform=macos identity= all= changed=
while [ $# -gt 0 ]; do
  case "$1" in
    -o) out=$2; shift 2 ;;
    --platform) platform=$2; shift 2 ;;
    --sign) identity=$2; shift 2 ;;
    --all) all=1; shift ;;
    --if-changed) changed=1; shift ;;
    -*) echo "unknown option $1"; exit 2 ;;
    *) break ;;
  esac
done
bin="$root/build/runtime-macos"
[ -x "$bin/dex2oat" ] && [ -x "$bin/profman" ] || { echo "no dex2oat: build the runtime for the Mac (build/runtime-macos)"; exit 1; }
aosp="$root/third_party/aosp"
lists="$aosp/frameworks/base/config/boot-image-profile.txt $aosp/frameworks/base/config/boot-image-profile-extra.txt
       $aosp/art/build/boot/boot-image-profile.txt $root/runtime/aot/methods.txt"
# (preverify.sh boot removes machine code, and leaves the stamp)
stamp="$out/aot-boot.stamp"
if [ -n "$changed" ] && [ -f "$stamp" ] && [ -f "$out/system/framework/oat/arm64/framework.odex" ]; then
  # shellcheck disable=SC2086
  [ -n "$(find $lists "$bin/dex2oat" "$0" "$root/scripts/aot-compile.sh" "$root/prebuilts/out/android-14/bootclasspath" \
          -type f -newer "$stamp" | head -1)" ] || exit 0
fi
rm -f "$stamp"
work="$root/build/aot/profiles"; mkdir -p "$work"
methods="$work/methods.txt"
if [ -z "$all" ]; then
  # shellcheck disable=SC2086
  for l in $lists; do [ -f "$l" ] || { echo "missing: $l"; exit 1; }; done
  # shellcheck disable=SC2086
  cat $lists | grep -vE '^#|^$' | sort -u >"$methods"
fi
while read -r jar; do
  [ -n "$jar" ] || continue
  name=$(basename "$jar" .jar)
  if [ $# -gt 0 ]; then case " $* " in *" $name "*) ;; *) continue ;; esac; fi
  dir="$out$(dirname "$jar")/oat/arm64"
  prof="$work/$name.prof"
  if [ -z "$all" ]; then
    rm -f "$prof"
    "$root/build/runtime-macos/profman" --create-profile-from="$methods" --apk="$fs$jar" --dex-location="$fs$jar" \
      --reference-profile-file="$prof" 2>/dev/null
    hot=$("$root/build/runtime-macos/profman" --dump-classes-and-methods --profile-file="$prof" --apk="$fs$jar" \
      --dex-location="$fs$jar" 2>/dev/null | grep -c '^H') || true
    if [ "$hot" -lt 50 ]; then  # (opening a file takes longer than a few methods are worth)
      rm -f "$dir/$name.odex"
      echo "$name: left to the interpreter ($hot methods)"
      continue
    fi
  fi
  ANDROPKG_BCP=full "$root/scripts/aot-compile.sh" -o "$dir" --platform "$platform" \
    ${identity:+--sign "$identity"} --location "$fs$jar" $([ -n "$all" ] || echo "--filter speed-profile") "$fs$jar" \
    $([ -n "$all" ] || echo "--profile-file=$prof")
done < "$root/prebuilts/out/android-14/bootclasspath.txt"
[ $# -gt 0 ] || [ -n "$all" ] || touch "$stamp"
