#!/usr/bin/env python3
"""Generate the stage-10 index fixtures and their compatibility manifest.

Stdlib-only.  The database is created by the released Ladybug v0.22.1 CLI oracle recorded in
.build-cache/oracle-v0.22.1/oracle-identity.json.  The checked-in independent decoder
(tools/index-reference-decoder.py) reads the resulting catalog/metadata and the native hash/ART
bytes, produces ordered key-to-offset facts, and this generator records them together with native
CSV query captures, mutation offsets for negative fixtures, and a required-case checklist.

Usage:
    python3 tools/generate-index-fixtures.py           # (re)generate fixtures + manifest
    python3 tools/generate-index-fixtures.py --check   # verify hashes, mutations, and coverage
    python3 tools/generate-index-fixtures.py --database index-int-keys-db
                                                       # rebuild only the integer-key database
"""

from __future__ import annotations

import argparse
import csv
import datetime as dt
import hashlib
import importlib.util
import io
import json
import shutil
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
ORACLE_DIR = REPO / ".build-cache/oracle-v0.22.1"
IDENTITY = ORACLE_DIR / "oracle-identity.json"
FIXTURE_ROOT = REPO / "fixtures/native-v49/indexes"
MANIFEST = FIXTURE_ROOT / "index-manifest.json"
DECODER_PATH = REPO / "tools/index-reference-decoder.py"

PAGE_SIZE = 4096
TARGET_TAG = "v0.22.1"
TARGET_COMMIT = "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928"
ORACLE_VERSION = "Lbug 0.22.1"
DB_NAME = "index-db"
SIZE_BUDGET = 8 * 1024 * 1024
PERSON_ROWS = 400
CHAIN_KEYS = [1745, 23256, 53123, 80555, 89714, 104349, 116461, 122162, 125148,
              143597, 148750, 150037, 169312, 185414, 215082, 225763, 228273,
              232922, 247907, 250809, 254717, 258112, 275109, 296777]

FIRST_NAMES = ["Alice", "Bob", "Carol", "Dave", "Eve", "Frank", "Grace", "Heidi"]
LAST_NAMES = ["Smith", "Jones", "Brown"]
PLACES = ["Paris", "London", "New York"]
TAGS = ["TagA", "TagB", "TagA", "TagC"]
COMMENT_LENGTHS = [0, 1, 17, 17, 1000, 9223372036854775807, -5, -9223372036854775808]
EDGE_ROWS = [(-9223372036854775808, "min"), (-1, "minus"), (0, "zero"),
             (9223372036854775807, "max")]
STRING_PK_ROWS = [("alpha", 1), ("beta", 2), ("gamma", 3), ("delta", 4)]
# Native rejects a NUL character in a string value, so 0x01 is the only escaped byte a stored
# ART key can carry.
ESCAPED_VALUES = ["a", "a\x01", "a\x01b", "ab", "\x01", "b", "a\x01"]
LONE_VALUES = ["only"]
SECONDARY_INDEXES = [
    ("personFirstName", "Person", "firstName"),
    ("personLastName", "Person", "lastName"),
    ("personBirthday", "Person", "birthday"),
    ("placeName", "Place", "name"),
    ("tagName", "Tag", "name"),
    ("commentLength", "Comment", "length"),
    ("emptyValue", "Empty", "value"),
    ("escapedValue", "Escaped", "value"),
    ("loneValue", "Lone", "value"),
]


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    return sha256_bytes(path.read_bytes())


def die(message: str) -> None:
    print(f"error: {message}", file=sys.stderr)
    raise SystemExit(1)


def load_decoder():
    spec = importlib.util.spec_from_file_location("index_reference_decoder", DECODER_PATH)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def oracle_binary() -> Path:
    identity = json.loads(IDENTITY.read_text())
    path = REPO / identity["binaryPath"]
    if not path.is_file():
        die(f"oracle binary is missing: {path}")
    result = subprocess.run([str(path), "--version"], capture_output=True, text=True,
                            timeout=30, check=False)
    if result.returncode != 0 or result.stdout.strip() != ORACLE_VERSION:
        die(f"oracle version mismatch: {result.stdout!r} / {result.stderr!r}")
    return path


def run_script(binary: Path, db: Path, history: Path, script: str) -> None:
    result = subprocess.run(
        [str(binary), str(db), "-i", str(history.parent / "build.cypher"), "-p", str(history)],
        capture_output=True, text=True, timeout=300, check=False)
    if result.returncode != 0:
        die(f"native fixture build failed with exit {result.returncode}: {result.stderr[-2000:]}")


def run_query(binary: Path, db: Path, history: Path, statement: str):
    script = ":mode csv\n" + statement + "\n:quit\n"
    result = subprocess.run(
        [str(binary), str(db), "-r", "-b", "-p", str(history)],
        input=script, capture_output=True, text=True, timeout=120, check=False)
    if result.returncode != 0:
        die(f"native query failed with exit {result.returncode}: {result.stderr[-2000:]}")
    lines = result.stdout.splitlines()
    try:
        start = lines.index("mode set as csv") + 1
    except ValueError:
        die(f"native query output lacks the CSV marker: {result.stdout[:500]!r}")
    rows = []
    for line in lines[start:]:
        if not line or line.startswith("(") or line.startswith("Time:"):
            break
        rows.append(line)
    if len(rows) < 1:
        die(f"native query output has no header: {result.stdout[:500]!r}")
    parsed = list(csv.reader(io.StringIO("\n".join(rows))))
    return parsed[0], parsed[1:]


def iso_date(epoch_day: int) -> str:
    return (dt.date(1970, 1, 1) + dt.timedelta(days=epoch_day)).isoformat()


def epoch_day(iso: str) -> int:
    return dt.date.fromisoformat(iso).toordinal() - dt.date(1970, 1, 1).toordinal()


def person_birthday(i: int) -> dt.date:
    return dt.date(1950, 1, 1) + dt.timedelta(days=(i % 120) * 185)


def cypher_escape(value: str) -> str:
    """A Cypher string literal body; control characters use the \\uXXXX escape."""
    return "".join(f"\\u{ord(c):04x}" if ord(c) < 0x20 else c for c in value)


