#!/usr/bin/env python3
"""The remote measurement session of change 104 (design D1-D5), stdlib only.

Runs on the dedicated instance, inside tmux, from the synced repository after provision.sh:

    python3 benchmark/harness/remote/session.py --results ~/session-104 [--jdk <dir>]

Phases 0-8 of design D4 run in order, one at a time. Each phase and each step inside it runs under
a finite timeout and writes its outputs and log under --results before the next starts. A finished
phase (done, overrun, or failed) is skipped on restart, and a finished step of an unfinished phase
is skipped too, so the script can simply be started again after an interruption. If the remaining
session budget cannot hold the remaining phases, phase 7 is dropped first, then the 4-worker half
of phase 6. A phase that overruns its bound is cut, recorded, and the session continues with the
next phase.

The kit records the instance facts and the CPU placement derived from the core map (design D2),
the steal time before and after every phase, and three noise calibrations with the stability
verdict (design D3) in calibration-<n>.json and stability.json. If calibration 1 fails the noise
rule, the session stops before any measured phase and records why.

    --dry-run   phases 0-2 only, against temporal `tiny`, with every bound and run shortened
    --phases    a subset such as 0-2 or 3,4 (the order stays 0-8)
    --self-test the step runner against a fake runner that forks (it starts processes, so it runs
                outside `./gradlew check`; run it before a session)

Phases 9-12 run only when --phases names them; phase 12 is the wall-time attribution of change
104.6 (attribution.py).
"""

from __future__ import annotations

import argparse
import json
import math
import os
import shutil
import signal
import statistics
import subprocess
import sys
import time
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import attribution  # noqa: E402  (the kit's sibling modules)
import harness_config  # noqa: E402  (benchmark/harness/harness-config.json)
import scale_map  # noqa: E402

REPO = Path(__file__).resolve().parents[3]
DATASETS = REPO / ".build-cache/datasets"
MANIFEST = REPO / "benchmark/harness/datasets/datasets-manifest.json"
DATASETS_PY = REPO / "benchmark/harness/datasets/datasets.py"
NATIVE_RUNNER = REPO / "benchmark/harness/datasets/native_runner.py"
TEMPORAL_WORKLOAD = REPO / "benchmark/harness/workload/temporal"
LDBC_QUERIES = REPO / "benchmark/harness/workload/ldbc-regression.queries.json"
SPIKE_JAR = REPO / "spike/build/libs/spike-jmh.jar"
SPIKE_PACKAGE = "io.github.semyonsinchenko.ladybug4j.spike.exec"
CALIBRATION_QUERY = "a03_window_sum_50pct"
DEFAULT_JDK = Path.home() / "jdk-25.0.4.1+1"
SESSION_BOUND_SECONDS = 8 * 3600 + 15 * 60
# Phase number, name, bound in minutes (design D4), bound in a dry run.
PHASES = [
    (0, "build", 40, 30),
    (1, "datasets", 50, 10),
    (2, "calibration-1", 15, 10),
    (3, "native-baseline", 120, 0),
    (4, "spike", 135, 0),
    (5, "calibration-2", 15, 0),
    (6, "ladybug4j", 75, 0),
    (7, "repeats", 30, 0),
    (8, "calibration-3", 15, 0),
    # Added on 2026-11-02 after phase 3 overran (class C at `small` already takes about 40 s per
    # run): the change 103 scaling of classes A and B, run only on request with --phases 9-10.
    # 270 min: `large` class A alone took 42 min at 1 thread (bound raised by the maintainer).
    (9, "native-scaling", 270, 0),
    (10, "calibration-4", 15, 0),
    # Added on 2026-11-02: the per-execution baseline of changes 104.1-104.3, on request with
    # --phases 11 (LdbcExecutionBenchmark, the `full` preset, on the single-thread CPU).
    (11, "ldbc-execution-jmh", 45, 0),
    # Added on 2026-11-03: the wall-time attribution of change 104.6 (attribution.py), on request
    # with --phases 12: 4 queries x 4 settings, 1 000 measured runs each, with JFR events, and the
    # same runs without them.
    (12, "attribution", 60, 0),
    # Added on 2026-11-03 for change 104.7 (scale_map.py), on request: the scale map on one
    # instance (--phases 0,2,13,15), the server view on another (--phases 0,2,14,15).
    (13, "scale-map", 480, 0),
    (14, "server-view", 180, 0),
    (15, "calibration-closing", 15, 0),
    # Added on 2026-11-03 after phase 14 showed that a database's thread count is shared by its
    # connections: one worker per query on the full pool (--phases 16,17 after 0,2,14,15).
    (16, "server-view-per-query", 60, 0),
    (17, "calibration-final", 15, 0),
]
# The JMH presets of build-logic JmhPreset from the harness configuration (full for calibrations,
# smoke for dry runs) and the session's grid options, which keep going after a failing benchmark.
JMH_FULL = harness_config.jmh_options("full", fail_on_error=True)
JMH_SMOKE = harness_config.jmh_options("smoke", fail_on_error=True)
JMH_GRID = harness_config.jmh_options("grid", fail_on_error=False)
RUNNER_FORKS = ["--forks", "2", "--fork-timeout", "600s"]
DROP_SLACK_SECONDS = 300
COLD_PATH_REPEATS = 5
UNLOAD_CLASSES = 2000
# The noise rule of the stability verdict (perf-harness "Noise rule for recorded numbers").
STABLE_MEDIAN_DRIFT = harness_config.get("session.noise.medianDrift")
STABLE_SPREAD = harness_config.get("session.noise.spread")
# A cut step's process group gets SIGTERM, then SIGKILL after the grace period (a fork JVM's
# shutdown hooks write nothing the session reads).
GROUP_GRACE_SECONDS = 10.0
GROUP_KILL_WAIT_SECONDS = 30.0


class SessionStop(Exception):
    """Ends the session after recording why."""


class PhaseOverrun(Exception):
    """The phase reached its bound; the rest of the phase is skipped."""


def now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def write_json(path: Path, value) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".part")
    temporary.write_text(json.dumps(value, indent=2) + "\n")
    temporary.replace(path)


