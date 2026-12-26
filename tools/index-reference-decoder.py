#!/usr/bin/env python3
"""Independent reference decoder for the v0.22.1 index wire format.

Stdlib-only.  This decoder is deliberately separate from the Java implementation: it reads the
page-zero header, catalog index declarations, storage metadata, native hash headers/disk arrays/
PIPs/slots, and the native ART tree grammar, then reports ordered key-to-offset facts.  The index
fixture generator uses it to produce and verify the committed expected facts; Java tests consume
those facts without running this script.

Usage:
    python3 tools/index-reference-decoder.py <database-file> [--json]
"""

from __future__ import annotations

import argparse
import json
import struct
import sys
from pathlib import Path

PAGE_SIZE = 4096
STORAGE_VERSION = 49
MAGIC = b"LBUG"
INVALID_PAGE_IDX = 0xFFFFFFFF
INVALID_OVF = 0xFFFFFFFFFFFFFFFF
NUM_HASH_INDEXES = 256
INDEX_HEADERS_PER_PAGE = 128
NUM_PAGE_IDXS_PER_PIP = 1023
SLOT_HEADER_BYTES = 32
SLOT_BYTES = 256
FINGERPRINT_CAPACITY = 20
DISK_ARRAY_HEADERS_PER_PAGE = 255
NAMES = {
    0: "ANY", 1: "BOOL", 2: "INT64", 3: "INT32", 4: "INT16", 5: "INT8",
    6: "UINT64", 7: "UINT32", 8: "UINT16", 9: "UINT8", 10: "INT128",
    11: "DOUBLE", 12: "FLOAT", 13: "INTERVAL", 14: "INTERNAL_ID",
    15: "ALPF", 16: "ALPD", 17: "UINT128", 20: "STRING", 21: "JSON",
    22: "LIST", 23: "ARRAY", 24: "STRUCT", 25: "POINTER",
}
LT = {0: "ANY", 10: "NODE", 11: "REL", 12: "RECURSIVE_REL", 13: "SERIAL", 22: "BOOL",
      23: "INT64", 24: "INT32", 25: "INT16", 26: "INT8", 27: "UINT64", 28: "UINT32",
      29: "UINT16", 30: "UINT8", 31: "INT128", 32: "DOUBLE", 33: "FLOAT", 34: "DATE",
      35: "TIMESTAMP", 36: "TIMESTAMP_SEC", 37: "TIMESTAMP_MS", 38: "TIMESTAMP_NS", 39: "TIMESTAMP_TZ", 40: "INTERVAL",
      41: "DECIMAL", 42: "INTERNAL_ID", 43: "UINT128", 50: "STRING", 51: "BLOB", 52: "LIST",
      53: "ARRAY", 54: "STRUCT", 55: "MAP", 56: "UNION", 58: "POINTER", 59: "UUID", 60: "JSON"}
EX = {0: "OR", 1: "XOR", 2: "AND", 3: "NOT", 10: "EQUALS", 11: "NOT_EQUALS", 12: "GT",
      13: "GTE", 14: "LT", 15: "LTE", 50: "IS_NULL", 51: "IS_NOT_NULL", 60: "PROPERTY",
      70: "LITERAL", 80: "STAR", 90: "VARIABLE", 100: "PARAMETER", 110: "FUNCTION",
      130: "AGG_FUNCTION", 190: "SUBQUERY", 200: "CASE_ELSE", 210: "GRAPH", 220: "LAMBDA",
      255: "INVALID"}
SET_ORDER = ["tables", "sequences", "functions", "types", "indexes", "macros",
             "internalTables", "internalSequences", "internalFunctions", "graphs"]
TAGS = {0: "NODE_TABLE_ENTRY", 2: "REL_GROUP_ENTRY", 4: "FOREIGN_TABLE_ENTRY",
        10: "SCALAR_MACRO_ENTRY", 20: "AGG_FUNCTION", 21: "SCALAR_FUNCTION",
        22: "REWRITE_FUNCTION", 23: "TABLE_FUNCTION", 25: "COPY_FUNCTION",
        26: "STANDALONE_TABLE_FUNCTION", 40: "SEQUENCE_ENTRY", 41: "TYPE_ENTRY",
        42: "INDEX_ENTRY", 50: "GRAPH_ENTRY", 100: "DUMMY_ENTRY"}


class DecodeError(Exception):
    pass


def die(message: str) -> None:
    print(f"error: {message}", file=sys.stderr)
    raise SystemExit(1)


def u32(data: bytes, offset: int) -> int:
    if offset < 0 or offset + 4 > len(data):
        raise DecodeError(f"u32 at {offset} leaves the file")
    return struct.unpack_from("<I", data, offset)[0]


