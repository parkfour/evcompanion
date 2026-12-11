#!/usr/bin/env python3
"""Self-check for obdb_to_preset.py: python3 -I tools/test_obdb_to_preset.py"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from obdb_to_preset import address, equation, letters, num  # noqa: E402

# Byte letters follow the app's spreadsheet scheme.
assert [letters(i) for i in (0, 25, 26, 31, 52)] == ["a", "z", "aa", "af", "ba"]

# Same formulas as the hand-made IONIQ 5 preset that works in the car.
assert equation({"bix": 32, "len": 8, "div": 2}) == "e/2"                                   # SoC BMS
assert equation({"bix": 248, "len": 8, "div": 2}) == "af/2"                                 # SoC display
assert equation({"bix": 80, "len": 16, "div": 10, "sign": True}) == "(Signed(k)*256+l)/10"  # pack current
assert equation({"bix": 77, "len": 1}) == "{j:2}"                                           # one flag bit
assert equation({"bix": 72, "len": 16, "blsb": True, "div": 512}) == "(k*256+j)/512"        # little endian
assert equation({"bix": 16, "len": 16, "mul": -1, "div": 100, "sign": True}) == "(Signed(c)*256+d)*(-1)/100"
assert equation({"len": 8, "add": -40}) == "a-40"
assert equation({"bix": 3, "len": 4}) is None                                               # not byte aligned

# Addressing: standard 11-bit, non-standard reply, extended address, 29-bit forms.
assert address({"hdr": "7E4", "rax": "7EC"}) == ("7E4", None)
assert address({"hdr": "710", "rax": "77A"}) == ("710", "77A")
assert address({"hdr": "6F1", "rax": "607", "eax": "07"}) == ("6F1:07", "607")
assert address({"hdr": "DACB"}) == ("18DACBF1", "18DAF1CB")
assert address({"hdr": "DA17", "rax": "17"}) == ("18DA17F1", "18DAF117")
assert address({"hdr": "DA28", "pri": "14"}) == ("14DA28F1", "14DAF128")
assert address({"hdr": "D016", "pri": "1D", "tst": "35", "rax": "1EC6AE80"}) == ("1DD01635", "1EC6AE80")
assert num(0.00001) == "0.00001" and num(2.56) == "2.56" and num(100.0) == "100"
assert equation({"len": 8, "div": -5}) == "a/(-5)"
print("ok")
