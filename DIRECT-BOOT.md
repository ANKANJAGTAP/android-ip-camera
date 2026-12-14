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

Local builds are signed with your own `~/.android/debug.keystore`; an APK signed with a
different key will not install over the copy on the phones.

## Builds

GitHub Actions ([`ip-camera-boot.yml`](.github/workflows/ip-camera-boot.yml)) runs the build
above on every push to `direct-boot` and every `v*` tag, and publishes the APK as a
[Release](https://github.com/ANKANJAGTAP/android-ip-camera/releases) (tag
`boot-<run>-<commit>`, or the `v*` tag) and as an artifact on the run's page.

- **Signing:** the `IP_CAMERA_BOOT_DEBUG_KEYSTORE` Actions secret holds the debug keystore the
  phones' copy was signed with (base64; certificate `CN=Android Debug`, SHA-256
  `4aaccde4f4586cfa16c650a28bf0087a07886c0581d11086198b3b63eff851f7`). The build stops if the
  secret is missing or the APK's signer differs. Keep a copy of that keystore somewhere safe:
  without it, updating means uninstalling, which deletes settings and recordings.
- **Obtainium:** add `https://github.com/ANKANJAGTAP/android-ip-camera`. The app's version
  stays `0.24.0` between builds, so Obtainium follows the release tag; let it turn off version
  detection if it asks.
- Upstream's workflows (website, Fastlane metadata, reproducible build, Dependabot) are
  disabled in this fork's Actions settings.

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
