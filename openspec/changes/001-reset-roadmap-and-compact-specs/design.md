# Design

## Context

The maintainer reset the project direction on 2026-12-10 (see `proposal.md`) and directed, on the same day,
a restructure of the main specs, a purge or compaction of the change archive, the agent scratch and the
transcripts, and an audit of all of them for wrongly rejected ideas, conclusions drawn from narrow
measurements, and ideas that were lost. This change records how that was done and what remains open.

## Method

1. **Audit.** Nine read-only audits ran in parallel: the main specs in three groups (per-requirement
   classification KEEP, MERGE, REWORD, MOVE, OBSOLETE-BY-PIVOT, DROP), the archive in two halves, the
   maintainer's messages across all sessions, the agents' replies and scratch notes, tests and fixtures,
   and the deployable footprint. A later audit evaluated the Hardwood Parquet library for change 019.
2. **Spec rewrite.** Three agents rewrote the specs into the new capability layout under one brief:
   binding behaviour of every KEEP/MERGE/REWORD requirement preserved; change narration, rationale and
   "as native does" phrasing removed; process rules moved to test-policy capabilities; behaviour that only
   the old direction justified kept as current behaviour, scoped neutrally (the native provider, the
   current default), and listed as a pivot follow-up instead of being dropped; gate wording that made
   native plans a bar removed; stale placeholder lists checked against code and corrected; cross-cutting
   rules defined once and referenced by `<capability> "<title>"`. Every old requirement has exactly one
   row in a mapping (old capability, old requirement, new capability, new requirement, action), checked by
   script. All references between capabilities resolve.
3. **History.** Three agents distilled the 182 archived changes into an outcome line per change, decisions
   with evidence scope and status, the measurement tables worth keeping (copied verbatim from designs,
   each with a scope line), and revisit candidates. The archive directory was then removed.
4. **Roadmap.** The order table was rewritten; every revisit candidate was placed into a draft stub.

## Decisions

- **D1: history replaces the archive.** `openspec/history/changes.md` (index with outcomes),
  `decisions.md` (548 entries in 17 areas) and `measurements.md` (tables with scope lines) replace
  `openspec/changes/archive/` (182 directories, about 93k lines). Contract rows of `Types.java` and
  `NativeFormat.java` cite change ids; `TypesTest` and `NativeFormatTest` resolve them through the index
  (`ChangeDirectories`). Path:line citations inside history point into the former archive, available in
  git history only until the maintainer squashes it.
- **D2: compaction is conservative.** Requirements went from 1,394 in 40 capabilities (19,121 lines) to
  1,099 in 48 capabilities (16,439 lines), not the ~720 the audits estimated: rewrite agents kept every
  sentence that might bind, split requirements to keep each body within 500 characters (every capability
  now passes `openspec validate --strict`, which none of 31 did before), and kept fixture coverage
  checklists and tuned constants that tests pin. Per group: storage/common/format/graph 397 -> 327,
  query front end/expressions/codegen 478 -> 360, processor/main/python/benchmark/project 498 -> 412.
- **D3: no spec behaviour changed.** OBSOLETE-BY-PIVOT items (about 50) stay as current behaviour until
  the scheduled change that replaces them; each is listed in its mapping and, where it blocks the new
  direction, in a draft stub.
- **D4: native defects get one committed table** (`fixtures/native-v49/provenance/upstream-defects.md`),
  including the hash-index checkpoint defect `e38232146` that the native reader inherits; the source-level
  v47-to-v49 audit is committed next to the checked diff as the seed of format profiles (change 022).
- **D5: rules.** `AGENTS.md`: new purpose; scheduled SPI allowed when built-ins use it; open `EXTENSION`
  logical type possible over closed physical types; native provider reads storage versions through pinned
  profiles; four rules learned (follow-ups become draft stubs; native is the oracle, not the
  specification; every measured conclusion names its scope; kill ideas by their best implementation).

## Contradictions found and resolved against the code

- Placeholder lists that named implemented features (recursive paths, nested types, spilling, MARK/COUNT
  hash joins, secondary-index scan, relationship-property predicates) now state current behaviour.
- The optimizer statistics snapshot does hold persisted min/max (the spec said it did not).
- A memory scenario put result bytes under `EXECUTION`; they are `CLIENT_RESULTS` only.
- STRUCT/MAP/UNION queries were listed as deferred in one place and admitted in another.
- The CLI codegen mode list lacked `adaptive`; the binder unsupported list still named simple
  `CASE x WHEN NULL`; the implemented-operator list in the binder spec lagged the scalar-engine list.

## Open items for the maintainer

