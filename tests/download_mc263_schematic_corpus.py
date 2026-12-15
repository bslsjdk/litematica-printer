#!/usr/bin/env python3
"""Download and structurally validate public Litematica .litematic files.

The binary corpus is kept in the CI workspace only. The script emits JSON
metadata and block-state counts; it never commits or uploads the source files.
"""
from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import math
import os
import struct
import sys
import tempfile
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from pathlib import Path
from typing import Any

MAX_COMPRESSED_BYTES = 12 * 1024 * 1024
MAX_UNCOMPRESSED_BYTES = 96 * 1024 * 1024
MAX_NBT_NODES = 5_000_000
MAX_NBT_DEPTH = 64
USER_AGENT = "LitematicaPrinter-CI/1.0 (private compatibility test)"


class CorpusError(RuntimeError):
    pass


@dataclass(frozen=True)
class NbtArray:
    tag_id: int
    length: int
    raw: bytes


class NbtReader:
    def __init__(self, data: bytes) -> None:
        self.data = data
        self.offset = 0
        self.nodes = 0

    def take(self, size: int) -> bytes:
        if size < 0 or self.offset + size > len(self.data):
            raise CorpusError(
                f"NBT truncated at byte {self.offset}: need {size}, have {len(self.data) - self.offset}"
            )
        result = self.data[self.offset:self.offset + size]
        self.offset += size
        return result

    def u8(self) -> int:
        return self.take(1)[0]

    def i32(self) -> int:
        return struct.unpack(">i", self.take(4))[0]

    def string(self) -> str:
        size = struct.unpack(">H", self.take(2))[0]
        return self.take(size).decode("utf-8", errors="strict")

    def payload(self, tag_id: int, depth: int = 0) -> Any:
        if depth > MAX_NBT_DEPTH:
            raise CorpusError("NBT nesting depth limit exceeded")
        self.nodes += 1
        if self.nodes > MAX_NBT_NODES:
            raise CorpusError("NBT node-count limit exceeded")

        if tag_id == 1:
            return struct.unpack(">b", self.take(1))[0]
        if tag_id == 2:
            return struct.unpack(">h", self.take(2))[0]
        if tag_id == 3:
            return self.i32()
        if tag_id == 4:
            return struct.unpack(">q", self.take(8))[0]
        if tag_id == 5:
            return struct.unpack(">f", self.take(4))[0]
        if tag_id == 6:
            return struct.unpack(">d", self.take(8))[0]
        if tag_id in (7, 11, 12):
            length = self.i32()
            element_size = {7: 1, 11: 4, 12: 8}[tag_id]
            if length < 0 or length > MAX_NBT_NODES:
                raise CorpusError(f"invalid NBT array length: {length}")
            raw = self.take(length * element_size)
            return NbtArray(tag_id, length, raw)
        if tag_id == 8:
            return self.string()
        if tag_id == 9:
            child_type = self.u8()
            count = self.i32()
            if count < 0 or count > MAX_NBT_NODES:
                raise CorpusError(f"invalid NBT list length: {count}")
            if child_type == 0 and count:
                raise CorpusError("non-empty NBT list has TAG_End element type")
            return [self.payload(child_type, depth + 1) for _ in range(count)]
        if tag_id == 10:
            compound: dict[str, Any] = {}
            while True:
                child_type = self.u8()
                if child_type == 0:
                    return compound
                if child_type < 1 or child_type > 12:
                    raise CorpusError(f"unknown NBT tag id: {child_type}")
                name = self.string()
                if name in compound:
                    raise CorpusError(f"duplicate NBT compound key: {name}")
                compound[name] = self.payload(child_type, depth + 1)
        raise CorpusError(f"unsupported NBT tag id: {tag_id}")

    def root_compound(self) -> dict[str, Any]:
        root_type = self.u8()
        if root_type != 10:
            raise CorpusError(f"expected root TAG_Compound (10), got {root_type}")
        _root_name = self.string()
        root = self.payload(root_type)
        if not isinstance(root, dict):
            raise CorpusError("root NBT payload is not a compound")
        if self.offset != len(self.data):
            raise CorpusError(f"trailing NBT bytes: {len(self.data) - self.offset}")
        return root


