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
| Ladybug native library oracle | https://github.com/LadybugDB/ladybug/releases/tag/v0.21.1 (`liblbug-linux-x86_64.tar.gz`) | MIT | `licenses/ladybug-MIT.txt` | Test-only oracle for `fixtures/native-v49/parser/`; downloaded into `.build-cache/`, never committed or shipped |
| openCypher grammar | https://s3.amazonaws.com/artifacts.opencypher.org/legacy/Cypher.g4 | Apache-2.0 | `licenses/openCypher-Apache-2.0.txt` | The `oC_*` rules inside the copied grammar descend from the openCypher grammar; attribution comment preserved in the file |
| 30-query LDBC benchmark workload | https://github.com/prrao87/graph-benchmark-ldbc (pinned SHA in `benchmark/harness/workload/provenance.yaml`) | MIT | `licenses/graph-benchmark-ldbc-MIT.txt` (also vendored beside the copies at `benchmark/harness/workload/schema-generation/LICENSE`) | `benchmark/harness/workload/queries/*.cypher` and `schema-generation/` inputs |
| LDBC SNB social-network data | https://ldbcouncil.org/ (SNB datasets) | CC BY 4.0 | `licenses/CC-BY-4.0.txt` | Attribution for benchmark data downloaded/generated from the pinned workload repository; datasets are never committed to this repo |
| ANTLR 4 runtime | https://github.com/antlr/antlr4 (tag `4.13.2`, `LICENSE.txt`: https://raw.githubusercontent.com/antlr/antlr4/4.13.2/LICENSE.txt) | BSD-3-Clause | `licenses/antlr4-runtime-BSD-3-Clause.txt` | Runtime of the generated parser, bundled in the distributable jar; the jar ships no license text |
| FlatBuffers Java | https://github.com/google/flatbuffers (tag `v25.2.10`, `LICENSE`: https://raw.githubusercontent.com/google/flatbuffers/v25.2.10/LICENSE) | Apache-2.0 | `licenses/flatbuffers-Apache-2.0.txt` | Arrow IPC schema encoding, bundled in the distributable jar; the jar ships no license text |
| Janino and commons-compiler | https://github.com/janino-compiler/janino (tag `v3.1.12`, `LICENSE`: https://raw.githubusercontent.com/janino-compiler/janino/v3.1.12/LICENSE) | BSD-3-Clause | `licenses/janino-BSD-3-Clause.txt` | Compiles generated stages at runtime, bundled in the distributable jar; neither jar ships a license text |

## Bundled artifacts of the distributable jar

`ladybug4j-<version>-all.jar` bundles exactly the artifacts listed in
`runtime-dependencies.json`. Inside the jar, license texts the artifacts ship are stored
once per distinct text as `META-INF/licenses/<SPDX-id>.txt`, the vendored texts of this
repository sit beside them under their `licenses/` names, and every artifact's `NOTICE`
content is combined into `META-INF/NOTICE`.

| Artifact | License | License text in the jar |
|---|---|---|
| `com.fasterxml.jackson.core:jackson-annotations` | Apache-2.0 | `META-INF/licenses/Apache-2.0.txt` |
| `com.fasterxml.jackson.core:jackson-core` | Apache-2.0 AND MIT AND BSL-1.0 AND BSD-2-Clause | `META-INF/licenses/Apache-2.0.txt` (`LICENSE`, `FastDoubleParser-LICENSE`), `META-INF/licenses/LicenseRef-FastDoubleParser-thirdparty.txt` (`thirdparty-LICENSE`: fast_double_parser BSL-1.0, fast_float MIT, bigint BSD-2-Clause) |
| `com.fasterxml.jackson.core:jackson-databind` | Apache-2.0 | `META-INF/licenses/Apache-2.0.txt` |
| `com.google.flatbuffers:flatbuffers-java` | Apache-2.0 | `META-INF/licenses/flatbuffers-Apache-2.0.txt` |
| `org.antlr:antlr4-runtime` | BSD-3-Clause | `META-INF/licenses/antlr4-runtime-BSD-3-Clause.txt` |
| `org.apache.arrow:arrow-c-data` | Apache-2.0 | `META-INF/licenses/Apache-2.0.txt` |
| `org.apache.arrow:arrow-format` | Apache-2.0 | `META-INF/licenses/Apache-2.0.txt` |
| `org.apache.arrow:arrow-memory-core` | Apache-2.0 | `META-INF/licenses/Apache-2.0.txt` |
| `org.apache.arrow:arrow-memory-unsafe` | Apache-2.0 | `META-INF/licenses/Apache-2.0.txt` |
| `org.apache.arrow:arrow-vector` | Apache-2.0 | `META-INF/licenses/Apache-2.0.txt` |
| `org.codehaus.janino:commons-compiler` | BSD-3-Clause | `META-INF/licenses/janino-BSD-3-Clause.txt` |
| `org.codehaus.janino:janino` | BSD-3-Clause | `META-INF/licenses/janino-BSD-3-Clause.txt` |
| `org.slf4j:slf4j-api` | MIT | `META-INF/licenses/MIT.txt` |
| `org.slf4j:slf4j-jdk14` | MIT | `META-INF/licenses/MIT.txt` |

Provenance manifests with per-file checksums and every local modification:

- `parser/provenance/grammar.yaml` (plus machine-checkable `parser/provenance/checksums.json`
  and the generated-parser record `parser/provenance/generated-sources.json`)
- `benchmark/harness/workload/provenance.yaml` (plus `benchmark/harness/workload/checksums.json`)

The build never requires the Ladybug native checkout; native artifacts are
test/oracle tools only.
