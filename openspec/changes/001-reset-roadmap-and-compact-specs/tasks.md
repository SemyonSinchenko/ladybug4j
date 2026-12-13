# Tasks

## 1. Audit
- [x] 1.1 Classify every main-spec requirement (three groups)
- [x] 1.2 Mine the archive for decisions, rejected ideas, narrow measurements and lost follow-ups
- [x] 1.3 Mine maintainer messages, agent replies and scratch notes
- [x] 1.4 Audit tests and fixtures; measure the deployable footprint; evaluate Hardwood for change 019

## 2. Rules and roadmap
- [x] 2.1 Update `AGENTS.md` (purpose, SPI rule, extension type, format profiles, four learned rules, history)
- [x] 2.2 Rewrite `openspec/README.md` (thesis with current evidence, order table 001, 002, 003, 004, 010, 019, 020, 021, 022, 014, 015, 012, 016, 023, 025, 005, 018, 009, 026, 027, 008, 028, 029, 006, 007, deferred 029)
- [x] 2.3 Remove drafts 143, 155, 159, 200-204; write stubs 002, 003, 004, 010, 019, 020, 021, 022, 014, 015, 012, 016, 023, 025, 005, 018, 009, 026, 027, 008, 028, 029, 006, 007; update 018, 008 and 029
- [x] 2.4 Place every revisit candidate into a stub

## 3. Specs
- [x] 3.1 Rewrite the main specs into the new capability layout; every old requirement mapped once
- [x] 3.2 Resolve stale placeholder lists and contradictions against the code
- [x] 3.3 Fix references between capabilities; remap retired capability names in comments and provenance
- [x] 3.4 `openspec validate --specs --strict` passes for all 48 capabilities
- [x] 3.5 Round 2: native error text unbound, x87 AVG relaxed, discovery allowed; 880 requirements

## 4. History and provenance
- [x] 4.1 Write `openspec/history/` (index, decisions, measurements)
- [x] 4.2 Point `TypesTest` and `NativeFormatTest` at the index; update the `common` test inputs
- [x] 4.3 Commit the v47-to-v49 source audit and the native defect table to provenance
- [x] 4.4 Remove `openspec/changes/archive/`

## 5. Gates
- [x] 5.1 `checkFormat`
- [x] 5.2 `check --continue` (2026-12-12, container, 14m52s): all suites pass except the known `checkDatasetManifest` LSQB pin (red since ~125, owner 002) and two load-sensitive tests that pass alone with `--rerun` (`OperatorStageTest` worker-count 4 case, `SpillAllocationTest`, listed for 002)
- [ ] 5.3 Maintainer review; commit from the host (the container cannot write `.git`)
