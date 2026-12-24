#!/bin/sh
# Builds the runtime + runner app for the iOS Simulator and runs an Android app there: iOS's own
# screens, permissions and Metal without an iPhone. (No camera, Bluetooth or motion there, and native
# libraries of APKs are not converted for it.)
#   scripts/runner-sim.sh <name>       build/apps/<name>.apk
#   ANDROPKG_SIM=<udid>                a simulator; default: "AndroPkg", made if there is none
#   ANDROPKG_SIM_KEEP=1                leaves it running (default: only if it was)
# ANDROPKG_TEST_* and the like go to the app, as with scripts/runner-ios.sh.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
name=$1
[ -f "$root/build/apps/$name.apk" ] || { echo "no build/apps/$name.apk (scripts/build-java.sh)"; exit 1; }
rt="$root/build/runtime-iossim"
[ -d "$rt" ] || cmake -S "$root/runtime" -B "$rt" -G Ninja -DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_ARCHITECTURES=arm64 \
  -DCMAKE_OSX_DEPLOYMENT_TARGET=17.4 -DCMAKE_OSX_SYSROOT=iphonesimulator >/dev/null
ninja -C "$rt" >/dev/null
ANDROPKG_PLATFORM=ios-sim ANDROPKG_STAGE_ONLY=$name "$root/scripts/stage-android-root.sh" "$root/build/ios-stage" >/dev/null
rm -rf "$root/build/ios-stage/Assets.xcassets"; cp -R "$root/host-app/Assets.xcassets" "$root/build/ios-stage/"
# The runner's project, with the simulator's runtime.
sed -e 's/^name: AndroPkgRunner$/name: AndroPkgSim/' -e 's#build/runtime-ios/#build/runtime-iossim/#g' "$root/host-app/project.yml" \
  >"$root/host-app/.sim-project.yml"
(cd "$root/host-app" && xcodegen generate --quiet --spec .sim-project.yml); rm -f "$root/host-app/.sim-project.yml"
id=dev.andropkg.sim
xcodebuild -project "$root/host-app/AndroPkgSim.xcodeproj" -scheme AndroPkgRunner -configuration Debug \
  -destination "generic/platform=iOS Simulator" -derivedDataPath "$root/build/sim-dd" -quiet build GCC_WARN_INHIBIT_ALL_WARNINGS=YES \
  ASSETCATALOG_COMPILER_APPICON_NAME=AppIcon PRODUCT_BUNDLE_IDENTIFIER=$id CODE_SIGN_IDENTITY=- CODE_SIGN_STYLE=Manual DEVELOPMENT_TEAM=
app="$root/build/sim-dd/Build/Products/Debug-iphonesimulator/AndroPkgRunner.app"
sim=${ANDROPKG_SIM:-$(xcrun simctl list devices available | sed -n 's/^ *AndroPkg (\([0-9A-F-]*\)).*/\1/p' | head -1)}
[ -n "$sim" ] || sim=$(xcrun simctl create AndroPkg "iPhone 16 Pro")
booted=$(xcrun simctl list devices booted | grep -c "$sim" || true)
[ "$booted" = 1 ] || xcrun simctl boot "$sim"
xcrun simctl bootstatus "$sim" >/dev/null
xcrun simctl install "$sim" "$app"
for g in ${ANDROPKG_SIM_GRANT:-}; do xcrun simctl privacy "$sim" grant "$g" $id; done
for v in $(env | sed -En 's/^(ANDROPKG_((TEST|LOG)_[A-Z_]*|RENDER_SCALE|DIRTY_RECTS|VERBOSE|NO_NTERP|NO_AOT|NO_GPU|NO_RENDER_THREAD|SOFTWARE_VIEWS|REDRAW_ALL|GL_READBACK|NO_VDEX_CACHE|VDEX_CACHE|VDEX_DELAY_MS))=.*/\1/p'); do
  export "SIMCTL_CHILD_$v=$(printenv "$v")"
done
[ -n "${ANDROPKG_INTERACTIVE:-}" ] || export SIMCTL_CHILD_ANDROPKG_AUTOFINISH=1
SIMCTL_CHILD_ANDROPKG_EXIT=1 SIMCTL_CHILD_ANDROPKG_APK="test/$name.apk" \
  xcrun simctl launch --console-pty --terminate-running-process "$sim" $id || true
[ -n "${ANDROPKG_SIM_KEEP:-}" ] || [ "$booted" = 1 ] || xcrun simctl shutdown "$sim"