def salvage_cut_cell(out: Path) -> bool:
    """After a runner cell was cut, writes `out` from the forks that finished (change 135.7): the
    runners keep each fork's spec and outcome in `workers/<out stem>/`, so the queries completed
    before the cut survive, marked `partial`. Does nothing when `out` exists or no fork finished;
    returns whether it wrote `out`."""
    workers = out.parent / "workers" / out.stem
    if out.is_file() or not workers.is_dir():
        return False
    forks: dict[tuple, list] = {}
    for outcome_file in sorted(workers.glob("*-outcome.json")):
        spec = read_json(Path(str(outcome_file)[:-len("-outcome.json")] + "-spec.json"))
        outcome = read_json(outcome_file)
        if not isinstance(spec, dict) or not isinstance(outcome, dict) \
                or outcome.get("status") in (None, "running"):
            continue
        key = (spec.get("queryIndex", 0), spec.get("name"), str(spec.get("mode", "native")).lower())
        forks.setdefault(key, []).append(outcome)
    queries = []
    for (_, name, mode), outcomes in sorted(forks.items(), key=lambda item: item[0]):
        times = [t for o in outcomes for t in (o.get("measuredNanos") or [])]
        status = "ok" if times and all(o.get("status") == "ok" for o in outcomes) else \
            next((o["status"] for o in outcomes if o.get("status") != "ok"), "failed")
        warm = None
        if times:
            ordered = sorted(times)
            n = len(ordered)
            warm = {"runs": n, "medianNanos": statistics.median(ordered),
                    "p95Nanos": ordered[math.ceil(0.95 * n) - 1],
                    "meanNanos": sum(ordered) / n, "minNanos": ordered[0],
                    "forkMedianNanos": [statistics.median(o["measuredNanos"])
                                        for o in outcomes if o.get("measuredNanos")]}
        queries.append({"name": name, "mode": mode, "status": status,
                        "message": next((o.get("message") for o in outcomes if o.get("message")),
                                        None),
                        "rows": outcomes[0].get("rows"), "warm": warm, "forks": len(outcomes)})
    if not queries:
        return False
    write_json(out, {"schema": "ladybug4j.benchmark-result/1", "partial": True,
                     "queries": queries})
    return True


def read_json(path: Path, default=None):
    return json.loads(path.read_text()) if path.is_file() else default


