## MODIFIED Requirements

### Requirement: Database engine options
`Database` SHALL accept the keyword options `threads`, `codegen`, `optimizer_rules`, `disabled_optimizer_rules`, `work_dir`, and `max_spill`. `threads` SHALL be a positive worker count (default: the engine's). `codegen` SHALL be one of `interpreted` and `adaptive`, default the engine's mode (`adaptive`). `optimizer_rules` SHALL be a list of built-in rule names to switch on, by default none, and `disabled_optimizer_rules` a list of built-in rule names to switch off, by default none, which keeps `AggregateOptionalMatches`, `WeightedRecursiveWalks`, `TopKBoundaryFlatten`, `DegreeMomentEstimates`, `ClosureSampleEstimates`, `NegatedEdgeDensity`, `MaskedCorrelatedDomains`, `MaskedClosingBuilds`, `MergePassThroughMatches`, `UnrollShortWalks`, `CorrelatedKeyMasks` and `MultiTableRelCounts` on; a name in both lists is invalid. Invalid values SHALL fail with `LBJ-python-invalid-argument` before anything is opened.

#### Scenario: Options reach the engine
- **WHEN** databases are opened with `threads=2` and `codegen="interpreted"`, without `codegen`, and with `codegen="adaptive"`
- **THEN** the first runs queries with two workers and without compiled stages, and the second and third in adaptive mode, compiling a query part in the background once it has run long enough

#### Scenario: Invalid modes and rules
- **WHEN** a database is opened with `codegen="fast"`, with `codegen="eager"`, with `optimizer_rules=["TimeRespectingOrderedSteps"]`, and with `optimizer_rules=["NoSuchRule"]`
- **THEN** the third opens with that rule on; the others fail with `LBJ-python-invalid-argument` listing the accepted modes or opt-in rules, and no session is opened

#### Scenario: A rule on by default switches off
- **WHEN** a database over the bulk fixture is opened with default options and another with `disabled_optimizer_rules=["WeightedRecursiveWalks"]`, and each explains and runs a count over a variable-length `knows` pattern
- **THEN** only the first explain shows `weighted-walks`, both counts are equal, and a name in both lists, an unknown name or a repeated name opens nothing
