# Spec Delta

## MODIFIED Requirements

### Requirement: Attributed pinned grammar
The parser SHALL be generated only from the committed grammar derived from Ladybug `v0.22.1` `scripts/antlr4/Cypher.g4`, with recorded upstream URL, tag, commit, blob, and checksums, the Ladybug MIT and openCypher Apache-2.0 notices, and a modification log naming every Java-target change. The build MUST NOT read the `ladybug/` checkout.

#### Scenario: Provenance matches committed grammar
- **WHEN** the repository verification gates run
- **THEN** the committed grammar checksum equals the provenance manifest and every listed modification has a recorded reason

#### Scenario: Unlogged grammar edit is rejected
- **WHEN** the committed grammar bytes change without a matching manifest checksum and modification entry
- **THEN** provenance verification fails before any parser test runs

#### Scenario: Notices are shipped
- **WHEN** the distribution is assembled
- **THEN** it contains the Ladybug MIT notice, the openCypher Apache-2.0 notice, and the grammar provenance manifest

### Requirement: Recognized syntax matches the pinned grammar
Java-target adaptations SHALL change only target-language declarations and actions; the set of accepted and rejected inputs MUST equal that of the pinned native parser. Generated parser sources MUST be reproducible build outputs and MUST NOT be hand-edited or committed.

#### Scenario: Acceptance agrees with the native oracle
- **WHEN** every statement of the committed syntax corpus is parsed
- **THEN** each one is accepted or rejected by the Java parser exactly as recorded from the released `v0.22.1` native library given the exact, unpreprocessed input

#### Scenario: Regeneration is reproducible
- **WHEN** the parser sources are generated twice from the same grammar and toolchain
- **THEN** the generated sources are byte-identical

### Requirement: Native syntax diagnostics
Syntax errors SHALL fail the whole input with a deterministic parser diagnostic carrying the native message text, line, and offset: the native custom messages for `RETURN` not at end, `!=`, empty tokens, and non-binary comparisons, the native no-viable-alternative message, and ANTLR's default messages otherwise. No partial statement list MUST be returned.

#### Scenario: Uninvoked native hooks
- **WHEN** the parser subclass is built
- **THEN** all six native `notify*` hooks carry their native messages, even though the `v0.22.1` grammar invokes only the `RETURN`-not-at-end, `!=`, empty-token, and non-binary-comparison hooks

#### Scenario: Missing RETURN
- **WHEN** `MATCH (a:Person)` is parsed
- **THEN** parsing fails with the native "Invalid input <MATCH (a:Person)>: expected rule oC_SingleQuery" message and location recorded from the `v0.22.1` oracle

#### Scenario: Invalid not-equal operator
- **WHEN** `MATCH (a) WHERE a.x != 1 RETURN a` is parsed
- **THEN** parsing fails with the native `!=` message at the operator

#### Scenario: Error in a later statement
- **WHEN** a valid statement is followed by `;` and a malformed statement
- **THEN** parsing fails for the whole input and no statement is returned

#### Scenario: Messages agree with the oracle
- **WHEN** each committed syntax-error corpus entry is parsed
- **THEN** the message, line, and offset equal those recorded from the `v0.22.1` oracle

### Requirement: Native raw names and aliases
Every parsed expression SHALL carry the raw name the native transformer derives for it, and every projection item MUST carry its explicit alias when present. Raw names MUST be derived from the native `v0.22.1` transformer rules, not reconstructed from normalized text. A negated numeric literal SHALL keep its sign in its raw name.

#### Scenario: Unaliased projection raw names
- **WHEN** benchmark query 1 is parsed
- **THEN** the projection items have raw names `p.firstName` and `p.lastName` and no aliases

#### Scenario: Aliased aggregate comparison
- **WHEN** benchmark query 21 is parsed
- **THEN** the single projection item has alias `liked` and the raw name the native rules produce for `COUNT(p.ID) > 0`

#### Scenario: Negative literal raw name
- **WHEN** `RETURN -5` is parsed
- **THEN** the literal's raw name is `-5`, as native `v0.22.1` derives it
