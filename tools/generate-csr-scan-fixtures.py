#!/usr/bin/env python3
"""Generate the stage-09 CSR relationship fixtures and their compatibility manifest.

Stdlib-only. The databases are created by the released Ladybug v0.22.1 CLI oracle recorded in
.build-cache/oracle-v0.22.1/oracle-identity.json. The generator builds three databases under
fixtures/native-v49/csr-scan/ (csr-scan-db, csr-direction-db, csr-deletes-db), decodes their
catalog/metadata CSR headers and relationship columns with the embedded reference decoder, captures
expected oracle query outputs read-only (CSV output mode), derives deterministic negative fixtures
by mutating recorded byte offsets, and records everything in csr-scan-manifest.json.

On-disk layout facts this generator relies on are recorded in
fixtures/native-v49/provenance/csr-relationships-wire-facts.md and were verified against tag
v0.22.1: a checkpointed CSR relationship direction serializes a `ColumnChunk` offset header, a
`ColumnChunk` length header, then a `ChunkedNodeGroup` body whose column 0 is the neighbor internal
ID, column 1 is the relationship `_ID`, and later columns are catalog relationship properties. Both
ID columns store one eight-byte offset per row; the common table ID is not on disk. Data rows include
dummy gap rows at packed-CSR region ends; lists address only `[start, start + length)`.

All databases are built with `CALL threads=1` so node offsets preserve load order and `id(prop)`
equals the internal offset; that equality is verified against the decoded node column and the oracle.

The change-113 database graph-values-db (node and relationship values) is built separately with
`--database graph-values-db`, which leaves the CSR databases untouched and merges its facts into the
manifest's `graphValues` entry: native `-m csv` captures of node and relationship value queries, the
native refusals for ORDER BY and MIN over values, and the native Arrow schemas of value results read
through the released `liblbug` C API. The change-460 database nested-rel-db (nested relationship
properties) is built the same way with `--database nested-rel-db` into the `nestedRelValues` entry.

Usage:
    python3 tools/generate-csr-scan-fixtures.py            # (re)generate fixtures + manifest
    python3 tools/generate-csr-scan-fixtures.py --check    # verify hashes + expected facts offline
    python3 tools/generate-csr-scan-fixtures.py --database graph-values-db  # change 113 database
    python3 tools/generate-csr-scan-fixtures.py --database nested-rel-db    # change 460 database
"""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import random
import re
import shutil
import struct
import sys
import subprocess
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
ORACLE_DIR = REPO / ".build-cache/oracle-v0.22.1"
IDENTITY = ORACLE_DIR / "oracle-identity.json"
FIXTURE_ROOT = REPO / "fixtures/native-v49/csr-scan"
MANIFEST = FIXTURE_ROOT / "csr-scan-manifest.json"

PAGE_SIZE = 4096
STORAGE_VERSION = 49
TARGET_TAG = "v0.22.1"
TARGET_COMMIT = "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928"
ORACLE_VERSION = "Lbug 0.22.1"
NODE_GROUP_SIZE = 131072
CSR_LEAF_REGION_SIZE = 1024
PACKED_CSR_DENSITY = 0.8
SIZE_BUDGET_BYTES = 48 * 1024 * 1024

SCHEMA_ID = "ladybug4j.csr-scan-fixture-manifest/1"
DB_NAMES = ("csr-scan-db", "csr-direction-db", "csr-deletes-db")


def manifest_notes():
    return [
        "All databases are built with CALL threads=1, so property id equals internal offset",
        "CSR data rows include dummy packed-density gap rows; lists address only "
        "[start, start + length)",
        "Native v0.22.1 checkpoints no groups for a BWD-only table created by COPY+CHECKPOINT; the "
        "fixture proves catalog/metadata direction parsing and the absent-direction refusal, "
        "while BWD-only expansion is covered by the synthetic builder",
    ]

PERSON_ROWS = 3100
PLACE_ROWS = 5
BULK_ROWS = NODE_GROUP_SIZE + 8
DEL_ROWS = 12
DIRECTION_ROWS = 8

INSERTION_STATUS = {0: "NO_INSERTED", 1: "CHECK_VERSION", 2: "ALWAYS_INSERTED"}
DELETION_STATUS = {0: "NO_DELETED", 1: "CHECK_VERSION"}

HIGH_DEGREE = {8: 2047, 10: 2048, 11: 2049}


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def die(message: str) -> None:
    print(f"error: {message}", file=sys.stderr)
    sys.exit(1)


