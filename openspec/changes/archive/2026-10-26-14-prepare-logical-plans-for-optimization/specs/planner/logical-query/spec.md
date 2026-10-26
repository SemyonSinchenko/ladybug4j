# Spec Delta

## MODIFIED Requirements

### Requirement: Factorization schemas
Every operator SHALL publish a schema of factorization groups. Each group records its expressions and whether it is flat or single-state. An operator MUST consume only expressions in its input scope. An operator MUST explicitly flatten every group that its native rule requires flat before consuming it. Ties that native leaves implementation-defined SHALL resolve by lowest group position. Operators derive their schema without enforcing scope or flatness. The validation checkpoints enforce both. Construction fails only for a structurally malformed operator.

#### Scenario: Extension creates a group
- **WHEN** an extension binds a neighbor node
- **THEN** the neighbor's internal ID and relationship expressions are in a new unflat group, and the bound node's group is flat

#### Scenario: Distinct flattens its inputs
- **WHEN** benchmark query 5 plans its distinct
- **THEN** every group the distinct keys depend on is flat at the distinct's input

#### Scenario: Undeclared domain rejected
- **WHEN** a test constructs an operator over an expression outside its input scope and validates the plan at any checkpoint
- **THEN** validation fails with a planner invariant error

#### Scenario: Unflat input is constructible
- **WHEN** a test constructs a distinct directly over an extension, without a flatten
- **THEN** construction succeeds and the distinct's schema follows the native rule, but every checkpoint except flatten-free validation rejects the plan

#### Scenario: Malformed operator rejected at construction
- **WHEN** a test constructs a flatten of a missing group position, a distinct without keys, or an extension whose endpoints do not match its relationship
- **THEN** construction fails with a planner invariant error

### Requirement: Physical alternatives are annotations
The plan SHALL record, without choosing, which physical access forms are legal:
- node scan, or primary-key index lookup for a single-table primary-key equality with a constant;
- extension, or packed CSR extension;
- hash join, or intersection for cycle closure;
- semi-mask eligibility;
- direct count or existence for eligible aggregates.

AST and bound nodes MUST NOT carry these choices. The planner never chooses a form. When a later rewrite chooses one, the chosen operator or field replaces its candidate, and the candidate MUST NOT remain on that operator.

#### Scenario: Primary-key lookup candidate
- **WHEN** benchmark query 3 is planned
- **THEN** the scan of `post` is a node scan annotated with a primary-key lookup candidate for `post.ID = 962077547172`

#### Scenario: Non-key equality is not a lookup candidate
- **WHEN** benchmark query 6 is planned
- **THEN** `o.name = "Nova_Air"` produces no primary-key lookup candidate

#### Scenario: Existence candidate
- **WHEN** benchmark queries 21 through 30 are planned
- **THEN** each aggregate whose only consumer compares it with `> 0` is annotated as an existence candidate, and the plan still computes the full aggregate

#### Scenario: Chosen form replaces its candidate
- **WHEN** a test turns the `post` scan of benchmark query 3 into a chosen primary-key scan and keeps the lookup candidate on it
- **THEN** every checkpoint rejects the plan

### Requirement: Deterministic explain and serialization
Every plan SHALL render deterministic explain text. The text lists each operator's ID, its native type name, and its native-style printed expressions, in tree order. Expressions are identified by their binder unique names. Operator IDs SHALL be assigned by plan structure, never by object identity. A compact join encoding in the native test form SHALL also be available. Explain SHALL print SIP information, a chosen scan type, pushed predicates, and estimates only when set, so unchanged operators print byte-identically.

#### Scenario: Golden plans
- **WHEN** the explain text of each benchmark plan is compared with its reviewed golden
- **THEN** all 30 match, and a perturbed golden fails the test

#### Scenario: Join encoding
- **WHEN** the compact encoding of benchmark query 2's reference plan is rendered
- **THEN** it uses the native `HJ`/`E`/`S`/`Filter`/`CP`/`I` encoding forms

#### Scenario: Index scan encoding
- **WHEN** a plan containing a primary-key scan is encoded
- **THEN** that scan is encoded as native `IndexScan(var)` instead of `S(var)`

