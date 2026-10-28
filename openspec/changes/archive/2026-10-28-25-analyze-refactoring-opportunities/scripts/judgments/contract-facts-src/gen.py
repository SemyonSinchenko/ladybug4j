"""Provenance: the subagent script that drafted scripts/judgments/contract-facts.tsv (values and
sites are hand-entered; readers/tests are grep approximations). Rerun only to redraft.
"""
import re, sys
import os
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from lib import *

rows = []
def row(fid, cat, fact, value, sites, rd, pin, home, flag=None):
    sites = [s for s in sites if s]
    if isinstance(rd, tuple):
        rd = readers_now(rd[1], tuple(rd[2]) + tuple(sites), rd[3])
    if flag is None:
        if len(sites) >= 2: flag = "DUPLICATE"
        elif pin == "-": flag = "UNPINNED"
        else: flag = "-"
    cells = [fid, cat, fact, value, ";".join(sites) if sites else "-", rd, pin, home, flag]
    for c in cells:
        assert "\t" not in c and "\n" not in c, (fid, c)
    rows.append(cells)

LT = "common/types/LogicalTypeId.java"
PT = "common/types/PhysicalTypeId.java"
SLT = "common/compat/ser/SerializedLogicalType.java"
CR = "storage/CatalogReader.java"
COL = "storage/Column.java"

# ---------------- logical type ids
EXPR = {"INTERNAL_ID","BOOL","INT64","STRING","DATE"}
SCAN = {"INT64","INT32","INT16","INT8","UINT64","UINT32","UINT16","UINT8","DOUBLE","FLOAT","DATE","BOOL","STRING","INTERNAL_ID"}
IDXK = {"INT64","DATE","STRING"}
VLAY = {"BOOL","INT64","UINT64","DOUBLE","INT32","UINT32","FLOAT","INT16","UINT16","INT8","UINT8","STRING","INTERNAL_ID","SERIAL","DATE","TIMESTAMP","TIMESTAMP_SEC","TIMESTAMP_MS","TIMESTAMP_NS","TIMESTAMP_TZ","BLOB"}
ARROW = {"BOOL","INT64","UINT64","DOUBLE","INT32","UINT32","FLOAT","INT16","UINT16","INT8","UINT8","SERIAL","DATE","TIMESTAMP","TIMESTAMP_SEC","TIMESTAMP_MS","TIMESTAMP_NS","TIMESTAMP_TZ"}
enum_rx = re.compile(r"^\s+([A-Z0-9_]+)\((\d+), (?:PhysicalTypeId\.([A-Z0-9_]+)|null)\)")
lt_rel = full(LT)
for i, l in enumerate(lines(lt_rel)):
    m = enum_rx.match(l)
    if not m: continue
    name, code, phys = m.group(1), int(m.group(2)), m.group(3) or "none(DECIMAL by precision)"
    sites = [f"{lt_rel}:{i+1}"]
    const = re.search(rf"static final int LOGICAL_{name} =", "\n".join(lines(full(SLT))))
    if const: sites.append(site(SLT, rf"static final int LOGICAL_{name} ="))
    sites.append(site(SLT, rf"case (LOGICAL_{name}|{code}) ->", after=r"String logicalName\(\)"))
    sites.append(site(SLT, rf"(\b{code}\b|>= *\d+ && logicalCode <= \d+)" if False else r"logicalCode", after=r"isKnownLogicalCode\(int", nth=1) if False else None)
    # range line in isKnownLogicalCode
    rng = None
    for j, rl in enumerate(lines(full(SLT))):
        mm = re.search(r"logicalCode >= (\d+) && logicalCode <= (\d+)", rl)
        if mm and int(mm.group(1)) <= code <= int(mm.group(2)): rng = f"{full(SLT)}:{j+1}"
        mm = re.search(r"return logicalCode == (\d+)$", rl.strip()) or re.search(r"logicalCode == (\d+)$", rl.strip())
        if mm and int(mm.group(1)) == code: rng = f"{full(SLT)}:{j+1}"
    sites.append(rng)
    try:
        sites.append(site(CR, rf"case ([0-9, ]*, )?{code}(, [0-9, ]*)? ->", after=r"private static Integer expectedPhysicalType"))
    except SystemExit:
        pass
    if name == "DECIMAL": sites.append(site(CR, r"static final int LOGICAL_DECIMAL ="))
    if code in (34, 42): sites.append(site(COL, rf"case {code}:", after=r"Pairing pairing\("))
    sup = [s for s, S in (("expr", EXPR), ("storage-scan", SCAN), ("index-key", IDXK), ("vector-layout", VLAY), ("arrow-export", ARROW)) if name in S]
    value = f"code={code}; physical={phys}; l4j={'+'.join(sup) if sup else 'vocabulary-only'}"
    rd = readers(rf"LogicalTypeId\.{name}\b|LogicalType\.{name}\b|case [A-Z0-9_, ]*\b{name}\b[A-Z0-9_, ]*->", exclude_defs=[lt_rel], require=r"LogicalTypeId|LogicalType\b")
    pin = tests(rf"LogicalTypeId\.{name}\b|\{{\"{name}\", {code},")
    flag = None
    if name == "DECIMAL":
        flag = "DUPLICATE"
    row(f"TYPE-{name}", "type", f"LogicalTypeId {name}: native code, physical type, Ladybug4j support", value, sites, rd, pin, "Types", flag)

# ---------------- physical type ids
penum = re.compile(r"^\s+([A-Z0-9_]+)\((\d+)\)")
pt_rel = full(PT)
for i, l in enumerate(lines(pt_rel)):
    m = penum.match(l)
    if not m: continue
    name, code = m.group(1), int(m.group(2))
    sites = [f"{pt_rel}:{i+1}", site(SLT, rf"static final int PHYSICAL_{name} ="),
             site(SLT, rf"case (PHYSICAL_{name}|{code}) ->", after=r"String physicalName\(\)")]
    if name in ("LIST", "ARRAY", "STRUCT"):
        sites.append(site(CR, rf"static final int PHYSICAL_{name} ="))
    try:
        sites.append(site(CR, rf"-> {code}; //", after=r"private static Integer expectedPhysicalType"))
    except SystemExit:
        pass
    rd = readers(rf"PhysicalTypeId\.{name}\b|PHYSICAL_{name}\b", exclude_defs=[pt_rel, full(SLT)])
    pin = tests(rf"PhysicalTypeId\.{name}\b|PHYSICAL_{name}\b|physicalCodesMatchTheSerializedVocabulary")
    row(f"TYPE-PHYS-{name}", "type", f"PhysicalTypeId {name} native code", f"code={code}", sites, rd, pin, "Types")

# ---------------- widths
FPB = r"static int fixedPayloadBytes\(int"
FS = r"private static int fixedSize\("
IKW = r"fixedWidthOf\(int code\)"
VL = "processor/VectorLayouts.java"
def w(name, val, sites, flag=None, pinpat=None, extra=""):
    rd = readers(rf"\b{name}\b", require=r"byteWidth|fixedWidth|NATIVE_BYTE_WIDTH|fixedSize|fixedPayloadBytes")
    row(f"TYPE-WIDTH-{name}", "type", f"fixed byte width of physical {name}{extra}", val, sites, rd, tests(pinpat) if pinpat else "-", "Types", flag)
