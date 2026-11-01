"""The seeded LDBC-shaped mid-scale fixture shared by the node-scan and CSR fixture generators.

Stdlib-only. `generate-node-scan-fixtures.py --profile mid-scale` and
`generate-csr-scan-fixtures.py --profile mid-scale` both dispatch here, because the profile is
one database that exercises both read paths: multi-group node tables with dictionary-heavy and
null-bearing columns, and relationship tables with a batch-spanning hub stored in both
directions.

The database is built by the released Ladybug v0.22.1 CLI oracle (asset pin `CLI_ASSET` in
lbug_oracle.py, binary location in .build-cache/oracle-v0.22.1/oracle-identity.json) from seeded
CSV files loaded with COPY, then checkpointed. Every expected fact in the manifest is computed
from the oracle's own query output (CSV mode), never from the Java reader: row and null counts
and value checksums per node column, and per relationship direction the degrees, child counts,
and neighbor-ID checksums of recorded bound sets plus whole-direction totals.

Checksums are wrapping 64-bit sums over non-null rows, recorded as unsigned decimal strings:
    column checksum   = sum(mix(valueHash, offset))
    neighbor checksum = sum(mix(neighborOffset, boundOffset)) over every child
    degree checksum   = sum(mix(degree, boundOffset)) over every bound node
with mix(a, b) = a * 0x9E3779B97F4A7C15 + b, valueHash = the integer value (INT64/INT32), the
epoch-day count (DATE), or the 64-bit FNV-1a hash of the UTF-8 bytes (STRING).

Usage (through either generator):
    python3 tools/generate-node-scan-fixtures.py --profile mid-scale          # (re)generate
    python3 tools/generate-node-scan-fixtures.py --profile mid-scale --check  # verify offline
"""

from __future__ import annotations

import csv
import hashlib
import io
import json
import random
import shutil
import subprocess
import sys
import tempfile
from datetime import date, timedelta
from pathlib import Path

from lbug_oracle import CLI_ASSET

REPO = Path(__file__).resolve().parent.parent
ORACLE_DIR = REPO / ".build-cache/oracle-v0.22.1"
IDENTITY = ORACLE_DIR / "oracle-identity.json"
ROOT = REPO / "fixtures/native-v49/mid-scale"
DB_NAME = "mid-scale-db"
MANIFEST = ROOT / "mid-scale-manifest.json"
TARGET = {"project": "ladybug", "tag": "v0.22.1",
          "commit": "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928", "storageVersion": 49}
SIZE_BUDGET_BYTES = 60 * 1024 * 1024
NODE_GROUP_SIZE = 131072
VECTOR_CAPACITY = 2048

SEED = 160016
PERSONS = 300_000
COMMENTS = 300_000
KNOWS_HUB = 7
KNOWS_HUB_DEGREE = 6000
CREATOR_HUB = 11

FIRST_NAMES = [f"First{i:03d}" for i in range(200)]
LAST_NAMES = [f"Last{i:03d}" for i in range(500)]
CITIES = [f"City{i:02d}" for i in range(40)]
BROWSERS = ["Firefox", "Chrome", "Safari", "Opera", "InternetExplorer"]
EPOCH = date(1970, 1, 1)

MASK64 = (1 << 64) - 1
GOLDEN = 0x9E3779B97F4A7C15

SCHEMA = [
    "CREATE NODE TABLE Person(id INT64, firstName STRING, lastName STRING, city STRING, "
    "birthday DATE, creationDate INT64, PRIMARY KEY(id));",
    "CREATE NODE TABLE Comment(id INT64, browserUsed STRING, locationIP STRING, length INT32, "
    "creationDate INT64, PRIMARY KEY(id));",
    "CREATE REL TABLE KNOWS(FROM Person TO Person, creationDate INT64);",
    "CREATE REL TABLE HAS_CREATOR(FROM Comment TO Person, creationDate INT64, since DATE);",
]

