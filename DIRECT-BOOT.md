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

## Background operation

Home and removing the camera window from Recents leave its foreground service running. The
app asks for confirmation before its Exit button stops the camera. For a mounted Xiaomi,
enable **Background autostart** and set the app’s battery setting to **No restrictions**.
Android’s Force stop and the notification’s Stop action end the camera until it is opened again.

## Dashboard alerts and installation

The dashboard shows a warning if the camera loses charger power, including a low-battery state
at 20% or less. The alert is shown inside the open dashboard. Installing the dashboard doesn't
send notifications when it is closed.

Open **Camera Viewer** from the dashboard header, or go to `/viewer/` on any of your
cameras. Add each camera's HTTPS address and a name once. Select its name to switch feeds.
Only the selected camera plays in the viewer. Give each camera its own name and login. The
viewer stores device names and addresses in the current browser. On your own viewer, use
**Keep me signed in on this device** once per camera. The viewer remembers a revocable login
token, while the camera retains the password. It expires after 30 days of inactivity or when
the camera password changes. Use **Manage device → Sign out** on a shared viewer.

On iPhone or iPad, open the viewer in Safari and use **Share → Add to Home Screen → Open as Web App**.
In Chrome on Android, use **Install app** or **Add to Home screen**. Chrome and Edge on desktop can
install it from their browser menu. Install once from the same camera address you normally use
to open the viewer. The device list and installation screen can load offline after the first visit.
Live video, audio and recordings require a connection to the selected camera.

## Light-based torch

In the dashboard, open **Camera → Automatic night mode**, choose **LUX (ambient light sensor)**,
and set **Torch → On while dark**. The threshold and current sensor reading appear beside the
trigger. It waits for stable darkness before switching on and uses a higher threshold for the
daylight transition. If the lit sensor says the room is bright, it briefly checks the light with
the flashlight off to distinguish real daylight from reflections. Test the sensor with the phone
in its mount and keep its ambient-light sensor clear.

If the screen faces a wall, select **Camera AE** with the rear camera and set **Torch → On while dark**.
The scene meter uses the camera's live frames and exposure. Once lit, the torch briefly switches off
about every two minutes to sample the scene in its own light. Two separate bright checks turn the
torch off. The recording continues through the checks and may briefly dim.


## Backblaze B2 cloud backup

1. Create a private B2 bucket for camera clips. Under **Lifecycle Rules**, set a rule covering
   the camera folders (for example `cameras/`). Set **days from uploading to hiding** to **15** and
   **days from hiding to deleting** to **1**. Clips are visible for 15 days from upload and B2
   permanently deletes them after one more day. The camera checks the bucket and rule before
   uploading. B2 runs the lifecycle rule even when the phones are offline.
2. Create a Backblaze application key restricted to that bucket. It needs `listBuckets`,
   `listFiles` and `writeFiles`. Use distinct folders such as `cameras/front-door` and
   `cameras/inside`. Each key can also be restricted to its camera folder.
3. On each camera phone, open **Settings → Recording → Backblaze B2 backup**, enter the bucket,
   folder, key ID and key, then enable backup. The key is stored in Android's encrypted
   preferences. View queue and upload status in the **Recordings** tab of the dashboard.

New, finalized clips enter a persistent queue. Uploads start on validated Wi-Fi, resume after
outages, and can run before the first PIN unlock while IP Camera Boot is active. B2 verifies the
clip checksum, and a retry checks for the same uploaded file first. Uploading doesn't remove the
local copy. Local cleanup frees already uploaded clips first, but can remove queued clips if it
runs out of space. Playback of B2 copies uses Backblaze's private bucket interface.