w("BOOL", "1 byte serialized (WAL/index key); 1 bit in vectors (bit-packed)",
  [site(SLT, r"case PHYSICAL_BOOL", after=FPB), site("storage/IndexKeyType.java", r"case 1, 5, 9", after=IKW), site(VL, r"case BOOL ->"), site(COL, r"ValueForm.BOOLEAN, 1", after=r"LOGICAL_BOOL:")], pinpat=r"fixedPayloadBytes|BOOLEAN_BITPACKING")
for n, v, sp in (("INT8",1,"case 1, 5, 9"),("UINT8",1,"case 1, 5, 9"),("INT16",2,"case 4, 8"),("UINT16",2,"case 4, 8"),("INT32",4,"case 3, 7, 12"),("UINT32",4,"case 3, 7, 12"),("FLOAT",4,"case 3, 7, 12"),("INT64",8,"case 2, 6, 11"),("UINT64",8,"case 2, 6, 11"),("DOUBLE",8,"case 2, 6, 11")):
    s = [site(SLT, rf"PHYSICAL_{n}\b", after=FPB), site("storage/IndexKeyType.java", sp, after=IKW), site(VL, rf"case [A-Z0-9, ]*\b{n}\b"), site(COL, rf"ValueForm.INTEGER, {v},", after=rf"LOGICAL_{n}:")]
    if n not in ("FLOAT","DOUBLE","INT8","UINT8"): s.append(site("function/CastRules.java", rf"case [A-Z0-9, ]*\b{n}\b", after=FS))
    if n == "INT64": s += [site("expression/LiteralExpressionEvaluator.java", r"case INT64 ->"), site("storage/IndexKeyType.java", r"IndexKeyType INT64 =")]
    if n == "INT32": s.append(site("expression/FunctionExpressionEvaluator.java", r"case INT32 ->"))
    w(n, f"{v}", s, pinpat=rf"\b{n}\b.*\b{v}\b|fixedWidth\({v}")
w("DATE", "4 (INT32 day count)", [site(COL, r"case 34:", after=r"Pairing pairing\("), site("expression/LiteralExpressionEvaluator.java", r"case DATE ->"), site("storage/IndexKeyType.java", r"IndexKeyType DATE =")], pinpat=r"DATE.*\b4\b", extra=" (logical DATE)")
w("INT128", "16", [site("common/compat/ser/Int128.java", r"NATIVE_BYTE_WIDTH ="), site("function/CastRules.java", r"case INT128, UINT128 -> 16", after=FS), site("storage/IndexKeyType.java", r"default -> 0", after=IKW)],
  flag="DISAGREE: Int128/CastRules say 16; IndexKeyType.fixedWidthOf has no case for code 10 so INT128 keys get width 0 (variable)", pinpat=r"Int128\.NATIVE_BYTE_WIDTH|INT128")
w("UINT128", "16", [site("function/CastRules.java", r"case INT128, UINT128 -> 16", after=FS), site("storage/IndexKeyType.java", r"case 2, 6, 11, 14, 17 -> 8", after=IKW)],
  flag="DISAGREE: CastRules.fixedSize says 16; IndexKeyType.fixedWidthOf maps code 17 (UINT128) to 8", pinpat=r"UINT128")
w("INTERNAL_ID", "16 in-memory AoS (offset,tableId); 8 on disk (offset only)", [site("common/compat/InternalId.java", r"NATIVE_BYTE_WIDTH ="), site(COL, r"ValueForm.INTERNAL_ID, 8", after=r"case 42:"), site("storage/IndexKeyType.java", r"case 2, 6, 11, 14, 17 -> 8", after=IKW), site("processor/RowBuffer.java", r"Kind.INTERNAL_ID, 8")],
  flag="DUPLICATE", pinpat=r"InternalId\.NATIVE_BYTE_WIDTH|NATIVE_BYTE_WIDTH")
w("UUID", "16 (INT128)", [site("common/compat/ser/NativeUuid.java", r"NATIVE_BYTE_WIDTH =")], pinpat=r"NativeUuid")
w("STRING", "variable: Arrow int32 offsets + UTF-8 data in execution; native dictionary offsets+data on disk", [site(VL, r"case STRING ->"), site(COL, r"ValueForm.STRING, 0", after=r"LOGICAL_STRING:"), site("storage/IndexKeyType.java", r"IndexKeyType STRING =")], pinpat=r"utf8\(|VectorLayout.utf8")
w("INTERVAL", "16 (native interval_t months,days,micros)", [], pinpat=None)
rows[-1][8] = "UNPINNED"; rows[-1][3] = "not defined in Java (native 16); VectorLayouts/IndexKeyType treat code 13 as unsupported/width 0"

# alignment, arrow
le_sites = []
for p in MAIN_FILES:
    for j, l in enumerate(lines(p.replace(REPO + "/", ""))):
        if re.search(r"static final ValueLayout\.Of[A-Za-z]+ [A-Z_]+ *=", l) and "LeLayouts." not in l:
            le_sites.append(f"{p.replace(REPO + '/', '')}:{j+1}")
le_sites.sort()
row("TYPE-ALIGNMENT", "type", "value alignment assumed by readers/kernels", "1 (unaligned access everywhere; native fields unaligned)",
    [site("common/vector/LeLayouts.java", r"Explicit little-endian value layouts"), site("common/compat/ser/FormatReader.java", r"without implicit alignment"), site("storage/PageRangeReader.java", r"without alignment")],
    readers(r"_UNALIGNED"), tests(r"[Mm]isaligned|unaligned"), "Types")
row("TYPE-ARROW-BOOL", "type", "Arrow type of a BOOLEAN layout", "ArrowType.Bool (BitVector)", [site("common/vector/ArrowVectorView.java", r"ArrowType.Bool.INSTANCE")],
    readers(r"ArrowVectorView"), tests(r"ArrowVectorView|ArrowType"), "Types")
row("TYPE-ARROW-FIXED", "type", "Arrow type of a FIXED_WIDTH layout", "ArrowType.Int(width*8, signed=true) for widths 1/2/4/8 only",
    [site("common/vector/ArrowVectorView.java", r"new ArrowType.Int\("), site("common/vector/ArrowVectorView.java", r"case 1 -> new TinyIntVector")],
    readers(r"ArrowVectorView"), tests(r"ArrowVectorView|ArrowType"), "Types",
    "DISAGREE: Arrow type derived from layout width only; UINT*, DOUBLE, FLOAT, DATE, TIMESTAMP map to signed Int (no logical-type input)")
row("TYPE-ARROW-UNPUBLISHABLE", "type", "layouts without an Arrow mapping", "UTF8, INTERNAL_ID, UNSUPPORTED rejected via Placeholder", [site("common/vector/ArrowVectorView.java", r"case UTF8, INTERNAL_ID, UNSUPPORTED ->")],
    readers(r"ArrowVectorView"), tests(r"not publishable|ArrowVectorView"), "Types")
