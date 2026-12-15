# S24U iDroid

A fork of [iDroid](https://github.com/tiann/idroid) (by tiann) that installs **alongside** the original iDroid and **reuses the already-downloaded iOS firmware** instead of downloading ~11 GB again.

## Why this fork?

iDroid runs iOS natively on arm64 Android — no CPU emulation. This fork exists to:

1. **Run side-by-side** with the original iDroid (`dev.s24u.idroid` vs `dev.idroid.panel`)
2. **Detect existing firmware** — finds the iOS 27 installation that the original iDroid already downloaded and uses it
3. **Optimize for S24U** — once firmware detection works, performance tuning for the Samsung Galaxy S24 Ultra

## How firmware detection works

The fork's `FirmwareLocator` checks these paths in order:

| Priority | Path | Notes |
|---|---|---|
| 1 | `getFilesDir()` | Our own data dir (if firmware was copied here) |
| 2 | `getExternalFilesDir(null)` | External app-specific storage |
| 3 | `/sdcard/Android/data/dev.idroid.panel/files/` | Original iDroid's external storage |
| 4 | `/sdcard/idroid`, `/sdcard/iDroid` | User-friendly paths on external storage |
| 5 | `/data/data/dev.idroid.panel/files/` | Original iDroid's internal storage (needs root or `adb run-as`) |
| 6 | User-configured path | Set via SharedPreferences `firmware_path` |

The first directory containing `root/sbin/launchd` is used as the firmware home.

## How to use

1. **Install the original iDroid** and let it download iOS 27 (as you normally would)
2. **Install this fork** — it will detect the firmware and skip the download
3. If the fork can't find the firmware automatically:
   - Copy the firmware directory from iDroid's storage to a path on `/sdcard/`
   - Or set the path via the app's settings (if the UI is added)
   - Or run with `adb run-as dev.idroid.panel` to make the internal storage accessible

## Building

The build mirrors upstream iDroid's CI:

```sh
# On a Mac (Xcode SDK parts)
scripts/build-camera.sh
scripts/build-audio.sh
scripts/build-installer.sh
scripts/build-dns.sh
scripts/build-location.sh
scripts/gpu-sources.sh reims-vgpu
scripts/build-gpu.sh bundle

# On Linux (ikernel, GPU, APK assembly)
scripts/build.sh          # ikernel native library
scripts/build-gpu.sh lib host
scripts/build-gpu.sh driver
scripts/build-apk.sh      # outputs build/apk/s24u-idroid.apk
```

Or let CI do it: push to `main` and the APK workflow builds automatically.

## License

GPL-3.0-or-later, same as upstream iDroid.
