#!/usr/bin/env python3
"""Generate the stage-06 catalog/metadata fixtures and their compatibility manifest.

Stdlib-only. The databases are created by the released Ladybug v0.22.1 CLI oracle
recorded in .build-cache/oracle-v0.22.1/oracle-identity.json; the generator asserts
the oracle version, builds three small benchmark-schema databases (full schema,
schema-only, schema+explicit index), one parameterized-type declaration database
(typed-decl-db), one integer-width schema-only database (int-widths-schema-only-db), one floating-type
schema-only database (float-types-schema-only-db), one exact-numeric schema-only database
(exact-types-schema-only-db), one temporal schema-only database (temporal-types-schema-only-db),
and one LIST-partitioned database (partition-list-db), extracts the catalog and metadata page ranges
named by the page-zero header, captures native `CALL show_tables()` /
`CALL table_info()` output, derives negative fixtures by byte mutation, and records
everything in fixtures/native-v49/catalog/catalog-manifest.json.

The catalog/metadata decoder below is embedded from
tools/catalog-reference-decoder.py (verified
against oracle v0.22.1) and mirrors it. Both decoders read a null chunk exactly
as NullChunkData::serialize writes it: ONLY its ColumnChunkMetadata
(src/storage/table/column_chunk_data.cpp:808 at tag v0.22.1), not a full
ColumnChunkData.

Usage:
    python3 tools/generate-catalog-fixtures.py           # (re)generate fixtures + manifest
    python3 tools/generate-catalog-fixtures.py --check   # verify hashes + expected facts offline
    python3 tools/generate-catalog-fixtures.py --typed-decl-only
        # (re)generate only typed-decl-db and its manifest section, leaving the benchmark
        # fixtures byte-identical (their raw captures and padding bytes are not deterministic)
    python3 tools/generate-catalog-fixtures.py --int-widths-only
        # (re)generate only int-widths-schema-only-db and its manifest section, likewise
    python3 tools/generate-catalog-fixtures.py --float-types-only
        # (re)generate only float-types-schema-only-db and its manifest section, likewise
    python3 tools/generate-catalog-fixtures.py --exact-types-only
        # (re)generate only exact-types-schema-only-db and its manifest section, likewise
    python3 tools/generate-catalog-fixtures.py --temporal-types-only
        # (re)generate only temporal-types-schema-only-db and its manifest section, likewise
    python3 tools/generate-catalog-fixtures.py --interval-types-only
        # (re)generate only interval-types-schema-only-db and its manifest section, likewise
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import struct
import subprocess
import sys
import tempfile
from datetime import date
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(Path(__file__).resolve().parent))
from lbug_oracle import (  # noqa: E402
    EXACT_TYPES_SCHEMA,
    FLOAT_TYPES_SCHEMA,
    INT_WIDTHS_SCHEMA,
    TEMPORAL_TYPES_SCHEMA,
    INTERVAL_TYPES_SCHEMA,
)
ORACLE_DIR = REPO / ".build-cache/oracle-v0.22.1"
IDENTITY = ORACLE_DIR / "oracle-identity.json"
FIXTURE_ROOT = REPO / "fixtures/native-v49/catalog"
MANIFEST = FIXTURE_ROOT / "catalog-manifest.json"

PAGE_SIZE = 4096
MAGIC = b"LBUG"
STORAGE_VERSION = 49
TARGET_TAG = "v0.22.1"
TARGET_COMMIT = "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928"
ORACLE_VERSION = "Lbug 0.22.1"
INTERNAL_CATALOG_SET_START_OID = 2 ** 63

SET_ORDER = ["tables", "sequences", "functions", "types", "indexes", "macros",
             "internalTables", "internalSequences", "internalFunctions", "graphs"]


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def die(message: str) -> None:
    print(f"error: {message}", file=sys.stderr)
    sys.exit(1)


# ---------------------------------------------------------------------------
# Embedded reference decoder (tools/catalog-reference-decoder.py); the two decoders agree. All positions are absolute
# indexes into the given buffer.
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
    elif ph in ("INT128", "UINT128"):
        payload = int.from_bytes(r.raw(16), "little", signed=ph == "INT128")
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
        raise AssertionError(f"tag {tag} {TAGS.get(tag)} at {r.p-1}")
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
    return (alg, extra, children)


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
                if same == 0xFFFFFFFFFFFFFFFF:
                    r.raw(2048 * 8)
                    out.append((ins, dele, same, "versions[2048]"))
                    continue
                out.append((ins, dele, same))
            else:
                out.append((ins, dele))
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
        idxs.append((nm, it, tid, cids, kdts, prim, built, sz))
    return (groups, stats, idxs)


def rel_direction(r):
    ng = r.u64()
    groups = [node_group(r) for _ in range(ng)]
    stats = table_stats(r)
    return (ng, groups, stats)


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


def read_header(data):
    if data[:4] != MAGIC:
        die("database lacks the LBUG magic")
    sv = struct.unpack_from("<Q", data, 4)[0]
    cs, cn = struct.unpack_from("<II", data, 12)
    ms, mn = struct.unpack_from("<II", data, 20)
    hfv = data[44]
    # dataFileNumPages is a u32 at offset 45; bytes 49.. of page zero are stale
    # uninitialized bytes (reading them as u64 leaks heap garbage), so the u32
    # decode used by the committed stage-03 fixtures is authoritative.
    npages = struct.unpack_from("<I", data, 45)[0]
    return sv, (cs, cn), (ms, mn), hfv, npages


# ---------------------------------------------------------------------------
# Offset-aware walkers (used to derive negative-fixture mutation points).
# They mirror the decoder above and are cross-checked against it after walking.
# ---------------------------------------------------------------------------

def walk_tables_set(data, num_pages):
    """Decode the tables CatalogSet recording byte offsets of mutation targets;
    decode the remaining nine sets with the plain decoder."""
    r = R(data, 0)
    sets = {}
    next_oid_off = r.p
    next_oid = r.u64()
    n_off = r.p
    n = r.u64()
    sets["tables"] = {"nextOID": next_oid, "numEntries": n,
                      "nextOIDOffset": next_oid_off, "numEntriesOffset": n_off}
    entries = []
    for i in range(n):
        tag_off = r.p
        tag = r.u8()
        name_len_off = r.p
        name = r.s()
        oid_off = r.p
        oid = r.u64()
        hp = r.boolean()
        rec = {"set": "tables", "index": i, "tag": tag, "tagOffset": tag_off,
               "name": name, "nameLenOffset": name_len_off, "nameBytesOffset": name_len_off + 8,
               "oidOffset": oid_off, "oid": oid, "hasParent": hp, "props": []}
        if tag not in (0, 2):
            raise AssertionError(f"unexpected tag {tag} in tables set at {tag_off}")
        r.s()  # comment
        nc = r.u32(); npd = r.u32()
        nd = r.u64()
        for _ in range(nd):
            k = r.u32()
            name_len_off = r.p
            pname = r.s()
            lt_off = r.p
            lt = logical_type(r)
            parsed_expr(r)
            rec["props"].append({"id": k, "name": pname, "nameLenOffset": name_len_off,
                                 "nameBytesOffset": name_len_off + 8,
                                 "logicalTypeOffset": lt_off, "physicalTypeOffset": lt_off + 1,
                                 "logical": lt[0], "physical": lt[1]})
        ncid = r.u64()
        for _ in range(ncid):
            r.u32(); r.u32()
        if tag == 0:
            r.s()  # primary key name
            for _ in range(r.u64()):
                r.s(); r.boolean()
            r.boolean(); r.u64(); r.s()
            rec["storageFormatOffset"] = r.p
            storage_format(r)
            if r.boolean():
                raise AssertionError("partitioned node table not expected in bench schema")
            if r.boolean():
                raise AssertionError("partition child not expected in bench schema")
        else:
            r.u8(); r.u8(); r.u8()  # srcMult, dstMult, storageDirection
            r.s()  # storage
            if r.boolean():
                raise AssertionError("scan function not expected in bench schema")
            for _ in range(r.u64()):
                r.u64(); r.u64(); r.u64(); r.u8(); r.u8()
            storage_format(r); r.boolean(); r.u64()
        entries.append(rec)
    consumed = r.p
    rest = {}
    for sname in SET_ORDER[1:]:
        next_oid = r.u64()
        cnt = r.u64()
        decoded = [entry(r) for _ in range(cnt)]
        rest[sname] = (next_oid, decoded)
    if r.p > num_pages * PAGE_SIZE:
        raise AssertionError("offset walker consumed beyond the section range")
    return {"sets": sets, "entries": entries, "consumed": consumed, "rest": rest}


def walk_metadata_rel_infos(data, num_pages):
    """Decode the metadata section recording the byte offsets of every inner rel
    info's srcTableID/dstTableID/oid fields (bin-relative)."""
    r = R(data, 0)
    num_node = r.u64()
    for _ in range(num_node):
        r.u64()
        node_table(r)
    num_rel = r.u64()
    rels = []
    for _ in range(num_rel):
        gid_off = r.p
        gid = r.u64()
        ninner_off = r.p
        ninner = r.u64()
        inners = []
        for j in range(ninner):
            src_off = r.p; s = r.u64()
            dst_off = r.p; d = r.u64()
            oid_off = r.p; o = r.u64()
            sm = r.u8(); dm = r.u8()
            nextoff_off = r.p; nextoff = r.u64()
            fwd = rel_direction(r)
            bwd = rel_direction(r)
            inners.append({"innerIndex": j, "srcTableID": s, "dstTableID": d, "oid": o,
                           "srcMultiplicity": sm, "dstMultiplicity": dm,
                           "nextRelOffset": nextoff,
                           "offsets": {"srcTableID": src_off, "dstTableID": dst_off,
                                       "oid": oid_off, "nextRelOffset": nextoff_off},
                           "fwdNumNodeGroups": fwd[0], "bwdNumNodeGroups": bwd[0],
                           "fwdCardinality": fwd[2][0], "bwdCardinality": bwd[2][0]})
        rels.append({"groupID": gid, "groupIDOffset": gid_off,
                     "numInnerTablesOffset": ninner_off, "inners": inners})
    npm = r.u64()
    pm = [(r.u32(), r.u32()) for _ in range(npm)]
    consumed = r.p
    if consumed > num_pages * PAGE_SIZE:
        raise AssertionError("metadata offset walker consumed beyond the section range")
    return {"relGroups": rels, "pageManager": pm, "consumed": consumed}


def walk_metadata_column_stats(data, num_pages):
    """Decode the metadata section recording, per node table and column, the bin-relative
    offsets of the ColumnStats hasMinMax byte and of its min/max doubles."""
    r = R(data, 0)
    out = {}
    for _ in range(r.u64()):
        tid = r.u64()
        for _ in range(r.u64()):
            node_group(r)
        r.u64()  # cardinality
        cols = []
        for column in range(r.u64()):
            if r.boolean():
                r.raw(64)
            flag_off = r.p
            has_range = r.boolean()
            rec = {"column": column, "hasMinMaxOffset": flag_off, "hasMinMax": has_range}
            if has_range:
                rec["minOffset"] = r.p
                rec["min"] = bytes(r.raw(8))
                rec["maxOffset"] = r.p
                rec["max"] = bytes(r.raw(8))
            cols.append(rec)
        out[tid] = cols
        for _ in range(r.u64()):
            r.s(); r.s(); r.u64()
            [r.u32() for _ in range(r.u64())]
            [r.u8() for _ in range(r.u64())]
            r.boolean(); r.boolean()
            r.raw(r.u64())
    if r.p > num_pages * PAGE_SIZE:
        raise AssertionError("column-stats walker consumed beyond the section range")
    return out


# ---------------------------------------------------------------------------
# Oracle driver
# ---------------------------------------------------------------------------

ANSI_RE = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")


def oracle_binary() -> Path:
    identity = json.loads(IDENTITY.read_text())
    binary = REPO / identity["binaryPath"]
    if not binary.is_file():
        die(f"oracle binary missing: {binary}")
    return binary


def verify_oracle(binary: Path) -> dict:
    """Assert the oracle identity before generating anything."""
    if not IDENTITY.is_file():
        die(f"missing oracle identity record: {IDENTITY}")
    identity = json.loads(IDENTITY.read_text())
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


