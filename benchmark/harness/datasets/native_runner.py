#!/usr/bin/env python3
"""Native Ladybug benchmark runner: change 102's protocol on the released v0.22.1 `liblbug`.

Stdlib-only (change 103, design D5). The controller validates the arguments and the query file
with the rules and exit codes of the Java runner, verifies the pinned library, hashes the
database, and starts one fresh worker process per query and fork, one at a time, each under
`--fork-timeout`. A worker opens the database read-only, prepares and executes the query once as
the cold run, then warms up and measures with the Java runner's stop rule. Only the
`lbug_connection_execute` call is timed: at v0.22.1 it returns after the plan ran and the result
sits in a materialized FactorizedTable (fixtures/native-v49/provenance/
temporal-hypotheses-native-facts.md). Every execution is drained and checksummed after its timer
stopped, with change 102's checksum (design D6) extended by change 103's words for TIMESTAMP,
DECIMAL and INTERVAL.

The controller writes one `ladybug4j.benchmark-result/1` document atomically, with `engine`
`native`, mode `native`, and null JVM, code generation and C2 facts.

    native_runner.py --db <file> --queries <file> [options]   measure (see --help)
    native_runner.py --self-test                              checksum, client order and option tests
    native_runner.py --worker <spec> <outcome>                one worker (internal)
    native_runner.py --load-worker <spec> <outcome>           one load-mode worker (internal)

With `--clients`, the load mode of change 104.7 runs instead: one worker process opens the
database once and runs that many client threads, each with its own native connection, in the
Java runner's `ClientOrder`; ctypes releases the interpreter lock during every library call, so
executions overlap, while reading results back for verification holds it.

Only the worker imports ctypes; `datasets.py --check-offline` imports this module for the
self-test.
"""

from __future__ import annotations

import hashlib
import json
import math
import os
import platform
import struct
import subprocess
import sys
import tarfile
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(REPO / "tools"))
sys.path.insert(0, str(REPO / "benchmark/harness"))

import harness_config  # noqa: E402
from lbug_oracle import CACHE, NATIVE_TARGET, ORACLE_ASSET  # noqa: E402

RESULT_SCHEMA = "ladybug4j.benchmark-result/1"
LOAD_SCHEMA = "ladybug4j.load-result/1"
JOIN_TIMEOUT_SECONDS = harness_config.get("runner.load.joinTimeoutMillis") / 1000
NOT_PREPARED = f"clients did not prepare in {JOIN_TIMEOUT_SECONDS:g} s"
QUERIES_SCHEMA = "ladybug4j.benchmark-queries/1"
VECTORS = REPO / ("benchmark/src/test/resources/io/github/semyonsinchenko/ladybug4j/benchmark/"
                  "checksum-vectors.json")
ORDER_VECTORS = VECTORS.with_name("client-order-vectors.json")
MASK64 = (1 << 64) - 1
GOLDEN = 0x9E3779B97F4A7C15
MAGIC = b"LBUG"
MAX_CPU = 65_535
PROBE_TIMEOUT_SECONDS = 60
PROC_CPUINFO = Path("/proc/cpuinfo")
SYS_CPU = Path("/sys/devices/system/cpu")

# The defaults in braces come from the harness configuration (render_help).
HELP_TEMPLATE = """\
Usage: native_runner.py --db <database> --queries <file> [options]

Measures queries on a Ladybug database with the original Ladybug library,
warm and cold, and writes one JSON result file in the same format as
ladybug4j-bench. Every query runs in a fresh process per fork; results are
read to the end and checked on every run. Only the query execution is timed;
reading the results back happens after the timer stops.

Options:
  --db <path>              Database file to read. Required.
  --queries <file>         Query file, the same format as ladybug4j-bench.
                           Required.
  --forks <n>              Fresh processes per query. Default: {forks}.
  --warmup-min <time>      Shortest warm-up. Default: {warmupMin}.
  --warmup-max <time>      Longest warm-up. Default: {warmupMax}.
  --window <n>             Recent warm-up runs checked for stability.
                           Default: {window}.
  --spread <fraction>      Warm-up is stable when (max - min) / median of
                           the recent runs is at most this. Default: {spread}.
  --runs <n>               Measured runs per process. Default: {runs}.
  --measure-min <time>     Keep measuring at least this long, even after
                           --runs runs. Default: {measureMin}.
  --measure-max <time>     Longest measurement per process. Default: {measureMax}.
  --fork-timeout <time>    Stop a process that takes longer. Default: {forkTimeout}.
  --threads <n>            Worker threads per query; 0 uses every
                           available CPU. Default: 0.
  --buffer-pool <size>     Memory for the database, such as 512m or 8g.
                           Default: the library's default.
  --clients <n>            Load mode: run all queries at once from n
                           connections, as ladybug4j-bench does. Default: off.
  --seed <n>               Load mode: the seed of each connection's query
                           order. Default: {seed}.
  --load-warmup <time>     Load mode: time before measuring. Default: {loadWarmup}.
  --load-measure <time>    Load mode: time measured. Default: {loadMeasure}.
  --threads-per-query <n>  Load mode: the most threads one query may use, out
                           of --threads. Default: --threads.
  --cpus <list>            Run only on these CPUs, such as 0-3,8 (Linux).
                           Default: no restriction.
  --out <file>             Result file. Default:
                           build/perf/<date-time>-native/result.json.
  --drop-page-cache        Write cached file data to disk and empty the
                           system's file cache before every process, so
                           each process reads the database from disk.
                           Needs root or sudo without a password. Not in
                           load mode.
  --cold-repeats <n>       Start n fresh processes per query that each time
                           only the first run: no warm-up and no measured
                           runs. Replaces --forks and the warm-up and
                           measurement options.
  --series <n>             After the first run, time exactly n runs per
                           process with no warm-up, and keep every time in
                           order (at most {seriesLimit}). Replaces the warm-up and
                           measurement options.
  --help                   Print this help and exit.

Times take a unit: 500ms, 20s or 2m.

Queries with parameters are reported as unsupported. The result file has the
fields of ladybug4j-bench; mode is always native, and the Java and code
generation facts are null.

cold gives the first run of each process, with the fields of ladybug4j-bench.
The library returns a query's results all at once, so firstBatchNanos equals
firstExecutionNanos. processStartToOpenNanos runs from starting the process,
through starting Python and loading the library, until just before the
database opens.

In load mode the result file has the fields of a ladybug4j-bench load result;
verificationNanos lists, per connection, the time spent reading and checking
the results of its measured executions.

Exit codes: 0 when every query is ok or unsupported; 1 when any query
failed, timed out or returned different results between runs; 2 for invalid
arguments or a library that differs from the pinned release.
"""


def render_help(template: str) -> str:
    """`template` with every brace placeholder replaced by its harness configuration value."""
    values = {
        "forks": str(harness_config.get("runner.default.forks")),
        "warmupMin": harness_config.time_text("runner.default.warmupMinMillis"),
        "warmupMax": harness_config.time_text("runner.default.warmupMaxMillis"),
        "window": str(harness_config.get("runner.default.windowRuns")),
        "spread": str(harness_config.get("runner.default.spread")),
        "runs": str(harness_config.get("runner.default.runs")),
        "measureMin": harness_config.time_text("runner.default.measureMinMillis"),
        "measureMax": harness_config.time_text("runner.default.measureMaxMillis"),
        "forkTimeout": harness_config.time_text("runner.default.forkTimeoutMillis"),
        "seed": str(harness_config.get("runner.default.seed")),
        "loadWarmup": harness_config.time_text("runner.default.loadWarmupMillis"),
        "loadMeasure": harness_config.time_text("runner.default.loadMeasureMillis"),
        "seriesLimit": str(2 * harness_config.get("runner.series.completeExecutions")),
    }
    for name, value in values.items():
        template = template.replace("{" + name + "}", value)
    return template


HELP = render_help(HELP_TEMPLATE)
OPTIONS = ("--db", "--queries", "--forks", "--warmup-min", "--warmup-max", "--window", "--spread",
           "--runs", "--measure-min", "--measure-max", "--fork-timeout", "--threads", "--buffer-pool",
           "--clients", "--seed", "--load-warmup", "--load-measure", "--threads-per-query", "--cpus", "--out",
           "--drop-page-cache", "--cold-repeats", "--series", "--help")
# The warm-up and measurement options that --cold-repeats and --series replace.
WARM_OPTIONS = ("--warmup-min", "--warmup-max", "--window", "--spread", "--runs", "--measure-min",
                "--measure-max")
DROP_CACHES = Path("/proc/sys/vm/drop_caches")
COMMAND_TIMEOUT_SECONDS = 120


class Invalid(Exception):
    """An invalid argument, query file, database or library: exit code 2."""


# ---------------------------------------------------------------------------------------------
# Result checksums: change 102 design D6, with change 103 design D6 for the native-only types

MASK = (1 << 64) - 1
MASK128 = (1 << 128) - 1
K = 0x9E3779B97F4A7C15
NULL_WORD = 0x6E756C6C6E756C6C
CANONICAL_NAN = 0x7FF8000000000000
FNV_OFFSET_BASIS = 0xCBF29CE484222325
FNV_PRIME = 0x100000001B3
SIGNED_TYPES = ("INT64", "SERIAL", "INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8",
                "DATE", "TIMESTAMP", "TIMESTAMP_SEC", "TIMESTAMP_MS", "TIMESTAMP_NS",
                "TIMESTAMP_TZ")


def mix(z: int) -> int:
    z &= MASK
    z ^= z >> 30
    z = (z * 0xBF58476D1CE4E5B9) & MASK
    z ^= z >> 27
    z = (z * 0x94D049BB133111EB) & MASK
    return z ^ (z >> 31)


def double_word(value: float) -> int:
    if math.isnan(value):
        return CANONICAL_NAN
    return struct.unpack("<Q", struct.pack("<d", value))[0]


def int128_word(value: int) -> int:
    value &= MASK128
    return mix((value & MASK) ^ mix(value >> 64))


