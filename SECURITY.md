# Security policy

## Reporting a vulnerability

Please **do not open a public issue**. Use GitHub's
[private vulnerability reporting](https://github.com/ImJstNickDev/lvs-sentinel/security/advisories/new)
instead. You will get an answer as soon as possible.

## Known limits

LVS Citadel and LVS Sentinel enforce licenses with Android's device-owner APIs, signed
commands and a full-screen lock. On the currently supported device the bootloader is
unlocked and the OS image uses the public AOSP test keys: someone with physical access
and the right skills can reflash the system and bypass the lock. Enforcement is designed
against normal use, not against a determined technician. A future custom image signed
with project keys and a relocked bootloader is planned to close this gap.
