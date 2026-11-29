#!/usr/bin/env python3.11
"""Generate the local Python constant used by tuya_sdk_account.py."""
import argparse
from fractions import Fraction
import hashlib
from pathlib import Path
import os
import re
import struct
import tempfile
import tomllib
import zipfile

# The bundled ARM64 library's transform XORs the recovered 32-byte value
# with this mask. Verified by executing transform in an ARM64 emulator.
ALGORITHM_SHA256 = "29541644c93440a4bd9a3cfb536c02140b775454eb7e363205b8493d3ab4a294"
BITMAP_TRANSFORM_MASK = bytes.fromhex(
    "ffffffff8a09a378fc13b4674f30f32a1642000643b8c6c9ffffffffb396c3e0"
)

def interpolate_zero(points):
    """Exact constant coefficient of the polynomial through the given points."""
    if not points or len({x for x, _ in points}) != len(points):
        raise ValueError("Invalid bitmap coordinates")
    value = Fraction(0)
    for i, (x, y) in enumerate(points):
        term = Fraction(y)
        for j, (other_x, _) in enumerate(points):
            if i != j:
                term *= Fraction(-other_x, x - other_x)
        value += term
    if value.denominator != 1 or value < 0:
        raise ValueError("Bitmap reconstruction did not produce a nonnegative integer")
    n = int(value)
    return n.to_bytes(max(1, (n.bit_length() + 7) // 8), "big")


def decode_bitmap(app_key: str, bitmap: bytes) -> list[bytes]:
    """Port of read_keys_from_content; supports bitmap format selectors 1 and 2."""
    if len(bitmap) < 54 or bitmap[:2] != b"BM":
        raise ValueError("Security asset is not a BMP")
    size, offset = struct.unpack_from("<I", bitmap, 2)[0], struct.unpack_from("<I", bitmap, 10)[0]
    bits, compression = struct.unpack_from("<H", bitmap, 28)[0], struct.unpack_from("<I", bitmap, 30)[0]
    if size != len(bitmap) or offset != 54 or bits not in (24, 32) or compression != 0:
        raise ValueError("Unsupported security bitmap layout")
    pixels = bitmap[54:]
    hashed = 0
    for byte in app_key.encode():
        hashed = (31 * hashed + byte) & 0xffffffff
    hashed = abs(hashed if hashed < 0x80000000 else hashed - 0x100000000)
    start = (hashed % len(pixels)) // 2
    mode = pixels[start]
    pos = start + 1

    def read(n):
        nonlocal pos
        if not 0 <= n <= 255:
            raise ValueError("Invalid encoded length")
        out = bytearray()
        for _ in range(n):
            if mode == 2:
                out.append(sum((pixels[(pos + i) % len(pixels)] & 1) << i for i in range(8)))
                pos += 8
            else:
                out.append(pixels[pos % len(pixels)])
                pos += 1
        return bytes(out)

    if mode not in (1, 2):
        raise ValueError(f"Unsupported bitmap format {mode}; check AppKey/security AAR pairing")
    count, total = read(1)[0], read(1)[0]
    if not 1 <= count <= 5 or not total or total % count:
        raise ValueError("Invalid bitmap key/coordinate count")
    if mode == 2:
        pos += 32
    else:
        def word(index):
            return int.from_bytes(bytes(pixels[(index+i) % len(pixels)] for i in range(4)), "big")
        pos = (word(start + 3) ^ start) % len(pixels)
    points = []
    for _ in range(total):
        previous = pos
        x = int.from_bytes(read(read(1)[0]), "big")
        y = int.from_bytes(read(read(1)[0]), "big")
        points.append((x, y))
        if mode == 1:
            pos = (word(pos) ^ previous) % len(pixels)
    per_key = total // count
    return [interpolate_zero(points[i:i+per_key]) for i in range(0, total, per_key)]



def main():
    root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, default=root / "tuya.toml")
    parser.add_argument("--bitmap", type=Path, help="Override the bitmap in the security AAR")
    parser.add_argument("--security-aar", type=Path,
                        default=root / "app/libs/security-algorithm-1.0.0-beta.aar")
    parser.add_argument("--write-toml", action="store_true",
                        help="Also store the key as android.bitmap_key in the config, for the Kotlin build")
    args = parser.parse_args()
    app_key = tomllib.loads(args.config.read_text())["android"]["app_key"]
    with zipfile.ZipFile(args.security_aar) as archive:
        algorithm = archive.read("jni/arm64-v8a/libthing_security_algorithm.so")
        if hashlib.sha256(algorithm).hexdigest() != ALGORITHM_SHA256:
            parser.error("Security AAR has a different native transform. This generator supports your current AAR only.")
        data = args.bitmap.read_bytes() if args.bitmap else archive.read("assets/t_s.bmp")
    recovered = decode_bitmap(app_key, data)[0]
    if len(recovered) != len(BITMAP_TRANSFORM_MASK):
        parser.error("Expected a 32-byte bitmap key for this security AAR")
    key = bytes(a ^ b for a, b in zip(recovered, BITMAP_TRANSFORM_MASK, strict=True))
    target = Path(__file__).with_name("_tuya_bitmap_key.py")
    with tempfile.NamedTemporaryFile(mode="w", dir=target.parent, delete=False) as out:
        print("# Generated by generate_tuya_bitmap_key.py", file=out)
        print(f"APP_KEY_SHA256 = {hashlib.sha256(app_key.encode()).hexdigest()!r}", file=out)
        print(f"BITMAP_KEY = {key!r}", file=out)
    os.replace(out.name, target)
    print(f"Generated {target.name} ({len(key)} bytes).")
    if args.write_toml:
        text = args.config.read_text()
        line = f'bitmap_key = "{key.decode("ascii")}"'
        if re.search(r"^bitmap_key\s*=", text, re.M):
            text = re.sub(r"^bitmap_key\s*=.*$", line, text, flags=re.M)
        else:
            text = re.sub(r"^(\[android\]\n(?:(?!\[).*\n)*?app_secret\s*=.*\n)", lambda m: m[1] + line + "\n", text, count=1, flags=re.M)
        args.config.write_text(text)
        print("Stored android.bitmap_key in", args.config)

if __name__ == "__main__":
    main()