NODE_COLUMNS = {
    "Person": [("id", "INT64"), ("firstName", "STRING"), ("lastName", "STRING"),
               ("city", "STRING"), ("birthday", "DATE"), ("creationDate", "INT64")],
    "Comment": [("id", "INT64"), ("browserUsed", "STRING"), ("locationIP", "STRING"),
                ("length", "INT32"), ("creationDate", "INT64")],
}
RELATIONS = {
    "KNOWS": {"src": "Person", "dst": "Person", "properties": [("creationDate", "INT64")]},
    "HAS_CREATOR": {"src": "Comment", "dst": "Person",
                    "properties": [("creationDate", "INT64"), ("since", "DATE")]},
}


def die(message: str) -> None:
    print(f"error: {message}", file=sys.stderr)
    sys.exit(1)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def mix(a: int, b: int) -> int:
    return ((a & MASK64) * GOLDEN + (b & MASK64)) & MASK64


def fnv1a64(text: str) -> int:
    value = 0xCBF29CE484222325
    for byte in text.encode("utf-8"):
        value ^= byte
        value = (value * 0x100000001B3) & MASK64
    return value


def value_hash(physical: str, rendered: str) -> int:
    if physical == "STRING":
        return fnv1a64(rendered)
    if physical == "DATE":
        return (date.fromisoformat(rendered) - EPOCH).days
    return int(rendered)


def oracle_binary() -> Path:
    if not IDENTITY.is_file():
        die(f"missing oracle identity record: {IDENTITY}")
    identity = json.loads(IDENTITY.read_text())
    if identity["assetSha256"] != CLI_ASSET["assetSha256"]:
        die(f"{IDENTITY} records asset {identity['assetSha256']}, not the pinned "
            f"{CLI_ASSET['assetSha256']}")
    binary = REPO / identity["binaryPath"]
    if not binary.is_file():
        die(f"oracle binary missing: {binary}")
    tarball = ORACLE_DIR / CLI_ASSET["asset"]
    if tarball.is_file() and sha256(tarball) != CLI_ASSET["assetSha256"]:
        die(f"release asset hash mismatch: {tarball}")
    reported = subprocess.run([str(binary), "--version"], capture_output=True, text=True,
                              stdin=subprocess.DEVNULL, timeout=60)
    first = (reported.stdout + reported.stderr).strip().splitlines()[0]
    if first != CLI_ASSET["reportedVersion"]:
        die(f"oracle binary reports {first!r}, expected exactly {CLI_ASSET['reportedVersion']!r}")
    return binary


# ---------------------------------------------------------------------------------------------
# Seeded data


def build_csvs(directory: Path) -> dict:
    rng = random.Random(SEED)
    persons = directory / "person.csv"
    with persons.open("w", newline="") as out:
        writer = csv.writer(out)
        writer.writerow(["id", "firstName", "lastName", "city", "birthday", "creationDate"])
        for i in range(PERSONS):
            birthday = "" if rng.random() < 0.1 else (
                EPOCH + timedelta(days=rng.randrange(-7300, 12800))).isoformat()
            writer.writerow([i, rng.choice(FIRST_NAMES), rng.choice(LAST_NAMES),
                             rng.choice(CITIES), birthday, rng.randrange(1 << 40)])
    # A bounded address pool keeps each node group's dictionary under the native 256 KiB segment
    # size: v0.22.1 splits larger string chunks into several segments, which the stage-07 reader
    # does not decode.
    addresses = [".".join(str(rng.randrange(256)) for _ in range(4)) for _ in range(2000)]
    comments = directory / "comment.csv"
    with comments.open("w", newline="") as out:
        writer = csv.writer(out)
        writer.writerow(["id", "browserUsed", "locationIP", "length", "creationDate"])
        for i in range(COMMENTS):
            ip = rng.choice(addresses)
            length = "" if rng.random() < 0.05 else rng.randrange(1, 2000)
            writer.writerow([i, rng.choice(BROWSERS), ip, length, rng.randrange(1 << 40)])
    knows = directory / "knows.csv"
    knows_edges = 0
    with knows.open("w", newline="") as out:
        writer = csv.writer(out)
        writer.writerow(["from", "to", "creationDate"])
        for i in range(PERSONS):
            degree = KNOWS_HUB_DEGREE if i == KNOWS_HUB else min(4, int(rng.expovariate(0.8)))
            for _ in range(degree):
                target = rng.randrange(PERSONS)
                if target == i:
                    continue
                writer.writerow([i, target, rng.randrange(1 << 40)])
                knows_edges += 1
    creators = directory / "has_creator.csv"
    with creators.open("w", newline="") as out:
        writer = csv.writer(out)
        writer.writerow(["from", "to", "creationDate", "since"])
        for i in range(COMMENTS):
            roll = rng.random()
            if roll < 0.01:
                creator = CREATOR_HUB
            elif roll < 0.2:
                creator = rng.randrange(1000)
            else:
                creator = rng.randrange(PERSONS)
            since = (EPOCH + timedelta(days=rng.randrange(14000, 19000))).isoformat()
            writer.writerow([i, creator, rng.randrange(1 << 40), since])
    return {"Person": persons, "Comment": comments, "KNOWS": knows, "HAS_CREATOR": creators,
            "knowsEdges": knows_edges}


