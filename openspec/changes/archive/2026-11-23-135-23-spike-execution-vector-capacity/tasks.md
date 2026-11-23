# Tasks

- [x] 1.1 Replace direct uses of `Limits.DEFAULT_VECTOR_CAPACITY` with the execution parameter (default unchanged); architecture test; record where decode assumes vector = node-group window.
- [x] 1.2 Correctness at every measured capacity: the full `check` suite with the parameter at 1 024 and 16 384 in a dedicated test task.
- [x] 2.1 AWS session per the proposal; record in design.md.
- [x] 2.2 Record the findings and the recommendation (fixed default, per-pipeline choice, or unchanged) in change 135.25; spec delta for the parameter (default unchanged); archive.
