#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the Android app (app/) into build/apk/idroid.apk with the SDK's command line
# tools (no Gradle). The app carries ikernel (build/android/ikernel, scripts/build.sh) as
# a native library: the one place in a package an app may execute a file from.
# Debuggable, so that run-as can put the firmware into its data directory.
#
# A second copy beside the project's own (IDROID_FORK=1): another package name, so that it
# installs beside the app of the project's releases instead of over it, and a name of its own in
# the launcher (IDROID_LABEL). It runs the iOS that is installed already, which is moved into its
# own directory once (docs/building.md), or read where both packages are installed with one user
# id and one key (IDROID_SHARED_USER_ID, app/.../SharedRoot.java). A build of changed code:
# TRADEMARKS.md asks for a name and a package of its own, which is what this gives it.
set -e
cd "$(dirname "$0")/.."
SDK="${ANDROID_HOME:-$HOME/dev/env/android-sdk}"
BT="$SDK/build-tools/$(ls "$SDK/build-tools" | sort -V | tail -1)"
JAR="$SDK/platforms/android-37.0/android.jar"
[ -f "$JAR" ] || JAR="$SDK/platforms/android-37/android.jar"
[ -f "$JAR" ] || { echo "Install Android SDK Platform 37" >&2; exit 1; }
O=build/apk
# The version, from git: the name is the last tag's ("v0.3" makes 0.3), with what came after
# it as git describe says it ("0.3-2-gabc1234", "-dirty" with uncommitted changes); the code
# is the number of commits, which only grows. Without git (a source archive) VERSION_NAME and
# VERSION_CODE give them.
if [ -z "$VERSION_NAME" ]; then
  VERSION_NAME="$(git describe --tags --match 'v[0-9]*' --dirty 2>/dev/null | sed 's/^v//')"
  [ -n "$VERSION_NAME" ] || { VERSION_NAME=0.0-unknown; echo "build-apk.sh: no git tag: version $VERSION_NAME"; }
fi
if [ -z "$VERSION_CODE" ]; then
  VERSION_CODE="$(git rev-list --count HEAD 2>/dev/null)"
  [ -n "$VERSION_CODE" ] || { VERSION_CODE=1; echo "build-apk.sh: no git history: version code 1"; }