# ---------------------------------------------------------------------------------------------
# Oracle driving


def run_script(binary: Path, db: Path, statements: list[str], history: Path, scratch: Path):
    script = scratch / "build.txt"
    script.write_text("\n".join(statements + ["CHECKPOINT;", ":quit"]) + "\n")
    result = subprocess.run([str(binary), str(db), "-i", str(script), "-p", str(history)],
                            capture_output=True, text=True, stdin=subprocess.DEVNULL,
                            timeout=1200)
    output = result.stdout + result.stderr
    if result.returncode != 0 or "Error" in output:
        die(f"oracle build failed rc={result.returncode}: {output[-800:]}")


def query_rows(binary: Path, db: Path, history: Path, query: str) -> list[list[str]]:
    """Runs one read-only CSV-mode query; returns rows of rendered fields ('' marks null)."""
    result = subprocess.run([str(binary), str(db), "-r", "-b", "-p", str(history)],
                            input=f":mode csv\n{query}\n:quit\n", capture_output=True, text=True,
                            timeout=1200)
    if result.returncode != 0:
        die(f"oracle query failed rc={result.returncode}: {query}")
    lines = result.stdout.splitlines()
    try:
        start = next(i for i, line in enumerate(lines) if line.startswith("mode set as"))
    except StopIteration:
        die(f"oracle output lacks the CSV mode marker for {query}: {result.stdout[:400]}")
    body = []
    for line in lines[start + 2:]:
        if not line or line.startswith("(") or line.startswith("Time:"):
            break
        body.append(line)
    rows = []
    for fields in csv.reader(io.StringIO("\n".join(body))):
        rows.append(fields)
    return rows


# ---------------------------------------------------------------------------------------------
# Facts


def node_facts(binary: Path, db: Path, history: Path) -> dict:
    tables = {}
    for table, columns in NODE_COLUMNS.items():
        projection = ", ".join(f"n.{name}" for name, _ in columns)
        rows = query_rows(binary, db, history,
                          f"MATCH (n:{table}) RETURN offset(id(n)), {projection};")
        facts = {"rows": len(rows), "columns": {}}
        for index, (name, physical) in enumerate(columns, start=1):
            nulls = 0
            checksum = 0
            distinct = set()
            for row in rows:
                rendered = row[index]
                if rendered == "":
                    nulls += 1
                    continue
                checksum = (checksum + mix(value_hash(physical, rendered), int(row[0]))) & MASK64
                if physical == "STRING":
                    distinct.add(rendered)
            facts["columns"][name] = {
                "physical": physical,
                "nulls": nulls,
                "checksum": str(checksum),
            }
            if physical == "STRING":
                facts["columns"][name]["distinctValues"] = len(distinct)
        offsets = sorted(int(row[0]) for row in rows)
        if offsets != list(range(len(rows))):
            die(f"{table}: node offsets are not dense 0..{len(rows) - 1}")
        facts["nodeGroups"] = (len(rows) + NODE_GROUP_SIZE - 1) // NODE_GROUP_SIZE
        tables[table] = facts
    return tables


