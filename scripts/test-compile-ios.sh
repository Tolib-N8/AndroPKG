#!/bin/sh
# Tests the compiler that AndroPkg has on the iPhone (host-app/Sources/Compiler.mm), without a certificate
# there: an app is compiled on the connected iPhone, its machine code is signed on this Mac as AndroPkg
# would do it, and the app runs with it. Needs AndroPkg on the iPhone (scripts/runner-ios.sh).
#   scripts/test-compile-ios.sh [<apk> <what its log must have>]     (default: the test app "storage")
#   CONFIGURATION=Release: the build of AndroPkg that is installed (default: Debug)
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
apk=${1:-$root/build/apps/storage.apk} want=${2:-"\\[storage\\] done"}
name=$(basename "$apk" .apk)
plist="$root/build/ios-dd/Build/Products/${CONFIGURATION:-Debug}-iphoneos/AndroPkgRunner.app/Info.plist"
id=$(/usr/libexec/PlistBuddy -c 'Print CFBundleIdentifier' "$plist")
dev=${ANDROPKG_DEVICE:-$(xcrun devicectl list devices 2>/dev/null | LC_ALL=C awk '/physical/ && (/available/ || /connected/) {for(i=1;i<=NF;i++) if ($i ~ /^[0-9A-F]{8}-[0-9A-F]{16}$/) {print $i; exit}}')}
[ -n "$dev" ] || { echo "no connected device"; exit 1; }
identity=$(security find-identity -v -p codesigning | sed -n 's/.*"\(Apple Development[^"]*\)".*/\1/p' | head -1)
work=$(mktemp -d)
there=Library/Caches/compile-test  # (in AndroPkg's data; only this test's)
copy() {  # copy to|from <source> <destination>
  xcrun devicectl device copy "$1" --device "$dev" --domain-type appDataContainer --domain-identifier "$id" \
    --source "$2" --destination "$3" >"$work/copy.log" 2>&1 || { cat "$work/copy.log"; exit 1; }
}
# (Never devicectl's --remove-existing-content: it empties the app's whole container, whatever the
# destination. So the files stay, a few hundred KB, and the next run writes over them.)
trap 'rm -rf "$work"' EXIT
run() {  # run <log>
  timeout 300 xcrun devicectl device process launch --device "$dev" --console --terminate-existing \
    --environment-variables "{\"ANDROPKG_EXIT\": \"1\", \"ANDROPKG_AUTOFINISH\": \"1\", \"ANDROPKG_TEST_COMPILE\": \"1\",
      \"ANDROPKG_VM_OPTIONS\": \"-verbose:oat\",
      \"ANDROPKG_APK\": \"~/$there/$name.apk\"}" "$id" >"$work/$1.log" 2>&1 || true
  grep -q "$want" "$work/$1.log" || { echo "FAIL: $1"; tail -20 "$work/$1.log" | cut -c1-200; exit 1; }
}
cp "$apk" "$work/$name.apk"  # (with a new date: another version, which is compiled anew)
copy to "$work/$name.apk" "$there/$name.apk"
run compiled
grep -o "andropkg: $name.apk: .*" "$work/compiled.log" || { echo "FAIL: not compiled"; exit 1; }
copy from "$there/oat/arm64/$name.odex" "$work/$name.odex"
codesign --force --sign "$identity" --identifier "$id" "$work/$name.odex" 2>/dev/null
copy to "$work/$name.odex" "$there/oat/arm64/$name.odex"
run signed
grep -q "$name.odex is kOatUpToDate" "$work/signed.log" || { echo "FAIL: the machine code was not used"; exit 1; }
echo "ok: compiled on the iPhone, and run"
