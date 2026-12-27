# Custom Vehicle PID Files (`*.csv`)

**Car Companion** supports standard Torque Pro-compatible custom PID CSV files, allowing you to bring telemetry definitions for any electric, gas or diesel vehicle.

You can import PID files directly from the phone app (**Settings tab → Import local PID file (CSV or OBDb)**).

---

## Overview

* **Bring Your Own Car**: If your vehicle's telemetry PIDs are known, you can import a CSV file to monitor battery cells, motor RPM, temperatures, power limits, and custom metrics.
* **Gas and Diesel Cars**: After importing a CSV for a combustion car, also import a vehicle profile with `"powertrain": "ice"` (see [VEHICLE_CONFIG.md](VEHICLE_CONFIG.md)); otherwise the app treats it as an EV. `generic_obd2_gas.csv` and `generic_obd2_diesel.csv` are good starting points: keep their names, since the gas dashboard and fuel economy look values up by name.
* **Vehicle-Agnostic DTC Diagnostics**: The app's Diagnostic Trouble Code (DTC) scanner automatically derives its target ECU headers (e.g., `7E4`, `7E2`, `7E5`, `7DF`) directly from the headers specified in your active PID file.
* **Dashboard Integration**: The Android Auto dashboard maps its gauges and graphs to PIDs using the `Name` column defined in your CSV.
* **Safe & Non-Destructive**: Malformed rows or formula typos are skipped with line-by-line warnings rather than rejecting the whole file. User-imported presets can be removed anytime with the **Delete** button.

---

## Importing from OBDb

[OBDb](https://github.com/OBDb) publishes signal sets for hundreds of cars. Find your car's repository,
download `signalsets/v3/default.json` and import it with the same button (or paste the file's *Raw* link under
**Enter URL of PID file**). The app asks for a name, the model year and what the car runs on, then:

* keeps the signals that apply to that year, plus the standard OBD-II ones for that kind of car;
* gives speed, odometer, state of charge, tires, temperatures and so on the names the dashboards look up;
* leaves out diesel-only signals (soot, particulate filter, variable-geometry turbo) for gas and hybrid cars;
* sets up the matching vehicle profile (reply addresses, polling limits, gas or electric), so there is nothing else to import.

Signals OBDb hasn't confirmed for your year are included and simply show no value if the car doesn't answer.
Text states (such as a gear name) and signals still marked experimental are left out. For an electric car
that isn't a bundled preset, check the sign of the battery current (see [VEHICLE_CONFIG.md](VEHICLE_CONFIG.md)).

OBDb data is licensed CC BY-SA 4.0.

---

## CSV File Format

A valid PID file is a standard comma-separated text file containing an 8-column header row:

```csv
Name,ShortName,ModeAndPID,Equation,Min Value,Max Value,Units,Header
```

### Column Definitions

| Column | Required | Description | Example |
|---|---|---|---|
| **`Name`** | Yes | Full unique name of the PID. Referenced by dashboard layouts and formulas. | `000_Battery Power` or `State of Charge Display` |
| **`ShortName`** | No | Shorter abbreviation for compact displays. | `Power`, `SOC` |
| **`ModeAndPID`** | Yes* | Diagnostic Service Mode and PID in hex (e.g., `0x220101` or `220101`). Can be omitted for calculated (`val{}`) rows. | `0x220101` |
| **`Equation`** | Yes | Mathematical formula to decode raw response bytes into engineering units. | `((SIGNED(a)*256)+b)/10` |
| **`Min Value`** | No | Lower sensor range hint. | `-100` |
| **`Max Value`** | No | Upper sensor range hint. | `300` |
| **`Units`** | No | Display units. `on/off` shows a 0/1 value as OFF/ON. | `kW`, `V`, `A`, `°C`, `%`, `psi`, `L/h`, `on/off` |
| **`Header`** | Yes* | Target CAN ECU address in hex (e.g., `7E4` for BMS, `7E2` for MCU). Leave blank or `7DF` for broadcast OBD. Also `6F1:07` (extended address) or a full 29-bit ID like `18DACBF1` - see VEHICLE_CONFIG.md. | `7E4` |

*\*Lines starting with `~` are treated as comments and ignored.*

---

## Formula Syntax & Functions

Car Companion supports standard Torque equation syntax:

### Raw Byte Access
* **`a`, `b`, `c`, ... `z`, `aa`, `ab`, ...**: bytes of the response payload by position: `a` is
  offset 0, `z` is 25, `aa` is 26, and so on. Letters are case-insensitive (`K` is the same as `k`).
* **`{byte:bit}`**: one bit (0–7) of a byte, where the byte is written as a letter like above:
  * `{j:7}` is bit 7 of byte `j` (offset 9).
  * `{F:1}` is bit 1 of byte `f` (offset 5). `F` is a letter here, not hex 15.

### Operators
* Basic arithmetic: `+`, `-`, `*`, `/`
* Parentheses for precedence: `(a * 256 + b) / 10`
* Left shift: `<`, used to combine bytes: `(a<8)+b` is `a*256+b`. `<` binds loosest of all
  operators, so always parenthesize it: `a<8+b` means `a<(8+b)`, not `(a<8)+b`.

### Built-in Functions
* **`SIGNED(x)`**: Interprets single byte `x` as a signed 8-bit integer (-128 to 127).
* **`INT24(a:b:c)`**: Combines three bytes into a 24-bit unsigned integer (`a*65536 + b*256 + c`).
* **`MAX(x:y)`**: Returns the larger of two values.

Function arguments are separated by colons (`:`), not commas, since commas separate the CSV
columns. Names are case-insensitive (`Signed(k)` works).

### Calculated / Inter-PID References
* **`val{Pid Name}`**: Reads the resolved value of another PID in the preset. Useful for derived calculations (e.g., combining pack voltage and current into kilowatts):
  ```csv
  Calculated Power kW,Power,,val{Battery Voltage} * val{Battery Current} / 1000,-150,300,kW,
  ```

---

## Starter Examples & Resources

* **Bundled Presets**: Sample CSV files are available in [`app/src/main/assets/presets/`](app/src/main/assets/presets/) (e.g. `ioniq5_awd_77kwh.csv`).
* **Torque Documentation**: [Torque OBD2 Wiki — Custom PIDs](https://torque-bhp.com/wiki/PIDs)
* **Community Open Source EV PIDs**: Many EV PID formulas have been cataloged by the EV community on GitHub (such as [JejuSoul/OBD-PIDs-for-HKMC-EVs](https://github.com/JejuSoul/OBD-PIDs-for-HKMC-EVs)).
