#!/usr/bin/env python3
"""Generate the version-49 native-format fixtures and their compatibility manifest.

Stdlib-only. Base database fixtures are byte-identical copies of the databases
recorded in .build-cache/oracle-v0.22.1/oracle-identity.json (produced by the
released Ladybug v0.22.1 CLI oracle). Every other fixture is derived from those
bytes or from the primitive encodings confirmed by the pinned source; the
generator refuses to run against an oracle whose identity or hashes do not
match the recorded release.

Usage:
    python3 tools/generate-format-fixtures.py           # (re)generate fixtures + manifest
    python3 tools/generate-format-fixtures.py --check   # verify oracle identity, hashes
"""

from __future__ import annotations

import argparse
import hashlib
import json
import struct
import subprocess
import sys
from datetime import date
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
ORACLE_DIR = REPO / ".build-cache/oracle-v0.22.1"
IDENTITY = ORACLE_DIR / "oracle-identity.json"
NATIVE_METADATA = REPO / ".build-cache/native/metadata.json"
FIXTURE_ROOT = REPO / "fixtures/native-v49"
LEDGER = FIXTURE_ROOT / "format-ledger.json"
MANIFEST = FIXTURE_ROOT / "manifest.json"

PAGE_SIZE = 4096
MAGIC = b"LBUG"


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def die(message: str) -> None:
    print(f"error: {message}", file=sys.stderr)
    sys.exit(1)


def write_bytes(rel: str, data: bytes) -> dict:
    path = FIXTURE_ROOT / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return {"sha256": hashlib.sha256(data).hexdigest(), "size": len(data)}


def check_oracle() -> dict:
    """Load and verify the recorded oracle identity; never trust an unpinned binary."""
    if not IDENTITY.is_file():
        die(f"missing oracle identity record: {IDENTITY}")
    identity = json.loads(IDENTITY.read_text())
    target = identity["target"]
    if target["tag"] != "v0.22.1" or target["expectedStorageVersion"] != 49:
        die(f"oracle identity names an unexpected target: {target}")
    tarball = ORACLE_DIR / Path(identity["assetUrl"]).name
    if not tarball.is_file():
        die(f"recorded release asset not present: {tarball}")
    actual = sha256(tarball)
    if actual != identity["assetSha256"]:
        die(f"release asset hash mismatch: {tarball} is {actual}, recorded "
            f"{identity['assetSha256']}")
    binary = REPO / identity["binaryPath"]
    if binary.is_file():
        reported = subprocess.run(
            [str(binary), "--version"], capture_output=True, text=True, timeout=60
        )
        reported = (reported.stdout + reported.stderr).strip().splitlines()[0]
        if reported != identity["reportedVersion"]:
            die(f"oracle binary reports {reported!r}, recorded "
                f"{identity['reportedVersion']!r}")
    else:
        print("note: oracle binary not present; identity verified against records only")
    if NATIVE_METADATA.is_file():
        metadata = json.loads(NATIVE_METADATA.read_text())
        if metadata.get("asset-sha256") != identity["assetSha256"]:
            die(".build-cache/native/metadata.json disagrees with the oracle identity")
    else:
        metadata = {}
    for db in identity["databases"].values():
        db_path = REPO / db["path"]
        if not db_path.is_file():
            die(f"recorded oracle database missing: {db_path}")
        recorded = {entry["sha256"] for entry in db["files"]}
        if sha256(db_path) not in recorded:
            die(f"oracle database hash mismatch: {db_path}")
    return {"identity": identity, "metadata": metadata}


def header_of(db_bytes: bytes) -> dict:
    """Decode the confirmed page-zero header fields of an oracle database."""
    if db_bytes[:4] != MAGIC:
        die("oracle database lacks the LBUG magic")
    version = struct.unpack_from("<Q", db_bytes, 4)[0]
    if version != 49:
        die(f"oracle database declares storage version {version}, expected 49")
    return {
        "storageVersion": version,
        "catalogStart": struct.unpack_from("<I", db_bytes, 12)[0],
        "catalogNum": struct.unpack_from("<I", db_bytes, 16)[0],
        "metadataStart": struct.unpack_from("<I", db_bytes, 20)[0],
        "metadataNum": struct.unpack_from("<I", db_bytes, 24)[0],
        "databaseId": db_bytes[28:44].hex(),
        "headerFormatVersion": db_bytes[44],
        "dataFileNumPages": struct.unpack_from("<I", db_bytes, 45)[0],
    }


