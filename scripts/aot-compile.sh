#!/bin/sh
# Compiles the dex code of a dex/jar/apk to arm64 machine code, ahead of time.
#   scripts/aot-compile.sh -o <dir> [--platform macos|ios|ios-sim] [--sign <identity>]
#                          [--filter speed|verify|...] [--as <file name>] [--app <bytes>]
#                          <dex|jar|apk> [dex2oat options...]
#   scripts/aot-compile.sh -o <dir> [...] --boot [dex2oat options...]
# Writes <dir>/<name>.odex and <name>.vdex. ART looks for them in oat/arm64 next to the dex file.
# --as: the file's name where it will run, if it is another one. --app: an app, compiled as AndroPkg does
# it on the iPhone (runtime/aot/compiler.cc, which says what of it above that size); perhaps nothing is
# written. --boot: the whole boot class path into one file, boot.odex (scripts/aot-boot.sh).
# iOS: --sign defaults to the first Apple Development identity.
# The .odex is dex2oat's ELF file wrapped into a signed Mach-O library, like the native libraries of
# apps, because iOS runs no other code (runtime side: AndropkgDyldOatFile in oat_file.cc).
# ANDROPKG_BCP=full compiles for the whole Android boot class path, as scripts/run-dalvikvm-mac.sh runs.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
out= platform=macos sign=--adhoc identity= filter=speed input= as= boot= whole=
while [ $# -gt 0 ]; do
  case "$1" in
    -o) out=$2; shift 2 ;;
    --platform) platform=$2; shift 2 ;;
    --sign) sign=--sign; identity=$2; shift 2 ;;
    --filter) filter=$2; shift 2 ;;
    --as) as=$2; shift 2 ;;
    --boot) boot=1; shift; break ;;
    --app) whole=$2; shift 2 ;;
    -*) echo "unknown option $1"; exit 2 ;;
    *) input=$1; shift; break ;;
  esac
done
[ -n "$input$boot" ] && [ -n "$out" ] || { sed -n '2,7p' "$0"; exit 2; }
converter="$root/converter/.build/release/andropkg"
[ -x "$converter" ] || (cd "$root/converter" && swift build -c release >/dev/null)
if [ "$platform" = ios ] && [ -z "$identity" ]; then
  identity=$(security find-identity -v -p codesigning | sed -n 's/.*"\(Apple Development[^"]*\)".*/\1/p' | head -1)
  [ -n "$identity" ] || { echo "no Apple Development identity"; exit 1; }
  sign=--sign
fi
if [ -n "$boot" ]; then
  name=boot
  while read -r jar; do
    [ -z "$jar" ] || set -- "$@" --dex-file="$root/build/android-root$jar" --dex-location="$root/build/android-root$jar"
  done < "$root/prebuilts/out/android-14/bootclasspath.txt"
else
  file=${as:-$(basename "$input")}; name=${file%.*}
  [ -n "$whole" ] || set -- "$@" --dex-file="$input" --dex-location="$file"
fi
elf="$root/build/aot/$platform"
mkdir -p "$out" "$elf"
log="$elf/$name.log"
rm -f "$elf/$name.odex" "$out/$name.odex"
if [ -n "$whole" ]; then
  "$root/scripts/run-dalvikvm-mac.sh" --compile "$input" "$file" "$elf/$name.odex" "$whole" >"$log" 2>&1 ||
    { echo "not compiled (log: $log)"; tail -5 "$log" | cut -c1-300; exit 1; }
  tail -1 "$log"
  [ -f "$elf/$name.odex" ] || exit 0
else
  # (Mini debug info needs liblzma. The invocation would put this Mac's paths into the file.)
  ANDROPKG_DEX2OAT=1 "$root/scripts/run-dalvikvm-mac.sh" \
    --oat-file="$elf/$name.odex" --compiler-filter="$filter" --class-loader-context='PCL[]' \
    --no-watch-dog --no-generate-mini-debug-info --avoid-storing-invocation "$@" >"$log" 2>&1 ||
    { echo "dex2oat failed (log: $log)"; tail -5 "$log" | cut -c1-300; exit 1; }
fi
"$converter" wrap-elf "$elf/$name.odex" -o "$out/$name.odex" --platform "$platform" --no-svc-patch \
  $sign ${identity:+"$identity"} >>"$log" 2>&1 || { echo "wrap-elf failed (log: $log)"; tail -5 "$log"; exit 1; }
mv "$elf/$name.vdex" "$out/$name.vdex"
rm "$elf/$name.odex"
echo "$out/$name.odex: $(($(wc -c <"$out/$name.odex") / 1024)) KB, vdex $(($(wc -c <"$out/$name.vdex") / 1024)) KB"
