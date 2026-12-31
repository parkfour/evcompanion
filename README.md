# EV Companion

An Android Auto OBD-II dashboard for EV and gas vehicles. It reads live
data over the car's OBD-II port (via a Bluetooth ELM327-style adapter) and renders a custom,
hand-drawn dashboard on the car's own screen.

- **EVs:** state of charge, trip and instant efficiency,
pack voltage/current, cell voltages, pack/cabin/tire temperatures, 12V battery, motor RPM and
pedal, lights, and nearby DC chargers with one-tap navigation.
- **Gas and diesel cars:** instant and trip fuel economy, fuel level, RPM, load, throttle,
boost/vacuum, coolant and oil temperature, fuel trims, check-engine light, trouble-code scan and
clear, and nearby gas stations with one-tap navigation.
- **Hybrids (not plug-in):** all of the above plus the share of the drive with the engine off, and
hybrid battery level, voltage and current where the car reports them.

Up to ten adapters can be saved, each with its own car: connecting to one switches the preset,
vehicle profile and dashboard to that car. Pages are laid out from a JSON config rather than
hardcoded per-screen. Imperial or metric units, chosen in the phone app, with separate choices for
distance, temperature, pressure (psi, bar, kPa, inHg), EV efficiency (mi/kWh, km/kWh, kWh/100km,
Wh/mi, Wh/km) and fuel economy (US MPG, UK MPG, L/100km, km/L).