def cross_check_header(header: dict, db_bytes: bytes, name: str) -> None:
    pages = len(db_bytes) // PAGE_SIZE
    if header["dataFileNumPages"] != pages:
        die(f"{name}: dataFileNumPages {header['dataFileNumPages']} != {pages} file pages")
    if len(db_bytes) % PAGE_SIZE != 0:
        die(f"{name}: file size {len(db_bytes)} is not a multiple of {PAGE_SIZE}")
    for key, start, num in (
        ("catalog", header["catalogStart"], header["catalogNum"]),
        ("metadata", header["metadataStart"], header["metadataNum"]),
    ):
        if start + num > pages:
            die(f"{name}: {key} range [{start}, {start + num}) leaves the file")


def i8(v): return struct.pack("<b", v)
def u16(v): return struct.pack("<H", v)
def i16(v): return struct.pack("<h", v)
def u32(v): return struct.pack("<I", v)
def i32(v): return struct.pack("<i", v)
def i64(v): return struct.pack("<q", v)
def u64(v): return struct.pack("<Q", v)
def f32(v): return struct.pack("<f", v)
def f64(v): return struct.pack("<d", v)


def string(s: str) -> bytes:
    raw = s.encode("utf-8")
    return u64(len(raw)) + raw


def generate(identity: dict, metadata: dict) -> dict:
    """Write every fixture; return the manifest files table."""
    files: dict[str, dict] = {}
    for name, db in identity["databases"].items():
        rel = f"databases/{name}"
        files[rel] = write_bytes(rel, (REPO / db["path"]).read_bytes())

    fixture_db = (FIXTURE_ROOT / "databases/fixture-db").read_bytes()
    page_zero = fixture_db[:PAGE_SIZE]
    header = header_of(fixture_db)
    multi = (FIXTURE_ROOT / "databases/fixture-db-multi").read_bytes()
    cross_check_header(header, fixture_db, "fixture-db")
    cross_check_header(header_of(multi), multi, "fixture-db-multi")

    # --- header fixtures ---------------------------------------------------
    files["header/valid-page-zero.bin"] = write_bytes(
        "header/valid-page-zero.bin", page_zero)
    mutations = {
        "corrupt-magic": (0, b"X"),
        "header-format-version-1": (44, bytes([1])),
    }
    for name, (offset, data) in mutations.items():
        broken = bytearray(page_zero)
        broken[offset:offset + len(data)] = data
        files[f"header/{name}.bin"] = write_bytes(f"header/{name}.bin", bytes(broken))
    # v0.21.1 wrote 47; 48 was never released; 50 is the later external storage format.
    for version in (47, 48, 50):
        other = bytearray(page_zero)
        struct.pack_into("<Q", other, 4, version)
        files[f"header/storage-version-{version}.bin"] = write_bytes(
            f"header/storage-version-{version}.bin", bytes(other))
    catalog_out = bytearray(page_zero)
    struct.pack_into("<I", catalog_out, 12, 19)
    struct.pack_into("<I", catalog_out, 16, 100)
    files["header/catalog-range-beyond-file.bin"] = write_bytes(
        "header/catalog-range-beyond-file.bin", bytes(catalog_out))
    overflow = bytearray(page_zero)
    struct.pack_into("<I", overflow, 20, 0xFFFFFFF0)
    struct.pack_into("<I", overflow, 24, 0x20)
    files["header/metadata-range-overflow.bin"] = write_bytes(
        "header/metadata-range-overflow.bin", bytes(overflow))
    datapages = bytearray(page_zero)
    struct.pack_into("<I", datapages, 45, 100000)
    files["header/datapages-beyond-file.bin"] = write_bytes(
        "header/datapages-beyond-file.bin", bytes(datapages))
    for size in (0, 3, 4, 11, 12, 27, 28, 43, 44, 45, 48):
        files[f"header/truncated-to-{size}.bin"] = write_bytes(
            f"header/truncated-to-{size}.bin", page_zero[:size])

    # --- primitive fixtures ------------------------------------------------
    def case(kind: str, name: str, data: bytes) -> None:
        files[f"primitives/{kind}/{name}.bin"] = write_bytes(
            f"primitives/{kind}/{name}.bin", data)

    for name, value in (("zero", 0x00), ("one", 0x01), ("high7", 0x7F),
                        ("high8", 0x80), ("max", 0xFF)):
        case("u8", name, bytes([value]))
    for name, value in (("min", -128), ("minus1", -1), ("zero", 0),
                        ("one", 1), ("max", 127)):
        case("i8", name, i8(value))
    for name, value in (("zero", 0), ("one", 1), ("max15", 0x7FFF),
                        ("high16", 0x8000), ("max", 0xFFFF)):
        case("u16", name, u16(value))
    for name, value in (("min", -32768), ("minus1", -1), ("zero", 0),
                        ("one", 1), ("max", 32767)):
        case("i16", name, i16(value))
    for name, value in (("zero", 0), ("one", 1), ("max31", 0x7FFFFFFF),
                        ("high32", 0x80000000), ("invalid-page-idx", 0xFFFFFFFF)):
        case("u32", name, u32(value))
    for name, value in (("min", -(2 ** 31)), ("minus1", -1), ("zero", 0),
                        ("one", 1), ("max", 2 ** 31 - 1)):
        case("i32", name, i32(value))
    for name, value in (("zero", 0), ("one", 1), ("max63", 2 ** 63 - 1),
                        ("high64", 2 ** 63), ("invalid-oid", 2 ** 64 - 1)):
        case("u64", name, u64(value))
    for name, value in (("min", -(2 ** 63)), ("minus1", -1), ("zero", 0),
                        ("one", 1), ("max", 2 ** 63 - 1)):
        case("i64", name, i64(value))
    for name, value in (("plus-zero", 0.0), ("minus-zero", -0.0), ("one-and-half", 1.5),
                        ("minus-two-seventyfive", -2.75), ("min-normal", 1.17549435e-38),
                        ("max", 3.4028234663852886e38), ("nan", float("nan")),
                        ("plus-inf", float("inf"))):
        case("f32", name, f32(value))
    for name, value in (("plus-zero", 0.0), ("minus-zero", -0.0), ("one-and-half", 1.5),
                        ("minus-two-seventyfive", -2.75), ("min-normal", 2.2250738585072014e-308),
                        ("max", 1.7976931348623157e308), ("nan", float("nan")),
                        ("plus-inf", float("inf"))):
        case("f64", name, f64(value))
    for name, value in (("false", False), ("true", True)):
        case("bool", name, bytes([1 if value else 0]))

    db_id_low = int.from_bytes(bytes.fromhex(header["databaseId"][:16]), "little")
    db_id_high = int.from_bytes(bytes.fromhex(header["databaseId"][16:]), "little")
    case("int128", "zero", u64(0) + u64(0))
    case("int128", "one", u64(1) + u64(0))
    case("int128", "low-max", u64(2 ** 64 - 1) + u64(0))
    case("int128", "high-minus1", u64(0) + u64(2 ** 64 - 1))
    case("int128", "low-high-bit", u64(2 ** 63) + u64(2 ** 63))
    case("int128", "database-id", u64(db_id_low) + u64(db_id_high))
    case("uuid", "database-id", u64(db_id_low) + u64(db_id_high))
    case("uuid", "zero", u64(0) + u64(0))

    case("string", "empty", string(""))
    case("string", "ascii", string("Ladybug"))
    case("string", "utf8-two-byte", string("h\u00e9llo w\u00f6rld"))
    case("string", "utf8-three-byte", string("\u65e5\u672c\u8a9e"))
    case("string", "utf8-four-byte", string("\U0001f40d db"))
    case("string", "long-ascii", string("abc123" * 50))

    case("vector", "u32-empty", u64(0))
    case("vector", "u32-three", u64(3) + u32(1) + u32(0xFFFFFFFF) + u32(17))
    case("vector", "i64-two", u64(2) + i64(-(2 ** 62)) + i64(2 ** 62))
    case("vector", "string-two", u64(2) + string("alpha") + string(""))

    # serializeOptionalValue writes the native isNull flag: 1 absent, 0 present.
    case("optional", "absent", bytes([1]))
    case("optional", "present-i64", bytes([0]) + i64(-42))
    case("optional", "present-string", bytes([0]) + string("present"))

    # v0.22.1 LogicalTypeID / PhysicalTypeID / TypeCategory are uint8-backed enums.
    case("enum", "logical-typeid-int64", bytes([23]))
    case("enum", "logical-typeid-string", bytes([50]))
    case("enum", "physical-typeid-string", bytes([20]))
    # LogicalType{STRING}: typeID, physicalType, category (extraTypeInfo is null for STRING).
    case("polymorphic-tag", "logical-type-string", bytes([50, 20, 0]))
    case("polymorphic-tag", "logical-type-int64", bytes([23, 2, 0]))

    # --- negative fixtures -------------------------------------------------
    case("negative", "string-length-huge", u64(2 ** 40) + b"truncated")
    case("negative", "string-length-truncated", u64(100) + b"short")
    case("negative", "string-bad-utf8", u64(3) + b"\xff\xfe\xfd")
    case("negative", "bool-invalid", bytes([2]))
    case("negative", "vector-count-huge", u64(2 ** 40) + i64(1))
    case("negative", "vector-count-truncated", u64(5) + i64(1) + i64(2))
    case("negative", "enum-unknown-tag", bytes([0x63]))
    case("negative", "polymorphic-unknown-physical-tag", bytes([50, 99, 0]))
    case("negative", "optional-invalid-flag", bytes([2]))
    return files


