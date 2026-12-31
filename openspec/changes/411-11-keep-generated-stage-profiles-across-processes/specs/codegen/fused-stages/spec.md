## ADDED Requirements

### Requirement: Stage profiles across processes
In adaptive mode a database with a work directory and stage profiles switched on (off by default, and only with a work directory) SHALL keep a stage profile under the directory's `stage-profiles/<scope>/profile`: per stage key, the SHA-256 digest of its canonical text, its interpreted time, how often a morsel ended with each path preferred, and its last-use day. The scope SHALL be named by the emitter versions, the kernel-body fingerprint, the JDK feature release, the CPU architecture and whether the Vector API is present; another scope's profile SHALL NOT be read, and at most 8 scopes SHALL be kept. The profile SHALL be read when the database opens: a key's demand starts at its recorded interpreted time, halved per day since its last use, so a key that reached the compile budget in an earlier process requests its compilation at the first flush of its first execution, and its path choice starts preferring the path its earlier morsels preferred more often. It SHALL be written at close and at most once a minute from a compile thread, never from a query worker, by merging with the file on disk (the larger time and the added wins per key, the 4,096 most recently used keys), writing a temporary file and renaming it over the profile. A file with a wrong magic, version, count, size, duplicate key or checksum SHALL be ignored whole; a write failure SHALL turn writing off for the database. The profile SHALL hold no literal, parameter value, table or property name, and SHALL change only when a stage compiles and which path runs first, never a result. Without a work directory, or with stage profiles off, nothing SHALL be read or written.

#### Scenario: Stage profiles are opt-in
- **WHEN** a database with stage profiles on leaves a profile, and a database over the same work directory with stage profiles off runs the same statement under a budget the profile would reach at its first execution, and another over a fresh work directory with stage profiles off runs it
- **THEN** the profile-off databases do not request the compilation at the first execution, leave the existing profile unchanged and write none, and asking for stage profiles without a work directory fails

#### Scenario: A profile from an earlier process
- **WHEN** a database with a work directory runs a statement three times under a budget it never reaches and closes, and a second database over the same work directory runs it once under a budget of two of those executions' measured time
- **THEN** the first leaves one valid profile, the second's first execution requests the compilation, the same first execution over a fresh work directory does not, and every result equals the interpreted result

#### Scenario: Invalid profiles and foreign scopes
- **WHEN** the profile is truncated at every length, has any one bit flipped, carries another version, more than 4,096 records or a duplicate key, or lies under another scope
- **THEN** it is ignored and, for the profile of this scope, counted as rejected, and the next write replaces it with a valid profile

#### Scenario: Concurrent writers
- **WHEN** two stores over one work directory write in a loop while readers open it
- **THEN** every reader finds a valid profile and no temporary file is left

#### Scenario: Merge and decay
- **WHEN** two stores write the same key, with times 300 and 200 and wins 2 and 3, and the profile is read a day after a key's last use
- **THEN** the key keeps time 300 and 5 wins, and a key written with time 800 three days earlier carries 100

### Requirement: Shipped stage seed
The `codegen` module SHALL ship a stage seed: the sorted lowercase hex SHA-256 digests of the stage keys that a committed training workload (every LDBC benchmark query and LDBC shape, the shapes with their SF0.1 parameters) prepares in adaptive mode over the committed benchmark-small fixture database, as a text resource with comment lines. It SHALL be regenerated only by `make stage-seed`, and a test SHALL fail when the committed seed differs from what the workload prepares on the build. With the seed on (a measurement option, off by default until its gate decides), a key the seed holds and the profile does not SHALL start at the compile budget, so it requests its compilation at its first flush. A malformed, unsorted or oversized seed is a build defect and SHALL fail loading.

#### Scenario: The committed seed matches the workload
- **WHEN** the training workload is prepared on the build
- **THEN** its sorted digests equal the committed seed

#### Scenario: A seeded key at its first execution
- **WHEN** a database runs each LDBC benchmark query once under a budget none reaches, with the seed on and with it off
- **THEN** with the seed some execution requests a compilation, and without it none does
