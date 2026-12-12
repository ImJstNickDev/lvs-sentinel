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
> **Alpha.** Sentinel 0.10 covers milestones M2–M8: activation from the license QR code,
> device profile, revocation lock and unlock, maintenance with the technician PIN, kiosk,
> system commands, apps and self-update, live channel, diagnostics, stackshot, remote screen,
> file manager and terminal. Tested on one reference tablet (Lenovo TB-8505F); it works with
> LVS Citadel 0.4. The platform design and the wire protocol live in the
> [LVS Citadel repository](https://github.com/ImJstNickDev/lvs-citadel/tree/main/docs).

## What it does

Sentinel ships preinstalled in every LVS OS image and becomes the tablet's **device owner**
during Android's first-run setup.

- **Device profile.** Sentinel applies the profile that Citadel wrote into the image:
  settings, display density, dark theme, colour mode, gesture navigation, time zone, device
  name, Home app, wallpapers with the device ID, app installs and disabled packages. No adb,
  no manual steps. It starts right after activation, while the setup wizard is still open,
  so the Home is ready when the wizard ends; only the disabled packages wait for its end.
  (On LvOS the setup wizard already applies the profile's look at first boot, so nothing
  changes on screen.)
- **License activation in the setup wizard.** The wizard's order on LvOS is Welcome,
  language, Wi-Fi, **LVS license**, date and time, screen lock. The license step scans the QR
  code (or takes the typed code); Citadel validates it and the tablet is activated — for
  good, even when offline afterwards. There is no way back from this step: its left button
  opens the Wi-Fi picker instead, for a tablet that is still offline.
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
| Device profile (`/product/etc/lvs/profile.json`) applied after setup; apps from `/product/etc/lvs/apps/` installed as normal apps | 0.2 (verified on the reference tablet) |
| Profile applied during the wizard right after activation (only disabled packages wait for its end); no back from the license step; `lineage_secure` settings | 0.2.3–0.2.5 (verified on fresh installs of LvOS 2026.12.5–6) |
| Device-owner restrictions outside maintenance (factory reset, safe mode, installs, app control, users, date and time, language, accounts, VPN, private DNS, network reset, USB file transfer, default apps; USB debugging except on development images) | 0.3 |
| Maintenance: technician PIN (PBKDF2 hash from Citadel, lockout after 5 tries) or a request from Citadel; 15 min to unlimited, optional USB debugging, fixed notification with "End", restored after reboots | 0.3 |
| Revocation lock: lock screen as Home app in lock task, kept across reboots, maintenance refused; unlock online, with the signed unlock QR code or the 12-character unlock code | 0.4 |
| Kiosk from Citadel (off / shortcut / fixed) with WebView Kiosk's managed configuration: fixed = Home app in lock task, reopened at boot; way out = Volume up + Volume down for 3 s and the PIN (maintenance suspends it); WebView Kiosk's settings behind a random password, open without one in maintenance; "LVS Kiosk" tile; remote restart | 0.5 |
| System commands from Citadel (restart, power off, message, brightness, volume, screen timeout, time zone, Wi-Fi add/remove, Bluetooth name, Citadel address); wireless debugging in maintenance (LVS key, no pairing, port found with mDNS); quick actions (restart, restart kiosk, Android settings and Citadel address in maintenance); "LVS" tile with ID and IP; every privileged and runtime permission it can hold | 0.6 |
| Apps from Citadel: inventory, install/update from the catalogue (SHA-256 checked, no prompt), uninstall, enable/disable, open, close, runtime permissions, block uninstall; Sentinel updates itself; only one Home screen enabled at a time (kiosk, profile Home, revocation lock) | 0.7 |
| Live channel to Citadel (WebSocket kept by a `systemExempted` foreground service, signed with the device key): commands and results in about a second; real-time terminal (`sh` as Sentinel's user, Owner only, authorized by the instance key); shell command | 0.8 |
| Diagnostics: screenshot on request (a short-lived accessibility service, no notice on the tablet), system log (`logcat`; the full log of every app through LVS Logs), adb tunnel through Citadel during maintenance | 0.9 |
| Wi-Fi scan for Citadel (`wifi_scan`, done by LVS Logs 1.1: visible and saved networks), WPA3-only and enhanced-open networks | 0.9.8 |
| Wi-Fi network details and settings from Citadel (`wifi_update`: IP DHCP/static with DNS, proxy, MAC privacy, metered, auto-connect, hidden, password; done by LVS Logs 1.2 as the system user). Failsafe for every Wi-Fi change: snapshot before, confirmed by a check-in to Citadel at least 90 s later, otherwise restored after 10 minutes (also across reboots); forgetting the network in use needs another saved network in range. Calls to LVS Logs through an unstable provider reference (updating LVS Logs no longer stops Sentinel) | 0.9.10 |
| Stackshot (`stackshot`): measurements every 500 ms for 15 s, 1 or 5 min, screenshots along the way, logs, reports and dumpsys of the window (LVS Logs 1.3), sent to Citadel as a zip on the live channel with progress messages; `cmd_last` in the status so Citadel can renumber commands after a restore | 0.9.11 |
| Remote screen for Citadel: LVS Logs 1.4 mirrors the display (virtual display, no MediaProjection: nothing on the tablet) and encodes it in H.264 with the hardware encoder; Sentinel carries it on its own WebSocket (`/api/v1/screen`) and passes touches, keys and text back to LVS Logs; frames dropped and a key frame asked for when the network falls behind. LVS Logs 1.4.1 marks the stream Constrained Baseline (Firefox with VA-API refused plain Baseline) | 0.9.12 |
| File manager for Citadel: the shared storage handled by LVS Logs 1.5 (list, folders, rename, move, delete, thumbnails, files and zips read through pipes, uploads written to a temporary file first); Sentinel carries it on its own WebSocket (`/api/v1/files`); the WebSocket client now also receives binary messages, with a bounded queue. Android's Private DNS (mode, host, in use) in the status, shown read-only on Citadel | 0.9.13 |
| Clear reasons when Citadel cannot be reached (no network, wrong date, certificate, name not found, refused, time out, proxy, not a Citadel, revoked) with what to do, on the status screen and in the activation step; diagnostics in maintenance (image number, address in the image, last attempt, failures, network, date, error code). The image's build number (from `lvs.json`, Citadel 0.5) reported as `image_build`. A new image's profile applied right at boot instead of waiting for the job | 0.11 (device test pending) |

## Built to be light

| Choice | Why |
|---|---|
| Classic Android Views, no Jetpack Compose | Smaller APK, lower memory |
| Platform `HttpURLConnection` and `org.json` | No networking or JSON libraries |
| Adaptive polling with inexact alarms | No resident connection; the OS batches wake-ups |
| One-shot `JobScheduler` jobs that need a network | Offline, the next check-in simply waits for connectivity |
| APK size | **141 KB** (R8, Kotlin, ZXing core); target < 1 MB, reported by CI |

Every feature is measured on the device (CPU, RAM, battery, traffic) before it is merged.

## Requirements

- Lenovo Tab M8 (TB-8505F) running the LVS OS image (LineageOS 21 GSI based).
- Installed as a privileged system app, signed with the project's private key, by the LVS image builder. Sentinel
  is not meant to be installed from an app store.
- Platform files in the OS release, kept in [`system/`](system/): the device-policy role
  overlay (`LvsDpmRoleOverlay.apk`, source in `system/role-overlay/`, names Sentinel's
  certificate), the hidden-API sysconfig entry and the privapp permissions.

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

### LVS Logs (`logs/`)

A small helper that gives Sentinel the full system log and the Wi-Fi networks: Android 13+
gives other apps only their own log lines without a consent on screen, and lists Wi-Fi
networks only with location permissions a device owner cannot grant itself here; neither limit
applies to the `system` user. It runs as
`android.uid.system`, so it must be signed with the platform key of the tablet's image (for
the current GSI, the public AOSP test key), kept outside the repository:

```sh
./gradlew :logs:assembleRelease -PLVS_PLATFORM_KEYSTORE=/path/to/platform.p12 \
    -PLVS_PLATFORM_KEYSTORE_PASS_FILE=/path/to/platform.pass
```

Its calls (`content://org.lvs.logs`: `logcat`; `stack_sample` and `stack_dump` for stackshots
(since 1.3: `/proc` where SELinux allows, events, dropbox, a fixed dumpsys allowlist);
`screen_start`, `screen_stop`, `screen_input` for the remote screen (since 1.4); `files_op`, `files_thumb`,
`files_read`, `files_write` for the file manager (since 1.5); `wifi_scan`, `wifi_update`, `wifi_forget`,
`wifi_snapshot`, `wifi_restore`, `wifi_commit`; the snapshot with the Wi-Fi keys stays in its own
storage) answer only to LVS Sentinel signed
with the project key (certificate SHA-256 in `LogsProvider.kt`). Install and update it from
Citadel like any app.

### Development against a local Citadel

Sentinel accepts plain HTTP only for `localhost` / `127.0.0.1`. Run Citadel on the PC with
`CITADEL_PUBLIC_URL=http://127.0.0.1:8000`, put the license file downloaded from the panel at
`/system/product/etc/lvs/lvs.json`, then `adb reverse tcp:8000 tcp:8000`.

## Languages

English and Italian, following the system language.

## License

[GNU AGPL-3.0](LICENSE).