class Session:
    def __init__(self, results: Path, jdk: Path, dry_run: bool, phases: set[int]):
        self.results = results
        self.jdk = jdk
        self.java = str(jdk / "bin/java")
        self.dry = dry_run
        self.phases = phases
        self.state_file = results / "state.json"
        self.state = read_json(self.state_file, {"started": now(), "startedEpoch": time.time(),
                                                 "dryRun": dry_run, "phases": {}, "drops": []})
        self.log_file = results / "session.log"
        self.deadline = None
        self.placement = None
        self.phase = None

    # ---- bookkeeping ----

    def log(self, message: str) -> None:
        line = f"{now()} {message}"
        print(line, flush=True)
        with self.log_file.open("a") as log:
            log.write(line + "\n")

    def save(self) -> None:
        write_json(self.state_file, self.state)

    def remaining(self) -> float:
        return SESSION_BOUND_SECONDS - (time.time() - self.state["startedEpoch"])

    def step(self, name: str, command: list[str], timeout: float, *, cpus: list[int] | None = None,
             controller: bool = False, required: bool = False, env: dict | None = None,
             stdout: Path | None = None) -> bool:
        """Runs one step under a timeout no later than the phase bound; skips a finished step.

        `cpus` pins a measured process. A `controller` (a runner that pins its own workers) stays
        on core 0 with this script. Any other step, such as a build, may use every CPU. Returns
        whether the step succeeded. A required step that fails stops the session."""
        marker = self.results / "steps" / f"{name}.done"
        if marker.is_file():
            self.log(f"step {name}: finished earlier, skipped")
            return read_json(marker)["ok"]
        left = self.deadline - time.time()
        if left <= 0:
            raise PhaseOverrun(name)
        bound = min(timeout, left)
        log_path = self.results / "logs" / f"{name}.log"
        log_path.parent.mkdir(parents=True, exist_ok=True)
        full = (["taskset", "-c", ",".join(map(str, cpus))] if cpus else []) + command
        self.log(f"step {name}: start (bound {int(bound)} s){' on CPUs ' + str(cpus) if cpus else ''}")
        started = time.time()
        affinity = None
        if cpus is None and self.placement:
            affinity = self.placement["osCpus" if controller else "allCpus"]
        with log_path.open("w") as log, (stdout.open("w") if stdout else log) as out:
            log.write(" ".join(full) + "\n")
            log.flush()
            # Its own process group, so a cut, a timeout or a stop ends the runner's fork JVMs
            # with it (perf-harness "Cut steps leave no process behind").
            process = subprocess.Popen(
                full, cwd=REPO, stdin=subprocess.DEVNULL, stdout=out, stderr=log,
                env={**os.environ, "JAVA_HOME": str(self.jdk), **(env or {})},
                start_new_session=True,
                preexec_fn=(lambda: os.sched_setaffinity(0, affinity)) if affinity else None)
            try:
                code = process.wait(timeout=bound)
            except subprocess.TimeoutExpired:
                code = None
            except BaseException:
                # A stop (the session's SIGTERM or SIGHUP handler) while the step runs.
                end_group(process)
                raise
            leftover = end_group(process)
        seconds = round(time.time() - started, 1)
        if leftover["remaining"]:
            write_json(marker, {"ok": False, "status": "leftover", "seconds": seconds,
                                **leftover})
            self.log(f"step {name}: processes {leftover['remaining']} of the step did not end")
            if code is None and bound < timeout:
                raise PhaseOverrun(name)
            if required:
                raise SessionStop(f"required step {name} left processes behind")
            return False
        if leftover["ended"]:
            self.log(f"step {name}: ended leftover processes {leftover['ended']}")
        if code is None:
            self.log(f"step {name}: cut at {seconds} s")
            if bound < timeout:
                raise PhaseOverrun(name)
            write_json(marker, {"ok": False, "status": "timeout", "seconds": seconds})
            if required:
                raise SessionStop(f"required step {name} timed out")
            return False
        ok = code == 0
        write_json(marker, {"ok": ok, "status": "ok" if ok else f"exit {code}", "seconds": seconds,
                            **({"leftoverEnded": leftover["ended"]} if leftover["ended"] else {})})
        self.log(f"step {name}: {'ok' if ok else f'exit {code}'} in {seconds} s")
        if not ok and required:
            raise SessionStop(f"required step {name} failed with exit {code}; see logs/{name}.log")
        return ok

    def done_step(self, name: str, ok: bool = True) -> None:
        write_json(self.results / "steps" / f"{name}.done", {"ok": ok, "status": "ok", "seconds": 0})

    def step_finished(self, name: str) -> bool:
        return (self.results / "steps" / f"{name}.done").is_file()

    # ---- the session ----

    def run(self) -> int:
        self.results.mkdir(parents=True, exist_ok=True)
        if self.state.get("stopped"):
            # A stop (such as an unstable first calibration) is the maintainer's decision to undo.
            self.log(f"the session stopped earlier: {self.state['stopped']}; it does not resume")
            return 1
        os.sched_setaffinity(0, set(range(os.cpu_count() or 1)))
        self.placement = placement()
        write_json(self.results / "placement.json", self.placement)
        # The controller, tmux, and every unmeasured helper stay on core 0 (design D2).
        os.sched_setaffinity(0, set(self.placement["osCpus"]))
        self.log(f"session {'dry run ' if self.dry else ''}in {self.results}; placement "
                 f"{self.placement['single']} / {self.placement['four']}")
        try:
            for number, name, bound, dry_bound in PHASES:
                if number not in self.phases:
                    continue
                record = self.state["phases"].get(str(number))
                if record and record["status"] in ("done", "overrun", "failed", "dropped"):
                    self.log(f"phase {number} {name}: {record['status']} earlier, skipped")
                    continue
                self.plan_drops(number)
                if f"phase-{number}" in self.state["drops"]:
                    self.state["phases"][str(number)] = {"name": name, "status": "dropped"}
                    self.save()
                    self.log(f"phase {number} {name}: dropped for the session budget")
                    continue
                self.run_phase(number, name, (dry_bound if self.dry else bound) * 60)
        except SessionStop as stop:
            self.state["stopped"] = str(stop)
            self.save()
            self.log(f"session stopped: {stop}")
            return 1
        self.state["finished"] = now()
        self.save()
        self.log("session finished")
        return 0

    def plan_drops(self, number: int) -> None:
        """Drops phase 7, then phase 6's 4-worker half, while the rest cannot fit the budget."""
        if self.dry:
            return
        left = self.remaining()
        finished = {int(n) for n, record in self.state["phases"].items()
                    if record["status"] in ("done", "overrun", "failed", "dropped")}
        pending = [(n, bound) for n, _, bound, _ in PHASES
                   if n >= number and n in self.phases and n not in finished
                   and f"phase-{n}" not in self.state["drops"]]
        needed = sum(bound * 60 for _, bound in pending)
        # The bounds add up to the whole budget, so only a real overrun (beyond a little slack for
        # bookkeeping between phases) drops anything.
        left += DROP_SLACK_SECONDS
        for drop, saving in (("phase-7", 30 * 60), ("phase-6-four-workers", 35 * 60)):
            if needed <= left:
                return
            if drop not in self.state["drops"] and (drop != "phase-7" or number <= 7):
                self.state["drops"].append(drop)
                needed -= saving
                self.log(f"budget: {int(left)} s left for {int(needed + saving)} s of phases; "
                         f"dropping {drop}")
        self.save()

    def run_phase(self, number: int, name: str, bound: float) -> None:
        record = self.state["phases"].setdefault(str(number), {"name": name})
        spent = record.get("seconds", 0)
        record.update({"status": "running", "started": record.get("started", now()),
                       "bound": bound})
        record.setdefault("steal", []).append({"at": now(), "before": steal()})
        self.save()
        self.deadline = time.time() + max(0.0, bound - spent)
        self.phase = number
        started = time.time()
        self.log(f"phase {number} {name}: start (bound {int(bound)} s, spent {int(spent)} s)")
        status = "done"
        try:
            getattr(self, f"phase_{number}")()
        except PhaseOverrun as cut:
            status = "overrun"
            record["cutAt"] = str(cut)
        except (OSError, ValueError, KeyError, TypeError, IndexError) as failure:
            status = "failed"
            record["error"] = f"{type(failure).__name__}: {failure}"
            self.log(f"phase {number} {name}: failed: {record['error']}")
        except SessionStop:
            record["status"] = "failed"
            record["seconds"] = round(spent + time.time() - started, 1)
            record["steal"][-1]["after"] = steal()
            self.save()
            raise
        record["status"] = status
        record["finished"] = now()
        record["seconds"] = round(spent + time.time() - started, 1)
        record["steal"][-1]["after"] = steal()
        self.save()
        self.log(f"phase {number} {name}: {status} in {int(time.time() - started)} s")

    # ---- phases ----

    def phase_0(self) -> None:
        if not self.step_finished("facts"):
            write_json(self.results / "facts.json", instance_facts(self.jdk))
            self.done_step("facts")
        gradle = ["./gradlew", "--no-daemon", "--console=plain"]
        self.step("build-jars", gradle + [":benchmark:fatJarWithBenchmark", ":spike:jmhJar"],
                  1800, required=True)
        self.step("test-benchmark-spike", gradle + [":benchmark:test", ":spike:test"], 1800,
                  required=True)
        # The native runner and the capture expect the pinned liblbug release in the build cache.
        self.step("fetch-liblbug",
                  [sys.executable, "-c", "import sys; sys.path.insert(0, 'tools'); "
                   "import lbug_oracle; print(lbug_oracle.oracle_library())"], 600, required=True)
        self.step("grid-plan", [self.java, "--add-modules", "jdk.incubator.vector",
                                "--enable-native-access=ALL-UNNAMED", "-cp", str(SPIKE_JAR),
                                f"{SPIKE_PACKAGE}.GridPlan"], 300, required=True,
                  stdout=self.results / "grid-plan.json")

    def phase_1(self) -> None:
        python = [sys.executable, str(DATASETS_PY)]
        # The pinned scales and the capture comparison come first, so a slow `large` build that
        # overruns the phase cannot cost the determinism checks.
        for scale in ["tiny"] if self.dry else ["tiny", "small"]:
            # tiny and small fail the build when their generated CSV differs from the pins.
            self.step(f"dataset-temporal-{scale}", python + ["temporal", "--scale", scale], 3600,
                      required=scale == ("tiny" if self.dry else "small"))
        self.capture_comparison(python)
        if self.dry:
            return
        self.fetch_ldbc_archive()
        self.step("dataset-ldbc-sf0.1", python + ["ldbc", "--scale", "0.1"], 3600)
        for scale in ("medium", "large"):
            self.step(f"dataset-temporal-{scale}", python + ["temporal", "--scale", scale], 3 * 3600)

    def fetch_ldbc_archive(self) -> None:
        """Downloads the pinned LDBC archive with curl into the path datasets.py verifies: the
        LDBC server refuses Python's default urllib client (HTTP 403, seen 2026-11-01)."""
        entry = next(e for e in json.loads(MANIFEST.read_text())["ldbc"] if e["scale"] == "0.1")
        url = entry["archive"]["url"]
        target = DATASETS / entry["dataset"] / "archive" / url.rsplit("/", 1)[1]
        if target.is_file():
            return
        target.parent.mkdir(parents=True, exist_ok=True)
        partial = target.with_name(target.name + ".part")
        if self.step("fetch-ldbc-archive", ["curl", "-fsSL", "--retry", "3", "-o", str(partial), url],
                     1200):
            partial.replace(target)

    def capture_comparison(self, python: list[str]) -> None:
        capture_scale = "tiny" if self.dry else "small"
        name = f"capture-temporal-{capture_scale}"
        # The capture rewrites the manifest; the pinned bytes are kept on disk until restored, so
        # an interrupted capture cannot leave a rewritten manifest behind.
        backup = self.results / "manifest-pinned.json"
        if backup.is_file():
            MANIFEST.write_bytes(backup.read_bytes())
        if self.step_finished(name):
            backup.unlink(missing_ok=True)
            return
        pinned = MANIFEST.read_bytes()
        backup.write_bytes(pinned)
        try:
            ok = self.step(name, python + ["capture-temporal", "--db", str(temporal_db(capture_scale)),
                                           "--scale", capture_scale], 2400)
            captured = json.loads(MANIFEST.read_text())
        finally:
            MANIFEST.write_bytes(pinned)
            backup.unlink(missing_ok=True)
        comparison = (compare_captures(json.loads(pinned), captured, capture_scale, self.dry) if ok
                      else {"scale": capture_scale, "compared": False,
                            "reason": f"the capture failed; see logs/{name}.log"})
        write_json(self.results / "capture-comparison.json", comparison)

    def calibration(self, index: int) -> None:
        directory = self.results / f"calibration-{index}"
        directory.mkdir(parents=True, exist_ok=True)
        cpu = self.placement["single"]
        plan = read_json(self.results / "grid-plan.json")
        cell = plan["calibration"]["cell"]
        self.jmh(f"calibration-{index}-jmh", "GridBenchmark",
                 {"cell": cell, "variant": "INTERPRETER", "form": "CALL"},
                 JMH_SMOKE if self.dry else JMH_FULL, directory / "jmh.json", 1200)
        queries = self.results / "calibration-queries.json"
        write_json(queries, {"schema": "ladybug4j.benchmark-queries/1", "queries": [
            {"name": CALIBRATION_QUERY, "path": str(TEMPORAL_WORKLOAD / f"{CALIBRATION_QUERY}.cypher")}]})
        scale = "tiny" if self.dry else "small"
        runs = ["--runs", "5", "--warmup-max", "2s"] if self.dry else ["--runs", "30"]
        self.step(f"calibration-{index}-native",
                  [sys.executable, str(NATIVE_RUNNER), "--db", str(temporal_db(scale)),
                   "--queries", str(queries), "--threads", "1", "--cpus", str(cpu[0]),
                   "--forks", "1", "--measure-max", "5m", *runs, "--out", str(directory / "native.json")],
                  1200, controller=True)
        verdict = calibration_summary(index, directory)
        write_json(self.results / f"calibration-{index}.json", verdict)
        stability = stability_verdict(self.results)
        write_json(self.results / "stability.json", stability)
        self.log(f"calibration {index}: {json.dumps(verdict['measures'])}; session "
                 f"{'stable' if stability['stable'] else 'not stable'}")
        if index == 1 and not stability["stable"]:
            raise SessionStop("calibration 1 fails the noise rule: " + "; ".join(stability["reasons"]))

    def phase_2(self) -> None:
        self.calibration(1)

    def phase_5(self) -> None:
        self.calibration(2)

    def phase_8(self) -> None:
        self.calibration(3)

    def phase_9(self) -> None:
        for scale in ("medium", "large"):
            for threads in (1, 4):
                for workload in ("a", "b"):
                    self.native(f"temporal-{scale}-{workload}-t{threads}", temporal_db(scale),
                                TEMPORAL_WORKLOAD / f"temporal-{workload}.queries.json", threads)

    def phase_10(self) -> None:
        self.calibration(4)

    def phase_11(self) -> None:
        gradle = ["./gradlew", "--no-daemon", "--console=plain"]
        self.step("build-main-jmh", gradle + [":main:jmhClasses"], 1200, required=True)
        perf = REPO / "build/perf"
        before = set(perf.glob("*-jmh")) if perf.is_dir() else set()
        # The whole Gradle process tree is pinned: the JMH forks are then on the measured CPU, and
        # Gradle and the JMH controller wait idle beside them.
        self.step("ldbc-execution-jmh", gradle + ["jmh", "-Ppreset=full",
                                                  "-Pinclude=LdbcExecutionBenchmark"],
                  2400, cpus=self.placement["single"])
        for run in sorted(set(perf.glob("*-jmh")) - before):
            shutil.copytree(run, self.results / "ldbc-execution-jmh" / run.name, dirs_exist_ok=True)

    def phase_12(self) -> None:
        out = self.results / "attribution"
        attribution.run_phase(self.step, self.java, out, self.placement)
        rows = attribution.table(out, str(self.jdk / "bin/jfr"))
        self.log(f"attribution: {len(rows)} rows in attribution/attribution.md")

    def phase_13(self) -> None:
        scale_map.run_scale_map(self)
        self.log("scale map: report in scale-map/scale-map.md")

    def phase_14(self) -> None:
        if len(self.placement["server"]) < 4:
            raise SessionStop("the server view needs at least 4 measured cores")
        scale_map.run_server_view(self)
        self.log("server view: report in server-view/server-view.md")

    def phase_16(self) -> None:
        scale_map.run_capped_view(self)
        self.log("server view per query: report in server-view-per-query/server-view.md")

    def phase_17(self) -> None:
        self.calibration(3)

    def phase_15(self) -> None:
        # The closing calibration of a change 104.7 session, which runs no phase 5.
        self.calibration(2)

    def native(self, name: str, db: Path, queries: Path, threads: int, extra: list[str] | None = None,
               timeout: float = 3 * 3600) -> bool:
        cpus = self.placement["single"] if threads == 1 else self.placement["four"]
        out = self.results / "native" / f"{name}.json"
        out.parent.mkdir(parents=True, exist_ok=True)
        ok = self.step(f"native-{name}",
                       [sys.executable, str(NATIVE_RUNNER), "--db", str(db), "--queries",
                        str(queries), "--threads", str(threads),
                        "--cpus", ",".join(map(str, cpus)), *RUNNER_FORKS, *(extra or []),
                        "--out", str(out)], timeout, controller=True)
        if not ok:
            salvage_cut_cell(out)
        return ok

    def phase_3(self) -> None:
        temporal = TEMPORAL_WORKLOAD / "temporal.queries.json"
        ldbc = DATASETS / "ldbc-snb-sf0.1/db"
        for threads in (1, 4):
            self.native(f"temporal-small-t{threads}", temporal_db("small"), temporal, threads)
        for threads in (1, 4):
            self.native(f"ldbc-sf0.1-t{threads}", ldbc, LDBC_QUERIES, threads)
        for threads in (1, 4):
            self.native(f"temporal-medium-t{threads}", temporal_db("medium"), temporal, threads)
        # large: classes A and B only (design D4).
        for threads in (1, 4):
            for workload in ("a", "b"):
                self.native(f"temporal-large-{workload}-t{threads}", temporal_db("large"),
                            TEMPORAL_WORKLOAD / f"temporal-{workload}.queries.json", threads)

    def jmh(self, name: str, benchmark: str, params: dict[str, str], options: list[str], out: Path,
            timeout: float, jvm_args: list[str] | None = None, cpus: list[int] | None = None) -> bool:
        out.parent.mkdir(parents=True, exist_ok=True)
        wrapper = self.jvm_wrapper(cpus or self.placement["single"])
        command = [self.java, "--add-modules", "jdk.incubator.vector",
                   "--enable-native-access=ALL-UNNAMED", "-jar", str(SPIKE_JAR),
                   f"^{SPIKE_PACKAGE}.{benchmark}\\.", *options, "-jvm", str(wrapper),
                   "-rf", "json", "-rff", str(out)]
        for key, value in params.items():
            command += ["-p", f"{key}={value}"]
        if jvm_args:
            # This replaces the benchmark's @Fork(jvmArgsAppend), so it repeats its flags.
            flags = ["--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED"]
            command += ["-jvmArgsAppend", " ".join(flags + jvm_args)]
        return self.step(name, command, timeout, controller=True)

    def jvm_wrapper(self, cpus: list[int]) -> Path:
        """A `java` that pins itself, so JMH forks run on measured CPUs and the JMH controller does
        not."""
        listed = ",".join(map(str, cpus))
        path = self.results / "bin" / f"java-cpus-{listed.replace(',', '_')}"
        if not path.is_file():
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(f"#!/bin/sh\nexec taskset -c {listed} {self.java} \"$@\"\n")
            path.chmod(0o755)
        return path

    def phase_4(self) -> None:
        plan = read_json(self.results / "grid-plan.json")
        spike = self.results / "spike"
        for index, entry in enumerate(plan["grid"]):
            self.jmh(f"grid-{index:03d}", "GridBenchmark",
                     {"cell": entry["cell"], "variant": entry["variants"], "form": "CALL"},
                     JMH_GRID, spike / "grid" / f"{index:03d}.json", 900)
        for index, entry in enumerate(plan["sweep"]):
            self.jmh(f"sweep-{index:03d}", "GridBenchmark",
                     {"cell": entry["cell"], "variant": entry["variants"], "form": "CALL"},
                     JMH_GRID, spike / "sweep" / f"{index:03d}.json", 900)
        for index, entry in enumerate(plan["kernelForm"]):
            self.jmh(f"kernel-form-{index:02d}", "GridBenchmark",
                     {"cell": entry["cell"], "variant": entry["variants"], "form": "CALL,INLINE"},
                     JMH_GRID, spike / "kernel-form" / f"{index:02d}.json", 900)
        for index, entry in enumerate(plan["coldPath"]):
            self.jmh(f"compile-{index:02d}", "CompileBenchmark",
                     {"cell": entry["cell"], "variant": entry["variants"]},
                     JMH_GRID, spike / "compile" / f"{index:02d}.json", 900)
        cpu = self.placement["coldPath"]
        runner = [self.java, "--add-modules", "jdk.incubator.vector",
                  "--enable-native-access=ALL-UNNAMED", "-cp", str(SPIKE_JAR),
                  f"{SPIKE_PACKAGE}.ColdPathRunner"]
        for repeat in range(COLD_PATH_REPEATS):
            for index, entry in enumerate(plan["coldPath"]):
                for variant in entry["variants"].split(","):
                    out = spike / "cold" / f"{index:02d}-{variant}-{repeat}.json"
                    out.parent.mkdir(parents=True, exist_ok=True)
                    self.step(f"cold-{index:02d}-{variant}-{repeat}",
                              runner + ["--cell", entry["cell"], "--variant", variant,
                                        "--out", str(out)], 300, cpus=cpu)
        first = plan["coldPath"][0]
        for variant in first["variants"].split(","):
            out = spike / "unload" / f"{variant}.json"
            out.parent.mkdir(parents=True, exist_ok=True)
            self.step(f"unload-{variant}", runner + ["--cell", first["cell"], "--variant", variant,
                                                     "--unload", str(UNLOAD_CLASSES), "--out", str(out)],
                      600, cpus=cpu)
        for index, entry in enumerate(plan["superWord"]):
            self.jmh(f"superword-{index:02d}", "GridBenchmark",
                     {"cell": entry["cell"], "variant": entry["variants"], "form": "CALL"},
                     JMH_GRID, spike / "superword" / f"{index:02d}.json", 900,
                     jvm_args=["-XX:-UseSuperWord"])
        cells = ",".join(entry["cell"] for entry in plan["kernelForm"])
        self.jmh("print-inlining", "GridBenchmark",
                 {"cell": cells, "variant": "INTERPRETER,FUSED", "form": "CALL,INLINE"},
                 ["-f", "1", "-wi", "3", "-w", "1s", "-i", "1", "-r", "1s", "-foe", "false"],
                 spike / "print-inlining.json", 1200,
                 jvm_args=["-XX:+UnlockDiagnosticVMOptions", "-XX:+PrintInlining"])

    def bench(self, name: str, db: Path, queries: Path, modes: str, threads: int,
              extra: list[str] | None = None, timeout: float = 3 * 3600) -> bool:
        cpus = self.placement["single"] if threads == 1 else self.placement["four"]
        out = self.results / "ladybug4j" / f"{name}.json"
        out.parent.mkdir(parents=True, exist_ok=True)
        jars = sorted((REPO / "benchmark/build/libs").glob("ladybug4j-*-bench.jar"))
        if len(jars) != 1:
            raise SessionStop(f"expected one benchmark jar, found {[jar.name for jar in jars]}")
        ok = self.step(f"ladybug4j-{name}",
                       [self.java, "--add-modules", "jdk.incubator.vector", "-jar", str(jars[0]),
                        "--db", str(db), "--queries", str(queries), "--modes", modes,
                        "--threads", str(threads), "--cpus", ",".join(map(str, cpus)),
                        *RUNNER_FORKS, *(extra or []), "--out", str(out)], timeout, controller=True)
        if not ok:
            salvage_cut_cell(out)
        return ok

    def phase_6(self) -> None:
        ldbc = DATASETS / "ldbc-snb-sf0.1/db"
        modes = "interpreted,eager,tiered"
        self.bench("ldbc-sf0.1-t1", ldbc, LDBC_QUERIES, modes, 1)
        self.bench("temporal-small-coverage", temporal_db("small"),
                   TEMPORAL_WORKLOAD / "temporal.queries.json", "interpreted", 1,
                   ["--runs", "1", "--warmup-max", "2s"])
        if "phase-6-four-workers" in self.state["drops"]:
            self.log("phase 6: the 4-worker half is dropped for the session budget")
            return
        self.bench("ldbc-sf0.1-t4", ldbc, LDBC_QUERIES, modes, 4)

    def phase_7(self) -> None:
        repeats = self.results / "repeats"
        repeats.mkdir(parents=True, exist_ok=True)
        native_queries = []
        for workload in ("a", "b", "c"):
            first = json.loads((TEMPORAL_WORKLOAD / f"temporal-{workload}.queries.json").read_text())
            query = first["queries"][0]
            native_queries.append({"name": query["name"],
                                   "path": str(TEMPORAL_WORKLOAD / query["path"])})
        native_file = repeats / "native-queries.json"
        write_json(native_file, {"schema": "ladybug4j.benchmark-queries/1", "queries": native_queries})
        self.native("repeat-temporal-small-t1", temporal_db("small"), native_file, 1)
        earlier = read_json(self.results / "ladybug4j/ldbc-sf0.1-t1.json")
        if earlier is not None:
            ok = [entry["name"] for entry in earlier["queries"]
                  if entry["mode"] == "interpreted" and entry["status"] == "ok"][:5]
            ldbc_file = repeats / "ldbc-queries.json"
            listed = json.loads(LDBC_QUERIES.read_text())["queries"]
            write_json(ldbc_file, {"schema": "ladybug4j.benchmark-queries/1", "queries": [
                {"name": query["name"], "path": str((LDBC_QUERIES.parent / query["path"]).resolve())}
                for query in listed if query["name"] in ok]})
            self.bench("repeat-ldbc-sf0.1-t1", DATASETS / "ldbc-snb-sf0.1/db", ldbc_file,
                       "interpreted", 1)
        plan = read_json(self.results / "grid-plan.json")
        for index, entry in enumerate(plan["repeats"]):
            self.jmh(f"repeat-spike-{index}", "GridBenchmark",
                     {"cell": entry["cell"], "variant": entry["variants"], "form": "CALL"},
                     JMH_GRID, repeats / f"spike-{index}.json", 900)