def bound_sets(rows: int, hub: int) -> dict:
    """Recorded bound sets: the hub, one dense batch, a sparse spread, and a later group batch."""
    sparse = [3, 4099, 70001, rows // 2 + 5, rows - 1]
    later = NODE_GROUP_SIZE * 2 + 1000
    return {
        "hub": [hub],
        "dense": list(range(0, VECTOR_CAPACITY)),
        "sparse": sorted(set(sparse)),
        "laterGroup": list(range(min(later, rows - VECTOR_CAPACITY),
                                 min(later, rows - VECTOR_CAPACITY) + VECTOR_CAPACITY)),
    }


def rel_facts(binary: Path, db: Path, history: Path, tables: dict) -> dict:
    relations = {}
    for name, spec in RELATIONS.items():
        rows = query_rows(
            binary, db, history,
            f"MATCH (a:{spec['src']})-[r:{name}]->(b:{spec['dst']}) "
            f"RETURN offset(id(a)), offset(id(b)), offset(id(r));")
        edges = [(int(a), int(b), int(r)) for a, b, r in rows]
        directions = {}
        for direction in ("fwd", "bwd"):
            bound_table = spec["src"] if direction == "fwd" else spec["dst"]
            bound_rows = tables[bound_table]["rows"]
            degree = [0] * bound_rows
            neighbor_sum = [0] * bound_rows
            for a, b, _ in edges:
                bound, neighbor = (a, b) if direction == "fwd" else (b, a)
                degree[bound] += 1
                neighbor_sum[bound] = (neighbor_sum[bound] + mix(neighbor, bound)) & MASK64
            hub = max(range(bound_rows), key=lambda node: degree[node])
            sets = {}
            for set_name, nodes in bound_sets(bound_rows, hub).items():
                children = sum(degree[node] for node in nodes)
                checksum = 0
                degree_checksum = 0
                for node in nodes:
                    checksum = (checksum + neighbor_sum[node]) & MASK64
                    degree_checksum = (degree_checksum + mix(degree[node], node)) & MASK64
                entry = {"children": children, "neighborChecksum": str(checksum),
                         "degreeChecksum": str(degree_checksum)}
                if len(nodes) <= 16:
                    entry["nodes"] = nodes
                    entry["degrees"] = [degree[node] for node in nodes]
                else:
                    entry["firstNode"] = nodes[0]
                    entry["nodeCount"] = len(nodes)
                sets[set_name] = entry
            total_checksum = 0
            for node in range(bound_rows):
                total_checksum = (total_checksum + neighbor_sum[node]) & MASK64
            directions[direction] = {
                "boundTable": bound_table,
                "hubNode": hub,
                "hubDegree": degree[hub],
                "boundNodesWithChildren": sum(1 for d in degree if d > 0),
                "children": len(edges),
                "neighborChecksum": str(total_checksum),
                "boundSets": sets,
            }
        relations[name] = {"src": spec["src"], "dst": spec["dst"],
                           "properties": [p for p, _ in spec["properties"]],
                           "directions": directions}
    return relations


def coverage(manifest: dict) -> list[str]:
    problems = []
    nodes = manifest["nodeTables"]
    if nodes["Person"]["nodeGroups"] < 3 or nodes["Comment"]["nodeGroups"] < 3:
        problems.append("node tables must span at least three node groups")
    if nodes["Person"]["columns"]["city"]["distinctValues"] > 64:
        problems.append("Person.city is not dictionary-heavy")
    if nodes["Comment"]["columns"]["locationIP"]["distinctValues"] > 2000:
        problems.append("Comment.locationIP is not dictionary-heavy")
    if nodes["Comment"]["columns"]["browserUsed"]["distinctValues"] > 8:
        problems.append("Comment.browserUsed is not dictionary-heavy")
    if nodes["Person"]["columns"]["birthday"]["nulls"] == 0:
        problems.append("Person.birthday carries no nulls")
    for name, relation in manifest["relationships"].items():
        for direction, facts in relation["directions"].items():
            if facts["children"] == 0:
                problems.append(f"{name} {direction} has no children")
    if manifest["relationships"]["KNOWS"]["directions"]["fwd"]["hubDegree"] <= VECTOR_CAPACITY:
        problems.append("KNOWS fwd hub does not span more than one output batch")
    if manifest["relationships"]["HAS_CREATOR"]["directions"]["bwd"]["hubDegree"] \
            <= VECTOR_CAPACITY:
        problems.append("HAS_CREATOR bwd hub does not span more than one output batch")
    if manifest["dbFile"]["size"] > SIZE_BUDGET_BYTES:
        problems.append(f"database exceeds the {SIZE_BUDGET_BYTES}-byte budget")
    return problems


# ---------------------------------------------------------------------------------------------
# Entry points


def generate(generator: str) -> int:
    binary = oracle_binary()
    ROOT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="mid-scale-") as scratch_name:
        scratch = Path(scratch_name)
        history = scratch / "history"
        history.mkdir()
        csvs = build_csvs(scratch)
        db = scratch / DB_NAME
        # One loader thread keeps COPY's offset assignment, and so the file bytes, deterministic.
        statements = ["CALL THREADS=1;"] + list(SCHEMA)
        for table in ("Person", "Comment", "KNOWS", "HAS_CREATOR"):
            statements.append(f"COPY {table} FROM '{csvs[table]}' (HEADER=true);")
        run_script(binary, db, statements, history, scratch)
        leftovers = sorted(p.name for p in scratch.glob(DB_NAME + ".*"))
        if leftovers:
            die(f"pending artifacts after checkpoint: {leftovers}")
        tables = node_facts(binary, db, history)
        relations = rel_facts(binary, db, history, tables)
        size = db.stat().st_size
        digest = sha256(db)
        manifest = build_manifest(generator, csvs, size, digest, tables, relations)
        problems = coverage(manifest)
        if problems:
            die("; ".join(problems))
        target = ROOT / DB_NAME
        shutil.copyfile(db, target)
    if sha256(target) != digest:
        die(f"{target}: copy differs from the generated database")
    MANIFEST.write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"wrote {target} ({size} bytes) and {MANIFEST}")
    return 0


