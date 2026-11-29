#!/usr/bin/env python3
"""Tuya BLE provisioning for the 0xFD50 module variant: framing, keys, the four messages that set up Wi-Fi.

Everything here was decoded from a real pairing (Android HCI snoop log of the Tuya App SDK pairing an EARU module, all CRCs
verified) and is described in protocols/protocols.md section 2. Needs `cryptography`.

    from tuya_ble_session import Session
    s = Session(key11=bytes.fromhex(encryptedAuthKey), iv=bytes.fromhex(random), uuid="0123456789abcdef")
    writes = s.device_info_request()           # bytes to write to the write characteristic, in order
    ...
"""
from __future__ import annotations

import hashlib
import json
import os
import struct

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

MODE_KEY11, MODE_KEY12 = 0x0B, 0x0C
CMD_DEVICE_INFO, CMD_PAIR, CMD_WIFI = 0x0000, 0x0001, 0x801B
PROTOCOL_VERSION = 2          # high nibble of the byte after the length, in the phone's chunks (the module answers with 4)


def crc16(data: bytes) -> int:
    """CRC-16/MODBUS."""
    crc = 0xFFFF
    for byte in data:
        crc ^= byte
        for _ in range(8):
            crc = (crc >> 1) ^ 0xA001 if crc & 1 else crc >> 1
    return crc


def varint(n: int) -> bytes:
    out = bytearray()
    while True:
        low = n & 0x7F
        n >>= 7
        out.append(low | (0x80 if n else 0))
        if not n:
            return bytes(out)


def read_varint(buf: bytes, i: int) -> tuple[int, int]:
    value = shift = 0
    while True:
        b = buf[i]
        i += 1
        value |= (b & 0x7F) << shift
        shift += 7
        if not b & 0x80:
            return value, i


def _cbc(key: bytes, iv: bytes, data: bytes, decrypt: bool) -> bytes:
    c = Cipher(algorithms.AES(key), modes.CBC(iv))
    op = c.decryptor() if decrypt else c.encryptor()
    return op.update(data) + op.finalize()


def frame(sn: int, ack: int, cmd: int, data: bytes) -> bytes:
    """sn(4) ack(4) cmd(2) len(2) data crc16(2), big-endian, zero-padded to 16 bytes by [seal]."""
    body = struct.pack(">IIHH", sn, ack, cmd, len(data)) + data
    return body + struct.pack(">H", crc16(body))


def seal(mode: int, key: bytes, iv: bytes, fr: bytes) -> bytes:
    """mode(1) iv(16) AES-128-CBC(frame padded with zeros to 16)."""
    padded = fr + bytes(-len(fr) % 16)
    return bytes([mode]) + iv + _cbc(key, iv, padded, decrypt=False)


