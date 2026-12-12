# Building & Staging

How to build iDroid from source, package the Android APK, deploy from a computer with
`scripts/demo.sh`, and organize host-side firmware files under `work/`.

## Build requirements

- **macOS with Xcode:** the iOS SDK builds the components that run inside iOS
  (`guest/audio`, `guest/dns`, `guest/installer`, `tests/guest`, and the Metal bundle).
- **Android SDK & NDK:** Android SDK (platform 36, build-tools) and NDK 29.
- **Build tools:** CMake, Ninja, a JDK, Go (see `tools/fwprep/go.mod`), and Python 3
  ([`uv`](https://github.com/astral-sh/uv) for `fw/isa_census.py`).
- **Device communication:** `adb`.
- **Hardware rendering (optional):** Rust via `rustup` (nightly toolchain pinned by
  `reims-vgpu` with target `aarch64-linux-android`). See [gpu/README.md](../gpu/README.md)
  for full GPU build prerequisites.

Environment variables used by the scripts:

| Variable | Purpose |
| --- | --- |
| `ANDROID_HOME` | Path to the Android SDK |
| `ANDROID_NDK` | Path to Android NDK 29 |
| `ANDROID_SERIAL` | Target `adb` device serial (default: `emulator-5554`) |

## Building the APK

Build each component and pack the APK:

```sh
scripts/build.sh            # ikernel                   -> build/android/ikernel
scripts/build-camera.sh     # Camera2 guest provider  -> build/camera
scripts/build-audio.sh      # the speaker's driver      -> build/guest-audio
scripts/build-dns.sh        # DNS for Network.framework -> build/guest-dns
scripts/build-installer.sh  # the IPA installer         -> build/guest-installer
scripts/build-apk.sh        # the Android app           -> build/apk/idroid.apk
```

`scripts/build-apk.sh` also compiles `tools/fwprep` for Android (with Go) and packs whatever
has been built of the other components; if a piece is missing, it prints what the APK will
lack.

To build the APK **with GPU hardware rendering**, fetch and build the GPU stack before
`scripts/build-apk.sh` (details in [gpu/README.md](../gpu/README.md)):

```sh
scripts/gpu-sources.sh      # clones & patches work/src/{reims-vgpu,metal2vulkan}
scripts/build-gpu.sh        # builds library, Metal bundle, and gpu-host -> build/gpu/
scripts/build.sh
scripts/build-audio.sh
scripts/build-dns.sh
scripts/build-installer.sh
scripts/build-apk.sh
```

> **Signing note:** The project's release signing key is private (`KNOWN-ISSUES.md`). Local
> builds use your local keystore; if you distribute a modified build, change the app name,
> package name, and icon as required by [TRADEMARKS.md](../TRADEMARKS.md).

### A copy beside the release, on the same iOS

A build of changed code is not signed with the project's key, so Android will not install it over
a release: an update takes the same package name and the same key. Uninstalling the release to
install the build takes the firmware with it (the iOS is the app's own data directory, about
28 GB, prepared once). The way to run a build and keep that iOS is a second app beside the
release, with the iOS moved into it:

```sh
IDROID_FORK=1 IDROID_LABEL="iDroid Fork" scripts/build-apk.sh   # build/apk/idroid.apk
scripts/fork-root.sh                                            # install it, move the iOS in
```

The build has a package name of its own (`IDROID_PACKAGE`, `dev.idroid.panel.fork` by default),
the label above in the launcher, and an `android:sharedUserId` of its own. `scripts/fork-root.sh`
then takes the iOS out of the release's data directory over `adb` (`run-as`, as
`scripts/demo.sh` writes there), uninstalls the release, installs the copy, and unpacks the iOS
into the copy's own directory, with the markers, the registry and the speaker's driver that
`scripts/demo.sh` would have made. Nothing is downloaded: the firmware is the one the release
already had. `scripts/fork-root.sh --stage DIR` takes it from an unpacked IPSW on the machine
instead, for a phone whose release has no iOS of its own any more.

What to know about it:

- **The move is one-way unless the release is installed again.** The release's package goes
  (`adb uninstall`), and with it the copy of the iOS inside it; the copy has the only one after
  that. Installing the release again gives a fresh app with no iOS: it can be pointed at the
  copy's root the same way, in reverse, but the copy is the one that boots then.
- It needs room for two copies of the iOS for the while the move takes (about 28 GB free in
  `/data/local/tmp`, and whatever the filesystem needs on top).
- A phone with two packages of **one** user id can skip the move. Both apps' manifests carry one
  `android:sharedUserId` (`IDROID_SHARED_USER_ID=<the release's>`), and then the copy reads the
  release's directory as its own and boots it in place (`app/.../SharedRoot.java`): the firmware
  step offers it, and Settings' Setup guide is where it is offered again. That needs one key for
  both packages, so it is for a build signed with the project's key (a release of your own), not
  for a build of a pull request.
- The copy's own files are its own (its `files/`, its `ikernel.args`, its logs, its device and
  launcher settings, its cache), so the two can be installed at once; but the iOS is one, so run
  one at a time. The links' ports start past the other's (`PanelLink.firstStep`) and the GPU's
  socket is the package's, so a copy started beside the release does not take its links.
