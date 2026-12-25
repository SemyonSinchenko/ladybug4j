#!/usr/bin/env python3
"""Benchmark matrix kit: one plan runs Ladybug4j and native Ladybug cells side by side.

A plan (`plans/*.json`, schema `ladybug4j.matrix-plan/1`) names its windows, its rounds and its
cells. A cell is one engine (`native`, or `ladybug4j` with a code generation mode and a tree) on
one dataset and query file at one worker count and CPU list. Every round runs one fork of every
cell, in an order rotated by the round and reversed on even rounds, so drift spreads over all
cells; a cell that differs from another only by its `label` is a same-session noise cell. The
driver records the CPU idle states at the start, before every round and at the end, disables the
states the harness configuration names, and restores the initial states when it ends or stops.

Attribution cells (`profile` in the plan) run one long fork per query and attach a sampling
profiler once the fork is warm: async-profiler (CPU, collapsed stacks) to a Ladybug4j worker and
`perf record` (flat, per symbol) to a native worker; `native-profile` adds native's own
per-operator `PROFILE` text, and `jfr` a Ladybug4j flight recording with the project's events.

    matrix.py run --plan <file> --results <dir> [--only <cell id,...>] [--dry-run]
    matrix.py status --results <dir>
    matrix.py restore-idle --results <dir>
    matrix.py check                     offline consistency check of every committed plan

Every step is bounded: a cell runs under its plan's fork timeout times its query count, a
profiler attach under its duration plus a margin. A results directory is resumable: finished
outputs are kept and skipped, and `DONE.json` is written when every round and profile ended.
"""

from __future__ import annotations

import argparse
import glob
import json
import os
import shutil
import signal
import subprocess
import sys
import threading
import time
from datetime import datetime, timezone
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(REPO / "benchmark/harness"))

import harness_config  # noqa: E402

PLAN_SCHEMA = "ladybug4j.matrix-plan/1"
PLANS = Path(__file__).resolve().parent / "plans"
NATIVE_RUNNER = REPO / "benchmark/harness/datasets/native_runner.py"
NATIVE_PROFILE = REPO / "benchmark/harness/datasets/native_profile.py"
JFC = REPO / "benchmark/perf/ladybug4j.jfc"
CPU_ROOT = Path("/sys/devices/system/cpu")
ENGINES = ("native", "ladybug4j")
MODES = ("interpreted", "eager", "tiered", "adaptive")
PROFILE_TOOLS = ("asprof-cpu", "asprof-wall", "asprof-alloc", "perf-native", "native-profile", "jfr")
# Floors of every plan's windows: both sides of a ratio use the plan's windows, never less.
FLOOR_WARMUP_MILLIS = harness_config.get("matrix.floor.warmupMinMillis")
FLOOR_RUNS = harness_config.get("matrix.floor.runs")
FLOOR_MEASURE_MILLIS = harness_config.get("matrix.floor.measureMinMillis")
# A sanity bound, not a measurement window: no fork of a plan may be cut sooner.
MIN_FORK_TIMEOUT_MILLIS = 60_000
# Every Ladybug4j profile fork starts with these, so async-profiler and JFR attribute samples in C2 code to the
# inlined frame that ran, not to the nearest safepoint debug scope.
PROFILE_JVM_ARGS = ["-XX:+UnlockDiagnosticVMOptions", "-XX:+DebugNonSafepoints"]
# A profiler attaches this long after the worker process appears, and samples for `seconds`.
PROFILE_MARGIN_SECONDS = 120


class PlanError(Exception):
    pass


def now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def millis(value) -> int:
    if isinstance(value, int):
        return value
    text = str(value).strip()
    for suffix, factor in (("ms", 1), ("s", 1000), ("m", 60_000), ("h", 3_600_000)):
        if text.endswith(suffix) and text[: -len(suffix)].replace(".", "", 1).isdigit():
            return int(float(text[: -len(suffix)]) * factor)
    raise PlanError(f"not a duration: {value!r}")


# ---------------------------------------------------------------------------------------------
# Plans