def unseal(key: bytes, message: bytes) -> tuple[int, int, int, bytes, bool]:
    """Returns sn, ack, cmd, data and whether the CRC matched."""
    iv, ct = message[1:17], message[17:]
    plain = _cbc(key, iv, ct[: len(ct) // 16 * 16], decrypt=True)
    sn, ack, cmd, ln = struct.unpack(">IIHH", plain[:12])
    data = plain[12:12 + ln]
    return sn, ack, cmd, data, crc16(plain[:12 + ln]) == struct.unpack(">H", plain[12 + ln:14 + ln])[0]


def chunks(message: bytes, max_packet: int = 20, version: int = PROTOCOL_VERSION) -> list[bytes]:
    """Splits a sealed message into GATT writes: first `0 | varint(total) | version<<4 | data`, then `n | data`."""
    out, first = [], varint(0) + varint(len(message)) + bytes([version << 4])
    room = max_packet - len(first)
    out.append(first + message[:room])
    rest, n = message[room:], 1
    while rest:
        head = varint(n)
        out.append(head + rest[: max_packet - len(head)])
        rest, n = rest[max_packet - len(head):], n + 1
    return out


class Reassembler:
    """Joins notification chunks into messages."""

    def __init__(self):
        self.total = 0
        self.buf = bytearray()
        self.version = 0

    def feed(self, chunk: bytes) -> bytes | None:
        n, i = read_varint(chunk, 0)
        if n == 0:
            self.total, i = read_varint(chunk, i)
            self.version = chunk[i] >> 4
            self.buf = bytearray(chunk[i + 1:])
        else:
            self.buf += chunk[i:]
        if self.total and len(self.buf) >= self.total:
            message, self.buf, self.total = bytes(self.buf[: self.total]), bytearray(), 0
            return message
        return None


def key12(key11: bytes, pair_rand: bytes) -> bytes:
    return hashlib.md5(key11 + pair_rand).digest()


# --- the advertisement ---------------------------------------------------------------------------------------------------

_B36 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"


def _decompress_id(raw: bytes) -> str:
    """Inverse of the firmware's ble_id_compress: 15 bytes hold twenty 6-bit characters (0-9, a-z, A-Z)."""
    out = []
    for i in range(5):
        a, b, c = raw[i * 3:i * 3 + 3]
        out += [a >> 2, ((a & 3) << 4) | (b >> 4), ((b & 15) << 2) | (c >> 6), c & 63]
    return "".join(_B36[v] for v in out)


def uuid_from_advertisement(service_data: bytes, manufacturer_data: bytes) -> str:
    """The module's `uuid` (its BLE ID) from what it advertises.

    service_data       the 0xFD50 service data: 4 bytes (frame control, 00, length) + the 16-character product key
    manufacturer_data  the company 0x07D0 data without the company id: encryption mode (1), ability (2), flags (1), then the
                       16-byte encrypted ID. Key and IV are both MD5(service_data); flags bit 0 means a compressed 20-character ID.
    """
    key = hashlib.md5(service_data).digest()
    plain = _cbc(key, key, manufacturer_data[4:20], decrypt=True)
    return _decompress_id(plain[:15]) if manufacturer_data[3] & 1 else plain.rstrip(b"\0").decode()


# --- the three requests -------------------------------------------------------------------------------------------------

def pair_data(uuid: str) -> bytes:
    """86 bytes: the ASCII uuid, then constant flags exactly as the SDK sent them (their meaning is not known)."""
    d = bytearray(86)
    d[:16] = uuid.encode()
    d[45] = 1
    d[82] = 1
    d[83] = 1
    return bytes(d)


def wifi_data(ssid: str, password: str, token: str, region: dict, country: str = "IL", prefix: int = 1) -> bytes:
    """Four-byte big-endian counter, then compact JSON with sorted keys, as the SDK's fastjson writes it."""
    body = {"ccode": country, "mac": "", "pwd": password, "reg": region, "ssid": ssid, "token": token}
    return struct.pack(">I", prefix) + json.dumps(body, separators=(",", ":"), sort_keys=True, ensure_ascii=False).encode()


class Session:
    def __init__(self, key11: bytes, iv: bytes, uuid: str, rng=os.urandom):
        self.key11, self.iv, self.uuid, self.rng = key11, iv, uuid, rng
        self.sn = 0
        self.key12: bytes | None = None

    def _next(self) -> int:
        self.sn += 1
        return self.sn

    def device_info_request(self, max_packet: int = 243) -> bytes:
        """First message: mode 0x0B, key11, and the IV the cloud issued with the key. data = max packet size (2 bytes)."""
        return seal(MODE_KEY11, self.key11, self.iv, frame(self._next(), 0, CMD_DEVICE_INFO, struct.pack(">H", max_packet)))

    def on_device_info(self, message: bytes) -> bytes:
        """Reads the module's answer, derives key12 from its pair_rand (data[6:12]); returns the pair_rand."""
        sn, ack, cmd, data, ok = unseal(self.key11, message)
        if not ok or cmd != CMD_DEVICE_INFO:
            raise ValueError("unexpected or damaged device-info reply")
        self.key12 = key12(self.key11, data[6:12])
        return data[6:12]

    def _sealed12(self, cmd: int, data: bytes) -> bytes:
        return seal(MODE_KEY12, self.key12, self.rng(16), frame(self._next(), 0, cmd, data))

    def pair_request(self) -> bytes:
        return self._sealed12(CMD_PAIR, pair_data(self.uuid))

    def wifi_request(self, ssid: str, password: str, token: str, region: dict, country: str = "IL") -> bytes:
        return self._sealed12(CMD_WIFI, wifi_data(ssid, password, token, region, country))
