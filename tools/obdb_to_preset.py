#!/usr/bin/env python3
"""Convert an OBDb signal set (https://github.com/OBDb, CC BY-SA 4.0) into an EV Companion
preset CSV plus the "ecus" block of its vehicle profile.

    python3 -I tools/obdb_to_preset.py <spec.json> <obdb default.json> <out.csv> <out-vehicle.json>

The spec picks what to take, because whole signal sets are too big to poll every cycle:
  {
    "title": "~comment line(s) for the CSV head",
    "year": 2024,                                  # resolves OBDb year filters; null = ignore
    "commands": ["7E4:220101", "DACB:2227C6"],     # hdr:service+pid; every signal of each
    "rename": {"OBDB_SIGNAL_ID": "000_Battery Current"},  # canonical names the app knows
    "skip": ["OBDB_SIGNAL_ID"],
    "ecuNames": {"7E4": "BMS (Battery)"},
    "extraRows": ["004_CALC Battery Power,Power,,val{...}*val{...}/1000,-400,400,kW,"],
    "vehicle": {...}                               # vehicle profile; "ecus" is filled in
  }

Header strings in the CSV follow Elm327Driver's grammar: 11-bit "7E4", 11-bit with an extended
address "6F1:07", or a full 29-bit ID "18DACBF1".
"""
import json
import sys

UNITS = {
    "percent": "%", "volts": "V", "amps": "A", "celsius": "C", "kilometersPerHour": "km/h",
    "kilometers": "km", "kilowatts": "kW", "kilowattHours": "kWh", "rpm": "rpm",
    "kilopascal": "kPa", "watts": "W", "ampereHours": "Ah", "seconds": "s", "hours": "h",
    "milliamps": "mA", "millivolts": "mV", "degrees": "deg", "scalar": "", "unknown": "",
    "offon": "", "noyes": "", "yesno": "",
}


def letters(index):
    """Byte offset -> the app's spreadsheet-style byte variable (0 = a, 26 = aa)."""
    s = ""
    index += 1
    while index:
        index, r = divmod(index - 1, 26)
        s = chr(ord("a") + r) + s
    return s


def num(x):
    """Plain decimal: the app's formula parser has no exponent notation."""
    if float(x).is_integer():
        return str(int(x))
    return ("%.12f" % x).rstrip("0")