fi
# A tool's wrapper may be a batch file rather than a plain file: the Windows SDK ships
# d8.bat and apksigner.bat, while aapt2 and zipalign ship as .exe, which the shell finds by
# itself. Take whichever the SDK has, in the order the SDK itself prefers.
tool() {
  for cand in "$1" "$1.bat" "$1.exe"; do
    if [ -f "$cand" ]; then printf '%s\n' "$cand"; return 0; fi
  done
  echo "build-apk.sh: no $1" >&2
  return 1
}
D8="$(tool "$BT/d8")"
APKSIGNER="$(tool "$BT/apksigner")"
# The zip of the APK's entries; without it nothing can be added to base.apk.
command -v zip >/dev/null || { echo "build-apk.sh: no zip: it packs the APK (install zip, or zip.exe on Windows)"; exit 1; }
rm -rf "$O" && mkdir -p "$O/classes" "$O/dex" "$O/gen"
MANIFEST=app/AndroidManifest.xml
RES=app/res
if [ -n "$IDROID_FORK" ]; then
  PKG="${IDROID_PACKAGE:-dev.idroid.panel.fork}"
  LABEL="${IDROID_LABEL:-}"
  [ -n "$LABEL" ] || LABEL="iDroid Fork"

  MANIFEST="$O/AndroidManifest.xml"
  RES="$O/res"
  # The package name and the name in the launcher: the manifest's own words, the places the
  # package name is spelled out inside it (the settings' and the guide's tasks, and the logs'
  # authority, which the system keeps one per device), and the components' classes, which are
  # declared relative (".MainActivity"): the copy's Java is the project's, in dev.idroid.panel,
  # whatever its package is, so they are written out in full. A copy is its own user, and has no
  # android:sharedUserId to carry.
  sed -e "s/package=\"dev\.idroid\.panel\"/package=\"$PKG\"/" \
      -e "s/android:name=\"\./android:name=\"dev.idroid.panel./g" \
      -e "s/android:label=\"iDroid\"/android:label=\"$LABEL\"/" \
      -e "s/dev\.idroid\.panel\.settings/$PKG.settings/" \
      -e "s/dev\.idroid\.panel\.logs/$PKG.logs/" \
      -e "s/dev\.idroid\.panel\.guide/$PKG.guide/" \
      -e "s/dev\.idroid\.panel\.download/$PKG.download/g" \
      -e "s/^ *android:sharedUserId=\"[^\"]*\">/    >/" \
      -e "/<!-- sharedUserId: the app's user/,/one user id is one key/d" \
      -e "s/^ *android:targetPackage=\"dev\.idroid\.panel\"/    android:targetPackage=\"$PKG\"/" \
      app/AndroidManifest.xml > "$MANIFEST"
  grep -q "package=\"$PKG\"" "$MANIFEST" || { echo "build-apk.sh: the package name did not change"; exit 1; }
  # A copy shares no user id with anything: another app's user id would make the two one installed
  # set, and the copy is to stand on its own (its own iOS, its own key, its own directory).
  if grep -q 'sharedUserId=' "$MANIFEST"; then
    echo "build-apk.sh: the copy's manifest carries a shared user id"; exit 1
  fi
  # The resources are the project's, but for the launcher's shortcut: its intent names the
  # package it starts in, and the class, which is the project's (the copy's Java is, whatever
  # its package is). Copied, so that aapt2 sees plain files.
  cp -R app/res "$RES"
  sed -e "s|android:targetPackage=\"dev\.idroid\.panel\"|android:targetPackage=\"$PKG\"|" \
      app/res/xml/shortcuts.xml > "$RES/xml/shortcuts.xml"
  echo "build-apk.sh: a copy of its own: $PKG, \"$LABEL\", its own user id"
  # The system starts a shortcut's class by name, and the copy's Java is the project's, in
  # dev.idroid.panel (the package name is the manifest's, not the classes'): a name is wrong
  # only where the source has no such class. A name of the copy's package (a rewrite of the
  # class, as the package's own is rewritten in the manifest) dies on the tap: "app is not
  # installed".
  for frame in "$MANIFEST" "$RES/xml/shortcuts.xml"; do
    sed -n 's/.*targetClass="\([^"]*\)".*/\1/p' "$frame" | while IFS= read -r cls; do
      src="app/src/$(echo "$cls" | tr . /).java"
      if [ ! -f "$src" ]; then
        echo "build-apk.sh: $frame starts $cls, which app/src has no class for"; exit 1
      fi
    done
    if sed -n 's/.*targetClass="\([^"]*\)".*/\1/p' "$frame" | grep -q "^$PKG\."; then
      echo "build-apk.sh: $frame starts a class in the copy's package, which has no classes"; exit 1
    fi
  done
fi
"$BT/aapt2" compile --dir "$RES" -o "$O/res.zip"
"$BT/aapt2" link --debug-mode -o "$O/base.apk" -I "$JAR" --manifest "$MANIFEST" --java "$O/gen" \
  --custom-package dev.idroid.panel \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" "$O/res.zip"
javac --release 8 -Xlint:-options -cp "$JAR" -d "$O/classes" $(find app/src "$O/gen" -name '*.java')
# d8 reads a file of its own arguments, which keeps the command line short: where the SDK's
# wrapper is a batch file, the shell hands it to cmd.exe, which limits what a command line
# may carry, and the app's classes are more than that.
find "$O/classes" -name '*.class' > "$O/dex-args.txt"
"$D8" --lib "$JAR" --min-api 26 --output "$O/dex" "@$O/dex-args.txt"
(cd "$O/dex" && zip -q -j ../base.apk classes.dex)
mkdir -p "$O/lib/arm64-v8a"
cp build/android/ikernel "$O/lib/arm64-v8a/libikernel.so"
# The display link's two native pieces: the app's library and the relay a host of another user
# runs as the app's (tools/display-relay.c), a program named as a library so that it is unpacked.
NDK="${ANDROID_NDK:-$SDK/ndk/29.0.14206865}"
CC="$NDK/toolchains/llvm/prebuilt/$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)/bin/aarch64-linux-android29-clang"
"$CC" -O2 -Wall -Wextra -shared -fPIC -o "$O/lib/arm64-v8a/libidroidpanel.so" app/jni/display.c \
  -landroid -lnativewindow -llog -ldl
