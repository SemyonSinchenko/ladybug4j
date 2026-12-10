## 1. Parse and bind

- [x] 1.1 Parser: `UnwindClause`, retire `UNWIND` (43), regenerate the parser corpus (D1)
- [x] 1.2 Binder: `BoundUnwindClause`, native binding rules and errors, unmerged matches, unsupported forms (D1, D2)

## 2. Plan and run

- [x] 2.1 Planner: logical `Unwind`, schema, flatten rule, clause planning and prefix, validator and printer cases (D3)
- [x] 2.2 Optimizer: every pass handles `Unwind` as native does (D3)
- [x] 2.3 Processor: physical `Unwind`, mapping with a projection for computed lists, support entry (D4)

## 3. Tests and gates

- [x] 3.1 Parser test, native `unwind.test` cases end to end with 1 and 3 workers, null and empty lists, errors, plan shape
- [x] 3.2 Support matrix, build manifest, `checkFormat`, `check` on AWS, `openspec validate`