def i32(data: bytes, offset: int) -> int:
    return struct.unpack_from("<i", data, offset)[0]


def i16(data: bytes, offset: int) -> int:
    return struct.unpack_from("<h", data, offset)[0]


def u64(data: bytes, offset: int) -> int:
    if offset < 0 or offset + 8 > len(data):
        raise DecodeError(f"u64 at {offset} leaves the file")
    return struct.unpack_from("<Q", data, offset)[0]


def i64(data: bytes, offset: int) -> int:
    return struct.unpack_from("<q", data, offset)[0]


class R:
    def __init__(self, buf: bytes, base: int = 0):
        self.b = buf
        self.p = base

    def u8(self) -> int:
        if self.p >= len(self.b):
            raise DecodeError(f"u8 at {self.p} leaves the buffer")
        v = self.b[self.p]
        self.p += 1
        return v

    def boolean(self) -> bool:
        v = self.u8()
        if v not in (0, 1):
            raise DecodeError(f"invalid bool {v} at {self.p - 1}")
        return v == 1

    def u16(self) -> int:
        v = struct.unpack_from("<H", self.b, self.p)[0]
        self.p += 2
        return v

    def u32(self) -> int:
        v = struct.unpack_from("<I", self.b, self.p)[0]
        self.p += 4
        return v

    def i32(self) -> int:
        v = struct.unpack_from("<i", self.b, self.p)[0]
        self.p += 4
        return v

    def u64(self) -> int:
        v = struct.unpack_from("<Q", self.b, self.p)[0]
        self.p += 8
        return v

    def i64(self) -> int:
        v = struct.unpack_from("<q", self.b, self.p)[0]
        self.p += 8
        return v

    def s(self) -> str:
        n = self.u64()
        if n > (1 << 20) or self.p + n > len(self.b):
            raise DecodeError(f"string length {n} at {self.p} leaves the buffer")
        v = self.b[self.p:self.p + n]
        self.p += n
        return v.decode("utf-8")

    def raw(self, n: int) -> bytes:
        if n < 0 or self.p + n > len(self.b):
            raise DecodeError(f"raw {n} at {self.p} leaves the buffer")
        v = self.b[self.p:self.p + n]
        self.p += n
        return v


# ---------------------------------------------------------------------------
# Catalog / metadata decoders (mirrors the stage-06/07 reference decoders).
# ---------------------------------------------------------------------------

def logical_type(r: R):
    l, p, c = r.u8(), r.u8(), r.u8()
    extra = None
    if c == 1:
        extra = ("UDT", r.s())
    elif p == 22:
        extra = ("LIST", logical_type(r))
    elif p == 23:
        extra = ("ARRAY", logical_type(r), r.u64())
    elif p == 24:
        extra = ("STRUCT", [(r.s(), logical_type(r)) for _ in range(r.u64())])
    elif l == 41:
        extra = ("DECIMAL", r.u32(), r.u32())
    return (LT.get(l, f"L{l}"), NAMES.get(p, f"P{p}"), c, extra)


def value(r: R):
    t = logical_type(r)
    isnull = r.boolean()
    nchild = r.u32()
    ph = t[1]
    payload = None
    if ph == "BOOL":
        payload = r.boolean()
    elif ph == "INT64":
        payload = r.i64()
    elif ph == "INT32":
        payload = r.i32()
    elif ph == "INT16":
        payload = struct.unpack("<h", r.raw(2))[0]
    elif ph == "INT8":
        payload = struct.unpack("<b", r.raw(1))[0]
    elif ph == "UINT64":
        payload = r.u64()
    elif ph == "UINT32":
        payload = r.u32()
    elif ph == "UINT16":
        payload = struct.unpack("<H", r.raw(2))[0]
    elif ph == "UINT8":
        payload = r.u8()
    elif ph == "DOUBLE":
        payload = struct.unpack("<d", r.raw(8))[0]
    elif ph == "FLOAT":
        payload = struct.unpack("<f", r.raw(4))[0]
    elif ph in ("STRING", "JSON"):
        payload = r.s()
    elif ph in ("LIST", "ARRAY", "STRUCT"):
        payload = [value(r) for _ in range(nchild)]
    elif ph == "ANY":
        if not isnull:
            raise DecodeError("non-null ANY value")
    else:
        raise DecodeError(f"unhandled physical {ph}")
    return t, isnull, payload


