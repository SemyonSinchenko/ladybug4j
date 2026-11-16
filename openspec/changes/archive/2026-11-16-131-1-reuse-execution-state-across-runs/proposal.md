# Proposal

Depends on: 131-cut-fixed-execution-setup-and-teardown (its step inventory, design D5 and D6).

## Why

Change 131's step inventory leaves the largest fixed cost of a short query to this change. On
q03, building the operators' worker state takes 33 % of the execution CPU: local states, vectors,
layouts and result sets. The selection buffers of flat single values take another 7 %. All of it
depends only on the plan and is rebuilt for every execution of a prepared statement. Fingerprint
checks take another 6-13 % of short queries. `processor/pipeline-runtime` specifies them at
snapshot acquisition, before each published batch, and before end of stream, and native
`v0.22.1` makes none. Whether to keep, cheapen or reduce them is the maintainer's decision, and
that decision is part of this change.

## What Changes

- **Result-set reuse, measured and removed (maintainer decisions 2026-11-16, design D3):** a
  native-style pool of worker chunks across executions of a prepared plan lost its A/B and is not
  kept. Operator local states are rebuilt per execution, as native rebuilds them.
- **Targeted cuts (design D3):** no second zeroing of region-zeroed vector and scratch buffers;
  growable aggregate-scan entries; pending-artifact sibling paths derived once per file.
- **Fingerprint checks (maintainer decision 2026-11-16, design D1):** an opt-in `exclusiveReads`
  database option holds a reference-counted shared lock on the data file while queries run. Every
  query, with or without the option, validates the fingerprint once, at snapshot acquisition; the
  checks before each batch and before end of stream are removed.
- **Gate (at most one hour):** LDBC SF0.1 at 1 and 4 workers, the 131 tree against HEAD, and the
  attribution queries q01, q03, q08 and q09.

## Non-goals

- Planning time (change 143); the scheduler implementation.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `processor/pipeline-runtime`: one
  fingerprint validation per execution; the shared lock under exclusive reads.
- `storage/page-access`: the data file is locked only under the `exclusiveReads` option; the
  support-matrix guarantee is restated.
- `python/embedding`: the streaming-error example no longer names a database change.
- `benchmark/perf-harness`: the `database.exclusiveReads` measurement option.

## Impact

- `processor` (`StreamingTask`, `Task`, worker contexts, operator local states), `main`
  (prepared statements), possibly `storage` (fingerprint), tests and the gate.