def load_gzipped_nbt(path: Path) -> dict[str, Any]:
    try:
        with path.open("rb") as raw:
            signature = raw.read(2)
        if signature != b"\x1f\x8b":
            raise CorpusError("file is not gzip-compressed NBT (.litematic)")
        with gzip.open(path, "rb") as stream:
            data = stream.read(MAX_UNCOMPRESSED_BYTES + 1)
        if len(data) > MAX_UNCOMPRESSED_BYTES:
            raise CorpusError(
                f"uncompressed NBT exceeds {MAX_UNCOMPRESSED_BYTES} bytes"
            )
        return NbtReader(data).root_compound()
    except (OSError, EOFError, gzip.BadGzipFile, UnicodeDecodeError, struct.error) as exc:
        raise CorpusError(f"could not decode gzip/NBT: {exc}") from exc


def download(url: str, source_page: str, target: Path) -> tuple[str, int]:
    target.parent.mkdir(parents=True, exist_ok=True)
    request = urllib.request.Request(
        url,
        headers={
            "User-Agent": USER_AGENT,
            "Accept": "application/octet-stream,application/gzip,*/*",
            "Referer": source_page,
        },
    )
    last_error: Exception | None = None
    for attempt in range(1, 7):
        temp_name: str | None = None
        try:
            with urllib.request.urlopen(request, timeout=50) as response:
                content_type = response.headers.get("Content-Type", "").lower()
                if "text/html" in content_type:
                    raise CorpusError(f"server returned HTML instead of a schematic ({content_type})")
                digest = hashlib.sha256()
                total = 0
                with tempfile.NamedTemporaryFile(
                    mode="wb", dir=target.parent, prefix=target.name + ".", suffix=".part", delete=False
                ) as out:
                    temp_name = out.name
                    while True:
                        chunk = response.read(128 * 1024)
                        if not chunk:
                            break
                        total += len(chunk)
                        if total > MAX_COMPRESSED_BYTES:
                            raise CorpusError(
                                f"compressed schematic exceeds {MAX_COMPRESSED_BYTES} bytes"
                            )
                        digest.update(chunk)
                        out.write(chunk)
            if total < 32:
                raise CorpusError(f"download too small to be a schematic: {total} bytes")
            os.replace(temp_name, target)
            return digest.hexdigest(), total
        except (urllib.error.URLError, TimeoutError, OSError, CorpusError) as exc:
            last_error = exc
            if temp_name:
                try:
                    Path(temp_name).unlink(missing_ok=True)
                except OSError:
                    pass
            if attempt < 6:
                # File hosts may rate-limit bursts of public asset downloads.
                retry_after = None
                if isinstance(exc, urllib.error.HTTPError):
                    retry_after = exc.headers.get("Retry-After")
                try:
                    delay = min(45.0, float(retry_after)) if retry_after else min(45.0, 2.0 ** attempt)
                except (TypeError, ValueError):
                    delay = min(45.0, 2.0 ** attempt)
                print(f"[corpus] retry {attempt}/6 in {delay:.0f}s: {exc}", file=sys.stderr, flush=True)
                time.sleep(delay)
    raise CorpusError(f"download failed after 6 attempts: {last_error}")


def integer(compound: Any, key: str, default: int = 0) -> int:
    if not isinstance(compound, dict):
        return default
    value = compound.get(key, default)
    return value if isinstance(value, int) else default


def dimension_tuple(tag: Any, absolute: bool = True) -> tuple[int, int, int] | None:
    if not isinstance(tag, dict):
        return None
    try:
        values = (int(tag["x"]), int(tag["y"]), int(tag["z"]))
        return tuple(abs(value) for value in values) if absolute else values
    except (KeyError, TypeError, ValueError):
        return None