def parsed_expr(r: R):
    t = r.u8()
    alias = r.s()
    raw = r.s()
    children = [parsed_expr(r) for _ in range(r.u64())]
    payload = None
    if t == 70:
        payload = value(r)
    elif t == 90:
        payload = r.s()
    elif t == 60:
        payload = r.s()
    elif t == 110:
        distinct = r.boolean()
        payload = (distinct, r.s())
        r.raw(8 * r.u64())
    elif t == 200:
        has_case = not r.boolean()
        if has_case:
            parsed_expr(r)
        r.raw(0)
        for _ in range(r.u64()):
            parsed_expr(r)
            parsed_expr(r)
        has_else = not r.boolean()
        if has_else:
            parsed_expr(r)
    else:
        raise DecodeError(f"unhandled expression type {t} ({EX.get(t)})")
    return (EX.get(t, t), alias, raw, len(children), payload)


def prop_def(r: R):
    return r.s(), logical_type(r), parsed_expr(r)


def prop_coll(r: R):
    nc = r.u32()
    npd = r.u32()
    defs = {}
    for _ in range(r.u64()):
        k = r.u32()
        defs[k] = prop_def(r)
    cols = {}
    for _ in range(r.u64()):
        k = r.u32()
        cols[k] = r.u32()
    return nc, npd, defs, cols


def entry(r: R):
    tag = r.u8()
    name = r.s()
    oid = r.u64()
    has_parent = r.boolean()
    payload = {}
    if tag in (0, 2):
        payload["comment"] = r.s()
        payload["props"] = prop_coll(r)
        if tag == 0:
            payload["pk"] = r.s()
            for _ in range(r.u64()):
                r.s()
                r.boolean()
            payload["csr"] = r.boolean()
            payload["csrEpoch"] = r.u64()
            payload["storage"] = r.s()
            payload["storageFormat"] = storage_format(r)
            if r.boolean():
                r.u8()
                r.s()
                r.u32()
                r.u64()
                for _ in range(r.u64()):
                    r.u64()
                for _ in range(r.u64()):
                    r.s()
                    r.u64()
            if r.boolean():
                # Partition child: parent table ID, partition index, then the v49
                # `listPartitionKey` string (node_table_catalog_entry.cpp:105-114).
                payload["partitionChild"] = (r.u64(), r.u64(), r.s())
        else:
            r.u8()
            r.u8()
            r.u8()
            r.s()
            r.boolean()
            for _ in range(r.u64()):
                r.u64()
                r.u64()
                r.u64()
                r.u8()
                r.u8()
            r.u8()
            r.boolean()
            r.u64()
    elif tag == 10:
        parsed_expr(r)
        for _ in range(r.u64()):
            r.s()
        for _ in range(r.u64()):
            r.s()
            parsed_expr(r)
    elif tag == 40:
        r.u64()
        for _ in range(5):
            r.i64()
        r.boolean()
    elif tag == 41:
        payload["type"] = logical_type(r)
    elif tag == 42:
        itype = r.s()
        tid = r.u64()
        iname = r.s()
        pids = [r.u32() for _ in range(r.u64())]
        aux = r.raw(r.u64())
        payload["index"] = (itype, tid, iname, pids, len(aux))
    elif tag == 50:
        r.boolean()
    else:
        raise DecodeError(f"unexpected catalog tag {tag} ({TAGS.get(tag)})")
    return {"tag": tag, "kind": TAGS.get(tag, tag), "name": name, "oid": oid,
            "hasParent": has_parent, "payload": payload}


def storage_format(r: R) -> int:
    """`StorageFormat` is NONE 0, ICEBUG_DISK 1, or LANCE 2 at v0.22.1 (storage_format.h:9)."""
    offset = r.p
    code = r.u8()
    if code > 2:
        raise DecodeError(f"unknown storage format {code} at {offset}")
    return code


def read_catalog(data: bytes, start: int, num_pages: int):
    r = R(data, start * PAGE_SIZE)
    sets = {}
    for sname in SET_ORDER:
        next_oid = r.u64()
        entries = [entry(r) for _ in range(r.u64())]
        sets[sname] = {"nextOid": next_oid, "entries": entries}
    return sets, r.p - start * PAGE_SIZE


def compression_meta(r: R):
    mn = r.raw(16)
    mx = r.raw(16)
    alg = r.u8()
    if alg == 4:
        r.u8()
        r.u8()
        r.u32()
        r.u32()
        compression_meta(r)
    return alg, mn, mx


def column_chunk_metadata(r: R):
    start = r.u32()
    npages = r.u32()
    numvals = r.u64()
    comp = compression_meta(r)
    return start, npages, numvals, comp


def column_chunk_data(r: R):
    t = logical_type(r)
    meta = column_chunk_metadata(r)
    r.boolean()
    has_null = r.boolean()
    if has_null:
        column_chunk_metadata(r)
    if t[1] in ("STRING", "JSON"):
        column_chunk_data(r)
        column_chunk_data(r)
        column_chunk_data(r)
    elif t[1] in ("LIST", "ARRAY"):
        column_chunk_data(r)
        column_chunk_data(r)
        column_chunk_data(r)
    elif t[1] == "STRUCT":
        for _ in range(r.u64()):
            column_chunk_data(r)
    return t, meta