row("TYPE-CATEGORY-INTERNAL", "type", "native TypeCategory INTERNAL", "0", [site(SLT, r"CATEGORY_INTERNAL ="), site(CR, r"TYPE_CATEGORY_INTERNAL =")], readers(r"CATEGORY_INTERNAL\b"), tests(r"CATEGORY_INTERNAL|categoryName"), "Types")
row("TYPE-CATEGORY-UDT", "type", "native TypeCategory UDT", "1", [site(SLT, r"CATEGORY_UDT ="), site(CR, r"TYPE_CATEGORY_UDT =")], readers(r"CATEGORY_UDT\b"), tests(r"CATEGORY_UDT|UDT"), "Types")
row("TYPE-SERIALIZED-PREFIX", "type", "serialized LogicalType prefix bytes (logical,physical,category)", "3", [site(SLT, r"NATIVE_PREFIX_BYTES =")], readers(r"NATIVE_PREFIX_BYTES"), tests(r"NATIVE_PREFIX_BYTES"), "decoder-local")
row("TYPE-ALL-VALID-ORDER", "type", "native getAllValidLogicTypeIDs order (overload registration)", "34 ids, INTERNAL_ID..UNION", [site(LT, r"List<LogicalTypeId> ALL_VALID")], readers(r"ALL_VALID\b"), tests(r"ALL_VALID"), "Types")
row("TYPE-SUPPORT-EXPRESSION", "type", "types the binder/expression layer accepts", "INTERNAL_ID,BOOL,INT64,STRING,DATE", [site("function/FunctionRegistry.java", r"Set<LogicalTypeId> BENCHMARK_TYPES"), site("binder/UnsupportedTypes.java", r"INTERNAL_ID, BOOL, INT64, STRING, and DATE"), site("binder/BinderContracts.java", r"queries over INTERNAL_ID, BOOL, "), site("common/CommonContracts.java", r"benchmark expression types INTERNAL_ID, ")],
    readers(r"BENCHMARK_TYPES"), tests(r"BENCHMARK_TYPES|LBJ-binder-unsupported-types"), "Types", "DUPLICATE")
row("TYPE-SUPPORT-STORAGE-SCAN", "type", "logical types the column decoder pairs", "INT64,INT32,INT16,INT8,UINT64,UINT32,UINT16,UINT8,DOUBLE,FLOAT,DATE,BOOL,STRING,INTERNAL_ID", [site(COL, r"private static Pairing pairing\(")], readers(r"Column\b", require=r"storage"), tests(r"ColumnOpenValidationTest|unsupported"), "Types")
row("TYPE-SUPPORT-VECTOR-LAYOUT", "type", "physical types with an execution VectorLayout", "BOOL,INT8..INT64,UINT8..UINT64,FLOAT,DOUBLE,STRING,INTERNAL_ID", [site(VL, r"static VectorLayout of\(LogicalTypeId"), site("expression/LiteralExpressionEvaluator.java", r"private static VectorLayout layoutOf"), site("expression/FunctionExpressionEvaluator.java", r"case BOOL -> VectorLayout")],
    readers(r"VectorLayouts\.of\("), "-", "Types", "DISAGREE: VectorLayouts admits 13 physical types, literal/function evaluators only INT64/DATE/STRING/BOOL/INT32, binder only 5 logical types")
row("TYPE-SUPPORT-INDEX-KEY", "type", "index key types", "INT64,DATE(INT32),STRING", [site("storage/IndexKeyType.java", r"static IndexKeyType of\(int")], readers(r"IndexKeyType"), tests(r"IndexKeyCodec|IndexKeyType"), "Types",
    "DISAGREE: IndexKeyType.of maps every physical INT32 key to DATE, so INT32 and DATE keys are not distinguished")

# ---------------- codecs
CD = "storage/Codecs.java"
for n, c in (("UNCOMPRESSED",0),("INTEGER_BITPACKING",1),("BOOLEAN_BITPACKING",2),("CONSTANT",3)):
    s = [site(CD, rf"static final int {n} ="), site(CD, rf"case {n} -> \"", after=r"String name\(int"), site(CD, rf"{n}\({c}\)"), site("storage/StorageContracts.java", r"the v0.21.1 codec subset")]
    row(f"CODEC-{n}", "codec", f"native CompressionType::{n}", f"{c}; SUPPORTED", s, readers(rf"Codecs\.{n}\b|\b{n}\b", exclude_defs=[full(CD)], require=r"Codec"), tests(rf"Codecs\.{n}\b|\b{n}\b"), "NativeFormat")
row("CODEC-ALP", "codec", "native CompressionType::ALP", "4; metadata decoded, pages rejected (UNSUPPORTED)", [site("storage/StorageMetadataReader.java", r"compressionCode > 4"), site("storage/StorageMetadataReader.java", r"compressionCode == 4\)")],
    readers(r"AlpMetadata"), tests(r"ALP|AlpMetadata"), "NativeFormat", "DUPLICATE")
rows[-1][8] = "DUPLICATE"
row("CODEC-MAX-CODE", "codec", "highest known native compression code", "4", [site("storage/StorageMetadataReader.java", r"compressionCode > 4")], readers(r"compressionCode > 4"), tests(r"unknown compression type"), "NativeFormat", "DUPLICATE")

# ---------------- index kinds
IMR = "storage/IndexMetadataReader.java"
row("INDEX-HASH", "index", "native primary-key hash index type name and storage-info width", "\"HASH\"; 8-byte storage info; NATIVE (F2-HASH)",
    [site("storage/IndexStorageInfo.java", r"return \"HASH\""), site(IMR, r"type.equals\(\"HASH\"\) \|\| type.equals\(\"ART\"\)"), site(IMR, r"\"HASH\"\) && declaration.opaqueStorageBufferSize\(\) == 8"), site("storage/IndexRebuilder.java", r"indexType\(\).equals\(\"HASH\"\) && !info"), site("storage/IndexCapabilities.java", r"NATIVE_HASH =")],
    readers(r"\"HASH\"|HashIndex\b|NATIVE_HASH"), tests(r"\"HASH\""), "NativeFormat")
row("INDEX-ART", "index", "native ART index type name and storage-info width", "\"ART\"; 16-byte storage info; NATIVE (F2-ART)",
    [site("storage/IndexStorageInfo.java", r"return \"ART\""), site(IMR, r"type.equals\(\"HASH\"\) \|\| type.equals\(\"ART\"\)"), site(IMR, r"\"ART\"\) && declaration.opaqueStorageBufferSize\(\) == 16"), site("storage/IndexRebuilder.java", r"!info.indexType\(\).equals\(\"ART\"\)"), site("storage/IndexCapabilities.java", r"NATIVE_ART =")],
    readers(r"\"ART\"|ArtIndex\b|NATIVE_ART"), tests(r"\"ART\""), "NativeFormat")
