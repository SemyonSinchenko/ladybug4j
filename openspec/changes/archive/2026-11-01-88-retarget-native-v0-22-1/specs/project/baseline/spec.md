# Spec Delta

## MODIFIED Requirements

### Requirement: Copied grammar provenance
Grammar inputs derived from Ladybug tag `v0.22.1` SHALL be copied into the
repository rather than linked as a submodule. A provenance record SHALL state
the upstream URL, tag, source paths, checksums, generated-versus-source status,
and every Java-target modification. The Java build MUST NOT require the
`ladybug/` checkout.

#### Scenario: Grammar provenance is complete
- **WHEN** the provenance record for copied grammar files is checked
- **THEN** every copied grammar file has a recorded upstream path and checksum, and every local modification is listed

#### Scenario: Grammar provenance names the pinned tag
- **WHEN** the provenance record is compared with `scripts/antlr4/Cypher.g4` at tag `v0.22.1`
- **THEN** it records tag `v0.22.1`, its commit, and the upstream checksum, and the copied grammar matches that upstream file except for the listed local modifications

### Requirement: Native fixture tooling
The repository SHALL provide tooling that obtains or builds the exact Ladybug
tag `v0.22.1`, verifies the tag and reported version, creates clean
checkpointed databases and WAL fixtures, and records compiler, ABI, page,
vector, and storage metadata. Produced native binaries are test/oracle tools
only and MUST NOT become Java runtime dependencies.

#### Scenario: Fixture database identity is verified
- **WHEN** the fixture tooling builds or obtains the native database generator
- **THEN** it verifies the checkout is exactly tag `v0.22.1` and fails otherwise

#### Scenario: Fixtures are reproducible
- **WHEN** the fixture tooling runs twice from the same inputs on the same platform
- **THEN** it produces identical schema and oracle-visible content, records all generator metadata, and checksum-pins every committed database and WAL artifact
- **AND** it records the expected raw-byte difference caused by the random database UUID written by Ladybug `v0.22.1` rather than claiming byte-identical generation
