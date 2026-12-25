#!/bin/sh
# Compiles an app ahead of time: its machine code, into <dir>/oat/arm64 (<dir>: where the APK goes).
#   scripts/aot-app.sh <apk|dex> <dir> [--as <file name>] [--platform macos|ios|ios-sim] [--sign <identity>]
# An app of up to 10 MB of dex code is compiled whole (machine code takes about four times as much).
# Of a larger one, the methods in the baseline profile of its APK are, as on a phone; without such a
# profile it stays interpreted. ANDROPKG_AOT=all: whole at any size. ANDROPKG_AOT_LIMIT=<bytes>.
# ANDROPKG_RAN=<file>: also the methods that ran before, recorded by the runtime with the same variable
# set (runtime/art/method_profile.cc).
# (AndroPkg does the same on the iPhone with the apps installed there: host-app/Sources/Compiler.mm.)
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
app=$1 dir=$2; shift 2
whole=${ANDROPKG_AOT_LIMIT:-10000000}
[ "${ANDROPKG_AOT:-}" != all ] || whole=999999999999
ANDROPKG_BCP=full exec "$root/scripts/aot-compile.sh" -o "$dir/oat/arm64" --app "$whole" "$@" "$app"
