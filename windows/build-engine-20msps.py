"""Build the PhoneVisual bootstrap-rate variant of the pinned Kepyur WASM.

Equivalent source change in native/radio/radio.cpp, Radio::open:
    s.rate_sel = 1;   // upstream bootstrap at 40 MS/s
    s.rate_sel = 2;   // PhoneVisual bootstrap at 20 MS/s
"""
from hashlib import sha256
from pathlib import Path
import sys

UPSTREAM = "213a22f10ff74c20683f1bde55255f42a1050aa0c709d0821ed0dafd4b369ae0"
CODE = 0xD5A00
source, target = map(Path, sys.argv[1:])
engine = bytearray(source.read_bytes())
if sha256(engine).hexdigest() != UPSTREAM:
    raise SystemExit("Unexpected Kepyur build")
# Radio::open writes rate_sel at RxSettings+8 immediately before freq (=5769 MHz).
if engine[CODE - 2:CODE + 7] != bytes.fromhex("20 01 41 01 36 02 70 20 01"):
    raise SystemExit("Unexpected RxSettings initializer")
engine[CODE + 1] = 2
target.write_bytes(engine)
