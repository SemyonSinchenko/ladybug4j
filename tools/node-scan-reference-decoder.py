#!/usr/bin/env python3
"""Reference decoder for v0.22.1 column-segment bytes (stage 07).

Decodes the required codec set - uncompressed, constant, integer bit-packing, and boolean
bit-packing - plus null side-chunks and string dictionary sub-chunks, straight from database
pages. FLOAT and DOUBLE segments, ALP included, are decoded by the ALP reference decoder of
`tools/generate-node-scan-fixtures.py` (`decode_floating_segment`), which this script runs over
floats-db. The Java codecs (storage Codecs.java) must agree with these decoders bit for bit, and
both must agree with the native oracle: `tools/generate-node-scan-fixtures.py` cross-checks every
decoded fixture value against captured oracle output.

Usage:
    python3 tools/node-scan-reference-decoder.py            # verify against the fixture corpus
    python3 tools/node-scan-reference-decoder.py --db <path>  # verify one database's tables

Wire facts (verified against `git show v0.22.1:` sources and the fixture corpus; see
fixtures/native-v49/provenance/node-columns-wire-facts.md):
- Integer bit-packing stores 32-value chunks; values are packed LSB-first over little-endian
  32-bit fields (8-bit fields for 1-byte physical types). A chunk's region is
  bitWidth*32/8 bytes, and pages restart the bit stream at a value boundary.
- The frame of reference (offset, bit width, sign handling) derives from the segment statistics
  exactly like native IntegerBitpacking::getPackingInfo, including the (U)(max-min) wrapping.
- Boolean bit-packing stores one bit per value, LSB-first inside little-endian 64-bit words
  (native NullMask order); bit 1 = true for value bodies and bit 1 = null for null side-chunks.
- Constant segments occupy zero data pages (startPageIdx = INVALID_PAGE_IDX) and carry their
  value in the statistics minimum.
- Every segment of a string column chunk carries its own index, dictionary-offset, and
  dictionary-data sub-chunks; a segment's index values resolve only in its own dictionary. For
  databases whose manifest entry records a `valuesChecksum`, the string column is decoded segment
  by segment and must reproduce that checksum.
"""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import struct
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
PAGE = 4096
INVALID_PAGE_IDX = 0xFFFFFFFF


def bit_width(value: int) -> int:
    return 64 - value.bit_length() if value == 0 else value.bit_length()


def bitpack_info(min_value: int, max_value: int) -> tuple[int, bool, int]:
    """Native IntegerBitpacking<T>::getPackingInfo for 64-bit T: (bitWidth, hasNegative, offset)."""
    if min_value > 0 and max_value > 0 and bit_width((max_value - min_value) & 0xFFFFFFFFFFFFFFFF) < bit_width(max_value):
        return bit_width((max_value - min_value) & 0xFFFFFFFFFFFFFFFF), False, min_value
    if min_value < 0 and max_value < 0 and bit_width((min_value - max_value) & 0xFFFFFFFFFFFFFFFF) < bit_width(max_value):
        return bit_width((min_value - max_value) & 0xFFFFFFFFFFFFFFFF) + 1, True, max_value
    if min_value < 0:
        return bit_width(max(abs(min_value), abs(max_value))) + 1, True, 0
    return bit_width(max(abs(min_value), abs(max_value))), False, 0


