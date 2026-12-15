#!/usr/bin/env python3
"""Materialize and verify the user-provided 26.3 brush-machine fluid fixture."""
from __future__ import annotations

import base64
import hashlib
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
FIXTURE_B64 = ROOT / "tests/fixtures/user-brush-machine.litematic.b64"
TARGET = ROOT / "versions/26.3/run/schematics/ci-fluid-fixtures/brush-machine.litematic"
REPORT = ROOT / "build/reports/mc263-user-fluid-fixture.json"
EXPECTED_SHA256 = "5c55a209cb78724ba600875a0edf2561f11cba9de025a0e0fff0919320df78bb"

sys.path.insert(0, str(Path(__file__).resolve().parent))
from download_mc263_schematic_corpus import analyse_schematic  # noqa: E402


def main() -> int:
    encoded = FIXTURE_B64.read_text(encoding="ascii").strip()
    raw = base64.b64decode(encoded, validate=True)
    digest = hashlib.sha256(raw).hexdigest()
    if digest != EXPECTED_SHA256:
        raise SystemExit(f"fluid fixture SHA-256 mismatch: {digest}")
    if len(raw) != 1269:
        raise SystemExit(f"fluid fixture size mismatch: {len(raw)}")

    TARGET.parent.mkdir(parents=True, exist_ok=True)
    TARGET.write_bytes(raw)

    result = analyse_schematic(
        TARGET,
        {
            "id": "user_brush_machine",
            "title": "User-provided brush machine fluid regression",
            "expected_blocks": 104,
            "dimensions": [7, 8, 7],
            "role": "fluid-regression",
            "focus": ["water-source", "flowing-water", "waterlogged", "lava-source", "flowing-lava"],
        },
    )

    features = result["features"]
    expected_features = {
        "water_blocks": 3,
        "water_source": 1,
        "water_flowing": 2,
        "waterlogged_blocks": 20,
        "lava_blocks": 9,
        "lava_source": 1,
        "lava_flowing": 8,
        "observer_blocks": 6,
        "trapdoors": 2,
        "leaves": 19,
    }
    actual_features = {key: features.get(key) for key in expected_features}
    mismatches = {
        key: {"expected": expected, "actual": actual_features.get(key)}
        for key, expected in expected_features.items()
        if actual_features.get(key) != expected
    }

    region_sizes = [list(region["size"]) for region in result["regions"]]
    if result["actual_region_count"] != 1:
        mismatches["actual_region_count"] = {
            "expected": 1, "actual": result["actual_region_count"]
        }
    if result["actual_volume"] != 392:
        mismatches["actual_volume"] = {"expected": 392, "actual": result["actual_volume"]}
    if result["actual_non_air_blocks"] != 104:
        mismatches["actual_non_air_blocks"] = {
            "expected": 104, "actual": result["actual_non_air_blocks"]
        }
    if region_sizes != [[7, 8, 7]]:
        mismatches["region_sizes"] = {"expected": [[7, 8, 7]], "actual": region_sizes}

    output = {
        "fixture": "brush-machine.litematic",
        "sha256": digest,
        "compressed_bytes": len(raw),
        "actual_non_air_blocks": result["actual_non_air_blocks"],
        "actual_volume": result["actual_volume"],
        "region_sizes": region_sizes,
        "features": actual_features,
        "metadata_warnings": result["metadata_warnings"],
        "mismatches": mismatches,
    }
    REPORT.parent.mkdir(parents=True, exist_ok=True)
    REPORT.write_text(json.dumps(output, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    if mismatches:
        raise SystemExit("user fluid regression fixture mismatch: " + json.dumps(mismatches, ensure_ascii=False))

    print(
        "[user-fluid-fixture] PASS "
        "blocks=104 volume=392 "
        "water_source=1 water_flowing=2 waterlogged=20 "
        "lava_source=1 lava_flowing=8 observers=6"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
