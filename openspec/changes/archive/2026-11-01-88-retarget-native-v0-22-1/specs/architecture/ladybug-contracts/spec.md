# Spec Delta

## MODIFIED Requirements

### Requirement: Native-shaped module structure
Every top-level native layer of Ladybug `v0.22.1` SHALL have a corresponding Gradle subproject and root Java package: `common`, `parser`, `binder`, `catalog`, `function`, `planner`, `optimizer`, `storage`, `transaction`, `expression`, `processor`, `graph`, `main`, and `tools`. The JVM-specific `codegen` execution backend SHALL exist as an additional subproject. Build/support projects SHALL be identified separately and MUST NOT be presented as native runtime layers.

#### Scenario: Every named layer has a Java counterpart
- **WHEN** the set of Gradle subprojects and root packages is listed
- **THEN** each named runtime layer plus `codegen` has exactly one subproject and root package
- **AND** `benchmark`, `spike`, and other build/support projects are explicitly classified rather than reported as runtime support

#### Scenario: Dependency direction follows the approved Java layering
- **WHEN** Gradle project dependencies and compiled cross-module references are checked against the complete allowed-edge table
- **THEN** every observed edge is explicitly allowed, every omitted edge is rejected, and no package cycle crosses runtime modules
- **AND** injected violations such as storage-format code depending on Arrow, parser depending on processor or codegen, or generated-code packages depending on storage internals fail the build

### Requirement: Architecture map
The repository SHALL contain an architecture map, committed at `docs/not-for-humans/architecture-map.md` and checked by an architecture test, that links every Java module and public contract to corresponding Ladybug `v0.22.1` implementation and `src/include` paths and documents every intentional Java difference. It is data verified against the support registry, not human documentation. The map SHALL include the `expression_evaluator` to `expression` mapping, the handling of native `c_api`, `extension`, `antlr4`, and `include`, and the JVM/project-specific `codegen`, `tools`, `benchmark`, and `spike` areas.

#### Scenario: Map covers every module and public contract
- **WHEN** the architecture map is checked against Gradle projects and the support registry
- **THEN** every project is classified and every public contract identifier has exactly one map entry naming its native counterpart or documenting that it is JVM-specific

### Requirement: Stable identifiers and native numeric encodings
Internal identifiers, enums, and type descriptors SHALL use stable explicit names or codes independent of Java enum ordinals and Arrow type ordinals. Native logical and physical type codes SHALL live in the contract type tables. Every other native numeric encoding SHALL live in a dedicated compatibility package. Every encoding introduced in either place SHALL be covered by a fixture or property test. Unknown native encodings MUST NOT be guessed.

#### Scenario: Ordinal-independent identity
- **WHEN** Java enum declaration order changes or an Arrow ordinal shifts
- **THEN** no internal identifier, serialized metadata value, diagnostic value, or native encoding changes

#### Scenario: Encoding round trip
- **WHEN** a compatibility-package or contract-table encoding is applied to and reversed from its documented native representation
- **THEN** the round trip matches the recorded `v0.22.1` fixture exactly