def unpack_page(page: bytes, offset_in_page: int, count: int, bit_width_: int,
                has_negative: bool, offset: int, field_bits: int = 32) -> list[int]:
    """Decodes `count` values starting at value offset `offset_in_page` of one packed page."""
    bytes_per_chunk = 32 * bit_width_ // 8
    mask = (1 << bit_width_) - 1
    out = []
    for i in range(offset_in_page, offset_in_page + count):
        chunk = i // 32
        pos_in_chunk = i % 32
        chunk_start = chunk * bytes_per_chunk
        bit_position = pos_in_chunk * bit_width_
        field = bit_position // field_bits
        shift = bit_position % field_bits
        base = chunk_start + field * (field_bits // 8)
        word = int.from_bytes(page[base:base + field_bits // 8], "little")
        value = word >> shift
        if shift + bit_width_ > field_bits:
            high = int.from_bytes(
                page[base + field_bits // 8:base + field_bits // 8 + field_bits // 8], "little")
            value |= high << (field_bits - shift)
        value &= mask
        if has_negative and bit_width_ > 0:
            value = (value << (64 - bit_width_)) >> (64 - bit_width_)
            value = -(1 << 64) + value if value >= (1 << 63) else value
        out.append((value + offset) & 0xFFFFFFFFFFFFFFFF)
    signed = []
    for value in out:
        signed.append(value - (1 << 64) if value >= (1 << 63) else value)
    return signed


def decode_segment_pages(db: bytes, start_page: int, num_pages: int, codec: int, num_values: int,
                         min_bytes: bytes, max_bytes: bytes, value_width: int) -> list[int]:
    """Decodes one whole segment's body through the required codec set."""
    if codec == 3:  # CONSTANT
        value = int.from_bytes(min_bytes[:value_width], "little", signed=value_width == 8)
        return [value] * num_values
    if codec == 0:  # UNCOMPRESSED
        raw = db[start_page * PAGE:(start_page + num_pages) * PAGE]
        return [
            int.from_bytes(raw[i * value_width:(i + 1) * value_width], "little", signed=True)
            for i in range(num_values)
        ]
    if codec == 2:  # BOOLEAN_BITPACKING: one bit per value, LSB-first in little-endian words
        raw = db[start_page * PAGE:(start_page + num_pages) * PAGE]
        out = []
        for i in range(num_values):
            out.append((raw[i // 8] >> (i % 8)) & 1)
        return out
    if codec != 1:
        raise AssertionError(f"unsupported codec {codec}")
    # INTEGER_BITPACKING with 64-bit signed statistics.
    min_value, max_value = struct.unpack("<qq", min_bytes), struct.unpack("<qq", max_bytes)
    min_value = min_value[0]
    max_value = max_value[0]
    width, has_negative, offset = bitpack_info(min_value, max_value)
    values_per_page = (PAGE * 8) // width if width else None
    out: list[int] = []
    position = 0
    while position < num_values:
        page_index = position // values_per_page
        in_page = min(values_per_page - position % values_per_page, num_values - position)
        page = db[(start_page + page_index) * PAGE:(start_page + page_index + 1) * PAGE]
        out.extend(unpack_page(page, position % values_per_page, in_page, width, has_negative, offset))
        position += in_page
    return out


def decode_meta(db: bytes, meta: dict, value_width: int) -> list[int]:
    """Decodes one body described by a metadata-walker record through decode_segment_pages."""
    comp = meta["comp"]
    return decode_segment_pages(db, meta["startPageIdx"], meta["numPages"], comp["alg"],
                                meta["numValues"], comp["min"], comp["max"], value_width)


def decode_string_segment(db: bytes, segment: dict) -> list:
    """One string segment's values (bytes, or None for NULL) through its own dictionary."""
    kind, index_chunk, offset_chunk, data_chunk = segment["sub"]
    num_values = segment["meta"]["numValues"]
    if index_chunk["meta"]["numValues"] != num_values:
        raise AssertionError("index sub-chunk value count differs from the segment's")
    indexes = decode_meta(db, index_chunk["meta"], 4)
    offsets = decode_meta(db, offset_chunk["meta"], 8)
    data_meta = data_chunk["meta"]
    if data_meta["comp"]["alg"] == 3 and data_meta["numPages"] == 0:
        # All data bytes equal: native writes CONSTANT without pages (column_chunk_metadata.cpp:61).
        data = bytes(data_meta["comp"]["min"][:1]) * data_meta["numValues"]
    elif data_meta["comp"]["alg"] != 0:
        raise AssertionError("dictionary data must be uncompressed, or CONSTANT without pages")
    else:
        start = data_meta["startPageIdx"] * PAGE
        data = db[start:start + data_meta["numValues"]]
    if segment["nullMeta"] is None:
        nulls = [0] * num_values
    else:
        nulls = decode_meta(db, segment["nullMeta"], 1)
    values = []
    for index, null in zip(indexes, nulls):
        if null:
            values.append(None)
            continue
        if not 0 <= index < len(offsets):
            raise AssertionError(f"index {index} outside the {len(offsets)}-entry offset table")
        begin = offsets[index]
        end = offsets[index + 1] if index + 1 < len(offsets) else len(data)
        if not 0 <= begin <= end <= len(data):
            raise AssertionError(f"string {index} spans [{begin}, {end}) outside the data")
        values.append(bytes(data[begin:end]))
    return values


def string_column_checksum(generator, db: bytes, name: str, entry: dict) -> dict:
    """Decodes the recorded string column segment by segment, segment-local indexes, and hashes
    it with the manifest's values-checksum encoding."""
    table_name, column_name = entry["stringColumn"].split(".")
    decoded = generator.decode_database(db, name)
    table_id = generator.tables_by_name(decoded)[table_name]
    table = entry["tables"][table_name]
    column_id = next(p["columnID"] for p in table["properties"] if p["name"] == column_name)
    digest = hashlib.sha256()
    rows = nulls = non_null_bytes = 0
    for group in decoded["walker"][table_id]["groups"]:
        for segment in group["body"]["chunks"][column_id]["segments"]:
            for value in decode_string_segment(db, segment):
                rows += 1
                if value is None:
                    digest.update(b"\x00")
                    nulls += 1
                else:
                    digest.update(b"\x01" + struct.pack("<I", len(value)) + value)
                    non_null_bytes += len(value)
    return {"sha256": digest.hexdigest(), "rows": rows, "nullCount": nulls,
            "nonNullBytes": non_null_bytes}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", type=Path, help="verify one database instead of the whole corpus")
    args = parser.parse_args()

    spec = importlib.util.spec_from_file_location(
        "generate-node-scan-fixtures", REPO / "tools" / "generate-node-scan-fixtures.py")
    generator = importlib.util.module_from_spec(spec)
    sys.modules["generate-node-scan-fixtures"] = generator
    spec.loader.exec_module(generator)

    manifest = generator.json.loads((REPO / "fixtures/native-v49/node-scan/node-scan-manifest.json").read_text())
    checked = 0
    databases = [args.db.name] if args.db else list(manifest["databases"])
    for name in databases:
        path = args.db if args.db else REPO / "fixtures/native-v49/node-scan" / name / name
        data = path.read_bytes()
        entry = manifest["databases"][name]
        for table_name, table in entry["tables"].items():
            for group in table["nodeGroups"]:
                for column in group["columns"]:
                    if column["physicalType"] in generator.FLOATING_PHYSICAL:
                        continue
                    for segment in column["segments"]:
                        body = decode_segment_pages(
                            data,
                            segment["startPageIdx"],
                            segment["numPages"],
                            segment["codec"],
                            segment["numValues"],
                            bytes.fromhex(segment["minHex"]),
                            bytes.fromhex(segment["maxHex"]),
                            8 if column["physicalType"] in ("INT64", "UINT64") else 4)
                        assert len(body) == segment["numValues"]
                        # Null rows carry arbitrary body bytes, so the recorded bounds hold only
                        # for null-free columns.
                        if "decodedMin" in column and column.get("decodedNullCount", 0) == 0:
                            assert min(body) >= column["decodedMin"], (name, table_name, column["name"])
                            assert max(body) <= column["decodedMax"], (name, table_name, column["name"])
                        if column["name"] == "k" or segment.get("codecName") == "CONSTANT":
                            assert len(set(body)) == 1, "constant segment decoded distinct values"
                        checked += 1
        if name == generator.FLOATS_DB:
            decoded = generator.decode_database(data, name)
            for table, rows, width in (
                    (generator.FLOATS_TABLE, generator.floats_rows(),
                     1 + len(generator.floats_columns())),
                    (generator.FLOATS_SPECIALS_TABLE, generator.floats_specials_rows(), 3)):
                assert generator.floats_decoded_rows(decoded, data, table, width) == rows, table
                checked += sum(len(column["segments"])
                               for group in entry["tables"][table]["nodeGroups"]
                               for column in group["columns"]
                               if column["physicalType"] in generator.FLOATING_PHYSICAL)
            print(f"{name}: FLOAT and DOUBLE segments equal the recipe bit for bit: ok")
        if "valuesChecksum" in entry:
            recorded = entry["valuesChecksum"]
            got = string_column_checksum(generator, data, name, entry)
            want = {k: recorded[k] for k in got}
            assert got == want, (name, got, want)
            print(f"{name}: {entry['stringColumn']} checksum over "
                  f"{len(entry['stringSegments'])} string segments: ok")
        print(f"{name}: segment decodes verified: ok")
    print(f"verified {checked} segments through the reference decoder")
    return 0


if __name__ == "__main__":
    sys.exit(main())