def word(type_name: str, scale: int, value) -> int:
    """The 64-bit word of one value of `type_name`. Integers, dates and timestamps are their
    two's-complement value; DECIMAL `value` is the unscaled integer, INTERVAL a
    (months, days, micros) tuple, INTERNAL_ID an (offset, table) tuple, STRING and JSON UTF-8 bytes,
    BLOB its bytes, UUID its canonical 128-bit value (change 158)."""
    if value is None:
        return NULL_WORD
    if type_name in SIGNED_TYPES:
        return value & MASK
    if type_name == "BOOL":
        return 1 if value else 0
    if type_name in ("INT128", "UUID"):
        # A UUID is its canonical 128-bit value, the 16 big-endian bytes of arrow.uuid.
        return int128_word(value)
    if type_name in ("DOUBLE", "FLOAT"):
        return double_word(value)
    if type_name in ("STRING", "JSON", "BLOB"):
        fnv = FNV_OFFSET_BASIS
        for byte in value:
            fnv = ((fnv ^ byte) * FNV_PRIME) & MASK
        return mix(fnv ^ len(value))
    if type_name == "INTERNAL_ID":
        offset, table = value
        return mix((offset & MASK) ^ mix(table & MASK))
    if type_name == "DECIMAL":
        return mix(int128_word(value) ^ scale)
    if type_name == "INTERVAL":
        months, days, micros = value
        return mix((months & MASK) ^ mix((days & MASK) ^ mix(micros & MASK)))
    raise ValueError(f"no result checksum is defined for {type_name}")


class Checksum:
    """Both result checksums over rows added in order."""

    def __init__(self) -> None:
        self.rows = 0
        self.ordered = K
        self.unordered = 0
        self.first = None

    def add(self, words: list[int]) -> None:
        row = K
        for value in words:
            row = (mix(row ^ value) + K) & MASK
        self.ordered = (mix(self.ordered ^ row) + K) & MASK
        self.unordered = (self.unordered + row) & MASK
        self.rows += 1


def hex64(value: int) -> str:
    return format(value, "016x")


def unscaled(text: str, scale: int) -> int:
    """The unscaled integer of a decimal rendering such as `-12.50` at `scale`."""
    negative = text.startswith("-")
    whole, _, fraction = text.lstrip("+-").partition(".")
    if len(fraction) > scale or not (whole + fraction).isdigit():
        raise ValueError(f"{text!r} is not a decimal of scale {scale}")
    number = int(whole + fraction.ljust(scale, "0"))
    return -number if negative else number


def decimal_type(type_name: str) -> tuple[str, int]:
    """`DECIMAL(18,2)` as (`DECIMAL`, 2); any other type with scale 0."""
    if type_name.startswith("DECIMAL("):
        return "DECIMAL", int(type_name[:-1].split(",")[1])
    return type_name, 0


def vector_value(type_name: str, scale: int, value):
    """A JSON test-vector value as `word` takes it."""
    if value is None:
        return None
    if type_name in ("DOUBLE", "FLOAT"):
        number = float(value)
        if type_name == "FLOAT":
            number = struct.unpack("<f", struct.pack("<f", number))[0]
        return number
    if type_name in ("UINT64", "INT128"):
        return int(value)
    if type_name in ("STRING", "JSON"):
        return value.encode()
    if type_name == "BLOB":
        return bytes.fromhex(value)
    if type_name == "UUID":
        return int(value.replace("-", ""), 16)
    if type_name == "INTERNAL_ID":
        return value["offset"], value["table"]
    if type_name == "DECIMAL":
        return unscaled(value, scale)
    if type_name == "INTERVAL":
        return value["months"], value["days"], value["micros"]
    return value


def self_test_problems() -> list[str]:
    """Both checksums of every committed test vector, recomputed."""
    problems = []
    document = json.loads(VECTORS.read_text())
    for vector in document["vectors"]:
        columns = [decimal_type(type_name) for type_name in vector["types"]]
        checksum = Checksum()
        for row in vector["rows"]:
            checksum.add([word(type_name, scale, vector_value(type_name, scale, value))
                          for (type_name, scale), value in zip(columns, row)])
        actual = (hex64(checksum.ordered), hex64(checksum.unordered))
        if actual != (vector["checksum"], vector["unorderedChecksum"]):
            problems.append(f"checksum vector {vector['name']}: computed {actual}, committed "
                            f"{(vector['checksum'], vector['unorderedChecksum'])}")
    return problems


class ClientOrder:
    """The Java runner's `ClientOrder`: per-round Fisher-Yates permutations of the query indices,
    driven by SplitMix64 seeded with `seed ^ ((client + 1) * GOLDEN)`, all modulo 2^64."""

    def __init__(self, seed: int, client: int, queries: int):
        if queries < 1 or client < 0:
            raise ValueError(f"queries {queries}, client {client}")
        self.state = (seed ^ ((client + 1) * GOLDEN)) & MASK64
        self.round = list(range(queries))
        self.position = queries

    def next(self) -> int:
        if self.position == len(self.round):
            self.round = list(range(len(self.round)))
            for i in range(len(self.round) - 1, 0, -1):
                j = self.split_mix() % (i + 1)
                self.round[i], self.round[j] = self.round[j], self.round[i]
            self.position = 0
        index = self.round[self.position]
        self.position += 1
        return index

    def split_mix(self) -> int:
        self.state = (self.state + GOLDEN) & MASK64
        z = self.state
        z = ((z ^ (z >> 30)) * 0xBF58476D1CE4E5B9) & MASK64
        z = ((z ^ (z >> 27)) * 0x94D049BB133111EB) & MASK64
        return z ^ (z >> 31)


def order_problems() -> list[str]:
    """Every committed client-order vector, recomputed."""
    problems = []
    for vector in json.loads(ORDER_VECTORS.read_text())["vectors"]:
        order = ClientOrder(vector["seed"], vector["client"], vector["queries"])
        actual = [order.next() for _ in vector["order"]]
        if actual != vector["order"]:
            problems.append(f"client order vector {vector['name']}: computed {actual}, committed "
                            f"{vector['order']}")
    return problems


# ---------------------------------------------------------------------------------------------
# Controller: arguments, query file, library, database, machine


def duration_nanos(name: str, value: str, zero_allowed: bool) -> int:
    text = value.strip().lower()
    for unit, nanos in (("ms", 1_000_000), ("s", 1_000_000_000), ("m", 60_000_000_000)):
        if text.endswith(unit):
            digits = text[:-len(unit)]
            break
    else:
        raise Invalid(f"{name} needs a time with a unit, such as 500ms, 20s or 2m; got '{value}'")
    if not digits.isdigit():
        raise Invalid(f"{name} needs a time with a unit, such as 500ms, 20s or 2m; got '{value}'")
    amount = int(digits)
    if (amount == 0 and not zero_allowed) or amount > 1_000_000_000:
        raise Invalid(f"{name} is out of range: {value}")
    return amount * nanos


def integer(name: str, value: str, minimum: int) -> int:
    try:
        number = int(value.strip())
    except ValueError:
        raise Invalid(f"{name} must be a whole number, got '{value}'") from None
    if number < minimum:
        raise Invalid(f"{name} must be at least 1, got {value}" if minimum == 1 else
                      f"{name} must not be negative, got {value}")
    return number


def fraction(name: str, value: str) -> float:
    try:
        number = float(value.strip())
    except ValueError:
        raise Invalid(f"{name} must be a number, got '{value}'") from None
    if not number >= 0 or math.isinf(number):
        raise Invalid(f"{name} must be a number of at least 0, got {value}")
    return number


def size(name: str, value: str) -> int:
    text = value.strip().lower()
    shift = {"k": 10, "m": 20, "g": 30}.get(text[-1:], 0)
    digits = text[:-1] if shift else text
    if not digits.isdigit():
        raise Invalid(f"{name} needs a size such as 512m or 8g; got '{value}'")
    amount = int(digits)
    if amount < 1 or amount > ((1 << 63) - 1) >> shift:
        raise Invalid(f"{name} is out of range: {value}")
    return amount << shift


def cpu_list(value: str) -> list[int]:
    cpus = set()
    for part in value.strip().split(","):
        first, dash, last = part.partition("-")
        if not first.isdigit() or (dash and not last.isdigit()):
            raise Invalid(f"--cpus needs a CPU list such as 0-3 or 0-3,8; got '{value}'")
        low, high = int(first), int(last) if dash else int(first)
        if high < low or high > MAX_CPU:
            raise Invalid(f"--cpus needs a CPU list such as 0-3 or 0-3,8; got '{value}'")
        cpus.update(range(low, high + 1))
    return sorted(cpus)