#### Scenario: Stage-13 goldens unchanged
- **WHEN** the 30 benchmark plans are planned after this change
- **THEN** their explain text and join encoding are byte-identical to the stage-13 goldens

## ADDED Requirements

### Requirement: Optimizer-only shape absent from planner output
Planner output SHALL contain no SIP information other than the prohibitions native's planner sets (`PROHIBIT_PROBE_TO_BUILD` on a hash join, `PROHIBIT` on an intersection), and no semi masker, accumulate, chosen index scan, pushed predicate, top-k order-by, or estimate. These forms exist only for rewrites. The planner-output checkpoint MUST reject a plan that contains any of them.

#### Scenario: Benchmark plans carry no optimizer-only shape
- **WHEN** the 30 benchmark queries are planned
- **THEN** every hash join and intersection has SIP position `NONE`, every scan has type `SCAN` with no pushed predicate, and no order-by has a skip or limit

#### Scenario: Planner-output checkpoint rejects rewrite shape
- **WHEN** a test validates a plan containing a semi masker at the planner-output checkpoint
- **THEN** validation fails with a planner invariant error

#### Scenario: Native planner prohibitions are planner output
- **WHEN** a hash join carries `PROHIBIT_PROBE_TO_BUILD`, or an intersection carries `PROHIBIT`, with dependency and direction `NONE`
- **THEN** the planner-output checkpoint accepts the plan, and a hash join carrying `PROHIBIT` is still rejected

### Requirement: Hash-join and intersection SIP information
Hash joins and intersections SHALL carry native `SIPInfo`: a `SemiMaskPosition` (`NONE`, `ON_BUILD`, `ON_PROBE`, `PROHIBIT_PROBE_TO_BUILD`, `PROHIBIT`), an `SIPDependency`, and an `SIPDirection`, with native names and codes. Validation SHALL require that every position other than `NONE` or a prohibition matches a semi masker on the side native places it, keyed on a join node ID. Flattens that factorization appends between the join and that side's maskers or accumulate are allowed.

#### Scenario: Native codes
- **WHEN** the SIP enumerations are compared with the tag's `side_way_info_passing.h`
- **THEN** every name and code matches

#### Scenario: Build-to-probe SIP
- **WHEN** a test sets `ON_BUILD`, `BUILD_DEPENDS_ON_PROBE`, `BUILD_TO_PROBE` on a hash join and places a semi masker on the build root keyed on the join node ID
- **THEN** the plan passes the before-physical-mapping checkpoint and explain prints the SIP information on the join

#### Scenario: SIP without its masker
- **WHEN** a hash join has position `ON_BUILD` but no semi masker on its build side
- **THEN** every checkpoint rejects the plan

### Requirement: Semi masker operator
The plan SHALL support native `SemiMasker` with key type `NODE`, a target type, a node internal-ID key, and its node table IDs. Its schema SHALL equal its child's. Its targets SHALL be derived from structure: for `SCAN_NODE`, the scans of the key node in the opposite subtree of the owning join; for `EXTEND_NBR_NODE`, the extensions binding that node there. Validation MUST reject a masker without a target.

#### Scenario: Targets are resolved
- **WHEN** a build-side semi masker keyed on `b._ID` targets `SCAN_NODE` and the probe side scans `b`
- **THEN** target resolution returns exactly that scan

#### Scenario: Unsupported key kinds
- **WHEN** a semi masker uses key type `PATH` or `NODE_ID_LIST`, or a recursive-extend or GDS target type
- **THEN** validation fails through the unsupported-plan entry, naming the key or target kind

#### Scenario: Masker without target
- **WHEN** a semi masker's key node is not scanned or extended in the opposite subtree
- **THEN** every checkpoint rejects the plan

### Requirement: Accumulate for probe-to-build SIP
The plan SHALL support native `Accumulate` of type `REGULAR` without a mark. It materializes its child for probe-to-build SIP and keeps its child's expressions in scope. An `ON_PROBE` hash join or intersection SHALL have an accumulate as its probe child, with the semi masker below it. `OPTIONAL_` accumulate and a mark MUST fail through the unsupported-plan entry.

