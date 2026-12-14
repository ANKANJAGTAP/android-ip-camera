# IP Camera Boot (Direct Boot build)

This fork adds a build of Android IP Camera that starts after a reboot or power-on
**before anyone enters the PIN**: the web server, camera, microphone, OpenTunnel link and
continuous recording all come back on their own. It installs next to the official app as
**IP Camera Boot** (`com.github.digitallyrefined.androidipcamera.directboot`).

## What changes

- `LOCKED_BOOT_COMPLETED` starts a black activity over the lock screen
  (`LockedBootActivity`), which starts the streaming service. Android only lets a camera
  service start from a visible activity, so this is what makes pre-PIN capture possible. The
  window closes itself after the first unlock.
- Settings, logins, the TLS key, the OpenTunnel identity and recordings live in
  device-protected storage, readable before the first unlock (`PreUnlockCamera`,
  `CameraApplication`). Recordings are kept in app-private storage and served from the
  dashboard's Files page.
- Before the first unlock the camera uses the Camera1 backend, because CameraX cannot start
  then.
- Defaults for this build: port 4445, start on boot, continuous recording.
- Power off / Restart: the current clip is finalized when Android announces the shutdown, so
  it stays playable.
- Logins: requests without credentials always get the login prompt (no more
  `429 Too Many Requests` behind OpenTunnel, where every visitor shares one address). Wrong
  passwords are still rejected and slowed down.
- FTP upload skips clips that finish before the first unlock (WorkManager starts only after it).

## Build

```bash
./gradlew -PpreUnlockPilot -PenableAbiSplits=false :app:assembleDebug
```

## Phone setup (Xiaomi / MIUI)

1. Install, open the app once, grant camera, microphone and notifications.
2. Settings → Apps → IP Camera Boot → Other permissions: set **Show on Lock screen**,
   **Open new windows while running in the background** and **Display pop-up windows** to
   *Always allow*. Set them here, not with `appops`: MIUI's Security app rewrites appops
   from its own list after each unlock.
3. In the app's settings: enable TLS, set a login, keep **Start on boot** on.
4. Do not let another camera app start on boot; it takes the camera after the unlock.

Tested on a Mi 11X (Android 13, MIUI): server, video, audio, recording and the OpenTunnel
link all work after a restart with the PIN screen untouched, and survive screen-off and unlock.