def build_script() -> str:
    lines = [
        "CREATE NODE TABLE Person(ID INT64 PRIMARY KEY, firstName STRING, lastName STRING, birthday DATE);",
        "CREATE NODE TABLE Place(ID INT64 PRIMARY KEY, name STRING);",
        "CREATE NODE TABLE Tag(ID INT64 PRIMARY KEY, name STRING);",
        "CREATE NODE TABLE Comment(ID INT64 PRIMARY KEY, length INT64);",
        "CREATE NODE TABLE Edge(ID INT64 PRIMARY KEY, name STRING);",
        "CREATE NODE TABLE Empty(ID INT64 PRIMARY KEY, value STRING);",
        "CREATE NODE TABLE StringPk(ID STRING PRIMARY KEY, value INT64);",
        "CREATE NODE TABLE Chain(ID INT64 PRIMARY KEY, label STRING);",
        "CREATE NODE TABLE Escaped(ID INT64 PRIMARY KEY, value STRING);",
        "CREATE NODE TABLE Lone(ID INT64 PRIMARY KEY, value STRING);",
    ]
    for i in range(1, PERSON_ROWS + 1):
        first = "NULL" if i % 37 == 0 else "'" + FIRST_NAMES[i % len(FIRST_NAMES)] + "'"
        last = "NULL" if i % 41 == 0 else "'" + LAST_NAMES[i % len(LAST_NAMES)] + "'"
        birthday = "NULL" if i % 29 == 0 else "DATE('" + person_birthday(i).isoformat() + "')"
        lines.append(
            f"CREATE (:Person {{ID: {i}, firstName: {first}, lastName: {last}, birthday: {birthday}}});")
    for i, name in enumerate(PLACES, 1):
        lines.append(f"CREATE (:Place {{ID: {i}, name: '{name}'}});")
    for i, name in enumerate(TAGS, 1):
        lines.append(f"CREATE (:Tag {{ID: {i}, name: '{name}'}});")
    for i, length in enumerate(COMMENT_LENGTHS, 1):
        lines.append(f"CREATE (:Comment {{ID: {i}, length: {length}}});")
    for i, (value, name) in enumerate(EDGE_ROWS):
        lines.append(f"CREATE (:Edge {{ID: {value}, name: '{name}'}});")
    for i, (value, name) in enumerate(STRING_PK_ROWS):
        lines.append(f"CREATE (:StringPk {{ID: '{value}', value: {name}}});")
    for i, value in enumerate(CHAIN_KEYS):
        lines.append(f"CREATE (:Chain {{ID: {value}, label: 'c{i:02d}'}});")
    for i, value in enumerate(ESCAPED_VALUES, 1):
        lines.append(f"CREATE (:Escaped {{ID: {i}, value: '{cypher_escape(value)}'}});")
    for i, value in enumerate(LONE_VALUES, 1):
        lines.append(f"CREATE (:Lone {{ID: {i}, value: '{value}'}});")
    for name, table, column in SECONDARY_INDEXES:
        lines.append(f"CREATE ART INDEX {name} FOR (n:{table}) ON (n.{column});")
    lines.append("CHECKPOINT;")
    lines.append(":quit")
    return "\n".join(lines) + "\n"


def write_and_run(binary: Path, temp_dir: Path, db: Path) -> None:
    history = temp_dir / "cli-history"
    history.mkdir()
    script = build_script()
    script_path = temp_dir / "build.cypher"
    script_path.write_text(script)
    result = subprocess.run(
        [str(binary), str(db), "-i", str(script_path), "-p", str(history)],
        capture_output=True, text=True, timeout=300, check=False)
    if result.returncode != 0:
        die(f"native fixture build failed with exit {result.returncode}: {result.stderr[-2000:]}")


def table_rows():
    """The insertion-order rows; offsets equal insertion position for CREATE-loaded tables."""
    person = []
    for i in range(1, PERSON_ROWS + 1):
        person.append({
            "ID": i,
            "firstName": None if i % 37 == 0 else FIRST_NAMES[i % len(FIRST_NAMES)],
            "lastName": None if i % 41 == 0 else LAST_NAMES[i % len(LAST_NAMES)],
            "birthday": None if i % 29 == 0 else person_birthday(i).isoformat(),
        })
    return {
        "Person": person,
        "Place": [{"ID": i, "name": name} for i, name in enumerate(PLACES, 1)],
        "Tag": [{"ID": i, "name": name} for i, name in enumerate(TAGS, 1)],
        "Comment": [{"ID": i, "length": length} for i, length in enumerate(COMMENT_LENGTHS, 1)],
        "Edge": [{"ID": value, "name": name} for value, name in EDGE_ROWS],
        "Empty": [],
        "StringPk": [{"ID": value, "value": value2} for value, value2 in STRING_PK_ROWS],
        "Chain": [{"ID": value, "label": f"c{i:02d}"} for i, value in enumerate(CHAIN_KEYS)],
        "Escaped": [{"ID": i, "value": value} for i, value in enumerate(ESCAPED_VALUES, 1)],
        "Lone": [{"ID": i, "value": value} for i, value in enumerate(LONE_VALUES, 1)],
    }


def id_to_offset(rows):
    out = {}
    for offset, row in enumerate(rows):
        out[str(row["ID"])] = offset
    return out


def find_pk_key_type_offset(data: bytes, metadata_start: int, target_table: int):
    section = data[metadata_start * PAGE_SIZE:]
    needle = b"_PK"
    pos = 0
    decoder = load_decoder()
    while True:
        pos = section.find(needle, pos)
        if pos < 0:
            break
        start = pos - 8
        if start >= 0 and struct.unpack_from("<Q", section, start)[0] == len(needle):
            r = decoder.R(section, start)
            try:
                name = r.s()
                if name == "_PK":
                    type_name = r.s()
                    table_id = r.u64()
                    column_count = r.u64()
                    for _ in range(column_count):
                        r.u32()
                    key_count_offset = r.p
                    key_count = r.u64()
                    key_code_offset = r.p
                    if key_count >= 1 and table_id == target_table and type_name == "HASH":
                        return metadata_start * PAGE_SIZE + key_code_offset, table_id
            except Exception:
                pass
        pos += len(needle)
    die("cannot locate the _PK key-type field in metadata")


def hash_lookup_cases(facts, keys):
    by_key = {}
    for entry in facts["entries"]:
        by_key.setdefault(entry["key"], []).append(entry["offset"])
    out = []
    for key in keys:
        out.append({"key": key, "expectedOffsets": sorted(by_key.get(key, []))})
    return out


def art_lookup_cases(facts, keys):
    by_key = {}
    for entry in facts["entries"]:
        by_key.setdefault(entry["key"], []).append(entry["offset"])
    out = []
    for key in keys:
        lookup = epoch_day(key) if facts["keyTypeCode"] == 3 else key
        case = {"key": key, "expectedOffsets": sorted(by_key.get(lookup, []))}
        if facts["keyTypeCode"] == 3:
            case["keyEpochDay"] = lookup
        out.append(case)
    return out


def art_range_case(facts, key_type, lower, upper, lower_inclusive, upper_inclusive, cap):
    decoder = load_decoder()
    lo_key = epoch_day(lower) if (facts["keyTypeCode"] == 3 and lower is not None) else lower
    hi_key = epoch_day(upper) if (facts["keyTypeCode"] == 3 and upper is not None) else upper
    lo = None if lower is None else decoder.encode_key(lo_key, facts["keyTypeCode"])
    hi = None if upper is None else decoder.encode_key(hi_key, facts["keyTypeCode"])
    matching = []
    for entry in facts["entries"]:
        key = bytes.fromhex(entry["keyEncodedHex"])
        if lo is not None and (key < lo or (key == lo and not lower_inclusive)):
            continue
        if hi is not None and (key > hi or (key == hi and not upper_inclusive)):
            continue
        matching.append(entry["offset"])
    truncated = len(matching) > cap
    return {
        "lower": lower,
        "upper": upper,
        "lowerInclusive": lower_inclusive,
        "upperInclusive": upper_inclusive,
        "maxResults": cap,
        "expectedOffsets": matching[:cap],
        "truncated": truncated,
    }