Built and tested against a Hyundai IONIQ 5 (AWD, 77.4 kWh pack). Presets (with vehicle profiles
and, where the layout differs, tailored dashboards) also ship for the IONIQ 6, Kia EV6/EV9,
Genesis GV60, IONIQ 5 RWD, Kona/Niro/Soul EV 64 kWh, Kona Electric 2024 65 kWh, Ford Mustang Mach-E
and F-150 Lightning, VW ID.4, Chevrolet Bolt EV and Equinox EV, Porsche Taycan, Polestar 2, BMW i4, and a
`generic_ev.csv` SAE preset, but PID coverage and formulas for every bundled EV other than the IONIQ 5 AWD
are unverified. `generic_obd2_gas.csv`, `generic_obd2_diesel.csv` and `generic_obd2_hybrid.csv` cover combustion cars with
standard OBD-II PIDs only; no car supports all of them, and the missing ones show `--`. For
many other cars the app can import an [OBDb](https://github.com/OBDb) signal set, which adds the car's own
values such as tire pressures and transmission temperature (tested with a 2024 Chrysler Pacifica).

## Screenshots

Android Auto (Desktop Head Unit at a wide car-screen size, replaying a recorded IONIQ 5 drive).
The left card belongs to Android Auto and shows the promoted tile's name, value and actions; the
hero is drawn under it and the rest of the page fills the right. Google Maps keeps its own card.

![Drive page: nearby chargers in the hero; SoC, efficiency, pack and motors/pedal tiles on the right](docs/screenshots/aa-poi-drive.png)

![Diagnostics page: the card offers Scan; odometer, battery health and lifetime totals on the right](docs/screenshots/aa-poi-diagnostics.png)

Before 0.13.0 the dashboard used the whole screen (NAVIGATION category; see "Android Auto
category" below for why that changed):

| | |
|---|---|
| ![Driving page in the IONIQ 5 Companion theme](docs/screenshots/aa-dashboard-companion.png) | ![Charging page](docs/screenshots/aa-charging-page.png) |
| Driving page, IONIQ 5 Companion theme (0.12) | Charging page (0.12) |

Phone app:

| | |
|---|---|
| <img src="docs/screenshots/phone-preset.png" alt="Settings tab: vehicle preset, PID import, Android Auto theme, dashboard layout" width="270"> | <img src="docs/screenshots/phone-live-data.png" alt="Live data tab listing decoded values" width="270"> |
| Settings tab (formerly Preset) | Live data tab |

## How it works

- **Phone app** (`com.evcompanion.phone`) - connects to a Bluetooth OBD-II adapter, lets
  you pick/import a Torque-format PID CSV ("preset"), and can import a dashboard
  layout JSON with your own tile configuration. Both stay in effect across restarts
  until you pick something else (or tap "Reset to default"), so a non-IONIQ 5 owner
  can tune the app for their car. OBD capture logging, log sharing, and drive replay
  are behind the "Enable debugging features" switch on the Settings tab (off by default).
- **Polling engine** (`core.polling`) - queries the adapter for whichever PIDs the
  active preset and dashboard currently need, at three priority tiers (fast/medium/
  slow) so the active screen stays responsive without flooding the vehicle's CAN
  bus.
- **Android Auto surface** (`car.screens.DashboardScreen`) - draws directly onto the
  car screen's `Canvas` via `SurfaceCallback`, inside the Car App Library's
  `MapWithContentTemplate` (POI category). Android Auto shows its own card on the
  driver's side with the promoted tile's name, value and up to two buttons (Full
  screen, Scan/Clear codes, Nearest charger or Nearest gas station); the app draws the big "hero" tile under
  that card and the rest of the page's tiles to its right. Tap any tile to promote it (the swap resets on a page change);
  tap the page title, or the next-page button, to change pages; Full screen opens a detail graph view.
  While the adapter is not connected the title row says so. Theme and driver side are in the
  menu (Display Theme, Driver Side). The app switches to the Charging page by itself
  when the car starts charging.
- **Nearby chargers** (`core.poi`) - fetched from NREL's Alternative Fuel Stations API
  (developer.nlr.gov) around the phone's location, falling back to Open Charge Map when NREL
  fails or finds nothing (e.g. outside the US and Canada). Below the vehicle
  profile's low-SoC threshold the list keeps only DC fast chargers; rates are capped at what the
  car accepts. NAV hands the charger to your navigation app. Not used while a combustion car is selected.
- **Nearby gas stations** (`core.poi`) - for combustion cars, from OpenStreetMap through public
  Overpass servers (overpass-api.de, then overpass.kumi.systems, then overpass.private.coffee).
  Looked up again only after 2 miles, and the last answer is kept on the phone. Stations tagged as
  not selling the car's fuel are left out; a diesel station the map doesn't confirm shows
  `Diesel?`. OpenStreetMap has no prices. © OpenStreetMap contributors.
- **Fuel economy** (`core.efficiency.FuelEconomyTracker`) - from the engine fuel rate (`015E`) when
  the car reports it, otherwise from mass air flow (`0110`): 14.7:1 for gasoline; for diesel only
  together with the commanded air-fuel ratio (`0144`). Without those it shows `--`. While the engine
  is stopped (RPM 0) the car burns nothing, so those miles count in the average.
- **Car check** (`core.obd.CarCheck`) - with a combustion car the app asks on connect which standard
  PIDs it has (`0100`, `0120`...) and its fuel type (`0151`). PIDs it doesn't have are tried only
  every 5 minutes, and the phone app suggests another generic preset if that fits better.
- **VIN** (`core.obd.Vin`) - read on each connection and shared with Trip Companion so it knows which car
  this is. It isn't saved, and is hidden in debug logs.
- **Trip Companion link** - streams live data to the planner for EVs and combustion cars, and
  shows its trip on the dashboard. See [docs/TELEMETRY_IPC.md](docs/TELEMETRY_IPC.md).

## Using it

1. Plug an ELM327-compatible Bluetooth adapter into the car's OBD-II port. On first launch the app explains
   why it asks for location (nearby stations); it works without it, and asks only once.
2. In the phone app's **Connect** tab, open **Add an adapter**: classic
   Bluetooth adapters must be paired in Android's Bluetooth settings first (likely OBD adapters
   are listed first; watches, audio and phones go under **Other paired devices**); BLE adapters are
   found with a scan. Choose which car the adapter is in and, if you like, a name. It is then
   listed under **Saved cars** with its preset and an **EV** or **ICE** badge, where you can rename
   or forget it. With ten saved, an eleventh asks which one to replace. If a connection fails,
   **Retry** tries the same adapter again. On launch, and by itself when Android Auto or the car's
   Bluetooth connects, the app tries the saved adapters in turn, most recently used first. While
   Android Auto is connected it keeps trying; tap **Disconnect** to stop it until you connect again.
   Optionally, Bluetooth sensors found by the same scan can be picked under **Sensors**:
   BM6 / ANCEL BM200 and BM2 12V battery monitors, RuuviTags and BTHome devices (Shelly BLU,
   Xiaomi thermometers on custom firmware...). Their values are named `<label> <quantity>`
   (e.g. `BM6 Voltage`, `Ruuvi Pressure`), usable in tiles and in calculated PIDs.
3. In the **Settings** tab, choose the vehicle preset and Android Auto theme. While a car is
   connected, preset, profile and dashboard changes are saved to that car. With only
   one car saved, changes made while disconnected are saved to it too; with several, tap **Edit** on
   a saved car to give it the setup chosen here. The compatibility card
   under the picker lists dashboard tiles the preset can't fill and extra sensors it offers;
   **Use tailored vehicle layout** (when shown) swaps in that car's bundled dashboard.
4. Open EV Companion from the Android Auto launcher in the car. Install it from Google
   Play: cars don't show the sideload APK (see "Sideload APK" below).

### Bring your own car

Everything vehicle-specific lives in three files you can replace from the **Settings** tab.
They persist across restarts until you choose otherwise.

- **PID file** - a Torque Pro-style custom-PID CSV
  (`Name,ShortName,ModeAndPID,Equation,Min Value,Max Value,Units,Header`). Use
  **Import local PID file (CSV or OBDb)**, or **Enter URL of PID file...** in the preset picker to
  download one (512 KB max); the import becomes the active preset. It also takes an
  [OBDb](https://github.com/OBDb) signal set (JSON); see [PID_CONFIG.md](PID_CONFIG.md). Re-importing a
  file with the same name replaces it, and imported presets can be deleted. See
  `app/src/main/assets/presets/` for examples.
- **Dashboard layout** - a JSON file with `pages` (each a list of `tiles`),
  `detailViews` (what a tile's tap-through shows), and optional `customPids`
  (extra PIDs in the same Torque formula dialect). Tiles reference PIDs by the
  preset's `Name` column, with fallbacks (`"pidNames": ["State of Charge Display", "SOC"]`).
  Use **Import dashboard JSON**; **Reset to default** returns to the bundled layout.
  Start from `app/src/main/assets/dashboards/default.json`; the schema is defined in
  `core/dashboard/DashboardConfig.kt`. Combustion cars start from `ice_default.json` in the same
  folder and keep their own imported layout, separate from the EV one. Problems in an imported file are listed as
  warnings under the button rather than failing the whole import.
- **Vehicle profile** - a JSON file with the car-specific behaviour beyond the PIDs:
  whether it is an EV or a combustion car (`"powertrain": "ice"`; without it an imported gas-car
  CSV is treated as an EV), which PID is speed/odometer/pack current/motor speed, the pack-current sign, per-ECU
  polling limits and adapter quirks, and charging-detection thresholds. Use
  **Import vehicle profile JSON** (applies to the selected preset); **Reset to default**
  returns to the bundled one. See [VEHICLE_CONFIG.md](VEHICLE_CONFIG.md); bundled
  profiles are in `app/src/main/assets/vehicles/`.

### Debugging features

Turn on **Enable debugging features** (Settings tab) to:

- write every adapter command/response to a capture log (`obd_debug_*.txt`, last 5 kept),
- share the current log via the Android share sheet, and
- replay a captured (or imported) log in place of a live adapter (Settings tab, under the debug switch),
  which runs the whole app, including Android Auto, without a car. With **Add GPS data** on
  (off by default) captures also record GPS fixes (`LOC:` lines, so a shared log contains your
  route); replay moves the app's own location (nearby chargers) along them. Logs without `LOC:` lines keep the phone's real location.

It is off by default; with it off, logs still go to logcat but nothing is written to disk.

## Building

Requires JDK 17+ and the Android SDK (compileSdk 36, minSdk 26).

```sh
./gradlew :app:testDebugUnitTest     # unit tests
./gradlew :app:assembleDebug         # debug APK
./gradlew :app:bundleRelease         # release AAB for a Play track
```

Release signing reads a gitignored `keystore.properties` in the repo root:

```properties
storeFile=keystore/release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Without that file, release builds fall back to the debug key, which is fine
locally but can't be uploaded to Play.

The charger list uses an NREL Alternative Fuel Stations API key (free at
developer.nlr.gov/signup; US and Canada) and an Open Charge Map key (free at openchargemap.org)
as the fallback: put `NREL_API_KEY=...` and `OCM_API_KEY=...` in the gitignored
`local.properties`, or set environment variables of those names (CI reads secrets of the same
names). Either key alone works. Without it the app builds and runs, with the charger
list disabled.

**Application ID.** Release builds use `com.parkfour.evcompanion`. (0.13.0 to 0.13.6 were
tested under a separate Play app, `com.parkfour.evcompanion.xyzzy`; 0.14.0 brought them back to
the original app, so that stand-in can be uninstalled.) Debug builds add
`.debug` (name "EV Companion (Debug)"), so they install beside the Play version instead of
replacing it (the two are signed with different keys, so one can't update the other).

### Sideload APK

`./gradlew :app:assembleSideload` builds a release APK for direct download, installed as its own
app (release ID + `.sideload`, "EV Companion (Sideload)") beside the Play and debug
builds. It is signed with a dedicated sideload key, never the Play upload key, read from the
environment: `SIDELOAD_KEYSTORE_FILE`, `SIDELOAD_KEY_ALIAS`, `SIDELOAD_STORE_PASSWORD` and
`SIDELOAD_KEY_PASSWORD` (without them it falls back to the debug key).

CI builds it in two places once the secrets below are set on that server:

- **Gitea:** every push to `main` keeps `evcompanion-main-<commit>.apk` as a downloadable
  artifact of the CI run, and each version tag (`v*`) attaches `evcompanion-<tag>.apk` to that
  tag's release (creating the release if needed).
- **GitHub mirror:** each version tag attaches `evcompanion-<tag>.apk` to that tag's release.

The secrets, set separately on each server: `SIDELOAD_KEYSTORE_B64` (the keystore,
base64-encoded), `SIDELOAD_KEY_ALIAS`, `SIDELOAD_STORE_PASSWORD` and `SIDELOAD_KEY_PASSWORD`,
plus `NREL_API_KEY` and `OCM_API_KEY` for the charger list. Every release must be signed with the
same key, or testers can't install an update over their current copy, so back the key up.

**The sideload APK does not appear in a car.** Android Auto on the phone rejects every app not
installed from Play (`CAR.VALIDATOR: Package DENIED` in logcat), whatever its category, even
with "Unknown sources" on. The APK is for the phone app and the Desktop Head Unit; in a car,
install from Google Play.

### Testing Android Auto without a car

Google's Desktop Head Unit (DHU, SDK package `extras;google;auto`) shows the Android Auto
screen on your computer, using the phone's own Android Auto:

1. On the phone, enable Android Auto developer mode (Android Auto settings → tap **Version**
   about 10 times), turn on **Unknown sources** in its developer settings, then choose
   **Start head unit server** from its menu. Repeat that last step after every phone reboot.
2. `adb forward tcp:5277 tcp:5277`, then run `desktop-head-unit` from the SDK's
   `extras/google/auto` folder. `-c config/default_wide.ini` approximates a wide car screen.
3. To see live values without a car, use a recorded drive: turn on debugging features and pick
   **Replay a captured drive** on the Settings tab.

On Linux the DHU needs `libc++.so.1`; if it isn't installed, the Android NDK has one
(`ndk/<version>/toolchains/llvm/prebuilt/linux-x86_64/lib`), passed via `LD_LIBRARY_PATH`.
USB mode (`--usb`) can fail at the TLS handshake (it did on a phone with Advanced Protection
on); the head-unit-server route above works.

## Android Auto category: POI (since 0.13.0)

Drawing your own graphics on an Android Auto screen (`SurfaceCallback`) is only available to a
few app categories. Up to 0.12 this app declared **NAVIGATION** to get a full-screen surface,
although it does no turn-by-turn routing. That had three problems:

- **Play review.** Google requires NAVIGATION apps to actually navigate; claiming the category
  just for the drawing surface is the kind of mismatch review rejects or later suspends.
- **It took over navigation.** Android Auto treated the app as *the* navigation app: Google
  Maps lost its card on wide screens, and "navigate to..." voice requests could go to it.
- **Sideloaded builds never showed up in a car.** Android Auto hides sideloaded NAVIGATION
  apps from the car's launcher even with "Unknown sources" on (seen on 2026-10-26 and again
  on 2026-11-01, with both a debug build and a release-signed sideload APK). Only Play-installed
  builds appeared. Google's Desktop Head Unit did show sideloaded builds, so it is not a reliable
  stand-in for a car on this point.

Since 0.13.0 the app declares **POI** (point of interest; it lists nearby EV chargers or gas stations and hands
them to your navigation app) and draws through `MapWithContentTemplate` (Car App API level 7+,
so older Android Auto hosts can't run it). The trade-offs:

- Android Auto always shows its own card on the driver's side. The app can't remove or resize
  it, and the card can't show a picture, so it carries the promoted tile's name, value and
  buttons, and the hero is drawn on the surface underneath it. There is no full-screen view,
  even when parked.
- Taps on the drawing only reach the app because it adds a map controller, which shows a pan
  button.
- The card's height isn't reported to the app, so the hero's position under it uses heights
  measured in the Desktop Head Unit and may need adjusting on some screens.
- Google Maps keeps its card, and the app no longer competes for navigation requests.
- The POI build works in a car when installed from Play (first checked 2026-11-04). Sideloaded
  builds still don't show up there; see "Sideload APK".

## Other known limitations

- **PID formulas are reverse-engineered, not vendor-documented.** The IONIQ 5
  preset's accelerator, brake, and headlight PIDs were derived from drive-log
  captures and may need further correction. A controlled light test
  (2026-11-09) found no high-beam signal in any polled PID, so the lights
  indicator never shows HIGH.
- **Tire values appear only once the wheels roll.** After the car wakes, the
  TPMS module repeats the previous trip's pressures and temperatures until the
  sensors report, so the app shows "--" until then.
- **One pushed-`Screen` surface limitation, worked around but not fully
  explained.** Android Auto hosts tested so far never handed a *second*,
  separately-pushed `Screen` a working drawing surface (`Surface.lockCanvas()`
  failed on every attempt, indefinitely). The app works around this by never
  pushing a second map-template screen - all views render in place on one
  screen - but this is a workaround for an observed host behavior, not a
  guaranteed-universal one.
- **Multi-vehicle support is basic.** Presets other than the IONIQ 5 are unverified, and
  cars without one need a user-imported PID CSV, dashboard JSON and vehicle profile.
- **Clearing codes can be refused.** Many gas cars only allow it with the ignition on and the
  engine off, and some (recent Chrysler/Stellantis among them) block it behind a security gateway.
- **Requires an ELM327-compatible Bluetooth OBD-II adapter** (classic or BLE).
  BLE support covers the common GATT layouts (Vgate iCar Pro, FFF0/FFE0 clones);
  others fall back to a generic characteristic scan, which usually but not always works.

## Status

Google Play has version 0.20.1 (`com.parkfour.evcompanion`); the code here is 1.0.0, not published there. Developed and tested in an
IONIQ 5 AWD, with the gas-car side checked in a 2024 Chrysler Pacifica; presets for other cars may not have been tested in one yet. Also built as a sideload
APK for the phone and the Desktop Head Unit (real cars only show the Play build).

## Privacy

No accounts, ads or analytics; vehicle data stays on the phone. See [PRIVACY.md](PRIVACY.md)
(published at https://parkfour.com/apps/evcompanion/privacy.html).

## Vehicle data sources

The Kona Electric 2nd gen, Mach-E, F-150 Lightning, Bolt, Equinox EV, Taycan, Polestar 2 and i4
presets (`app/src/main/assets/presets/` and `vehicles/`) are built from [OBDb](https://github.com/OBDb)
signal sets with `tools/build_obdb_presets.sh`. Some rows in the
IONIQ 5/6, EV6, EV9 and GV60 presets come from OBDb too (marked in the CSV files).

Vehicle signal definitions adapted from the OBDb (https://github.com/OBDb), by OBDb contributors,
licensed under CC BY-SA 4.0 (https://creativecommons.org/licenses/by-sa/4.0/). That data stays under
CC BY-SA 4.0, not the license below; you may read, reuse and share it on those terms.

The other Hyundai/Kia/VW presets
draw on [OVMS3](https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3) and
[JejuSoul's HKMC PIDs](https://github.com/JejuSoul/OBD-PIDs-for-HKMC-EVs).

## License

Copyright Park Four, LLC. Licensed under the
[PolyForm Noncommercial License 1.0.0](LICENSE.md): free to use, modify, and share
for personal and other noncommercial purposes. Commercial use of any kind requires a
separate license from Park Four, LLC.
