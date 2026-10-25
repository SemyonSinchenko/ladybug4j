# Third-party notices

Ladybug4j original code is licensed under the WTFPL version 2 (see `LICENSE`).
This file records the third-party material the repository carries, why it is
here, and where its license text lives. Copied files retain their upstream
notices; nothing in this table substitutes for the vendored full texts under
`licenses/`.

| Material | Upstream | License | Vendored text | Used for |
|---|---|---|---|---|
| Ladybug grammar and native oracle | https://github.com/LadybugDB/ladybug (tag `v0.21.1`) | MIT | `licenses/ladybug-MIT.txt` | `parser/src/antlr4/Cypher.g4` derives from `scripts/antlr4/Cypher.g4` at that tag; `ladybug/` stays a developer oracle checkout |
| Ladybug parser behavior ports | https://github.com/LadybugDB/ladybug (tag `v0.21.1`) | MIT | `licenses/ladybug-MIT.txt` | The parser module ports, in Java, the native diagnostic messages and error format (`src/parser/antlr_parser/lbug_cypher_parser.cpp`, `parser_error_listener.cpp`, `parser_error_strategy.cpp`), the input trim of `src/parser/parser.cpp`, and the transformer rules for raw names, string escapes, symbolic names, and integer literal typing (`src/parser/transformer.cpp`, `src/parser/transform/*.cpp`) |
| Ladybug native library oracle | https://github.com/LadybugDB/ladybug/releases/tag/v0.21.1 (`liblbug-linux-x86_64.tar.gz`) | MIT | `licenses/ladybug-MIT.txt` | Test-only oracle for `fixtures/native-v47/parser/`; downloaded into `.build-cache/`, never committed or shipped |
| openCypher grammar | https://s3.amazonaws.com/artifacts.opencypher.org/legacy/Cypher.g4 | Apache-2.0 | `licenses/openCypher-Apache-2.0.txt` | The `oC_*` rules inside the copied grammar descend from the openCypher grammar; attribution comment preserved in the file |
| 30-query LDBC benchmark workload | https://github.com/prrao87/graph-benchmark-ldbc (pinned SHA in `benchmark/harness/workload/provenance.yaml`) | MIT | `licenses/graph-benchmark-ldbc-MIT.txt` (also vendored beside the copies at `benchmark/harness/workload/schema-generation/LICENSE`) | `benchmark/harness/workload/queries/*.cypher` and `schema-generation/` inputs |
| LDBC SNB social-network data | https://ldbcouncil.org/ (SNB datasets) | CC BY 4.0 | `licenses/CC-BY-4.0.txt` | Attribution for benchmark data downloaded/generated from the pinned workload repository; datasets are never committed to this repo |

Provenance manifests with per-file checksums and every local modification:

- `parser/provenance/grammar.yaml` (plus machine-checkable `parser/provenance/checksums.json`
  and the generated-parser record `parser/provenance/generated-sources.json`)
- `benchmark/harness/workload/provenance.yaml` (plus `benchmark/harness/workload/checksums.json`)

The build never requires the Ladybug native checkout; native artifacts are
test/oracle tools only.