1. Decided 2026-12-13: legacy change 151 is revisited on the 005 matrix; its mechanisms stay available
   either way (losing defaults become opt-in rules, 012). Parser syntax-error positions no longer need to
   equal the native parser's (`parser/cypher`; test follow-up in 002).
2. Decided 2026-12-12: SPIs may be discovered through `ServiceLoader`/JPMS `provides` (`AGENTS.md`;
   the class-path prohibition was removed from `optimizer/rules` "Rule configuration per database").
3. Decided 2026-12-12: exact native error text is not binding; spec round 2 binds diagnostic ids, error
   categories and the facts a message names instead.
4. Decided 2026-12-12: x87 `AVG` bit-exactness dropped; `processor/hash-aggregate` "Integer AVG
   finalization" requires an exact sum and a quotient within one ulp; replacing the emulation is a task of 023.
5. **Stale code-side text**, outside this change's scope (spec only): `MainContracts` (generates
   `support-matrix.json`) still says only inner internal-ID hash joins; `support-matrix.json` marks
   `Spilling`, `GraphPath`, `GraphEntry` as PLACEHOLDER; `CsrPlaceholders` still exposes
   `recursivePath()` and `predicateScan()`; nested relationship property types are still rejected
   (stated as current behaviour). Owner: change 003.
6. **Process gaps found in the archive**: change 150.1 cites two design sections never committed (its
   decision is in `decisions.md`); change 140 was archived with its AWS gate task unchecked; the
   measurement files of 31-33, 35.1, 35.2, 36 and 38 were never committed and are lost.
7. **Second compaction round**: done 2026-12-12 (see "Round 2" below). Remaining levers: move fixture coverage checklists into fixture
   manifests, tuned constants into `Limits`/design, and the per-scenario "benchmark query N" wording into
   plan-shape names; candidate requirements that groups could not move across ownership are listed in the
   mapping files.

## Not committed (scratch, git-ignored)

Agent scratch compacted losslessly from 58 GB to 12 GB (raw data packed per directory into
`raw.tar.zst`); agent-shell transcripts condensed to user turns and agent replies (334 MB to 5 MB, originals
packed into a 37 MB archive); the agent's own memory notes from 130 to 17. Audit reports and per-group
spec mappings are kept in scratch; they are hints, not evidence.

## Renumbering (2026-12-12, 2026-12-13)

After the archive was purged, the active changes were renumbered to three digits from 001; on 2026-12-13
they were renumbered again so that ids follow the execution order of the roadmap (this change, formerly
162, stays 001). The README's change-order section maps the 2026-12-10/11 draft numbers to the final ids.
Ids without a leading zero (01-161 and dotted forms) are legacy ids listed in `openspec/history/changes.md`;
contract rows keep citing them. New text cites them as `legacy 104.5`.

## Round 2 (2026-12-12)

Approved by the maintainer together with two decisions: exact native error text is not binding, and x87
`AVG` bit-exactness is dropped. Result: 1,099 -> 880 requirements and 16,439 -> 13,144 lines (from the
original 1,394 requirements and 19,121 lines: -37 % and -31 %), all 48 capabilities strict-valid, all
references between capabilities resolving. 98 requirements that bound native message text now bind the
exception class and client code (`BinderException`/`LBJ-client-binder`, `ParserException`/`LBJ-client-parser`),
the evaluation-error kind (`LBJ-processor-execution-failed`) or a specific diagnostic id, plus the facts the
message must name. Six coverage checklists became pointers to fixture manifests that list the cases
(`wal`, `node-scan`, `csr-scan`, `indexes`, `pipeline`, graph-values queries). The 500-character body limit
of strict validation now bounds further merging: most remaining requirements are single dense behaviours.
Code- and test-side follow-ups (Javadoc of `BinderException`/`ParserException`, `ExpressionContracts`
wording, tests comparing exact native text, the `error-text` reader category) are in changes 002 and 003.

## Goals and order (2026-12-13)

The maintainer set three goals in order: geomean parity on popular benchmarks on a warm JVM (007), wins
outside join-heavy suites (006 scenario workloads, 009, 018), and a catalog of opt-in optimizations with
presets (012, 017). The order table was rearranged around them: measurement (005, 006) right after the
reset, parity (007, 008), decode wins (009), the public boundary (010, 011), the optimization shop (012,
017, 018), then storage providers, plugins and types. Ids stay; the table is the execution order.

Refined the same day: storage providers are decoupled together with the rules, as one plugin system. The shop
phase is 012 (rule SPI v2), 013 (storage provider SPI, native and in-memory as the first providers), 014, 015,
016 (function, aggregate/table-function and type SPIs), then 017 (catalog and presets); 018 and the new
storage formats (005-026, later 028) and spatial types (025) follow as shop entries.