def run_lbug(binary: Path, db_path: Path, statements: str, history_dir: Path,
             timeout: int = 180):
    """Drive the CLI over stdin (results echo to stdout); returns (rc, combined output)."""
    try:
        r = subprocess.run([str(binary), str(db_path), "-p", str(history_dir)],
                           input=statements, capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        return None, ""
    return r.returncode, r.stdout + r.stderr


def assert_clean_close(db_path: Path, sidecar_pattern: str | None = None) -> None:
    """No WAL, shadow, or other artifact may remain beside the database. A partitioned
    database keeps one data file per partition child (`<db>.<child>`, see
    partition_storage_registry.cpp getChildPath at v0.22.1); `sidecar_pattern` admits those."""
    leftovers = sorted(p.name for p in db_path.parent.glob(db_path.name + ".*")
                       if sidecar_pattern is None
                       or not re.fullmatch(re.escape(db_path.name) + sidecar_pattern, p.name))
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
# Benchmark schema (verbatim from benchmark/harness/workload/schema-generation/
# schema.cypher) and tiny seeded CSV data. 31 CREATE statements: 8 node tables,
# 23 rel tables. Person is loaded with (header=true) mirroring the benchmark's
# copy.cypher; every other table is headerless.
# ---------------------------------------------------------------------------

SCHEMA_STATEMENTS = [
    "CREATE NODE TABLE Comment(ID INT64 PRIMARY KEY, creationDate TIMESTAMP, locationIP STRING, browserUsed STRING, content STRING, length INT64)",
    "CREATE NODE TABLE Forum(ID INT64 PRIMARY KEY, title STRING, creationDate TIMESTAMP)",
    "CREATE NODE TABLE Organisation(ID INT64 PRIMARY KEY, type STRING, name STRING, url STRING)",
    "CREATE NODE TABLE Person(ID INT64 PRIMARY KEY, firstName STRING, lastName STRING, gender STRING, birthday DATE, creationDate TIMESTAMP, locationIP STRING, browserUsed STRING)",
    "CREATE NODE TABLE Place(ID INT64 PRIMARY KEY, name STRING, url STRING, type STRING)",
    "CREATE NODE TABLE Post(ID INT64 PRIMARY KEY, imageFile STRING, creationDate TIMESTAMP, locationIP STRING, browserUsed STRING, language STRING, content STRING, length INT64)",
    "CREATE NODE TABLE Tag(ID INT64 PRIMARY KEY, name STRING, url STRING)",
    "CREATE NODE TABLE Tagclass(ID INT64 PRIMARY KEY, name STRING, url STRING)",
    "CREATE REL TABLE containerOf(FROM Forum TO Post, ONE_MANY)",
    "CREATE REL TABLE commentHasCreator(FROM Comment TO Person, MANY_ONE)",
    "CREATE REL TABLE postHasCreator(FROM Post TO Person, MANY_ONE)",
    "CREATE REL TABLE hasInterest(FROM Person TO Tag)",
    "CREATE REL TABLE hasMember(FROM Forum TO Person, joinDate TIMESTAMP)",
    "CREATE REL TABLE hasModerator(FROM Forum TO Person, MANY_ONE)",
    "CREATE REL TABLE commentHasTag(FROM Comment TO Tag)",
    "CREATE REL TABLE forumHasTag(FROM Forum TO Tag)",
    "CREATE REL TABLE postHasTag(FROM Post TO Tag)",
    "CREATE REL TABLE hasType(FROM Tag TO Tagclass, MANY_ONE)",
    "CREATE REL TABLE commentIsLocatedIn(FROM Comment TO Place, MANY_ONE)",
    "CREATE REL TABLE organisationIsLocatedIn(FROM Organisation TO Place, MANY_ONE)",
    "CREATE REL TABLE personIsLocatedIn(FROM Person TO Place, MANY_ONE)",
    "CREATE REL TABLE postIsLocatedIn(FROM Post TO Place, MANY_ONE)",
    "CREATE REL TABLE isPartOf(FROM Place TO Place, MANY_ONE)",
    "CREATE REL TABLE isSubclassOf(FROM Tagclass TO Tagclass, MANY_ONE)",
    "CREATE REL TABLE knows(FROM Person TO Person, creationDate TIMESTAMP)",
    "CREATE REL TABLE likeComment(FROM Person TO Comment, creationDate TIMESTAMP)",
    "CREATE REL TABLE likePost(FROM Person TO Post, creationDate TIMESTAMP)",
    "CREATE REL TABLE replyOfComment(FROM Comment TO Comment, MANY_ONE)",
    "CREATE REL TABLE replyOfPost(FROM Comment TO Post, MANY_ONE)",
    "CREATE REL TABLE studyAt(FROM Person TO Organisation, classYear INT64)",
    "CREATE REL TABLE workAt(FROM Person TO Organisation, workFrom INT64)",
]

NODE_ROWS = {
    "Comment": ["1,2021-06-01 10:00:00,127.0.0.1,Chrome,hello world,11",
                "2,2021-06-02 11:30:00,127.0.0.1,Firefox,hi there,8",
                "3,2021-06-03 09:15:00,192.168.0.2,Chrome,fixture data,12"],
    "Forum":   ["1,LDBC Forum,2021-01-01 00:00:00",
                "2,Graph DB Forum,2021-02-01 00:00:00"],
    "Organisation": ["1,company,Acme,http://acme.example",
                     "2,company,Globex,http://globex.example",
                     "3,university,MIT,http://mit.example"],
    "Person":  ["1,Alice,Anderson,FEMALE,1990-01-01,2021-06-01 12:00:00,127.0.0.1,Chrome",
                "2,Bob,Brown,MALE,1991-02-02,2021-06-01 12:00:00,127.0.0.2,Firefox",
                "3,Carol,Clark,FEMALE,1992-03-03,2021-06-02 12:00:00,192.168.0.3,Safari",
                "4,Dave,Davis,MALE,1993-04-04,2021-06-02 12:00:00,192.168.0.4,Chrome"],
    "Place":   ["1,CountryA,http://countrya.example,country",
                "2,CityX,http://cityx.example,city",
                "3,CityY,http://cityy.example,city",
                "4,CountryB,http://countryb.example,country",
                "5,CityZ,http://cityz.example,city"],
    "Post":    ["1,,2021-06-04 08:00:00,127.0.0.1,Chrome,en,post one,8",
                "2,img.png,2021-06-04 09:00:00,127.0.0.1,Firefox,en,post two,8",
                "3,,2021-06-05 10:00:00,192.168.0.5,Safari,de,post three,10"],
    "Tag":     ["1,GraphDB,http://graphdb.example",
                "2,Database,http://database.example",
                "3,LDBC,http://ldbc.example"],
    "Tagclass": ["1,TagclassRoot,http://root.example",
                 "2,Person,http://person.example",
                 "3,Organisation,http://org.example",
                 "4,University,http://uni.example"],
}

REL_ROWS = {
    "containerOf": ["1,1", "1,2", "2,3"],
    "commentHasCreator": ["1,1", "2,2", "3,3"],
    "postHasCreator": ["1,1", "2,2", "3,4"],
    "hasInterest": ["1,1", "2,2", "3,1", "4,3"],
    "hasMember": ["1,1,2021-03-01 00:00:00", "1,2,2021-03-02 00:00:00", "2,3,2021-03-03 00:00:00"],
    "hasModerator": ["1,1", "2,2"],
    "commentHasTag": ["1,1", "2,2", "3,3"],
    "forumHasTag": ["1,1", "2,2"],
    "postHasTag": ["1,1", "2,3"],
    "hasType": ["1,2", "2,2", "3,3"],
    "commentIsLocatedIn": ["1,2", "2,3", "3,3"],
    "organisationIsLocatedIn": ["1,1", "2,1", "3,4"],
    "personIsLocatedIn": ["1,2", "2,2", "3,3", "4,5"],
    "postIsLocatedIn": ["1,2", "2,3", "3,5"],
    "isPartOf": ["2,1", "3,1", "5,4"],
    "isSubclassOf": ["2,1", "3,1", "4,2"],
    "knows": ["1,2,2021-05-01 00:00:00", "2,3,2021-05-02 00:00:00",
              "3,4,2021-05-03 00:00:00", "1,4,2021-05-04 00:00:00"],
    "likeComment": ["1,1,2021-06-10 00:00:00", "2,1,2021-06-11 00:00:00"],
    "likePost": ["1,1,2021-06-10 00:00:00", "2,2,2021-06-11 00:00:00", "3,1,2021-06-12 00:00:00"],
    "replyOfComment": ["2,1"],
    "replyOfPost": ["3,1"],
    "studyAt": ["1,3,2008", "2,3,2009"],
    "workAt": ["3,1,2010", "4,2,2011"],
}

NODE_TABLE_NAMES = list(NODE_ROWS)
REL_TABLE_NAMES = list(REL_ROWS)
PERSON_HEADER = "ID,firstName,lastName,gender,birthday,creationDate,locationIP,browserUsed"
INDEX_STATEMENT = "CREATE HASH INDEX personIdIdx FOR (n:Person) ON (n.ID)"
SEQUENCE_STATEMENT = "CREATE SEQUENCE bench_seq START 10 INCREMENT 2 MINVALUE 0 MAXVALUE 1000"
MACRO_STATEMENT = "CREATE MACRO add_one(x) AS x + 1"
# Verified against the released v0.22.1 CLI: both statements succeed (the binder
# uppercases the macro name, the catalog entry serializes as ADD_ONE).

# Expected seeded cardinalities used by the coverage checklist.
EXPECTED_NODE_CARDINALITY = {name: len(rows) for name, rows in NODE_ROWS.items()}
EXPECTED_REL_COUNTS = {name: len(rows) for name, rows in REL_ROWS.items()}


def write_seed_csvs(csv_dir: Path) -> None:
    csv_dir.mkdir(parents=True, exist_ok=True)
    for name, rows in NODE_ROWS.items():
        body = PERSON_HEADER + "\n" if name == "Person" else ""
        body += "\n".join(rows) + "\n"
        (csv_dir / f"{name}.csv").write_text(body)
    for name, rows in REL_ROWS.items():
        (csv_dir / f"{name}.csv").write_text("\n".join(rows) + "\n")


def copy_statements(csv_dir: Path) -> list:
    stmts = []
    for name in NODE_TABLE_NAMES:
        path = csv_dir / f"{name}.csv"
        if name == "Person":
            stmts.append(f"COPY Person FROM '{path}' (header=true);")
        else:
            stmts.append(f"COPY {name} FROM '{path}';")
    for name in REL_TABLE_NAMES:
        stmts.append(f"COPY {name} FROM '{csv_dir / f'{name}.csv'}';")
    return stmts


def build_database(binary: Path, db_path: Path, history_dir: Path,
                   sessions: list, sidecar_pattern: str | None = None) -> None:
    """Run each session as its own CLI invocation ending in CHECKPOINT + :quit.

    A single stdin script mixing all 31 CREATEs and all 31 COPYs hangs the
    v0.22.1 CLI (>4 minutes with no output), while the same statements split
    across short sessions finish in seconds; the generator therefore always
    uses several short scripted sessions and CHECKPOINTs between them.
    """
    for i, statements in enumerate(sessions):
        script = "\n".join(statements) + "\nCHECKPOINT;\n:quit\n"
        rc, out = run_lbug(binary, db_path, script, history_dir, timeout=600)
        if rc is None:
            die(f"{db_path.name}: session {i} timed out")
        if rc != 0:
            die(f"{db_path.name}: session {i} failed rc={rc}: "
                f"{normalize_output(out, db_path)[:400]}")
    assert_clean_close(db_path, sidecar_pattern)


def schema_session() -> list:
    return [s + ";" for s in SCHEMA_STATEMENTS]


def load_sessions(csv_dir: Path, include_rels: bool) -> list:
    stmts = copy_statements(csv_dir)
    if include_rels:
        return [stmts]
    return [[s for s in stmts if s.startswith("COPY Person")
             or any(s.startswith(f"COPY {n} ") for n in NODE_TABLE_NAMES)]]


def build_bench_db(binary: Path, db_path: Path, csv_dir: Path, history_dir: Path) -> None:
    build_database(binary, db_path, history_dir, [
        schema_session(),
        load_sessions(csv_dir, include_rels=False)[0],
        copy_statements(csv_dir)[-len(REL_TABLE_NAMES):],
        [SEQUENCE_STATEMENT + ";", MACRO_STATEMENT + ";"],
    ])


def build_schema_only_db(binary: Path, db_path: Path, history_dir: Path) -> None:
    build_database(binary, db_path, history_dir, [schema_session()])


def build_index_db(binary: Path, db_path: Path, history_dir: Path) -> None:
    build_database(binary, db_path, history_dir, [
        schema_session(),
        [INDEX_STATEMENT + ";"],
    ])


# One node table declaring every parameterized type, including a doubly nested one,
# and a few rows; verified against the released v0.22.1 CLI.
TYPED_DECL_DB = "typed-decl-db"
TYPED_DECL_TABLE = "T"
TYPED_DECL_SCHEMA = (
    "CREATE NODE TABLE T(id INT64, d DECIMAL(18, 3), d38 DECIMAL(38, 10), l INT64[], "
    "a STRING[3], s STRUCT(a INT64, b STRING), m MAP(STRING, INT64), "
    "u UNION(x INT64, y STRING), n STRUCT(a INT64[])[], PRIMARY KEY(id))")
TYPED_DECL_ROWS = [
    "CREATE (:T {id: 1, d: CAST(1.5 AS DECIMAL(18, 3)), d38: CAST(2.25 AS DECIMAL(38, 10)), "
    "l: [1, 2, 3], a: CAST(['x', 'y', 'z'] AS STRING[3]), s: {a: 7, b: 'seven'}, "
    "m: map(['k'], [1]), u: union_value(x := 5), n: [{a: [1, 2]}]})",
    "CREATE (:T {id: 2, d: CAST(-0.125 AS DECIMAL(18, 3)), d38: CAST(0 AS DECIMAL(38, 10)), "
    "l: [], a: CAST(['p', 'q', 'r'] AS STRING[3]), s: {a: 8, b: 'eight'}, "
    "m: map(['a', 'b'], [2, 3]), u: union_value(y := 'why'), n: []})",
    "CREATE (:T {id: 3})",
]


def build_typed_decl_db(binary: Path, db_path: Path, history_dir: Path) -> None:
    build_database(binary, db_path, history_dir, [
        [TYPED_DECL_SCHEMA + ";"],
        [row + ";" for row in TYPED_DECL_ROWS],
    ])


# The binder schemas other than the benchmark one, each a schema-only database with one node
# table T and no rows; binder corpus entries with `schema: <name>` bind against its catalog.
# Manifest section -> (database, statements, description).
INT_WIDTHS_DB = "int-widths-schema-only-db"
FLOAT_TYPES_DB = "float-types-schema-only-db"
EXACT_TYPES_DB = "exact-types-schema-only-db"
TEMPORAL_TYPES_DB = "temporal-types-schema-only-db"
INTERVAL_TYPES_DB = "interval-types-schema-only-db"
BINDER_SCHEMA_TABLE = "T"
BINDER_SCHEMA_DBS = {
    "integerWidths": (INT_WIDTHS_DB, INT_WIDTHS_SCHEMA,
                      "the integer-width binder schema: one node table T with a SERIAL "
                      "primary key and a property of every integer type, with no rows"),
    "floatTypes": (FLOAT_TYPES_DB, FLOAT_TYPES_SCHEMA,
                   "the floating-type binder schema: one node table T with a SERIAL primary "
                   "key, FLOAT and DOUBLE properties and integer properties, with no rows"),
    "exactTypes": (EXACT_TYPES_DB, EXACT_TYPES_SCHEMA,
                   "the exact-numeric binder schema: one node table T with a SERIAL primary "
                   "key, DECIMAL properties of every physical width, INT128, UINT128, integer "
                   "and DOUBLE properties, with no rows"),
    "temporalTypes": (TEMPORAL_TYPES_DB, TEMPORAL_TYPES_SCHEMA,
                      "the temporal binder schema: one node table T with a SERIAL primary key, "
                      "a DATE property, a property of every timestamp type (one declared as "
                      "TIMESTAMP_S), and INT64 and STRING properties, with no rows"),
    "intervalTypes": (INTERVAL_TYPES_DB, INTERVAL_TYPES_SCHEMA,
                      "the interval binder schema: one node table T with a SERIAL primary key, "
                      "INTERVAL properties at the top level and in every nested shape, DATE, "
                      "every timestamp type, and INT64 and STRING properties, with no rows"),
}


def build_binder_schema_db(section: str, binary: Path, db_path: Path, history_dir: Path) -> None:
    build_database(binary, db_path, history_dir, [list(BINDER_SCHEMA_DBS[section][1])])


# One LIST-partitioned node table: the first insert's partition creation leaves the initial
# unkeyed child L_p0, and each distinct cluster value gets its own keyed child (L_p1 for 100,
# L_p2 for 200); verified against the released v0.22.1 CLI and
# test/test_files/ddl/partitioned.test (PartitionedListDynamic) at the tag.
PARTITION_DB = "partition-list-db"
PARTITION_PARENT = "L"
PARTITION_SCHEMA = ("CREATE NODE TABLE L(id INT64, cluster INT64, PRIMARY KEY(id)) "
                    "PARTITION BY LIST (cluster)")
PARTITION_ROWS = ["CREATE (:L {id: 1, cluster: 100})", "CREATE (:L {id: 2, cluster: 200})",
                  "CREATE (:L {id: 3, cluster: 100})"]
PARTITION_SIDECAR = r"\.L_p\d+"
PARTITION_METHOD_NAMES = {0: "HASH", 1: "RANGE", 2: "LIST"}


def build_partition_db(binary: Path, db_path: Path, history_dir: Path) -> None:
    build_database(binary, db_path, history_dir, [
        [PARTITION_SCHEMA + ";"],
        [row + ";" for row in PARTITION_ROWS],
    ], sidecar_pattern=PARTITION_SIDECAR)


def partition_facts(cat_bin: bytes) -> dict:
    """Parent partitioning and every child's v49 partition-child fields, by the decoder."""
    catalog, _, _ = read_catalog(cat_bin, 0, len(cat_bin) // PAGE_SIZE)
    parent = None
    children = []
    for tag, name, oid, _hp, payload in catalog["tables"][1]:
        if tag != "NODE_TABLE_ENTRY":
            continue
        if "partition" in payload:
            mth, column, column_id, nparts, kids, lkeys = payload["partition"]
            parent = {"name": name, "oid": oid, "storageFormat": payload["storageFormat"],
                      "method": mth, "methodName": PARTITION_METHOD_NAMES.get(mth),
                      "columnName": column, "columnID": column_id, "numPartitions": nparts,
                      "childTableIDs": kids,
                      "listPartitionKeys": [{"keyHex": k.hex(), "tableID": t}
                                            for k, t in lkeys]}
        if "partitionChild" in payload:
            parent_id, index, key = payload["partitionChild"]
            child = {"name": name, "oid": oid, "parentTableID": parent_id,
                     "partitionIndex": index, "storage": payload["storage"],
                     "storageFormat": payload["storageFormat"],
                     "listPartitionKeyHex": key.hex(), "keyed": len(key) > 0}
            if len(key) == 8:
                child["listPartitionKeyInt64"] = struct.unpack("<q", key)[0]
            children.append(child)
    if parent is None:
        die(f"{PARTITION_DB}: no partitioned parent table decoded")
    children.sort(key=lambda c: c["partitionIndex"])
    key_map = {k["tableID"]: k["keyHex"] for k in parent["listPartitionKeys"]}
    consistent = (sorted(c["oid"] for c in children) == sorted(parent["childTableIDs"])
                  and all(c["parentTableID"] == parent["oid"] for c in children)
                  and all(key_map.get(c["oid"], "") == c["listPartitionKeyHex"]
                          for c in children)
                  and len(key_map) == sum(1 for c in children if c["keyed"]))
    return {"parent": parent, "children": children,
            "childKeysEqualParentMap": consistent,
            "keyedChildren": sum(1 for c in children if c["keyed"]),
            "unkeyedChildren": sum(1 for c in children if not c["keyed"])}


def parse_cluster_csv(text: str) -> list:
    import csv
    import io
    rows = list(csv.reader(io.StringIO(text)))
    if not rows or rows[0] != ["n.id", "n.cluster"]:
        die(f"unexpected partition child CSV header: {rows[:1]}")
    return [[int(row[0]), int(row[1])] for row in rows[1:] if row]


def partition_record(binary: Path, db_path: Path, history_dir: Path, files: dict) -> dict:
    """Ships partition-list-db's sections, the per-child native row captures, and the
    decoded partition-child keys, cross-checked against the oracle's row placement."""
    db_bytes = db_path.read_bytes()
    header = parse_db_header(db_bytes, PARTITION_DB)
    cat_bin = section_slice(db_bytes, header["catalogStart"], header["catalogNumPages"])
    met_bin = section_slice(db_bytes, header["metadataStart"], header["metadataNumPages"])
    write_file(f"{PARTITION_DB}/catalog.bin", cat_bin, files)
    write_file(f"{PARTITION_DB}/metadata.bin", met_bin, files)
    read_metadata(met_bin, 0, len(met_bin) // PAGE_SIZE)
    facts = partition_facts(cat_bin)
    captures = []
    for child in facts["children"]:
        statement = f"MATCH (n:{child['name']}) RETURN n.id, n.cluster ORDER BY n.id;"
        try:
            r = subprocess.run(
                [str(binary), str(db_path), "-p", str(history_dir), "-m", "csv", "-s", "-b", "-r"],
                input=statement + "\n:quit\n", capture_output=True, text=True, timeout=180)
        except subprocess.TimeoutExpired:
            die(f"{PARTITION_DB}: capture of {child['name']} timed out")
        if r.returncode != 0:
            die(f"{PARTITION_DB}: capture of {child['name']} failed rc={r.returncode}: "
                f"{r.stderr[:400]}")
        rel = f"{PARTITION_DB}/native-rows-{child['name']}.csv"
        write_file(rel, r.stdout.encode(), files)
        rows = parse_cluster_csv(r.stdout)
        clusters = sorted({row[1] for row in rows})
        if child["keyed"] and clusters != [child.get("listPartitionKeyInt64")]:
            die(f"{child['name']}: key {child['listPartitionKeyHex']} disagrees with the "
                f"native rows {rows}")
        if not child["keyed"] and rows:
            die(f"{child['name']}: the unkeyed initial partition holds rows {rows}")
        captures.append({"child": child["name"], "statement": statement,
                         "cliFlags": ["-m", "csv", "-s", "-b", "-r"], "file": rel,
                         "rows": rows})
    assert_clean_close(db_path, PARTITION_SIDECAR)
    if not facts["childKeysEqualParentMap"] or facts["keyedChildren"] < 1 \
            or facts["unkeyedChildren"] < 1:
        die(f"{PARTITION_DB}: partition facts lack a keyed and an unkeyed child: {facts}")
    sidecars = sorted(p for p in db_path.parent.glob(db_path.name + ".*"))
    return {
        "database": PARTITION_DB,
        "description": "one LIST-partitioned node table L(id, cluster) with three rows; the "
                       "catalog carries the parent, the initial unkeyed child L_p0, and keyed "
                       "children for cluster 100 and 200",
        "statements": [PARTITION_SCHEMA + ";"] + [row + ";" for row in PARTITION_ROWS],
        "header": header,
        "dbFile": {"size": len(db_bytes), "sha256": sha256_bytes(db_bytes)},
        "walOrShadowFiles": [],
        "partitionChildDataFiles": [
            {"name": p.name.replace(db_path.name, "<db>", 1), "size": p.stat().st_size,
             "sha256": sha256_bytes(p.read_bytes())} for p in sidecars],
        "partitionChildDataFilesNote": "each partition child owns its own data file "
                                       "<db>.<child> (partition_storage_registry.cpp "
                                       "getChildPath at v0.22.1); these files are not shipped",
        "listPartitionKeyEncoding": "INT64 keys encode as the 8 little-endian bytes of the "
                                    "value (processor/partition_routing.cpp "
                                    "encodeListPartitionKey at v0.22.1)",
        "decoded": facts,
        "nativeRows": captures,
    }


def native_type_name(t) -> str:
    """Native LogicalType::toString over the reference decoder's type tuple."""
    name, _physical, _category, extra = t
    if extra is None:
        return name
    kind = extra[0]
    if kind == "DECIMAL":
        return f"DECIMAL({extra[1]}, {extra[2]})"
    if kind == "LIST":
        if name == "MAP":
            fields = extra[1][3][1]
            return f"MAP({native_type_name(fields[0][1])}, {native_type_name(fields[1][1])})"
        return native_type_name(extra[1]) + "[]"
    if kind == "ARRAY":
        return f"{native_type_name(extra[1])}[{extra[2]}]"
    if kind == "STRUCT":
        fields = extra[1]
        if name == "UNION":
            fields = fields[1:]
        return name + "(" + ", ".join(f"{f} {native_type_name(ft)}" for f, ft in fields) + ")"
    die(f"no native name for extra type info {kind}")


def decoded_type_names(cat_bin: bytes, table: str) -> dict:
    """Property name -> native type name of one node table, by the reference decoder."""
    catalog, _, _ = read_catalog(cat_bin, 0, len(cat_bin) // PAGE_SIZE)
    for tag, name, _oid, _hp, payload in catalog["tables"][1]:
        if tag == "NODE_TABLE_ENTRY" and name == table:
            defs = payload["props"][2]
            return {d[0]: native_type_name(d[1]) for _, d in sorted(defs.items())}
    die(f"node table {table} missing from the catalog")


def parse_type_names_csv(text: str) -> dict:
    """The `name,type` CSV the CLI prints for `CALL table_info(...) RETURN name, type`."""
    import csv
    import io
    rows = list(csv.reader(io.StringIO(text)))
    if not rows or rows[0] != ["name", "type"]:
        die(f"unexpected table_info CSV header: {rows[:1]}")
    return {row[0]: row[1] for row in rows[1:] if row}


def capture_type_names(binary: Path, db_path: Path, history_dir: Path, files: dict,
                       database: str = TYPED_DECL_DB, table: str = TYPED_DECL_TABLE) -> dict:
    """Runs table_info read-only in CSV mode without stats or progress output."""
    statement = f"CALL table_info('{table}') RETURN name, type;"
    try:
        r = subprocess.run(
            [str(binary), str(db_path), "-p", str(history_dir), "-m", "csv", "-s", "-b", "-r"],
            input=statement + "\n:quit\n",
            capture_output=True, text=True, timeout=180)
    except subprocess.TimeoutExpired:
        die(f"{db_path.name}: table_info capture timed out")
    if r.returncode != 0:
        die(f"{db_path.name}: table_info capture failed rc={r.returncode}: {r.stderr[:400]}")
    rel = f"{database}/native-table-info-{table}.csv"
    write_file(rel, r.stdout.encode(), files)
    return {"statement": statement,
            "cliFlags": ["-m", "csv", "-s", "-b", "-r"],
            "exitCode": r.returncode, "file": rel,
            "names": parse_type_names_csv(r.stdout)}


# ---------------------------------------------------------------------------
# Native oracle captures
# ---------------------------------------------------------------------------

def capture_native(binary: Path, db_path: Path, history_dir: Path,
                   label: str, statements: str) -> dict:
    rc, out = run_lbug(binary, db_path, statements, history_dir, timeout=180)
    if rc is None:
        die(f"{db_path.name}: native capture {label} timed out")
    raw_rel = f"{db_path.name}/{label}.raw.txt"
    norm_rel = f"{db_path.name}/{label}.txt"
    (FIXTURE_ROOT / raw_rel).write_text(out)
    (FIXTURE_ROOT / norm_rel).write_text(normalize_output(out, db_path))
    return {"statement": statements.replace("\n:quit\n", "").strip(),
            "exitCode": rc, "rawFile": raw_rel, "normalizedFile": norm_rel}


# ---------------------------------------------------------------------------
# Fixture extraction and expected-fact computation
# ---------------------------------------------------------------------------

MULTIPLICITY_NAMES = {0: "MANY", 1: "ONE"}
DIRECTION_NAMES = {0: "FWD", 1: "BWD", 2: "BOTH"}


def parse_db_header(db_bytes: bytes, name: str) -> dict:
    sv, (cs, cn), (ms, mn), hfv, npages = read_header(db_bytes)
    if sv != STORAGE_VERSION:
        die(f"{name}: storage version {sv}, expected {STORAGE_VERSION}")
    pages = len(db_bytes) // PAGE_SIZE
    if len(db_bytes) % PAGE_SIZE != 0:
        die(f"{name}: file size {len(db_bytes)} is not a multiple of {PAGE_SIZE}")
    # dataFileNumPages bounds the valid page range; a file may keep stale pages
    # beyond it after multi-session checkpoints (observed: 396-page file with a
    # 386-page header after a catalog-only fourth session).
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
            "databaseId": db_bytes[28:44].hex(), "headerFormatVersion": hfv,
            "dataFileNumPages": npages, "fileSize": len(db_bytes),
            "filePages": pages, "trailingStalePages": pages - npages,
            "dataFileNumPagesField": "u32 at offset 45; page-zero bytes 49+ are stale "
                                     "uninitialized bytes and must not be decoded"}


def section_slice(db_bytes: bytes, start: int, num: int) -> bytes:
    return db_bytes[start * PAGE_SIZE:(start + num) * PAGE_SIZE]


def trailing_non_zero(pad: bytes) -> int:
    return sum(1 for b in pad if b != 0)


def catalog_sets_summary(catalog: dict) -> dict:
    out = {}
    for sname in SET_ORDER:
        next_oid, entries = catalog[sname]
        kinds = {}
        for e in entries:
            kinds[e[0]] = kinds.get(e[0], 0) + 1
        # nextOID is a u64 and can exceed 2^53 (internal sets carry 2^63); record
        # it as a string so JSON consumers cannot lose precision.
        out[sname] = {"nextOID": str(next_oid), "entryCount": len(entries), "entryKinds": kinds}
    return out


def tables_summary(catalog: dict) -> list:
    rows = []
    for tag, name, oid, hp, payload in catalog["tables"][1]:
        nc, npd, defs, cols = payload["props"]
        row = {"name": name, "kind": "NODE" if tag == "NODE_TABLE_ENTRY" else "REL",
               "oid": oid, "nextColumnID": nc, "nextPropertyID": npd,
               "properties": [{"id": k, "name": d[0], "logicalType": d[1][0],
                               "physicalType": d[1][1]} for k, d in sorted(defs.items())]}
        if tag == "NODE_TABLE_ENTRY":
            row["primaryKey"] = payload["pk"]
        else:
            sm, dm, sd, st, hs, infos, sfmt, csb, cep = payload["rel"]
            row["relGroup"] = {"srcMultiplicity": sm, "srcMultiplicityName": MULTIPLICITY_NAMES[sm],
                               "dstMultiplicity": dm, "dstMultiplicityName": MULTIPLICITY_NAMES[dm],
                               "storageDirection": sd, "storageDirectionName": DIRECTION_NAMES[sd],
                               "storage": st, "hasScanFunction": hs, "storageFormat": sfmt,
                               "innerInfos": [{"srcTableID": s, "dstTableID": d, "oid": o,
                                               "srcMultiplicity": s2, "dstMultiplicity": d2}
                                              for s, d, o, s2, d2 in infos]}
        rows.append(row)
    rows.sort(key=lambda r: r["name"])
    return rows


def double_bits_hex(raw8: bytes) -> str:
    """IEEE-754 bit pattern of a little-endian f64 as 16 hex digits, most significant first
    (the value of Double.doubleToRawLongBits printed as unsigned hex)."""
    return f"{struct.unpack('<Q', raw8)[0]:016x}"


def column_names_of(payload: dict) -> dict:
    """Column ID -> property name from a table entry's property-to-column mapping."""
    _nc, _npd, defs, cols = payload["props"]
    return {column: defs[pid][0] for pid, column in cols.items() if pid in defs}


def column_stats_summary(column_stats: list, names: dict) -> list:
    rows = []
    for column, (hll, rng) in enumerate(column_stats):
        row = {"column": column, "property": names.get(column), "hasHll": hll is not None,
               "range": None}
        if rng is not None:
            lo, hi = rng
            row["range"] = {"minBits": double_bits_hex(lo), "maxBits": double_bits_hex(hi),
                            "min": struct.unpack("<d", lo)[0],
                            "max": struct.unpack("<d", hi)[0]}
        rows.append(row)
    return rows


def metadata_summary(catalog: dict, tables: dict, rels: list, page_manager: list) -> dict:
    node_name = {e[2]: e[1] for e in catalog["tables"][1] if e[0] == "NODE_TABLE_ENTRY"}
    node_columns = {e[2]: column_names_of(e[4]) for e in catalog["tables"][1]
                    if e[0] == "NODE_TABLE_ENTRY"}
    inner_columns = {}
    for e in catalog["tables"][1]:
        if e[0] == "REL_GROUP_ENTRY":
            for _s, _d, o, _s2, _d2 in e[4]["rel"][5]:
                inner_columns[o] = column_names_of(e[4])
    group_name = {e[2]: e[1] for e in catalog["tables"][1] if e[0] == "REL_GROUP_ENTRY"}
    inner_to_group = {}
    for e in catalog["tables"][1]:
        if e[0] == "REL_GROUP_ENTRY" and e[4]["rel"][4] is not None:
            for s, d, o, s2, d2 in e[4]["rel"][5]:
                inner_to_group[o] = e[1]
    node_rows = []
    for tid in sorted(tables):
        groups, stats, idxs = tables[tid]
        node_rows.append({"tableID": tid, "name": node_name.get(tid),
                          "numNodeGroups": len(groups), "cardinality": stats[0],
                          "columnStats": column_stats_summary(stats[1],
                                                              node_columns.get(tid, {})),
                          "indexInfos": [{"name": i[0], "type": i[1], "tableID": i[2],
                                          "columnIDs": i[3], "keyDataTypes": i[4],
                                          "isPrimary": i[5], "isBuiltin": i[6],
                                          "storageInfoSize": i[7]} for i in idxs]})
    rel_rows = []
    for gid, inners in sorted(rels):
        rows = []
        for (s, d, o, sm, dm), nextoff, fwd, bwd in inners:
            rows.append({"srcTableID": s, "srcTableName": node_name.get(s),
                         "dstTableID": d, "dstTableName": node_name.get(d),
                         "oid": o, "innerTableName": inner_to_group.get(o),
                         "srcMultiplicity": sm, "dstMultiplicity": dm,
                         "nextRelOffset": nextoff,
                         "fwdNumNodeGroups": fwd[0], "bwdNumNodeGroups": bwd[0],
                         "fwdCardinality": fwd[2][0], "bwdCardinality": bwd[2][0],
                         "fwdColumnStats": column_stats_summary(fwd[2][1],
                                                                inner_columns.get(o, {})),
                         "bwdColumnStats": column_stats_summary(bwd[2][1],
                                                                inner_columns.get(o, {}))})
        rel_rows.append({"groupID": gid, "name": group_name.get(gid), "innerTables": rows})
    return {"numNodeTables": len(tables), "numRelGroups": len(rels),
            "nodeTables": node_rows, "relGroups": rel_rows, "pageManager": page_manager}


def decode_section(section: str, bin_bytes: bytes):
    """Decode a shipped section; returns (ok, error-string-or-None)."""
    num_pages = len(bin_bytes) // PAGE_SIZE
    try:
        if section == "catalog":
            read_catalog(bin_bytes, 0, num_pages)
        else:
            read_metadata(bin_bytes, 0, num_pages)
        return True, None
    except (AssertionError, UnicodeDecodeError, IndexError, struct.error) as e:
        return False, f"{type(e).__name__}: {e}"


def decode_catalog_entry_error(bin_bytes: bytes):
    return decode_section("catalog", bin_bytes)


def compute_expected(shipped: dict) -> dict:
    """Recompute every offline-verifiable fact from the shipped section bytes.

    `shipped` maps db name -> {"catalog": bytes, "metadata": bytes}. This runs at
    generation time (fresh decodes) and again in --check (bytes re-read from
    disk); the manifest stores the generation-time result and --check requires
    an exact match against the recomputation.
    """
    expected = {"catalogSets": {}, "sectionFacts": {}, "metadata": {}, "indexes": {},
                "negatives": {}}
    per_db_catalog = {}
    per_db_metadata = {}
    for name in DB_NAMES:
        cat_bin = shipped[name]["catalog"]
        met_bin = shipped[name]["metadata"]
        catalog, consumed_c, pad_c = read_catalog(cat_bin, 0, len(cat_bin) // PAGE_SIZE)
        tables, rels, pm, consumed_m, pad_m = read_metadata(met_bin, 0, len(met_bin) // PAGE_SIZE)
        per_db_catalog[name] = catalog
        per_db_metadata[name] = (tables, rels, pm)
        expected["catalogSets"][name] = catalog_sets_summary(catalog)
        expected["sectionFacts"][name] = {
            "catalog": {"consumedBytes": consumed_c, "rangeBytes": len(cat_bin),
                        "trailingNonZeroBytes": trailing_non_zero(pad_c)},
            "metadata": {"consumedBytes": consumed_m, "rangeBytes": len(met_bin),
                         "trailingNonZeroBytes": trailing_non_zero(pad_m)}}
        expected["metadata"][name] = metadata_summary(catalog, tables, rels, pm)
        expected["indexes"][name] = [
            {"entryName": e[1], "payload": {"type": e[4]["index"][0], "tableID": e[4]["index"][1],
                                            "indexName": e[4]["index"][2],
                                            "propertyIDs": e[4]["index"][3],
                                            "auxBufferSize": e[4]["index"][4]}}
            for e in catalog["indexes"][1]]

    bench_catalog = per_db_catalog["bench-db"]
    expected["tables"] = tables_summary(bench_catalog)
    expected["nodeTableCount"] = sum(1 for t in expected["tables"] if t["kind"] == "NODE")
    expected["relGroupCount"] = sum(1 for t in expected["tables"] if t["kind"] == "REL")
    expected["types"] = [{"name": e[1], "oid": e[2], "logicalType": e[4]["type"][0]}
                         for e in bench_catalog["types"][1]]
    expected["graphs"] = sorted([{"name": e[1], "oid": e[2]} for e in bench_catalog["graphs"][1]],
                                key=lambda g: g["oid"])
    for name, catalog in per_db_catalog.items():
        want = tables_summary(catalog)
        if want != expected["tables"]:
            die(f"{name}: table summary differs from bench-db")

    expected["coverage"] = coverage_details(per_db_catalog, per_db_metadata, shipped,
                                            expected["sectionFacts"])
    bench_node_ids = {e[2] for e in bench_catalog["tables"][1] if e[0] == "NODE_TABLE_ENTRY"}
    expected["negatives"] = negatives_decoder_payloads(shipped, bench_node_ids)
    return expected


def coverage_details(per_db_catalog: dict, per_db_metadata: dict, shipped: dict,
                     section_facts: dict) -> dict:
    catalog = per_db_catalog["bench-db"]
    tables, rels, pm = per_db_metadata["bench-db"]
    summary = tables_summary(catalog)
    node_name = {t["oid"]: t["name"] for t in summary if t["kind"] == "NODE"}
    rel_by_inner = {}
    rel_by_gid = {}
    for t in summary:
        if t["kind"] == "REL":
            rel_by_gid[t["oid"]] = t
            for info in t["relGroup"]["innerInfos"]:
                rel_by_inner[info["oid"]] = t["name"]

    kinds = {}
    for name, catalog2 in per_db_catalog.items():
        for sname in SET_ORDER:
            for e in catalog2[sname][1]:
                kinds[e[0]] = kinds.get(e[0], 0) + 1

    logical_types = sorted({p["logicalType"] for t in summary for p in t["properties"]})
    mult_shapes = sorted([[t["relGroup"]["srcMultiplicity"], t["relGroup"]["dstMultiplicity"]]
                          for t in summary if t["kind"] == "REL"])
    directions = sorted({t["relGroup"]["storageDirection"] for t in summary if t["kind"] == "REL"})
    internal = {s: {"nextOID": str(per_db_catalog["bench-db"][s][0]),
                    "entryCount": len(per_db_catalog["bench-db"][s][1])}
                for s in ("internalTables", "internalSequences", "internalFunctions")}

    meta = metadata_summary(catalog, tables, rels, pm)
    node_meta = {m["name"]: m for m in meta["nodeTables"]}
    rel_meta = {m["name"]: m for m in meta["relGroups"]}

    pk_ok = all(len(m["indexInfos"]) == 1 and m["indexInfos"][0]["name"] == "_PK"
                and m["indexInfos"][0]["type"] == "HASH" and m["indexInfos"][0]["isPrimary"]
                and m["indexInfos"][0]["isBuiltin"] and m["indexInfos"][0]["storageInfoSize"] == 8
                and m["indexInfos"][0]["columnIDs"] == [0]
                for m in meta["nodeTables"])
    idx_db_meta = metadata_summary(*decode_all(per_db_catalog, "bench-index-db", per_db_metadata, shipped))
    idx_meta = {m["name"]: m for m in idx_db_meta["nodeTables"]}
    idx_meta_same = all(idx_meta[m["name"]]["indexInfos"] == m["indexInfos"] for m in meta["nodeTables"])

    node_backing = {name: {"numNodeGroups": node_meta[name]["numNodeGroups"],
                           "cardinality": node_meta[name]["cardinality"]}
                    for name in sorted(EXPECTED_NODE_CARDINALITY)}
    rel_backing = {}
    for name in sorted(EXPECTED_REL_COUNTS):
        m = rel_meta[name]
        inner = m["innerTables"][0]
        rel_backing[name] = {"nextRelOffset": inner["nextRelOffset"],
                             "fwdNumNodeGroups": inner["fwdNumNodeGroups"],
                             "bwdNumNodeGroups": inner["bwdNumNodeGroups"],
                             "fwdCardinality": inner["fwdCardinality"],
                             "bwdCardinality": inner["bwdCardinality"]}

    return {
        "counts": {"nodeTables": len([t for t in summary if t["kind"] == "NODE"]),
                   "relGroups": len([t for t in summary if t["kind"] == "REL"]),
                   "graphs": len(catalog["graphs"][1]),
                   "typeEntries": len(catalog["types"][1])},
        "entryKindsSeen": dict(sorted(kinds.items())),
        "propertyLogicalTypes": logical_types,
        "relMultiplicityShapes": mult_shapes,
        "relStorageDirections": directions,
        "internalSets": internal,
        "sequenceAndMacro": {
            name: {"sequences": len(per_db_catalog[name]["sequences"][1]),
                   "macros": len(per_db_catalog[name]["macros"][1])}
            for name in sorted(per_db_catalog)},
        "functionsSet": {"nextOID": str(catalog["functions"][0]),
                         "entryCount": len(catalog["functions"][1])},
        "builtinPrimaryKeyIndexes": {
            "everyNodeTableHasExactlyOneBuiltinPkIndexInfo": pk_ok,
            "sample": meta["nodeTables"][0]["indexInfos"][0]},
        "explicitIndex": {
            "createdBy": INDEX_STATEMENT + ";",
            "catalogIndexEntry": "bench-index-db indexes set: "
                                 + json.dumps(per_db_catalog["bench-index-db"]["indexes"][1][0][1]),
            "metadataEffect": "none: node tables keep only the builtin _PK IndexInfo",
            "metadataIndexInfosUnchanged": idx_meta_same},
        "dataBackedMetadata": {
            "nodeTables": node_backing,
            "relGroups": rel_backing,
            "matchesSeededRows": (
                node_backing == {n: {"numNodeGroups": 1, "cardinality": c}
                                 for n, c in sorted(EXPECTED_NODE_CARDINALITY.items())}
                and all(rel_backing[n]["nextRelOffset"] == c for n, c in EXPECTED_REL_COUNTS.items())),
            "directionStatsCardinalityZero": all(
                v["fwdCardinality"] == 0 and v["bwdCardinality"] == 0 for v in rel_backing.values())},
        "graphMirror": sorted([{"name": e[1], "oid": e[2]} for e in catalog["graphs"][1]],
                              key=lambda g: g["oid"]) == sorted(
            [{"name": t["name"], "oid": t["oid"]} for t in summary if t["kind"] == "NODE"],
            key=lambda g: g["oid"]),
        "columnRanges": column_ranges_detail(catalog, meta),
        "listPartitionChildren": list_partition_detail(shipped[PARTITION_DB]["catalog"]),
        "sectionFacts": section_facts,
        "negativeCases": sorted(NEGATIVE_IDS),
    }


RANGE_LOGICAL_TYPES = ("INT64", "DATE", "TIMESTAMP")


def seeded_range_value(logical_type: str, text: str) -> float:
    """The double native ColumnStats::updateMinMax stores for one seeded CSV value
    (column_stats.cpp at v0.22.1): INT64 widened, DATE as days since the epoch, TIMESTAMP as
    microseconds since the epoch."""
    if logical_type == "INT64":
        return float(int(text))
    if logical_type == "DATE":
        return float(date.fromisoformat(text).toordinal() - date(1970, 1, 1).toordinal())
    if logical_type == "TIMESTAMP":
        day, clock = text.split(" ")
        hours, minutes, seconds = (int(x) for x in clock.split(":"))
        days = date.fromisoformat(day).toordinal() - date(1970, 1, 1).toordinal()
        return float(((days * 24 + hours) * 60 + minutes) * 60 + seconds) * 1_000_000
    raise AssertionError(f"no seeded range for {logical_type}")


def column_ranges_detail(catalog: dict, meta: dict) -> dict:
    """bench-db node-table column ranges against the seeded CSV rows: INT64, DATE, and
    TIMESTAMP columns carry [min, max] of the seeded values, every other column none."""
    by_name = {e[1]: e for e in catalog["tables"][1] if e[0] == "NODE_TABLE_ENTRY"}
    agree = True
    others_without_range = True
    person = []
    for table in meta["nodeTables"]:
        entry_ = by_name[table["name"]]
        _nc, _npd, defs, cols = entry_[4]["props"]
        rows = [row.split(",") for row in NODE_ROWS[table["name"]]]
        for stat in table["columnStats"]:
            pid = [p for p, c in cols.items() if c == stat["column"]][0]
            logical = defs[pid][1][0]
            if logical not in RANGE_LOGICAL_TYPES:
                others_without_range &= stat["range"] is None
                continue
            values = [seeded_range_value(logical, row[pid]) for row in rows if row[pid]]
            want = (min(values), max(values)) if values else None
            got = None if stat["range"] is None else (stat["range"]["min"], stat["range"]["max"])
            agree &= want == got
            if table["name"] == "Person":
                person.append({"property": stat["property"], "logicalType": logical,
                               "minBits": stat["range"] and stat["range"]["minBits"],
                               "maxBits": stat["range"] and stat["range"]["maxBits"]})
    rel_with_range = sum(1 for g in meta["relGroups"] for inner in g["innerTables"]
                         for key in ("fwdColumnStats", "bwdColumnStats")
                         for stat in inner[key] if stat["range"] is not None)
    return {"personRanges": person, "seededRowsAgree": agree,
            "nonRangeTypesWithoutRange": others_without_range,
            "relDirectionColumnsWithRange": rel_with_range}


def list_partition_detail(cat_bin: bytes) -> dict:
    facts = partition_facts(cat_bin)
    return {"database": PARTITION_DB,
            "children": [{"name": c["name"], "partitionIndex": c["partitionIndex"],
                          "listPartitionKeyHex": c["listPartitionKeyHex"]}
                         for c in facts["children"]],
            "keyedChildren": facts["keyedChildren"],
            "unkeyedChildren": facts["unkeyedChildren"],
            "childKeysEqualParentMap": facts["childKeysEqualParentMap"]}


def decode_all(per_db_catalog, name, per_db_metadata, shipped):
    """Re-decode shipped bytes for one db (helper for coverage comparisons)."""
    cat_bin = shipped[name]["catalog"]
    met_bin = shipped[name]["metadata"]
    catalog, _, _ = read_catalog(cat_bin, 0, len(cat_bin) // PAGE_SIZE)
    tables, rels, pm, _, _ = read_metadata(met_bin, 0, len(met_bin) // PAGE_SIZE)
    return catalog, tables, rels, pm


# ---------------------------------------------------------------------------
# Negative fixtures (byte mutations of the bench-db sections)
# ---------------------------------------------------------------------------

NEGATIVE_IDS = sorted([
    "unknown-entry-tag-99",
    "never-serialized-tag-21",
    "dummy-tag-100",
    "truncated-entry-count",
    "trailing-bytes-before-consumed-end",
    "corrupt-rel-src-table-id",
    "property-type-mismatch-string-physical",
    "duplicate-table-name",
    "rename-probe-person-firstname",
    "rename-probe-tag-name",
    "rename-probe-person-browserused",
    "storage-format-code-3",
    "column-range-flag-2",
    "column-range-inverted",
])

# Negatives that mutate the metadata section; every other negative mutates the catalog.
METADATA_NEGATIVES = ("corrupt-rel-src-table-id", "column-range-flag-2", "column-range-inverted")

DB_NAMES = ("bench-db", "bench-schema-only-db", "bench-index-db")

# Minimum coverage the shipped fixtures must demonstrate. Manifest assembly and
# --check both fail when the coverage claims fall short of any of these minimums;
# drift detection alone would pass a regeneration that silently loses coverage,
# because the manifest and the recomputation would agree on the loss.
REQUIRED_COVERAGE = {
    "counts": {"nodeTables": 8, "relGroups": 23, "graphs": 8, "typeEntries": 1},
    "entryKindsSeen": ("NODE_TABLE_ENTRY", "REL_GROUP_ENTRY", "SCALAR_MACRO_ENTRY",
                       "SEQUENCE_ENTRY", "TYPE_ENTRY", "INDEX_ENTRY", "GRAPH_ENTRY"),
    "propertyLogicalTypes": ("INT64", "STRING", "DATE", "TIMESTAMP", "INTERNAL_ID"),
    "relStorageDirections": [2],  # BOTH
    "negativeCases": NEGATIVE_IDS,
    "personRangeTypes": ("INT64", "DATE"),
    "internalSets": {"internalTables": {"nextOID": str(INTERNAL_CATALOG_SET_START_OID),
                                        "entryCount": 0},
                     "internalSequences": {"nextOID": str(INTERNAL_CATALOG_SET_START_OID),
                                           "entryCount": 0},
                     "internalFunctions": {"nextOID": str(INTERNAL_CATALOG_SET_START_OID),
                                           "entryCount": 0}},
}


def required_coverage_gaps(claims: list) -> list[str]:
    """Every REQUIRED_COVERAGE minimum the given coverage claims fall short of."""
    detail = {c["id"]: c["detail"] for c in claims}
    gaps = []
    for key, minimum in REQUIRED_COVERAGE["counts"].items():
        if detail["counts"].get(key, 0) < minimum:
            gaps.append(f"counts.{key} = {detail['counts'].get(key)!r}, requires >= {minimum}")
    for kind in REQUIRED_COVERAGE["entryKindsSeen"]:
        if detail["entryKindsSeen"].get(kind, 0) < 1:
            gaps.append(f"entryKindsSeen is missing {kind}")
    for logical_type in REQUIRED_COVERAGE["propertyLogicalTypes"]:
        if logical_type not in detail["propertyLogicalTypes"]:
            gaps.append(f"propertyLogicalTypes is missing {logical_type}")
    for direction in REQUIRED_COVERAGE["relStorageDirections"]:
        if direction not in detail["relStorageDirections"]:
            gaps.append(f"relStorageDirections is missing {direction} (BOTH)")
    for neg_id in REQUIRED_COVERAGE["negativeCases"]:
        if neg_id not in detail["negativeCases"]:
            gaps.append(f"negativeCases is missing {neg_id}")
    part = detail["listPartitionChildren"]
    if part["keyedChildren"] < 1 or part["unkeyedChildren"] < 1 \
            or not part["childKeysEqualParentMap"]:
        gaps.append(f"listPartitionChildren lacks a keyed and an unkeyed child: {part!r}")
    ranges = detail["columnRanges"]
    if not ranges["seededRowsAgree"] or not ranges["nonRangeTypesWithoutRange"]:
        gaps.append(f"columnRanges disagree with the seeded rows: {ranges!r}")
    for logical_type in REQUIRED_COVERAGE["personRangeTypes"]:
        if not any(r["logicalType"] == logical_type and r["minBits"]
                   for r in ranges["personRanges"]):
            gaps.append(f"columnRanges lacks a Person {logical_type} range")
    for set_name, want in REQUIRED_COVERAGE["internalSets"].items():
        got = detail["internalSets"].get(set_name)
        if got != want:
            gaps.append(f"internalSets.{set_name} = {got!r}, requires {want!r}")
    return gaps


def negatives_decoder_payloads(shipped: dict, node_ids: set) -> dict:
    """Offline-verifiable outcome of feeding every negative fixture to the decoder."""
    payloads = {}
    for neg_id in NEGATIVE_IDS:
        section = "metadata" if neg_id in METADATA_NEGATIVES else "catalog"
        data = shipped["negatives"][neg_id]
        ok, err = decode_section(section, data)
        payload = {"sourceSection": section, "decoderRaises": not ok, "decoderError": err}
        if ok:
            payload["consumerCheck"] = negative_consumer_check(neg_id, section, data, node_ids)
        payloads[neg_id] = payload
    return payloads


def negative_consumer_check(neg_id: str, section: str, data: bytes, node_ids: set) -> dict:
    if section == "catalog":
        catalog, _, _ = read_catalog(data, 0, len(data) // PAGE_SIZE)
        entries = catalog["tables"][1]
    if neg_id == "corrupt-rel-src-table-id":
        tables, rels, pm, _, _ = read_metadata(data, 0, len(data) // PAGE_SIZE)
        referenced = set()
        for gid, inners in rels:
            for (s, d, o, sm, dm), nextoff, fwd, bwd in inners:
                referenced.update((s, d))
        unexpected = sorted(referenced - node_ids)
        if not unexpected:
            raise AssertionError("corrupt-rel-src-table-id mutation was ineffective")
        return {"referencedRelTableIDs": sorted(referenced),
                "unexpectedIDs": unexpected,
                "check": "every inner rel src/dst table id must exist among the "
                         "catalog node table ids"}
    if neg_id == "property-type-mismatch-string-physical":
        for e in entries:
            if e[1] == "Person":
                prop = sorted(e[4]["props"][2].items())[1][1]
                return {"property": "Person.firstName",
                        "decodedLogical": prop[1][0], "decodedPhysical": prop[1][1],
                        "check": "a property whose logical type is STRING must carry "
                                 "physical STRING"}
    if neg_id == "duplicate-table-name":
        names = [e[1] for e in entries]
        dupes = sorted({n for n in names if names.count(n) > 1})
        return {"duplicatedNames": dupes, "entryCount": len(names),
                "distinctNames": len(set(names)),
                "check": "table names within the tables CatalogSet must be unique"}
    if neg_id.startswith("rename-probe-"):
        target = {"rename-probe-person-firstname": ("Person", 1, "FirstName"),
                  "rename-probe-tag-name": ("Tag", 1, "Name"),
                  "rename-probe-person-browserused": ("Person", 7, "BrowserUsed")}[neg_id]
        table, prop_id, new_name = target
        for e in entries:
            if e[1] == table:
                prop = sorted(e[4]["props"][2].items())
                got = [p[1][0] for p in prop if p[0] == prop_id][0]
                return {"table": table, "propertyID": prop_id,
                        "expectedName": new_name, "decodedName": got,
                        "check": f"decode succeeds; property {prop_id} is renamed to {new_name}"}
    raise AssertionError(f"no consumer check for {neg_id}")


def derive_negatives(binary: Path, db_bytes: bytes, header: dict, cat_bin: bytes,
                     met_bin: bytes, twalk: dict, mwalk: dict, catalog: dict,
                     consumed_c: int, history_dir: Path, tmp_dir: Path) -> list:
    """Mutate recorded offsets, ship the mutated sections, and record what the
    reference decoder and the native oracle do with each of them."""
    entries_by_name = {e["name"]: e for e in twalk["entries"]}
    node_ids = {e[2] for e in catalog["tables"][1] if e[0] == "NODE_TABLE_ENTRY"}
    person_id = entries_by_name["Person"]["oid"]
    person_id_stats = walk_metadata_column_stats(met_bin, len(met_bin) // PAGE_SIZE)[person_id][0]
    if not person_id_stats["hasMinMax"] or struct.unpack("<d", person_id_stats["min"])[0] \
            >= struct.unpack("<d", person_id_stats["max"])[0]:
        die(f"Person.ID column statistics carry no strict range: {person_id_stats}")

    def entry(name):
        return entries_by_name[name]

    plan = [
        {"id": "unknown-entry-tag-99", "kind": "negative", "section": "catalog",
         "offset": entry("Person")["tagOffset"], "relativeTo": "sectionStart",
         "original": "00", "replacement": "63",
         "expectedStage": "catalog entry decode: tag dispatch rejects the unknown tag 99 "
                          "before any payload is read",
         "note": "first serialized tables-set entry (Person)"},
        {"id": "never-serialized-tag-21", "kind": "negative", "section": "catalog",
         "offset": entry("Place")["tagOffset"], "relativeTo": "sectionStart",
         "original": "00", "replacement": "15",
         "expectedStage": "catalog entry decode: SCALAR_FUNCTION_ENTRY (21) is never "
                          "serialized by Checkpointer::serializeCatalog; reject",
         "note": "Place table entry tag byte"},
        {"id": "dummy-tag-100", "kind": "negative", "section": "catalog",
         "offset": entry("Organisation")["tagOffset"], "relativeTo": "sectionStart",
         "original": "00", "replacement": "64",
         "expectedStage": "catalog entry decode: DUMMY_ENTRY (100) is UNREACHABLE in "
                          "CatalogEntry::deserialize; reject",
         "note": "Organisation table entry tag byte"},
        {"id": "truncated-entry-count", "kind": "negative", "section": "catalog",
         "offset": twalk["sets"]["tables"]["numEntriesOffset"], "relativeTo": "sectionStart",
         "original": None, "replacement": None,
         "expectedStage": "catalog set decode: the inflated numEntries walks past the real "
                          "entries into misaligned/stale bytes and fails there",
         "note": "tables set numEntries u64 31 -> 31 + 0x1000"},
        {"id": "trailing-bytes-before-consumed-end", "kind": "negative", "section": "catalog",
         "offset": consumed_c - 4, "relativeTo": "sectionConsumedEnd",
         "original": None, "replacement": "abababab",
         "expectedStage": "invalid-format inside the final decoded frames (last graphs-set "
                          "entry): bounded decoder diagnostic",
         "note": "overwrites the last 4 bytes BEFORE the consumed section end; stale bytes "
                 "after the consumed end are native page-recycling behavior and are NOT "
                 "treated as corruption"},
        {"id": "corrupt-rel-src-table-id", "kind": "negative", "section": "metadata",
         "offset": mwalk["relGroups"][0]["inners"][0]["offsets"]["srcTableID"],
         "relativeTo": "sectionStart",
         "original": None, "replacement": "7f",
         "expectedStage": "consumer reference check: the inner rel info's srcTableID must "
                          "exist among the catalog node table ids",
         "note": "first rel group's first inner info srcTableID low byte 0x01 -> 0x7F "
                 "(table id 127, absent from the catalog)"},
        {"id": "property-type-mismatch-string-physical", "kind": "negative", "section": "catalog",
         "offset": entry("Person")["props"][1]["physicalTypeOffset"], "relativeTo": "sectionStart",
         "original": "14", "replacement": "02",
         "expectedStage": "consumer semantic validation: a STRING property must carry "
                          "physical STRING; the structural decode itself still succeeds",
         "note": "Person.firstName LogicalType physical byte 20 (STRING) -> 2 (INT64)"},
        {"id": "duplicate-table-name", "kind": "negative", "section": "catalog",
         "offset": entry("Place")["nameBytesOffset"], "relativeTo": "sectionStart",
         "original": "506c616365", "replacement": "466f72756d",
         "expectedStage": "catalog load: the structural decode still succeeds (two entries "
                          "named Forum), but CatalogSet::emplaceNoLock version-chains by "
                          "name, so the duplicate replaces the real Forum entry and the "
                          "native oracle fails in StorageManager::deserialize with 'Load "
                          "table failed: table 4 doesn't exist in catalog.'; a strict "
                          "reader rejects duplicate names within the tables set before any "
                          "lookup can be clobbered",
         "note": "same-length in-place rename of the Place entry to the existing Forum name: "
                 "a TRUE exact duplicate, reachable because both names are 5 bytes"},
        {"id": "rename-probe-person-firstname", "kind": "rename-probe", "section": "catalog",
         "offset": entry("Person")["props"][1]["nameBytesOffset"], "relativeTo": "sectionStart",
         "original": "66", "replacement": "46",
         "expectedStage": "none: successful decode; FirstName conflicts with no other "
                          "property of Person",
         "note": "case-variant rename probe"},
        {"id": "rename-probe-tag-name", "kind": "rename-probe", "section": "catalog",
         "offset": entry("Tag")["props"][1]["nameBytesOffset"], "relativeTo": "sectionStart",
         "original": "6e", "replacement": "4e",
         "expectedStage": "none: successful decode; Name conflicts with no other property "
                          "of Tag",
         "note": "case-variant rename probe"},
        {"id": "rename-probe-person-browserused", "kind": "rename-probe", "section": "catalog",
         "offset": entry("Person")["props"][7]["nameBytesOffset"], "relativeTo": "sectionStart",
         "original": "62", "replacement": "42",
         "expectedStage": "none: successful decode; BrowserUsed conflicts with no other "
                          "property of Person",
         "note": "case-variant rename probe"},
        {"id": "storage-format-code-3", "kind": "negative", "section": "catalog",
         "offset": entry("Person")["storageFormatOffset"], "relativeTo": "sectionStart",
         "original": "00", "replacement": "03",
         "table": "Person",
         "expectedStage": "catalog entry decode: storage format code 3 is outside the v0.22.1 "
                          "StorageFormat codes (NONE 0, ICEBUG_DISK 1, LANCE 2); reject",
         "note": "Person node-table entry storageFormat byte 0 (NONE) -> 3"},
        {"id": "column-range-flag-2", "kind": "negative", "section": "metadata",
         "offset": person_id_stats["hasMinMaxOffset"], "relativeTo": "sectionStart",
         "original": "01", "replacement": "02",
         "table": "Person", "column": "ID", "columnID": 0,
         "expectedStage": "storage metadata decode: the ColumnStats range-presence flag of "
                          "Person.ID is 2, not a bool; reject naming the table and column",
         "note": "Person (node table) column 0 (ID) ColumnStats hasMinMax byte 1 -> 2"},
        {"id": "column-range-inverted", "kind": "negative", "section": "metadata",
         "offset": person_id_stats["minOffset"], "relativeTo": "sectionStart",
         "original": None, "replacement": None,
         "table": "Person", "column": "ID", "columnID": 0,
         "expectedStage": "storage metadata decode: Person.ID persists min > max; reject "
                          "naming the table and column",
         "note": "Person (node table) column 0 (ID) ColumnStats min and max doubles swapped"},
    ]

    records = []
    for spec in plan:
        neg_id = spec["id"]
        section = spec["section"]
        bin_bytes = cat_bin if section == "catalog" else met_bin
        # offset is always the absolute position within the section's .bin; the
        # relativeTo field only documents how to re-derive it (consumed-end
        # relative mutations survive regeneration of the trailing layout).
        abs_offset = spec["offset"]
        if neg_id == "truncated-entry-count":
            value = struct.unpack_from("<Q", bin_bytes, abs_offset)[0]
            original = struct.pack("<Q", value)
            replacement = struct.pack("<Q", value + 0x1000)
            spec["note"] = f"tables set numEntries u64 {value} -> {value + 0x1000}"
        elif neg_id == "column-range-inverted":
            original = bytes(bin_bytes[abs_offset:abs_offset + 16])
            if original != person_id_stats["min"] + person_id_stats["max"]:
                die("column-range-inverted: walker offsets disagree with the section bytes")
            replacement = original[8:] + original[:8]
            spec["note"] += (f": min {struct.unpack('<d', original[:8])[0]!r} <-> "
                             f"max {struct.unpack('<d', original[8:])[0]!r}")
        else:
            replacement = bytes.fromhex(spec["replacement"])
            original = bin_bytes[abs_offset:abs_offset + len(replacement)]
            if spec["original"] is not None and original != bytes.fromhex(spec["original"]):
                die(f"{neg_id}: recorded original bytes {spec['original']} != "
                    f"actual {original.hex()}")
        mutated = bytearray(bin_bytes)
        mutated[abs_offset:abs_offset + len(replacement)] = replacement
        mutated = bytes(mutated)

        rel_path = f"negatives/{neg_id}.{section}.bin"
        (FIXTURE_ROOT / rel_path).parent.mkdir(parents=True, exist_ok=True)
        (FIXTURE_ROOT / rel_path).write_bytes(mutated)

        ok, err = decode_section(section, mutated)

        # oracle probe on a mutated COPY of the whole bench-db
        range_start = header["catalogStart"] * PAGE_SIZE if section == "catalog" \
            else header["metadataStart"] * PAGE_SIZE
        probe_bytes = bytearray(db_bytes)
        probe_abs = range_start + abs_offset
        probe_bytes[probe_abs:probe_abs + len(replacement)] = replacement
        probe_db = tmp_dir / f"probe-{neg_id}"
        probe_db.write_bytes(bytes(probe_bytes))
        rc, out = run_lbug(binary, probe_db, "CALL show_tables() RETURN *;\n:quit\n",
                           history_dir, timeout=180)
        if rc is None:
            die(f"{neg_id}: oracle probe timed out")
        observation = oracle_observation(rc, out, probe_db)

        record = {"id": neg_id, "kind": spec["kind"], "sourceSection": section,
                  "fixtureFile": rel_path,
                  **{k: spec[k] for k in ("table", "column", "columnID") if k in spec},
                  "mutation": {"offset": abs_offset, "offsetRelativeTo": spec["relativeTo"],
                               "sectionConsumedBytes": consumed_c if section == "catalog" else None,
                               "originalBytes": original.hex(),
                               "replacementBytes": replacement.hex(),
                               "note": spec["note"]},
                  "expectedFailureStage": spec["expectedStage"],
                  "decoder": {"raises": not ok, "error": err},
                  "oracle": observation}
        records.append(record)

    records.sort(key=lambda r: r["id"])
    if sorted(r["id"] for r in records) != NEGATIVE_IDS:
        die("negative derivation did not produce the planned set")
    return records


# ---------------------------------------------------------------------------
# Manifest assembly, --check mode, main
# ---------------------------------------------------------------------------

def build_manifest(identity: dict, commit: str, databases: dict, index_probe: dict,
                   native_captures: dict, expected: dict, negatives: list,
                   files: dict) -> dict:
    return {
        "schema": "ladybug4j.catalog-fixture-manifest/1",
        "generator": "python3 tools/generate-catalog-fixtures.py",
        "checker": "python3 tools/generate-catalog-fixtures.py --check",
        "generatedAt": date.today().isoformat(),
        "target": {
            "project": "ladybug",
            "tag": TARGET_TAG,
            "commit": commit,
            "storageVersion": STORAGE_VERSION,
            "verification": "all native-fact verification used read-only "
                            "`git -C ladybug show v0.22.1:<path>` / `rev-parse` against the "
                            "ladybug/ checkout at tag v0.22.1, which was not modified",
        },
        "oracle": {
            "assetUrl": identity["assetUrl"],
            "assetSha256": identity["assetSha256"],
            "reportedVersion": identity["reportedVersion"],
            "identityRecord": ".build-cache/oracle-v0.22.1/oracle-identity.json",
            "source": "released binary used as-is; no compilation performed",
            "invocation": "lbug <dbFile> -p <historyDir> with statements piped on stdin; "
                          "results echo to stdout; every session ends with CHECKPOINT; "
                          "then :quit",
        },
        "geometry": {"pageSize": PAGE_SIZE, "pageSizeLog2": 12,
                     "source": "CMakeLists.txt LBUG_PAGE_SIZE_LOG2 default at tag v0.22.1"},
        "databases": databases,
        "indexProbe": index_probe,
        "nativeCaptures": native_captures,
        "expectedSchema": expected,
        "negatives": negatives,
        "coverage": {"claims": coverage_claims(expected)},
        "files": files,
        "notes": [
            "The page-zero dataFileNumPages field decodes as a u32 at offset 45 (bytes 49+ "
            "of the header are stale uninitialized memory; oracle-identity.json describes "
            "it as u64, but every committed fixture and this generator decode u32).",
            "Stale page-tail bytes after the decoded section end are native page-recycling "
            "behavior, verified against databases/fixture-db-multi; the reader stops at the "
            "exact section end. This manifest therefore records consumed bytes and range "
            "bytes per section and never asserts zero padding.",
            "The embedded decoder mirrors the reference decoder: NullChunkData::serialize "
            "writes only its ColumnChunkMetadata (column_chunk_data.cpp:808 at v0.22.1), not "
            "a full ColumnChunkData.",
            "The v0.22.1 CLI hangs (>4 min) when a single stdin script mixes the full bench "
            "schema DDL with all COPY statements; the generator drives several short "
            "sessions, each ending with CHECKPOINT; :quit, and verifies that no .wal or "
            ".shadow artifact remains beside any database.",
            "Person is loaded with COPY ... (header=true), mirroring the benchmark's "
            "copy.cypher; all other seeded tables are headerless CSV.",
            "CatalogSet entry order in the serialized stream is hash-map order, not "
            "creation or oid order; consumers must not rely on it. The tables list in "
            "expectedSchema is sorted by name for readability.",
            "The functions CatalogSet serializes 0 entries while nextOID counts built-in "
            "registrations; the recorded value is per database, not a constant (277 for the "
            "schema-only database, 554 for the databases whose build ran further DDL "
            "sessions).",
            "Rel direction TableStats cardinality serializes as 0 even for populated rel "
            "tables; the per-inner nextRelOffset carries the row count.",
            "Version-49 ColumnStats append bool hasMinMax [f64 min, f64 max] after the HLL "
            "block (column_stats.h:46-90 at v0.22.1). Node tables persist a range for INT64, "
            "DATE, and TIMESTAMP columns and none for STRING columns. Rel-direction "
            "TableStats keep all-zero HLL registers and no range for every column, matching "
            "their cardinality 0.",
            "LIST partitioning: partition children (partitionedList) end with the v49 "
            "listPartitionKey string; the parent's numPartitions serializes as 0 for LIST, "
            "and each child keeps its data in its own <db>.<child> file, which is not shipped.",
            "The native oracle opens the storage-format-code-3, column-range-flag-2, and "
            "column-range-inverted mutations: it does not range-check the StorageFormat byte, "
            "reads any nonzero bool byte as true, and does not compare min with max. A strict "
            "reader rejects all three (see each negative's expectedFailureStage).",
            "Oracle evidence for the negative fixtures (exit code + first diagnostic line, "
            "temp paths normalized) is recorded once at generation time against a mutated "
            "copy of the exact bench-db bytes recorded in databases.bench-db.dbFile; "
            "--check re-verifies decoder-level behavior offline but cannot re-run the "
            "oracle because the generated database files are not shipped as fixtures "
            "(their sha256+size are recorded instead).",
            "CALL show_tables(); without a RETURN clause is rejected by this build "
            "(Binder exception: Only standalone table functions can be called without "
            "return statement.); the captured native-show-tables-bare-unsupported output "
            "records that behavior.",
            "The duplicate-name family: no single-byte case-variant duplicate exists in the "
            "bench schema, so the three rename probes record successful decodes; the true "
            "exact duplicate (duplicate-table-name) is reachable because Place and Forum "
            "are both 5 bytes and is covered natively. Case-variant duplicate rejection "
            "itself should additionally be covered by a Java-side synthesized catalog "
            "decoder test.",
            "Duplicate-name evidence: with a true duplicate (Place renamed to the existing "
            "Forum, same length so the mutation is in-place), the native oracle "
            "deterministically fails at open with 'Load table failed: table 4 doesn't exist "
            "in catalog.' because CatalogSet::emplaceNoLock version-chains entries by name; "
            "the structural byte decode itself still succeeds, so the shipped fixture also "
            "carries the consumer-side duplicate-name check for strict readers.",
            "Type-mismatch evidence: in recorded runs the native oracle OPENS a database "
            "whose STRING property declares physical INT64; enforcing logical/physical "
            "consistency is the reader's job (see the negative's oracle.observation). "
            "Corrupt-rel-src evidence: the native oracle SEGFAULTS (exit -11) dereferencing "
            "the missing table; the Java reader must reject deterministically instead.",
            "u64 fields that can exceed 2^53 are recorded as JSON strings: every "
            "CatalogSet nextOID (internal sets carry 2^63 = "
            "9223372036854775808) and the internalSets coverage detail. Ordinary counts, "
            "entry counts and small ids stay JSON numbers.",
            "Sequence and macro coverage: CREATE SEQUENCE bench_seq START 10 INCREMENT 2 "
            "MINVALUE 0 MAXVALUE 1000 and CREATE MACRO add_one(x) AS x + 1 both succeed on "
            "the released CLI ('Sequence bench_seq has been created.' / 'Macro: ADD_ONE has "
            "been created.'); the binder uppercases the macro name, so the catalog entry "
            "serializes as ADD_ONE with a FUNCTION expression for '+'.",
        ],
    }


def coverage_claims(expected: dict) -> list:
    cov = expected["coverage"]
    claims = [
        {"id": "counts", "detail": cov["counts"],
         "claim": "bench schema decodes to 8 node tables, 23 rel groups, 8 graph "
                  "entries mirroring the node tables, 1 JSON type entry"},
        {"id": "entryKindsSeen", "detail": cov["entryKindsSeen"],
         "claim": "on-disk entry kinds seen across the three fixture catalogs"},
        {"id": "propertyLogicalTypes", "detail": cov["propertyLogicalTypes"],
         "claim": "bench property types cover INT64, STRING, DATE, TIMESTAMP (plus the "
                  "internal _ID INTERNAL_ID of rel groups)"},
        {"id": "relMultiplicityShapes", "detail": cov["relMultiplicityShapes"],
         "claim": "many-many, many-one and one-many rel multiplicities all present"},
        {"id": "relStorageDirections", "detail": cov["relStorageDirections"],
         "claim": "rel groups declare storage direction BOTH (2)"},
        {"id": "internalSets", "detail": cov["internalSets"],
         "claim": "internal tables/sequences/functions sets carry nextOID 2^63 and 0 entries"},
        {"id": "sequenceAndMacro", "detail": cov["sequenceAndMacro"],
         "claim": "bench-db carries one SEQUENCE_ENTRY (bench_seq) and one "
                  "SCALAR_MACRO_ENTRY (ADD_ONE); the schema-only and index dbs carry none"},
        {"id": "functionsSet", "detail": cov["functionsSet"],
         "claim": "functions set serializes 0 entries; nextOID counts built-in registrations"},
        {"id": "builtinPrimaryKeyIndexes", "detail": cov["builtinPrimaryKeyIndexes"],
         "claim": "every node table carries exactly one builtin _PK HASH IndexInfo with an "
                  "8-byte storage-info buffer in the metadata section"},
        {"id": "explicitIndex", "detail": cov["explicitIndex"],
         "claim": "CREATE HASH INDEX on the primary key produced exactly one INDEX_ENTRY in "
                  "the bench-index-db catalog indexes set and no extra metadata IndexInfo"},
        {"id": "dataBackedMetadata", "detail": cov["dataBackedMetadata"],
         "claim": "bench-db metadata carries one checkpointed node group per node table "
                  "with cardinality equal to the seeded CSV rows, and per-rel nextRelOffset "
                  "equal to the seeded rel rows in both directions"},
        {"id": "graphMirror", "detail": cov["graphMirror"],
         "claim": "the graphs set mirrors the node tables one-to-one"},
        {"id": "listPartitionChildren", "detail": cov["listPartitionChildren"],
         "claim": "v49 partition children: partition-list-db carries a LIST-partitioned "
                  "parent with an unkeyed child (empty listPartitionKey) and keyed children "
                  "whose listPartitionKey bytes equal the parent's key-to-child map entry; "
                  "full facts under partitionedList"},
        {"id": "columnRanges", "detail": cov["columnRanges"],
         "claim": "v49 column statistics: every bench-db node-table INT64, DATE, and TIMESTAMP "
                  "column persists [min, max] equal to its seeded CSV values (INT64 widened, "
                  "DATE as days, TIMESTAMP as microseconds), every other column persists no "
                  "range; personRanges lists Person's raw IEEE bits (hex, most significant "
                  "first) for a bit-for-bit Java comparison; per-column ranges of every node "
                  "table and rel direction are under expectedSchema.metadata"},
        {"id": "sectionFacts", "detail": cov["sectionFacts"],
         "claim": "every shipped section decodes; consumed bytes and trailing stale-byte "
                  "counts are recorded (stale tails are allowed, zero padding is not "
                  "asserted)"},
        {"id": "negativeCases", "detail": cov["negativeCases"],
         "claim": "every planned negative/rename-probe case is derived, shipped and "
                  "re-verified against the decoder in --check"},
    ]
    gaps = required_coverage_gaps(claims)
    if gaps:
        die("generated coverage falls short of the required minimum:\n  "
            + "\n  ".join(gaps))
    return claims


def index_probe_run(binary: Path, history_dir: Path, tmp_dir: Path) -> dict:
    """Probe CREATE INDEX support and record which variant produced INDEX_ENTRYs."""
    probe_db = tmp_dir / "probe-index-variants"
    sessions = [
        ["CREATE NODE TABLE Person(ID INT64 PRIMARY KEY, firstName STRING);"],
        ["CREATE INDEX nonpk FOR (n:Person) ON (n.firstName);"],
    ]
    bare = None
    for statements in sessions:
        rc, out = run_lbug(binary, probe_db, "\n".join(statements) + "\nCHECKPOINT;\n:quit\n",
                           history_dir, timeout=180)
        if rc is None:
            die("index probe timed out")
        if statements[0].startswith("CREATE INDEX"):
            observation = oracle_observation(rc, out, probe_db)
            bare = {"statement": statements[0], "result": observation}
    return {
        "createHashIndexOnPrimaryKey": {
            "statement": INDEX_STATEMENT + ";",
            "result": "supported; produced exactly one catalog INDEX_ENTRY (see "
                      "expectedSchema.indexes[bench-index-db])"},
        "createIndexOnNonPrimaryKey": bare,
        "catalogLevelIndexEntryProducedBy": INDEX_STATEMENT + "; on bench-index-db",
    }


def load_identity() -> dict:
    if not IDENTITY.is_file():
        die(f"missing oracle identity record: {IDENTITY}")
    return json.loads(IDENTITY.read_text())


def write_file(rel: str, data: bytes, files: dict) -> None:
    path = FIXTURE_ROOT / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    files[rel] = {"sha256": sha256_bytes(data), "size": len(data)}


def assert_negatives_effective(payloads: dict) -> None:
    """A negative that does not actually exercise its failure mode must fail the
    generation instead of shipping as a vacuous fixture."""
    for neg_id in ("unknown-entry-tag-99", "never-serialized-tag-21", "dummy-tag-100",
                   "truncated-entry-count", "trailing-bytes-before-consumed-end",
                   "storage-format-code-3", "column-range-flag-2", "column-range-inverted"):
        if not payloads[neg_id]["decoderRaises"]:
            die(f"{neg_id} must fail decoder validation, recorded: {payloads[neg_id]}")
    dup = payloads["duplicate-table-name"]["consumerCheck"]
    if dup.get("duplicatedNames") != ["Forum"] or dup.get("distinctNames") != 30:
        die(f"duplicate-table-name mutation is ineffective: {json.dumps(dup)}")
    mismatch = payloads["property-type-mismatch-string-physical"]["consumerCheck"]
    if mismatch["decodedLogical"] != "STRING" or mismatch["decodedPhysical"] == "STRING":
        die(f"property-type-mismatch mutation is ineffective: {json.dumps(mismatch)}")
    for probe_id, new_name in (("rename-probe-person-firstname", "FirstName"),
                               ("rename-probe-tag-name", "Name"),
                               ("rename-probe-person-browserused", "BrowserUsed")):
        check = payloads[probe_id]["consumerCheck"]
        if check["decodedName"] != new_name:
            die(f"{probe_id} rename is ineffective: {json.dumps(check)}")
    corrupt = payloads["corrupt-rel-src-table-id"]["consumerCheck"]
    if corrupt["unexpectedIDs"] != [127]:
        die(f"corrupt-rel-src mutation is ineffective: {json.dumps(corrupt)}")


def typed_decl_record(binary: Path, db_path: Path, history_dir: Path, files: dict) -> dict:
    """Ships typed-decl-db's sections and its native type names, cross-checked by the decoder."""
    db_bytes = db_path.read_bytes()
    header = parse_db_header(db_bytes, TYPED_DECL_DB)
    cat_bin = section_slice(db_bytes, header["catalogStart"], header["catalogNumPages"])
    met_bin = section_slice(db_bytes, header["metadataStart"], header["metadataNumPages"])
    write_file(f"{TYPED_DECL_DB}/catalog.bin", cat_bin, files)
    write_file(f"{TYPED_DECL_DB}/metadata.bin", met_bin, files)
    capture = capture_type_names(binary, db_path, history_dir, files)
    assert_clean_close(db_path)
    decoded = decoded_type_names(cat_bin, TYPED_DECL_TABLE)
    if decoded != capture["names"]:
        die(f"reference decoder names {decoded} disagree with the oracle {capture['names']}")
    return {
        "database": TYPED_DECL_DB,
        "description": "one node table T declaring DECIMAL, LIST, ARRAY, STRUCT, MAP, UNION, "
                       "and a doubly nested STRUCT(a INT64[])[] property, with three rows",
        "statements": [TYPED_DECL_SCHEMA + ";"] + [row + ";" for row in TYPED_DECL_ROWS],
        "header": header,
        "dbFile": {"size": len(db_bytes), "sha256": sha256_bytes(db_bytes)},
        "walOrShadowFiles": [],
        "table": TYPED_DECL_TABLE,
        "nativeTypeNames": capture["names"],
        "nativeCapture": {k: v for k, v in capture.items() if k != "names"},
    }


def binder_schema_record(section: str, binary: Path, db_path: Path, history_dir: Path,
                         files: dict) -> dict:
    """Ships a binder schema database's sections and its native type names, cross-checked by
    the decoder."""
    database, statements, description = BINDER_SCHEMA_DBS[section]
    db_bytes = db_path.read_bytes()
    header = parse_db_header(db_bytes, database)
    cat_bin = section_slice(db_bytes, header["catalogStart"], header["catalogNumPages"])
    met_bin = section_slice(db_bytes, header["metadataStart"], header["metadataNumPages"])
    write_file(f"{database}/catalog.bin", cat_bin, files)
    write_file(f"{database}/metadata.bin", met_bin, files)
    capture = capture_type_names(binary, db_path, history_dir, files,
                                 database, BINDER_SCHEMA_TABLE)
    assert_clean_close(db_path)
    decoded = decoded_type_names(cat_bin, BINDER_SCHEMA_TABLE)
    if decoded != capture["names"]:
        die(f"reference decoder names {decoded} disagree with the oracle {capture['names']}")
    return {
        "database": database,
        "description": description,
        "statements": list(statements),
        "header": header,
        "dbFile": {"size": len(db_bytes), "sha256": sha256_bytes(db_bytes)},
        "walOrShadowFiles": [],
        "table": BINDER_SCHEMA_TABLE,
        "nativeTypeNames": capture["names"],
        "nativeCapture": {k: v for k, v in capture.items() if k != "names"},
    }


def generate() -> int:
    binary = oracle_binary()
    identity = verify_oracle(binary)
    commit = target_commit()
    FIXTURE_ROOT.mkdir(parents=True, exist_ok=True)

    files = {}
    tmp_dir = Path(tempfile.mkdtemp(prefix="lbug-catalog-fixtures-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()
    csv_dir = tmp_dir / "csv"
    write_seed_csvs(csv_dir)

    db_paths = {
        "bench-db": tmp_dir / "bench-db",
        "bench-schema-only-db": tmp_dir / "bench-schema-only-db",
        "bench-index-db": tmp_dir / "bench-index-db",
    }
    build_bench_db(binary, db_paths["bench-db"], csv_dir, history_dir)
    build_schema_only_db(binary, db_paths["bench-schema-only-db"], history_dir)
    build_index_db(binary, db_paths["bench-index-db"], history_dir)
    typed_path = tmp_dir / TYPED_DECL_DB
    build_typed_decl_db(binary, typed_path, history_dir)
    binder_schema_paths = {section: tmp_dir / database
                           for section, (database, _, _) in BINDER_SCHEMA_DBS.items()}
    for section, path in binder_schema_paths.items():
        build_binder_schema_db(section, binary, path, history_dir)
    partition_path = tmp_dir / PARTITION_DB
    build_partition_db(binary, partition_path, history_dir)

    shipped = {}
    databases = {}
    for name, path in db_paths.items():
        db_bytes = path.read_bytes()
        header = parse_db_header(db_bytes, name)
        cat_bin = section_slice(db_bytes, header["catalogStart"], header["catalogNumPages"])
        met_bin = section_slice(db_bytes, header["metadataStart"], header["metadataNumPages"])
        write_file(f"{name}/catalog.bin", cat_bin, files)
        write_file(f"{name}/metadata.bin", met_bin, files)
        shipped[name] = {"catalog": cat_bin, "metadata": met_bin}
        assert_clean_close(path)
        databases[name] = {
            "description": {
                "bench-db": "complete benchmark schema (31 CREATE statements) plus seeded "
                            "CSV data: 8 node tables (3-5 rows each), all 23 rel tables "
                            "(1-4 rows each), one sequence (bench_seq) and one scalar "
                            "macro (ADD_ONE)",
                "bench-schema-only-db": "schema statements only",
                "bench-index-db": "schema statements plus " + INDEX_STATEMENT + ";",
            }[name],
            "header": header,
            "dbFile": {"size": len(db_bytes), "sha256": sha256_bytes(db_bytes)},
            "walOrShadowFiles": [],
            "copyConvention": "Person COPY ... (header=true); all other seeded tables "
                              "headerless CSV",
        }

    # early sanity: bench-db must decode to the exact bench schema cardinalities
    bench_cat_bin = shipped["bench-db"]["catalog"]
    catalog0, _, _ = read_catalog(bench_cat_bin, 0, len(bench_cat_bin) // PAGE_SIZE)
    early = catalog_sets_summary(catalog0)
    if early["tables"]["entryKinds"] != {"NODE_TABLE_ENTRY": 8, "REL_GROUP_ENTRY": 23}:
        die(f"bench schema cardinalities wrong: {early['tables']['entryKinds']}")

    bench_db_bytes = db_paths["bench-db"].read_bytes()
    header = parse_db_header(bench_db_bytes, "bench-db")
    cat_bin = shipped["bench-db"]["catalog"]
    met_bin = shipped["bench-db"]["metadata"]
    twalk = walk_tables_set(cat_bin, header["catalogNumPages"])
    mwalk = walk_metadata_rel_infos(met_bin, header["metadataNumPages"])
    catalog, _, _ = read_catalog(cat_bin, 0, header["catalogNumPages"])

    # cross-check the offset walkers against the plain decoder
    if [e["name"] for e in twalk["entries"]] != [e[1] for e in catalog["tables"][1]]:
        die("offset walker disagrees with the reference decoder on table entries")
    consumed_c = _consumed_of("catalog", cat_bin)
    if not 0 < twalk["consumed"] < consumed_c:
        die("offset walker tables-set consumed offset out of range")

    negatives = derive_negatives(binary, bench_db_bytes, header, cat_bin, met_bin,
                                 twalk, mwalk, catalog, consumed_c, history_dir, tmp_dir)
    shipped["negatives"] = {r["id"]: (FIXTURE_ROOT / r["fixtureFile"]).read_bytes()
                            for r in negatives}
    bench_node_ids = {e[2] for e in catalog["tables"][1] if e[0] == "NODE_TABLE_ENTRY"}
    assert_negatives_effective(negatives_decoder_payloads(shipped, bench_node_ids))
    for record in negatives:
        data = (FIXTURE_ROOT / record["fixtureFile"]).read_bytes()
        files[record["fixtureFile"]] = {"sha256": sha256_bytes(data), "size": len(data)}

    index_probe = index_probe_run(binary, history_dir, tmp_dir)

    captures = {"bench-db": [], "bench-schema-only-db": []}
    for name in captures:
        captures[name].append(capture_native(
            binary, db_paths[name], history_dir, "native-show-tables",
            "CALL show_tables() RETURN *;"))
    for table in ("Person", "Place", "knows", "hasMember"):
        captures["bench-db"].append(capture_native(
            binary, db_paths["bench-db"], history_dir,
            f"native-table-info-{table}", f"CALL table_info('{table}') RETURN *;"))
    captures["bench-db"].append(capture_native(
        binary, db_paths["bench-db"], history_dir,
        "native-show-tables-bare-unsupported", "CALL show_tables();"))
    for records in captures.values():
        for rec in records:
            for key in ("rawFile", "normalizedFile"):
                data = (FIXTURE_ROOT / rec[key]).read_bytes()
                files[rec[key]] = {"sha256": sha256_bytes(data), "size": len(data)}

    partition = partition_record(binary, partition_path, history_dir, files)
    shipped[PARTITION_DB] = {
        "catalog": (FIXTURE_ROOT / PARTITION_DB / "catalog.bin").read_bytes(),
        "metadata": (FIXTURE_ROOT / PARTITION_DB / "metadata.bin").read_bytes()}

    expected = compute_expected(shipped)
    if expected["coverage"]["counts"] != {"nodeTables": 8, "relGroups": 23,
                                          "graphs": 8, "typeEntries": 1}:
        die(f"bench schema cardinalities wrong: {expected['coverage']['counts']}")

    manifest = build_manifest(identity, commit, databases, index_probe, captures,
                              expected, negatives, files)
    manifest["parameterizedTypes"] = typed_decl_record(binary, typed_path, history_dir, files)
    for section, path in binder_schema_paths.items():
        manifest[section] = binder_schema_record(section, binary, path, history_dir, files)
    manifest["partitionedList"] = partition
    MANIFEST.write_text(json.dumps(manifest, indent=2) + "\n")

    listed = {str(p.relative_to(FIXTURE_ROOT)) for p in FIXTURE_ROOT.rglob("*") if p.is_file()}
    listed.discard(MANIFEST.name)
    missing = listed - set(files)
    if missing:
        die(f"generated files not recorded in the manifest: {sorted(missing)}")
    print(f"generated catalog fixtures under {FIXTURE_ROOT.relative_to(REPO)}: "
          f"{len(files)} files, {len(negatives)} negative cases")
    return 0


def generate_typed_decl_only() -> int:
    binary = oracle_binary()
    verify_oracle(binary)
    target_commit()
    if not MANIFEST.is_file():
        die(f"missing manifest: {MANIFEST}; run a full generation first")
    manifest = json.loads(MANIFEST.read_text())
    files = {rel: rec for rel, rec in manifest["files"].items()
             if not rel.startswith(TYPED_DECL_DB + "/")}
    tmp_dir = Path(tempfile.mkdtemp(prefix="lbug-typed-decl-fixture-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()
    typed_path = tmp_dir / TYPED_DECL_DB
    build_typed_decl_db(binary, typed_path, history_dir)
    for stale in (FIXTURE_ROOT / TYPED_DECL_DB).glob("*"):
        stale.unlink()
    manifest["parameterizedTypes"] = typed_decl_record(binary, typed_path, history_dir, files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"generated {TYPED_DECL_DB} under {FIXTURE_ROOT.relative_to(REPO)}")
    return 0


def generate_binder_schema_only(section: str) -> int:
    database = BINDER_SCHEMA_DBS[section][0]
    binary = oracle_binary()
    verify_oracle(binary)
    target_commit()
    if not MANIFEST.is_file():
        die(f"missing manifest: {MANIFEST}; run a full generation first")
    manifest = json.loads(MANIFEST.read_text())
    files = {rel: rec for rel, rec in manifest["files"].items()
             if not rel.startswith(database + "/")}
    tmp_dir = Path(tempfile.mkdtemp(prefix=f"lbug-{database}-fixture-"))
    history_dir = tmp_dir / "cli-history"
    history_dir.mkdir()
    db_path = tmp_dir / database
    build_binder_schema_db(section, binary, db_path, history_dir)
    (FIXTURE_ROOT / database).mkdir(exist_ok=True)
    for stale in (FIXTURE_ROOT / database).glob("*"):
        stale.unlink()
    manifest[section] = binder_schema_record(section, binary, db_path, history_dir, files)
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"generated {database} under {FIXTURE_ROOT.relative_to(REPO)}")
    return 0


def _consumed_of(section: str, bin_bytes: bytes) -> int:
    num_pages = len(bin_bytes) // PAGE_SIZE
    if section == "catalog":
        _, consumed, _ = read_catalog(bin_bytes, 0, num_pages)
    else:
        _, _, _, consumed, _ = read_metadata(bin_bytes, 0, num_pages)
    return consumed


# ---------------------------------------------------------------------------
# --check mode
# ---------------------------------------------------------------------------


def check() -> int:
    # The oracle identity record lives in the never-committed .build-cache, so a fresh
    # clone verifies the committed fixtures offline against manifest provenance alone;
    # the local tarball cross-check below only runs when the cache exists. It compares the
    # recorded SHA-256 and never executes the binary: the `--version` identity is asserted
    # at generation time.
    identity = load_identity() if IDENTITY.is_file() else None
    if identity is not None:
        tarball = ORACLE_DIR / Path(identity["assetUrl"]).name
        if tarball.is_file() and sha256_bytes(tarball.read_bytes()) != identity["assetSha256"]:
            die(f"release asset hash mismatch: {tarball}")

    if not MANIFEST.is_file():
        die(f"missing manifest: {MANIFEST}")
    manifest = json.loads(MANIFEST.read_text())
    if manifest.get("schema") != "ladybug4j.catalog-fixture-manifest/1":
        die("manifest schema id mismatch")
    if manifest["generator"] != "python3 tools/generate-catalog-fixtures.py" or \
            manifest["checker"] != "python3 tools/generate-catalog-fixtures.py --check":
        die("manifest generator/checker commands are wrong")
    target = manifest["target"]
    if target["tag"] != TARGET_TAG or target["commit"] != TARGET_COMMIT \
            or target["storageVersion"] != STORAGE_VERSION:
        die("manifest names an unexpected native target")
    if manifest["geometry"]["pageSize"] != PAGE_SIZE:
        die("manifest geometry disagrees with the pinned page size")
    if identity is not None and manifest["oracle"]["assetSha256"] != identity["assetSha256"]:
        die("manifest oracle identity does not match the recorded release")
    for name, db in manifest["databases"].items():
        if db["header"]["storageVersion"] != STORAGE_VERSION:
            die(f"{name}: recorded storage version mismatch")
        if db["walOrShadowFiles"]:
            die(f"{name}: recorded leftover wal/shadow artifacts")

    # every recorded file must exist with the recorded digest; no unlisted files
    for rel, recorded in sorted(manifest["files"].items()):
        path = FIXTURE_ROOT / rel
        if not path.is_file():
            die(f"manifested fixture missing: {rel}")
        if sha256_bytes(path.read_bytes()) != recorded["sha256"] \
                or path.stat().st_size != recorded["size"]:
            die(f"fixture hash mismatch: {rel}")
    listed = {
        str(p.relative_to(FIXTURE_ROOT)) for p in FIXTURE_ROOT.rglob("*")
        if p.is_file() and p.name != MANIFEST.name
    }
    for rel in sorted(listed - set(manifest["files"])):
        die(f"fixture file is not listed in the manifest: {rel}")
    for rel in sorted(set(manifest["files"]) - listed):
        die(f"manifest lists a missing fixture: {rel}")

    shipped = {}
    for name in DB_NAMES:
        entry = manifest["databases"][name]
        header = entry["header"]
        cat_bin = (FIXTURE_ROOT / name / "catalog.bin").read_bytes()
        met_bin = (FIXTURE_ROOT / name / "metadata.bin").read_bytes()
        if len(cat_bin) != header["catalogNumPages"] * PAGE_SIZE:
            die(f"{name}: shipped catalog.bin size disagrees with the recorded page range")
        if len(met_bin) != header["metadataNumPages"] * PAGE_SIZE:
            die(f"{name}: shipped metadata.bin size disagrees with the recorded page range")
        shipped[name] = {"catalog": cat_bin, "metadata": met_bin}
    shipped["negatives"] = {
        rec["id"]: (FIXTURE_ROOT / rec["fixtureFile"]).read_bytes()
        for rec in manifest["negatives"]}
    partition = manifest.get("partitionedList")
    if partition is None or partition["database"] != PARTITION_DB:
        die("manifest lacks the LIST-partitioned database")
    if partition["header"]["storageVersion"] != STORAGE_VERSION or partition["walOrShadowFiles"]:
        die(f"{PARTITION_DB}: recorded header or leftover artifacts are wrong")
    shipped[PARTITION_DB] = {
        "catalog": (FIXTURE_ROOT / PARTITION_DB / "catalog.bin").read_bytes(),
        "metadata": (FIXTURE_ROOT / PARTITION_DB / "metadata.bin").read_bytes()}
    for section in ("catalog", "metadata"):
        if len(shipped[PARTITION_DB][section]) != \
                partition["header"][f"{section}NumPages"] * PAGE_SIZE:
            die(f"{PARTITION_DB}: shipped {section}.bin size disagrees with the page range")
    read_metadata(shipped[PARTITION_DB]["metadata"], 0,
                  len(shipped[PARTITION_DB]["metadata"]) // PAGE_SIZE)
    if partition_facts(shipped[PARTITION_DB]["catalog"]) != partition["decoded"]:
        die(f"{PARTITION_DB}: decoded partition facts drifted from the manifest")
    for capture in partition["nativeRows"]:
        if parse_cluster_csv((FIXTURE_ROOT / capture["file"]).read_text()) != capture["rows"]:
            die(f"{PARTITION_DB}: native rows of {capture['child']} disagree with the capture")

    expected = compute_expected(shipped)
    recorded = json.dumps(manifest["expectedSchema"], sort_keys=True, indent=1)
    recomputed = json.dumps(expected, sort_keys=True, indent=1)
    if recorded != recomputed:
        for a, b in zip(recorded.splitlines(), recomputed.splitlines()):
            if a != b:
                die(f"expected facts drifted from the manifest:\n  manifest: {a}\n"
                    f"  recomputed: {b}")
        die("expected facts drifted from the manifest (different length)")

    # per-negative records: fixture file, decoder payload, and recorded mutation bytes
    bench_node_ids = {
        e[2] for e in read_catalog(shipped["bench-db"]["catalog"], 0,
                                   len(shipped["bench-db"]["catalog"]) // PAGE_SIZE)[0]["tables"][1]
        if e[0] == "NODE_TABLE_ENTRY"}
    recorded_neg = {r["id"]: r for r in manifest["negatives"]}
    if sorted(recorded_neg) != sorted(NEGATIVE_IDS):
        die("manifest negative set does not match the planned negative set")
    for neg_id, payload in expected["negatives"].items():
        record = recorded_neg[neg_id]
        if record["decoder"]["raises"] != payload["decoderRaises"] or \
                record["decoder"]["error"] != payload["decoderError"]:
            die(f"negative {neg_id}: decoder outcome drifted from the manifest")
        section = record["sourceSection"]
        data = shipped["negatives"][neg_id]
        mut = record["mutation"]
        original = bytes.fromhex(mut["originalBytes"])
        replacement = bytes.fromhex(mut["replacementBytes"])
        offset = mut["offset"]
        if data[offset:offset + len(replacement)] != replacement:
            die(f"negative {neg_id}: shipped section does not carry the recorded mutation")
        pristine = shipped["bench-db"][section]
        if pristine[offset:offset + len(original)] != original:
            die(f"negative {neg_id}: recorded original bytes do not match bench-db")
        if neg_id == "trailing-bytes-before-consumed-end":
            consumed = _consumed_of("catalog", pristine)
            if offset + len(replacement) != consumed:
                die("trailing-bytes negative must end exactly at the consumed section end")

    coverage = manifest["coverage"]
    claims = {c["id"]: c for c in coverage["claims"]}
    for cid, detail in expected["coverage"].items():
        if cid not in claims:
            die(f"coverage claim missing from the manifest: {cid}")
        recorded_detail = json.dumps(claims[cid]["detail"], sort_keys=True)
        recomputed_detail = json.dumps(detail, sort_keys=True)
        if recorded_detail != recomputed_detail:
            die(f"coverage claim {cid} drifted from the manifest")

    gaps = required_coverage_gaps(coverage["claims"])
    if gaps:
        die("shipped fixture coverage falls short of the required minimum:\n  "
            + "\n  ".join(gaps))

    typed = manifest.get("parameterizedTypes")
    if typed is None or typed["database"] != TYPED_DECL_DB:
        die("manifest lacks the parameterized-type declaration database")
    if typed["header"]["storageVersion"] != STORAGE_VERSION or typed["walOrShadowFiles"]:
        die(f"{TYPED_DECL_DB}: recorded header or leftover artifacts are wrong")
    typed_cat = (FIXTURE_ROOT / TYPED_DECL_DB / "catalog.bin").read_bytes()
    if len(typed_cat) != typed["header"]["catalogNumPages"] * PAGE_SIZE:
        die(f"{TYPED_DECL_DB}: shipped catalog.bin size disagrees with the recorded page range")
    captured = parse_type_names_csv(
        (FIXTURE_ROOT / typed["nativeCapture"]["file"]).read_text())
    if captured != typed["nativeTypeNames"]:
        die(f"{TYPED_DECL_DB}: recorded native type names disagree with the shipped capture")
    if decoded_type_names(typed_cat, typed["table"]) != typed["nativeTypeNames"]:
        die(f"{TYPED_DECL_DB}: decoded type names disagree with the recorded native names")

    for section, (database, statements, _) in BINDER_SCHEMA_DBS.items():
        record = manifest.get(section)
        if record is None or record["database"] != database \
                or record["statements"] != list(statements):
            die(f"manifest lacks {database} built from its binder schema")
        if record["header"]["storageVersion"] != STORAGE_VERSION or record["walOrShadowFiles"]:
            die(f"{database}: recorded header or leftover artifacts are wrong")
        schema_cat = (FIXTURE_ROOT / database / "catalog.bin").read_bytes()
        if len(schema_cat) != record["header"]["catalogNumPages"] * PAGE_SIZE:
            die(f"{database}: shipped catalog.bin size disagrees with the recorded page range")
        captured = parse_type_names_csv(
            (FIXTURE_ROOT / record["nativeCapture"]["file"]).read_text())
        if captured != record["nativeTypeNames"]:
            die(f"{database}: recorded native type names disagree with the shipped capture")
        if decoded_type_names(schema_cat, record["table"]) != record["nativeTypeNames"]:
            die(f"{database}: decoded type names disagree with the recorded native names")

    print(f"catalog fixtures OK: {len(manifest['files'])} files match the manifest, "
          f"{len(manifest['negatives'])} negative cases verified, "
          f"{len(claims)} coverage claims verified")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="verify instead of generate")
    parser.add_argument("--typed-decl-only", action="store_true",
                        help="regenerate only the parameterized-type declaration database")
    parser.add_argument("--int-widths-only", action="store_true",
                        help="regenerate only the integer-width schema-only database")
    parser.add_argument("--float-types-only", action="store_true",
                        help="regenerate only the floating-type schema-only database")
    parser.add_argument("--exact-types-only", action="store_true",
                        help="regenerate only the exact-numeric schema-only database")
    parser.add_argument("--temporal-types-only", action="store_true",
                        help="regenerate only the temporal schema-only database")
    parser.add_argument("--interval-types-only", action="store_true",
                        help="regenerate only the interval schema-only database")
    args = parser.parse_args()
    if args.check:
        return check()
    if args.typed_decl_only:
        return generate_typed_decl_only()
    if args.int_widths_only:
        return generate_binder_schema_only("integerWidths")
    if args.float_types_only:
        return generate_binder_schema_only("floatTypes")
    if args.exact_types_only:
        return generate_binder_schema_only("exactTypes")
    if args.temporal_types_only:
        return generate_binder_schema_only("temporalTypes")
    if args.interval_types_only:
        return generate_binder_schema_only("intervalTypes")
    return generate()


if __name__ == "__main__":
    sys.exit(main())