# ---- facts, placement, steal ----


def group_members(group: int) -> list[int]:
    """The live (not zombie) processes of process group `group`, from /proc."""
    members = []
    for entry in Path("/proc").iterdir():
        if not entry.name.isdigit():
            continue
        try:
            stat = (entry / "stat").read_text()
        except OSError:
            continue
        # The command name in parentheses may hold spaces; the fields after it are
        # state, ppid, pgrp.
        fields = stat[stat.rindex(")") + 2:].split()
        if int(fields[2]) == group and fields[0] not in ("Z", "X"):
            members.append(int(entry.name))
    return sorted(members)


def signal_group(group: int, signum: int) -> None:
    try:
        os.killpg(group, signum)
    except ProcessLookupError:
        pass


def wait_group(process: subprocess.Popen, seconds: float) -> list[int]:
    """Reaps the step's leader and waits up to `seconds` for its group to empty; returns the
    members still alive."""
    until = time.time() + seconds
    while True:
        process.poll()
        members = group_members(process.pid)
        if not members or time.time() >= until:
            return members
        time.sleep(0.05)


def end_group(process: subprocess.Popen) -> dict:
    """Ends every process of a step's group (the leader's pid is the group id): SIGTERM, then
    SIGKILL after GROUP_GRACE_SECONDS, then waits up to GROUP_KILL_WAIT_SECONDS. Returns the pids
    found alive (`ended`) and those still alive at the end (`remaining`)."""
    found = group_members(process.pid)
    if found:
        signal_group(process.pid, signal.SIGTERM)
        if wait_group(process, GROUP_GRACE_SECONDS):
            signal_group(process.pid, signal.SIGKILL)
        remaining = wait_group(process, GROUP_KILL_WAIT_SECONDS)
    else:
        remaining = []
    try:
        process.wait(timeout=GROUP_KILL_WAIT_SECONDS)
    except subprocess.TimeoutExpired:
        remaining = sorted(set(remaining) | {process.pid})
    return {"ended": [pid for pid in found if pid not in remaining], "remaining": remaining}


