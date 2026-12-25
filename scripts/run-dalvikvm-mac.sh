#!/bin/sh
# Runs a dex on the macOS build of the andropkg runtime (M1 dev loop).
#   scripts/run-dalvikvm-mac.sh [extra vm options...] -cp <dex|jar> <MainClass> [args...]
# Lays out an Android-like root (apex/system/data) from prebuilts/out/android-14 on first use.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
pb="$root/prebuilts/out/android-14"
fs="$root/build/android-root"
bin="${ANDROPKG_RUNTIME_DIR:-$root/build/runtime-macos}"
[ -d "$pb/bootclasspath" ] || { echo "run prebuilts/extract-android14.sh first"; exit 1; }

if [ ! -d "$fs" ]; then
  mkdir -p "$fs/apex/com.android.art/javalib" "$fs/apex/com.android.i18n/javalib" \
           "$fs/apex/com.android.conscrypt/javalib" "$fs/system/framework" "$fs/data/dalvik-cache"
  for a in "$pb"/apex-etc/*; do ln -sfn "$a" "$fs/apex/$(basename "$a")/etc" 2>/dev/null || { mkdir -p "$fs/apex/$(basename "$a")"; ln -sfn "$a" "$fs/apex/$(basename "$a")/etc"; }; done
  while read -r dev; do
    [ -n "$dev" ] || continue
    mkdir -p "$fs$(dirname "$dev")"
    ln -sfn "$pb/bootclasspath/$(basename "$dev")" "$fs$dev"
  done < "$pb/bootclasspath.txt"
  ln -sfn "$pb/framework-res.apk" "$fs/system/framework/framework-res.apk"
  ln -sfn "$pb/build.prop" "$fs/system/build.prop"
  ln -sfn "$pb/fonts" "$fs/system/fonts"
  mkdir -p "$fs/system/etc"
  ln -sfn "$pb/fonts.xml" "$fs/system/etc/fonts.xml"
  mkdir -p "$fs/system/usr/keychars"
  ln -sfn "$root/third_party/aosp/frameworks/base/data/keyboards/Virtual.kcm" "$fs/system/usr/keychars/Virtual.kcm"
fi
[ -d "$fs/system/media/audio" ] || python3 "$root/tools/system_sounds.py" "$fs/system/media/audio"
# CA roots for TLS (Conscrypt reads /apex/com.android.conscrypt/cacerts).
[ -d "$pb/cacerts" ] || "$root/prebuilts/make-cacerts.sh" >/dev/null
[ -e "$fs/apex/com.android.conscrypt/cacerts" ] || ln -sfn "$pb/cacerts" "$fs/apex/com.android.conscrypt/cacerts" 2>/dev/null || true

# Boot classpath: ANDROPKG_BCP=full -> the whole Android 14 BOOTCLASSPATH (framework etc.);
# default -> the ART module + ICU only (plain Java programs): the boot image and the framework's
# machine code (scripts/boot-image.sh, scripts/aot-boot.sh) are of all jars, and not used then.
bcp=""
if [ "${ANDROPKG_BCP:-}" = full ]; then
  jars=$(cat "$pb/bootclasspath.txt")
else
  jars="/apex/com.android.art/javalib/core-oj.jar /apex/com.android.art/javalib/core-libart.jar
        /apex/com.android.art/javalib/okhttp.jar /apex/com.android.art/javalib/bouncycastle.jar
        /apex/com.android.art/javalib/apache-xml.jar /apex/com.android.i18n/javalib/core-icu4j.jar"
fi
for j in $jars; do
  bcp="${bcp:+$bcp:}$fs$j"
done

export ANDROID_ROOT="$fs/system" ANDROID_ART_ROOT="$fs/apex/com.android.art" \
       ANDROID_I18N_ROOT="$fs/apex/com.android.i18n" ANDROID_TZDATA_ROOT="$fs/apex/com.android.tzdata" \
       ANDROID_DATA="$fs/data" ANDROPKG_ANDROID_ROOT="$fs"
# ANDROPKG_DEX2OAT=1: the compiler, for this boot class path (see scripts/aot-compile.sh). It loads no
# boot image; --base only satisfies its check of the options.
if [ -n "${ANDROPKG_DEX2OAT:-}" ]; then
  exec "$bin/dex2oat" --instruction-set=arm64 --android-root="$fs/system" --base=0x70000000 \
    --runtime-arg -Xbootclasspath:"$bcp" --runtime-arg -Xbootclasspath-locations:"$bcp" \
    --runtime-arg -Xms64m --runtime-arg -Xmx1024m "$@"
fi
# -Xint keeps every method in the switch interpreter (ANDROPKG_NO_NTERP=1); nterp needs it off.
xint=
[ -n "${ANDROPKG_NO_NTERP:-}" ] && xint=-Xint
exec "$bin/dalvikvm" -Xbootclasspath:"$bcp" -Xbootclasspath-locations:"$bcp" \
  -Xusejit:false $xint -Xms8m -Xmx512m -XX:HeapGrowthLimit=256m -XX:HeapTargetUtilization=0.75 \
  -XX:HeapMinFree=2m -XX:HeapMaxFree=8m "$@"
