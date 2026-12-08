<div align="center">

# LVS Sentinel

**Lightweight Android device-owner agent for LVS tablets.**
Kiosk mode, PIN-protected maintenance, license enforcement and remote commands from
[LVS Citadel](https://github.com/ImJstNickDev/lvs-citadel).

[![License: AGPL-3.0](https://img.shields.io/badge/license-AGPL--3.0-blue.svg)](LICENSE)
[![CI](https://github.com/ImJstNickDev/lvs-sentinel/actions/workflows/ci.yml/badge.svg)](https://github.com/ImJstNickDev/lvs-sentinel/actions/workflows/ci.yml)
[![Status: alpha](https://img.shields.io/badge/status-alpha-orange.svg)](#status)
![Android 14](https://img.shields.io/badge/Android-14-3DDC84.svg?logo=android&logoColor=white)

[Platform design](https://github.com/ImJstNickDev/lvs-citadel/blob/main/docs/design.md) · [Control panel: LVS Citadel](https://github.com/ImJstNickDev/lvs-citadel)

</div>

> [!WARNING]
> **Alpha.** Sentinel 0.1 activates a tablet with its license QR code and checks in with
> Citadel. Kiosk, maintenance, revocation lock and remote commands arrive in later
> milestones. The platform design and the wire protocol live in the
> [LVS Citadel repository](https://github.com/ImJstNickDev/lvs-citadel/tree/main/docs).

## What it does

Sentinel ships preinstalled in every LVS OS image and becomes the tablet's **device owner**
during Android's first-run setup.

- **License activation in the setup wizard.** Right after choosing a network, Android asks
  to scan the license QR code. Citadel validates it and the tablet is activated — for good,
  even when offline afterwards.
- **Revocation lock.** If Citadel revokes the license, the tablet locks into a full-screen
  lock that survives reboots, until it is unlocked online or with a signed offline QR or
  one-time code.
- **Kiosk mode**, per device: off, a shortcut to the kiosk app, or a locked kiosk that
  starts at boot.
- **Maintenance mode** behind a technician PIN: USB and wireless debugging on demand, for
  a set time or until switched off.
- **Remote commands** from Citadel: settings, apps, diagnostics, shell — every one signed
  by the Citadel instance key.

## Status

| Feature | State |
|---|---|
| License file in the image (`/system/product/etc/lvs/lvs.json`), verified against the instance key | 0.1 |
| "LVS license" step in Android's setup wizard: QR scan (Camera2 + ZXing) or typed code | 0.1 |
| Device key in the Android Keystore; signed activation and check-ins ([protocol](https://github.com/ImJstNickDev/lvs-citadel/blob/main/docs/protocol.md)) | 0.1 |
| Device owner through the device-policy role, set from the wizard step | 0.1 (end-to-end test on a fresh tablet in M3) |
| Revocation lock, offline unlock | M4 |
| Kiosk, maintenance mode, system commands | M5 |

## Built to be light

| Choice | Why |
|---|---|
| Classic Android Views, no Jetpack Compose | Smaller APK, lower memory |
| Platform `HttpURLConnection` and `org.json` | No networking or JSON libraries |
| Adaptive polling with inexact alarms | No resident connection; the OS batches wake-ups |
| One-shot `JobScheduler` jobs that need a network | Offline, the next check-in simply waits for connectivity |
| APK size | **126 KB** (R8, Kotlin, ZXing core); target < 1 MB, reported by CI |

Every feature is measured on the device (CPU, RAM, battery, traffic) before it is merged.

## Requirements

- Lenovo Tab M8 (TB-8505F) running the LVS OS image (LineageOS 21 GSI based).
- Installed as a privileged system app, signed with the project's private key, by the LVS image builder. Sentinel
  is not meant to be installed from an app store.

## Build

Requires JDK 17 and the Android SDK (platform 36).

```sh
./gradlew lintDebug testDebugUnitTest assembleRelease
```

Without signing settings the release APK is unsigned. Release builds for devices are signed
with the project key, which never enters the repository:

```sh
./gradlew assembleRelease -PLVS_KEYSTORE=/path/to/sentinel-release.p12 \
    -PLVS_KEYSTORE_PASS_FILE=/path/to/sentinel-release.pass
```

The device-policy role overlay pins the certificate's SHA-256, so an APK signed with another
key cannot become device owner.

### Development against a local Citadel

Sentinel accepts plain HTTP only for `localhost` / `127.0.0.1`. Run Citadel on the PC with
`CITADEL_PUBLIC_URL=http://127.0.0.1:8000`, put the license file downloaded from the panel at
`/system/product/etc/lvs/lvs.json`, then `adb reverse tcp:8000 tcp:8000`.

## Languages

English and Italian, following the system language.

## License

[GNU AGPL-3.0](LICENSE).