def index_facts(decoded):
    out = {}
    for index in decoded["indexes"]:
        content = index["content"]
        entry = {
            "table": index["tableName"],
            "tableId": index["tableId"],
            "name": index["name"],
            "type": index["type"],
            "primary": index["primary"],
            "builtin": index["builtin"],
            "columnIds": index["columnIds"],
            "keyTypeCodes": index["keyTypeCodes"],
            "storageInfoSize": index["storageInfoSize"],
            "storageForm": content["form"],
            "keyType": "DATE" if content.get("keyTypeCode") == 3 else content.get("keyType"),
            "lookupCases": [],
            "rangeCases": [],
        }
        if content["form"] == "HASH":
            entry["facts"] = {
                "firstHeaderPage": content["firstHeaderPage"],
                "overflowHeaderPage": content["overflowHeaderPage"],
                "storageInfoHex": index["_bufferHex"],
                "headerEntryCount": content.get("headerEntryCount", 0),
                "validEntryCount": content.get("validEntryCount", 0),
                "nonEmptySubIndices": content.get("nonEmptySubIndices", 0),
                "hasOverflowChain": bool(content.get("hasOverflowChain")),
                "slotCapacity": content.get("slotCapacity"),
                "slotStride": content.get("slotStride"),
                "entrySize": content.get("entrySize"),
                "diskArrayHeaderPages": content.get("diskArrayHeaderPages", []),
                "arrayCount": len(content.get("arrays", [])),
            }
        elif content["form"] == "ART":
            entry["facts"] = {
                "startPageIdx": content["startPageIdx"],
                "numPages": content["numPages"],
                "treeSize": content["treeSize"],
                "storageInfoHex": index["_bufferHex"],
                "entryCount": content.get("entryCount", 0),
                "nodeCount": len(content.get("nodes", [])),
                "maxDepth": content.get("maxDepth", 0),
                "singleNode": content.get("singleNode", False),
                "multiNode": content.get("multiNode", False),
            }
        out[(index["tableName"], index["name"])] = entry
    return out


def select_cases(facts_by_name, rows_by_table):
    # Primary hash cases.
    facts_by_name[("Person", "_PK")]["lookupCases"] = hash_lookup_cases(
        decoded_content(facts_by_name, ("Person", "_PK")), [1, 42, 400, 999999])
    facts_by_name[("Chain", "_PK")]["lookupCases"] = hash_lookup_cases(
        decoded_content(facts_by_name, ("Chain", "_PK")), CHAIN_KEYS + [999999])
    facts_by_name[("Edge", "_PK")]["lookupCases"] = hash_lookup_cases(
        decoded_content(facts_by_name, ("Edge", "_PK")),
        [-9223372036854775808, -1, 0, 9223372036854775807, 7])
    facts_by_name[("Empty", "_PK")]["lookupCases"] = hash_lookup_cases(
        decoded_content(facts_by_name, ("Empty", "_PK")), [1])
    facts_by_name[("Place", "_PK")]["lookupCases"] = hash_lookup_cases(
        decoded_content(facts_by_name, ("Place", "_PK")), [1, 3, 99])
    facts_by_name[("Tag", "_PK")]["lookupCases"] = hash_lookup_cases(
        decoded_content(facts_by_name, ("Tag", "_PK")), [1, 4, 99])
    facts_by_name[("Comment", "_PK")]["lookupCases"] = hash_lookup_cases(
        decoded_content(facts_by_name, ("Comment", "_PK")), [1, 6, 99])
    facts_by_name[("StringPk", "_PK")]["lookupCases"] = [
        {"key": "alpha", "expectedOffsets": [0]},
        {"key": "beta", "expectedOffsets": [1]},
        {"key": "missing", "expectedOffsets": []},
    ]

    # ART equality cases.
    facts_by_name[("Person", "personFirstName")]["lookupCases"] = art_lookup_cases(
        decoded_content(facts_by_name, ("Person", "personFirstName")), ["Alice", "Bob", "Nobody"])
    facts_by_name[("Person", "personLastName")]["lookupCases"] = art_lookup_cases(
        decoded_content(facts_by_name, ("Person", "personLastName")), ["Smith", "Jones", "Nobody"])
    facts_by_name[("Person", "personBirthday")]["lookupCases"] = art_lookup_cases(
        decoded_content(facts_by_name, ("Person", "personBirthday")),
        [person_birthday(1).isoformat(), "1980-01-01", "2099-01-01"])
    facts_by_name[("Place", "placeName")]["lookupCases"] = art_lookup_cases(
        decoded_content(facts_by_name, ("Place", "placeName")), ["Paris", "London", "Nowhere"])
    facts_by_name[("Tag", "tagName")]["lookupCases"] = art_lookup_cases(
        decoded_content(facts_by_name, ("Tag", "tagName")), ["TagA", "TagC", "TagZ"])
    facts_by_name[("Comment", "commentLength")]["lookupCases"] = art_lookup_cases(
        decoded_content(facts_by_name, ("Comment", "commentLength")),
        [0, 17, 1000, 9223372036854775807, -5, -9223372036854775808, 99])
    facts_by_name[("Escaped", "escapedValue")]["lookupCases"] = art_lookup_cases(
        decoded_content(facts_by_name, ("Escaped", "escapedValue")),
        ["a", "a\x01", "a\x01b", "\x01", "a\x01\x01"])
    facts_by_name[("Lone", "loneValue")]["lookupCases"] = art_lookup_cases(
        decoded_content(facts_by_name, ("Lone", "loneValue")), ["only", "on", "other"])
    facts_by_name[("Empty", "emptyValue")]["lookupCases"] = [
        {"key": "anything", "expectedOffsets": []},
    ]

    # ART ranges (bounds use the logical key representation; the decoder encodes them natively).
    birthday_content = decoded_content(facts_by_name, ("Person", "personBirthday"))
    facts_by_name[("Person", "personBirthday")]["rangeCases"] = [
        art_range_case(birthday_content, "DATE", person_birthday(1).isoformat(), person_birthday(10).isoformat(), True, True, 1000),
        art_range_case(birthday_content, "DATE", person_birthday(1).isoformat(), person_birthday(10).isoformat(), False, True, 1000),
        art_range_case(birthday_content, "DATE", person_birthday(1).isoformat(), person_birthday(10).isoformat(), True, False, 1000),
        art_range_case(birthday_content, "DATE", None, "1970-01-01", True, True, 1000),
        art_range_case(birthday_content, "DATE", "1999-01-01", None, True, True, 1000),
        art_range_case(birthday_content, "DATE", "1980-02-01", "1980-01-01", True, True, 1000),
        art_range_case(birthday_content, "DATE", "1950-01-01", "2000-01-01", True, True, 3),
    ]
    person_first = decoded_content(facts_by_name, ("Person", "personFirstName"))
    facts_by_name[("Person", "personFirstName")]["rangeCases"] = [
        art_range_case(person_first, "STRING", "Alice", "Carol", True, True, 1000),
        art_range_case(person_first, "STRING", None, "Bob", True, True, 1000),
        art_range_case(person_first, "STRING", "Bob", None, True, True, 1000),
        art_range_case(person_first, "STRING", "Alice", "Carol", True, True, 2),
        art_range_case(person_first, "STRING", "Carol", "Alice", True, True, 1000),
    ]
    comment_length = decoded_content(facts_by_name, ("Comment", "commentLength"))
    facts_by_name[("Comment", "commentLength")]["rangeCases"] = [
        art_range_case(comment_length, "INT64", 17, 1000, True, True, 1000),
        art_range_case(comment_length, "INT64", 17, 17, True, True, 1000),
        art_range_case(comment_length, "INT64", 17, 17, True, False, 1000),
        art_range_case(comment_length, "INT64", 1000, 17, True, True, 1000),
        art_range_case(comment_length, "INT64", 0, 1000, True, True, 2),
        art_range_case(comment_length, "INT64", -9223372036854775808, 0, True, True, 1000),
        art_range_case(comment_length, "INT64", -5, 17, False, False, 1000),
        art_range_case(comment_length, "INT64", None, -5, True, True, 1000),
    ]
    escaped = decoded_content(facts_by_name, ("Escaped", "escapedValue"))
    facts_by_name[("Escaped", "escapedValue")]["rangeCases"] = [
        art_range_case(escaped, "STRING", "a", "ab", True, True, 1000),
        art_range_case(escaped, "STRING", "a", "ab", False, False, 1000),
        art_range_case(escaped, "STRING", "a\x01", None, False, True, 1000),
        art_range_case(escaped, "STRING", None, "a\x01b", True, False, 1000),
    ]
    single = decoded_content(facts_by_name, ("Lone", "loneValue"))
    facts_by_name[("Lone", "loneValue")]["rangeCases"] = [
        art_range_case(single, "STRING", None, None, True, True, 10),
        art_range_case(single, "STRING", "o", "p", True, False, 10),
        art_range_case(single, "STRING", "only", "only", True, False, 10),
    ]
    place_name = decoded_content(facts_by_name, ("Place", "placeName"))
    facts_by_name[("Place", "placeName")]["rangeCases"] = [
        art_range_case(place_name, "STRING", "London", "Paris", True, True, 1000),
    ]
    tag_name = decoded_content(facts_by_name, ("Tag", "tagName"))
    facts_by_name[("Tag", "tagName")]["rangeCases"] = [
        art_range_case(tag_name, "STRING", "TagA", "TagB", True, True, 1000),
    ]
    facts_by_name[("Empty", "emptyValue")]["rangeCases"] = [
        {"lower": None, "upper": None, "lowerInclusive": True, "upperInclusive": True,
         "maxResults": 10, "expectedOffsets": [], "truncated": False},
    ]


