#!/bin/sh
# Compiles the Android boot class path (the Java library and the framework) ahead of time.
#   scripts/aot-boot.sh [--platform macos|ios|ios-sim] [--sign <identity>] [-o <dir>] [jar name...]
# Without -o, the machine code goes next to the jars of build/android-root, where
# scripts/run-dalvikvm-mac.sh finds it (ANDROPKG_BCP=full); with it, into the same tree under <dir>.
# All jars belong together: code of one is inlined into others. ANDROPKG_NO_AOT=1 turns them off.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
fs="$root/build/android-root"
out="$fs" platform=macos identity=
while [ $# -gt 0 ]; do
  case "$1" in
    -o) out=$2; shift 2 ;;
    --platform) platform=$2; shift 2 ;;
    --sign) identity=$2; shift 2 ;;
    -*) echo "unknown option $1"; exit 2 ;;
    *) break ;;
  esac
done
while read -r jar; do
  [ -n "$jar" ] || continue
  name=$(basename "$jar" .jar)
  if [ $# -gt 0 ]; then case " $* " in *" $name "*) ;; *) continue ;; esac; fi
  ANDROPKG_BCP=full "$root/scripts/aot-compile.sh" -o "$out$(dirname "$jar")/oat/arm64" --platform "$platform" \
    ${identity:+--sign "$identity"} --location "$fs$jar" "$fs$jar"
done < "$root/prebuilts/out/android-14/bootclasspath.txt"
