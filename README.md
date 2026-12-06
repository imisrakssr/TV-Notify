# TV Notify

Your phone's notifications and incoming calls on the TV, as Windows 11-style toasts, over your own Wi-Fi.
No cloud, no Bluetooth. **One APK**: install it on the phone (sender) and on the TV (receiver); it picks the
right screen by itself (Android TV → receiver, everything else → sender).

## Setup

1. **TV** (Mi TV Stick / Android TV): install the APK, open TV Notify once. Android TV hides the overlay
   permission, so on the PC run `tools/grant-tv-notify.bat` (copy it into the platform-tools folder):
   ```
   adb connect 192.168.0.5
   adb shell appops set com.israk.tvnotify SYSTEM_ALERT_WINDOW allow
   adb shell dumpsys deviceidle whitelist +com.israk.tvnotify
   ```
2. **Phone**: install the APK, open it → *Scan TV QR code* (or *Pair manually* with the PIN on the TV).
3. Allow **Notification access**. On Android 13+ a sideloaded app shows "Restricted setting":
   App info → ⋮ → *Allow restricted settings*, then try again.

## How it works

- TV runs a small TCP server (port 47800) advertised with NSD/mDNS (`_tvnotify._tcp`). One paired phone at a time,
  authenticated with a token issued after the PIN / QR pairing.
- Phone: `NotificationListenerService` filters (blocked apps, OTP masking, content mode — all set on the TV and
  applied on the phone, so hidden data never leaves it) and forwards one JSON line per notification.
- TV overlay: `TYPE_APPLICATION_OVERLAY`, non-focusable by default (**Passive**: video keeps every remote key).
  **Interactive** mode: while a toast is up, OK opens it, Back dismisses it.

## Build

GitHub Actions builds every push to `main` and publishes a release `v1.0.N` with `TVNotify-v1.0.N.apk`.
The in-app *Check for updates* reads those releases.

Made ❤️ by Israk Sisir