#### Scenario: Probe-to-build SIP shape
- **WHEN** a test sets `ON_PROBE`, `PROBE_DEPENDS_ON_BUILD`, `PROBE_TO_BUILD` on a hash join whose probe child is an accumulate over a semi masker keyed on the join node ID
- **THEN** the plan passes the before-physical-mapping checkpoint, and the masker's targets are scans of that node on the build side

#### Scenario: Factorized intersection SIP
- **WHEN** a flatten-free intersection with `ON_PROBE` SIP over an accumulated semi masker is reconstructed, so a flatten sits above the accumulate
- **THEN** the plan passes the before-physical-mapping checkpoint and the masker targets the key node's scan in its build

#### Scenario: Optional accumulate
- **WHEN** a test validates an `OPTIONAL_` accumulate
- **THEN** validation fails with the unsupported-plan diagnostic naming optional match

### Requirement: Native join kinds
A hash join SHALL accept every native `JoinType` (`INNER`, `LEFT`, `MARK`, `COUNT`) and be printable. Only `INNER` joins are supported. Validation of a plan containing any other join kind MUST fail through the unsupported-plan entry, naming the join kind.

#### Scenario: Non-inner join is printable but unsupported
- **WHEN** a test constructs a `LEFT` hash join and validates it at any checkpoint
- **THEN** explain renders it, and validation fails with `UnsupportedFeatureException` naming the left join

### Requirement: Order-by skip and limit for top-k
An order-by SHALL carry an optional skip and an optional limit row count. A limit makes it a native top-k. A skip without a limit MUST be rejected, since native `TopKOptimizer` never folds one. Explain SHALL print them as native `LogicalOrderBy::getExpressionsForPrinting` does. The interpreter SHALL return the ordered rows after skipping and up to the limit.

#### Scenario: Native printing
- **WHEN** an order-by with limit 1 and no skip is printed
- **THEN** its expressions print as the rendered keys, one space, and `LIMIT 1`, as native does

#### Scenario: Top-k matches order plus limit
- **WHEN** benchmark query 11 runs with its reference plan and with a variant whose order-by carries limit 1 and whose multiplicity reducer and limit are removed
- **THEN** both return the same sequence on every seeded graph

### Requirement: Chosen primary-key scan
A node scan SHALL support native scan type `PRIMARY_KEY_SCAN` with a primary-key equality key, a constant. The key replaces the equality conjunct, which no filter applies. It records the index mode it was costed with, `NATIVE` or `REBUILT`. Its group is single-state. `SECONDARY_INDEX_SCAN` MUST fail through the unsupported-plan entry. Range keys are not representable.

#### Scenario: Valid primary-key scan
- **WHEN** a test turns the `post` scan of benchmark query 3 into a primary-key scan on `962077547172`, removes the `post.ID` filter and the lookup candidate
- **THEN** the plan passes every checkpoint that admits rewrite shapes (its stripped form at flatten-free validation), the conjunct is counted as applied once, and the interpreter returns the reference result

#### Scenario: Key on a non-primary-key property
- **WHEN** a primary-key scan uses a non-key property, a multi-table node, or a non-constant value
- **THEN** every checkpoint rejects the plan

#### Scenario: Duplicate application
- **WHEN** a primary-key scan's equality is also applied by a filter
- **THEN** every checkpoint rejects the plan because the conjunct is applied twice

### Requirement: Pushed property predicates
Node scans and extensions SHALL carry pushed property predicates: each pairs one of the operator's own properties with comparisons against constants and `IS NULL`/`IS NOT NULL` tests, the forms native `ColumnPredicateUtil::tryConvert` accepts. Pushed predicates are zone-map hints and never replace a filter. Every pushed predicate MUST also be applied by a filter.

#### Scenario: Valid pushed predicate
- **WHEN** a test pushes `l.name = "Tallinn"` onto the scan of `l` in benchmark query 9 and keeps its filter
- **THEN** the plan passes every checkpoint that admits rewrite shapes (its stripped form at flatten-free validation), explain prints the predicate on the scan, and the interpreter returns the reference result

#### Scenario: Pushed predicate without a filter
- **WHEN** a pushed predicate's conjunct is not applied by any filter
- **THEN** every checkpoint rejects the plan

#### Scenario: Unconvertible predicate
- **WHEN** a pushed predicate compares two properties, or references a property the operator does not scan
- **THEN** every checkpoint rejects the plan
