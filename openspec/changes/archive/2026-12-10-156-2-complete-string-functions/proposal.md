# Proposal

Depends on: 156-1-add-regex-functions (string elements in `ListWriter`, worker-local scratch in
the structural context).

Status: draft, written on the maintainer's request of 2026-12-10 after change 156.1; the number is
provisional until the maintainer places it in the order table.

## Why

Change 156 (design D1 and "Follow-ups") left four native `v0.22.1` string functions with
`LBJ-function-unsupported-builtin`, because each needed a kernel mechanism the per-value contract
lacked: `CONCAT` and `CONCAT_WS` (variable arity producing a string), `STRING_SPLIT` and its aliases
(a string kernel with list output), and `LEVENSHTEIN` (per-call scratch of the second operand's
length). Change 156.1 added two of those mechanisms: `ListWriter.appendText` for lists of strings
and a worker-local cache passed to structural definitions (`RegexCache`). With these four functions
the native string function set is complete.

## What Changes

- **`STRING_SPLIT`** (aliases `STR_SPLIT`, `STRING_TO_ARRAY`): `LIST(STRING)` of native's
  `StringUtils::split(input, separator)`, the split `SPLIT_PART` already ports (empty parts dropped
  except the last; an empty separator splits after every byte), written through
  `ListWriter.appendText` from the input's own segment.
- **`LEVENSHTEIN(a, b)`**: `INT64` byte-wise edit distance as native's two-row loop
  (`src/function/string/levenshtein_function.cpp`); the empty-operand shortcut returns the sum of
  the lengths. The two rows live in a worker-local scratch that grows geometrically, so no array is
  allocated per value.
- **`CONCAT(s, ...)`**: one or more `STRING` arguments through the variable-arity
  `ArgumentAccess` path of `LIST_CREATION`, writing the concatenation with the incremental
  `ValueWriter` text API. Native's `ConcatFunction::execFunc` skips null arguments rather than
  returning null; the result's null rule follows native (to be captured).
- **`CONCAT_WS(separator, s, ...)`**: native's binder rules (`concat_ws expects at least two
  parameters. Got: <n>.`, `concat_ws expects all string parameters. Got: <type>.`, `ANY` arguments
  cast to `STRING`), a null separator giving null, null elements skipped, and the separator only
  between emitted values.
- Constants fold through the engine, as for change 156's functions. Allocation-budget coverage for
  the four kernels; a native capture for every null and arity rule above.

## Non-goals

Implicit casts of non-`STRING` arguments to `CONCAT` (they keep `LBJ-binder-unsupported-casts`
unless native's binder rules above require the cast); collation.

## Capabilities

### Modified Capabilities
- `function/byte-strings` (the "String operation boundaries" requirement loses its remaining
  placeholders except collation), `binder/query-binding`.

## Impact

`function`, `binder`, `expression`. Support matrix: `LBJ-function-text-functions` claims the four
functions.
