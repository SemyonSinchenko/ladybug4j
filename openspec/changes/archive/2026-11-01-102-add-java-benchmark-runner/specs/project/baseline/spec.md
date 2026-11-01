# Spec Delta

## MODIFIED Requirements

### Requirement: No native process or foreign library from check tests
No code compiled into a Gradle subproject's main or test output SHALL start an
operating-system process or load a native library outside the running JDK, with two
exceptions. First, a single sanctioned test helper MAY start a child of the running JDK's own
`java` executable, with the published required JVM options and the test class path,
under a bounded wait that kills a child that does not end in time. It SHALL serve only
scenarios that need a fresh JVM. Second, the benchmark runner's worker launcher MAY start a
child of the running JDK's own `java` executable, optionally restricted to a CPU list by
`taskset -c <list>`, under a bounded wait that stops a child that does not end in time, and
its pinning probe MAY run `taskset -c <list> true` under a bounded wait. Neither exception
SHALL ever start a native oracle such as `lbug_cli`. A build check run by `check` SHALL scan
the compiled classes and fail on any other such call site.

#### Scenario: Process start is rejected
- **WHEN** a main or test class other than the sanctioned child-JVM helper, the benchmark worker launcher, and the benchmark pinning probe contains a call that starts a process (`ProcessBuilder` start, `Runtime.exec`)
- **THEN** `check` fails and names the class, method, and forbidden call

#### Scenario: Sanctioned child JVM is allowed
- **WHEN** a test needs a fresh JVM, such as one that exits with live exports or one that never loaded a JNI library, and starts it through the sanctioned helper
- **THEN** the scan reports no hit for the helper, the child runs the running JDK's `java`, and a child that does not end within its timeout is killed and fails the test

#### Scenario: Benchmark worker launcher starts only the running JDK
- **WHEN** the benchmark worker launcher is given a command whose program, after an optional `taskset -c <list>` prefix, is not the running JDK's `java`
- **THEN** it refuses before starting any process, and the scan reports no hit for the launcher or the pinning probe

#### Scenario: Foreign library load is rejected
- **WHEN** a main or test class contains a call that loads a native library by name or path (`System.load`, `System.loadLibrary`, the `Runtime` equivalents, `SymbolLookup.libraryLookup`)
- **THEN** `check` fails and names the class, method, and forbidden call

#### Scenario: Clean tree passes
- **WHEN** `check` runs on the committed tree
- **THEN** the scan covers every subproject's main and test classes, reports how many classes it scanned, and finds no forbidden call site outside the sanctioned helper, the benchmark worker launcher, and the benchmark pinning probe
