#!/usr/bin/env bash
# End-to-end check on the one connected emulator or test device (Android 11+):
#   ./gradlew assembleDebug && scripts/e2e.sh [path/to/debug.apk]
# Takes a real system screenshot and plants gallery files the way other apps do, then checks what
# SnapFade took and what it left alone. Needs a debuggable build (run-as reads the app cache).
# It reinstalls SnapFade and turns it on, so use a device you test on.
set -uo pipefail

APK=${1:-app/build/outputs/apk/debug/app-debug.apk}
PKG=app.snapfade
IMAGES=content://media/external/images/media
fails=0

dev() { adb shell "$@" </dev/null | tr -d '\r'; }
not() { ! "$@"; }
cache() { dev run-as $PKG ls cache/shots 2>/dev/null; }
cached() { cache | grep -Fx "$1" >/dev/null; }
in_gallery() { dev content query --uri $IMAGES --projection _display_name | grep -F "_display_name=$1" >/dev/null; }
running() { dev dumpsys activity services $PKG | grep -q ShotService && [ -n "$(dev pidof $PKG)" ]; }
wait_for() { # wait_for <seconds> <command...>
    local end=$((SECONDS + $1))
    shift
    until "$@"; do
        [ $SECONDS -lt $end ] || return 1
        sleep 1
    done
}
check() { # check <what should be true> <command...>
    if "${@:2}"; then echo "  ok    $1"; else
        echo "  FAIL  $1"
        echo "        in front: $(dev dumpsys window | grep -m1 mCurrentFocus | sed 's/^ *//')"
        fails=$((fails + 1))
    fi
}
tap() { # tap the first view with exactly this text or description
    local b
    dev rm -f /sdcard/e2e-ui.xml # a dump that fails must not leave the previous screen to match
    dev uiautomator dump /sdcard/e2e-ui.xml >/dev/null 2>&1
    b=$(dev cat /sdcard/e2e-ui.xml | tr '>' '\n' | grep -E "(text|content-desc)=\"$1\"" | head -1 |
        sed -E 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/')
    [ -n "$b" ] || return 1
    # shellcheck disable=SC2086
    set -- $b
    dev input tap $((($1 + $3) / 2)) $((($2 + $4) / 2))
}
granted() {
    local op
    for op in SYSTEM_ALERT_WINDOW MANAGE_EXTERNAL_STORAGE MANAGE_MEDIA; do
        dev appops set $PKG $op allow >/dev/null 2>&1 # not every op exists on every release
    done
    sleep 5
    dev appops get $PKG MANAGE_EXTERNAL_STORAGE | grep -q allow && dev appops get $PKG SYSTEM_ALERT_WINDOW | grep -q allow
}
turn_on() { running || { tap "Turn on" && sleep 1 && running; }; }
plant() { # plant <volume> <relative path> <name>: an image another app (here the shell) copied in
    local root=/storage/emulated/0 uri=content://media/$1/images/media id
    [ "$1" = external_primary ] || root=/storage/$(echo "$1" | tr a-z A-Z)
    dev mkdir -p "$root/$2"
    dev cp /data/local/tmp/e2e.png "$root/$2$3"
    # a file written through the filesystem stays pending until the media scan gets to it: publish it now
    id=$(dev content query --uri "$uri" --projection _id --where "\"_display_name='$3'\"" |
        sed -nE '1s/.*_id=([0-9]+).*/\1/p')
    [ -n "$id" ] && dev content update --uri "$uri/$id" --bind is_pending:i:0 >/dev/null
}
unplant() { dev content delete --uri $IMAGES --where "\"_display_name='$1'\"" >/dev/null; }
new_shot() { # the first cached shot that was not there before; sets $shot
    shot=$(cache | grep -v -Fx -f <(echo "$before") | head -1)
    [ -n "$shot" ]
}
size_cached() { dev run-as $PKG stat -c %s "cache/shots/$1"; }
has_disk() { [ -n "$(dev sm list-disks)" ]; }
sd_volume() { dev sm list-volumes public | awk '$2 == "mounted" { print tolower($3); exit }'; }
sd_ready() {
    [ -n "$(sd_volume)" ] && ! dev content query --uri "content://media/$(sd_volume)/images/media" \
        --projection _id 2>&1 | grep -qi exception
}

adb wait-for-device
echo "Android API $(dev getprop ro.build.version.sdk) on $(dev getprop ro.product.model)"

adb install -r -g "$APK" >/dev/null || exit 1
# a first boot can drop grants made right after an install: make them until they are still there 5 s later
wait_for 60 granted || { echo "could not grant SnapFade its permissions"; exit 1; }
dev am force-stop $PKG # the reinstall restarts the service by itself; start from a known state
# last year's date in the name, a new name on every run: SnapFade remembers the last shot it sent to an editor
old=Screenshot_$(($(dev date +%Y) - 1))0102-$(dev date +%H%M%S).png
edited=${old%.png}_edited.png
dev input keyevent KEYCODE_WAKEUP
dev wm dismiss-keyguard
dev screencap -p /data/local/tmp/e2e.png
emulator=$(dev getprop ro.kernel.qemu)$(dev getprop ro.boot.qemu)
if [ -z "$(sd_volume)" ] && [ -n "$emulator" ]; then
    dev sm set-virtual-disk true # emulators only: a throwaway SD card
    wait_for 30 has_disk && dev sm partition "$(dev sm list-disks | head -1)" public
fi

dev am start -W -n $PKG/.MainActivity >/dev/null
wait_for 30 turn_on || { echo "could not turn SnapFade on"; exit 1; }
before=$(cache)

echo "1. an old screenshot pasted into another folder is left alone"
plant external_primary Pictures/e2e/ $old
sleep 5
check "not taken into the cache" not cached $old
check "still in the gallery" in_gallery $old
unplant $old

echo "2. unless it is what an editor saved from a shot that Edit handed to it"
dev run-as $PKG touch cache/shots/$old # newest shot, so the first row of the list
dev input keyevent KEYCODE_HOME
dev am start -W -n $PKG/.MainActivity >/dev/null # coming back redraws the list
check "Edit tapped in the list" wait_for 30 tap Edit # slow CI emulators can take that long
sleep 1
dev input keyevent KEYCODE_HOME # away from the editor chooser
plant external_primary Pictures/e2e/ $edited
check "taken out of the gallery" wait_for 30 not in_gallery $edited
dev run-as $PKG rm -f cache/shots/$old cache/shots/$edited

echo "3. a new screenshot is taken, stays in the gallery briefly, then leaves it"
before=$(cache)
dev input keyevent KEYCODE_SYSRQ
if wait_for 20 new_shot; then
    echo "  ok    cached as $shot"
    check "cached copy has the image in it" [ "$(size_cached "$shot")" -gt 0 ]
    check "gallery copy outlives the grab" in_gallery "$shot"
    check "gallery copy removed after the delay" wait_for 25 not in_gallery "$shot"
    before=$(cache)
else
    check "screenshot reached the cache" false
fi

echo "4. a screenshot saved to an SD card is taken too"
if wait_for 60 sd_ready; then
    plant "$(sd_volume)" DCIM/Screenshots/ "Screenshot_$(dev date +%Y%m%d-%H%M%S).png"
    check "cached" wait_for 20 new_shot
    # the file grows after the grab, as one still being written would
    sd=/storage/$(sd_volume | tr a-z A-Z)/DCIM/Screenshots/${shot:-none}
    dev "cat /data/local/tmp/e2e.png >> $sd"
    check "removed from the SD card" wait_for 25 not in_gallery "${shot:-Screenshot_}"
    check "cached copy is the whole file" [ "$(size_cached "${shot:-none}")" = $(($(dev stat -c %s /data/local/tmp/e2e.png) * 2)) ]
elif [ -n "$emulator" ]; then
    check "virtual SD card mounted" false
else
    echo "  skip  no removable volume"
fi

echo "5. a delete that is waiting when the process dies happens on the restart"
before=$(cache)
dev input keyevent KEYCODE_SYSRQ
if wait_for 20 new_shot; then
    pid=$(dev pidof $PKG)
    dev run-as $PKG kill -TERM "$pid" # SELinux refuses run-as a kill -9 before Android 14
    check "process killed" wait_for 10 eval '[ "$(dev pidof $PKG)" != "$pid" ]'
    check "gallery copy removed" wait_for 40 not in_gallery "$shot"
else
    check "screenshot reached the cache" false
fi

check "service still running" wait_for 30 running
check "permissions still granted" eval "dev appops get $PKG MANAGE_EXTERNAL_STORAGE | grep -q allow"
echo "$fails failed"
if [ $fails -gt 0 ]; then
    echo "--- device log: crashes and SnapFade's own lines"
    adb logcat -d -t 20000 | grep -E "FATAL EXCEPTION|E AndroidRuntime|$PKG" | grep -v -E "AppsFilter|ApkAssets" | tail -60
fi
[ $fails -eq 0 ]