def build_manifest(
    generator: str, csvs: dict, size: int, digest: str, tables: dict, relations: dict,
) -> dict:
    return {
        "schema": "ladybug4j.mid-scale-fixture-manifest/1",
        "generator": f"python3 {generator} --profile mid-scale",
        "checker": f"python3 {generator} --profile mid-scale --check",
        "target": TARGET,
        "oracle": {
            "assetUrl": CLI_ASSET["assetUrl"],
            "assetSha256": CLI_ASSET["assetSha256"],
            "assetSizeBytes": CLI_ASSET["assetSizeBytes"],
            "reportedVersion": CLI_ASSET["reportedVersion"],
            "source": "released lbug_cli binary used as-is; no compilation performed",
        },
        "seed": SEED,
        "build": {
            "schema": SCHEMA,
            "load": "seeded CSV files loaded with COPY ... (HEADER=true), then CHECKPOINT",
            "persons": PERSONS,
            "comments": COMMENTS,
            "knowsEdges": csvs["knowsEdges"],
            "hasCreatorEdges": COMMENTS,
            "reproducibility": "single-threaded COPY assigns offsets in CSV order (offset == "
            "id); regeneration reproduces every recorded fact and the file size, while the file "
            "bytes differ in the page-zero database ID and the checkpointed catalog/metadata "
            "page that records it",
        },
        "checksums": "wrapping 64-bit sums of mix(a, b) = a * 0x9E3779B97F4A7C15 + b, unsigned "
                     "decimal; see tools/mid_scale_fixture.py",
        "sizeBudgetBytes": SIZE_BUDGET_BYTES,
        "dbFile": {"path": DB_NAME, "size": size, "sha256": digest, "pages": size // 4096},
        "walOrShadowFiles": [],
        "nodeTables": tables,
        "relationships": relations,
    }


def check() -> int:
    if not MANIFEST.is_file():
        die(f"missing manifest {MANIFEST}")
    manifest = json.loads(MANIFEST.read_text())
    db = ROOT / manifest["dbFile"]["path"]
    problems = []
    if not db.is_file():
        problems.append(f"missing database {db}")
    else:
        if db.stat().st_size != manifest["dbFile"]["size"]:
            problems.append("database size differs from the manifest")
        if sha256(db) != manifest["dbFile"]["sha256"]:
            problems.append("database sha256 differs from the manifest")
    for suffix in (".wal", ".wal.checkpoint", ".shadow"):
        if Path(str(db) + suffix).exists():
            problems.append(f"pending artifact {db.name}{suffix} beside the fixture")
    problems += coverage(manifest)
    for problem in problems:
        print(f"FAIL {problem}")
    if not problems:
        print("mid-scale fixture: OK")
    return 1 if problems else 0