# Runner options a ladybug4j cell may set, as "--name" or "--name=value": the memory settings a
# small-budget plan varies per cell.
RUNNER_ARGS = ("--memory-budget", "--query-memory-limit", "--no-execution-region")


def cell_id(cell: dict) -> str:
    engine = cell["engine"] if cell["engine"] == "native" else cell.get("mode", "interpreted")
    parts = [cell["workload"], engine]
    if cell["engine"] == "ladybug4j" and cell.get("tree", "head") != "head":
        parts.append(cell["tree"])
    parts.append(f"t{cell['threads']}")
    if cell.get("label"):
        parts.append(cell["label"])
    return "-".join(parts)


def load_plan(path: Path) -> dict:
    plan = json.loads(path.read_text(encoding="utf-8"))
    problems = plan_problems(plan)
    if problems:
        raise PlanError(f"{path}: " + "; ".join(problems))
    return plan


def plan_problems(plan: dict) -> list[str]:
    problems = []
    if plan.get("schema") != PLAN_SCHEMA:
        problems.append(f"schema must be {PLAN_SCHEMA}")
    windows = plan.get("windows", {})
    try:
        if millis(windows.get("warmupMin", 0)) < FLOOR_WARMUP_MILLIS:
            problems.append(f"warmupMin below the floor of {FLOOR_WARMUP_MILLIS} ms")
        if int(windows.get("runs", 0)) < FLOOR_RUNS:
            problems.append(f"runs below the floor of {FLOOR_RUNS}")
        if millis(windows.get("measureMin", 0)) < FLOOR_MEASURE_MILLIS:
            problems.append(f"measureMin below the floor of {FLOOR_MEASURE_MILLIS} ms")
        if millis(windows.get("forkTimeout", 0)) < MIN_FORK_TIMEOUT_MILLIS:
            problems.append(f"forkTimeout below {MIN_FORK_TIMEOUT_MILLIS} ms")
        millis(windows.get("warmupMax", "60s"))
        millis(windows.get("measureMax", "60s"))
    except PlanError as error:
        problems.append(str(error))
    if int(plan.get("rounds", 0)) < 1:
        problems.append("rounds must be at least 1")
    workloads = plan.get("workloads", {})
    for name, workload in workloads.items():
        for key in ("dataset", "queries"):
            if key not in workload:
                problems.append(f"workload {name} has no {key}")
        queries = REPO / workload.get("queries", "")
        if not queries.is_file():
            problems.append(f"workload {name}: query file {queries} is missing")
        if "parameters" in workload:
            parameters = REPO / workload["parameters"]
            if not parameters.is_file():
                problems.append(f"workload {name}: parameter file {parameters} is missing")
            elif workload.get("dataset") not in json.loads(parameters.read_text()):
                problems.append(f"workload {name}: {parameters} has no values for {workload.get('dataset')}")
    trees = plan.get("trees", {"head": "."})
    seen = set()
    for cell in plan.get("cells", []):
        if cell.get("workload") not in workloads:
            problems.append(f"cell names unknown workload {cell.get('workload')}")
            continue
        if cell.get("engine") not in ENGINES:
            problems.append(f"cell engine must be one of {ENGINES}: {cell}")
            continue
        if cell["engine"] == "ladybug4j":
            if cell.get("mode", "interpreted") not in MODES:
                problems.append(f"cell mode must be one of {MODES}: {cell}")
            if cell.get("tree", "head") not in trees:
                problems.append(f"cell names unknown tree {cell.get('tree')}")
            for argument in cell.get("runnerArgs", []):
                if argument.split("=", 1)[0] not in RUNNER_ARGS:
                    problems.append(f"cell runner argument must be one of {RUNNER_ARGS}: {cell}")
        elif cell.get("engineOptions") or cell.get("jvmArgs") or cell.get("mode") or cell.get("runnerArgs"):
            problems.append(f"a native cell takes no mode, engine options, runner or JVM arguments: {cell}")
        if int(cell.get("threads", 0)) < 1:
            problems.append(f"cell threads must be at least 1: {cell}")
        identity = cell_id(cell)
        if identity in seen:
            problems.append(f"two cells share the id {identity}; give one a label")
        seen.add(identity)
    for profile in plan.get("profiles", []):
        if profile.get("workload") not in workloads:
            problems.append(f"profile names unknown workload {profile.get('workload')}")
        for tool in profile.get("tools", []):
            if tool not in PROFILE_TOOLS:
                problems.append(f"profile tool must be one of {PROFILE_TOOLS}: {tool}")
        if int(profile.get("seconds", 0)) < 5:
            problems.append("profile seconds must be at least 5")
    if not plan.get("cells") and not plan.get("profiles"):
        problems.append("a plan needs cells or profiles")
    return problems


