## 1. Value and typing

- [x] 1.1 `ListConstant`: node encoding, native typing, per-level layout, value text (D1)
- [x] 1.2 `BoundValue.ListValue`, `ParameterValues.typeOf`, every `BoundValue` switch (D3)
- [x] 1.3 Execution parameters and the literal evaluator's list fill (D3)

## 2. Clients

- [x] 2.1 `QueryParameters.withList` and `ClientSession.setListParameter` (D2)
- [x] 2.2 Python: `list` and `tuple` values to the node encoding; bridge call (D2)

## 3. Tests

- [x] 3.1 `ListParametersQueryTest` (typing, `UNWIND`, `IN`, list functions, rebinding; every mode, 1 and 4 workers) and `ClientParametersTest.listSetterBindsATypedList`
- [x] 3.2 Binder corpus `param-list-*` through `lbug_value_create_list`
- [x] 3.3 Python `test_list_parameters.py`; bridge stress tests over a 131,080-value list parameter

## 4. Gates

- [x] 4.1 Support matrix, build manifest, goldens, `checkFormat`, `check` on AWS, Python tests, `openspec validate`
