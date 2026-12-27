# Telemetry IPC (for companion apps)

Car Companion streams live car telemetry to other apps on the same phone over an AIDL bound
service, `com.evcompanion.ipc.EvTelemetryBroadcastService`. Built for a route/charging planner
that needs SOC or fuel level, efficiency, temperatures and charging state. EVs and gas/diesel cars
use the same service and packet; `powertrain` says which one is selected.

## Contract files (copy byte-for-byte into the subscriber app)

Keep the package `com.evcompanion.ipc`, not the subscriber's own package:

| File | Subscriber location |
|---|---|
| `app/src/main/aidl/com/evcompanion/ipc/EvTelemetryPacket.aidl` | `src/main/aidl/com/evcompanion/ipc/` |
| `app/src/main/aidl/com/evcompanion/ipc/IEvTelemetryCallback.aidl` | `src/main/aidl/com/evcompanion/ipc/` |
| `app/src/main/aidl/com/evcompanion/ipc/IEvTelemetryService.aidl` | `src/main/aidl/com/evcompanion/ipc/` |
| `app/src/main/java/com/evcompanion/ipc/EvTelemetryPacket.kt` | `src/main/java/com/evcompanion/ipc/` |

Subscriber Gradle: `buildFeatures { aidl = true }` plus the `org.jetbrains.kotlin.plugin.parcelize` plugin.

**Evolving the contract:** add packet fields only at the end, and AIDL methods only at the end
of the interface. Never reorder or remove anything. Older subscribers then keep working, though
they need the new `EvTelemetryPacket.kt` to see new fields.

**Mixed versions:** a subscriber built with a newer `EvTelemetryPacket.kt` than the installed EV
Companion reads every field the older app didn't write as **0** (Android's past-the-end parcel
read), not NaN or the Kotlin default. Check `packetVersion` (0 = pre-0.18, 2 = 0.18+, 3 = 0.99+) before
trusting any field from the version-2 to -5 blocks (4 = after 1.0.0 (83), 5 = after 1.0.0 (87)). Bump `CURRENT_VERSION` with each appended block.

## Service behaviour

- `registerCallback` immediately pushes the current packet, then one every **3 s**
  (`BROADCAST_INTERVAL_MS`, fixed; the contract is 2-5 s).
- `getLatestTelemetry()` returns a fresh snapshot on demand.
- A gas or diesel car streams the same way with `powertrain = "ice"`: the version-4 fuel and engine
  fields plus the shared ones (`vehicleProfileId`, `obdConnected`, `vehicleSpeedKph`, `odometerKm`,
  `ambientTempCelsius`, `cabinTempCelsius`, `cabinHumidityPercent`, `sensorValues`). Every battery
  and charging field is NaN / false / `CHARGE_PORT_UNKNOWN`.
- The callback is `oneway`, so a slow subscriber never blocks Car Companion. It arrives on a
  binder thread; post to main before touching UI.
- Streaming runs only while at least one callback is registered. Meanwhile the service asks the
  polling engine for the PIDs it needs every 2 s (medium tier), so the packet fills in even when
  no dashboard page shows them. With no subscribers it does nothing.
- `requestOpenDashboard()` (oneway, appended in 0.22.0): posts a "Back to Car Companion" heads-up
  on the car screen; tapping it opens Car Companion's car app. For a "back to the dashboard"
  button in another car app - Android Auto won't let one car app start another. Older EV
  Companions ignore the call; nothing shows if Car Companion's notifications are off.

## Packet fields and their gotchas

