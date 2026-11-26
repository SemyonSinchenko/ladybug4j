# Proposal

Status: draft for discussion with the maintainer (2026-11-26). Nothing here runs before the
maintainer approves the scope, the hosts and the budget.

Depends on: 149-add-rebuilt-temporal-adjacency (archived, with its gate's default decided) and
151-1-switch-stages-to-classfile-backend (moved before this change on 2026-11-26, so that the
campaign measures the stage backend that stays).

## Why

The remaining drafts each plan their own AWS session: 150 and 151 (temporal thesis), 151.1–151.5
(stage backend, tiering trigger, vector flavors, vector capacity, decode share), 155 (LDBC
parity), 159 (relation predicates across groups), 160 (string kernel policy), and the deferred
206 (operator-state retention). Most of their *baselines* can be measured on today's code. Their
*gates* cannot, because each needs its own implementation and a same-session comparison.
Measuring the baselines one session at a time repeats the dataset builds, the provisioning and
the native runs every time.

Some questions have no change at all yet, although they decide what the thesis is worth to a
user:

- the cold-start and startup cost against native;
- an ahead-of-time compiled interpreter-only build;
- warm interpreted Ladybug4j against native;
- the best Ladybug4j configuration against native at SF1 and SF10;
- the number of executions after which the JVM's warm-up pays off.

The last full comparison with native is change 135's fourth checkpoint (2026-11-17). Since then,
135.1–135.25, 144, 145, 145.1, 146 and 149 have changed the extend, the decode, the regions, the
predicates and the temporal types.

This change plans one measurement campaign that answers these questions in one go on today's
code. It is about 72 host-hours on three c7i.4xlarge hosts, plus one dedicated larger host for
SF10. The campaign:

- records baselines and attributions that the later changes cite instead of re-measuring them;
- decides nothing that belongs to a later gate.

## What Changes

- **Question catalogue** (`design.md` D1): each question with its comparator, workloads, scales,
  modes, worker counts and the later change that consumes it. It covers the maintainer's seven
  questions of 2026-11-26 and the measurable baselines of 150, 151, 151.1–151.5, 155, 159, 160
  and 206.
- **Harness additions**, all small, each with a unit test (`design.md` D3):
  - process start-to-ready time, for Ladybug4j and native;
  - time to first batch on the cold run;
  - a page-cache-drop option for cold-from-disk runs;
  - repeated cold processes;
  - a per-fork execution-series mode for warm-up curves;
  - an LDBC SF10 dataset pin;
  - a "sparse edge filter" and AML extension query set, added to the temporal workload through a
    spec delta.
- **An interpreter-only AOT spike** (`design.md` D4), time-boxed on the laptop: a GraalVM
  native-image of the benchmark worker with code generation excluded. If it fails, the campaign
  records the blockers and runs the JDK AOT cache (Leyden) and Graal-as-JIT cells instead.
- **Campaign scripts** under `benchmark/harness/remote/`, one per host role (`design.md` D2):
  - phases in priority order, each under its own time limit, so a short session drops the
    lowest phases rather than truncating a high one;
  - checksum verification of every sample;
  - a `DONE` marker; hosts stop only after `DONE` with no java process left.
- **Results** go into this change's `design.md` "Results" section, with exact scope. Gate-like
  outcomes stay with their changes.

## Non-goals

- Deciding any later gate. Those need their implementations and same-session runs.
- New engine mechanisms.
- Tuning to win a cell.
- Graviton or other architectures, because the native target is pinned to x86-64.
- Fixing anything the campaign finds. Findings become drafts with numbers.

## Capabilities

### Modified Capabilities
- `benchmark/perf-harness`: startup and cold-run fields, page-cache drop, repeated-cold and
  series modes, the SF10 pin.
- `benchmark/temporal-workload`: the sparse-filter and AML extension queries.

## Impact

`benchmark` (runner, native runner, datasets, workloads, remote kit); no engine code. An AOT build
target only if the spike succeeds and the maintainer keeps it.
