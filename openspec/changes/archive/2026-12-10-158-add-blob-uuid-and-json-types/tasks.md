## 1. Fixture and contract

- [x] 1.1 `special-types-db` in `tools/generate-node-scan-fixtures.py`: BLOB, UUID and JSON top level, in lists and structs, and as relationship properties, cross-checked against `liblbug` text
- [x] 1.2 Contract rows `BLOB`, `UUID`, `JSON` to `QUERY` since change 158, checksum updated (maintainer-approved, D2)

## 2. Engine

- [x] 2.1 Decode through the STRING and INT128 paths; physical `JSON` as `STRING` for layouts, keys and kernels (D1)
- [x] 2.2 Order keys, grouping keys, comparisons, MIN/MAX and COUNT
- [x] 2.3 `BlobUuidText` and `BlobUuidDefinitions`: casts to and from STRING, `TO_BLOB`/`BLOB`, `TO_UUID`/`UUID`, `OCTET_LENGTH`, `ENCODE`, `DECODE` with native messages (D3, D6)
- [x] 2.4 `BoundValue.BlobValue` and `UuidValue`; constants fold to literals; parameters from Java and Python (D5)
- [x] 2.5 Arrow export: `BLOB` large binary, `JSON` large text, `UUID` `arrow.uuid` with the counted `UUID_BYTES` conversion, top level and nested (D4, D7); result checksum definition and vectors extended

## 3. Tests

- [x] 3.1 `SpecialTypesCompatibilityTest`: every `api-captures.json` query, parameters, Arrow export formats and copy count
- [x] 3.2 Binder corpus `type-*` entries captured from the native oracle
- [x] 3.3 Python `test_special_types.py`; tests that used UUID or JSON as their unsupported example use `POINTER`

## 4. Gates

- [x] 4.1 Support matrix, build manifest, `checkFormat`, `check` on AWS, Python tests, `openspec validate`