def column_chunk(r: R):
    r.boolean()
    return [column_chunk_data(r) for _ in range(r.u64())]


def version_info(r: R):
    for _ in range(r.u64()):
        if not r.boolean():
            continue
        r.u8()
        deletion = r.u8()
        if deletion == 1:
            same = r.u64()
            if same == 0xFFFFFFFFFFFFFFFF:
                r.raw(2048 * 8)


def chunked_body(r: R):
    chunks = [column_chunk(r) for _ in range(r.u64())]
    start = r.u64()
    if r.boolean():
        version_info(r)
    return chunks, start


def node_group(r: R):
    index = r.u64()
    r.boolean()
    fmt = r.u8()
    if r.boolean():
        if fmt == 1:
            column_chunk(r)
            column_chunk(r)
        chunked_body(r)
    return index, fmt


def table_stats(r: R):
    """v49 `TableStats`: cardinality, then per column `bool hasHll [u8[64]]` and
    `bool hasMinMax [f64 min, f64 max]` (column_stats.h:46-90 at v0.22.1)."""
    cardinality = r.u64()
    for column in range(r.u64()):
        if r.boolean():
            r.raw(64)
        flag_offset = r.p
        if r.boolean():
            minimum, maximum = struct.unpack("<dd", r.raw(16))
            if not minimum <= maximum:
                raise DecodeError(
                    f"column {column} statistics range at {flag_offset} is inverted: "
                    f"min {minimum!r} > max {maximum!r}")
    return cardinality


def node_table(r: R):
    groups = [node_group(r) for _ in range(r.u64())]
    cardinality = table_stats(r)
    indexes = []
    for _ in range(r.u64()):
        name = r.s()
        index_type = r.s()
        table_id = r.u64()
        column_ids = [r.u32() for _ in range(r.u64())]
        key_types = [r.u8() for _ in range(r.u64())]
        primary = r.boolean()
        builtin = r.boolean()
        buffer_size_offset = r.p
        buffer = r.raw(r.u64())
        indexes.append({"name": name, "type": index_type, "tableId": table_id,
                        "columnIds": column_ids, "keyTypeCodes": key_types,
                        "primary": primary, "builtin": builtin, "buffer": buffer,
                        "bufferSizeOffset": buffer_size_offset})
    return groups, cardinality, indexes


def read_metadata(data: bytes, start: int, num_pages: int):
    r = R(data, start * PAGE_SIZE)
    tables = {}
    for _ in range(r.u64()):
        tid = r.u64()
        groups, cardinality, indexes = node_table(r)
        tables[tid] = {"tableId": tid, "nodeGroups": len(groups), "cardinality": cardinality,
                       "indexes": indexes}
    rels = []
    for _ in range(r.u64()):
        gid = r.u64()
        inners = []
        for _ in range(r.u64()):
            s, d, oid = r.u64(), r.u64(), r.u64()
            r.u8()
            r.u8()
            r.u64()
            for _ in range(2):
                for _ in range(r.u64()):
                    node_group(r)
                table_stats(r)
            inners.append((s, d, oid))
        rels.append((gid, inners))
    for _ in range(r.u64()):
        r.u32()
        r.u32()
    return tables, rels, r.p - start * PAGE_SIZE


