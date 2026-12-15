#!/usr/bin/env python3
"""Minecraft 26.3 vanilla dedicated-server smoke test for Observer block states.

This verifies the server runtime and all six Observer facing states.
It does NOT execute the client-only Litematica Printer code.
"""
from __future__ import annotations

import os
import socket
import struct
import sys
import time

HOST = os.environ.get("RCON_HOST", "127.0.0.1")
PORT = int(os.environ.get("RCON_PORT", "25575"))
PASSWORD = os.environ["RCON_PASSWORD"]
POS = "0 80 0"


def read_exact(sock: socket.socket, size: int) -> bytes:
    chunks = bytearray()
    while len(chunks) < size:
        part = sock.recv(size - len(chunks))
        if not part:
            raise ConnectionError("RCON connection closed unexpectedly")
        chunks.extend(part)
    return bytes(chunks)


def read_packet(sock: socket.socket) -> tuple[int, int, str]:
    length = struct.unpack("<i", read_exact(sock, 4))[0]
    if length < 10 or length > 1_000_000:
        raise ValueError(f"Invalid RCON packet length: {length}")
    payload = read_exact(sock, length)
    request_id, packet_type = struct.unpack("<ii", payload[:8])
    body = payload[8:]
    if not body.endswith(b"\\x00"):
        raise ValueError("Malformed RCON response")
    return request_id, packet_type, body[:-1].decode("utf-8", errors="replace")


class Rcon:
    def __init__(self) -> None:
        self.sock = socket.create_connection((HOST, PORT), timeout=5)
        self.sock.settimeout(5)
        self._send(1, 3, PASSWORD)
        request_id, packet_type, _ = self._receive()
        if request_id == -1 or packet_type != 2:
            raise PermissionError("RCON authentication failed")

    def _send(self, request_id: int, packet_type: int, body: str) -> None:
        data = body.encode("utf-8") + b"\\x00"
        payload = struct.pack("<ii", request_id, packet_type) + data
        self.sock.sendall(struct.pack("<i", len(payload)) + payload)

    def _receive(self) -> tuple[int, int, str]:
        return read_packet(self.sock)

    def command(self, command: str) -> str:
        self._send(2, 2, command)
        request_id, packet_type, response = self._receive()
        if request_id != 2 or packet_type != 0:
            raise RuntimeError(
                f"Unexpected RCON response for {command!r}: "
                f"id={request_id}, type={packet_type}"
            )
        return response

    def close(self) -> None:
        self.sock.close()


def main() -> int:
    client = Rcon()
    try:
        print("[server] RCON connected")
        print("[server] " + client.command("time query gametime").strip())

        objective = "observer_smoke"
        client.command(f"scoreboard objectives add {objective} dummy")

        facings = ("down", "up", "north", "south", "west", "east")
        for facing in facings:
            placement = client.command(
                f"setblock {POS} minecraft:observer[facing={facing}] replace"
            )
            if "error" in placement.lower() or "unknown" in placement.lower():
                raise RuntimeError(
                    f"Could not set Observer facing={facing}: {placement}"
                )

            client.command(f"scoreboard players set #state {objective} 0")
            client.command(
                f"execute if block {POS} minecraft:observer[facing={facing}] "
                f"run scoreboard players set #state {objective} 1"
            )
            result = client.command(
                f"scoreboard players get #state {objective}"
            )
            if "has 1" not in result:
                raise AssertionError(
                    f"Observer facing={facing} did not match its state: {result}"
                )
            print(f"[pass] Observer facing={facing}")

        print("[pass] Minecraft 26.3 server accepted all six Observer states")
        return 0
    finally:
        client.close()


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"[fail] {exc}", file=sys.stderr)
        raise
