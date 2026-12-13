# Proposal

Depends on: the implemented baseline (every change indexed in `openspec/history/changes.md`).

Status: implemented in the working tree on 2026-12-11 under the maintainer's direction of 2026-12-10;
awaiting the maintainer's review. Main specs were edited directly at the maintainer's direction (this
change records it); it carries no spec deltas.

## Why

After 182 changes the project works, but its rules, specs and records were shaped by a goal that is now
retired: parity with the native read path, gated against native on a fixed benchmark set. The maintainer
reset the direction on 2026-12-10: a pure-JVM graph query engine with pluggable storage (native Ladybug
first, then icebug-disk, Apache GraphAr, maybe Lance), a public SPI for storage, functions and optimizer
rules that the built-ins use themselves, several native storage versions through format profiles, a small
public API, Arrow/Parquet type breadth with spatial data, and plans beyond native that play to fusion and
code generation. Graph algorithms (drafts 200-204) and the LDBC parity gate (155) are dropped.

The records had grown past what an agent or a person can audit: 1,394 main-spec requirements in 19,121
lines, 93k lines of archived change documents, 58 GB of agent scratch and 334 MB of transcripts. An audit
of all of them (scratch reports listed in `design.md`) found repeated rules, stale placeholder lists,
change narration in requirements, parity-only rules, and ideas that were rejected on narrow evidence or
handed to "the maintainer" in free text and lost.

## What Changes

- **Rules**: `AGENTS.md` gets the new purpose; a scheduled SPI is allowed when the built-ins use it; an
  open `EXTENSION` logical type over closed physical types becomes possible; the native provider reads
  storage versions through pinned format profiles; four rules learned from the first 182 changes
  (follow-ups become draft stubs; native is the oracle, not the specification; every measured conclusion
  names its scope; kill ideas by their best implementation).
- **Roadmap**: `openspec/README.md` is rewritten around the new thesis, with a new order table from 001,
  drafts 143, 155, 159 and 200-204 removed (143 becomes 026, 159 folds into 018), and draft stubs for
  every scheduled change, each carrying the revisit candidates found by the audit.
- **Specs**: the main specs are restructured into capabilities that match the new direction (provider
  contract, native provider, format profiles, function registry, optimizer rules and cost model, fused
  stages, test policy) and deduplicated; cross-cutting rules are defined once and referenced.
- **Archive**: `openspec/changes/archive/` is replaced by `openspec/history/` (`changes.md` index,
  `decisions.md`, `measurements.md`); the two contract tests that mapped `Types.java` and
  `NativeFormat.java` provenance to archive directory names read the index instead.
- **Native facts**: `fixtures/native-v49/provenance/` gains the source-level v47-to-v49 audit (the seed of
  format profiles) and one table of native defects with upstream status (including the hash-index
  checkpoint defect `e38232146` that the native reader inherits).
- **Scratch and transcripts** (not committed): the git-ignored agent scratch compacted losslessly from 58 GB to 12 GB
  (raw data packed per directory into `raw.tar.zst`, notes kept readable); agent-shell transcripts
  condensed to user turns and agent replies (5 MB), originals packed (37 MB).

## Non-goals

Implementing any of the new direction (SPI, providers, profiles, types); changing engine behaviour;
deleting or quarantining tests beyond what the index switch needs (change 002 owns test tiers).

## Capabilities

### New Capabilities
None (the restructure renames and merges existing capabilities; `design.md` maps old to new).

### Modified Capabilities
All main-spec capabilities (restructured at the maintainer's direction).

## Impact

`AGENTS.md`, `openspec/README.md`, `openspec/specs/**`, `openspec/history/**`, `openspec/changes/**`,
`fixtures/native-v49/provenance/`, `common` contract tests and `common/build.gradle.kts`.
