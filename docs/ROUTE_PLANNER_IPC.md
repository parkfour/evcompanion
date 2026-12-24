# Route Planner IPC (EV Route Planner -> Car Companion)

EV Route Planner (`com.parkfour.evrouteplanner`) streams live trip navigation, calculated efficiency, projected arrival State of Charge (SoC), upcoming charger occupancy, reroute recommendations, and road-trip statistics back to Car Companion over an AIDL bound service: `com.parkfour.evrouteplanner.ipc.RouteTripBroadcastService`.

This reverse channel allows Car Companion's in-car dashboard (Android Auto and phone UI) to present rich route-planning intelligence alongside vehicle OBD telemetry.

---

## Architecture & Contract Files

The AIDL contract resides under package `com.parkfour.evrouteplanner.ipc` and is mirrored byte-for-byte in both repositories:

| File | EV Route Planner | Car Companion |
|---|---|---|
| `RouteTripPacket.aidl` | `app/src/main/aidl/com/parkfour/evrouteplanner/ipc/RouteTripPacket.aidl` | `app/src/main/aidl/com/parkfour/evrouteplanner/ipc/RouteTripPacket.aidl` |
| `IRouteTripCallback.aidl` | `app/src/main/aidl/com/parkfour/evrouteplanner/ipc/IRouteTripCallback.aidl` | `app/src/main/aidl/com/parkfour/evrouteplanner/ipc/IRouteTripCallback.aidl` |
| `IRouteTripService.aidl` | `app/src/main/aidl/com/parkfour/evrouteplanner/ipc/IRouteTripService.aidl` | `app/src/main/aidl/com/parkfour/evrouteplanner/ipc/IRouteTripService.aidl` |
| `RouteTripPacket.kt` | `app/src/main/java/com/parkfour/evrouteplanner/ipc/RouteTripPacket.kt` | `app/src/main/java/com/parkfour/evrouteplanner/ipc/RouteTripPacket.kt` |

Both apps configure Gradle with `buildFeatures { aidl = true }` and `id("kotlin-parcelize")`.

---

## Security & Permissions

Binding to `RouteTripBroadcastService` is restricted by an Android `signature` permission:

- **Permission**: `${applicationId}.permission.READ_ROUTE_PLAN` (`protectionLevel="signature"`)
- **Action**: `${applicationId}.action.BIND_ROUTE_PLAN`
- **Candidate Packages**: `com.parkfour.evrouteplanner` (Release) and `com.parkfour.evrouteplanner.debug` (Debug).

Only apps signed by the same developer key can bind to the service, preventing arbitrary third-party applications from reading live trip and destination coordinates. A debug Car Companion (local debug key) therefore cannot bind to the Play-signed planner; pair it with a debug planner build (`com.parkfour.evrouteplanner.debug`).

**Connecting (Car Companion side)**: `RoutePlannerRepository` tries each candidate package in turn. If none can be bound (not installed, or signed with a different key), it does not poll: it registers for `ACTION_PACKAGE_ADDED`/`ACTION_PACKAGE_REPLACED` and tries again only when a candidate package is installed or updated. If an established binding dies (planner crash or update), it retries once after 5 s and then falls back to waiting for an install.

---

## Service Lifecycle & Streaming

- **Push on Connect**: `registerCallback(IRouteTripCallback)` immediately dispatches the newest `RouteTripPacket` snapshot to the subscriber upon registration.
- **Cadence**: Broadcasts every **2.5 seconds** while at least one callback is registered, as well as upon significant state changes (such as new reroute proposals, charging state flips, or progress updates).
- **Oneway Dispatch**: The callback method `onTripUpdated(in RouteTripPacket packet)` is marked `oneway`, preventing a sluggish subscriber from hanging the route planner engine.
- **On-Demand Fetch**: `getLatestTrip()` provides synchronous snapshot retrieval.

---

## Packet Fields (Version 1)

`RouteTripPacket` is versioned (`packetVersion`, default `1`). Fields are strictly appended to ensure forward/backward compatibility.

### 1. Trip Header & Status
| Field | Type | Description |
|---|---|---|
| `timestampMs` | `Long` | Epoch millisecond timestamp of the snapshot. |
| `packetVersion` | `Int` | Contract version (`1`). |
| `hasActiveTrip` | `Boolean` | `true` when a monitored journey is underway; `false` when idle or between trips. |
| `isCharging` | `Boolean` | `true` if currently connected and charging at a station. |

### 2. Destination Progress
| Field | Type | Description |
|---|---|---|
| `destinationName` | `String` | Destination label or route summary (e.g. "Minneapolis, MN"). |
| `distanceToDestinationMeters`| `Double` | Remaining meters to final destination (`Double.NaN` if no active trip). |
| `durationToDestinationSeconds`| `Long` | Remaining driving duration to final destination (-1 if no active trip). |
| `etaDestinationEpochMs` | `Long` | Projected arrival clock time epoch ms at destination. |

### 3. Efficiency & SoC Projections
| Field | Type | Description |
|---|---|---|
| `expectedEfficiencyWhPerKm` | `Float` | Physics/weather/elevation planned efficiency in Wh/km (`Float.NaN` if unavailable). |
| `actualEfficiencyWhPerKm` | `Float` | Measured vehicle driving efficiency from telemetry in Wh/km. |
| `projectedArrivalSocPercent`| `Float` | Dynamic live predicted SoC percentage at next stop / destination. |
| `plannedArrivalSocPercent` | `Float` | Baseline planned arrival SoC target percentage from original route plan. |