def equation(fmt):
    bix, length = fmt.get("bix", 0), fmt["len"]
    if length == 1:
        return "{%s:%d}" % (letters(bix // 8), 7 - bix % 8)
    if bix % 8 or length % 8 or length > 32:
        return None  # not byte aligned: the formula language can't express it
    first = bix // 8
    idx = list(range(first, first + length // 8))
    if fmt.get("blsb"):
        idx.reverse()
    terms = []
    for i, b in enumerate(idx):
        var = letters(b)
        if i == 0 and fmt.get("sign"):
            var = "Signed(%s)" % var
        weight = 256 ** (len(idx) - 1 - i)
        terms.append(var if weight == 1 else "%s*%d" % (var, weight))
    expr = "+".join(terms)
    if len(terms) > 1:
        expr = "(%s)" % expr
    if fmt.get("mul", 1) != 1:
        mul = num(fmt["mul"])
        expr += "*" + (mul if fmt["mul"] > 0 else "(%s)" % mul)
    if fmt.get("div", 1) != 1:
        div = num(fmt["div"])
        expr += "/" + (div if fmt["div"] > 0 else "(%s)" % div)
    add = fmt.get("add", 0)
    if add:
        expr = "%s%s%s" % (expr, "+" if add > 0 else "-", num(abs(add)))
    return expr


def year_ok(flt, year):
    if not flt or year is None:
        return True
    if year in flt.get("years", []):
        return True
    lo, hi = flt.get("from"), flt.get("to")
    if lo is None and hi is None:
        return False
    return (lo is None or year >= lo) and (hi is None or year <= hi)


def address(cmd):
    """-> (request header string, receive filter or None)."""
    hdr, rax = cmd["hdr"], cmd.get("rax")
    if len(hdr) == 3:
        if "eax" in cmd:
            return "%s:%s" % (hdr, cmd["eax"]), rax
        standard = "%03X" % (int(hdr, 16) + 8)
        return hdr, (rax if rax and rax.upper() != standard else None)
    pri = cmd.get("pri", "18")
    req = pri + hdr + cmd.get("tst", "F1")
    if rax and len(rax) > 6:
        reply = rax
    elif rax and len(rax) <= 2:
        reply = pri + "DA" + cmd.get("tst", "F1") + rax
    elif rax:
        reply = pri + rax
    else:  # physical addressing: the reply swaps target and tester
        reply = pri + hdr[:2] + cmd.get("tst", "F1") + hdr[2:]
    return req.upper(), reply.upper()


def main(spec_path, obdb_path, csv_path, ecus_path):
    spec = json.load(open(spec_path))
    obdb = json.load(open(obdb_path))
    year, rename, skip = spec.get("year"), spec.get("rename", {}), set(spec.get("skip", []))
    wanted = [c.upper() for c in spec["commands"]]
    picked = {}
    for cmd in obdb["commands"]:
        if not year_ok(cmd.get("filter"), year):
            continue
        (service, pid), = cmd["cmd"].items()
        key = ("%s:%s%s" % (cmd["hdr"], service, pid)).upper()
        if key in wanted and key not in picked:
            if cmd.get("din", "03") != "03":
                sys.exit("%s needs diagnostic session %s; only 03 (extended) is supported" % (key, cmd["din"]))
            picked[key] = cmd
    missing = [k for k in wanted if k not in picked]
    if missing:
        sys.exit("not in signal set: %s" % missing)

    rows, ecus = [], {}
    for key in wanted:
        cmd = picked[key]
        (service, pid), = cmd["cmd"].items()
        header, receive = address(cmd)
        ecu = ecus.setdefault(header, {"header": header})
        name = spec.get("ecuNames", {}).get(header)
        if name:
            ecu["name"] = name
        if receive:
            ecu["receiveFilter"] = receive
        # Standard 11-bit pairs (reply = request + 8) get correct flow control from the adapter.
        if ":" in header or (cmd.get("fcm1") and (receive or len(header) == 8)):
            ecu["flowControl"] = True
        if "din" in cmd:
            ecu["diagnosticSession"] = cmd["din"]
        if cmd["freq"] >= 2:
            ecu.setdefault("pidIntervalsMs", {})[(service + pid).upper()] = int(cmd["freq"] * 1000)
        for sig in cmd["signals"]:
            fmt = sig["fmt"]
            if sig["id"] in skip or "map" in fmt or not year_ok(sig.get("filter"), year):
                continue
            eq = equation(fmt)
            if eq is None:
                print("skipped (unaligned): %s" % sig["id"], file=sys.stderr)
                continue
            unit = UNITS.get(fmt.get("unit", "scalar"), fmt.get("unit", ""))
            if unit == "kPa":  # the app's tire tiles are psi
                eq, unit = "(%s)*0.145038" % eq, "psi"
                fmt = dict(fmt, min=fmt.get("min", 0) * 0.145038, max=fmt.get("max", 0) * 0.145038)
            label = rename.get(sig["id"], "001_" + sig.get("name", sig["id"]).replace(",", ""))
            short = label.split("_", 1)[-1][:12]
            lo, hi = fmt.get("min", 0), fmt.get("max", 0)
            rows.append([label, short, "0x" + (service + pid).upper(), eq, num(lo), num(hi), unit, header])

    with open(csv_path, "w") as out:
        out.write("Name,ShortName,ModeAndPID,Equation,Min Value,Max Value,Units,Header\n")
        for line in spec["title"].splitlines():
            out.write("~%s\n" % line)
        out.write("~Signals from OBDb (https://github.com/OBDb), CC BY-SA 4.0\n")
        for r in rows:
            out.write(",".join(r) + "\n")
        for r in spec.get("extraRows", []):
            out.write(r + "\n")
    vehicle = dict(spec.get("vehicle", {}))
    vehicle["ecus"] = list(ecus.values())
    with open(ecus_path, "w") as out:
        json.dump(vehicle, out, indent=2)
        out.write("\n")


if __name__ == "__main__":
    main(*sys.argv[1:5])
