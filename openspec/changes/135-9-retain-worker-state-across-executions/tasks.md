# Tasks

## 1. Attribution

- [ ] 1.1 List the state built per execution by operator (from change 135.5's profile and an owner probe); mark retained, per-execution, or data-sized; record in design.md.

## 2. Memory

- [ ] 2.1 Register each statement's cache as a `DERIVED` evictable consumer (idle sets unpinned, taken sets pinned); release on statement, connection and database close; tests (pressure eviction before waits, close order, leak check, share exceeded skips retention).

## 3. Retention

- [ ] 3.1 Statement cache of worker state sets keyed by plan identity, worker index and bindings; take and return; discard on failure, cancellation, replan, binding or worker-count change.
- [ ] 3.2 Per-operator reset (D3) with fresh-versus-reused differential tests, starting with the operators of the attribution set.
- [ ] 3.3 Allocation-budget test: a retained execution creates no worker owners and allocates heap within the per-execution constant.

## 4. Gate

- [ ] 4.1 Run D4 on AWS; record the results in design.md.
- [ ] 4.2 Run `checkFormat`, `check`, `git diff --check`.

## 5. Archive

- [ ] 5.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
