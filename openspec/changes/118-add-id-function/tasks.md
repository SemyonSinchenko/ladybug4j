# Tasks

## 1. Native facts

- [ ] 1.1 Record, from the tag, the `ID` function's overloads, its rewrite (`src/function/pattern/id_function.cpp`), and its binder message for other argument types, and which `INTERNAL_ID` comparisons native registers; verify the facts with a native capture over a fixture.

## 2. Implementation

- [ ] 2.1 Bind `id()` as the native rewrite for node, relationship, and STRUCT arguments, with native's message for other types, and bump the function registry version. Verify with binder unit tests for every argument kind and the error.
- [ ] 2.2 Register `=` and `<>` over `INTERNAL_ID` where native does and they are missing. Verify with unit tests on in-memory sources, including nulls.

## 3. Verification

- [ ] 3.1 Run LSQB q5 and q6 through the benchmark runner on the converted LSQB database and verify that their results equal the manifest's native captures.
- [ ] 3.2 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`. Verify that all are green.

## Workflow follow-up

- Starts after change 117 is archived.
