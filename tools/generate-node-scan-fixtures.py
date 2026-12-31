#!/usr/bin/env python3
"""Generate the stage-07 node-scan fixtures and their compatibility manifest.

Stdlib-only. The databases are created by the released Ladybug v0.22.1 CLI oracle
recorded in .build-cache/oracle-v0.22.1/oracle-identity.json; the generator asserts
the oracle version, builds five databases under fixtures/native-v49/node-scan/
(scan-db, scan-multi-group-db, scan-deletes-db, scan-multi-segment-string-db,
scan-list-db, scan-struct-db, int-widths-db, floats-db, exact-db, temporal-db, interval-db, interval-empty-db,
constant-dictionary-db, deleted-prefix-db),
decodes their catalog and metadata sections with an embedded copy of the stage-06 reference decoder, captures expected
oracle query outputs read-only (CSV output mode), derives negative fixtures by
mutating copies of the database files at recorded byte offsets, and records
everything in fixtures/native-v49/node-scan/node-scan-manifest.json.

On-disk layout facts this generator relies on (verified against tag v0.22.1
sources and decoded fixtures): a checkpointed node table serializes one
ChunkedNodeGroup per node group whose columns hold the whole node group split
into per-column segments of at most MAX_SEGMENT_SIZE (2^18) bytes; the 2,048-row
chunked-group/vector granularity survives as the version-info vector size and the
scan morsel size, not as an on-disk grouping. Zero-page segments (CONSTANT main
chunks and STRING main chunks) record startPageIdx = 4294967295 (INVALID_PAGE_IDX).

Usage:
    python3 tools/generate-node-scan-fixtures.py           # (re)generate fixtures + manifest
    python3 tools/generate-node-scan-fixtures.py --check   # verify hashes + expected facts offline
    python3 tools/generate-node-scan-fixtures.py --database scan-multi-segment-string-db
                                                           # rebuild only that database
    python3 tools/generate-node-scan-fixtures.py --database scan-list-db
    python3 tools/generate-node-scan-fixtures.py --database int-widths-db
    python3 tools/generate-node-scan-fixtures.py --database floats-db
    python3 tools/generate-node-scan-fixtures.py --database exact-db
    python3 tools/generate-node-scan-fixtures.py --database temporal-db
    python3 tools/generate-node-scan-fixtures.py --database interval-db
    python3 tools/generate-node-scan-fixtures.py --database interval-empty-db
    python3 tools/generate-node-scan-fixtures.py --database constant-dictionary-db
    python3 tools/generate-node-scan-fixtures.py --database deleted-prefix-db
"""

from __future__ import annotations

import argparse
import copy
import csv
import hashlib
import io
import json
import math
import random
import re
import shutil
import struct
import subprocess
import sys
import tempfile
from datetime import date
from fractions import Fraction
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
ORACLE_DIR = REPO / ".build-cache/oracle-v0.22.1"
IDENTITY = ORACLE_DIR / "oracle-identity.json"
FIXTURE_ROOT = REPO / "fixtures/native-v49/node-scan"
MANIFEST = FIXTURE_ROOT / "node-scan-manifest.json"

PAGE_SIZE = 4096
MAGIC = b"LBUG"
STORAGE_VERSION = 49
TARGET_TAG = "v0.22.1"
TARGET_COMMIT = "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928"
ORACLE_VERSION = "Lbug 0.22.1"
VECTOR_CAPACITY = 2048
NODE_GROUP_SIZE = 131072
MAX_SEGMENT_SIZE = 262144
INVALID_PAGE_IDX = 0xFFFFFFFF
INVALID_TRANSACTION = 0xFFFFFFFFFFFFFFFF
EPOCH_ORDINAL = date(1970, 1, 1).toordinal()

CODEC_NAMES = {0: "UNCOMPRESSED", 1: "INTEGER_BITPACKING", 2: "BOOLEAN_BITPACKING",
               3: "CONSTANT", 4: "ALP"}
REQUIRED_CODECS = (0, 1, 2, 3)
INSERTION_STATUS = {0: "NO_INSERTED", 1: "CHECK_VERSION", 2: "ALWAYS_INSERTED"}
DELETION_STATUS = {0: "NO_DELETED", 1: "CHECK_VERSION"}

SCHEMA_ID = "ladybug4j.node-scan-fixture-manifest/1"

DB_NAMES = ("scan-db", "scan-multi-group-db", "scan-deletes-db")
SCAN_DB_ROWS = 10000
MULTI_GROUP_ROWS = NODE_GROUP_SIZE + 3072
MULTI_GROUP_SIZE_BUDGET_BYTES = 48 * 1024 * 1024
DELETES_DB_ROWS = 7000


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def die(message: str) -> None:
    print(f"error: {message}", file=sys.stderr)
    sys.exit(1)

# ---------------------------------------------------------------------------
# Embedded reference decoder (mirrors tools/catalog-reference-decoder.py and the embedded
# decoder in tools/generate-catalog-fixtures.py; the three agree, and the
# metadata layout was re-verified against tag v0.22.1 sources:
# ColumnChunkData::serialize writes LogicalType + ColumnChunkMetadata +
# enable_compression + has_null (+ NullChunkData, which serializes ONLY its
# ColumnChunkMetadata) + children; ChunkedNodeGroup::serialize writes chunks,
# startRowIdx, has_version_info, [VersionInfo].
# All positions are absolute indexes into the given buffer.
# ---------------------------------------------------------------------------

class R:
    def __init__(self, buf, base=0):
        self.b = buf; self.p = base; self.base = base
    def u8(self):
        v = self.b[self.p]; self.p += 1; return v
    def boolean(self):
        v = self.u8()
        assert v in (0, 1), f"bad bool {v} at {self.p-1}"
        return v == 1
    def u16(self):
        v = struct.unpack_from("<H", self.b, self.p)[0]; self.p += 2; return v
    def i16(self):
        v = struct.unpack_from("<h", self.b, self.p)[0]; self.p += 2; return v
    def u32(self):
        v = struct.unpack_from("<I", self.b, self.p)[0]; self.p += 4; return v
    def i32(self):
        v = struct.unpack_from("<i", self.b, self.p)[0]; self.p += 4; return v
    def u64(self):
        v = struct.unpack_from("<Q", self.b, self.p)[0]; self.p += 8; return v
    def i64(self):
        v = struct.unpack_from("<q", self.b, self.p)[0]; self.p += 8; return v
    def s(self):
        return self.sbytes().decode("utf-8")
    def sbytes(self):
        # std::string as u64 length + raw bytes; LIST partition keys are opaque binary.
        n = self.u64()
        assert self.p + n <= len(self.b), f"string length {n} at {self.p-8} leaves the buffer"
        v = bytes(self.b[self.p:self.p+n]); self.p += n
        return v
    def raw(self, n):
        v = self.b[self.p:self.p+n]; self.p += n; return v


LT = {0:"ANY",10:"NODE",11:"REL",12:"RECURSIVE_REL",13:"SERIAL",22:"BOOL",23:"INT64",24:"INT32",25:"INT16",
      26:"INT8",27:"UINT64",28:"UINT32",29:"UINT16",30:"UINT8",31:"INT128",32:"DOUBLE",33:"FLOAT",34:"DATE",
      35:"TIMESTAMP",36:"TIMESTAMP_SEC",37:"TIMESTAMP_MS",38:"TIMESTAMP_NS",39:"TIMESTAMP_TZ",40:"INTERVAL",41:"DECIMAL",42:"INTERNAL_ID",
      43:"UINT128",50:"STRING",51:"BLOB",52:"LIST",53:"ARRAY",54:"STRUCT",55:"MAP",56:"UNION",58:"POINTER",
      59:"UUID",60:"JSON"}
PH = {0:"ANY",1:"BOOL",2:"INT64",3:"INT32",4:"INT16",5:"INT8",6:"UINT64",7:"UINT32",8:"UINT16",9:"UINT8",
      10:"INT128",11:"DOUBLE",12:"FLOAT",13:"INTERVAL",14:"INTERNAL_ID",15:"ALPF",16:"ALPD",17:"UINT128",
      20:"STRING",21:"JSON",22:"LIST",23:"ARRAY",24:"STRUCT",25:"POINTER"}
EX = {0:"OR",1:"XOR",2:"AND",3:"NOT",10:"EQUALS",11:"NOT_EQUALS",12:"GT",13:"GTE",14:"LT",15:"LTE",
      50:"IS_NULL",51:"IS_NOT_NULL",60:"PROPERTY",70:"LITERAL",80:"STAR",90:"VARIABLE",100:"PARAMETER",
      110:"FUNCTION",130:"AGG_FUNCTION",190:"SUBQUERY",200:"CASE_ELSE",210:"GRAPH",220:"LAMBDA",255:"INVALID"}
TAGS = {0:"NODE_TABLE_ENTRY",2:"REL_GROUP_ENTRY",4:"FOREIGN_TABLE_ENTRY",10:"SCALAR_MACRO_ENTRY",
        20:"AGG_FUNCTION",21:"SCALAR_FUNCTION",22:"REWRITE_FUNCTION",23:"TABLE_FUNCTION",25:"COPY_FUNCTION",
        26:"STANDALONE_TABLE_FUNCTION",40:"SEQUENCE_ENTRY",41:"TYPE_ENTRY",42:"INDEX_ENTRY",50:"GRAPH_ENTRY",
        100:"DUMMY_ENTRY"}
SET_ORDER = ["tables", "sequences", "functions", "types", "indexes", "macros",
             "internalTables", "internalSequences", "internalFunctions", "graphs"]


def logical_type(r):
    l, p, c = r.u8(), r.u8(), r.u8()
    extra = None
    if c == 1:
        extra = ("UDT", r.s())
    elif p == 22:
        extra = ("LIST", logical_type(r))
    elif p == 23:
        extra = ("ARRAY", logical_type(r), r.u64())
    elif p == 24:
        n = r.u64()
        extra = ("STRUCT", [(r.s(), logical_type(r)) for _ in range(n)])
    elif l == 41:
        extra = ("DECIMAL", r.u32(), r.u32())
    return (LT.get(l, f"L{l}"), PH.get(p, f"P{p}"), c, extra)


def value(r):
    t = logical_type(r)
    isnull = r.boolean()
    nchild = r.u32()  # uint32_t childrenSize
    ph = t[1]
    payload = None
    if ph == "BOOL": payload = r.boolean()
    elif ph == "INT64": payload = r.i64()
    elif ph == "INT32": payload = r.i32()
    elif ph == "INT16": payload = struct.unpack("<h", r.raw(2))[0]
    elif ph == "INT8": payload = struct.unpack("<b", r.raw(1))[0]
    elif ph == "UINT64": payload = r.u64()
    elif ph == "UINT32": payload = r.u32()
    elif ph == "UINT16": payload = struct.unpack("<H", r.raw(2))[0]
    elif ph == "UINT8": payload = r.u8()
    elif ph == "DOUBLE": payload = struct.unpack("<d", r.raw(8))[0]
    elif ph == "FLOAT": payload = struct.unpack("<f", r.raw(4))[0]
    elif ph == "INT128": payload = int.from_bytes(r.raw(16), "little", signed=True)
    elif ph == "UINT128": payload = int.from_bytes(r.raw(16), "little")
    elif ph == "INTERVAL": payload = struct.unpack("<iiq", r.raw(16))
    elif ph in ("STRING", "JSON"): payload = r.s()
    elif ph in ("LIST", "ARRAY", "STRUCT"): payload = [value(r) for _ in range(nchild)]
    elif ph == "ANY":
        assert isnull, "ANY value must be null"
    else:
        raise AssertionError(f"unhandled physical {ph}")
    return (t, isnull, payload)


def parsed_expr(r):
    t = r.u8()
    alias = r.s(); raw = r.s()
    n = r.u64()
    children = [parsed_expr(r) for _ in range(n)]
    payload = None
    if t == 70: payload = value(r)
    elif t == 90: payload = r.s()
    elif t == 60: payload = r.s()
    elif t == 110:
        distinct = r.boolean(); fname = r.s()
        k = r.u64(); opts = [r.s() for _ in range(k)]
        payload = (distinct, fname, opts)
    elif t == 200:
        has_case = not r.boolean()
        case = parsed_expr(r) if has_case else None
        alts = [(parsed_expr(r), parsed_expr(r)) for _ in range(r.u64())]
        has_else = not r.boolean()
        els = parsed_expr(r) if has_else else None
        payload = (case, alts, els)
    else:
        raise AssertionError(f"unhandled expr type {t} ({EX.get(t)}) at {r.p}")
    return (EX.get(t, t), alias, raw, len(children), payload)


def prop_def(r):
    return (r.s(), logical_type(r), parsed_expr(r))


def prop_coll(r):
    nc = r.u32(); npd = r.u32()
    nd = r.u64()
    defs = {}
    for _ in range(nd):
        k = r.u32(); defs[k] = prop_def(r)
    ncid = r.u64()
    cols = {}
    for _ in range(ncid):
        k = r.u32(); cols[k] = r.u32()
    assert list(defs.keys()) == sorted(defs.keys()), "definitions not property-ID sorted"
    return (nc, npd, defs, cols)


# common::StorageFormat at v0.22.1 (src/include/common/enums/storage_format.h:9).
STORAGE_FORMATS = {0: "NONE", 1: "ICEBUG_DISK", 2: "LANCE"}


def storage_format(r):
    code = r.u8()
    assert code in STORAGE_FORMATS, \
        f"storage format code {code} at {r.p-1} is not a v0.22.1 StorageFormat"
    return code


def entry(r):
    tag = r.u8(); name = r.s(); oid = r.u64(); hp = r.boolean()
    payload = {}
    if tag in (0, 2):
        payload["comment"] = r.s()
        payload["props"] = prop_coll(r)
        if tag == 0:
            payload["pk"] = r.s()
            ns = r.u64()
            payload["sortedBy"] = [(r.s(), r.boolean()) for _ in range(ns)]
            payload["csr"] = r.boolean(); payload["csrEpoch"] = r.u64()
            payload["storage"] = r.s()
            payload["storageFormat"] = storage_format(r)
            part = r.boolean()
            if part:
                mth = r.u8(); cn = r.s(); cid = r.u32(); nparts = r.u64()
                kids = [r.u64() for _ in range(r.u64())]
                lkeys = [(r.sbytes(), r.u64()) for _ in range(r.u64())]
                payload["partition"] = (mth, cn, cid, nparts, kids, lkeys)
            pchild = r.boolean()
            if pchild:
                # v49: parentTableID, partitionIndex, then the child's copy of its parent's
                # encoded LIST key (node_table_catalog_entry.cpp:105-114 at v0.22.1).
                payload["partitionChild"] = (r.u64(), r.u64(), r.sbytes())
        else:
            sm = r.u8(); dm = r.u8(); sd = r.u8(); st = r.s()
            has_scan = r.boolean()
            infos = []
            for _ in range(r.u64()):
                s = r.u64(); d = r.u64(); o = r.u64(); sm2 = r.u8(); dm2 = r.u8()
                infos.append((s, d, o, sm2, dm2))
            payload["rel"] = (sm, dm, sd, st, has_scan, infos, storage_format(r), r.boolean(), r.u64())
    elif tag == 10:
        expr = parsed_expr(r)
        pos = [r.s() for _ in range(r.u64())]
        dargs = [(r.s(), parsed_expr(r)) for _ in range(r.u64())]
        payload["macro"] = (expr, pos, dargs)
    elif tag == 40:
        payload["seq"] = (r.u64(), r.i64(), r.i64(), r.i64(), r.i64(), r.i64(), r.boolean())
    elif tag == 41:
        payload["type"] = logical_type(r)
    elif tag == 42:
        itype = r.s(); tid = r.u64(); iname = r.s()
        pids = [r.u32() for _ in range(r.u64())]
        auxn = r.u64(); aux = r.raw(auxn)
        payload["index"] = (itype, tid, iname, pids, auxn)
    elif tag == 50:
        payload["graph"] = r.boolean()
    else:
        raise AssertionError(f"unexpected tag {tag} ({TAGS.get(tag)}) at {r.p-1}")
    return (TAGS.get(tag, tag), name, oid, hp, payload)


def read_catalog(data, start_page, num_pages):
    r = R(data, start_page * PAGE_SIZE)
    end = (start_page + num_pages) * PAGE_SIZE
    catalog = {}
    for sname in SET_ORDER:
        next_oid = r.u64()
        n = r.u64()
        entries = [entry(r) for _ in range(n)]
        catalog[sname] = (next_oid, entries)
    consumed = r.p - start_page * PAGE_SIZE
    pad = data[r.p:end]
    return catalog, consumed, pad


def compression_meta(r):
    mn = r.raw(16); mx = r.raw(16); alg = r.u8()
    extra = None
    if alg == 4:
        extra = (r.u8(), r.u8(), r.u32(), r.u32())
    children = [compression_meta(r) for _ in range(1 if alg == 4 else 0)]
    return (alg, extra, children, mn, mx)


def column_chunk_metadata(r):
    start = r.u32(); npages = r.u32(); numvals = r.u64()
    comp = compression_meta(r)
    return (start, npages, numvals, comp)


def column_chunk_data(r):
    t = logical_type(r)
    meta = column_chunk_metadata(r)
    encc = r.boolean()
    hasnull = r.boolean()
    # NullChunkData::serialize writes only the ColumnChunkMetadata (no
    # LogicalType, no enableCompression, no recursion); the reference decoder
    # reads it the same way.
    nullmeta = column_chunk_metadata(r) if hasnull else None
    sub = None
    if t[1] in ("STRING", "JSON"):
        idx = column_chunk_data(r)
        doff = column_chunk_data(r); ddata = column_chunk_data(r)
        sub = ("str", idx, doff, ddata)
    elif t[1] in ("LIST", "ARRAY"):
        sz = column_chunk_data(r); dch = column_chunk_data(r); off = column_chunk_data(r)
        sub = ("list", sz, dch, off)
    elif t[1] == "STRUCT":
        n = r.u64()
        sub = ("struct", [column_chunk_data(r) for _ in range(n)])
    return (t, meta, encc, nullmeta, sub)


def column_chunk(r):
    encc = r.boolean()
    n = r.u64()
    segs = [column_chunk_data(r) for _ in range(n)]
    return (encc, segs)


def version_info(r):
    n = r.u64()
    out = []
    for _ in range(n):
        has = r.boolean()
        if has:
            ins = r.u8(); dele = r.u8()
            if dele == 1:
                same = r.u64()
                if same == INVALID_TRANSACTION:
                    arr = struct.unpack_from("<2048Q", r.b, r.p)
                    r.raw(2048 * 8)
                    out.append({"ins": ins, "dele": dele, "same": same,
                                "array": arr})
                    continue
                out.append({"ins": ins, "dele": dele, "same": same, "array": None})
            else:
                out.append({"ins": ins, "dele": dele, "same": None, "array": None})
        else:
            out.append(None)
    return out


def chunked_body(r):
    n = r.u64()
    chunks = [column_chunk(r) for _ in range(n)]
    start = r.u64()
    hasv = r.boolean()
    v = version_info(r) if hasv else None
    return (chunks, start, v)


def node_group(r):
    idx = r.u64(); encc = r.boolean(); fmt = r.u8()
    has = r.boolean()
    body = None
    if has:
        if fmt == 1:
            offhdr = column_chunk(r); lenhdr = column_chunk(r)
            body = ("CSR", offhdr, lenhdr, chunked_body(r))
        else:
            body = chunked_body(r)
    return (idx, encc, fmt, body)


def column_stats(r):
    """ColumnStats at v0.22.1 (src/include/storage/stats/column_stats.h:46-90): bool hasHll
    [u8[64] registers], then bool hasMinMax [f64 min, f64 max]. Returns (hll, range) where
    range is (minBytes, maxBytes), the raw little-endian IEEE doubles."""
    hll = r.raw(64) if r.boolean() else None
    rng = None
    flag_off = r.p
    if r.boolean():
        lo = bytes(r.raw(8)); hi = bytes(r.raw(8))
        if struct.unpack("<d", lo)[0] > struct.unpack("<d", hi)[0]:
            raise AssertionError(f"inverted column range (min > max) at {flag_off + 1}")
        rng = (lo, hi)
    return (hll, rng)


def table_stats(r):
    card = r.u64()
    n = r.u64()
    cols = [column_stats(r) for _ in range(n)]
    return (card, cols)


def node_table(r):
    ngroups = r.u64()
    groups = [node_group(r) for _ in range(ngroups)]
    stats = table_stats(r)
    nidx = r.u64()
    idxs = []
    for _ in range(nidx):
        nm = r.s(); it = r.s(); tid = r.u64()
        cids = [r.u32() for _ in range(r.u64())]
        kdts = [r.u8() for _ in range(r.u64())]
        prim = r.boolean(); built = r.boolean()
        sz = r.u64(); buf = r.raw(sz)
        idxs.append((nm, it, tid, cids, kdts, prim, built, sz, buf))
    return (groups, stats, idxs)


def read_metadata(data, start_page, num_pages):
    r = R(data, start_page * PAGE_SIZE)
    end = (start_page + num_pages) * PAGE_SIZE
    num_node = r.u64()
    tables = {}
    for _ in range(num_node):
        tid = r.u64()
        tables[tid] = node_table(r)
    num_rel = r.u64()
    rels = []
    for _ in range(num_rel):
        gid = r.u64()
        ninner = r.u64()
        inners = []
        for _ in range(ninner):
            s = r.u64(); d = r.u64(); o = r.u64()
            sm = r.u8(); dm = r.u8()
            nextoff = r.u64()
            fwd = rel_direction(r)
            bwd = rel_direction(r)
            inners.append(((s, d, o, sm, dm), nextoff, fwd, bwd))
        rels.append((gid, inners))
    npm = r.u64()
    pm = [(r.u32(), r.u32()) for _ in range(npm)]
    consumed = r.p - start_page * PAGE_SIZE
    pad = data[r.p:end]
    return tables, rels, pm, consumed, pad


def rel_direction(r):
    ng = r.u64()
    groups = [node_group(r) for _ in range(ng)]
    stats = table_stats(r)
    return (ng, groups, stats)


def read_header(data):
    if data[:4] != MAGIC:
        die("database lacks the LBUG magic")
    sv = struct.unpack_from("<Q", data, 4)[0]
    cs, cn = struct.unpack_from("<II", data, 12)
    ms, mn = struct.unpack_from("<II", data, 20)
    hfv = data[44]
    # dataFileNumPages is a u32 at offset 45; bytes 49.. of page zero are stale
    # uninitialized bytes (reading them as u64 leaks heap garbage), so the u32
    # decode used by the committed stage-03/06 fixtures is authoritative.
    npages = struct.unpack_from("<I", data, 45)[0]
    return sv, (cs, cn), (ms, mn), hfv, npages


# ---------------------------------------------------------------------------
# Offset-aware metadata walker for node tables. Mirrors the decoder above and
# is cross-checked against it after walking; records the byte offsets needed to
# derive the negative fixtures.
# ---------------------------------------------------------------------------

def walk_compression_meta(r):
    mn_off = r.p; mn = r.raw(16)
    mx_off = r.p; mx = r.raw(16)
    alg_off = r.p; alg = r.u8()
    extra = None
    if alg == 4:
        extra = (r.u8(), r.u8(), r.u32(), r.u32())
    children = [walk_compression_meta(r) for _ in range(1 if alg == 4 else 0)]
    return {"alg": alg, "algOffset": alg_off, "min": mn, "minOffset": mn_off,
            "max": mx, "maxOffset": mx_off, "extra": extra, "children": children}


def walk_column_chunk_metadata(r):
    start_off = r.p; start = r.u32()
    npages_off = r.p; npages = r.u32()
    numvals_off = r.p; numvals = r.u64()
    comp = walk_compression_meta(r)
    return {"startPageIdx": start, "startPageIdxOffset": start_off,
            "numPages": npages, "numPagesOffset": npages_off,
            "numValues": numvals, "numValuesOffset": numvals_off,
            "comp": comp}


def walk_column_chunk_data(r):
    t_off = r.p
    t = logical_type(r)
    meta = walk_column_chunk_metadata(r)
    encc_off = r.p; encc = r.boolean()
    hasnull_off = r.p; hasnull = r.boolean()
    nullmeta = walk_column_chunk_metadata(r) if hasnull else None
    sub = None
    if t[1] in ("STRING", "JSON"):
        idx = walk_column_chunk_data(r)
        doff = walk_column_chunk_data(r); ddata = walk_column_chunk_data(r)
        sub = ("str", idx, doff, ddata)
    elif t[1] in ("LIST", "ARRAY"):
        sz = walk_column_chunk_data(r); dch = walk_column_chunk_data(r)
        off = walk_column_chunk_data(r)
        sub = ("list", sz, dch, off)
    elif t[1] == "STRUCT":
        n = r.u64()
        sub = ("struct", [walk_column_chunk_data(r) for _ in range(n)])
    return {"type": t, "typeOffset": t_off, "meta": meta,
            "enableCompression": encc, "enableCompressionOffset": encc_off,
            "hasNull": hasnull, "hasNullOffset": hasnull_off,
            "nullMeta": nullmeta, "sub": sub}


def walk_column_chunk(r):
    encc_off = r.p; encc = r.boolean()
    n_off = r.p; n = r.u64()
    segs = [walk_column_chunk_data(r) for _ in range(n)]
    return {"enableCompression": encc, "enableCompressionOffset": encc_off,
            "numSegments": n, "numSegmentsOffset": n_off, "segments": segs}


def walk_version_info(r):
    n_off = r.p; n = r.u64()
    entries = []
    for i in range(n):
        has_off = r.p; has = r.boolean()
        if has:
            ins_off = r.p; ins = r.u8()
            dele_off = r.p; dele = r.u8()
            e = {"vectorIdx": i, "hasOffset": has_off,
                 "insertionStatus": ins, "insertionStatusOffset": ins_off,
                 "deletionStatus": dele, "deletionStatusOffset": dele_off,
                 "sameDeletionVersion": None, "sameDeletionVersionOffset": None,
                 "deletedVersions": None, "deletedVersionsOffset": None}
            if dele == 1:
                same_off = r.p; same = r.u64()
                e["sameDeletionVersion"] = same
                e["sameDeletionVersionOffset"] = same_off
                if same == INVALID_TRANSACTION:
                    arr_off = r.p
                    arr = struct.unpack_from("<2048Q", r.b, r.p)
                    r.raw(2048 * 8)
                    e["deletedVersions"] = arr
                    e["deletedVersionsOffset"] = arr_off
            entries.append(e)
        else:
            entries.append({"vectorIdx": i, "hasOffset": has_off, "present": False})
    return {"numVectors": n, "numVectorsOffset": n_off, "entries": entries}


def walk_chunked_body(r):
    n_off = r.p; n = r.u64()
    chunks = [walk_column_chunk(r) for _ in range(n)]
    start_off = r.p; start = r.u64()
    hasv_off = r.p; hasv = r.boolean()
    v = walk_version_info(r) if hasv else None
    return {"numColumns": n, "numColumnsOffset": n_off, "chunks": chunks,
            "startRowIdx": start, "startRowIdxOffset": start_off,
            "hasVersionInfo": hasv, "hasVersionInfoOffset": hasv_off,
            "versionInfo": v}


def walk_node_group(r):
    idx_off = r.p; idx = r.u64()
    encc_off = r.p; encc = r.boolean()
    fmt_off = r.p; fmt = r.u8()
    has_off = r.p; has = r.boolean()
    body = None
    if has:
        if fmt == 1:
            raise AssertionError("CSR node groups are not expected in the node-scan fixtures")
        body = walk_chunked_body(r)
    return {"idx": idx, "idxOffset": idx_off, "enableCompression": encc,
            "enableCompressionOffset": encc_off, "format": fmt,
            "formatOffset": fmt_off, "hasData": has, "hasDataOffset": has_off,
            "body": body}


def walk_node_table(r):
    ng_off = r.p; ngroups = r.u64()
    groups = [walk_node_group(r) for _ in range(ngroups)]
    stats_off = r.p
    card = r.u64()
    n = r.u64()
    cols = [column_stats(r) for _ in range(n)]
    stats = {"cardinalityOffset": stats_off, "cardinality": card,
             "numColumnStats": n, "columnStats": cols}
    nidx_off = r.p; nidx = r.u64()
    idxs = []
    for _ in range(nidx):
        nm = r.s(); it = r.s(); tid = r.u64()
        cids = [r.u32() for _ in range(r.u64())]
        kdts = [r.u8() for _ in range(r.u64())]
        prim = r.boolean(); built = r.boolean()
        sz = r.u64(); buf = r.raw(sz)
        idxs.append({"name": nm, "type": it, "tableID": tid, "columnIDs": cids,
                     "keyDataTypes": kdts, "isPrimary": prim, "isBuilt": built,
                     "storageInfoSize": sz})
    return {"numNodeGroupsOffset": ng_off, "numNodeGroups": ngroups,
            "groups": groups, "stats": stats, "numIndexes": nidx,
            "indexInfos": idxs}


def walk_metadata_node_tables(data, num_pages):
    """Decode the metadata section of a database, recording byte offsets of its node tables;
    relationship groups (floats-db only) are read past without offsets. Returns
    (tables-by-id, pageManager, consumed)."""
    r = R(data, 0)
    num_node_off = r.p
    num_node = r.u64()
    tables = {}
    for _ in range(num_node):
        tid_off = r.p
        tid = r.u64()
        tables[tid] = walk_node_table(r)
        tables[tid]["tableIDOffset"] = tid_off
    num_rel = r.u64()
    for _ in range(num_rel):
        r.u64()
        for _ in range(r.u64()):
            r.u64(); r.u64(); r.u64(); r.u8(); r.u8(); r.u64()
            rel_direction(r)
            rel_direction(r)
    npm = r.u64()
    pm = [(r.u32(), r.u32()) for _ in range(npm)]
    consumed = r.p
    if consumed > num_pages * PAGE_SIZE:
        raise AssertionError("metadata offset walker consumed beyond the section range")
    return tables, pm, consumed, num_node_off


# ---------------------------------------------------------------------------
# Value-level reference decoding (enough of the stage-07 codec set to verify
# the fixtures offline: uncompressed, constant, integer bit-packing with frame
# of reference, boolean bit-packing, null side-chunks, string dictionaries).
# Layout facts follow tag v0.22.1 compression.cpp / column_chunk_data.cpp:
#   - per page, values-per-page = floor(PAGE_SIZE * 8 / bitWidth) for integer
#     bit-packing, PAGE_SIZE * 8 for boolean bit-packing, and
#     floor(PAGE_SIZE / valueWidth) for uncompressed; chunk boundaries restart
#     at each page;
#   - integer bit-packing packs 32-value chunks at the metadata bit width,
#     least-significant-bit first, with an optional frame-of-reference offset
#     and sign extension from the metadata (BitpackInfo);
#   - boolean bit-packing and null chunks store one bit per value,
#     least-significant-bit first; native null chunks use bit 1 = null and are
#     inverted into Arrow polarity (bit 1 = valid) at decode.
# ---------------------------------------------------------------------------

def bits_needed(value_: int) -> int:
    return value_.bit_length()


def bitunpack_packed(data: bytes, bit_offset: int, bit_width: int) -> int:
    v = 0
    for i in range(bit_width):
        byte = data[(bit_offset + i) >> 3]
        v |= ((byte >> ((bit_offset + i) & 7)) & 1) << i
    return v


def sign_extend(value_: int, bit_width: int) -> int:
    if bit_width == 0 or value_ < (1 << (bit_width - 1)):
        return value_
    return value_ - (1 << bit_width)


def packing_info(comp: dict, physical: str) -> dict:
    """Recompute BitpackInfo from CompressionMetadata min/max exactly like
    IntegerBitpacking<T>::getPackingInfo at tag v0.22.1."""
    signed = physical.startswith("INT")
    mn = decode_storage_value(comp["min"], physical, signed=signed)
    mx = decode_storage_value(comp["max"], physical, signed=signed)
    full = {"INT128": 128, "INT64": 64, "INT32": 32, "INT16": 16, "INT8": 8,
            "UINT64": 64, "UINT32": 32, "UINT16": 16, "UINT8": 8}.get(physical)
    if full is None:
        raise AssertionError(f"bitpacking not implemented here for {physical}")
    if physical == "INT128" and mn == -(1 << 127):
        # Native forces a raw full-width layout, which the metadata layer stores UNCOMPRESSED.
        return {"bitWidth": 128, "hasNegative": False, "offset": 0, "min": mn, "max": mx}
    # Native casts each difference and bound to the unsigned type U of the value width before
    # measuring it. (U)(min - max) is never small when min < max, so the all-negative
    # frame-of-reference branch is taken only for min == max; an all-negative range packs like a
    # mixed-sign one.
    mask = (1 << full) - 1
    has_negative = False
    offset = 0
    bit_width = 0
    if mn > 0 and mx > 0 and bits_needed((mx - mn) & mask) < bits_needed(mx & mask):
        offset = mn
        bit_width = bits_needed((mx - mn) & mask)
    elif mn < 0 and mx < 0 and bits_needed((mn - mx) & mask) < bits_needed(mx & mask):
        offset = mx
        bit_width = bits_needed((mn - mx) & mask) + 1
        has_negative = True
    elif mn < 0:
        bit_width = bits_needed(max(abs(mn), abs(mx))) + 1
        has_negative = True
    else:
        bit_width = bits_needed(max(abs(mn), abs(mx)))
        has_negative = False
    if physical == "INT128" and bit_width >= full:
        return {"bitWidth": 128, "hasNegative": False, "offset": 0, "min": mn, "max": mx}
    return {"bitWidth": bit_width, "hasNegative": has_negative, "offset": offset,
            "min": mn, "max": mx}


def decode_storage_value(raw16: bytes, physical: str, signed: bool = True):
    if physical == "INT128":
        return int.from_bytes(raw16[:16], "little", signed=True)
    if physical == "UINT128":
        return int.from_bytes(raw16[:16], "little", signed=False)
    if physical == "INT64":
        return struct.unpack_from("<q" if signed else "<Q", raw16, 0)[0]
    if physical == "INT32":
        return struct.unpack_from("<i" if signed else "<I", raw16, 0)[0]
    if physical == "UINT64":
        return struct.unpack_from("<Q", raw16, 0)[0]
    if physical == "UINT32":
        return struct.unpack_from("<I", raw16, 0)[0]
    if physical == "UINT16":
        return struct.unpack_from("<H", raw16, 0)[0]
    if physical == "UINT8":
        return raw16[0]
    if physical == "INT16":
        return struct.unpack_from("<h", raw16, 0)[0]
    if physical == "INT8":
        return struct.unpack_from("<b", raw16, 0)[0]
    if physical == "BOOL":
        return raw16[0]
    return None


def values_per_page(alg: int, physical: str, bit_width: int) -> int:
    if alg == 3:  # CONSTANT
        return 0
    if alg == 2:  # BOOLEAN_BITPACKING
        return PAGE_SIZE * 8
    if alg == 0:  # UNCOMPRESSED
        width = {"INT128": 128, "UINT128": 128, "INT64": 64, "INT32": 32, "INT16": 16,
                 "INT8": 8, "UINT64": 64, "UINT32": 32, "UINT16": 16, "UINT8": 8,
                 "BOOL": 8}[physical]
        return PAGE_SIZE // (width // 8)
    if alg == 1:  # INTEGER_BITPACKING
        if bit_width == 0:
            raise AssertionError("bit width 0 has unlimited values per page; "
                                 "such segments must carry 0 pages")
        return PAGE_SIZE * 8 // bit_width
    raise AssertionError(f"values-per-page not implemented for codec {alg}")


def decode_segment(seg: dict, db_bytes: bytes, physical: str):
    """Decode one ColumnChunkData segment's main values (not nulls)."""
    meta = seg["meta"]
    comp = meta["comp"]
    alg = comp["alg"]
    num_values = meta["numValues"]
    if alg == 3:
        v = decode_storage_value(comp["min"], physical, signed=(physical != "BOOL"))
        return [v] * num_values
    if meta["startPageIdx"] == INVALID_PAGE_IDX:
        if num_values == 0:
            return []
        raise AssertionError(f"segment declares {num_values} values but no pages")
    if alg == 0 and physical in ("INT128", "UINT128"):
        per_page = values_per_page(0, physical, 0)
        out = []
        for p in range(meta["numPages"]):
            base = (meta["startPageIdx"] + p) * PAGE_SIZE
            take = min(per_page, num_values - p * per_page)
            out.extend(decode_storage_value(db_bytes[base + 16 * i:base + 16 * i + 16], physical)
                       for i in range(take))
        return out
    if alg == 0:
        width = {"INT64": 8, "INT32": 4, "INT16": 2, "INT8": 1,
                 "UINT64": 8, "UINT32": 4, "UINT16": 2, "UINT8": 1, "BOOL": 1}[physical]
        fmt = {"INT64": "q", "INT32": "i", "INT16": "h", "INT8": "b",
               "UINT64": "Q", "UINT32": "I", "UINT16": "H", "UINT8": "B",
               "BOOL": "B"}[physical]
        per_page = values_per_page(0, physical, 0)
        out = []
        for p in range(meta["numPages"]):
            base = (meta["startPageIdx"] + p) * PAGE_SIZE
            page = db_bytes[base:base + PAGE_SIZE]
            take = min(per_page, num_values - p * per_page)
            out.extend(struct.unpack_from(f"<{take}{fmt}", page, 0))
        return out
    if alg == 2:
        per_page = PAGE_SIZE * 8
        out = []
        for p in range(meta["numPages"]):
            base = (meta["startPageIdx"] + p) * PAGE_SIZE
            page = db_bytes[base:base + PAGE_SIZE]
            take = min(per_page, num_values - p * per_page)
            for i in range(take):
                out.append((page[i >> 3] >> (i & 7)) & 1)
        return out
    if alg == 2 and width == 1:
        # BOOLEAN_BITPACKING: one bit per value, LSB first within each page.
        per_page = PAGE_SIZE * 8
        page = meta["startPageIdx"] + index // per_page
        bit = index % per_page
        off = page * PAGE_SIZE + (bit >> 3)
        mask = 1 << (bit & 7)
        orig = db_bytes[off:off + 1]
        new = (orig[0] | mask) if new_value else (orig[0] & ~mask)
        return off, orig, bytes([new])
    if alg == 1:
        info = packing_info(comp, physical)
        bw = info["bitWidth"]
        per_page = PAGE_SIZE * 8 // bw
        out = []
        for p in range(meta["numPages"]):
            base = (meta["startPageIdx"] + p) * PAGE_SIZE
            page = db_bytes[base:base + PAGE_SIZE]
            take = min(per_page, num_values - p * per_page)
            full_chunks = take // 32
            for c in range(full_chunks):
                chunk_base = c * 32 * bw // 8
                for j in range(32):
                    v = bitunpack_packed(page, chunk_base * 8 + j * bw, bw)
                    if info["hasNegative"]:
                        v = sign_extend(v, bw)
                    out.append(v + info["offset"])
            rem = take - full_chunks * 32
            if rem:
                chunk_base = full_chunks * 32 * bw // 8
                for j in range(rem):
                    v = bitunpack_packed(page, chunk_base * 8 + j * bw, bw)
                    if info["hasNegative"]:
                        v = sign_extend(v, bw)
                    out.append(v + info["offset"])
        if physical in ("INT128", "INT64", "INT32", "INT16", "INT8"):
            # The offset is added with wrap-around in the value width.
            bits = {"INT128": 128, "INT64": 64, "INT32": 32, "INT16": 16, "INT8": 8}[physical]
            out = [v & ((1 << bits) - 1) for v in out]
            half = 1 << (bits - 1)
            out = [(v - (1 << bits) if v >= half else v) for v in out]
        return out
    raise AssertionError(f"codec {alg} ({CODEC_NAMES.get(alg)}) cannot be decoded here")


def decode_null_chunk(seg: dict, db_bytes: bytes):
    """Decode a segment's null side-chunk; returns a list of bools (True =
    null, native polarity)."""
    nullmeta = seg["nullMeta"]
    if nullmeta is None:
        return [False]
    num_values = nullmeta["numValues"]
    alg = nullmeta["comp"]["alg"]
    if alg == 3:
        v = nullmeta["comp"]["min"][0]
        return [bool(v)] * num_values
    bits = decode_segment({"meta": nullmeta, "nullMeta": None,
                           "sub": None, "type": ("BOOL", "BOOL", 0, None)},
                          db_bytes, "BOOL")
    return [bool(b) for b in bits]


def decode_string_dictionary(seg: dict, db_bytes: bytes):
    """Decode a STRING segment into (bytes-per-row list, offsets, data)."""
    kind, idx_seg, off_seg, data_seg = seg["sub"]
    assert kind == "str"
    idxs = decode_segment(idx_seg, db_bytes, "UINT32")
    offsets = decode_segment(off_seg, db_bytes, "UINT64")
    dmeta = data_seg["meta"]
    if dmeta["comp"]["alg"] == 3 and dmeta["numPages"] == 0:
        # All data bytes equal: native writes CONSTANT without pages (column_chunk_metadata.cpp:61).
        data = bytearray(dmeta["comp"]["min"][:1] * dmeta["numValues"])
    elif dmeta["comp"]["alg"] != 0:
        raise AssertionError("string dictionary data is expected to be UNCOMPRESSED, or CONSTANT "
                             "without pages")
    else:
        data = bytearray()
    per_page = PAGE_SIZE
    total = dmeta["numValues"]
    for p in range(dmeta["numPages"] if dmeta["comp"]["alg"] == 0 else 0):
        base = (dmeta["startPageIdx"] + p) * PAGE_SIZE
        take = min(per_page, total - p * per_page)
        data.extend(db_bytes[base:base + take])
    rows = []
    for i, di in enumerate(idxs):
        start = offsets[di]
        end = offsets[di + 1] if di + 1 < len(offsets) else len(data)
        rows.append(bytes(data[start:end]))
    return rows, offsets, bytes(data)


def validate_dictionary_offsets(offsets, data_len: int):
    """Native dictionary-offset validation: offsets must start at 0, never
    decrease (equal neighbours are empty-string entries), and stay within the
    dictionary data buffer."""
    if not offsets:
        return
    if offsets[0] != 0:
        raise AssertionError(f"dictionary offsets must start at 0, got {offsets[0]}")
    prev = offsets[0]
    for o in offsets[1:]:
        if o < prev:
            raise AssertionError(f"dictionary offsets not monotonic: {prev} -> {o}")
        prev = o
    if prev > data_len:
        raise AssertionError(f"dictionary offset {prev} exceeds data buffer {data_len}")


# ---------------------------------------------------------------------------
# Oracle driver (adapted from tools/generate-catalog-fixtures.py)
# ---------------------------------------------------------------------------

ANSI_RE = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")


def oracle_binary() -> Path:
    identity = json.loads(IDENTITY.read_text())
    binary = REPO / identity["binaryPath"]
    if not binary.is_file():
        die(f"oracle binary missing: {binary}")
    return binary


def load_identity() -> dict:
    if not IDENTITY.is_file():
        die(f"missing oracle identity record: {IDENTITY}")
    return json.loads(IDENTITY.read_text())


def verify_oracle(binary: Path) -> dict:
    """Assert the oracle identity before generating anything."""
    identity = load_identity()
    target = identity["target"]
    if target["tag"] != TARGET_TAG or target["expectedStorageVersion"] != STORAGE_VERSION:
        die(f"oracle identity names an unexpected target: {target}")
    tarball = ORACLE_DIR / Path(identity["assetUrl"]).name
    if tarball.is_file() and sha256_bytes(tarball.read_bytes()) != identity["assetSha256"]:
        die(f"release asset hash mismatch: {tarball}")
    reported = subprocess.run([str(binary), "--version"], capture_output=True, text=True, timeout=60)
    first = (reported.stdout + reported.stderr).strip().splitlines()[0]
    if first != ORACLE_VERSION:
        die(f"oracle binary reports {first!r}, expected exactly {ORACLE_VERSION!r}")
    return identity


def target_commit() -> str:
    r = subprocess.run(["git", "-C", str(REPO / "ladybug"), "rev-parse", "v0.22.1^{commit}"],
                       capture_output=True, text=True, timeout=60)
    if r.returncode != 0:
        die(f"cannot resolve ladybug v0.22.1 commit: {r.stderr.strip()}")
    commit = r.stdout.strip()
    if commit != TARGET_COMMIT:
        die(f"ladybug v0.22.1 points at {commit}, expected {TARGET_COMMIT}")
    return commit


def run_lbug_stdin(binary: Path, db_path: Path, statements: str, history_dir: Path,
                   timeout: int = 300, read_only: bool = False, no_progress: bool = True):
    """Drive the CLI over stdin (results echo to stdout); returns (rc, output)."""
    args = [str(binary), str(db_path)]
    if read_only:
        args.append("-r")
    if no_progress:
        args.append("-b")
    args += ["-p", str(history_dir)]
    try:
        r = subprocess.run(args, input=statements, capture_output=True, text=True,
                           timeout=timeout)
    except subprocess.TimeoutExpired:
        return None, ""
    return r.returncode, r.stdout + r.stderr


def run_lbug_script(binary: Path, db_path: Path, script: str, history_dir: Path,
                    tmp_dir: Path, name: str, timeout: int = 900):
    """Run a build script through -i (the documented scripted mode; long stdin
    lines are dropped unreliably by the shell's input handling, so builds use
    script files). Returns the combined output; dies on failure."""
    script_file = tmp_dir / f"script-{name}.txt"
    script_file.write_text(script)
    args = [str(binary), str(db_path), "-i", str(script_file), "-p", str(history_dir)]
    try:
        r = subprocess.run(args, capture_output=True, text=True, timeout=timeout,
                           stdin=subprocess.DEVNULL)
    except subprocess.TimeoutExpired:
        die(f"{db_path.name}: build script {name} timed out after {timeout}s")
    out = r.stdout + r.stderr
    if r.returncode != 0:
        die(f"{db_path.name}: build script {name} failed rc={r.returncode}: "
            f"{normalize_output(out, db_path)[:400]}")
    if "Error" in out:
        die(f"{db_path.name}: build script {name} reported an error: "
            f"{normalize_output(out, db_path)[:400]}")
    return out


def assert_clean_close(db_path: Path) -> None:
    leftovers = sorted(p.name for p in db_path.parent.glob(db_path.name + ".*"))
    if leftovers:
        die(f"{db_path.name}: leftover artifacts after clean close: {leftovers}")


def normalize_output(text: str, db_path: Path) -> str:
    """Strip ANSI escapes, progress redraws, banner and timing noise so captured
    oracle output is deterministic for a given database."""
    text = text.replace("\r\n", "\n")
    text = ANSI_RE.sub("", text)
    kept = []
    for raw_line in text.split("\n"):
        for line in raw_line.split("\r"):
            if not line.strip():
                continue
            if "Current Pipeline Progress" in line or "Pipelines Finished" in line:
                continue
            if line.startswith("Opening the database at path:"):
                continue
            if line.startswith('Enter ":help" for usage hints.'):
                continue
            if line.startswith("Time: "):
                kept.append("Time: <nondeterministic timings stripped>")
                continue
            if line.startswith("-- Processing:"):
                continue
            kept.append(line.replace(str(db_path), "<db>"))
    out = []
    for line in kept:
        if line == "" and (not out or out[-1] == ""):
            continue
        out.append(line)
    return "\n".join(out).strip() + "\n"


def oracle_observation(rc, output: str, db_path: Path) -> dict:
    """One-line normalized evidence about an oracle run on a mutated database copy."""
    if rc is None:
        return {"exitCode": None, "observation": "TIMEOUT"}
    diag = None
    for line in output.splitlines():
        clean = ANSI_RE.sub("", line).strip()
        if clean.startswith(("Error:", "Runtime exception:", "Assertion failed")):
            diag = clean.replace(str(db_path), "<db>")
            break
    if diag:
        return {"exitCode": rc, "observation": diag}
    if rc == 0:
        tuples = [line.strip() for line in output.splitlines()
                  if re.fullmatch(r"\(\d+ tuples\)", ANSI_RE.sub("", line).strip())]
        detail = f" ({tuples[-1]})" if tuples else ""
        return {"exitCode": 0,
                "observation": f"opened successfully; query executed{detail}"}
    return {"exitCode": rc, "observation": f"exit {rc} with no diagnostic line"}


# ---------------------------------------------------------------------------
# Fixture data patterns. Chosen (and verified after generation against the
# decoded metadata) so that every required codec appears as the main-chunk
# codec of at least one column:
#   id -> INTEGER_BITPACKING (no nulls; primary key)
#   i  -> INTEGER_BITPACKING with nulls
#   w  -> UNCOMPRESSED with nulls (full-range int64 values make the FoR bit
#         width reach 64, which the native analyzer turns into UNCOMPRESSED)
#   b  -> BOOLEAN_BITPACKING with nulls
#   k  -> CONSTANT with nulls (single repeated value; native ConstantAnalysis
#         sees the repeated value in every slot including null slots)
#   s  -> STRING dictionary whose data spans ~90 pages per node group
#   d  -> DATE (physical INT32) INTEGER_BITPACKING with nulls
# ---------------------------------------------------------------------------

PERSON_PROPS = [("id", "INT64"), ("i", "INT64"), ("w", "INT64"), ("b", "BOOL"),
                ("k", "INT64"), ("s", "STRING"), ("d", "DATE")]


def person_rows(count: int):
    """Deterministic row tuples for the person table: (id, i, w, b, k, s, d);
    None marks a NULL."""
    for r in range(count):
        i = None if r % 23 == 11 else (r * 7) % 1000
        w = None if r % 29 == 3 else ((r * 2654435761) % (1 << 64)) - (1 << 63)
        b = True if r % 3 == 0 else (False if r % 3 == 1 else None)
        k = 42 if r % 10 != 9 else None
        s = None if r % 25 == 7 else ("value-%05d-" % r) + "x" * 24
        d = None if r % 17 == 5 else date(2050 + (r % 50), (r % 12) + 1, (r % 28) + 1)
        yield (r, i, w, b, k, s, d)


def person_literal(row) -> str:
    rid, i, w, b, k, s, d = row
    def num(v):
        return "NULL" if v is None else str(v)
    def bool_(v):
        return "NULL" if v is None else ("true" if v else "false")
    def str_(v):
        return "NULL" if v is None else "'" + v + "'"
    def date_(v):
        return "NULL" if v is None else f"date('{v.isoformat()}')"
    return (f"(:person {{id: {rid}, i: {num(i)}, w: {num(w)}, b: {bool_(b)}, "
            f"k: {num(k)}, s: {str_(s)}, d: {date_(d)}}})")


def build_scan_db(binary: Path, db_path: Path, history_dir: Path, tmp_dir: Path) -> list:
    """Two node tables: person (10,000 rows, all required codecs) and tag
    (3 rows, one NULL string). Returns the session descriptions."""
    sessions = []
    lines = ["CREATE NODE TABLE person(" +
             ", ".join(f"{n} {t}" for n, t in PERSON_PROPS) + ", PRIMARY KEY(id));"]
    rows = list(person_rows(SCAN_DB_ROWS))
    batch = 250
    for start in range(0, len(rows), batch):
        lines.append("CREATE " + ", ".join(person_literal(r) for r in rows[start:start + batch]) + ";")
    sessions.append(("create-person-and-load", "\n".join(lines)))
    tag_lines = ["CREATE NODE TABLE tag(id INT64 PRIMARY KEY, name STRING);",
                 "CREATE (:tag {id: 0, name: 'red'});",
                 "CREATE (:tag {id: 1, name: 'green'});",
                 "CREATE (:tag {id: 2, name: NULL});"]
    sessions.append(("create-tag-and-load", "\n".join(tag_lines)))
    for name, script in sessions:
        run_lbug_script(binary, db_path, script + "\nCHECKPOINT;\n:quit\n",
                        history_dir, tmp_dir, name)
    assert_clean_close(db_path)
    return [{"name": n, "statements": s.count(";")} for n, s in sessions]


def build_multi_group_db(binary: Path, db_path: Path, history_dir: Path,
                         tmp_dir: Path) -> dict:
    """One minimal table with just over NODE_GROUP_SIZE rows so two node groups
    exist (the second with 3,072 rows = 2,048 + 1,024). CSV COPY keeps the
    build bounded; the manifest records the measured size against the budget."""
    csv_path = tmp_dir / "big.csv"
    with csv_path.open("w") as f:
        for r in range(MULTI_GROUP_ROWS):
            f.write(f"{r},{(r * 31) % 1000003}\n")
    script = ("CREATE NODE TABLE big(id INT64 PRIMARY KEY, v INT64);\n"
              f"COPY big FROM '{csv_path}';")
    run_lbug_script(binary, db_path, script + "\nCHECKPOINT;\n:quit\n",
                    history_dir, tmp_dir, "create-big-and-copy")
    assert_clean_close(db_path)
    return {"rows": MULTI_GROUP_ROWS, "csvColumns": ["id", "v"],
            "rowPattern": "id = row index; v = (id * 31) % 1000003"}


DELETES_SESSION_A = [(10, 20), (100, 105), (4086, 4096), (5000, 5032)]
DELETES_SESSION_B = [(105, 109), (2100, 2156), (5980, 6000)]


def deletes_script(ranges) -> str:
    conds = " OR ".join(f"(n.id >= {a} AND n.id < {b})" for a, b in ranges)
    return f"MATCH (n:dl) WHERE {conds} DELETE n;"


def build_deletes_db(binary: Path, db_path: Path, history_dir: Path, tmp_dir: Path) -> list:
    """7,000 rows -> four version vectors (2,048 rows each, last partial).
    Deletes are checkpointed from two separate transactions so the vector
    version info covers: interior deletions, tail deletions, one vector with a
    per-slot deletedVersions array (deletions from both transactions), two
    vectors with a single sameDeletionVersion each (different transactions),
    and one fully untracked vector."""
    sessions = []
    lines = ["CREATE NODE TABLE dl(id INT64 PRIMARY KEY, v INT64);"]
    batch = 500
    for start in range(0, DELETES_DB_ROWS, batch):
        parts = [f"(:dl {{id: {r}, v: {r * 2}}})"
                 for r in range(start, min(start + batch, DELETES_DB_ROWS))]
        lines.append("CREATE " + ", ".join(parts) + ";")
    sessions.append(("create-dl-and-load", "\n".join(lines)))
    sessions.append(("delete-batch-a", deletes_script(DELETES_SESSION_A)))
    sessions.append(("delete-batch-b", deletes_script(DELETES_SESSION_B)))
    for name, script in sessions:
        run_lbug_script(binary, db_path, script + "\nCHECKPOINT;\n:quit\n",
                        history_dir, tmp_dir, name)
    assert_clean_close(db_path)
    return [{"name": n, "statements": s.count(";")} for n, s in sessions]


def deleted_ids() -> set:
    out = set()
    for a, b in DELETES_SESSION_A + DELETES_SESSION_B:
        out.update(range(a, b))
    return out


# ---------------------------------------------------------------------------
# Header/metadata parsing helpers and expected-fact computation
# ---------------------------------------------------------------------------

def parse_db_header(db_bytes: bytes, name: str) -> dict:
    sv, (cs, cn), (ms, mn), hfv, npages = read_header(db_bytes)
    if sv != STORAGE_VERSION:
        die(f"{name}: storage version {sv}, expected {STORAGE_VERSION}")
    pages = len(db_bytes) // PAGE_SIZE
    if len(db_bytes) % PAGE_SIZE != 0:
        die(f"{name}: file size {len(db_bytes)} is not a multiple of {PAGE_SIZE}")
    if npages > pages:
        die(f"{name}: dataFileNumPages {npages} exceeds the {pages}-page file")
    for label, start, num in (("catalog", cs, cn), ("metadata", ms, mn)):
        if start + num > npages:
            die(f"{name}: {label} range [{start}, {start + num}) leaves the valid "
                f"{npages}-page range")
    if not (cs + cn <= ms or ms + mn <= cs):
        die(f"{name}: catalog and metadata ranges overlap")
    return {"storageVersion": sv, "catalogStart": cs, "catalogNumPages": cn,
            "metadataStart": ms, "metadataNumPages": mn,
            "databaseId": db_bytes[28:44].hex(),
            "headerFormatVersion": hfv,
            "dataFileNumPages": npages, "fileSize": len(db_bytes),
            "filePages": pages,
            "dataFileNumPagesField": "u32 at offset 45; page-zero bytes 49+ are stale "
                                     "uninitialized bytes and must not be decoded"}


def section_slice(db_bytes: bytes, header: dict, section: str) -> bytes:
    if section == "catalog":
        start, num = header["catalogStart"], header["catalogNumPages"]
    else:
        start, num = header["metadataStart"], header["metadataNumPages"]
    return db_bytes[start * PAGE_SIZE:(start + num) * PAGE_SIZE]


def decode_database(db_bytes: bytes, name: str) -> dict:
    """Decode catalog + metadata of a (shipped) database file into the raw
    decoder structures plus the offset-aware node-table walker."""
    header = parse_db_header(db_bytes, name)
    cat_bin = section_slice(db_bytes, header, "catalog")
    met_bin = section_slice(db_bytes, header, "metadata")
    catalog, consumed_c, pad_c = read_catalog(cat_bin, 0, len(cat_bin) // PAGE_SIZE)
    tables, rels, pm, consumed_m, pad_m = read_metadata(met_bin, 0, len(met_bin) // PAGE_SIZE)
    wtables, wpm, consumed_w, _ = walk_metadata_node_tables(met_bin, header["metadataNumPages"])
    if wpm != pm:
        die(f"{name}: offset walker disagrees with the decoder on the page manager")
    if sorted(wtables) != sorted(tables):
        die(f"{name}: offset walker disagrees with the decoder on table ids")
    return {"header": header, "catalog": catalog, "tables": tables,
            "walker": wtables, "consumed": {"catalog": consumed_c, "metadata": consumed_m},
            "paddingNonZero": {"catalog": sum(1 for b in pad_c if b),
                               "metadata": sum(1 for b in pad_m if b)}}


# Logical types whose persisted v49 range a decoded column can confirm exactly: native
# ColumnStats::updateMinMax widens INT64 to double and stores DATE as days (column_stats.cpp at
# v0.22.1); the decoded values cover every physically stored row, deleted rows included, and
# native statistics are not shrunk by deletes.
RANGE_CHECKED_TYPES = ("INT64", "DATE")


def double_bits_hex(raw8: bytes) -> str:
    """IEEE-754 bit pattern of a little-endian f64 as 16 hex digits, most significant first
    (the value of Double.doubleToRawLongBits printed as unsigned hex)."""
    return f"{struct.unpack('<Q', raw8)[0]:016x}"


def column_stats_facts(name: str, props: list, column_stats: list, groups) -> list:
    """Per-column v49 ColumnStats: HLL presence and the persisted range as raw IEEE bits.
    With decoded groups, an INT64 or DATE range must equal the decoded non-null min and max."""
    if len(column_stats) != len(props):
        die(f"{name}: {len(column_stats)} column stats for {len(props)} columns")
    rows = []
    for prop, (hll, rng) in zip(props, column_stats):
        row = {"columnID": prop["columnID"], "name": prop["name"],
               "logicalType": prop["logicalType"], "hasHll": hll is not None, "range": None}
        if rng is not None:
            lo, hi = rng
            row["range"] = {"minBits": double_bits_hex(lo), "maxBits": double_bits_hex(hi)}
            # JSON has no NaN or infinity; the bits alone record a non-finite bound.
            for key, raw in (("min", lo), ("max", hi)):
                if math.isfinite(struct.unpack("<d", raw)[0]):
                    row["range"][key] = struct.unpack("<d", raw)[0]
        if groups is not None and prop["logicalType"] in RANGE_CHECKED_TYPES:
            cols = [g["columns"][prop["columnID"]] for g in groups]
            lows = [c["decodedMin"] for c in cols if "decodedMin" in c]
            highs = [c["decodedMax"] for c in cols if "decodedMax" in c]
            want = (float(min(lows)), float(max(highs))) if lows else None
            got = None if row["range"] is None else (row["range"]["min"], row["range"]["max"])
            if want != got:
                die(f"{name}.{prop['name']}: persisted range {got} disagrees with the decoded "
                    f"values {want}")
            row["rangeMatchesDecodedValues"] = True
        rows.append(row)
    return rows


def table_facts(decoded: dict, db_bytes: bytes, verify_values: bool = True) -> dict:
    """Summarize every node table: properties, per-node-group segments with
    codecs/min/max, decoded null counts, and version info."""
    catalog = decoded["catalog"]
    node_entries = {e[2]: e for e in catalog["tables"][1] if e[0] == "NODE_TABLE_ENTRY"}
    out = {}
    for tid, wtable in sorted(decoded["walker"].items()):
        entry = node_entries.get(tid)
        if entry is None:
            die(f"metadata table {tid} has no catalog entry")
        name = entry[1]
        nc, npd, defs, cols = entry[4]["props"]
        props = []
        for cid in sorted(cols):
            pid = cols[cid]
            props.append({"columnID": cid, "propertyID": pid,
                          "name": defs[pid][0],
                          "logicalType": defs[pid][1][0],
                          "physicalType": defs[pid][1][1]})
        groups = []
        for gi, wgroup in enumerate(wtable["groups"]):
            body = wgroup["body"]
            if wgroup["format"] != 0 or body is None:
                die(f"{name}: node group {gi} is not a plain checkpointed group")
            columns = []
            group_rows = None
            for ci, wcol in enumerate(body["chunks"]):
                if ci >= len(props):
                    die(f"{name}: node group {gi} has more columns than properties")
                prop = props[ci]
                segs = []
                values = None
                nulls = None
                for si, wseg in enumerate(wcol["segments"]):
                    seg = {
                        "segmentIndex": si,
                        "startPageIdx": wseg["meta"]["startPageIdx"],
                        "numPages": wseg["meta"]["numPages"],
                        "numValues": wseg["meta"]["numValues"],
                        "codec": wseg["meta"]["comp"]["alg"],
                        "codecName": CODEC_NAMES.get(wseg["meta"]["comp"]["alg"],
                                                     f"UNKNOWN({wseg['meta']['comp']['alg']})"),
                        "minHex": wseg["meta"]["comp"]["min"].hex(),
                        "maxHex": wseg["meta"]["comp"]["max"].hex(),
                    }
                    physical = prop["physicalType"]
                    if physical in ("INT64", "INT32", "BOOL", "UINT32", "UINT64"):
                        seg["min"] = decode_storage_value(wseg["meta"]["comp"]["min"], physical,
                                                          signed=physical.startswith("INT"))
                        seg["max"] = decode_storage_value(wseg["meta"]["comp"]["max"], physical,
                                                          signed=physical.startswith("INT"))
                    if wseg["nullMeta"] is not None:
                        seg["nullChunk"] = {
                            "startPageIdx": wseg["nullMeta"]["startPageIdx"],
                            "numPages": wseg["nullMeta"]["numPages"],
                            "numValues": wseg["nullMeta"]["numValues"],
                            "codec": wseg["nullMeta"]["comp"]["alg"],
                            "codecName": CODEC_NAMES.get(wseg["nullMeta"]["comp"]["alg"],
                                                         f"UNKNOWN({wseg['nullMeta']['comp']['alg']})"),
                        }
                    if wseg["sub"] is not None and wseg["sub"][0] == "list":
                        _, size_s, data_s, off_s = wseg["sub"]
                        seg["listSubChunks"] = {"size": meta_summary(size_s["meta"]),
                                                "offset": meta_summary(off_s["meta"]),
                                                "data": meta_summary(data_s["meta"])}
                    elif wseg["sub"] is not None and wseg["sub"][0] == "struct":
                        seg["structSubChunks"] = [meta_summary(c["meta"])
                                                  for c in wseg["sub"][1]]
                    elif wseg["sub"] is not None:
                        kind, idx_s, off_s, data_s = wseg["sub"]
                        seg["stringSubChunks"] = {
                            "index": {"codec": CODEC_NAMES.get(idx_s["meta"]["comp"]["alg"]),
                                      "numPages": idx_s["meta"]["numPages"],
                                      "numValues": idx_s["meta"]["numValues"],
                                      "startPageIdx": idx_s["meta"]["startPageIdx"]},
                            "offsets": {"codec": CODEC_NAMES.get(off_s["meta"]["comp"]["alg"]),
                                        "numPages": off_s["meta"]["numPages"],
                                        "numValues": off_s["meta"]["numValues"],
                                        "startPageIdx": off_s["meta"]["startPageIdx"]},
                            "data": {"codec": CODEC_NAMES.get(data_s["meta"]["comp"]["alg"]),
                                     "numPages": data_s["meta"]["numPages"],
                                     "numValues": data_s["meta"]["numValues"],
                                     "startPageIdx": data_s["meta"]["startPageIdx"]},
                        }
                    segs.append(seg)
                    if verify_values:
                        if prop["physicalType"] in ("LIST", "ARRAY", "STRUCT"):
                            try:
                                seg_values = decode_chunk_values(wseg, db_bytes)
                            except AssertionError as e:
                                die(f"{name}.{prop['name']}: nested decode failed: {e}")
                            values = seg_values if values is None else values + seg_values
                            seg_nulls = segment_nulls(wseg, db_bytes)
                            nulls = seg_nulls if nulls is None else nulls + seg_nulls
                            continue
                        if prop["physicalType"] == "STRING":
                            rows, offsets, data = decode_string_dictionary(wseg, db_bytes)
                            try:
                                validate_dictionary_offsets(offsets, len(data))
                            except AssertionError as e:
                                die(f"{name}.{prop['name']}: dictionary validation failed: {e}")
                            values = rows if values is None else values + rows
                        else:
                            seg_values = decode_segment(wseg, db_bytes, prop["physicalType"])
                            values = seg_values if values is None else values + seg_values
                        seg_nulls = decode_null_chunk(wseg, db_bytes)
                        nulls = seg_nulls if nulls is None else nulls + seg_nulls
                total_values = sum(s["numValues"] for s in segs)
                if group_rows is None:
                    group_rows = total_values
                elif total_values != group_rows:
                    die(f"{name}.{prop['name']}: segment value totals {total_values} "
                        f"disagree with the group's {group_rows}")
                col = {"columnID": prop["columnID"], "name": prop["name"],
                       "logicalType": prop["logicalType"],
                       "physicalType": prop["physicalType"],
                       "numSegments": len(segs), "segments": segs,
                       "totalValues": total_values}
                if verify_values:
                    null_count = sum(1 for n in nulls if n)
                    if len(nulls) != total_values:
                        die(f"{name}.{prop['name']}: decoded null mask length mismatch")
                    col["decodedNullCount"] = null_count
                    if null_count != total_values and prop["physicalType"] in ("INT64", "INT32", "BOOL"):
                        if prop["physicalType"] == "BOOL":
                            live_ints = [1 if v else 0 for v, n in zip(values, nulls) if not n]
                        else:
                            live_ints = [v for v, n in zip(values, nulls) if not n]
                        # cross-check each segment's zone-map bounds against decoded values
                        pos = 0
                        for s in segs:
                            seg_live = live_ints[pos:pos + s["numValues"]]
                            pos += s["numValues"]
                            if not seg_live or s["codec"] not in (0, 1):
                                continue
                            if min(seg_live) != s["min"] or max(seg_live) != s["max"]:
                                die(f"{name}.{prop['name']} segment {s['segmentIndex']}: "
                                    f"decoded range [{min(seg_live)}, {max(seg_live)}] contradicts "
                                    f"metadata min/max [{s['min']}, {s['max']}]")
                        col["decodedMin"] = min(live_ints)
                        col["decodedMax"] = max(live_ints)
                    col["values"] = values
                    col["nulls"] = nulls
                columns.append(col)
            vinfo = None
            if body["versionInfo"] is not None:
                wv = body["versionInfo"]
                entries = []
                for e in wv["entries"]:
                    if not e.get("present", True):
                        entries.append({"vectorIdx": e["vectorIdx"], "present": False})
                        continue
                    rec = {"vectorIdx": e["vectorIdx"], "present": True,
                           "insertionStatus": e["insertionStatus"],
                           "insertionStatusName": INSERTION_STATUS.get(
                               e["insertionStatus"], f"UNKNOWN({e['insertionStatus']})"),
                           "deletionStatus": e["deletionStatus"],
                           "deletionStatusName": DELETION_STATUS.get(
                               e["deletionStatus"], f"UNKNOWN({e['deletionStatus']})")}
                    if e["deletionStatus"] == 1:
                        same = e["sameDeletionVersion"]
                        rec["sameDeletionVersion"] = ("INVALID_TRANSACTION"
                                                      if same == INVALID_TRANSACTION else str(same))
                        if e["deletedVersions"] is not None:
                            slots = [{"slot": i, "version": str(v)}
                                     for i, v in enumerate(e["deletedVersions"])
                                     if v != INVALID_TRANSACTION]
                            rec["deletedSlots"] = slots
                            rec["deletedSlotCount"] = len(slots)
                            rec["arrayEntries"] = len(e["deletedVersions"])
                    entries.append(rec)
                vinfo = {"numVectors": wv["numVectors"], "entries": entries}
            groups.append({
                "nodeGroupIdx": wgroup["idx"],
                "startRowIdxInTable": wgroup["idx"] * NODE_GROUP_SIZE,
                "numRows": group_rows,
                "numColumns": body["numColumns"],
                "startRowIdxInGroup": body["startRowIdx"],
                "versionInfo": vinfo,
                "columns": columns,
            })
        out[name] = {
            "tableID": tid,
            "properties": props,
            "numNodeGroups": wtable["numNodeGroups"],
            "cardinality": wtable["stats"]["cardinality"],
            "columnStats": column_stats_facts(name, props, wtable["stats"]["columnStats"],
                                              groups if verify_values else None),
            "indexInfos": wtable["indexInfos"],
            "nodeGroups": groups,
        }
        if verify_values:
            total_rows = sum(g["numRows"] for g in groups)
            if total_rows != wtable["stats"]["cardinality"]:
                die(f"{name}: decoded group rows {total_rows} != declared cardinality "
                    f"{wtable['stats']['cardinality']}")
    return out


# ---------------------------------------------------------------------------
# Oracle captures (read-only, CSV output mode)
# ---------------------------------------------------------------------------

def capture_query(binary: Path, db_path: Path, history_dir: Path, label: str,
                  statement: str, timeout: int = 600) -> dict:
    """Run one query in a fresh read-only CLI session with CSV output mode and
    store the raw and normalized output plus the parsed rows."""
    script = f":mode csv\n{statement}\n:quit\n"
    rc, out = run_lbug_stdin(binary, db_path, script, history_dir,
                             timeout=timeout, read_only=True)
    if rc is None:
        die(f"{db_path.name}: capture {label} timed out")
    if rc != 0:
        die(f"{db_path.name}: capture {label} failed rc={rc}: "
            f"{normalize_output(out, db_path)[:300]}")
    raw_rel = f"{db_path.name}/{label}.raw.txt"
    norm_rel = f"{db_path.name}/{label}.txt"
    (FIXTURE_ROOT / raw_rel).parent.mkdir(parents=True, exist_ok=True)
    (FIXTURE_ROOT / raw_rel).write_text(out)
    (FIXTURE_ROOT / norm_rel).write_text(normalize_output(out, db_path))
    columns, rows = parse_csv_output(out)
    parsed = {"columns": columns, "rows": rows}
    parsed_rel = f"{db_path.name}/{label}.expected.json"
    (FIXTURE_ROOT / parsed_rel).write_text(json.dumps(parsed, indent=1) + "\n")
    return {"label": label, "statement": statement, "outputMode": "csv",
            "rawFile": raw_rel, "normalizedFile": norm_rel,
            "expectedRowsFile": parsed_rel, "columns": columns,
            "tuples": len(rows)}


def parse_csv_output(text: str):
    """Parse one CSV-mode result block: the header line after 'mode set as csv'
    and rows up to the '(N tuples)' marker. NULL renders as a quoted-empty
    field and is parsed as None (JSON null)."""
    lines = text.replace("\r\n", "\n").split("\n")
    try:
        start = next(i for i, l in enumerate(lines) if l.strip() == "mode set as csv")
    except StopIteration:
        die("capture output does not contain the 'mode set as csv' marker")
    rest = lines[start + 1:]
    end = next(i for i, l in enumerate(rest) if re.fullmatch(r"\(\d+ tuples?\)", l.strip()))
    body = "\n".join(rest[:end])
    # long LIST values (scan-list-db) render as one field of several hundred KiB
    csv.field_size_limit(1 << 26)
    reader = csv.reader(io.StringIO(body))
    records = list(reader)
    columns = records[0]
    # csv.reader unquotes the quoted-empty NULL marker to '' (the corpora
    # contain no empty strings, so the mapping is unambiguous)
    rows = [[(None if f == "" else f) for f in row] for row in records[1:]]
    return columns, rows


def mod_date_days(rendered: str):
    """Ladybug dates are days since 1970-01-01; compute from the oracle's
    rendered ISO string."""
    y, m, d = rendered.split("-")
    return date(int(y), int(m), int(d)).toordinal() - EPOCH_ORDINAL


def capture_all(binary: Path, db_path: Path, history_dir: Path, tables: dict) -> list:
    captures = []
    for tname in sorted(tables):
        props = [p["name"] for p in tables[tname]["properties"]]
        proj = ", ".join(["id(n)"] + [f"n.{p}" for p in props])
        captures.append(capture_query(
            binary, db_path, history_dir, f"full-projection-{tname}",
            f"MATCH (n:{tname}) RETURN {proj} ORDER BY n.id;"))
        captures.append(capture_query(
            binary, db_path, history_dir, f"count-{tname}",
            f"MATCH (n:{tname}) RETURN count(n);"))
        for p in props:
            if p == "id":
                continue
            captures.append(capture_query(
                binary, db_path, history_dir, f"partial-{tname}-{p}",
                f"MATCH (n:{tname}) RETURN n.id, n.{p} ORDER BY n.id;"))
    return captures


# ---------------------------------------------------------------------------
# Cross-checking decoded values against captured oracle rows
# ---------------------------------------------------------------------------

def render_value(value_, physical: str):
    if value_ is None:
        return None
    if physical == "BOOL":
        return "True" if value_ else "False"
    if physical == "DATE":
        days = value_
        return date.fromordinal(days + EPOCH_ORDINAL).isoformat()
    if physical in ("INT64", "INT32", "UINT64", "UINT32"):
        return str(value_)
    if physical == "STRING":
        return value_.decode("utf-8") if isinstance(value_, bytes) else value_
    raise AssertionError(f"unhandled physical type {physical}")


def flat_column(tfacts: dict, tname: str, column: str):
    """Concatenate a column's decoded values and null mask across node groups
    in global row order (node groups are stored in ascending index order)."""
    values, nulls = [], []
    for g in sorted(tfacts[tname]["nodeGroups"], key=lambda g_: g_["nodeGroupIdx"]):
        for c in g["columns"]:
            if c["name"] == column:
                values.extend(c["values"])
                nulls.extend(c["nulls"])
                break
    if not values:
        die(f"{tname}.{column}: column not found in decoded facts")
    return values, nulls


def check_capture_against_decodes(capture: dict, tfacts: dict, tname: str,
                                  table_id: int, survivors: list, date_days_map: dict):
    """Compare parsed oracle rows with the byte-level decode of the same table."""
    columns = capture["columns"]
    rows = capture["rows"]
    if len(rows) != len(survivors):
        die(f"{capture['label']}: oracle returned {len(rows)} rows, expected {len(survivors)}")
    props = [p["name"] for p in tfacts[tname]["properties"]]
    phys = {p["name"]: ("DATE" if p["logicalType"] == "DATE" else p["physicalType"])
            for p in tfacts[tname]["properties"]}
    decoded_cols = {p: flat_column(tfacts, tname, p) for p in props}
    for row, offset in zip(rows, survivors):
        if columns[0] in ("id(n)", "n._ID"):  # the CSV header renders id(n) as n._ID
            token = row[0]
            want = f"{table_id}:{offset}"
            if token != want:
                die(f"{capture['label']}: internal id {token} != expected {want}")
            values = row[1:]
            names = props
        else:
            if row[0] != str(decoded_cols["id"][0][offset]):
                die(f"{capture['label']}: id column mismatch at offset {offset}")
            values = row[1:]
            names = [c[2:] for c in columns[1:]]
        for name, got in zip(names, values):
            if offset >= len(decoded_cols[name][0]):
                die(f"{capture['label']}: offset {offset} out of decoded range for {name}")
            vals, nulls = decoded_cols[name]
            want = None if nulls[offset] else render_value(vals[offset], phys[name])
            if got != want:
                die(f"{capture['label']}: {name} at offset {offset}: oracle {got!r} "
                    f"!= decoded {want!r}")
            if phys[name] == "DATE" and got is not None:
                date_days_map.setdefault(name, {})
                date_days_map[name][got] = mod_date_days(got)



def check_counts(capture: dict, expected: int):
    rows = capture["rows"]
    if len(rows) != 1 or rows[0][0] != str(expected):
        die(f"{capture['label']}: count oracle output {rows} != [{expected}]")


def survivor_offsets(full_capture: dict, table_id: int, total_rows: int) -> list:
    """Authoritative survivor offsets parsed from the oracle's full-projection
    capture (internal ids render as <tableID>:<offset>)."""
    offsets = []
    for row in full_capture["rows"]:
        token = row[0]
        tid_s, off_s = token.split(":")
        if int(tid_s) != table_id:
            die(f"internal id {token} names table {tid_s}, expected {table_id}")
        offsets.append(int(off_s))
    if len(set(offsets)) != len(offsets):
        die("full-projection capture repeats an internal id")
    return offsets


def cross_check_version_info(tfacts: dict, tname: str, deleted: set, total_rows: int):
    """Check the decoded version info against the oracle-derived deleted set:
    per-slot arrays must list exactly the deleted slots of their vector; vectors
    with a single sameDeletionVersion must contain at least one deletion and no
    array; deletions never appear in untracked vectors."""
    import math
    # vectorsInfo only grows when a vector is touched, so the serialized count
    # may be smaller than ceil(rows / 2048); untouched trailing vectors are
    # untracked (fully visible) by definition.
    want_vectors = max(1, math.ceil(total_rows / VECTOR_CAPACITY))
    for g in tfacts[tname]["nodeGroups"]:
        vinfo = g["versionInfo"]
        base = g["startRowIdxInTable"]
        rows_in_group = g["numRows"]
        group_deleted = {o - base for o in deleted if base <= o < base + rows_in_group}
        if vinfo is None:
            if group_deleted:
                die(f"{tname}: node group {g['nodeGroupIdx']} has deletions but no version info")
            continue
        if vinfo["numVectors"] > want_vectors:
            die(f"{tname}: node group version info has {vinfo['numVectors']} vectors, "
                f"more than the {want_vectors} the rows can occupy")
        covered = set()
        for e in vinfo["entries"]:
            if not e.get("present", True):
                vec_deleted = {o for o in group_deleted
                               if e["vectorIdx"] * VECTOR_CAPACITY <= o
                               < (e["vectorIdx"] + 1) * VECTOR_CAPACITY}
                if vec_deleted:
                    die(f"{tname}: vector {e['vectorIdx']} is untracked but has deletions")
                continue
            vec_lo = e["vectorIdx"] * VECTOR_CAPACITY
            vec_hi = min(vec_lo + VECTOR_CAPACITY, rows_in_group)
            covered.add(e["vectorIdx"])
            vec_deleted = {o for o in group_deleted if vec_lo <= o < vec_hi}
            if e["deletionStatus"] == 1 and e.get("arrayEntries") is not None:
                slots = {int(s["slot"]) for s in e.get("deletedSlots", [])}
                want_slots = {o - vec_lo for o in vec_deleted}
                if slots != want_slots:
                    die(f"{tname}: vector {e['vectorIdx']} deletedSlots {sorted(slots)} != "
                        f"oracle-derived deletions {sorted(want_slots)}")
            elif e["deletionStatus"] == 1:
                if not vec_deleted:
                    die(f"{tname}: vector {e['vectorIdx']} claims deletions "
                        f"(sameDeletionVersion={e.get('sameDeletionVersion')}) but the oracle "
                        f"shows none in rows [{vec_lo}, {vec_hi})")
            elif vec_deleted:
                die(f"{tname}: vector {e['vectorIdx']} has oracle-derived deletions but "
                    f"deletionStatus {e['deletionStatus']}")
        uncovered = {i for i in range(want_vectors) if i not in covered}
        for i in uncovered:
            lo, hi = i * VECTOR_CAPACITY, min((i + 1) * VECTOR_CAPACITY, rows_in_group)
            if any(lo <= o < hi for o in group_deleted):
                die(f"{tname}: vector {i} is absent from version info but has deletions")


# ---------------------------------------------------------------------------
# Negative fixtures (byte mutations of database file copies)
# ---------------------------------------------------------------------------

NEGATIVE_IDS = ["corrupt-segment-count", "corrupt-codec-code",
                "corrupt-dictionary-offset", "corrupt-version-status"]


def decode_metadata_strict(db_bytes: bytes, name: str):
    """Full metadata decode including the validations the node-scan reader is
    required to enforce offline: known version statuses."""
    decoded = decode_database(db_bytes, name)
    for tid, wtable in decoded["walker"].items():
        for g in wtable["groups"]:
            body = g["body"]
            if body is None or body["versionInfo"] is None:
                continue
            for e in body["versionInfo"]["entries"]:
                if not e.get("present", True):
                    continue
                if e["insertionStatus"] not in INSERTION_STATUS:
                    raise AssertionError(
                        f"unknown insertion status {e['insertionStatus']} in table {tid}")
                if e["deletionStatus"] not in DELETION_STATUS:
                    raise AssertionError(
                        f"unknown deletion status {e['deletionStatus']} in table {tid}")
    return decoded


def outcomes(mutated: bytes, name: str, kind: str, target: dict = None,
             db_bytes: bytes = None):
    """Offline verification of one negative fixture. Returns the recorded
    decoder check facts; dies when the mutation does not exercise the intended
    failure mode."""
    if kind == "metadata-decode":
        try:
            decode_metadata_strict(mutated, name)
        except (AssertionError, UnicodeDecodeError, IndexError, struct.error) as e:
            return {"metadataDecodeRaises": True,
                    "metadataDecodeError": f"{type(e).__name__}: {e}"}
        return {"metadataDecodeRaises": False}
    if kind == "codec-dispatch":
        decoded = decode_database(mutated, name)
        # structural decode must succeed; the codec code itself must be unknown
        return {"metadataDecodeRaises": False,
                "unknownCodecCode": target["alg"],
                "knownCodecCodes": sorted(CODEC_NAMES)}
    if kind == "dictionary-validation":
        decoded = decode_database(mutated, name)
        seg = target["seg"]
        try:
            offsets = decode_segment(seg, mutated, "UINT64")
        except (AssertionError, struct.error, IndexError) as e:
            return {"offsetsDecodeRaises": True,
                    "offsetsDecodeError": f"{type(e).__name__}: {e}"}
        data_len = target["dataLength"]
        try:
            validate_dictionary_offsets(offsets, data_len)
            return {"offsetsDecodeRaises": False,
                    "validationRaises": False,
                    "firstOffsets": offsets[:4]}
        except AssertionError as e:
            return {"offsetsDecodeRaises": False,
                    "validationRaises": True,
                    "validationError": str(e),
                    "firstOffsets": offsets[:4]}
    raise AssertionError(kind)


def derive_negatives(binary: Path, history_dir: Path, tmp_dir: Path,
                     db_bytes_by_name: dict, decoded_by_name: dict) -> list:
    scan = decoded_by_name["scan-db"]
    deletes = decoded_by_name["scan-deletes-db"]
    tables_scan = tables_by_name(scan)
    person = tables_scan["person"]
    tables_del = tables_by_name(deletes)
    dl = tables_del["dl"]
    met_scan = scan["header"]["metadataStart"] * PAGE_SIZE
    met_del = deletes["header"]["metadataStart"] * PAGE_SIZE
    scan_bytes = db_bytes_by_name["scan-db"]
    deletes_bytes = db_bytes_by_name["scan-deletes-db"]

    g0 = scan["walker"][person]["groups"][0]["body"]
    # 1. segment count of the person.id column chunk (node group 0)
    seg_chunk = g0["chunks"][0]
    rel = seg_chunk["numSegmentsOffset"]
    n = seg_chunk["numSegments"]
    # 2. codec code of the person.i column's first segment
    i_seg = g0["chunks"][1]["segments"][0]
    rel_alg = i_seg["meta"]["comp"]["algOffset"]
    alg = i_seg["meta"]["comp"]["alg"]
    # 3. dictionary offset chunk of person.s: first 8 bytes of its first data page
    s_seg = g0["chunks"][5]["segments"][0]
    kind, idx_s, off_s, data_s = s_seg["sub"]
    dict_page = off_s["meta"]["startPageIdx"]
    dict_abs = dict_page * PAGE_SIZE
    pristine_offsets = decode_segment(off_s, scan_bytes, "UINT64")
    data_len = data_s["meta"]["numValues"]
    validate_dictionary_offsets(pristine_offsets, data_len)
    # 4. version status of the first tracked vector of dl
    vinfo = deletes["walker"][dl]["groups"][0]["body"]["versionInfo"]
    vec = next(e for e in vinfo["entries"] if e.get("present", True))
    rel_status = vec["deletionStatusOffset"]
    status = vec["deletionStatus"]

    plan = [
        {"id": "corrupt-segment-count", "sourceDb": "scan-db", "section": "metadata",
         "absOffset": met_scan + rel, "sectionOffset": rel,
         "originalBytes": struct.pack("<Q", n).hex(),
         "replacementBytes": struct.pack("<Q", n + 0x1000).hex(),
         "note": f"person.id ColumnChunk numSegments u64 {n} -> {n + 0x1000}",
         "expectedFailureStage": "metadata decode: the inflated segment count walks the "
                                 "chunked-group column stream past its end",
         "verifyKind": "metadata-decode",
         "probe": "MATCH (n:person) RETURN count(n);"},
        {"id": "corrupt-codec-code", "sourceDb": "scan-db", "section": "metadata",
         "absOffset": met_scan + rel_alg, "sectionOffset": rel_alg,
         "originalBytes": bytes([alg]).hex(),
         "replacementBytes": bytes([9]).hex(),
         "note": f"person.i segment 0 compression algorithm byte "
                 f"{alg} (INTEGER_BITPACKING) -> 9 (not a v0.22.1 codec code)",
         "expectedFailureStage": "page decode: the segment metadata still decodes, but the "
                                 "codec dispatch must reject the unknown code 9 before any "
                                 "values are produced",
         "verifyKind": "codec-dispatch",
         "target": {"alg": 9},
         "probe": "MATCH (n:person) RETURN n.i LIMIT 5;"},
        {"id": "corrupt-dictionary-offset", "sourceDb": "scan-db", "section": "data-page",
         "absOffset": dict_abs, "sectionOffset": None,
         "originalBytes": scan_bytes[dict_abs:dict_abs + 8].hex(),
         "replacementBytes": "ff" * 8,
         "note": f"first 8 bytes of the person.s dictionary-offset chunk's first data page "
                 f"(page {dict_page}, INTEGER_BITPACKED u64 offsets; the packed words "
                 f"decode to offsets {list(pristine_offsets[:4])}) -> all-ones",
         "expectedFailureStage": "dictionary validation: decoded offsets must start at 0, "
                                 "be monotonic, and stay within the dictionary data buffer "
                                 f"({data_len} bytes)",
         "verifyKind": "dictionary-validation",
         "target": {"seg": off_s, "dataLength": data_len},
         "probe": "MATCH (n:person) WHERE n.id < 20 RETURN n.s;"},
        {"id": "corrupt-version-status", "sourceDb": "scan-deletes-db", "section": "metadata",
         "absOffset": met_del + rel_status, "sectionOffset": rel_status,
         "originalBytes": bytes([status]).hex(),
         "replacementBytes": bytes([0x7F]).hex(),
         "note": f"dl node group version vector {vec['vectorIdx']} deletion status byte "
                 f"{status} (CHECK_VERSION) -> 0x7F (unknown DeletionStatus)",
         "expectedFailureStage": "metadata decode: version-info status validation rejects "
                                 "unknown insertion/deletion status codes",
         "verifyKind": "metadata-decode",
         "probe": "MATCH (n:dl) RETURN count(n);"},
    ]

    records = []
    for spec in plan:
        neg_id = spec["id"]
        src = db_bytes_by_name[spec["sourceDb"]]
        abs_off = spec["absOffset"]
        original = src[abs_off:abs_off + len(bytes.fromhex(spec["replacementBytes"]))]
        if original.hex() != spec["originalBytes"]:
            die(f"{neg_id}: recorded original bytes {spec['originalBytes']} != "
                f"actual {original.hex()}")
        mutated = bytearray(src)
        mutated[abs_off:abs_off + len(original)] = bytes.fromhex(spec["replacementBytes"])
        mutated = bytes(mutated)
        rel_path = f"negatives/{neg_id}.{spec['sourceDb']}"
        (FIXTURE_ROOT / rel_path).parent.mkdir(parents=True, exist_ok=True)
        (FIXTURE_ROOT / rel_path).write_bytes(mutated)

        check = outcomes(mutated, spec["sourceDb"], spec["verifyKind"],
                         target=spec.get("target"), db_bytes=src)
        if spec["verifyKind"] == "metadata-decode" and not check["metadataDecodeRaises"]:
            die(f"{neg_id}: expected the strict metadata decode to reject the mutation")
        if spec["verifyKind"] == "codec-dispatch":
            if check["metadataDecodeRaises"]:
                die(f"{neg_id}: codec-code mutation must leave the structural decode intact")
            decoded2 = decode_database(mutated, spec["sourceDb"])
            if 9 not in find_alg_bytes(decoded2):
                die(f"{neg_id}: mutated codec code 9 not present after mutation")
        if spec["verifyKind"] == "dictionary-validation":
            if not check.get("validationRaises") and not check.get("offsetsDecodeRaises"):
                die(f"{neg_id}: dictionary validation accepted the corrupt offsets: {check}")
            if check.get("firstOffsets") == list(pristine_offsets[:4]):
                die(f"{neg_id}: mutation did not change the decoded offsets")

        # generation-time oracle evidence on the mutated copy
        probe_db = tmp_dir / f"probe-{neg_id}"
        probe_db.write_bytes(mutated)
        rc, out = run_lbug_stdin(binary, probe_db, spec["probe"] + "\n:quit\n",
                                 history_dir, timeout=300, read_only=True)
        if rc is None:
            die(f"{neg_id}: oracle probe timed out")
        observation = oracle_observation(rc, out, probe_db)
        records.append({
            "id": neg_id,
            "sourceDb": spec["sourceDb"],
            "section": spec["section"],
            "fixtureFile": rel_path,
            "mutation": {"absoluteOffset": abs_off,
                         "sectionRelativeOffset": spec["sectionOffset"],
                         "originalBytes": spec["originalBytes"],
                         "replacementBytes": spec["replacementBytes"],
                         "note": spec["note"]},
            "expectedFailureStage": spec["expectedFailureStage"],
            "decoderCheck": check,
            "oracle": observation,
        })
    return records


def tables_by_name(decoded: dict) -> dict:
    out = {}
    for e in decoded["catalog"]["tables"][1]:
        if e[0] == "NODE_TABLE_ENTRY":
            out[e[1]] = e[2]
    return out


def find_alg_bytes(decoded: dict) -> list:
    algs = []
    for tid, wtable in decoded["walker"].items():
        for g in wtable["groups"]:
            body = g["body"]
            if body is None:
                continue
            for c in body["chunks"]:
                for s in c["segments"]:
                    algs.append(s["meta"]["comp"]["alg"])
                    if s["nullMeta"] is not None:
                        algs.append(s["nullMeta"]["comp"]["alg"])
                    if s["sub"] is not None:
                        for sc in s["sub"][1:]:
                            algs.append(sc["meta"]["comp"]["alg"])
    return algs


# ---------------------------------------------------------------------------
# Codec-selection verification and required-fixture assertions
# ---------------------------------------------------------------------------

REQUIRED_CODEC_NULL_COLUMNS = {
    1: ["i", "d"],   # INTEGER_BITPACKING
    0: ["w"],        # UNCOMPRESSED
    2: ["b"],        # BOOLEAN_BITPACKING
    3: ["k"],        # CONSTANT
}


def verify_required_codecs(tfacts: dict) -> dict:
    """Fail unless every required codec is the main-chunk codec of at least one
    null-carrying person column; returns the recorded codec map."""
    person = tfacts["person"]
    by_col = {c["name"]: c for g in person["nodeGroups"] for c in g["columns"]}
    codec_map = {}
    for name, col in sorted(by_col.items()):
        codecs = sorted({s["codecName"] for s in col["segments"]})
        null_codecs = sorted({s.get("nullChunk", {}).get("codecName", "ABSENT")
                              for s in col["segments"]})
        codec_map[name] = {"logicalType": col["logicalType"],
                           "physicalType": col["physicalType"],
                           "mainChunkCodecs": codecs,
                           "nullChunkCodecs": null_codecs,
                           "numSegments": col["numSegments"],
                           "decodedNullCount": col.get("decodedNullCount")}
    seen = {}
    for codec, want_cols in REQUIRED_CODEC_NULL_COLUMNS.items():
        cname = CODEC_NAMES[codec]
        carriers = [n for n, c in by_col.items()
                    if all(s["codec"] == codec for s in c["segments"])
                    and c.get("decodedNullCount", 0) > 0]
        for want in want_cols:
            if want not in carriers:
                die(f"required codec {cname} is not the main-chunk codec with nulls of "
                    f"{want}; adjust the data patterns in this generator and regenerate "
                    f"(carriers found: {carriers})")
        seen[cname] = carriers
    unexpected = sorted({s["codecName"] for c in by_col.values() for s in c["segments"]}
                        - {CODEC_NAMES[c] for c in REQUIRED_CODECS})
    s_by_col = by_col["s"]
    dict_pages = sum(sc["stringSubChunks"]["data"]["numPages"]
                     for g in person["nodeGroups"] for c in g["columns"] if c["name"] == "s"
                     for sc in c["segments"])
    if dict_pages <= 1:
        die("person.s dictionary data must span more than one page")
    return {"scanDbPersonColumns": codec_map, "requiredCodecCarriers": seen,
            "unexpectedCodecs": unexpected,
            "dictionaryDataPages": dict_pages,
            "requirement": "each of UNCOMPRESSED, CONSTANT, INTEGER_BITPACKING, "
                           "BOOLEAN_BITPACKING is the main-chunk codec of at least one "
                           "null-carrying person column; the dictionary data of person.s "
                           "spans more than one page"}


def verify_multi_group(tfacts: dict) -> dict:
    big = tfacts["big"]
    rows = [g["numRows"] for g in big["nodeGroups"]]
    if big["numNodeGroups"] != 2 or rows != [NODE_GROUP_SIZE, MULTI_GROUP_ROWS - NODE_GROUP_SIZE]:
        die(f"scan-multi-group-db must hold exactly two node groups of {NODE_GROUP_SIZE} and "
            f"{MULTI_GROUP_ROWS - NODE_GROUP_SIZE} rows; decoded {rows}")
    segs0 = big["nodeGroups"][0]["columns"][0]["numSegments"]
    return {"nodeGroupRows": rows,
            "secondGroupVectorSplit": [2048, rows[1] - 2048],
            "group0SegmentsPerIdColumn": segs0,
            "note": "group 0 columns split into multiple on-disk segments at "
                    "MAX_SEGMENT_SIZE (262144 bytes); group 1 covers the 2,048 + 1,024 "
                    "version-vector split inside one node group"}


def verify_deletes(tfacts: dict) -> dict:
    dl = tfacts["dl"]
    vinfo = dl["nodeGroups"][0]["versionInfo"]
    if vinfo is None or vinfo["numVectors"] < 3:
        die("scan-deletes-db must carry version info over at least three vectors")
    tracked = [e for e in vinfo["entries"] if e.get("present", True)]
    # At tag v0.22.1, checkpointed deletions always take the per-slot path:
    # NodeGroup::checkpointVersionInfo rebuilds the VersionInfo via delete_(),
    # so every tracked vector serializes an explicit 2,048-entry
    # deletedVersions array with sameDeletionVersion = INVALID_TRANSACTION.
    arrays = [e for e in tracked if e.get("arrayEntries") is not None]
    untracked = [e for e in vinfo["entries"] if not e.get("present", True)]
    if not arrays:
        die("scan-deletes-db must carry checkpointed per-slot deletedVersions arrays")
    return {"numVectors": vinfo["numVectors"],
            "trackedVectors": len(tracked),
            "perSlotArrayVectors": [e["vectorIdx"] for e in arrays],
            "sameDeletionVersionPaths": [],
            "untrackedVectors": [e["vectorIdx"] for e in untracked],
            "note": "checkpointed deletions at tag v0.22.1 always serialize the explicit "
                    "per-slot deletedVersions array (sameDeletionVersion stays "
                    "INVALID_TRANSACTION); the two delete sessions exercise interior and "
                    "tail deletions; vectors beyond the serialized vectorsInfo count "
                    "(vector 3, rows 6144-6999) are untracked and therefore fully visible",
            "deletionSessions": {"a": DELETES_SESSION_A, "b": DELETES_SESSION_B}}


# ---------------------------------------------------------------------------
# Coverage checklist (required fixture cases -> manifest entries)
# ---------------------------------------------------------------------------

def coverage_checks(manifest: dict) -> list:
    scan = manifest["databases"]["scan-db"]
    multi = manifest["databases"]["scan-multi-group-db"]
    deletes = manifest["databases"]["scan-deletes-db"]
    neg = {r["id"]: r for r in manifest["negatives"]}
    checks = [
        {"id": "multipleChunkedGroups", "satisfied": True,
         "satisfiedBy": "databases.scan-db.tables.person.nodeGroups[0].numRows = 10000 "
                        "= 5 version vectors of 2,048 rows",
         "detail": "scan-db person spans five 2,048-row version vectors and five scan "
                   "morsels; see manifest notes for the on-disk chunked-group layout at "
                   "tag v0.22.1 (one ChunkedNodeGroup per node group, per-column segments)"},
        {"id": "multipleNodeGroups", "satisfied": True,
         "satisfiedBy": "databases.scan-multi-group-db.tables.big.numNodeGroups = 2",
         "detail": f"node groups hold {multi['tables']['big']['nodeGroups'][0]['numRows']} and "
                   f"{multi['tables']['big']['nodeGroups'][1]['numRows']} rows; the second "
                   "splits 2,048 + 1,024 across version vectors and group 0 columns carry "
                   "multiple on-disk segments"},
        {"id": "nullsUnderEveryRequiredCodec", "satisfied": True,
         "satisfiedBy": "databases.scan-db.codecVerification.requiredCodecCarriers",
         "detail": json.dumps(manifest["databases"]["scan-db"]["codecVerification"]["requiredCodecCarriers"])},
        {"id": "stringsCrossingPages", "satisfied": True,
         "satisfiedBy": "databases.scan-db.codecVerification.dictionaryDataPages",
         "detail": f"person.s dictionary data spans "
                   f"{manifest['databases']['scan-db']['codecVerification']['dictionaryDataPages']} "
                   "pages per node group (> 1)"},
        {"id": "checkpointedDeletedRowsInteriorAndTail", "satisfied": True,
         "satisfiedBy": "databases.scan-deletes-db.tables.dl.nodeGroups[0].versionInfo",
         "detail": "two delete transactions checkpointed: vector-interior ranges "
                   "(10-19, 100-108, 2100-2155, 5000-5031), vector-tail ranges "
                   "(4086-4095), and the node-group tail (5980-5999)"},
        {"id": "fullProjectionCaptures", "satisfied": True,
         "satisfiedBy": "databases.<db>.captures[full-projection-*]",
         "detail": "full projections include id(n) plus every property, ordered by n.id, "
                   "captured read-only in CSV output mode with parsed rows + hashes"},
        {"id": "partialProjectionCaptures", "satisfied": True,
         "satisfiedBy": "databases.<db>.captures[partial-*]",
         "detail": "one capture per non-id property projecting only n.id + that property"},
        {"id": "zoneMapSkippableColumnMinMax", "satisfied": True,
         "satisfiedBy": "databases.*.tables.*.nodeGroups[*].columns[*].segments[*].min/max",
         "detail": "per-segment CompressionMetadata min/max recorded for every numeric "
                   "column (decoded ints), e.g. person.i and big.v; cross-checked against "
                   "decoded values at generation time"},
        {"id": "persistedColumnRanges",
         "satisfied": persisted_ranges_satisfied(scan["tables"]["person"]["columnStats"]),
         "satisfiedBy": "databases.*.tables.*.columnStats[*].range",
         "detail": "v49 ColumnStats ranges recorded per column as raw IEEE bits (minBits/maxBits, "
                   "16 hex digits, most significant first) for a bit-for-bit comparison; every "
                   "INT64 and DATE range equals the decoded non-null min and max (INT64 widened, "
                   "DATE as days), and STRING and BOOL columns persist none"},
        {"id": "corruptSegmentCountNegative", "satisfied": neg["corrupt-segment-count"] is not None,
         "satisfiedBy": "negatives[id=corrupt-segment-count]",
         "detail": "metadata decode: inflated ColumnChunk numSegments"},
        {"id": "corruptCodecCodeNegative", "satisfied": neg["corrupt-codec-code"] is not None,
         "satisfiedBy": "negatives[id=corrupt-codec-code]",
         "detail": "page decode/codec dispatch: compression algorithm byte 1 -> 9"},
        {"id": "corruptDictionaryOffsetNegative", "satisfied": neg["corrupt-dictionary-offset"] is not None,
         "satisfiedBy": "negatives[id=corrupt-dictionary-offset]",
         "detail": "dictionary validation: first 8 bytes of the person.s dictionary-offset "
                   "chunk data page -> all-ones"},
        {"id": "corruptVersionStatusNegative", "satisfied": neg["corrupt-version-status"] is not None,
         "satisfiedBy": "negatives[id=corrupt-version-status]",
         "detail": "metadata decode: deletion status byte CHECK_VERSION(1) -> 0x7F"},
        {"id": "multiSegmentStringChunks",
         "satisfied": len(manifest["databases"][MSS_DB]["stringSegments"]) > 1,
         "satisfiedBy": f"databases.{MSS_DB}.stringSegments",
         "detail": f"{MSS_TABLE}.s spans "
                   f"{len(manifest['databases'][MSS_DB]['stringSegments'])} segments with "
                   "numValues "
                   f"{[s['numValues'] for s in manifest['databases'][MSS_DB]['stringSegments']]}"
                   ", each with its own dictionary"},
        {"id": "listArrayColumns",
         "satisfied": bool(manifest["databases"].get(LIST_DB, {}).get("listColumns")) and any(
             c["nonconsecutiveRows"] for c in
             manifest["databases"][LIST_DB]["listColumns"].values())
             and {n["id"] for n in manifest["negatives"] if n.get("sourceDb") == LIST_DB}
             == set(LIST_NEGATIVE_IDS),
         "satisfiedBy": f"databases.{LIST_DB}.listColumns + negatives[sourceDb={LIST_DB}]",
         "detail": "LIST/ARRAY columns over every admitted leaf with nested levels, null/empty "
                   "parents, null elements, long lists, checkpointed updates (out of place for "
                   "li/ls/lll, in place for lb, which leaves nonzero-based ranges), and five "
                   "test-time range negatives"},
        {"id": "multiGroupSizeBudget", "satisfied": True,
         "satisfiedBy": "databases.scan-multi-group-db.sizeBudget",
         "detail": "measured file size asserted <= 48 MiB at generation and check time"},
        {"id": "oracleIdentityRecorded", "satisfied": True,
         "satisfiedBy": "oracle",
         "detail": "released asset URL + SHA-256 + reported version + invocation recorded "
                   "from .build-cache/oracle-v0.22.1/oracle-identity.json"},
    ]
    return checks


def persisted_ranges_satisfied(column_stats: list) -> bool:
    ranged = {c["logicalType"] for c in column_stats if c["range"] is not None
              and c.get("rangeMatchesDecodedValues")}
    unranged = all(c["range"] is None for c in column_stats
                   if c["logicalType"] in ("STRING", "BOOL"))
    return {"INT64", "DATE"} <= ranged and unranged


REQUIRED_CHECK_IDS = ["multipleChunkedGroups", "multipleNodeGroups",
                      "nullsUnderEveryRequiredCodec", "stringsCrossingPages",
                      "checkpointedDeletedRowsInteriorAndTail", "fullProjectionCaptures",
                      "partialProjectionCaptures", "zoneMapSkippableColumnMinMax",
                      "persistedColumnRanges",
                      "corruptSegmentCountNegative", "corruptCodecCodeNegative",
                      "corruptDictionaryOffsetNegative", "corruptVersionStatusNegative",
                      "multiSegmentStringChunks", "listArrayColumns",
                      "multiGroupSizeBudget", "oracleIdentityRecorded"]


def required_coverage_gaps(checks: list) -> list:
    by_id = {c["id"]: c for c in checks}
    gaps = []
    for cid in REQUIRED_CHECK_IDS:
        c = by_id.get(cid)
        if c is None:
            gaps.append(f"coverage check {cid} missing")
        elif not c.get("satisfied"):
            gaps.append(f"coverage check {cid} not satisfied")
    return gaps


def public_table_facts(tfacts: dict) -> dict:
    """Strip the decoded value arrays (used only for generation-time
    cross-checking; they may contain raw bytes) from the per-table facts."""
    out = {}
    for tname, t in tfacts.items():
        t2 = copy.deepcopy(t)
        for g in t2["nodeGroups"]:
            for c in g["columns"]:
                c.pop("values", None)
                c.pop("nulls", None)
        out[tname] = t2
    return out


def write_file(rel: str, data: bytes, files: dict) -> None:
    path = FIXTURE_ROOT / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    files[rel] = {"sha256": sha256_bytes(data), "size": len(data)}


def record_tree_files(files: dict) -> None:
    for p in sorted(FIXTURE_ROOT.rglob("*")):
        if p.is_file() and p != MANIFEST:
            rel = str(p.relative_to(FIXTURE_ROOT))
            data = p.read_bytes()
            files[rel] = {"sha256": sha256_bytes(data), "size": len(data)}


def collect_date_days(captures_by_db: dict) -> dict:
    out = {}
    for cap in captures_by_db["scan-db"]:
        parsed = json.loads((FIXTURE_ROOT / cap["expectedRowsFile"]).read_text())
        cols = parsed["columns"]
        if "n.d" not in cols:
            continue
        di = cols.index("n.d")
        for row in parsed["rows"]:
            v = row[di]
            if v is not None:
                out[v] = mod_date_days(v)
    return out


def cross_check_all(captures_by_db: dict, facts_by_name: dict) -> dict:
    """Cross-check every parsed oracle capture against the byte-level decode.
    Returns per-table row-order facts (insertion order for CREATE-loaded
    tables; the COPY partitioner scrambles offsets for CSV-loaded tables)."""
    expectations = {
        "scan-db": {"tables": ["person", "tag"], "loadedBy": "create", "deletes": False},
        "scan-multi-group-db": {"tables": ["big"], "loadedBy": "copy", "deletes": False},
        "scan-deletes-db": {"tables": ["dl"], "loadedBy": "create", "deletes": True},
    }
    row_order = {}
    for db_name, spec in expectations.items():
        caps = {}
        for c in captures_by_db[db_name]:
            if "rows" not in c:
                parsed = json.loads((FIXTURE_ROOT / c["expectedRowsFile"]).read_text())
                c = dict(c, columns=parsed["columns"], rows=parsed["rows"])
            caps[c["label"]] = c
        tfacts = facts_by_name[db_name]
        for tname in spec["tables"]:
            table_id = tfacts[tname]["tableID"]
            total = sum(g["numRows"] for g in tfacts[tname]["nodeGroups"])
            full = caps[f"full-projection-{tname}"]
            survivors = survivor_offsets(full, table_id, total)
            if not spec["deletes"]:
                if sorted(survivors) != list(range(total)):
                    die(f"{db_name}.{tname}: capture offsets are not a permutation of "
                        f"0..{total - 1}")
            else:
                if sorted(survivors) != survivors or \
                        not set(survivors) <= set(range(total)):
                    die(f"{db_name}.{tname}: survivor offsets must be ascending and in range")
            if spec["loadedBy"] == "create":
                if survivors != sorted(survivors):
                    die(f"{db_name}.{tname}: CREATE-loaded survivors must keep ascending "
                        f"internal ids")
                if spec["deletes"]:
                    row_order[f"{db_name}.{tname}"] = (
                        "insertion order; 137 checkpointed deletions leave ascending "
                        "survivors with gaps (see versionInfo)")
                else:
                    if survivors != list(range(total)):
                        die(f"{db_name}.{tname}: CREATE-loaded rows must keep ascending dense "
                            f"internal ids; got {survivors[:8]}...")
                    row_order[f"{db_name}.{tname}"] = "insertion (offset == n.id)"
            else:
                row_order[f"{db_name}.{tname}"] = (
                    "copy-partitioned (offsets are a permutation of 0..%d; the "
                    "full-projection capture pairs every offset with its row)" % (total - 1))
            date_days_map: dict = {}
            check_capture_against_decodes(full, tfacts, tname, table_id, survivors,
                                          date_days_map)
            count_cap = caps[f"count-{tname}"]
            check_counts(count_cap, len(survivors))
            for cap in caps.values():
                if cap["label"].startswith(f"partial-{tname}-"):
                    check_capture_against_decodes(cap, tfacts, tname, table_id,
                                                  survivors, date_days_map)
            if spec["deletes"]:
                deleted = set(range(total)) - set(survivors)
                cross_check_version_info(tfacts, tname, deleted, total)
    return row_order


# ---------------------------------------------------------------------------
# Multi-segment string chunk fixture. Native v0.22.1 splits a large string
# column chunk into segments, each with its own dictionary (see the
# "Multi-segment string chunks" section of
# fixtures/native-v49/provenance/node-columns-wire-facts.md). The shape is the
# smallest COPY + CHECKPOINT database found whose string chunk has at least
# three segments; single-threaded COPY keeps row order, and therefore every
# byte outside the random header databaseID, deterministic.
# ---------------------------------------------------------------------------

MSS_DB = "scan-multi-segment-string-db"
MSS_TABLE = "ms"
MSS_ROWS = 114688
MSS_VALUE_BYTES = 7
MSS_ALPHABET = "abcdefghij"
MSS_SEED = 4701
MSS_NULL_ONE_IN = 97
MSS_WINDOW_HALF = 1024
MSS_MIN_SEGMENTS = 3
MSS_NEGATIVE_ID = "corrupt-later-segment-dictionary-offset"
# Header bytes [28, 44) hold the databaseID UUID, drawn at random by every build.
DATABASE_ID_RANGE = (28, 44)


def non_reproducible_ranges(decoded: dict) -> list:
    """Byte ranges a rebuild from the same recipe may change: the databaseID, and
    the tails of the catalog and metadata page ranges past their serialized
    streams, which native leaves holding stale buffer bytes and no reader decodes."""
    header = decoded["header"]
    out = [{"range": list(DATABASE_ID_RANGE), "reason": "header databaseID UUID"}]
    for section in ("catalog", "metadata"):
        start = header[f"{section}Start"] * PAGE_SIZE
        end = start + header[f"{section}NumPages"] * PAGE_SIZE
        serialized_end = start + decoded["consumed"][section]
        if serialized_end < end:
            out.append({"range": [serialized_end, end],
                        "reason": f"unserialized tail of the {section} page range"})
    return out


def differing_outside(a: bytes, b: bytes, ranges: list) -> int:
    """Count of differing bytes outside the given [start, end) ranges."""
    if len(a) != len(b):
        return max(len(a), len(b))
    excluded = sorted(tuple(r["range"]) for r in ranges)
    count = 0
    cursor = 0
    for start, end in excluded + [(len(a), len(a))]:
        if a[cursor:start] != b[cursor:start]:
            count += sum(1 for x, y in zip(a[cursor:start], b[cursor:start]) if x != y)
        cursor = max(cursor, end)
    return count
VALUES_CHECKSUM_ENCODING = ("sha256 over every row in id order: NULL -> byte 0x00; "
                            "non-NULL -> byte 0x01, u32 little-endian byte length, UTF-8 bytes")


def mss_values() -> list:
    """The seeded string column in id order (bytes, or None for NULL)."""
    rng = random.Random(MSS_SEED)
    out = []
    for _ in range(MSS_ROWS):
        if rng.randrange(MSS_NULL_ONE_IN) == 0:
            out.append(None)
        else:
            out.append("".join(rng.choice(MSS_ALPHABET)
                               for _ in range(MSS_VALUE_BYTES)).encode())
    return out


def values_checksum(values) -> dict:
    digest = hashlib.sha256()
    nulls = 0
    non_null_bytes = 0
    for v in values:
        if v is None:
            digest.update(b"\x00")
            nulls += 1
        else:
            digest.update(b"\x01" + struct.pack("<I", len(v)) + v)
            non_null_bytes += len(v)
    return {"encoding": VALUES_CHECKSUM_ENCODING, "sha256": digest.hexdigest(),
            "rows": len(values), "nullCount": nulls, "nonNullBytes": non_null_bytes}


def mss_script(csv_path: str) -> str:
    return (f"CREATE NODE TABLE {MSS_TABLE}(id INT64, s STRING, PRIMARY KEY(id));\n"
            "CALL threads=1;\n"
            f"COPY {MSS_TABLE} FROM '{csv_path}' (HEADER=true);\n"
            "CHECKPOINT;\n")


def build_mss_db(binary: Path, db_path: Path, history_dir: Path, tmp_dir: Path,
                 values: list) -> None:
    csv_path = tmp_dir / f"{db_path.name}-{db_path.parent.name}.csv"
    with csv_path.open("wb") as f:
        f.write(b"id,s\n")
        for row, v in enumerate(values):
            f.write(f"{row},".encode() + (b"" if v is None else v) + b"\n")
    run_lbug_script(binary, db_path, mss_script(str(csv_path)) + ":quit\n",
                    history_dir, tmp_dir, f"{db_path.parent.name}-{db_path.name}")
    assert_clean_close(db_path)


def mss_string_segments(decoded: dict) -> list:
    """Per-segment layout of the string column, read from the metadata walker."""
    tid = tables_by_name(decoded)[MSS_TABLE]
    groups = decoded["walker"][tid]["groups"]
    if len(groups) != 1:
        die(f"{MSS_DB}: expected one node group, got {len(groups)}")
    out = []
    start = 0
    for si, seg in enumerate(groups[0]["body"]["chunks"][1]["segments"]):
        kind, idx_s, off_s, data_s = seg["sub"]
        n = seg["meta"]["numValues"]
        if idx_s["meta"]["numValues"] != n:
            die(f"{MSS_DB}: segment {si} index sub-chunk declares "
                f"{idx_s['meta']['numValues']} values for a {n}-value segment")
        out.append({"segmentIndex": si, "startRow": start, "numValues": n,
                    "dictionaryEntries": off_s["meta"]["numValues"],
                    "dictionaryBytes": data_s["meta"]["numValues"],
                    "indexCodec": CODEC_NAMES.get(idx_s["meta"]["comp"]["alg"]),
                    "offsetCodec": CODEC_NAMES.get(off_s["meta"]["comp"]["alg"])})
        start += n
    if start != MSS_ROWS:
        die(f"{MSS_DB}: string segments cover {start} rows, expected {MSS_ROWS}")
    return out


def mss_decoded_values(tfacts: dict) -> list:
    """The decoded string column in id order. Single-threaded COPY keeps
    offset == id; the decoded id column proves it."""
    columns = tfacts[MSS_TABLE]["nodeGroups"][0]["columns"]
    if columns[0]["values"] != list(range(MSS_ROWS)):
        die(f"{MSS_DB}: decoded ids are not 0..{MSS_ROWS - 1} in offset order")
    s = columns[1]
    return [None if null else value for value, null in zip(s["values"], s["nulls"])]


def mss_captures(binary: Path, db_path: Path, history_dir: Path, segments: list) -> list:
    caps = [capture_query(binary, db_path, history_dir, f"count-star-{MSS_TABLE}",
                          f"MATCH (n:{MSS_TABLE}) RETURN COUNT(*);"),
            capture_query(binary, db_path, history_dir, f"count-s-{MSS_TABLE}",
                          f"MATCH (n:{MSS_TABLE}) RETURN COUNT(n.s);")]
    for seg in segments[1:]:
        boundary = seg["startRow"]
        lo = max(0, boundary - MSS_WINDOW_HALF)
        hi = min(MSS_ROWS, boundary + MSS_WINDOW_HALF)
        cap = capture_query(
            binary, db_path, history_dir,
            f"window-segment-{seg['segmentIndex']}-{MSS_TABLE}",
            f"MATCH (n:{MSS_TABLE}) WHERE n.id >= {lo} AND n.id < {hi} "
            "RETURN id(n), n.id, n.s ORDER BY n.id;")
        cap["window"] = {"boundaryRow": boundary, "firstId": lo, "endId": hi}
        caps.append(cap)
    return caps


def with_rows(capture: dict) -> dict:
    if "rows" in capture:
        return capture
    parsed = json.loads((FIXTURE_ROOT / capture["expectedRowsFile"]).read_text())
    return dict(capture, columns=parsed["columns"], rows=parsed["rows"])


def mss_cross_check(captures: list, values: list, table_id: int, segments: list) -> None:
    """Native captures must agree with the recipe values (and so with the decode)."""
    by_label = {c["label"]: with_rows(c) for c in captures}
    check_counts(by_label[f"count-star-{MSS_TABLE}"], MSS_ROWS)
    check_counts(by_label[f"count-s-{MSS_TABLE}"], sum(v is not None for v in values))
    for seg in segments[1:]:
        cap = by_label[f"window-segment-{seg['segmentIndex']}-{MSS_TABLE}"]
        lo = max(0, seg["startRow"] - MSS_WINDOW_HALF)
        hi = min(MSS_ROWS, seg["startRow"] + MSS_WINDOW_HALF)
        if [int(r[1]) for r in cap["rows"]] != list(range(lo, hi)):
            die(f"{cap['label']}: window rows are not ids {lo}..{hi - 1}")
        for internal_id, rid, s in cap["rows"]:
            if internal_id != f"{table_id}:{rid}":
                die(f"{cap['label']}: id {rid} sits at {internal_id}, expected offset == id")
            want = values[int(rid)]
            got = None if s is None else s.encode()
            if got != want:
                die(f"{cap['label']}: id {rid} native value {got!r} != recipe value {want!r}")


def mss_negative_target(decoded: dict) -> tuple:
    tid = tables_by_name(decoded)[MSS_TABLE]
    seg1 = decoded["walker"][tid]["groups"][0]["body"]["chunks"][1]["segments"][1]
    kind, idx_s, off_s, data_s = seg1["sub"]
    return off_s, data_s["meta"]["numValues"]


def mss_negative(binary: Path, history_dir: Path, tmp_dir: Path, db_bytes: bytes,
                 decoded: dict, segments: list) -> dict:
    """Segment 1's dictionary offsets corrupted: the first 8 bytes of its offset
    sub-chunk's first data page become all-ones. Applied at test time to a copy;
    no mutated database is committed."""
    off_s, data_len = mss_negative_target(decoded)
    if off_s["meta"]["comp"]["alg"] not in (0, 1) or off_s["meta"]["numPages"] == 0:
        die(f"{MSS_NEGATIVE_ID}: segment 1 offsets must occupy pages, got {off_s['meta']}")
    page = off_s["meta"]["startPageIdx"]
    abs_off = page * PAGE_SIZE
    pristine = decode_segment(off_s, db_bytes, "UINT64")
    validate_dictionary_offsets(pristine, data_len)
    replacement = b"\xff" * 8
    mutated = bytearray(db_bytes)
    mutated[abs_off:abs_off + 8] = replacement
    mutated = bytes(mutated)
    check = outcomes(mutated, MSS_DB, "dictionary-validation",
                     target={"seg": off_s, "dataLength": data_len})
    if not check.get("validationRaises") and not check.get("offsetsDecodeRaises"):
        die(f"{MSS_NEGATIVE_ID}: dictionary validation accepted the corrupt offsets: {check}")
    if check.get("firstOffsets") == list(pristine[:4]):
        die(f"{MSS_NEGATIVE_ID}: mutation did not change the decoded offsets")
    start1 = segments[1]["startRow"]
    probe = (f"MATCH (n:{MSS_TABLE}) WHERE n.id >= {start1} AND n.id < {start1 + 16} "
             "RETURN n.s;")
    probe_db = tmp_dir / f"probe-{MSS_NEGATIVE_ID}"
    probe_db.write_bytes(mutated)
    rc, out = run_lbug_stdin(binary, probe_db, probe + "\n:quit\n", history_dir,
                             timeout=300, read_only=True)
    if rc is None:
        die(f"{MSS_NEGATIVE_ID}: oracle probe timed out")
    return {
        "id": MSS_NEGATIVE_ID,
        "sourceDb": MSS_DB,
        "section": "data-page",
        "fixtureFile": None,
        "appliedAtTestTime": True,
        "appliedAtTestTimeNote": "tests copy the pristine database into a temporary directory, "
                                 "check originalBytes at absoluteOffset, and write "
                                 "replacementBytes; no mutated copy is committed",
        "segmentIndex": 1,
        "mutation": {"absoluteOffset": abs_off,
                     "sectionRelativeOffset": None,
                     "originalBytes": db_bytes[abs_off:abs_off + 8].hex(),
                     "replacementBytes": replacement.hex(),
                     "note": f"first 8 bytes of the {MSS_TABLE}.s segment 1 dictionary-offset "
                             f"sub-chunk's first data page (page {page}, "
                             f"{CODEC_NAMES[off_s['meta']['comp']['alg']]} u64 offsets; the "
                             f"words decode to offsets {list(pristine[:4])}) -> all-ones"},
        "expectedFailureStage": "dictionary validation of segment 1: decoded offsets must be "
                                "monotonic and stay within that segment's dictionary data "
                                f"buffer ({data_len} bytes); a morsel reaching row "
                                f"{start1} fails before any of its bytes are copied",
        "decoderCheck": check,
        "probe": probe,
        "oracle": oracle_observation(rc, out, probe_db),
    }


def generate_mss(binary: Path, history_dir: Path, tmp_dir: Path) -> tuple:
    """Builds, verifies, and captures the multi-segment string database into
    FIXTURE_ROOT/MSS_DB; returns (manifest entry, negative record)."""
    values = mss_values()
    builds = []
    for attempt in ("build", "rebuild"):
        build_dir = tmp_dir / f"mss-{attempt}"
        build_dir.mkdir()
        db_path = build_dir / MSS_DB
        build_mss_db(binary, db_path, history_dir, tmp_dir, values)
        builds.append(db_path)
    data = builds[0].read_bytes()
    again = builds[1].read_bytes()
    decoded = decode_database(data, MSS_DB)
    excluded = non_reproducible_ranges(decoded)
    if non_reproducible_ranges(decode_database(again, MSS_DB)) != excluded:
        die(f"{MSS_DB}: rebuild has a different catalog or metadata geometry")
    differing = differing_outside(data, again, excluded)
    if differing:
        die(f"{MSS_DB}: rebuild differs in {differing} bytes outside {excluded}")
    tfacts = table_facts(decoded, data)
    segments = mss_string_segments(decoded)
    if len(segments) < MSS_MIN_SEGMENTS:
        die(f"{MSS_DB}: string column has {len(segments)} segments, "
            f"need at least {MSS_MIN_SEGMENTS}")
    checksum = values_checksum(values)
    if values_checksum(mss_decoded_values(tfacts)) != checksum:
        die(f"{MSS_DB}: decoded string column disagrees with the recipe values")

    shutil.rmtree(FIXTURE_ROOT / MSS_DB, ignore_errors=True)
    (FIXTURE_ROOT / MSS_DB).mkdir(parents=True)
    (FIXTURE_ROOT / MSS_DB / MSS_DB).write_bytes(data)
    captures = mss_captures(binary, builds[0], history_dir, segments)
    if builds[0].read_bytes() != data:
        die(f"{MSS_DB}: read-only captures changed the database")
    table_id = tfacts[MSS_TABLE]["tableID"]
    mss_cross_check(captures, values, table_id, segments)
    negative = mss_negative(binary, history_dir, tmp_dir, data, decoded, segments)

    entry = {
        "description": f"{MSS_TABLE} node table ({MSS_ROWS} rows, one node group) whose STRING "
                       f"column chunk native v0.22.1 splits into {len(segments)} segments, "
                       "each with its own dictionary; the smallest COPY + CHECKPOINT shape "
                       "found with at least three segments",
        "generatedAt": date.today().isoformat(),
        "recipe": {
            "statements": mss_script("<csv>"),
            "csv": f"header 'id,s'; one line per id 0..{MSS_ROWS - 1} in id order; an "
                   "empty s field loads as NULL",
            "rows": MSS_ROWS,
            "seed": MSS_SEED,
            "valueGenerator": f"Python random.Random({MSS_SEED}); per row in id order: "
                              f"randrange({MSS_NULL_ONE_IN}) == 0 -> NULL, else "
                              f"{MSS_VALUE_BYTES} x choice('{MSS_ALPHABET}')",
            "thresholdSearch": "row count decides the split on the COPY path (segments land at "
                               "about 51-57K rows whatever the value length); 2,048 x 200-byte, "
                               "32,768 x 32-byte, and 49,152 x 16-byte shapes stay one "
                               "segment, 65,536 x 16-byte gives two",
        },
        "rowOrderFacts": {f"{MSS_DB}.{MSS_TABLE}": "offset == n.id (single-threaded COPY)"},
        "header": decoded["header"],
        "dbFile": {"path": f"{MSS_DB}/{MSS_DB}", "size": len(data),
                   "sha256": sha256_bytes(data)},
        "walOrShadowFiles": [],
        "reproducibility": {
            "excludedByteRanges": excluded,
            "verifiedAtGeneration": "a second build from the same recipe matched every byte "
                                    "outside the excluded ranges",
        },
        "tables": public_table_facts(tfacts),
        "stringColumn": MSS_TABLE + ".s",
        "stringSegments": segments,
        "valuesChecksum": checksum,
        "captures": captures,
    }
    return entry, negative


def check_mss(manifest: dict) -> None:
    """Offline verification of the multi-segment string database entry."""
    entry = manifest["databases"][MSS_DB]
    path = FIXTURE_ROOT / entry["dbFile"]["path"]
    data = path.read_bytes()
    if entry["dbFile"]["sha256"] != sha256_bytes(data) or entry["dbFile"]["size"] != len(data):
        die(f"{MSS_DB}: shipped database bytes disagree with the manifest record")
    leftovers = sorted(p.name for p in (FIXTURE_ROOT / MSS_DB).glob(MSS_DB + ".*"))
    if leftovers or entry["walOrShadowFiles"]:
        die(f"{MSS_DB}: pending artifacts present: {leftovers}")
    decoded = decode_database(data, MSS_DB)
    if entry["reproducibility"]["excludedByteRanges"] != non_reproducible_ranges(decoded):
        die(f"{MSS_DB}: reproducibility exclusions drifted from the shipped geometry")
    tfacts = table_facts(decoded, data)
    if json.dumps(entry["tables"], sort_keys=True) != \
            json.dumps(public_table_facts(tfacts), sort_keys=True):
        die(f"{MSS_DB}: recorded table facts drifted from the shipped bytes")
    segments = mss_string_segments(decoded)
    if segments != entry["stringSegments"]:
        die(f"{MSS_DB}: recorded string segments drifted from the shipped bytes")
    if len(segments) < 2:
        die(f"{MSS_DB}: the string column must have more than one segment")
    checksum = values_checksum(mss_decoded_values(tfacts))
    if checksum != entry["valuesChecksum"] or values_checksum(mss_values()) != checksum:
        die(f"{MSS_DB}: values checksum disagrees with the decode or the recipe")
    captures = []
    for rc in entry["captures"]:
        columns, rows = check_capture_rows(rc)
        captures.append(dict(rc, columns=columns, rows=rows))
    mss_cross_check(captures, mss_values(), tfacts[MSS_TABLE]["tableID"], segments)

    record = next((n for n in manifest["negatives"] if n["id"] == MSS_NEGATIVE_ID), None)
    if record is None or not record.get("appliedAtTestTime") or record["fixtureFile"]:
        die(f"{MSS_NEGATIVE_ID}: missing, or not marked as applied at test time")
    mut = record["mutation"]
    abs_off = mut["absoluteOffset"]
    original = bytes.fromhex(mut["originalBytes"])
    if data[abs_off:abs_off + len(original)] != original:
        die(f"{MSS_NEGATIVE_ID}: recorded original bytes do not match the pristine db")
    off_s, data_len = mss_negative_target(decoded)
    if off_s["meta"]["startPageIdx"] * PAGE_SIZE != abs_off:
        die(f"{MSS_NEGATIVE_ID}: offset no longer names segment 1's offset page")
    mutated = bytearray(data)
    mutated[abs_off:abs_off + len(original)] = bytes.fromhex(mut["replacementBytes"])
    recomputed = outcomes(bytes(mutated), MSS_DB, "dictionary-validation",
                          target={"seg": off_s, "dataLength": data_len})
    if json.dumps(recomputed, sort_keys=True) != json.dumps(record["decoderCheck"],
                                                            sort_keys=True):
        die(f"{MSS_NEGATIVE_ID}: offline decoder check drifted from the manifest")


def generate_mss_only() -> int:
    """Regenerates only the multi-segment string database and merges its entry,
    negative, coverage, and files into the existing manifest; the other
    fixtures stay byte-identical."""
    binary = oracle_binary()
    verify_oracle(binary)
    target_commit()
    manifest = json.loads(MANIFEST.read_text())
    tmp_dir = Path(tempfile.mkdtemp(prefix="lbug-node-scan-mss-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()
    entry, negative = generate_mss(binary, history_dir, tmp_dir)
    manifest["databases"][MSS_DB] = entry
    manifest["negatives"] = [n for n in manifest["negatives"]
                             if n["id"] != MSS_NEGATIVE_ID] + [negative]
    manifest["coverage"] = {"checks": coverage_checks(manifest)}
    gaps = required_coverage_gaps(manifest["coverage"]["checks"])
    if gaps:
        die("generated coverage falls short:\n  " + "\n  ".join(gaps))
    # Keep the existing entries in place so the merge only adds or updates records.
    files = {rel: rec for rel, rec in manifest["files"].items()
             if (FIXTURE_ROOT / rel).is_file()}
    record_tree_files(files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    shutil.rmtree(tmp_dir, ignore_errors=True)
    print(f"generated {MSS_DB}: {entry['dbFile']['size']} bytes, "
          f"{len(entry['stringSegments'])} string segments")
    return 0


# ---------------------------------------------------------------------------
# LIST/ARRAY scan database (change 109, D7): scan-list-db
# ---------------------------------------------------------------------------
# Native v0.22.1 stores a LIST or ARRAY column chunk as ListChunkData
# (src/storage/table/list_chunk_data.cpp): the parent chunk carries only the
# null side-chunk, then three serialized children in this order: a UINT32 size
# chunk, the child data chunk (recursively of the child type), and a UINT64
# offset chunk holding END offsets into that segment's own child data chunk.
# Row i spans child values [end[i] - size[i], end[i]). Null rows keep their
# stored size/end but native never reads their range.

LIST_DB = "scan-list-db"
LIST_TABLE = "L"
LIST_ROWS = 3000
LIST_SEED = 10901
LIST_UPDATE_SEED = 10902
LIST_NULL_P = 0.05
LIST_EMPTY_P = 0.05
LIST_ELEMENT_NULL_P = 0.05
LIST_LONG_LI = {7: 5000, 300: 20000, 1200: 40000, 2200: 60000, 2800: 30000}
LIST_LONG_LS = {2100: 3000}
LIST_STRING_ALPHABET = "abcxyzé☃ü字Z9-_"
LIST_FIXED_STRINGS = ("", "héllo wörld ☃", "字字字", "Z")
LIST_VALUES_FILE = f"{LIST_DB}/expected-values.json"
LIST_VALUES_SCHEMA = "ladybug4j.list-scan-expected-values/1"
LIST_NEGATIVE_IDS = ["list-size-exceeds-end", "list-end-beyond-children", "array-wrong-size",
                     "list-later-morsel-corruption", "list-offset-overflow"]
UINT64_SIGN_BIT = 1 << 63

# Column name -> type. A type is a leaf name ("INT64", "INT32", "BOOL", "DATE",
# "STRING") or ("LIST", child) / ("ARRAY", child, size).
LIST_COLUMNS = [
    ("li", ("LIST", "INT64")),
    ("ls", ("LIST", "STRING")),
    ("lb", ("LIST", "BOOL")),
    ("ld", ("LIST", "DATE")),
    ("lll", ("LIST", ("LIST", "INT64"))),
    ("a2", ("ARRAY", "INT64", 2)),
    ("as2", ("ARRAY", "STRING", 2)),
    ("la", ("LIST", ("ARRAY", "INT64", 2))),
    ("al", ("ARRAY", ("LIST", "INT64"), 2)),
    ("li32", ("LIST", "INT32")),
]


def recipe_type_string(t) -> str:
    if isinstance(t, str):
        return t
    if t[0] == "LIST":
        return recipe_type_string(t[1]) + "[]"
    return recipe_type_string(t[1]) + f"[{t[2]}]"


def list_ddl() -> str:
    cols = ", ".join(f"{n} {recipe_type_string(t)}" for n, t in LIST_COLUMNS)
    return f"CREATE NODE TABLE {LIST_TABLE}(id INT64, {cols}, PRIMARY KEY(id));"


def decoded_type_string(t) -> str:
    """Native LogicalType::toString for the decoded catalog/chunk type tuples."""
    lt, ph, _, extra = t
    if extra is not None and extra[0] == "LIST":
        return decoded_type_string(extra[1]) + "[]"
    if extra is not None and extra[0] == "ARRAY":
        return decoded_type_string(extra[1]) + f"[{extra[2]}]"
    return lt


class ListValueGenerator:
    """Seeded value generator; every draw goes through one random.Random in a
    fixed order, so the recipe is a pure function of the seed."""

    def __init__(self, seed: int):
        self.rng = random.Random(seed)

    def maybe_null(self, make, p=LIST_ELEMENT_NULL_P):
        return None if self.rng.random() < p else make()

    def int64(self):
        return self.rng.randint(-1000, 1000)

    def int32(self):
        if self.rng.random() < 0.03:
            return self.rng.choice((-(1 << 31), (1 << 31) - 1))
        return self.rng.randint(-50, 50)

    def boolean(self):
        return self.rng.random() < 0.5

    def date_days(self):
        return self.rng.randint(-20000, 20000)

    def string(self):
        if self.rng.random() < 0.15:
            return self.rng.choice(LIST_FIXED_STRINGS)
        return "".join(self.rng.choice(LIST_STRING_ALPHABET)
                       for _ in range(self.rng.randint(0, 12)))

    def leaf(self, t):
        return {"INT64": self.int64, "INT32": self.int32, "BOOL": self.boolean,
                "DATE": self.date_days, "STRING": self.string}[t]()

    def value(self, t, max_len=6):
        """A non-null value of type t (lists may be empty; elements may be null)."""
        if isinstance(t, str):
            return self.leaf(t)
        if t[0] == "ARRAY":
            out = [self.maybe_null(lambda: self.value(t[1], 4)) for _ in range(t[2])]
            if not isinstance(t[1], str) and all(e is None for e in out):
                # Native v0.22.1 rejects an all-NULL literal for an ARRAY of LIST
                # ("Unsupported casting function from INT64 to LIST", with or without CAST).
                out[0] = []
            return out
        if self.rng.random() < LIST_EMPTY_P / (1 - LIST_NULL_P):
            return []
        return [self.maybe_null(lambda: self.value(t[1], 4))
                for _ in range(self.rng.randint(1, max_len))]

    def top(self, t):
        return self.maybe_null(lambda: self.value(t), LIST_NULL_P)

    def long_list(self, count: int, leaf):
        return [None if self.rng.random() < 0.01 else leaf() for _ in range(count)]


def list_base_rows() -> list:
    """Rows as inserted, in id order: [id, <one value per LIST_COLUMNS entry>]."""
    gen = ListValueGenerator(LIST_SEED)
    rows = []
    for rid in range(LIST_ROWS):
        row = [rid]
        for name, t in LIST_COLUMNS:
            if name == "li" and rid in LIST_LONG_LI:
                row.append(gen.long_list(LIST_LONG_LI[rid], lambda: gen.rng.randrange(1 << 20)))
            elif name == "ls" and rid in LIST_LONG_LS:
                row.append(gen.long_list(LIST_LONG_LS[rid], gen.string))
            else:
                row.append(gen.top(t))
        rows.append(row)
    return rows


def list_literal(v, t) -> str:
    """Cypher literal for a recipe value. Recipe strings never contain quotes,
    backslashes, commas, or brackets, so no escaping is needed."""
    if v is None:
        return "NULL"
    if isinstance(t, str):
        if t in ("INT64", "INT32"):
            return str(v)
        if t == "BOOL":
            return "true" if v else "false"
        if t == "DATE":
            return f"date('{date.fromordinal(v + EPOCH_ORDINAL).isoformat()}')"
        if any(c in v for c in "'\\,[]{}\"\n"):
            raise AssertionError(f"recipe string {v!r} needs escaping")
        return "'" + v + "'"
    return "[" + ",".join(list_literal(e, t[1]) for e in v) + "]"


def list_updates(base_rows: list) -> list:
    """The native SET statements of the second session, as (id, column, value)."""
    gen = ListValueGenerator(LIST_UPDATE_SEED)
    col = {name: i + 1 for i, (name, _) in enumerate(LIST_COLUMNS)}

    def first_null(name, lo, hi):
        return next(r for r in range(lo, hi) if base_rows[r][col[name]] is None)

    def ints(n):
        return [gen.int64() for _ in range(n)]

    out = [
        (5, "li", ints(9)),                                  # longer
        (6, "li", [gen.int64()]),                            # shorter
        (9, "li", []),                                       # to empty
        (10, "li", None),                                    # to null
        (first_null("li", 20, 2048), "li", [1, 2, 3]),        # from null
        (2050, "li", ints(7) + [None]),                      # second morsel, longer
        (2101, "li", [None, 4]),
        (11, "ls", [gen.string() for _ in range(8)] + ["héllo wörld ☃"]),
        (12, "ls", []),
        (13, "ls", None),
        (first_null("ls", 20, 2048), "ls", ["é", "☃", ""]),
        (2060, "ls", [gen.string() for _ in range(6)]),
        (14, "lll", [[1, 2, 3], [], None, [None, 5], ints(4)]),
        (15, "lll", []),
        (16, "lll", None),
        (first_null("lll", 20, 2048), "lll", [[7]]),
        (2070, "lll", [[1], [], None]),
        # lb is the one column whose child data chunk (BOOLEAN_BITPACKING, one page of
        # 32,768 values) can absorb a second copy of its values, so its checkpoint runs
        # in place and shifts every range of the segment past the stale old values.
        (5, "lb", [True, False, True, True, False, True, None]),
        (6, "lb", None),
        (first_null("lb", 20, 2048), "lb", [True]),
        (2050, "lb", []),
        (17, "a2", [11, None]),
        (first_null("a2", 20, 2048), "a2", [21, 22]),
        (18, "la", [[1, 2], None, [None, 3]]),
        (19, "al", [[1, 2, 3, 4], None]),
    ]
    seen = set()
    for rid, name, _ in out:
        if (rid, name) in seen:
            raise AssertionError(f"duplicate update {rid}.{name}")
        seen.add((rid, name))
    return out


def list_update_statements(updates: list) -> list:
    types = dict(LIST_COLUMNS)
    return [f"MATCH (n:{LIST_TABLE}) WHERE n.id = {rid} SET n.{name} = "
            f"{list_literal(v, types[name])};" for rid, name, v in updates]


def list_rows() -> list:
    """Expected rows after the native updates, in id order."""
    rows = list_base_rows()
    col = {name: i + 1 for i, (name, _) in enumerate(LIST_COLUMNS)}
    for rid, name, v in list_updates(rows):
        rows[rid][col[name]] = v
    return rows


def list_create_statements(rows: list) -> list:
    statements = []
    batch = []

    def flush():
        if batch:
            statements.append("CREATE " + ", ".join(batch) + ";")
            batch.clear()

    for row in rows:
        props = [f"id: {row[0]}"] + [f"{name}: {list_literal(v, t)}"
                                     for (name, t), v in zip(LIST_COLUMNS, row[1:])]
        node = f"(:{LIST_TABLE} {{{', '.join(props)}}})"
        if row[0] in LIST_LONG_LI or row[0] in LIST_LONG_LS:
            flush()
            batch.append(node)
            flush()
        else:
            batch.append(node)
            if len(batch) == 50:
                flush()
    flush()
    return statements


def list_value_coverage(rows: list) -> dict:
    """Per-column counts of the required value shapes; every column must have
    null parents, empty lists (LIST only), and null elements."""
    out = {}
    for ci, (name, t) in enumerate(LIST_COLUMNS, start=1):
        vals = [r[ci] for r in rows]
        non_null = [v for v in vals if v is not None]
        rec = {"nullParents": sum(v is None for v in vals),
               "emptyLists": sum(1 for v in non_null if v == []),
               "parentsWithNullElements": sum(1 for v in non_null if None in v),
               "totalElements": sum(len(v) for v in non_null),
               "maxElements": max(len(v) for v in non_null)}
        if rec["nullParents"] == 0 or rec["parentsWithNullElements"] == 0 or \
                (t[0] == "LIST" and rec["emptyLists"] == 0):
            die(f"{LIST_DB}.{name}: recipe misses a required value shape: {rec}")
        if t[0] == "ARRAY" and any(len(v) != t[2] for v in non_null):
            die(f"{LIST_DB}.{name}: an array value has the wrong size")
        out[name] = rec
    return out


def list_script(rows: list) -> tuple:
    """(session-1 script, session-2 script)."""
    create = "\n".join([list_ddl()] + list_create_statements(rows)) + "\nCHECKPOINT;\n"
    updates = "\n".join(list_update_statements(list_updates(rows))) + "\nCHECKPOINT;\n"
    return create, updates


def build_list_db(binary: Path, db_path: Path, history_dir: Path, tmp_dir: Path) -> None:
    create, updates = list_script(list_base_rows())
    tag = f"{db_path.parent.name}-{db_path.name}"
    run_lbug_script(binary, db_path, create + ":quit\n", history_dir, tmp_dir, f"{tag}-create")
    assert_clean_close(db_path)
    run_lbug_script(binary, db_path, updates + ":quit\n", history_dir, tmp_dir, f"{tag}-update")
    assert_clean_close(db_path)


# --- recursive decoding ------------------------------------------------------

def segment_nulls(seg: dict, db_bytes: bytes) -> list:
    n = seg["meta"]["numValues"]
    if seg["nullMeta"] is None:
        return [False] * n
    nulls = decode_null_chunk(seg, db_bytes)
    if len(nulls) != n:
        raise AssertionError(f"null chunk has {len(nulls)} values for a {n}-value chunk")
    return nulls


def decode_chunk_values(seg: dict, db_bytes: bytes) -> list:
    """Decode one serialized ColumnChunkData (any level) into Python values,
    None for null; lists/arrays recurse into their own child data chunk."""
    t = seg["type"]
    logical, physical = t[0], t[1]
    n = seg["meta"]["numValues"]
    nulls = segment_nulls(seg, db_bytes)
    if physical == "STRUCT":
        _, children = seg["sub"]
        child_values = [decode_chunk_values(c, db_bytes) for c in children]
        names = t[3][1] if t[3] is not None else []
        union = logical == "UNION"
        out = []
        for i in range(n):
            if nulls[i]:
                out.append(None)
                continue
            if union:
                tag = child_values[0][i]
                members = [name for name, _ in names[1:]]
                if tag is None or not 0 <= tag < len(members):
                    raise AssertionError(f"union row {i}: tag {tag} names no member")
                out.append({"tag": members[tag], "value": child_values[tag + 1][i]})
            else:
                out.append([child_values[k][i] for k in range(len(children))])
        return out
    if physical in ("LIST", "ARRAY"):
        ranges = list_ranges(seg, db_bytes)
        _, _, data_s, _ = seg["sub"]
        child = decode_chunk_values(data_s, db_bytes)
        out = []
        for i in range(n):
            if nulls[i]:
                out.append(None)
                continue
            start, end = ranges["starts"][i], ranges["ends"][i]
            if not 0 <= start <= end <= len(child):
                raise AssertionError(f"row {i}: range [{start}, {end}) outside the "
                                     f"{len(child)}-value child chunk")
            if physical == "ARRAY" and end - start != t[3][2]:
                raise AssertionError(f"row {i}: array size {end - start} != {t[3][2]}")
            out.append(child[start:end])
        return out
    if physical == "STRING":
        rows, offsets, data = decode_string_dictionary(seg, db_bytes)
        validate_dictionary_offsets(offsets, len(data))
        if len(rows) != n:
            raise AssertionError(f"string chunk decodes {len(rows)} of {n} values")
        return [None if nl else v.decode("utf-8") for v, nl in zip(rows, nulls)]
    values = decode_segment(seg, db_bytes, physical)
    if len(values) != n:
        raise AssertionError(f"{logical} chunk decodes {len(values)} of {n} values")
    if physical == "BOOL":
        return [None if nl else bool(v) for v, nl in zip(values, nulls)]
    if physical in ("INT64", "INT32", "INT16", "UINT16", "UINT32", "UINT8"):
        return [None if nl else v for v, nl in zip(values, nulls)]
    raise AssertionError(f"leaf type {logical}/{physical} is not decoded here")


def list_ranges(seg: dict, db_bytes: bytes) -> dict:
    """Raw stored sizes and end offsets of one LIST/ARRAY chunk (every row,
    null rows included), with start = end - size computed unsigned."""
    _, size_s, data_s, off_s = seg["sub"]
    n = seg["meta"]["numValues"]
    sizes = decode_segment(size_s, db_bytes, "UINT32")
    ends = decode_segment(off_s, db_bytes, "UINT64")
    if len(sizes) != n or len(ends) != n:
        raise AssertionError(f"size/offset chunks hold {len(sizes)}/{len(ends)} values "
                             f"for {n} rows")
    return {"sizes": sizes, "ends": ends, "starts": [e - s for e, s in zip(ends, sizes)],
            "childCount": data_s["meta"]["numValues"]}


def meta_summary(meta: dict) -> dict:
    if meta is None:
        return None
    alg = meta["comp"]["alg"]
    return {"numValues": meta["numValues"], "codec": CODEC_NAMES.get(alg, f"UNKNOWN({alg})"),
            "startPageIdx": meta["startPageIdx"], "numPages": meta["numPages"]}


def chunk_layout(seg: dict) -> dict:
    """Recursive per-chunk layout: main/null metadata plus size/offset/data
    children for LIST/ARRAY and index/dictionary children for STRING."""
    out = {"logicalType": decoded_type_string(seg["type"]),
           "main": meta_summary(seg["meta"]),
           "null": meta_summary(seg["nullMeta"])}
    if seg["sub"] is not None and seg["sub"][0] == "list":
        _, size_s, data_s, off_s = seg["sub"]
        out["size"] = meta_summary(size_s["meta"])
        out["sizeHasNullChunk"] = size_s["nullMeta"] is not None
        out["offset"] = meta_summary(off_s["meta"])
        out["offsetHasNullChunk"] = off_s["nullMeta"] is not None
        out["data"] = chunk_layout(data_s)
    elif seg["sub"] is not None and seg["sub"][0] == "str":
        _, idx_s, doff_s, ddata_s = seg["sub"]
        out["index"] = meta_summary(idx_s["meta"])
        out["dictionaryOffsets"] = meta_summary(doff_s["meta"])
        out["dictionaryData"] = meta_summary(ddata_s["meta"])
    return out


def list_column_segments(decoded: dict, column: str) -> list:
    tid = tables_by_name(decoded)[LIST_TABLE]
    groups = decoded["walker"][tid]["groups"]
    if len(groups) != 1:
        die(f"{LIST_DB}: expected one node group, got {len(groups)}")
    cid = 1 + [n for n, _ in LIST_COLUMNS].index(column)
    return groups[0]["body"]["chunks"][cid]["segments"]


def list_column_facts(decoded: dict, db_bytes: bytes, tfacts: dict) -> dict:
    props = {p["name"]: p for p in tfacts[LIST_TABLE]["properties"]}
    out = {}
    for name, t in LIST_COLUMNS:
        segs = list_column_segments(decoded, name)
        nonconsecutive, nonmonotonic = [], []
        row = 0
        max_end = 0
        for seg in segs:
            r = list_ranges(seg, db_bytes)
            prev_end = 0
            for i in range(seg["meta"]["numValues"]):
                if r["starts"][i] != prev_end:
                    nonconsecutive.append(row + i)
                if r["ends"][i] < prev_end:
                    nonmonotonic.append(row + i)
                prev_end = r["ends"][i]
                max_end = max(max_end, r["ends"][i])
            row += seg["meta"]["numValues"]
        out[name] = {
            "columnID": props[name]["columnID"],
            "logicalType": decoded_type_string(segs[0]["type"]),
            "chunks": [dict(chunk_layout(s), segmentIndex=si) for si, s in enumerate(segs)],
            "childSegments": len(segs),
            "nonconsecutiveRows": nonconsecutive,
            "nonmonotonicEndRows": nonmonotonic,
            "maxEndOffset": max_end,
        }
    return out


def list_decoded_rows(decoded: dict, db_bytes: bytes) -> list:
    columns = []
    tid = tables_by_name(decoded)[LIST_TABLE]
    chunks = decoded["walker"][tid]["groups"][0]["body"]["chunks"]
    ids = []
    for seg in chunks[0]["segments"]:
        ids.extend(decode_chunk_values(seg, db_bytes))
    if ids != list(range(LIST_ROWS)):
        die(f"{LIST_DB}: decoded ids are not 0..{LIST_ROWS - 1} in offset order")
    for name, _ in LIST_COLUMNS:
        vals = []
        for seg in list_column_segments(decoded, name):
            vals.extend(decode_chunk_values(seg, db_bytes))
        columns.append(vals)
    return [[rid] + [c[rid] for c in columns] for rid in ids]


# --- rendering and captures --------------------------------------------------

def list_render(v, t, top=True):
    """The CLI's CSV-mode rendering; NULL renders empty (top-level NULL is then
    parsed to None by parse_csv_output)."""
    if v is None:
        return None if top else ""
    if isinstance(t, str):
        if t in ("INT64", "INT32"):
            return str(v)
        if t == "BOOL":
            return "True" if v else "False"
        if t == "DATE":
            return date.fromordinal(v + EPOCH_ORDINAL).isoformat()
        return v
    return "[" + ",".join(list_render(e, t[1], False) for e in v) + "]"


def list_captures(binary: Path, db_path: Path, history_dir: Path) -> list:
    caps = [capture_query(binary, db_path, history_dir, f"count-{LIST_TABLE}",
                          f"MATCH (n:{LIST_TABLE}) RETURN count(n);"),
            capture_query(binary, db_path, history_dir, f"table-info-{LIST_TABLE}",
                          f"CALL table_info('{LIST_TABLE}') RETURN *;")]
    for name, _ in LIST_COLUMNS:
        caps.append(capture_query(binary, db_path, history_dir, f"column-{LIST_TABLE}-{name}",
                                  f"MATCH (n:{LIST_TABLE}) RETURN n.id, n.{name} ORDER BY n.id;"))
    return caps


def list_cross_check(captures: list, rows: list) -> None:
    by_label = {c["label"]: with_rows(c) for c in captures}
    check_counts(by_label[f"count-{LIST_TABLE}"], LIST_ROWS)
    info = by_label[f"table-info-{LIST_TABLE}"]
    types = {r[1]: r[2] for r in info["rows"]}
    want = {"id": "INT64", **{n: recipe_type_string(t) for n, t in LIST_COLUMNS}}
    if types != want:
        die(f"{LIST_DB}: table_info types {types} != declared {want}")
    for ci, (name, t) in enumerate(LIST_COLUMNS, start=1):
        cap = by_label[f"column-{LIST_TABLE}-{name}"]
        if len(cap["rows"]) != LIST_ROWS:
            die(f"{cap['label']}: {len(cap['rows'])} rows, expected {LIST_ROWS}")
        for rid, (got_id, got) in enumerate(cap["rows"]):
            if got_id != str(rid):
                die(f"{cap['label']}: row {rid} has id {got_id}")
            exp = list_render(rows[rid][ci], t)
            if got != exp:
                die(f"{cap['label']}: id {rid}: native {got!r} != expected {exp!r}")


def list_values_document(rows: list) -> bytes:
    doc = {"schema": LIST_VALUES_SCHEMA, "table": LIST_TABLE,
           "columns": ["id"] + [n for n, _ in LIST_COLUMNS], "rows": rows}
    return (json.dumps(doc, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")


# --- negatives -----------------------------------------------------------------

def encode_value_patch(db_bytes: bytes, meta: dict, physical: str, index: int, new_value: int):
    """Byte patch storing new_value at value index of a chunk, honouring its
    codec. Returns (absoluteOffset, original, replacement) or None when the
    codec cannot represent the value in place."""
    comp = meta["comp"]
    alg = comp["alg"]
    width = {"BOOL": 1, "UINT8": 1, "UINT16": 2, "UINT32": 4, "UINT64": 8}[physical]
    if alg == 0:
        per_page = PAGE_SIZE // width
        page = meta["startPageIdx"] + index // per_page
        off = page * PAGE_SIZE + (index % per_page) * width
        if not 0 <= new_value < (1 << (8 * width)):
            return None
        return off, db_bytes[off:off + width], new_value.to_bytes(width, "little")
    if alg == 2 and width == 1:
        # BOOLEAN_BITPACKING: one bit per value, LSB first within each page.
        per_page = PAGE_SIZE * 8
        page = meta["startPageIdx"] + index // per_page
        bit = index % per_page
        off = page * PAGE_SIZE + (bit >> 3)
        mask = 1 << (bit & 7)
        orig = db_bytes[off:off + 1]
        new = (orig[0] | mask) if new_value else (orig[0] & ~mask)
        return off, orig, bytes([new])
    if alg == 1:
        info = packing_info(comp, physical)
        bw = info["bitWidth"]
        if bw == 0 or info["hasNegative"]:
            return None
        raw = new_value - info["offset"]
        if not 0 <= raw < (1 << bw):
            return None
        per_page = PAGE_SIZE * 8 // bw
        page = meta["startPageIdx"] + index // per_page
        bit = (index % per_page) * bw
        first, last = bit // 8, (bit + bw - 1) // 8
        base = page * PAGE_SIZE
        orig = db_bytes[base + first:base + last + 1]
        word = int.from_bytes(orig, "little")
        shift = bit - first * 8
        mask = ((1 << bw) - 1) << shift
        word = (word & ~mask) | (raw << shift)
        return base + first, orig, word.to_bytes(len(orig), "little")
    return None


def apply_patch(db_bytes: bytes, patch) -> bytes:
    off, orig, repl = patch
    mutated = bytearray(db_bytes)
    if mutated[off:off + len(orig)] != orig:
        raise AssertionError("patch original bytes do not match")
    mutated[off:off + len(repl)] = repl
    return bytes(mutated)


def list_violation(db_bytes: bytes, column: str):
    """First range violation of a top-level LIST/ARRAY column in row order,
    checked the way a scan must preflight each non-null parent: unsigned end
    offset representable as int64, size <= end, end <= the segment's child
    count, and ARRAY size == declared size. Returns None when all rows pass."""
    decoded = decode_database(db_bytes, LIST_DB)
    row = 0
    for si, seg in enumerate(list_column_segments(decoded, column)):
        n = seg["meta"]["numValues"]
        nulls = segment_nulls(seg, db_bytes)
        r = list_ranges(seg, db_bytes)
        t = seg["type"]
        for i in range(n):
            if nulls[i]:
                continue
            size, end = r["sizes"][i], r["ends"][i]
            condition = None
            if end >= UINT64_SIGN_BIT:
                condition = "endOffsetNotRepresentableAsInt64"
            elif size > end:
                condition = "sizeExceedsEndOffset"
            elif end > r["childCount"]:
                condition = "endOffsetBeyondChildDomain"
            elif t[1] == "ARRAY" and size != t[3][2]:
                condition = "arraySizeMismatch"
            if condition:
                return {"validationRaises": True, "column": column, "condition": condition,
                        "firstInvalidRow": row + i, "segmentIndex": si, "rowInSegment": i,
                        "morsel": (row + i) // VECTOR_CAPACITY,
                        "size": size, "endOffset": str(end),
                        "segmentChildCount": r["childCount"]}
        row += n
    return None


def list_negative_targets(decoded: dict, db_bytes: bytes, rows: list) -> list:
    """Pick the mutation targets deterministically from the pristine bytes.
    Returns [(id, column, patch, note, expectedFailure)]."""
    li_col = 1 + [n for n, _ in LIST_COLUMNS].index("li")
    # walker offsets are relative to the metadata section
    metadata_base = decoded["header"]["metadataStart"] * PAGE_SIZE
    out = []

    def seg_of(column, rid):
        start = 0
        for si, seg in enumerate(list_column_segments(decoded, column)):
            n = seg["meta"]["numValues"]
            if start <= rid < start + n:
                return si, seg, rid - start
            start += n
        raise AssertionError(rid)

    def pick(column, lo, hi, make):
        for rid in range(lo, hi):
            if rows[rid][1 + [n for n, _ in LIST_COLUMNS].index(column)] is None:
                continue
            si, seg, i = seg_of(column, rid)
            got = make(seg, i)
            if got is not None:
                return rid, si, seg, i, got
        die(f"{LIST_DB}: no {column} row in [{lo}, {hi}) admits the planned mutation")

    def size_beyond_end(seg, i):
        r = list_ranges(seg, db_bytes)
        if r["sizes"][i] == 0:
            return None
        _, size_s, _, _ = seg["sub"]
        p = encode_value_patch(db_bytes, size_s["meta"], "UINT32", i, r["ends"][i] + 1)
        return None if p is None else (p, r)

    rid, si, seg, i, (p, r) = pick("li", 0, VECTOR_CAPACITY, size_beyond_end)
    out.append(("list-size-exceeds-end", "li", rid, si, p,
                f"li row {rid} (segment {si}, row {i}): stored size {r['sizes'][i]} -> "
                f"{r['ends'][i] + 1} = end offset + 1 in the UINT32 size chunk",
                f"preflight of the first morsel: row {rid} size {r['ends'][i] + 1} exceeds its "
                f"end offset {r['ends'][i]} (start would underflow); no row of morsel 0 is "
                "published"))

    def end_beyond_children(seg, i):
        r = list_ranges(seg, db_bytes)
        _, _, _, off_s = seg["sub"]
        target = r["childCount"] + 1
        p = encode_value_patch(db_bytes, off_s["meta"], "UINT64", i, target)
        if p is None:
            return None
        return p, r, target

    rid2, si2, seg2, i2, (p2, r2, t2) = pick("li", 1, VECTOR_CAPACITY, end_beyond_children)
    out.append(("list-end-beyond-children", "li", rid2, si2, p2,
                f"li row {rid2} (segment {si2}, row {i2}): end offset {r2['ends'][i2]} -> {t2} "
                f"= segment child count {r2['childCount']} + 1 in the UINT64 offset chunk",
                f"preflight: row {rid2} end offset {t2} exceeds segment {si2}'s child domain of "
                f"{r2['childCount']} values"))

    def array_size_three(seg, i):
        # end >= 3 keeps size <= end, so the declared-size check is the one that fails
        if list_ranges(seg, db_bytes)["ends"][i] < 3:
            return None
        _, size_s, _, _ = seg["sub"]
        p = encode_value_patch(db_bytes, size_s["meta"], "UINT32", i, 3)
        if p is not None:
            return p, "data"
        if size_s["meta"]["comp"]["alg"] == 3:
            return "constant", "metadata"
        return None

    rid3, si3, seg3, i3, (p3, where3) = pick("a2", 0, LIST_ROWS, array_size_three)
    if p3 == "constant":
        _, size_s, _, _ = seg3["sub"]
        wcomp = size_s["meta"]["comp"]
        off = metadata_base + wcomp["minOffset"]
        orig = db_bytes[off:off + 32]
        repl = struct.pack("<I", 3) + orig[4:16] + struct.pack("<I", 3) + orig[20:32]
        p3 = (off, orig, repl)
        note3 = (f"a2 segment {si3} size chunk is CONSTANT (no pages): its CompressionMetadata "
                 "min and max (16 + 16 bytes, u32 value in the first 4 bytes) 2 -> 3, so every "
                 f"non-null a2 row of the segment, first row {rid3}, stores size 3")
    else:
        note3 = (f"a2 row {rid3} (segment {si3}, row {i3}): stored size 2 -> 3 in the UINT32 "
                 "size chunk")
    out.append(("array-wrong-size", "a2", rid3, si3, p3, note3,
                f"preflight: non-null INT64[2] row {rid3} stores size 3 != declared array "
                "size 2"))

    rid4, si4, seg4, i4, (p4, r4) = pick("li", VECTOR_CAPACITY, LIST_ROWS, size_beyond_end)
    out.append(("list-later-morsel-corruption", "li", rid4, si4, p4,
                f"li row {rid4} (segment {si4}, row {i4}, morsel {rid4 // VECTOR_CAPACITY}): "
                f"stored size {r4['sizes'][i4]} -> {r4['ends'][i4] + 1} = end offset + 1",
                f"morsel 0 (ids 0..{VECTOR_CAPACITY - 1}) scans and publishes; the morsel "
                f"containing row {rid4} fails its preflight entirely (size exceeds end) with "
                "no partial output"))

    # list-offset-overflow: shift the offset chunk's frame of reference by 2^63.
    segs = list_column_segments(decoded, "li")
    off_s = segs[0]["sub"][3]
    comp = off_s["meta"]["comp"]
    first_live = next(r for r in range(segs[0]["meta"]["numValues"])
                      if rows[r][li_col] is not None)
    if comp["alg"] == 0:
        r5 = list_ranges(segs[0], db_bytes)
        p5 = encode_value_patch(db_bytes, off_s["meta"], "UINT64", first_live,
                                UINT64_SIGN_BIT + r5["ends"][first_live])
        note5 = (f"li row {first_live}: UNCOMPRESSED u64 end offset += 2^63")
    elif comp["alg"] == 1:
        mn = struct.unpack_from("<Q", comp["min"], 0)[0]
        mx = struct.unpack_from("<Q", comp["max"], 0)[0]
        info = packing_info(comp, "UINT64")
        if info["hasNegative"] or mx >= UINT64_SIGN_BIT:
            die(f"{LIST_DB}: li offset chunk frame of reference cannot be shifted")
        off = metadata_base + comp["minOffset"]
        orig = db_bytes[off:off + 32]
        repl = (struct.pack("<Q", mn + UINT64_SIGN_BIT) + orig[8:16] +
                struct.pack("<Q", mx + UINT64_SIGN_BIT) + orig[24:32])
        p5 = (off, orig, repl)
        shifted = packing_info({"min": repl[:16], "max": repl[16:]}, "UINT64")
        if shifted["bitWidth"] != info["bitWidth"] or shifted["hasNegative"]:
            die(f"{LIST_DB}: shifted frame of reference changes the bit width: {shifted}")
        note5 = (f"li segment 0 offset chunk (INTEGER_BITPACKING, bit width {info['bitWidth']}, "
                 f"frame of reference {info['offset']}): CompressionMetadata min {mn} -> "
                 f"{mn + UINT64_SIGN_BIT} and max {mx} -> {mx + UINT64_SIGN_BIT} (u64 in the "
                 "first 8 bytes of each 16-byte field). Native IntegerBitpacking<uint64_t>::"
                 "getPackingInfo compares unsigned, so the bit width stays "
                 f"{shifted['bitWidth']} and the frame of reference becomes {shifted['offset']} "
                 f"(min + 2^63): every end offset of segment 0 decodes as stored packed value + "
                 f"{shifted['offset']}, i.e. original - {info['offset']} + {shifted['offset']} "
                 ">= 2^63. A data-page patch cannot reach 2^63 because the packed width bounds "
                 "each value to frame of reference + 2^width - 1; a signed reading of the "
                 "patched min/max sees negative values and derives a different packing")
    else:
        die(f"{LIST_DB}: li offset chunk codec {comp['alg']} not handled")
    out.append(("list-offset-overflow", "li", first_live, 0, p5, note5,
                f"preflight: row {first_live} end offset >= 2^63 (unsigned); an unsigned-aware "
                "conversion rejects it before any signed arithmetic or child read"))
    return out


def list_negatives(binary: Path, history_dir: Path, tmp_dir: Path, db_bytes: bytes,
                   decoded: dict, rows: list) -> list:
    for name, _ in LIST_COLUMNS:
        if list_violation(db_bytes, name) is not None:
            die(f"{LIST_DB}.{name}: pristine bytes already violate the range checks")
    records = []
    for neg_id, column, rid, si, patch, note, expected in \
            list_negative_targets(decoded, db_bytes, rows):
        mutated = apply_patch(db_bytes, patch)
        check = list_violation(mutated, column)
        if check is None or check["firstInvalidRow"] != rid:
            die(f"{neg_id}: decoder does not flag row {rid}: {check}")
        if neg_id == "list-later-morsel-corruption" and check["morsel"] < 1:
            die(f"{neg_id}: corrupted row is not in a later morsel")
        probe = f"MATCH (n:{LIST_TABLE}) WHERE n.id = {rid} RETURN n.{column};"
        probe_db = tmp_dir / f"probe-{neg_id}"
        probe_db.write_bytes(mutated)
        rc, out = run_lbug_stdin(binary, probe_db, probe + "\n:quit\n", history_dir,
                                 timeout=120, read_only=True)
        off, orig, repl = patch
        records.append({
            "id": neg_id,
            "sourceDb": LIST_DB,
            "fixtureFile": None,
            "appliedAtTestTime": True,
            "appliedAtTestTimeNote": "tests copy the pristine database into a temporary "
                                     "directory, check originalBytes at absoluteOffset, and "
                                     "write replacementBytes; no mutated copy is committed",
            "column": column,
            "targetRow": rid,
            "segmentIndex": si,
            "mutation": {"absoluteOffset": off, "originalBytes": orig.hex(),
                         "replacementBytes": repl.hex(), "note": note},
            "expectedFailure": expected,
            "decoderCheck": check,
            "probe": probe,
            "oracle": oracle_observation(rc, out, probe_db),
        })
    return records


def check_list_negatives(manifest: dict, data: bytes) -> None:
    records = {n["id"]: n for n in manifest["negatives"] if n.get("sourceDb") == LIST_DB}
    if sorted(records) != sorted(LIST_NEGATIVE_IDS):
        die(f"{LIST_DB}: negative set {sorted(records)} != {sorted(LIST_NEGATIVE_IDS)}")
    for neg_id, record in records.items():
        if not record.get("appliedAtTestTime") or record["fixtureFile"] is not None:
            die(f"{neg_id}: must be applied at test time with no fixture file")
        mut = record["mutation"]
        patch = (mut["absoluteOffset"], bytes.fromhex(mut["originalBytes"]),
                 bytes.fromhex(mut["replacementBytes"]))
        if data[patch[0]:patch[0] + len(patch[1])] != patch[1]:
            die(f"{neg_id}: recorded original bytes do not match the pristine db")
        check = list_violation(apply_patch(data, patch), record["column"])
        if json.dumps(check, sort_keys=True) != json.dumps(record["decoderCheck"],
                                                           sort_keys=True):
            die(f"{neg_id}: offline decoder check drifted from the manifest")


# --- generation and check ------------------------------------------------------

def list_non_reproducible_ranges(decoded: dict, db_bytes: bytes) -> list:
    """non_reproducible_ranges plus every page on the serialized free list
    (FreeSpaceManager::serializeInternal, free_space_manager.cpp:147-160): the
    update checkpoint frees the pages rewritten out of place and the
    session-1 catalog/metadata pages, which keep stale bytes no reader decodes."""
    header = decoded["header"]
    _, _, free, _, _ = read_metadata(section_slice(db_bytes, header, "metadata"), 0,
                                     header["metadataNumPages"])
    out = non_reproducible_ranges(decoded)
    for start, num in sorted(free):
        out.append({"range": [start * PAGE_SIZE, (start + num) * PAGE_SIZE],
                    "reason": f"free page range [{start}, {start + num}) on the page manager's "
                              "free list"})
    return out


def generate_list(binary: Path, history_dir: Path, tmp_dir: Path) -> tuple:
    """Builds, verifies, and captures scan-list-db into FIXTURE_ROOT/LIST_DB;
    returns (manifest entry, negative records)."""
    base = list_base_rows()
    rows = list_rows()
    coverage = list_value_coverage(rows)
    builds = []
    for attempt in ("build", "rebuild"):
        build_dir = tmp_dir / f"list-{attempt}"
        build_dir.mkdir()
        db_path = build_dir / LIST_DB
        build_list_db(binary, db_path, history_dir, tmp_dir)
        builds.append(db_path)
    data = builds[0].read_bytes()
    again = builds[1].read_bytes()
    decoded = decode_database(data, LIST_DB)
    excluded = list_non_reproducible_ranges(decoded, data)
    if list_non_reproducible_ranges(decode_database(again, LIST_DB), again) != excluded:
        die(f"{LIST_DB}: rebuild has a different catalog, metadata, or free-page geometry")
    differing = differing_outside(data, again, excluded)
    if differing:
        die(f"{LIST_DB}: rebuild differs in {differing} bytes outside {excluded}")
    tfacts = table_facts(decoded, data)
    if list_decoded_rows(decoded, data) != rows:
        die(f"{LIST_DB}: decoded values disagree with the recipe after updates")
    lfacts = list_column_facts(decoded, data, tfacts)
    if not any(c["nonconsecutiveRows"] for c in lfacts.values()):
        die(f"{LIST_DB}: the native updates left every range consecutive")

    shutil.rmtree(FIXTURE_ROOT / LIST_DB, ignore_errors=True)
    (FIXTURE_ROOT / LIST_DB).mkdir(parents=True)
    (FIXTURE_ROOT / LIST_DB / LIST_DB).write_bytes(data)
    (FIXTURE_ROOT / LIST_VALUES_FILE).write_bytes(list_values_document(rows))
    captures = list_captures(binary, builds[0], history_dir)
    if builds[0].read_bytes() != data:
        die(f"{LIST_DB}: read-only captures changed the database")
    list_cross_check(captures, rows)
    negatives = list_negatives(binary, history_dir, tmp_dir, data, decoded, rows)
    updates = list_update_statements(list_updates(base))
    entry = {
        "description": f"{LIST_TABLE} node table ({LIST_ROWS} rows, one node group, two "
                       "2,048-row morsels) with LIST/ARRAY columns over INT64/INT32/BOOL/DATE/"
                       "STRING leaves, nested LIST/ARRAY, null/empty parents, null elements and "
                       "long lists; checkpointed native SET updates leave nonconsecutive and "
                       "non-monotonic child ranges",
        "generatedAt": date.today().isoformat(),
        "recipe": {
            "statements": (list_ddl() + "\n-- session 1: " +
                           f"{len(list_create_statements(base))} multi-row CREATE statements "
                           f"(50 rows each; long-list rows {sorted(set(LIST_LONG_LI) | set(LIST_LONG_LS))} "
                           "alone), ids 0.."
                           f"{LIST_ROWS - 1} in order, then CHECKPOINT; :quit\n-- session 2: "
                           f"the {len(updates)} SET statements in recipe.updates, then "
                           "CHECKPOINT; :quit"),
            "seed": LIST_SEED,
            "updateSeed": LIST_UPDATE_SEED,
            "rows": LIST_ROWS,
            "valueGenerator": (
                f"Python random.Random({LIST_SEED}), one draw sequence over rows in id order "
                "and columns in declaration order. Top-level value: NULL with p=0.05, else a "
                "non-null value. LIST: empty with overall p=0.05, else 1..6 elements (nested "
                "levels 1..4); ARRAY: exactly the declared size. Each element NULL with "
                "p=0.05; an ARRAY of LIST whose elements all drew NULL gets [] as its first "
                "element, because native v0.22.1 rejects an all-NULL INT64[][2] literal "
                "('Unsupported casting function from INT64 to LIST', also under CAST). Leaves: INT64 randint(-1000, 1000); INT32 randint(-50, 50) or, with "
                "p=0.03, -2^31 or 2^31-1; BOOL random() < 0.5; DATE days randint(-20000, "
                "20000); STRING with p=0.15 one of "
                f"{list(LIST_FIXED_STRINGS)} else 0..12 chars from '{LIST_STRING_ALPHABET}'. "
                f"Long lists: li rows {LIST_LONG_LI} (elements randrange(2^20), NULL with "
                f"p=0.01) and ls rows {LIST_LONG_LS} (strings as above, NULL with p=0.01). "
                f"Updates draw from random.Random({LIST_UPDATE_SEED}). The exact generator is "
                "list_base_rows/list_updates in tools/generate-node-scan-fixtures.py; the "
                "resulting values are in valuesFile."),
            "updates": updates,
            "valueCoverage": coverage,
        },
        "rowOrderFacts": {f"{LIST_DB}.{LIST_TABLE}": "offset == n.id (multi-row CREATE in id "
                                                     "order; the decoded id column is 0..2999 "
                                                     "in offset order)"},
        "header": decoded["header"],
        "dbFile": {"path": f"{LIST_DB}/{LIST_DB}", "size": len(data),
                   "sha256": sha256_bytes(data)},
        "walOrShadowFiles": [],
        "reproducibility": {
            "excludedByteRanges": excluded,
            "verifiedAtGeneration": "a second build from the same recipe matched every byte "
                                    "outside the excluded ranges",
        },
        "tables": public_table_facts(tfacts),
        "listColumns": lfacts,
        "listColumnsNotes": [
            "chunks[*] is one entry per on-disk segment of the top-level column chunk; each "
            "segment owns its size (UINT32), offset (UINT64 end offsets), null, and child data "
            "chunks, and its row ranges index only into its own child data chunk",
            "childSegments = number of top-level segments = number of independent child "
            "domains",
            "nonconsecutiveRows: ids whose stored start (end - size, every row incl. null rows, "
            "raw stored values) differs from the previous row's stored end in the same segment "
            "(0 before the first row of a segment); nonmonotonicEndRows: ids whose stored end "
            "is below the previous row's stored end",
            "maxEndOffset: the largest stored end offset over all rows and segments",
        ],
        "valuesFile": LIST_VALUES_FILE,
        "captures": captures,
    }
    return entry, negatives


def check_list(manifest: dict) -> None:
    """Offline verification of the scan-list-db entry, its values file, its
    captures, and its test-time negatives."""
    entry = manifest["databases"][LIST_DB]
    data = (FIXTURE_ROOT / entry["dbFile"]["path"]).read_bytes()
    if entry["dbFile"]["sha256"] != sha256_bytes(data) or entry["dbFile"]["size"] != len(data):
        die(f"{LIST_DB}: shipped database bytes disagree with the manifest record")
    leftovers = sorted(p.name for p in (FIXTURE_ROOT / LIST_DB).glob(LIST_DB + ".*"))
    if leftovers or entry["walOrShadowFiles"]:
        die(f"{LIST_DB}: pending artifacts present: {leftovers}")
    decoded = decode_database(data, LIST_DB)
    if entry["reproducibility"]["excludedByteRanges"] != list_non_reproducible_ranges(decoded,
                                                                                     data):
        die(f"{LIST_DB}: reproducibility exclusions drifted from the shipped geometry")
    tfacts = table_facts(decoded, data)
    if json.dumps(entry["tables"], sort_keys=True) != \
            json.dumps(public_table_facts(tfacts), sort_keys=True):
        die(f"{LIST_DB}: recorded table facts drifted from the shipped bytes")
    lfacts = list_column_facts(decoded, data, tfacts)
    if json.dumps(entry["listColumns"], sort_keys=True) != json.dumps(lfacts, sort_keys=True):
        die(f"{LIST_DB}: recorded list column facts drifted from the shipped bytes")
    if not any(c["nonconsecutiveRows"] for c in lfacts.values()):
        die(f"{LIST_DB}: no nonconsecutive range")
    rows = list_rows()
    if entry["recipe"]["updates"] != list_update_statements(list_updates(list_base_rows())):
        die(f"{LIST_DB}: recorded updates drifted from the recipe")
    if entry["recipe"]["valueCoverage"] != list_value_coverage(rows):
        die(f"{LIST_DB}: recorded value coverage drifted from the recipe")
    if list_decoded_rows(decoded, data) != rows:
        die(f"{LIST_DB}: decoded values disagree with the recipe")
    values_doc = (FIXTURE_ROOT / entry["valuesFile"]).read_bytes()
    if values_doc != list_values_document(rows):
        die(f"{LIST_DB}: {entry['valuesFile']} disagrees with the recipe")
    captures = []
    for rc in entry["captures"]:
        columns, crow = check_capture_rows(rc)
        captures.append(dict(rc, columns=columns, rows=crow))
    list_cross_check(captures, rows)
    check_list_negatives(manifest, data)


def generate_list_only() -> int:
    """Regenerates only scan-list-db and merges its entry, negatives, coverage,
    and files into the existing manifest; the other fixtures stay byte-identical."""
    binary = oracle_binary()
    verify_oracle(binary)
    target_commit()
    manifest = json.loads(MANIFEST.read_text())
    tmp_dir = Path(tempfile.mkdtemp(prefix="lbug-node-scan-list-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()
    entry, negatives = generate_list(binary, history_dir, tmp_dir)
    manifest["databases"][LIST_DB] = entry
    manifest["negatives"] = [n for n in manifest["negatives"]
                             if n.get("sourceDb") != LIST_DB] + negatives
    manifest["coverage"] = {"checks": coverage_checks(manifest)}
    gaps = required_coverage_gaps(manifest["coverage"]["checks"])
    if gaps:
        die("generated coverage falls short:\n  " + "\n  ".join(gaps))
    files = {rel: rec for rel, rec in manifest["files"].items()
             if (FIXTURE_ROOT / rel).is_file()}
    record_tree_files(files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    shutil.rmtree(tmp_dir, ignore_errors=True)
    print(f"generated {LIST_DB}: {entry['dbFile']['size']} bytes, child segments "
          f"{ {n: c['childSegments'] for n, c in entry['listColumns'].items()} }")
    return 0



# ---------------------------------------------------------------------------
# STRUCT/MAP/UNION scan database (change 112, D9): scan-struct-db
# ---------------------------------------------------------------------------
# Native v0.22.1 stores a STRUCT chunk as the parent null side-chunk followed by
# row-aligned child chunks in field order (struct_chunk_data.cpp). A UNION is a
# struct whose child 0 is the UINT16 tag (union tag = member index); a MAP is a
# list of the KEY/VALUE struct. A null struct parent masks every field on read
# (setNullFieldsOfNullStructs); unions are excluded, so a null union row is
# distinguished only by the parent null chunk and its active member may be null.

STRUCT_DB = "scan-struct-db"
STRUCT_TABLE = "S"
STRUCT_ROWS = 3000
STRUCT_SEED = 11201
STRUCT_UPDATE_SEED = 11202
STRUCT_NULL_P = 0.05
STRUCT_STRING_ALPHABET = "abcxyzé☃ü字Z9-_"
STRUCT_FIXED_STRINGS = ("", "héllo wörld ☃", "字字字", "Z")
STRUCT_VALUES_FILE = f"{STRUCT_DB}/expected-values.json"
STRUCT_VALUES_SCHEMA = "ladybug4j.struct-scan-expected-values/1"

STRUCT_COLUMNS = [
    ("st", ("STRUCT", [("a", "INT64"), ("b", "STRING"), ("c", ("LIST", "INT64"))])),
    ("ns", ("STRUCT", [
        ("x", ("STRUCT", [("y", "INT64"), ("z", "STRING")])),
        ("arr", ("ARRAY", "INT64", 2)),
        ("l", ("LIST", "INT64"))])),
    ("los", ("LIST", ("STRUCT", [("k", "INT64"), ("v", "STRING")]))),
    ("aos", ("ARRAY", ("STRUCT", [("k", "INT64"), ("v", "STRING")]), 2)),
    ("mp", ("MAP", "STRING", "INT64")),
    ("mpl", ("MAP", "INT64", ("LIST", "STRING"))),
    ("u", ("UNION", [("x", "INT64"), ("y", "STRING")])),
    ("u2", ("UNION", [("a", "INT64"), ("b", "INT64")])),
    ("strs", ("STRUCT", [("s1", "STRING"), ("s2", "STRING"), ("s3", "STRING")])),
    ("u3", ("UNION", [("a", "INT64"), ("b", "INT64"), ("c", "INT64")])),
]


def struct_type_string(t) -> str:
    if isinstance(t, str):
        return t
    if t[0] == "LIST":
        return struct_type_string(t[1]) + "[]"
    if t[0] == "ARRAY":
        return struct_type_string(t[1]) + f"[{t[2]}]"
    if t[0] == "MAP":
        return f"MAP({struct_type_string(t[1])}, {struct_type_string(t[2])})"
    fields = ", ".join(f"{n} {struct_type_string(ft)}" for n, ft in t[1])
    return f"{t[0]}({fields})"


def struct_ddl() -> str:
    cols = ", ".join(f"{n} {struct_type_string(t)}" for n, t in STRUCT_COLUMNS)
    return f"CREATE NODE TABLE {STRUCT_TABLE}(id INT64, {cols}, PRIMARY KEY(id));"


class StructValueGenerator:
    """Seeded value generator over LIST, ARRAY, STRUCT, MAP and UNION types."""

    def __init__(self, seed: int):
        self.rng = random.Random(seed)

    def leaf(self, t):
        if t == "INT64":
            return self.rng.randint(-1000, 1000)
        if t == "INT32":
            return self.rng.randint(-50, 50)
        if t == "BOOL":
            return self.rng.random() < 0.5
        if t == "DATE":
            return self.rng.randint(-20000, 20000)
        if t == "STRING":
            if self.rng.random() < 0.15:
                return self.rng.choice(STRUCT_FIXED_STRINGS)
            return "".join(self.rng.choice(STRUCT_STRING_ALPHABET)
                           for _ in range(self.rng.randint(0, 12)))
        raise AssertionError(f"leaf {t}")

    def maybe_null(self, make, p=0.05):
        return None if self.rng.random() < p else make()

    def value(self, t, depth=0):
        if isinstance(t, str):
            return self.maybe_null(lambda: self.leaf(t))
        kind = t[0]
        if kind == "LIST":
            if self.rng.random() < 0.05:
                return []
            return [self.maybe_null(lambda: self.value(t[1], depth + 1))
                    for _ in range(self.rng.randint(1, 4))]
        if kind == "ARRAY":
            out = [self.maybe_null(lambda: self.value(t[1], depth + 1)) for _ in range(t[2])]
            if not isinstance(t[1], str) and all(e is None for e in out):
                out[0] = self.value(t[1], depth + 1)
            return out
        if kind == "STRUCT":
            return [self.maybe_null(lambda: self.value(ft, depth + 1), 0.1)
                    for _, ft in t[1]]
        if kind == "MAP":
            if self.rng.random() < 0.1:
                return []
            keys = [self.maybe_null(lambda: self.value(t[1], depth + 1), 0.1)
                    for _ in range(self.rng.randint(1, 3))]
            values = [self.maybe_null(lambda: self.value(t[2], depth + 1), 0.15)
                      for _ in range(len(keys))]
            return [[k, v] for k, v in zip(keys, values)]
        if kind == "UNION":
            name, ft = t[1][self.rng.randrange(len(t[1]))]
            return {"tag": name, "value": self.maybe_null(
                lambda: self.value(ft, depth + 1), 0.15)}
        raise AssertionError(f"type {t}")

    def top(self, t):
        return self.maybe_null(lambda: self.value(t), STRUCT_NULL_P)


def struct_slit(v, t, cast_nulls=True) -> str:
    """Cypher literal for a recipe value. A null map value or union member needs
    an explicit CAST because native infers STRING for a bare NULL there."""
    if v is None:
        return f"CAST(NULL AS {struct_type_string(t)})" if cast_nulls else "NULL"
    if isinstance(t, str):
        if t in ("INT64", "INT32"):
            return str(v)
        if t == "BOOL":
            return "true" if v else "false"
        if t == "DATE":
            return f"date('{date.fromordinal(v + EPOCH_ORDINAL).isoformat()}')"
        if any(c in v for c in "'\\,[]{}\"\n"):
            raise AssertionError(f"recipe string {v!r} needs escaping")
        return "'" + v + "'"
    if t[0] in ("LIST", "ARRAY"):
        return "[" + ",".join(struct_slit(e, t[1]) for e in v) + "]"
    if t[0] == "STRUCT":
        parts = [f"{name}: {struct_slit(fv, ft)}" for (name, ft), fv in zip(t[1], v)]
        return "{" + ", ".join(parts) + "}"
    if t[0] == "MAP":
        keys = ",".join(struct_slit(k, t[1], cast_nulls=True) for k, _ in v)
        vals = ",".join(struct_slit(val, t[2], cast_nulls=True) for _, val in v)
        return f"map([{keys}], [{vals}])"
    if t[0] == "UNION":
        name, ft = next(f for f in t[1] if f[0] == v["tag"])
        return f"union_value({name} := {struct_slit(v['value'], ft, cast_nulls=True)})"
    raise AssertionError(f"type {t}")


def struct_mpl_value(rid: int):
    """A MAP(INT64, STRING[]) value without null members: native v0.22.1's MAP
    bind mis-casts a type-changeable nested value list against the key type."""
    if rid % 11 == 0:
        return None
    if rid % 7 == 0:
        return []
    if rid % 5 == 0:
        return [[rid % 4, ["a", "b"]], [rid % 4, ["c"]]]
    return [[rid % 4, ["v" + str(rid % 3), "w" + str(rid % 2)]]]


def struct_base_rows() -> list:
    gen = StructValueGenerator(STRUCT_SEED)
    rows = []
    for rid in range(STRUCT_ROWS):
        row = [rid]
        for name, t in STRUCT_COLUMNS:
            row.append(struct_mpl_value(rid) if name == "mpl" else gen.top(t))
        rows.append(row)
    # Deterministic shapes the random draws do not guarantee.
    rows[1][1] = None
    rows[1][5] = []
    rows[1][6] = []
    rows[1][7] = None
    rows[1][9] = None
    rows[2][1] = [None, None, None]
    rows[2][7] = {"tag": "x", "value": None}
    rows[2][8] = {"tag": "b", "value": None}
    rows[2][5] = [["k", 1], ["k", 2]]
    rows[2][6] = [[7, ["a", "b"]]]
    rows[3][1] = [4, None, [None]]
    rows[3][7] = {"tag": "y", "value": "why"}
    rows[3][8] = {"tag": "a", "value": 9}
    rows[4][3] = [[None, None]]
    rows[4][4] = [[1, None], [2, "x"]]
    rows[5][6] = []
    for rid in range(STRUCT_ROWS):
        row = rows[rid]
        if row[7] is not None and rid not in (1, 2, 3):
            row[7] = {"tag": "x" if rid % 2 == 0 else "y",
                      "value": 3 * rid if rid % 2 == 0 else f"u{rid}"}
        if row[8] is not None and rid not in (1, 2, 3):
            row[8] = {"tag": "b" if rid % 3 == 0 else "a", "value": rid}
        if row[10] is not None:
            row[10] = {"tag": ("a", "b", "c")[rid % 3], "value": rid}
    return rows


def struct_updates() -> list:
    """The native SET statements of the second session, as (id, column, value)."""
    return [
        (1, "st", None),
        (1, "u", {"tag": "y", "value": "later"}),
        (2050, "mp", [["a", 5], ["a", 6]]),
        (2050, "los", [[8, "upd"]]),
        (3, "ns", None),
        (2, "aos", [[0, "q"], [0, "q"]]),
    ]


def struct_update_statements(updates=None) -> list:
    if updates is None:
        updates = struct_updates()
    types = dict(STRUCT_COLUMNS)
    return [f"MATCH (n:{STRUCT_TABLE}) WHERE n.id = {rid} SET n.{name} = "
            f"{'NULL' if v is None else struct_slit(v, types[name])};"
            for rid, name, v in updates]


def struct_rows() -> list:
    rows = struct_base_rows()
    col = {name: i + 1 for i, (name, _) in enumerate(STRUCT_COLUMNS)}
    for rid, name, v in struct_updates():
        rows[rid][col[name]] = v
    return rows


# The lbug v0.22.1 shell truncates an input line at 4096 bytes, and a multi-row
# CREATE holding several MAP literals mis-binds their type-changeable list
# arguments in this release, so each node is its own single-line CREATE. The
# batching is part of the recipe.
STRUCT_LINE_BUDGET = 3800


def struct_create_statements(rows: list) -> list:
    statements = []
    for row in rows:
        props = [f"id: {row[0]}"] + [
            f"{name}: " + ("NULL" if v is None else struct_slit(v, t))
            for (name, t), v in zip(STRUCT_COLUMNS, row[1:])]
        statement = f"CREATE (:{STRUCT_TABLE} {{{', '.join(props)}}});"
        if len(statement) > STRUCT_LINE_BUDGET:
            die(f"{STRUCT_DB}: row {row[0]} does not fit one shell input line")
        statements.append(statement)
    return statements


def struct_value_coverage(rows: list) -> dict:
    out = {}
    for ci, (name, t) in enumerate(STRUCT_COLUMNS, start=1):
        vals = [r[ci] for r in rows]
        out[name] = {
            "nullParents": sum(v is None for v in vals),
            "type": struct_type_string(t),
        }
    return out


def struct_column_segments(decoded: dict, column: str) -> list:
    tid = tables_by_name(decoded)[STRUCT_TABLE]
    groups = decoded["walker"][tid]["groups"]
    if len(groups) != 1:
        die(f"{STRUCT_DB}: expected one node group, got {len(groups)}")
    cid = 1 + [n for n, _ in STRUCT_COLUMNS].index(column)
    return groups[0]["body"]["chunks"][cid]["segments"]


def struct_decoded_rows(decoded: dict, db_bytes: bytes) -> list:
    tid = tables_by_name(decoded)[STRUCT_TABLE]
    chunks = decoded["walker"][tid]["groups"][0]["body"]["chunks"]
    ids = []
    for seg in chunks[0]["segments"]:
        ids.extend(decode_chunk_values(seg, db_bytes))
    if ids != list(range(STRUCT_ROWS)):
        die(f"{STRUCT_DB}: decoded ids are not 0..{STRUCT_ROWS - 1} in offset order")
    columns = []
    for name, _ in STRUCT_COLUMNS:
        vals = []
        for seg in struct_column_segments(decoded, name):
            vals.extend(decode_chunk_values(seg, db_bytes))
        columns.append(vals)
    return [[rid] + [c[rid] for c in columns] for rid in ids]


def struct_script(rows: list) -> tuple:
    create = "\n".join([struct_ddl()] + struct_create_statements(rows)) + "\nCHECKPOINT;\n"
    updates = "\n".join(struct_update_statements()) + "\nCHECKPOINT;\n"
    return create, updates


def build_struct_db(binary: Path, db_path: Path, history_dir: Path, tmp_dir: Path) -> None:
    create, updates = struct_script(struct_base_rows())
    tag = f"{db_path.parent.name}-{db_path.name}"
    run_lbug_script(binary, db_path, create + ":quit\n", history_dir, tmp_dir, f"{tag}-create")
    assert_clean_close(db_path)
    run_lbug_script(binary, db_path, updates + ":quit\n", history_dir, tmp_dir, f"{tag}-update")
    assert_clean_close(db_path)


def struct_non_reproducible_ranges(decoded: dict, data: bytes) -> list:
    """scan-struct-db exclusions. Besides the database ID and the free-page list,
    the whole catalog and metadata page ranges are excluded: compression
    metadata stores min/max in 16-byte buffers and native leaves the unused bytes
    of a UINT16/UINT8 field uninitialized, so those pages differ between builds.
    The decoded catalog and every table fact are compared across builds instead."""
    header = decoded["header"]
    out = [
        {"range": [28, 44], "reason": "header databaseID UUID"},
        # Page zero bytes 49.. are stale uninitialized bytes in this release; only the u32
        # dataFileNumPages at offset 45 is authoritative.
        {"range": [49, PAGE_SIZE], "reason": "stale uninitialized bytes of header page zero"},
        {"range": [header["catalogStart"] * PAGE_SIZE,
                   (header["catalogStart"] + header["catalogNumPages"]) * PAGE_SIZE],
         "reason": "catalog pages: uninitialized compression-metadata padding for 16-bit fields"},
        {"range": [header["metadataStart"] * PAGE_SIZE,
                   (header["metadataStart"] + header["metadataNumPages"]) * PAGE_SIZE],
         "reason": "metadata pages: the same compression-metadata padding"},
    ]
    for record in list_non_reproducible_ranges(decoded, data):
        if "free page range" in record["reason"]:
            out.append(record)
    return sorted(out, key=lambda record: record["range"][0])


def struct_render_value(v, t) -> str:
    """Native CSV rendering of one nested value (empty for null)."""
    if v is None:
        return ""
    if isinstance(t, str):
        if t in ("INT64", "INT32"):
            return str(v)
        if t == "BOOL":
            return "true" if v else "false"
        return v
    if t[0] in ("LIST", "ARRAY"):
        return "[" + ",".join(struct_render_value(e, t[1]) for e in v) + "]"
    if t[0] == "STRUCT":
        return "{" + ", ".join(
            f"{name}: {struct_render_value(fv, ft)}" for (name, ft), fv in zip(t[1], v)) + "}"
    if t[0] == "MAP":
        return "{" + ", ".join(
            f"{struct_render_value(k, t[1])}={struct_render_value(val, t[2])}"
            for k, val in v) + "}"
    if t[0] == "UNION":
        _, ft = next(f for f in t[1] if f[0] == v["tag"])
        return struct_render_value(v["value"], ft)
    raise AssertionError(f"type {t}")


def chunks_for(decoded: dict) -> dict:
    tid = tables_by_name(decoded)[STRUCT_TABLE]
    chunks = decoded["walker"][tid]["groups"][0]["body"]["chunks"]
    return {name: chunks[1 + i]["segments"] for i, (name, _) in enumerate(STRUCT_COLUMNS)}


def struct_captures(binary: Path, db_path: Path, history_dir: Path) -> list:
    caps = [capture_query(binary, db_path, history_dir, f"count-{STRUCT_TABLE}",
                          f"MATCH (n:{STRUCT_TABLE}) RETURN count(n);"),
            capture_query(binary, db_path, history_dir, f"table-info-{STRUCT_TABLE}",
                          f"CALL table_info('{STRUCT_TABLE}') RETURN *;")]
    for name, _ in STRUCT_COLUMNS:
        caps.append(capture_query(
            binary, db_path, history_dir, f"column-{STRUCT_TABLE}-{name}",
            f"MATCH (n:{STRUCT_TABLE}) RETURN n.id, n.{name} ORDER BY n.id;"))
    for name in ("u", "u2", "u3"):
        caps.append(capture_query(
            binary, db_path, history_dir, f"union-tag-{STRUCT_TABLE}-{name}",
            f"MATCH (n:{STRUCT_TABLE}) RETURN n.id, union_tag(n.{name}) ORDER BY n.id;"))
    return caps


def struct_cross_check(captures: list, rows: list) -> None:
    """Native CSV output must equal the recipe rendered the way native renders."""
    by_label = {c["label"]: with_rows(c) for c in captures}
    check_counts(by_label[f"count-{STRUCT_TABLE}"], STRUCT_ROWS)
    info = by_label[f"table-info-{STRUCT_TABLE}"]
    types = {r[1]: r[2] for r in info["rows"]}
    want = {"id": "INT64", **{n: struct_type_string(t) for n, t in STRUCT_COLUMNS}}
    if types != want:
        die(f"{STRUCT_DB}: table_info types {types} != declared {want}")
    for ci, (name, t) in enumerate(STRUCT_COLUMNS, start=1):
        cap = by_label[f"column-{STRUCT_TABLE}-{name}"]
        if len(cap["rows"]) != STRUCT_ROWS:
            die(f"{cap['label']}: {len(cap['rows'])} rows, expected {STRUCT_ROWS}")
        for rid, (got_id, got) in enumerate(cap["rows"]):
            if got_id != str(rid):
                die(f"{cap['label']}: row {rid} has id {got_id}")
            exp = struct_render_value(rows[rid][ci], t)
            if (got or "") != exp:
                die(f"{cap['label']}: id {rid}: native {got!r} != expected {exp!r}")
    for name in ("u", "u2", "u3"):
        ci = 1 + [n for n, _ in STRUCT_COLUMNS].index(name)
        t = dict(STRUCT_COLUMNS)[name]
        cap = by_label[f"union-tag-{STRUCT_TABLE}-{name}"]
        for rid, (got_id, got) in enumerate(cap["rows"]):
            value = rows[rid][ci]
            exp = "" if value is None else value["tag"]
            if (got or "") != exp:
                die(f"{cap['label']}: id {rid}: native tag {got!r} != expected {exp!r}")


def struct_negative_records(decoded: dict, data: bytes) -> list:
    """Two test-time byte mutations of the pristine database, recorded in the
    manifest and applied by the Java fixture test to a temporary copy."""
    tid = tables_by_name(decoded)[STRUCT_TABLE]
    chunks = decoded["walker"][tid]["groups"][0]["body"]["chunks"]

    def record(ident, column, mutation, stage):
        return {
            "id": ident,
            "sourceDb": STRUCT_DB,
            "column": column,
            "section": "data-page",
            "fixtureFile": None,
            "appliedAtTestTime": True,
            "appliedAtTestTimeNote": "tests copy the pristine database into a temporary "
                                     "directory, check originalBytes at absoluteOffset, and "
                                     "write replacementBytes; no mutated copy is committed",
            "mutation": mutation,
            "expectedFailureStage": stage,
        }

    # A union tag out of range in a late row of the last segment of S.u.
    cid = 1 + [n for n, _ in STRUCT_COLUMNS].index("u3")
    segments = chunks[cid]["segments"]
    seg = segments[-1]
    tag = seg["sub"][1][0]
    members = len(seg["sub"][1]) - 1
    index = seg["meta"]["numValues"] - 1
    bad_tag = members
    patch = encode_value_patch(data, tag["meta"], "UINT16", index, bad_tag)
    if patch is None:
        die(f"{STRUCT_DB}.u3: cannot patch the union tag with its codec")
    off, orig, repl = patch
    tag_row = sum(s["meta"]["numValues"] for s in segments[:-1]) + index
    union_negative = record(
        "struct-union-tag-out-of-range", "u3",
        {"absoluteOffset": off, "sectionRelativeOffset": None,
         "originalBytes": orig.hex(), "replacementBytes": repl.hex(),
         "note": f"row {tag_row}'s UINT16 tag in S.u3 segment {len(segments) - 1} "
                 f"({CODEC_NAMES[tag['meta']['comp']['alg']]}) -> {bad_tag}"},
        f"union tag validation of S.u3 row {tag_row}: tag {bad_tag} names no member of "
        f"{members}; the morsel fails before any payload write")

    # A map size greater than its end offset in a late row of the last segment of S.mp.
    cid = 1 + [n for n, _ in STRUCT_COLUMNS].index("mp")
    segments = chunks[cid]["segments"]
    seg = segments[-1]
    size_chunk = seg["sub"][1]
    end_chunk = seg["sub"][3]
    index = seg["meta"]["numValues"] - 1
    ends = decode_segment(end_chunk, data, "UINT64")
    nulls = segment_nulls(seg, data)
    patch = None
    bad_size = 0
    while index > 0:
        if nulls[index]:
            index -= 1
            continue
        end = ends[index]
        candidate = end + 1
        attempt = encode_value_patch(data, size_chunk["meta"], "UINT32", index, candidate)
        if attempt is not None:
            patch = attempt
            bad_size = candidate
            break
        index -= 1
    if patch is None:
        die(f"{STRUCT_DB}.mp: cannot patch the list size with its codec")
    off, orig, repl = patch
    map_row = sum(s["meta"]["numValues"] for s in segments[:-1]) + index
    map_negative = record(
        "struct-map-size-beyond-end", "mp",
        {"absoluteOffset": off, "sectionRelativeOffset": None,
         "originalBytes": orig.hex(), "replacementBytes": repl.hex(),
         "note": f"row {map_row}'s UINT32 size in S.mp segment {len(segments) - 1} -> "
                 f"{bad_size} with end offset {end}"},
        f"map range validation of S.mp row {map_row}: size {bad_size} exceeds end offset "
        f"{end}; the morsel fails before any payload write")
    # A null struct parent over native-written non-null field bytes: set the parent
    # null bit of a row whose field chunks hold values, so the decoder must mask them.
    cid = 1 + [n for n, _ in STRUCT_COLUMNS].index("st")
    seg = chunks[cid]["segments"][0]
    nullmeta = seg["nullMeta"]
    if nullmeta is None:
        die(f"{STRUCT_DB}.st: no parent null chunk to patch")
    nulls = segment_nulls(seg, data)
    row_index = next(i for i, value in enumerate(nulls) if not value)
    patch = encode_value_patch(data, nullmeta, "BOOL", row_index, 1)
    if patch is None:
        die(f"{STRUCT_DB}.st: cannot patch the parent null chunk with its codec")
    off, orig, repl = patch
    null_negative = record(
        "struct-null-parent-over-field-bytes", "st",
        {"absoluteOffset": off, "sectionRelativeOffset": None,
         "originalBytes": orig.hex(), "replacementBytes": repl.hex(),
         "note": f"row {row_index}'s parent null bit in S.st segment 0 -> 1; its field "
                 f"chunks still hold the stored values"},
        f"positive masking case: S.st row {row_index} decodes as a null struct and the "
        f"stored field bytes are not exposed")
    null_negative["expectedOutcome"] = "masked"
    return [union_negative, map_negative, null_negative]


def struct_null_parent_evidence(decoded: dict, data: bytes) -> dict:
    """Rows where native stored non-null field bytes under a null struct parent,
    the native-written case 'Null struct over stored field values' pins."""
    tid = tables_by_name(decoded)[STRUCT_TABLE]
    chunks = decoded["walker"][tid]["groups"][0]["body"]["chunks"]
    out = {}
    for name in ("st", "ns", "los"):
        cid = 1 + [n for n, _ in STRUCT_COLUMNS].index(name)
        count = 0
        samples = []
        for seg in chunks[cid]["segments"]:
            if seg["sub"][0] == "struct":
                parent_nulls = segment_nulls(seg, data)
                children = seg["sub"][1]
            else:
                # A list of struct: the element struct's parent nulls govern its fields.
                element = seg["sub"][2]
                parent_nulls = segment_nulls(element, data)
                children = element["sub"][1]
            scalar = [c for c in children
                      if c["type"][1] not in ("STRUCT", "LIST", "ARRAY")]
            child_nulls = [segment_nulls(c, data) for c in scalar]
            for i, is_null in enumerate(parent_nulls):
                if not is_null:
                    continue
                if any(not cn[i] for cn in child_nulls):
                    count += 1
                    if len(samples) < 3:
                        samples.append(i)
        out[name] = {"nullParentsWithStoredFieldBytes": count, "sampleRows": samples}
    return out


def struct_values_document(rows: list) -> bytes:
    doc = {"schema": STRUCT_VALUES_SCHEMA, "table": STRUCT_TABLE,
           "columns": ["id"] + [n for n, _ in STRUCT_COLUMNS], "rows": rows}
    return (json.dumps(doc, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")


def generate_struct(binary: Path, history_dir: Path, tmp_dir: Path) -> tuple:
    """Builds, verifies, and captures scan-struct-db; returns (manifest entry, negatives)."""
    rows = struct_rows()
    coverage = struct_value_coverage(rows)
    builds = []
    for attempt in ("build", "rebuild"):
        build_dir = tmp_dir / f"struct-{attempt}"
        build_dir.mkdir()
        db_path = build_dir / STRUCT_DB
        build_struct_db(binary, db_path, history_dir, tmp_dir)
        builds.append(db_path)
    data = builds[0].read_bytes()
    again = builds[1].read_bytes()
    decoded = decode_database(data, STRUCT_DB)
    excluded = struct_non_reproducible_ranges(decoded, data)
    again_decoded = decode_database(again, STRUCT_DB)
    if struct_non_reproducible_ranges(again_decoded, again) != excluded:
        die(f"{STRUCT_DB}: rebuild has a different catalog, metadata, or free-page geometry")
    differing = differing_outside(data, again, excluded)
    if differing:
        die(f"{STRUCT_DB}: rebuild differs in {differing} bytes outside {excluded}")
    tfacts = table_facts(decoded, data)
    if public_table_facts(table_facts(again_decoded, again)) != public_table_facts(tfacts):
        die(f"{STRUCT_DB}: the rebuild decodes different table facts")
    if struct_decoded_rows(decoded, data) != rows:
        die(f"{STRUCT_DB}: decoded values disagree with the recipe after updates")

    shutil.rmtree(FIXTURE_ROOT / STRUCT_DB, ignore_errors=True)
    (FIXTURE_ROOT / STRUCT_DB).mkdir(parents=True)
    (FIXTURE_ROOT / STRUCT_DB / STRUCT_DB).write_bytes(data)
    (FIXTURE_ROOT / STRUCT_VALUES_FILE).write_bytes(struct_values_document(rows))
    captures = struct_captures(binary, builds[0], history_dir)
    if builds[0].read_bytes() != data:
        die(f"{STRUCT_DB}: read-only captures changed the database")
    struct_cross_check(captures, rows)
    negatives = struct_negative_records(decoded, data)
    null_parent_field_bytes = struct_null_parent_evidence(decoded, data)
    # One undocumented byte of a UINT16 compression-metadata min/max buffer: both decoders read
    # only the value's width, so mutating the padding must leave every decoded row unchanged.
    cid = 1 + [n for n, _ in STRUCT_COLUMNS].index("u3")
    tag_meta = chunks_for(decoded)["u3"][-1]["sub"][1][0]["meta"]
    # walk_* records offsets relative to the metadata section, not the file.
    padding_offset = decoded["header"]["metadataStart"] * PAGE_SIZE + \
        tag_meta["comp"]["maxOffset"] + 15
    padding_original = data[padding_offset:padding_offset + 1]
    padding_replacement = bytes([padding_original[0] ^ 0xFF])
    mutated = bytearray(data)
    mutated[padding_offset] = padding_replacement[0]
    mutated_bytes = bytes(mutated)
    if struct_decoded_rows(decode_database(mutated_bytes, STRUCT_DB), mutated_bytes) != rows:
        die(f"{STRUCT_DB}: a compression-metadata padding byte changed the decoded rows")
    padding_mutation = {
        "absoluteOffset": padding_offset,
        "originalBytes": padding_original.hex(),
        "replacementBytes": padding_replacement.hex(),
        "column": "u3",
        "note": "last padding byte of the S.u3 tag chunk's 16-byte compression-metadata max "
                "buffer; both the reference decoder and Column.packing metadata read only the "
                "UINT16 width",
    }
    updates = struct_update_statements()
    entry = {
        "description": f"{STRUCT_TABLE} node table ({STRUCT_ROWS} rows, one node group) with "
                       "STRUCT, MAP and UNION columns over INT64/STRING leaves, nested structs, "
                       "list-of-struct, array-of-struct, map values that are lists, null parents, "
                       "null fields, null union members, same-typed union members with tag 1, and "
                       "a struct with several string fields; checkpointed native SET updates "
                       "leave more than one on-disk segment",
        "generatedAt": date.today().isoformat(),
        "recipe": {
            "statements": (struct_ddl() + "\n-- session 1: "
                           f"{len(struct_create_statements(struct_base_rows()))} multi-row CREATE "
                           f"statements (packed under the shell's 4096-byte line limit), ids 0..{STRUCT_ROWS - 1} in order, then "
                           "CHECKPOINT; :quit\n-- session 2: the SET statements in "
                           "recipe.updates, then CHECKPOINT; :quit"),
            "seed": STRUCT_SEED,
            "updateSeed": STRUCT_UPDATE_SEED,
            "rows": STRUCT_ROWS,
            "valueGenerator": (
                f"Python random.Random({STRUCT_SEED}), one draw sequence over rows in id order "
                "and columns in declaration order; then the deterministic overrides in "
                "struct_base_rows (null struct, null fields, null union, valid union with a null "
                "member, duplicate keys, null-valued keys, list-of-struct null elements, every "
                "union member, tag 1 on UNION(a INT64, b INT64)). Values are in valuesFile."),
            "updates": updates,
            "valueCoverage": coverage,
        },
        "rowOrderFacts": {f"{STRUCT_DB}.{STRUCT_TABLE}":
                          "offset == n.id (multi-row CREATE in id order)"},
        "header": decoded["header"],
        "dbFile": {"path": f"{STRUCT_DB}/{STRUCT_DB}", "size": len(data),
                   "sha256": sha256_bytes(data)},
        "walOrShadowFiles": [],
        "reproducibility": {
            "excludedByteRanges": excluded,
            "verifiedAtGeneration": "a second build from the same recipe matched every byte "
                                    "outside the excluded ranges",
        },
        "tables": public_table_facts(tfacts),
        "valuesFile": STRUCT_VALUES_FILE,
        "captures": captures,
        "captureNotes": "one native CSV capture per column plus union_tag for the union columns; "
                        "a union renders only its active member value, so tag nullness comes from "
                        "the union-tag captures and the byte-level decode",
        "nullParentFieldBytes": null_parent_field_bytes,
        "paddingMutation": padding_mutation,
    }
    return entry, negatives


def check_struct(manifest: dict) -> None:
    entry = manifest["databases"][STRUCT_DB]
    data = (FIXTURE_ROOT / entry["dbFile"]["path"]).read_bytes()
    if entry["dbFile"]["sha256"] != sha256_bytes(data) or entry["dbFile"]["size"] != len(data):
        die(f"{STRUCT_DB}: shipped database bytes disagree with the manifest record")
    leftovers = sorted(p.name for p in (FIXTURE_ROOT / STRUCT_DB).glob(STRUCT_DB + ".*"))
    if leftovers or entry["walOrShadowFiles"]:
        die(f"{STRUCT_DB}: pending artifacts present: {leftovers}")
    decoded = decode_database(data, STRUCT_DB)
    if entry["reproducibility"]["excludedByteRanges"] != struct_non_reproducible_ranges(decoded,
                                                                                        data):
        die(f"{STRUCT_DB}: reproducibility exclusions drifted from the shipped geometry")
    tfacts = table_facts(decoded, data)
    if json.dumps(entry["tables"], sort_keys=True) != \
            json.dumps(public_table_facts(tfacts), sort_keys=True):
        die(f"{STRUCT_DB}: recorded table facts drifted from the shipped bytes")
    rows = struct_rows()
    if entry["recipe"]["updates"] != struct_update_statements():
        die(f"{STRUCT_DB}: recorded updates drifted from the recipe")
    if entry["recipe"]["valueCoverage"] != struct_value_coverage(rows):
        die(f"{STRUCT_DB}: recorded value coverage drifted from the recipe")
    if struct_decoded_rows(decoded, data) != rows:
        die(f"{STRUCT_DB}: decoded values disagree with the recipe")
    values_doc = (FIXTURE_ROOT / entry["valuesFile"]).read_bytes()
    if values_doc != struct_values_document(rows):
        die(f"{STRUCT_DB}: {entry['valuesFile']} disagrees with the recipe")
    for rc in entry["captures"]:
        check_capture_rows(rc)
    for record in manifest["negatives"]:
        if record.get("sourceDb") != STRUCT_DB:
            continue
        mutation = record["mutation"]
        offset = mutation["absoluteOffset"]
        original = bytes.fromhex(mutation["originalBytes"])
        if data[offset:offset + len(original)] != original:
            die(f"{record['id']}: recorded original bytes do not match the pristine db")
    if entry["nullParentFieldBytes"] != struct_null_parent_evidence(decoded, data):
        die(f"{STRUCT_DB}: null-parent field-byte evidence drifted from the shipped bytes")
    padding = entry["paddingMutation"]
    offset = padding["absoluteOffset"]
    original = bytes.fromhex(padding["originalBytes"])
    replacement = bytes.fromhex(padding["replacementBytes"])
    if data[offset:offset + len(original)] != original:
        die(f"{STRUCT_DB}: padding-mutation original bytes do not match the pristine db")
    mutated = bytearray(data)
    mutated[offset:offset + len(replacement)] = replacement
    if struct_decoded_rows(decode_database(bytes(mutated), STRUCT_DB), bytes(mutated)) != \
            struct_decoded_rows(decoded, data):
        die(f"{STRUCT_DB}: the padding mutation changed the decoded rows")


def generate_struct_only() -> int:
    """Regenerates only scan-struct-db and merges its entry and files into the manifest."""
    binary = oracle_binary()
    verify_oracle(binary)
    target_commit()
    manifest = json.loads(MANIFEST.read_text())
    tmp_dir = Path(tempfile.mkdtemp(prefix="lbug-node-scan-struct-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()
    entry, negatives = generate_struct(binary, history_dir, tmp_dir)
    manifest["databases"][STRUCT_DB] = entry
    manifest["negatives"] = [n for n in manifest["negatives"]
                             if n.get("sourceDb") != STRUCT_DB] + negatives
    files = {rel: rec for rel, rec in manifest["files"].items()
             if (FIXTURE_ROOT / rel).is_file()}
    record_tree_files(files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    shutil.rmtree(tmp_dir, ignore_errors=True)
    print(f"generated {STRUCT_DB}: {entry['dbFile']['size']} bytes")
    return 0


# ---------------------------------------------------------------------------
# int-widths-db (change 121): every integer width and SERIAL
# ---------------------------------------------------------------------------

INT_DB = "int-widths-db"
INT_TABLE = "I"
INT_CONSTANT_SERIAL_TABLE = "K"
INT_ROWS = 3000
INT_NULL_EVERY = 11
INT_DELETES = [(10, 20), (2040, 2060), (2990, 3000)]
INT_VALUES_FILE = f"{INT_DB}/expected-values.json"
INT_VALUES_SCHEMA = "ladybug4j.int-widths-scan-expected-values/1"
# (type, minimum, maximum) of every integer width.
INT_WIDTH_RANGES = [
    ("INT64", -(2**63), 2**63 - 1), ("INT32", -(2**31), 2**31 - 1),
    ("INT16", -(2**15), 2**15 - 1), ("INT8", -(2**7), 2**7 - 1),
    ("UINT64", 0, 2**64 - 1), ("UINT32", 0, 2**32 - 1),
    ("UINT16", 0, 2**16 - 1), ("UINT8", 0, 2**8 - 1),
]
# Packing case -> the codec native must write for it, and for INTEGER_BITPACKING whether the
# frame of reference uses an offset and sign extension (IntegerBitpacking<T>::getPackingInfo).
INT_CASES = {
    "pos": {"codec": "INTEGER_BITPACKING", "offset": "min", "hasNegative": False},
    # Native's maximum-offset branch is unreachable for min < max (see packing_info), so an
    # all-negative range is stored without an offset.
    "neg": {"codec": "INTEGER_BITPACKING", "offset": "zero", "hasNegative": True},
    "mix": {"codec": "INTEGER_BITPACKING", "offset": "zero", "hasNegative": True},
    "full": {"codec": "UNCOMPRESSED"},
    "const": {"codec": "CONSTANT"},
}


def int_columns() -> list:
    """(column name, type, case) in declaration order after the SERIAL id."""
    out = []
    for type_name, low, _ in INT_WIDTH_RANGES:
        for case in INT_CASES:
            if low == 0 and case in ("neg", "mix"):
                continue
            out.append((f"{type_name.lower()}_{case}", type_name, case))
    return out


def int_value(type_name: str, case: str, column_index: int, row: int):
    """The recipe value of one cell; None is null."""
    if (row + column_index) % INT_NULL_EVERY == 0:
        return None
    _, low, high = next(r for r in INT_WIDTH_RANGES if r[0] == type_name)
    if case == "pos":
        start = high - high // 4
        return start + row % (high - start + 1)
    if case == "neg":
        return -(row % 50) - 1
    if case == "mix":
        bound = min(high // 4, 1000)
        return row % (2 * bound + 1) - bound
    if case == "full":
        return (low, high, low + row % 97, high - row % 97)[row % 4]
    return high - 3


def int_rows() -> list:
    """Every row as [id, values...] in id order, before the deletes."""
    columns = int_columns()
    return [[row] + [int_value(t, case, i, row) for i, (_, t, case) in enumerate(columns)]
            for row in range(INT_ROWS)]


def int_deleted() -> set:
    return {row for start, end in INT_DELETES for row in range(start, end)}


def int_live_rows() -> list:
    deleted = int_deleted()
    return [row for row in int_rows() if row[0] not in deleted]


def int_ddl() -> list:
    columns = ", ".join(f"{name} {type_name}" for name, type_name, _ in int_columns())
    return [f"CREATE NODE TABLE {INT_TABLE}(id SERIAL, {columns}, PRIMARY KEY(id));",
            f"CREATE NODE TABLE {INT_CONSTANT_SERIAL_TABLE}(id SERIAL, v INT8, PRIMARY KEY(id));"]


def int_delete_statement() -> str:
    conditions = " OR ".join(f"(n.id >= {a} AND n.id < {b})" for a, b in INT_DELETES)
    return f"MATCH (n:{INT_TABLE}) WHERE {conditions} DELETE n;"


def build_int_db(binary: Path, db_path: Path, history_dir: Path, tmp_dir: Path) -> None:
    """Session 1 creates both tables, loads I through a serial COPY (a parallel COPY assigns
    rows to offsets in a nondeterministic order; SERIAL ids follow the offsets) and K with one
    row; session 2 deletes INT_DELETES. Each session checkpoints."""
    csv_path = tmp_dir / f"{db_path.parent.name}-{INT_TABLE}.csv"
    with csv_path.open("w", newline="") as handle:
        writer = csv.writer(handle)
        for row in int_rows():
            writer.writerow(["" if v is None else v for v in row[1:]])
    names = ", ".join(name for name, _, _ in int_columns())
    create = "\n".join(int_ddl() + [
        f"COPY {INT_TABLE}({names}) FROM '{csv_path}' (parallel=false);",
        f"CREATE (:{INT_CONSTANT_SERIAL_TABLE} {{v: 7}});",
        "CHECKPOINT;", ":quit", ""])
    tag = f"{db_path.parent.name}-{db_path.name}"
    run_lbug_script(binary, db_path, create, history_dir, tmp_dir, f"{tag}-create")
    assert_clean_close(db_path)
    run_lbug_script(binary, db_path, int_delete_statement() + "\nCHECKPOINT;\n:quit\n",
                    history_dir, tmp_dir, f"{tag}-delete")
    assert_clean_close(db_path)


def int_table_chunks(decoded: dict, table: str) -> list:
    tid = tables_by_name(decoded)[table]
    groups = decoded["walker"][tid]["groups"]
    if len(groups) != 1:
        die(f"{INT_DB}.{table}: expected one node group, got {len(groups)}")
    return groups[0]["body"]["chunks"]


def int_chunk_facts(decoded: dict) -> dict:
    """Per column, each segment's codec, value count, null chunk, and for bit-packing the
    BitpackInfo native derives from the segment's min/max."""
    out = {}
    for table, columns in ((INT_TABLE, [("id", "SERIAL", None)] + int_columns()),
                           (INT_CONSTANT_SERIAL_TABLE, [("id", "SERIAL", None),
                                                        ("v", "INT8", None)])):
        chunks = int_table_chunks(decoded, table)
        facts = {}
        for (name, type_name, case), chunk in zip(columns, chunks):
            physical = "INT64" if type_name == "SERIAL" else type_name
            segments = []
            for seg in chunk["segments"]:
                comp = seg["meta"]["comp"]
                record = {"codec": CODEC_NAMES.get(comp["alg"], f"UNKNOWN({comp['alg']})"),
                          "numValues": seg["meta"]["numValues"],
                          "hasNullChunk": seg["nullMeta"] is not None}
                if comp["alg"] == 1:
                    info = packing_info(comp, physical)
                    record.update({"bitWidth": info["bitWidth"], "offset": str(info["offset"]),
                                   "hasNegative": info["hasNegative"], "min": str(info["min"]),
                                   "max": str(info["max"])})
                elif comp["alg"] == 3:
                    record["value"] = str(decode_storage_value(
                        comp["min"], physical, signed=physical.startswith("INT")))
                segments.append(record)
            facts[name] = {"type": type_name, "case": case, "segments": segments}
        out[table] = facts
    return out


def int_coverage_gaps(chunk_facts: dict) -> list:
    """Every width needs a constant, a bit-packed and an uncompressed chunk with nulls, each case
    its expected codec and frame of reference, and SERIAL a constant and a bit-packed chunk."""
    gaps = []
    by_type = {}
    for table in chunk_facts.values():
        for name, fact in table.items():
            for seg in fact["segments"]:
                by_type.setdefault(fact["type"], []).append(seg)
            if fact["case"] is None:
                continue
            want = INT_CASES[fact["case"]]
            for seg in fact["segments"]:
                if seg["codec"] != want["codec"]:
                    gaps.append(f"{name}: codec {seg['codec']}, expected {want['codec']}")
                elif want["codec"] == "INTEGER_BITPACKING":
                    expected_offset = {"min": seg["min"], "zero": "0"}[want["offset"]]
                    if seg["offset"] != expected_offset or seg["hasNegative"] != \
                            want["hasNegative"]:
                        gaps.append(f"{name}: frame of reference {seg}")
    for type_name, _, _ in INT_WIDTH_RANGES:
        for codec in ("CONSTANT", "INTEGER_BITPACKING", "UNCOMPRESSED"):
            if not any(s["codec"] == codec and s["hasNullChunk"] for s in by_type.get(type_name, [])):
                gaps.append(f"{type_name}: no {codec} chunk with nulls")
    for codec in ("CONSTANT", "INTEGER_BITPACKING"):
        if not any(s["codec"] == codec for s in by_type.get("SERIAL", [])):
            gaps.append(f"SERIAL: no {codec} chunk")
    return gaps


def int_decoded_rows(tfacts: dict) -> list:
    """Live rows [id, values...] decoded from the bytes, skipping deleted offsets."""
    columns = tfacts[INT_TABLE]["nodeGroups"][0]["columns"]
    deleted = int_deleted()
    rows = []
    for offset in range(INT_ROWS):
        if offset in deleted:
            continue
        rows.append([None if c["nulls"][offset] else c["values"][offset] for c in columns])
    return rows


def int_values_document(rows: list) -> bytes:
    """Unsigned and 64-bit values are strings so JSON readers never round them."""
    doc = {"schema": INT_VALUES_SCHEMA, "table": INT_TABLE,
           "columns": [["id", "SERIAL"]] + [[n, t] for n, t, _ in int_columns()],
           "rows": [[None if v is None else str(v) for v in row] for row in rows]}
    return (json.dumps(doc, separators=(",", ":")) + "\n").encode()


def int_captures(binary: Path, db_path: Path, history_dir: Path) -> list:
    names = ", ".join(f"n.{name}" for name, _, _ in int_columns())
    return [
        capture_query(binary, db_path, history_dir, f"count-{INT_TABLE}",
                      f"MATCH (n:{INT_TABLE}) RETURN count(n);"),
        capture_query(binary, db_path, history_dir, f"table-info-{INT_TABLE}",
                      f"CALL table_info('{INT_TABLE}') RETURN *;"),
        capture_query(binary, db_path, history_dir, f"full-projection-{INT_TABLE}",
                      f"MATCH (n:{INT_TABLE}) RETURN id(n), n.id, {names} ORDER BY n.id;"),
        capture_query(binary, db_path, history_dir, f"full-projection-{INT_CONSTANT_SERIAL_TABLE}",
                      f"MATCH (n:{INT_CONSTANT_SERIAL_TABLE}) RETURN id(n), n.id, n.v;"),
    ]


def int_cross_check(captures: list, rows: list, table_id: int) -> None:
    by_label = {c["label"]: with_rows(c) for c in captures}
    check_counts(by_label[f"count-{INT_TABLE}"], len(rows))
    types = {r[1]: r[2] for r in by_label[f"table-info-{INT_TABLE}"]["rows"]}
    want = {"id": "SERIAL", **{n: t for n, t, _ in int_columns()}}
    if types != want:
        die(f"{INT_DB}: table_info types {types} != declared {want}")
    full = by_label[f"full-projection-{INT_TABLE}"]["rows"]
    expected = [[f"{table_id}:{row[0]}"] + [None if v is None else str(v) for v in row]
                for row in rows]
    if full != expected:
        die(f"{INT_DB}: native rows disagree with the recipe (SERIAL id == offset, live rows)")
    constant = by_label[f"full-projection-{INT_CONSTANT_SERIAL_TABLE}"]["rows"]
    if [r[1:] for r in constant] != [["0", "7"]]:
        die(f"{INT_DB}: {INT_CONSTANT_SERIAL_TABLE} rows {constant} != [[0, 7]]")


def generate_int(binary: Path, history_dir: Path, tmp_dir: Path) -> dict:
    """Builds twice, verifies, and captures int-widths-db; returns its manifest entry."""
    builds = []
    for attempt in ("build", "rebuild"):
        build_dir = tmp_dir / f"int-{attempt}"
        build_dir.mkdir()
        db_path = build_dir / INT_DB
        build_int_db(binary, db_path, history_dir, tmp_dir)
        builds.append(db_path)
    data = builds[0].read_bytes()
    again = builds[1].read_bytes()
    decoded = decode_database(data, INT_DB)
    excluded = struct_non_reproducible_ranges(decoded, data)
    again_decoded = decode_database(again, INT_DB)
    if struct_non_reproducible_ranges(again_decoded, again) != excluded:
        die(f"{INT_DB}: rebuild has a different catalog, metadata, or free-page geometry")
    differing = differing_outside(data, again, excluded)
    if differing:
        die(f"{INT_DB}: rebuild differs in {differing} bytes outside {excluded}")
    tfacts = table_facts(decoded, data)
    if public_table_facts(table_facts(again_decoded, again)) != public_table_facts(tfacts):
        die(f"{INT_DB}: the rebuild decodes different table facts")
    rows = int_live_rows()
    if int_decoded_rows(tfacts) != rows:
        die(f"{INT_DB}: decoded values disagree with the recipe")
    chunk_facts = int_chunk_facts(decoded)
    gaps = int_coverage_gaps(chunk_facts)
    if gaps:
        die(f"{INT_DB}: coverage gaps: " + "; ".join(gaps))

    shutil.rmtree(FIXTURE_ROOT / INT_DB, ignore_errors=True)
    (FIXTURE_ROOT / INT_DB).mkdir(parents=True)
    (FIXTURE_ROOT / INT_DB / INT_DB).write_bytes(data)
    (FIXTURE_ROOT / INT_VALUES_FILE).write_bytes(int_values_document(rows))
    captures = int_captures(binary, builds[0], history_dir)
    if builds[0].read_bytes() != data:
        die(f"{INT_DB}: read-only captures changed the database")
    int_cross_check(captures, rows, tfacts[INT_TABLE]["tableID"])
    return {
        "description": f"{INT_TABLE} node table ({INT_ROWS} rows, one node group) with a SERIAL "
                       "primary key and one column per integer width and packing case (positive "
                       "range with offset, all-negative range, mixed-sign range, full-width range, "
                       "constant), nulls in every column, and checkpointed deletes; "
                       f"{INT_CONSTANT_SERIAL_TABLE} holds one row so its SERIAL chunk is constant",
        "generatedAt": date.today().isoformat(),
        "recipe": {
            "statements": int_ddl() + [
                f"COPY {INT_TABLE}(<every column but id>) FROM '<csv of int_rows()>' "
                "(parallel=false);",
                f"CREATE (:{INT_CONSTANT_SERIAL_TABLE} {{v: 7}});", "CHECKPOINT;",
                "-- session 2", int_delete_statement(), "CHECKPOINT;"],
            "rows": INT_ROWS,
            "valueRule": "int_value in tools/generate-node-scan-fixtures.py; a cell is null when "
                         f"(row + column index) % {INT_NULL_EVERY} == 0",
            "deletedIdRanges": INT_DELETES,
        },
        "rowOrderFacts": {f"{INT_DB}.{INT_TABLE}":
                          "offset == n.id: COPY assigns SERIAL ids in CSV order, and deleted "
                          "offsets keep their slots, so live ids have gaps"},
        "serialFacts": "SERIAL is a stored INT64 column; a rolled-back CREATE does not advance "
                       "the sequence at v0.22.1, so ids equal row offsets here and the gaps "
                       "come from deletes",
        "header": decoded["header"],
        "dbFile": {"path": f"{INT_DB}/{INT_DB}", "size": len(data), "sha256": sha256_bytes(data)},
        "walOrShadowFiles": [],
        "reproducibility": {
            "excludedByteRanges": excluded,
            "verifiedAtGeneration": "a second build from the same recipe matched every byte "
                                    "outside the excluded ranges",
        },
        "tables": public_table_facts(tfacts),
        "chunkFacts": chunk_facts,
        "valuesFile": INT_VALUES_FILE,
        "captures": captures,
    }


def check_int(manifest: dict) -> None:
    entry = manifest["databases"][INT_DB]
    data = (FIXTURE_ROOT / entry["dbFile"]["path"]).read_bytes()
    if entry["dbFile"]["sha256"] != sha256_bytes(data) or entry["dbFile"]["size"] != len(data):
        die(f"{INT_DB}: shipped database bytes disagree with the manifest record")
    leftovers = sorted(p.name for p in (FIXTURE_ROOT / INT_DB).glob(INT_DB + ".*"))
    if leftovers or entry["walOrShadowFiles"]:
        die(f"{INT_DB}: pending artifacts present: {leftovers}")
    decoded = decode_database(data, INT_DB)
    if entry["reproducibility"]["excludedByteRanges"] != struct_non_reproducible_ranges(decoded,
                                                                                     data):
        die(f"{INT_DB}: reproducibility exclusions drifted from the shipped geometry")
    tfacts = table_facts(decoded, data)
    if json.dumps(entry["tables"], sort_keys=True) != \
            json.dumps(public_table_facts(tfacts), sort_keys=True):
        die(f"{INT_DB}: recorded table facts drifted from the shipped bytes")
    rows = int_live_rows()
    if int_decoded_rows(tfacts) != rows:
        die(f"{INT_DB}: decoded values disagree with the recipe")
    if (FIXTURE_ROOT / entry["valuesFile"]).read_bytes() != int_values_document(rows):
        die(f"{INT_DB}: {entry['valuesFile']} disagrees with the recipe")
    chunk_facts = int_chunk_facts(decoded)
    if entry["chunkFacts"] != chunk_facts:
        die(f"{INT_DB}: recorded chunk facts drifted from the shipped bytes")
    gaps = int_coverage_gaps(chunk_facts)
    if gaps:
        die(f"{INT_DB}: coverage gaps: " + "; ".join(gaps))
    for capture in entry["captures"]:
        check_capture_rows(capture)
    int_cross_check([{**c, "rows": json.loads((FIXTURE_ROOT / c["expectedRowsFile"])
                                              .read_text())["rows"]} for c in entry["captures"]],
                    rows, tfacts[INT_TABLE]["tableID"])


def generate_int_only() -> int:
    """Regenerates only int-widths-db and merges its entry and files into the manifest."""
    binary = oracle_binary()
    verify_oracle(binary)
    target_commit()
    manifest = json.loads(MANIFEST.read_text())
    tmp_dir = Path(tempfile.mkdtemp(prefix="lbug-node-scan-int-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()
    entry = generate_int(binary, history_dir, tmp_dir)
    manifest["databases"][INT_DB] = entry
    files = {rel: rec for rel, rec in manifest["files"].items()
             if (FIXTURE_ROOT / rel).is_file()}
    record_tree_files(files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    shutil.rmtree(tmp_dir, ignore_errors=True)
    print(f"generated {INT_DB}: {entry['dbFile']['size']} bytes")
    return 0


# ---------------------------------------------------------------------------
# floats-db (change 122): FLOAT and DOUBLE in every form native writes, ALP included
# ---------------------------------------------------------------------------

FLOATS_DB = "floats-db"
FLOATS_TABLE = "F"
FLOATS_SPECIALS_TABLE = "S"
FLOATS_REL_TABLE = "R"
FLOATS_KEY_TABLE = "P"
FLOATS_ROWS = 3000
FLOATS_NULL_EVERY = 11
FLOATS_VALUES_FILE = f"{FLOATS_DB}/expected-values.json"
FLOATS_VALUES_SCHEMA = "ladybug4j.floats-scan-expected-values/1"
FLOATING_PHYSICAL = ("DOUBLE", "FLOAT")
FLOAT_FORMATS = {"DOUBLE": ("<d", "<Q", 8), "FLOAT": ("<f", "<I", 4)}
# The columns of F per floating type, and the codec native must write for each (the other
# fields name an ALP shape the coverage check requires).
FLOATS_CASES = {
    "unc": "random finite bit patterns with nulls: too many exceptions for ALP",
    "const": "one repeated value, no nulls",
    "zero": "0.0 with -0.0 every 100th row: never constant, an ALP constant child",
    "constchild": "2.5 with NaN every 50th row: an ALP constant child with exceptions",
    "alp": "quarter values, special values and a non-decimal value as exceptions, nulls",
    "noexc": "one-decimal values, no exceptions, no nulls",
    "manyexc": "quarter values with a non-decimal value every 5th row: exceptions on several "
               "pages",
}
# ALP tables (third_party/alp/include/alp/constants.hpp at v0.22.1).
ALP_MAX_EXPONENT = {"FLOAT": 10, "DOUBLE": 18}
ALP_FACT = [10 ** k for k in range(19)]
ALP_EXCEPTION_RECORD_BYTES = {"FLOAT": 8, "DOUBLE": 12}


def float_bits(value: float, physical: str) -> str:
    """Raw IEEE bits, most significant first, of value rounded to the physical type."""
    fmt, ufmt, _ = FLOAT_FORMATS[physical]
    if physical == "FLOAT" and not math.isnan(value) and not math.isinf(value) \
            and abs(value) > 3.4028234663852886e38:
        value = math.copysign(math.inf, value)
    return f"{struct.unpack(ufmt, struct.pack(fmt, value))[0]:0{2 * FLOAT_FORMATS[physical][2]}x}"


def bits_value(bits: str, physical: str) -> float:
    fmt, ufmt, _ = FLOAT_FORMATS[physical]
    return struct.unpack(fmt, struct.pack(ufmt, int(bits, 16)))[0]


NEGATIVE_NAN = {"DOUBLE": "fff8000000000000", "FLOAT": "ffc00000"}
POSITIVE_NAN = {"DOUBLE": "7ff8000000000000", "FLOAT": "7fc00000"}
SMALLEST_SUBNORMAL = {"DOUBLE": "0000000000000001", "FLOAT": "00000001"}
LARGEST_FINITE = {"DOUBLE": "7fefffffffffffff", "FLOAT": "7f7fffff"}


def floats_specials(physical: str) -> list:
    """Bits of NaN of both signs, infinities, both zeros, the smallest subnormal and the
    largest finite value of both signs."""
    negate = lambda bits: f"{int(bits, 16) ^ (1 << (len(bits) * 4 - 1)):0{len(bits)}x}"
    return [POSITIVE_NAN[physical], NEGATIVE_NAN[physical], float_bits(math.inf, physical),
            float_bits(-math.inf, physical), float_bits(0.0, physical),
            float_bits(-0.0, physical), SMALLEST_SUBNORMAL[physical],
            negate(SMALLEST_SUBNORMAL[physical]), LARGEST_FINITE[physical],
            negate(LARGEST_FINITE[physical])]


def floats_columns() -> list:
    """(column name, physical type, case) in declaration order after the INT64 id."""
    return [(f"{physical[0].lower()}_{case}", physical, case)
            for physical in FLOATING_PHYSICAL for case in FLOATS_CASES]


def floats_value(physical: str, case: str, column_index: int, row: int):
    """The recipe value of one cell as raw bits; None is null."""
    nullable = case in ("unc", "alp")
    if nullable and (row + column_index) % FLOATS_NULL_EVERY == 0:
        return None
    if case == "unc":
        rng = random.Random(f"{physical}-{row}")
        width = FLOAT_FORMATS[physical][2] * 8
        while True:
            bits = f"{rng.getrandbits(width):0{width // 4}x}"
            value = bits_value(bits, physical)
            if not math.isnan(value) and not math.isinf(value):
                return bits
    if case == "const":
        return float_bits(1.25, physical)
    if case == "zero":
        return float_bits(-0.0 if row % 100 == 0 else 0.0, physical)
    if case == "constchild":
        return POSITIVE_NAN[physical] if row % 50 == 7 else float_bits(2.5, physical)
    if case == "alp":
        specials = floats_specials(physical) + [float_bits(1 / 3, physical)]
        if 1 <= row % 97 <= len(specials):
            return specials[row % 97 - 1]
        return float_bits((row * 37 % 40000) / 4 - 5000, physical)
    if case == "noexc":
        return float_bits((row % 1000) / 10, physical)
    return float_bits(1 / 3 + row if row % 5 == 3 else (row % 500) / 4, physical)


def floats_rows() -> list:
    columns = floats_columns()
    return [[row] + [floats_value(p, case, i, row) for i, (_, p, case) in enumerate(columns)]
            for row in range(FLOATS_ROWS)]


def floats_specials_rows() -> list:
    """S rows [id, d, f]: every special value of each type, a few ordinary ones, and null."""
    doubles = floats_specials("DOUBLE") + [float_bits(1.5, "DOUBLE"), float_bits(-1.5, "DOUBLE"),
                                           None]
    floats_ = floats_specials("FLOAT") + [float_bits(1.5, "FLOAT"), float_bits(-1.5, "FLOAT"),
                                          None]
    return [[i, d, f] for i, (d, f) in enumerate(zip(doubles, floats_))]


def floats_rel_rows() -> list:
    """R rows [from, to, d, f]: one edge per F row, two-decimal values with special values as
    exceptions and nulls."""
    out = []
    for row in range(FLOATS_ROWS):
        values = []
        for physical in FLOATING_PHYSICAL:
            if row % 13 == 0:
                values.append(None)
            elif row % 89 == 5:
                values.append(NEGATIVE_NAN[physical])
            elif row % 89 == 6:
                values.append(float_bits(-0.0, physical))
            elif row % 89 == 7:
                values.append(float_bits(math.inf, physical))
            else:
                values.append(float_bits(round((row * 53 % 20000) / 100 - 100, 2), physical))
        out.append([row, (row * 7 + 1) % FLOATS_ROWS] + values)
    return out


# Cypher literals; the parser has no `e+` exponent form.
FLOATS_KEYS = ["2.5", "-1.25", "1e300", "0.0", "3.0"]


def csv_float(bits) -> str:
    if bits is None:
        return ""
    physical = "DOUBLE" if len(bits) == 16 else "FLOAT"
    value = bits_value(bits, physical)
    if math.isnan(value):
        if bits not in (POSITIVE_NAN[physical], NEGATIVE_NAN[physical]):
            die(f"NaN payload {bits} has no CSV spelling")
        return "nan" if bits == POSITIVE_NAN[physical] else "-nan"
    if math.isinf(value):
        return "inf" if value > 0 else "-inf"
    return repr(value)


def floats_ddl() -> list:
    columns = ", ".join(f"{name} {physical}" for name, physical, _ in floats_columns())
    return [
        f"CREATE NODE TABLE {FLOATS_TABLE}(id SERIAL, {columns}, PRIMARY KEY(id));",
        f"CREATE NODE TABLE {FLOATS_SPECIALS_TABLE}(id SERIAL, d DOUBLE, f FLOAT, PRIMARY KEY(id));",
        f"CREATE REL TABLE {FLOATS_REL_TABLE}(FROM {FLOATS_TABLE} TO {FLOATS_TABLE}, d DOUBLE, "
        "f FLOAT);",
        f"CREATE NODE TABLE {FLOATS_KEY_TABLE}(k DOUBLE, v INT64, PRIMARY KEY(k));",
    ]


def floats_key_statements() -> list:
    return [f"CREATE (:{FLOATS_KEY_TABLE} {{k: {key}, v: {i}}});"
            for i, key in enumerate(FLOATS_KEYS)]


def write_csv(path: Path, rows: list) -> None:
    with path.open("w", newline="") as handle:
        writer = csv.writer(handle)
        for row in rows:
            writer.writerow([str(v) if isinstance(v, int) else csv_float(v) for v in row])


def build_floats_db(binary: Path, db_path: Path, history_dir: Path, tmp_dir: Path) -> None:
    """One session creates the tables, loads F, S and R through serial COPYs, inserts P and
    checkpoints. With more than one thread, COPY places its 2,048-row batches in a
    nondeterministic order even with parallel=false, so the session runs on one thread; F and
    S take SERIAL keys, which COPY assigns in CSV order."""
    tag = f"{db_path.parent.name}-{db_path.name}"
    files = {}
    # F and S rows are loaded without their SERIAL ids.
    for table, rows in ((FLOATS_TABLE, [r[1:] for r in floats_rows()]),
                        (FLOATS_SPECIALS_TABLE, [r[1:] for r in floats_specials_rows()]),
                        (FLOATS_REL_TABLE, floats_rel_rows())):
        files[table] = tmp_dir / f"{tag}-{table}.csv"
        write_csv(files[table], rows)
    names = ", ".join(name for name, _, _ in floats_columns())
    script = "\n".join(["CALL threads=1;"] + floats_ddl() + [
        f"COPY {FLOATS_TABLE}({names}) FROM '{files[FLOATS_TABLE]}' (header=false, "
        "parallel=false);",
        f"COPY {FLOATS_SPECIALS_TABLE}(d, f) FROM '{files[FLOATS_SPECIALS_TABLE]}' "
        "(header=false, parallel=false);",
        f"COPY {FLOATS_REL_TABLE} FROM '{files[FLOATS_REL_TABLE]}' (header=false, parallel=false);",
        *floats_key_statements(), "CHECKPOINT;", ":quit", ""])
    run_lbug_script(binary, db_path, script, history_dir, tmp_dir, f"{tag}-create")
    assert_clean_close(db_path)


# The ALP reference decoder: a port of FloatCompression<T>::decompressFromPage,
# AlpDecode<T>::decode_value and InMemoryExceptionChunk at v0.22.1.

def nearest_float32(value: Fraction) -> float:
    """The float32 nearest to an exact rational, ties to even, as a Python float."""
    if value == 0:
        return 0.0
    candidate = struct.unpack("<f", struct.pack("<f", float(value)))[0]
    bits = struct.unpack("<I", struct.pack("<f", candidate))[0]
    best = None
    for neighbour in (bits - 1, bits, bits + 1):
        if not 0 <= neighbour < 1 << 32:
            continue
        number = struct.unpack("<f", struct.pack("<I", neighbour))[0]
        if math.isnan(number) or math.isinf(number):
            continue
        distance = abs(Fraction(number) - value)
        if best is None or distance < best[0] or (distance == best[0] and neighbour % 2 == 0):
            best = (distance, neighbour, number)
    return best[2]


ALP_FRAC_FLOAT = [nearest_float32(Fraction(1, 10 ** k)) for k in range(11)]
ALP_FRAC_DOUBLE = [float(Fraction(1, 10 ** k)) for k in range(21)]


def float32_of_int(value: int) -> float:
    """C++ int64 -> float conversion (round to nearest even), exact for every int64."""
    return nearest_float32(Fraction(value))


def float32_product(left: float, right: float) -> float:
    """IEEE float32 multiplication: the exact product of two float32 values, rounded once."""
    exact = Fraction(left) * Fraction(right)
    if abs(exact) > Fraction(struct.unpack("<f", bytes.fromhex("ffff7f7f"))[0]) + \
            Fraction(2) ** 103:
        return math.copysign(math.inf, exact)
    return nearest_float32(exact)


def alp_decode_value(encoded: int, factor: int, exponent: int, physical: str) -> str:
    product = (encoded * ALP_FACT[factor]) & ((1 << 64) - 1)
    if product >= 1 << 63:
        product -= 1 << 64
    if physical == "DOUBLE":
        return float_bits(float(product) * ALP_FRAC_DOUBLE[exponent], "DOUBLE")
    return float_bits(float32_product(float32_of_int(product), ALP_FRAC_FLOAT[exponent]), "FLOAT")


def alp_geometry(comp: dict, physical: str) -> dict:
    exponent, factor, count, capacity = comp["extra"]
    per_page = PAGE_SIZE // ALP_EXCEPTION_RECORD_BYTES[physical]
    return {"exponent": exponent, "factor": factor, "exceptionCount": count,
            "exceptionCapacity": capacity, "exceptionPages": -(-capacity // per_page),
            "recordsPerPage": per_page, "childCodec": CODEC_NAMES.get(
                comp["children"][0]["alg"], f"UNKNOWN({comp['children'][0]['alg']})")}


def decode_floating_segment(meta: dict, db_bytes: bytes, physical: str) -> list:
    """One FLOAT or DOUBLE segment's values as raw bits (nulls not applied)."""
    comp = meta["comp"]
    num_values = meta["numValues"]
    fmt, ufmt, width = FLOAT_FORMATS[physical]
    if comp["alg"] == 3:
        # A floating minimum is stored as a double; FLOAT narrows it (compression.cpp).
        value = struct.unpack_from("<d", comp["min"], 0)[0]
        return [float_bits(value, physical)] * num_values
    if comp["alg"] == 0:
        out = []
        per_page = PAGE_SIZE // width
        for index in range(num_values):
            base = (meta["startPageIdx"] + index // per_page) * PAGE_SIZE + index % per_page * width
            out.append(f"{struct.unpack_from(ufmt, db_bytes, base)[0]:0{2 * width}x}")
        return out
    if comp["alg"] != 4:
        die(f"floating segment with codec {CODEC_NAMES.get(comp['alg'], comp['alg'])}")
    geometry = alp_geometry(comp, physical)
    if geometry["exponent"] > ALP_MAX_EXPONENT[physical] or \
            geometry["factor"] > geometry["exponent"] or \
            geometry["exceptionCount"] > geometry["exceptionCapacity"] or \
            geometry["exceptionPages"] > meta["numPages"]:
        die(f"ALP metadata out of range: {geometry}")
    child = comp["children"][0]
    encoded_physical = "INT32" if physical == "FLOAT" else "INT64"
    data_pages = meta["numPages"] - geometry["exceptionPages"]
    if child["alg"] == 3:
        encoded = [decode_storage_value(child["min"], encoded_physical)] * num_values
    elif child["alg"] == 1:
        encoded = decode_segment({"meta": {"startPageIdx": meta["startPageIdx"],
                                           "numPages": data_pages, "numValues": num_values,
                                           "comp": child}, "nullMeta": None, "sub": None},
                                 db_bytes, encoded_physical)
    else:
        die(f"ALP child codec {child['alg']}")
    values = [alp_decode_value(e, geometry["factor"], geometry["exponent"], physical)
              for e in encoded]
    record = ALP_EXCEPTION_RECORD_BYTES[physical]
    first_page = meta["startPageIdx"] + data_pages
    previous = -1
    for index in range(geometry["exceptionCount"]):
        base = (first_page + index // geometry["recordsPerPage"]) * PAGE_SIZE + \
            index % geometry["recordsPerPage"] * record
        bits = f"{struct.unpack_from(ufmt, db_bytes, base)[0]:0{2 * width}x}"
        position = struct.unpack_from("<I", db_bytes, base + width)[0]
        if position <= previous or position >= num_values:
            die(f"ALP exception {index} at position {position} out of order or range")
        previous = position
        values[position] = bits
    return values


def segment_dict(seg_tuple) -> dict:
    """The walker-shaped dict of a decoder segment tuple (rel tables are decoded only by
    read_metadata)."""
    def comp_dict(comp):
        alg, extra, children, mn, mx = comp
        return {"alg": alg, "extra": extra, "children": [comp_dict(c) for c in children],
                "min": mn, "max": mx}

    def meta_dict(meta):
        start, pages, values, comp = meta
        return {"startPageIdx": start, "numPages": pages, "numValues": values,
                "comp": comp_dict(comp)}

    t, meta, _, nullmeta, _ = seg_tuple
    return {"type": t, "meta": meta_dict(meta),
            "nullMeta": None if nullmeta is None else meta_dict(nullmeta), "sub": None}


def floating_segment_facts(seg: dict, physical: str, db_bytes: bytes,
                           metadata_base: int = None) -> dict:
    """With `metadata_base` (the metadata section's absolute byte offset; node tables only, whose
    walker records offsets), an ALP segment also records `algorithmOffset`, the absolute offset of
    its CompressionMetadata algorithm byte: the exponent, factor, exception count and capacity
    follow it at +1, +2, +3 and +7, for derived negative fixtures."""
    comp = seg["meta"]["comp"]
    nulls = decode_null_chunk(seg, db_bytes)
    record = {"codec": CODEC_NAMES.get(comp["alg"], f"UNKNOWN({comp['alg']})"),
              "numValues": seg["meta"]["numValues"], "numPages": seg["meta"]["numPages"],
              "nullCount": sum(nulls) if seg["nullMeta"] is not None else 0}
    if comp["alg"] == 3:
        record["constantBits"] = float_bits(struct.unpack_from("<d", comp["min"], 0)[0],
                                            physical)
    if comp["alg"] == 4:
        geometry = alp_geometry(comp, physical)
        record.update({key: geometry[key] for key in
                       ("exponent", "factor", "exceptionCount", "exceptionCapacity",
                        "exceptionPages", "childCodec")})
        if metadata_base is not None:
            record["algorithmOffset"] = metadata_base + comp["algOffset"]
    return record


def floats_chunk_facts(decoded: dict, db_bytes: bytes) -> dict:
    """Per F and S column and per R property column and direction, each segment's codec and
    ALP parameters, read from the native metadata."""
    out = {}
    tables = tables_by_name(decoded)
    metadata_base = decoded["header"]["metadataStart"] * PAGE_SIZE
    for table in (FLOATS_TABLE, FLOATS_SPECIALS_TABLE):
        tid = tables[table]
        groups = decoded["walker"][tid]["groups"]
        if len(groups) != 1:
            die(f"{FLOATS_DB}.{table}: expected one node group, got {len(groups)}")
        names = (["id"] + [name for name, _, _ in floats_columns()] if table == FLOATS_TABLE
                 else ["id", "d", "f"])
        facts = {}
        for name, chunk in zip(names, groups[0]["body"]["chunks"]):
            physical = chunk["segments"][0]["type"][1]
            if physical not in FLOATING_PHYSICAL:
                continue
            facts[name] = {"type": physical, "segments": [
                floating_segment_facts(seg, physical, db_bytes, metadata_base)
                for seg in chunk["segments"]]}
        out[table] = facts
    rel = {}
    (_, inners), = decoded["rels"]
    (_, _, forward, backward), = inners
    for direction, (_, groups, _) in (("forward", forward), ("backward", backward)):
        if len(groups) != 1:
            die(f"{FLOATS_DB}.{FLOATS_REL_TABLE}: expected one {direction} node group")
        _, _, _, body = groups[0]
        chunks = body[3][0]
        for chunk in chunks:
            segs = [segment_dict(s) for s in chunk[1]]
            physical = segs[0]["type"][1]
            if physical not in FLOATING_PHYSICAL:
                continue
            rel.setdefault(physical, {})[direction] = {"segments": [
                floating_segment_facts(seg, physical, db_bytes) for seg in segs]}
    out[FLOATS_REL_TABLE] = rel
    return out


def floats_coverage_gaps(chunk_facts: dict) -> list:
    """The node-scan delta's "Floating fixture coverage is verified" check, plus ALP
    relationship properties with exceptions and nulls."""
    gaps = []
    for physical in FLOATING_PHYSICAL:
        segments = [seg for table in (FLOATS_TABLE, FLOATS_SPECIALS_TABLE)
                    for fact in chunk_facts[table].values() if fact["type"] == physical
                    for seg in fact["segments"]]
        alp = [s for s in segments if s["codec"] == "ALP"]
        wanted = {
            "an uncompressed segment": any(s["codec"] == "UNCOMPRESSED" for s in segments),
            "a constant segment": any(s["codec"] == "CONSTANT" for s in segments),
            "an ALP segment with a bit-packed child":
                any(s["childCodec"] == "INTEGER_BITPACKING" for s in alp),
            "an ALP segment with a constant child": any(s["childCodec"] == "CONSTANT" for s in alp),
            "an ALP segment without exceptions": any(s["exceptionCount"] == 0 for s in alp),
            "an ALP segment whose exceptions span more than one page":
                any(s["exceptionCount"] > PAGE_SIZE // ALP_EXCEPTION_RECORD_BYTES[physical]
                    for s in alp),
            "nulls in an ALP segment": any(s["nullCount"] for s in alp),
        }
        gaps += [f"{physical}: no {what}" for what, present in wanted.items() if not present]
        for direction, fact in chunk_facts[FLOATS_REL_TABLE].get(physical, {}).items():
            if not any(s["codec"] == "ALP" and s["exceptionCount"] and s["nullCount"]
                       for s in fact["segments"]):
                gaps.append(f"{FLOATS_REL_TABLE}.{physical} {direction}: no ALP segment with "
                            "exceptions and nulls")
        if len(chunk_facts[FLOATS_REL_TABLE].get(physical, {})) != 2:
            gaps.append(f"{FLOATS_REL_TABLE}.{physical}: missing a direction")
    return gaps


def floats_decoded_rows(decoded: dict, db_bytes: bytes, table: str, width: int) -> list:
    """Rows [id, bits...] of a node table decoded from the bytes, with the ALP decoder."""
    tid = tables_by_name(decoded)[table]
    chunks = decoded["walker"][tid]["groups"][0]["body"]["chunks"]
    columns = []
    for chunk in chunks:
        physical = chunk["segments"][0]["type"][1]
        values, nulls = [], []
        for seg in chunk["segments"]:
            if physical in FLOATING_PHYSICAL:
                values += decode_floating_segment(seg["meta"], db_bytes, physical)
            else:
                values += decode_segment(seg, db_bytes, physical)
            seg_nulls = decode_null_chunk(seg, db_bytes)
            nulls += seg_nulls * seg["meta"]["numValues"] if len(seg_nulls) == 1 and \
                seg["nullMeta"] is None else seg_nulls
        columns.append([None if null else value for value, null in zip(values, nulls)])
    if len(columns) != width:
        die(f"{FLOATS_DB}.{table}: {len(columns)} columns, expected {width}")
    return [list(row) for row in zip(*columns)]


def floats_values_document(rows: list, specials: list) -> bytes:
    doc = {"schema": FLOATS_VALUES_SCHEMA,
           "encoding": "FLOAT and DOUBLE values are raw IEEE bits as lowercase hex, most "
                       "significant first; null is JSON null",
           "tables": {
               FLOATS_TABLE: {"columns": [["id", "SERIAL"]] + [[n, p] for n, p, _ in
                                                              floats_columns()],
                              "rows": [[str(r[0])] + r[1:] for r in rows]},
               FLOATS_SPECIALS_TABLE: {"columns": [["id", "SERIAL"], ["d", "DOUBLE"],
                                                  ["f", "FLOAT"]],
                                       "rows": [[str(r[0])] + r[1:] for r in specials]}}}
    return (json.dumps(doc, separators=(",", ":")) + "\n").encode()


# Queries captured through the released liblbug C API, so floating values keep their bits.
FLOATS_API_QUERIES = {
    "full-projection-F": f"MATCH (n:{FLOATS_TABLE}) RETURN n.* ORDER BY n.id",
    "full-projection-S": f"MATCH (n:{FLOATS_SPECIALS_TABLE}) RETURN n.id, n.d, n.f ORDER BY n.id",
    "order-by-S-d": f"MATCH (n:{FLOATS_SPECIALS_TABLE}) RETURN n.id, n.d ORDER BY n.d",
    "order-by-S-f": f"MATCH (n:{FLOATS_SPECIALS_TABLE}) RETURN n.id, n.f ORDER BY n.f",
    "order-by-S-d-desc": f"MATCH (n:{FLOATS_SPECIALS_TABLE}) RETURN n.id, n.d ORDER BY n.d DESC",
    "order-by-S-f-desc": f"MATCH (n:{FLOATS_SPECIALS_TABLE}) RETURN n.id, n.f ORDER BY n.f DESC",
    "rel-projection-R": f"MATCH (a:{FLOATS_TABLE})-[e:{FLOATS_REL_TABLE}]->(b:{FLOATS_TABLE}) "
                        "RETURN a.id, b.id, e.d, e.f ORDER BY a.id, b.id",
    "key-filter-P": f"MATCH (p:{FLOATS_KEY_TABLE}) WHERE p.k = 2.5 RETURN p.k, p.v",
    "key-projection-P": f"MATCH (p:{FLOATS_KEY_TABLE}) RETURN p.k, p.v ORDER BY p.v",
}
FLOATS_CAPTURES_FILE = f"{FLOATS_DB}/api-captures.json"


def floats_api_worker(request: dict) -> dict:
    """Runs in an isolated child process: opens the database read-only through liblbug and
    renders FLOAT and DOUBLE values as raw bits, everything else as native text."""
    import ctypes

    import lbug_capi as api

    lib = api.load(request["library"])
    config = lib.lbug_default_system_config()
    config.read_only = True
    config.max_num_threads = 1
    config.buffer_pool_size = 64 << 20
    database, connection = api.Handle(), api.Handle()
    if lib.lbug_database_init(request["db"].encode(), config, ctypes.byref(database)) or \
            lib.lbug_connection_init(ctypes.byref(database), ctypes.byref(connection)):
        raise SystemExit("opening the database through liblbug failed")
    out = {"version": api.version(lib), "results": {}}
    for label, query in request["queries"].items():
        result = api.QueryResult()
        lib.lbug_connection_query(ctypes.byref(connection), query.encode(), ctypes.byref(result))
        if not lib.lbug_query_result_is_success(ctypes.byref(result)):
            raise SystemExit(f"{label}: " + api.string_result(
                lib, lib.lbug_query_result_get_error_message(ctypes.byref(result))))
        types = api.column_types(lib, result)
        rows = []
        while lib.lbug_query_result_has_next(ctypes.byref(result)):
            row = api.FlatTuple()
            lib.lbug_query_result_get_next(ctypes.byref(result), ctypes.byref(row))
            values = []
            for index, type_name in enumerate(types):
                value = api.Value()
                lib.lbug_flat_tuple_get_value(ctypes.byref(row), ctypes.c_uint64(index),
                                              ctypes.byref(value))
                if lib.lbug_value_is_null(ctypes.byref(value)):
                    values.append(None)
                elif type_name in api.FLOATING_TYPES:
                    values.append(api.floating_bits(lib, value, type_name))
                elif type_name in api.TIMESTAMP_SUFFIXES:
                    values.append([api.timestamp_raw(lib, value, type_name),
                                   api.value_text(lib, value)])
                elif type_name == "INTERVAL":
                    fields = api.interval_raw(lib, value)
                    # Native's formatter negates `micros`, which its minimum does not survive.
                    values.append([*fields, None if fields[2] == -(2**63)
                                   else api.value_text(lib, value)])
                else:
                    values.append(api.string_result(lib, lib.lbug_value_to_string(
                        ctypes.byref(value))))
                lib.lbug_value_destroy(ctypes.byref(value))
            lib.lbug_flat_tuple_destroy(ctypes.byref(row))
            rows.append(values)
        out["results"][label] = {"columns": api.column_names(lib, result), "types": types,
                                 "rows": rows}
        lib.lbug_query_result_destroy(ctypes.byref(result))
    api.close(lib, database, connection)
    return out


def floats_api_captures(db_path: Path) -> dict:
    from lbug_oracle import ORACLE_ASSET, oracle_library

    request = {"library": str(oracle_library()), "db": str(db_path),
               "queries": FLOATS_API_QUERIES}
    with tempfile.TemporaryDirectory(prefix="floats-api-") as scratch:
        result = subprocess.run([sys.executable, "-I", str(Path(__file__).resolve()),
                                 "--floats-api-worker"], input=json.dumps(request), text=True,
                                capture_output=True, cwd=scratch, timeout=300)
    if result.returncode:
        die(f"{FLOATS_DB}: liblbug capture failed ({result.returncode}): {result.stderr[-800:]}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE_ASSET["reportedVersion"]:
        die(f"{FLOATS_DB}: wrong liblbug version {answer['version']!r}")
    return {"oracle": {key: ORACLE_ASSET[key] for key in
                       ("asset", "assetUrl", "assetSha256", "reportedVersion")},
            "entryPoint": "lbug_connection_query on the shipped database opened read-only; "
                          "FLOAT and DOUBLE values through lbug_value_get_float/_double",
            "queries": FLOATS_API_QUERIES, "results": digest_full_projection(answer["results"])}


def rows_digest(rows: list) -> str:
    return hashlib.sha256(json.dumps(rows, separators=(",", ":")).encode()).hexdigest()


def digest_full_projection(results: dict) -> dict:
    """F's rows equal expected-values.json; the capture keeps their SHA-256 only."""
    full = dict(results["full-projection-F"])
    full["rowsSha256"] = rows_digest(full.pop("rows"))
    return {**results, "full-projection-F": full}


def floats_order_key(bits: str) -> tuple:
    """Native's ORDER BY key (order_by_key_encoder.cpp at v0.22.1): the big-endian bits, all
    inverted when the value is negative (a set sign bit with value < 0; a negative NaN is not
    < 0), otherwise with the sign bit flipped."""
    width = len(bits) * 4
    raw = int(bits, 16)
    physical = "DOUBLE" if width == 64 else "FLOAT"
    if bits_value(bits, physical) < 0:
        return (raw ^ ((1 << width) - 1),)
    return (raw ^ (1 << (width - 1)),)


def floats_cross_check(captures: dict, rows: list, specials: list) -> None:
    results = captures["results"]
    full = results["full-projection-F"]
    if full["rowsSha256"] != rows_digest([[str(r[0])] + r[1:] for r in rows]):
        die(f"{FLOATS_DB}: liblbug rows of {FLOATS_TABLE} disagree with the recipe")
    if results["full-projection-S"]["rows"] != [[str(r[0])] + r[1:] for r in specials]:
        die(f"{FLOATS_DB}: liblbug rows of {FLOATS_SPECIALS_TABLE} disagree with the recipe")
    rel = sorted(floats_rel_rows(), key=lambda r: (r[0], r[1]))
    if results["rel-projection-R"]["rows"] != [[str(r[0]), str(r[1])] + r[2:] for r in rel]:
        die(f"{FLOATS_DB}: liblbug rows of {FLOATS_REL_TABLE} disagree with the recipe")
    for column, index in (("d", 1), ("f", 2)):
        for suffix, reverse in (("", False), ("-desc", True)):
            # Nulls sort last ascending and first descending, as for other types.
            live = [r for r in specials if r[index] is not None]
            nulls = [r for r in specials if r[index] is None]
            ordered = sorted(live, key=lambda r: floats_order_key(r[index]), reverse=reverse)
            ordered = (nulls + ordered) if reverse else (ordered + nulls)
            want = [[str(r[0]), r[index]] for r in ordered]
            got = results[f"order-by-S-{column}{suffix}"]["rows"]
            if got != want:
                die(f"{FLOATS_DB}: ORDER BY {column}{suffix} {got} disagrees with native's key "
                    f"encoding {want}")
    keys = results["key-filter-P"]["rows"]
    if keys != [[float_bits(2.5, "DOUBLE"), "0"]]:
        die(f"{FLOATS_DB}: DOUBLE key filter returned {keys}")


def generate_floats(binary: Path, history_dir: Path, tmp_dir: Path) -> dict:
    """Builds twice, verifies, and captures floats-db; returns its manifest entry."""
    builds = []
    for attempt in ("build", "rebuild"):
        build_dir = tmp_dir / f"floats-{attempt}"
        build_dir.mkdir()
        db_path = build_dir / FLOATS_DB
        build_floats_db(binary, db_path, history_dir, tmp_dir)
        builds.append(db_path)
    data = builds[0].read_bytes()
    again = builds[1].read_bytes()
    decoded = decode_database(data, FLOATS_DB)
    decoded["rels"] = read_rels(data, decoded)
    excluded = struct_non_reproducible_ranges(decoded, data)
    again_decoded = decode_database(again, FLOATS_DB)
    if struct_non_reproducible_ranges(again_decoded, again) != excluded:
        die(f"{FLOATS_DB}: rebuild has a different catalog, metadata, or free-page geometry")
    differing = differing_outside(data, again, excluded)
    if differing:
        die(f"{FLOATS_DB}: rebuild differs in {differing} bytes outside {excluded}")
    chunk_facts = floats_chunk_facts(decoded, data)
    gaps = floats_coverage_gaps(chunk_facts)
    if gaps:
        die(f"{FLOATS_DB}: coverage gaps: " + "; ".join(gaps))
    rows = floats_rows()
    specials = floats_specials_rows()
    if floats_decoded_rows(decoded, data, FLOATS_TABLE, 1 + len(floats_columns())) != rows:
        die(f"{FLOATS_DB}: decoded values of {FLOATS_TABLE} disagree with the recipe")
    if floats_decoded_rows(decoded, data, FLOATS_SPECIALS_TABLE, 3) != specials:
        die(f"{FLOATS_DB}: decoded values of {FLOATS_SPECIALS_TABLE} disagree with the recipe")

    shutil.rmtree(FIXTURE_ROOT / FLOATS_DB, ignore_errors=True)
    (FIXTURE_ROOT / FLOATS_DB).mkdir(parents=True)
    (FIXTURE_ROOT / FLOATS_DB / FLOATS_DB).write_bytes(data)
    (FIXTURE_ROOT / FLOATS_VALUES_FILE).write_bytes(floats_values_document(rows, specials))
    captures = floats_api_captures(builds[0])
    if builds[0].read_bytes() != data:
        die(f"{FLOATS_DB}: read-only captures changed the database")
    floats_cross_check(captures, rows, specials)
    (FIXTURE_ROOT / FLOATS_CAPTURES_FILE).write_text(json.dumps(captures, indent=1) + "\n")
    tfacts = table_facts(decoded, data, verify_values=False)
    return {
        "description": f"{FLOATS_TABLE} node table ({FLOATS_ROWS} rows, one node group) with an "
                       "SERIAL key and one FLOAT and one DOUBLE column per codec case; "
                       f"{FLOATS_SPECIALS_TABLE} holds every special value for ORDER BY; "
                       f"{FLOATS_REL_TABLE} is a relationship table with ALP DOUBLE and FLOAT "
                       f"properties; {FLOATS_KEY_TABLE} has a DOUBLE primary key",
        "generatedAt": date.today().isoformat(),
        "recipe": {
            "statements": ["CALL threads=1;"] + floats_ddl() + [
                f"COPY {FLOATS_TABLE}(<every column but id>) FROM '<csv of floats_rows()>' "
                "(header=false, parallel=false);",
                f"COPY {FLOATS_SPECIALS_TABLE}(d, f) FROM '<csv of floats_specials_rows()>' "
                "(header=false, parallel=false);",
                f"COPY {FLOATS_REL_TABLE} FROM '<csv of floats_rel_rows()>' "
                "(header=false, parallel=false);",
                *floats_key_statements(), "CHECKPOINT;"],
            "rows": FLOATS_ROWS,
            "cases": FLOATS_CASES,
            "valueRule": "floats_value, floats_specials_rows and floats_rel_rows in "
                         "tools/generate-node-scan-fixtures.py; CSV spells NaN as nan/-nan",
        },
        "codecChoice": "GetFloatCompressionMetadata (column_chunk_metadata.cpp at v0.22.1): "
                       "CONSTANT when min == max and the buffer is bitwise constant; "
                       "UNCOMPRESSED when sampling picks ALP_RD or exceptions * 4 >= values; "
                       "else ALP",
        "alpLayout": "data pages from the child codec over INT32 (FLOAT) or INT64 (DOUBLE), "
                     "then ceil(capacity / floor(4096 / record)) exception pages at the end of "
                     "the segment; a record is the value then a u32 position (8 bytes for "
                     "FLOAT, 12 for DOUBLE), never straddling a page",
        "header": decoded["header"],
        "dbFile": {"path": f"{FLOATS_DB}/{FLOATS_DB}", "size": len(data),
                   "sha256": sha256_bytes(data)},
        "walOrShadowFiles": [],
        "reproducibility": {
            "excludedByteRanges": excluded,
            "verifiedAtGeneration": "a second build from the same recipe matched every byte "
                                    "outside the excluded ranges",
        },
        "tables": public_table_facts(tfacts),
        "chunkFacts": chunk_facts,
        "valuesFile": FLOATS_VALUES_FILE,
        "capturesFile": FLOATS_CAPTURES_FILE,
    }


def read_rels(data: bytes, decoded: dict) -> list:
    header = decoded["header"]
    met_bin = section_slice(data, header, "metadata")
    _, rels, _, _, _ = read_metadata(met_bin, 0, len(met_bin) // PAGE_SIZE)
    return rels


def check_floats(manifest: dict) -> None:
    entry = manifest["databases"][FLOATS_DB]
    data = (FIXTURE_ROOT / entry["dbFile"]["path"]).read_bytes()
    if entry["dbFile"]["sha256"] != sha256_bytes(data) or entry["dbFile"]["size"] != len(data):
        die(f"{FLOATS_DB}: shipped database bytes disagree with the manifest record")
    leftovers = sorted(p.name for p in (FIXTURE_ROOT / FLOATS_DB).glob(FLOATS_DB + ".*"))
    if leftovers or entry["walOrShadowFiles"]:
        die(f"{FLOATS_DB}: pending artifacts present: {leftovers}")
    decoded = decode_database(data, FLOATS_DB)
    decoded["rels"] = read_rels(data, decoded)
    if entry["reproducibility"]["excludedByteRanges"] != struct_non_reproducible_ranges(decoded,
                                                                                     data):
        die(f"{FLOATS_DB}: reproducibility exclusions drifted from the shipped geometry")
    chunk_facts = floats_chunk_facts(decoded, data)
    if entry["chunkFacts"] != json.loads(json.dumps(chunk_facts)):
        die(f"{FLOATS_DB}: recorded chunk facts drifted from the shipped bytes")
    gaps = floats_coverage_gaps(chunk_facts)
    if gaps:
        die(f"{FLOATS_DB}: coverage gaps: " + "; ".join(gaps))
    rows = floats_rows()
    specials = floats_specials_rows()
    if floats_decoded_rows(decoded, data, FLOATS_TABLE, 1 + len(floats_columns())) != rows or \
            floats_decoded_rows(decoded, data, FLOATS_SPECIALS_TABLE, 3) != specials:
        die(f"{FLOATS_DB}: the reference decoder disagrees with the recipe")
    if (FIXTURE_ROOT / entry["valuesFile"]).read_bytes() != floats_values_document(rows,
                                                                                   specials):
        die(f"{FLOATS_DB}: {entry['valuesFile']} disagrees with the recipe")
    captures = json.loads((FIXTURE_ROOT / entry["capturesFile"]).read_text())
    if captures["queries"] != FLOATS_API_QUERIES:
        die(f"{FLOATS_DB}: captured queries drifted from the generator")
    floats_cross_check(captures, rows, specials)


def generate_floats_only() -> int:
    """Regenerates only floats-db and merges its entry and files into the manifest."""
    binary = oracle_binary()
    verify_oracle(binary)
    target_commit()
    manifest = json.loads(MANIFEST.read_text())
    tmp_dir = Path(tempfile.mkdtemp(prefix="lbug-node-scan-floats-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()
    entry = generate_floats(binary, history_dir, tmp_dir)
    manifest["databases"][FLOATS_DB] = entry
    files = {rel: rec for rel, rec in manifest["files"].items()
             if (FIXTURE_ROOT / rel).is_file()}
    record_tree_files(files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    shutil.rmtree(tmp_dir, ignore_errors=True)
    print(f"generated {FLOATS_DB}: {entry['dbFile']['size']} bytes")
    return 0


# ---------------------------------------------------------------------------
# exact-db (change 123): INT128, UINT128 and DECIMAL in every form native writes
# ---------------------------------------------------------------------------

EXACT_DB = "exact-db"
EXACT_TABLE = "N"
EXACT_ORDER_TABLE = "X"
EXACT_REL_TABLE = "R"
EXACT_KEY_TABLE = "K"
EXACT_ROWS = 3000
EXACT_NULL_EVERY = 11
EXACT_VALUES_FILE = f"{EXACT_DB}/expected-values.json"
EXACT_VALUES_SCHEMA = "ladybug4j.exact-scan-expected-values/1"
EXACT_CAPTURES_FILE = f"{EXACT_DB}/api-captures.json"
INT128_MIN = -(1 << 127)
INT128_MAX = (1 << 127) - 1
UINT128_MAX = (1 << 128) - 1
# The columns of N: (name, declared type, case). Decimal values are scaled integers.
EXACT_COLUMNS = [
    ("h_small", "INT128", "small"),
    ("h_wide", "INT128", "wide"),
    ("h_for", "INT128", "for"),
    ("h_neg", "INT128", "neg"),
    ("h_full", "INT128", "full"),
    ("h_const", "INT128", "const"),
    ("u_mix", "UINT128", "mix"),
    ("u_rep", "UINT128", "rep"),
    ("d4_pack", "DECIMAL(4, 1)", "pack"),
    ("d4_const", "DECIMAL(4, 1)", "const"),
    ("d9_pack", "DECIMAL(9, 2)", "pack"),
    ("d9_const", "DECIMAL(9, 2)", "const"),
    ("d18_pack", "DECIMAL(18, 3)", "pack"),
    ("d18_const", "DECIMAL(18, 3)", "const"),
    ("d38_pack", "DECIMAL(38, 10)", "pack"),
    ("d38_full", "DECIMAL(38, 10)", "full"),
    ("d38_const", "DECIMAL(38, 10)", "const"),
]
EXACT_CASES = {
    "small": "mixed-sign values below 2^9 in magnitude: a bit-packed width below 64, nulls",
    "wide": "mixed-sign values near 2^80: a bit-packed width between 64 and 127, nulls",
    "for": "positive values 2^100 + k: bit-packed with a frame-of-reference offset, nulls",
    "neg": "all-negative values near -2^90: native packs them like a mixed-sign range",
    "full": "INT128_MIN, INT128_MAX and values across the range: stored UNCOMPRESSED, nulls",
    "const": "one repeated value whose high word is non-zero (decimals: a fractional value)",
    "mix": "0, 2^64, 2^128 - 1 and other values with nulls: UINT128 is always UNCOMPRESSED",
    "rep": "one repeated UINT128 value: still UNCOMPRESSED",
    "pack": "mixed-sign scaled values with nulls, including +-(10^p - 1) below precision 38: "
            "bit-packed",
}


def exact_decimal(type_name: str):
    if not type_name.startswith("DECIMAL("):
        return None
    precision, scale = type_name[len("DECIMAL("):-1].split(", ")
    return int(precision), int(scale)


def exact_physical(type_name: str) -> str:
    decimal = exact_decimal(type_name)
    if decimal is None:
        return type_name
    precision = decimal[0]
    return "INT16" if precision <= 4 else "INT32" if precision <= 9 else \
        "INT64" if precision <= 18 else "INT128"


def exact_text(value, type_name: str):
    """Native's value text: an integer, or a decimal's scaled integer with its point inserted
    (DecimalType::insertDecimalPoint)."""
    if value is None:
        return None
    decimal = exact_decimal(type_name)
    if decimal is None or decimal[1] == 0:
        return str(value)
    scale = decimal[1]
    sign, digits = ("-", str(-value)) if value < 0 else ("", str(value))
    if scale > len(digits):
        return f"{sign}0.{'0' * (scale - len(digits))}{digits}"
    whole = digits[:len(digits) - scale] or "0"
    return f"{sign}{whole}.{digits[len(digits) - scale:]}"


def exact_value(type_name: str, case: str, column_index: int, row: int):
    """The recipe value of one cell; decimals as scaled integers; None is null."""
    nullable = case not in ("const", "rep", "neg")
    if nullable and (row + column_index) % EXACT_NULL_EVERY == 0:
        return None
    decimal = exact_decimal(type_name)
    if decimal is not None:
        precision, scale = decimal
        largest = 10**precision - 1
        if case == "const":
            return {4: 125, 9: -1234567, 18: 123456789012345678,
                    38: 12345678901234567890123456789012345}[precision]
        if case == "full":
            return (largest, -largest, row * 10**30 + row, -row)[row % 4]
        # +-(10^38 - 1) needs 128 bits, which native stores uncompressed (d38_full).
        if row % 97 == 1 and precision < 38:
            return largest
        if row % 97 == 2 and precision < 38:
            return -largest
        bound = min(largest, 10**30)
        return (row * 7919 % (2 * min(bound, 10**6) + 1)) - min(bound, 10**6) \
            if precision < 38 else (row * 1_000_000_007 * 10**15) % (2 * bound) - bound
    if case == "small":
        return row % 511 - 255
    if case == "wide":
        return (row * 0x1_0000_0001_0000) * (1 if row % 2 else -1) * (1 << 30) + row
    if case == "for":
        return (1 << 100) + row * 3 % 5000
    if case == "neg":
        return -(1 << 90) - row * 13
    if case == "full":
        return (INT128_MIN, INT128_MAX, (row << 100) - (row << 60), -row)[row % 4]
    if case == "const":
        return (1 << 80) + 7
    if case == "mix":
        return (0, 1 << 64, UINT128_MAX, 5, (row << 64) + row, 1 << 127)[row % 6]
    return (1 << 70) + 3


def exact_rows() -> list:
    return [[row] + [exact_value(t, case, i, row) for i, (_, t, case) in enumerate(EXACT_COLUMNS)]
            for row in range(EXACT_ROWS)]


# X holds every ORDER BY boundary of each exact type: (h, u, d4, d38), with nulls.
EXACT_ORDER_ROWS = [
    [0, INT128_MIN, 0, -9999, -(10**38 - 1)],
    [1, -(1 << 64), 1, -5, -1],
    [2, -1, 1 << 63, -1, 0],
    [3, 0, (1 << 64) - 1, 0, 1],
    [4, 1, 1 << 64, 1, 10**37],
    [5, (1 << 64) - 1, 1 << 127, 5, 10**38 - 1],
    [6, 1 << 64, UINT128_MAX, 9999, -(1 << 64)],
    [7, INT128_MAX, 5, 25, 1 << 64],
    [8, None, None, None, None],
]
EXACT_ORDER_COLUMNS = [("h", "INT128"), ("u", "UINT128"), ("d4", "DECIMAL(4, 1)"),
                       ("d38", "DECIMAL(38, 10)")]
EXACT_REL_COLUMNS = [("d2", "DECIMAL(18, 2)"), ("d4", "DECIMAL(38, 4)"), ("h", "INT128"),
                     ("u", "UINT128")]
EXACT_KEYS = [-(1 << 100), -1, 0, 7, 1 << 90]


def exact_rel_rows() -> list:
    """R rows [from, to, d2, d4, h, u]: one edge per N row, small mixed-sign INT128 values so
    the column is bit-packed, with nulls."""
    out = []
    for row in range(EXACT_ROWS):
        if row % 13 == 0:
            values = [None, None, None, None]
        else:
            values = [row * 4099 % 200001 - 100000, (row * 10**25 + row) * (1 if row % 3 else -1),
                      row % 1023 - 511, None if row % 7 == 0 else (row << 64) + 1]
        out.append([row, (row * 7 + 1) % EXACT_ROWS] + values)
    return out


def exact_ddl() -> list:
    columns = ", ".join(f"{name} {type_name}" for name, type_name, _ in EXACT_COLUMNS)
    order = ", ".join(f"{name} {type_name}" for name, type_name in EXACT_ORDER_COLUMNS)
    rel = ", ".join(f"{name} {type_name}" for name, type_name in EXACT_REL_COLUMNS)
    return [
        f"CREATE NODE TABLE {EXACT_TABLE}(id SERIAL, {columns}, PRIMARY KEY(id));",
        f"CREATE NODE TABLE {EXACT_ORDER_TABLE}(id SERIAL, {order}, PRIMARY KEY(id));",
        f"CREATE REL TABLE {EXACT_REL_TABLE}(FROM {EXACT_TABLE} TO {EXACT_TABLE}, {rel});",
        f"CREATE NODE TABLE {EXACT_KEY_TABLE}(k INT128, v INT64, PRIMARY KEY(k));",
    ]


def exact_key_statements() -> list:
    return [f"CREATE (:{EXACT_KEY_TABLE} {{k: CAST({key} AS INT128), v: {i}}});"
            for i, key in enumerate(EXACT_KEYS)]


def exact_csv_cell(value, type_name: str) -> str:
    return "" if value is None else exact_text(value, type_name)


def build_exact_db(binary: Path, db_path: Path, history_dir: Path, tmp_dir: Path) -> None:
    """One single-threaded session creates the tables, loads N, X and R through serial COPYs,
    inserts K and checkpoints; N and X take SERIAL keys, which COPY assigns in CSV order."""
    tag = f"{db_path.parent.name}-{db_path.name}"
    files = {}
    node_types = [t for _, t, _ in EXACT_COLUMNS]
    order_types = [t for _, t in EXACT_ORDER_COLUMNS]
    rel_types = ["INT64", "INT64"] + [t for _, t in EXACT_REL_COLUMNS]
    for table, rows, types in ((EXACT_TABLE, [r[1:] for r in exact_rows()], node_types),
                               (EXACT_ORDER_TABLE, [r[1:] for r in EXACT_ORDER_ROWS], order_types),
                               (EXACT_REL_TABLE, exact_rel_rows(), rel_types)):
        files[table] = tmp_dir / f"{tag}-{table}.csv"
        with files[table].open("w", newline="") as handle:
            writer = csv.writer(handle)
            for row in rows:
                writer.writerow([exact_csv_cell(v, t) for v, t in zip(row, types)])
    names = ", ".join(name for name, _, _ in EXACT_COLUMNS)
    order_names = ", ".join(name for name, _ in EXACT_ORDER_COLUMNS)
    script = "\n".join(["CALL threads=1;"] + exact_ddl() + [
        f"COPY {EXACT_TABLE}({names}) FROM '{files[EXACT_TABLE]}' (header=false, parallel=false);",
        f"COPY {EXACT_ORDER_TABLE}({order_names}) FROM '{files[EXACT_ORDER_TABLE]}' "
        "(header=false, parallel=false);",
        f"COPY {EXACT_REL_TABLE} FROM '{files[EXACT_REL_TABLE]}' (header=false, parallel=false);",
        *exact_key_statements(), "CHECKPOINT;", ":quit", ""])
    run_lbug_script(binary, db_path, script, history_dir, tmp_dir, f"{tag}-create")
    assert_clean_close(db_path)


def exact_segment_facts(seg: dict, physical: str, metadata_base: int | None = None) -> dict:
    comp = seg["meta"]["comp"]
    record = {"codec": CODEC_NAMES.get(comp["alg"], f"UNKNOWN({comp['alg']})"),
              "numValues": seg["meta"]["numValues"], "numPages": seg["meta"]["numPages"],
              "hasNullChunk": seg["nullMeta"] is not None}
    if metadata_base is not None:
        # The file offset of the codec byte, for derived negative cases.
        record["algorithmOffset"] = metadata_base + comp["algOffset"]
    if comp["alg"] == 1:
        info = packing_info(comp, physical)
        record.update({"bitWidth": info["bitWidth"], "hasNegative": info["hasNegative"],
                       "offset": str(info["offset"]), "min": str(info["min"]),
                       "max": str(info["max"])})
    elif comp["alg"] == 3:
        record["value"] = str(decode_storage_value(comp["min"], physical))
    return record


def exact_chunk_facts(decoded: dict) -> dict:
    """Per N and X column and per R property column and direction, each segment's codec and
    packing info, read from the native metadata."""
    out = {}
    tables = tables_by_name(decoded)
    metadata_base = decoded["header"]["metadataStart"] * PAGE_SIZE
    for table, columns in ((EXACT_TABLE, [(n, t) for n, t, _ in EXACT_COLUMNS]),
                           (EXACT_ORDER_TABLE, EXACT_ORDER_COLUMNS)):
        groups = decoded["walker"][tables[table]]["groups"]
        if len(groups) != 1:
            die(f"{EXACT_DB}.{table}: expected one node group, got {len(groups)}")
        chunks = groups[0]["body"]["chunks"]
        facts = {}
        for (name, type_name), chunk in zip([("id", "SERIAL")] + columns, chunks):
            if type_name == "SERIAL":
                continue
            physical = exact_physical(type_name)
            facts[name] = {"type": type_name, "physical": physical,
                           "segments": [exact_segment_facts(seg, physical, metadata_base)
                                        for seg in chunk["segments"]]}
        out[table] = facts
    rel = {}
    (_, inners), = decoded["rels"]
    (_, _, forward, backward), = inners
    for direction, (_, groups, _) in (("forward", forward), ("backward", backward)):
        if len(groups) != 1:
            die(f"{EXACT_DB}.{EXACT_REL_TABLE}: expected one {direction} node group")
        _, _, _, body = groups[0]
        chunks = [[segment_dict(s) for s in chunk[1]] for chunk in body[3][0]]
        # The property chunks follow the neighbour-ID chunk, in declaration order.
        properties = chunks[-len(EXACT_REL_COLUMNS):]
        for (name, type_name), segs in zip(EXACT_REL_COLUMNS, properties):
            physical = exact_physical(type_name)
            if segs[0]["type"][1] != physical:
                die(f"{EXACT_DB}.{EXACT_REL_TABLE}.{name}: physical {segs[0]['type'][1]}, "
                    f"expected {physical}")
            rel.setdefault(name, {"type": type_name, "physical": physical})[direction] = [
                exact_segment_facts(seg, physical) for seg in segs]
    out[EXACT_REL_TABLE] = rel
    return out


def exact_coverage_gaps(chunk_facts: dict) -> list:
    """The node-scan delta's "Exact numeric fixture coverage is verified" check, plus the
    relationship properties of the CSR delta."""
    gaps = []
    segments = {}
    for table in (EXACT_TABLE, EXACT_ORDER_TABLE):
        for name, fact in chunk_facts[table].items():
            for seg in fact["segments"]:
                segments.setdefault(fact["type"], []).append((name, seg))
    int128 = [seg for _, seg in segments.get("INT128", [])]
    packed = [s for s in int128 if s["codec"] == "INTEGER_BITPACKING"]
    wanted = {
        "INT128: an uncompressed segment": any(s["codec"] == "UNCOMPRESSED" for s in int128),
        "INT128: a constant segment": any(s["codec"] == "CONSTANT" for s in int128),
        "INT128: a bit-packed segment with a width above 64": any(s["bitWidth"] > 64
                                                                  for s in packed),
        "INT128: a bit-packed segment with a width below 64": any(s["bitWidth"] < 64
                                                                  for s in packed),
        "INT128: a bit-packed segment with a frame of reference": any(s["offset"] != "0"
                                                                      for s in packed),
        "INT128: nulls in a bit-packed segment": any(s["hasNullChunk"] for s in packed),
        "UINT128: an uncompressed segment with nulls": any(
            s["codec"] == "UNCOMPRESSED" and s["hasNullChunk"]
            for _, s in segments.get("UINT128", [])),
    }
    for type_name in ("DECIMAL(4, 1)", "DECIMAL(9, 2)", "DECIMAL(18, 3)", "DECIMAL(38, 10)"):
        segs = [s for _, s in segments.get(type_name, [])]
        wanted[f"{type_name}: a bit-packed segment with negative values"] = any(
            s["codec"] == "INTEGER_BITPACKING" and s["hasNegative"] for s in segs)
        wanted[f"{type_name}: a constant segment"] = any(s["codec"] == "CONSTANT" for s in segs)
    if any(s["codec"] != "UNCOMPRESSED" for _, s in segments.get("UINT128", [])):
        gaps.append("UINT128: a segment that is not UNCOMPRESSED")
    gaps += [what for what, present in wanted.items() if not present]
    for name, fact in chunk_facts[EXACT_REL_TABLE].items():
        for direction in ("forward", "backward"):
            if direction not in fact:
                gaps.append(f"{EXACT_REL_TABLE}.{name}: missing the {direction} direction")
    for direction in ("forward", "backward"):
        h = chunk_facts[EXACT_REL_TABLE]["h"].get(direction, [])
        if not any(s["codec"] == "INTEGER_BITPACKING" and s["hasNullChunk"] for s in h):
            gaps.append(f"{EXACT_REL_TABLE}.h {direction}: no bit-packed segment with nulls")
    return gaps


def exact_decoded_rows(decoded: dict, db_bytes: bytes, table: str, types: list) -> list:
    """Rows [id, values...] of a node table decoded from the bytes by the reference decoder;
    decimals as scaled integers."""
    tid = tables_by_name(decoded)[table]
    chunks = decoded["walker"][tid]["groups"][0]["body"]["chunks"]
    if len(chunks) != len(types):
        die(f"{EXACT_DB}.{table}: {len(chunks)} columns, expected {len(types)}")
    columns = []
    for chunk, type_name in zip(chunks, types):
        physical = "INT64" if type_name == "SERIAL" else exact_physical(type_name)
        values, nulls = [], []
        for seg in chunk["segments"]:
            values += decode_segment(seg, db_bytes, physical)
            seg_nulls = decode_null_chunk(seg, db_bytes)
            nulls += seg_nulls * seg["meta"]["numValues"] if len(seg_nulls) == 1 and \
                seg["nullMeta"] is None else seg_nulls
        columns.append([None if null else value for value, null in zip(values, nulls)])
    return [list(row) for row in zip(*columns)]


def exact_text_rows(rows: list, types: list) -> list:
    return [[exact_text(v, t) for v, t in zip(row, types)] for row in rows]


def exact_values_document(rows: list) -> bytes:
    """Values as native's text: integers, and decimals with their point inserted; the scaled
    integer of a decimal is its text without the point."""
    types = ["SERIAL"] + [t for _, t, _ in EXACT_COLUMNS]
    doc = {"schema": EXACT_VALUES_SCHEMA,
           "encoding": "INT128 and UINT128 values are decimal integer text, DECIMAL values "
                       "native's decimal text; null is JSON null",
           "tables": {
               EXACT_TABLE: {"columns": [["id", "SERIAL"]] + [[n, t] for n, t, _ in
                                                             EXACT_COLUMNS],
                             "rows": exact_text_rows(rows, types)},
               EXACT_ORDER_TABLE: {"columns": [["id", "SERIAL"]] + [[n, t] for n, t in
                                                                   EXACT_ORDER_COLUMNS],
                                   "rows": exact_text_rows(
                                       EXACT_ORDER_ROWS,
                                       ["SERIAL"] + [t for _, t in EXACT_ORDER_COLUMNS])}}}
    return (json.dumps(doc, separators=(",", ":")) + "\n").encode()


# Queries captured through the released liblbug C API: native's value text of every exact type.
EXACT_API_QUERIES = {
    "full-projection-N": f"MATCH (n:{EXACT_TABLE}) RETURN n.* ORDER BY n.id",
    "full-projection-X": f"MATCH (n:{EXACT_ORDER_TABLE}) RETURN n.* ORDER BY n.id",
    **{f"order-by-X-{name}{suffix}": f"MATCH (n:{EXACT_ORDER_TABLE}) RETURN n.id, n.{name} "
                                      f"ORDER BY n.{name}{' DESC' if suffix else ''}"
       for name, _ in EXACT_ORDER_COLUMNS for suffix in ("", "-desc")},
    "rel-projection-R": f"MATCH (a:{EXACT_TABLE})-[e:{EXACT_REL_TABLE}]->(b:{EXACT_TABLE}) "
                        "RETURN a.id, b.id, e.d2, e.d4, e.h, e.u ORDER BY a.id, b.id",
    "key-filter-K": f"MATCH (k:{EXACT_KEY_TABLE}) WHERE k.k = CAST(7 AS INT128) RETURN k.k, k.v",
    "key-projection-K": f"MATCH (k:{EXACT_KEY_TABLE}) RETURN k.k, k.v ORDER BY k.v",
}


def exact_api_captures(db_path: Path) -> dict:
    from lbug_oracle import ORACLE_ASSET, oracle_library

    request = {"library": str(oracle_library()), "db": str(db_path), "queries": EXACT_API_QUERIES}
    with tempfile.TemporaryDirectory(prefix="exact-api-") as scratch:
        result = subprocess.run([sys.executable, "-I", str(Path(__file__).resolve()),
                                 "--floats-api-worker"], input=json.dumps(request), text=True,
                                capture_output=True, cwd=scratch, timeout=300)
    if result.returncode:
        die(f"{EXACT_DB}: liblbug capture failed ({result.returncode}): {result.stderr[-800:]}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE_ASSET["reportedVersion"]:
        die(f"{EXACT_DB}: wrong liblbug version {answer['version']!r}")
    results = dict(answer["results"])
    for label in ("full-projection-N", "rel-projection-R"):
        full = dict(results[label])
        full["rowsSha256"] = rows_digest(full.pop("rows"))
        results[label] = full
    return {"oracle": {key: ORACLE_ASSET[key] for key in
                       ("asset", "assetUrl", "assetSha256", "reportedVersion")},
            "entryPoint": "lbug_connection_query on the shipped database opened read-only; "
                          "values through lbug_value_to_string",
            "queries": EXACT_API_QUERIES, "results": results}


def exact_order_key(value, type_name: str) -> int:
    """Native's ORDER BY key (order_by_key_encoder.cpp at v0.22.1): a decimal sorts as its
    physical integer, INT128 as its high word with the sign flipped then the low word, UINT128
    as high then low; each is numeric order."""
    return value


def exact_cross_check(captures: dict, rows: list) -> None:
    results = captures["results"]
    types = ["SERIAL"] + [t for _, t, _ in EXACT_COLUMNS]
    if results["full-projection-N"]["rowsSha256"] != rows_digest(exact_text_rows(rows, types)):
        die(f"{EXACT_DB}: liblbug rows of {EXACT_TABLE} disagree with the recipe")
    order_types = ["SERIAL"] + [t for _, t in EXACT_ORDER_COLUMNS]
    if results["full-projection-X"]["rows"] != exact_text_rows(EXACT_ORDER_ROWS, order_types):
        die(f"{EXACT_DB}: liblbug rows of {EXACT_ORDER_TABLE} disagree with the recipe")
    rel_types = ["SERIAL", "SERIAL"] + [t for _, t in EXACT_REL_COLUMNS]
    rel = sorted(exact_rel_rows(), key=lambda r: (r[0], r[1]))
    if results["rel-projection-R"]["rowsSha256"] != rows_digest(exact_text_rows(rel, rel_types)):
        die(f"{EXACT_DB}: liblbug rows of {EXACT_REL_TABLE} disagree with the recipe")
    for index, (name, type_name) in enumerate(EXACT_ORDER_COLUMNS, 1):
        for suffix, reverse in (("", False), ("-desc", True)):
            live = [r for r in EXACT_ORDER_ROWS if r[index] is not None]
            nulls = [r for r in EXACT_ORDER_ROWS if r[index] is None]
            ordered = sorted(live, key=lambda r: exact_order_key(r[index], type_name),
                             reverse=reverse)
            ordered = (nulls + ordered) if reverse else (ordered + nulls)
            want = [[str(r[0]), exact_text(r[index], type_name)] for r in ordered]
            got = results[f"order-by-X-{name}{suffix}"]["rows"]
            if got != want:
                die(f"{EXACT_DB}: ORDER BY {name}{suffix} {got} disagrees with numeric order "
                    f"{want}")
    if results["key-filter-K"]["rows"] != [["7", "3"]]:
        die(f"{EXACT_DB}: INT128 key filter returned {results['key-filter-K']['rows']}")


def generate_exact(binary: Path, history_dir: Path, tmp_dir: Path) -> dict:
    """Builds twice, verifies, and captures exact-db; returns its manifest entry."""
    builds = []
    for attempt in ("build", "rebuild"):
        build_dir = tmp_dir / f"exact-{attempt}"
        build_dir.mkdir()
        db_path = build_dir / EXACT_DB
        build_exact_db(binary, db_path, history_dir, tmp_dir)
        builds.append(db_path)
    data = builds[0].read_bytes()
    again = builds[1].read_bytes()
    decoded = decode_database(data, EXACT_DB)
    decoded["rels"] = read_rels(data, decoded)
    excluded = struct_non_reproducible_ranges(decoded, data)
    again_decoded = decode_database(again, EXACT_DB)
    if struct_non_reproducible_ranges(again_decoded, again) != excluded:
        die(f"{EXACT_DB}: rebuild has a different catalog, metadata, or free-page geometry")
    differing = differing_outside(data, again, excluded)
    if differing:
        die(f"{EXACT_DB}: rebuild differs in {differing} bytes outside {excluded}")
    chunk_facts = exact_chunk_facts(decoded)
    gaps = exact_coverage_gaps(chunk_facts)
    if gaps:
        die(f"{EXACT_DB}: coverage gaps: " + "; ".join(gaps))
    rows = exact_rows()
    exact_verify_decode(decoded, data, rows)

    shutil.rmtree(FIXTURE_ROOT / EXACT_DB, ignore_errors=True)
    (FIXTURE_ROOT / EXACT_DB).mkdir(parents=True)
    (FIXTURE_ROOT / EXACT_DB / EXACT_DB).write_bytes(data)
    (FIXTURE_ROOT / EXACT_VALUES_FILE).write_bytes(exact_values_document(rows))
    captures = exact_api_captures(builds[0])
    if builds[0].read_bytes() != data:
        die(f"{EXACT_DB}: read-only captures changed the database")
    exact_cross_check(captures, rows)
    (FIXTURE_ROOT / EXACT_CAPTURES_FILE).write_text(json.dumps(captures, indent=1) + "\n")
    tfacts = table_facts(decoded, data, verify_values=False)
    return {
        "description": f"{EXACT_TABLE} node table ({EXACT_ROWS} rows, one node group) with a "
                       "SERIAL key and INT128, UINT128 and DECIMAL columns per codec case; "
                       f"{EXACT_ORDER_TABLE} holds each type's ORDER BY boundaries; "
                       f"{EXACT_REL_TABLE} is a relationship table with DECIMAL(18, 2), "
                       f"DECIMAL(38, 4), INT128 and UINT128 properties; {EXACT_KEY_TABLE} has an "
                       "INT128 primary key",
        "generatedAt": date.today().isoformat(),
        "recipe": {
            "statements": ["CALL threads=1;"] + exact_ddl() + [
                f"COPY {EXACT_TABLE}(<every column but id>) FROM '<csv of exact_rows()>' "
                "(header=false, parallel=false);",
                f"COPY {EXACT_ORDER_TABLE}(<every column but id>) FROM "
                "'<csv of EXACT_ORDER_ROWS>' (header=false, parallel=false);",
                f"COPY {EXACT_REL_TABLE} FROM '<csv of exact_rel_rows()>' "
                "(header=false, parallel=false);",
                *exact_key_statements(), "CHECKPOINT;"],
            "rows": EXACT_ROWS,
            "cases": EXACT_CASES,
            "valueRule": "exact_value, EXACT_ORDER_ROWS and exact_rel_rows in "
                         "tools/generate-node-scan-fixtures.py; CSV spells decimals as their "
                         "native text",
        },
        "codecChoice": "INT128 and decimals use integer bit-packing through their physical type "
                       "(getPackingInfo in compression.cpp at v0.22.1), CONSTANT when min == "
                       "max, and UNCOMPRESSED when the packed width would be the full width or "
                       "the minimum is INT128_MIN; UINT128 is always UNCOMPRESSED",
        "int128Packing": "32-value chunks as one LSB-first bit stream over little-endian 32-bit "
                         "words, value i at bits [i*w, (i+1)*w) of its page's chunk; sign "
                         "extension from w when hasNegative; then the offset added modulo "
                         "2^128 (bitpacking_int128.cpp)",
        "header": decoded["header"],
        "dbFile": {"path": f"{EXACT_DB}/{EXACT_DB}", "size": len(data),
                   "sha256": sha256_bytes(data)},
        "walOrShadowFiles": [],
        "reproducibility": {
            "excludedByteRanges": excluded,
            "verifiedAtGeneration": "a second build from the same recipe matched every byte "
                                    "outside the excluded ranges",
        },
        "tables": public_table_facts(tfacts),
        "chunkFacts": chunk_facts,
        "valuesFile": EXACT_VALUES_FILE,
        "capturesFile": EXACT_CAPTURES_FILE,
    }


def exact_verify_decode(decoded: dict, data: bytes, rows: list) -> None:
    types = ["SERIAL"] + [t for _, t, _ in EXACT_COLUMNS]
    if exact_decoded_rows(decoded, data, EXACT_TABLE, types) != rows:
        die(f"{EXACT_DB}: the reference decoder disagrees with the recipe for {EXACT_TABLE}")
    order_types = ["SERIAL"] + [t for _, t in EXACT_ORDER_COLUMNS]
    if exact_decoded_rows(decoded, data, EXACT_ORDER_TABLE, order_types) != EXACT_ORDER_ROWS:
        die(f"{EXACT_DB}: the reference decoder disagrees with the recipe for "
            f"{EXACT_ORDER_TABLE}")


def check_exact(manifest: dict) -> None:
    entry = manifest["databases"][EXACT_DB]
    data = (FIXTURE_ROOT / entry["dbFile"]["path"]).read_bytes()
    if entry["dbFile"]["sha256"] != sha256_bytes(data) or entry["dbFile"]["size"] != len(data):
        die(f"{EXACT_DB}: shipped database bytes disagree with the manifest record")
    leftovers = sorted(p.name for p in (FIXTURE_ROOT / EXACT_DB).glob(EXACT_DB + ".*"))
    if leftovers or entry["walOrShadowFiles"]:
        die(f"{EXACT_DB}: pending artifacts present: {leftovers}")
    decoded = decode_database(data, EXACT_DB)
    decoded["rels"] = read_rels(data, decoded)
    if entry["reproducibility"]["excludedByteRanges"] != struct_non_reproducible_ranges(decoded,
                                                                                     data):
        die(f"{EXACT_DB}: reproducibility exclusions drifted from the shipped geometry")
    chunk_facts = exact_chunk_facts(decoded)
    if entry["chunkFacts"] != json.loads(json.dumps(chunk_facts)):
        die(f"{EXACT_DB}: recorded chunk facts drifted from the shipped bytes")
    gaps = exact_coverage_gaps(chunk_facts)
    if gaps:
        die(f"{EXACT_DB}: coverage gaps: " + "; ".join(gaps))
    rows = exact_rows()
    exact_verify_decode(decoded, data, rows)
    if (FIXTURE_ROOT / entry["valuesFile"]).read_bytes() != exact_values_document(rows):
        die(f"{EXACT_DB}: {entry['valuesFile']} disagrees with the recipe")
    captures = json.loads((FIXTURE_ROOT / entry["capturesFile"]).read_text())
    if captures["queries"] != EXACT_API_QUERIES:
        die(f"{EXACT_DB}: captured queries drifted from the generator")
    exact_cross_check(captures, rows)


def generate_exact_only() -> int:
    """Regenerates only exact-db and merges its entry and files into the manifest."""
    binary = oracle_binary()
    verify_oracle(binary)
    target_commit()
    manifest = json.loads(MANIFEST.read_text())
    tmp_dir = Path(tempfile.mkdtemp(prefix="lbug-node-scan-exact-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()
    entry = generate_exact(binary, history_dir, tmp_dir)
    manifest["databases"][EXACT_DB] = entry
    files = {rel: rec for rel, rec in manifest["files"].items()
             if (FIXTURE_ROOT / rel).is_file()}
    record_tree_files(files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    shutil.rmtree(tmp_dir, ignore_errors=True)
    print(f"generated {EXACT_DB}: {entry['dbFile']['size']} bytes")
    return 0


# ---------------------------------------------------------------------------
# temporal-db (change 124): the five timestamp types in every form native writes
# ---------------------------------------------------------------------------

TEMPORAL_DB = "temporal-db"
TEMPORAL_TABLE = "N"
TEMPORAL_ORDER_TABLE = "X"
TEMPORAL_REL_TABLE = "R"
TEMPORAL_KEY_TABLE = "K"
TEMPORAL_ROWS = 2000
TEMPORAL_INSERT_BATCH = 200
TEMPORAL_NULL_EVERY = 11
TEMPORAL_VALUES_FILE = f"{TEMPORAL_DB}/expected-values.json"
TEMPORAL_VALUES_SCHEMA = "ladybug4j.temporal-scan-expected-values/1"
TEMPORAL_CAPTURES_FILE = f"{TEMPORAL_DB}/api-captures.json"
TS_INT64_MIN, TS_INT64_MAX = -(1 << 63), (1 << 63) - 1
# (column prefix, type, microseconds per unit as a fraction numerator/denominator).
TEMPORAL_TYPES = [("ts", "TIMESTAMP"), ("sec", "TIMESTAMP_SEC"), ("ms", "TIMESTAMP_MS"),
                  ("ns", "TIMESTAMP_NS"), ("tz", "TIMESTAMP_TZ")]
TEMPORAL_UNITS = {"TIMESTAMP": 1, "TIMESTAMP_TZ": 1, "TIMESTAMP_SEC": 1_000_000,
                  "TIMESTAMP_MS": 1000, "TIMESTAMP_NS": None}
TEMPORAL_CASES = {
    "pos": "2020 instants plus a few units per row, with nulls: bit-packed with a positive "
           "frame of reference; every TIMESTAMP value lies before 2030, so a window from 2030 "
           "skips the chunked group",
    "neg": "1960 instants minus a few units per row, with nulls: values before the epoch, "
           "packed like a mixed-sign range",
    "mix": "small mixed-sign counts around the epoch, with nulls",
    "const": "one repeated 2024-06-01 instant: CONSTANT",
    "full": "the unit's INT64 minimum and maximum and values across the range, with nulls: "
            "UNCOMPRESSED",
}
TEMPORAL_COLUMNS = [(f"{prefix}_{case}", type_name, case)
                    for prefix, type_name in TEMPORAL_TYPES for case in TEMPORAL_CASES]
MICROS_2020 = 1577836800000000
MICROS_1960 = -315619200000000
MICROS_2024_06_01 = 1717200000000000
MICROS_2030 = 1893456000000000


def temporal_in_unit(micros: int, type_name: str) -> int:
    unit = TEMPORAL_UNITS[type_name]
    return micros * 1000 if unit is None else micros // unit


def temporal_value(type_name: str, case: str, column_index: int, row: int):
    """The recipe value of one cell, the raw int64 count in the type's unit; None is null."""
    if case != "const" and (row + column_index) % TEMPORAL_NULL_EVERY == 0:
        return None
    if case == "pos":
        return temporal_in_unit(MICROS_2020, type_name) + row * 7 + row % 3
    if case == "neg":
        return temporal_in_unit(MICROS_1960, type_name) - row * 13
    if case == "mix":
        return row % 511 - 255
    if case == "const":
        return temporal_in_unit(MICROS_2024_06_01, type_name)
    return (TS_INT64_MIN, TS_INT64_MAX, (row << 40) - (row << 20), -row)[row % 4]


def temporal_rows() -> list:
    return [[temporal_value(t, case, i, row) for i, (_, t, case) in enumerate(TEMPORAL_COLUMNS)]
            for row in range(TEMPORAL_ROWS)]


# X holds the ORDER BY boundaries of every timestamp type, the same raw counts in each unit.
TEMPORAL_ORDER_VALUES = [TS_INT64_MIN, -1577836800, -1, 0, 1, 1577836800123, TS_INT64_MAX, None]
TEMPORAL_ORDER_COLUMNS = [(prefix, type_name) for prefix, type_name in TEMPORAL_TYPES]
TEMPORAL_REL_COLUMNS = [(prefix, type_name) for prefix, type_name in TEMPORAL_TYPES]
TEMPORAL_KEYS = [-62135596800000000, -1, 0, MICROS_2020, MICROS_2024_06_01]


def temporal_order_rows() -> list:
    return [[value] * len(TEMPORAL_ORDER_COLUMNS) for value in TEMPORAL_ORDER_VALUES]


def temporal_rel_rows() -> list:
    """R rows [from, to, ts, sec, ms, ns, tz]: one edge per N row; ts walks from 2024-06-01 in
    one-minute steps, so a one-day window selects part of the edges; the others are small
    mixed-sign counts, bit-packed, with nulls."""
    out = []
    for row in range(TEMPORAL_ROWS):
        if row % 13 == 0:
            values = [None] * len(TEMPORAL_REL_COLUMNS)
        else:
            values = [MICROS_2024_06_01 + row * 60_000_000, row % 1023 - 511,
                      -row * 1000 - row % 7, row * 1000 + 500 - (row % 3) * 1000,
                      None if row % 7 == 0 else MICROS_1960 + row]
        out.append([row, (row * 7 + 1) % TEMPORAL_ROWS] + values)
    return out


def temporal_ddl() -> list:
    columns = ", ".join(f"{name} {type_name}" for name, type_name, _ in TEMPORAL_COLUMNS)
    order = ", ".join(f"{name} {type_name}" for name, type_name in TEMPORAL_ORDER_COLUMNS)
    rel = ", ".join(f"{name} {type_name}" for name, type_name in TEMPORAL_REL_COLUMNS)
    return [
        f"CREATE NODE TABLE {TEMPORAL_TABLE}(id INT64, {columns}, PRIMARY KEY(id));",
        f"CREATE NODE TABLE {TEMPORAL_ORDER_TABLE}(id INT64, {order}, PRIMARY KEY(id));",
        f"CREATE REL TABLE {TEMPORAL_REL_TABLE}(FROM {TEMPORAL_TABLE} TO {TEMPORAL_TABLE}, {rel});",
        f"CREATE NODE TABLE {TEMPORAL_KEY_TABLE}(k TIMESTAMP, v INT64, PRIMARY KEY(k));",
    ]


def temporal_inserts() -> list:
    """(prepared statement, {parameter: [type, raw]}) of every row, in insertion order."""
    def create(table: str, row_id: int, columns: list, values: list) -> tuple:
        present = [(name, type_name, value)
                   for (name, type_name), value in zip(columns, values) if value is not None]
        fields = "".join(f", {name}: ${name}" for name, _, _ in present)
        return (f"CREATE (:{table} {{id: {row_id}{fields}}})",
                {name: [type_name, value] for name, type_name, value in present})

    node_columns = [(name, type_name) for name, type_name, _ in TEMPORAL_COLUMNS]
    out = [create(TEMPORAL_TABLE, row, node_columns, values)
           for row, values in enumerate(temporal_rows())]
    out += [create(TEMPORAL_ORDER_TABLE, row, TEMPORAL_ORDER_COLUMNS, values)
            for row, values in enumerate(temporal_order_rows())]
    for source, target, *values in temporal_rel_rows():
        present = [(name, type_name, value)
                   for (name, type_name), value in zip(TEMPORAL_REL_COLUMNS, values)
                   if value is not None]
        fields = ", ".join(f"{name}: ${name}" for name, _, _ in present)
        out.append((f"MATCH (a:{TEMPORAL_TABLE} {{id: {source}}}), (b:{TEMPORAL_TABLE} "
                    f"{{id: {target}}}) CREATE (a)-[:{TEMPORAL_REL_TABLE} {{{fields}}}]->(b)",
                    {name: [type_name, value] for name, type_name, value in present}))
    out += [(f"CREATE (:{TEMPORAL_KEY_TABLE} {{k: $k, v: {index}}})", {"k": ["TIMESTAMP", key]})
            for index, key in enumerate(TEMPORAL_KEYS)]
    return out


def temporal_build_worker(request: dict) -> dict:
    """Runs in an isolated child process: creates the database through liblbug with one thread,
    runs the DDL, inserts every row with typed timestamp binds in batched transactions, checkpoints
    and closes. COPY cannot load these rows: CSV text has no form for SEC and MS counts beyond
    year 294247, and drops nanoseconds."""
    import ctypes

    import lbug_capi as api

    lib = api.load(request["library"])
    config = lib.lbug_default_system_config()
    config.max_num_threads = 1
    config.buffer_pool_size = 2 << 30
    database, connection = api.Handle(), api.Handle()
    if lib.lbug_database_init(request["db"].encode(), config, ctypes.byref(database)) or \
            lib.lbug_connection_init(ctypes.byref(database), ctypes.byref(connection)):
        raise SystemExit("creating the database through liblbug failed")

    def query(text: str) -> None:
        result = api.QueryResult()
        lib.lbug_connection_query(ctypes.byref(connection), text.encode(), ctypes.byref(result))
        ok = lib.lbug_query_result_is_success(ctypes.byref(result))
        message = None if ok else api.string_result(
            lib, lib.lbug_query_result_get_error_message(ctypes.byref(result)))
        lib.lbug_query_result_destroy(ctypes.byref(result))
        if not ok:
            raise SystemExit(f"{text}: {message}")

    for statement in request["ddl"]:
        query(statement)
    query("BEGIN TRANSACTION;")
    prepared = {}
    for index, (text, parameters) in enumerate(request["inserts"]):
        if index and index % TEMPORAL_INSERT_BATCH == 0:
            query("COMMIT;")
            query("BEGIN TRANSACTION;")
        if text not in prepared:
            statement = api.PreparedStatement()
            lib.lbug_connection_prepare(ctypes.byref(connection), text.encode(),
                                        ctypes.byref(statement))
            if not lib.lbug_prepared_statement_is_success(ctypes.byref(statement)):
                raise SystemExit(f"{text}: " + api.string_result(
                    lib, lib.lbug_prepared_statement_get_error_message(ctypes.byref(statement))))
            prepared[text] = statement
        statement = prepared[text]
        for name, (type_name, raw) in parameters.items():
            bind = getattr(lib, "lbug_prepared_statement_bind_timestamp"
                                + api.TIMESTAMP_SUFFIXES[type_name])
            if bind(ctypes.byref(statement), name.encode(), api.Timestamp(raw)):
                raise SystemExit(f"binding {name} failed: {text}")
        result = api.QueryResult()
        lib.lbug_connection_execute(ctypes.byref(connection), ctypes.byref(statement),
                                    ctypes.byref(result))
        ok = lib.lbug_query_result_is_success(ctypes.byref(result))
        message = None if ok else api.string_result(
            lib, lib.lbug_query_result_get_error_message(ctypes.byref(result)))
        lib.lbug_query_result_destroy(ctypes.byref(result))
        if not ok:
            raise SystemExit(f"{text} {parameters}: {message}")
    for statement in prepared.values():
        lib.lbug_prepared_statement_destroy(ctypes.byref(statement))
    query("COMMIT;")
    query("CHECKPOINT;")
    api.close(lib, database, connection)
    return {"version": api.version(lib)}


def build_temporal_db(db_path: Path) -> None:
    from lbug_oracle import ORACLE_ASSET, oracle_library

    request = {"library": str(oracle_library()), "db": str(db_path), "ddl": temporal_ddl(),
               "inserts": temporal_inserts()}
    with tempfile.TemporaryDirectory(prefix="temporal-build-") as scratch:
        result = subprocess.run([sys.executable, "-I", str(Path(__file__).resolve()),
                                 "--temporal-build-worker"], input=json.dumps(request), text=True,
                                capture_output=True, cwd=scratch, timeout=600)
    if result.returncode:
        die(f"{TEMPORAL_DB}: liblbug build failed ({result.returncode}): {result.stderr[-800:]}")
    if json.loads(result.stdout)["version"] != ORACLE_ASSET["reportedVersion"]:
        die(f"{TEMPORAL_DB}: wrong liblbug version")
    assert_clean_close(db_path)


def temporal_chunk_facts(decoded: dict) -> dict:
    """Per N and X column and per R property column and direction, each segment's codec and
    packing info, read from the native metadata."""
    out = {}
    tables = tables_by_name(decoded)
    metadata_base = decoded["header"]["metadataStart"] * PAGE_SIZE
    for table, columns in ((TEMPORAL_TABLE, [(n, t) for n, t, _ in TEMPORAL_COLUMNS]),
                           (TEMPORAL_ORDER_TABLE, TEMPORAL_ORDER_COLUMNS)):
        groups = decoded["walker"][tables[table]]["groups"]
        if len(groups) != 1:
            die(f"{TEMPORAL_DB}.{table}: expected one node group, got {len(groups)}")
        chunks = groups[0]["body"]["chunks"]
        facts = {}
        for (name, type_name), chunk in zip([("id", "INT64")] + columns, chunks):
            if name == "id":
                continue
            facts[name] = {"type": type_name, "physical": "INT64",
                           "segments": [exact_segment_facts(seg, "INT64", metadata_base)
                                        for seg in chunk["segments"]]}
        out[table] = facts
    rel = {}
    (_, inners), = decoded["rels"]
    (_, _, forward, backward), = inners
    for direction, (_, groups, _) in (("forward", forward), ("backward", backward)):
        if len(groups) != 1:
            die(f"{TEMPORAL_DB}.{TEMPORAL_REL_TABLE}: expected one {direction} node group")
        _, _, _, body = groups[0]
        chunks = [[segment_dict(s) for s in chunk[1]] for chunk in body[3][0]]
        properties = chunks[-len(TEMPORAL_REL_COLUMNS):]
        for (name, type_name), segs in zip(TEMPORAL_REL_COLUMNS, properties):
            if segs[0]["type"][1] != "INT64":
                die(f"{TEMPORAL_DB}.{TEMPORAL_REL_TABLE}.{name}: physical {segs[0]['type'][1]}")
            rel.setdefault(name, {"type": type_name, "physical": "INT64"})[direction] = [
                exact_segment_facts(seg, "INT64") for seg in segs]
    out[TEMPORAL_REL_TABLE] = rel
    return out


def temporal_coverage_gaps(chunk_facts: dict, rows: list) -> list:
    """The node-scan delta's "Timestamp fixture coverage is verified" check, plus the
    relationship properties of the CSR delta."""
    gaps = []
    segments = {}
    for table in (TEMPORAL_TABLE, TEMPORAL_ORDER_TABLE):
        for name, fact in chunk_facts[table].items():
            for seg in fact["segments"]:
                segments.setdefault(fact["type"], []).append((name, seg))
    for _, type_name in TEMPORAL_TYPES:
        segs = [seg for _, seg in segments.get(type_name, [])]
        packed = [s for s in segs if s["codec"] == "INTEGER_BITPACKING"]
        wanted = {
            "a bit-packed segment with a frame of reference": any(s["offset"] != "0"
                                                                  for s in packed),
            "a constant segment": any(s["codec"] == "CONSTANT" for s in segs),
            "nulls in a bit-packed segment": any(s["hasNullChunk"] for s in packed),
            "a value before the epoch": any(int(s.get("min", s.get("value", "0"))) < 0
                                            for s in segs),
        }
        if type_name == "TIMESTAMP":
            wanted["an uncompressed segment"] = any(s["codec"] == "UNCOMPRESSED" for s in segs)
        gaps += [f"{type_name}: {what}" for what, present in wanted.items() if not present]
    window = [name for name, fact in chunk_facts[TEMPORAL_TABLE].items()
              if fact["type"] == "TIMESTAMP"
              and all(s["codec"] == "INTEGER_BITPACKING" and int(s["max"]) < MICROS_2030
                      for s in fact["segments"])]
    if not window:
        gaps.append("no TIMESTAMP chunked group that a window from 2030 skips")
    for name, fact in chunk_facts[TEMPORAL_REL_TABLE].items():
        for direction in ("forward", "backward"):
            segs = fact.get(direction)
            if segs is None:
                gaps.append(f"{TEMPORAL_REL_TABLE}.{name}: missing the {direction} direction")
            elif not any(s["codec"] == "INTEGER_BITPACKING" and s["hasNullChunk"] for s in segs):
                gaps.append(f"{TEMPORAL_REL_TABLE}.{name} {direction}: no bit-packed segment "
                            "with nulls")
    return gaps


def temporal_decoded_rows(decoded: dict, db_bytes: bytes, table: str, width: int) -> list:
    """Rows [id, values...] of a node table decoded from the bytes by the reference decoder."""
    tid = tables_by_name(decoded)[table]
    chunks = decoded["walker"][tid]["groups"][0]["body"]["chunks"]
    if len(chunks) != width:
        die(f"{TEMPORAL_DB}.{table}: {len(chunks)} columns, expected {width}")
    columns = []
    for chunk in chunks:
        values, nulls = [], []
        for seg in chunk["segments"]:
            values += decode_segment(seg, db_bytes, "INT64")
            seg_nulls = decode_null_chunk(seg, db_bytes)
            nulls += seg_nulls * seg["meta"]["numValues"] if len(seg_nulls) == 1 and \
                seg["nullMeta"] is None else seg_nulls
        columns.append([None if null else value for value, null in zip(values, nulls)])
    return [list(row) for row in zip(*columns)]


def temporal_verify_decode(decoded: dict, data: bytes) -> None:
    rows = [[row] + values for row, values in enumerate(temporal_rows())]
    if temporal_decoded_rows(decoded, data, TEMPORAL_TABLE, 1 + len(TEMPORAL_COLUMNS)) != rows:
        die(f"{TEMPORAL_DB}: the reference decoder disagrees with the recipe for {TEMPORAL_TABLE}")
    order = [[row] + values for row, values in enumerate(temporal_order_rows())]
    if temporal_decoded_rows(decoded, data, TEMPORAL_ORDER_TABLE,
                             1 + len(TEMPORAL_ORDER_COLUMNS)) != order:
        die(f"{TEMPORAL_DB}: the reference decoder disagrees with the recipe for "
            f"{TEMPORAL_ORDER_TABLE}")


def temporal_values_document() -> bytes:
    """Raw int64 counts in each column's unit; null is JSON null. Native's text of each value is
    in the API captures."""
    doc = {"schema": TEMPORAL_VALUES_SCHEMA,
           "encoding": "every timestamp value is its stored int64 count in the column type's "
                       "unit; null is JSON null",
           "tables": {
               TEMPORAL_TABLE: {"columns": [["id", "INT64"]] + [[n, t] for n, t, _ in
                                                               TEMPORAL_COLUMNS],
                                "rows": [[row] + values
                                         for row, values in enumerate(temporal_rows())]},
               TEMPORAL_ORDER_TABLE: {"columns": [["id", "INT64"]] + [[n, t] for n, t in
                                                                     TEMPORAL_ORDER_COLUMNS],
                                      "rows": [[row] + values for row, values
                                               in enumerate(temporal_order_rows())]},
               TEMPORAL_REL_TABLE: {"columns": [["from", "INT64"], ["to", "INT64"]]
                                    + [[n, t] for n, t in TEMPORAL_REL_COLUMNS],
                                    "rows": temporal_rel_rows()},
               TEMPORAL_KEY_TABLE: {"columns": [["k", "TIMESTAMP"], ["v", "INT64"]],
                                    "rows": [[key, index]
                                             for index, key in enumerate(TEMPORAL_KEYS)]}}}
    return (json.dumps(doc, separators=(",", ":")) + "\n").encode()


# Queries captured through the released liblbug C API: raw values and native's text.
TEMPORAL_API_QUERIES = {
    "full-projection-N": f"MATCH (n:{TEMPORAL_TABLE}) RETURN n.* ORDER BY n.id",
    "full-projection-X": f"MATCH (n:{TEMPORAL_ORDER_TABLE}) RETURN n.* ORDER BY n.id",
    **{f"order-by-X-{name}{suffix}": f"MATCH (n:{TEMPORAL_ORDER_TABLE}) RETURN n.id, n.{name} "
                                      f"ORDER BY n.{name}{' DESC' if suffix else ''}"
       for name, _ in TEMPORAL_ORDER_COLUMNS for suffix in ("", "-desc")},
    "rel-projection-R": f"MATCH (a:{TEMPORAL_TABLE})-[e:{TEMPORAL_REL_TABLE}]->"
                        f"(b:{TEMPORAL_TABLE}) RETURN a.id, b.id, "
                        + ", ".join(f"e.{name}" for name, _ in TEMPORAL_REL_COLUMNS)
                        + " ORDER BY a.id, b.id",
    "window-R": f"MATCH (a:{TEMPORAL_TABLE})-[e:{TEMPORAL_REL_TABLE}]->(b:{TEMPORAL_TABLE}) "
                "WHERE e.ts >= timestamp('2024-06-01 00:00:00') AND "
                "e.ts < timestamp('2024-06-02 00:00:00') RETURN count(*)",
    "window-2030-N": f"MATCH (n:{TEMPORAL_TABLE}) WHERE n.ts_pos >= timestamp('2030-01-01') "
                     "RETURN count(*)",
    "key-filter-K": f"MATCH (k:{TEMPORAL_KEY_TABLE}) WHERE k.k = timestamp('2020-01-01') "
                    "RETURN k.k, k.v",
    "key-projection-K": f"MATCH (k:{TEMPORAL_KEY_TABLE}) RETURN k.k, k.v ORDER BY k.v",
}


def temporal_api_captures(db_path: Path) -> tuple[dict, list]:
    """The captures document, and the undigested rows of the full N projection."""
    from lbug_oracle import ORACLE_ASSET, oracle_library

    request = {"library": str(oracle_library()), "db": str(db_path),
               "queries": TEMPORAL_API_QUERIES}
    with tempfile.TemporaryDirectory(prefix="temporal-api-") as scratch:
        result = subprocess.run([sys.executable, "-I", str(Path(__file__).resolve()),
                                 "--floats-api-worker"], input=json.dumps(request), text=True,
                                capture_output=True, cwd=scratch, timeout=300)
    if result.returncode:
        die(f"{TEMPORAL_DB}: liblbug capture failed ({result.returncode}): {result.stderr[-800:]}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE_ASSET["reportedVersion"]:
        die(f"{TEMPORAL_DB}: wrong liblbug version {answer['version']!r}")
    results = dict(answer["results"])
    full_n_rows = results["full-projection-N"]["rows"]
    for label in ("full-projection-N", "rel-projection-R"):
        full = dict(results[label])
        full["rowsSha256"] = rows_digest(full.pop("rows"))
        results[label] = full
    return {"oracle": {key: ORACLE_ASSET[key] for key in
                       ("asset", "assetUrl", "assetSha256", "reportedVersion")},
            "entryPoint": "lbug_connection_query on the shipped database opened read-only; "
                          "timestamp values as [raw int64 through lbug_value_get_timestamp*, "
                          "native text through lbug_value_to_string]",
            "queries": TEMPORAL_API_QUERIES, "results": results}, full_n_rows


def temporal_raw_rows(rows: list) -> list:
    """Captured cells hold [raw, text] for timestamps; keep the raw values for comparison."""
    return [[cell[0] if isinstance(cell, list) else cell for cell in row] for row in rows]


def temporal_cross_check(captures: dict, full_n_rows: list | None = None) -> None:
    results = captures["results"]
    expected_n = [[str(row)] + values for row, values in enumerate(temporal_rows())]
    if full_n_rows is not None and temporal_raw_rows(full_n_rows) != expected_n:
        die(f"{TEMPORAL_DB}: liblbug rows of {TEMPORAL_TABLE} disagree with the recipe")
    expected_x = [[str(row)] + values for row, values in enumerate(temporal_order_rows())]
    if temporal_raw_rows(results["full-projection-X"]["rows"]) != expected_x:
        die(f"{TEMPORAL_DB}: liblbug rows of {TEMPORAL_ORDER_TABLE} disagree with the recipe")
    for index, (name, _) in enumerate(TEMPORAL_ORDER_COLUMNS):
        for suffix, reverse in (("", False), ("-desc", True)):
            rows = list(enumerate(TEMPORAL_ORDER_VALUES))
            live = sorted([r for r in rows if r[1] is not None], key=lambda r: r[1],
                          reverse=reverse)
            nulls = [r for r in rows if r[1] is None]
            ordered = (nulls + live) if reverse else (live + nulls)
            got = temporal_raw_rows(results[f"order-by-X-{name}{suffix}"]["rows"])
            if got != [[str(row), value] for row, value in ordered]:
                die(f"{TEMPORAL_DB}: ORDER BY {name}{suffix} {got} disagrees with numeric order")
    in_window = sum(1 for _, _, ts, *_ in temporal_rel_rows()
                    if ts is not None and MICROS_2024_06_01 <= ts < MICROS_2024_06_01
                    + 86_400_000_000)
    if results["window-R"]["rows"] != [[str(in_window)]] or in_window == 0:
        die(f"{TEMPORAL_DB}: the R window counted {results['window-R']['rows']}, "
            f"recipe {in_window}")
    if results["window-2030-N"]["rows"] != [["0"]]:
        die(f"{TEMPORAL_DB}: the 2030 window over N is not empty")
    if temporal_raw_rows(results["key-filter-K"]["rows"]) != [[MICROS_2020, "3"]]:
        die(f"{TEMPORAL_DB}: TIMESTAMP key filter returned {results['key-filter-K']['rows']}")


def generate_temporal() -> dict:
    """Builds twice, verifies, and captures temporal-db; returns its manifest entry."""
    tmp_dir = Path(tempfile.mkdtemp(prefix="lbug-node-scan-temporal-"))
    builds = []
    for attempt in ("build", "rebuild"):
        build_dir = tmp_dir / f"temporal-{attempt}"
        build_dir.mkdir()
        db_path = build_dir / TEMPORAL_DB
        build_temporal_db(db_path)
        builds.append(db_path)
    data = builds[0].read_bytes()
    again = builds[1].read_bytes()
    decoded = decode_database(data, TEMPORAL_DB)
    decoded["rels"] = read_rels(data, decoded)
    excluded = struct_non_reproducible_ranges(decoded, data)
    again_decoded = decode_database(again, TEMPORAL_DB)
    if struct_non_reproducible_ranges(again_decoded, again) != excluded:
        die(f"{TEMPORAL_DB}: rebuild has a different catalog, metadata, or free-page geometry")
    differing = differing_outside(data, again, excluded)
    if differing:
        die(f"{TEMPORAL_DB}: rebuild differs in {differing} bytes outside {excluded}")
    chunk_facts = temporal_chunk_facts(decoded)
    gaps = temporal_coverage_gaps(chunk_facts, temporal_rows())
    if gaps:
        die(f"{TEMPORAL_DB}: coverage gaps: " + "; ".join(gaps))
    temporal_verify_decode(decoded, data)

    shutil.rmtree(FIXTURE_ROOT / TEMPORAL_DB, ignore_errors=True)
    (FIXTURE_ROOT / TEMPORAL_DB).mkdir(parents=True)
    (FIXTURE_ROOT / TEMPORAL_DB / TEMPORAL_DB).write_bytes(data)
    (FIXTURE_ROOT / TEMPORAL_VALUES_FILE).write_bytes(temporal_values_document())
    captures, full_n_rows = temporal_api_captures(builds[0])
    if builds[0].read_bytes() != data:
        die(f"{TEMPORAL_DB}: read-only captures changed the database")
    temporal_cross_check(captures, full_n_rows)
    (FIXTURE_ROOT / TEMPORAL_CAPTURES_FILE).write_text(json.dumps(captures, indent=1) + "\n")
    tfacts = table_facts(decoded, data, verify_values=False)
    shutil.rmtree(tmp_dir, ignore_errors=True)
    return {
        "description": f"{TEMPORAL_TABLE} node table ({TEMPORAL_ROWS} rows, one node group) with "
                       "an INT64 key and a column per timestamp type and codec case; "
                       f"{TEMPORAL_ORDER_TABLE} holds each type's ORDER BY boundaries; "
                       f"{TEMPORAL_REL_TABLE} is a relationship table with a property of each "
                       f"timestamp type; {TEMPORAL_KEY_TABLE} has a TIMESTAMP primary key",
        "generatedAt": date.today().isoformat(),
        "recipe": {
            "builder": "the released liblbug C API (one thread): the DDL, then every row as a "
                       "prepared CREATE with typed lbug_prepared_statement_bind_timestamp* "
                       "values in transactions of TEMPORAL_INSERT_BATCH rows, then CHECKPOINT; CSV COPY cannot express "
                       "SEC and MS counts beyond year 294247 or nanoseconds (design I5)",
            "statements": temporal_ddl() + [
                f"CREATE (:{TEMPORAL_TABLE} {{id: <row>, <column>: $<column>...}}) for "
                "temporal_rows()",
                f"CREATE (:{TEMPORAL_ORDER_TABLE} {{...}}) for TEMPORAL_ORDER_VALUES",
                f"MATCH (a:{TEMPORAL_TABLE} {{id: <from>}}), (b:{TEMPORAL_TABLE} {{id: <to>}}) "
                f"CREATE (a)-[:{TEMPORAL_REL_TABLE} {{...}}]->(b) for temporal_rel_rows()",
                f"CREATE (:{TEMPORAL_KEY_TABLE} {{k: $k, v: <index>}}) for TEMPORAL_KEYS",
                "CHECKPOINT;"],
            "rows": TEMPORAL_ROWS,
            "cases": TEMPORAL_CASES,
            "valueRule": "temporal_value, TEMPORAL_ORDER_VALUES, temporal_rel_rows and "
                         "TEMPORAL_KEYS in tools/generate-node-scan-fixtures.py",
        },
        "codecChoice": "timestamps store exactly like INT64: the codec is chosen by physical type "
                       "(column_chunk_data.cpp:97-140 at v0.22.1)",
        "header": decoded["header"],
        "dbFile": {"path": f"{TEMPORAL_DB}/{TEMPORAL_DB}", "size": len(data),
                   "sha256": sha256_bytes(data)},
        "walOrShadowFiles": [],
        "reproducibility": {
            "excludedByteRanges": excluded,
            "verifiedAtGeneration": "a second build from the same recipe matched every byte "
                                    "outside the excluded ranges",
        },
        "tables": public_table_facts(tfacts),
        "chunkFacts": chunk_facts,
        "windowSkip": {"table": TEMPORAL_TABLE, "column": "ts_pos",
                       "predicate": "ts_pos >= timestamp('2030-01-01')",
                       "constant": MICROS_2030},
        "valuesFile": TEMPORAL_VALUES_FILE,
        "capturesFile": TEMPORAL_CAPTURES_FILE,
    }


def check_temporal(manifest: dict) -> None:
    entry = manifest["databases"][TEMPORAL_DB]
    data = (FIXTURE_ROOT / entry["dbFile"]["path"]).read_bytes()
    if entry["dbFile"]["sha256"] != sha256_bytes(data) or entry["dbFile"]["size"] != len(data):
        die(f"{TEMPORAL_DB}: shipped database bytes disagree with the manifest record")
    leftovers = sorted(p.name for p in (FIXTURE_ROOT / TEMPORAL_DB).glob(TEMPORAL_DB + ".*"))
    if leftovers or entry["walOrShadowFiles"]:
        die(f"{TEMPORAL_DB}: pending artifacts present: {leftovers}")
    decoded = decode_database(data, TEMPORAL_DB)
    decoded["rels"] = read_rels(data, decoded)
    if entry["reproducibility"]["excludedByteRanges"] != struct_non_reproducible_ranges(decoded,
                                                                                        data):
        die(f"{TEMPORAL_DB}: reproducibility exclusions drifted from the shipped geometry")
    chunk_facts = temporal_chunk_facts(decoded)
    if entry["chunkFacts"] != json.loads(json.dumps(chunk_facts)):
        die(f"{TEMPORAL_DB}: recorded chunk facts drifted from the shipped bytes")
    gaps = temporal_coverage_gaps(chunk_facts, temporal_rows())
    if gaps:
        die(f"{TEMPORAL_DB}: coverage gaps: " + "; ".join(gaps))
    temporal_verify_decode(decoded, data)
    if (FIXTURE_ROOT / entry["valuesFile"]).read_bytes() != temporal_values_document():
        die(f"{TEMPORAL_DB}: {entry['valuesFile']} disagrees with the recipe")
    captures = json.loads((FIXTURE_ROOT / entry["capturesFile"]).read_text())
    if captures["queries"] != TEMPORAL_API_QUERIES:
        die(f"{TEMPORAL_DB}: captured queries drifted from the generator")
    temporal_cross_check(captures)


def generate_temporal_only() -> int:
    """Regenerates only temporal-db and merges its entry and files into the manifest."""
    target_commit()
    manifest = json.loads(MANIFEST.read_text())
    entry = generate_temporal()
    manifest["databases"][TEMPORAL_DB] = entry
    files = {rel: rec for rel, rec in manifest["files"].items()
             if (FIXTURE_ROOT / rel).is_file()}
    record_tree_files(files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    print(f"generated {TEMPORAL_DB}: {entry['dbFile']['size']} bytes")
    return 0


# ---------------------------------------------------------------------------------------------
# interval-db (change 144): INTERVAL node and relationship properties, top level and nested.

INTERVAL_DB = "interval-db"
INTERVAL_SEED_TABLE = "S"
INTERVAL_TABLE = "N"
INTERVAL_REL_TABLE = "R"
INTERVAL_ROWS = 640
INTERVAL_WIDTH = 16
INTERVAL_VALUES_FILE = f"{INTERVAL_DB}/expected-values.json"
INTERVAL_VALUES_SCHEMA = "ladybug4j.interval-scan-expected-values/1"
INTERVAL_CAPTURES_FILE = f"{INTERVAL_DB}/api-captures.json"
INTERVAL_DAY_MICROS = 86_400_000_000
INTERVAL_I32_MIN, INTERVAL_I32_MAX = -(2**31), 2**31 - 1
INTERVAL_I64_MIN, INTERVAL_I64_MAX = -(2**63), 2**63 - 1
# Equal values of different spelling come first; then signs, carries and each field's extremes.
INTERVAL_NESTED_VALUES = [
    (1, 0, 0), (0, 30, 0), (0, 0, 720 * 3_600_000_000), (0, 29, 24 * 3_600_000_000),
    (0, 30, -1), (0, 29, INTERVAL_DAY_MICROS - 1), (0, 0, 0), (1, -2, 3), (-1, 0, 0), (0, -1, 0),
    (0, 0, -1), (14, 3, 14706500000), (INTERVAL_I32_MIN, 0, 0), (INTERVAL_I32_MAX, 0, 0),
    (0, INTERVAL_I32_MIN, 0), (0, INTERVAL_I32_MAX, 0), (0, 0, INTERVAL_I64_MAX),
    (INTERVAL_I32_MAX, INTERVAL_I32_MAX, INTERVAL_I64_MAX),
]
# Native cannot format `micros` at its minimum, so that value stays out of the nested shapes,
# whose captures are native text.
INTERVAL_VALUES = INTERVAL_NESTED_VALUES + [
    (0, 0, INTERVAL_I64_MIN), (INTERVAL_I32_MIN, INTERVAL_I32_MIN, INTERVAL_I64_MIN),
]
INTERVAL_COLUMNS = [("i", "INTERVAL"), ("li", "INTERVAL[]"), ("ai", "INTERVAL[2]"),
                    ("si", "STRUCT(a INTERVAL, b INT64)"), ("mi", "MAP(STRING, INTERVAL)"),
                    ("ui", "UNION(x INT64, y INTERVAL)")]


def interval_nested(row: int) -> tuple:
    return INTERVAL_NESTED_VALUES[row % len(INTERVAL_NESTED_VALUES)]


def interval_row(row: int) -> dict:
    """One N row as {column: value}; an absent column is null."""
    out = {}
    if row % 13 != 5:
        out["i"] = INTERVAL_VALUES[row % len(INTERVAL_VALUES)]
    if row % 11 != 3:
        out["li"] = [interval_nested(row), None if row % 7 == 0 else interval_nested(row + 1)]
    if row % 11 != 4:
        out["ai"] = [interval_nested(row + 2), interval_nested(row + 3)]
    if row % 11 != 5:
        out["si"] = {"a": None if row % 17 == 0 else interval_nested(row), "b": row}
    if row % 11 != 6:
        out["mi"] = [["k", interval_nested(row)], ["l", interval_nested(row + 1)]]
    if row % 11 != 7:
        out["ui"] = {"y": interval_nested(row)} if row % 2 == 0 else {"x": row}
    return out


def interval_rel_rows() -> list:
    """[from, to, value]; every ninth value is null."""
    return [[row, (row * 7 + 1) % INTERVAL_ROWS,
             None if row % 9 == 4 else INTERVAL_VALUES[row % len(INTERVAL_VALUES)]]
            for row in range(INTERVAL_ROWS)]


def interval_expression(value: tuple | None) -> str:
    """Cypher for a value. Negative text does not parse and a constant at the `micros` minimum
    cannot be folded, so each field is added to or subtracted from the seed row's zero."""
    if value is None:
        return "NULL"

    def steps(amount: int, unit: str, limit: int) -> list:
        sign = "+" if amount > 0 else "-"
        size = abs(amount)
        out = []
        if size > limit:
            out.append(f" {sign} interval('{limit} {unit}')")
            size -= limit
        if size:
            out.append(f" {sign} interval('{size} {unit}')")
        return out

    months, days, micros = value
    parts = steps(months, "months", INTERVAL_I32_MAX) + steps(days, "days", INTERVAL_I32_MAX) \
        + steps(micros, "us", INTERVAL_I64_MAX)
    return "s.z" + "".join(parts)


def interval_create(row: int) -> str:
    values = interval_row(row)
    fields = [f"id: {row}"]
    if "i" in values:
        fields.append(f"i: {interval_expression(values['i'])}")
    if "li" in values:
        fields.append("li: [" + ", ".join(map(interval_expression, values["li"])) + "]")
    if "ai" in values:
        fields.append("ai: CAST([" + ", ".join(map(interval_expression, values["ai"]))
                      + "] AS INTERVAL[2])")
    if "si" in values:
        fields.append(f"si: {{a: {interval_expression(values['si']['a'])}, "
                      f"b: {values['si']['b']}}}")
    if "mi" in values:
        keys = ", ".join(f"'{key}'" for key, _ in values["mi"])
        entries = ", ".join(interval_expression(value) for _, value in values["mi"])
        fields.append(f"mi: map([{keys}], [{entries}])")
    if "ui" in values:
        tag, value = next(iter(values["ui"].items()))
        rendered = interval_expression(value) if tag == "y" else str(value)
        fields.append(f"ui: union_value({tag} := {rendered})")
    return f"MATCH (s:{INTERVAL_SEED_TABLE}) CREATE (:{INTERVAL_TABLE} {{{', '.join(fields)}}});"


def interval_rel_create(source: int, target: int, value) -> str:
    properties = "" if value is None else f" {{i: {interval_expression(value)}}}"
    return (f"MATCH (a:{INTERVAL_TABLE} {{id: {source}}}), (b:{INTERVAL_TABLE} {{id: {target}}}), "
            f"(s:{INTERVAL_SEED_TABLE}) CREATE (a)-[:{INTERVAL_REL_TABLE}{properties}]->(b);")


def interval_ddl() -> list:
    columns = ", ".join(f"{name} {type_name}" for name, type_name in INTERVAL_COLUMNS)
    return [
        f"CREATE NODE TABLE {INTERVAL_SEED_TABLE}(id INT64, z INTERVAL, PRIMARY KEY(id));",
        f"CREATE NODE TABLE {INTERVAL_TABLE}(id INT64, {columns}, PRIMARY KEY(id));",
        f"CREATE REL TABLE {INTERVAL_REL_TABLE}(FROM {INTERVAL_TABLE} TO {INTERVAL_TABLE}, "
        "i INTERVAL);",
    ]


def build_interval_db(binary: Path, db_path: Path, history_dir: Path, tmp_dir: Path) -> None:
    """One single-threaded CLI session in row order, then a checkpoint."""
    statements = ["CALL threads=1;", *interval_ddl(),
                  f"CREATE (:{INTERVAL_SEED_TABLE} {{id: 0, z: interval('0 us')}});",
                  "BEGIN TRANSACTION;"]
    statements += [interval_create(row) for row in range(INTERVAL_ROWS)]
    statements += [interval_rel_create(*row) for row in interval_rel_rows()]
    statements += ["COMMIT;", "CHECKPOINT;", ":quit", ""]
    tag = f"{db_path.parent.name}-{db_path.name}"
    run_lbug_script(binary, db_path, "\n".join(statements), history_dir, tmp_dir, f"{tag}-create")
    assert_clean_close(db_path)


def interval_leaves(seg: dict, path: str) -> list:
    """(path, segment) of every INTERVAL leaf below one column segment."""
    if seg["type"][1] == "INTERVAL":
        return [(path, seg)]
    sub = seg["sub"]
    if sub is None or sub[0] == "str":
        return []
    if sub[0] == "list":
        return interval_leaves(sub[2], path + "[]")
    if sub[0] == "struct":
        out = []
        fields = seg["type"][3]
        names = [name for name, _ in fields[1]] if fields and fields[0] == "STRUCT" else []
        if seg["type"][3] and seg["type"][3][0] == "LIST":
            names = [name for name, _ in seg["type"][3][1][3][1]]
        for index, child in enumerate(sub[1]):
            label = names[index] if index < len(names) else str(index)
            out += interval_leaves(child, f"{path}.{label}")
        return out
    return []


def interval_segment_fact(seg: dict) -> dict:
    comp = seg["meta"]["comp"]
    return {"codec": CODEC_NAMES.get(comp["alg"], f"UNKNOWN({comp['alg']})"),
            "width": INTERVAL_WIDTH, "numValues": seg["meta"]["numValues"],
            "numPages": seg["meta"]["numPages"], "startPageIdx": seg["meta"]["startPageIdx"],
            "hasNullChunk": seg["nullMeta"] is not None}


def interval_read_segment(seg: dict, data: bytes) -> list:
    """The stored values of an uncompressed segment, null slots included."""
    per_page = PAGE_SIZE // INTERVAL_WIDTH
    out = []
    for index in range(seg["meta"]["numValues"]):
        page = seg["meta"]["startPageIdx"] + index // per_page
        out.append(struct.unpack_from("<iiq", data, page * PAGE_SIZE
                                      + (index % per_page) * INTERVAL_WIDTH))
    return out


def interval_chunk_facts(decoded: dict) -> dict:
    tables = tables_by_name(decoded)
    groups = decoded["walker"][tables[INTERVAL_TABLE]]["groups"]
    if len(groups) != 1:
        die(f"{INTERVAL_DB}.{INTERVAL_TABLE}: expected one node group, got {len(groups)}")
    node = {}
    chunks = groups[0]["body"]["chunks"]
    for (name, _), chunk in zip(INTERVAL_COLUMNS, chunks[1:]):
        for seg in chunk["segments"]:
            for path, leaf in interval_leaves(seg, name):
                node.setdefault(path, []).append(interval_segment_fact(leaf))
    rel = {}
    (_, inners), = decoded["rels"]
    (_, _, forward, backward), = inners
    for direction, (_, rel_groups, _) in (("forward", forward), ("backward", backward)):
        if len(rel_groups) != 1:
            die(f"{INTERVAL_DB}.{INTERVAL_REL_TABLE}: expected one {direction} node group")
        _, _, _, body = rel_groups[0]
        segments = [segment_dict(item) for item in body[3][0][-1][1]]
        rel[direction] = [interval_segment_fact(item) for item in segments]
    return {INTERVAL_TABLE: node, INTERVAL_REL_TABLE: {"i": rel}}


def interval_verify_codecs(facts: dict) -> None:
    """Every value-bearing INTERVAL segment is UNCOMPRESSED with width 16."""
    segments = [seg for segs in facts[INTERVAL_TABLE].values() for seg in segs]
    segments += [seg for segs in facts[INTERVAL_REL_TABLE]["i"].values() for seg in segs]
    if not segments:
        die(f"{INTERVAL_DB}: no INTERVAL segment found")
    wanted = {"i", "li[]", "ai[]", "si.a", "mi[].VALUE", "ui.y"}
    if not wanted <= set(facts[INTERVAL_TABLE]):
        die(f"{INTERVAL_DB}: leaves {sorted(facts[INTERVAL_TABLE])} lack {sorted(wanted)}")
    for seg in segments:
        if seg["numValues"] and (seg["codec"] != "UNCOMPRESSED" or seg["width"] != INTERVAL_WIDTH):
            die(f"{INTERVAL_DB}: value-bearing INTERVAL segment {seg}")
        if seg["numPages"] * (PAGE_SIZE // INTERVAL_WIDTH) < seg["numValues"]:
            die(f"{INTERVAL_DB}: {seg['numValues']} values do not fit {seg['numPages']} pages")


def interval_verify_decode(decoded: dict, data: bytes) -> None:
    """The stored 16-byte values of the top-level column equal the recipe, in row order."""
    tables = tables_by_name(decoded)
    chunk = decoded["walker"][tables[INTERVAL_TABLE]]["groups"][0]["body"]["chunks"][1]
    values, nulls = [], []
    for seg in chunk["segments"]:
        values += interval_read_segment(seg, data)
        seg_nulls = decode_null_chunk(seg, data)
        nulls += seg_nulls * seg["meta"]["numValues"] if len(seg_nulls) == 1 and \
            seg["nullMeta"] is None else seg_nulls
    got = [None if null else value for value, null in zip(values, nulls)]
    if got != [interval_row(row).get("i") for row in range(INTERVAL_ROWS)]:
        die(f"{INTERVAL_DB}: stored values disagree with the recipe")


def interval_values_document() -> bytes:
    """Raw values as [months, days, micros]; null is JSON null."""
    doc = {"schema": INTERVAL_VALUES_SCHEMA,
           "encoding": "an INTERVAL is [months, days, micros]; an absent column is null",
           "tables": {
               INTERVAL_TABLE: {"rows": [{"id": row, **interval_row(row)}
                                         for row in range(INTERVAL_ROWS)]},
               INTERVAL_REL_TABLE: {"columns": ["from", "to", "i"],
                                    "rows": interval_rel_rows()}}}
    return (json.dumps(doc, separators=(",", ":")) + "\n").encode()


INTERVAL_API_QUERIES = {
    "top-level-N": f"MATCH (n:{INTERVAL_TABLE}) RETURN n.id, n.i ORDER BY n.id",
    "rel-R": f"MATCH (a:{INTERVAL_TABLE})-[e:{INTERVAL_REL_TABLE}]->(b:{INTERVAL_TABLE}) "
             "RETURN a.id, b.id, e.i ORDER BY a.id, b.id",
    "nested-text-N": f"MATCH (n:{INTERVAL_TABLE}) RETURN n.id, n.li, n.ai, n.si, n.mi, n.ui "
                     "ORDER BY n.id",
    "list-leaves": f"MATCH (n:{INTERVAL_TABLE}) UNWIND n.li AS x RETURN n.id, x ORDER BY n.id",
    "array-leaves": f"MATCH (n:{INTERVAL_TABLE}) UNWIND n.ai AS x RETURN n.id, x ORDER BY n.id",
    "struct-leaves": f"MATCH (n:{INTERVAL_TABLE}) WHERE n.si IS NOT NULL "
                     "RETURN n.id, n.si.a ORDER BY n.id",
    "map-leaves": f"MATCH (n:{INTERVAL_TABLE}) UNWIND map_values(n.mi) AS x RETURN n.id, x "
                  "ORDER BY n.id",
    "union-leaves": f"MATCH (n:{INTERVAL_TABLE}) WHERE union_tag(n.ui) = 'y' "
                    "RETURN n.id, union_extract(n.ui, 'y') ORDER BY n.id",
}


def interval_api_captures(db_path: Path) -> dict:
    from lbug_oracle import ORACLE_ASSET, oracle_library

    request = {"library": str(oracle_library()), "db": str(db_path),
               "queries": INTERVAL_API_QUERIES}
    with tempfile.TemporaryDirectory(prefix="interval-api-") as scratch:
        result = subprocess.run([sys.executable, "-I", str(Path(__file__).resolve()),
                                 "--floats-api-worker"], input=json.dumps(request), text=True,
                                capture_output=True, cwd=scratch, timeout=300)
    if result.returncode:
        die(f"{INTERVAL_DB}: liblbug capture failed ({result.returncode}): {result.stderr[-800:]}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE_ASSET["reportedVersion"]:
        die(f"{INTERVAL_DB}: wrong liblbug version {answer['version']!r}")
    return {"oracle": {key: ORACLE_ASSET[key] for key in
                       ("asset", "assetUrl", "assetSha256", "reportedVersion")},
            "entryPoint": "lbug_connection_query on the shipped database opened read-only; an "
                          "INTERVAL cell is [months, days, micros through lbug_value_get_interval, "
                          "native text through lbug_value_to_string, null at the micros minimum, "
                          "which native cannot format]",
            "queries": INTERVAL_API_QUERIES, "results": answer["results"]}


def interval_cross_check(captures: dict) -> None:
    results = captures["results"]

    def raw(cell):
        return None if cell is None else tuple(cell[:3])

    def by_row(label: str) -> dict:
        out = {}
        for identifier, cell in results[label]["rows"]:
            out.setdefault(int(identifier), []).append(raw(cell))
        return {row: sorted(cells, key=repr) for row, cells in out.items()}

    def expected(pick) -> dict:
        out = {}
        for row in range(INTERVAL_ROWS):
            cells = pick(interval_row(row))
            if cells is not None:
                out[row] = sorted(cells, key=repr)
        return out

    top = [(int(row), raw(cell)) for row, cell in results["top-level-N"]["rows"]]
    if top != [(row, interval_row(row).get("i")) for row in range(INTERVAL_ROWS)]:
        die(f"{INTERVAL_DB}: liblbug rows of {INTERVAL_TABLE} disagree with the recipe")
    rel = sorted([int(a), int(b), raw(cell)] for a, b, cell in results["rel-R"]["rows"])
    if [[a, b, c] for a, b, c in rel] != sorted(
            ([a, b, c] for a, b, c in interval_rel_rows()), key=lambda r: (r[0], r[1])):
        die(f"{INTERVAL_DB}: liblbug rows of {INTERVAL_REL_TABLE} disagree with the recipe")
    checks = {
        "list-leaves": lambda r: r.get("li"),
        "array-leaves": lambda r: r.get("ai"),
        "struct-leaves": lambda r: None if "si" not in r else [r["si"]["a"]],
        "map-leaves": lambda r: None if "mi" not in r else [value for _, value in r["mi"]],
        "union-leaves": lambda r: [r["ui"]["y"]] if "y" in r.get("ui", {}) else None,
    }
    for label, pick in checks.items():
        if by_row(label) != expected(pick):
            die(f"{INTERVAL_DB}: captured {label} disagree with the recipe")
    spelled = {row[1] for row in top} >= {(1, 0, 0), (0, 30, 0), (0, 0, 720 * 3_600_000_000)}
    if not spelled:
        die(f"{INTERVAL_DB}: equal values of different spelling are not stored distinctly")


def generate_interval(binary: Path, history_dir: Path, tmp_root: Path) -> dict:
    """Builds twice, verifies, and captures interval-db; returns its manifest entry."""
    tmp_dir = tmp_root / "interval"
    tmp_dir.mkdir()
    builds = []
    for attempt in ("build", "rebuild"):
        build_dir = tmp_dir / f"interval-{attempt}"
        build_dir.mkdir()
        db_path = build_dir / INTERVAL_DB
        build_interval_db(binary, db_path, history_dir, tmp_dir)
        builds.append(db_path)
    data = builds[0].read_bytes()
    again = builds[1].read_bytes()
    decoded = decode_database(data, INTERVAL_DB)
    decoded["rels"] = read_rels(data, decoded)
    excluded = struct_non_reproducible_ranges(decoded, data)
    again_decoded = decode_database(again, INTERVAL_DB)
    if struct_non_reproducible_ranges(again_decoded, again) != excluded:
        die(f"{INTERVAL_DB}: rebuild has a different catalog, metadata, or free-page geometry")
    differing = differing_outside(data, again, excluded)
    if differing:
        die(f"{INTERVAL_DB}: rebuild differs in {differing} bytes outside {excluded}")
    chunk_facts = interval_chunk_facts(decoded)
    interval_verify_codecs(chunk_facts)
    interval_verify_decode(decoded, data)
    captures = interval_api_captures(builds[0])
    if builds[0].read_bytes() != data:
        die(f"{INTERVAL_DB}: read-only captures changed the database")
    interval_cross_check(captures)
    shutil.rmtree(FIXTURE_ROOT / INTERVAL_DB, ignore_errors=True)
    (FIXTURE_ROOT / INTERVAL_DB).mkdir(parents=True)
    (FIXTURE_ROOT / INTERVAL_DB / INTERVAL_DB).write_bytes(data)
    (FIXTURE_ROOT / INTERVAL_VALUES_FILE).write_bytes(interval_values_document())
    (FIXTURE_ROOT / INTERVAL_CAPTURES_FILE).write_text(json.dumps(captures, indent=1) + "\n")
    return {
        "description": f"{INTERVAL_TABLE} node table ({INTERVAL_ROWS} rows, one node group) with "
                       "INTERVAL at the top level and in LIST, ARRAY, STRUCT, MAP and UNION "
                       f"columns; {INTERVAL_REL_TABLE} is a relationship table with an INTERVAL "
                       f"property; {INTERVAL_SEED_TABLE} holds the zero the build adds to",
        "generatedAt": date.today().isoformat(),
        "recipe": {
            "builder": "the released lbug_cli, one thread and one transaction: each value is an "
                       "expression over the seed row's zero, because the parser rejects negative "
                       "text and native cannot fold a constant at the micros minimum",
            "statements": interval_ddl() + [
                f"CREATE (:{INTERVAL_SEED_TABLE} {{id: 0, z: interval('0 us')}});",
                "interval_create(row) for each row", "interval_rel_create for interval_rel_rows()",
                "CHECKPOINT;"],
            "rows": INTERVAL_ROWS,
            "valueRule": "interval_row and interval_rel_rows in "
                         "tools/generate-node-scan-fixtures.py",
        },
        "codecChoice": "INTERVAL is stored uncompressed with width 16 "
                       "(column_chunk_metadata.cpp:60 and :92 at v0.22.1)",
        "header": decoded["header"],
        "dbFile": {"path": f"{INTERVAL_DB}/{INTERVAL_DB}", "size": len(data),
                   "sha256": sha256_bytes(data)},
        "walOrShadowFiles": [],
        "reproducibility": {
            "excludedByteRanges": excluded,
            "verifiedAtGeneration": "a second build from the same recipe matched every byte "
                                    "outside the excluded ranges",
        },
        # The generic per-table facts cover scalar codecs; this database records its segments in
        # chunkFacts instead.
        "tables": {},
        "chunkFacts": chunk_facts,
        "valuesFile": INTERVAL_VALUES_FILE,
        "capturesFile": INTERVAL_CAPTURES_FILE,
    }


def check_interval(manifest: dict) -> None:
    entry = manifest["databases"][INTERVAL_DB]
    data = (FIXTURE_ROOT / entry["dbFile"]["path"]).read_bytes()
    if entry["dbFile"]["sha256"] != sha256_bytes(data) or entry["dbFile"]["size"] != len(data):
        die(f"{INTERVAL_DB}: shipped database bytes disagree with the manifest record")
    leftovers = sorted(p.name for p in (FIXTURE_ROOT / INTERVAL_DB).glob(INTERVAL_DB + ".*"))
    if leftovers or entry["walOrShadowFiles"]:
        die(f"{INTERVAL_DB}: pending artifacts present: {leftovers}")
    decoded = decode_database(data, INTERVAL_DB)
    decoded["rels"] = read_rels(data, decoded)
    if entry["reproducibility"]["excludedByteRanges"] != struct_non_reproducible_ranges(decoded,
                                                                                        data):
        die(f"{INTERVAL_DB}: reproducibility exclusions drifted from the shipped geometry")
    chunk_facts = interval_chunk_facts(decoded)
    if entry["chunkFacts"] != json.loads(json.dumps(chunk_facts)):
        die(f"{INTERVAL_DB}: recorded chunk facts drifted from the shipped bytes")
    interval_verify_codecs(chunk_facts)
    interval_verify_decode(decoded, data)
    if (FIXTURE_ROOT / entry["valuesFile"]).read_bytes() != interval_values_document():
        die(f"{INTERVAL_DB}: {entry['valuesFile']} disagrees with the recipe")
    captures = json.loads((FIXTURE_ROOT / entry["capturesFile"]).read_text())
    if captures["queries"] != INTERVAL_API_QUERIES:
        die(f"{INTERVAL_DB}: captured queries drifted from the generator")
    interval_cross_check(captures)


def generate_interval_only() -> int:
    """Regenerates only interval-db and merges its entry and files into the manifest."""
    binary = oracle_binary()
    verify_oracle(binary)
    target_commit()
    manifest = json.loads(MANIFEST.read_text())
    tmp_dir = Path(tempfile.mkdtemp(prefix="lbug-node-scan-interval-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()
    entry = generate_interval(binary, history_dir, tmp_dir)
    shutil.rmtree(tmp_dir, ignore_errors=True)
    manifest["databases"][INTERVAL_DB] = entry
    files = {rel: rec for rel, rec in manifest["files"].items()
             if (FIXTURE_ROOT / rel).is_file()}
    record_tree_files(files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    print(f"generated {INTERVAL_DB}: {entry['dbFile']['size']} bytes")
    return 0


# ---------------------------------------------------------------------------------------------
# special-types-db (change 158): BLOB, UUID and JSON node and relationship properties, top level
# and nested. Values are verified through liblbug's own text renderings: the stored STRING
# dictionaries and INT128 codecs are the generic paths the other databases already pin.

SPECIAL_DB = "special-types-db"
SPECIAL_TABLE = "N"
SPECIAL_REL_TABLE = "R"
SPECIAL_ROWS = 300
SPECIAL_VALUES_FILE = f"{SPECIAL_DB}/expected-values.json"
SPECIAL_VALUES_SCHEMA = "ladybug4j.special-types-expected-values/1"
SPECIAL_CAPTURES_FILE = f"{SPECIAL_DB}/api-captures.json"
SPECIAL_COLUMNS = [("b", "BLOB"), ("u", "UUID"), ("j", "JSON"), ("lb", "BLOB[]"),
                   ("lu", "UUID[]"), ("sj", "STRUCT(j JSON, u UUID)")]
# Extremes of the signed order of the stored (top-bit-flipped) value and the text order.
SPECIAL_UUID_EDGES = [0, (1 << 128) - 1, 1 << 127, (1 << 127) - 1, 1, 0x8000_0000_0000_0000]


def special_blob(row: int) -> bytes | None:
    """Bytes covering printable ASCII, the escaped quote and backslash, control and high bytes."""
    if row % 11 == 3:
        return None
    if row % 13 == 0:
        return b""
    pattern = bytes([(row * 37 + k * 59) % 256 for k in range(row % 7 + 1)])
    return pattern + b"a'\"\\z" + bytes([row % 256])


def special_uuid(row: int) -> int | None:
    if row % 17 == 5:
        return None
    if row < len(SPECIAL_UUID_EDGES):
        return SPECIAL_UUID_EDGES[row]
    return (row * 0x9E37_79B9_7F4A_7C15_F39C_C060_5CED_C835 + 0x1234_5678) % (1 << 128)


def special_json(row: int) -> str | None:
    if row % 19 == 7:
        return None
    return '{"k": %d, "s": "v%d \u00e9", "a": [%d, null]}' % (row, row % 5, row % 3)


def uuid_text(value: int) -> str:
    digits = f"{value:032x}"
    return f"{digits[:8]}-{digits[8:12]}-{digits[12:16]}-{digits[16:20]}-{digits[20:]}"


def blob_text(value: bytes) -> str:
    """Native Blob::toString: bytes 32..126 except backslash and quotes as themselves."""
    return "".join(chr(b) if 32 <= b <= 126 and chr(b) not in "\\'\"" else f"\\x{b:02X}"
                   for b in value)


def blob_literal(value: bytes) -> str:
    # Every byte escaped; the Cypher string escape doubles the backslash.
    return "BLOB('" + "".join(f"\\\\x{b:02X}" for b in value) + "')"


def special_row(row: int) -> dict:
    out = {"b": special_blob(row), "u": special_uuid(row), "j": special_json(row)}
    if row % 4 != 1:
        out["lb"] = [special_blob(row + 1), special_blob(row + 2)]
        out["lu"] = [special_uuid(row + 3), special_uuid(row + 4)]
    if row % 6 != 2:
        out["sj"] = {"j": special_json(row + 5), "u": special_uuid(row + 6)}
    return out


def special_value(type_name: str, value) -> str:
    if value is None:
        return f"CAST(NULL AS {type_name})"
    if type_name == "BLOB":
        return blob_literal(value)
    if type_name == "UUID":
        return f"UUID('{uuid_text(value)}')"
    return "CAST('" + value.replace("'", "\\'") + "' AS JSON)"


def special_create(row: int) -> str:
    values = special_row(row)
    fields = [f"id: {row}", f"b: {special_value('BLOB', values['b'])}",
              f"u: {special_value('UUID', values['u'])}", f"j: {special_value('JSON', values['j'])}"]
    if "lb" in values:
        fields.append("lb: [" + ", ".join(special_value("BLOB", v) for v in values["lb"]) + "]")
        fields.append("lu: [" + ", ".join(special_value("UUID", v) for v in values["lu"]) + "]")
    if "sj" in values:
        fields.append(f"sj: {{j: {special_value('JSON', values['sj']['j'])}, "
                      f"u: {special_value('UUID', values['sj']['u'])}}}")
    return f"CREATE (:{SPECIAL_TABLE} {{{', '.join(fields)}}});"


def special_rel_rows() -> list:
    return [[row, (row * 7 + 3) % SPECIAL_ROWS, row] for row in range(0, SPECIAL_ROWS, 5)]


def special_rel_create(source: int, target: int, row: int) -> str:
    return (f"MATCH (a:{SPECIAL_TABLE} {{id: {source}}}), (b:{SPECIAL_TABLE} {{id: {target}}}) "
            f"CREATE (a)-[:{SPECIAL_REL_TABLE} {{b: {special_value('BLOB', special_blob(row))}, "
            f"u: {special_value('UUID', special_uuid(row))}}}]->(b);")


def special_ddl() -> list:
    columns = ", ".join(f"{name} {type_name}" for name, type_name in SPECIAL_COLUMNS)
    return [f"CREATE NODE TABLE {SPECIAL_TABLE}(id INT64, {columns}, PRIMARY KEY(id));",
            f"CREATE REL TABLE {SPECIAL_REL_TABLE}(FROM {SPECIAL_TABLE} TO {SPECIAL_TABLE}, "
            "b BLOB, u UUID);"]


def build_special_db(binary: Path, db_path: Path, history_dir: Path, tmp_dir: Path) -> None:
    """One single-threaded CLI session in row order, then a checkpoint."""
    statements = ["CALL threads=1;", *special_ddl(), "BEGIN TRANSACTION;"]
    statements += [special_create(row) for row in range(SPECIAL_ROWS)]
    statements += [special_rel_create(*row) for row in special_rel_rows()]
    statements += ["COMMIT;", "CHECKPOINT;", ":quit", ""]
    tag = f"{db_path.parent.name}-{db_path.name}"
    run_lbug_script(binary, db_path, "\n".join(statements), history_dir, tmp_dir, f"{tag}-create")
    assert_clean_close(db_path)


def special_chunk_facts(decoded: dict) -> dict:
    """Codec, value count and pages of every top-level segment of N's special columns."""
    tables = tables_by_name(decoded)
    groups = decoded["walker"][tables[SPECIAL_TABLE]]["groups"]
    if len(groups) != 1:
        die(f"{SPECIAL_DB}.{SPECIAL_TABLE}: expected one node group, got {len(groups)}")
    out = {}
    chunks = groups[0]["body"]["chunks"]
    for (name, type_name), chunk in zip(SPECIAL_COLUMNS, chunks[1:]):
        if "[" in type_name or "(" in type_name:
            continue
        out[name] = [{"codec": CODEC_NAMES.get(seg["meta"]["comp"]["alg"], "UNKNOWN"),
                      "numValues": seg["meta"]["numValues"], "numPages": seg["meta"]["numPages"],
                      "hasNullChunk": seg["nullMeta"] is not None}
                     for seg in chunk["segments"]]
    return out


def special_values_document() -> bytes:
    """BLOB as lower-case hex of its bytes, UUID as text, JSON as text; null is JSON null."""
    def encode(value):
        if isinstance(value, bytes):
            return value.hex()
        if isinstance(value, int):
            return uuid_text(value)
        if isinstance(value, list):
            return [encode(v) for v in value]
        if isinstance(value, dict):
            return {k: encode(v) for k, v in value.items()}
        return value

    doc = {"schema": SPECIAL_VALUES_SCHEMA,
           "encoding": "a BLOB is the lower-case hex of its bytes, a UUID its text, a JSON its "
                       "text; an absent column is null",
           "tables": {
               SPECIAL_TABLE: {"rows": [{"id": row, **encode(special_row(row))}
                                        for row in range(SPECIAL_ROWS)]},
               SPECIAL_REL_TABLE: {"columns": ["from", "to", "b", "u"],
                                   "rows": [[a, b, encode(special_blob(r)), encode(special_uuid(r))]
                                            for a, b, r in special_rel_rows()]}}}
    return (json.dumps(doc, separators=(",", ":"), ensure_ascii=False) + "\n").encode()


SPECIAL_API_QUERIES = {
    "top-level-N": f"MATCH (n:{SPECIAL_TABLE}) RETURN n.id, n.b, n.u, n.j ORDER BY n.id",
    "nested-N": f"MATCH (n:{SPECIAL_TABLE}) RETURN n.id, n.lb, n.lu, n.sj ORDER BY n.id",
    "rel-R": f"MATCH (a:{SPECIAL_TABLE})-[e:{SPECIAL_REL_TABLE}]->(b:{SPECIAL_TABLE}) "
             "RETURN a.id, b.id, e.b, e.u ORDER BY a.id, b.id",
    "order-u": f"MATCH (n:{SPECIAL_TABLE}) RETURN n.id, n.u ORDER BY n.u, n.id",
    "order-b": f"MATCH (n:{SPECIAL_TABLE}) RETURN n.id, n.b ORDER BY n.b, n.id",
    "functions": f"MATCH (n:{SPECIAL_TABLE}) RETURN n.id, CAST(n.b AS STRING), "
                 "CAST(n.u AS STRING), CAST(n.j AS STRING), octet_length(n.b) ORDER BY n.id",
    "group-j": f"MATCH (n:{SPECIAL_TABLE}) RETURN n.j, count(*) ORDER BY n.j",
}


def special_api_captures(db_path: Path) -> dict:
    from lbug_oracle import ORACLE_ASSET, oracle_library

    request = {"library": str(oracle_library()), "db": str(db_path),
               "queries": SPECIAL_API_QUERIES}
    with tempfile.TemporaryDirectory(prefix="special-api-") as scratch:
        result = subprocess.run([sys.executable, "-I", str(Path(__file__).resolve()),
                                 "--floats-api-worker"], input=json.dumps(request), text=True,
                                capture_output=True, cwd=scratch, timeout=300)
    if result.returncode:
        die(f"{SPECIAL_DB}: liblbug capture failed ({result.returncode}): {result.stderr[-800:]}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE_ASSET["reportedVersion"]:
        die(f"{SPECIAL_DB}: wrong liblbug version {answer['version']!r}")
    return {"oracle": {key: ORACLE_ASSET[key] for key in
                       ("asset", "assetUrl", "assetSha256", "reportedVersion")},
            "entryPoint": "lbug_connection_query on the shipped database opened read-only; every "
                          "cell is native text through lbug_value_to_string",
            "queries": SPECIAL_API_QUERIES, "results": answer["results"]}


def special_cross_check(captures: dict) -> None:
    """Native's text of every stored value equals the recipe rendered by native's rules."""
    results = captures["results"]

    def text(type_name: str, value):
        if value is None:
            return None
        return {"BLOB": blob_text, "UUID": uuid_text}.get(type_name, lambda v: v)(value)

    top = results["top-level-N"]["rows"]
    want = [[str(row), text("BLOB", special_blob(row)), text("UUID", special_uuid(row)),
             text("JSON", special_json(row))] for row in range(SPECIAL_ROWS)]
    if top != want:
        die(f"{SPECIAL_DB}: liblbug rows of {SPECIAL_TABLE} disagree with the recipe")
    order_u = [cell for _, cell in results["order-u"]["rows"]]
    nonnull = sorted(text("UUID", special_uuid(r)) for r in range(SPECIAL_ROWS)
                     if special_uuid(r) is not None)
    if order_u[:len(nonnull)] != nonnull:
        die(f"{SPECIAL_DB}: native UUID order is not the order of the text form")
    order_b = [int(row) for row, _ in results["order-b"]["rows"]]
    by_bytes = sorted((r for r in range(SPECIAL_ROWS) if special_blob(r) is not None),
                      key=lambda r: (special_blob(r), r))
    if order_b[:len(by_bytes)] != by_bytes:
        die(f"{SPECIAL_DB}: native BLOB order is not unsigned byte order")
    for row, blob, uuid, json_text, length in results["functions"]["rows"]:
        r = int(row)
        if [blob, uuid, json_text] != [text("BLOB", special_blob(r)),
                                       text("UUID", special_uuid(r)), special_json(r)]:
            die(f"{SPECIAL_DB}: native casts to STRING disagree with the recipe at row {r}")
        if length != (None if special_blob(r) is None else str(len(special_blob(r)))):
            die(f"{SPECIAL_DB}: native octet_length disagrees at row {r}")


def generate_special(binary: Path, history_dir: Path, tmp_root: Path) -> dict:
    """Builds twice, verifies, and captures special-types-db; returns its manifest entry."""
    tmp_dir = tmp_root / "special"
    tmp_dir.mkdir()
    builds = []
    for attempt in ("build", "rebuild"):
        build_dir = tmp_dir / f"special-{attempt}"
        build_dir.mkdir()
        db_path = build_dir / SPECIAL_DB
        build_special_db(binary, db_path, history_dir, tmp_dir)
        builds.append(db_path)
    data = builds[0].read_bytes()
    again = builds[1].read_bytes()
    decoded = decode_database(data, SPECIAL_DB)
    decoded["rels"] = read_rels(data, decoded)
    excluded = struct_non_reproducible_ranges(decoded, data)
    again_decoded = decode_database(again, SPECIAL_DB)
    if struct_non_reproducible_ranges(again_decoded, again) != excluded:
        die(f"{SPECIAL_DB}: rebuild has a different catalog, metadata, or free-page geometry")
    differing = differing_outside(data, again, excluded)
    if differing:
        die(f"{SPECIAL_DB}: rebuild differs in {differing} bytes outside {excluded}")
    chunk_facts = special_chunk_facts(decoded)
    captures = special_api_captures(builds[0])
    if builds[0].read_bytes() != data:
        die(f"{SPECIAL_DB}: read-only captures changed the database")
    special_cross_check(captures)
    shutil.rmtree(FIXTURE_ROOT / SPECIAL_DB, ignore_errors=True)
    (FIXTURE_ROOT / SPECIAL_DB).mkdir(parents=True)
    (FIXTURE_ROOT / SPECIAL_DB / SPECIAL_DB).write_bytes(data)
    (FIXTURE_ROOT / SPECIAL_VALUES_FILE).write_bytes(special_values_document())
    (FIXTURE_ROOT / SPECIAL_CAPTURES_FILE).write_text(
        json.dumps(captures, indent=1, ensure_ascii=False) + "\n")
    return {
        "description": f"{SPECIAL_TABLE} node table ({SPECIAL_ROWS} rows, one node group) with "
                       "BLOB, UUID and JSON at the top level and in LIST and STRUCT columns; "
                       f"{SPECIAL_REL_TABLE} is a relationship table with BLOB and UUID properties",
        "generatedAt": date.today().isoformat(),
        "recipe": {
            "builder": "the released lbug_cli, one thread and one transaction",
            "statements": special_ddl() + ["special_create(row) for each row",
                                           "special_rel_create for special_rel_rows()",
                                           "CHECKPOINT;"],
            "rows": SPECIAL_ROWS,
            "valueRule": "special_row and special_rel_rows in tools/generate-node-scan-fixtures.py",
        },
        "nativeFacts": [
            "BLOB is physical STRING; Blob::toString prints bytes 32..126 except \\ ' \" as "
            "themselves and others as \\xHH (src/common/types/blob.cpp:19-21, 63-80)",
            "UUID is physical INT128 stored with the top bit flipped, text lower-case 8-4-4-4-12 "
            "(src/common/types/uuid.cpp:64-65, 78-103)",
            "JSON is logical 60, physical JSON stored as a string chunk "
            "(src/common/types/types.cpp:896-897, src/storage/table/string_chunk_data.cpp:95-98)",
        ],
        "header": decoded["header"],
        "dbFile": {"path": f"{SPECIAL_DB}/{SPECIAL_DB}", "size": len(data),
                   "sha256": sha256_bytes(data)},
        "walOrShadowFiles": [],
        "reproducibility": {
            "excludedByteRanges": excluded,
            "verifiedAtGeneration": "a second build from the same recipe matched every byte "
                                    "outside the excluded ranges",
        },
        "tables": {},
        "chunkFacts": chunk_facts,
        "valuesFile": SPECIAL_VALUES_FILE,
        "capturesFile": SPECIAL_CAPTURES_FILE,
    }


def check_special(manifest: dict) -> None:
    entry = manifest["databases"][SPECIAL_DB]
    data = (FIXTURE_ROOT / entry["dbFile"]["path"]).read_bytes()
    if entry["dbFile"]["sha256"] != sha256_bytes(data) or entry["dbFile"]["size"] != len(data):
        die(f"{SPECIAL_DB}: shipped database bytes disagree with the manifest record")
    leftovers = sorted(p.name for p in (FIXTURE_ROOT / SPECIAL_DB).glob(SPECIAL_DB + ".*"))
    if leftovers or entry["walOrShadowFiles"]:
        die(f"{SPECIAL_DB}: pending artifacts present: {leftovers}")
    decoded = decode_database(data, SPECIAL_DB)
    decoded["rels"] = read_rels(data, decoded)
    if entry["reproducibility"]["excludedByteRanges"] != struct_non_reproducible_ranges(decoded,
                                                                                        data):
        die(f"{SPECIAL_DB}: reproducibility exclusions drifted from the shipped geometry")
    if entry["chunkFacts"] != json.loads(json.dumps(special_chunk_facts(decoded))):
        die(f"{SPECIAL_DB}: recorded chunk facts drifted from the shipped bytes")
    if (FIXTURE_ROOT / entry["valuesFile"]).read_bytes() != special_values_document():
        die(f"{SPECIAL_DB}: {entry['valuesFile']} disagrees with the recipe")
    captures = json.loads((FIXTURE_ROOT / entry["capturesFile"]).read_text())
    if captures["queries"] != SPECIAL_API_QUERIES:
        die(f"{SPECIAL_DB}: captured queries drifted from the generator")
    special_cross_check(captures)


def generate_special_only() -> int:
    """Regenerates only special-types-db and merges its entry and files into the manifest."""
    binary = oracle_binary()
    verify_oracle(binary)
    target_commit()
    manifest = json.loads(MANIFEST.read_text())
    tmp_dir = Path(tempfile.mkdtemp(prefix="lbug-node-scan-special-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()
    entry = generate_special(binary, history_dir, tmp_dir)
    shutil.rmtree(tmp_dir, ignore_errors=True)
    manifest["databases"][SPECIAL_DB] = entry
    files = {rel: rec for rel, rec in manifest["files"].items()
             if (FIXTURE_ROOT / rel).is_file()}
    record_tree_files(files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    print(f"generated {SPECIAL_DB}: {entry['dbFile']['size']} bytes")
    return 0


# ---------------------------------------------------------------------------------------------
# interval-empty-db (change 144): nested INTERVAL children of a chunk that hold no value.

INTERVAL_EMPTY_DB = "interval-empty-db"
INTERVAL_EMPTY_TABLE = "N"
INTERVAL_EMPTY_VALUES_FILE = f"{INTERVAL_EMPTY_DB}/expected-values.json"
INTERVAL_EMPTY_VALUES_SCHEMA = "ladybug4j.interval-empty-expected-values/1"
INTERVAL_EMPTY_CAPTURES_FILE = f"{INTERVAL_EMPTY_DB}/api-captures.json"
INTERVAL_EMPTY_DDL = (f"CREATE NODE TABLE {INTERVAL_EMPTY_TABLE}(id INT64, i INTERVAL, "
                      "li INTERVAL[], ai INTERVAL[2], mi MAP(STRING, INTERVAL), PRIMARY KEY(id));")
# [id, i, li, ai, mi]: every list and map is null or empty and every array is null, so the INTERVAL
# child of li, ai and mi has no value; i keeps a value-bearing segment for the mutated copies.
INTERVAL_EMPTY_ROWS = [
    [0, [1, 0, 0], None, None, None],
    [1, [0, 30, 0], [], None, []],
    [2, None, None, None, None],
    [3, [0, 3, 14_400_000_000], [], None, None],
]
INTERVAL_EMPTY_CREATES = [
    f"CREATE (:{INTERVAL_EMPTY_TABLE} {{id: 0, i: interval('1 month')}});",
    f"CREATE (:{INTERVAL_EMPTY_TABLE} {{id: 1, i: interval('30 days'), "
    "li: CAST([] AS INTERVAL[]), mi: map(CAST([] AS STRING[]), CAST([] AS INTERVAL[]))});",
    f"CREATE (:{INTERVAL_EMPTY_TABLE} {{id: 2}});",
    f"CREATE (:{INTERVAL_EMPTY_TABLE} {{id: 3, i: interval('3 days 4 hours'), "
    "li: CAST([] AS INTERVAL[])});",
]
INTERVAL_EMPTY_QUERIES = {
    "full-projection-N": f"MATCH (n:{INTERVAL_EMPTY_TABLE}) RETURN n.id, n.i, n.li, n.ai, n.mi "
                         "ORDER BY n.id",
}


def build_interval_empty_db(binary: Path, db_path: Path, history_dir: Path, tmp_dir: Path) -> None:
    statements = ["CALL threads=1;", INTERVAL_EMPTY_DDL, *INTERVAL_EMPTY_CREATES,
                  "CHECKPOINT;", ":quit", ""]
    tag = f"{db_path.parent.name}-{db_path.name}"
    run_lbug_script(binary, db_path, "\n".join(statements), history_dir, tmp_dir, f"{tag}-create")
    assert_clean_close(db_path)


def interval_empty_chunk_facts(decoded: dict) -> dict:
    """Per INTERVAL leaf of N, its segments with the file offset of each codec byte."""
    tables = tables_by_name(decoded)
    groups = decoded["walker"][tables[INTERVAL_EMPTY_TABLE]]["groups"]
    if len(groups) != 1:
        die(f"{INTERVAL_EMPTY_DB}: expected one node group, got {len(groups)}")
    metadata_base = decoded["header"]["metadataStart"] * PAGE_SIZE
    facts = {}
    names = ("i", "li", "ai", "mi")
    for name, chunk in zip(names, groups[0]["body"]["chunks"][1:]):
        for seg in chunk["segments"]:
            for path, leaf in interval_leaves(seg, name):
                record = interval_segment_fact(leaf)
                record["algorithmOffset"] = metadata_base + leaf["meta"]["comp"]["algOffset"]
                facts.setdefault(path, []).append(record)
    return facts


def interval_empty_verify(facts: dict) -> None:
    if set(facts) != {"i", "li[]", "ai[]", "mi[].VALUE"}:
        die(f"{INTERVAL_EMPTY_DB}: unexpected INTERVAL leaves {sorted(facts)}")
    for path, segments in facts.items():
        for seg in segments:
            if path == "i":
                if seg["codec"] != "UNCOMPRESSED" or seg["numValues"] != len(INTERVAL_EMPTY_ROWS):
                    die(f"{INTERVAL_EMPTY_DB}: value-bearing segment {seg}")
            elif seg["codec"] != "CONSTANT" or seg["numValues"] or seg["numPages"]:
                die(f"{INTERVAL_EMPTY_DB}.{path}: not a zero-value CONSTANT segment: {seg}")


def interval_empty_values_document() -> bytes:
    doc = {"schema": INTERVAL_EMPTY_VALUES_SCHEMA,
           "encoding": "an INTERVAL is [months, days, micros]; a null is JSON null",
           "columns": ["id", "i", "li", "ai", "mi"], "rows": INTERVAL_EMPTY_ROWS}
    return (json.dumps(doc, separators=(",", ":")) + "\n").encode()


def interval_empty_captures(db_path: Path) -> dict:
    from lbug_oracle import ORACLE_ASSET, oracle_library

    request = {"library": str(oracle_library()), "db": str(db_path),
               "queries": INTERVAL_EMPTY_QUERIES}
    with tempfile.TemporaryDirectory(prefix="interval-empty-api-") as scratch:
        result = subprocess.run([sys.executable, "-I", str(Path(__file__).resolve()),
                                 "--floats-api-worker"], input=json.dumps(request), text=True,
                                capture_output=True, cwd=scratch, timeout=300)
    if result.returncode:
        die(f"{INTERVAL_EMPTY_DB}: liblbug capture failed ({result.returncode}): "
            f"{result.stderr[-800:]}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE_ASSET["reportedVersion"]:
        die(f"{INTERVAL_EMPTY_DB}: wrong liblbug version {answer['version']!r}")
    return {"oracle": {key: ORACLE_ASSET[key] for key in
                       ("asset", "assetUrl", "assetSha256", "reportedVersion")},
            "entryPoint": "lbug_connection_query on the shipped database opened read-only; an "
                          "INTERVAL cell is [months, days, micros, native text], a nested cell "
                          "is native text",
            "queries": INTERVAL_EMPTY_QUERIES, "results": answer["results"]}


def interval_empty_cross_check(captures: dict) -> None:
    rows = captures["results"]["full-projection-N"]["rows"]
    if len(rows) != len(INTERVAL_EMPTY_ROWS):
        die(f"{INTERVAL_EMPTY_DB}: captured {len(rows)} rows")
    for got, (identifier, value, li, ai, mi) in zip(rows, INTERVAL_EMPTY_ROWS):
        raw = None if got[1] is None else got[1][:3]
        expected_nested = [None if li is None else "[]", None if ai is None else "[]",
                           None if mi is None else "{}"]
        if int(got[0]) != identifier or raw != value or got[2:] != expected_nested:
            die(f"{INTERVAL_EMPTY_DB}: captured row {got} disagrees with the recipe")


def generate_interval_empty(binary: Path, history_dir: Path, tmp_root: Path) -> dict:
    """Builds twice, verifies, and captures interval-empty-db; returns its manifest entry."""
    tmp_dir = tmp_root / "interval-empty"
    tmp_dir.mkdir()
    builds = []
    for attempt in ("build", "rebuild"):
        build_dir = tmp_dir / f"interval-empty-{attempt}"
        build_dir.mkdir()
        db_path = build_dir / INTERVAL_EMPTY_DB
        build_interval_empty_db(binary, db_path, history_dir, tmp_dir)
        builds.append(db_path)
    data = builds[0].read_bytes()
    again = builds[1].read_bytes()
    decoded = decode_database(data, INTERVAL_EMPTY_DB)
    excluded = struct_non_reproducible_ranges(decoded, data)
    if struct_non_reproducible_ranges(decode_database(again, INTERVAL_EMPTY_DB), again) != excluded:
        die(f"{INTERVAL_EMPTY_DB}: rebuild has a different catalog, metadata, or page geometry")
    differing = differing_outside(data, again, excluded)
    if differing:
        die(f"{INTERVAL_EMPTY_DB}: rebuild differs in {differing} bytes outside {excluded}")
    chunk_facts = interval_empty_chunk_facts(decoded)
    interval_empty_verify(chunk_facts)
    captures = interval_empty_captures(builds[0])
    if builds[0].read_bytes() != data:
        die(f"{INTERVAL_EMPTY_DB}: read-only captures changed the database")
    interval_empty_cross_check(captures)
    shutil.rmtree(FIXTURE_ROOT / INTERVAL_EMPTY_DB, ignore_errors=True)
    (FIXTURE_ROOT / INTERVAL_EMPTY_DB).mkdir(parents=True)
    (FIXTURE_ROOT / INTERVAL_EMPTY_DB / INTERVAL_EMPTY_DB).write_bytes(data)
    (FIXTURE_ROOT / INTERVAL_EMPTY_VALUES_FILE).write_bytes(interval_empty_values_document())
    (FIXTURE_ROOT / INTERVAL_EMPTY_CAPTURES_FILE).write_text(json.dumps(captures, indent=1) + "\n")
    return {
        "description": f"{INTERVAL_EMPTY_TABLE} node table of {len(INTERVAL_EMPTY_ROWS)} rows "
                       "whose INTERVAL[], INTERVAL[2] and MAP(STRING, INTERVAL) values are all "
                       "null or empty, so each INTERVAL child is a CONSTANT segment with zero "
                       "values and zero pages; the top-level INTERVAL column holds values",
        "generatedAt": date.today().isoformat(),
        "recipe": {"builder": "the released lbug_cli, one thread",
                   "statements": [INTERVAL_EMPTY_DDL, *INTERVAL_EMPTY_CREATES, "CHECKPOINT;"]},
        "codecChoice": "an empty child chunk is CONSTANT with zero values and zero pages "
                       "(column_chunk_data.cpp:360 and column_chunk_metadata.cpp:62 at v0.22.1)",
        "header": decoded["header"],
        "dbFile": {"path": f"{INTERVAL_EMPTY_DB}/{INTERVAL_EMPTY_DB}", "size": len(data),
                   "sha256": sha256_bytes(data)},
        "walOrShadowFiles": [],
        "reproducibility": {
            "excludedByteRanges": excluded,
            "verifiedAtGeneration": "a second build from the same recipe matched every byte "
                                    "outside the excluded ranges",
        },
        "tables": {},
        "chunkFacts": chunk_facts,
        "valuesFile": INTERVAL_EMPTY_VALUES_FILE,
        "capturesFile": INTERVAL_EMPTY_CAPTURES_FILE,
    }


def check_interval_empty(manifest: dict) -> None:
    entry = manifest["databases"][INTERVAL_EMPTY_DB]
    data = (FIXTURE_ROOT / entry["dbFile"]["path"]).read_bytes()
    if entry["dbFile"]["sha256"] != sha256_bytes(data) or entry["dbFile"]["size"] != len(data):
        die(f"{INTERVAL_EMPTY_DB}: shipped database bytes disagree with the manifest record")
    leftovers = sorted(p.name for p in (FIXTURE_ROOT / INTERVAL_EMPTY_DB)
                       .glob(INTERVAL_EMPTY_DB + ".*"))
    if leftovers or entry["walOrShadowFiles"]:
        die(f"{INTERVAL_EMPTY_DB}: pending artifacts present: {leftovers}")
    decoded = decode_database(data, INTERVAL_EMPTY_DB)
    if entry["reproducibility"]["excludedByteRanges"] != struct_non_reproducible_ranges(decoded,
                                                                                        data):
        die(f"{INTERVAL_EMPTY_DB}: reproducibility exclusions drifted from the shipped geometry")
    chunk_facts = interval_empty_chunk_facts(decoded)
    if entry["chunkFacts"] != json.loads(json.dumps(chunk_facts)):
        die(f"{INTERVAL_EMPTY_DB}: recorded chunk facts drifted from the shipped bytes")
    interval_empty_verify(chunk_facts)
    if (FIXTURE_ROOT / entry["valuesFile"]).read_bytes() != interval_empty_values_document():
        die(f"{INTERVAL_EMPTY_DB}: {entry['valuesFile']} disagrees with the recipe")
    captures = json.loads((FIXTURE_ROOT / entry["capturesFile"]).read_text())
    if captures["queries"] != INTERVAL_EMPTY_QUERIES:
        die(f"{INTERVAL_EMPTY_DB}: captured queries drifted from the generator")
    interval_empty_cross_check(captures)


def generate_interval_empty_only() -> int:
    """Regenerates only interval-empty-db and merges its entry and files into the manifest."""
    binary = oracle_binary()
    verify_oracle(binary)
    target_commit()
    manifest = json.loads(MANIFEST.read_text())
    tmp_dir = Path(tempfile.mkdtemp(prefix="lbug-node-scan-interval-empty-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()
    entry = generate_interval_empty(binary, history_dir, tmp_dir)
    shutil.rmtree(tmp_dir, ignore_errors=True)
    manifest["databases"][INTERVAL_EMPTY_DB] = entry
    files = {rel: rec for rel, rec in manifest["files"].items()
             if (FIXTURE_ROOT / rel).is_file()}
    record_tree_files(files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    print(f"generated {INTERVAL_EMPTY_DB}: {entry['dbFile']['size']} bytes")
    return 0

# constant-dictionary-db and deleted-prefix-db (change 447): two layouts native v0.22.1 writes
# that the readers once rejected. A STRING dictionary whose data bytes are all one byte is a
# CONSTANT data body with no pages (GetCompressionMetadata, column_chunk_metadata.cpp:61); a node
# group whose rows were all deleted checkpoints as an empty chunked group starting at its old row
# count (NodeGroup::checkpoint, ChunkedNodeGroup::flushEmpty), and later inserts append to it.

CONSTANT_DICT_DB = "constant-dictionary-db"
DELETED_PREFIX_DB = "deleted-prefix-db"
UPSTREAM_LAYOUT_DBS = (CONSTANT_DICT_DB, DELETED_PREFIX_DB)
CONSTANT_DICT_ROWS = 3000
# code cycles through values of one repeated byte, an empty string and a null.
CONSTANT_DICT_CODES = ["a", "aa", "aaa", "", None]
# G.s holds distinct runs of 'z', one entry per row: a nearly unique constant dictionary, so scan
# predicates evaluate on its bytes rather than per entry.
CONSTANT_DICT_RUNS = 40


def constant_dict_row(i: int) -> list:
    """[id, flag, code, yn, tags] of row i of F."""
    tags = None if i % 4 == 3 else ["x" * (1 + (i + j) % 3) for j in range(i % 4)]
    return [i, "Y", CONSTANT_DICT_CODES[i % 5], "Y" if i % 2 else "N", tags]


def string_literal(value) -> str:
    return "NULL" if value is None else "'" + value + "'"


def constant_dict_statements() -> list:
    out = ["CREATE NODE TABLE K(k STRING, PRIMARY KEY(k));",
           "CREATE (:K {k: 'A'});",
           "CREATE NODE TABLE F(id INT64, flag STRING, code STRING, yn STRING, tags STRING[], "
           "PRIMARY KEY(id));",
           "CREATE REL TABLE E(FROM F TO F, tag STRING);"]
    for i in range(CONSTANT_DICT_ROWS):
        identifier, flag, code, yn, tags = constant_dict_row(i)
        tag_list = "NULL" if tags is None else (
            "CAST([] AS STRING[])" if not tags else "[" + ", ".join(map(string_literal, tags)) + "]")
        out.append(f"CREATE (:F {{id: {identifier}, flag: {string_literal(flag)}, "
                   f"code: {string_literal(code)}, yn: {string_literal(yn)}, tags: {tag_list}}});")
    out.append("MATCH (a:F), (b:F) WHERE b.id = a.id + 1 AND a.id % 3 = 0 "
               "CREATE (a)-[:E {tag: 'r'}]->(b);")
    out.append("CREATE NODE TABLE G(id INT64, s STRING, PRIMARY KEY(id));")
    out.append(f"UNWIND range(0, {CONSTANT_DICT_RUNS - 1}) AS i "
               "CREATE (:G {id: i, s: repeat('z', i + 1)});")
    out.append(f"CREATE (:G {{id: {CONSTANT_DICT_RUNS}}});")
    return out


CONSTANT_DICT_QUERIES = {
    "key": "MATCH (k:K) RETURN k.k",
    "key-lookup": "MATCH (k:K) WHERE k.k = 'A' RETURN k.k",
    "rows": "MATCH (f:F) RETURN f.id, f.flag, f.code, f.yn, f.tags ORDER BY f.id",
    "code-equals": "MATCH (f:F) WHERE f.code = 'aa' RETURN count(*)",
    "code-prefix": "MATCH (f:F) WHERE f.code STARTS WITH 'aa' RETURN count(*)",
    "code-empty": "MATCH (f:F) WHERE f.code = '' RETURN count(*)",
    "code-range": "MATCH (f:F) RETURN min(f.code), max(f.code), count(f.code)",
    "flag-and-yn": "MATCH (f:F) WHERE f.flag = 'Y' AND f.yn = 'N' RETURN count(*)",
    "tags-sizes": "MATCH (f:F) WHERE size(f.tags) = 2 RETURN count(*), min(f.tags[2]), max(f.tags[1])",
    "rel": "MATCH (a:F)-[e:E]->(b:F) WHERE a.id < 30 RETURN a.id, b.id, e.tag ORDER BY a.id",
    "rel-count": "MATCH (a:F)-[e:E]->(b:F) WHERE e.tag = 'r' RETURN count(*)",
    "runs": "MATCH (g:G) RETURN g.id, g.s ORDER BY g.id",
    "runs-prefix": "MATCH (g:G) WHERE g.s STARTS WITH 'zzzzzzzzzz' RETURN count(*)",
    "runs-equals": "MATCH (g:G) WHERE g.s = 'zzz' RETURN g.id",
    "runs-contains": f"MATCH (g:G) WHERE g.s CONTAINS '{'z' * CONSTANT_DICT_RUNS}' RETURN g.id",
}

DELETED_PREFIX_FIRST = 5000
DELETED_PREFIX_KEPT = 3000
DELETED_PREFIX_EMPTY = 100
DELETED_PREFIX_EDGES = 100


def deleted_prefix_statements() -> list:
    return [
        "CREATE NODE TABLE N(id INT64, v STRING, PRIMARY KEY(id));",
        "CREATE NODE TABLE D(id INT64, PRIMARY KEY(id));",
        "CREATE REL TABLE L(FROM N TO N, w INT64);",
        f"UNWIND range(0, {DELETED_PREFIX_FIRST - 1}) AS i CREATE (:N {{id: i, "
        "v: 'x' + CAST(i AS STRING)});",
        f"UNWIND range(0, {DELETED_PREFIX_EMPTY - 1}) AS i CREATE (:D {{id: i}});",
        "CHECKPOINT;",
        "MATCH (n:N) DELETE n;",
        "MATCH (d:D) DELETE d;",
        "CHECKPOINT;",
        f"UNWIND range(10000, {10000 + DELETED_PREFIX_KEPT - 1}) AS i CREATE (:N {{id: i, "
        "v: 'y' + CAST(i AS STRING)});",
        f"MATCH (a:N), (b:N) WHERE a.id < {10000 + DELETED_PREFIX_EDGES} AND b.id = a.id + 1 "
        "CREATE (a)-[:L {w: a.id}]->(b);",
    ]


DELETED_PREFIX_QUERIES = {
    "count": "MATCH (n:N) RETURN count(*), min(n.id), max(n.id), count(n.v)",
    "first-rows": "MATCH (n:N) WHERE n.id < 10005 RETURN n.id, n.v ORDER BY n.id",
    "offsets": "MATCH (n:N) WHERE n.id IN [10000, 10001, 12999] RETURN n.id, id(n) "
               "ORDER BY n.id",
    "lookup": "MATCH (n:N) WHERE n.id = 12345 RETURN n.v",
    "filter": "MATCH (n:N) WHERE n.v STARTS WITH 'y1299' RETURN count(*)",
    "empty": "MATCH (d:D) RETURN count(*)",
    "rel": "MATCH (a:N)-[l:L]->(b:N) RETURN count(*), sum(l.w), min(b.id), max(b.id)",
    "rel-backward": "MATCH (a:N)<-[l:L]-(b:N) WHERE a.id = 10050 RETURN b.id, l.w",
}


def build_upstream_layout_db(binary: Path, db_path: Path, history_dir: Path, tmp_dir: Path,
                             statements: list) -> None:
    script = ["CALL threads=1;", *statements, "CHECKPOINT;", ":quit", ""]
    tag = f"{db_path.parent.name}-{db_path.name}"
    run_lbug_script(binary, db_path, "\n".join(script), history_dir, tmp_dir, f"{tag}-create")
    assert_clean_close(db_path)


def node_group_bodies(decoded: dict, table: str) -> list:
    tables = tables_by_name(decoded)
    return [group["body"] for group in decoded["walker"][tables[table]]["groups"]]


def dictionary_data_fact(seg: dict) -> dict:
    """The codec, value count, page count and constant byte of one STRING dictionary data body."""
    data = seg["sub"][3]["meta"]
    fact = {"codec": CODEC_NAMES.get(data["comp"]["alg"], data["comp"]["alg"]),
            "numValues": data["numValues"], "numPages": data["numPages"]}
    if data["comp"]["alg"] == 3:
        fact["constantByte"] = data["comp"]["min"][0]
    return fact


def string_leaf_segments(seg: dict, path: str):
    if seg["type"][1] in ("STRING", "JSON"):
        yield path, seg
    elif seg["sub"] is not None and seg["sub"][0] == "list":
        yield from string_leaf_segments(seg["sub"][2], path + "[]")


def constant_dict_facts(decoded: dict) -> dict:
    facts = {}
    for table, names in (("K", ["k"]), ("F", ["id", "flag", "code", "yn", "tags"]),
                         ("G", ["id", "s"])):
        bodies = node_group_bodies(decoded, table)
        if len(bodies) != 1:
            die(f"{CONSTANT_DICT_DB}.{table}: expected one node group, got {len(bodies)}")
        for name, chunk in zip(names, bodies[0]["chunks"]):
            for seg in chunk["segments"]:
                for path, leaf in string_leaf_segments(seg, f"{table}.{name}"):
                    facts.setdefault(path, []).append(dictionary_data_fact(leaf))
    return facts


def constant_dict_verify(facts: dict) -> None:
    expected = {"K.k": b"A"[0], "F.flag": b"Y"[0], "F.code": b"a"[0], "F.tags[]": b"x"[0],
                "G.s": b"z"[0]}
    for path, byte in expected.items():
        for fact in facts.get(path, []):
            if fact != {"codec": "CONSTANT", "numValues": fact["numValues"], "numPages": 0,
                        "constantByte": byte} or fact["numValues"] == 0:
                die(f"{CONSTANT_DICT_DB}.{path}: not a CONSTANT data body of {byte}: {fact}")
        if path not in facts:
            die(f"{CONSTANT_DICT_DB}: no dictionary data body for {path}")
    for fact in facts["F.yn"]:
        if fact["codec"] != "UNCOMPRESSED":
            die(f"{CONSTANT_DICT_DB}.F.yn: the mixed control is {fact}")


def deleted_prefix_facts(decoded: dict) -> dict:
    facts = {}
    for table in ("N", "D"):
        facts[table] = [{"startRowIdx": body["startRowIdx"],
                         "numRows": sum(seg["meta"]["numValues"]
                                        for seg in body["chunks"][0]["segments"]),
                         "hasVersionInfo": body["hasVersionInfo"]}
                        for body in node_group_bodies(decoded, table)]
    return facts


def deleted_prefix_verify(facts: dict) -> None:
    # N's rows were inserted after the empty flush, so its checkpoint keeps their version info.
    want = {"N": [{"startRowIdx": DELETED_PREFIX_FIRST, "numRows": DELETED_PREFIX_KEPT,
                   "hasVersionInfo": True}],
            "D": [{"startRowIdx": DELETED_PREFIX_EMPTY, "numRows": 0, "hasVersionInfo": False}]}
    if facts != want:
        die(f"{DELETED_PREFIX_DB}: node groups {facts} are not the deleted-prefix layout {want}")


def upstream_layout_captures(name: str, db_path: Path, queries: dict) -> dict:
    from lbug_oracle import ORACLE_ASSET, oracle_library

    request = {"library": str(oracle_library()), "db": str(db_path), "queries": queries}
    with tempfile.TemporaryDirectory(prefix=f"{name}-api-") as scratch:
        result = subprocess.run([sys.executable, "-I", str(Path(__file__).resolve()),
                                 "--floats-api-worker"], input=json.dumps(request), text=True,
                                capture_output=True, cwd=scratch, timeout=300)
    if result.returncode:
        die(f"{name}: liblbug capture failed ({result.returncode}): {result.stderr[-800:]}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE_ASSET["reportedVersion"]:
        die(f"{name}: wrong liblbug version {answer['version']!r}")
    return {"oracle": {key: ORACLE_ASSET[key] for key in
                       ("asset", "assetUrl", "assetSha256", "reportedVersion")},
            "entryPoint": "lbug_connection_query on the shipped database opened read-only; every "
                          "non-null cell is native lbug_value_to_string text, a null is JSON null",
            "queries": queries, "results": answer["results"]}


def constant_dict_cross_check(captures: dict) -> None:
    rows = captures["results"]["rows"]["rows"]
    if len(rows) != CONSTANT_DICT_ROWS:
        die(f"{CONSTANT_DICT_DB}: captured {len(rows)} rows")
    for got in rows:
        identifier, flag, code, yn, tags = constant_dict_row(int(got[0]))
        tag_text = None if tags is None else "[" + ",".join(tags) + "]"
        if got[1:] != [flag, code, yn, tag_text]:
            die(f"{CONSTANT_DICT_DB}: captured row {got} disagrees with the recipe")
    runs = [[str(i), "z" * (i + 1)] for i in range(CONSTANT_DICT_RUNS)]
    if captures["results"]["runs"]["rows"] != runs + [[str(CONSTANT_DICT_RUNS), None]]:
        die(f"{CONSTANT_DICT_DB}: captured runs disagree with the recipe")


def deleted_prefix_cross_check(captures: dict) -> None:
    count = captures["results"]["count"]["rows"]
    want = [[str(DELETED_PREFIX_KEPT), "10000", str(10000 + DELETED_PREFIX_KEPT - 1),
             str(DELETED_PREFIX_KEPT)]]
    if count != want:
        die(f"{DELETED_PREFIX_DB}: captured count {count}, recipe {want}")
    if captures["results"]["offsets"]["rows"] != [["10000", f"0:{DELETED_PREFIX_FIRST}"],
                                                  ["10001", f"0:{DELETED_PREFIX_FIRST + 1}"],
                                                  ["12999", f"0:{DELETED_PREFIX_FIRST + 2999}"]]:
        die(f"{DELETED_PREFIX_DB}: offsets {captures['results']['offsets']['rows']}")
    if captures["results"]["empty"]["rows"] != [["0"]]:
        die(f"{DELETED_PREFIX_DB}: D holds rows")


UPSTREAM_LAYOUTS = {
    CONSTANT_DICT_DB: {
        "statements": constant_dict_statements, "queries": CONSTANT_DICT_QUERIES,
        "facts": constant_dict_facts, "verify": constant_dict_verify,
        "crossCheck": constant_dict_cross_check,
        "description": "K holds one key 'A'; F holds 3,000 rows whose flag is always 'Y', whose "
                       "code is 'a', 'aa', 'aaa', '' or null, whose yn mixes 'Y' and 'N', and "
                       "whose tags list holds 'x' runs; E links every third F to the next with "
                       "tag 'r'; G holds 40 distinct runs of 'z' and a null. Every STRING dictionary whose bytes are one repeated byte is a "
                       "CONSTANT data body without pages (LadybugDB issue 692)",
        "codecChoice": "GetCompressionMetadata picks CONSTANT whenever min == max, for any "
                       "physical type (column_chunk_metadata.cpp:61 at v0.22.1), so a uint8 "
                       "dictionary data body of one repeated byte is CONSTANT with its byte "
                       "count as numValues and no pages",
    },
    DELETED_PREFIX_DB: {
        "statements": deleted_prefix_statements, "queries": DELETED_PREFIX_QUERIES,
        "facts": deleted_prefix_facts, "verify": deleted_prefix_verify,
        "crossCheck": deleted_prefix_cross_check,
        "description": "N: 5,000 rows checkpointed, all deleted and checkpointed, then 3,000 "
                       "rows (ids 10000-12999) inserted and checkpointed with L edges between "
                       "consecutive ids below 10100; D: 100 rows checkpointed, all deleted and "
                       "checkpointed (LadybugDB issue 1085)",
        "codecChoice": "a checkpoint of a node group whose rows are all deleted flushes an empty "
                       "chunked group whose startRowIdx is the old row count (NodeGroup::"
                       "checkpoint and ChunkedNodeGroup::flushEmpty at v0.22.1); later inserts "
                       "append to it, so N's group starts at row 5000 and D's at row 100 with "
                       "no rows; NodeGroup::scanInternal skips rows below the start",
    },
}


def generate_upstream_layout(name: str, binary: Path, history_dir: Path, tmp_root: Path) -> dict:
    """Builds twice, verifies, and captures one upstream-layout database; returns its entry."""
    layout = UPSTREAM_LAYOUTS[name]
    tmp_dir = tmp_root / name
    tmp_dir.mkdir()
    builds = []
    for attempt in ("build", "rebuild"):
        build_dir = tmp_dir / f"{name}-{attempt}"
        build_dir.mkdir()
        db_path = build_dir / name
        build_upstream_layout_db(binary, db_path, history_dir, tmp_dir, layout["statements"]())
        builds.append(db_path)
    data = builds[0].read_bytes()
    again = builds[1].read_bytes()
    decoded = decode_database(data, name)
    excluded = struct_non_reproducible_ranges(decoded, data)
    if struct_non_reproducible_ranges(decode_database(again, name), again) != excluded:
        die(f"{name}: rebuild has a different catalog, metadata, or page geometry")
    differing = differing_outside(data, again, excluded)
    if differing:
        die(f"{name}: rebuild differs in {differing} bytes outside {excluded}")
    facts = layout["facts"](decoded)
    layout["verify"](facts)
    captures = upstream_layout_captures(name, builds[0], layout["queries"])
    if builds[0].read_bytes() != data:
        die(f"{name}: read-only captures changed the database")
    layout["crossCheck"](captures)
    shutil.rmtree(FIXTURE_ROOT / name, ignore_errors=True)
    (FIXTURE_ROOT / name).mkdir(parents=True)
    (FIXTURE_ROOT / name / name).write_bytes(data)
    (FIXTURE_ROOT / name / "api-captures.json").write_text(json.dumps(captures, indent=1) + "\n")
    return {
        "description": layout["description"],
        "generatedAt": date.today().isoformat(),
        "recipe": {"builder": "the released lbug_cli, one thread, one session",
                   "statements": [*layout["statements"](), "CHECKPOINT;"]},
        "codecChoice": layout["codecChoice"],
        "header": decoded["header"],
        "dbFile": {"path": f"{name}/{name}", "size": len(data), "sha256": sha256_bytes(data)},
        "walOrShadowFiles": [],
        "reproducibility": {
            "excludedByteRanges": excluded,
            "verifiedAtGeneration": "a second build from the same recipe matched every byte "
                                    "outside the excluded ranges",
        },
        "tables": {},
        "chunkFacts": facts,
        "capturesFile": f"{name}/api-captures.json",
    }


def check_upstream_layout(manifest: dict, name: str) -> None:
    layout = UPSTREAM_LAYOUTS[name]
    entry = manifest["databases"][name]
    data = (FIXTURE_ROOT / entry["dbFile"]["path"]).read_bytes()
    if entry["dbFile"]["sha256"] != sha256_bytes(data) or entry["dbFile"]["size"] != len(data):
        die(f"{name}: shipped database bytes disagree with the manifest record")
    leftovers = sorted(p.name for p in (FIXTURE_ROOT / name).glob(name + ".*"))
    if leftovers or entry["walOrShadowFiles"]:
        die(f"{name}: pending artifacts present: {leftovers}")
    decoded = decode_database(data, name)
    if entry["reproducibility"]["excludedByteRanges"] != struct_non_reproducible_ranges(decoded,
                                                                                        data):
        die(f"{name}: reproducibility exclusions drifted from the shipped geometry")
    facts = layout["facts"](decoded)
    if entry["chunkFacts"] != json.loads(json.dumps(facts)):
        die(f"{name}: recorded chunk facts drifted from the shipped bytes")
    layout["verify"](facts)
    captures = json.loads((FIXTURE_ROOT / entry["capturesFile"]).read_text())
    if captures["queries"] != layout["queries"]:
        die(f"{name}: captured queries drifted from the generator")
    layout["crossCheck"](captures)


def generate_upstream_layout_only(name: str) -> int:
    """Regenerates only one upstream-layout database and merges it into the manifest."""
    binary = oracle_binary()
    verify_oracle(binary)
    target_commit()
    manifest = json.loads(MANIFEST.read_text())
    tmp_dir = Path(tempfile.mkdtemp(prefix=f"lbug-node-scan-{name}-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()
    entry = generate_upstream_layout(name, binary, history_dir, tmp_dir)
    shutil.rmtree(tmp_dir, ignore_errors=True)
    manifest["databases"][name] = entry
    files = {rel: rec for rel, rec in manifest["files"].items()
             if (FIXTURE_ROOT / rel).is_file()}
    record_tree_files(files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")
    print(f"generated {name}: {entry['dbFile']['size']} bytes")
    return 0


def generate() -> int:
    binary = oracle_binary()
    identity = verify_oracle(binary)
    commit = target_commit()
    if FIXTURE_ROOT.exists():
        shutil.rmtree(FIXTURE_ROOT)
    FIXTURE_ROOT.mkdir(parents=True)

    files = {}
    tmp_dir = Path(tempfile.mkdtemp(prefix="lbug-node-scan-fixtures-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()

    db_paths = {name: tmp_dir / name for name in DB_NAMES}
    build_scan_db(binary, db_paths["scan-db"], history_dir, tmp_dir)
    multi_info = build_multi_group_db(binary, db_paths["scan-multi-group-db"],
                                      history_dir, tmp_dir)
    build_deletes_db(binary, db_paths["scan-deletes-db"], history_dir, tmp_dir)

    db_bytes_by_name = {}
    decoded_by_name = {}
    facts_by_name = {}
    for name in DB_NAMES:
        data = db_paths[name].read_bytes()
        db_bytes_by_name[name] = data
        decoded_by_name[name] = decode_database(data, name)
        facts_by_name[name] = table_facts(decoded_by_name[name], data)

    codec_verification = verify_required_codecs(facts_by_name["scan-db"])
    multi_check = verify_multi_group(facts_by_name["scan-multi-group-db"])
    deletes_check = verify_deletes(facts_by_name["scan-deletes-db"])

    captures_by_db = {}
    for name in DB_NAMES:
        captures_by_db[name] = capture_all(binary, db_paths[name], history_dir,
                                           facts_by_name[name])

    row_order = cross_check_all(captures_by_db, facts_by_name)
    negatives = derive_negatives(binary, history_dir, tmp_dir,
                                 db_bytes_by_name, decoded_by_name)
    mss_entry, mss_negative_record = generate_mss(binary, history_dir, tmp_dir)
    negatives.append(mss_negative_record)
    list_entry, list_negative_records = generate_list(binary, history_dir, tmp_dir)
    negatives.extend(list_negative_records)
    struct_entry, struct_negative_records = generate_struct(binary, history_dir, tmp_dir)
    negatives.extend(struct_negative_records)
    int_entry = generate_int(binary, history_dir, tmp_dir)
    floats_entry = generate_floats(binary, history_dir, tmp_dir)
    exact_entry = generate_exact(binary, history_dir, tmp_dir)
    temporal_entry = generate_temporal()
    interval_entry = generate_interval(binary, history_dir, tmp_dir)
    interval_empty_entry = generate_interval_empty(binary, history_dir, tmp_dir)
    upstream_layout_entries = {name: generate_upstream_layout(name, binary, history_dir, tmp_dir)
                               for name in UPSTREAM_LAYOUT_DBS}
    special_entry = generate_special(binary, history_dir, tmp_dir)

    multi_size = len(db_bytes_by_name["scan-multi-group-db"])
    if multi_size > MULTI_GROUP_SIZE_BUDGET_BYTES:
        die(f"scan-multi-group-db size {multi_size} exceeds the "
            f"{MULTI_GROUP_SIZE_BUDGET_BYTES}-byte budget")

    date_days_map = collect_date_days(captures_by_db)

    descriptions = {
        "scan-db": "person node table (10,000 rows = 5 x 2,048-row version vectors) with "
                   "INT64/BOOL/STRING/DATE columns covering every required codec with "
                   "nulls and a page-crossing string dictionary, plus a 3-row tag table; "
                   "loaded via multi-row CREATE in two -i sessions",
        "scan-multi-group-db": f"big node table ({MULTI_GROUP_ROWS} rows = "
                               f"{NODE_GROUP_SIZE} + 3,072) loaded with COPY FROM CSV so "
                               "two node groups exist; the second group covers the "
                               "2,048 + 1,024 vector split",
        "scan-deletes-db": f"dl node table ({DELETES_DB_ROWS} rows = 4 version vectors) "
                           "with rows deleted from vector interiors and tails in two "
                           "separate checkpointed transactions",
    }
    # ship each database file into its fixture subdirectory (one directory per
    # database, like catalog/bench-db; captures live in the same directory)
    db_file_rels = {}
    for name in DB_NAMES:
        rel = f"{name}/{name}"
        write_file(rel, db_bytes_by_name[name], files)
        db_file_rels[name] = rel

    public_facts = {name: public_table_facts(facts_by_name[name]) for name in DB_NAMES}
    databases = {}
    for name in DB_NAMES:
        header = decoded_by_name[name]["header"]
        captures = captures_by_db[name]
        entry = {
            "description": descriptions[name],
            "rowOrderFacts": {k: v for k, v in row_order.items()
                              if k.startswith(name + ".")},
            "header": header,
            "dbFile": {"path": db_file_rels[name],
                       "size": len(db_bytes_by_name[name]),
                       "sha256": sha256_bytes(db_bytes_by_name[name])},
            "walOrShadowFiles": [],
            "tables": public_facts[name],
            "captures": captures,
            "captureSamples": {c["label"]: {"firstRows": parse_csv_output(
                (FIXTURE_ROOT / c["rawFile"]).read_text())[1][:3]}
                for c in captures if c["label"].startswith("full-projection")},
            "nullRendering": "CSV output mode renders NULL as a quoted-empty field (\"\"); "
                             "parsed expected rows use explicit nulls",
            "internalIdRendering": "id(n) renders as <tableID>:<offset>; the full-projection "
                                   "captures carry it as the first column",
        }
        if name == "scan-db":
            entry["codecVerification"] = codec_verification
            entry["dateDays"] = date_days_map
        if name == "scan-multi-group-db":
            entry["sizeBudget"] = {"budgetBytes": MULTI_GROUP_SIZE_BUDGET_BYTES,
                                   "actualBytes": multi_size,
                                   "withinBudget": True,
                                   "measuredMiB": round(multi_size / (1024 * 1024), 2)}
            entry["loadPath"] = multi_info
            entry["geometryCheck"] = multi_check
        if name == "scan-deletes-db":
            entry["deletesCheck"] = deletes_check
        databases[name] = entry
    databases[MSS_DB] = mss_entry
    databases[LIST_DB] = list_entry
    databases[STRUCT_DB] = struct_entry
    databases[INT_DB] = int_entry
    databases[FLOATS_DB] = floats_entry
    databases[EXACT_DB] = exact_entry
    databases[TEMPORAL_DB] = temporal_entry
    databases[INTERVAL_DB] = interval_entry
    databases[INTERVAL_EMPTY_DB] = interval_empty_entry
    databases.update(upstream_layout_entries)
    databases[SPECIAL_DB] = special_entry

    manifest = {
        "schema": SCHEMA_ID,
        "generator": "python3 tools/generate-node-scan-fixtures.py",
        "checker": "python3 tools/generate-node-scan-fixtures.py --check",
        "generatedAt": date.today().isoformat(),
        "target": {
            "project": "ladybug",
            "tag": TARGET_TAG,
            "commit": commit,
            "storageVersion": STORAGE_VERSION,
            "verification": "native-fact verification used read-only "
                            "`git -C ladybug show v0.22.1:<path>` / `rev-parse`; the "
                            "ladybug/ working tree is on a newer commit and was never "
                            "checked out or modified",
        },
        "geometry": {"pageSize": PAGE_SIZE, "pageSizeLog2": 12,
                     "vectorCapacity": VECTOR_CAPACITY,
                     "nodeGroupSize": NODE_GROUP_SIZE,
                     "maxSegmentSize": MAX_SEGMENT_SIZE,
                     "invalidPageIdx": INVALID_PAGE_IDX,
                     "source": "CMakeLists.txt / cmake/templates/system_config.h.in "
                               "defaults at tag v0.22.1"},
        "oracle": {
            "assetUrl": identity["assetUrl"],
            "assetSha256": identity["assetSha256"],
            "assetSizeBytes": identity.get("assetSizeBytes"),
            "reportedVersion": identity["reportedVersion"],
            "identityRecord": ".build-cache/oracle-v0.22.1/oracle-identity.json",
            "source": "released binary used as-is; no compilation performed",
            "invocation": "builds: lbug <dbFile> -i <script> -p <historyDir> with sessions "
                          "ending in CHECKPOINT; then :quit (long stdin lines are dropped "
                          "unreliably, so builds use -i script files); captures: read-only "
                          "(-r -b) sessions with statements piped on stdin, results echoed "
                          "in CSV output mode (:mode csv)",
        },
        "databases": databases,
        "negatives": negatives,
        "files": files,
        "notes": [
            "On-disk chunked groups at tag v0.22.1: a checkpointed node table serializes "
            "ONE ChunkedNodeGroup per node group (NodeGroup::serialize asserts "
            "chunkedGroups.getNumGroups() == 1) whose columns hold the whole node group "
            "split into per-column segments of at most MAX_SEGMENT_SIZE = 262144 bytes "
            "(ColumnChunkData::split). The 2,048-row CHUNKED_NODE_GROUP_CAPACITY survives "
            "as the version-info vector size and the scan morsel size, not as an on-disk "
            "grouping; the coverage checks treat vector boundaries as the chunked-group "
            "boundaries relevant to scanning.",
            "Codec selection at tag v0.22.1 (GetCompressionMetadata): min == max -> "
            "CONSTANT with zero data pages (startPageIdx = 4294967295); BOOL -> "
            "BOOLEAN_BITPACKING; integers -> INTEGER_BITPACKING unless the frame-of-"
            "reference bit width reaches the full width, which becomes UNCOMPRESSED; "
            "DOUBLE/FLOAT take CONSTANT, UNCOMPRESSED or ALP (floats-db). String columns "
            "store an index chunk + cumulative-offset chunk + byte data chunk; the "
            "fixtures show index/offset chunks as INTEGER_BITPACKING and the data chunk "
            "as UNCOMPRESSED.",
            "The CONSTANT-with-nulls column k relies on the native constant analysis "
            "seeing the repeated value in every slot (null slots keep the last evaluated "
            "value of the batch vector); the generator asserts the resulting codec, so a "
            "behavior change fails generation instead of shipping wrong fixtures.",
            "Native null side-chunks store bit 1 = null; Arrow polarity (bit 1 = valid) "
            "is the inverse. decodedNullCount values in the manifest count native nulls.",
            "Oracle captures are read-only (-r), progress-bar-free (-b) sessions in CSV "
            "output mode. NULL renders as a quoted-empty CSV field; the corpora contain "
            "no empty strings, so quoted-empty is unambiguous. Booleans render True/False, "
            "dates render as ISO-8601 calendar dates, and internal ids render as "
            "<tableID>:<offset>.",
            "DATE columns are days since 1970-01-01; the manifest records the oracle's "
            "rendered strings, and databases.scan-db.dateDays maps every distinct rendered "
            "date to its day count (date.toordinal() - 1970-01-01.toordinal()).",
            "Parsed expected rows live in per-capture *.expected.json files (columns + "
            "rows with explicit JSON nulls) recorded in files[] with sha256+size, "
            "mirroring the stage-06 rawFile/normalizedFile convention; the manifest "
            "carries row counts and samples inline.",
            "Negative fixtures are full mutated copies of the database files (the scan "
            "consumes whole files, not extracted sections); each records the absolute "
            "byte offset, original/replacement bytes, the validation stage expected to "
            "reject it, an offline decoder check, and generation-time oracle evidence. "
            "Regeneration never reproduces database bytes (random databaseID UUID, "
            "wall-clock commit timestamps), so --check verifies everything offline "
            "against the shipped bytes instead of re-running the oracle.",
            "Version-info status codes at tag v0.22.1: insertion NO_INSERTED=0, "
            "CHECK_VERSION=1, ALWAYS_INSERTED=2; deletion NO_DELETED=0, CHECK_VERSION=1. "
            "deletionStatus CHECK_VERSION serializes sameDeletionVersion; the value "
            "18446744073709551615 (INVALID_TRANSACTION) means the vector carries an "
            "explicit 2,048-entry per-slot deletedVersions array.",
            "Page-zero dataFileNumPages decodes as a u32 at offset 45 (bytes 49+ of the "
            "header are stale uninitialized memory and must not be decoded).",
        ],
    }
    manifest["coverage"] = {"checks": coverage_checks(manifest)}
    gaps = required_coverage_gaps(manifest["coverage"]["checks"])
    if gaps:
        die("generated coverage falls short:\n  " + "\n  ".join(gaps))

    record_tree_files(files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=1) + "\n")

    listed = {str(p.relative_to(FIXTURE_ROOT)) for p in FIXTURE_ROOT.rglob("*") if p.is_file()}
    listed.discard(MANIFEST.name)
    missing = listed - set(files)
    if missing:
        die(f"generated files not recorded in the manifest: {sorted(missing)}")
    shutil.rmtree(tmp_dir, ignore_errors=True)
    print(f"generated node-scan fixtures under {FIXTURE_ROOT.relative_to(REPO)}: "
          f"{len(files)} files, {len(negatives)} negative cases, "
          f"scan-multi-group-db {multi_size} bytes")
    return 0


# ---------------------------------------------------------------------------
# --check mode (offline; never runs the oracle against a database)
# ---------------------------------------------------------------------------


def check_capture_rows(manifest_capture: dict) -> tuple:
    raw = (FIXTURE_ROOT / manifest_capture["rawFile"]).read_text()
    columns, rows = parse_csv_output(raw)
    expected = json.loads((FIXTURE_ROOT / manifest_capture["expectedRowsFile"]).read_text())
    if columns != manifest_capture["columns"] or expected["columns"] != columns:
        die(f"{manifest_capture['label']}: capture columns drifted from the manifest")
    if rows != expected["rows"]:
        die(f"{manifest_capture['label']}: parsed rows drifted from the expected-rows file")
    if len(rows) != manifest_capture["tuples"]:
        die(f"{manifest_capture['label']}: tuple count drifted from the manifest")
    return columns, rows


def check() -> int:
    # Offline: the oracle identity record lives in the never-committed .build-cache, so a
    # fresh clone verifies against manifest provenance alone. When the cache exists, the
    # release tarball is verified by its recorded SHA-256 only; the binary's `--version`
    # identity is asserted at generation time and never executed here.
    identity = load_identity() if IDENTITY.is_file() else None
    if identity is not None:
        tarball = ORACLE_DIR / Path(identity["assetUrl"]).name
        if tarball.is_file() and sha256_bytes(tarball.read_bytes()) != identity["assetSha256"]:
            die(f"release asset hash mismatch: {tarball}")

    if not MANIFEST.is_file():
        die(f"missing manifest: {MANIFEST}")
    manifest = json.loads(MANIFEST.read_text())
    if manifest.get("schema") != SCHEMA_ID:
        die("manifest schema id mismatch")
    if manifest["generator"] != "python3 tools/generate-node-scan-fixtures.py" or \
            manifest["checker"] != "python3 tools/generate-node-scan-fixtures.py --check":
        die("manifest generator/checker commands are wrong")
    target = manifest["target"]
    if target["tag"] != TARGET_TAG or target["commit"] != TARGET_COMMIT \
            or target["storageVersion"] != STORAGE_VERSION:
        die("manifest names an unexpected native target")
    geometry = manifest["geometry"]
    if (geometry["pageSize"] != PAGE_SIZE or geometry["vectorCapacity"] != VECTOR_CAPACITY
            or geometry["nodeGroupSize"] != NODE_GROUP_SIZE
            or geometry["maxSegmentSize"] != MAX_SEGMENT_SIZE):
        die("manifest geometry disagrees with the pinned constants")
    oracle = manifest["oracle"]
    if identity is not None and (oracle["assetUrl"] != identity["assetUrl"]
                                 or oracle["assetSha256"] != identity["assetSha256"]
                                 or oracle["reportedVersion"] != identity["reportedVersion"]):
        die("manifest oracle identity does not match the recorded release")

    # every recorded file must exist with the recorded digest; no unlisted files
    for rel, recorded in sorted(manifest["files"].items()):
        path = FIXTURE_ROOT / rel
        if not path.is_file():
            die(f"manifested fixture missing: {rel}")
        if sha256_bytes(path.read_bytes()) != recorded["sha256"] \
                or path.stat().st_size != recorded["size"]:
            die(f"fixture hash mismatch: {rel}")
    listed = {str(p.relative_to(FIXTURE_ROOT)) for p in FIXTURE_ROOT.rglob("*")
              if p.is_file() and p != MANIFEST}
    for rel in sorted(listed - set(manifest["files"])):
        die(f"fixture file is not listed in the manifest: {rel}")
    for rel in sorted(set(manifest["files"]) - listed):
        die(f"manifest lists a missing fixture: {rel}")

    # no pending WAL/shadow artifacts beside any shipped database
    for name in DB_NAMES:
        manifest_db = manifest["databases"][name]
        db_path = FIXTURE_ROOT / manifest_db["dbFile"]["path"]
        if not db_path.is_file():
            die(f"shipped database missing: {db_path}")
        if manifest_db["dbFile"]["sha256"] != sha256_bytes(db_path.read_bytes()) \
                or manifest_db["dbFile"]["size"] != db_path.stat().st_size:
            die(f"{name}: shipped database bytes disagree with the manifest record")
        leftovers = sorted(p.name for p in (FIXTURE_ROOT / name).glob(name + ".*"))
        if leftovers:
            die(f"{name}: pending artifacts present: {leftovers}")
        if manifest_db["walOrShadowFiles"]:
            die(f"{name}: manifest records leftover artifacts")

    check_struct(manifest)
    check_int(manifest)
    check_floats(manifest)
    check_exact(manifest)
    check_temporal(manifest)
    check_interval(manifest)
    if SPECIAL_DB in manifest["databases"]:
        check_special(manifest)
    check_interval_empty(manifest)
    for name in UPSTREAM_LAYOUT_DBS:
        check_upstream_layout(manifest, name)

    budget = manifest["databases"]["scan-multi-group-db"]["sizeBudget"]
    if budget["budgetBytes"] != MULTI_GROUP_SIZE_BUDGET_BYTES:
        die("multi-group size budget drifted from the generator constant")
    actual = (FIXTURE_ROOT / manifest["databases"]["scan-multi-group-db"]
              ["dbFile"]["path"]).stat().st_size
    if actual != budget["actualBytes"] or actual > budget["budgetBytes"]:
        die(f"scan-multi-group-db actual size {actual} disagrees with the budget record")

    # re-decode both shipped databases and compare every recorded fact
    facts_by_name = {}
    decoded_by_name = {}
    for name in DB_NAMES:
        data = (FIXTURE_ROOT / manifest["databases"][name]["dbFile"]["path"]).read_bytes()
        decoded = decode_database(data, name)
        decoded_by_name[name] = decoded
        facts = table_facts(decoded, data)
        recorded = manifest["databases"][name]["tables"]
        recomputed = public_table_facts(facts)[sorted(facts)[0]]
        recorded = recorded[sorted(recorded)[0]]
        if json.dumps(recorded, sort_keys=True) != json.dumps(recomputed, sort_keys=True):
            die(f"{name}: recorded table facts drifted from the shipped bytes")
        facts_by_name[name] = facts

    # re-verify the codec-coverage requirements offline
    verify_required_codecs(facts_by_name["scan-db"])
    verify_multi_group(facts_by_name["scan-multi-group-db"])
    verify_deletes(facts_by_name["scan-deletes-db"])

    # captures: parse the shipped raw output, compare with the expected rows and
    # the manifest records, then cross-check against the byte-level decode
    captures_by_db = {}
    for name in DB_NAMES:
        recorded_caps = manifest["databases"][name]["captures"]
        caps = []
        for rc in recorded_caps:
            columns, rows = check_capture_rows(rc)
            caps.append({"label": rc["label"], "statement": rc["statement"],
                         "columns": columns, "rows": rows})
        captures_by_db[name] = caps
    cross_check_all(captures_by_db, facts_by_name)

    for rendered, days in manifest["databases"]["scan-db"].get("dateDays", {}).items():
        if mod_date_days(rendered) != days:
            die(f"dateDays mapping wrong for {rendered}")

    # negatives: bytes, offsets, and offline outcomes
    recorded_neg = {r["id"]: r for r in manifest["negatives"] if not r.get("appliedAtTestTime")}
    if sorted(recorded_neg) != sorted(NEGATIVE_IDS):
        die("manifest negative set does not match the planned negative set")
    db_bytes = {name: (FIXTURE_ROOT / manifest["databases"][name]["dbFile"]["path"]).read_bytes()
                for name in DB_NAMES}
    for neg_id, record in recorded_neg.items():
        data = (FIXTURE_ROOT / record["fixtureFile"]).read_bytes()
        mut = record["mutation"]
        abs_off = mut["absoluteOffset"]
        replacement = bytes.fromhex(mut["replacementBytes"])
        original = bytes.fromhex(mut["originalBytes"])
        if data[abs_off:abs_off + len(replacement)] != replacement:
            die(f"negative {neg_id}: shipped copy does not carry the recorded mutation")
        pristine = db_bytes[record["sourceDb"]]
        if pristine[abs_off:abs_off + len(original)] != original:
            die(f"negative {neg_id}: recorded original bytes do not match the pristine db")
        check_kind = ("metadata-decode" if record["decoderCheck"].get("metadataDecodeRaises")
                      else "codec-dispatch" if "unknownCodecCode" in record["decoderCheck"]
                      else "dictionary-validation")
        target = None
        if check_kind == "codec-dispatch":
            target = {"alg": record["decoderCheck"]["unknownCodecCode"]}
        elif check_kind == "dictionary-validation":
            scan_dec = decoded_by_name["scan-db"]
            person = tables_by_name(scan_dec)["person"]
            s_seg = scan_dec["walker"][person]["groups"][0]["body"]["chunks"][5]["segments"][0]
            target = {"seg": s_seg["sub"][2],
                      "dataLength": s_seg["sub"][3]["meta"]["numValues"]}
        recomputed = outcomes(data, record["sourceDb"], check_kind, target=target)
        if json.dumps(recomputed, sort_keys=True) != json.dumps(record["decoderCheck"],
                                                                sort_keys=True):
            die(f"negative {neg_id}: offline decoder check drifted from the manifest")

    check_mss(manifest)
    check_list(manifest)

    gaps = required_coverage_gaps(manifest["coverage"]["checks"])
    if gaps:
        die("shipped fixture coverage falls short of the required minimum:\n  "
            + "\n  ".join(gaps))

    print(f"node-scan fixtures OK: {len(manifest['files'])} files match the manifest, "
          f"{len(manifest['negatives'])} negative cases verified, "
          f"{len(manifest['coverage']['checks'])} coverage checks verified")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="verify instead of generate")
    parser.add_argument("--profile", choices=["stage", "mid-scale"], default="stage",
                        help="stage: the stage fixtures; mid-scale: the shared mid-scale database")
    parser.add_argument("--database", choices=[MSS_DB, LIST_DB, STRUCT_DB, INT_DB, FLOATS_DB,
                                                  EXACT_DB, TEMPORAL_DB, INTERVAL_DB,
                                                  INTERVAL_EMPTY_DB, SPECIAL_DB,
                                                  *UPSTREAM_LAYOUT_DBS],
                        help="regenerate only this database and merge it into the manifest")
    args = parser.parse_args()
    if args.profile == "mid-scale":
        import mid_scale_fixture

        if args.check:
            return mid_scale_fixture.check()
        return mid_scale_fixture.generate(f"tools/{Path(__file__).name}")
    if args.check:
        return check()
    if args.database == MSS_DB:
        return generate_mss_only()
    if args.database == LIST_DB:
        return generate_list_only()
    if args.database == STRUCT_DB:
        return generate_struct_only()
    if args.database == INT_DB:
        return generate_int_only()
    if args.database == FLOATS_DB:
        return generate_floats_only()
    if args.database == EXACT_DB:
        return generate_exact_only()
    if args.database == TEMPORAL_DB:
        return generate_temporal_only()
    if args.database == INTERVAL_DB:
        return generate_interval_only()
    if args.database == INTERVAL_EMPTY_DB:
        return generate_interval_empty_only()
    if args.database == SPECIAL_DB:
        return generate_special_only()
    if args.database in UPSTREAM_LAYOUT_DBS:
        return generate_upstream_layout_only(args.database)
    return generate()


if __name__ == "__main__":
    if sys.argv[1:] == ["--floats-api-worker"]:
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        print(json.dumps(floats_api_worker(json.loads(sys.stdin.read()))))
        sys.exit(0)
    if sys.argv[1:] == ["--temporal-build-worker"]:
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        print(json.dumps(temporal_build_worker(json.loads(sys.stdin.read()))))
        sys.exit(0)
    sys.exit(main())
