# Proposal: A NaN result's sign bit depends on the JIT tier

Status: draft stub, from the slowCheck of the merge of 2027-01-01 (maintainer request to resolve
conflicts); not implemented; unplaced.

## Why

`KernelLoopDifferentialTest` (slow) failed once in a full `slowCheck` on the laptop:
`seed 0 ATAN2(u.a,u.b) row 1587 ==> expected: <DOUBLE 7ff8000000000000> but was: <DOUBLE
fff8000000000000>`, the generated kernel loop (both arguments unflat) returning a NaN with the
sign bit set where the row oracle returned a NaN without it. The test passed twice when rerun
alone. `MathDefinitions.atan2Double` calls `StrictMath.atan2`, whose NaN path returns `x + y`; an
addition of two NaNs yields the first operand's NaN on x86, and a compiled caller may order the
operands differently from the interpreter, so the raw bits of a NaN result depend on the tier.
The differential compares raw bits (`Differential`, `doubleToRawLongBits`), and the rule that
generated and reference paths agree on values is about values a client can see: Arrow export
passes the raw bits through.

## What Changes (candidate)

- Reproduce deterministically (force the compiled tier for the kernel loop, for example by
  warming it, and feed NaNs of both signs to both arguments).
- Decide: canonicalize NaN results of floating kernels (one quiet NaN, as native's results show
  at the tag), or compare NaNs as equal in the differential. Canonicalizing needs a check on the
  cost of the extra branch in fused stages.
- Check the other floating kernels that can return an input NaN (`POW`, `ATAN2`, arithmetic,
  `MIN`/`MAX`-like functions) the same way.

## Impact

`function` (`MathDefinitions`), possibly `codegen` and `expression`; `main` tests.
