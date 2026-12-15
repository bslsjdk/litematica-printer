#!/usr/bin/env python3
"""Prepare a small isolated world for the real Fabric-client printer test."""
from __future__ import annotations

import os
import sys
import time

from mc263_observer_server_smoke import Rcon

PLAYER = os.environ.get("MC_TEST_PLAYER", "PrinterTest")
WAIT_SECONDS = int(os.environ.get("MC_TEST_WAIT_SECONDS", "180"))


def connect() -> Rcon:
    deadline = time.monotonic() + WAIT_SECONDS
    last_error: Exception | None = None
    while time.monotonic() < deadline:
        try:
            client = Rcon()
            print("[prepare] RCON connected", flush=True)
            return client
        except Exception as exc:
            last_error = exc
            time.sleep(2)
    raise TimeoutError(f"RCON did not become ready: {last_error}")


def main() -> int:
    client = connect()
    try:
        deadline = time.monotonic() + WAIT_SECONDS
        while time.monotonic() < deadline:
            listing = client.command("list")
            print(f"[prepare] {listing.strip()}", flush=True)
            if PLAYER in listing:
                break
            time.sleep(1)
        else:
            raise TimeoutError(f"Test client {PLAYER!r} did not join")

        commands = [
            "gamerule doDaylightCycle false",
            "gamerule doWeatherCycle false",
            "time set day",
            "weather clear",
            "fill -4 62 -4 4 62 4 minecraft:stone",
            "setblock 0 64 0 minecraft:stone",
            "setblock 0 65 0 minecraft:air",
            "setblock 0 66 0 minecraft:stone",
            f"gamemode creative {PLAYER}",
            f"clear {PLAYER}",
            f"give {PLAYER} minecraft:observer 64",
            f"tp {PLAYER} 2.5 63 0.5",
            # Written last: the client harness waits for this marker before
            # loading its schematic or enabling the printer.
            "setblock 4 64 0 minecraft:gold_block",
        ]
        for command in commands:
            result = client.command(command)
            print(f"[prepare] > {command}\n[prepare] {result.strip()}", flush=True)
            if "unknown command" in result.lower() or "error" in result.lower():
                raise RuntimeError(f"Server rejected {command!r}: {result}")

        print("[prepare] WORLD_READY", flush=True)
        return 0
    finally:
        client.close()


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"[prepare] FAIL {exc}", file=sys.stderr, flush=True)
        raise
