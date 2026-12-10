# Design

## Context

`BLOB`, `UUID` and `JSON` are `TypeSupport.CATALOG` rows of the contract table: a
catalog may declare them, but a query that reads one fails with
`LBJ-binder-unsupported-types`, and the column decoder rejects them
(`Column.pairing`, `noDecodableBody`). The maintainer approved the contract table edits
of this change on 2026-12-10.

Native facts at `v0.22.1` (source references are in the fixture manifest of
`special-types-db`):

- `BLOB` (logical 51) is physical `STRING`; `blob_t` wraps `string_t`. Values compare
  as unsigned bytes, shorter first on a common prefix, and hash as strings. Its text
  form prints bytes 32 to 126 except `\`, `'` and `"` as themselves and every other byte
  as `\xHH` (upper-case hex). `BLOB(s)`, `TO_BLOB(s)` and `CAST(s AS BLOB)` parse
  `\xHH` escapes and refuse unescaped non-ASCII bytes. `OCTET_LENGTH`, `ENCODE` and
  `DECODE` are the core functions. Implicit casts from `BLOB` are undefined. Arrow
  exports it as binary (`z`).
- `UUID` (logical 59) is physical `INT128`, stored with the most significant bit
  flipped so that signed 128-bit order equals the order of the text form. Its text form
  is lower-case 8-4-4-4-12. `UUID(s)`, `TO_UUID(s)` and `CAST(s AS UUID)` accept
  braces, hyphens anywhere and either case, exactly 32 hex digits; others fail with
  `Conversion exception: Invalid UUID: <s>`. `UUID` casts implicitly to `STRING`, and a
  `STRING` casts implicitly to `UUID`. `GEN_RANDOM_UUID()` is the only function. Arrow
  exports it as fixed-size binary 16 with the `arrow.uuid` extension, bytes
  big-endian and unflipped.
- `JSON` (logical 60) is a core type with its own physical code 21, stored exactly as
  `STRING`, compared and hashed as bytes. Core has only casts: `STRING` to `JSON`
  without validation, `JSON` to anything as from `STRING`, anything to `JSON` as its
  string rendering. Its functions live in the JSON extension. Native refuses to export
  it to Arrow (`JSON cannot be exported to arrow.`). It cannot be a primary key.

## Goals / Non-Goals

Goals: the three types readable from storage, top level and nested, bound, compared,
grouped, ordered, cast, passed as parameters, spilled and exported, with native values
and messages.

Non-goals: writes; the JSON extension's functions (they keep native's extension
message or `LBJ-function-unsupported-builtin`); `GEN_RANDOM_UUID` (non-deterministic,
see D6).

## Decisions

### D1. Physical paths

`BLOB` and `JSON` decode, lay out, compare, hash, encode as keys and spill through the
`STRING` paths; `UUID` through the `INT128` paths. Physical `JSON` is handled as
`STRING` wherever a physical type selects a path (vector layout, key type, kernel
lookup, column pairing). No second implementation of any operation is added.

### D2. Contract rows

`BLOB`, `UUID` and `JSON` become `TypeSupport.QUERY`; the contract checksum is
regenerated as the maintainer approved. Tests that used `UUID` as the example of a
non-query type use `POINTER` or `ANY` instead.

### D3. Text forms and casts

`CAST(x AS STRING)` renders `BLOB` with native's `Blob::toString` and `UUID` with
native's formatting; `JSON` renders as its bytes. Casts to `BLOB` and `UUID` from a
`STRING` follow native's parsers and messages, folded at binding for constants and
evaluated per row otherwise; `JSON` from `STRING` copies bytes.

### D4. Arrow export

- `BLOB` exports as `LargeBinary`, zero-copy over the same buffers as `STRING`, which
  exports as `LargeUtf8` (the existing 64-bit offset choice).
- `JSON` exports as `LargeUtf8` with the canonical `arrow.json` extension metadata,
  beyond native, which refuses: its values are valid UTF-8 text by construction.
- `UUID` exports as fixed-size binary 16 with `arrow.uuid` metadata, with a counted
  conversion (D7).

### D5. Parameters

A `UUID` parameter is a `java.util.UUID` (Python `uuid.UUID`); a `BLOB` parameter a
`byte[]` (Python `bytes`). A `JSON` parameter is not added: native's C API has no JSON
value constructor, and a `STRING` parameter casts to `JSON`.

### D6. Functions

`BLOB`, `TO_BLOB`, `UUID`, `TO_UUID`, `OCTET_LENGTH`, `ENCODE` and `DECODE` are
implemented with native's messages. `GEN_RANDOM_UUID` stays
`LBJ-function-unsupported-builtin`: it is the engine's first non-deterministic
function and needs its own folding and caching rules.

### D7. UUID export copies

`AGENTS.md` allowed Arrow export to copy fixed-width buffers only for the counted
`INTERVAL` conversion. A `UUID` cannot be exported zero-copy in native's format: the
stored value is a little-endian `int128` with the most significant bit flipped, and
`arrow.uuid` is 16 big-endian bytes. The maintainer chose option A on 2026-12-10: a
`UUID` column or nested leaf exports as fixed-size binary 16 with the `arrow.uuid`
extension metadata, converted into an export-owned buffer once per batch and counted
under the new copy reason `UUID_BYTES`, as `INTERVAL` is under `INTERVAL_NANOS`.
`AGENTS.md` and the `main/arrow-export` requirements record the exception.

## Risks / Trade-offs

- `JSON` export goes beyond native (D4).
- Unicode tables are not involved: `BLOB`, `UUID` and `JSON` are byte types.

## Gate record

`check` on AWS host B passed except `checkDatasetManifest` (fails at HEAD as well) and
two tests that fail only under full-check load and pass alone: `FrontierRuntimeTest`
(allocation budget) and `AggregateSpillQueriesTest` (memory limit). The Python suite
passed locally (841 passed, 1 skipped). Every query of `special-types-db`'s native
captures renders as native's text, and the binder corpus `type-*` entries agree with
the native oracle.
