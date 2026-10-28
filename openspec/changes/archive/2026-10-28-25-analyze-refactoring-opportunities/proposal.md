# Proposal

Depends on: archived stages 01–21.

## Why

The codebase grew stage by stage under a hypothesis-test plan to about 75K main LOC,
70K test LOC, and 387 support-matrix entries. Before read-path parity work multiplies
that size, we need a measured view of where complexity buys correctness or
performance and where it is ceremony. We also need an inventory of the cross-cutting
facts that changes 28–30 move into a human-owned contract surface.

## What Changes

This is an analysis only. There are no production code changes. The output is
`report.md` in this change directory, and it is archived with the change. It never
goes under `docs/`.

- **Inventory per module and package:**
  - LOC;
  - public vs package-private types;
  - interfaces with exactly one implementation;
  - classes over 600 LOC, with a responsibility breakdown;
  - fan-in and fan-out;
  - dead code and placeholders that no change references;
  - test location vs tested module.
- **Hypotheses to confirm or reject with evidence:**
  - registry/contract ceremony (`StorageContracts`, support-registry code vs data);
  - oversized classes (`ValueVector`, `Column`, `PhysicalMapper`, `LogicalOperator`,
    `CodegenTemplates`, `RelTableScanState`, `CatalogReader`);
  - near-empty modules (`graph`, `transaction`);
  - optimizer and binder tests living in `main`;
  - `Optional`/`StringBuilder`/`synchronized` sites, all to be confirmed off hot paths;
  - exactly one scalar semantic oracle.
- **Exhaustiveness audit:**
  - classify each `default` branch in main code (about 157) and each if/else chain
    over enums or sealed types as open-domain (legitimate) or hiding exhaustiveness;
  - check whether Error Prone (`MissingCasesInEnumSwitch`,
    `UnnecessaryDefaultInEnumSwitch`) runs cleanly on JDK 25 with the pinned Gradle.
- **Contract-surface inventory:** every type table, native constant, padding and
  alignment rule, codec ID, index kind and support-status decision, with where each
  lives and who reads it.
- **Two-part output:**
  - a **human part**: the proposed `Types`, `NativeFormat` and `Limits` tables;
  - an **agent part**: ranked, behavior-preserving refactoring changes, each with
    scope, modules, risk and estimated diff size.

  The maintainer inserts the accepted refactorings into the order table in
  `openspec/README.md`.

## Non-goals

Rewriting code; changing public API; reformatting.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
None.

## Impact

Analysis only. It feeds changes 28–30 and any refactoring changes the maintainer
inserts.
