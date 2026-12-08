<div align="center">

# LVS Sentinel

**Lightweight Android device-owner agent for LVS tablets.**
Kiosk mode, PIN-protected maintenance, license enforcement and remote commands from
[LVS Citadel](https://github.com/ImJstNickDev/lvs-citadel).

[![License: AGPL-3.0](https://img.shields.io/badge/license-AGPL--3.0-blue.svg)](LICENSE)
[![Status: design](https://img.shields.io/badge/status-design%20phase-orange.svg)](https://github.com/ImJstNickDev/lvs-citadel/blob/main/docs/design.md)
![Android 14](https://img.shields.io/badge/Android-14-3DDC84.svg?logo=android&logoColor=white)

[Platform design](https://github.com/ImJstNickDev/lvs-citadel/blob/main/docs/design.md) · [Control panel: LVS Citadel](https://github.com/ImJstNickDev/lvs-citadel)

</div>

> [!WARNING]
> **Early design phase.** No release yet. The full platform design lives in the
> [LVS Citadel repository](https://github.com/ImJstNickDev/lvs-citadel/blob/main/docs/design.md).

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

## Built to be light

| Choice | Why |
|---|---|
| Classic Android Views, no Jetpack Compose | Smaller APK, lower memory |
| Platform `HttpURLConnection` and `org.json` | No networking or JSON libraries |
| Adaptive polling with inexact alarms | No resident connection; the OS batches wake-ups |
| Target APK size < 1 MB | Measured on every release |

Every feature is measured on the device (CPU, RAM, battery, traffic) before it is merged.

## Requirements

- Lenovo Tab M8 (TB-8505F) running the LVS OS image (LineageOS 21 GSI based).
- Installed as a privileged system app, signed with the project's private key, by the LVS image builder. Sentinel
  is not meant to be installed from an app store.

## Languages

English and Italian, following the system language.

## License

[GNU AGPL-3.0](LICENSE).