def read_header(data: bytes):
    if len(data) < 49 or data[:4] != MAGIC:
        raise DecodeError("database lacks the LBUG magic")
    storage_version = u64(data, 4)
    catalog = (u32(data, 12), u32(data, 16))
    metadata = (u32(data, 20), u32(data, 24))
    header_format = data[44]
    data_pages = u32(data, 45)
    return {"storageVersion": storage_version, "catalog": catalog, "metadata": metadata,
            "headerFormatVersion": header_format, "dataFileNumPages": data_pages,
            "filePages": len(data) // PAGE_SIZE}


# ---------------------------------------------------------------------------
# Key encodings.
# ---------------------------------------------------------------------------

def key_width(code: int) -> int:
    if code in (1, 5, 9):
        return 1
    if code in (4, 8):
        return 2
    if code in (3, 7, 12):
        return 4
    if code in (2, 6, 11, 14):
        return 8
    if code == 20:
        return 16
    raise DecodeError(f"unsupported index key physical type {code} ({NAMES.get(code)})")


def decode_hash_key(data: bytes, offset: int, code: int):
    if code == 2:
        return i64(data, offset)
    if code == 6:
        return u64(data, offset)
    if code == 3:
        return i32(data, offset)
    if code == 7:
        return u32(data, offset)
    if code == 4:
        return i16(data, offset)
    if code == 20:
        raise DecodeError("native STRING hash slots require the unestablished overflow-file layout")
    raise DecodeError(f"unsupported native hash key type {code} ({NAMES.get(code)})")


def decode_art_key(encoded: bytes, code: int):
    if not encoded:
        return None
    if code == 20:
        out = bytearray()
        i = 0
        while i < len(encoded):
            b = encoded[i]
            i += 1
            if b == 0:
                break
            if b == 1:
                if i >= len(encoded):
                    raise DecodeError("ART string key ends after an escape byte")
                b = encoded[i]
                i += 1
            out.append(b)
        return out.decode("utf-8")
    if code == 2:
        if len(encoded) != 8:
            raise DecodeError(f"ART INT64 key has {len(encoded)} bytes")
        raw = int.from_bytes(encoded, "big") ^ (1 << 63)
        return raw - (1 << 64) if raw & (1 << 63) else raw
    if code == 3:
        if len(encoded) != 4:
            raise DecodeError(f"ART INT32 key has {len(encoded)} bytes")
        raw = int.from_bytes(encoded, "big") ^ (1 << 31)
        return raw - (1 << 32) if raw & (1 << 31) else raw
    if code == 1:
        return bool(encoded[0])
    if code in (6, 7, 8, 9, 17):
        return int.from_bytes(encoded, "big")
    raise DecodeError(f"unsupported ART key type {code} ({NAMES.get(code)})")


def encode_int64(value: int) -> bytes:
    return ((value & 0xFFFFFFFFFFFFFFFF) ^ (1 << 63)).to_bytes(8, "big")


def encode_int32(value: int) -> bytes:
    return ((value & 0xFFFFFFFF) ^ (1 << 31)).to_bytes(4, "big")


def encode_string(value: str) -> bytes:
    out = bytearray()
    for b in value.encode("utf-8"):
        if b <= 1:
            out.append(1)
        out.append(b)
    out.append(0)
    return bytes(out)


def encode_key(value, code: int) -> bytes:
    if code == 20:
        return encode_string(value)
    if code == 2:
        return encode_int64(value)
    if code == 3:
        return encode_int32(value)
    raise DecodeError(f"cannot encode key type {code}")


# ---------------------------------------------------------------------------
# Hash index decoder.
# ---------------------------------------------------------------------------

def decode_hash_index(data: bytes, buffer: bytes, key_code: int):
    if len(buffer) != 8:
        raise DecodeError(f"HASH storage info has {len(buffer)} bytes, expected 8")
    first_header = u32(buffer, 0)
    overflow_header = u32(buffer, 4)
    facts = {
        "form": "HASH",
        "firstHeaderPage": first_header,
        "overflowHeaderPage": overflow_header,
        "keyType": NAMES.get(key_code, f"P{key_code}"),
        "keyTypeCode": key_code,
        "headers": [],
        "diskArrayHeaderPages": [],
        "arrays": [],
        "entries": [],
        "validEntryCount": 0,
        "headerEntryCount": 0,
        "hasOverflowChain": False,
        "nonEmptySubIndices": 0,
        "empty": first_header == INVALID_PAGE_IDX,
    }
    if first_header == INVALID_PAGE_IDX:
        if overflow_header != INVALID_PAGE_IDX:
            raise DecodeError("empty HASH index carries an overflow header page")
        return facts
    width = key_width(key_code)
    if key_code == 20:
        facts["unsupported"] = (
            "native STRING hash indexes require the unestablished overflow-file layout")
        return facts
    entry_size = ((width + 7) // 8) * 8 + 8
    capacity = min((SLOT_BYTES - SLOT_HEADER_BYTES) // entry_size, FINGERPRINT_CAPACITY)
    stride = 1
    while stride < SLOT_HEADER_BYTES + capacity * entry_size:
        stride <<= 1
    elements_per_page = PAGE_SIZE // stride
    facts["entrySize"] = entry_size
    facts["slotCapacity"] = capacity
    facts["slotStride"] = stride
    facts["elementsPerPage"] = elements_per_page

    for sub in range(NUM_HASH_INDEXES):
        page = first_header + sub // INDEX_HEADERS_PER_PAGE
        off = page * PAGE_SIZE + (sub % INDEX_HEADERS_PER_PAGE) * 32
        h = {
            "subIndex": sub, "page": page, "offset": off,
            "nextSplitSlotId": u64(data, off),
            "numEntries": u64(data, off + 8),
            "firstFreeOverflowSlotId": u64(data, off + 16),
            "currentLevel": data[off + 24],
        }
        if h["currentLevel"] > 63:
            raise DecodeError(f"hash sub-index {sub} has impossible level {h['currentLevel']}")
        if h["nextSplitSlotId"] >= (1 << h["currentLevel"]):
            raise DecodeError(f"hash sub-index {sub} has impossible next split {h['nextSplitSlotId']}")
        facts["headers"].append(h)

    collection_page = first_header + 2
    seen = set()
    while collection_page != INVALID_PAGE_IDX:
        if collection_page == 0 or collection_page >= len(data) // PAGE_SIZE:
            raise DecodeError(f"disk-array header page {collection_page} leaves the file")
        if collection_page in seen:
            raise DecodeError(f"disk-array header page chain cycles at {collection_page}")
        seen.add(collection_page)
        count = u32(data, collection_page * PAGE_SIZE + DISK_ARRAY_HEADERS_PER_PAGE * 16 + 4)
        if count > DISK_ARRAY_HEADERS_PER_PAGE:
            raise DecodeError(f"disk-array header page {collection_page} holds {count} headers")
        for i in range(count):
            off = collection_page * PAGE_SIZE + i * 16
            num_elements = u64(data, off)
            first_pip = u32(data, off + 8)
            facts["arrays"].append({"arrayIndex": len(facts["arrays"]),
                                    "numElements": num_elements, "firstPipPageIdx": first_pip,
                                    "headerPage": collection_page, "headerOffset": off})
        facts["diskArrayHeaderPages"].append(collection_page)
        collection_page = u32(data, collection_page * PAGE_SIZE + DISK_ARRAY_HEADERS_PER_PAGE * 16)
    if len(facts["arrays"]) != NUM_HASH_INDEXES * 2:
        raise DecodeError(
            f"hash index exposes {len(facts['arrays'])} disk arrays, expected {NUM_HASH_INDEXES * 2}")

    for arr in facts["arrays"]:
        pips = []
        pages = []
        if arr["numElements"] > 0:
            pip = arr["firstPipPageIdx"]
            pip_seen = set()
            while pip != INVALID_PAGE_IDX:
                if pip == 0 or pip >= len(data) // PAGE_SIZE:
                    raise DecodeError(f"hash array {arr['arrayIndex']} PIP {pip} leaves the file")
                if pip in pip_seen:
                    raise DecodeError(f"hash array {arr['arrayIndex']} PIP chain cycles")
                pip_seen.add(pip)
                pips.append(pip)
                for i in range(NUM_PAGE_IDXS_PER_PIP):
                    page_idx = u32(data, pip * PAGE_SIZE + 4 + i * 4)
                    if page_idx != INVALID_PAGE_IDX:
                        if page_idx == 0 or page_idx >= len(data) // PAGE_SIZE:
                            raise DecodeError(
                                f"hash array {arr['arrayIndex']} page {page_idx} leaves the file")
                        pages.append(page_idx)
                pip = u32(data, pip * PAGE_SIZE)
        arr["pips"] = pips
        arr["pages"] = pages
        needed_pages = (arr["numElements"] + elements_per_page - 1) // elements_per_page
        if len(pages) < needed_pages:
            raise DecodeError(
                f"hash array {arr['arrayIndex']} holds {arr['numElements']} elements but only "
                f"{len(pages)} pages")

    total_valid = 0
    for arr in facts["arrays"]:
        if arr["numElements"] == 0:
            continue
        for slot_id in range(arr["numElements"]):
            page = arr["pages"][slot_id // elements_per_page]
            slot_off = page * PAGE_SIZE + (slot_id % elements_per_page) * stride
            validity = u32(data, slot_off + 20)
            next_ovf = u64(data, slot_off + 24)
            if validity & ~((1 << capacity) - 1):
                raise DecodeError(
                    f"hash array {arr['arrayIndex']} slot {slot_id} validity mask "
                    f"0x{validity:x} exceeds capacity {capacity}")
            slot = {"arrayIndex": arr["arrayIndex"], "slotId": slot_id, "page": page,
                    "offset": slot_off, "validityMask": validity,
                    "nextOvfSlotId": None if next_ovf == INVALID_OVF else next_ovf,
                    "entries": []}
            for e in range(capacity):
                if not (validity & (1 << e)):
                    continue
                entry_off = slot_off + SLOT_HEADER_BYTES + e * entry_size
                key = decode_hash_key(data, entry_off, key_code)
                value = u64(data, entry_off + ((width + 7) // 8) * 8)
                rec = {"key": key, "offset": value, "fingerprint": data[slot_off + e],
                       "entryIndex": e, "slotId": slot_id,
                       "arrayIndex": arr["arrayIndex"], "entryOffset": entry_off}
                slot["entries"].append(rec)
                facts["entries"].append(rec)
                total_valid += 1
            arr.setdefault("slots", []).append(slot)
    facts["validEntryCount"] = total_valid
    header_entries = sum(h["numEntries"] for h in facts["headers"])
    facts["headerEntryCount"] = header_entries
    facts["hasOverflowChain"] = any(
        slot["nextOvfSlotId"] is not None
        for arr in facts["arrays"] for slot in arr.get("slots", []))
    facts["nonEmptySubIndices"] = sum(1 for h in facts["headers"] if h["numEntries"] != 0)
    facts["entries"].sort(key=lambda r: (r["key"], r["offset"]))
    return facts


# ---------------------------------------------------------------------------
# ART decoder.
# ---------------------------------------------------------------------------

def read_varuint(buf: bytes, pos: int, end: int):
    value = 0
    shift = 0
    start = pos
    while True:
        if pos >= end:
            raise DecodeError(f"ART varuint at {start} leaves the tree")
        b = buf[pos]
        pos += 1
        value |= (b & 0x7F) << shift
        if not (b & 0x80):
            return value, pos
        shift += 7
        if shift > 63:
            raise DecodeError(f"ART varuint at {start} exceeds 64 bits")


ART_TREE_INFO_BYTES = 16


def decode_art_index(data: bytes, buffer: bytes, key_code: int):
    # v0.22.1 reads any other size as a Ladybug 0.17 entry list (art_index.cpp:305-372); that
    # legacy storage is unsupported, so it is refused before any entry is read.
    if len(buffer) != ART_TREE_INFO_BYTES:
        raise DecodeError(
            f"legacy ART entry-list storage info ({len(buffer)} bytes, not "
            f"{ART_TREE_INFO_BYTES}) is unsupported")
    start_page = u32(buffer, 0)
    num_pages = u32(buffer, 4)
    tree_size = u64(buffer, 8)
    facts = {"form": "ART", "startPageIdx": start_page, "numPages": num_pages,
             "treeSize": tree_size, "keyType": NAMES.get(key_code, f"P{key_code}"),
             "keyTypeCode": key_code, "nodes": [], "entries": [], "empty": tree_size == 0}
    if tree_size == 0:
        if start_page != INVALID_PAGE_IDX and num_pages != 0:
            raise DecodeError("empty ART tree declares pages")
        return facts
    if start_page == INVALID_PAGE_IDX or num_pages == 0:
        raise DecodeError("ART tree declares a size but no page range")
    if tree_size > num_pages * PAGE_SIZE:
        raise DecodeError(f"ART tree size {tree_size} exceeds {num_pages} pages")
    base = start_page * PAGE_SIZE
    if base + tree_size > len(data):
        raise DecodeError("ART tree leaves the file")
    tree = data[base:base + tree_size]
    nodes = []
    entries = []

    def parse_node(pos: int, end: int, path: bytes, depth: int):
        node_start = pos
        prefix_size_position = pos
        prefix_size, pos = read_varuint(tree, pos, end)
        if pos + prefix_size > end:
            raise DecodeError(f"ART prefix at {node_start} leaves the node")
        prefix = tree[pos:pos + prefix_size]
        pos += prefix_size
        key = path + prefix
        offset_count_position = pos
        offset_count, pos = read_varuint(tree, pos, end)
        offsets = []
        offset_positions = []
        for _ in range(offset_count):
            value_pos = pos
            value, pos = read_varuint(tree, pos, end)
            offsets.append(value)
            offset_positions.append({"nodeStart": node_start, "varintOffset": value_pos,
                                     "value": value})
        child_count, pos = read_varuint(tree, pos, end)
        if child_count > 256:
            raise DecodeError(f"ART node at {node_start} has {child_count} children")
        children = []
        edges = set()
        for _ in range(child_count):
            if pos >= end:
                raise DecodeError(f"ART child header at {pos} leaves the node")
            edge = tree[pos]
            pos += 1
            if edge in edges:
                raise DecodeError(f"ART node at {node_start} repeats edge {edge}")
            edges.add(edge)
            size_pos = pos
            child_size = u64(tree, pos)
            pos += 8
            if child_size < 3 or pos + child_size > end:
                raise DecodeError(
                    f"ART child edge {edge} at {pos} has impossible size {child_size}")
            child_end = pos + child_size
            child = parse_node(pos, child_end, key + bytes([edge]), depth + 1)
            if child["nodeStart"] + child["nodeSize"] != child_end:
                raise DecodeError(f"ART child edge {edge} size does not tile its subtree")
            pos = child_end
            children.append({"edge": edge, "childSize": child_size, "sizeVarintOffset": size_pos,
                             "nodeStart": child["nodeStart"]})
        node_size = pos - node_start
        node = {"nodeStart": node_start, "nodeSize": node_size, "prefixHex": key.hex(),
                "prefixSize": prefix_size, "prefixSizePosition": prefix_size_position,
                "offsetCount": offset_count, "offsetCountPosition": offset_count_position,
                "offsets": offsets, "offsetPositions": offset_positions,
                "childCount": child_count, "children": children, "depth": depth}
        nodes.append(node)
        if offsets:
            decoded = decode_art_key(key, key_code)
            for value, position in zip(offsets, offset_positions):
                entries.append({"key": decoded, "keyEncodedHex": key.hex(), "offset": value,
                                "nodeStart": node_start,
                                "offsetPosition": position["varintOffset"],
                                "offsetVarintValue": value})
        return node

    root = parse_node(0, tree_size, b"", 0)
    if root["nodeStart"] + root["nodeSize"] != tree_size:
        raise DecodeError(
            f"ART root consumes {root['nodeSize']} bytes, declared tree size {tree_size}")
    facts["nodes"] = nodes
    facts["entries"] = entries
    facts["entryCount"] = len(entries)
    facts["maxDepth"] = max((n["depth"] for n in nodes), default=0)
    facts["singleNode"] = len(nodes) == 1
    facts["multiNode"] = len(nodes) > 1
    facts["root"] = root
    facts["entries"].sort(key=lambda r: (bytes.fromhex(r["keyEncodedHex"]), r["offset"]))
    return facts


# ---------------------------------------------------------------------------
# Database report.
# ---------------------------------------------------------------------------

def decode_database(path: Path):
    data = path.read_bytes()
    header = read_header(data)
    if header["storageVersion"] != STORAGE_VERSION:
        raise DecodeError(
            f"storage version {header['storageVersion']}, expected {STORAGE_VERSION}")
    catalog, _ = read_catalog(data, header["catalog"][0], header["catalog"][1])
    metadata, _, metadata_consumed = read_metadata(
        data, header["metadata"][0], header["metadata"][1])
    table_names = {}
    for sname in ("tables", "internalTables"):
        for e in catalog[sname]["entries"]:
            if e["tag"] == 0:
                table_names[e["oid"]] = e["name"]
    catalog_indexes = catalog["indexes"]["entries"]
    indexes = []
    for tid, table in metadata.items():
        for decl in table["indexes"]:
            code = decl["keyTypeCodes"][0] if len(decl["keyTypeCodes"]) == 1 else None
            if decl["type"] == "HASH":
                content = decode_hash_index(data, decl["buffer"], code)
            elif decl["type"] == "ART":
                content = decode_art_index(data, decl["buffer"], code)
            else:
                content = {"form": "OPAQUE", "bytes": len(decl["buffer"])}
            indexes.append({
                "tableId": tid,
                "tableName": table_names.get(tid, f"table-{tid}"),
                "name": decl["name"],
                "type": decl["type"],
                "primary": decl["primary"],
                "builtin": decl["builtin"],
                "columnIds": decl["columnIds"],
                "keyTypeCodes": decl["keyTypeCodes"],
                "storageInfoSize": len(decl["buffer"]),
                "content": content,
            })
    return {
        "path": str(path),
        "fileSizeBytes": len(data),
        "filePageCount": len(data) // PAGE_SIZE,
        "header": header,
        "metadataConsumedBytes": metadata_consumed,
        "tables": {str(k): v for k, v in metadata.items()},
        "catalogIndexCount": len(catalog_indexes),
        "indexes": indexes,
    }


def range_entries(index, lower, upper, lower_inclusive, upper_inclusive):
    """Returns encoded-key ordered offsets between the encoded bounds (None = unbounded)."""
    out = []
    for entry in index["content"]["entries"]:
        key = bytes.fromhex(entry["keyEncodedHex"])
        if lower is not None and (key < lower or (key == lower and not lower_inclusive)):
            continue
        if upper is not None and (key > upper or (key == upper and not upper_inclusive)):
            continue
        out.append(entry["offset"])
    return out


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("database", type=Path)
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args(argv)
    try:
        report = decode_database(args.database)
    except (DecodeError, OSError) as failure:
        die(str(failure))
    if args.json:
        print(json.dumps(report, indent=2, sort_keys=True))
    else:
        print(f"{report['path']}: {len(report['indexes'])} indexes")
        for index in report["indexes"]:
            content = index["content"]
            form = content["form"]
            extra = ""
            if form == "HASH":
                extra = (f" headers={content['firstHeaderPage']} "
                         f"entries={content.get('validEntryCount', 0)} "
                         f"overflow={'yes' if content.get('hasOverflowChain') else 'no'}")
            elif form == "ART":
                extra = (f" pages={content['startPageIdx']}+{content['numPages']} "
                         f"size={content['treeSize']} entries={content.get('entryCount', 0)}")
            print(f"  {index['tableName']}.{index['name']} {index['type']} "
                  f"{content['keyType']}{extra}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
