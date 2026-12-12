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

A build of changed code is not signed with the project's key, so it cannot install over a
release: Android takes an update only from the same package name and the same key. Removing the
release to install the build takes the firmware with it (it is the app's own data directory,
about 28 GB, prepared once). The way to run a build while keeping the release's iOS is a second
app beside it:

```sh
IDROID_FORK=1 IDROID_LABEL="iDroid Fork" scripts/build-apk.sh   # -> build/apk/idroid.apk
```

That build has a package name of its own (`IDROID_PACKAGE`, `dev.idroid.panel.fork` by default),
the label above in the launcher, and its own `android:sharedUserId`; the release's manifest
carries `android:sharedUserId="dev.idroid.panel"`. The two then read the same root, the release's:
in the copy, Settings → Setup guide → the firmware step offers **Use the installed iOS**, which
finds the release's data directory with `run-as` (the release is debuggable) and keeps
`files/ios-from` pointing at its `root`; every boot of the copy passes that as `--root`
(app/.../SharedRoot.java). Nothing is downloaded or unpacked a second time.

What to know about it:

- The copy reads the release's root, it does not write it: the daemons, the Metal bundle and the
  camera provider in the root stay the release's, so a change to `guest/` or to the GPU bundle
  needs the release rebuilt too. What is the copy's own lives in its own directory
  (`ikernel.args`, `ikernel.log`, `gpu-host.log`, the device and launcher settings).
- One iOS, one system at a time: the two apps share its Data volume, its Home Screen and its
  links, so run one and stop it before starting the other.
- The links' ports and the GPU's socket are the app's own (the copy's start past the release's),
  so a copy that is started while the release runs does not take the release's links.
- Changing the package name or `sharedUserId` of a build that is installed needs it removed
  first, and removing the release removes the firmware with it. Point the copy at the root before
  uninstalling anything.
- `IDROID_SHARED_USER_ID` and `IDROID_PACKAGE` override the two names. Both apps being installed
  with different keys is fine: they are two packages, and only packages that share a
  `sharedUserId` must share a key.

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