def build_manifest(identity: dict, metadata: dict, header: dict) -> dict:
    asset = identity["assetUrl"].rsplit("/", 1)[-1]
    return {
        "schema": "ladybug4j.format-fixture-manifest/1",
        "checker": "python3 tools/generate-format-fixtures.py --check",
        "generator": "python3 tools/generate-format-fixtures.py",
        "generatedAt": date.today().isoformat(),
        "target": {
            "project": "ladybug",
            "tag": "v0.22.1",
            "commit": "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928",
            "storageVersion": 49,
        },
        "oracle": {
            "assetUrl": identity["assetUrl"],
            "asset": asset,
            "assetSha256": identity["assetSha256"],
            "assetSizeBytes": identity["assetSizeBytes"],
            "reportedVersion": identity["reportedVersion"],
            "source": "released binary used as-is; no compilation performed",
            "abi": metadata.get("binary-abi", "ELF64 little-endian x86-64"),
            "compiler": metadata.get("compiler", "unrecorded"),
            "endianness": "little-endian",
            "deserDebug": False,
            "identityRecord": ".build-cache/oracle-v0.22.1/oracle-identity.json",
        },
        "geometry": {
            "pageSize": PAGE_SIZE,
            "pageSizeLog2": 12,
            "vectorCapacity": 2048,
            "vectorCapacityLog2": 11,
            "nodeGroupSize": 131072,
            "nodeGroupSizeLog2": 17,
            "source": "CMakeLists.txt LBUG_PAGE_SIZE_LOG2/LBUG_VECTOR_CAPACITY_LOG2/"
                      "LBUG_NODE_GROUP_SIZE_LOG2 defaults at tag v0.22.1",
        },
        "checksumMode": "none: v0.22.1 database files and their page-zero header carry no "
                        "checksums; WAL checksums are stage-04 scope "
                        "(src/include/storage/wal/checksum_*.h)",
        "fixtureHeader": header,
        "files": {},
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="verify instead of generate")
    args = parser.parse_args()

    checked = check_oracle()
    identity = checked["identity"]

    if args.check:
        if not MANIFEST.is_file():
            die(f"missing manifest: {MANIFEST}")
        manifest = json.loads(MANIFEST.read_text())
        if manifest["oracle"]["assetSha256"] != identity["assetSha256"]:
            die("manifest oracle identity does not match the recorded release")
        if manifest["target"]["tag"] != "v0.22.1" or manifest["target"]["storageVersion"] != 49:
            die("manifest names an unexpected native target")
        if manifest["geometry"]["pageSize"] != PAGE_SIZE:
            die("manifest geometry disagrees with the pinned page size")
        for rel, recorded in sorted(manifest["files"].items()):
            path = FIXTURE_ROOT / rel
            if not path.is_file():
                die(f"manifested fixture missing: {rel}")
            if sha256(path) != recorded["sha256"] or path.stat().st_size != recorded["size"]:
                die(f"fixture hash mismatch: {rel}")
        listed = set(manifest["files"])
        if not FIXTURE_ROOT.is_dir():
            die(f"fixture root missing: {FIXTURE_ROOT}")
        if not LEDGER.is_file():
            die("format ledger must exist beside the manifest")
        # The format set owns databases/, header/, and primitives/; every other directory under
        # the root is a separate fixture set with its own manifest and checker.
        actual = {
            str(p.relative_to(FIXTURE_ROOT))
            for area in ("databases", "header", "primitives")
            for p in (FIXTURE_ROOT / area).rglob("*")
            if p.is_file()
        }
        for missing in sorted(actual - listed):
            die(f"fixture file is not listed in the manifest: {missing}")
        for extra in sorted(listed - actual):
            die(f"manifest lists a missing fixture: {extra}")
        print(f"format fixtures OK: {len(listed)} files match the manifest "
              f"(other directories are separate fixture sets with their own checkers)")
        return 0

    files = generate(identity, checked["metadata"])
    base_db = (FIXTURE_ROOT / "databases/fixture-db").read_bytes()
    manifest = build_manifest(identity, checked["metadata"], header_of(base_db))
    manifest["files"] = dict(sorted(files.items()))
    FIXTURE_ROOT.mkdir(parents=True, exist_ok=True)
    MANIFEST.write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"generated {len(files)} fixtures under {FIXTURE_ROOT.relative_to(REPO)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
