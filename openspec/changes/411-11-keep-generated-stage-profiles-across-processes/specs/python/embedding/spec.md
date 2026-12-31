## MODIFIED Requirements

### Requirement: Database engine options
`Database` SHALL accept the keyword options `threads`, `codegen`, `optimizer_rules`, `disabled_optimizer_rules`, `work_dir`, and `max_spill`. `threads` SHALL be a positive worker count (default: the engine's). `codegen` SHALL be one of `interpreted` and `adaptive`, default the engine's mode (`adaptive`). `optimizer_rules` SHALL be a list of built-in rule names to switch on, by default none, and `disabled_optimizer_rules` a list of built-in rule names to switch off, by default none, which keeps `WeightedRecursiveWalks`, `TopKBoundaryFlatten`, `MaskedClosingBuilds`, `UnrollShortWalks` and `CorrelatedKeyMasks` on; a name in both lists is invalid. Invalid values SHALL fail with `LBJ-python-invalid-argument` before anything is opened.

#### Scenario: Options reach the engine
- **WHEN** databases are opened with `threads=2` and `codegen="interpreted"`, without `codegen`, and with `codegen="adaptive"`
- **THEN** the first runs queries with two workers and without compiled stages, and the second and third in adaptive mode, compiling a query part in the background once it has run long enough

#### Scenario: Invalid modes and rules
- **WHEN** a database is opened with `codegen="fast"`, with `codegen="eager"`, with `optimizer_rules=["TimeRespectingOrderedSteps"]`, and with `optimizer_rules=["NoSuchRule"]`
- **THEN** the third opens with that rule on; the others fail with `LBJ-python-invalid-argument` listing the accepted modes or opt-in rules, and no session is opened

#### Scenario: A rule on by default switches off
- **WHEN** a database over the bulk fixture is opened with default options and another with `disabled_optimizer_rules=["WeightedRecursiveWalks"]`, and each explains and runs a count over a variable-length `knows` pattern
- **THEN** only the first explain shows `weighted-walks`, both counts are equal, and a name in both lists, an unknown name or a repeated name opens nothing

## REMOVED Requirements

### Requirement: Database spill options
**Reason**: the spill directory became the work directory, which can also keep stage profiles.
**Migration**: "Database work directory options" (`work_dir`).

## ADDED Requirements

### Requirement: Database work directory options
`work_dir` SHALL be a path, by default none, that turns spilling on under its `spill` subdirectory, with stage profiles off; `max_spill` SHALL be a non-negative byte count or a size text as for the CLI's `--max-spill`, by default no quota, and SHALL be given only with `work_dir`. Invalid values SHALL fail with `LBJ-python-invalid-argument` before anything is opened. What the engine does with the directory and quota is defined by `common/memory` and `common/spill`.

#### Scenario: Work directory options
- **WHEN** a database is opened with `work_dir` naming a writable directory and `max_spill="1G"`, another with `max_spill="1G"` and no `work_dir`, and another with `work_dir` naming a regular file
- **THEN** the first opens with spilling on under the directory's `spill` subdirectory and a quota of 1,073,741,824 bytes, and the other two fail with `LBJ-python-invalid-argument` naming the option, and no session is opened
