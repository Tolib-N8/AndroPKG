#!/bin/sh
# Compiles an app ahead of time: its machine code, into <dir>/oat/arm64 (<dir>: where the APK goes).
#   scripts/aot-app.sh <apk|dex> <dir> [--as <file name>] [--platform macos|ios|ios-sim] [--sign <identity>]
# An app of up to 10 MB of dex code is compiled whole (machine code takes about three times as much).
# Of a larger one, the methods in the baseline profile of its APK are, as on a phone; without such a
# profile it stays interpreted. ANDROPKG_AOT=all: whole at any size. ANDROPKG_AOT_LIMIT=<bytes>.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
app=$1 dir=$2; shift 2
name=$(basename "$app")
[ "${1:-}" != --as ] || name=$2
size=$(wc -c <"$app")
case "$app" in *.apk)
  unzip -l "$app" classes.dex >/dev/null 2>&1 || exit 0  # (all in native code)
  size=$(unzip -l "$app" 'classes*.dex' | tail -1 | awk '{print $1}') ;;
esac
export ANDROPKG_BCP=full
if [ "$size" -le "${ANDROPKG_AOT_LIMIT:-10000000}" ] || [ "${ANDROPKG_AOT:-}" = all ]; then
  exec "$root/scripts/aot-compile.sh" -o "$dir/oat/arm64" "$@" "$app"
fi
work="$root/build/aot/profiles"; mkdir -p "$work"
prof="$work/app.prof"; rm -f "$prof"
if ! "$root/scripts/apk-profile.py" "$app" >"$work/app.txt" 2>"$work/app.log" ||
   ! "$root/build/runtime-macos/profman" --create-profile-from="$work/app.txt" --apk="$app" --dex-location="$name" \
       --reference-profile-file="$prof" 2>>"$work/app.log"; then
  echo "$name: $((size / 1000000)) MB of dex code, left to the interpreter ($(tail -1 "$work/app.log"))"
  exit 0
fi
echo "$name: $((size / 1000000)) MB of dex code, $(wc -l <"$work/app.txt" | tr -d ' ') methods by its baseline profile"
exec "$root/scripts/aot-compile.sh" -o "$dir/oat/arm64" --filter speed-profile "$@" "$app" --profile-file="$prof"