def load_node_scan_module():
    """Import the stage-07 generator for the shared catalog/metadata/codec decoder.

    The stage-07 script is the committed reference for the F0/F1 frames and codec bytes; reusing it
    keeps the two fixture corpora decoding through one implementation. It only runs under `main()`.
    """
    path = REPO / "tools/generate-node-scan-fixtures.py"
    spec = importlib.util.spec_from_file_location("ladybug_node_scan_fixtures", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


ns = load_node_scan_module()


# ---------------------------------------------------------------------------
# Catalog / metadata CSR reader (direction-aware). Stage-06's committed walker assumed every
# inner relationship table serializes FWD then BWD; v0.22.1 serializes only the persisted set.
# ---------------------------------------------------------------------------

def walk_csr_node_group(r):
    idx_offset = r.p
    idx = r.u64()
    compression_offset = r.p
    compression = r.boolean()
    format_offset = r.p
    fmt = r.u8()
    has_offset = r.p
    has = r.boolean()
    group = {
        "idx": idx, "idxOffset": idx_offset,
        "enableCompression": compression, "enableCompressionOffset": compression_offset,
        "format": fmt, "formatOffset": format_offset,
        "hasData": has, "hasDataOffset": has_offset,
    }
    if not has:
        group["body"] = None
        return group
    if fmt == 1:
        group["offsetChunk"] = ns.walk_column_chunk(r)
        group["lengthChunk"] = ns.walk_column_chunk(r)
    elif fmt != 0:
        raise AssertionError(f"unknown node group format {fmt}")
    group["body"] = ns.walk_chunked_body(r)
    return group


def walk_direction(r):
    group_count_offset = r.p
    group_count = r.u64()
    groups = [walk_csr_node_group(r) for _ in range(group_count)]
    return {
        "groupCountOffset": group_count_offset,
        "groups": groups,
        "stats": read_table_stats(r),
    }


def read_table_stats(r):
    """Read one v49 `TableStats`: cardinality, then per column `bool hasHll [u8[64]]` followed by
    `bool hasMinMax [f64 min, f64 max]` (column_stats.h:46-90 at v0.22.1). The min/max block is
    read unconditionally: storage version 49 always carries it."""
    stats_offset = r.p
    cardinality = r.u64()
    column_stats = r.u64()
    hyperloglogs = []
    ranges = []
    for column in range(column_stats):
        hyperloglogs.append(r.raw(64) if r.boolean() else None)
        flag_offset = r.p
        if r.boolean():
            minimum, maximum = struct.unpack_from("<dd", r.b, r.p)
            r.p += 16
            if not minimum <= maximum:
                raise AssertionError(
                    f"column {column} statistics range at {flag_offset} is inverted: "
                    f"min {minimum!r} > max {maximum!r}")
            ranges.append({"flagOffset": flag_offset, "min": minimum, "max": maximum})
        else:
            ranges.append(None)
    return {"cardinalityOffset": stats_offset, "cardinality": cardinality,
            "numColumnStats": column_stats, "hyperloglogs": hyperloglogs,
            "columnRanges": ranges}


def read_csr_metadata(data, start_page, num_pages, catalog):
    r = ns.R(data, start_page * PAGE_SIZE)
    section_end = (start_page + num_pages) * PAGE_SIZE
    node_count = r.u64()
    node_tables = {}
    for _ in range(node_count):
        table_id_offset = r.p
        table_id = r.u64()
        node_tables[table_id] = read_node_table_metadata(r)
        node_tables[table_id]["tableIDOffset"] = table_id_offset
    rel_groups = []
    rel_count = r.u64()
    for _ in range(rel_count):
        group_offset = r.p
        group_id = r.u64()
        inner_count = r.u64()
        catalog_entry = catalog["tablesById"].get(group_id)
        if catalog_entry is None or catalog_entry["tag"] != "REL_GROUP_ENTRY":
            raise AssertionError(f"rel group {group_id} is absent from the catalog")
        storage_direction = catalog_entry["payload"]["rel"][2]
        has_scan_function = catalog_entry["payload"]["rel"][4]
        directions = direction_codes(storage_direction, has_scan_function)
        inners = []
        for _ in range(inner_count):
            inner_offset = r.p
            src = r.u64()
            dst = r.u64()
            oid = r.u64()
            src_multiplicity = r.u8()
            dst_multiplicity = r.u8()
            next_rel_offset = r.u64()
            dir_storages = [walk_direction(r) for _ in directions]
            inners.append({
                "sourceLocation": location(r, inner_offset),
                "srcTableId": src, "dstTableId": dst, "relTableId": oid,
                "srcMultiplicity": src_multiplicity,
                "dstMultiplicity": dst_multiplicity,
                "nextRelOffset": next_rel_offset,
                "directions": directions,
                "directionStorages": dir_storages,
            })
        rel_groups.append({
            "groupId": group_id, "groupOffset": group_offset,
            "name": catalog_entry["name"], "storageDirection": storage_direction,
            "hasScanFunction": has_scan_function,
            "directions": directions, "inners": inners,
        })
    page_manager_offset = r.p
    entry_count = r.u64()
    free_ranges = [(r.u32(), r.u32()) for _ in range(entry_count)]
    consumed = r.p - start_page * PAGE_SIZE
    if r.p > section_end:
        raise AssertionError("metadata reader consumed beyond the metadata section")
    return {
        "nodeTables": node_tables, "relGroups": rel_groups,
        "pageManagerOffset": page_manager_offset, "freeRanges": free_ranges,
        "consumedBytes": consumed,
    }


def read_node_table_metadata(r):
    group_count_offset = r.p
    group_count = r.u64()
    groups = [walk_csr_node_group(r) for _ in range(group_count)]
    stats = read_table_stats(r)
    index_count = r.u64()
    indexes = []
    for _ in range(index_count):
        name = r.s()
        index_type = r.s()
        table_id = r.u64()
        column_ids = [r.u32() for _ in range(r.u64())]
        key_types = [r.u8() for _ in range(r.u64())]
        primary = r.boolean()
        builtin = r.boolean()
        storage_size = r.u64()
        r.raw(storage_size)
        indexes.append({"name": name, "type": index_type, "tableID": table_id,
                        "columnIDs": column_ids, "keyDataTypes": key_types,
                        "isPrimary": primary, "isBuiltin": builtin,
                        "storageInfoSize": storage_size})
    return {
        "groupCountOffset": group_count_offset, "groups": groups,
        "stats": stats,
        "numIndexes": index_count, "indexInfos": indexes,
    }


def direction_codes(storage_direction, has_scan_function):
    if has_scan_function:
        return []
    return {0: [0], 1: [1], 2: [0, 1]}.get(storage_direction, [])


def location(reader, absolute_offset):
    page = absolute_offset // PAGE_SIZE
    offset = absolute_offset % PAGE_SIZE
    return f"page {page} offset {offset}"


def read_catalog_index(data, header):
    start, count = header["catalogStart"], header["catalogNumPages"]
    catalog_raw, consumed, pad = ns.read_catalog(data, start, count)
    entries = []
    for set_name, (next_oid, for_set) in catalog_raw.items():
        for tag, name, oid, has_parent, payload in for_set:
            entries.append({"set": set_name, "tag": tag, "name": name, "oid": oid,
                            "hasParent": has_parent, "payload": payload})
    by_id = {entry["oid"]: entry for entry in entries if entry["set"] == "tables"}
    return {
        "sets": {name: {"nextOid": value[0], "entryCount": len(value[1])}
                 for name, value in catalog_raw.items()},
        "tablesById": by_id,
        "consumedBytes": consumed,
        "paddingIsZero": all(byte == 0 for byte in pad),
    }


# ---------------------------------------------------------------------------
# CSR value decoding: header values, relationship columns, adjacency.
# ---------------------------------------------------------------------------

INTERNAL_ID_PHYSICAL = "INTERNAL_ID"


def chunk_values(data, chunk, physical):
    values = []
    for segment in chunk["segments"]:
        values.extend(ns.decode_segment(segment, data, physical))
    return values


def chunk_rows(chunk):
    return sum(segment["meta"]["numValues"] for segment in chunk["segments"])


def decode_chunk_rows(data, chunk):
    """Decode one CSR body column into (rows, nulls), including gap rows."""
    physical = chunk["segments"][0]["type"][1]
    rows = []
    nulls = []
    if physical == "STRING":
        values, _, _ = decode_string_chunk(data, chunk)
        rows = values
        nulls = decode_nulls(data, chunk)
        return rows, nulls
    decode_physical = "UINT64" if physical == INTERNAL_ID_PHYSICAL else physical
    for segment in chunk["segments"]:
        segment_rows = ns.decode_segment(segment, data, decode_physical)
        segment_nulls = decode_segment_nulls(data, segment)
        if len(segment_nulls) == 1 and segment["meta"]["numValues"] > 1:
            segment_nulls = segment_nulls * segment["meta"]["numValues"]
        if len(segment_nulls) != len(segment_rows):
            raise AssertionError(
                f"null count {len(segment_nulls)} does not match {len(segment_rows)} values")
        rows.extend(segment_rows)
        nulls.extend(segment_nulls)
    return rows, nulls


def decode_segment_nulls(data, segment):
    if segment["nullMeta"] is None:
        return [False] * segment["meta"]["numValues"]
    return ns.decode_null_chunk(segment, data)


def decode_string_chunk(data, chunk):
    if len(chunk["segments"]) != 1:
        raise AssertionError("CSR string column expects exactly one segment")
    return ns.decode_string_dictionary(chunk["segments"][0], data)


def decode_nulls(data, chunk):
    nulls = []
    for segment in chunk["segments"]:
        segment_nulls = decode_segment_nulls(data, segment)
        if len(segment_nulls) == 1 and segment["meta"]["numValues"] > 1:
            segment_nulls = segment_nulls * segment["meta"]["numValues"]
        nulls.extend(segment_nulls)
    return nulls


VECTOR_CAPACITY = 2048


def deleted_rows(body):
    """Row indices a checkpointed chunked body hides from a reader (deleted or not inserted).

    v0.22.1 writes every committed deletion as version 0 (collapseCommittedDelete,
    version_info.cpp:501-546), so any version other than INVALID_TRANSACTION is deleted for a
    reader. Insertion status CHECK_VERSION is never written (it is collapsed to ALWAYS_INSERTED)
    and is rejected here.
    """
    version_info = body.get("versionInfo")
    if version_info is None:
        return set()
    deleted = set()
    for entry in version_info["entries"]:
        if entry.get("present") is False:
            continue
        if entry["insertionStatus"] == 1:
            raise AssertionError(
                f"vector {entry['vectorIdx']} carries insertion status CHECK_VERSION, which "
                f"v0.22.1 never writes")
        if entry["insertionStatus"] not in INSERTION_STATUS:
            raise AssertionError(f"vector {entry['vectorIdx']} has insertion status "
                                 f"{entry['insertionStatus']}")
        base = entry["vectorIdx"] * VECTOR_CAPACITY
        if entry["insertionStatus"] == 0:
            # NO_INSERTED: no row of the vector is visible to a reader.
            deleted.update(range(base, base + VECTOR_CAPACITY))
            continue
        if entry["deletionStatus"] == 0:
            continue
        if entry["deletionStatus"] != 1:
            raise AssertionError(f"vector {entry['vectorIdx']} has deletion status "
                                 f"{entry['deletionStatus']}")
        same = entry["sameDeletionVersion"]
        if same != ns.INVALID_TRANSACTION:
            if same != 0:
                raise AssertionError(
                    f"vector {entry['vectorIdx']} stores deletion version {same}; v0.22.1 "
                    f"writes committed deletions as 0")
            deleted.update(range(base, base + VECTOR_CAPACITY))
            continue
        for slot, version in enumerate(entry["deletedVersions"]):
            if version == ns.INVALID_TRANSACTION:
                continue
            if version != 0:
                raise AssertionError(
                    f"vector {entry['vectorIdx']} slot {slot} stores deletion version "
                    f"{version}; v0.22.1 writes committed deletions as 0")
            deleted.add(base + slot)
    return deleted


def decode_csr_group(data, storage):
    """Validate one checkpointed CSR group and return its decoded lists.

    Returns offsets/lengths (header values), data-row count, per-column values/nulls, and per-node
    adjacency `[(neighborOffset, relOffset)]`. Gap rows are decoded but never addressed.
    """
    if storage["body"] is None:
        return {"empty": True, "offsetCount": 0, "lengthCount": 0, "dataRows": 0,
                "columns": [], "adjacency": {}, "gaps": 0, "headerCodecs": {},
                "deletedRowsInLists": 0, "visibleDegrees": {}}
    offset_chunk = storage["offsetChunk"]
    length_chunk = storage["lengthChunk"]
    file_pages = len(data) // PAGE_SIZE
    for header_chunk in (offset_chunk, length_chunk):
        for segment in header_chunk["segments"]:
            metadata = segment["meta"]
            if metadata["startPageIdx"] != 0xFFFFFFFF and (
                    metadata["startPageIdx"] + metadata["numPages"] > file_pages):
                raise AssertionError("CSR header page range leaves the file")
    offsets = chunk_values(data, offset_chunk, "UINT64")
    lengths = chunk_values(data, length_chunk, "UINT64")
    if len(offsets) != len(lengths):
        raise AssertionError(
            f"CSR header value counts disagree: {len(offsets)} offsets, {len(lengths)} lengths")
    if len(offsets) > NODE_GROUP_SIZE:
        raise AssertionError(f"CSR header holds {len(offsets)} values over {NODE_GROUP_SIZE}")
    body = storage["body"]
    if body["startRowIdx"] != 0:
        raise AssertionError(
            f"CSR chunked body starts at row {body['startRowIdx']} instead of 0")
    if body["numColumns"] < 2:
        raise AssertionError(f"CSR body has {body['numColumns']} columns; expected >= 2")
    file_pages = len(data) // PAGE_SIZE
    for chunk_index, chunk in enumerate(body["chunks"]):
        for segment in chunk["segments"]:
            metadata = segment["meta"]
            if metadata["startPageIdx"] != 0xFFFFFFFF:
                end = metadata["startPageIdx"] + metadata["numPages"]
                if end > file_pages:
                    raise AssertionError(
                        f"CSR column {chunk_index} page range [{metadata['startPageIdx']}, "
                        f"{end}) leaves the {file_pages}-page file")
    columns = []
    for chunk in body["chunks"]:
        rows, nulls = decode_chunk_rows(data, chunk)
        columns.append({
            "type": chunk["segments"][0]["type"],
            "physical": chunk["segments"][0]["type"][1],
            "rows": rows, "nulls": nulls,
        })
    data_rows = len(columns[0]["rows"])
    for column_index, column in enumerate(columns):
        if len(column["rows"]) != data_rows:
            raise AssertionError(
                f"CSR column {column_index} holds {len(column['rows'])} rows, expected {data_rows}")
    if offsets and offsets[-1] != data_rows:
        raise AssertionError(
            f"CSR header terminal offset {offsets[-1]} does not match {data_rows} data rows")
    deleted = deleted_rows(body)
    previous_end = 0
    adjacency = {}
    properties = {}
    visible_degrees = {}
    deleted_in_lists = 0
    gaps = 0
    for node in range(len(offsets)):
        start = 0 if node == 0 else offsets[node - 1]
        end = offsets[node]
        length = lengths[node]
        if end < previous_end:
            raise AssertionError(
                f"CSR offsets are non-monotonic at node {node}: {end} < {previous_end}")
        if start < previous_end:
            raise AssertionError(
                f"CSR list start at node {node} is {start}, behind the previous end {previous_end}")
        if length > end - start:
            raise AssertionError(
                f"CSR list at node {node} overruns its region: start {start} + length {length}"
                f" > end {end}")
        if end > data_rows:
            raise AssertionError(
                f"CSR offset at node {node} is {end}, past the {data_rows} data rows")
        gaps += end - start - length
        previous_end = end
        if length == 0:
            continue
        hidden = sum(1 for position in range(start, start + length) if position in deleted)
        deleted_in_lists += hidden
        if length - hidden > 0:
            visible_degrees[node] = length - hidden
        entries = []
        for position in range(start, start + length):
            neighbor = columns[0]["rows"][position]
            rel_offset = columns[1]["rows"][position]
            if columns[0]["nulls"][position] or columns[1]["nulls"][position]:
                raise AssertionError(
                    f"CSR internal-ID columns are null at data row {position}")
            entries.append((neighbor, rel_offset))
            properties[rel_offset] = [
                (column["rows"][position], column["nulls"][position])
                for column in columns[2:]
            ]
        adjacency[node] = entries
    return {
        "empty": False,
        "offsetCount": len(offsets),
        "lengthCount": len(lengths),
        "offsetCodec": ns.CODEC_NAMES[offset_chunk["segments"][0]["meta"]["comp"]["alg"]],
        "lengthCodec": ns.CODEC_NAMES[length_chunk["segments"][0]["meta"]["comp"]["alg"]],
        "dataRows": data_rows,
        "columns": [{"type": column["type"], "physical": column["physical"]}
                    for column in columns],
        "adjacency": adjacency,
        "properties": properties,
        "propertyPhysical": [column["physical"] for column in columns[2:]],
        "gaps": gaps,
        "maxOffset": offsets[-1] if offsets else 0,
        "deletedRowsInLists": deleted_in_lists,
        "visibleDegrees": visible_degrees,
    }


def decode_database(path):
    data = path.read_bytes()
    sv, (cs, cn), (ms, mn), hfv, npages = ns.read_header(data)
    if sv != STORAGE_VERSION:
        die(f"{path.name}: storage version {sv}, expected {STORAGE_VERSION}")
    if len(data) % PAGE_SIZE:
        die(f"{path.name}: file size is not a page multiple")
    header = {
        "storageVersion": sv, "catalogStart": cs, "catalogNumPages": cn,
        "metadataStart": ms, "metadataNumPages": mn, "headerFormatVersion": hfv,
        "dataFileNumPages": npages, "fileSize": len(data),
        "filePages": len(data) // PAGE_SIZE,
        "databaseId": data[28:44].hex(),
        "sha256": sha256_bytes(data),
    }
    catalog = read_catalog_index(data, header)
    metadata = read_csr_metadata(data, ms, mn, catalog)
    tables = {}
    for table_id, node_table in metadata["nodeTables"].items():
        tables[table_id] = decode_node_table(data, node_table)
    rel_groups = []
    for rel_group in metadata["relGroups"]:
        decoded_group = {
            "groupId": rel_group["groupId"], "name": rel_group["name"],
            "storageDirection": rel_group["storageDirection"],
            "hasScanFunction": rel_group["hasScanFunction"],
            "directions": rel_group["directions"], "inners": [],
        }
        for inner in rel_group["inners"]:
            decoded_inner = {
                "relTableId": inner["relTableId"],
                "srcTableId": inner["srcTableId"], "dstTableId": inner["dstTableId"],
                "nextRelOffset": inner["nextRelOffset"],
                "srcMultiplicity": inner["srcMultiplicity"],
                "dstMultiplicity": inner["dstMultiplicity"],
                "directions": [],
            }
            for direction, storage in zip(inner["directions"],
                                          inner["directionStorages"]):
                group_decodes = []
                for group_storage in storage["groups"]:
                    group_decodes.append(decode_csr_group(data, group_storage))
                merged_properties = {}
                merged_physical = {}
                for group_decode in group_decodes:
                    merged_properties.update(group_decode["properties"])
                    merged_physical.update(
                        {index: physical for index, physical in
                         enumerate(group_decode["propertyPhysical"])})
                decoded_inner["directions"].append({
                    "direction": direction,
                    "statsCardinality": storage["stats"]["cardinality"],
                    "statsColumnRanges": storage["stats"]["columnRanges"],
                    "groups": group_decodes,
                    "properties": merged_properties,
                    "propertyPhysical": [merged_physical[index]
                                         for index in sorted(merged_physical)],
                })
            decoded_group["inners"].append(decoded_inner)
        rel_groups.append(decoded_group)
    return {
        "header": header, "catalog": catalog, "metadata": metadata,
        "nodeTables": tables, "relGroups": rel_groups, "bytes": data,
    }


def decode_node_table(data, node_table):
    groups = []
    for group in node_table["groups"]:
        if group["format"] != 0 or group["body"] is None:
            raise AssertionError("node table group is not a checkpointed regular group")
        rows_per_column = []
        for chunk in group["body"]["chunks"]:
            rows, nulls = decode_chunk_rows(data, chunk)
            rows_per_column.append((rows, nulls))
        if not rows_per_column:
            raise AssertionError("node group carries no columns")
        row_count = len(rows_per_column[0][0])
        groups.append({
            "groupIndex": group["idx"],
            "dataRows": row_count,
            "idColumn": rows_per_column[0][0] if len(rows_per_column[0][0]) else [],
            "columns": rows_per_column,
        })
    return {"groups": groups, "cardinality": node_table["stats"]["cardinality"]}


def validate_offsets_equal_ids(db):
    """Verify the threads=1 invariant used by the fixture CSVs: property id == internal offset."""
    for table_id, table in db["nodeTables"].items():
        expected = 0
        for group in table["groups"]:
            for row_index, value in enumerate(group["idColumn"]):
                if value != expected + row_index:
                    raise AssertionError(
                        f"node table {table_id}: id {value} is not offset {expected + row_index}")
            expected += group["dataRows"]
    return True


# ---------------------------------------------------------------------------
# Fixture data. Everything is loaded with one worker so offsets equal ids.
# ---------------------------------------------------------------------------

def write_csv(path, header, rows):
    with path.open("w") as handle:
        handle.write(",".join(header) + "\n")
        for row in rows:
            handle.write(",".join("" if value is None else str(value) for value in row) + "\n")


def build_knows_edges():
    edges = []

    def add(src, dst, count=1):
        for _ in range(count):
            index = len(edges)
            edges.append((src, dst, 1000 + index, f"note-{index:05d}",
                          f"2020-01-{(index % 28) + 1:02d} 00:00:{index % 60:02d}"))

    add(1, 2)
    add(2, 3)
    add(2, 4)
    add(2, 5)
    add(3, 2)
    add(4, 5, 3)
    add(6, 6)
    add(7, 7, 2)
    add(8, 9, HIGH_DEGREE[8])
    add(10, 9, HIGH_DEGREE[10])
    add(11, 9, HIGH_DEGREE[11])
    add(1023, 12)
    add(2047, 13)
    add(3071, 14)
    add(3099, 0)
    return edges


def build_scan_db(binary, db_path, history_dir, tmp_dir):
    person_csv = tmp_dir / "person.csv"
    place_csv = tmp_dir / "place.csv"
    bulk_csv = tmp_dir / "bulk.csv"
    knows_csv = tmp_dir / "knows.csv"
    visits_csv = tmp_dir / "visits.csv"
    bulkrel_csv = tmp_dir / "bulkrel.csv"
    bulkempty_csv = tmp_dir / "bulkempty.csv"
    write_csv(person_csv, ["id", "name"],
              [(r, f"p{r:05d}") for r in range(PERSON_ROWS)])
    write_csv(place_csv, ["id", "name"],
              [(r, f"city{r}") for r in range(PLACE_ROWS)])
    write_csv(bulk_csv, ["id"], [(r,) for r in range(BULK_ROWS)])
    write_csv(knows_csv, ["from", "to", "w", "note", "ts"], build_knows_edges())
    visits = [(0, 0, 5000), (1, 0, 5001), (1, 1, 5002), (8, 2, 5003),
              (1023, 3, 5004), (3071, 4, 5005)]
    write_csv(visits_csv, ["from", "to", "w"], visits)
    bulkrel = [(0, 1, 7000), (1023, 2, 7001), (131072, 3, 7002),
               (131075, 4, 7003), (131079, 0, 7004)]
    write_csv(bulkrel_csv, ["from", "to", "w"], bulkrel)
    write_csv(bulkempty_csv, ["from", "to", "w"], [(0, 1, 8000)])
    script = "\n".join([
        "CALL threads=1;",
        "CREATE NODE TABLE person(id INT64, name STRING, PRIMARY KEY(id));",
        "CREATE NODE TABLE place(id INT64, name STRING, PRIMARY KEY(id));",
        "CREATE NODE TABLE bulk(id INT64, PRIMARY KEY(id));",
        f"COPY person FROM '{person_csv}';",
        f"COPY place FROM '{place_csv}';",
        f"COPY bulk FROM '{bulk_csv}';",
        "CREATE REL TABLE knows(FROM person TO person, w INT64, note STRING, ts TIMESTAMP, "
        "MANY_MANY);",
        "CREATE REL TABLE visits(FROM person TO place, w INT64, MANY_MANY);",
        "CREATE REL TABLE bulkrel(FROM bulk TO bulk, w INT64, MANY_MANY);",
        "CREATE REL TABLE bulkempty(FROM bulk TO bulk, w INT64, MANY_MANY);",
        f"COPY knows FROM '{knows_csv}';",
        f"COPY visits FROM '{visits_csv}';",
        f"COPY bulkrel FROM '{bulkrel_csv}';",
        f"COPY bulkempty FROM '{bulkempty_csv}';",
        "CHECKPOINT;",
        ":quit",
    ])
    ns.run_lbug_script(binary, db_path, script + "\n", history_dir, tmp_dir, "csr-scan-build")
    ns.assert_clean_close(db_path)
    return {
        "sessions": [{"name": "csr-scan-build", "rollback": False}],
        "tables": {
            "person": {"rows": PERSON_ROWS, "idEqualsOffset": True},
            "place": {"rows": PLACE_ROWS, "idEqualsOffset": True},
            "bulk": {"rows": BULK_ROWS, "idEqualsOffset": True},
            "knows": {"rows": len(build_knows_edges())},
            "visits": {"rows": len(visits)},
            "bulkrel": {"rows": len(bulkrel)},
            "bulkempty": {"rows": 1},
        },
        "expectedEdgeLists": expected_knows_lists(),
    }


def expected_knows_lists():
    lists = {}
    for src, dst, _, _, _ in build_knows_edges():
        if src in HIGH_DEGREE:
            continue
        lists.setdefault(src, []).append(dst)
    return {str(node): children for node, children in sorted(lists.items())}


def build_direction_db(binary, db_path, history_dir, tmp_dir):
    node_csv = tmp_dir / "direction-nodes.csv"
    fwd_csv = tmp_dir / "direction-fwd.csv"
    bwd_csv = tmp_dir / "direction-bwd.csv"
    write_csv(node_csv, ["id"], [(r,) for r in range(DIRECTION_ROWS)])
    fwd_edges = [(0, 1, 100), (1, 2, 101), (1, 3, 102), (2, 4, 103)]
    bwd_edges = [(5, 6, 200), (5, 7, 201), (6, 6, 202)]
    write_csv(fwd_csv, ["from", "to", "w"], fwd_edges)
    write_csv(bwd_csv, ["from", "to", "w"], bwd_edges)
    script = "\n".join([
        "CALL threads=1;",
        "CREATE NODE TABLE d(id INT64, PRIMARY KEY(id));",
        f"COPY d FROM '{node_csv}';",
        "CREATE REL TABLE fwd_only(FROM d TO d, w INT64, MANY_MANY) "
        "WITH (storage_direction = 'fwd');",
        "CREATE REL TABLE bwd_only(FROM d TO d, w INT64, MANY_MANY) "
        "WITH (storage_direction = 'bwd');",
        f"COPY fwd_only FROM '{fwd_csv}';",
        f"COPY bwd_only FROM '{bwd_csv}';",
        "CHECKPOINT;",
        ":quit",
    ])
    ns.run_lbug_script(binary, db_path, script + "\n", history_dir, tmp_dir,
                       "csr-direction-build")
    ns.assert_clean_close(db_path)
    return {
        "sessions": [{"name": "csr-direction-build", "rollback": False}],
        "tables": {
            "d": {"rows": DIRECTION_ROWS, "idEqualsOffset": True},
            "fwd_only": {"rows": len(fwd_edges), "storageDirection": "FWD"},
            "bwd_only": {"rows": len(bwd_edges), "storageDirection": "BWD"},
        },
        "expectedFwdLists": {"0": [1], "1": [2, 3], "2": [4]},
        # Native v0.22.1 checkpoints no groups for a BWD-only table built by COPY+CHECKPOINT.
        # The fixture still proves catalog/metadata direction parsing; synthetic CSR covers reads.
        "bwdOnlyCheckpointed": False,
    }


DELETED_EDGES = [(0, 3), (0, 8), (1, 2), (2, 3)]


def build_deletes_db(binary, db_path, history_dir, tmp_dir):
    node_csv = tmp_dir / "del-nodes.csv"
    rel_csv = tmp_dir / "del-rels.csv"
    write_csv(node_csv, ["id"], [(r,) for r in range(DEL_ROWS)])
    edges = []
    for src, dsts in [(0, [1, 2, 3, 4, 5, 6, 7, 8]), (1, [2, 3, 4]), (2, [3]),
                      (3, [4]), (4, [5]), (6, [7, 8])]:
        for dst in dsts:
            edges.append((src, dst, src * 100 + dst))
    write_csv(rel_csv, ["from", "to", "w"], edges)
    build_script = "\n".join([
        "CALL threads=1;",
        "CREATE NODE TABLE del(id INT64, PRIMARY KEY(id));",
        f"COPY del FROM '{node_csv}';",
        "CREATE REL TABLE dr(FROM del TO del, w INT64, MANY_MANY);",
        f"COPY dr FROM '{rel_csv}';",
        "CHECKPOINT;",
        ":quit",
    ])
    ns.run_lbug_script(binary, db_path, build_script + "\n", history_dir, tmp_dir,
                       "csr-deletes-build")
    deleted_weights = ", ".join(str(src * 100 + dst) for src, dst in DELETED_EDGES)
    delete_script = "\n".join([
        f"MATCH ()-[r:dr]->() WHERE r.w IN [{deleted_weights}] DELETE r;",
        "CHECKPOINT;",
        ":quit",
    ])
    ns.run_lbug_script(binary, db_path, delete_script + "\n", history_dir, tmp_dir,
                       "csr-deletes-apply")
    ns.assert_clean_close(db_path)
    survivors = [(src, dst, src * 100 + dst) for src, dst, _ in edges
                 if (src, dst) not in DELETED_EDGES]
    expected_lists = {}
    for src, dst, _ in survivors:
        expected_lists.setdefault(str(src), []).append(dst)
    return {
        "sessions": [
            {"name": "csr-deletes-build", "rollback": False},
            {"name": "csr-deletes-apply", "rollback": False},
        ],
        "tables": {
            "del": {"rows": DEL_ROWS, "idEqualsOffset": True},
            "dr": {"rows": len(edges), "deleted": len(DELETED_EDGES),
                   "surviving": len(survivors)},
        },
        "deletedEdges": [{"from": src, "to": dst, "w": src * 100 + dst}
                         for src, dst in DELETED_EDGES],
        "expectedLists": expected_lists,
    }


# ---------------------------------------------------------------------------
# Oracle capture.
# ---------------------------------------------------------------------------

def capture(binary, db_path, history_dir, label, statement, timeout=600):
    script = f"CALL threads=1;\n:mode csv\n{statement}\n:quit\n"
    rc, out = ns.run_lbug_stdin(binary, db_path, script, history_dir, timeout=timeout,
                                read_only=True)
    if rc is None:
        die(f"{db_path.name}: capture {label} timed out")
    if rc != 0:
        die(f"{db_path.name}: capture {label} failed rc={rc}: "
            f"{ns.normalize_output(out, db_path)[:400]}")
    relative = f"{db_path.name}/{label}"
    raw_path = FIXTURE_ROOT / f"{relative}.raw.txt"
    normalized_path = FIXTURE_ROOT / f"{relative}.txt"
    expected_path = FIXTURE_ROOT / f"{relative}.expected.json"
    for path in (raw_path, normalized_path, expected_path):
        path.parent.mkdir(parents=True, exist_ok=True)
    raw_path.write_text(out)
    normalized_path.write_text(ns.normalize_output(out, db_path))
    columns, rows = ns.parse_csv_output(out)
    expected_path.write_text(json.dumps({"columns": columns, "rows": rows}, indent=1) + "\n")
    return {
        "label": label, "statement": statement, "columns": columns, "tuples": len(rows),
        "rawFile": str(raw_path.relative_to(FIXTURE_ROOT)),
        "normalizedFile": str(normalized_path.relative_to(FIXTURE_ROOT)),
        "expectedRowsFile": str(expected_path.relative_to(FIXTURE_ROOT)),
    }


def capture_refusal(binary, db_path, history_dir, label, statement):
    script = f"CALL threads=1;\n:mode csv\n{statement}\n:quit\n"
    rc, out = ns.run_lbug_stdin(binary, db_path, script, history_dir, timeout=300,
                                read_only=True)
    observation = ns.oracle_observation(rc, out, db_path)
    if not observation["observation"].startswith(
            ("Error:", "Runtime exception:", "Assertion failed")):
        die(f"{db_path.name}: expected native refusal for {label}, got "
            f"{observation['observation']!r}")
    return {"label": label, "statement": statement, "oracle": observation}


def parse_rel_id(rendered):
    match = re.fullmatch(r"(\d+):(\d+)", rendered.strip())
    if not match:
        raise AssertionError(f"unexpected relationship id rendering {rendered!r}")
    return int(match.group(1)), int(match.group(2))


def capture_scan_db(binary, db_path, history_dir):
    captures = []
    fwd_nodes = [0, 1, 2, 3, 4, 6, 7, 8, 10, 11, 1023, 2047, 3071, 3099]
    for node in fwd_nodes:
        captures.append(capture(
            binary, db_path, history_dir, f"knows-fwd-list-{node}",
            f"MATCH (a:person)-[e:knows]->(b:person) WHERE a.id = {node} "
            f"RETURN a.id, id(e), b.id, e.w, e.note ORDER BY e.w;"))
    captures.append(capture(
        binary, db_path, history_dir, "knows-fwd-degree",
        "MATCH (a:person)-[e:knows]->() RETURN a.id, count(e) ORDER BY a.id;"))
    bwd_nodes = [0, 1, 2, 8, 9, 12, 13, 14, 3099]
    for node in bwd_nodes:
        captures.append(capture(
            binary, db_path, history_dir, f"knows-bwd-list-{node}",
            f"MATCH (a:person)<-[e:knows]-(b:person) WHERE a.id = {node} "
            f"RETURN a.id, id(e), b.id, e.w ORDER BY e.w;"))
    captures.append(capture(
        binary, db_path, history_dir, "knows-bwd-degree",
        "MATCH (a:person)<-[e:knows]-() RETURN a.id, count(e) ORDER BY a.id;"))
    for node in [0, 1, 8, 1023, 3071]:
        captures.append(capture(
            binary, db_path, history_dir, f"visits-fwd-list-{node}",
            f"MATCH (a:person)-[e:visits]->(p:place) WHERE a.id = {node} "
            f"RETURN a.id, id(e), p.id, e.w ORDER BY e.w;"))
    captures.append(capture(
        binary, db_path, history_dir, "visits-bwd-degree",
        "MATCH (p:place)<-[e:visits]-(a:person) RETURN p.id, count(e) ORDER BY p.id;"))
    for node in [0, 1, 2, 3, 4]:
        captures.append(capture(
            binary, db_path, history_dir, f"visits-bwd-list-{node}",
            f"MATCH (p:place)<-[e:visits]-(a:person) WHERE p.id = {node} "
            f"RETURN p.id, id(e), a.id, e.w ORDER BY e.w;"))
    captures.append(capture(
        binary, db_path, history_dir, "bulkrel-fwd",
        "MATCH (a:bulk)-[e:bulkrel]->(b:bulk) RETURN a.id, id(e), b.id, e.w ORDER BY e.w;"))
    captures.append(capture(
        binary, db_path, history_dir, "bulkrel-bwd",
        "MATCH (a:bulk)<-[e:bulkrel]-(b:bulk) RETURN a.id, id(e), b.id, e.w ORDER BY e.w;"))
    captures.append(capture(
        binary, db_path, history_dir, "knows-timestamp-list-1",
        "MATCH (a:person)-[e:knows]->(b:person) WHERE a.id = 1 "
        "RETURN a.id, id(e), e.ts ORDER BY e.ts;"))
    return captures


def capture_direction_db(binary, db_path, history_dir):
    captures = []
    captures.append(capture(
        binary, db_path, history_dir, "fwd-only-lists",
        "MATCH (a:d)-[e:fwd_only]->(b:d) RETURN a.id, id(e), b.id, e.w ORDER BY e.w;"))
    captures.append(capture(
        binary, db_path, history_dir, "fwd-only-degree",
        "MATCH (a:d)-[e:fwd_only]->() RETURN a.id, count(e) ORDER BY a.id;"))
    refusal = capture_refusal(
        binary, db_path, history_dir, "bwd-only-fwd-pattern",
        "MATCH (a:d)-[e:bwd_only]->(b:d) RETURN a.id, id(e), b.id, e.w;")
    return {"captures": captures, "refusals": [refusal]}


def capture_deletes_db(binary, db_path, history_dir):
    captures = []
    for node in range(DEL_ROWS):
        captures.append(capture(
            binary, db_path, history_dir, f"dr-fwd-list-{node}",
            f"MATCH (a:del)-[e:dr]->(b:del) WHERE a.id = {node} "
            f"RETURN a.id, id(e), b.id, e.w ORDER BY e.w;"))
    captures.append(capture(
        binary, db_path, history_dir, "dr-fwd-degree",
        "MATCH (a:del)-[e:dr]->() RETURN a.id, count(e) ORDER BY a.id;"))
    return captures


# ---------------------------------------------------------------------------
# Expected-fact computation and oracle cross-checks.
# ---------------------------------------------------------------------------

def find_rel_group(db, name):
    for group in db["relGroups"]:
        if group["name"] == name:
            return group
    raise AssertionError(f"relationship group {name} not found")


def direction_index(group, code):
    for index, inner in enumerate(group["inners"]):
        for decoded in inner["directions"]:
            if decoded["direction"] == code:
                return index, decoded
    raise AssertionError(f"direction {code} not stored for {group['name']}")


def adjacency_of(db, group, code):
    _, decoded = direction_index(group, code)
    adjacency = {}
    for group_index, group_decode in enumerate(decoded["groups"]):
        for node, entries in group_decode["adjacency"].items():
            adjacency[group_index * NODE_GROUP_SIZE + node] = entries
    return adjacency


def group_facts(db):
    facts = {}
    for group in db["relGroups"]:
        inner = group["inners"][0]
        directions = {}
        for decoded in inner["directions"]:
            directions[str(decoded["direction"])] = {
                "groups": [
                    {
                        "groupIndex": group_index,
                        "offsetCount": group_decode["offsetCount"],
                        "lengthCount": group_decode["lengthCount"],
                        "dataRows": group_decode["dataRows"],
                        "gaps": group_decode["gaps"],
                        "maxOffset": group_decode["maxOffset"],
                        "offsetCodec": group_decode["offsetCodec"],
                        "lengthCodec": group_decode["lengthCodec"],
                        "lists": len(group_decode["adjacency"]),
                        "children": sum(len(v) for v in group_decode["adjacency"].values()),
                        "columns": [
                            {"logical": column["type"][0], "physical": column["type"][1],
                             "rows": group_decode["dataRows"]}
                            for column in group_decode["columns"]
                        ],
                    }
                    for group_index, group_decode in enumerate(decoded["groups"])
                ],
                "statsCardinality": decoded["statsCardinality"],
                "statsColumnRanges": [range_fact(value)
                                      for value in decoded["statsColumnRanges"]],
                "degreeSummary": degree_summary(decoded),
            }
        facts[group["name"]] = {
            "groupId": group["groupId"],
            "storageDirection": group["storageDirection"],
            "srcTableId": inner["srcTableId"],
            "dstTableId": inner["dstTableId"],
            "relTableId": inner["relTableId"],
            "nextRelOffset": inner["nextRelOffset"],
            "directions": directions,
        }
    return facts


def range_fact(value):
    """One column's v49 statistics range, with the IEEE bit patterns for exact comparison."""
    if value is None:
        return None
    return {
        "min": value["min"], "max": value["max"],
        "minBits": struct.pack("<d", value["min"]).hex(),
        "maxBits": struct.pack("<d", value["max"]).hex(),
    }


def degree_summary(decoded):
    """The direction's degree statistics as native v0.22.1 computes them from checkpointed CSR
    groups (rel_table.cpp addPersistentDegrees/getDegreeSummary, planner_stats.cpp:21-33): each
    bound node's list length minus its deleted rows, counting only nodes with a positive
    degree. `rawLengthTotal` is the sum of CSR header lengths before deletions are taken off."""
    degrees = []
    raw_total = 0
    for group_index, group_decode in enumerate(decoded["groups"]):
        raw_total += sum(len(entries) for entries in group_decode["adjacency"].values())
        degrees.extend(group_decode["visibleDegrees"].values())
    active = len(degrees)
    total = sum(degrees)
    return {
        "numActiveBoundNodes": active,
        "totalDegree": total,
        "maxDegree": max(degrees, default=0),
        "avgDegree": 0 if active == 0 else total / active,
        "rawLengthTotal": raw_total,
        "deletedRowsInLists": sum(group_decode["deletedRowsInLists"]
                                  for group_decode in decoded["groups"]),
    }


def native_degree_summary(capture_):
    """Degree statistics recomputed from a native `RETURN a.id, count(e)` capture."""
    rows = json.loads((FIXTURE_ROOT / capture_["expectedRowsFile"]).read_text())["rows"]
    degrees = [int(row[1]) for row in rows if int(row[1]) > 0]
    active = len(degrees)
    total = sum(degrees)
    return {
        "source": capture_["label"],
        "numActiveBoundNodes": active,
        "totalDegree": total,
        "maxDegree": max(degrees, default=0),
        "avgDegree": 0 if active == 0 else total / active,
    }


def render_property(value, is_null, physical):
    if is_null:
        return None
    if physical == "STRING":
        return value.decode("utf-8") if isinstance(value, bytes) else value
    if physical == "BOOL":
        return "True" if value else "False"
    if physical in ("INT64", "INT32", "UINT64", "UINT32", "INTERNAL_ID"):
        return str(value)
    raise AssertionError(f"unhandled property physical type {physical}")


def cross_check_oracle_lists(captures, db, group_name, direction, label_prefix,
                             property_columns):
    """Compare captured lists against the decoded adjacency: exact order, rel ids, properties.

    `property_columns` maps a captured row column index to the CSR body property column index,
    e.g. [(3, 2), (4, 3)] for RETURN a.id, id(e), b.id, e.w, e.note.
    """
    group = find_rel_group(db, group_name)
    decoded = direction_index(group, direction)[1]
    adjacency = adjacency_of(db, group, direction)
    properties = decoded["properties"]
    physical = decoded["propertyPhysical"]
    checked = 0
    for capture_ in captures:
        label = capture_["label"]
        if label != label_prefix:
            continue
        rows = json.loads((FIXTURE_ROOT / capture_["expectedRowsFile"]).read_text())["rows"]
        if not rows:
            parent = int(label_prefix.rsplit("-", 1)[1])
            if adjacency.get(parent):
                raise AssertionError(f"{label}: oracle returned no rows but decode has children")
            continue
        parent = int(rows[0][0])
        if any(int(row[0]) != parent for row in rows):
            raise AssertionError(f"{label}: rows mix parents")
        expected = adjacency.get(parent, [])
        if len(expected) != len(rows):
            raise AssertionError(
                f"{label}: decoded list has {len(expected)} children, oracle {len(rows)}")
        for position, row in enumerate(rows):
            rel_table, rel_offset = parse_rel_id(row[1])
            if rel_table != group["inners"][0]["relTableId"]:
                raise AssertionError(f"{label}: relationship table id {rel_table} differs")
            neighbor = int(row[2])
            if expected[position] != (neighbor, rel_offset):
                raise AssertionError(
                    f"{label}: child {position} is {expected[position]}, oracle "
                    f"{(neighbor, rel_offset)}")
            decoded_properties = properties.get(rel_offset)
            if decoded_properties is None:
                raise AssertionError(f"{label}: rel {rel_offset} has no decoded properties")
            for row_column, body_column in property_columns:
                value, is_null = decoded_properties[body_column - 2]
                rendered = render_property(value, is_null, physical[body_column - 2])
                captured = row[row_column] if row[row_column] != "" else None
                if captured != rendered:
                    raise AssertionError(
                        f"{label}: property column {body_column} is {rendered!r}, oracle "
                        f"{captured!r}")
        checked += 1
    return checked


def captured_parent(label):
    return int(label.rsplit("-", 1)[1])


# ---------------------------------------------------------------------------
# Negative fixtures: deterministic mutations at recorded offsets.
# ---------------------------------------------------------------------------

def packing_info(metadata):
    return ns.packing_info(metadata["comp"], "UINT64")


def header_value_bit_location(metadata, value_index, bit):
    alg = metadata["comp"]["alg"]
    if alg == 0:
        return metadata["startPageIdx"] * PAGE_SIZE + value_index * 8 + bit // 8, \
            1 << (bit % 8)
    if alg != 1:
        raise AssertionError(f"header codec {ns.CODEC_NAMES[alg]} does not support bit mutation")
    info = packing_info(metadata)
    bit_width = info["bitWidth"]
    values_per_page = PAGE_SIZE * 8 // bit_width
    page = value_index // values_per_page
    index_in_page = value_index % values_per_page
    chunk_index = index_in_page // 32
    bit_in_chunk = (index_in_page % 32) * bit_width
    bit_offset = chunk_index * 32 * bit_width + bit_in_chunk + bit
    byte_offset = (metadata["startPageIdx"] + page) * PAGE_SIZE + bit_offset // 8
    return byte_offset, 1 << (bit_offset % 8)


def set_value_bits(data, metadata, value_index, keep_mask):
    """Set one header value's low `bitWidth` bits to `keep_mask`; return changed bytes."""
    info = packing_info(metadata)
    bit_width = info["bitWidth"]
    changed = {}
    for bit in range(bit_width):
        byte_offset, mask = header_value_bit_location(metadata, value_index, bit)
        old = data[byte_offset]
        if keep_mask & (1 << bit):
            data[byte_offset] = old | mask
        else:
            data[byte_offset] = old & (~mask & 0xFF)
        if data[byte_offset] != old:
            changed.setdefault(byte_offset, {"byteOffset": byte_offset, "oldByte": old,
                                             "newByte": data[byte_offset]})
    return list(changed.values())


def header_mutation(name, base_bytes, metadata, value_index, keep_mask, field, violation):
    data = bytearray(base_bytes)
    changed = set_value_bits(data, metadata, value_index, keep_mask)
    path = FIXTURE_ROOT / "negatives" / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return {
        "name": name, "file": f"negatives/{name}", "base": "csr-deletes-db",
        "table": "dr", "direction": "FWD", "group": 0, "field": field,
        "valueIndex": value_index, "mutations": changed,
        "newValue": keep_mask, "expectedViolation": violation,
        "sha256": sha256_bytes(data),
    }


def byte_mutation(name, base_bytes, byte_offset, new_byte, field, violation,
                  extra_fields=None):
    data = bytearray(base_bytes)
    old = data[byte_offset]
    data[byte_offset] = new_byte
    path = FIXTURE_ROOT / "negatives" / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    negative = {
        "name": name, "file": f"negatives/{name}", "base": "csr-deletes-db",
        "table": "dr", "direction": "FWD", "group": 0, "field": field,
        "mutations": [{"field": field, "byteOffset": byte_offset,
                       "oldByte": old, "newByte": new_byte}],
        "expectedViolation": violation, "sha256": sha256_bytes(data),
    }
    if extra_fields:
        negative.update(extra_fields)
    return negative


def derive_negatives(base_path, db):
    base_bytes = base_path.read_bytes()
    metadata_start = db["header"]["metadataStart"] * PAGE_SIZE
    group = find_rel_group(db, "dr")
    inner = group["inners"][0]
    fwd = inner["directions"][0]
    group0 = fwd["groups"][0]
    raw_metadata = read_csr_metadata(db["bytes"], db["header"]["metadataStart"],
                                     db["header"]["metadataNumPages"], db["catalog"])
    raw_group = next(item for item in raw_metadata["relGroups"]
                     if item["name"] == "dr")["inners"][0]["directionStorages"][0]["groups"][0]
    offset_meta = raw_group["offsetChunk"]["segments"][0]["meta"]
    length_meta = raw_group["lengthChunk"]["segments"][0]["meta"]
    body_meta = raw_group["body"]["chunks"][0]["segments"][0]["meta"]
    offset_width = packing_info(offset_meta)["bitWidth"]
    length_width = packing_info(length_meta)["bitWidth"]
    populated = sorted(group0["adjacency"])
    negatives = []

    negatives.append(header_mutation(
        "header-offset-out-of-range", base_bytes, offset_meta, 1,
        (1 << offset_width) - 1, "csr header offset",
        "offset past the data rows or non-monotonic list window"))
    target = populated[-1] + 1 if populated[-1] + 1 < group0["offsetCount"] else populated[0]
    negatives.append(header_mutation(
        "header-offset-nonmonotonic", base_bytes, offset_meta, target, 0,
        "csr header offset", "offsets descend after a populated list"))
    negatives.append(header_mutation(
        "header-length-overrun", base_bytes, length_meta, populated[0],
        (1 << length_width) - 1, "csr header length",
        "list start + length crosses the region end offset"))

    start_row_offset = raw_group["body"]["startRowIdxOffset"]
    negatives.append(byte_mutation(
        "data-row-count-mismatch", base_bytes, start_row_offset, 1,
        "chunked body start row", "chunked group starts at row 1 instead of 0"))
    num_columns_offset = raw_group["body"]["numColumnsOffset"]
    negatives.append(byte_mutation(
        "data-column-count-mismatch", base_bytes, num_columns_offset,
        max(0, raw_group["body"]["numColumns"] - 1), "chunked body column count",
        "body column count differs from the catalog column count"))
    page_offset = body_meta["startPageIdxOffset"]
    outside = db["header"]["dataFileNumPages"] + 64
    data = bytearray(base_bytes)
    data[page_offset:page_offset + 4] = struct.pack("<I", outside)
    path = FIXTURE_ROOT / "negatives/data-page-range-out-of-file"
    path.write_bytes(data)
    negatives.append({
        "name": "data-page-range-out-of-file",
        "file": "negatives/data-page-range-out-of-file", "base": "csr-deletes-db",
        "table": "dr", "direction": "FWD", "group": 0,
        "field": "data segment start page",
        "mutations": [{"field": "startPageIdx", "byteOffset": page_offset,
                       "newValue": outside}],
        "expectedViolation": "page range leaves the data-file page count",
        "sha256": sha256_bytes(data),
    })
    count_offset = raw_group["lengthChunk"]["segments"][0]["meta"]["numValuesOffset"]
    negatives.append(byte_mutation(
        "header-value-count-mismatch", base_bytes, count_offset,
        base_bytes[count_offset] + 1, "csr header length value count",
        "offset and length header value counts disagree"))
    return negatives


def check_negative(name, data):
    """Re-derive the deterministic failure from a negative file without the oracle."""
    try:
        db = decode_database_bytes(name, data)
    except AssertionError as error:
        return f"reference decoder rejected the mutation: {error}"
    raise AssertionError(f"{name}: reference decoder accepted the mutated database")


def decode_database_bytes(name, data):
    path = Path(tempfile.gettempdir()) / f"csr-negative-{name}"
    path.write_bytes(data)
    return decode_database(path)


REQUIRED_CASES = [
    "empty-list", "single-list", "mixed-list", "degree-2047", "degree-2048", "degree-2049",
    "tail-list", "batch-spanning-list", "both-directions", "fwd-only-storage",
    "bwd-only-storage", "self-edge", "checkpointed-delete", "multi-node-group",
    "int64-property", "string-property", "timestamp-property", "packed-csr-gap",
    "short-header", "constant-header", "bitpacked-header", "header-offset-negative",
    "header-length-negative", "data-row-negative", "data-column-negative",
    "page-range-negative", "header-count-negative",
]


def adjacency_entries(manifest_db, relation, direction):
    groups = manifest_db["adjacency"][relation][str(direction)]
    nodes = []
    lengths = []
    entries_by_node = {}
    for group_name, entries in groups.items():
        for node, children in entries:
            nodes.append(node)
            lengths.append(len(children))
            entries_by_node[node] = children
    return nodes, lengths, entries_by_node


def coverage_checks(manifest):
    scan = manifest["databases"]["csr-scan-db"]
    direction = manifest["databases"]["csr-direction-db"]
    deletes = manifest["databases"]["csr-deletes-db"]
    knows = scan["relations"]["knows"]
    fwd_groups = knows["directions"]["0"]["groups"]
    nodes, lengths, entries = adjacency_entries(scan, "knows", 0)
    bulk_nodes, bulk_lengths, _ = adjacency_entries(scan, "bulkrel", 0)
    checks = []

    def add(name, present, evidence):
        checks.append({"case": name, "present": bool(present), "evidence": evidence})

    add("empty-list", 0 not in entries, "person 0 has no relationship in the direction")
    add("single-list", 1 in lengths, "one-child adjacency list")
    add("mixed-list", sum(1 for length in lengths if 1 < length < 2047) >= 3,
        "several short lists")
    add("degree-2047", 2047 in lengths, "exact 2,047-child list")
    add("degree-2048", 2048 in lengths, "exact 2,048-child list")
    add("degree-2049", 2049 in lengths, "exact 2,049-child list")
    add("tail-list", 3099 in entries, "tail node 3,099 has a list")
    add("batch-spanning-list", 2049 in lengths, "2,049 children span two batches")
    add("both-directions",
        len(knows["directions"]) == 2 and len(knows["directions"]["1"]["groups"]) >= 1,
        "knows stores and exposes FWD and BWD")
    add("fwd-only-storage", direction["relations"]["fwd_only"]["storageDirection"] == 0,
        "fwd_only catalog storage direction FWD")
    add("bwd-only-storage",
        direction["relations"]["bwd_only"]["storageDirection"] == 1
        and direction["relations"]["bwd_only"]["directions"]["1"]["groups"] == [],
        "bwd_only catalog storage direction BWD; native v0.22.1 checkpoint carries no groups, "
        "and synthetic CSR covers BWD-only reads")
    add("self-edge", any(child[0] == node for node, children in entries.items()
                         for child in children), "a relationship connects a node to itself")
    add("checkpointed-delete", deletes["tables"]["dr"]["deleted"] > 0,
        "dr relationships were deleted and checkpointed")
    add("multi-node-group",
        len(scan["relations"]["bulkrel"]["directions"]["0"]["groups"]) == 2,
        "bulkrel spans two CSR node groups")
    add("int64-property", any(column["logical"] == "INT64" for column in fwd_groups[0]["columns"]),
        "knows.w is INT64")
    add("string-property",
        any(column["logical"] == "STRING" for column in fwd_groups[0]["columns"]),
        "knows.note is STRING")
    add("timestamp-property",
        any(column["logical"] == "TIMESTAMP" for column in fwd_groups[0]["columns"]),
        "knows.ts is TIMESTAMP and decodes as its stored INT64 microseconds")
    add("packed-csr-gap", any(group["gaps"] > 0 for group in fwd_groups),
        "packed-density gap rows follow region lists")
    add("short-header",
        any(group["offsetCount"] < NODE_GROUP_SIZE
            for group in scan["relations"]["bulkempty"]["directions"]["0"]["groups"]),
        "a CSR header holds fewer than 131,072 values")
    add("constant-header",
        any(group["offsetCodec"] == "CONSTANT"
            for group in scan["relations"]["bulkempty"]["directions"]["0"]["groups"]),
        "a constant header codec is exercised")
    add("bitpacked-header",
        any(group["offsetCodec"] == "INTEGER_BITPACKING"
            for group in scan["relations"]["bulkrel"]["directions"]["0"]["groups"]),
        "an integer-bitpacked header codec is exercised")
    negatives = {negative["name"] for negative in manifest["negatives"]}
    add("header-offset-negative",
        "header-offset-out-of-range" in negatives and "header-offset-nonmonotonic" in negatives,
        "out-of-range and non-monotonic header offset mutations")
    add("header-length-negative", "header-length-overrun" in negatives,
        "length crossing the region end")
    add("data-row-negative", "data-row-count-mismatch" in negatives,
        "chunked body starts at row 1")
    add("data-column-negative", "data-column-count-mismatch" in negatives,
        "body column count mismatch")
    add("page-range-negative", "data-page-range-out-of-file" in negatives,
        "page range outside the file")
    add("header-count-negative", "header-value-count-mismatch" in negatives,
        "offset/length value counts disagree")
    return checks


def missing_cases(checks):
    return [check["case"] for check in checks if not check["present"]]


def record_files(relative_paths):
    files = {}
    for relative in sorted(relative_paths):
        path = FIXTURE_ROOT / relative
        if not path.is_file():
            die(f"missing fixture file {relative}")
        data = path.read_bytes()
        files[relative] = {"sha256": sha256_bytes(data), "size": len(data)}
    return files


def fixture_files():
    return [str(path.relative_to(FIXTURE_ROOT)) for path in FIXTURE_ROOT.rglob("*")
            if path.is_file() and path != MANIFEST and not path.name.endswith(".pyc")
            and "__pycache__" not in str(path)]


# ---------------------------------------------------------------------------
# graph-values-db (change 113).
# ---------------------------------------------------------------------------

GRAPH_DB = "graph-values-db"
GRAPH_P_ROWS = 2500
GRAPH_Q_ROWS = 40


def graph_p_row(i):
    """P row i: deterministic nulls in every property; tags has null elements."""
    name = None if i % 7 == 3 else f"p{i}"
    age = None if i % 5 == 1 else 20 + i % 50
    born = None if i % 9 == 4 else f"2000-{(i % 12) + 1:02d}-{(i % 28) + 1:02d}"
    score = None if i % 11 == 6 else i % 100
    if i % 13 == 8:
        tags = None
    else:
        tags = "[" + ",".join(["t" + str(i % 3), "" if i % 4 == 0 else "u"]) + "]"
    return (i, name, age, born, score, tags)


def graph_q_row(i):
    born = None if i % 6 == 5 else f"1990-01-{(i % 28) + 1:02d}"
    name = None if i % 4 == 3 else f"q{i}"
    flag = None if i % 5 == 2 else ("true" if i % 2 == 0 else "false")
    return (1000 + i, born, name, flag)


def graph_knows():
    edges = []
    for i in range(0, GRAPH_P_ROWS, 7):
        for d in (1, 3):
            j = (i + d) % GRAPH_P_ROWS
            since = None if (i + d) % 10 == 0 else f"2010-02-{(i % 28) + 1:02d}"
            w = None if (i + d) % 8 == 5 else i * 10 + d
            edges.append((i, j, since, w))
    return edges


def graph_likes():
    pq = [(i, 1000 + i % GRAPH_Q_ROWS, None if i % 3 == 0 else i, f"pq{i}") for i in range(0, 200, 5)]
    qp = [(1000 + i, i * 2, i + 7, None if i % 2 else f"qp{i}") for i in range(GRAPH_Q_ROWS)]
    return pq, qp


# S holds the scan-only leaf types inside node values. More than a quarter of each floating-point
# column are ALP exceptions (non-decimal fractions, huge magnitudes, inf and nan), so native stores
# them uncompressed (GetFloatCompressionMetadata, MAX_EXCEPTION_FACTOR = 4); ALP is outside the
# decoded codec set. nan and -nan keep their sign bit, which native's std::to_string prints.
GRAPH_S_ROWS = [
    # (id, d DOUBLE, f FLOAT, u8 UINT8, u16 UINT16, u32 UINT32, u64 UINT64, i8 INT8, i16 INT16)
    (7000, "1.5", "1.5", 0, 0, 0, 0, 0, 0),
    (7001, "-2.25", "-2.25", 255, 65535, 4294967295, 18446744073709551615, -128, -32768),
    (7002, repr(1 / 3), "0.33333334", 1, 2, 3, 9223372036854775808, 127, 32767),
    (7003, "10000000000.0", "10000000000.0", None, None, None, None, None, None),
    (7004, "1e+23", "3.4028235e+38", 128, 32768, 2147483648, 9223372036854775807, -1, -1),
    (7005, "5e-07", "1e-07", 7, 7, 7, 7, 7, 7),
    (7006, "-4e-07", "-0.0", None, 1000, None, 1000000, None, 1000),
    (7007, "inf", "inf", 9, 9, 9, 9, 9, 9),
    (7008, "-inf", "-inf", 10, 10, 10, 10, -10, -10),
    (7009, "nan", "nan", 11, 11, 11, 11, 11, 11),
    (7010, "-nan", "16777217", 12, 12, 12, 12, 12, 12),
    (7011, repr(2 / 3), repr(2 / 3), 13, 13, 13, 13, 13, 13),
    (7012, None, None, 14, 14, 14, 14, 14, 14),
    (7013, "-0.0", "123456.789", 15, 15, 15, 15, 15, 15),
    (7014, "0.0000025", "2.5e-06", 16, 16, 16, 16, 16, 16),
    (7015, "-123456789.123456789", "-98765.4321", 17, 17, 17, 17, 17, 17),
]


def graph_rated():
    """RATED(FROM P TO S, score DOUBLE): unique (P, S) pairs, mostly ALP exceptions, some nulls."""
    scores = [repr(1 / 7), "2.5", None, "-3.75", repr(22 / 7), "1e+300", "nan", repr(-1 / 9),
              "0.1", None, repr(5 ** 0.5), "-inf"]
    return [(i * 3, 7000 + (i * 5) % len(GRAPH_S_ROWS), score) for i, score in enumerate(scores)]


def graph_follows():
    """FOLLOWS(FROM P TO P) over persons 0..35 (change 117): i -> i+1, i -> i+2 unless i % 3 == 0,
    so most two-hop chains close a triangle, and i+1 -> i back when i % 4 == 0. Persons 0..5 carry
    the existing TAGGED edges, so the LSQB q8- and q9-shaped captures have rows."""
    edges = []
    for i in range(35):
        edges.append((i, i + 1))
        if i < 34 and i % 3 != 0:
            edges.append((i, i + 2))
        if i % 4 == 0:
            edges.append((i + 1, i))
    return edges


def write_csv_quoted(path, header, rows):
    """CSV with every non-null value quoted, so lists and dates parse as one field."""
    with path.open("w") as handle:
        handle.write(",".join(header) + "\n")
        for row in rows:
            handle.write(",".join("" if v is None else '"' + str(v) + '"' for v in row) + "\n")


def build_graph_values_db(binary, db_path, history_dir, tmp_dir):
    """Builds the database with one shell session. The manifest records the session's statements
    with each CSV path written as its ``<name.csv>`` placeholder."""
    p_csv, q_csv = tmp_dir / "p.csv", tmp_dir / "q.csv"
    m_csv, t_csv = tmp_dir / "m.csv", tmp_dir / "t.csv"
    knows_csv, pq_csv, qp_csv = tmp_dir / "knows.csv", tmp_dir / "pq.csv", tmp_dir / "qp.csv"
    tagged_csv = tmp_dir / "tagged.csv"
    s_csv, rated_csv = tmp_dir / "s.csv", tmp_dir / "rated.csv"
    follows_csv = tmp_dir / "follows.csv"
    write_csv_quoted(p_csv, ["id", "name", "age", "born", "score", "tags"],
                     [graph_p_row(i) for i in range(GRAPH_P_ROWS)])
    write_csv_quoted(q_csv, ["id", "born", "name", "flag"],
                     [graph_q_row(i) for i in range(GRAPH_Q_ROWS)])
    write_csv_quoted(m_csv, ["id", "name"], [(5000 + i, i * 3) for i in range(4)])
    write_csv_quoted(t_csv, ["id", "ts"],
                     [(6000 + i, f"2020-01-0{i + 1} 00:00:00") for i in range(3)])
    write_csv_quoted(knows_csv, ["from", "to", "since", "w"], graph_knows())
    pq, qp = graph_likes()
    write_csv_quoted(pq_csv, ["from", "to", "w", "note"], pq)
    write_csv_quoted(qp_csv, ["from", "to", "w", "note"], qp)
    write_csv_quoted(tagged_csv, ["from", "to"], [(i, 6000 + i % 3) for i in range(6)])
    write_csv_quoted(s_csv, ["id", "d", "f", "u8", "u16", "u32", "u64", "i8", "i16"],
                     GRAPH_S_ROWS)
    write_csv_quoted(rated_csv, ["from", "to", "score"], graph_rated())
    write_csv_quoted(follows_csv, ["from", "to"], graph_follows())
    # S and RATED (change 114), then FOLLOWS (change 117), come after every other table, so the
    # earlier tables keep their table IDs and every capture over them stays byte-identical.
    statements = [
        "CALL threads=1;",
        "CREATE NODE TABLE P(id INT64, name STRING, age INT64, born DATE, score INT32, "
        "tags STRING[], PRIMARY KEY(id));",
        "CREATE NODE TABLE Q(id INT64, born DATE, name STRING, flag BOOL, PRIMARY KEY(id));",
        "CREATE NODE TABLE M(id INT64, name INT64, PRIMARY KEY(id));",
        "CREATE NODE TABLE T(id INT64, ts TIMESTAMP, PRIMARY KEY(id));",
        "COPY P FROM '<p.csv>' (HEADER=true);",
        "COPY Q FROM '<q.csv>' (HEADER=true);",
        "COPY M FROM '<m.csv>' (HEADER=true);",
        "COPY T FROM '<t.csv>' (HEADER=true);",
        "CREATE REL TABLE KNOWS(FROM P TO P, since DATE, w INT64, MANY_MANY);",
        "CREATE REL TABLE LIKES(FROM P TO Q, FROM Q TO P, w INT64, note STRING, MANY_MANY);",
        "CREATE REL TABLE TAGGED(FROM P TO T, MANY_MANY);",
        "COPY KNOWS FROM '<knows.csv>' (HEADER=true);",
        "COPY LIKES FROM '<pq.csv>' (from='P', to='Q', HEADER=true);",
        "COPY LIKES FROM '<qp.csv>' (from='Q', to='P', HEADER=true);",
        "COPY TAGGED FROM '<tagged.csv>' (HEADER=true);",
        "CREATE NODE TABLE S(id INT64, d DOUBLE, f FLOAT, u8 UINT8, u16 UINT16, u32 UINT32, "
        "u64 UINT64, i8 INT8, i16 INT16, PRIMARY KEY(id));",
        "COPY S FROM '<s.csv>' (HEADER=true);",
        "CREATE REL TABLE RATED(FROM P TO S, score DOUBLE, MANY_MANY);",
        "COPY RATED FROM '<rated.csv>' (HEADER=true);",
        "CREATE REL TABLE FOLLOWS(FROM P TO P, MANY_MANY);",
        "COPY FOLLOWS FROM '<follows.csv>' (HEADER=true);",
        "CHECKPOINT;",
        ":quit",
    ]
    paths = {f"<{path.name}>": str(path) for path in
             (p_csv, q_csv, m_csv, t_csv, knows_csv, pq_csv, qp_csv, tagged_csv, s_csv, rated_csv,
              follows_csv)}
    script = []
    for statement in statements:
        for placeholder, path in paths.items():
            statement = statement.replace(placeholder, path)
        script.append(statement)
    ns.run_lbug_script(binary, db_path, "\n".join(script) + "\n", history_dir, tmp_dir,
                       "graph-values-build")
    ns.assert_clean_close(db_path)
    return {
        "sessions": [{"name": "graph-values-build", "rollback": False,
                      "statements": statements}],
        "tables": {
            "P": {"rows": GRAPH_P_ROWS, "properties": "id INT64, name STRING, age INT64, "
                  "born DATE, score INT32, tags STRING[]"},
            "Q": {"rows": GRAPH_Q_ROWS, "properties": "id INT64, born DATE, name STRING, flag BOOL"},
            "M": {"rows": 4, "properties": "id INT64, name INT64"},
            "T": {"rows": 3, "properties": "id INT64, ts TIMESTAMP"},
            "KNOWS": {"rows": len(graph_knows()), "pairs": ["P->P"],
                      "properties": "since DATE, w INT64"},
            "LIKES": {"rows": len(pq) + len(qp), "pairs": ["P->Q", "Q->P"],
                      "properties": "w INT64, note STRING"},
            "TAGGED": {"rows": 6, "pairs": ["P->T"], "properties": ""},
            "S": {"rows": len(GRAPH_S_ROWS), "properties": "id INT64, d DOUBLE, f FLOAT, "
                  "u8 UINT8, u16 UINT16, u32 UINT32, u64 UINT64, i8 INT8, i16 INT16"},
            "RATED": {"rows": len(graph_rated()), "pairs": ["P->S"], "properties": "score DOUBLE"},
            "FOLLOWS": {"rows": len(graph_follows()), "pairs": ["P->P"], "properties": ""},
        },
    }


# Every value query orders by properties, so its rows compare without sorting.
GRAPH_QUERIES = [
    ("node-p", "MATCH (n:P) RETURN n ORDER BY n.id;"),
    ("node-p-limit", "MATCH (n:P) RETURN n ORDER BY n.id DESC LIMIT 3;"),
    # P and Q ids overlap in 1000..1039, where rows tie on n.id: readers compare it as a multiset.
    ("node-pq", "MATCH (n:P:Q) WHERE n.id >= 980 AND n.id < 1050 RETURN n ORDER BY n.id;"),
    ("node-q", "MATCH (n:Q) RETURN n ORDER BY n.id;"),
    ("node-next-to-property",
     "MATCH (n:P) WHERE n.id < 30 RETURN n.name, n AS m ORDER BY n.id;"),
    ("rel-knows",
     "MATCH (a:P)-[r:KNOWS]->(b:P) RETURN r ORDER BY a.id, b.id;"),
    ("rel-knows-reversed",
     "MATCH (b:P)<-[r:KNOWS]-(a:P) RETURN r ORDER BY a.id, b.id;"),
    ("rel-likes", "MATCH (a)-[r:LIKES]->(b) RETURN r ORDER BY a.id, b.id;"),
    ("rel-likes-knows",
     "MATCH (a:P)-[r:LIKES|KNOWS]->(b) WHERE a.id < 100 RETURN r ORDER BY a.id, b.id;"),
    ("rel-likes-knows-reversed",
     "MATCH (b)<-[r:LIKES|KNOWS]-(a:P) WHERE a.id < 100 RETURN r ORDER BY a.id, b.id;"),
    ("rel-tagged", "MATCH (a:P)-[r:TAGGED]->(t:T) RETURN r ORDER BY a.id;"),
    ("distinct-node",
     "MATCH (a:P)-[:KNOWS]->(b:P) RETURN DISTINCT b, b.id AS k ORDER BY k;"),
    ("grouped-node",
     "MATCH (a:P)-[:KNOWS]->(b:P) WHERE b.id < 400 RETURN b.id AS k, b, count(*) ORDER BY k;"),
    # Scan-only leaves inside values: floating point in std::to_string's %f form, unsigned and
    # narrow integers.
    ("node-s", "MATCH (n:S) RETURN n ORDER BY n.id;"),
    ("rel-rated", "MATCH (a:P)-[r:RATED]->(s:S) RETURN r ORDER BY a.id, s.id;"),
    # Change 114 path values. KNOWS reaches no second hop; LIKES (P->Q and Q->P, one group of two
    # tables) has multi-hop walks with cycles. Rows tie on the ordering columns when several walks
    # share endpoints and length: readers compare those as multisets.
    ("path-knows",
     "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE a.id < 30 RETURN a.id, b.id, p "
     "ORDER BY a.id, b.id;"),
    ("path-knows-zero",
     "MATCH p = (a:P)-[:KNOWS*0..2]->(b:P) WHERE a.id < 10 RETURN a.id, b.id, length(p), p "
     "ORDER BY a.id, b.id, length(p);"),
    ("path-recursive-rel",
     "MATCH (a:P)-[e:KNOWS*1..1]->(b:P) WHERE a.id < 30 RETURN a.id, b.id, e, nodes(e), "
     "size(rels(e)) ORDER BY a.id, b.id;"),
    ("path-likes",
     "MATCH p = (a:P)-[:LIKES*1..3]->(b:P:Q) WHERE a.id < 20 RETURN a.id, b.id, length(p), p "
     "ORDER BY a.id, b.id, length(p);"),
    ("path-likes-trail",
     "MATCH p = (a:P)-[:LIKES* TRAIL 1..4]->(b:P:Q) WHERE a.id < 20 RETURN a.id, b.id, length(p), p, "
     "is_trail(p), is_acyclic(p) ORDER BY a.id, b.id, length(p);"),
    ("path-likes-acyclic",
     "MATCH p = (a:P)-[:LIKES* ACYCLIC 1..4]->(b:P:Q) WHERE a.id < 20 RETURN a.id, b.id, length(p), "
     "p, is_trail(p), is_acyclic(p) ORDER BY a.id, b.id, length(p);"),
    ("path-likes-knows",
     "MATCH (a:P)-[e:LIKES|KNOWS*1..2]->(b:P:Q) WHERE a.id < 15 RETURN a.id, b.id, length(e), "
     "rels(e), size(nodes(e)) ORDER BY a.id, b.id, length(e);"),
    ("path-backward",
     "MATCH (b:P:Q)<-[e:LIKES*2..2]-(a:P) WHERE a.id < 20 RETURN a.id, b.id, rels(e), nodes(e) "
     "ORDER BY a.id, b.id;"),
    ("path-fixed",
     "MATCH p = (a:P)-[r:KNOWS]->(b:P) WHERE a.id < 20 RETURN p ORDER BY a.id, b.id;"),
    ("path-two-segments",
     "MATCH p = (a:P)-[:LIKES]->(b:Q)-[:LIKES*0..1]->(c:P:Q) WHERE a.id < 60 RETURN a.id, b.id, "
     "c.id, size(rels(p)), p ORDER BY a.id, b.id, c.id, size(rels(p));"),
    ("path-functions",
     "MATCH p = (a:P)-[:LIKES*1..3]->(b:P:Q) WHERE a.id < 20 RETURN a.id, b.id, length(p), "
     "nodes(p), rels(p), properties(rels(p), 'w'), properties(nodes(p), 'name'), is_trail(p), "
     "is_acyclic(p) ORDER BY a.id, b.id, length(p);"),
    ("path-projection-lists",
     "MATCH (a:P)-[e:LIKES*1..2 (r, n | WHERE true | {r.w}, {})]->(b:P:Q) WHERE a.id < 20 "
     "RETURN a.id, b.id, length(e), e ORDER BY a.id, b.id, length(e);"),
    ("path-quantifier-filter",
     "MATCH p = (a:P)-[:LIKES*1..3]->(b:P:Q) WHERE a.id < 40 AND all(r IN rels(p) WHERE r.w > 5) "
     "RETURN a.id, b.id, length(p) ORDER BY a.id, b.id, length(p);"),
    ("path-quantifiers",
     "MATCH p = (a:P)-[:LIKES*1..3]->(b:P:Q) WHERE a.id < 20 RETURN a.id, b.id, length(p), "
     "any(r IN rels(p) WHERE r.w > 5), none(r IN rels(p) WHERE r.w > 5), "
     "single(n IN nodes(p) WHERE n.id = a.id) ORDER BY a.id, b.id, length(p);"),
    # Change 115 WITH query parts. Rows that tie on the ordering columns compare as multisets.
    ("with-carried-node-match",
     "MATCH (a:P) WITH a MATCH (a)-[:KNOWS]->(b:P) RETURN a.id, b.id ORDER BY a.id, b.id;"),
    ("with-aggregate-where",
     "MATCH (a:P)-[:LIKES]->(q:Q) WITH q, count(*) AS c WHERE c > 1 RETURN q.id, c ORDER BY q.id;"),
    ("with-group-key-predicate",
     "MATCH (a:P)-[:KNOWS]->(b:P) WITH b.age AS age, count(*) AS c WHERE age > 40 AND c > 0 "
     "RETURN age, c ORDER BY age;"),
    ("with-distinct",
     "MATCH (a:P)-[:LIKES]->(q:Q) WITH DISTINCT q RETURN q.id ORDER BY q.id;"),
    ("with-order-limit-match",
     "MATCH (a:P) WITH a ORDER BY a.id LIMIT 30 MATCH (a)-[:LIKES]->(q:Q) RETURN a.id, q.id "
     "ORDER BY a.id, q.id;"),
    ("with-two-parts",
     "MATCH (a:P) WHERE a.id < 100 WITH a, a.age AS age WHERE age > 30 "
     "WITH a, age ORDER BY a.id LIMIT 10 RETURN a.id, age ORDER BY a.id;"),
    ("with-node-value",
     "MATCH (a:P) WHERE a.id < 30 WITH a RETURN a ORDER BY a.id;"),
    ("with-renamed-node",
     "MATCH (a:P) WITH a AS k MATCH (k)-[:LIKES]->(q:Q) RETURN k.id, q.id ORDER BY k.id, q.id;"),
    ("with-star",
     "MATCH (a:P) WHERE a.id < 30 WITH *, a.name AS name RETURN a.id, name ORDER BY a.id;"),
    ("with-nested-limit",
     "MATCH (a:P) WITH DISTINCT a.age AS age ORDER BY age LIMIT 10 RETURN age ORDER BY age "
     "LIMIT 3;"),
    ("return-star",
     "MATCH (a:P)-[:KNOWS]->(b:P) WHERE a.id < 30 RETURN * ORDER BY a.id, b.id;"),
    # Change 116 OPTIONAL MATCH. KNOWS leaves six of seven persons without an edge and LIKES all
    # but every fifth person below 200, so most rows null-extend. Readers compare these captures as
    # multisets, because null-extended rows tie on their ordering columns.
    ("optional-first-empty",
     "OPTIONAL MATCH (a:P) WHERE a.id < 0 RETURN count(*), count(a.id);"),
    ("optional-first-rows",
     "OPTIONAL MATCH (a:P) WHERE a.id < 5 RETURN a.id ORDER BY a.id;"),
    ("optional-correlated",
     "MATCH (a:P) WHERE a.id < 60 OPTIONAL MATCH (a)-[:KNOWS]->(b:P) RETURN a.id, b.id "
     "ORDER BY a.id, b.id;"),
    ("optional-where",
     "MATCH (a:P) WHERE a.id < 60 OPTIONAL MATCH (a)-[:KNOWS]->(b:P) WHERE b.age > 30 "
     "RETURN a.id, b.id ORDER BY a.id, b.id;"),
    ("optional-unnested",
     "MATCH (a:P) WHERE a.id < 30 OPTIONAL MATCH (a)-[:KNOWS]->(b:P) WHERE a.id = 7 "
     "RETURN a.id, b.id ORDER BY a.id, b.id;"),
    ("optional-chained",
     "MATCH (a:P) WHERE a.id < 60 OPTIONAL MATCH (a)<-[:KNOWS]-(b:P) OPTIONAL MATCH "
     "(b)-[:LIKES]->(q:Q) RETURN a.id, b.id, q.id ORDER BY a.id, b.id, q.id;"),
    ("optional-with-between",
     "MATCH (a:P) WHERE a.id < 60 OPTIONAL MATCH (a)-[:KNOWS]->(b:P) WITH a, b OPTIONAL MATCH "
     "(a)-[:LIKES]->(q:Q) RETURN a.id, b.id, q.id ORDER BY a.id, b.id, q.id;"),
    ("optional-later-match",
     "MATCH (a:P) WHERE a.id < 200 OPTIONAL MATCH (a)<-[:KNOWS]-(b:P) MATCH (b)-[:LIKES]->(q:Q) "
     "RETURN a.id, b.id, q.id ORDER BY a.id, b.id, q.id;"),
    ("optional-count",
     "MATCH (a:P) OPTIONAL MATCH (a)-[:KNOWS]->(b:P) RETURN count(*), count(b.id);"),
    ("optional-node-values",
     "MATCH (a:P) WHERE a.id < 20 OPTIONAL MATCH (a)-[:LIKES]->(q:Q) RETURN a.id, q "
     "ORDER BY a.id;"),
    # The shape of LSQB q7: two optional legs around one node, counted.
    ("optional-lsqb-q7-shape",
     "MATCH (a:P) OPTIONAL MATCH (a)<-[:KNOWS]-(k:P) OPTIONAL MATCH (a)-[:LIKES]->(q:Q) "
     "RETURN count(*);"),
    # EXISTS and COUNT subqueries and pattern expressions (change 117) over FOLLOWS.
    ("subquery-exists-where",
     "MATCH (a:P) WHERE a.id < 40 AND EXISTS { MATCH (a)-[:FOLLOWS]->(b:P) WHERE b.age > 40 } "
     "RETURN a.id ORDER BY a.id;"),
    ("subquery-exists-projection",
     "MATCH (a:P) WHERE a.id < 40 RETURN a.id, EXISTS { MATCH (a)-[:FOLLOWS]->(:P)-[:FOLLOWS]->(a) "
     "} AS back ORDER BY a.id;"),
    ("subquery-count-projection",
     "MATCH (a:P) WHERE a.id < 40 RETURN a.id, COUNT { MATCH (a)-[:FOLLOWS]->(b:P) } AS n "
     "ORDER BY a.id;"),
    ("subquery-count-with-where",
     "MATCH (a:P) WITH a, COUNT { MATCH (a)-[:FOLLOWS]->(b:P) } AS n WHERE n > 1 "
     "RETURN a.id, n ORDER BY a.id;"),
    ("subquery-correlated",
     "MATCH (a:P) WHERE a.id < 40 RETURN a.id, COUNT { MATCH (a)-[:FOLLOWS]->(b:P)-[:FOLLOWS]->(c:P) "
     "WHERE id(c) <> id(a) } AS n ORDER BY a.id;"),
    ("subquery-property-correlated",
     "MATCH (a:P) WHERE a.id < 40 AND EXISTS { MATCH (a)-[:FOLLOWS]->(b:P) WHERE b.age > a.age } "
     "RETURN a.id ORDER BY a.id;"),
    ("subquery-nested",
     "MATCH (a:P) WHERE a.id < 40 AND EXISTS { MATCH (a)-[:FOLLOWS]->(b:P) WHERE EXISTS { "
     "MATCH (b)-[:KNOWS]->(c:P) } } RETURN a.id ORDER BY a.id;"),
    ("subquery-empty",
     "MATCH (a:P) WHERE a.id < 10 RETURN a.id, EXISTS { MATCH (a)-[:FOLLOWS]->(b:P) WHERE "
     "b.id < 0 } AS e, COUNT { MATCH (a)-[:FOLLOWS]->(b:P) WHERE b.id < 0 } AS n ORDER BY a.id;"),
    ("subquery-negated-pattern",
     "MATCH (a:P)-[:FOLLOWS]->(b:P) WHERE NOT (b)-[:FOLLOWS]->(a) RETURN count(*);"),
    ("subquery-plain-pattern",
     "MATCH (a:P) WHERE (a)<-[:FOLLOWS]-() RETURN a.id ORDER BY a.id;"),
    ("subquery-null-correlated-node",
     "MATCH (a:P) WHERE a.id < 12 OPTIONAL MATCH (a)-[:FOLLOWS]->(b:P) WHERE b.id > 3 "
     "RETURN a.id, b.id, EXISTS { MATCH (b)-[:TAGGED]->(t:T) } AS e, "
     "COUNT { MATCH (b)-[:FOLLOWS]->(c:P) } AS n ORDER BY a.id, b.id;"),
    ("subquery-lsqb-q8-shape",
     "MATCH (t1:T)<-[:TAGGED]-(p1:P)-[:FOLLOWS]->(p2:P)-[:TAGGED]->(t2:T) "
     "WHERE NOT (p2)-[:TAGGED]->(t1) AND t1.id <> t2.id RETURN count(*);"),
    ("subquery-lsqb-q9-shape",
     "MATCH (p1:P)-[:FOLLOWS]->(p2:P)-[:FOLLOWS]->(p3:P)-[:TAGGED]->(t:T) "
     "WHERE NOT (p1)-[:FOLLOWS]->(p3) AND id(p1) <> id(p3) RETURN count(*);"),
]

GRAPH_REFUSALS = [
    ("order-by-node", "MATCH (n:P) RETURN n ORDER BY n;"),
    ("order-by-rel", "MATCH ()-[r:KNOWS]->() RETURN r ORDER BY r;"),
    ("min-node", "MATCH (n:P) RETURN min(n);"),
    ("order-by-path", "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN p ORDER BY p;"),
    ("properties-unknown",
     "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN properties(nodes(p), 'nope');"),
]

GRAPH_SCHEMAS = [
    ("schema-node-rel", "MATCH (a:P)-[r:KNOWS]->(b:P) RETURN a, r LIMIT 1;"),
    ("schema-node-pq", "MATCH (n:P:Q) RETURN n LIMIT 1;"),
    ("schema-node-s-rated", "MATCH (a:P)-[r:RATED]->(s:S) RETURN s, r LIMIT 1;"),
    ("schema-path", "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN p, nodes(p) AS ns LIMIT 1;"),
]


def graph_schema_worker(library_path: str, db_path: str) -> None:
    """Print each requested query's native Arrow schema tree as JSON (oracle worker only)."""
    import ctypes

    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from lbug_capi import Handle, QueryResult, arrow_schema_tree, load, string_result, version

    queries = json.loads(sys.stdin.read())
    lib = load(library_path)
    config = lib.lbug_default_system_config()
    config.buffer_pool_size = 256 << 20
    config.max_num_threads = 1
    config.max_db_size = 1 << 30
    config.read_only = True
    database = Handle()
    connection = Handle()
    if lib.lbug_database_init(db_path.encode(), config, ctypes.byref(database)) != 0:
        raise SystemExit("lbug_database_init failed")
    if lib.lbug_connection_init(ctypes.byref(database), ctypes.byref(connection)) != 0:
        raise SystemExit("lbug_connection_init failed")
    answers = []
    for query in queries:
        result = QueryResult()
        lib.lbug_connection_query(ctypes.byref(connection), query.encode(), ctypes.byref(result))
        if not lib.lbug_query_result_is_success(ctypes.byref(result)):
            message = string_result(lib, lib.lbug_query_result_get_error_message(ctypes.byref(result)))
            raise SystemExit(f"oracle query failed: {query}: {message}")
        answers.append(arrow_schema_tree(lib, result))
        lib.lbug_query_result_destroy(ctypes.byref(result))
    lib.lbug_connection_destroy(ctypes.byref(connection))
    lib.lbug_database_destroy(ctypes.byref(database))
    print(json.dumps({"version": version(lib), "answers": answers}))


def capture_graph_schemas(db_path):
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from lbug_oracle import ORACLE_ASSET, oracle_library

    library = oracle_library()
    with tempfile.TemporaryDirectory(prefix="graph-schemas-") as scratch:
        copy = Path(scratch) / db_path.name
        shutil.copyfile(db_path, copy)
        result = subprocess.run(
            [sys.executable, "-I", str(Path(__file__).resolve()), "--graph-schema-worker",
             str(library), str(copy)],
            input=json.dumps([query for _, query in GRAPH_SCHEMAS]), text=True,
            capture_output=True, cwd=scratch, timeout=300)
    if result.returncode:
        die(f"graph schema worker failed ({result.returncode}): {result.stderr[-800:]}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE_ASSET["reportedVersion"]:
        die(f"wrong oracle library version {answer['version']!r}")
    schemas = []
    for (label, query), fields in zip(GRAPH_SCHEMAS, answer["answers"]):
        relative = f"{GRAPH_DB}/{label}.arrow-schema.json"
        path = FIXTURE_ROOT / relative
        path.write_text(json.dumps({"query": query, "fields": fields}, indent=1) + "\n")
        schemas.append({"label": label, "statement": query, "file": relative})
    return {"library": {key: ORACLE_ASSET[key] for key in
                        ("asset", "assetUrl", "assetSha256", "library", "reportedVersion")},
            "schemas": schemas}


def generate_graph_values() -> int:
    if not MANIFEST.is_file():
        die(f"missing manifest {MANIFEST}; generate the CSR databases first")
    binary = ns.oracle_binary()
    identity = ns.verify_oracle(binary)
    root = FIXTURE_ROOT / GRAPH_DB
    if root.is_dir():
        shutil.rmtree(root)
    root.mkdir(parents=True)
    db_path = root / GRAPH_DB
    with tempfile.TemporaryDirectory(prefix="graph-values-fixtures-") as temp:
        tmp_dir = Path(temp)
        history_dir = tmp_dir / "history"
        history_dir.mkdir()
        (history_dir / "history.txt").touch()
        description = build_graph_values_db(binary, db_path, history_dir, tmp_dir)
        # One statement per process: a crash in one capture cannot hide another's output.
        captures = [capture(binary, db_path, history_dir, label, statement)
                    for label, statement in GRAPH_QUERIES]
        refusals = [capture_refusal(binary, db_path, history_dir, label, statement)
                    for label, statement in GRAPH_REFUSALS]
    schemas = capture_graph_schemas(db_path)
    # A small index of the queries next to their captures, for readers of this database alone.
    (root / "queries.json").write_text(json.dumps(
        {"captures": [{key: item[key] for key in ("label", "statement", "expectedRowsFile")}
                      for item in captures],
         "refusals": refusals,
         "arrowSchemas": schemas["schemas"]}, indent=1) + "\n")
    manifest = json.loads(MANIFEST.read_text())
    manifest["graphValues"] = {
        "database": f"{GRAPH_DB}/{GRAPH_DB}",
        "databaseSha256": sha256_bytes(db_path.read_bytes()),
        "generator": "python3 tools/generate-csr-scan-fixtures.py --database graph-values-db",
        "generatedAt": "2026-11-09",
        "change": "113-add-node-and-rel-values; path captures 114-add-path-values; "
        "WITH captures 115-add-with-clause; FOLLOWS and subquery captures "
        "117-add-exists-and-count-subqueries",
        "oracle": {
            "assetUrl": identity["assetUrl"],
            "assetSha256": identity["assetSha256"],
            "reportedVersion": ORACLE_VERSION,
            "platform": "linux-x86_64",
            "source": "released binary used as-is; no compilation performed",
            "invocation": "CALL threads=1; :mode csv; one statement per process, read-only",
        },
        "arrowOracle": schemas["library"],
        "tables": description["tables"],
        "sessions": description["sessions"],
        "captures": captures,
        "refusals": refusals,
        "arrowSchemas": schemas["schemas"],
        "provenance": [
            "fixtures/native-v49/provenance/graph-values-native-facts.md",
            "fixtures/native-v49/provenance/path-values-native-facts.md",
            "fixtures/native-v49/provenance/with-clause-native-facts.md",
            "fixtures/native-v49/provenance/optional-match-native-facts.md",
            "fixtures/native-v49/provenance/subquery-native-facts.md",
        ],
    }
    files = record_files(fixture_files())
    manifest["files"] = files
    manifest["sizeBytes"] = sum(entry["size"] for relative, entry in files.items()
                                if relative.startswith("csr-"))
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    total = sum(entry["size"] for relative, entry in files.items()
                if relative.startswith(GRAPH_DB + "/"))
    print(f"wrote {GRAPH_DB} ({total} bytes) into {MANIFEST.relative_to(REPO)}")
    return 0


# ---------------------------------------------------------------------------
# nested-rel-db (change 460): nested relationship property columns.
# ---------------------------------------------------------------------------
# At v0.22.1 RelTableData::initPropertyColumns builds every relationship property column with
# ColumnFactory::createColumn, as NodeTable does, so a nested relationship property is a ListColumn
# or StructColumn chunk of the same layout as a node column, addressed by CSR data rows.

NESTED_DB = "nested-rel-db"
NESTED_NODES = 2500
NESTED_SEED = 46001
NESTED_VALUES_FILE = f"{NESTED_DB}/expected-values.json"
NESTED_VALUES_SCHEMA = "ladybug4j.nested-rel-expected-values/1"
NESTED_HUB_DEGREE = 2100
NESTED_BIG_ROWS = 12
NESTED_BIG_SIZE = 300

NESTED_COLUMNS = [
    ("s", ("STRUCT", [("a", "INT64"), ("b", "STRING")])),
    ("arr", ("ARRAY", "DOUBLE", 3)),
    ("l", ("LIST", "INT64")),
    ("ls", ("LIST", "STRING")),
    ("m", ("MAP", "STRING", "INT64")),
    ("u", ("UNION", [("x", "INT64"), ("y", "STRING")])),
    ("nst", ("STRUCT", [
        ("x", ("STRUCT", [("y", "INT64"), ("z", "STRING")])),
        ("arr", ("ARRAY", "INT64", 2)),
        ("l", ("LIST", "STRING"))])),
]


def nested_edges():
    """(src, dst) pairs in creation order: a 2,100-edge hub list that spans two batches, one edge
    from every odd node, and a self edge on every fifth node from 2."""
    edges = [(0, (j * 3 + 1) % NESTED_NODES) for j in range(NESTED_HUB_DEGREE)]
    edges += [(i, (i * 7 + 3) % NESTED_NODES) for i in range(1, NESTED_NODES, 2)]
    edges += [(i, i) for i in range(2, NESTED_NODES, 5)]
    return edges


def nested_word(rng):
    return "".join(rng.choice("abcxyz09-_") for _ in range(rng.randint(0, 6)))


def nested_value(rng, name, k):
    """The recipe value of column ``name`` for relationship ``k``, in the scan-struct-db JSON form:
    a struct is its field list, a map its [key, value] pairs, a union {"tag", "value"}. Map keys are
    never null, and union tags follow k, as in scan-struct-db's recipe."""
    if k % 19 == 7:
        return None
    if name == "s":
        return [None if k % 11 == 3 else rng.randint(-500, 500),
                None if k % 13 == 4 else nested_word(rng)]
    if name == "arr":
        return [None if (k + j) % 17 == 0 else rng.randint(-4000, 4000) / 8 for j in range(3)]
    if name == "l":
        if k % 23 == 5:
            return []
        return [None if rng.random() < 0.1 else rng.randint(-99, 99)
                for _ in range(rng.randint(1, 5))]
    if name == "ls":
        if k % 29 == 6:
            return []
        return [None if rng.random() < 0.1 else nested_word(rng) for _ in range(rng.randint(1, 4))]
    if name == "m":
        if k % 31 == 8:
            return []
        return [[f"k{j}", None if rng.random() < 0.15 else rng.randint(0, 999)]
                for j in range(rng.randint(1, 3))]
    if name == "u":
        if k % 2 == 0:
            return {"tag": "x", "value": None if k % 37 == 10 else 3 * k}
        return {"tag": "y", "value": None if k % 41 == 11 else f"u{k}"}
    if name == "nst":
        return [None if k % 43 == 12 else [rng.randint(0, 9), nested_word(rng)],
                [rng.randint(-9, 9), None if k % 7 == 1 else rng.randint(-9, 9)],
                [nested_word(rng) for _ in range(k % 3)]]
    raise AssertionError(name)


def nested_literal(value, t):
    """Cypher literal of a recipe value; DOUBLE arrays are written here, the rest through
    scan-struct-db's literal writer."""
    if value is None:
        return "NULL"
    if t == ("ARRAY", "DOUBLE", 3) or t == ("ARRAY", "DOUBLE", NESTED_BIG_SIZE):
        return "[" + ",".join("NULL" if e is None else repr(float(e)) for e in value) + "]"
    return ns.struct_slit(value, t)


def nested_updates():
    """(k, column, value) SET updates of the second session, after the first checkpoint: rewritten
    lists land after the checkpointed ones, so list ranges stop being monotonic in data-row order."""
    return [
        (5, "l", list(range(40))),
        (5, "s", None),
        (2050, "m", [["upd", 1], ["upd2", None]]),
        (2101, "ls", ["rewritten", None, "list"]),
        (3000, "nst", [[1, "one"], [2, 3], ["p", "q", "r", "s"]]),
        (3001, "arr", [0.5, None, -0.25]),
        (3002, "u", {"tag": "y", "value": "later"}),
    ]


def nested_rows():
    """[src, dst, k, values...] per relationship, after the updates, in k order."""
    rng = random.Random(NESTED_SEED)
    rows = []
    for k, (src, dst) in enumerate(nested_edges()):
        rows.append([src, dst, k] + [nested_value(rng, name, k) for name, _ in NESTED_COLUMNS])
    column = {name: 3 + i for i, (name, _) in enumerate(NESTED_COLUMNS)}
    for k, name, value in nested_updates():
        rows[k][column[name]] = value
    return rows


def nested_base_rows():
    rng = random.Random(NESTED_SEED)
    return [[src, dst, k] + [nested_value(rng, name, k) for name, _ in NESTED_COLUMNS]
            for k, (src, dst) in enumerate(nested_edges())]


def nested_big_rows():
    rows = []
    for k in range(NESTED_BIG_ROWS):
        if k == 5:
            rows.append([k, k + 1, k, None])
            continue
        rows.append([k, k + 1, k, [None if (k == 3 and j == 7) else k + j / 8
                                   for j in range(NESTED_BIG_SIZE)]])
    return rows


# Upstream issue 1841's graph: a triangle whose STRUCT relationship properties native v0.22.1 reads
# wrongly (INT64 fields) or crashes on (a STRING field) through INTERSECT. Native builds it; the
# query's expected rows are derived by hand in the Java test, not captured.
NESTED_TRIANGLE_STATEMENTS = [
    "CREATE NODE TABLE P(id INT64, PRIMARY KEY(id));",
    "CREATE REL TABLE K(FROM P TO P, st STRUCT(a INT64, b INT64), "
    "sx STRUCT(a INT64, b STRING), MANY_MANY);",
    "CREATE (:P {id: 1}), (:P {id: 2}), (:P {id: 3}), (:P {id: 4}), (:P {id: 5});",
    "MATCH (a:P), (b:P) WHERE a.id = 1 AND b.id = 2 "
    "CREATE (a)-[:K {st: {a: 0, b: 0}, sx: {a: 0, b: 'x'}}]->(b);",
    "MATCH (a:P), (c:P) WHERE a.id = 1 AND c.id >= 3 CREATE (a)-[:K {st: {a: c.id, b: c.id * 100}, "
    "sx: {a: c.id, b: concat('a long string value number ', cast(c.id AS STRING))}}]->(c);",
    "MATCH (b:P), (c:P) WHERE b.id = 2 AND c.id >= 3 CREATE (b)-[:K {st: {a: c.id * 10, "
    "b: c.id * 1000}, sx: {a: c.id * 10, b: concat('b long string value number ', "
    "cast(c.id AS STRING))}}]->(c);",
]


def nested_ddl():
    columns = ", ".join(f"{name} {ns.struct_type_string(t)}" for name, t in NESTED_COLUMNS)
    return [
        "CREATE NODE TABLE N(id INT64, PRIMARY KEY(id));",
        f"CREATE REL TABLE R(FROM N TO N, k INT64, {columns}, MANY_MANY);",
        f"CREATE REL TABLE BIG(FROM N TO N, k INT64, v DOUBLE[{NESTED_BIG_SIZE}], MANY_MANY);",
    ]


def nested_create_statements():
    statements = []
    for row in nested_base_rows():
        props = [f"k: {row[2]}"] + [f"{name}: {nested_literal(v, t)}"
                                    for (name, t), v in zip(NESTED_COLUMNS, row[3:])]
        statements.append(f"MATCH (a:N), (b:N) WHERE a.id = {row[0]} AND b.id = {row[1]} "
                          f"CREATE (a)-[:R {{{', '.join(props)}}}]->(b);")
    big_type = ("ARRAY", "DOUBLE", NESTED_BIG_SIZE)
    for src, dst, k, v in nested_big_rows():
        statements.append(f"MATCH (a:N), (b:N) WHERE a.id = {src} AND b.id = {dst} "
                          f"CREATE (a)-[:BIG {{k: {k}, v: {nested_literal(v, big_type)}}}]->(b);")
    for statement in statements:
        if len(statement) > ns.STRUCT_LINE_BUDGET:
            die(f"{NESTED_DB}: a statement does not fit one shell input line: {statement[:80]}")
    return statements


def nested_update_statements():
    types = dict(NESTED_COLUMNS)
    return [f"MATCH ()-[r:R]->() WHERE r.k = {k} SET r.{name} = {nested_literal(v, types[name])};"
            for k, name, v in nested_updates()]


def build_nested_rel_db(binary, db_path, history_dir, tmp_dir):
    """Two shell sessions: the nodes, both relationship tables and a checkpoint, then the SET
    updates and a second checkpoint. The nodes come from one UNWIND, so offset equals id."""
    first = (["CALL threads=1;"] + nested_ddl()
             + [f"UNWIND range(0, {NESTED_NODES - 1}) AS i CREATE (:N {{id: i}});"]
             + nested_create_statements() + NESTED_TRIANGLE_STATEMENTS
             + ["CHECKPOINT;", ":quit"])
    second = ["CALL threads=1;"] + nested_update_statements() + ["CHECKPOINT;", ":quit"]
    for name, statements in (("nested-rel-build", first), ("nested-rel-update", second)):
        ns.run_lbug_script(binary, db_path, "\n".join(statements) + "\n", history_dir, tmp_dir,
                           name, timeout=1800)
        ns.assert_clean_close(db_path)
    return {
        # The per-relationship CREATE statements are the recipe rows; the manifest records their
        # count rather than repeating expected-values.json.
        "sessions": [
            {"name": "nested-rel-build", "rollback": False,
             "statements": first[:5]
             + [f"<{len(first) - 7 - len(NESTED_TRIANGLE_STATEMENTS)} MATCH ... CREATE statements "
                f"of the recipe in {NESTED_VALUES_FILE}>"]
             + NESTED_TRIANGLE_STATEMENTS + first[-2:]},
            {"name": "nested-rel-update", "rollback": False, "statements": second},
        ],
        "tables": {
            "N": {"rows": NESTED_NODES, "properties": "id INT64"},
            "R": {"rows": len(nested_edges()), "pairs": ["N->N"],
                  "properties": "k INT64, " + ", ".join(
                      f"{name} {ns.struct_type_string(t)}" for name, t in NESTED_COLUMNS)},
            "BIG": {"rows": NESTED_BIG_ROWS, "pairs": ["N->N"],
                    "properties": f"k INT64, v DOUBLE[{NESTED_BIG_SIZE}]"},
            "P": {"rows": 5, "properties": "id INT64"},
            "K": {"rows": 7, "pairs": ["P->P"],
                  "properties": "st STRUCT(a INT64, b INT64), sx STRUCT(a INT64, b STRING)"},
        },
    }


NESTED_VALUE_COLUMNS = "r.k, " + ", ".join(f"r.{name}" for name, _ in NESTED_COLUMNS)

# Every capture orders by the unique k, so rows compare in order.
NESTED_QUERIES = [
    ("values-r-fwd",
     f"MATCH (a:N)-[r:R]->(b:N) WHERE r.k % 3 = 0 RETURN a.id, b.id, {NESTED_VALUE_COLUMNS} "
     "ORDER BY r.k;"),
    ("values-r-bwd",
     f"MATCH (b:N)<-[r:R]-(a:N) WHERE b.id < 400 RETURN a.id, b.id, {NESTED_VALUE_COLUMNS} "
     "ORDER BY r.k;"),
    ("values-r-hub",
     "MATCH (a:N)-[r:R]->(b:N) WHERE a.id = 0 AND r.k % 97 = 0 RETURN r.k, r.s, r.l, r.m, r.nst "
     "ORDER BY r.k;"),
    ("fields-r",
     "MATCH (a:N)-[r:R]->(b:N) WHERE r.k % 5 = 0 RETURN r.k, r.s.a, r.s.b, r.nst.x.z, r.arr[2], "
     "size(r.l), r.u ORDER BY r.k;"),
    ("values-big", "MATCH (a:N)-[r:BIG]->(b:N) RETURN r.k, r.v ORDER BY r.k;"),
]


def generate_nested_rel_values() -> int:
    if not MANIFEST.is_file():
        die(f"missing manifest {MANIFEST}; generate the CSR databases first")
    binary = ns.oracle_binary()
    identity = ns.verify_oracle(binary)
    root = FIXTURE_ROOT / NESTED_DB
    if root.is_dir():
        shutil.rmtree(root)
    root.mkdir(parents=True)
    db_path = root / NESTED_DB
    with tempfile.TemporaryDirectory(prefix="nested-rel-fixtures-") as temp:
        tmp_dir = Path(temp)
        history_dir = tmp_dir / "history"
        history_dir.mkdir()
        (history_dir / "history.txt").touch()
        description = build_nested_rel_db(binary, db_path, history_dir, tmp_dir)
        captures = [capture(binary, db_path, history_dir, label, statement)
                    for label, statement in NESTED_QUERIES]
    rows = nested_rows()
    # The native rows must be the recipe's relationships in k order: a dropped or reordered
    # CREATE would otherwise surface only as a Java value mismatch.
    fwd = json.loads((FIXTURE_ROOT / captures[0]["expectedRowsFile"]).read_text())["rows"]
    if [[int(r[0]), int(r[1]), int(r[2])] for r in fwd] != [row[:3] for row in rows
                                                              if row[2] % 3 == 0]:
        die(f"{NESTED_DB}: native relationships differ from the recipe's (src, dst, k)")
    big = json.loads((FIXTURE_ROOT / captures[-1]["expectedRowsFile"]).read_text())["rows"]
    if [int(r[0]) for r in big] != list(range(NESTED_BIG_ROWS)):
        die(f"{NESTED_DB}: native BIG relationships differ from the recipe")
    (FIXTURE_ROOT / NESTED_VALUES_FILE).write_text(json.dumps({
        "schema": NESTED_VALUES_SCHEMA,
        "columns": ["src", "dst", "k"] + [name for name, _ in NESTED_COLUMNS],
        "types": {name: ns.struct_type_string(t) for name, t in NESTED_COLUMNS},
        "rows": rows,
        "bigColumns": ["src", "dst", "k", "v"],
        "bigRows": nested_big_rows(),
    }) + "\n")
    (root / "queries.json").write_text(json.dumps(
        {"captures": [{key: item[key] for key in ("label", "statement", "expectedRowsFile")}
                      for item in captures]}, indent=1) + "\n")
    manifest = json.loads(MANIFEST.read_text())
    manifest["nestedRelValues"] = {
        "database": f"{NESTED_DB}/{NESTED_DB}",
        "databaseSha256": sha256_bytes(db_path.read_bytes()),
        "generator": "python3 tools/generate-csr-scan-fixtures.py --database nested-rel-db",
        "generatedAt": "2026-12-30",
        "change": "460-decode-struct-and-array-relationship-columns",
        "oracle": {
            "assetUrl": identity["assetUrl"],
            "assetSha256": identity["assetSha256"],
            "reportedVersion": ORACLE_VERSION,
            "platform": "linux-x86_64",
            "source": "released binary used as-is; no compilation performed",
            "invocation": "CALL threads=1; :mode csv; one statement per process, read-only",
        },
        "sourceFacts": [
            "src/storage/table/rel_table_data.cpp RelTableData::initPropertyColumns and "
            "src/storage/table/node_table.cpp NodeTable::NodeTable both create property columns "
            "with ColumnFactory::createColumn (src/storage/table/column.cpp), so LIST, ARRAY, "
            "MAP, STRUCT and UNION relationship properties are ListColumn and StructColumn "
            "chunks of the node-table layout; verified at commit "
            "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928",
        ],
        "expectedValues": NESTED_VALUES_FILE,
        "updates": [{"k": k, "column": name} for k, name, _ in nested_updates()],
        "tables": description["tables"],
        "sessions": description["sessions"],
        "captures": captures,
    }
    files = record_files(fixture_files())
    manifest["files"] = files
    manifest["sizeBytes"] = sum(entry["size"] for relative, entry in files.items()
                                if relative.startswith("csr-"))
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    total = sum(entry["size"] for relative, entry in files.items()
                if relative.startswith(NESTED_DB + "/"))
    print(f"wrote {NESTED_DB} ({total} bytes) into {MANIFEST.relative_to(REPO)}")
    return 0


# ---------------------------------------------------------------------------
# Generate and check.
# ---------------------------------------------------------------------------

def generate() -> int:
    binary = ns.oracle_binary()
    identity = ns.verify_oracle(binary)
    commit = ns.target_commit()
    FIXTURE_ROOT.mkdir(parents=True, exist_ok=True)
    for stale in FIXTURE_ROOT.glob("negatives/*"):
        stale.unlink()
    for name in DB_NAMES:
        stale = FIXTURE_ROOT / name
        if stale.is_dir():
            shutil.rmtree(stale)
        elif stale.is_file():
            stale.unlink()
    with tempfile.TemporaryDirectory(prefix="csr-scan-fixtures-") as temp:
        tmp_dir = Path(temp)
        history_dir = tmp_dir / "history"
        history_dir.mkdir()
        (history_dir / "history.txt").touch()
        descriptions = {}
        builders = {
            "csr-scan-db": build_scan_db,
            "csr-direction-db": build_direction_db,
            "csr-deletes-db": build_deletes_db,
        }
        for name in DB_NAMES:
            db_path = FIXTURE_ROOT / name / name
            db_path.parent.mkdir(parents=True, exist_ok=True)
            descriptions[name] = builders[name](binary, db_path, history_dir, tmp_dir)

        databases = {}
        for name in DB_NAMES:
            path = FIXTURE_ROOT / name / name
            db = decode_database(path)
            validate_offsets_equal_ids(db)
            databases[name] = {
                "header": db["header"],
                "tables": descriptions[name]["tables"],
                "relations": group_facts(db),
                "catalog": {
                    "sets": db["catalog"]["sets"],
                    "consumedBytes": db["catalog"]["consumedBytes"],
                },
                "metadata": {
                    "consumedBytes": db["metadata"]["consumedBytes"],
                    "pageManagerEntries": len(db["metadata"]["freeRanges"]),
                },
                "sessions": descriptions[name]["sessions"],
            }
            if name == "csr-scan-db":
                adjacency_manifest = {}
                for decoded_group in db["relGroups"]:
                    inner = decoded_group["inners"][0]
                    directions_manifest = {}
                    for decoded_direction in inner["directions"]:
                        groups_manifest = {}
                        for group_index, group_decode in enumerate(decoded_direction["groups"]):
                            groups_manifest[f"group-{group_index}"] = [
                                [node, [[neighbor, rel] for neighbor, rel in entries]]
                                for node, entries in sorted(
                                    group_decode["adjacency"].items())
                            ]
                        directions_manifest[str(decoded_direction["direction"])] = \
                            groups_manifest
                    adjacency_manifest[decoded_group["name"]] = directions_manifest
                databases[name]["adjacency"] = adjacency_manifest
                databases[name]["selfEdges"] = True
                databases[name]["emptyParents"] = True
                databases[name]["fixtureCases"] = {
                    "degreeLists": {str(node): degree
                                    for node, degree in HIGH_DEGREE.items()},
                    "batchSize": 2048,
                    "propertyProjection": ["w", "note"],
                    "timestampProperty": "ts",
                }
            elif name == "csr-direction-db":
                databases[name]["expectedFwdLists"] = descriptions[name]["expectedFwdLists"]
                databases[name]["bwdOnlyCheckpointed"] = descriptions[name]["bwdOnlyCheckpointed"]
            elif name == "csr-deletes-db":
                databases[name]["expectedLists"] = descriptions[name]["expectedLists"]
                databases[name]["deletedEdges"] = descriptions[name]["deletedEdges"]

        captures = {
            "csr-scan-db": capture_scan_db(
                binary, FIXTURE_ROOT / "csr-scan-db/csr-scan-db", history_dir),
            "csr-direction-db": capture_direction_db(
                binary, FIXTURE_ROOT / "csr-direction-db/csr-direction-db", history_dir),
            "csr-deletes-db": capture_deletes_db(
                binary, FIXTURE_ROOT / "csr-deletes-db/csr-deletes-db", history_dir),
        }
        for name in ("csr-scan-db", "csr-deletes-db"):
            if name == "csr-scan-db":
                databases[name]["captures"] = captures[name]
            else:
                databases[name]["captures"] = captures[name]
        databases["csr-direction-db"]["captures"] = captures["csr-direction-db"]["captures"]
        databases["csr-direction-db"]["refusals"] = captures["csr-direction-db"]["refusals"]

        # Differential cross-checks: the decoded adjacency must reproduce every captured list.
        scan_db = decode_database(FIXTURE_ROOT / "csr-scan-db/csr-scan-db")
        checked = 0
        for node in [0, 1, 2, 3, 4, 6, 7, 8, 10, 11, 1023, 2047, 3071, 3099]:
            checked += cross_check_oracle_lists(
                captures["csr-scan-db"], scan_db, "knows", 0, f"knows-fwd-list-{node}",
                [(3, 2), (4, 3)])
        for node in [0, 1, 2, 8, 9, 12, 13, 14, 3099]:
            checked += cross_check_oracle_lists(
                captures["csr-scan-db"], scan_db, "knows", 1, f"knows-bwd-list-{node}",
                [(3, 2)])
        for node in [0, 1, 8, 1023, 3071]:
            checked += cross_check_oracle_lists(
                captures["csr-scan-db"], scan_db, "visits", 0, f"visits-fwd-list-{node}",
                [(3, 2)])
        for node in [0, 1, 2, 3, 4]:
            checked += cross_check_oracle_lists(
                captures["csr-scan-db"], scan_db, "visits", 1, f"visits-bwd-list-{node}",
                [(3, 2)])
        for label in ("bulkrel-fwd", "bulkrel-bwd"):
            capture_ = next(item for item in captures["csr-scan-db"] if item["label"] == label)
            rows = json.loads((FIXTURE_ROOT / capture_["expectedRowsFile"]).read_text())["rows"]
            if len(rows) != 5:
                die(f"{label}: expected the multi-group fixture to return 5 rows")
        direction_db = decode_database(FIXTURE_ROOT / "csr-direction-db/csr-direction-db")
        fwd_rows = json.loads(
            (FIXTURE_ROOT / "csr-direction-db/fwd-only-lists.expected.json").read_text())["rows"]
        fwd_adjacency = adjacency_of(direction_db, find_rel_group(direction_db, "fwd_only"), 0)
        if len(fwd_rows) != sum(len(value) for value in fwd_adjacency.values()):
            die("fwd-only capture disagrees with the reference decoder")
        deletes_db = decode_database(FIXTURE_ROOT / "csr-deletes-db/csr-deletes-db")
        for node in range(DEL_ROWS):
            cross_check_oracle_lists(
                captures["csr-deletes-db"], deletes_db, "dr", 0, f"dr-fwd-list-{node}",
                [(3, 2)])
        databases["csr-scan-db"]["captureCrossChecks"] = checked

        # Native degree statistics (v0.22.1 subtracts deleted rows) recomputed from the native
        # count captures must equal the summary decoded from the CSR headers and version info.
        degree_captures = [
            ("csr-scan-db", "knows", "0", "knows-fwd-degree"),
            ("csr-scan-db", "knows", "1", "knows-bwd-degree"),
            ("csr-scan-db", "visits", "1", "visits-bwd-degree"),
            ("csr-direction-db", "fwd_only", "0", "fwd-only-degree"),
            ("csr-deletes-db", "dr", "0", "dr-fwd-degree"),
        ]
        for name, relation, direction, label in degree_captures:
            capture_ = next(item for item in databases[name]["captures"]
                            if item["label"] == label)
            native = native_degree_summary(capture_)
            decoded_summary = databases[name]["relations"][relation]["directions"][direction][
                "degreeSummary"]
            for field in ("numActiveBoundNodes", "totalDegree", "maxDegree", "avgDegree"):
                if native[field] != decoded_summary[field]:
                    die(f"{name} {relation} direction {direction}: native {field} "
                        f"{native[field]} differs from the decoded {decoded_summary[field]}")
            databases[name].setdefault("nativeDegreeSummaries", {}).setdefault(
                relation, {})[direction] = native

        negatives = derive_negatives(
            FIXTURE_ROOT / "csr-deletes-db/csr-deletes-db", deletes_db)
        for negative in negatives:
            data = (FIXTURE_ROOT / negative["file"]).read_bytes()
            negative["reproduced"] = check_negative(negative["name"], data)
            negative["sha256"] = sha256_bytes(data)

        coverage_stub = {
            "databases": databases,
            "negatives": negatives,
        }
        checks = coverage_checks(coverage_stub)
        missing = missing_cases(checks)
        if missing:
            die(f"required fixture cases are missing: {missing}")

        files = record_files(fixture_files())
        total_size = sum(entry["size"] for relative, entry in files.items()
                         if relative.startswith("csr-"))
        if total_size > SIZE_BUDGET_BYTES:
            die(f"fixture corpus is {total_size} bytes, over the {SIZE_BUDGET_BYTES} budget")
        previous = json.loads(MANIFEST.read_text()) if MANIFEST.is_file() else {}
        manifest = {
            "schema": SCHEMA_ID,
            "generator": "python3 tools/generate-csr-scan-fixtures.py",
            "checker": "python3 tools/generate-csr-scan-fixtures.py --check",
            "generatedAt": "2026-10-22",
            "target": {
                "project": "ladybug", "tag": TARGET_TAG, "platform": "linux-x86_64",
                "commit": commit, "storageVersion": STORAGE_VERSION,
                "verification": "facts re-verified against git show v0.22.1: sources",
            },
            "geometry": {
                "pageSize": PAGE_SIZE, "vectorCapacity": 2048,
                "nodeGroupSize": NODE_GROUP_SIZE,
                "csrLeafRegionSize": CSR_LEAF_REGION_SIZE,
                "packedCsrDensity": PACKED_CSR_DENSITY,
                "source": "cmake/templates/system_config.h.in and common/constants.h at tag",
            },
            "oracle": {
                "assetUrl": identity["assetUrl"],
                "assetSha256": identity["assetSha256"],
                "assetSizeBytes": identity["assetSizeBytes"],
                "reportedVersion": ORACLE_VERSION,
                "platform": "linux-x86_64",
                "identityRecord": ".build-cache/oracle-v0.22.1/oracle-identity.json",
                "source": "released binary used as-is; no compilation performed",
                "invocation": "CALL threads=1 for load order and query determinism",
            },
            "sizeBudgetBytes": SIZE_BUDGET_BYTES,
            "sizeBytes": total_size,
            "databases": databases,
            "negatives": negatives,
            "files": files,
            "coverage": {"checks": checks},
            "notes": manifest_notes(),
        }
        for kept in ("graphValues", "nestedRelValues"):
            if kept in previous:
                manifest[kept] = previous[kept]
        MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
        print(f"wrote {MANIFEST.relative_to(REPO)} ({total_size} fixture bytes)")
    return 0


def refresh_manifest_only() -> int:
    """Refresh manifest facts and hashes from the committed corpus without the oracle."""
    if not MANIFEST.is_file():
        die(f"missing manifest {MANIFEST}")
    manifest = json.loads(MANIFEST.read_text())
    for name in DB_NAMES:
        db = decode_database(FIXTURE_ROOT / name / name)
        manifest["databases"][name]["header"] = db["header"]
        manifest["databases"][name]["relations"] = group_facts(db)
    direction = manifest["databases"]["csr-direction-db"]
    direction.pop("expectedBwdLists", None)
    direction["bwdOnlyCheckpointed"] = False
    manifest["coverage"] = {
        "checks": coverage_checks(
            {"databases": manifest["databases"], "negatives": manifest["negatives"]}
        )
    }
    manifest["notes"] = manifest_notes()
    for negative in manifest["negatives"]:
        negative["sha256"] = sha256_bytes(
            (FIXTURE_ROOT / negative["file"]).read_bytes()
        )
    files = record_files(fixture_files())
    manifest["files"] = files
    total_size = sum(
        entry["size"] for relative, entry in files.items() if relative.startswith("csr-")
    )
    manifest["sizeBytes"] = total_size
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    print(f"refreshed {MANIFEST.relative_to(REPO)} ({total_size} fixture bytes)")
    return 0


def check() -> int:
    if not MANIFEST.is_file():
        die(f"missing manifest {MANIFEST}")
    manifest = json.loads(MANIFEST.read_text())
    failures = []
    if manifest.get("target", {}).get("platform") != "linux-x86_64":
        failures.append("manifest target platform is missing or not linux-x86_64")
    if manifest.get("oracle", {}).get("platform") != "linux-x86_64":
        failures.append("manifest oracle platform is missing or not linux-x86_64")
    for relative, entry in manifest["files"].items():
        path = FIXTURE_ROOT / relative
        if not path.is_file():
            failures.append(f"missing file {relative}")
            continue
        data = path.read_bytes()
        if sha256_bytes(data) != entry["sha256"]:
            failures.append(f"hash mismatch for {relative}")
        if len(data) != entry["size"]:
            failures.append(f"size mismatch for {relative}")
    # Re-decode each database and compare the recorded shape facts.
    for name in DB_NAMES:
        db = decode_database(FIXTURE_ROOT / name / name)
        facts = group_facts(db)
        recorded = manifest["databases"][name]["relations"]
        if facts != recorded:
            failures.append(f"{name}: decoded CSR facts differ from the manifest")
        validate_offsets_equal_ids(db)
    for negative in manifest["negatives"]:
        path = FIXTURE_ROOT / negative["file"]
        if not path.is_file():
            failures.append(f"missing negative {negative['name']}")
            continue
        if sha256_bytes(path.read_bytes()) != negative["sha256"]:
            failures.append(f"negative hash mismatch {negative['name']}")
    checks = coverage_checks({"databases": manifest["databases"],
                              "negatives": manifest["negatives"]})
    missing = missing_cases(checks)
    if missing:
        failures.append(f"missing required fixture cases: {missing}")
    if failures:
        for failure in failures:
            print(f"error: {failure}", file=sys.stderr)
        return 1
    print(f"verified {len(manifest['files'])} files and "
          f"{len(manifest['databases'])} CSR databases")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true",
                        help="verify fixture hashes and expected facts offline")
    parser.add_argument("--manifest-only", action="store_true",
                        help="refresh the manifest from the committed corpus without the oracle")
    parser.add_argument("--database", choices=[GRAPH_DB, NESTED_DB],
                        help="build only this database and merge it into the manifest")
    parser.add_argument("--profile", choices=["stage", "mid-scale"], default="stage",
                        help="stage: the stage fixtures; mid-scale: the shared mid-scale database")
    args = parser.parse_args()
    if args.profile == "mid-scale":
        import mid_scale_fixture

        if args.check:
            return mid_scale_fixture.check()
        return mid_scale_fixture.generate(f"tools/{Path(__file__).name}")
    if args.check:
        return check()
    if args.manifest_only:
        return refresh_manifest_only()
    if args.database == GRAPH_DB:
        return generate_graph_values()
    if args.database == NESTED_DB:
        return generate_nested_rel_values()
    return generate()


if __name__ == "__main__":
    if sys.argv[1:2] == ["--graph-schema-worker"]:
        graph_schema_worker(sys.argv[2], sys.argv[3])
        sys.exit(0)
    sys.exit(main())