def temporal_db(scale: str) -> Path:
    return DATASETS / f"temporal-{scale}" / "db"


def command_output(command: list[str]) -> str:
    try:
        return subprocess.run(command, capture_output=True, text=True, timeout=60).stdout
    except (OSError, subprocess.TimeoutExpired) as failure:
        return f"unavailable: {failure}"


def metadata(path: str) -> str | None:
    """One instance metadata value (IMDSv2); None off EC2."""
    try:
        token_request = urllib.request.Request(
            "http://169.254.169.254/latest/api/token", method="PUT",
            headers={"X-aws-ec2-metadata-token-ttl-seconds": "60"})
        token = urllib.request.urlopen(token_request, timeout=3).read().decode()
        request = urllib.request.Request(f"http://169.254.169.254/latest/meta-data/{path}",
                                         headers={"X-aws-ec2-metadata-token": token})
        return urllib.request.urlopen(request, timeout=3).read().decode()
    except OSError:
        return None


def cpuinfo_field(name: str) -> str | None:
    for line in Path("/proc/cpuinfo").read_text().splitlines():
        if line.startswith(name):
            return line.split(":", 1)[1].strip()
    return None


def instance_facts(jdk: Path) -> dict:
    meminfo = {line.split(":")[0]: line.split(":")[1].strip()
               for line in Path("/proc/meminfo").read_text().splitlines()}
    sync = Path.home() / "session-sync.json"
    return {
        "recorded": now(),
        "instanceType": metadata("instance-type"),
        "availabilityZone": metadata("placement/availability-zone"),
        "lifecycle": metadata("instance-life-cycle"),
        "amiId": metadata("ami-id"),
        "cpuModel": cpuinfo_field("model name"),
        "microcode": cpuinfo_field("microcode"),
        "flags": (cpuinfo_field("flags") or "").split(),
        "nproc": os.cpu_count(),
        "lscpu": command_output(["lscpu"]),
        "lscpuCores": command_output(["lscpu", "-e"]),
        "kernel": command_output(["uname", "-a"]).strip(),
        "os": command_output(["sh", "-c", ". /etc/os-release; echo $PRETTY_NAME"]).strip(),
        "memTotal": meminfo.get("MemTotal"),
        "java": command_output(["sh", "-c", f"'{jdk}/bin/java' -XshowSettings:properties -version 2>&1"]),
        "python": sys.version,
        "sync": read_json(sync),
    }


