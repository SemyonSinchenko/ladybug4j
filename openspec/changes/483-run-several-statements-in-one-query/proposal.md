# Proposal: Run several statements in one query

Status: draft stub, from change 459 (2026-12-31); not implemented; unplaced.

## Why

Native `v0.22.1` runs query text holding several statements (`RETURN 1; RETURN 2;`) one after
another and returns one result per statement (upstream #333; verified with the released `lbug`
CLI in change 459). Ladybug4j's parser already splits such input (parser/cypher "Statement
splitting and lexical handling"), but `Connection.prepare` and the client session take exactly one
statement. Change 459 made the rejection a stable unsupported feature, `LBJ-main-multi-statement`,
instead of `LBJ-client-internal`; the input still does not run.

## What Changes (candidate)

1. A way to prepare and run each statement of the input in order, and a result shape that carries
   one result per statement (Java API, client session handles, Python API, and the TUI, whose
   editor already splits statements on its own).
2. Native's semantics for a failing statement after earlier ones ran (native stops at the first
   failure and reports it), checked with the oracle.
3. Retiring `LBJ-main-multi-statement`.

## Open questions

- Whether the TUI's own splitting should give way to the engine's.
- How several results map onto one client result handle or a list of handles.

## Scope

main, client session, python. Medium.