def option_problems() -> list[str]:
    """The change 150-0 options: --cold-repeats and --series parse and refuse as the Java runner's
    RunnerOptions, a page cache that cannot be dropped refuses naming the option, a writable drop
    file receives `3`."""
    problems = []
    with tempfile.TemporaryDirectory(prefix="native-runner-self-test-") as scratch_name:
        scratch = Path(scratch_name)
        db = scratch / "db"
        db.write_bytes(b"")
        base = ["--db", str(db), "--queries", str(scratch / "queries.json")]
        options = parse(base + ["--cold-repeats", "3"], scratch, "stamp")
        if (options["forks"], options["coldRepeats"], options["series"]) != (3, 3, 0):
            problems.append(f"self-test: --cold-repeats 3 gives {options}")
        options = parse(base + ["--series", "200", "--forks", "2"], scratch, "stamp")
        if (options["forks"], options["series"]) != (2, 200):
            problems.append(f"self-test: --series 200 --forks 2 gives {options}")
        for args, expected in (
                (["--cold-repeats", "2", "--series", "5"], "exclude each other"),
                (["--cold-repeats", "2", "--forks", "2"], "do not also give --forks"),
                (["--series", "5", "--runs", "3"], "--runs does not apply with --series"),
                (["--cold-repeats", "2", "--warmup-max", "1s"],
                 "--warmup-max does not apply with --cold-repeats"),
                (["--series", "5", "--clients", "2"], "load mode"),
                (["--drop-page-cache", "--clients", "2"], "--drop-page-cache does not apply"),
                (["--series", str(SERIES_LIMIT + 1)], f"at most {SERIES_LIMIT}"),
                (["--series", "0"], "at least 1")):
            try:
                parse(base + args, scratch, "stamp")
                problems.append(f"self-test: {args} was accepted")
            except Invalid as invalid:
                if expected not in str(invalid):
                    problems.append(f"self-test: {args} is refused with '{invalid}'")
        # Programs are recorded, not run: `sudo` is refused as without passwordless sudo.
        commands = []

        def recorded(command: list[str], text: str | None) -> None:
            commands.append(command)
            if command[0] == "sudo":
                raise OSError("sudo: a password is required")

        missing = scratch / "missing" / "drop_caches"
        for sudo in (False, True):
            commands.clear()
            try:
                probe_page_cache(missing, sudo, recorded)
                problems.append("self-test: a page cache that cannot be dropped was accepted")
            except Invalid as invalid:
                if "--drop-page-cache" not in str(invalid):
                    problems.append(f"self-test: the page-cache refusal says '{invalid}'")
            expected = [["sync"]] + ([["sudo", "-n", "tee", str(missing)]] if sudo else [])
            if commands != expected:
                problems.append(f"self-test: the page-cache drop ran {commands}, not {expected}")
        drop = scratch / "drop_caches"
        commands.clear()
        probe_page_cache(drop, True, recorded)
        if drop.read_text() != "3\n" or commands != [["sync"]]:
            problems.append(f"self-test: the page-cache drop wrote {drop.read_text()!r} after "
                            f"{commands}")
    return problems


def parse(args: list[str], working: Path, stamp: str) -> dict | None:
    """The validated options, or None when only the help was asked for."""
    config = harness_config
    options = {"db": None, "queries": None, "forks": config.get("runner.default.forks"),
               "warmupMin": config.nanos("runner.default.warmupMinMillis"),
               "warmupMax": config.nanos("runner.default.warmupMaxMillis"),
               "window": config.get("runner.default.windowRuns"),
               "spread": config.get("runner.default.spread"), "runs": config.get("runner.default.runs"),
               "measureMin": config.nanos("runner.default.measureMinMillis"),
               "measureMax": config.nanos("runner.default.measureMaxMillis"),
               "forkTimeout": config.nanos("runner.default.forkTimeoutMillis"), "threads": 0,
               "bufferPool": 0, "clients": 0, "seed": config.get("runner.default.seed"),
               "loadWarmup": config.nanos("runner.default.loadWarmupMillis"),
               "loadMeasure": config.nanos("runner.default.loadMeasureMillis"), "threadsPerQuery": 0,
               "cpus": None, "out": None, "dropPageCache": False, "coldRepeats": 0, "series": 0}
    given = set()
    i = 0
    while i < len(args):
        name = args[i]
        if name not in OPTIONS:
            raise Invalid(f"unknown option {name}; see --help")
        if name == "--help":
            return None
        given.add(name)
        if name == "--drop-page-cache":
            options["dropPageCache"] = True
            i += 1
            continue
        if i + 1 >= len(args):
            raise Invalid(f"{name} needs a value")
        value = args[i + 1]
        i += 2
        if name == "--db":
            options["db"] = Path(value)
        elif name == "--queries":
            options["queries"] = Path(value)
        elif name == "--forks":
            options["forks"] = integer(name, value, 1)
        elif name == "--warmup-min":
            options["warmupMin"] = duration_nanos(name, value, True)
        elif name == "--warmup-max":
            options["warmupMax"] = duration_nanos(name, value, False)
        elif name == "--window":
            options["window"] = integer(name, value, 1)
        elif name == "--spread":
            options["spread"] = fraction(name, value)
        elif name == "--runs":
            options["runs"] = integer(name, value, 1)
        elif name == "--measure-min":
            options["measureMin"] = duration_nanos(name, value, True)
        elif name == "--measure-max":
            options["measureMax"] = duration_nanos(name, value, False)
        elif name == "--fork-timeout":
            options["forkTimeout"] = duration_nanos(name, value, False)
        elif name == "--threads":
            options["threads"] = integer(name, value, 0)
        elif name == "--buffer-pool":
            options["bufferPool"] = size(name, value)
        elif name == "--clients":
            options["clients"] = integer(name, value, 1)
        elif name == "--seed":
            options["seed"] = integer(name, value, 0)
        elif name == "--load-warmup":
            options["loadWarmup"] = duration_nanos(name, value, True)
        elif name == "--load-measure":
            options["loadMeasure"] = duration_nanos(name, value, False)
        elif name == "--threads-per-query":
            options["threadsPerQuery"] = integer(name, value, 1)
        elif name == "--cpus":
            cpu_list(value)
            options["cpus"] = value
        elif name == "--cold-repeats":
            options["coldRepeats"] = integer(name, value, 1)
        elif name == "--series":
            options["series"] = integer(name, value, 1)
        else:
            options["out"] = Path(value)
    if options["db"] is None:
        raise Invalid("missing --db: the database file to read")
    if not options["db"].is_file():
        raise Invalid(f"the database {options['db']} does not exist")
    if options["queries"] is None:
        raise Invalid("missing --queries: the query file")
    if options["warmupMax"] < options["warmupMin"]:
        raise Invalid("--warmup-max is shorter than --warmup-min")
    if options["measureMax"] < options["measureMin"]:
        raise Invalid("--measure-max is shorter than --measure-min")
    if options["seed"] > (1 << 63) - 1:
        raise Invalid(f"--seed is out of range: {options['seed']}")
    if options["threadsPerQuery"] and not options["clients"]:
        raise Invalid("--threads-per-query applies only with --clients")
    if options["dropPageCache"] and options["clients"]:
        raise Invalid("--drop-page-cache does not apply in load mode (--clients)")
    if options["coldRepeats"] or options["series"]:
        repeat = "--cold-repeats" if options["coldRepeats"] else "--series"
        if options["coldRepeats"] and options["series"]:
            raise Invalid("--cold-repeats and --series exclude each other")
        if options["clients"]:
            raise Invalid(f"{repeat} does not apply in load mode (--clients)")
        if options["coldRepeats"] and "--forks" in given:
            raise Invalid("--cold-repeats sets the number of processes; do not also give --forks")
        for option in WARM_OPTIONS:
            if option in given:
                raise Invalid(f"{option} does not apply with {repeat}")
        if options["series"] > SERIES_LIMIT:
            raise Invalid(f"--series must be at most {SERIES_LIMIT}, got {options['series']}")
        if options["coldRepeats"]:
            options["forks"] = options["coldRepeats"]
    out = options["out"]
    if out is None:
        out = working / "build/perf" / f"{stamp}-native" / "result.json"
    elif not out.is_absolute():
        out = working / out
    options["out"] = Path(os.path.normpath(out))
    # Threads 0 becomes the CPUs this process may use, so every worker and the document name
    # the same count; the library's own default would count every CPU of the machine.
    if options["threads"] == 0:
        options["threads"] = len(cpu_list(options["cpus"])) if options["cpus"] else \
            len(os.sched_getaffinity(0))
    options["db"] = options["db"].resolve()
    options["queries"] = options["queries"].resolve()
    return options


def read_queries(path: Path) -> list[dict]:
    """The query file's entries, with the Java runner's rules (QueryFile.read)."""
    try:
        text = path.read_text(encoding="utf-8")
    except OSError as failure:
        raise Invalid(f"cannot read the query file {path}: {failure}") from None
    try:
        document = json.loads(text)
    except json.JSONDecodeError as malformed:
        raise Invalid(f"the query file {path} is not valid JSON: {malformed}") from None
    if not isinstance(document, dict):
        raise Invalid(f"the query file {path} is not a JSON object")
    if document.get("schema") != QUERIES_SCHEMA:
        raise Invalid(f'the query file {path} must have "schema": "{QUERIES_SCHEMA}"')
    queries = document.get("queries")
    if not isinstance(queries, list) or not queries:
        raise Invalid(f'the query file {path} must list at least one entry under "queries"')
    entries = []
    names = set()
    for index, entry in enumerate(queries, 1):
        if not isinstance(entry, dict):
            raise Invalid(f"query entry {index} is not a JSON object")
        name = entry.get("name")
        if not isinstance(name, str) or not name.strip():
            raise Invalid(f"query entry {index} has an empty name")
        label = f"query entry {index} '{name}'"
        if name in names:
            raise Invalid(f"{label} repeats the name '{name}'")
        names.add(name)
        if ("cypher" in entry) == ("path" in entry):
            raise Invalid(f"{label} must have exactly one of cypher and path")
        if "cypher" in entry:
            cypher = entry["cypher"]
            if not isinstance(cypher, str) or not cypher.strip():
                raise Invalid(f"{label} has an empty cypher text")
        else:
            relative = entry["path"]
            if not isinstance(relative, str) or not relative.strip():
                raise Invalid(f"{label} has an empty path")
            query_path = path.parent / relative
            try:
                cypher = query_path.read_text(encoding="utf-8").strip()
            except OSError:
                raise Invalid(f"{label} names the path {query_path}, which cannot be read") \
                    from None
            if not cypher:
                raise Invalid(f"{label} names the empty file {query_path}")
        parameters = entry.get("parameters", {})
        if not isinstance(parameters, dict):
            raise Invalid(f"{label} has parameters that are not a JSON object")
        for key in entry:
            if key not in ("name", "cypher", "path", "parameters"):
                raise Invalid(f"{label} has the unknown field '{key}'")
        entries.append({"name": name, "cypher": cypher, "parameters": parameters})
    return entries


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def pinned_library() -> Path:
    """The extracted library, after the release archive and the library inside it match the
    pin; extracts the cached archive when needed and never downloads."""
    archive = CACHE / ORACLE_ASSET["asset"]
    if not archive.is_file():
        raise Invalid(f"the pinned liblbug archive {archive} is missing; run any native fixture "
                      f"capture (for example `make ldbc-capture`) once to download it")
    actual = sha256(archive)
    if actual != ORACLE_ASSET["assetSha256"]:
        raise Invalid(f"the liblbug archive {archive} has SHA-256 {actual}; the pinned release "
                      f"has {ORACLE_ASSET['assetSha256']}")
    with tarfile.open(archive) as tar:
        member = next((m for m in tar.getmembers() if m.isfile() and
                       Path(m.name).name == ORACLE_ASSET["library"]), None)
        if member is None:
            raise Invalid(f"the pinned release archive holds no {ORACLE_ASSET['library']}")
        expected = hashlib.sha256(tar.extractfile(member).read()).hexdigest()
        library = CACHE / "lib" / ORACLE_ASSET["library"]
        if not library.is_file():
            tar.extractall(CACHE / "lib", filter="data")
    actual = sha256(library)
    if actual != expected:
        raise Invalid(f"the library {library} has SHA-256 {actual}; the pinned release archive "
                      f"holds {expected}")
    return library