"$CC" -O2 -Wall -Wextra -fPIE -pie -o "$O/lib/arm64-v8a/libidroidrelay.so" tools/display-relay.c
(cd "$O" && zip -q base.apk lib/arm64-v8a/libikernel.so lib/arm64-v8a/libidroidpanel.so lib/arm64-v8a/libidroidrelay.so)
# Hardware rendering, where it is built (scripts/build-gpu.sh; gpu/README.md): the GPU's
# host, its library and the library's compile helper, programs named as libraries like
# ikernel, without their debug information; and iOS's side, the Metal bundle, as assets
# the app puts into the root (app/src/.../Gpu.java).
if [ -f build/gpu/host/bin/gpu-host ] && { [ -d build/gpu/bundle/reims-graphics.bundle ] || [ -d build/gpu/bundle-mac/reims-graphics.bundle ]; }; then
  STRIP="$(dirname "$CC")/llvm-strip"
  "$STRIP" -o "$O/lib/arm64-v8a/libgpuhost.so" build/gpu/host/bin/gpu-host
  "$STRIP" -o "$O/lib/arm64-v8a/libreims_vgpu.so" build/gpu/host/lib/libreims_vgpu.so
  "$STRIP" -o "$O/lib/arm64-v8a/libreims_vgpu_compile.so" build/gpu/host/bin/reims-vgpu-compile
  GPU_ASSETS=""
  if [ -d build/gpu/bundle/reims-graphics.bundle ]; then
    mkdir -p "$O/assets/gpu"
    cp -R build/gpu/bundle/reims-graphics.bundle "$O/assets/gpu/"
    GPU_ASSETS="$GPU_ASSETS assets/gpu"
  fi
  # The watch's (build-gpu.sh bundle), where it is built.
  if [ -d build/gpu/bundle-watch/reims-graphics.bundle ]; then
    mkdir -p "$O/assets/gpu-watch"
    cp -R build/gpu/bundle-watch/reims-graphics.bundle "$O/assets/gpu-watch/"
    GPU_ASSETS="$GPU_ASSETS assets/gpu-watch"
  fi
  # macOS Metal bundle (Contents/MacOS layout), where it is built.
  if [ -d build/gpu/bundle-mac/reims-graphics.bundle ]; then
    mkdir -p "$O/assets/gpu-mac"
    cp -R build/gpu/bundle-mac/reims-graphics.bundle "$O/assets/gpu-mac/"
    GPU_ASSETS="$GPU_ASSETS assets/gpu-mac"
  fi
  (cd "$O" && zip -q -r base.apk lib/arm64-v8a/libgpuhost.so lib/arm64-v8a/libreims_vgpu.so \
    lib/arm64-v8a/libreims_vgpu_compile.so $GPU_ASSETS)
  # The Vulkan adapter works with the system driver even in builds without Mesa.
  if [ -f build/gpu/driver/libidroid_vulkan.so ]; then
    cp build/gpu/driver/*.so "$O/lib/arm64-v8a/"
    DRIVER_LIBS="$(cd build/gpu/driver && ls *.so | sed 's|^|lib/arm64-v8a/|')"
    (cd "$O" && zip -q base.apk $DRIVER_LIBS)
  else
    echo "build-apk.sh: no build/gpu/driver: no Vulkan adapter or bundled Mesa driver"
  fi
else
  echo "build-apk.sh: no build/gpu: the app will draw on the CPU"
fi
# The firmware's preparation on the device (tools/fwprep, Go with cgo for LZFSE): what the
# app's first-run guide runs after the download (app/src/.../FirmwareInstall.java).
if command -v go >/dev/null; then
  scripts/build-fwprep.sh android
  cp build/android/fwprep "$O/lib/arm64-v8a/libfwprep.so"
  (cd "$O" && zip -q base.apk lib/arm64-v8a/libfwprep.so)
  # The licenses of what it links, Go's and the modules' (the module cache writes a capital
  # as "!" and the small letter), for the settings' license page (SettingsActivity).
  MODS="$(go env GOMODCACHE)"
  mkdir -p "$O/assets"
  {
    echo "== Go $(go env GOVERSION)"
    go_lic=""
    for cand in "$(go env GOROOT)/LICENSE" /usr/share/licenses/golang/LICENSE /usr/share/doc/golang/copyright; do
      if [ -f "$cand" ]; then go_lic="$cand"; break; fi
    done
    if [ -n "$go_lic" ]; then cat "$go_lic"; else echo "(Go BSD-3-Clause license: https://go.dev/LICENSE)"; fi
    echo
    go version -m build/android/fwprep | awk '$1 == "dep" { print $2, $3 }' | while read -r mod ver; do
      dir="$MODS/$(echo "$mod" | sed 's/[A-Z]/!&/g' | tr 'A-Z' 'a-z')@$ver"
      lic="$(ls "$dir"/LICENSE* "$dir"/LICENCE* "$dir"/COPYING* "$dir"/UNLICENSE* 2>/dev/null | head -1)"
      echo "== $mod $ver"
      if [ -n "$lic" ]; then cat "$lic"; else echo "(no license file: https://pkg.go.dev/$mod@$ver)"; fi
      echo
    done
  } > "$O/assets/NOTICES.txt"
  (cd "$O" && zip -q base.apk assets/NOTICES.txt)
else
  echo "build-apk.sh: no Go: the app cannot prepare a downloaded firmware"
fi
# Both the standalone shim and a full driver build carry license notices.
if [ -f "$O/lib/arm64-v8a/libidroid_vulkan.so" ]; then
  mkdir -p "$O/assets"
  cat build/gpu/driver/LICENSES.txt >> "$O/assets/NOTICES.txt"
  (cd "$O" && zip -q base.apk assets/NOTICES.txt)
fi
if [ -f build/camera/ISP.mediacapture ]; then
  mkdir -p "$O/assets/camera"
  cp build/camera/ISP.mediacapture "$O/assets/camera/"
  (cd "$O" && zip -q base.apk assets/camera/ISP.mediacapture)
else
  echo "build-apk.sh: no build/camera/ISP.mediacapture: guest camera unavailable"
fi
# The speaker's driver (scripts/build-audio.sh), which the app puts into the root at every boot
# (app/src/.../GuestFiles.java).
if [ -f build/guest-audio/iDroidAudio.driver/iDroidAudio ]; then
  mkdir -p "$O/assets/audio"
  cp -R build/guest-audio/iDroidAudio.driver "$O/assets/audio/"
  (cd "$O" && zip -q -r base.apk assets/audio)
else
  echo "build-apk.sh: no build/guest-audio: iOS will have no sound device"
fi
if [ -f build/guest-audio-mac/iDroidAudio.driver/Contents/MacOS/iDroidAudio ]; then
  mkdir -p "$O/assets/audio-mac"
  cp -R build/guest-audio-mac/iDroidAudio.driver "$O/assets/audio-mac/"
  (cd "$O" && zip -q -r base.apk assets/audio-mac)
else
  echo "build-apk.sh: no build/guest-audio-mac: macOS will have no sound device"
fi
# GuestFiles installs the bundled daemons in /usr/libexec and registers their jobs.
mkdir -p "$O/assets/daemons"
for daemon in build/guest-installer/idroid-installd build/guest-dns/idroid-dns build/guest-location/idroid-location; do
  if [ -f "$daemon" ]; then
    cp "$daemon" "$O/assets/daemons/"
  else
    echo "build-apk.sh: no $daemon"
  fi
done
(cd "$O" && zip -q -r base.apk assets/daemons)
if [ -f build/guest-dns/idroid-dns-mac ]; then
  mkdir -p "$O/assets/daemons-mac"
  cp build/guest-dns/idroid-dns-mac "$O/assets/daemons-mac/idroid-dns"
  (cd "$O" && zip -q -r base.apk assets/daemons-mac)
else
  echo "build-apk.sh: no build/guest-dns/idroid-dns-mac"
fi
if [ -d build/guest-installer/share ]; then
  mkdir -p "$O/assets/share"
  cp -R build/guest-installer/share/Payload "$O/assets/share/"
  (cd "$O" && zip -q -r base.apk assets/share)
fi
# The app's own license, for the settings' license page.
mkdir -p "$O/assets" && cp LICENSE "$O/assets/LICENSE"
(cd "$O" && zip -q base.apk assets/LICENSE)
"$BT/zipalign" -f 4 "$O/base.apk" "$O/aligned.apk"
# One signing key for every build, so a new build installs over the last one. The passwords are
# IDROID_KEYSTORE_PASS and IDROID_KEY_PASS: a build made here with the passwords it was made with
# installs over it, and a copy's key (scripts/fork-key.sh) is the same way. A phone's updates only
# arrive over a package signed with the key that package has: keep the key, and its passwords.
KS="${IDROID_KEYSTORE:-build/debug.keystore}"
STOREPASS="${IDROID_KEYSTORE_PASS:-android}"
KEYPASS="${IDROID_KEY_PASS:-$STOREPASS}"
ALIAS="${IDROID_KEY_ALIAS:-debug}"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storepass "$STOREPASS" -keypass "$KEYPASS" -alias "$ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=iDroid debug" >/dev/null 2>&1
fi
"$APKSIGNER" sign --ks "$KS" --ks-pass "pass:$STOREPASS" --key-pass "pass:$KEYPASS" \
  --ks-key-alias "$ALIAS" --out "$O/idroid.apk" "$O/aligned.apk"
ls -l "$O/idroid.apk"
echo "build-apk.sh: version $VERSION_NAME ($VERSION_CODE)"