def check() -> list[str]:
    problems = []
    for path in sorted(PLANS.glob("*.json")):
        try:
            load_plan(path)
        except (PlanError, json.JSONDecodeError, KeyError) as error:
            problems.append(str(error))
    return problems


# ---------------------------------------------------------------------------------------------
# Machine state


def idle_states() -> dict:
    states = {}
    for cpu in sorted(CPU_ROOT.glob("cpu[0-9]*"), key=lambda p: int(p.name[3:])):
        entries = []
        for state in sorted((cpu / "cpuidle").glob("state*")):
            try:
                entries.append([(state / "name").read_text().strip(),
                                (state / "disable").read_text().strip()])
            except OSError:
                pass
        states[cpu.name] = entries
    return states


def set_idle(names: list[str], disable: bool) -> None:
    for state in glob.glob(str(CPU_ROOT / "cpu[0-9]*/cpuidle/state*")):
        try:
            name = Path(state, "name").read_text().strip()
        except OSError:
            continue
        if name in names:
            subprocess.run(["sudo", "-n", "tee", str(Path(state, "disable"))], input=b"1" if disable else b"0",
                           stdout=subprocess.DEVNULL, check=False, timeout=10)


def restore_idle(initial: dict) -> None:
    for cpu, entries in initial.items():
        for index, (_, flag) in enumerate(entries):
            path = CPU_ROOT / cpu / "cpuidle" / f"state{index}" / "disable"
            subprocess.run(["sudo", "-n", "tee", str(path)], input=flag.encode(), stdout=subprocess.DEVNULL,
                           check=False, timeout=10)


def machine_facts() -> dict:
    facts = {"time": now(), "loadavg": os.getloadavg(), "idle": idle_states()}
    try:
        facts["cpuModel"] = next(line.split(":", 1)[1].strip()
                                 for line in Path("/proc/cpuinfo").read_text().splitlines()
                                 if line.startswith("model name"))
    except (OSError, StopIteration):
        facts["cpuModel"] = None
    facts["avx512"] = "avx512f" in Path("/proc/cpuinfo").read_text()
    frequencies = sorted(CPU_ROOT.glob("cpu[0-9]*/cpufreq/scaling_cur_freq"))
    facts["frequencyKHz"] = [int(p.read_text()) for p in frequencies] or None
    perf = subprocess.run(["pgrep", "-x", "perf"], capture_output=True, text=True, timeout=10)
    facts["perfRunning"] = bool(perf.stdout.strip())
    java = subprocess.run(["pgrep", "-c", "-x", "java"], capture_output=True, text=True, timeout=10)
    facts["javaProcesses"] = int(java.stdout.strip() or 0)
    return facts


# ---------------------------------------------------------------------------------------------
# Commands


