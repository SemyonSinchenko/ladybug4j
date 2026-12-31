# Proposal: Add list search kernels for every element type

Status: draft stub, from change 449 (2026-12-31); not implemented; unplaced.

## Why

`LIST_CONTAINS` (and so `IN`) and `LIST_POSITION` have kernels only for `BOOL`, `INT64`, `INT32`,
`STRING`, `INTERNAL_ID`, nested elements and `INTERVAL`. Every other element type binds and then
fails at mapping with `LBJ-function-unsupported-builtin` ("no scalar kernel for
LIST_CONTAINS(LIST,ANY)"): even `RETURN 1.5 IN [1.5]` (DOUBLE) fails, as do `FLOAT`, `INT128`,
`UUID`, `INT8`/`INT16` and the unsigned integers. Native `v0.22.1` answers all of them.

Change 449 made a constant STRING list meet a UUID list by casting each element (upstream #1102,
`UUID(x) IN ['<uuid text>']`, as native does), but that query cannot run until a UUID kernel
exists. Its binder test pins binding only.

## What Changes (candidate)

1. `LIST_CONTAINS` and `LIST_POSITION` kernels for the missing fixed-width element types, from the
   one kernel definition (no second implementation per backend), with scalar differential tests.
2. A STRING-list parameter meeting a UUID list casts element-wise as the literal does (upstream
   #1102 names parameters too); today a parameter list keeps its STRING element type.
3. Pin the run-time conversion error of a STRING element that is no UUID (native: `Conversion
   exception: Invalid UUID: zz`) once the query runs.