def probe_version(library: Path) -> str:
    """The version the library reports, read in a short-lived process."""
    try:
        probe = subprocess.run([sys.executable, "-I", str(Path(__file__).resolve()), "--probe",
                                str(library)], capture_output=True, text=True,
                               stdin=subprocess.DEVNULL, timeout=PROBE_TIMEOUT_SECONDS)
    except subprocess.TimeoutExpired:
        raise Invalid(f"the library {library} did not report its version within "
                      f"{PROBE_TIMEOUT_SECONDS} s") from None
    version = probe.stdout.strip()
    if probe.returncode != 0 or version != ORACLE_ASSET["reportedVersion"]:
        raise Invalid(f"the library {library} reports version {version!r}; "
                      f"{ORACLE_ASSET['reportedVersion']!r} is pinned")
    return version


def probe_pinning(cpus: str) -> None:
    try:
        probe = subprocess.run(["taskset", "-c", cpus, "true"], capture_output=True,
                               stdin=subprocess.DEVNULL, timeout=10)
    except FileNotFoundError:
        raise Invalid(f"--cpus {cpus}: CPU pinning is unavailable because taskset cannot be "
                      f"started") from None
    except subprocess.TimeoutExpired:
        raise Invalid(f"--cpus {cpus}: CPU pinning is unavailable because taskset did not "
                      f"finish") from None
    if probe.returncode != 0:
        raise Invalid(f"--cpus {cpus}: CPU pinning is unavailable; this machine cannot run on "
                      f"these CPUs")


def run_checked(command: list[str], text: str | None) -> None:
    """Runs `command` with `text` on its standard input under COMMAND_TIMEOUT_SECONDS; raises
    OSError with its output unless it exits with code 0."""
    try:
        done = subprocess.run(command, input=text, capture_output=True, text=True,
                              timeout=COMMAND_TIMEOUT_SECONDS,
                              stdin=None if text is not None else subprocess.DEVNULL)
    except subprocess.TimeoutExpired:
        raise OSError(f"{' '.join(command)} did not finish within "
                      f"{COMMAND_TIMEOUT_SECONDS} s") from None
    if done.returncode != 0:
        output = (done.stdout + done.stderr).strip()
        raise OSError(f"{' '.join(command)} exited with code {done.returncode}"
                      + (f": {output}" if output else ""))


def drop_page_cache(target: Path = DROP_CACHES, sudo: bool = True, run=run_checked) -> None:
    """`sync`, then `3` written to `target`: directly, or through `sudo -n tee` (never a password
    prompt) when the direct write is refused and `sudo` is true; as the Java runner's
    `ProcessWorkerLauncher.dropPageCache`. `run` runs each program (the self-test records them).
    Raises OSError naming the step that failed."""
    run(["sync"], None)
    try:
        target.write_text("3\n")
        return
    except OSError as direct:
        if not sudo:
            raise OSError(f"writing {target} failed: {direct}") from None
    run(["sudo", "-n", "tee", str(target)], "3\n")


def probe_page_cache(target: Path = DROP_CACHES, sudo: bool = True, run=run_checked) -> None:
    """Drops the cache once before any fork; raises Invalid naming --drop-page-cache if it cannot."""
    try:
        drop_page_cache(target, sudo, run)
    except OSError as refused:
        raise Invalid(f"--drop-page-cache: the page cache cannot be dropped ({refused}); it needs "
                      f"root or sudo without a password") from None


def database_facts(path: Path) -> dict:
    """The database path, header storage version, size and SHA-256. The version is the
    little-endian uint64 after the four magic bytes, as DatabaseHeader decodes it."""
    with path.open("rb") as handle:
        head = handle.read(12)
    if len(head) < 12 or head[:4] != MAGIC:
        raise Invalid(f"the database {path} cannot be read: it is not a Ladybug database file")
    version = int.from_bytes(head[4:12], "little")
    if version != NATIVE_TARGET["storageVersion"]:
        raise Invalid(f"the database {path} has storage version {version}; version "
                      f"{NATIVE_TARGET['storageVersion']} is required")
    for suffix in (".wal", ".wal.checkpoint", ".shadow"):
        if Path(str(path) + suffix).exists():
            raise Invalid(f"the database {path} has a pending {suffix} file next to it")
    return {"path": str(path), "storageVersion": version, "sizeBytes": path.stat().st_size,
            "sha256": sha256(path)}


def read_text(path: Path) -> str | None:
    try:
        return path.read_text().strip()
    except OSError:
        return None


def machine_facts(cpus: str | None) -> dict:
    """The facts of MachineFacts.collect in the Java runner."""
    online = None
    listed = read_text(SYS_CPU / "online")
    if listed:
        try:
            online = cpu_list(listed)
        except Invalid:
            online = None
    if online is None:
        online = list(range(os.cpu_count() or 1))
    used = cpu_list(cpus) if cpus else online
    model = None
    for line in (read_text(PROC_CPUINFO) or "").splitlines():
        if line.startswith("model name"):
            model = line.partition(":")[2].strip() or None
            break

    def per_cpu(file: str, numeric: bool):
        values = {}
        for cpu in used:
            text = read_text(SYS_CPU / f"cpu{cpu}" / "cpufreq" / file)
            values[str(cpu)] = (int(text) if text and text.isdigit() else None) if numeric \
                else text
        return values if any(value is not None for value in values.values()) else None

    return {"cpuModel": model, "logicalCpus": len(online), "cpus": cpus,
            "frequenciesKHz": per_cpu("scaling_cur_freq", True),
            "governors": per_cpu("scaling_governor", False)}


def write_atomically(target: Path, document) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    handle, temporary = tempfile.mkstemp(dir=target.parent, prefix=f".{target.name}",
                                         suffix=".tmp")
    try:
        with os.fdopen(handle, "w", encoding="utf-8") as out:
            json.dump(document, out, indent=2, allow_nan=False)
            out.write("\n")
        os.replace(temporary, target)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


SLOW_MEDIAN_FACTOR = harness_config.get("runner.slowExecution.medianFactor")