class Context:
    def __init__(self, plan: dict, results: Path):
        self.plan = plan
        self.results = results
        self.java_home = Path(os.environ.get("JAVA_HOME") or plan.get("javaHome")
                              or Path.home() / "jdk-25.0.4.1+1")
        self.windows = plan["windows"]
        self.trees = {name: (REPO / path).resolve() for name, path in plan.get("trees", {"head": "."}).items()}
        self.log_file = results / "matrix.log"

    def log(self, message: str) -> None:
        line = f"{now()} {message}"
        print(line, flush=True)
        with self.log_file.open("a", encoding="utf-8") as out:
            out.write(line + "\n")

    def workload(self, name: str) -> dict:
        return self.plan["workloads"][name]

    def database(self, workload: dict) -> Path:
        dataset = workload["dataset"]
        if dataset.startswith("/"):
            return Path(dataset)
        return REPO / ".build-cache/datasets" / dataset / "db"

    def query_count(self, workload: dict) -> int:
        queries = json.loads((REPO / workload["queries"]).read_text())["queries"]
        prefixes = tuple(workload.get("select", [""]))
        return sum(1 for q in queries if q["name"].startswith(prefixes))

    def queries(self, name: str) -> Path:
        """The workload's query file. With `parameters`, or `select` (query name prefixes), a copy
        under the results directory: only the selected queries, each text with every `{{key}}`
        replaced by the dataset's value from the parameter file, so both engines run the same
        literal text."""
        workload = self.workload(name)
        source = REPO / workload["queries"]
        if "parameters" not in workload and "select" not in workload:
            return source
        values = {}
        if "parameters" in workload:
            values = json.loads((REPO / workload["parameters"]).read_text())[workload["dataset"]]
        prefixes = tuple(workload.get("select", [""]))
        target = self.results / "queries" / name
        document = json.loads(source.read_text(encoding="utf-8"))
        entries = []
        for entry in document["queries"]:
            if not entry["name"].startswith(prefixes):
                continue
            text = entry["cypher"] if "cypher" in entry else (source.parent / entry["path"]).read_text(
                encoding="utf-8")
            for key, value in values.items():
                text = text.replace("{{" + key + "}}", value)
            if "{{" in text:
                raise PlanError(f"query {entry['name']} keeps a placeholder after substitution")
            path = target / f"{entry['name']}.cypher"
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding="utf-8")
            entries.append({"name": entry["name"], "path": path.name})
        if not entries:
            raise PlanError(f"workload {name} selects no query")
        write_json(target / "queries.json", {"schema": document["schema"], "queries": entries})
        return target / "queries.json"

    def jar(self, tree: str) -> Path:
        jars = sorted(self.trees[tree].glob("benchmark/build/libs/ladybug4j-*-bench.jar"))
        if not jars:
            raise PlanError(f"tree {tree} at {self.trees[tree]} has no bench jar; build it first")
        return jars[-1]

    def window_args(self, overrides: dict | None = None) -> list[str]:
        windows = dict(self.windows)
        windows.update(overrides or {})
        args = ["--warmup-min", f"{millis(windows['warmupMin'])}ms",
                "--warmup-max", f"{millis(windows.get('warmupMax', '60s'))}ms",
                "--runs", str(windows["runs"]),
                "--measure-min", f"{millis(windows['measureMin'])}ms",
                "--measure-max", f"{millis(windows.get('measureMax', '60s'))}ms",
                "--fork-timeout", f"{millis(windows['forkTimeout'])}ms"]
        return args

    def command(self, cell: dict, out: Path, queries: Path | None = None, windows: dict | None = None,
                extra: list[str] | None = None) -> list[str]:
        workload = self.workload(cell["workload"])
        queries = queries or self.queries(cell["workload"])
        common = ["--db", str(self.database(workload)), "--queries", str(queries), "--forks", "1",
                  "--threads", str(cell["threads"]), "--out", str(out)]
        if cell.get("cpus"):
            common += ["--cpus", cell["cpus"]]
        common += self.window_args(windows)
        if cell["engine"] == "native":
            return ["python3", str(NATIVE_RUNNER)] + common + (extra or [])
        command = [str(self.java_home / "bin/java"), "--add-modules", "jdk.incubator.vector",
                   "-jar", str(self.jar(cell.get("tree", "head"))), "--modes", cell.get("mode", "interpreted")]
        command += common
        for key, value in sorted(cell.get("engineOptions", {}).items()):
            command += ["--engine-option", f"{key}={value}"]
        for argument in cell.get("jvmArgs", []) + self.plan.get("jvmArgs", []):
            command += ["--jvm-arg", argument]
        for argument in cell.get("runnerArgs", []):
            command += argument.split("=", 1)
        return command + (extra or [])

    def bound(self, cell: dict) -> int:
        forks = self.query_count(self.workload(cell["workload"]))
        return forks * millis(self.windows["forkTimeout"]) // 1000 + 300