def decode_palette_counts(long_array: NbtArray, volume: int, bits: int) -> list[int]:
    if long_array.tag_id != 12:
        raise CorpusError("BlockStates is not a TAG_Long_Array")
    if len(long_array.raw) != long_array.length * 8:
        raise CorpusError("BlockStates long-array byte length is inconsistent")
    required_words = (volume * bits + 63) // 64
    if long_array.length < required_words:
        raise CorpusError(
            f"BlockStates too short: have {long_array.length} longs, need at least {required_words}"
        )
    words = [item[0] for item in struct.iter_unpack(">Q", long_array.raw)]
    mask = (1 << bits) - 1
    counts = [0] * (1 << bits)
    for index in range(volume):
        bit_offset = index * bits
        word_index = bit_offset >> 6
        bit_in_word = bit_offset & 63
        value = words[word_index] >> bit_in_word
        if bit_in_word + bits > 64:
            value |= words[word_index + 1] << (64 - bit_in_word)
        palette_id = value & mask
        if palette_id >= len(counts):
            raise CorpusError(f"decoded palette id out of range: {palette_id}")
        counts[palette_id] += 1
    return counts


def analyse_schematic(path: Path, asset: dict[str, Any]) -> dict[str, Any]:
    root = load_gzipped_nbt(path)
    version = integer(root, "Version", -1)
    if version < 1 or version > 7:
        raise CorpusError(f"unsupported or missing Litematica schematic version: {version}")

    metadata = root.get("Metadata")
    regions = root.get("Regions")
    if not isinstance(metadata, dict) or not isinstance(regions, dict) or not regions:
        raise CorpusError("missing Metadata or non-empty Regions compound")

    region_reports: list[dict[str, Any]] = []
    aggregate: dict[str, int] = {}
    total_volume = 0
    waterlogged_blocks = 0
    total_observers = 0
    total_water = 0
    total_water_source = 0
    total_water_flowing = 0
    total_lava = 0
    total_lava_source = 0
    total_lava_flowing = 0
    total_trapdoors = 0
    total_leaves = 0
    total_hoppers = 0
    total_redstone = 0
    total_non_air = 0
    storage_words = 0

    for region_name, region in regions.items():
        if not isinstance(region, dict):
            raise CorpusError(f"region {region_name!r} is not a compound")
        dims = dimension_tuple(region.get("Size"))
        if not dims or any(v <= 0 for v in dims):
            raise CorpusError(f"region {region_name!r} has invalid Size")
        volume = dims[0] * dims[1] * dims[2]
        palette = region.get("BlockStatePalette")
        block_states = region.get("BlockStates")
        if not isinstance(palette, list) or not palette:
            raise CorpusError(f"region {region_name!r} has an empty BlockStatePalette")
        if not isinstance(block_states, NbtArray):
            raise CorpusError(f"region {region_name!r} is missing BlockStates")
        if block_states.tag_id != 12:
            raise CorpusError(f"region {region_name!r} BlockStates is not long array")

        names: list[str] = []
        properties: list[dict[str, Any]] = []
        for index, entry in enumerate(palette):
            if not isinstance(entry, dict) or not isinstance(entry.get("Name"), str):
                raise CorpusError(f"region {region_name!r} palette entry {index} has no Name")
            names.append(entry["Name"])
            props = entry.get("Properties", {})
            properties.append(props if isinstance(props, dict) else {})

        bits = max(2, (len(palette) - 1).bit_length())
        counts = decode_palette_counts(block_states, volume, bits)
        region_block_counts: dict[str, int] = {}
        for palette_id, count in enumerate(counts[:len(names)]):
            name = names[palette_id]
            region_block_counts[name] = region_block_counts.get(name, 0) + count
            aggregate[name] = aggregate.get(name, 0) + count
            if name not in ("minecraft:air", "minecraft:cave_air", "minecraft:void_air"):
                total_non_air += count
            fluid_level_raw = properties[palette_id].get("level", "0")
            try:
                fluid_level = int(fluid_level_raw)
            except (TypeError, ValueError):
                raise CorpusError(
                    f"invalid liquid level for {name}: {fluid_level_raw!r}"
                )
            if name == "minecraft:water":
                total_water += count
                if fluid_level == 0:
                    total_water_source += count
                else:
                    total_water_flowing += count
            elif name == "minecraft:lava":
                total_lava += count
                if fluid_level == 0:
                    total_lava_source += count
                else:
                    total_lava_flowing += count
            if name == "minecraft:observer":
                total_observers += count
            if name.endswith("_trapdoor"):
                total_trapdoors += count
            if name.endswith("_leaves"):
                total_leaves += count
            if name == "minecraft:hopper":
                total_hoppers += count
            if "redstone" in name or name in (
                "minecraft:repeater", "minecraft:comparator", "minecraft:observer",
                "minecraft:piston", "minecraft:sticky_piston", "minecraft:dispenser",
                "minecraft:dropper", "minecraft:lever", "minecraft:tripwire_hook"
            ):
                total_redstone += count
            if str(properties[palette_id].get("waterlogged", "false")).lower() == "true":
                waterlogged_blocks += count

        total_volume += volume
        storage_words += block_states.length
        region_reports.append({
            "name": region_name,
            "position": dimension_tuple(region.get("Position"), absolute=False),
            "size": dims,
            "volume": volume,
            "palette_size": len(palette),
            "bits_per_entry": bits,
            "long_array_words": block_states.length,
            "non_air_blocks": sum(
                count for name, count in region_block_counts.items()
                if name not in ("minecraft:air", "minecraft:cave_air", "minecraft:void_air")
            ),
            "block_counts": dict(sorted(region_block_counts.items())),
        })

    expected_blocks = asset.get("expected_blocks")
    expected_palette = asset.get("expected_palette_types")
    declared_blocks = integer(metadata, "TotalBlocks", -1)
    declared_regions = integer(metadata, "RegionCount", -1)
    expected_dims = asset.get("dimensions")
    enclosing_dims = dimension_tuple(metadata.get("EnclosingSize"))
    mismatches: list[str] = []
    if expected_blocks is not None and declared_blocks >= 0 and declared_blocks != expected_blocks:
        mismatches.append(f"site block count {expected_blocks} != file metadata {declared_blocks}")
    actual_palette_types_all = len(aggregate)
    actual_palette_types_non_air = len([
        name for name in aggregate
        if name not in ("minecraft:air", "minecraft:cave_air", "minecraft:void_air")
    ])
    if expected_palette is not None and actual_palette_types_non_air != expected_palette:
        mismatches.append(
            f"site block-type count {expected_palette} != decoded non-air types {actual_palette_types_non_air}"
        )
    if actual_palette_types_all < 1:
        mismatches.append("no used block-state palette entries")
    if expected_dims and enclosing_dims and list(enclosing_dims) != list(expected_dims):
        mismatches.append(f"site dimensions {expected_dims} != file enclosing size {list(enclosing_dims)}")

    return {
        "id": asset["id"],
        "title": asset["title"],
        "file": path.name,
        "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
        "compressed_bytes": path.stat().st_size,
        "litematica_version": version,
        "minecraft_data_version": integer(root, "MinecraftDataVersion", integer(metadata, "MinecraftDataVersion", -1)),
        "metadata": {
            "name": metadata.get("Name"),
            "author": metadata.get("Author"),
            "total_blocks": declared_blocks,
            "total_volume": integer(metadata, "TotalVolume", -1),
            "region_count": declared_regions,
            "enclosing_size": list(enclosing_dims) if enclosing_dims else None,
        },
        "actual_region_count": len(region_reports),
        "actual_volume": total_volume,
        "actual_non_air_blocks": total_non_air,
        "actual_palette_types": actual_palette_types_non_air,
        "actual_palette_types_including_air": actual_palette_types_all,
        "stored_long_words": storage_words,
        "features": {
            "water_blocks": total_water,
            "water_source": total_water_source,
            "water_flowing": total_water_flowing,
            "lava_blocks": total_lava,
            "lava_source": total_lava_source,
            "lava_flowing": total_lava_flowing,
            "waterlogged_blocks": waterlogged_blocks,
            "observer_blocks": total_observers,
            "trapdoors": total_trapdoors,
            "leaves": total_leaves,
            "hoppers": total_hoppers,
            "redstone_related": total_redstone,
        },
        "top_blocks": [
            {"name": name, "count": count}
            for name, count in sorted(aggregate.items(), key=lambda item: item[1], reverse=True)[:20]
        ],
        "regions": region_reports,
        "metadata_warnings": mismatches,
        "role": asset.get("role"),
        "focus": asset.get("focus", []),
        "source_page": asset.get("source_page"),
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--manifest", type=Path, default=Path("tests/mc263_schematic_corpus.json"))
    parser.add_argument("--output", type=Path, default=Path("versions/26.3/run/schematics/ci-corpus"))
    parser.add_argument("--report", type=Path, default=Path("build/reports/mc263-schematic-corpus.json"))
    args = parser.parse_args()

    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    if manifest.get("game_version") != "26.3":
        raise CorpusError("manifest is not pinned to Minecraft 26.3")
    assets = manifest.get("assets")
    if not isinstance(assets, list) or len(assets) < 12:
        raise CorpusError("corpus manifest must contain at least 12 assets")

    report: dict[str, Any] = {
        "schema_version": 1,
        "game_version": "26.3",
        "manifest_asset_count": len(assets),
        "downloaded": [],
        "failed": [],
    }
    args.output.mkdir(parents=True, exist_ok=True)
    for index, asset in enumerate(assets, start=1):
        asset_id = str(asset.get("id", f"asset-{index}"))
        filename = str(asset.get("file", ""))
        print(f"[corpus] ({index}/{len(assets)}) {asset.get('title', asset_id)}", flush=True)
        try:
            if not filename.endswith(".litematic") or Path(filename).name != filename:
                raise CorpusError(f"unsafe or invalid manifest filename: {filename!r}")
            target = args.output / filename
            sha256, size = download(
                str(asset["url"]), str(asset.get("source_page", "https://mc-schematics.com/")), target
            )
            result = analyse_schematic(target, asset)
            result["download_sha256"] = sha256
            result["compressed_bytes"] = size
            report["downloaded"].append(result)
            features = result["features"]
            print(
                "[corpus] PASS "
                f"id={asset_id} blocks={result['actual_non_air_blocks']} "
                f"regions={result['actual_region_count']} palette={result['actual_palette_types']} "
                f"water_source={features['water_source']} water_flowing={features['water_flowing']} "
                f"waterlogged={features['waterlogged_blocks']} "
                f"lava_source={features['lava_source']} lava_flowing={features['lava_flowing']} "
                f"observers={features['observer_blocks']}",
                flush=True,
            )
        except Exception as exc:
            report["failed"].append({"id": asset_id, "file": filename, "error": str(exc)})
            print(f"[corpus] FAIL id={asset_id}: {exc}", file=sys.stderr, flush=True)
        if index < len(assets):
            time.sleep(1.25)

    report["downloaded_count"] = len(report["downloaded"])
    report["failed_count"] = len(report["failed"])
    report["summary"] = {
        "total_actual_non_air_blocks": sum(x["actual_non_air_blocks"] for x in report["downloaded"]),
        "total_regions": sum(x["actual_region_count"] for x in report["downloaded"]),
        "assets_with_water": sum(x["features"]["water_blocks"] > 0 for x in report["downloaded"]),
        "assets_with_waterlogged": sum(x["features"]["waterlogged_blocks"] > 0 for x in report["downloaded"]),
        "assets_with_observers": sum(x["features"]["observer_blocks"] > 0 for x in report["downloaded"]),
        "assets_with_trapdoors": sum(x["features"]["trapdoors"] > 0 for x in report["downloaded"]),
    }
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(
        f"[corpus] RESULT downloaded={report['downloaded_count']} "
        f"failed={report['failed_count']} report={args.report}",
        flush=True,
    )
    # The binary files stay in the runner workspace. The report contains only
    # metadata and block-state counts suitable for the CI artifact.
    return 0 if report["failed_count"] == 0 else 1


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"[corpus] FATAL: {exc}", file=sys.stderr)
        raise