def decoded_content(facts_by_name, key):
    return facts_by_name[key]["_content"]


def attach_content(entry, content):
    entry["_content"] = content


def build_manifest(binary: Path, db: Path, history: Path, decoded, rows_by_table):
    facts_by_name = index_facts(decoded)
    for index in decoded["indexes"]:
        key = (index["tableName"], index["name"])
        index["_bufferHex"] = index.get("_bufferHex", "")
        attach_content(facts_by_name[key], index["content"])
        # Record the exact storage-info bytes from the decoded buffer, not a synthesized layout.
        facts_by_name[key]["facts"]["storageInfoHex"] = index["_bufferHex"]

    select_cases(facts_by_name, rows_by_table)

    captures = [
        ("person-by-id", "MATCH (n:Person) WHERE n.ID = 42 RETURN n.ID;", "Person", "lookup", "_PK", 42),
        ("person-firstname-alice", "MATCH (n:Person) WHERE n.firstName = 'Alice' RETURN n.ID ORDER BY n.ID;", "Person", "lookup", "personFirstName", "Alice"),
        ("person-lastname-smith", "MATCH (n:Person) WHERE n.lastName = 'Smith' RETURN n.ID ORDER BY n.ID;", "Person", "lookup", "personLastName", "Smith"),
        ("person-birthday-range", "MATCH (n:Person) WHERE n.birthday >= DATE('1980-01-01') AND n.birthday < DATE('1990-01-01') RETURN n.ID ORDER BY n.ID;", "Person", "range", "personBirthday", ("1980-01-01", "1990-01-01", True, False)),
        ("place-name-paris", "MATCH (n:Place) WHERE n.name = 'Paris' RETURN n.ID;", "Place", "lookup", "placeName", "Paris"),
        ("tag-name-taga", "MATCH (n:Tag) WHERE n.name = 'TagA' RETURN n.ID ORDER BY n.ID;", "Tag", "lookup", "tagName", "TagA"),
        ("comment-length-17", "MATCH (n:Comment) WHERE n.length = 17 RETURN n.ID ORDER BY n.ID;", "Comment", "lookup", "commentLength", 17),
        ("comment-length-range", "MATCH (n:Comment) WHERE n.length >= 17 AND n.length <= 1000 RETURN n.ID ORDER BY n.ID;", "Comment", "range", "commentLength", (17, 1000, True, True)),
        ("edge-min-id", "MATCH (n:Edge) WHERE n.ID = -9223372036854775808 RETURN n.ID;", "Edge", "lookup", "_PK", -9223372036854775808),
        ("edge-max-id", "MATCH (n:Edge) WHERE n.ID = 9223372036854775807 RETURN n.ID;", "Edge", "lookup", "_PK", 9223372036854775807),
        ("stringpk-alpha", "MATCH (n:StringPk) WHERE n.ID = 'alpha' RETURN n.ID;", "StringPk", "lookup", "_PK", "alpha"),
        ("chain-collision", "MATCH (n:Chain) WHERE n.ID = 1745 RETURN n.ID;", "Chain", "lookup", "_PK", 1745),
        ("empty-count", "MATCH (n:Empty) RETURN count(n);", "Empty", "count", None, None),
        ("comment-length-negative", "MATCH (n:Comment) WHERE n.length < 1 RETURN n.ID ORDER BY n.ID;", "Comment", "range", "commentLength", (None, 1, True, False)),
        ("escaped-soh-lookup", "MATCH (n:Escaped) WHERE n.value = 'a\\u0001' RETURN n.ID ORDER BY n.ID;", "Escaped", "lookup", "escapedValue", "a\x01"),
        ("escaped-range", "MATCH (n:Escaped) WHERE n.value > 'a' AND n.value < 'ab' RETURN n.ID ORDER BY n.ID;", "Escaped", "range", "escapedValue", ("a", "ab", False, False)),
        ("single-lookup", "MATCH (n:Lone) WHERE n.value = 'only' RETURN n.ID;", "Lone", "lookup", "loneValue", "only"),
    ]
    captures_written = []
    for label, statement, table, kind, index_name, expected_key in captures:
        header, rows = run_query(binary, db, history, statement)
        if kind == "lookup":
            actual = sorted(id_to_offset(rows_by_table[table])[row[0]] for row in rows)
            key = expected_key
            if table == "Person" and index_name == "personBirthday":
                key = expected_key
            expected = None
            for case in facts_by_name[(table, index_name)]["lookupCases"]:
                if str(case["key"]) == str(key):
                    expected = case["expectedOffsets"]
                    break
            if expected is None:
                die(f"capture {label}: no expected lookup case for {key!r}")
            if actual != sorted(expected):
                die(f"capture {label}: oracle offsets {actual} != decoder {sorted(expected)}")
        elif kind == "range":
            lower, upper, lic, uic = expected_key
            matching = []
            for entry in facts_by_name[(table, index_name)]["_content"]["entries"]:
                key = bytes.fromhex(entry["keyEncodedHex"])
                dec = load_decoder()
                code = facts_by_name[(table, index_name)]["_content"]["keyTypeCode"]
                lo_key = epoch_day(lower) if (code == 3 and lower is not None) else lower
                hi_key = epoch_day(upper) if (code == 3 and upper is not None) else upper
                lo = None if lower is None else dec.encode_key(lo_key, code)
                hi = None if upper is None else dec.encode_key(hi_key, code)
                if lo is not None and (key < lo or (key == lo and not lic)):
                    continue
                if hi is not None and (key > hi or (key == hi and not uic)):
                    continue
                matching.append(entry["offset"])
            actual = sorted(id_to_offset(rows_by_table[table])[row[0]] for row in rows)
            if actual != sorted(matching):
                die(f"capture {label}: oracle offsets {actual} != decoder {sorted(matching)}")
        elif kind == "count":
            if len(rows) != 1 or rows[0][0] != "0":
                die(f"capture {label}: expected count 0, got {rows}")
        captures_written.append({
            "label": label,
            "statement": statement,
            "columns": header,
            "rows": rows,
        })

    # Strip private decoder content before serializing.
    for entry in facts_by_name.values():
        entry.pop("_content", None)

    required = {
        "hashEmpty": any(e["table"] == "Empty" and e["name"] == "_PK" and
                         e["facts"]["validEntryCount"] == 0 for e in facts_by_name.values()),
        "hashSingle": any(e["table"] == "Place" and e["name"] == "_PK" and
                          0 < e["facts"]["validEntryCount"] <= 14 for e in facts_by_name.values()),
        "hashMultiSlot": any(e["table"] == "Person" and e["name"] == "_PK" and
                             e["facts"]["nonEmptySubIndices"] > 1 for e in facts_by_name.values()),
        "hashChained": any(e["facts"].get("hasOverflowChain", False) for e in facts_by_name.values()),
        "artSingleNode": any(e["table"] == "Empty" and e["name"] == "emptyValue" and
                             e["facts"]["singleNode"] for e in facts_by_name.values()),
        # Every encoded key is at least one byte, so native never stores offsets on the root: a
        # one-key tree is an empty root with a single leaf child.
        "artSingleKey": any(e["table"] == "Lone" and e["name"] == "loneValue" and
                            e["facts"]["entryCount"] == 1 and e["facts"]["nodeCount"] == 2
                            for e in facts_by_name.values()),
        "escapedStringKey": any(e["table"] == "Escaped" and e["name"] == "escapedValue" and
                                any("\x01" in str(c["key"]) and c["expectedOffsets"]
                                    for c in e["lookupCases"])
                                for e in facts_by_name.values()),
        "negativeArtKey": any(e["name"] == "commentLength" and
                              any(c["key"] == -9223372036854775808 and c["expectedOffsets"]
                                  for c in e["lookupCases"])
                              for e in facts_by_name.values()),
        "artMultiNode": any(e["table"] == "Person" and e["name"] == "personFirstName" and
                            e["facts"]["multiNode"] for e in facts_by_name.values()),
        "duplicateKeys": any(len(c["expectedOffsets"]) > 1
                             for e in facts_by_name.values() for c in e["lookupCases"]),
        "fixedWidthKey": any(e["keyType"] == "INT64" for e in facts_by_name.values()),
        "dateKey": any(e["keyType"] == "DATE" for e in facts_by_name.values()),
        "stringKey": any(e["keyType"] == "STRING" for e in facts_by_name.values()),
        "minKey": any(c["key"] == -9223372036854775808
                      for e in facts_by_name.values() for c in e["lookupCases"]),
        "maxKey": any(c["key"] == 9223372036854775807
                      for e in facts_by_name.values() for c in e["lookupCases"]),
        "corruptNegatives": False,
    }

    manifest = {
        "schema": "ladybug4j.index-fixture-manifest/1",
        "generator": "python3 tools/generate-index-fixtures.py",
        "checker": "python3 tools/generate-index-fixtures.py --check",
        "target": {
            "project": "ladybug",
            "tag": TARGET_TAG,
            "commit": TARGET_COMMIT,
            "platform": "linux x86_64",
            "storageVersion": decoded["header"]["storageVersion"],
        },
        "geometry": {
            "pageSize": PAGE_SIZE,
            "hashHeaderPages": 2,
            "hashHeadersPerPage": 128,
            "hashSubIndices": 256,
            "hashDiskArrays": 512,
            "diskArrayHeadersPerPage": 255,
            "pipPageIndices": 1023,
            "hashSlotBytes": 256,
            "hashSlotHeaderBytes": 32,
            "hashFingerprintCapacity": 20,
            "hashHeaderRecordBytes": 32,
            "artStorageInfoBytes": 16,
            "hashStorageInfoBytes": 8,
        },
        "oracle": {
            "assetUrl": "https://github.com/LadybugDB/ladybug/releases/download/v0.22.1/lbug_cli-linux-x86_64.tar.gz",
            "assetSha256": "554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050",
            "reportedVersion": ORACLE_VERSION,
            "source": "released binary used as-is; no compilation performed",
            "identityRecord": ".build-cache/oracle-v0.22.1/oracle-identity.json",
        },
        "databases": {
            DB_NAME: {
                "description": "400-row Person plus Place, Tag, Comment, Edge, Empty, StringPk, Chain, Escaped, and Lone tables; INT64 primary HASH indexes, the six benchmark ART secondary indexes, and edge-case ART indexes for 0x01-escaped strings and a single-leaf tree",
                "header": decoded["header"],
                "fileSizeBytes": decoded["fileSizeBytes"],
                "sizeBudgetBytes": SIZE_BUDGET,
                "tables": {name: {"rows": len(rows)} for name, rows in rows_by_table.items()},
            }
        },
        "oracleCaptures": captures_written,
        "requiredCases": required,
        "indexes": sorted(facts_by_name.values(), key=lambda e: (e["table"], e["name"])),
        "negatives": [],
    }
    return manifest, facts_by_name


