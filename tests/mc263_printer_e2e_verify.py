#!/usr/bin/env python3
"""Verify that the dedicated server received the printer placement."""
from __future__ import annotations

import os
import sys
import time

from mc263_observer_server_smoke import Rcon

HOST = os.environ.get("RCON_HOST", "127.0.0.1")
WAIT_SECONDS = int(os.environ.get("MC_TEST_WAIT_SECONDS", "180"))


def main() -> int:
    deadline = time.monotonic() + WAIT_SECONDS
    last_error: Exception | None = None
    while time.monotonic() < deadline:
        try:
            client = Rcon()
            break
        except Exception as exc:
            last_error = exc
            time.sleep(2)
    else:
        raise TimeoutError(f"Could not reconnect to RCON: {last_error}")

    try:
        state = client.command("data get block 0 65 0")
        print(f"[verify] {state.strip()}")
        normalized = state.lower()
        if "minecraft:observer" not in normalized or "facing=up" not in normalized:
            raise AssertionError(
                "Server did not confirm minecraft:observer[facing=up] at 0 65 0"
            )
        lower = client.command("data get block 0 64 0")
        upper = client.command("data get block 0 66 0")
        print(f"[verify] lower support: {lower.strip()}")
        print(f"[verify] observed block: {upper.strip()}")
        if "minecraft:stone" not in lower.lower() or "minecraft:stone" not in upper.lower():
            raise AssertionError("Observer support/input blocks changed unexpectedly")
        print("[verify] PASS_SERVER_OBSERVER facing=up")
        return 0
    finally:
        client.close()


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"[verify] FAIL {exc}", file=sys.stderr)
        raise