row("INDEX-OPAQUE", "index", "any other (extension) index type", "IndexStorageInfo.Opaque; SCAN only", [site("storage/IndexStorageInfo.java", r"record Opaque\(")], readers(r"IndexStorageInfo.Opaque|Opaque\("), tests(r"Opaque"), "NativeFormat")
row("INDEX-REBUILT-HASH", "index", "I0 in-memory rebuilt hash index", "REBUILT (I0)", [site("storage/RebuiltHashIndex.java", r"class RebuiltHashIndex")], readers(r"RebuiltHashIndex"), tests(r"RebuiltHashIndex|IndexRebuildTest"), "NativeFormat")
row("INDEX-REBUILT-ORDERED", "index", "I0 in-memory rebuilt ordered (ART-equivalent) index", "REBUILT (I0)", [site("storage/RebuiltOrderedIndex.java", r"class RebuiltOrderedIndex")], readers(r"RebuiltOrderedIndex"), tests(r"RebuiltOrderedIndex|IndexRebuildTest"), "NativeFormat")
for n, c in (("PRIMARY",0),("SECONDARY_NON_UNIQUE",1)):
    row(f"INDEX-CONSTRAINT-{n}", "index", f"native IndexConstraintType::{n}", str(c), [site("storage/IndexConstraintType.java", rf"^\s+{n}\({c}\)")], readers(rf"IndexConstraintType\.{n}\b"), tests(rf"IndexConstraintType\.{n}\b|\b{n}\b.*IndexConstraint"), "NativeFormat")
for n, c in (("BUILTIN",0),("EXTENSION",1)):
    row(f"INDEX-DEFINITION-{n}", "index", f"native IndexDefinitionType::{n}", str(c), [site("storage/IndexDefinitionType.java", rf"^\s+{n}\({c}\)")], readers(rf"IndexDefinitionType\.{n}\b"), tests(rf"IndexDefinitionType\.{n}\b"), "NativeFormat")
for n in ("NATIVE","REBUILT","SCAN"):
    s = [site("storage/IndexAccessMode.java", rf"^\s+{n}\b")]
    if n != "SCAN": s.append(site("planner/IndexAccessMode.java", rf"^\s+{n}\b"))
    fl = "DISAGREE: storage IndexAccessMode has NATIVE/REBUILT/SCAN, planner copy has NATIVE/REBUILT only" if n != "REBUILT" else "DUPLICATE"
    if n == "SCAN": fl = "DISAGREE: present in storage.IndexAccessMode, absent from planner.IndexAccessMode"
    row(f"INDEX-ACCESS-{n}", "index", f"index access mode {n} (honest disclosure)", n, s, readers(rf"IndexAccessMode\.{n}\b"), tests(rf"IndexAccessMode\.{n}\b"), "NativeFormat", fl)
row("INDEX-PK-NAME", "index", "native primary-key index name", "\"_PK\"", [site("processor/PhysicalMapper.java", r"PRIMARY_KEY_INDEX =")], readers(r"\"_PK\"|PRIMARY_KEY_INDEX"), tests(r"\"_PK\""), "NativeFormat")
row("INDEX-HASH-LAYOUT", "index", "native hash index page geometry (headers/page, sub-indexes, slot bytes, fingerprints)", "HEADER_PAGES 2; HEADERS_PER_PAGE 128; SUB_INDEXES 256; SLOT_BYTES 256; FINGERPRINT_CAPACITY 20", [site("storage/HashIndexLayout.java", r"HEADER_PAGES =")], readers(r"HashIndexLayout\."), tests(r"HashIndexLayout|IndexFixtureDifferentialTest"), "decoder-local")
row("INDEX-NULL-HASH", "index", "hash of a NULL key", "0xFFFFFFFFFFFFFFFF (-1)", [site("storage/IndexKeyCodec.java", r"NULL_HASH ="), site("function/string/StringKernels.java", r"NULL_HASH =")], readers(r"NULL_HASH"), tests(r"NULL_HASH"), "NativeFormat")
row("INDEX-MURMUR-MULTIPLIER", "index", "native murmur64 multiplier for key hashing", "0xd6e8feb86659fd93", [site("storage/IndexKeyCodec.java", r"MURMUR_MULTIPLIER ="), site("function/hash/VectorHashFunctions.java", r"MURMUR_MULTIPLIER =")], readers(r"MURMUR_MULTIPLIER"), tests(r"0xd6e8feb86659fd93"), "NativeFormat")
row("INDEX-COMBINE-MULTIPLIER", "index", "native hash-combine multiplier", "0xbf58476d1ce4e5b9", [site("storage/IndexKeyCodec.java", r"COMBINE_MULTIPLIER ="), site("function/string/StringKernels.java", r"COMBINE_MULTIPLIER ="), site("storage/wal/WalChecksum.java", r"WORD_MULTIPLIER =")], readers(r"COMBINE_MULTIPLIER|WORD_MULTIPLIER"), tests(r"0xbf58476d1ce4e5b9"), "NativeFormat")

# ---------------- WAL record types
WR = "storage/wal/WalRecordType.java"
for i, l in enumerate(lines(full(WR))):
    m = re.match(r"^\s+([A-Z_]+)\((\d+)\)", l)
    if m:
        n, c = m.group(1), m.group(2)
        row(f"WAL-RECORD-{n}", "wal", f"native WALRecordType::{n}", c, [f"{full(WR)}:{i+1}"], readers(rf"WalRecordType\.{n}\b|case [A-Z_, ]*\b{n}\b", exclude_defs=[full(WR)], require=r"WalRecordType"), tests(rf"WalRecordType\.{n}\b|\b{n}\b", require=r"WalRecordType|Wal"), "decoder-local")
row("WAL-RECORD-INVALID_RECORD", "wal", "native WALRecordType::INVALID_RECORD (reserved)", "0; no Java constant, rejected as unknown", [], readers(r"WalRecordType\.fromCode|WalRecordType.of"), tests(r"INVALID_RECORD|unknown record type"), "decoder-local")
row("WAL-HEADER-BYTES", "wal", "WAL header native content bytes", "17", [site("storage/wal/WalHeader.java", r"NATIVE_CONTENT_BYTES =")], readers(r"NATIVE_CONTENT_BYTES"), tests(r"NATIVE_CONTENT_BYTES|WalHeaderTest"), "decoder-local")
row("WAL-CHECKSUM-WORD", "wal", "WAL checksum word bytes", "8", [site("storage/wal/WalHeader.java", r"CHECKSUM_WORD_BYTES ="), site("storage/wal/WalChecksum.java", r"WORD_BYTES ="), site("storage/wal/WalFrame.java", r"WORD_BYTES =")], readers(r"CHECKSUM_WORD_BYTES|WORD_BYTES"), tests(r"WalChecksum|WalFixtureChecksumTest"), "decoder-local")
row("WAL-TABLE-TYPE", "wal", "native TableType codes in WAL payloads", "UNKNOWN 0, NODE 1, REL 2, FOREIGN 5", [site("storage/wal/WalPayloadDecoder.java", r"TABLE_TYPE_UNKNOWN =")], readers(r"TABLE_TYPE_"), tests(r"TABLE_TYPE|WalRecordTest"), "NativeFormat")
row("WAL-REL-DIRECTION", "wal", "native RelDataDirection codes", "FWD 0, BWD 1 (invalid 255; binder BOTH 2)", [site("storage/wal/WalPayloadDecoder.java", r"DIRECTION_FWD ="), site("storage/RelDirection.java", r"FWD\(0\)"), site("binder/GraphPatternBinder.java", r"STORAGE_FWD =")], readers(r"DIRECTION_FWD|RelDirection\.FWD|STORAGE_FWD"), tests(r"RelDirection\.FWD|DIRECTION_FWD"), "NativeFormat")
for n in ("NONE","FINAL"):
    pass

