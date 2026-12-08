## MODIFIED Requirements

### Requirement: Database engine options
`Database` SHALL accept the keyword options `threads`, `codegen`, `optimizer_rules`, `spill_dir` and `max_spill`. `threads` SHALL be a positive worker count, by default the engine default. `codegen` SHALL be one of `interpreted`, `eager`, `tiered`, `adaptive`, and `verify`, by default the engine's default mode (today `interpreted`), where `adaptive` compiles a query part in the background once it has run, and `verify` is eager compilation with scalar verification. `optimizer_rules` SHALL be a list of opt-in rule names to switch on, by default none. `spill_dir` SHALL be a path, by default none, that turns spilling on; `max_spill` SHALL be a non-negative byte count or a size text as for `--max-spill`, by default no quota, and SHALL be given only with `spill_dir`. Invalid values SHALL fail with `LBJ-python-invalid-argument` before anything is opened.

#### Scenario: Options reach the engine
- **WHEN** a database is opened with `threads=2` and `codegen="interpreted"`
- **THEN** its queries run with two workers and without compiled stages

#### Scenario: Default codegen mode
- **WHEN** a database is opened without the `codegen` option
- **THEN** its queries run in the engine's default mode, today without compiled stages, as with `codegen="interpreted"`

#### Scenario: Adaptive codegen mode
- **WHEN** a database is opened with `codegen="adaptive"`
- **THEN** opening succeeds and its queries run in the engine's adaptive mode

#### Scenario: Invalid codegen mode
- **WHEN** a database is opened with `codegen="fast"`
- **THEN** opening fails with `LBJ-python-invalid-argument` listing the accepted modes, and no session is opened

#### Scenario: Opt-in optimizer rules
- **WHEN** a database is opened with `optimizer_rules=["TimeRespectingOrderedSteps"]`, and another with `optimizer_rules=["NoSuchRule"]`
- **THEN** the first opens with that rule switched on, and the second fails with `LBJ-python-invalid-argument` listing the opt-in rules, and no session is opened

#### Scenario: Spill options
- **WHEN** a database is opened with `spill_dir` naming a writable directory and `max_spill="1G"`, another with `max_spill="1G"` and no `spill_dir`, and another with `spill_dir` naming a regular file
- **THEN** the first opens with spilling on and a quota of 1,073,741,824 bytes, and the other two fail with `LBJ-python-invalid-argument` naming the option, and no session is opened
