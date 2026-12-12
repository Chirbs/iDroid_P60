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

A build of changed code cannot install over a release unless it is signed with the project's
key. Removing the release to install the build takes the firmware with it (it is the app's own
data directory, about 28 GB, prepared once). The way to run a build beside the release is a
second app of the same user:

```sh
IDROID_FORK=1 IDROID_LABEL="iDroid Fork" scripts/build-apk.sh   # -> build/apk/idroid.apk
```

That build has a package name of its own (`IDROID_PACKAGE`, `dev.idroid.panel.fork` by
default), the label above in the launcher, and the release's `android:sharedUserId`
(`IDROID_SHARED_USER_ID`, `dev.idroid.panel`). Because the two carry one user id, the system
installs them as one user: each sees the other's directory as its own files, and the copy's
firmware step (Setup guide in Settings) offers **the iOS at /data/user/0/dev.idroid.panel/files/root**,
which it then boots (`--root`, app/.../SharedRoot.java). Nothing is downloaded or unpacked a
second time.

What to know about it:

- **The copy has to be signed with the release's key.** One user is one key: with another key
  the copy cannot be installed beside the release at all (`INSTALL_FAILED_SHARED_USER_INCOMPATIBLE`),
  and with the project's key it installs without touching the release. A pull request's build
  (signed with a key made for the run) needs the same flag set with `IDROID_SHARED_USER_ID` of
  its own, and then it has no iOS to share.
- **One user is one installed set.** Installing either over the other replaces them both, and
  removing one removes both, with the iOS. That is what makes the two incompatible with a
  release that was not built with the flag: a release from before this change has no
  `sharedUserId`, so a copy cannot join it, and installing this build over such a release
  needs the firmware prepared again.
- The copy reads the release's root, it does not write it: the daemons, the Metal bundle and
  the camera provider in the root stay the release's, so a change to `guest/` or to the GPU
  bundle needs the release rebuilt too. What is the copy's own lives in its own directory
  (`ikernel.args`, `ikernel.log`, `gpu-host.log`, the device and launcher settings).
- One iOS, one system at a time: the two share its Data volume, its Home Screen and its links,
  so run one and stop it before starting the other.
- The links' ports and the GPU's socket are the app's own (the copy's start past the
  release's), so a copy started while the release runs does not take the release's links.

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
