# Proposal

Depends on: 014-add-public-api-and-jpms-modules.

Status: draft stub from change 014 (2026-12-25), which implemented the export test of its design D7 but deferred the registry compaction.

## Why

The 16 `*ContractsTest` classes and `common.support.ContractCoverage` require one support entry per public top-level type of the scanned packages. Under JPMS (change 014) the public surface is what the module descriptors export unqualified: only `io.github.semyonsinchenko.ladybug4j.api` today, checked by `ModuleExportsTest`. The coverage rule now forces entries, or exclusions, for helpers that became public only to cross a package boundary inside a module: change 014 excluded `main.client.OpenOptions` and `main.client.ClientErrors` from `MainContractsTest`, and the processor split listed 46 widened types in `ProcessorContractsTest`.

Removing entries changes `support-matrix.json`, the authoritative list of capability claims, so it needs its own decision: which entries are capability claims (operators, functions, formats, placeholders with diagnostics) and which only mirrored classes for the scan.

## What Changes

- Classify every support entry as a capability claim or a class mirror; remove the mirrors.
- Replace the 16 coverage tests by one rule: every exported public type has an entry, and every capability claim names its diagnostic and its tests.
- Regenerate `support-matrix.json`; record the removed entries in the change's design.

## Non-goals

- Changing any capability level or diagnostic identifier that stays.
