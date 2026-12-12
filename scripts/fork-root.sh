#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Runs the iOS the official app has installed, in a copy of the app built beside it
# (scripts/build-apk.sh, IDROID_FORK): the copy cannot install over the official app unless it
# is signed with the project's key, and a fork build of a pull request is not. The iOS is the
# official app's own data directory, about 28 GB: it is moved into the copy's, once, over adb.
#
#   scripts/fork-root.sh                  # install the copy and move the iOS into it
#   scripts/fork-root.sh --stage DIR      # the System volume from an unpacked IPSW in DIR
#                                         # (the root demo.sh stages, then from local files)
#
# What it does, in order:
#   1. stops iOS in the official app (one iOS, one system at a time);
#   2. copies the official app's root to /data/local/tmp/iDroid_P60-fork.io (about 28 GB there
#      too: the phone needs room for both for the while this takes);
#   3. removes the official app (removing its half of the iOS), installs the copy, and copies
#      the iOS into the copy: System and Data volumes, then the markers demo.sh makes, then the
#      registry and the speaker's driver (scripts/prepare-data.sh, scripts/install-audio.sh);
#   4. opens the copy, which boots that iOS.
# Nothing is downloaded: the whole IPSW is the one the official app already had unpacked. The
# official app can be installed again (its own signature) and pointed at the copy's root the
# same way, in reverse.
set -e
cd "$(dirname "$0")/.."
APK="${APK:-build/apk/idroid.apk}"
PKG="${IDROID_PACKAGE:-dev.idroid.panel.fork}"
OLD=dev.idroid.panel
STAGE_DIR=
[ "$1" = --stage ] && { STAGE_DIR=$2; shift 2; }
[ -f "$APK" ] || { echo "$APK: build it first (IDROID_FORK=1 scripts/build-apk.sh)" >&2; exit 1; }
grep -q "package=\"$PKG\"" build/apk/AndroidManifest.xml 2>/dev/null ||
  { echo "$APK is not a copy's (no build/apk/AndroidManifest.xml saying $PKG)" >&2; exit 1; }

export ANDROID_SERIAL="${ANDROID_SERIAL:-}"
adb shell pm path "$OLD" >/dev/null 2>&1 ||
  { echo "the official app ($OLD) is not installed: there is no iOS to move" >&2; exit 1; }
OLD_DIR=/data/user/0/$OLD/files
if [ -z "$STAGE_DIR" ]; then
  adb shell "run-as $OLD test -e files/root/sbin/launchd" 2>/dev/null ||
    { echo "$OLD has no iOS installed (files/root/sbin/launchd)" >&2; exit 1; }
fi

echo "1/4 stopping iOS in $OLD"
adb shell am force-stop "$OLD" || true

echo "2/4 copying the iOS out of $OLD (about 28 GB)"
adb shell "rm -rf /data/local/tmp/fork.io && mkdir -p /data/local/tmp/fork.io"
if [ -z "$STAGE_DIR" ]; then
  # tar as the official app (run-as), into a tar as the shell, which may write /data/local/tmp.
  adb shell "cd $OLD_DIR && tar cf - root | tar xf - -C /data/local/tmp/fork.io"
else
  # A staged root on this machine (scripts/demo.sh's /data/local/tmp/idroid/root): no 28 GB
  # through adb twice, and nothing of the official app's is touched.
  echo "     (from $STAGE_DIR, not from $OLD)"
  adb shell "rm -rf /data/local/tmp/fork.io/root" || true
  ( cd "$STAGE_DIR" && tar cf - --exclude root/private/var --exclude root/private/xarts root ) |
    adb shell "tar xf - -C /data/local/tmp/fork.io"
fi

echo "3/4 installing $PKG and moving the iOS into it"
adb uninstall "$OLD" >/dev/null
adb install "$APK" >/dev/null
adb shell "run-as $PKG mkdir -p files/root"
mkdir -p build/host
scripts/build-fwprep.sh host
if [ -z "$STAGE_DIR" ]; then
  # tar as the shell (which holds the copy) into tar as the copy (which may write its data
  # directory), the way scripts/demo.sh moves the firmware.
  adb shell "cd /data/local/tmp/fork.io/root && tar cf - ." | adb exec-in run-as "$PKG" tar xf - -C files/root
  adb shell "run-as $PKG test -e files/root/sbin/launchd" ||
    { echo "the iOS did not arrive in $PKG" >&2; exit 1; }
  # What demo.sh marks as done, already done: it would otherwise make the Data volume anew.
  adb shell "run-as $PKG touch files/root/.system-volume files/root/private/var/.data-volume"
  adb shell "rm -rf /data/local/tmp/fork.io" || true
else
  # The Data volume as demo.sh makes it: from the unpacked image on this machine.
  adb shell "run-as $PKG sh -c 'rm -rf files/root/private/var files/root/private/xarts; mkdir -p files/root/private'"
  COPYFILE_DISABLE=1 tar cf - -C work/rootfs/private var |
    adb exec-in run-as "$PKG" tar xf - -C files/root/private
  adb shell "run-as $PKG touch files/root/private/var/.data-volume files/root/.system-volume"
fi
# The registry (fwprep), and the speaker's driver, as demo.sh puts them there.
rm -rf build/registry
build/host/fwprep registry -root build/registry work/fw/dt/d27ap.dtree
adb shell "run-as $PKG mkdir -p files/root/System/Library/Caches/idroid"
for f in registry.bin registry.version DeviceTree; do
  adb push -q "build/registry/System/Library/Caches/idroid/$f" "/data/local/tmp/$f" >/dev/null
  adb shell "run-as $PKG cp /data/local/tmp/$f files/root/System/Library/Caches/idroid/$f && rm /data/local/tmp/$f"
done
IDROID_PACKAGE=$PKG IDROID_TARGET=app scripts/install-audio.sh || true
adb shell "run-as $PKG touch files/setup-by-script"

echo "4/4 opening $PKG, which boots that iOS"
adb shell am start -n "$PKG/.MainActivity" >/dev/null
echo "Log: adb shell run-as $PKG cat files/ikernel.log"