# ---------------- support levels
SS = "common/support/SupportStatus.java"
for n in ("IMPLEMENTED","PARTIAL","PLACEHOLDER"):
    fl = None
    if n == "IMPLEMENTED": fl = "DISAGREE: change-28 proposal names the type support levels SUPPORTED/PARTIAL/PLACEHOLDER; code uses IMPLEMENTED"
    row(f"SUPPORT-LEVEL-{n}", "support-level", f"SupportStatus.{n}", n, [site(SS, rf"^\s+{n}\b")], readers(rf"SupportStatus\.{n}\b|\b(implemented|partial|placeholder)\(", exclude_defs=[full(SS)]), tests(rf"SupportStatus\.{n}\b"), "Types", fl)
for lvl, s in (("F0", [site("storage/FormatInspector.java", r"COMPATIBILITY_LEVEL = \"F0\""), site("storage/wal/WalInspector.java", r"PREREQUISITE_LEVEL = \"F0\"")]),
               ("W0", [site("storage/wal/WalInspector.java", r"COMPATIBILITY_LEVEL = \"W0\"")]),
               ("F1", [site("storage/FormatInspector.java", r"F1_METADATA_SCOPE =")]),
               ("I0", [site("storage/FormatInspector.java", r"\"I0\"")]),
               ("F2-HASH", []), ("F2-ART", []), ("Q1", [])):
    pin = tests(rf"\"{lvl}\"")
    fl = None
    if lvl == "F0": fl = "DUPLICATE"
    if not s: fl = "UNPINNED"
    v = f"{lvl} (openspec/README.md capability level)" + ("" if s else "; no Java constant")
    row(f"SUPPORT-LEVEL-{lvl}", "support-level", f"capability level {lvl}", v, s, readers({"F0": r"FormatInspector\.COMPATIBILITY_LEVEL|PREREQUISITE_LEVEL", "W0": r"WalInspector\.COMPATIBILITY_LEVEL", "F1": r"F1_METADATA_SCOPE"}.get(lvl, rf"\"{lvl}\"") if s else r"$^"), pin, "NativeFormat", fl)
WI = "storage/wal/WalInspector.java"
for n in ("DECODED","PARTIAL","OPAQUE"):
    row(f"SUPPORT-WAL-PAYLOAD-{n}", "support-level", f"WalInspector.PayloadSupport.{n}", n, [site(WI, rf"^\s+{n}\b", after=r"enum PayloadSupport")], readers(rf"PayloadSupport\.{n}\b"), tests(rf"PayloadSupport\.{n}\b"), "decoder-local")
VC = "function/VectorCapability.java"
for n, c in (("SCALAR_ONLY",10),("BYTE_STRING_KERNEL",20),("PRIMITIVE_LANES",30)):
    row(f"SUPPORT-VECTOR-{n}", "support-level", f"function VectorCapability.{n}", str(c), [site(VC, rf"{n}\({c}\)")], readers(rf"VectorCapability\.{n}\b"), tests(rf"VectorCapability\.{n}\b"), "decoder-local")

# ---------------- format
SC = "storage/SystemConfig.java"
row("FMT-STORAGE-VERSION", "format", "native storage version", "47", [site("storage/DatabaseHeader.java", r"STORAGE_VERSION = 47")], readers(r"STORAGE_VERSION"), tests(r"STORAGE_VERSION|assertEquals\(47"), "NativeFormat")
row("FMT-NATIVE-TAG", "format", "pinned native tag", "v0.21.1", [site("storage/FormatInspector.java", r"NATIVE_TAG ="), site("storage/wal/WalInspector.java", r"NATIVE_TAG ="), site("function/FunctionRegistry.java", r"VERSION = \"ladybug4j-functions-v0.21.1")], readers(r"NATIVE_TAG|v0\.21\.1"), tests(r"NATIVE_TAG"), "NativeFormat")
row("FMT-MAGIC", "format", "database header magic bytes", "'L','B','U','G'", [site("storage/DatabaseHeader.java", r"MAGIC = \{")], readers(r"\bMAGIC\b|LBUG"), tests(r"LBUG|magic"), "NativeFormat")
row("FMT-HEADER-FORMAT-VERSION", "format", "database header format version", "2", [site("storage/DatabaseHeader.java", r"HEADER_FORMAT_VERSION =")], readers(r"HEADER_FORMAT_VERSION"), tests(r"HEADER_FORMAT_VERSION|DatabaseHeaderFormatTest"), "decoder-local")
row("FMT-HEADER-BYTES", "format", "database header byte width", "49", [site("storage/DatabaseHeader.java", r"NATIVE_BYTE_WIDTH =")], readers(r"DatabaseHeader\.NATIVE_BYTE_WIDTH"), tests(r"DatabaseHeader\.NATIVE_BYTE_WIDTH"), "decoder-local")
row("FMT-PAGE-SIZE", "format", "native page size", "4096", [site(SC, r"PAGE_SIZE = 4096")], readers(r"PAGE_SIZE\b", exclude_defs=[full(SC)]), tests(r"PAGE_SIZE"), "NativeFormat")
row("FMT-NODE-GROUP-SIZE", "format", "native node-group size (rows)", "131072 (1<<17 rows)", [site(SC, r"NODE_GROUP_SIZE = 131072"), site(SC, r"131072-page node groups"), site("storage/StorageContracts.java", r"131072-page node groups")],
    readers(r"NODE_GROUP_SIZE\b", exclude_defs=[full(SC)]), tests(r"NODE_GROUP_SIZE"), "NativeFormat", "DISAGREE: SystemConfig and StorageContracts prose say 131072-page node groups; native NODE_GROUP_SIZE counts rows")
row("FMT-CHUNKED-NODE-GROUP-CAPACITY", "format", "native CHUNKED_NODE_GROUP_CAPACITY", "min(2048, NODE_GROUP_SIZE)", [site("processor/NodeScanMorsels.java", r"static final int ALIGNMENT =")], readers(r"NodeScanMorsels\.ALIGNMENT|ALIGNMENT\b", require=r"NodeScanMorsels"), "-", "NativeFormat")
row("FMT-ENDIANNESS", "format", "little-endian byte order of native and Arrow buffers", "LITTLE_ENDIAN (one ValueLayout per file, not shared)", [site("common/support/PlatformSupport.java", r"byteOrder != ByteOrder.LITTLE_ENDIAN")] + le_sites,
    readers(r"ByteOrder\.LITTLE_ENDIAN"), tests(r"LITTLE_ENDIAN|requireSupported"), "NativeFormat", "DUPLICATE")