def slow_streaks(times: list[int]) -> tuple[int, int]:
    """The count of `times` slower than SLOW_MEDIAN_FACTOR times their median and the longest run of such times in
    a row (change 135.6.1), as the Java runner's `BenchmarkWorker.slowStreaks`."""
    if not times:
        return 0, 0
    ordered = sorted(times)
    n = len(ordered)
    median = ordered[n // 2] if n % 2 else (ordered[n // 2 - 1] + ordered[n // 2]) / 2
    slow = streak = longest = 0
    for time_ in times:
        if time_ > SLOW_MEDIAN_FACTOR * median:
            slow += 1
            streak += 1
            longest = max(longest, streak)
        else:
            streak = 0
    return slow, longest


def summarize(times: list[int]) -> dict:
    """Statistics.summarize of the Java runner: median, nearest-rank p95, mean and minimum."""
    ordered = sorted(times)
    n = len(ordered)
    if n == 0:
        return {"runs": 0, "medianNanos": None, "p95Nanos": None, "meanNanos": None,
                "minNanos": None}
    median = float(ordered[n // 2]) if n % 2 else ordered[n // 2 - 1] / 2 + ordered[n // 2] / 2
    return {"runs": n, "medianNanos": median, "p95Nanos": ordered[math.ceil(0.95 * n) - 1],
            "meanNanos": sum(ordered) / n, "minNanos": ordered[0]}


def empty_entry(name: str) -> dict:
    return {"name": name, "mode": "native", "status": None, "diagnosticId": None,
            "message": None, "rows": None, "columnTypes": None, "checksum": None,
            "unorderedChecksum": None, "orderStable": None, "consistentAcrossModes": None,
            "cold": None, "warmup": None, "warm": None, "codegen": None, "c2": None,
            "memory": None, "series": None, "phaseSplit": None, "process": None, "jit": None,
            "compilation": None, "measuredWindow": None, "profiles": None}


def peak_rss_bytes() -> int | None:
    """This process's peak resident set size (ru_maxrss is in KiB on Linux)."""
    try:
        import resource
        return resource.getrusage(resource.RUSAGE_SELF).ru_maxrss * 1024
    except (ImportError, OSError):
        return None


def native_memory(peak: int | None) -> dict:
    """The memory facts of a native fork: only the peak resident set is known (change 124.1)."""
    return {"peakRssBytes": peak, "heapAllocatedBytesPerExecution": None, "gcCount": None,
            "gcTimeMillis": None, "nativeReservedBytes": None, "poolHighWaterBytes": None}


SERIES_COMPLETE = harness_config.get("runner.series.completeExecutions")
SERIES_LIMIT = 2 * SERIES_COMPLETE


class Series:
    """ExecutionSeries of the Java runner: every warm-up and measured time in order, the first
    10,000 kept and a seeded reservoir sample of 10,000 of the rest above 20,000 executions."""

    def __init__(self, seed: int) -> None:
        import random
        self.random = random.Random(seed)
        self.nanos: list[int] = []
        self.index: list[int] | None = None
        self.executions = 0
        self.warmup_executions: int | None = None

    def add(self, nanos: int) -> None:
        execution = self.executions
        self.executions += 1
        if execution < SERIES_LIMIT:
            self.nanos.append(nanos)
            return
        if self.index is None:
            self.index = list(range(SERIES_COMPLETE, SERIES_LIMIT))
        slot = self.random.randrange(execution - SERIES_COMPLETE + 1)
        if slot < SERIES_COMPLETE:
            self.nanos[SERIES_COMPLETE + slot] = nanos
            self.index[slot] = execution

    def to_json(self) -> dict:
        nanos, index = self.nanos, None
        if self.index is not None:
            pairs = sorted(zip(self.index, self.nanos[SERIES_COMPLETE:]))
            index = list(range(SERIES_COMPLETE)) + [position for position, _ in pairs]
            nanos = self.nanos[:SERIES_COMPLETE] + [time for _, time in pairs]
        warmup = self.executions if self.warmup_executions is None else self.warmup_executions
        return {"executions": self.executions, "warmupExecutions": warmup,
                "sampled": index is not None, "index": index, "nanos": nanos}


COUNTER_NAMES = ("voluntaryContextSwitches", "involuntaryContextSwitches", "minorPageFaults",
                 "majorPageFaults", "threadsRead")


def thread_switches() -> dict[int, tuple[int, int]] | None:
    """Each readable thread's voluntary and involuntary context switches from
    /proc/self/task/<tid>/status; a thread that ends while being read is skipped; None when the
    task list is unreadable."""
    try:
        entries = list(Path("/proc/self/task").iterdir())
    except OSError:
        return None
    threads = {}
    for entry in entries:
        values = {}
        try:
            for line in (entry / "status").read_text().splitlines():
                name, _, value = line.partition(":")
                if name in ("voluntary_ctxt_switches", "nonvoluntary_ctxt_switches"):
                    values[name] = int(value)
            tid = int(entry.name)
        except (OSError, ValueError):
            continue
        if len(values) == 2:
            threads[tid] = (values["voluntary_ctxt_switches"],
                            values["nonvoluntary_ctxt_switches"])
    return threads


def process_counters() -> dict:
    """ProcessFacts of the Java runner: context switches summed over every thread and page faults
    of this process from procfs, null where it is missing. The per-thread readings stay under
    "threads" for process_facts and are not written."""
    counters = {name: None for name in COUNTER_NAMES}
    threads = thread_switches()
    if threads is not None:
        counters["voluntaryContextSwitches"] = sum(v for v, _ in threads.values())
        counters["involuntaryContextSwitches"] = sum(i for _, i in threads.values())
        counters["threadsRead"] = len(threads)
    counters["threads"] = threads
    try:
        text = Path("/proc/self/stat").read_text()
        after = text[text.rindex(")") + 1:].split()
        counters["minorPageFaults"], counters["majorPageFaults"] = int(after[7]), int(after[9])
    except (OSError, ValueError, IndexError):
        pass
    return counters


def counters_since(later: dict, earlier: dict) -> dict:
    """later - earlier as ProcessFacts.Counters.since: each thread of the later reading from its
    own earlier reading, or whole when it started later; a thread that ended adds nothing."""
    since = {name: None for name in COUNTER_NAMES}
    if later["threads"] is not None and earlier["threads"] is not None:
        voluntary = involuntary = 0
        for tid, (v, i) in later["threads"].items():
            v0, i0 = earlier["threads"].get(tid, (0, 0))
            voluntary += v - v0
            involuntary += i - i0
        since.update(voluntaryContextSwitches=voluntary, involuntaryContextSwitches=involuntary)
    for name in ("minorPageFaults", "majorPageFaults"):
        if later[name] is not None and earlier[name] is not None:
            since[name] = later[name] - earlier[name]
    since["threadsRead"] = later["threadsRead"]
    return since


def process_facts(counters: dict, measured_start: dict | None,
                  measured_end: dict | None) -> dict:
    """The process facts of a native fork from its whole-fork reading `counters`, taken before
    the database closed; the JVM-only peak threads and safepoints are null."""
    facts = {name: counters[name] for name in COUNTER_NAMES}
    facts.update(peakThreads=None, safepoints=None, safepointNanos=None, measured=None)
    if measured_start is not None and measured_end is not None:
        facts["measured"] = counters_since(measured_end, measured_start)
        facts["measured"].update(safepoints=None, safepointNanos=None)
    return facts


def merge(name: str, forks: list[dict]) -> dict:
    """The entry of one query over its forks' outcomes, as the Java controller merges them."""
    entry = empty_entry(name)
    first = forks[0]
    deciding = next((fork for fork in forks if fork["status"] != "ok"), first)
    status = deciding["status"]
    entry.update(status=status, diagnosticId=deciding.get("diagnosticId"),
                 message=deciding.get("message"))
    if first.get("rows") is not None:
        entry.update(rows=first["rows"], columnTypes=first["columnTypes"],
                     checksum=first["checksum"], unorderedChecksum=first["unorderedChecksum"])
        order_stable = True
        for fork in forks:
            order_stable &= fork.get("orderStable") is not False
            order_stable &= fork.get("checksum") == first["checksum"]
            if status == "ok" and (fork.get("rows") != first["rows"] or
                                   fork.get("unorderedChecksum") != first["unorderedChecksum"]):
                status = "mismatch"
                entry.update(status=status, message="forks of this query returned different "
                                                    "results")
        entry["orderStable"] = order_stable
    entry["cold"] = [fork.get("cold") for fork in forks]
    entry["warmup"] = [fork.get("warmup") for fork in forks]
    if all(value is None for value in entry["cold"]):
        entry["cold"] = None
    if all(value is None for value in entry["warmup"]):
        entry["warmup"] = None
    # phaseSplit stays null: natively only the execute call is timed, and it returns after the
    # plan ran with the result materialized.
    for field in ("memory", "series", "phaseSplit", "process", "measuredWindow"):
        entry[field] = [fork.get(field) for fork in forks]
        if all(value is None for value in entry[field]):
            entry[field] = None
    # Cold-only forks (--cold-repeats) measure no warm runs.
    if status == "ok" and all(fork.get("measuredNanos") is not None for fork in forks):
        entry["warm"] = summarize([time for fork in forks for time in fork["measuredNanos"]])
        # Change 132.2: each process's own median beside the pooled statistics.
        entry["warm"]["forkMedianNanos"] = [summarize(fork["measuredNanos"])["medianNanos"]
                                            for fork in forks]
    return entry


def run_fork(options: dict, library: Path, workers: Path, index: int, query: dict,
             fork: int) -> dict:
    base = workers / f"q{index + 1}-native-fork{fork + 1}"
    spec_file = Path(f"{base}-spec.json")
    outcome_file = Path(f"{base}-outcome.json")
    log_file = Path(f"{base}.log")
    outcome_file.unlink(missing_ok=True)
    spec = {"name": query["name"], "cypher": query["cypher"], "fork": fork,
            "database": str(options["db"]), "library": str(library),
            "threads": options["threads"], "bufferPoolBytes": options["bufferPool"],
            "warmupMinNanos": options["warmupMin"], "warmupMaxNanos": options["warmupMax"],
            "window": options["window"], "spread": options["spread"], "runs": options["runs"],
            "measureMinNanos": options["measureMin"], "measureMaxNanos": options["measureMax"],
            "coldOnly": bool(options.get("coldRepeats")), "series": options.get("series", 0)}
    write_atomically(spec_file, spec)
    if options.get("dropPageCache"):
        drop_page_cache()
    command = [sys.executable, "-I", str(Path(__file__).resolve()), "--worker", str(spec_file),
               str(outcome_file)]
    if options["cpus"]:
        command = ["taskset", "-c", options["cpus"], *command]
    timeout = options["forkTimeout"] / 1e9
    timed_out = False
    with log_file.open("w") as log:
        spawned_epoch = time.time_ns()
        spawned = time.perf_counter_ns()
        try:
            ended = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT,
                                   stdin=subprocess.DEVNULL, timeout=timeout)
            code = ended.returncode
        except subprocess.TimeoutExpired:
            timed_out = True
            code = None
        spawn_to_exit = time.perf_counter_ns() - spawned
    outcome = None
    if outcome_file.is_file():
        try:
            outcome = json.loads(outcome_file.read_text())
        except json.JSONDecodeError:
            outcome = None
    if outcome and isinstance(outcome.get("cold"), dict):
        cold = outcome["cold"]
        cold["spawnToExitNanos"] = spawn_to_exit
        # The spawn instant and the worker's open instant share the wall clock, as in the Java
        # runner; the kernel's process start time is off by up to a second.
        cold["processStartToOpenNanos"] = cold["openEpochNanos"] - spawned_epoch \
            if isinstance(cold.get("openEpochNanos"), int) else None
    if timed_out:
        return {"status": "timeout", "message": f"stopped after the fork timeout of "
                                                f"{timeout:g} s",
                "cold": outcome.get("cold") if outcome else None}
    if outcome is None or outcome.get("status") == "running":
        tail = "\n".join(log_file.read_text(errors="replace").splitlines()[-20:]) or "no output"
        return {"status": "failed", "message": f"the worker exited with code {code} without a "
                                               f"result: {tail}",
                "cold": outcome.get("cold") if outcome else None}
    return outcome


def summary_line(entry: dict) -> str:
    line = f"{entry['name']} [native]: {entry['status']}"
    if entry.get("warm"):
        line += f", median {entry['warm']['medianNanos'] / 1e6:.3f} ms over " \
                f"{entry['warm']['runs']} runs"
    elif entry.get("message"):
        line += f": {entry['message']}"
    return line


def controller(args: list[str]) -> int:
    started = datetime.now(timezone.utc)
    stamp = started.strftime("%Y%m%d-%H%M%S")
    try:
        options = parse(args, Path.cwd(), stamp)
        if options is None:
            print(HELP, end="")
            return 0
        queries = read_queries(options["queries"])
        if options["cpus"]:
            probe_pinning(options["cpus"])
        database = database_facts(options["db"])
        library = pinned_library()
        version = probe_version(library)
        if options["dropPageCache"]:
            probe_page_cache()
    except Invalid as invalid:
        print(f"native_runner: {invalid}", file=sys.stderr)
        return 2
    if options["clients"]:
        parameterized = [query["name"] for query in queries if query["parameters"]]
        if parameterized:
            print(f"native_runner: load mode cannot run query {parameterized[0]}, which has "
                  f"parameter values", file=sys.stderr)
            return 2
    # One directory per result file (change 135.7), as the Java runner: cells writing results side
    # by side must not overwrite each other's fork outcomes.
    workers = options["out"].parent / "workers" / options["out"].stem
    workers.mkdir(parents=True, exist_ok=True)
    if options["clients"]:
        return load_controller(options, queries, library, version, workers, database, started)
    entries = []
    failed = False
    for index, query in enumerate(queries):
        if query["parameters"]:
            entry = empty_entry(query["name"])
            entry.update(status="unsupported",
                         message="queries with parameter values are not measured natively")
        else:
            forks = [run_fork(options, library, workers, index, query, fork)
                     for fork in range(options["forks"])]
            entry = merge(query["name"], forks)
        failed |= entry["status"] not in ("ok", "unsupported")
        print(summary_line(entry), flush=True)
        entries.append(entry)
    document = {
        "schema": RESULT_SCHEMA,
        "engine": "native",
        "engineVersion": version,
        "startedAt": started.strftime("%Y-%m-%dT%H:%M:%S.%fZ"),
        "settings": {
            "queries": str(options["queries"]), "modes": ["native"], "forks": options["forks"],
            "warmupMinNanos": options["warmupMin"], "warmupMaxNanos": options["warmupMax"],
            "window": options["window"], "spread": options["spread"], "runs": options["runs"],
            "measureMinNanos": options["measureMin"], "measureMaxNanos": options["measureMax"],
            "forkTimeoutNanos": options["forkTimeout"],
            "cpus": options["cpus"], "recordings": None,
            "dropPageCache": options["dropPageCache"], "coldRepeats": options["coldRepeats"],
            "series": options["series"],
        },
        "engineOptions": {"threads": options["threads"],
                          "bufferPoolBytes": options["bufferPool"] or None},
        "jvm": None,
        "os": {"name": platform.system(), "version": platform.release(),
               "arch": platform.machine()},
        "machine": machine_facts(options["cpus"]),
        "database": database,
        "queries": entries,
    }
    write_atomically(options["out"], document)
    print(f"Results written to {options['out']}")
    return 1 if failed else 0


def load_controller(options: dict, queries: list[dict], library: Path, version: str,
                    workers: Path, database: dict, started) -> int:
    """Load mode: one worker process for every query and client, then the load document."""
    spec_file = workers / "load-native-spec.json"
    outcome_file = workers / "load-native-outcome.json"
    log_file = workers / "load-native.log"
    outcome_file.unlink(missing_ok=True)
    write_atomically(spec_file, {
        "names": [query["name"] for query in queries],
        "cyphers": [query["cypher"] for query in queries],
        "database": str(options["db"]), "library": str(library), "threads": options["threads"],
        "bufferPoolBytes": options["bufferPool"], "clients": options["clients"],
        "seed": options["seed"], "warmupNanos": options["loadWarmup"],
        "measureNanos": options["loadMeasure"], "threadsPerQuery": options["threadsPerQuery"]})
    command = [sys.executable, "-I", str(Path(__file__).resolve()), "--load-worker",
               str(spec_file), str(outcome_file)]
    if options["cpus"]:
        command = ["taskset", "-c", options["cpus"], *command]
    timeout = options["forkTimeout"] / 1e9
    run = None
    with log_file.open("w") as log:
        try:
            code = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT,
                                  stdin=subprocess.DEVNULL, timeout=timeout).returncode
            if outcome_file.is_file():
                try:
                    run = json.loads(outcome_file.read_text())
                except json.JSONDecodeError:
                    run = None
            failure = f"the worker exited with code {code} without a result"
        except subprocess.TimeoutExpired:
            failure = f"stopped after the fork timeout of {timeout:g} s"
            code = None
    if run is None:
        tail = "\n".join(log_file.read_text(errors="replace").splitlines()[-20:]) or "no output"
        run = {"mode": "native", "status": "timeout" if code is None else "failed",
               "diagnosticId": None,
               "message": failure if code is None else f"{failure}: {tail}",
               "measuredExecutions": None, "executionsPerSecond": None,
               "processCpuNanos": None, "peakRssBytes": None, "verificationNanos": None,
               "windows": None, "queries": None}
    failed = run["status"] != "ok" or any(
        entry["status"] not in ("ok", "unsupported") for entry in run["queries"] or [])
    line = f"load [native]: {run['status']}"
    if run.get("executionsPerSecond") is not None:
        line += (f", {run['executionsPerSecond']:.1f} executions/s over "
                 f"{run['measuredExecutions']} executions")
    elif run.get("message"):
        line += f": {run['message']}"
    print(line, flush=True)
    document = {
        "schema": LOAD_SCHEMA,
        "engine": "native",
        "engineVersion": version,
        "startedAt": started.strftime("%Y-%m-%dT%H:%M:%S.%fZ"),
        "settings": {
            "queries": str(options["queries"]), "modes": ["native"],
            "clients": options["clients"], "seed": options["seed"],
            "warmupNanos": options["loadWarmup"], "measureNanos": options["loadMeasure"],
            "forkTimeoutNanos": options["forkTimeout"], "cpus": options["cpus"],
        },
        "engineOptions": {"threads": options["threads"],
                          "bufferPoolBytes": options["bufferPool"] or None,
                          "threadsPerQuery": options["threadsPerQuery"] or None},
        "jvm": None,
        "os": {"name": platform.system(), "version": platform.release(),
               "arch": platform.machine()},
        "machine": machine_facts(options["cpus"]),
        "database": database,
        "runs": [run],
    }
    write_atomically(options["out"], document)
    print(f"Results written to {options['out']}")
    return 1 if failed else 0


def latency(ordered: list[int]) -> dict:
    """LoadWorker.latency of the Java runner: median, nearest-rank p95, p99 and p99.9, maximum."""
    n = len(ordered)
    if n == 0:
        return {"medianNanos": None, "p95Nanos": None, "p99Nanos": None, "p999Nanos": None,
                "maxNanos": None}
    median = float(ordered[n // 2]) if n % 2 else ordered[n // 2 - 1] / 2 + ordered[n // 2] / 2
    return {"medianNanos": median, "p95Nanos": ordered[math.ceil(0.95 * n) - 1],
            "p99Nanos": ordered[math.ceil(0.99 * n) - 1],
            "p999Nanos": ordered[math.ceil(0.999 * n) - 1], "maxNanos": ordered[-1]}


WINDOW_NANOS = harness_config.nanos("runner.load.throughputWindowMillis")


def windows(counts: list[int], measure_nanos: int) -> list[dict]:
    """LoadWorker.windows of the Java runner: measured executions per 10-second window."""
    result = []
    for index, count in enumerate(counts):
        start = index * WINDOW_NANOS
        length = min(WINDOW_NANOS, measure_nanos - start)
        result.append({"startNanos": start, "nanos": length, "executions": count,
                       "executionsPerSecond": count / (length / 1e9) if length > 0 else None})
    return result


# ---------------------------------------------------------------------------------------------
# Worker: one query in one fresh process


class Native:
    """The library session of one worker: database, connection, prepared statement."""

    def __init__(self, library: str) -> None:
        import ctypes

        import lbug_capi

        self.ctypes = ctypes
        self.capi = lbug_capi
        self.lib = lbug_capi.load(library)
        self.database = None
        self.connection = None
        self.statement = None

    def open(self, path: str, threads: int, buffer_pool: int) -> None:
        config = self.lib.lbug_default_system_config()
        if threads:
            config.max_num_threads = threads
        if buffer_pool:
            config.buffer_pool_size = buffer_pool
        config.read_only = True
        ref = self.ctypes.byref
        database = self.capi.Handle()
        if self.lib.lbug_database_init(path.encode(), config, ref(database)) != 0:
            raise RuntimeError(f"lbug_database_init failed for {path}")
        self.database = database
        self.connection = self.connect()

    def connect(self):
        """A new connection to the open database; the caller destroys it with `disconnect`."""
        connection = self.capi.Handle()
        if self.lib.lbug_connection_init(self.ctypes.byref(self.database),
                                         self.ctypes.byref(connection)) != 0:
            raise RuntimeError("lbug_connection_init failed")
        return connection

    def disconnect(self, connection, statements) -> None:
        ref = self.ctypes.byref
        for statement in statements:
            if statement is not None:
                self.lib.lbug_prepared_statement_destroy(ref(statement))
        self.lib.lbug_connection_destroy(ref(connection))

    def prepare(self, cypher: str) -> None:
        self.statement = self.prepare_on(self.connection, cypher)

    def prepare_on(self, connection, cypher: str):
        """A prepared statement on `connection`; raises with the native error on failure."""
        ref = self.ctypes.byref
        statement = self.capi.PreparedStatement()
        self.lib.lbug_connection_prepare(ref(connection), cypher.encode(), ref(statement))
        if not self.lib.lbug_prepared_statement_is_success(ref(statement)):
            message = self.capi.string_result(
                self.lib, self.lib.lbug_prepared_statement_get_error_message(ref(statement)))
            self.lib.lbug_prepared_statement_destroy(ref(statement))
            raise RuntimeError(message)
        return statement

    def execute(self):
        """One timed execution; returns (nanos, result)."""
        return self.execute_on(self.connection, self.statement)

    def execute_on(self, connection, statement):
        """One timed execution of `statement` on `connection`; returns (nanos, result)."""
        result = self.capi.QueryResult()
        ref = self.ctypes.byref
        start = time.perf_counter_ns()
        self.lib.lbug_connection_execute(ref(connection), ref(statement), ref(result))
        nanos = time.perf_counter_ns() - start
        if not self.lib.lbug_query_result_is_success(ref(result)):
            message = self.capi.string_result(
                self.lib, self.lib.lbug_query_result_get_error_message(ref(result)))
            self.lib.lbug_query_result_destroy(ref(result))
            raise RuntimeError(message)
        return nanos, result

    def columns(self, result) -> list[tuple[str, int]]:
        names = self.capi.column_types(self.lib, result)
        scales = [0] * len(names)
        if "DECIMAL" in names:
            for index, form in enumerate(self.capi.arrow_formats(self.lib, result)):
                if names[index] == "DECIMAL":
                    scales[index] = int(form.partition(",")[2])
        return list(zip(names, scales))

    def drain(self, result, columns: list[tuple[str, int]]) -> Checksum:
        """Reads every value of `result` into both checksums and destroys the result."""
        ctypes, capi, lib = self.ctypes, self.capi, self.lib
        ref = ctypes.byref
        getters = [self.getter(type_name, scale) for type_name, scale in columns]
        checksum = Checksum()
        row = capi.FlatTuple()
        value = capi.Value()
        while lib.lbug_query_result_has_next(ref(result)):
            lib.lbug_query_result_get_next(ref(result), ref(row))
            words = []
            for index, (type_name, scale) in enumerate(columns):
                lib.lbug_flat_tuple_get_value(ref(row), ctypes.c_uint64(index), ref(value))
                read = None if lib.lbug_value_is_null(ref(value)) else getters[index](value)
                if checksum.rows == 0 and index == 0:
                    checksum.first = read
                words.append(word(type_name, scale, read))
                lib.lbug_value_destroy(ref(value))
            lib.lbug_flat_tuple_destroy(ref(row))
            checksum.add(words)
        lib.lbug_query_result_destroy(ref(result))
        return checksum

    def getter(self, type_name: str, scale: int):
        ctypes, capi, lib = self.ctypes, self.capi, self.lib
        ref = ctypes.byref

        def scalar(function, kind):
            def get(value):
                out = kind()
                if function(ref(value), ref(out)) != 0:
                    raise RuntimeError(f"reading a {type_name} value failed")
                return out.value
            return get

        def text(function, convert):
            def get(value):
                out = ctypes.c_void_p()
                if function(ref(value), ref(out)) != 0:
                    raise RuntimeError(f"reading a {type_name} value failed")
                raw = ctypes.string_at(out.value)
                lib.lbug_destroy_string(out)
                return convert(raw)
            return get

        def struct_value(function, kind, convert):
            def get(value):
                out = kind()
                if function(ref(value), ref(out)) != 0:
                    raise RuntimeError(f"reading a {type_name} value failed")
                return convert(out)
            return get

        simple = {
            "INT64": (lib.lbug_value_get_int64, ctypes.c_int64),
            "INT32": (lib.lbug_value_get_int32, ctypes.c_int32),
            "INT16": (lib.lbug_value_get_int16, ctypes.c_int16),
            "INT8": (lib.lbug_value_get_int8, ctypes.c_int8),
            "UINT64": (lib.lbug_value_get_uint64, ctypes.c_uint64),
            "UINT32": (lib.lbug_value_get_uint32, ctypes.c_uint32),
            "UINT16": (lib.lbug_value_get_uint16, ctypes.c_uint16),
            "UINT8": (lib.lbug_value_get_uint8, ctypes.c_uint8),
            "BOOL": (lib.lbug_value_get_bool, ctypes.c_bool),
            "DOUBLE": (lib.lbug_value_get_double, ctypes.c_double),
            "FLOAT": (lib.lbug_value_get_float, ctypes.c_float),
        }
        if type_name in simple:
            return scalar(*simple[type_name])
        if type_name == "SERIAL":
            # lbug_value_get_int64 rejects a SERIAL value at v0.22.1; its text is the int64.
            def serial(value):
                out = lib.lbug_value_to_string(ref(value))
                raw = ctypes.string_at(out)
                lib.lbug_destroy_string(ctypes.c_void_p(out))
                return int(raw.decode())
            return serial
        if type_name == "STRING":
            return text(lib.lbug_value_get_string, lambda raw: raw)
        if type_name == "UUID":
            # Native text of the value; its 32 hex digits are the canonical 128-bit value.
            return text(lib.lbug_value_get_uuid, lambda raw: int(raw.decode().replace("-", ""), 16))
        if type_name == "JSON":
            def json_text(value):
                pointer = lib.lbug_value_to_string(ref(value))
                raw = ctypes.string_at(pointer)
                lib.lbug_destroy_string(ctypes.c_void_p(pointer))
                return raw
            return json_text
        if type_name == "BLOB":
            def blob(value):
                out = ctypes.POINTER(ctypes.c_uint8)()
                length = ctypes.c_uint64()
                if lib.lbug_value_get_blob(ref(value), ref(out), ref(length)) != 0:
                    raise RuntimeError("reading a BLOB value failed")
                raw = ctypes.string_at(out, length.value)
                lib.lbug_destroy_blob(out)
                return raw
            return blob
        if type_name == "DECIMAL":
            return text(lib.lbug_value_get_decimal_as_string,
                        lambda raw: unscaled(raw.decode(), scale))
        if type_name == "INT128":
            return struct_value(lib.lbug_value_get_int128, capi.Int128,
                                lambda out: (out.high << 64) | out.low)
        if type_name == "DATE":
            return struct_value(lib.lbug_value_get_date, capi.Date, lambda out: out.days)
        if type_name in capi.TIMESTAMP_SUFFIXES:
            # The stored int64 count in the type's unit, through the exact-type getter.
            return struct_value(
                getattr(lib, "lbug_value_get_timestamp" + capi.TIMESTAMP_SUFFIXES[type_name]),
                capi.Timestamp, lambda out: out.value)
        if type_name == "INTERVAL":
            return struct_value(lib.lbug_value_get_interval, capi.Interval,
                                lambda out: (out.months, out.days, out.micros))
        if type_name == "INTERNAL_ID":
            return struct_value(lib.lbug_value_get_internal_id, capi.InternalId,
                                lambda out: (out.offset, out.table_id))
        raise RuntimeError(f"no result checksum is defined for {type_name} columns")

    def close(self) -> None:
        ref = self.ctypes.byref
        if self.statement is not None:
            self.lib.lbug_prepared_statement_destroy(ref(self.statement))
        if self.connection is not None:
            self.lib.lbug_connection_destroy(ref(self.connection))
        if self.database is not None:
            self.lib.lbug_database_destroy(ref(self.database))


def perf_control():
    """The perf stat control and ack FIFOs of LADYBUG4J_PERF_CONTROL (`<control>,<ack>`), opened, or
    None: the worker enables counting only around its measured executions (change 135.1)."""
    value = os.environ.get("LADYBUG4J_PERF_CONTROL", "").strip()
    if not value:
        return None
    control, ack = value.split(",", 1)
    return open(control, "w", encoding="ascii"), open(ack, "r", encoding="ascii")


def perf_command(perf, command: str) -> None:
    perf[0].write(command + "\n")
    perf[0].flush()
    # perf terminates each acknowledgement with a NUL after the newline.
    reply = perf[1].readline().replace("\x00", "")
    if not reply.startswith("ack"):
        raise RuntimeError(f"perf did not acknowledge {command}: {reply!r}")


def worker(spec_file: str, outcome_file: str) -> int:
    spec = json.loads(Path(spec_file).read_text())
    out = Path(outcome_file)
    outcome = {"status": "ok", "diagnosticId": None, "message": None, "rows": None,
               "columnTypes": None, "checksum": None, "unorderedChecksum": None,
               "orderStable": None, "cold": None, "warmup": None, "measuredNanos": None}
    native = Native(spec["library"])
    reference = None
    order_stable = True
    executions = 0
    mismatch = None
    series = Series(spec["fork"])
    measured_start = measured_end = None

    def run() -> int:
        nonlocal executions, mismatch, order_stable
        nanos, result = native.execute()
        checksum = native.drain(result, columns)
        if (checksum.rows, checksum.unordered) != (reference.rows, reference.unordered):
            mismatch = (f"execution {executions} returned {checksum.rows} rows with "
                        f"order-insensitive checksum {hex64(checksum.unordered)}; the cold "
                        f"execution returned {reference.rows} rows with "
                        f"{hex64(reference.unordered)}")
        if checksum.ordered != reference.ordered:
            order_stable = False
        executions += 1
        series.add(nanos)
        return nanos

    try:
        # The controller subtracts its spawn instant: process start to just before the open.
        open_epoch = time.time_ns()
        start = time.perf_counter_ns()
        native.open(spec["database"], spec["threads"], spec["bufferPoolBytes"])
        opened = time.perf_counter_ns()
        native.prepare(spec["cypher"])
        prepared = time.perf_counter_ns()
        nanos, result = native.execute()
        columns = native.columns(result)
        outcome["columnTypes"] = [name for name, _ in columns]
        outcome["columnNames"] = native.capi.column_names(native.lib, result)
        reference = native.drain(result, columns)
        # The first value of the first row, for the capture's planted-pattern counts.
        outcome["firstValue"] = reference.first if isinstance(reference.first, (int, type(None))) \
            else str(reference.first)
        executions += 1
        # The result is materialized when execute returns, so its first batch is its execution.
        outcome["cold"] = {"openNanos": opened - start, "prepareNanos": prepared - opened,
                           "firstExecutionNanos": nanos, "firstBatchNanos": nanos,
                           "totalNanos": prepared - start + nanos,
                           "openEpochNanos": open_epoch}
        outcome.update(rows=reference.rows, checksum=hex64(reference.ordered),
                       unorderedChecksum=hex64(reference.unordered))
        write_atomically(out, {**outcome, "status": "running"})
        # --cold-repeats stops after the cold run; --series times its executions without warm-up.
        if not spec.get("coldOnly"):
            series_length = spec.get("series", 0)
            window = spec["window"]
            recent = [0] * window
            runs = 0
            stable = False
            began = time.perf_counter_ns()
            elapsed = 0
            while not series_length and mismatch is None and elapsed < spec["warmupMaxNanos"]:
                recent[runs % window] = run()
                runs += 1
                elapsed = time.perf_counter_ns() - began
                if elapsed >= spec["warmupMinNanos"] and runs >= window:
                    ordered = sorted(recent)
                    median = ordered[window // 2] if window % 2 else \
                        (ordered[window // 2 - 1] + ordered[window // 2]) / 2
                    if median > 0 and (ordered[-1] - ordered[0]) / median <= spec["spread"]:
                        stable = True
                        break
            # No JIT here: only the spread can fail, and there is no compilation time.
            if not series_length:
                outcome["warmup"] = {"runs": runs, "nanos": elapsed, "stable": stable,
                                     "unstableBecause": None if stable else "spread",
                                     "compilationMillis": None}
            series.warmup_executions = series.executions

            measured = []
            measured_start = process_counters()
            perf = perf_control()
            if perf:
                perf_command(perf, "enable")
            start_epoch_millis = time.time_ns() // 1_000_000
            began = time.perf_counter_ns()
            while mismatch is None:
                measured.append(run())
                elapsed = time.perf_counter_ns() - began
                if len(measured) >= series_length if series_length else \
                        elapsed >= spec["measureMaxNanos"] or (
                            len(measured) >= spec["runs"] and elapsed >= spec["measureMinNanos"]):
                    break
            if perf:
                perf_command(perf, "disable")
                perf[0].close()
                perf[1].close()
            measured_end = process_counters()
            outcome["measuredNanos"] = measured
            slow, longest = slow_streaks(measured)
            outcome["measuredWindow"] = {
                "startEpochMillis": start_epoch_millis, "endEpochMillis": time.time_ns() // 1_000_000,
                "slowShare": slow / len(measured) if measured else None,
                "longestSlowStreak": longest if measured else None}
    except (RuntimeError, ValueError) as failure:
        outcome.update(status="failed", message=str(failure), measuredNanos=None)
    finally:
        # The library's threads end with the database, and their switches with them.
        fork_counters = process_counters()
        native.close()
    if mismatch is not None:
        outcome.update(status="mismatch", message=mismatch, measuredNanos=None)
    if outcome["rows"] is not None:
        outcome["orderStable"] = order_stable
    outcome["memory"] = native_memory(peak_rss_bytes())
    timed = outcome["warmup"] is not None or (spec.get("series") and
                                              outcome["measuredNanos"] is not None)
    outcome["series"] = series.to_json() if timed else None
    outcome["process"] = process_facts(fork_counters, measured_start, measured_end)
    write_atomically(out, outcome)
    return 0


def load_worker(spec_file: str, outcome_file: str) -> int:
    """Load mode: the Java runner's LoadWorker over native connections.

    Executes every query once on this thread as the reference, then runs the clients. Each
    client times only the native execution call; reading and checking the result happens after
    it, holding the interpreter lock, and its time is summed per client over the measured
    executions as `verificationNanos`."""
    import threading

    spec = json.loads(Path(spec_file).read_text())
    names, cyphers = spec["names"], spec["cyphers"]
    count = len(names)
    run = {"mode": "native", "status": "ok", "diagnosticId": None, "message": None,
           "measuredExecutions": None, "executionsPerSecond": None, "processCpuNanos": None,
           "peakRssBytes": None, "verificationNanos": None, "windows": None, "queries": None}
    entries = [{"name": name, "status": "ok", "diagnosticId": None, "message": None,
                "rows": None, "unorderedChecksum": None, "measuredExecutions": None,
                "executionsPerSecond": None, "latency": None} for name in names]
    native = Native(spec["library"])
    native.open(spec["database"], spec["threads"], spec["bufferPoolBytes"])
    references = [None] * count
    for q in range(count):
        try:
            native.prepare(cyphers[q])
            _, result = native.execute()
            references[q] = native.drain(result, native.columns(result))
            entries[q].update(rows=references[q].rows,
                              unorderedChecksum=hex64(references[q].unordered))
        except RuntimeError as failure:
            entries[q].update(status="failed", message=str(failure))
        if native.statement is not None:
            native.lib.lbug_prepared_statement_destroy(native.ctypes.byref(native.statement))
            native.statement = None
    runnable = [reference is not None for reference in references]
    clients = spec["clients"]
    state = {"stop": False, "mismatch": None, "failure": None}
    window = {}
    prepared = threading.Barrier(clients + 1, timeout=JOIN_TIMEOUT_SECONDS)
    go = threading.Event()
    latencies = [[[] for _ in range(count)] for _ in range(clients)]
    verification = [0] * clients
    window_count = max(1, -(-spec["measureNanos"] // WINDOW_NANOS))
    window_counts = [[0] * window_count for _ in range(clients)]

    def client(index: int) -> None:
        connection = native.connect()
        statements = [None] * count
        try:
            if spec.get("threadsPerQuery") and native.lib.lbug_connection_set_max_num_thread_for_exec(
                    native.ctypes.byref(connection), spec["threadsPerQuery"]) != 0:
                raise RuntimeError("lbug_connection_set_max_num_thread_for_exec failed")
            for q in range(count):
                if runnable[q]:
                    statements[q] = native.prepare_on(connection, cyphers[q])
            prepared.wait()
            if not go.wait(JOIN_TIMEOUT_SECONDS):
                return
            order = ClientOrder(spec["seed"], index, count)
            start, end = window["start"], window["end"]
            while not state["stop"]:
                q = order.next()
                if not runnable[q]:
                    continue
                began = time.perf_counter_ns()
                nanos, result = native.execute_on(connection, statements[q])
                ended = began + nanos
                checked = time.perf_counter_ns()
                checksum = native.drain(result, native.columns(result))
                checking = time.perf_counter_ns() - checked
                reference = references[q]
                if (checksum.rows, checksum.unordered) != (reference.rows, reference.unordered):
                    state["mismatch"] = state["mismatch"] or (
                        f"client {index} got {checksum.rows} rows with order-insensitive "
                        f"checksum {hex64(checksum.unordered)} for {names[q]}; its reference "
                        f"has {reference.rows} rows with {hex64(reference.unordered)}")
                    state["stop"] = True
                    return
                if began >= start and ended <= end:
                    latencies[index][q].append(nanos)
                    verification[index] += checking
                    window_counts[index][min(window_count - 1,
                                             (ended - start) // WINDOW_NANOS)] += 1
                if ended >= end:
                    return
        except threading.BrokenBarrierError:
            state["failure"] = state["failure"] or NOT_PREPARED
            state["stop"] = True
        except RuntimeError as failure:
            state["failure"] = state["failure"] or str(failure)
            state["stop"] = True
        finally:
            native.disconnect(connection, statements)

    outcome = Path(outcome_file)
    if not any(runnable):
        run.update(status="failed", message="no query of the file runs natively", queries=entries)
        write_atomically(outcome, run)
        return 0
    threads = [threading.Thread(target=client, args=(index,), name=f"load-client-{index}",
                                daemon=True) for index in range(clients)]
    for thread in threads:
        thread.start()
    try:
        prepared.wait()
    except threading.BrokenBarrierError:
        state["failure"] = state["failure"] or NOT_PREPARED
        state["stop"] = True
    begin = time.perf_counter_ns()
    window["start"] = begin + spec["warmupNanos"]
    window["end"] = window["start"] + spec["measureNanos"]
    go.set()

    def sleep_until(deadline: int) -> None:
        while (left := deadline - time.perf_counter_ns()) > 0:
            time.sleep(min(left / 1e9, 0.1))

    sleep_until(window["start"])
    cpu_start = time.process_time_ns()
    sleep_until(window["end"])
    cpu_end = time.process_time_ns()
    deadline = time.monotonic() + JOIN_TIMEOUT_SECONDS
    for thread in threads:
        thread.join(max(0.0, deadline - time.monotonic()))
    run["queries"] = entries
    if any(thread.is_alive() for thread in threads):
        state["stop"] = True
        run.update(status="timeout",
                   message=f"the clients did not stop within {JOIN_TIMEOUT_SECONDS:g} s after the "
                           "measurement time")
    elif state["failure"]:
        run.update(status="failed", message=state["failure"])
    elif state["mismatch"]:
        run.update(status="mismatch", message=state["mismatch"])
    else:
        seconds = spec["measureNanos"] / 1e9
        total = 0
        for q in range(count):
            if not runnable[q]:
                continue
            times = sorted(time for per_client in latencies for time in per_client[q])
            total += len(times)
            entries[q].update(measuredExecutions=len(times),
                              executionsPerSecond=len(times) / seconds, latency=latency(times))
        run.update(measuredExecutions=total, executionsPerSecond=total / seconds,
                   processCpuNanos=cpu_end - cpu_start, peakRssBytes=peak_rss_bytes(),
                   verificationNanos=verification,
                   windows=windows([sum(per_client[w] for per_client in window_counts)
                                    for w in range(window_count)], spec["measureNanos"]))
    write_atomically(outcome, run)
    if run["status"] == "timeout":
        # Clients still inside a native call cannot be stopped; leave without closing the
        # database under them.
        sys.stdout.flush()
        os._exit(0)
    native.close()
    return 0


def probe(library: str) -> int:
    import lbug_capi

    print(lbug_capi.version(lbug_capi.load(library)))
    return 0


def main() -> int:
    args = sys.argv[1:]
    if args[:1] == ["--worker"] and len(args) == 3:
        return worker(args[1], args[2])
    if args[:1] == ["--load-worker"] and len(args) == 3:
        return load_worker(args[1], args[2])
    if args[:1] == ["--probe"] and len(args) == 2:
        return probe(args[1])
    if args == ["--self-test"]:
        problems = self_test_problems() + order_problems() + option_problems()
        for problem in problems:
            print(f"FAIL {problem}")
        if not problems:
            print("checksum, client order and option self-test OK")
        return 1 if problems else 0
    return controller(args)


if __name__ == "__main__":
    sys.exit(main())