def mutation(offset: int, old: bytes, new: bytes):
    return {"offset": offset, "oldHex": old.hex(), "newHex": new.hex()}


def derive_negatives(base_data: bytes, decoded, facts_by_name, metadata_start: int,
                     base_path: Path, manifest: dict):
    base_pages = len(base_data) // PAGE_SIZE
    person_pk = facts_by_name[("Person", "_PK")]
    chain_pk = facts_by_name[("Chain", "_PK")]
    person_first = facts_by_name[("Person", "personFirstName")]
    person_hash_content = decoded["indexes"]
    person_hash = next(i for i in person_hash_content
                       if i["tableName"] == "Person" and i["name"] == "_PK")["content"]
    chain_hash = next(i for i in person_hash_content
                      if i["tableName"] == "Chain" and i["name"] == "_PK")["content"]
    person_art = next(i for i in person_hash_content
                      if i["tableName"] == "Person" and i["name"] == "personFirstName")["content"]

    first_header = person_hash["firstHeaderPage"]
    live_slot = None
    for arr in person_hash["arrays"]:
        for slot in arr.get("slots", []):
            if slot["entries"]:
                live_slot = slot
                break
        if live_slot:
            break
    if live_slot is None:
        die("Person hash index has no live slot for negative mutation")

    pip_page = next(arr["pips"][0] for arr in person_hash["arrays"] if arr["pips"])
    first_array_page = None
    for arr in person_hash["arrays"]:
        if arr["pages"]:
            first_array_page = arr["pages"][0]
            break
    if first_array_page is None:
        die("Person hash index has no array page")

    overflow_slot = None
    for arr in chain_hash["arrays"]:
        if arr["arrayIndex"] >= 256:
            for slot in arr.get("slots", []):
                if slot["entries"]:
                    overflow_slot = slot
                    break
        if overflow_slot:
            break
    if overflow_slot is None:
        die("Chain hash index has no overflow slot")

    key_type_offset, _ = find_pk_key_type_offset(base_data, metadata_start, 0)
    art_start = person_art["startPageIdx"] * PAGE_SIZE
    root = person_art["root"]
    out_of_range = None
    for entry in person_art["entries"]:
        pos = entry["offsetPosition"]
        value = entry["offsetVarintValue"]
        # A two-byte varint can be replaced without changing the tree's byte size.
        if value >= 128 and value < 16384:
            first = art_start + pos
            second = art_start + pos + 1
            if (base_data[first] & 0x80) and not (base_data[second] & 0x80):
                out_of_range = mutation(first, base_data[first:first + 2], bytes([0xFF, 0x03]))
                break
    if out_of_range is None:
        die("no two-byte ART offset found for the out-of-range negative")

    entry_list = art_entry_list_mutation(base_data, decoded, "Lone", "loneValue")

    negatives = [
        ("hash-impossible-level", first_header * PAGE_SIZE + 24,
         bytes([base_data[first_header * PAGE_SIZE + 24]]), bytes([200]),
         "impossible"),
        ("hash-impossible-split", first_header * PAGE_SIZE,
         base_data[first_header * PAGE_SIZE:first_header * PAGE_SIZE + 8],
         (1 << 40).to_bytes(8, "little"), "split"),
        ("hash-entry-count-overflow", first_header * PAGE_SIZE + 8,
         base_data[first_header * PAGE_SIZE + 8:first_header * PAGE_SIZE + 16],
         (0xFFFFFFFFFFFFFFFF).to_bytes(8, "little"), "capacity"),
        ("hash-out-of-file-slot", pip_page * PAGE_SIZE + 4,
         base_data[pip_page * PAGE_SIZE + 4:pip_page * PAGE_SIZE + 8],
         (base_pages + 100).to_bytes(4, "little"), "page"),
        ("hash-invalid-validity-mask", live_slot["offset"] + 20,
         base_data[live_slot["offset"] + 20:live_slot["offset"] + 24],
         (0xFFFFFFFF).to_bytes(4, "little"), "validity"),
        ("hash-broken-overflow", overflow_slot["offset"] + 24,
         base_data[overflow_slot["offset"] + 24:overflow_slot["offset"] + 32],
         overflow_slot["slotId"].to_bytes(8, "little"), "overflow"),
        ("hash-wrong-key-width", key_type_offset,
         base_data[key_type_offset:key_type_offset + 1], bytes([3]), "key type"),
        ("art-truncated-prefix", art_start,
         base_data[art_start:art_start + 4], bytes([0xFF, 0xFF, 0xFF, 0x7F]), "prefix"),
        ("art-impossible-child-size", art_start + root["children"][0]["sizeVarintOffset"],
         base_data[art_start + root["children"][0]["sizeVarintOffset"]:
                   art_start + root["children"][0]["sizeVarintOffset"] + 8],
         (0xFFFFFFFFFFFFFFFF).to_bytes(8, "little"), "impossible size"),
        ("art-overrun-offset-count", art_start + root["offsetCountPosition"],
         base_data[art_start + root["offsetCountPosition"]:
                   art_start + root["offsetCountPosition"] + 1], bytes([0x7F]), "children"),
        ("art-out-of-range-row-offset", out_of_range["offset"],
         bytes.fromhex(out_of_range["oldHex"]), bytes.fromhex(out_of_range["newHex"]),
         "cardinality"),
        ("art-entry-list-storage-info", entry_list["offset"], entry_list["old"],
         entry_list["new"], "storage info"),
    ]
    negative_entries = []
    neg_dir = FIXTURE_ROOT / "negatives"
    neg_dir.mkdir(parents=True, exist_ok=True)
    for name, offset, old, new, expected in negatives:
        if len(old) != len(new):
            die(f"negative {name}: replacement width differs")
        data = bytearray(base_data)
        data[offset:offset + len(new)] = new
        path = neg_dir / name
        path.write_bytes(data)
        if name == "hash-invalid-validity-mask":
            trigger = {
                "op": "lookup", "table": "Person", "index": "_PK", "keyType": "INT64",
                "key": live_slot["entries"][0]["key"],
            }
        elif name == "hash-broken-overflow":
            trigger = {
                "op": "lookup", "table": "Chain", "index": "_PK", "keyType": "INT64",
                "key": overflow_slot["entries"][0]["key"],
            }
        elif name == "hash-wrong-key-width":
            trigger = {"op": "open", "table": "Person", "index": "_PK"}
        elif name == "art-entry-list-storage-info":
            trigger = {"op": "lookup", "table": "Lone", "index": "loneValue",
                       "keyType": "STRING", "key": "only"}
        elif name.startswith("art-"):
            trigger = {"op": "load", "table": "Person", "index": "personFirstName"}
        else:
            trigger = {"op": "load", "table": "Person", "index": "_PK"}
        record = {
            "name": name,
            "file": f"negatives/{name}",
            "mutation": mutation(offset, old, new),
            "expectedErrorContains": expected,
            "trigger": trigger,
            "sha256": sha256_bytes(bytes(data)),
            "size": len(data),
        }
        if name == "art-entry-list-storage-info":
            record["description"] = entry_list["description"]
            record["storageInfoBytes"] = entry_list["storageInfoBytes"]
            record["expectedOutcome"] = (
                "the index is refused as unsupported legacy ART entry-list storage; no entry is "
                "decoded or published")
            record["referenceDecoder"] = reference_rejection(path)
        negative_entries.append(record)
    manifest["requiredCases"]["corruptNegatives"] = len(negative_entries) == 12
    manifest["requiredCases"]["artEntryListNegative"] = any(
        entry["name"] == "art-entry-list-storage-info" for entry in negative_entries)
    manifest["negatives"] = negative_entries
    return negative_entries


