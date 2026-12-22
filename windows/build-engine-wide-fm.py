from hashlib import sha256
from pathlib import Path
import struct
import sys

# Kepyur 43406cd with the documented 20 MS/s bootstrap.
PINNED = "30a01ae1316f8b1d4842884dfd5f07f0a82e230b287fdd2b795d87d6b557b505"
source, output = map(Path, sys.argv[1:])
engine = bytearray(source.read_bytes())
if sha256(engine).hexdigest() != PINNED:
    raise SystemExit("Unexpected engine build")
# ChannelFilter::steer: max(7, min(13, round(6 * measured sync depth))).
# Match the f32.const and the subsequent f32.max before raising the floor.
position = 0x078598
if engine[position:position + 6] != b"\x43" + struct.pack("<f", 7) + b"\x97":
    raise SystemExit("Unexpected filter operand")
struct.pack_into("<f", engine, position + 1, 13)
output.write_bytes(engine)
