# Proposal

Status: draft stub from change 302 (2026-12-26). Needs the maintainer's classification before any
entry is removed.

## Why

Change 302 made support coverage a rule over the exported surface: every public top-level type of an
unqualified-exported package needs exactly one entry, and entries for internal types are allowed
but no longer required. Many existing entries were added only because the old per-module scans
demanded one per public type, so they mirror classes rather than claim a capability. Removing
them changes `support-matrix.json`, the authoritative list of capability claims, so the
classification is the maintainer's call.

## Candidates

146 entries match all of: the type is not exported; status `IMPLEMENTED`; no ownership class;
the diagnostic identifier appears in no Java or Python source besides the module's catalog. Some
are still capability claims (for example the opt-in optimizer rules, which the optimization
catalog of change 325 lists, and function families); the rest are mirrors.

- `binder` (4): `BinderException`, `ConstantEvaluator`, `ConstantFolder`, `IntervalConstants`.
- `codegen` (5): `CodegenOptions`, `OrderKeyOps`, `StateOps`, `VectorFlavors`, `VectorOps`.
- `common` (12): `FormatException`, `InvalidSpillOptionsException`, `Placeholder`, `PlatformSupport`, `SpillException`, `SpillOptions`, `StableCode`, `StableCodes`, `StateOwnership`, `UnsupportedFeatureException`, `UnsupportedFormatException`, `UnsupportedPlatformException`.
- `expression` (2): `EvaluatorFamily`, `ExpressionEvaluationException`.
- `function` (30): `AggregateKind`, `AggregateOverflowException`, `AsciiCase`, `BlobUuidText`, `CastRules`, `ComparisonDefinitions`, `CountInputs`, `DateParser`, `DatetimePattern`, `DecimalText`, `DictionaryStringFilter`, `ExactScalars`, `FloatingMath`, `FloatingScalars`, `FloatingText`, `FunctionMismatchException`, `FunctionValueException`, `HashDefinitions`, `IntegerRanges`, `IntegerScalars`, `IntervalText`, `NestedFields`, `RegexFunctions`, `ScalarFunctions`, `StringKernels`, `TextFunctions`, `TimestampScalars`, `TimestampText`, `VectorHashFunctions`, `VectorKeyEquality`.
- `main` (8): `ByteSources`, `FunctionLibraries`, `LadybugSupportRegistry`, `ResultFormats`, `StartupValidator`, `StorageProviders`, `SupportMatrix`, `TemporalAdjacencyOptions`.
- `optimizer` (29): `AdaptiveConjunctOrder`, `AggregateKeysByNodeId`, `BatchAndByteJoinCost`, `BatchFlatMatches`, `BoolFoldingOptimizer`, `ClosureSampleEstimates`, `CorrelatedSubqueryUnnestSolver`, `CountExtendTrees`, `DegreeCounts`, `DegreeMomentEstimates`, `DistinctRecursiveWalks`, `FactorizationRewriter`, `GeneratedTopK`, `GroupKeyPredicatePushDownOptimizer`, `LimitPushDownOptimizer`, `NotNullAndInequalityShares`, `Optimizer`, `RemoveFactorizationRewriter`, `RemoveUnnecessaryDistinctOptimizer`, `RemoveUnnecessaryJoinOptimizer`, `RemoveUnnecessaryOrderByOptimizer`, `SeedDegreeEstimates`, `SemiMaskedJoinCost`, `SpreadFanOut`, `TimeRespectingOrderedSteps`, `TopKBoundaryFlatten`, `TopKOptimizer`, `UniqueKeysByMultiplicity`, `WeightedRecursiveWalks`.
- `parser` (38): `ArrowDirection`, `CallClause`, `ConversionException`, `ExpressionType`, `LiteralValue`, `MatchClause`, `MatchClauseType`, `NodePattern`, `ParsedCaseExpression`, `ParsedFunctionExpression`, `ParsedLambdaExpression`, `ParsedLiteralExpression`, `ParsedOperatorExpression`, `ParsedParameterExpression`, `ParsedPropertyExpression`, `ParsedSubqueryExpression`, `ParsedVariableExpression`, `ParserException`, `PatternElement`, `PatternElementChain`, `ProjectionBody`, `ProjectionItem`, `PropertyEntry`, `QueryPart`, `QueryRelType`, `ReadingClause`, `RecursiveRelPatternInfo`, `RegularQuery`, `RelPattern`, `ReturnClause`, `SingleQuery`, `SortItem`, `SourceSpan`, `StatementType`, `SubqueryType`, `UnsupportedSyntax`, `UnsupportedSyntaxException`, `UnwindClause`.
- `planner` (13): `BooleanFolding`, `CanonicalRetention`, `CorrelatedScans`, `CostBasedRetention`, `LookupJoinEstimates`, `PlanCostModel`, `PlanRewrites`, `PlanValidator`, `PlannerException`, `PredicateForms`, `RetainedPlans`, `SemiMaskTargets`, `SubgraphPlanRetention`.
- `processor` (5): `ConstantExpressionEvaluator`, `ExecutionOptions`, `PhysicalOperatorKind`, `PhysicalOperatorType`, `RegionStatusSource`.

## What Changes

- The maintainer marks each candidate as claim or mirror; remove the mirrors with their
  architecture-map rows and regenerate `support-matrix.json` and `build-manifest.json`.
- Keep every `PARTIAL` and `PLACEHOLDER` entry, every entry with an ownership class (the ownership
  test reads them), and every entry whose diagnostic is thrown or asserted.

## Non-goals

- Changing any capability level or diagnostic identifier that stays.