### 4. Next Charging Stop & Live Stalls
| Field | Type | Description |
|---|---|---|
| `nextStopName` | `String` | Name of upcoming charging station (e.g. "Electrify America - South Bend"). |
| `distanceToNextStopMeters` | `Double` | Distance to upcoming charging stop in meters. |
| `durationToNextStopSeconds` | `Long` | Driving duration to next stop in seconds. |
| `etaNextStopEpochMs` | `Long` | Projected arrival clock time epoch ms at upcoming charger. |
| `nextStopTargetSocPercent` | `Float` | Recommended departure SoC target before resuming drive. |
| `nextStopChargeDurationSeconds`| `Long` | Planned dwell charging time in seconds. |
| `nextStopStallsAvailable` | `Int` | Real-time available stalls from TomTom occupancy (-1 if unknown). |
| `nextStopStallsTotal` | `Int` | Total stall count at the station (-1 if unknown). |

### 5. Road-Trip Statistics ("Since Home")
| Field | Type | Description |
|---|---|---|
| `tripStatsTitle` | `String` | Stats category title (e.g., "Since Home"). |
| `tripStatsDistanceKm` | `Double` | Total road trip distance traveled in km since departure from home. |
| `tripStatsNetKwh` | `Double` | Net battery energy consumed (kWh) including charging gains and driving. |
| `tripStatsEfficiencyWhPerKm`| `Double` | Road trip average efficiency across all legs (Wh/km). |
| `tripStatsChargesCount` | `Int` | Number of charging sessions recorded on this journey. |
| `tripStatsChargedKwh` | `Double` | Total energy delivered into the battery across charging stops (kWh). |
| `tripStatsChargingSeconds` | `Long` | Total cumulative time spent plugged in and charging (seconds). |
| `tripStatsDays` | `Int` | Elapsed journey duration in days. |

### 6. Dynamic Reroute Proposals & Conditions Ahead
| Field | Type | Description |
|---|---|---|
| `hasRerouteProposal` | `Boolean` | `true` if mid-drive optimizer identified a faster alternative charger. |
| `rerouteAlertTitle` | `String` | The proposal's reason text from the mid-drive optimizer. |
| `rerouteProposedStopName` | `String` | Name of alternative recommended station. |
| `rerouteProjectedArrivalSocPercent` | `Float` | Predicted arrival SoC if reroute is taken. |
| `conditionsAhead` | `String` | Ahead meteorological and surface conditions (e.g., "Headwind 15 km/h · Wet road"). |

---

## Car Companion Consumption & Dashboard Integration

### 1. Virtual Calculated PIDs
`RoutePlannerRepository` ingests incoming packets and exposes virtual PIDs into `PollingEngine.setExternalValues("route_planner", ...)`:
- `"Distance to Destination"` (`km`)
- `"Projected Arrival SoC"` (`%`)
- `"Planned Arrival SoC"` (`%`)
- `"Expected Efficiency"` (`Wh/km`)
- `"Actual Efficiency"` (`Wh/km`)
- `"Since Home Distance"` (`km`)
- `"Since Home Net Energy"` (`kWh`)
- `"Since Home Efficiency"` (`Wh/km`)

These signals are recognized as virtual by `PresetCompatibilityAnalyzer`, maintaining 100% preset compatibility across all vehicle profiles.

### 2. Dashboard Tile Displays
- **`route_planner` Tile** (only while linked): One fact per line - route/destination, distance, arrival time, projected arrival SoC (colored), and over/under plan (`3% under plan`, `+2% over plan`, `on plan`) - then the next stop (with live stall occupancy like `6/8 free`) or road-trip stats.
- **`efficiency` Tile**: Shows the planner's PLAN efficiency in place of net kWh, alongside trip average, instant and trip distance; sized like the other grid tiles. Efficiency values of 10 or more drop the decimal (`10 mi/kWh`, `155 Wh/km`) so the narrow cells can use a larger size.
- **`state_of_charge` Tile**: Draws a bold marker line on the SoC ring at the projected arrival SoC; once current SoC is within the "Show arrival SoC in dial" setting (default 20 points) of it, the readout becomes `50/35%`.
- **Layout swap**: The `route_planner` tile replaces Pack V/I/P on Drive while the planner is linked, and Pack V/I/P moves to Power Limits' spot on Battery Health (`when`/`replaces` in the dashboard JSON).
- **Hero View**: Expanded destination, next-stop breakdown, plan-vs-actual efficiency and conditions ahead.
- **Tapping the tile**: during a trip, the tap promotes it to the hero as usual, and the hero card gets a **Next leg** button. With no active trip (and from Next leg), Car Companion calls `IRouteTripService.requestOpenTrip()` (oneway, appended in planner 0.5.1); the planner posts its in-car OPEN_TRIP alert, and tapping that opens the planner's car app: the trip view during a trip, "Where to?" otherwise. Two taps because Android Auto rejects `startCarApp` with another app's component ("Explicitly starting a separate app is not supported"). Older planners ignore the call. `RouteTripPacket.ACTION_OPEN_TRIP` is the phone-screen equivalent; Car Companion has no phone plan tile, so it doesn't use it.
- **Arrived**: for 3 h after the planner ends a trip on arrival (`hasActiveTrip = false`, recent `lastTripEndedEpochMs`), the tile and hero show ARRIVED with the destination, arrival SoC vs the planned arrival SoC, distance/duration and charging.
- **Gas and diesel cars**: the tile takes the 12V battery's place on Drive while linked. Battery, energy and charging figures are dropped (`RouteTripPacket.withoutBattery()`), leaving destination, distance, arrival time, next stop and conditions. The packet has no fuel fields yet, so there is no fuel at arrival.
- **Staleness**: If no packet arrives for 15 s (after one `getLatestTrip()` retry), the trip is cleared rather than shown frozen.
- Route Planner values are excluded from `EvTelemetryPacket.sensorValues`, so they are never echoed back to the planner.