def run_bounded(context: Context, command: list[str], bound: int, log: Path) -> int:
    env = dict(os.environ, JAVA_HOME=str(context.java_home),
               PATH=f"{context.java_home / 'bin'}:{os.environ.get('PATH', '')}")
    with log.open("a", encoding="utf-8") as out:
        out.write(f"\n# {now()} {' '.join(command)}\n")
        out.flush()
        process = subprocess.Popen(command, stdout=out, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                                   cwd=REPO, env=env, start_new_session=True)
        try:
            return process.wait(timeout=bound)
        except subprocess.TimeoutExpired:
            os.killpg(process.pid, signal.SIGKILL)
            process.wait(timeout=60)
            return 124


# ---------------------------------------------------------------------------------------------
# Timing rounds


def rounds_order(cells: list[dict], round_index: int) -> list[dict]:
    shift = (round_index - 1) % max(1, len(cells))
    order = cells[shift:] + cells[:shift]
    return order if round_index % 2 else list(reversed(order))


def run_rounds(context: Context, only: set[str] | None, dry: bool) -> None:
    cells = [c for c in context.plan.get("cells", []) if not only or cell_id(c) in only]
    rounds = int(context.plan["rounds"])
    for round_index in range(1, rounds + 1):
        facts = machine_facts()
        write_json(context.results / "machine" / f"round-{round_index}.json", facts)
        for cell in rounds_order(cells, round_index):
            identity = cell_id(cell)
            directory = context.results / "cells" / identity
            directory.mkdir(parents=True, exist_ok=True)
            out = directory / f"round-{round_index}.json"
            if out.exists():
                continue
            write_json(directory / "cell.json", cell)
            command = context.command(cell, out)
            if dry:
                context.log(f"dry-run {identity} round {round_index}: {' '.join(command)}")
                continue
            context.log(f"start {identity} round {round_index}")
            started = time.monotonic()
            code = run_bounded(context, command, context.bound(cell), directory / "runner.log")
            context.log(f"end {identity} round {round_index} code {code} "
                        f"{time.monotonic() - started:.0f} s")
            if code not in (0, 1) and not out.exists():
                write_json(directory / f"round-{round_index}.failed.json", {"code": code, "time": now()})


# ---------------------------------------------------------------------------------------------
# Attribution


def descendants(pid: int) -> list[int]:
    children = {}
    for entry in Path("/proc").iterdir():
        if not entry.name.isdigit():
            continue
        try:
            parent = int((entry / "stat").read_text().rsplit(")", 1)[1].split()[1])
        except (OSError, IndexError, ValueError):
            continue
        children.setdefault(parent, []).append(int(entry.name))
    found, stack = [], [pid]
    while stack:
        current = stack.pop()
        for child in children.get(current, []):
            found.append(child)
            stack.append(child)
    return found


def worker_pid(root: int, engine: str) -> int | None:
    marker = "--worker" if engine == "native" else "worker"
    for pid in descendants(root):
        try:
            argv = Path(f"/proc/{pid}/cmdline").read_bytes().split(b"\0")
        except OSError:
            continue
        words = [a.decode(errors="replace") for a in argv]
        if engine == "native" and "--worker" in words:
            return pid
        if engine != "native" and words and words[0].endswith("java") and marker in words:
            return pid
    return None


