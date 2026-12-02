# Spec Delta

## MODIFIED Requirements

### Requirement: Database engine options
`Database` SHALL accept the keyword options `threads`, `codegen` and `optimizer_rules`. `threads` SHALL be a positive worker count, by default the engine default. `codegen` SHALL be one of `interpreted`, `eager`, `tiered`, `adaptive`, and `verify`, by default the engine's default mode (today `interpreted`), where `adaptive` compiles a query part in the background once it has run, and `verify` is eager compilation with scalar verification. `optimizer_rules` SHALL be a list of opt-in rule names to switch on, by default none. Invalid values SHALL fail with `LBJ-python-invalid-argument` before anything is opened.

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
