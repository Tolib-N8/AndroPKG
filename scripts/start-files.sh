#!/bin/sh
# Files that make apps start faster, for an android-root:
#   system/etc/andropkg-fontmap.bin               all fonts, read and measured (services/.../FontMap.java)
#   system/etc/andropkg-nofonts.xml               a list of no fonts, for the moment when that file is read
#   apex/com.android.art/lib/logging.properties   java.util.logging's; without it, Java looks into all jars
# They are made with the Mac's runtime in build/android-root, if they are older than the runtime or the fonts there.
#   scripts/start-files.sh [out-dir]   (and copied into <out-dir>)
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
fs="$root/build/android-root"
pb="$root/prebuilts/out/android-14"
map="$fs/system/etc/andropkg-fontmap.bin"
log="$fs/apex/com.android.art/lib/logging.properties"
[ -f "$log" ] || { mkdir -p "$(dirname "$log")"; unzip -p "$pb/bootclasspath/core-oj.jar" java/util/logging/logging.properties >"$log"; }
if [ ! -f "$map" ] || [ -n "$(find "$root/build/runtime-macos/libandroid_runtime.dylib" "$pb/fonts" "$pb/fonts.xml" -newer "$map" | head -1)" ]; then
  rm -f "$map"
  ANDROPKG_BCP=full "$root/scripts/run-dalvikvm-mac.sh" -Xhidden-api-policy:disabled -cp "$root/build/services/services.dex" \
    dev.andropkg.system.FontMap "$map.new" 2>"$root/build/fontmap.log" >&2 || { cat "$root/build/fontmap.log" >&2; exit 1; }
  mv "$map.new" "$map"
fi
printf '<familyset version="23"></familyset>\n' >"$fs/system/etc/andropkg-nofonts.xml"
[ $# -gt 0 ] || exit 0
mkdir -p "$1/system/etc" "$1/$(dirname "${log#"$fs"/}")"
cp "$map" "$fs/system/etc/andropkg-nofonts.xml" "$1/system/etc/"
cp "$log" "$1/${log#"$fs"/}"