def attach(context: Context, engine: str, tool: str, pid: int, seconds: int, out_base: Path) -> None:
    if tool in ("asprof-cpu", "asprof-wall", "asprof-alloc"):
        asprof = Path(context.plan.get("asyncProfiler", str(Path.home() / "async-profiler-4.6-linux-x64")))
        event = tool.removeprefix("asprof-")
        target = out_base.with_suffix(f".{event}.collapsed")
        command = [str(asprof / "bin/asprof"), "-d", str(seconds), "-e", event, "-i",
                   "512k" if event == "alloc" else "1ms", "-o", "collapsed", "-f", str(target)]
        # Wall samples per thread, so idle workers and serial phases show as their own roots.
        command += ["-t", str(pid)] if event == "wall" else [str(pid)]
    elif tool == "perf-native":
        target = out_base.with_suffix(".perf.data")
        command = ["perf", "record", "-F", "1999", "-p", str(pid), "-o", str(target), "--", "sleep", str(seconds)]
    else:
        return
    log = out_base.with_suffix(f".{tool}.log")
    with log.open("w", encoding="utf-8") as stream:
        subprocess.run(command, stdout=stream, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                       timeout=seconds + PROFILE_MARGIN_SECONDS, check=False)
    if tool == "perf-native" and target.exists():
        with out_base.with_suffix(".perf.txt").open("w", encoding="utf-8") as report:
            subprocess.run(["perf", "report", "-i", str(target), "--stdio", "--no-children",
                            "--sort", "dso,symbol", "--percent-limit", "0.2"], stdout=report,
                           stderr=subprocess.DEVNULL, timeout=600, check=False)
        target.unlink(missing_ok=True)


def one_query_file(context: Context, workload_name: str, name: str, directory: Path) -> Path:
    source = context.queries(workload_name)
    document = json.loads(source.read_text())
    entries = [q for q in document["queries"] if q["name"] == name]
    if not entries:
        raise PlanError(f"query {name} is not in {source}")
    entry = dict(entries[0])
    if "path" in entry:
        entry["path"] = str((source.parent / entry["path"]).resolve())
    target = directory / f"{name}.queries.json"
    write_json(target, {"schema": document["schema"], "queries": [entry]})
    return target


def run_profiles(context: Context, only: set[str] | None, dry: bool) -> None:
    subprocess.run(["sudo", "-n", "sysctl", "-q", "kernel.perf_event_paranoid=1"], check=False, timeout=10)
    for profile in context.plan.get("profiles", []):
        workload = context.workload(profile["workload"])
        names = profile.get("queries") or [q["name"] for q in json.loads(
            context.queries(profile["workload"]).read_text())["queries"]]
        seconds = int(profile["seconds"])
        warm = int(profile.get("warmSeconds", 20))
        for cell in profile["cells"]:
            cell = dict(cell, workload=profile["workload"])
            identity = "profile-" + cell_id(cell)
            if only and identity not in only:
                continue
            if cell["engine"] != "native":
                cell["jvmArgs"] = PROFILE_JVM_ARGS + cell.get("jvmArgs", [])
            directory = context.results / "profiles" / identity
            directory.mkdir(parents=True, exist_ok=True)
            write_json(directory / "cell.json", cell)
            for name in names:
                done = directory / f"{name}.done"
                if done.exists():
                    continue
                queries = one_query_file(context, profile["workload"], name, directory)
                tools = [t for t in profile["tools"] if (t in ("perf-native", "native-profile")) ==
                         (cell["engine"] == "native")]
                if dry:
                    context.log(f"dry-run {identity} {name} {tools}")
                    continue
                for tool in tools:
                    if tool == "native-profile":
                        command = ["python3", str(NATIVE_PROFILE), "--db", str(context.database(workload)),
                                   "--queries", str(queries), "--out", str(directory), "--threads",
                                   str(cell["threads"])]
                        run_bounded(context, command, 1800, directory / "native-profile.log")
                        continue
                    extra = []
                    windows = {"warmupMin": f"{warm + seconds + 10}s", "warmupMax": f"{warm + seconds + 30}s",
                               "measureMin": "3s", "runs": 10}
                    if tool == "jfr":
                        extra = ["--jfr", str(directory / f"{name}-jfr")]
                        windows = None
                    command = context.command(cell, directory / f"{name}.{tool}.result.json", queries,
                                              windows, extra)
                    context.log(f"profile {identity} {name} {tool}")
                    run_with_attach(context, cell["engine"], tool, command, warm, seconds,
                                    directory / name, directory / "runner.log")
                done.write_text(now())


