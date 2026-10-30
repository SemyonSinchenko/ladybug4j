# Spec Delta

## MODIFIED Requirements

### Requirement: Pinned and locked dependencies
Every build, test, generated-stage, Python-harness, and Python-package dependency SHALL be
pinned to an exact recorded version and locked so repeated resolutions produce
identical artifacts. Builds MUST NOT resolve dynamic versions. At least the
following MUST be pinned: Apache Arrow Java 19.0.0, Janino 3.1.12, ANTLR
4.13.2, test dependencies, Python harness dependencies, and the Python package's
runtime, optional, build, and test dependencies with the hash of every distribution. After dependencies
have been resolved once, builds SHALL run offline.

#### Scenario: Offline rebuild after one resolution
- **WHEN** dependencies have been resolved once and a rebuild runs with network access disabled
- **THEN** the build succeeds from the local dependency cache without fetching anything

#### Scenario: Dynamic versions rejected
- **WHEN** any build or harness configuration declares a dynamic (range, latest, or floating) dependency version
- **THEN** the build fails with a diagnostic naming the offending declaration

#### Scenario: Python lockfile without hashes rejected
- **WHEN** a Python package lockfile entry lacks an exact version or a distribution hash
- **THEN** `check` fails naming the entry

## ADDED Requirements

### Requirement: Python package standard commands
The build SHALL provide one standard command that vendors the distributable jar into the Python package, one that builds the package wheel, and one that runs the package's pytest suite in an environment installed from the lockfiles against the JDK 25 toolchain. `check` SHALL depend on the pytest command. When no CPython 3.11 or newer is available, the pytest command SHALL be skipped with a message naming what is missing, and `check` SHALL NOT fail for that reason.

#### Scenario: Pytest runs in check
- **WHEN** `check` runs on a host with CPython 3.11 or newer
- **THEN** the jar is vendored, the pytest suite runs, and a failing pytest test fails `check`

#### Scenario: Python absent
- **WHEN** `check` runs on a host without a CPython 3.11 or newer interpreter
- **THEN** the pytest command is skipped with a message naming the missing interpreter and how to provide one, and every other check runs

#### Scenario: Wheel contains the jar of the tree
- **WHEN** the wheel command runs
- **THEN** it vendors the jar built from the same tree first and produces a wheel containing it

### Requirement: Python tests are bounded and hermetic
The pytest suite SHALL run under a per-test timeout and an overall timeout of its Gradle task. It SHALL use only committed fixtures, MUST NOT start `lbug_cli` or load `liblbug`, and MAY start a child process only through one sanctioned helper that runs the current Python interpreter under a bounded wait that kills a child that does not end in time.

#### Scenario: Hanging test
- **WHEN** a pytest test exceeds its per-test timeout
- **THEN** the test fails with a timeout diagnostic naming it, and the suite continues or ends within the task's overall timeout

#### Scenario: Forbidden process
- **WHEN** a pytest test starts any process other than through the sanctioned helper, or loads `liblbug`
- **THEN** the suite's guard fails that test naming the attempted command or library