def art_entry_list_mutation(base_data: bytes, decoded, table_name: str, index_name: str):
    """Rewrite one ART storage-info buffer as a Ladybug 0.17 entry list.

    v0.22.1 reads any ART storage info whose size is not 16 bytes as the entry list
    `u64 n; n * (u64 keySize, u8[keySize] key, u64 offset)` (art_index.cpp:288-372). The rewrite
    grows the buffer, so every metadata byte after it shifts right inside the metadata section;
    the bytes it shifts into must be the section's zero padding. The mutation is recorded as one
    equal-length replacement from the size field to the end of the shifted range.
    """
    decoder = load_decoder()
    index = next(i for i in decoded["indexes"]
                 if i["tableName"] == table_name and i["name"] == index_name)
    if index["type"] != "ART":
        die(f"{table_name}.{index_name} is not an ART index")
    content = index["content"]
    if content.get("entryCount") != 1:
        die(f"{table_name}.{index_name} must hold exactly one ART entry")
    entry = content["entries"][0]
    key = bytes.fromhex(entry["keyEncodedHex"])
    table = decoded["tables"][str(index["tableId"])]
    declaration = next(i for i in table["indexes"] if i["name"] == index_name)
    size_offset = declaration["bufferSizeOffset"]
    old_buffer = declaration["buffer"]
    if struct.unpack_from("<Q", base_data, size_offset)[0] != len(old_buffer) or \
            len(old_buffer) != 16:
        die("ART storage-info size field is not where the decoder found it")
    entry_list = (struct.pack("<Q", 1) + struct.pack("<Q", len(key)) + key
                  + struct.pack("<Q", entry["offset"]))
    growth = len(entry_list) - len(old_buffer)
    metadata_start = decoded["header"]["metadata"][0] * PAGE_SIZE
    metadata_end = metadata_start + decoded["metadataConsumedBytes"]
    section_end = metadata_start + decoded["header"]["metadata"][1] * PAGE_SIZE
    if metadata_end + growth > section_end:
        die("metadata section has no padding for the entry-list rewrite")
    if any(base_data[metadata_end:metadata_end + growth]):
        die("metadata section padding is not zero")
    buffer_end = size_offset + 8 + len(old_buffer)
    old = base_data[size_offset:metadata_end + growth]
    new = (struct.pack("<Q", len(entry_list)) + entry_list
           + base_data[buffer_end:metadata_end])
    if len(old) != len(new):
        die("entry-list rewrite is not an equal-length replacement")
    return {
        "offset": size_offset, "old": old, "new": new,
        "storageInfoBytes": len(entry_list),
        "description": (
            f"{table_name}.{index_name} storage info rewritten from the 16-byte tree info to a "
            f"well-formed one-entry 0.17 entry list ({len(entry_list)} bytes: key "
            f"{key.hex()} -> offset {entry['offset']}); the later metadata bytes shift "
            f"{growth} bytes into the section's zero padding"),
    }


