# Proposal: Make hybrid adaptive execution the default

Status: draft stub. Codegen block, part 10 of 11 (the former draft 411, item 6, with its gate; its
items 1-5 are parts 5, 6 and 7). From the maintainer's request of 2026-12-28 ("make the Incremental
Fusion mix of interpreted and compiled execution the default, and remove the manual flag"). Needs
parts 1-7; parts 8 and 9 may land before or after, and the gate is rerun if they land after.

Source: Wagner, Kohn, Boncz, Leis, "Incremental Fusion: Unifying Compiled and Vectorized Query
Execution" (InkFuse), ICDE 2024. Its hybrid backend starts every query interpreted, compiles in the
background, and chooses per morsel from measured throughput; parts 5-7 build that on the JVM (shared
averages by planned form, warm-up on shadow batches instead of InkFuse's fixed 5 % shares, which cost
up to 1.45 of region time against a cold JVM class).

## What Changes

- Two user-facing modes remain (maintainer decision of 2026-12-28): `adaptive`, with parts 5-7's
  policy, as the default, and `interpreted`, which never compiles. The setting stays in
  `DatabaseOptions`, the Python `Database` options and the CLI `--codegen` option, with these two
  values only.
- `eager` and `tiered` are removed from the public API, the Python package and the CLI, with no alias.
- Tests and benchmarks keep internal ways to force the generated path and the verification mode
  (generated batches checked against the scalar evaluators), as execution options that the public
  API does not expose. Tests that need one path pin it through them; the profile shows which path ran
  and why.

## Gate (binding before the default changes)

Decision 107/127 in `openspec/history/decisions.md`: hybrid becomes the default only if its geomean
over interpreted is at most 1.02 and no fact cell is above 1.05. This change keeps that bar and adds:

- Long queries: geomean at most 1.0 against eager on the expression, types and temporal shapes where
  eager wins.
- Short queries: SF0.1 LDBC/LSQB at 1 and 8 workers within noise of interpreted, so that the cost of
  compile and shadow threads competing with the workers is visible.

The AWS matrix, which the maintainer runs, covers SF0.1 and SF1, 1 and 8 workers, warm and cold, with
a HEAD-vs-HEAD noise cell and at least four forks. If the gate fails, `interpreted` stays the default,
`adaptive` stays opt-in, and the losing cells are recorded.

## Open questions for the maintainer

- The compile budget (200 ms) was tuned in one session at SF1 (500 ms slightly better on LDBC, 0.836
  against 0.855 of the base; 50 ms worse, 0.940); part 6 may replace it with earlier triggers. Whether
  the gate runs SF10 to settle it.
- Whether the verification mode stays reachable by users for bug reports, or only from tests.

## Out of scope

Platforms without run-time class definition (native image) are out of focus (maintainer decision of
2026-12-29); whether `adaptive` falls back to `interpreted` there belongs to draft
`336-assess-android-and-native-image`.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("Compilation modes", "Code generation disclosure")
- `main/client-session`, `python/embedding`, `python/cli` (the setting's two values)

## Impact

`codegen`, `main`, `python`; support-matrix entries for the modes; tests that select a mode move to
the internal execution options.
