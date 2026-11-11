#!/usr/bin/env python3
"""Verified reference decoder for v0.22.1 catalog + metadata sections.

Validated end-to-end against an oracle-generated schema-only benchmark database.
Use it as the ground truth for fixture tooling; it is a probe, not product code.
"""
import struct

PAGE = 4096

class R:
    def __init__(self, buf, base=0):
        self.b = buf; self.p = base; self.base = base
    def u8(self):
        v = self.b[self.p]; self.p += 1; return v
    def boolean(self):
        v = self.u8()
        assert v in (0, 1), f"bad bool {v} at {self.p-1}"
        return v == 1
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
SETS = ["tables","sequences","functions","types","indexes","macros","internalTables","internalSequences",
        "internalFunctions","graphs"]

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
    assert code in STORAGE_FORMATS, f"storage format code {code} at {r.p-1} is not a v0.22.1 StorageFormat"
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
    r = R(data, start_page * PAGE)
    end = (start_page + num_pages) * PAGE
    catalog = {}
    for sname in SETS:
        next_oid = r.u64()
        n = r.u64()
        entries = [entry(r) for _ in range(n)]
        catalog[sname] = (next_oid, entries)
    consumed = r.p - start_page * PAGE
    pad = data[r.p:end]
    return catalog, consumed, pad

def compression_meta(r):
    mn = r.raw(16); mx = r.raw(16); alg = r.u8()
    extra = None
    if alg == 4:
        extra = (r.u8(), r.u8(), r.u32(), r.u32())
    children = [compression_meta(r) for _ in range(1 if alg == 4 else 0)]
    return (alg, extra, children)

def chunk_metadata(r):
    start = r.u32(); npages = r.u32(); numvals = r.u64()
    comp = compression_meta(r)
    return (start, npages, numvals, comp)

def null_chunk_data(r):
    # NullChunkData::serialize writes ONLY the metadata frame (no type, no flags).
    return chunk_metadata(r)

def column_chunk_data(r):
    t = logical_type(r)
    meta = chunk_metadata(r)
    start, npages, numvals, comp = meta
    encc = r.boolean()
    hasnull = r.boolean()
    nullchunk = null_chunk_data(r) if hasnull else None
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
    return (t, start, npages, numvals, comp, encc, nullchunk, sub)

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

def chunked_body(r):
    n = r.u64()
    chunks = [column_chunk(r) for _ in range(n)]
    start = r.u64()
    hasv = r.boolean()
    v = version_info(r) if hasv else None
    return (chunks, start, v)

def column_stats(r):
    """ColumnStats at v0.22.1 (src/include/storage/stats/column_stats.h:46-90): bool hasHll
    [u8[64] registers], then bool hasMinMax [f64 min, f64 max]. Returns (hll, range) where
    range is (minBytes, maxBytes) as the raw little-endian IEEE doubles."""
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
    r = R(data, start_page * PAGE)
    end = (start_page + num_pages) * PAGE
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
    consumed = r.p - start_page * PAGE
    pad = data[r.p:end]
    return tables, rels, pm, consumed, pad

def read_header(data):
    assert data[:4] == b"LBUG"
    sv = struct.unpack_from("<Q", data, 4)[0]
    cs, cn = struct.unpack_from("<II", data, 12)
    ms, mn = struct.unpack_from("<II", data, 20)
    hfv = data[44]
    npages = struct.unpack_from("<I", data, 45)[0]
    return sv, (cs, cn), (ms, mn), hfv, npages
