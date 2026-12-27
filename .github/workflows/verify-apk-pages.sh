#!/usr/bin/env bash
# Check ZIP entries and ELF segments separately. A zipaligned APK can still contain a 4 KiB library.
set -euo pipefail
apk=$1
sdk="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"
"$sdk/build-tools/37.0.0/zipalign" -c -P 16 4 "$apk"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
unzip -q "$apk" 'lib/arm64-v8a/*.so' -d "$tmp"
libs="$tmp/lib/arm64-v8a"
[[ -f "$libs/libquickjs.so" && ! -e "$libs/libquickjs-android.so" && ! -e "$libs/libmimalloc.so" ]] ||
    { echo "Expected only the new QuickJS runtime" >&2; exit 1; }
for lib in "$libs"/*.so; do
    LC_ALL=C readelf -lW "$lib" | awk -v name="${lib##*/}" '
        $1 == "LOAD" { n++; if ($NF != "0x4000") bad = 1 }
        END {
            printf "%s: %d PT_LOAD, 16 KiB %s\n", name, n, n && !bad ? "OK" : "FAILED"
            exit (!n || bad)
        }'
done
