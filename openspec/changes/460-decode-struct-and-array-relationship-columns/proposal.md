# Proposal: Decode STRUCT and ARRAY relationship columns

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

Relationship columns that ladybug4j cannot decode (deterministic unsupported error, found while
checking upstream #1841 and #1637):

- `STRUCT(a INT64, b STRING)` relationship properties;
- fixed-size `DOUBLE[300]` relationship properties.

The upstream defects behind them (STRUCT values through INTERSECT, Arrow export of large arrays) can
be re-checked only once these decode.

## What Changes (candidate)

1. Verify both layouts at the tag and decode them in relationship scans (node tables already decode
   them, to be confirmed).
2. Native-v49 fixtures; re-run the two upstream cases.

## Scope

storage (rel column decoders), fixtures/native-v49.
