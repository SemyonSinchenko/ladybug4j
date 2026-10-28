# Spec Delta

## MODIFIED Requirements

### Requirement: Standard commands
The repository SHALL document and provide standard commands for: build,
unit/integration tests, formatting, committed-fixture verification, opt-in
native-oracle runs, launcher distribution, JMH microbenchmarks, and single-query
profiling. Changes that add an activity (for example the Python package) add its
standard command. Later changes and CI MUST use these commands rather than ad-hoc
scripts. No command run by `check` SHALL invoke a native binary.

#### Scenario: Standard commands exist and are documented
- **WHEN** a contributor follows the repository documentation
- **THEN** each listed activity has exactly one standard command that runs successfully

#### Scenario: Measurement commands are the documented ones
- **WHEN** a contributor looks up how to run microbenchmarks or profile one query
- **THEN** the documentation names `./gradlew jmh -Ppreset=<preset>` and `./gradlew :benchmark:profileQuery` as the only standard measurement commands, and no per-module or ad-hoc benchmark command is documented beside them

#### Scenario: Measurement is not part of check
- **WHEN** the task graph of `check`, `build`, `test`, or `integrationTest` is computed
- **THEN** it compiles every JMH source set but runs no JMH benchmark and no query profile
