#!/usr/bin/env python3
"""Download and verify a small, pinned, permissively licensed schematic corpus.

Only the exact source files listed in schematic_corpus.json are fetched.
No website scraping, crawling, or broad directory enumeration is performed.
"""
from __future__ import annotations

import hashlib
import json
import pathlib
import sys
import urllib.error
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[1]
MANIFEST = ROOT / "tests" / "schematic_corpus.json"
OUTPUT = ROOT / "versions" / "26.3" / "run" / "schematics" / "corpus"
MAX_FILE_BYTES = 2 * 1024 * 1024
ALLOWED_LICENSES = {"Apache-2.0", "CC0-1.0", "MIT"}
USER_AGENT = "litematica-printer-ci-corpus/1.0"


def git_blob_sha1(data: bytes) -> str:
    header = b"blob " + str(len(data)).encode("ascii") + b"\\0"
    return hashlib.sha1(header + data).hexdigest()


def fetch(url: str) -> bytes:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=45) as response:
        if response.status != 200:
            raise RuntimeError(f"HTTP {response.status} downloading {url}")
        data = response.read(MAX_FILE_BYTES + 1)
    if len(data) > MAX_FILE_BYTES:
        raise RuntimeError(f"File exceeds {MAX_FILE_BYTES} byte safety limit: {url}")
    return data


def main() -> int:
    manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
    OUTPUT.mkdir(parents=True, exist_ok=True)
    report = {"manifest_version": manifest["schema_version"], "files": []}
    failures = []

    for asset in manifest["assets"]:
        asset_id = asset["id"]
        try:
            if asset["license"] not in ALLOWED_LICENSES:
                raise ValueError(f"License not on allow-list: {asset['license']}")
            if asset["format"] not in {"litematic", "schem", "schematic", "nbt"}:
                raise ValueError(f"Unsupported file format: {asset['format']}")
            if not (0 < int(asset["size_bytes"]) <= MAX_FILE_BYTES):
                raise ValueError("Manifest file size outside allowed bounds")

            url = (
                "https://raw.githubusercontent.com/"
                f"{asset['source_repo']}/{asset['source_commit']}/"
                f"{asset['source_path']}"
            )
            data = fetch(url)
            actual_blob = git_blob_sha1(data)
            if len(data) != asset["size_bytes"]:
                raise ValueError(
                    f"size mismatch expected={asset['size_bytes']} actual={len(data)}"
                )
            if actual_blob.lower() != asset["git_blob_sha1"].lower():
                raise ValueError(
                    f"Git blob SHA-1 mismatch expected={asset['git_blob_sha1']} actual={actual_blob}"
                )

            suffix = "." + asset["format"]
            out_path = OUTPUT / f"{asset_id}{suffix}"
            out_path.write_bytes(data)
            record = {
                "id": asset_id,
                "title": asset["title"],
                "path": str(out_path.relative_to(ROOT)),
                "bytes": len(data),
                "git_blob_sha1": actual_blob,
                "sha256": hashlib.sha256(data).hexdigest(),
                "license": asset["license"],
                "source_repo": asset["source_repo"],
                "source_commit": asset["source_commit"],
                "source_path": asset["source_path"],
                "attribution": asset["attribution"],
                "status": "downloaded_and_verified",
            }
            report["files"].append(record)
            print(
                f"[CORPUS_DOWNLOAD] PASS id={asset_id} bytes={len(data)} "
                f"license={asset['license']} sha1={actual_blob}"
            )
        except (OSError, ValueError, RuntimeError, urllib.error.URLError) as exc:
            failures.append({"id": asset_id, "error": str(exc)})
            print(f"[CORPUS_DOWNLOAD] FAIL id={asset_id} error={exc}", file=sys.stderr)

    report["failed"] = failures
    report_path = OUTPUT / "download-report.json"
    report_path.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\\n", encoding="utf-8")
    print(
        f"[CORPUS_DOWNLOAD] SUMMARY total={len(manifest['assets'])} "
        f"passed={len(report['files'])} failed={len(failures)}"
    )
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
