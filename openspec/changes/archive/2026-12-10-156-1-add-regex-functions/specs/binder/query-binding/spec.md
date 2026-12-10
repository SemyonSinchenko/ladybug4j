## MODIFIED Requirements

### Requirement: Registry version pinning
Comparisons and `COUNT` SHALL register every native overload, with overloads over unsupported types marked `UNIMPLEMENTED`. A committed native function-name list SHALL separate natively known functions (`LBJ-function-unsupported-builtin`) from unknown ones (native catalog message). `FunctionRegistry.VERSION` SHALL be pinned together with a fingerprint of every descriptor, every rewrite function set, and the name list, so any registry change fails the build until the version changes. Verifying the name list MUST NOT need the `ladybug/` checkout.

#### Scenario: Known but unsupported function
- **WHEN** `MATCH (p:Person) RETURN levenshtein(p.firstName, "A")` is bound
- **THEN** it fails with `LBJ-function-unsupported-builtin`

#### Scenario: Unbumped change
- **WHEN** a descriptor or a rewrite function set changes without a version bump
- **THEN** `./gradlew check` fails