def reference_rejection(path: Path) -> str:
    decoder = load_decoder()
    try:
        decoder.decode_database(path)
    except decoder.DecodeError as error:
        if "legacy ART entry-list" not in str(error):
            die(f"{path.name}: reference decoder failed for another reason: {error}")
        return f"reference decoder refused it: {error}"
    die(f"{path.name}: reference decoder accepted the entry-list storage info")


def write_manifest(manifest: dict, db: Path):
    files = {"index-db": {"sha256": sha256_file(db), "size": db.stat().st_size}}
    for negative in manifest["negatives"]:
        path = FIXTURE_ROOT / negative["file"]
        files[negative["file"]] = {"sha256": sha256_file(path), "size": path.stat().st_size}
    manifest["files"] = files
    MANIFEST.write_text(json.dumps(manifest, indent=2, sort_keys=False) + "\n")


def generate() -> int:
    binary = oracle_binary()
    temp_dir = Path(tempfile.mkdtemp(prefix="lbug-index-fixtures-"))
    try:
        db = temp_dir / DB_NAME
        write_and_run(binary, temp_dir, db)
        if db.stat().st_size > SIZE_BUDGET:
            die(f"{DB_NAME} size {db.stat().st_size} exceeds budget {SIZE_BUDGET}")
        decoder = load_decoder()
        decoded = decoder.decode_database(db)
        if not any(i["name"] == "personFirstName" and i["type"] == "ART"
                   for i in decoded["indexes"]):
            die("the fixture database did not create the benchmark ART indexes")
        if len([i for i in decoded["indexes"] if i["type"] == "HASH"]) < 8:
            die("the fixture database did not create every primary HASH index")
        # Attach the exact storage-info bytes so the manifest records the wire values.
        for index in decoded["indexes"]:
            table = next(t for t in decoded["tables"].values()
                         if t["tableId"] == index["tableId"])
            info = next(i for i in table["indexes"]
                        if i["name"] == index["name"])
            index["_bufferHex"] = info["buffer"].hex()

        if FIXTURE_ROOT.exists():
            shutil.rmtree(FIXTURE_ROOT)
        FIXTURE_ROOT.mkdir(parents=True)
        target_db = FIXTURE_ROOT / DB_NAME
        shutil.copyfile(db, target_db)
        history = temp_dir / "capture-history"
        history.mkdir()
        # Keep the database's sibling artifacts absent; only the single data file is consumed.
        manifest, facts_by_name = build_manifest(binary, target_db, history, decoded, table_rows())
        derive_negatives(target_db.read_bytes(), decoded, facts_by_name,
                         decoded["header"]["metadata"][0], target_db, manifest)
        manifest["databases"][DB_NAME]["dbFile"] = {
            "path": DB_NAME, "sha256": sha256_file(target_db),
            "size": target_db.stat().st_size,
        }
        write_manifest(manifest, target_db)
        print(f"wrote {MANIFEST.relative_to(REPO)}")
    finally:
        shutil.rmtree(temp_dir, ignore_errors=True)
    return generate_int_keys_only()



# ---------------------------------------------------------------------------
# index-int-keys-db (change 121): SERIAL, INT16 and UINT32 primary keys
# ---------------------------------------------------------------------------

INT_KEYS_DB = "index-int-keys-db"
INT_KEYS_ROWS = 300
# (table, key type, key of row r); every table also has `v INT64 = r`.
INT_KEY_TABLES = [
    ("T", "SERIAL", lambda r: r),
    ("N16", "INT16", lambda r: r * 211 - 32000),
    ("U32", "UINT32", lambda r: 4294967295 - r * 7),
]
# Ladybug4j reads only the INT64 hash layout, which SERIAL shares; the other widths are SCAN.
INT_KEY_LADYBUG4J_FORM = {"SERIAL": "NATIVE", "INT16": "SCAN", "UINT32": "SCAN"}


def int_keys_script(csv_dir: Path) -> str:
    lines = []
    for table, key_type, key in INT_KEY_TABLES:
        lines.append(f"CREATE NODE TABLE {table}(id {key_type}, v INT64, PRIMARY KEY(id));")
        path = csv_dir / f"{table}.csv"
        if key_type == "SERIAL":
            path.write_text("".join(f"{r}\n" for r in range(INT_KEYS_ROWS)))
            lines.append(f"COPY {table}(v) FROM '{path}' (parallel=false);")
        else:
            path.write_text("".join(f"{key(r)},{r}\n" for r in range(INT_KEYS_ROWS)))
            lines.append(f"COPY {table} FROM '{path}' (parallel=false);")
    return "\n".join(lines + ["CHECKPOINT;", ":quit", ""])


