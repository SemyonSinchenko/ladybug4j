# Benchmark harness (Python, stdlib-only)

Native fixture tooling and the native-oracle runner used by later stages.
Nothing here is a Java runtime dependency; the native binary is a test/oracle
tool and stays in the gitignored build cache (`.build-cache/`).

## One-time native setup (fixture maintainers)

```
python3 benchmark/harness/fixtures/build_native.py            # verifies the pinned release
                                                              # checksum and version; falls
                                                              # back to a fetched pinned source
python3 benchmark/harness/fixtures/generate_fixtures.py \
    --binary .build-cache/native/cli/lbug \
    --binary-metadata .build-cache/native/metadata.json \
    --check-determinism
python3 benchmark/harness/verify_fixtures.py                  # committed files match manifest
```

The pinned source worktree (used only for the source fallback) comes from
`python3 benchmark/harness/fixtures/fetch_ladybug.py`. It uses an existing
checkout when explicitly supplied or clones into `.build-cache/`, and refuses
any revision other than the pinned tag commit.

Or through Gradle: `./gradlew :benchmark:buildNative`, then
`./gradlew :benchmark:generateFixtures`, `./gradlew :benchmark:compatibilityFixtures`.

The generator rewrites `fixtures/data/` and `manifest.json`. Ladybug v0.21.1
embeds a random database UUID and derived checksums, so raw bytes are not
identical across generations. Commit regenerated artifacts together; the
manifest checksum-pins every database and WAL file and records the reason for
raw-byte variation.

## Oracle runner

```
python3 benchmark/harness/run_oracle.py \
    benchmark/harness/fixtures/oracle/small_db.jsonl \
    --binary .build-cache/native/cli/lbug
```

Always opens fixtures read-only; write probes must copy the fixture first.
Results land next to the script as `*.results.jsonl`.

## Verification shortcuts

- `python3 tools/verify-provenance.py` — grammar + workload checksums
- `python3 benchmark/harness/verify_fixtures.py` — committed fixture bytes