| Field | Source / meaning |
|---|---|
| `timestampMs` | Newest reading in the packet (epoch ms) |
| `vehicleProfileId` | Active preset id, e.g. `ioniq5_awd_77kwh` |
| `obdConnected` | Adapter connected **and** newest reading < 10 s old |
| `socPercent` | Display SOC (`State of Charge Display`), falling back to `State of Charge` |
| `currentEfficiencyWhPerKm` | Smoothed instantaneous; **NaN while stopped or regenerating** |
| `tripEfficiencyWhPerKm` | Trip average since connect (charge stops excluded) |
| `packMinTempCelsius` | Coldest HV module (`Battery Min Temperature`) |
| `isCharging` | Parked with current flowing into the pack. **Debounced: flips only after 30 s** of the new state (profile `charging.holdSeconds`). Needs motor-speed PIDs, so only the IONIQ 5 profile has it; always false on generic |
| `inputPowerKw` | HV pack power; **positive = into the pack** (charge/regen), negative = discharge |
| `cumulativeDischargedKwh` | BMS **lifetime** discharge counter (monotonic, 0.1 kWh steps) |
| `cumulativeRegenKwh` | BMS **lifetime** "Cumulative Energy Charged" counter: **includes plug-in charging**, not just regen |
| `ambientTempCelsius` | Car's outside sensor (`Outdoor Temperature` / `Ambient Air Temperature`) |
| `cabinTempCelsius` | `Indoor Temperature` (climate module) |
| `cabinHumidityPercent` | `Indoor Relative Humidity` (climate module) |

### Version 2 fields (Car Companion 0.18+, check `packetVersion >= 2`)

| Field | Source / meaning |
|---|---|
| `packetVersion` | `CURRENT_VERSION` (3 since 0.99, 4 after 1.0.0 (83), 5 after 1.0.0 (87)). Reads as 0 from an older Car Companion |
| `vehicleSpeedKph` | Car speed PID (role `speed`), converted to km/h from mph when the PID is in mph |
| `odometerKm` | Car odometer (role `odometer`), converted to km - diff two packets for distance |
| `packMaxTempCelsius` | Hottest HV module (`Battery Max Temperature`) - high = DC charging will throttle |
| `packVoltage` | HV pack voltage (`Battery DC Voltage`) |
| `stateOfHealthPercent` | `State of Health` - scales usable capacity |
| `remainingEnergyKwh` | BMS remaining energy (`Battery Remaining Energy`) |
| `maxChargePowerKw` | BMS limit on power into the pack now (`Available Charge Power`): the charge-curve ceiling at this SOC/temperature; also caps regen |
| `chargePort` | `CHARGE_PORT_UNKNOWN` (-1: preset has no plug PIDs - Ford, VW, generic), `NONE` (0), `AC` (1), `DC` (2). From `Normal`/`Rapid Charge Port` |
| `cabinHeaterPowerKw` | PTC cabin heater draw (`PTC Cabin Heater Power`) - only the ID.4 preset has it so far |
| `sensorValues` / `sensorUnits` | Bluetooth sensors the user added in Car Companion, keyed by value name (`BM6 Voltage`, `Ruuvi Pressure`, `BTHome Temperature`...), units alongside. Empty if none |

### Version 3 fields (Car Companion 0.99+, check `packetVersion >= 3`)

| Field | Meaning |
|---|---|
| `requestedChargeCurrentA` | Current the BMS is asking the charger for, A (`Requested Charge Current`). NaN if the preset doesn't read it |
| `requestedChargePowerKw` | That current x pack voltage, kW (`Requested Charge Power`) - rises at constant current as the pack voltage climbs. Compare with `inputPowerKw` (what actually flows) |

### Version 4 fields (after Car Companion 1.0.0 (83), check `packetVersion >= 4`)

