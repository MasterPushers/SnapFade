#!/usr/bin/env bash
# Runs scripts/e2e.sh on one headless emulator per Android version, one after another:
#   scripts/e2e-all.sh [api...]    (default: every system image installed under $ANDROID_HOME)
# Needs JAVA_HOME and ANDROID_HOME (emulator, platform-tools, cmdline-tools). Installs no images:
#   sdkmanager "system-images;android-34;google_apis;arm64-v8a"
set -uo pipefail

: "${ANDROID_HOME:?set ANDROID_HOME}"
PATH=$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH
PORT=5580 # away from the default 5554, so an emulator you already have open is left alone
export ANDROID_SERIAL=emulator-$PORT
abi=$([ "$(uname -m)" = arm64 ] && echo arm64-v8a || echo x86_64)
devices=(small_phone pixel_4a medium_tablet pixel_6 pixel_8 pixel_9_pro_xl pixel_fold) # a different screen per version

apis=("$@")
# shellcheck disable=SC2012,SC2207
[ ${#apis[@]} -gt 0 ] || apis=($(ls "$ANDROID_HOME/system-images" | sed -n 's/^android-\([0-9]*\)$/\1/p' | sort -n))
failed=()
i=0
for api in "${apis[@]}"; do
    avd=snapfade-e2e-$api
    device=${devices[i++ % ${#devices[@]}]}
    tag=$(ls "$ANDROID_HOME/system-images/android-$api" | grep -m1 google_apis)
    avdmanager list avd -c 2>/dev/null | grep -qx "$avd" ||
        echo no | avdmanager create avd -n "$avd" -k "system-images;android-$api;$tag;$abi" \
            -d "$device" >/dev/null 2>&1
    emulator -avd "$avd" -port $PORT -no-window -no-audio -no-boot-anim -no-snapshot >/dev/null 2>&1 &
    until [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do
        # an emulator that died at the start would be waited for forever
        kill -0 $! 2>/dev/null || { echo "API $api: the emulator did not start"; failed+=("$api"); continue 2; }
        sleep 2
    done
    sleep 15 # first boot: let the launcher and the media provider settle
    scripts/e2e.sh || failed+=("$api")
    adb emu kill >/dev/null
    wait
done

if [ ${#failed[@]} -eq 0 ]; then echo "passed on API ${apis[*]}"; else
    echo "FAILED on API ${failed[*]}"
    exit 1
fi
