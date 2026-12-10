# Design

## Context

Change 156 (its design D1) left `CONCAT`, `CONCAT_WS`, `STRING_SPLIT` and `LEVENSHTEIN`
unsupported, each for want of a kernel mechanism. Change 156.1 added two of them: string elements in
`ListWriter` (`appendText`) and worker-local state borrowed by structural definitions
(`RegexCache`). The variable-arity mechanism already existed for list construction:
`ArgumentAccess`, a `[ANY]` kernel descriptor, and `ScalarImplementation.isVarLength()`.

Native facts, from the pinned source and the native library:
- `ConcatFunction::execFunc` (`src/function/vector_string_functions.cpp`) is variable-arity over
  `STRING`. It skips null arguments, so the result is never null; `concat()` and `concat(NULL)`
  give the empty string. Native casts other argument types to `STRING` (`concat('a', 1)` is `a1`).
- `src/function/string/concat_ws.cpp`'s bind function rejects fewer than two arguments and any
  argument that is neither `STRING` nor `ANY`, before any cast. A null separator gives null, null
  elements are skipped, and the separator goes only between emitted values.
- `StringSplitFunction` returns `StringUtils::split(input, separator)`, the split `SPLIT_PART` uses.
  `string_split('', ',')` is one empty part (`size` 1), `string_split('a,b,', ',')` keeps the
  trailing empty part, and an empty separator splits after every byte, so a multi-byte character
  can be cut into invalid UTF-8.
- `Levenshtein::operation` compares bytes (`levenshtein('é', 'e')` is 2), keeps two rows of the
  second operand's length plus one, and returns the sum of the lengths when either operand is empty.

## Goals / Non-Goals

Goals: native's values, nulls and binder errors; one definition each; no object per value.

Non-goals: implicit casts of non-`STRING` `CONCAT` arguments (they keep
`LBJ-binder-unsupported-casts`, as every string function of change 156 does); collation.

## Decisions

### D1. Variable arity

`CONCAT` and `CONCAT_WS` are variable-arity implementations: a `[ANY]` descriptor, the
`ArgumentAccess` of `LIST_CREATION`, and `NullRule.NEVER_NULL`, because the definition reads its
arguments' nulls itself. Each argument is read through its `VectorView` at the row `ArgumentAccess`
maps, and appended with the incremental `ValueWriter` text API. `CONCAT_WS` writes null through
`ValueWriter.setNull` for a null separator. The binder casts every argument to `STRING` and marks a
`CONCAT_WS` call nullable exactly when its separator is.

`concat_ws`'s argument checks run after the children bind and before overload matching, as native's
bind function does before its casts, so `concat_ws(',', 1)` gives native's message and not an
overload mismatch.

### D2. Split

`STRING_SPLIT` reuses `TextFunctions.findSeparator`, the separator search `SPLIT_PART` uses, and
writes each part with `ListWriter.appendText` from the input's segment. The empty input's one empty
part and the per-byte split of an empty separator are kept as native has them.

### D3. Distance scratch

`LEVENSHTEIN`'s two rows live in `DistanceScratch`, a worker-local structural state like
`RegexCache`, grown geometrically to the longest second operand. The distance is `int` per cell,
since a value's length fits an `int`, and the result is `INT64`. The work is O(n·m) per value, as
native's.

## Risks / Trade-offs

- `DistanceScratch` and `RegexCache`'s subject scratch are heap arrays sized by values, not leased
  from the memory manager, following `PatternCache`. A very long second operand of `LEVENSHTEIN`
  keeps a large row pair for the evaluator's life.
- The quadratic `LEVENSHTEIN` over long values is as slow as native's.

## Gate record

`checkFormat` passed on AWS host B. `check` on host B passed every JVM test; it failed only
`checkDatasetManifest`, which fails at HEAD as well, and `pythonTest`, because the host's Python
environment has no pytest. The Python suite passed locally (842 passed, 1 skipped).
