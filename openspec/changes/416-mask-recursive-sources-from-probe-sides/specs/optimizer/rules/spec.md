## MODIFIED Requirements

### Requirement: Semi-mask targets
Targets SHALL be, in the owning join's opposite subtree and for build-to-probe and probe-to-build SIP alike: recursive extends whose bound node is the key node (`RECURSIVE_EXTEND_INPUT_NODE`), else whose neighbour is (`RECURSIVE_EXTEND_OUTPUT_NODE`); then plain key-node scans and extensions to it, never primary-key scans. A masker's tables SHALL be its targets' tables as the plan validator reads them: a scan's tables, an extension's or recursive extend's node entries (not every table an unlabeled node's internal ID lists). For probe-to-build SIP, extensions below the minimum extend output (default 10,000) are dropped and untargeted. Intersections get probe-to-build node-scan masks, or build-to-probe probe-side masks when `PROHIBIT_PROBE_TO_BUILD`.

#### Scenario: Index scan is not a target
- **WHEN** the only scan of the key node in the opposite subtree is a primary-key scan
- **THEN** no semi masker is added and the trace reports that no target exists

#### Scenario: Small extension is not a target
- **WHEN** probe-to-build SIP applies and the build side extends to the key node once above and once below the threshold
- **THEN** the semi masker targets only the extension above the threshold, and results are unchanged

#### Scenario: Recursive input and output nodes are masked
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN b.ID` is optimized with fixture statistics, and a recursive extend's neighbour is the key of a join whose other side filters it
- **THEN** the first build side has a masker keyed on `a._ID` with target `RECURSIVE_EXTEND_INPUT_NODE` and the extend runs one source, and the second masker has target `RECURSIVE_EXTEND_OUTPUT_NODE`

#### Scenario: Unlabeled neighbour of an extension
- **WHEN** `MATCH (p:Person {id: 5}) WITH p MATCH (p)-[:KNOWS]-(f)-[:IS_LOCATED_IN]->(c) RETURN count(*)`, and the same with `KNOWS*1..2`, run over a catalog with several node tables
- **THEN** a semi masker keyed on `f._ID` covers only `Person`, the extension's neighbour table, and the counts equal the hand-checked ones

#### Scenario: Intersection build-to-probe masks
- **WHEN** a cyclic query's chosen plan has an intersection marked `PROHIBIT_PROBE_TO_BUILD`, one of whose probe-side scans another masker already targets
- **THEN** its probe-side node scans carry the build-to-probe maskers the optimizer fixture manifest records, the doubly targeted key gets no masker with the trace naming the declined mask, and results equal the plan without SIP

#### Scenario: Probe-to-build masks a recursive extend's sources
- **WHEN** `MATCH (a:P) WHERE a.id = 5 WITH a, a.name AS name MATCH (a)-[:K*1..2]->(b:P) RETURN name, b.id` is optimized over 2,000 nodes on a ring with steps of 1 and 7, so the one-row probe side takes probe-to-build SIP over the recursive build
- **THEN** the probe side's masker has target `RECURSIVE_EXTEND_INPUT_NODE`, the extend is input-masked and starts from one node, and the rows equal those of the plan without SIP for 1 and 4 workers in every execution tier