- The iOS in the copy is the release's, daemons and Metal bundle included; a change to `guest/`
  or to the GPU bundle needs those files put there again (the copy's own boot installs what its
  package carries, into a root that is its own).

## Deploying from a computer (`scripts/demo.sh`)

```sh
scripts/demo.sh             # install APK, stage firmware if needed, and open the app
scripts/demo.sh stop        # stop iOS and the app
```

What `scripts/demo.sh` does:

- Installs `build/apk/idroid.apk` over `adb` and launches `dev.idroid.panel`.
- If the app does not have a root yet, stages one into the app's data directory (the debug
  build is debuggable, so `run-as` can write there): copies the System volume from
  `/data/local/tmp/idroid/root` and creates a fresh Data volume from
  `work/rootfs/private/var`.
- On every run, regenerates the IOKit registry from `work/fw/dt/d27ap.dtree` and brings Data
  volume preparation (`fwprep data`) up to date.
- Lifts Android's child-process ("phantom process") limit with `device_config` (this is a
  device-wide setting and persists).

Marker files in the app's `files/` directory (useful during development):

| File | Effect |
| --- | --- |
| `files/setup-by-script` | Written by `demo.sh`; skips the first-run setup guide and boots directly |
| `files/setup-ignore-space` | Allows the first-run guide to proceed without the required free storage check |
| `files/no-gpu` | Forces CPU rendering even on a GPU-capable build/device |

## Host-side firmware files (`work/`)

Some host scripts expect the firmware (`iOS 27.2.1` / `24B156` for `iPhone14,7`) under the
git-ignored `work/` directory:

| Path | What | Used by |
| --- | --- | --- |
| `work/fw/24B156-iPhone14,7/…/dyld_shared_cache_arm64e*` | The shared cache as shipped in the IPSW | `scripts/sym.sh` |
| `work/cache/24B156/` | The prepared shared cache: `build/host/fwprep cache -from CACHE_DIR work/cache/24B156` (build host `fwprep` via `scripts/build-fwprep.sh host`) | `fwprep cache -patch-only` |
| `work/fw/dt/d27ap.dtree` | The phone's device tree | `scripts/boot.sh`, `scripts/demo.sh` |
| `work/rootfs/` | The unpacked root filesystem | `scripts/demo.sh` (when staging a root) |

### Inspecting IPSW images with `fwprep`

`build/host/fwprep` (built by `scripts/build-fwprep.sh host`) can inspect and unpack AEA
archives and APFS images directly on macOS ([`ipsw`](https://github.com/blacktop/ipsw) works
too):

```sh
build/host/fwprep ls IMAGE.aea [PATH]
build/host/fwprep extract IMAGE.aea DEST [PATH]
build/host/fwprep decrypt IMAGE.aea OUT
```