| Field | Meaning |
|---|---|
| `powertrain` | `POWERTRAIN_EV` or `POWERTRAIN_ICE`. **Read `powertrainOrDefault`**: the field itself is null in a packet from an older Car Companion |
| `fuelType` | `FUEL_GASOLINE` or `FUEL_DIESEL`; only meaningful for `ice`. **Read `fuelTypeOrDefault`**, as above |
| `fuelLevelPercent` | Tank level 0-100 (`01 2F`) |
| `fuelRateLitersPerHour` | Fuel burn: the car's own figure (`01 5E`), else from mass air flow (`01 10`). A diesel's air flow also needs its air-fuel ratio (`01 44`), otherwise NaN |
| `currentFuelEconomyLPer100Km` | Instant consumption smoothed over about 5 s; **NaN below 5 km/h**, 0 while coasting on fuel cut-off or, in a hybrid, with the engine off |
| `tripFuelEconomyLPer100Km` | Average since connect or since a Route Planner trip started |
| `cumulativeFuelUsedLiters` | Liters burned while Car Companion was reading this car, idling included. Only grows: trips, reconnects and app restarts don't reset it. Saved per adapter, so compare packets of the same car only. NaN until any burn is measured |
| `coolantTempCelsius` / `oilTempCelsius` / `transTempCelsius` | `01 05` / `01 5C` / role `transTemp` (no standard PID, so NaN with the generic presets) |

### Version 5 field (after Car Companion 1.0.0 (87), check `packetVersion >= 5`)

| Field | Meaning |
|---|---|
| `vin` | The connected car's VIN: the way to tell which car this is, whatever either app calls it. **Blank** = the car doesn't report one, so match by `vehicleProfileId`. **null** = not asked yet (the first seconds of a connection) or not connected, so wait. Read on every connection. Don't log it, and store a hash rather than the number |

- **Hybrids that don't plug in** are `"ice"` like any gas car. Their battery level is not sent: it
  isn't range anybody can plan with.
- **`cumulativeFuelUsedLiters` is counted by the app, not the car**, so unlike the battery counters
  it misses fuel burned while Car Companion wasn't connected.
- **New `String` fields must be nullable** (`String?`). A parcel from an older sender ends early and
  `readString()` then returns null, which a non-null `String` answers with an exception.
- **Held charge values (EV only):** `socPercent`, `remainingEnergyKwh`, `stateOfHealthPercent`, the two
  cumulative counters and `odometerKm` hold their last value read while `obdConnected` was true.
  This covers the gap between drives, the reconnect at the next start, and an app restart (the
  values are saved), so they never drop to NaN or jump. They're per car (`vehicleProfileId`).
  While `obdConnected` is false, treat them as "last known", not live. After a reconnect,
  `obdConnected` stays false until every held field has been read live again (at most 30 s),
  so `true` means the whole charge dataset is live.
- **Anything not reported is NaN** (PID missing from the preset, or nothing read yet). The
  generic preset has no SOC, pack temperature, cabin or power PIDs.
- The counters are lifetime totals, so subtract two packets to get a segment's energy.
- There is **no HVAC power PID** in the IONIQ 5 preset. Estimate HVAC load from ambient
  temperature, cabin temperature and humidity.
- The PID behind each field comes from the vehicle profile's roles (`assets/vehicles/<presetId>.json`,
  keys `soc`, `packMinTemp`, `ambientTemp`, `cabinTemp`, `cabinHumidity`, `packMaxTemp`, `packVoltage`,
  `stateOfHealth`, `remainingEnergy`, `maxChargePower`, `acChargePort`, `dcChargePort`, `cabinHeaterPower`, ...). A new car only needs
  its profile, not code changes.

## Security and signing (open issue)

The service requires the signature-level permission `<applicationId>.permission.READ_EV_TELEMETRY`,
so the subscriber must be signed with the **same key** as the Car Companion build it binds to.

- Debug builds: debug Car Companion (`com.parkfour.evcompanion.debug`) with a debug subscriber
  signed by the same debug keystore.
- **Play builds: Play app signing gives every app its own key by default, so a Play-installed
  planner will NOT pass the check.** Fix before shipping, either by:
  1. sharing Car Companion's app signing key when the planner's Play app is set up, or
  2. (preferred) switching the permission to `signature|knownSigner` with
     `android:knownCerts` listing the planner's Play signing-key and debug-key SHA-256 digests
     (Android 12+).

