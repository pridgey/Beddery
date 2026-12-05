# Tent glow (work in progress)

Stand a foldable as an A-frame tent (hinge on top, cover screen facing you) and Beddery shows the
screensaver on the cover screen while the inner screen, facing down into the tent, glows soft and warm.

Branch: `tent-glow`. Not merged to `main` yet. Builds (debug and release, lint clean) and unit tests
pass; the Shizuku route (steps 1–4 below) is written but **not yet tested on the phone** (step 5).

## What's proven (Xiaomi fold, HyperOS OS4.0, Android 17, 2026-12-04)

- **Tent detection works.** `TentPosture.isTent()` (in `system/TentGlow.kt`) uses the hinge-angle sensor
  plus gravity: the half holding the accelerometer leans by half the hinge angle, so
  `-gz / |g| ≈ sin(hinge / 2)`, with the inner screen facing down (`gz < 0`). Measured A-frame:
  hinge 54°, gravity (-0.25, -8.53, -4.44). Unit tests in `TentPostureTest`. The phone's own posture
  name can't be used: it calls an A-frame `HALF_OPENED`, same as a laptop fold, and that posture turns
  the inner screen on and the cover off.
- **The glow works** once both screens are on: the inner screen shows up as display 1 with
  `FLAG_PRESENTATION`, and a `Presentation` with a radial warm gradient (`GlowPresentation`) draws on it
  over the lock screen while `StandbyActivity` stays on the cover. Screenshots confirmed.
- **Both screens on = posture `OPENED_REVERSE_PRESENTATION` (id 6 on this phone).** Postures:
  0 CLOSED, 1 TENT, 2 HALF_OPENED, 3 OPENED, 4 OPENED_REVERSE, 5 OPENED_PRESENTATION,
  6 OPENED_REVERSE_PRESENTATION. `adb shell cmd device_state state 6` works while tented;
  `cmd device_state state reset` undoes it.

## What doesn't work (so don't retry)

- `DeviceStateManager.requestState` by reflection: blocked hidden API (`api=blocked`, test API).
- Jetpack WindowManager `WindowAreaController` (window 1.3.0): extensions load (vendor API level 10)
  but `windowAreaInfos` never emits on HyperOS. No dual-screen support exposed.
- `DisplayManager.getDisplays(DISPLAY_CATEGORY_PRESENTATION)` returns nothing; pick the display from
  `getDisplays()` (any display that isn't ours and is `STATE_ON`). Already done in `showIfReady()`.

## Plan: switch posture through Shizuku (steps 1–4 done)

The user has Shizuku 13.6 installed. Start it over USB with
`adb shell sh /storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh`
(or Shizuku app → Wireless debugging; needed again after each reboot).

1. Dependencies: `dev.rikka.shizuku:api` and `dev.rikka.shizuku:provider` (13.1.5) in
   `gradle/libs.versions.toml` + `app/build.gradle.kts`. Manifest, inside `<application>`:
   ```xml
   <provider android:name="rikka.shizuku.ShizukuProvider"
       android:authorities="${applicationId}.shizuku" android:multiprocess="false"
       android:enabled="true" android:exported="true"
       android:permission="android.permission.INTERACT_ACROSS_USERS_FULL" />
   ```
2. `system/ShizukuShell.kt` (written): status (not installed / not running / needs permission /
   ready), `requestPermission()`, `run(vararg cmd)` via Shizuku's private `newProcess` (reflection).
3. `TentGlow` (in `system/TentGlow.kt`):
   - Replace `requestBothScreens()` (hidden API) and `presentViaWindowArea()` (Jetpack) with
     Shizuku: run `cmd device_state print-states`, find the id of `OPENED_REVERSE_PRESENTATION`
     (don't hardcode 6), then `cmd device_state state <id>`. Remember we set it.
   - On exit (tent ends, standby stops): `cmd device_state state reset` if we set it.
   - Remove the androidx.window dependency once the Jetpack route is gone.
   - Remove the noisy debug logging in `showIfReady()` and `onDisplayChanged`.
   - Done: `BothScreens` records that it switched (prefs `tent_glow/switched`) and `BedderyApp`
     resets on start if Beddery was killed mid-glow. Still to check on the phone: does an override
     survive opening the phone flat while Beddery keeps running? (Beddery resets when the tent ends,
     so it should only matter if the sensors stop.)
4. Settings (`ui/screens/SettingsTab.kt`, While showing): under Tent glow, a Shizuku status row:
   install link / "start Shizuku" hint / Allow button (calls `requestPermission`) / "Ready".
   Strings for each. Glow on/off + brightness (0.02–0.6, default 0.2) are already there.
5. Test on the phone: install `githubDebug`, copy real settings (`files/datastore/settings.preferences_pb`
   via run-as), grant test build `appops set <pkg> 10021 allow`, `10020 allow`,
   `appops set --uid <pkg> USE_FULL_SCREEN_INTENT allow`, POST_NOTIFICATIONS. HyperOS's freezer
   ("Greezer") freezes the debug build at screen-off, so its watcher misses SCREEN_OFF; open standby
   directly with the debug-only alias: `adb shell am start -n dev.pridgey.beddery.debug/dev.pridgey.beddery.standby.DebugStandby`
   (`app/src/debug/AndroidManifest.xml`). While testing, pause the real Beddery with
   `appops set dev.pridgey.beddery 10021 ignore` and restore `allow` afterwards. Logs: tag `BedderyTent`.
   Shizuku must be running and Beddery (debug) allowed in it: Settings → While showing → Tent glow →
   Shizuku → Allow.
6. Release builds keep Shizuku's private `newProcess` via `proguard-rules.pro` (checked in the dex).
7. Then merge to `main` for a release.

## Done in this branch

- `TentPosture` + `tentFlow()` (sensors, 1.5 s debounce), `TentGlow` controller, `GlowPresentation`.
- Settings `tentGlow` (default on) and `tentGlowBrightness` (default 0.2) with UI rows, shown only on
  phones with a hinge sensor.
- `StandbyActivity` starts the glow while started and stops it in `onStop`.
