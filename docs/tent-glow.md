# Tent glow (work in progress)

Stand a foldable as an A-frame tent (hinge on top, cover screen facing you) and Beddery shows the
screensaver on the cover screen while the inner screen, facing down into the tent, glows soft and warm.

Merged to `main` from `tent-glow` on 2026-12-04, after testing on the phone (step 5). Builds (debug and
release, lint clean) and unit tests pass.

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

The user has Shizuku 13.6 installed. Start it over USB with the starter inside its APK (the old
`start.sh` in `Android/data` no longer exists):
`adb shell "$(dirname $(adb shell pm path moe.shizuku.privileged.api | cut -d: -f2 | tr -d '\r'))/lib/arm64/libshizuku.so"`
— run on the computer, it resolves the APK dir and prints `shizuku_server pid is …`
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
     resets on start if Beddery was killed mid-glow (an override survives Beddery being killed).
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
   **Result (2026-12-04):** tent detected ~1.5 s after settling, posture 6 set through Shizuku, glow on
   display 1 ~250 ms later, screensaver stays on the cover. A posture override **survives Beddery being
   killed** (reinstall mid-glow left posture 6), so the reset at app start is needed. That reset used to
   race the new switch and could undo it; all switches now go through one queue in `BothScreens`.
   Opening the phone flat mid-glow ends the glow and the screensaver moves to the inner screen.
   **Cover upside down in posture 6:** with both screens on, the system works out rotation as if the
   phone were unfolded, picks ROTATION_90, and the cover shows upside down. While the glow shows,
   `TentGlow` locks standby to reverse landscape (hinge on top = the cover's left edge, which has the
   small-radius corners on this phone) and gives the orientation back when the glow ends.
   **Shizuku `waitFor(timeout)`:** Shizuku's remote process throws IllegalArgumentException from
   `exitValue()` while running, which the JDK's timed `waitFor` doesn't catch, so a command that had
   worked was reported as failed (and the phone could be left in posture 6). `ShizukuShell` polls
   `exitValue()` itself; `BothScreens.off` keeps its flag when the reset fails.
   If the debug build on the phone was signed elsewhere, install fails with
   `INSTALL_FAILED_UPDATE_INCOMPATIBLE`: uninstall it first. HyperOS asks to approve each USB install.
6. Release builds keep Shizuku's private `newProcess` via `proguard-rules.pro` (checked in the dex).
7. Merged to `main` (2026-12-04). Next: a release.

## Done in this branch

- `TentPosture` + `tentFlow()` (sensors, 1.5 s debounce), `TentGlow` controller, `GlowPresentation`.
- Settings `tentGlow` (default on), `tentGlowBrightness` (default 0.2) and `tentGlowColor` (`GlowColor`:
  amber (default), candle, rose, lavender, moonlight, soft white; swatches drawn as the gradient) with
  UI rows, shown only on phones with a hinge sensor. Colour and brightness apply when the glow starts.
- `StandbyActivity` starts the glow while started and stops it in `onStop`.