row("FMT-PLATFORM", "format", "supported platform (LP64)", "x86-64 Linux/POSIX little-endian", [site("common/support/PlatformSupport.java", r"arch.equals\(\"amd64\"\)")], readers(r"PlatformSupport"), tests(r"PlatformSupport|UnsupportedPlatformException"), "NativeFormat")
row("FMT-NULL-MASK-POLARITY", "format", "native null mask polarity and the inversion rule", "native bit 1 = NULL; Arrow bit 1 = valid; invert once at decode", [site("common/vector/Validity.java", r"public static boolean invertNativeNullMask"), site("common/vector/Validity.java", r"public static boolean copyInverted"), site("storage/Codecs.java", r"private static boolean storeBit")],
    readers(r"invertNativeNullMask|copyInverted|importNativeNullMask|decodeBits"), tests(r"invertNativeNullMask|copyInverted|importNativeNullMask"), "NativeFormat", "DUPLICATE")
row("FMT-BIT-ORDER", "format", "bitmap bit order", "LSB-first in little-endian 64-bit words (native NullMask order)", [site("storage/Codecs.java", r"LSB-first inside little-endian 64-bit words \(native NullMask"), site("common/vector/Validity.java", r"WORD = LeLayouts.LONG")], readers(r"Validity\."), tests(r"ValidityTest|BOOLEAN_BITPACKING"), "NativeFormat")
row("FMT-VALIDITY-TAIL", "format", "unused validity tail bits", "zeroed before exposure", [site("common/vector/Validity.java", r"[Tt]ail")], readers(r"Validity\."), tests(r"[Tt]ail"), "NativeFormat")
row("FMT-PAGE-PADDING", "format", "catalog/metadata page padding", "trailing bytes of a section page are unverified zero/recycled padding, never interpreted", [site("catalog/Catalog.java", r"padding"), site(CR, r"zero page padding")], readers(r"padding"), tests(r"padding"), "NativeFormat")
row("FMT-INVALID-PAGE-IDX", "format", "native INVALID_PAGE_IDX", "0xFFFFFFFF (-1 as int)", [site("storage/PageRange.java", r"INVALID_PAGE_IDX =")], readers(r"INVALID_PAGE_IDX|INVALID_PAGE\b"), tests(r"INVALID_PAGE_IDX"), "NativeFormat")
row("FMT-INVALID-ID", "format", "native INVALID_TABLE_ID / INVALID_OFFSET / invalid OID / invalid transaction", "-1 (UINT64_MAX)", [site("common/compat/InternalId.java", r"INVALID_TABLE_ID ="), site("common/compat/InternalId.java", r"INVALID_OFFSET ="), site("catalog/CatalogEntryId.java", r"INVALID ="), site("storage/CommittedVisibility.java", r"INVALID_TRANSACTION =")], readers(r"INVALID_TABLE_ID|INVALID_OFFSET|CatalogEntryId\.INVALID|INVALID_TRANSACTION"), tests(r"INVALID_TABLE_ID|INVALID_OFFSET|INVALID_TRANSACTION"), "NativeFormat")
row("FMT-INTERNAL-ID-AOS", "format", "native internalID_t byte layout", "16 bytes AoS: offset u64 then tableId u64", [site("common/compat/InternalId.java", r"NATIVE_BYTE_WIDTH =")], readers(r"InternalId\.NATIVE_BYTE_WIDTH|InternalId\.(decode|read)"), tests(r"InternalId\.NATIVE_BYTE_WIDTH|InternalIdTest"), "NativeFormat")
row("FMT-INT128-WIDTH", "format", "native int128_t width (also UUID)", "16", [site("common/compat/ser/Int128.java", r"NATIVE_BYTE_WIDTH ="), site("storage/StorageMetadataReader.java", r"STORAGE_VALUE_BYTES = 16")], readers(r"Int128\.NATIVE_BYTE_WIDTH|STORAGE_VALUE_BYTES"), tests(r"Int128"), "NativeFormat")
row("FMT-BOOL-WIRE", "format", "serialized bool byte values", "0 false, 1 true", [site("common/compat/ser/FormatReader.java", r"BOOL_FLAG_FALSE ="), site("common/compat/ser/FormatReader.java", r"BOOL_FLAG_TRUE =")], readers(r"BOOL_FLAG_|readBool"), tests(r"readBool|FormatPrimitiveFixturesTest"), "NativeFormat", "-")
row("FMT-NODE-GROUP-FORMAT", "format", "node-group format tag (REGULAR/CSR)", "0 REGULAR, 1 CSR", [site("storage/StorageMetadataReader.java", r"FORMAT_REGULAR ="), site("storage/StorageMetadataReader.java", r"FORMAT_CSR =")], readers(r"FORMAT_REGULAR|FORMAT_CSR"), tests(r"FORMAT_CSR|FORMAT_REGULAR"), "decoder-local", "-")
row("FMT-HLL-REGISTERS", "format", "HyperLogLog register count / bytes", "64", [site("storage/HyperLogLog.java", r"REGISTER_COUNT ="), site("storage/StorageMetadataReader.java", r"HLL_BYTES =")], readers(r"REGISTER_COUNT|HLL_BYTES"), tests(r"HyperLogLog|REGISTER_COUNT"), "NativeFormat")
row("FMT-DELETED-VERSIONS-SLOTS", "format", "per-vector deletion-version slots", "2048 (= DEFAULT_VECTOR_CAPACITY)", [site("storage/StorageMetadata.java", r"DELETED_VERSIONS_SLOTS =")], readers(r"DELETED_VERSIONS_SLOTS"), tests(r"DELETED_VERSIONS_SLOTS"), "decoder-local")
row("FMT-EXPRESSION-TYPE-CODES", "format", "native ExpressionType codes (catalog defaults, zone-map predicates)", "EQUALS 10..LESS_THAN_EQUALS 15, IS_NULL 50, IS_NOT_NULL 51, PROPERTY 60, LITERAL 70, VARIABLE 90, PARAMETER 100, FUNCTION 110, SUBQUERY 190, CASE_ELSE 200",
    [site("parser/expression/ExpressionType.java", r"EQUALS\(10\)"), site("storage/ColumnPredicate.java", r"EQUALS = 10"), site(CR, r"EXPRESSION_LITERAL = 70")], readers(r"ExpressionType\.|EXPRESSION_LITERAL|ColumnPredicate\.EQUALS"), tests(r"ExpressionType\.EQUALS|ColumnPredicate\.EQUALS"), "NativeFormat")
row("FMT-PARTITION-METHOD", "format", "native partition method codes", "HASH 0, RANGE 1, LIST 2", [site("catalog/CatalogEntry.java", r"case 0 -> \"HASH\"")], readers(r"methodName\(\)"), tests(r"methodName|\"RANGE\""), "decoder-local")

# ---------------- catalog
TG = "catalog/CatalogEntryTags.java"
for i, l in enumerate(lines(full(TG))):
    m = re.search(r"public static final int ([A-Z_]+) = (\d+);", l)
    if m:
        n, c = m.group(1), m.group(2)
        row(f"CATALOG-TAG-{n}", "catalog", f"native CatalogEntryType::{n}_ENTRY tag", c, [f"{full(TG)}:{i+1}"], readers(rf"CatalogEntryTags\.{n}\b|case [A-Z_, ]*\b{n}\b", exclude_defs=[full(TG)], require=r"CatalogEntryTags"), tests(rf"CatalogEntryTags\.{n}\b"), "NativeFormat")
