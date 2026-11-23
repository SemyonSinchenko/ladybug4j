# Tasks

## 2. Floating values

- [x] 2.1 D1 IEEE comparisons in every backend; fixtures and the native NaN-rule requirement rewritten as `beyond-native`.
- [x] 2.2 D2 NaN grouping and distinct with a canonical hash; join equality unchanged; worker and partition sweeps.
- [x] 2.3 D3 floating order-by keys in the `Double.compare` total order; the key encoding stays branch-free; top-k and sort agree with `MIN`/`MAX`.

## 3. Strings, numbers, binder

- [x] 3.1 D4 empty needle (bind-time decision for a constant needle; per-row length test); string kernel JMH and the loop's C2 shape unchanged, or the fast path is dropped.
- [x] 3.2 D5 exact comparisons for mismatched exact types; corpus outcomes updated.
- [x] 3.3 D6, D7, D8, D9 binder fixes with corpus entries.
- [x] 3.4 D10, D11 checked and exact integer edge cases; D13 as decided (one more integer digit for `+`/`-`, capped at 18 for `INT64`-backed operands; integer operands as `DECIMAL(d, 0)`).
- [x] 3.5 D14 offsets applied for every timestamp unit.

## 4. Paths

- [x] 4.1 D12 GQL `ACYCLIC` (no repeated node, end nodes included) in the recursive runtime and in `is_acyclic`; the path-value facts updated.

## 5. Finish

- [x] 5.1 Spec deltas for every item; `checkFormat`, `check`, `git diff --check`; regenerate fixtures, `support-matrix.json` and `build-manifest.json`; archive.