## Subscriber manifest

```xml
<uses-permission android:name="com.parkfour.evcompanion.permission.READ_EV_TELEMETRY" />

<queries>
    <package android:name="com.parkfour.evcompanion" />
    <intent>
        <action android:name="com.parkfour.evcompanion.action.BIND_EV_TELEMETRY" />
    </intent>
</queries>
```

For debug, replace `com.parkfour.evcompanion` with `com.parkfour.evcompanion.debug` everywhere.

## Minimal client

```kotlin
private const val EV_PKG = "com.parkfour.evcompanion"

class EvTelemetryClient(private val context: Context, private val onPacket: (EvTelemetryPacket) -> Unit) {
    private var service: IEvTelemetryService? = null

    private val callback = object : IEvTelemetryCallback.Stub() {
        override fun onTelemetryUpdated(packet: EvTelemetryPacket) = onPacket(packet) // binder thread
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = IEvTelemetryService.Stub.asInterface(binder).also {
                try { it.registerCallback(callback) } catch (e: RemoteException) { service = null }
            }
        }
        override fun onServiceDisconnected(name: ComponentName) { service = null } // auto-rebinds
        override fun onBindingDied(name: ComponentName) { disconnect(); connect() }
    }

    /** False = Car Companion missing, signature mismatch, or <queries> missing. */
    fun connect(): Boolean = context.bindService(
        Intent("$EV_PKG.action.BIND_EV_TELEMETRY").setPackage(EV_PKG), connection, Context.BIND_AUTO_CREATE,
    )

    fun disconnect() {
        try { service?.unregisterCallback(callback) } catch (_: RemoteException) {}
        service = null
        context.unbindService(connection)
    }
}
```

## Staying alive during a drive

- **Car Companion** runs `ObdPollingService`, a `connectedDevice` foreground service, while
  connected to the adapter. Android 12+ blocks starting a foreground service from the background,
  so a bind alone can't start the OBD connection. **Car Companion must be opened and connected
  first** (car screen or phone); it auto-reconnects to the last adapter when opened.
- **The planner** should run its own foreground service (type `location`, started while the
  planner is visible) and **bind from that service, not from an Activity or car Screen**. A bound
  app gets at least its client's importance, so this also helps keep Car Companion alive.
- On aggressive OEMs (Samsung, Xiaomi, ...) send users to the "unrestricted battery" setting
  (`Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`; see dontkillmyapp.com). Pixels are
  fine with foreground services alone.

## Learning charge rates (planner-side, no contract change needed)

The packet already carries what's needed to measure "how much charge was added in how long":
`isCharging`, `cumulativeRegenKwh` (energy into the pack), `timestampMs`, `socPercent`,
`inputPowerKw` (instantaneous rate for a power-vs-SOC curve), and `packMinTempCelsius` /
`ambientTempCelsius` (why the rate was what it was).

- **Take energy from the counter, not the `isCharging` edges.** `isCharging` lags 30 s each way.
  Keep the last pre-charge `cumulativeRegenKwh`/SOC/time, and close the session once the counter
  stops rising.
- Energy is **pack-side** (after charger losses): right for predicting SOC gain, lower than the
  charger's bill, especially on AC.
- The counter has 0.1 kWh resolution: fine per session, too coarse per 3 s sample. Use
  `inputPowerKw` for the momentary rate.
- **Limitation:** the planner only learns from sessions where it was bound and Car Companion was
  polling. Car Companion does not store charge sessions.
- **If missed sessions become a problem:** add session recording to Car Companion (start/end time,
  kWh added, SOC before/after, peak kW, pack temperature) and expose it with a new method
  appended to `IEvTelemetryService`, e.g. `List<ChargeSession> getChargeSessions(long sinceMs)`,
  plus a new parcelable. That's backward compatible. Deferred until it's needed in practice.