KD = "catalog/CatalogEntryKind.java"
for i, l in enumerate(lines(full(KD))):
    m = re.match(r"^\s+([A-Z_]+)\((\d+)\)", l)
    if m:
        n, c = m.group(1), m.group(2)
        row(f"CATALOG-KIND-{n}", "catalog", f"Ladybug4j CatalogEntryKind.{n} (internal grouping, not native tag)", c, [f"{full(KD)}:{i+1}"], readers(rf"CatalogEntryKind\.{n}\b"), tests(rf"CatalogEntryKind\.{n}\b"), "decoder-local")
row("CATALOG-INTERNAL-OID-START", "catalog", "native internal catalog set start OID", "1<<63", [site("catalog/CatalogSet.java", r"INTERNAL_SET_START_OID =")], readers(r"INTERNAL_SET_START_OID"), tests(r"INTERNAL_SET_START_OID"), "NativeFormat")

# ---------------- limits
def lim(fid, fact, val, sites, rpat, tpat, home="Limits", flag=None):
    row(fid, "limit", fact, val, sites, readers(rpat) if rpat else "0: -", tests(tpat) if tpat else "-", home, flag)
VLO = "common/vector/VectorLayout.java"
lim("LIMIT-VECTOR-CAPACITY", "default vector/batch capacity", "2048 (1<<11)",
    [site(SC, r"DEFAULT_VECTOR_CAPACITY = 2048"), site(VLO, r"DEFAULT_CAPACITY = 2048"), site("processor/ResultCollector.java", r"BLOCK = 2048"), site("processor/FactorizedTableScan.java", r"MORSEL_ROWS = 2048"), site("processor/RowBuffer.java", r"INITIAL_ROWS = 2048"), site("storage/wal/WalPayloadDecoder.java", r"MAX_DECODED_VALUES = 2048"), site("storage/CommittedVisibility.java", r"row >> 11")],
    r"DEFAULT_VECTOR_CAPACITY|VectorLayout\.DEFAULT_CAPACITY", r"DEFAULT_VECTOR_CAPACITY|DEFAULT_CAPACITY", flag="DUPLICATE")
lim("LIMIT-VECTOR-MAX-CAPACITY", "maximum vector capacity", "1_000_000_000", [site(VLO, r"MAX_CAPACITY = 1_000_000_000")], r"MAX_CAPACITY\b", r"checkCapacity|MAX_CAPACITY")
lim("LIMIT-MAX-FIXED-BYTE-WIDTH", "maximum fixed byte width of a layout", "64", [site(VLO, r"MAX_BYTE_WIDTH = 64")], r"MAX_BYTE_WIDTH", r"fixed byte width must be between")
lim("LIMIT-STRING-INLINE", "native string_t inline/prefix lengths", "not defined in Java (native PREFIX_LENGTH 4, INLINED_SUFFIX_LENGTH 8, SHORT_STR 12); execution uses Arrow offsets+data", [], None, None, flag="UNPINNED")
lim("LIMIT-MAX-STRING-BYTES", "maximum decoded string length", "catalog 1 MiB; WAL 64 KiB; ART prefix 1 MiB; encoded index key 16 MiB",
    [site(CR, r"MAX_STRING_BYTES = 1 << 20"), site("storage/wal/WalPayloadDecoder.java", r"MAX_STRING_BYTES = 64 \* 1024"), site("storage/ArtPageStream.java", r"MAX_PREFIX_BYTES ="), site("storage/IndexKeyCodec.java", r"MAX_ENCODED_KEY_BYTES =")],
    r"MAX_STRING_BYTES|MAX_PREFIX_BYTES|MAX_ENCODED_KEY_BYTES", r"MAX_STRING_BYTES", flag="DISAGREE: string length bound is 1 MiB in CatalogReader, 64 KiB in WalPayloadDecoder, 16 MiB for index keys; no single max-string limit")
