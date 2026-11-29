#!/usr/bin/env python3
"""List ATT traffic (writes, notifications, reads) from an Android btsnoop_hci.log, for Bluetooth LE protocol work.

    python3 tools/btsnoop_att.py btsnoop_hci.log [--handle 0x0021] [--raw]

Direction: > phone to device, < device to phone. Only complete (unfragmented) L2CAP frames on the ATT channel are shown.
"""
import argparse
import struct
import sys

OPCODES = {0x02: "MTU req", 0x03: "MTU rsp", 0x08: "ReadByType req", 0x09: "ReadByType rsp", 0x0A: "Read req", 0x0B: "Read rsp",
           0x10: "ReadByGroup req", 0x11: "ReadByGroup rsp", 0x12: "Write req", 0x13: "Write rsp", 0x52: "Write cmd",
           0x1B: "Notify", 0x1D: "Indicate", 0x01: "Error", 0x04: "FindInfo req", 0x05: "FindInfo rsp"}


def records(data):
    if data[:8] != b"btsnoop\0":
        raise SystemExit("not a btsnoop file")
    pos = 16
    while pos + 24 <= len(data):
        orig, incl, flags, _drops, ts = struct.unpack(">IIIIq", data[pos:pos + 24])
        yield ts, flags, data[pos + 24:pos + 24 + incl]
        pos += 24 + incl


def l2cap_frames(data):
    """Yield (timestamp, flags, connection, cid, payload), joining ACL fragments (PB flag 2 = start, 1 = continuation)."""
    partial = {}
    for ts, flags, pkt in records(data):
        if not pkt or pkt[0] != 2 or len(pkt) < 5:       # H4 ACL data only
            continue
        word = struct.unpack("<H", pkt[1:3])[0]
        conn, pb = word & 0x0FFF, (word >> 12) & 3
        body, key = pkt[5:], (word & 0x0FFF, flags & 1)
        if pb == 1 and key in partial:
            partial[key][1] += body
        elif pb in (0, 2):
            partial[key] = [ts, bytearray(body)]
        else:
            continue
        t, buf = partial[key]
        if len(buf) >= 4:
            need = struct.unpack("<H", buf[:2])[0] + 4
            if len(buf) >= need:
                del partial[key]
                yield t, flags, conn, struct.unpack("<H", buf[2:4])[0], bytes(buf[4:need])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("log"); ap.add_argument("--handle", help="only this ATT handle, e.g. 0x0021")
    args = ap.parse_args()
    want = int(args.handle, 16) if args.handle else None
    t0 = None
    for ts, flags, conn, cid, att in l2cap_frames(open(args.log, "rb").read()):
        if cid != 4 or not att:
            continue
        t0 = t0 or ts
        op = att[0]
        handle = struct.unpack("<H", att[1:3])[0] if op in (0x12, 0x52, 0x1B, 0x1D, 0x0A) and len(att) >= 3 else None
        if want is not None and handle != want:
            continue
        direction = "<" if flags & 1 else ">"
        body = att[3:] if handle is not None else att[1:]
        print(f"{(ts - t0) / 1e6:9.3f}s conn={conn:03x} {direction} {OPCODES.get(op, hex(op)):<14} " +
              (f"h=0x{handle:04x} " if handle is not None else "") + body.hex())


if __name__ == "__main__":
    main()
