# Building & Staging

How to build iDroid from source, package the Android APK, deploy from a computer with
`scripts/demo.sh`, and organize host-side firmware files under `work/`.

## Build requirements

- **macOS with Xcode:** the iOS SDK builds the components that run inside iOS
  (`guest/audio`, `guest/camera`, `guest/clipboard`, `guest/dns`, `guest/installer`, `tests/guest`, and the Metal bundle).
- **Android SDK & NDK:** Android SDK (platform 37, build-tools) and NDK 29.
- **Build tools:** CMake, Ninja, a JDK, Go (see `tools/fwprep/go.mod`), and Python 3
  ([`uv`](https://github.com/astral-sh/uv) for `fw/isa_census.py`).
- **Firmware preparation:** `patch` and zlib headers (`patch zlib1g-dev` on Debian
  and Ubuntu). Xcode and the Android NDK ship zlib for their respective targets.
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
scripts/build-location.sh   # the location daemon       -> build/guest-location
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

### A copy of your own, beside the release

A build of changed code cannot install over a release unless it is signed with the release's key,
and the release's iOS is the release's own data directory. A copy stands beside it instead, with
nothing of it: its own package name, its own key, its own user id, its own directory, and its own
iOS, downloaded and prepared as the app's guide does it.

```sh
scripts/fork-key.sh                              # once: makes the copy's signing key
IDROID_FORK=1 IDROID_LABEL="iDroid Fork" scripts/build-apk.sh
adb install build/apk/idroid.apk
```

Or from a run: Actions → APK → Run workflow, with `fork` ticked.

**Why it does not touch the release.** A copy's manifest carries no `android:sharedUserId`, so the
system gives it a user id, a data directory and a process list of its own: it cannot read, write or
stop anything of another app, and the release's iOS is untouched and stays where it is. The guide
in the copy has no "use another app's iOS" step at all: an app with a user id of its own is alone
in it, so there is nothing to offer (`app/.../SharedRoot.java`).

**Updates.** Every build of the copy is signed with the key `scripts/fork-key.sh` made, so each
one installs over the last one (`adb install -r`, or tapping the APK). The key and its passwords
are the one thing to keep: `build/fork.key.txt` holds the passwords, and the script prints the
four repository secrets — `FORK_KEYSTORE` (the keystore, base64), `FORK_KEYSTORE_PASS`,
`FORK_KEY_PASS` and `FORK_KEY_ALIAS` — which is what makes a run's builds installable over each
other. A run without them still builds, and names its artifact `…-noupdate`: that build installs
over nothing, not even itself. The same four are `IDROID_KEYSTORE`, `IDROID_KEYSTORE_PASS`,
`IDROID_KEY_PASS` and `IDROID_KEY_ALIAS` for a build made on this machine. A run of the release's
own build (the `build` job) signs with the project's key from the repository secret
`ANDROID_KEYSTORE` — or `IDROID_KEYSTORE` with those same password names, where that is what the
key went into the secrets as.

**Space and time.** The copy downloads the firmware (~11 GB) and unpacks it (~28 GB) into its own
directory, exactly once, in its own guide. The release's copy is not reused, and not needed.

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

Use `scripts/build-fwprep.sh` for the host and Android builds. Both builds and the
Docker image use `tools/fwprep/with-apfs.sh` to apply `go-apfs.patch` to a temporary
copy of the module pinned in `go.mod`. This keeps the Go module cache intact.
Plain `go build` uses the upstream reader. To test the optimized reader locally,
run these commands in `tools/fwprep`.

```sh
./with-apfs.sh test ./...
./with-apfs.sh test -run '^TestReader' github.com/blacktop/go-apfs
```

`build/host/fwprep` (built by `scripts/build-fwprep.sh host`) can inspect and unpack AEA
archives and APFS images directly on macOS ([`ipsw`](https://github.com/blacktop/ipsw) works
too):

```sh
build/host/fwprep ls IMAGE.aea [PATH]
build/host/fwprep extract IMAGE.aea DEST [PATH]
build/host/fwprep decrypt IMAGE.aea OUT
```