lim("LIMIT-QUERY-TIMEOUT", "default query timeout", "10 min", [site("processor/ExecutionOptions.java", r"DEFAULT_QUERY_TIMEOUT =")], r"DEFAULT_QUERY_TIMEOUT|queryTimeout\(\)", r"queryTimeout|ExecutionTimeoutException")
lim("LIMIT-JOIN-TIMEOUT", "default hash-join build wait", "30 s", [site("processor/ExecutionOptions.java", r"DEFAULT_JOIN_TIMEOUT =")], r"DEFAULT_JOIN_TIMEOUT|joinTimeout\(\)", r"joinTimeout")
lim("LIMIT-CODEGEN-COMPILE-TIMEOUT", "default codegen compile timeout", "30 s (unnamed literal)", [site("codegen/CodegenOptions.java", r"Duration.ofSeconds\(30\)")], r"compileTimeout\(\)", r"compileTimeout")
lim("LIMIT-STATISTICS-LOCK-WAIT", "planner statistics lock wait", "2 min", [site("main/PlannerStatisticsCollector.java", r"DEFAULT_LOCK_WAIT =")], r"DEFAULT_LOCK_WAIT", r"DEFAULT_LOCK_WAIT")
lim("LIMIT-INDEX-LOAD-WAIT", "index load wait", "2 min", [site("storage/IndexStore.java", r"DEFAULT_LOAD_WAIT =")], r"DEFAULT_LOAD_WAIT", r"DEFAULT_LOAD_WAIT")
lim("LIMIT-TASK-POLL", "task poll interval", "20 ms", [site("processor/Task.java", r"POLL_NANOS =")], r"POLL_NANOS", None)
lim("LIMIT-QUERY-MEMORY", "default per-query memory limit", "4 GiB", [site("main/DatabaseOptions.java", r"DEFAULT_QUERY_MEMORY_LIMIT =")], r"DEFAULT_QUERY_MEMORY_LIMIT", r"DEFAULT_QUERY_MEMORY_LIMIT|queryMemoryLimit")
lim("LIMIT-CREDIT-CHUNK", "max worker credit chunk", "1 MiB", [site("common/memory/MemoryGovernor.java", r"MAX_CREDIT_CHUNK_BYTES =")], r"MAX_CREDIT_CHUNK_BYTES", None)
lim("LIMIT-PAGE-FRAMES", "default page frame count", "64", [site("storage/PageFrames.java", r"DEFAULT_FRAME_COUNT =")], r"DEFAULT_FRAME_COUNT", r"PageFrames")
lim("LIMIT-POOL-RETENTION", "DataChunkPool retention factor", "4", [site("common/vector/DataChunkPool.java", r"DEFAULT_RETENTION_FACTOR =")], r"DEFAULT_RETENTION_FACTOR", None)
lim("LIMIT-JOIN-MAX-ROWS", "hash join table max rows", "Integer.MAX_VALUE - 1", [site("processor/JoinHashTable.java", r"MAX_ROWS =")], r"JoinHashTable\.MAX_ROWS|MAX_ROWS\b", r"JOIN_ROW_LIMIT|MAX_ROWS")
lim("LIMIT-JOIN-CHUNK-SHIFT", "default join chunk shift", "14", [site("processor/ExecutionOptions.java", r"DEFAULT_JOIN_CHUNK_SHIFT =")], r"DEFAULT_JOIN_CHUNK_SHIFT|joinChunkShift", r"joinChunkShift")
lim("LIMIT-DIRECT-JOIN-DENSITY", "default direct-join density", "4", [site("processor/ExecutionOptions.java", r"DEFAULT_DIRECT_JOIN_DENSITY =")], r"DEFAULT_DIRECT_JOIN_DENSITY|directJoinDensity", r"directJoinDensity")
lim("LIMIT-MORSELS-PER-THREAD", "node scan morsels per thread", "8", [site("processor/NodeScanMorsels.java", r"MORSELS_PER_THREAD_TARGET =")], r"MORSELS_PER_THREAD_TARGET", None)
lim("LIMIT-CODEGEN-DEFAULTS", "codegen tiered threshold / cache capacity / max source chars", "2 / 256 / 200000 (unnamed literals)", [site("codegen/CodegenOptions.java", r"^\s+2,$", after=r"static CodegenOptions defaults")], r"cacheCapacity\(\)|maxSourceChars\(\)|tieredThreshold\(\)", r"maxSourceChars|cacheCapacity")
lim("LIMIT-CODEGEN-NODES-PER-RUN", "nodes per generated method", "64", [site("codegen/CodegenOptions.java", r"MAX_NODES_PER_RUN =")], r"MAX_NODES_PER_RUN", r"MAX_NODES_PER_RUN")
lim("LIMIT-CODEGEN-ABI", "codegen ABI version", "templates 2; function overload 1; runtime StringOps/VectorOps 1 (separate version counters, not one ABI)", [site("codegen/CodegenTemplates.java", r"ABI_VERSION = 2"), site("function/FunctionOverload.java", r"CODEGEN_ABI_VERSION ="), site("codegen/runtime/StringOps.java", r"VERSION = 1"), site("codegen/runtime/VectorOps.java", r"VERSION = 1")], r"ABI_VERSION|CODEGEN_ABI_VERSION", r"ABI_VERSION", home="decoder-local", flag="-")
lim("LIMIT-PLANNER-DP-LEVEL", "native MAX_LEVEL_TO_PLAN_EXACTLY", "7", [site("planner/JoinOrderEnumerator.java", r"MAX_LEVEL_TO_PLAN_EXACTLY =")], r"MAX_LEVEL_TO_PLAN_EXACTLY", r"MAX_LEVEL_TO_PLAN_EXACTLY")
lim("LIMIT-PLANNER-SUBGRAPHS", "native MAX_NUM_SUBGRAPH", "128", [site("planner/JoinOrderEnumerator.java", r"MAX_NUM_SUBGRAPH =")], r"MAX_NUM_SUBGRAPH", r"MAX_NUM_SUBGRAPH")
lim("LIMIT-PLANNER-PLANS", "native MAX_NUM_PLANS per subgraph", "16", [site("planner/CanonicalRetention.java", r"MAX_NUM_PLANS =")], r"MAX_NUM_PLANS", r"MAX_NUM_PLANS")
lim("LIMIT-SIP-MIN-EXTEND", "min extend output for probe-to-build SIP", "10000", [site("optimizer/HashJoinSipOptimizer.java", r"MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP =")], r"MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP", None)
lim("LIMIT-DATE-RANGE", "DATE year range", "-290307..294247", [site("function/scalar/DateParser.java", r"MIN_YEAR ="), site("function/scalar/DateParser.java", r"MAX_YEAR =")], r"MIN_YEAR|MAX_YEAR", r"MIN_YEAR|MAX_YEAR|294247", home="Types", flag="-")
for n, rx, v in (("CATALOG-MAX-ENTRIES","MAX_ENTRIES_PER_SET","1<<20"),("CATALOG-MAX-PROPERTIES","MAX_PROPERTIES","1<<16"),("CATALOG-MAX-REL-INFOS","MAX_REL_INFOS","1<<16"),("CATALOG-MAX-INDEX-AUX","MAX_INDEX_AUX_BYTES","1<<20"),("CATALOG-MAX-ARGUMENTS","MAX_ARGUMENTS","1<<12"),("CATALOG-MAX-CASE-ALTERNATIVES","MAX_CASE_ALTERNATIVES","1<<12")):
    lim(f"LIMIT-{n}", f"CatalogReader bound {rx}", v, [site(CR, rf"{rx} =")], rf"\b{rx}\b", rf"\b{rx}\b", home="decoder-local", flag=None)
for n, rx, v in (("META-MAX-GROUPS","MAX_GROUPS","1<<20"),("META-MAX-SEGMENTS","MAX_SEGMENTS","1<<16"),("META-MAX-VECTORS","MAX_VECTORS","1<<16"),("META-MAX-INDEXES","MAX_INDEXES","1<<16"),("META-MAX-PAGE-MANAGER","MAX_PAGE_MANAGER_ENTRIES","1<<24")):
    lim(f"LIMIT-{n}", f"StorageMetadataReader bound {rx}", v, [site("storage/StorageMetadataReader.java", rf"{rx} =")], rf"\b{rx}\b", rf"\b{rx}\b", home="decoder-local")
for n, rx, v in (("WAL-MAX-PAYLOAD","MAX_DECODED_PAYLOAD_BYTES","8 MiB"),("WAL-MAX-VECTORS","MAX_DECODED_VECTORS","4096"),("WAL-MAX-TYPE-DEPTH","MAX_LOGICAL_TYPE_DEPTH","32"),("WAL-MAX-STRUCT-FIELDS","MAX_STRUCT_FIELDS","2048"),("WAL-MAX-VALUE-CHILDREN","MAX_VALUE_CHILDREN","8192")):
    f = "storage/wal/WalInspector.java" if rx == "MAX_DECODED_PAYLOAD_BYTES" else "storage/wal/WalPayloadDecoder.java"
    lim(f"LIMIT-{n}", f"WAL decoder bound {rx}", v, [site(f, rf"{rx} =")], rf"\b{rx}\b", rf"\b{rx}\b", home="decoder-local")
lim("LIMIT-CSR-MAX-HEADER-VALUES", "CSR header value bound", "NODE_GROUP_SIZE (alias)", [site("storage/CsrGroup.java", r"MAX_HEADER_VALUES =")], r"MAX_HEADER_VALUES", r"MAX_HEADER_VALUES", home="decoder-local", flag="-")

OVR = {"FMT-INVALID-ID": "-", "FMT-BIT-ORDER": "-", "FMT-PAGE-PADDING": "-", "FMT-INT128-WIDTH": "-"}
for r in rows:
    if r[0] in OVR: r[8] = OVR[r[0]] if r[6] != "-" else "UNPINNED"
HDR = "fact_id\tcategory\tfact\tvalue\tdefinition_sites\treaders\tpinning_test\tproposed_home\tflag"
out = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "contract-facts.tsv")
ids = [r[0] for r in rows]
assert len(ids) == len(set(ids)), [i for i in ids if ids.count(i) > 1]
with open(out, "w", encoding="utf-8") as f:
    f.write(HDR + "\n")
    for r in rows:
        assert len(r) == 9
        f.write("\t".join(r) + "\n")
print(len(rows))
