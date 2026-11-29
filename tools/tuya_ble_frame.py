"""Tuya BLE message framing, as specified in protocols/EARU/tuya-ble.md (section 2).

Pure functions, no Bluetooth. Follows the open-source ha_tuya_ble reference (MIT). Not yet verified against the
EARU module: see the document for what is observed and what is not.
"""
from __future__ import annotations

import hashlib
import os
import struct
from dataclasses import dataclass

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

GATT_MTU = 20  # bytes per chunk written to / notified by the device

FLAG_AUTH = 0x01
FLAG_LOGIN = 0x04
FLAG_SESSION = 0x05

CODE_DEVICE_INFO = 0x0000
CODE_PAIR = 0x0001
CODE_DPS = 0x0002
CODE_DEVICE_STATUS = 0x0003


def crc16(data: bytes) -> int:
    """CRC-16/MODBUS: init 0xFFFF, reflected polynomial 0xA001."""
    crc = 0xFFFF
    for byte in data:
        crc ^= byte
        for _ in range(8):
            lsb = crc & 1
            crc >>= 1
            if lsb:
                crc ^= 0xA001
    return crc


def pack_varint(value: int) -> bytes:
    """Little-endian base-128: 7 data bits per byte, high bit means more bytes follow."""
    if value < 0:
        raise ValueError("varint must be non-negative")
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            byte |= 0x80
        out.append(byte)
        if not value:
            return bytes(out)


def unpack_varint(data: bytes, pos: int) -> tuple[int, int]:
    """Returns (value, new_position). Rejects values needing more than 4 bytes, like the reference."""
    result = 0
    for offset in range(5):
        if pos + offset >= len(data):
            raise ValueError("truncated varint")
        byte = data[pos + offset]
        result |= (byte & 0x7F) << (7 * offset)
        if not byte & 0x80:
            if offset + 1 > 4:
                raise ValueError("varint too long")
            return result, pos + offset + 1
    raise ValueError("varint too long")


def login_key(local_key: str) -> bytes:
    """MD5 of the first 6 ASCII characters of the account's local key."""
    return hashlib.md5(local_key[:6].encode()).digest()


def session_key(local_key: str, srand: bytes) -> bytes:
    """MD5(local_key[:6] + srand), srand being the 6 bytes at data[6:12] of the device-info reply."""
    if len(srand) != 6:
        raise ValueError("srand must be 6 bytes")
    return hashlib.md5(local_key[:6].encode() + srand).digest()


def _aes_cbc(key: bytes, iv: bytes, encrypt: bool, data: bytes) -> bytes:
    c = Cipher(algorithms.AES(key), modes.CBC(iv))
    op = c.encryptor() if encrypt else c.decryptor()
    return op.update(data) + op.finalize()


def build_message(seq: int, response_to: int, code: int, data: bytes, key: bytes, flag: int, iv: bytes | None = None) -> bytes:
    """security_flag | IV | AES-128-CBC(seq | response_to | code | len | data | crc16, zero padded to 16)."""
    iv = iv if iv is not None else os.urandom(16)
    if len(iv) != 16:
        raise ValueError("IV must be 16 bytes")
    raw = struct.pack(">IIHH", seq, response_to, code, len(data)) + data
    raw += struct.pack(">H", crc16(raw))
    raw += b"\x00" * (-len(raw) % 16)
    return bytes([flag]) + iv + _aes_cbc(key, iv, True, raw)


@dataclass
class Message:
    flag: int
    seq: int
    response_to: int
    code: int
    data: bytes


def parse_message(message: bytes, keys: dict[int, bytes]) -> Message:
    """Decrypts with the key selected by the security flag in byte 0 and checks the CRC."""
    if len(message) < 17 + 16:
        raise ValueError("message too short")
    flag = message[0]
    if flag not in keys:
        raise ValueError(f"no key for security flag {flag}")
    iv, ciphertext = message[1:17], message[17:]
    if len(ciphertext) % 16:
        raise ValueError("ciphertext is not a multiple of 16 bytes")
    raw = _aes_cbc(keys[flag], iv, False, ciphertext)
    seq, response_to, code, length = struct.unpack(">IIHH", raw[:12])
    end = 12 + length
    if len(raw) < end:
        raise ValueError("declared data length exceeds message")
    if len(raw) > end:
        (got,) = struct.unpack(">H", raw[end:end + 2])
        if got != crc16(raw[:end]):
            raise ValueError("bad CRC")
    return Message(flag, seq, response_to, code, raw[12:end])


def fragment(message: bytes, protocol_version: int = 2, mtu: int = GATT_MTU) -> list[bytes]:
    """Splits an encrypted message into chunks of at most [mtu] bytes."""
    chunks, pos, n = [], 0, 0
    while pos < len(message):
        head = pack_varint(n)
        if n == 0:
            head += pack_varint(len(message)) + bytes([(protocol_version << 4) & 0xFF])
        part = message[pos:pos + mtu - len(head)]
        chunks.append(head + part)
        pos += len(part)
        n += 1
    return chunks


class Reassembler:
    """Feeds notification chunks; returns the full encrypted message once all bytes have arrived."""

    def __init__(self) -> None:
        self._reset()

    def _reset(self) -> None:
        self._buf = bytearray()
        self._expected_chunk = 0
        self._total = 0

    def feed(self, chunk: bytes) -> bytes | None:
        n, pos = unpack_varint(chunk, 0)
        if n < self._expected_chunk:   # restart: the reference drops the partial message
            self._reset()
        if n != self._expected_chunk:
            return None
        if n == 0:
            self._buf = bytearray()
            self._total, pos = unpack_varint(chunk, pos)
            pos += 1                    # protocol-version byte
        self._buf += chunk[pos:]
        self._expected_chunk += 1
        if len(self._buf) >= self._total:
            done = bytes(self._buf[:self._total])
            self._reset()
            return done
        return None
