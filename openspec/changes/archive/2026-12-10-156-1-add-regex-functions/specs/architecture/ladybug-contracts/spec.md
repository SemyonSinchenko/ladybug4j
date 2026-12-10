## MODIFIED Requirements

### Requirement: Native-shaped module structure
Every top-level native layer of Ladybug `v0.22.1` SHALL have a corresponding Gradle subproject and root Java package: `common`, `parser`, `binder`, `catalog`, `function`, `planner`, `optimizer`, `storage`, `transaction`, `expression`, `processor`, `graph`, `main`, and `tools`. The JVM-specific `codegen` execution backend SHALL exist as an additional subproject. The vendored third-party regex engine SHALL exist as the additional subproject `re2j` with the root package `io.github.semyonsinchenko.ladybug4j.re2j`; it SHALL be classified as vendored third-party code, carry its upstream license and a provenance record naming the upstream release, the checksum of its source archive and every local change, and stay outside the formatting gate and the architecture scans of hand-written sources. Build/support projects SHALL be identified separately and MUST NOT be presented as native runtime layers.

#### Scenario: Every named layer has a Java counterpart
- **WHEN** the set of Gradle subprojects and root packages is listed
- **THEN** each named runtime layer plus `codegen` has exactly one subproject and root package
- **AND** `benchmark`, `spike`, and other build/support projects are explicitly classified rather than reported as runtime support

#### Scenario: Dependency direction follows the approved Java layering
- **WHEN** Gradle project dependencies and compiled cross-module references are checked against the complete allowed-edge table
- **THEN** every observed edge is explicitly allowed, every omitted edge is rejected, and no package cycle crosses runtime modules
- **AND** injected violations such as storage-format code depending on Arrow, parser depending on processor or codegen, or generated-code packages depending on storage internals fail the build

#### Scenario: Vendored module is classified
- **WHEN** the architecture map and the dependency-edge table are checked
- **THEN** `re2j` is classified once as vendored third-party code, and its provenance record names upstream RE2/J 1.9

### Requirement: Module dependency invariants
The default-deny dependency-edge table SHALL preserve these invariants: `common` depends on no module; `re2j` depends on no module, and `function` is the only module that depends on `re2j`; `codegen` depends only on `common`, `function`, `expression`, and `processor`, and `processor` MUST NOT depend on `codegen`; `expression` depends only on `common` and `function`; `main` is the only module that may depend on `tools` and `codegen`; `tools` MUST NOT depend on `main`; `planner` MUST NOT depend on `storage`; runtime modules MUST NOT depend on `benchmark` or `spike`.

#### Scenario: Forbidden edge
- **WHEN** a compiled reference from `processor` to `codegen`, from `tools` to `main`, or from `planner` to `storage` is injected
- **THEN** the dependency check fails