def int_keys_lookup_keys(table: str, key) -> list:
    """Present keys at the first, a middle and the last row, plus one absent key."""
    absent = {"T": INT_KEYS_ROWS + 5, "N16": 32767, "U32": 0}[table]
    return [key(0), key(INT_KEYS_ROWS // 2), key(INT_KEYS_ROWS - 1), absent]


def int_keys_record(binary: Path, db: Path, history: Path) -> dict:
    decoder = load_decoder()
    decoded = decoder.decode_database(db)
    for index in decoded["indexes"]:
        table = next(t for t in decoded["tables"].values() if t["tableId"] == index["tableId"])
        info = next(i for i in table["indexes"] if i["name"] == index["name"])
        index["_bufferHex"] = info["buffer"].hex()
    tables = []
    for table, key_type, key in INT_KEY_TABLES:
        index = next((i for i in decoded["indexes"]
                      if i["tableName"] == table and i["name"] == "_PK"), None)
        if index is None or index["type"] != "HASH" or not index["primary"]:
            die(f"{INT_KEYS_DB}.{table}: no primary HASH index")
        content = index["content"]
        by_key = {}
        for entry in content["entries"]:
            by_key.setdefault(entry["key"], []).append(entry["offset"])
        if sorted(by_key) != sorted(key(r) for r in range(INT_KEYS_ROWS)) or \
                any(by_key[key(r)] != [r] for r in range(INT_KEYS_ROWS)):
            die(f"{INT_KEYS_DB}.{table}: decoded hash entries disagree with the recipe")
        cases = [{"key": k, "expectedOffsets": by_key.get(k, [])}
                 for k in int_keys_lookup_keys(table, key)]
        captures = []
        for case in cases:
            statement = f"MATCH (n:{table}) WHERE n.id = {case['key']} RETURN n.id, n.v;"
            header, rows = run_query(binary, db, history, statement)
            if [int(row[1]) for row in rows] != case["expectedOffsets"]:
                die(f"{INT_KEYS_DB}: {statement} returned {rows}, decoder offsets "
                    f"{case['expectedOffsets']}")
            captures.append({"statement": statement, "columns": header, "rows": rows})
        tables.append({
            "table": table,
            "keyType": key_type,
            "tableId": index["tableId"],
            "keyTypeCodes": index["keyTypeCodes"],
            "storageInfoHex": index["_bufferHex"],
            "validEntryCount": content.get("validEntryCount", 0),
            "ladybug4jForm": INT_KEY_LADYBUG4J_FORM[key_type],
            "lookupCases": cases,
            "captures": captures,
        })
    return {
        "description": f"three node tables of {INT_KEYS_ROWS} rows with a SERIAL, an INT16 and a "
                       "UINT32 primary key and v INT64 = row index, loaded by serial COPY; the "
                       "native HASH index of each is decoded by tools/index-reference-decoder.py",
        "statements": [f"CREATE NODE TABLE {t}(id {k}, v INT64, PRIMARY KEY(id));"
                       for t, k, _ in INT_KEY_TABLES],
        "keyRules": {"T": "id = row (SERIAL)", "N16": "id = row * 211 - 32000",
                     "U32": "id = 4294967295 - row * 7"},
        "dbFile": {"path": INT_KEYS_DB, "sha256": sha256_file(db), "size": db.stat().st_size},
        "tables": tables,
    }


def generate_int_keys_only() -> int:
    """Builds index-int-keys-db and merges its record into the manifest; index-db is untouched."""
    binary = oracle_binary()
    manifest = json.loads(MANIFEST.read_text())
    temp_dir = Path(tempfile.mkdtemp(prefix="lbug-index-int-keys-"))
    try:
        db = temp_dir / INT_KEYS_DB
        history = temp_dir / "cli-history"
        history.mkdir()
        script_path = temp_dir / "build.cypher"
        script_path.write_text(int_keys_script(temp_dir))
        run_script(binary, db, history, "")
        leftovers = sorted(p.name for p in temp_dir.glob(INT_KEYS_DB + ".*"))
        if leftovers:
            die(f"{INT_KEYS_DB}: leftover artifacts after clean close: {leftovers}")
        target = FIXTURE_ROOT / INT_KEYS_DB
        shutil.copyfile(db, target)
        record = int_keys_record(binary, target, history)
        manifest["databases"][INT_KEYS_DB] = record
        manifest["files"][INT_KEYS_DB] = {"sha256": sha256_file(target),
                                          "size": target.stat().st_size}
        MANIFEST.write_text(json.dumps(manifest, indent=2, sort_keys=False) + "\n")
        print(f"wrote {INT_KEYS_DB} into {MANIFEST.relative_to(REPO)}")
        return 0
    finally:
        shutil.rmtree(temp_dir, ignore_errors=True)


def check_int_keys(manifest: dict) -> None:
    record = manifest["databases"].get(INT_KEYS_DB)
    if record is None:
        die(f"manifest lacks {INT_KEYS_DB}")
    db = FIXTURE_ROOT / INT_KEYS_DB
    if sha256_file(db) != record["dbFile"]["sha256"]:
        die(f"{INT_KEYS_DB}: database hash mismatch")
    decoded = load_decoder().decode_database(db)
    for table in record["tables"]:
        key_type = table["keyType"]
        index = next(i for i in decoded["indexes"]
                     if i["tableName"] == table["table"] and i["name"] == "_PK")
        by_key = {}
        for entry in index["content"]["entries"]:
            by_key.setdefault(entry["key"], []).append(entry["offset"])
        for case in table["lookupCases"]:
            if by_key.get(case["key"], []) != case["expectedOffsets"]:
                die(f"{INT_KEYS_DB}.{table['table']}: decoded lookup of {case['key']} drifted")
        if table["ladybug4jForm"] != INT_KEY_LADYBUG4J_FORM[key_type]:
            die(f"{INT_KEYS_DB}.{table['table']}: recorded Ladybug4j form drifted")
        for capture, case in zip(table["captures"], table["lookupCases"]):
            if [int(row[1]) for row in capture["rows"]] != case["expectedOffsets"]:
                die(f"{INT_KEYS_DB}.{table['table']}: capture disagrees with its lookup case")


def check() -> int:
    if not MANIFEST.is_file():
        die(f"manifest is missing: {MANIFEST}")
    manifest = json.loads(MANIFEST.read_text())
    if manifest.get("schema") != "ladybug4j.index-fixture-manifest/1":
        die("unexpected manifest schema")
    if manifest.get("target", {}).get("tag") != TARGET_TAG:
        die("manifest target tag mismatch")
    if manifest.get("target", {}).get("platform") != "linux x86_64":
        die("manifest target platform mismatch")
    if manifest.get("oracle", {}).get("assetSha256") != \
            "554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050":
        die("manifest oracle asset hash mismatch")
    for case, present in manifest.get("requiredCases", {}).items():
        if not present:
            die(f"required index fixture case is missing: {case}")
    base = FIXTURE_ROOT / DB_NAME
    if sha256_file(base) != manifest["databases"][DB_NAME]["dbFile"]["sha256"]:
        die("index database hash mismatch")
    if base.stat().st_size > manifest["databases"][DB_NAME]["sizeBudgetBytes"]:
        die("index database exceeds the recorded size budget")
    for rel, record in manifest.get("files", {}).items():
        path = FIXTURE_ROOT / rel
        if not path.is_file():
            die(f"fixture file is missing: {rel}")
        if sha256_file(path) != record["sha256"] or path.stat().st_size != record["size"]:
            die(f"fixture hash/size mismatch: {rel}")
    for negative in manifest.get("negatives", []):
        data = bytearray(base.read_bytes())
        mutation_record = negative["mutation"]
        offset = mutation_record["offset"]
        old = bytes.fromhex(mutation_record["oldHex"])
        new = bytes.fromhex(mutation_record["newHex"])
        if data[offset:offset + len(old)] != old:
            die(f"negative {negative['name']}: base bytes changed")
        data[offset:offset + len(new)] = new
        if sha256_bytes(bytes(data)) != negative["sha256"]:
            die(f"negative {negative['name']}: mutation hash mismatch")
    check_int_keys(manifest)
    print("index fixtures OK")
    return 0


def main(argv) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--database", choices=[INT_KEYS_DB],
                        help="regenerate only this database and merge it into the manifest")
    args = parser.parse_args(argv)
    if args.check:
        return check()
    if args.database == INT_KEYS_DB:
        return generate_int_keys_only()
    return generate()


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
