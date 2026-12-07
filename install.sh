#!/bin/bash
# Установка на CT07: права на камеру, микрофон и память + WRITE_SECURE_SETTINGS, вычеркнуть из «режима мыши», запустить.
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
PKG=io.github.keycamera
if [ -z "${ANDROID_SERIAL:-}" ]; then
    ANDROID_SERIAL=$(adb devices | awk 'NR>1 && $2=="device" && $1 !~ /^emulator-/ {print $1; exit}')
    export ANDROID_SERIAL
fi
"$DIR/scripts/ct07-install.sh" "$DIR/build/app.apk" .CameraActivity
for p in CAMERA RECORD_AUDIO WRITE_EXTERNAL_STORAGE READ_EXTERNAL_STORAGE; do
    adb shell pm grant $PKG android.permission.$p
done
adb shell am force-stop $PKG
adb shell am start -n $PKG/.CameraActivity >/dev/null
echo "• права на камеру, микрофон и память выданы, перезапущено"
