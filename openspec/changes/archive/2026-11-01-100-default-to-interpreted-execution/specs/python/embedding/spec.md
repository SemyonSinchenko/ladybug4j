# Spec Delta

## MODIFIED Requirements

### Requirement: Database engine options
`Database` SHALL accept the keyword options `threads` and `codegen`. `threads` SHALL be a positive worker count, by default the engine default. `codegen` SHALL be one of `interpreted`, `eager`, `tiered`, and `verify`, by default `interpreted`, where `verify` is eager compilation with scalar verification. Invalid values SHALL fail with `LBJ-python-invalid-argument` before anything is opened.

#### Scenario: Options reach the engine
- **WHEN** a database is opened with `threads=2` and `codegen="interpreted"`
- **THEN** its queries run with two workers and without compiled stages

#### Scenario: Default codegen mode
- **WHEN** a database is opened without the `codegen` option
- **THEN** its queries run without compiled stages, as with `codegen="interpreted"`

#### Scenario: Invalid codegen mode
- **WHEN** a database is opened with `codegen="fast"`
- **THEN** opening fails with `LBJ-python-invalid-argument` listing the accepted modes, and no session is opened
