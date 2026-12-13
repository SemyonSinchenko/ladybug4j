# Proposal

Depends on: 001-reset-roadmap-and-compact-specs, 003-strip-narration-and-restructure-packages.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

Type breadth grows the jar and the hand-maintained tables per type. Measured 2026-12-10 in the dev
container at HEAD 4452e6b1 (`:main:fatJar`):

- The fat jar is 12,676,329 B against a 13,631,488 B budget (7.0 % headroom). The budget was raised
  three times: 10 MiB, 11.8 MB (change 123 I18: exact-type kernels "added 454 classes, about 600 KB
  compressed"), 12 MiB (124 I11), 13 MiB (145). Change 124.9 alone added 28.8 %.
- `expression` is 1,465 classes and 2,932,083 B compressed, of which 1,427 classes are generated:
  714 kernel classes and 713 `Kernel$1` switch-map classes that javac emits because each kernel
  switches over an enum from another class (`AddInt64Kernel.java:58`). The `$1` classes cost about
  0.56 MB (4.4 % of the fat jar) for no behaviour.
- The package compresses to 258,032 B as one solid xz stream against 2.93 MB as per-class entries
  (11x): the per-class zip format, not distinct code, costs the bytes.
- Hand-written per-type code that a template could produce: `DecimalDefinitions`, `Int128` word
  routines, integer and floating scalar definitions, `KernelDescriptors.java` (3,173 lines) and the
  type switches of aggregate definitions.

## What Changes

- Generate the per-type definition families (decimal, INT128, integer and floating scalars), the
  kernel descriptors and the aggregate type switches from templates in the existing generator.
- Stop emitting switch-map classes: switch on an `int` code or through one shared helper.
- Emit one kernel class per operation family (static methods per signature, one dispatch table)
  instead of one class per signature, if a bounded JMH smoke on representative kernels shows no
  loss. Per-class separation may matter for JIT profiles; the smoke decides, and the design records
  its scope.
- The same smoke measures per-shape interpreter kernel classes (flat/unflat, null flavor), rejected
  unmeasured in 105.
- A second jar budget for own code (7,883,493 B today) next to the fat-jar budget, so type breadth
  is visible separately from dependency bumps.

## Non-goals

- Opening the function registry (014); new types (016) or functions (023).
- Any semantic change: generated-vs-reference and differential tests stay as they are.

## Capabilities

### Modified Capabilities
- `codegen/kernel-emitter`: generated definition families, one class per family.
- `function/registry`: generated descriptors.
- `project/build`: the own-code jar budget.

## Impact

`expression` (generator and build), `function` (definitions, descriptors, aggregates), `codegen`,
`build-logic`, `runtime-dependencies.json`.
