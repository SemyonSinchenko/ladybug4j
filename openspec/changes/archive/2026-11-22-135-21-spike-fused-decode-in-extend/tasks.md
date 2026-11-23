# Tasks

- [x] 1.1 Define the decoded-run kernel contract in `common`; expose the extend's predicate-column runs through it in `storage`.
- [x] 1.2 L1 prototype: fused predicate over decoded runs, kept positions out; differential tests against the row reference.
- [x] 1.3 L2 prototype: unpack and predicate fused for the dominant codecs; differential tests per codec, including nulls, tails and run boundaries.
- [x] 1.4 AML-shaped benchmark cells (depth-4+ `DECIMAL`/`CASE` predicates on every edge) in the workload.
- [x] 2.1 AWS session per the proposal; async-profiler and perfasm of L1 and L2; record in design.md.
- [x] 2.2 Record the findings and the recommendation in change 135.25; revert the prototypes; archive.