def placement() -> dict:
    """CPU placement from the core map (design D2): core 0 and its SMT siblings for the OS and the
    controllers; one logical CPU of core 1 for single-threaded runs; one of each of cores 1-4 for
    4-thread runs; one of each of cores 1-2 for cold-path runs. The other SMT siblings of measured
    cores stay idle."""
    output = subprocess.run(["lscpu", "-p=CPU,CORE,SOCKET,NODE"], capture_output=True, text=True,
                            timeout=60, check=True).stdout
    cores: dict[tuple[int, int], list[int]] = {}
    for line in output.splitlines():
        if line.startswith("#"):
            continue
        cpu, core, socket, _ = (int(field or 0) for field in line.split(","))
        cores.setdefault((socket, core), []).append(cpu)
    ordered = [sorted(cpus) for _, cpus in sorted(cores.items())]
    if len(ordered) < 5:
        raise SessionStop(f"the placement needs at least 5 physical cores, found {len(ordered)}")
    return {"cores": ordered, "osCpus": ordered[0], "single": [ordered[1][0]],
            "four": [ordered[i][0] for i in range(1, 5)],
            # Change 104.7: one logical CPU of each of cores 1 up to 8 for the widest worker
            # setting (7 on an 8-core instance), and one of every core but core 0 for the
            # load-mode server view.
            "wide": [ordered[i][0] for i in range(1, min(9, len(ordered)))],
            "server": [core[0] for core in ordered[1:]],
            # Cold-path runs: the JIT threads get their own core (design D2).
            "coldPath": [ordered[1][0], ordered[2][0]],
            "idleSiblings": [cpu for core in ordered[1:5] for cpu in core[1:]],
            "allCpus": sorted(cpu for core in ordered for cpu in core)}


