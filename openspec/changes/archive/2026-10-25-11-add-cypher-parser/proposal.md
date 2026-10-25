# Proposal

## Why

Ladybug4j should retain Ladybug’s parser/AST boundary rather than recognize benchmark queries by string. Copying and adapting the tagged grammar allows eventual language growth while the first transformer implements only syntax needed by the full workload.

## What Changes

- Consume and verify the stage-01 vendored Ladybug `v0.21.1` grammar inputs and provenance. Place the reviewed Java-target adaptations in the parser module while preserving per-file source URL/tag/checksum, Ladybug MIT notice, upstream openCypher Apache-2.0 notice, and a modification log.
- Adapt C++-target declarations/actions to ANTLR 4.13.2 Java without changing recognized syntax accidentally. Keep generated Java sources reproducible and excluded from hand edits.
- Mirror native parser concepts: statements, regular query, query parts, reading clauses, graph patterns, node/relationship patterns, expressions, function invocations, projection/order/limit, AST transformer, visitor, and source positions.
- Transform the full benchmark syntax: multiple comma-separated connected patterns, labels/types/directions, shared variables, inline property maps, property access, aliases, literals, `DATE`, `AND`, comparison, `CONTAINS`, `IS NOT NULL`, `COUNT`, `DISTINCT`, `ORDER BY DESC`, and `LIMIT`.
- Parse the broader copied grammar where generated rules permit, but transform unsupported statements/expressions into explicit source-located unsupported diagnostics. Never reinterpret a write as read-only or ignore a clause.
- Support semicolon-terminated shell statements, comments, whitespace, escaped identifiers/strings, and multiple statements according to tagged native behavior.
- Preserve original query text only for diagnostics; later generated Java receives typed IR and constant slots, never source text.
- Add grammar provenance tests, reproducible generation check, all 30 benchmark parses, precedence/error/source-span goldens, and a corpus of valid-but-placeholder Ladybug statements.

Acceptance requires every benchmark query to produce a stable native-shaped AST and unsupported grammar paths to fail with exact source spans and feature identifiers.

## Capabilities

### New Capabilities
- `parser/cypher`: Attributed Ladybug-derived ANTLR grammar, native-shaped AST, and source-located transformation for benchmark syntax plus safe placeholders.

### Modified Capabilities
None.

## Impact

Adds vendored grammar, ANTLR generation, parser AST, diagnostics, and third-party notices. It feeds binder/planner without depending on execution or storage implementation.