def run_with_attach(context: Context, engine: str, tool: str, command: list[str], warm: int, seconds: int,
                    out_base: Path, log: Path) -> None:
    env = dict(os.environ, JAVA_HOME=str(context.java_home),
               PATH=f"{context.java_home / 'bin'}:{os.environ.get('PATH', '')}")
    with log.open("a", encoding="utf-8") as out:
        out.write(f"\n# {now()} {' '.join(command)}\n")
        out.flush()
        process = subprocess.Popen(command, stdout=out, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                                   cwd=REPO, env=env, start_new_session=True)
        attacher = None
        if tool != "jfr":
            def attach_when_warm() -> None:
                deadline = time.monotonic() + 600
                pid = None
                while pid is None and time.monotonic() < deadline and process.poll() is None:
                    time.sleep(0.5)
                    pid = worker_pid(process.pid, engine)
                if pid is None:
                    return
                time.sleep(warm)
                if process.poll() is None:
                    attach(context, engine, tool, pid, seconds, out_base)
            attacher = threading.Thread(target=attach_when_warm, daemon=True)
            attacher.start()
        try:
            process.wait(timeout=warm + seconds + 3 * 3600)
        except subprocess.TimeoutExpired:
            os.killpg(process.pid, signal.SIGKILL)
            process.wait(timeout=60)
        if attacher:
            attacher.join(timeout=seconds + PROFILE_MARGIN_SECONDS)


# ---------------------------------------------------------------------------------------------
# Entry


def write_json(path: Path, value) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(value, indent=1) + "\n", encoding="utf-8")
    temporary.replace(path)


def run(args) -> int:
    plan_path = Path(args.plan).resolve()
    plan = load_plan(plan_path)
    results = Path(args.results).resolve()
    results.mkdir(parents=True, exist_ok=True)
    context = Context(plan, results)
    shutil.copy(plan_path, results / "plan.json")
    initial_path = results / "idle-initial.json"
    if initial_path.exists():
        restore_idle(json.loads(initial_path.read_text()))
    initial = idle_states()
    write_json(initial_path, initial)
    disabled = plan.get("idleDisabled", harness_config.get("session.idle.disabledStates"))

    def stop(signum, _frame):
        restore_idle(initial)
        context.log(f"stopped by signal {signum}; idle states restored")
        sys.exit(128 + signum)

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGHUP, stop)
    only = set(args.only.split(",")) if args.only else None
    try:
        set_idle(disabled, True)
        write_json(results / "machine" / "start.json", machine_facts())
        context.log(f"plan {plan.get('name')} idle disabled {disabled}")
        run_rounds(context, only, args.dry_run)
        run_profiles(context, only, args.dry_run)
        write_json(results / "machine" / "end.json", machine_facts())
    finally:
        restore_idle(initial)
    if not args.dry_run:
        write_json(results / "DONE.json", {"time": now(), "plan": plan.get("name")})
    context.log("done")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    run_parser = sub.add_parser("run")
    run_parser.add_argument("--plan", required=True)
    run_parser.add_argument("--results", required=True)
    run_parser.add_argument("--only")
    run_parser.add_argument("--dry-run", action="store_true")
    status_parser = sub.add_parser("status")
    status_parser.add_argument("--results", required=True)
    restore_parser = sub.add_parser("restore-idle")
    restore_parser.add_argument("--results", required=True)
    sub.add_parser("check")
    args = parser.parse_args()
    if args.command == "run":
        return run(args)
    if args.command == "check":
        problems = check()
        print("\n".join(problems) if problems else "matrix plans OK")
        return 1 if problems else 0
    results = Path(args.results)
    if args.command == "restore-idle":
        restore_idle(json.loads((results / "idle-initial.json").read_text()))
        return 0
    done = results / "DONE.json"
    print(done.read_text() if done.exists() else "no DONE marker")
    log = results / "matrix.log"
    if log.exists():
        print("".join(log.read_text().splitlines(True)[-8:]))
    java = subprocess.run(["pgrep", "-c", "-x", "java"], capture_output=True, text=True, timeout=10)
    print(f"java processes: {java.stdout.strip() or 0}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