def steal() -> dict:
    """Steal ticks (USER_HZ) per CPU line of /proc/stat."""
    ticks = {}
    for line in Path("/proc/stat").read_text().splitlines():
        if line.startswith("cpu"):
            fields = line.split()
            ticks[fields[0]] = int(fields[8]) if len(fields) > 8 else 0
    return ticks


# ---- captures, calibration, stability ----


def compare_captures(pinned: dict, captured: dict, scale: str, dry: bool) -> dict:
    """The capture re-taken here against the committed one: rows and both checksums per query."""
    if dry:
        return {"scale": scale, "compared": False, "reason": "dry run: captures are pinned at small"}
    old = pinned["temporal"]["results"]["entries"]
    new = captured["temporal"]["results"]["entries"]
    differences = []
    for name, entry in old.items():
        other = new.get(name)
        if other is None:
            differences.append({"query": name, "problem": "not captured"})
            continue
        for key in ("rows", "checksum", "unorderedChecksum"):
            if entry.get(key) != other.get(key):
                differences.append({"query": name, "field": key, "pinned": entry.get(key),
                                    "captured": other.get(key)})
    return {"scale": scale, "compared": True, "queries": len(old), "identical": not differences,
            "differences": differences}


def percentile(values: list[float], fraction: float) -> float:
    ordered = sorted(values)
    index = max(0, min(len(ordered) - 1, int(-(-fraction * len(ordered) // 1)) - 1))
    return ordered[index]


def calibration_summary(index: int, directory: Path) -> dict:
    measures = {}
    jmh = read_json(directory / "jmh.json")
    if jmh:
        metric = jmh[0]["primaryMetric"]
        samples = [value for fork in metric["rawData"] for value in fork]
        median = statistics.median(samples)
        measures["jmh"] = {"unit": metric["scoreUnit"], "samples": len(samples), "median": median,
                           "p95": percentile(samples, 0.95),
                           "spread": (percentile(samples, 0.95) - median) / median,
                           "score": metric["score"], "scoreError": metric["scoreError"]}
    native = read_json(directory / "native.json")
    if native:
        warm = native["queries"][0].get("warm") or {}
        if warm.get("medianNanos"):
            median = warm["medianNanos"]
            measures["native"] = {"unit": "ns", "samples": warm.get("runs"), "median": median,
                                  "p95": warm["p95Nanos"], "spread": (warm["p95Nanos"] - median) / median,
                                  "status": native["queries"][0]["status"]}
    return {"calibration": index, "recorded": now(), "measures": measures}


def stability_verdict(results: Path) -> dict:
    """Design D3: stable when every calibration's median is within 3 % of the first one's and every
    calibration's spread is at most 5 %."""
    calibrations = [read_json(results / f"calibration-{index}.json") for index in (1, 2, 3, 4)]
    calibrations = [entry for entry in calibrations if entry]
    reasons = []
    first = calibrations[0]["measures"] if calibrations else {}
    for kind in ("jmh", "native"):
        if kind not in first:
            reasons.append(f"calibration 1 has no {kind} measure")
            continue
        for entry in calibrations:
            measure = entry["measures"].get(kind)
            label = f"calibration {entry['calibration']} {kind}"
            if measure is None:
                reasons.append(f"{label}: missing")
                continue
            if measure["spread"] > STABLE_SPREAD:
                reasons.append(f"{label}: spread {measure['spread']:.1%} > {STABLE_SPREAD:.0%}")
            drift = measure["median"] / first[kind]["median"] - 1
            if abs(drift) > STABLE_MEDIAN_DRIFT:
                reasons.append(f"{label}: median {drift:+.1%} from calibration 1")
    return {"stable": not reasons, "calibrations": len(calibrations), "reasons": reasons,
            "rule": {"medianDrift": STABLE_MEDIAN_DRIFT, "spread": STABLE_SPREAD}}


# The fake runner of the step self-test: forks a child that ignores SIGTERM, as a fork JVM busy
# in a measurement may, records its pid, then exits (`exit`) or keeps running (`run`).
FAKE_RUNNER = """
import signal, subprocess, sys, time
child = subprocess.Popen([sys.executable, "-c", "import signal, time; "
                          "signal.signal(signal.SIGTERM, signal.SIG_IGN); time.sleep(600)"])
with open(sys.argv[2], "w") as pid_file:
    pid_file.write(str(child.pid))
if sys.argv[1] == "run":
    time.sleep(600)
"""


def alive(pid: int) -> bool:
    try:
        stat = Path(f"/proc/{pid}/stat").read_text()
    except OSError:
        return False
    return stat[stat.rindex(")") + 2:].split()[0] not in ("Z", "X")


def step_self_test() -> list[str]:
    """Session.step against a fake runner that forks a child: a phase-bound cut, a timeout, a stop
    and a normal exit each leave no process of the step behind, and a group that does not end is
    recorded as a failed step."""
    global GROUP_GRACE_SECONDS, GROUP_KILL_WAIT_SECONDS, signal_group
    problems = []
    saved = (GROUP_GRACE_SECONDS, GROUP_KILL_WAIT_SECONDS, signal_group)
    GROUP_GRACE_SECONDS, GROUP_KILL_WAIT_SECONDS = 0.3, 5.0

    def expect(condition, message):
        if not condition:
            problems.append(f"session step: {message}")

    import tempfile
    with tempfile.TemporaryDirectory(prefix="step-self-test-") as directory:
        session = Session(Path(directory), Path(directory) / "no-jdk", False, set())
        session.log = lambda message: None

        def run(name: str, mode: str, timeout: float, left: float):
            pid_file = Path(directory) / f"{name}.pid"
            session.deadline = time.time() + left
            try:
                outcome = session.step(name, [sys.executable, "-c", FAKE_RUNNER, mode,
                                              str(pid_file)], timeout)
            except (PhaseOverrun, SessionStop) as raised:
                outcome = type(raised).__name__
            child = int(pid_file.read_text()) if pid_file.is_file() else None
            marker = read_json(Path(directory) / "steps" / f"{name}.done")
            return outcome, child, marker

        try:
            outcome, child, _ = run("cut", "run", 600, 1.5)
            expect(outcome == "PhaseOverrun", f"a phase-bound cut gives {outcome}")
            expect(child is not None and not alive(child), "a cut leaves the forked child running")
            outcome, child, marker = run("timeout", "run", 1.5, 600)
            expect(outcome is False and (marker or {}).get("status") == "timeout",
                   f"a timeout gives {outcome}, {marker}")
            expect(child is not None and not alive(child),
                   "a timeout leaves the forked child running")
            outcome, child, marker = run("exit", "exit", 600, 600)
            expect(outcome is True and child in (marker or {}).get("leftoverEnded", []),
                   f"a normal exit with a forked child gives {outcome}, {marker}")
            expect(child is not None and not alive(child),
                   "a normal exit leaves the forked child running")

            def stop(_signum, _frame):
                raise SessionStop("stopped by the self-test")

            previous = signal.signal(signal.SIGALRM, stop)
            signal.setitimer(signal.ITIMER_REAL, 1.5)
            try:
                outcome, child, _ = run("stop", "run", 600, 600)
            finally:
                signal.setitimer(signal.ITIMER_REAL, 0)
                signal.signal(signal.SIGALRM, previous)
            expect(outcome == "SessionStop", f"a stop gives {outcome}")
            expect(child is not None and not alive(child), "a stop leaves the forked child running")
            # A group that ignores the kill: the step is recorded as failed with its survivors.
            GROUP_KILL_WAIT_SECONDS = 0.5
            signal_group = lambda group, signum: None  # noqa: E731
            outcome, child, marker = run("survivor", "exit", 600, 600)
            signal_group = saved[2]
            expect(outcome is False and (marker or {}).get("status") == "leftover"
                   and child in marker.get("remaining", []),
                   f"surviving processes give {outcome}, {marker}")
            if child is not None and alive(child):
                os.kill(child, signal.SIGKILL)
        finally:
            GROUP_GRACE_SECONDS, GROUP_KILL_WAIT_SECONDS, signal_group = saved
    return problems


def parse_phases(text: str) -> set[int]:
    chosen = set()
    for part in text.split(","):
        if "-" in part:
            low, high = part.split("-")
            chosen.update(range(int(low), int(high) + 1))
        else:
            chosen.add(int(part))
    return chosen


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--results", type=Path, help="results directory; reuse it to resume")
    parser.add_argument("--jdk", type=Path, default=Path(os.environ.get("JDK_HOME", DEFAULT_JDK)),
                        help=f"JDK 25 home (default {DEFAULT_JDK})")
    parser.add_argument("--dry-run", action="store_true",
                        help="phases 0-2 against temporal tiny with shortened bounds")
    parser.add_argument("--phases", default=None, help="phase subset, such as 0-2 or 3,4")
    parser.add_argument("--self-test", action="store_true",
                        help="check that a stopped step leaves no process running, then exit")
    args = parser.parse_args()
    if args.self_test:
        # Outside `check`: the offline guard forbids the process starts this test needs.
        problems = step_self_test()
        for problem in problems:
            print(f"FAIL {problem}")
        print("step self-test OK" if not problems else "step self-test failed")
        return 1 if problems else 0
    if args.results is None:
        parser.error("--results is required")
    if not (args.jdk / "bin/java").is_file():
        print(f"no JDK at {args.jdk}; run provision.sh or pass --jdk", file=sys.stderr)
        return 2
    if shutil.which("taskset") is None:
        print("taskset is missing; run provision.sh", file=sys.stderr)
        return 2
    phases = parse_phases(args.phases) if args.phases else ({0, 1, 2} if args.dry_run else set(range(9)))
    if not phases <= {number for number, *_ in PHASES}:
        print(f"phases are 0-{PHASES[-1][0]}", file=sys.stderr)
        return 2
    if args.dry_run and not phases <= {0, 1, 2}:
        print("a dry run covers phases 0-2 only", file=sys.stderr)
        return 2
    return Session(args.results.resolve(), args.jdk, args.dry_run, phases).run()


if __name__ == "__main__":
    sys.exit(main())
