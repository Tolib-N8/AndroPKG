#!/bin/sh
# AndroPkg.ipa for AltStore, SideStore and other tools that sign all of an app's code themselves,
# and source.json, which they read to install and update it. No developer account is needed, and
# nothing of the one who builds it is in there. No Android app is, either: they are opened in it.
#   scripts/package-ipa.sh [--version 1.0] [--build 1] [--url https://…/AndroPkg.ipa]
#                          [--icon-url https://…/icon.png] [-o build/release]
# The addresses default to the GitHub release v<version> of the repository's origin, where
# AndroPkg.ipa, icon.png and source.json are to be uploaded.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
version=1.0 build=1 url="" icon_url="" out="$root/build/release"
bid=dev.andropkg.app
while [ $# -gt 0 ]; do
  case "$1" in
    --version) version=$2 ;;
    --build) build=$2 ;;
    --url) url=$2 ;;
    --icon-url) icon_url=$2 ;;
    -o) out=$2 ;;
    *) echo "usage: $0 [--version v] [--build n] [--url ipa-url] [--icon-url url] [-o dir]" >&2; exit 2 ;;
  esac
  shift 2
done
cd "$root"
mkdir -p "$out"; out=$(cd "$out" && pwd)
log() { printf '== %s\n' "$*"; }

[ -f Config/Local.xcconfig ] || cp Config/Local.xcconfig.example Config/Local.xcconfig  # (not used here)
log "runtime"
[ -d build/runtime-ios ] || cmake -S runtime -B build/runtime-ios -G Ninja -DCMAKE_SYSTEM_NAME=iOS \
  -DCMAKE_OSX_ARCHITECTURES=arm64 -DCMAKE_OSX_DEPLOYMENT_TARGET=17.4 -DCMAKE_OSX_SYSROOT=iphoneos
ninja -C build/runtime-ios >/dev/null
ninja -C build/runtime-macos >/dev/null  # (verifies and compiles the framework ahead of time)
scripts/build-java.sh >/dev/null
scripts/preverify.sh boot
log "staging"
ANDROPKG_ADHOC=1 ANDROPKG_STAGE_ONLY=- scripts/stage-android-root.sh build/ios-stage >/dev/null
rm -rf build/ios-stage/android-root/test build/ios-stage/android-root/native build/ios-stage/Assets.xcassets
cp -R host-app/Assets.xcassets build/ios-stage/

log "building"
(cd host-app && xcodegen generate --quiet)
xcodebuild -project host-app/AndroPkgRunner.xcodeproj -scheme AndroPkgRunner -configuration Release \
  -destination generic/platform=iOS -derivedDataPath build/release-dd -quiet build GCC_WARN_INHIBIT_ALL_WARNINGS=YES \
  CODE_SIGNING_ALLOWED=NO DEVELOPMENT_TEAM="" PRODUCT_NAME=AndroPkg PRODUCT_BUNDLE_IDENTIFIER=$bid \
  MARKETING_VERSION="$version" CURRENT_PROJECT_VERSION="$build" ASSETCATALOG_COMPILER_APPICON_NAME=AppIcon
work="$root/build/ipa/release"; rm -rf "$work"; mkdir -p "$work/Payload"
cp -R build/release-dd/Build/Products/Release-iphoneos/AndroPkg.app "$work/Payload/"
app="$work/Payload/AndroPkg.app"
rm -rf "$app/embedded.mobileprovision" "$app/_CodeSignature"
# Symbols and debug maps (paths of the Mac it was built on) go; then an ad-hoc signature, which
# the tools replace.
for f in "$app"/Frameworks/*.dylib "$app/AndroPkg"; do
  strip -x "$f" 2>/dev/null
  otool -l "$f" | sed -n '/LC_RPATH/,/path/s/^ *path \(\/.*\) (offset.*/\1/p' | while read -r rpath; do
    install_name_tool -delete_rpath "$rpath" "$f" 2>/dev/null  # (the build directory)
  done
done
for f in "$app"/Frameworks/*.dylib; do codesign --force --sign - --timestamp=none "$f" 2>/dev/null; done
codesign --force --sign - --timestamp=none "$app" 2>/dev/null
codesign --verify --deep --strict "$app"

log "looking for personal data"
team=$(sed -n 's/^DEVELOPMENT_TEAM *= *\([A-Za-z0-9]*\).*/\1/p' Config/Local.xcconfig 2>/dev/null || true)
prefix=$(sed -n 's/^ANDROPKG_BUNDLE_PREFIX *= *\([A-Za-z0-9.-]*\).*/\1/p' Config/Local.xcconfig 2>/dev/null || true)
for w in "$HOME" "$(id -un)" "$team" "$prefix"; do
  [ -n "$w" ] || continue
  found=$(LC_ALL=C grep -rlaF -- "$w" "$app" | sed "s#^$app/##" || true)
  [ -z "$found" ] || { echo "the app has something of this Mac or account in:"; echo "$found"; exit 1; }
done

rm -f "$out/AndroPkg.ipa"; (cd "$work" && zip -qry -9 "$out/AndroPkg.ipa" Payload)
cp host-app/Assets.xcassets/AppIcon.appiconset/icon.png "$out/icon.png"
if [ -z "$url" ] || [ -z "$icon_url" ]; then
  repo=$(git remote get-url origin 2>/dev/null | sed -e 's#^git@github.com:#https://github.com/#' -e 's#//[^/@]*@#//#' -e 's#\.git$##' || true)
  [ -n "$url" ] || url="$repo/releases/download/v$version/AndroPkg.ipa"
  [ -n "$icon_url" ] || icon_url="$repo/releases/download/v$version/icon.png"
fi
/usr/bin/python3 - "$app" "$out" "$url" "$icon_url" <<'P'
import datetime, json, os, plistlib, subprocess, sys
app, out, url, icon = sys.argv[1:]
info = plistlib.load(open(app + "/Info.plist", "rb"))
have = subprocess.run(["codesign", "-d", "--entitlements", "-", "--xml", app], capture_output=True).stdout
# (The stores compare both lists with the app and refuse it if something is missing.)
entitlements = sorted(plistlib.loads(have)) if have.strip() else []
privacy = {k: v for k, v in info.items() if k.endswith("UsageDescription")}
about = "Opens Android apps (.apk) on the iPhone: Android's own runtime and framework, in one iOS app."
source = {"name": "AndroPkg", "iconURL": icon, "apps": [{
    "name": info["CFBundleDisplayName"], "bundleIdentifier": info["CFBundleIdentifier"], "developerName": "AndroPkg",
    "subtitle": "Android apps on the iPhone", "localizedDescription": about, "iconURL": icon, "category": "utilities",
    "versions": [{"version": info["CFBundleShortVersionString"], "buildVersion": info["CFBundleVersion"],
                  "date": datetime.date.today().isoformat(), "localizedDescription": about, "downloadURL": url,
                  "size": os.path.getsize(out + "/AndroPkg.ipa"), "minOSVersion": info["MinimumOSVersion"]}],
    "appPermissions": {"entitlements": entitlements, "privacy": privacy}}], "news": []}
json.dump(source, open(out + "/source.json", "w"), ensure_ascii=False, indent=2)
P
log "$out/AndroPkg.ipa ($(du -h "$out/AndroPkg.ipa" | cut -f1)), icon.png, source.json"
