package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.RecursivePath;
import io.github.semyonsinchenko.ladybug4j.binder.UnsupportedCasts;
import io.github.semyonsinchenko.ladybug4j.binder.UnsupportedExpressions;
import io.github.semyonsinchenko.ladybug4j.binder.UnsupportedLiterals;
import io.github.semyonsinchenko.ladybug4j.binder.UnsupportedPatterns;
import io.github.semyonsinchenko.ladybug4j.binder.UnsupportedTypes;
import io.github.semyonsinchenko.ladybug4j.catalog.ExtensionTypes;
import io.github.semyonsinchenko.ladybug4j.catalog.NestedTypes;
import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.expression.CaseExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.LambdaParamEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ListLambdaEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.PathExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.PatternExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.function.ArbitraryUserFunctions;
import io.github.semyonsinchenko.ladybug4j.function.ExtensionFunctions;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.UnsupportedBuiltin;
import io.github.semyonsinchenko.ladybug4j.main.DdlExecution;
import io.github.semyonsinchenko.ladybug4j.main.LadybugSupportRegistry;
import io.github.semyonsinchenko.ladybug4j.main.WritePath;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointApplication;
import io.github.semyonsinchenko.ladybug4j.storage.Spilling;
import io.github.semyonsinchenko.ladybug4j.storage.wal.WalReplayer;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Table-driven audit of the proposal-named placeholder inventory (design D9). Every deferred area
 * resolves to exactly one correctly located registry entry and every callable path fails through
 * the stable UnsupportedFeatureException before any side effect.
 */
class ProposalPlaceholderAuditTest {

  private record Row(
      String proposalArea, String area, String diagnosticId, Runnable callablePath) {}

  private static final SourceRef EXPRESSION_SOURCE = new SourceRef(0, 1, 1, 0, "x");

  private static final Row[] ROWS = {
    new Row(
        "writes (API surface)",
        "main",
        "LBJ-main-write-path",
        () -> WritePath.write("CREATE NODE TABLE t(id INT64)", Path.of("unused"))),
    new Row(
        "writes (storage layer)",
        "storage",
        "LBJ-storage-write-path",
        () ->
            io.github.semyonsinchenko.ladybug4j.storage.WritePath.writeRow(
                1L, new Object[] {1L}, Path.of("unused"))),
    new Row(
        "writes (transaction layer)",
        "transaction",
        "LBJ-transaction-write-behavior",
        io.github.semyonsinchenko.ladybug4j.transaction.Transaction::beginWrite),
    new Row(
        "hash joins on non-ID keys or of non-INNER type",
        "processor",
        "LBJ-processor-hash-join",
        () -> io.github.semyonsinchenko.ladybug4j.processor.HashJoin.reject("audit")),
    new Row(
        "semi masks of path or node-ID-list keys and non-scan targets",
        "processor",
        "LBJ-processor-semi-masker",
        () -> io.github.semyonsinchenko.ladybug4j.processor.SemiMasker.reject("audit")),
    new Row(
        "worst-case-optimal intersect",
        "processor",
        "LBJ-processor-intersect",
        () -> io.github.semyonsinchenko.ladybug4j.processor.Intersect.reject("audit")),
    new Row(
        "cross product",
        "processor",
        "LBJ-processor-cross-product",
        () -> io.github.semyonsinchenko.ladybug4j.processor.CrossProduct.reject("audit")),
    new Row(
        "aggregates (stage 22)",
        "processor",
        "LBJ-processor-aggregate",
        () -> io.github.semyonsinchenko.ladybug4j.processor.Aggregate.reject("audit")),
    new Row(
        "distinct (stage 22)",
        "processor",
        "LBJ-processor-distinct",
        () -> io.github.semyonsinchenko.ladybug4j.processor.Distinct.reject("audit")),
    new Row(
        "order-by and top-k (stage 22)",
        "processor",
        "LBJ-processor-order-by",
        () -> io.github.semyonsinchenko.ladybug4j.processor.OrderBy.reject("audit")),
    new Row(
        "relationship-table count (stage 22)",
        "processor",
        "LBJ-processor-count-rel-table",
        () -> io.github.semyonsinchenko.ladybug4j.processor.CountRelTable.reject("audit")),
    new Row(
        "secondary-index scan",
        "processor",
        "LBJ-processor-secondary-index-scan",
        () -> io.github.semyonsinchenko.ladybug4j.processor.SecondaryIndexScan.reject("audit")),
    new Row(
        "factorized accumulate",
        "processor",
        "LBJ-processor-accumulate-factorized",
        () -> io.github.semyonsinchenko.ladybug4j.processor.FactorizedAccumulate.reject("audit")),
    new Row(
        "DDL execution",
        "main",
        "LBJ-main-ddl-execution",
        () -> DdlExecution.execute("DROP NODE TABLE t", Path.of("unused"))),
    new Row(
        "checkpoint application",
        "storage",
        "LBJ-storage-checkpoint-application",
        () -> CheckpointApplication.apply(Path.of("unused"))),
    new Row(
        "WAL replay",
        "storage",
        "LBJ-storage-wal-replay",
        () -> WalReplayer.replay(Path.of("unused"))),
    new Row("spilling", "storage", "LBJ-storage-spilling", () -> Spilling.spill(Path.of("unused"))),
    new Row(
        "recursive paths",
        "binder",
        "LBJ-binder-recursive-path",
        () -> RecursivePath.reject("()*")),
    new Row(
        "binder operators outside the benchmark subset",
        "binder",
        "LBJ-binder-unsupported-expressions",
        () -> UnsupportedExpressions.reject("OR")),
    new Row(
        "binder literal types outside the benchmark subset",
        "binder",
        "LBJ-binder-unsupported-literals",
        () -> UnsupportedLiterals.reject("1.5")),
    new Row(
        "binder runtime casts",
        "binder",
        "LBJ-binder-unsupported-casts",
        () -> UnsupportedCasts.reject("CAST")),
    new Row(
        "binder operations over non-benchmark types",
        "binder",
        "LBJ-binder-unsupported-types",
        () -> UnsupportedTypes.reject("TIMESTAMP")),
    new Row(
        "binder pattern forms",
        "binder",
        "LBJ-binder-unsupported-patterns",
        () -> UnsupportedPatterns.reject("several inline properties")),
    new Row(
        "nested types", "catalog", "LBJ-catalog-nested-types", () -> NestedTypes.reject("STRUCT")),
    new Row(
        "extension types",
        "catalog",
        "LBJ-catalog-extension-types",
        () -> ExtensionTypes.reject("HNSW")),
    new Row(
        "extension functions",
        "function",
        "LBJ-function-extension-functions",
        () -> ExtensionFunctions.reject("my_ext_func")),
    new Row(
        "arbitrary UDFs",
        "function",
        "LBJ-function-arbitrary-user-functions",
        () -> ArbitraryUserFunctions.reject("my_udf")),
    new Row(
        "table functions",
        "function",
        "LBJ-function-table-functions",
        () -> FunctionRegistry.builtIn().tableFunction("show_tables")),
    new Row(
        "natively known built-ins outside the benchmark subset",
        "function",
        "LBJ-function-unsupported-builtin",
        () -> UnsupportedBuiltin.reject("LOWER")),
    new Row(
        "expression CASE ... ELSE evaluators",
        "expression",
        "LBJ-expression-case-else",
        () -> CaseExpressionEvaluator.reject(EXPRESSION_SOURCE)),
    new Row(
        "expression path evaluators",
        "expression",
        "LBJ-expression-path",
        () -> PathExpressionEvaluator.reject(EXPRESSION_SOURCE)),
    new Row(
        "expression node and rel pattern evaluators",
        "expression",
        "LBJ-expression-node-rel",
        () -> PatternExpressionEvaluator.reject(EXPRESSION_SOURCE)),
    new Row(
        "expression lambda parameter evaluators",
        "expression",
        "LBJ-expression-lambda-param",
        () -> LambdaParamEvaluator.reject(EXPRESSION_SOURCE)),
    new Row(
        "expression list lambda evaluators",
        "expression",
        "LBJ-expression-list-lambda",
        () -> ListLambdaEvaluator.reject(EXPRESSION_SOURCE)),
    new Row(
        "unsupported statements",
        "parser",
        "LBJ-parser-unsupported-statements",
        () -> Parser.parseQuery("CREATE NODE TABLE T(id INT64, PRIMARY KEY(id))")),
    new Row(
        "unsupported clauses (writes are never dropped)",
        "parser",
        "LBJ-parser-unsupported-clauses",
        () -> Parser.parseQuery("MATCH (a:Person) SET a.x = 1 RETURN a")),
    new Row(
        "unsupported patterns",
        "parser",
        "LBJ-parser-unsupported-patterns",
        () -> Parser.parseQuery("MATCH (a)-[:knows*1..2]->(b) RETURN b")),
    new Row(
        "unsupported expressions",
        "parser",
        "LBJ-parser-unsupported-expressions",
        () -> Parser.parseQuery("MATCH (a) RETURN a.x + 1")),
    new Row(
        "planner recursive and shortest paths",
        "planner",
        "LBJ-planner-unsupported-plans",
        () -> Planner.requireSupported(LogicalOperatorType.RECURSIVE_EXTEND)),
    new Row(
        "planner subqueries",
        "planner",
        "LBJ-planner-unsupported-plans",
        () -> Planner.requireSupported(LogicalOperatorType.EXPRESSIONS_SCAN)),
    new Row(
        "planner UNWIND",
        "planner",
        "LBJ-planner-unsupported-plans",
        () -> Planner.requireSupported(LogicalOperatorType.UNWIND)),
    new Row(
        "planner UNION",
        "planner",
        "LBJ-planner-unsupported-plans",
        () -> Planner.requireSupported(LogicalOperatorType.UNION_ALL)),
    new Row(
        "planner table functions",
        "planner",
        "LBJ-planner-unsupported-plans",
        () -> Planner.requireSupported(LogicalOperatorType.TABLE_FUNCTION_CALL)),
    new Row(
        "planner DDL",
        "planner",
        "LBJ-planner-unsupported-plans",
        () -> Planner.requireSupported(LogicalOperatorType.CREATE_TABLE)),
    new Row(
        "planner write plans",
        "planner",
        "LBJ-planner-unsupported-plans",
        () -> Planner.requireSupported(LogicalOperatorType.INSERT)),
    new Row(
        "planner optimizer-only operators",
        "planner",
        "LBJ-planner-unsupported-plans",
        () -> Planner.requireSupported(LogicalOperatorType.SEMI_MASKER)),
    new Row(
        "planner non-inner joins",
        "planner",
        "LBJ-planner-unsupported-plans",
        ProposalPlaceholderAuditTest::validateLeftJoin),
  };

  /** Query 2's reference plan with its hash join turned into a left join. */
  private static void validateLeftJoin() {
    BoundStatement statement =
        Binder.bind(
            BinderFixtures.parse("MATCH (p:Person)<-[:postHasCreator]-(post:Post) RETURN post.ID"),
            BinderFixtures.benchmarkSnapshot(),
            FunctionRegistry.builtIn());
    LogicalPlan plan = Planner.plan(statement);
    int joinId = 0;
    while (!(plan.operator(joinId) instanceof HashJoin)) {
      joinId++;
    }
    HashJoin join = (HashJoin) plan.operator(joinId);
    HashJoin left =
        new HashJoin(
            join.joinNodeIds(),
            JoinType.LEFT,
            join.sipInfo(),
            join.probe(),
            join.build(),
            join.alternatives(),
            null);
    PlanValidator.validate(
        PlanRewrites.replace(plan, joinId, left), statement, PlanValidator.Checkpoint.FACTORIZED);
  }

  @Test
  void everyProposalPlaceholderAreaResolvesToOneCorrectlyLocatedEntry(@TempDir Path tempDir) {
    SupportRegistry registry = LadybugSupportRegistry.build();
    for (Row row : ROWS) {
      SupportEntry entry = registry.byDiagnosticId(row.diagnosticId());
      assertEquals(row.area, entry.area(), row.proposalArea() + ": wrong location");
      assertTrue(
          entry.status()
                  == io.github.semyonsinchenko.ladybug4j.common.contract.SupportStatus.PLACEHOLDER
              || entry.status()
                  == io.github.semyonsinchenko.ladybug4j.common.contract.SupportStatus.PARTIAL,
          row.proposalArea() + ": deferred areas must be PLACEHOLDER or bounded PARTIAL");
      if (entry.status()
          == io.github.semyonsinchenko.ladybug4j.common.contract.SupportStatus.PLACEHOLDER) {
        assertEquals(
            "", entry.supportedScope(), row.proposalArea() + ": placeholders claim no scope");
      }
    }
  }

  @Test
  void everyCallablePlaceholderPathFailsThroughTheStableError() {
    for (Row row : ROWS) {
      UnsupportedFeatureException failure =
          assertThrows(
              UnsupportedFeatureException.class, row.callablePath()::run, row.proposalArea());
      assertEquals(row.diagnosticId(), failure.diagnosticId(), row.proposalArea());
    }
  }

  /**
   * Native optimizer passes stage 17 leaves as placeholders: they cannot fail, since skipping them
   * preserves results, so they are audited as disclosed no-ops instead of failing paths.
   */
  private static final java.util.List<String> OPTIMIZER_PLACEHOLDER_PASSES =
      java.util.List.of(
          "CorrelatedSubqueryUnnestSolver",
          "UnwindDedupOptimizer",
          "ForeignJoinPushDownOptimizer",
          "GroupKeyPredicatePushDownOptimizer",
          "OrderByPushDownOptimizer",
          "AggKeyDependencyOptimizer");

  @Test
  void everyOptimizerPlaceholderPassIsADisclosedNoOp() {
    SupportRegistry registry = LadybugSupportRegistry.build();
    BoundStatement statement =
        Binder.bind(
            BinderFixtures.parse("MATCH (p:Person)<-[:postHasCreator]-(post:Post) RETURN post.ID"),
            BinderFixtures.benchmarkSnapshot(),
            FunctionRegistry.builtIn());
    io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator root =
        Planner.plan(statement).root();
    io.github.semyonsinchenko.ladybug4j.optimizer.PassContext context =
        io.github.semyonsinchenko.ladybug4j.optimizer.PassContext.create(
            statement, java.util.Optional.empty(), 0);
    for (String name : OPTIMIZER_PLACEHOLDER_PASSES) {
      java.util.List<SupportEntry> entries =
          registry.area("optimizer").stream().filter(e -> e.contract().equals(name)).toList();
      assertEquals(1, entries.size(), name);
      assertEquals(
          io.github.semyonsinchenko.ladybug4j.common.contract.SupportStatus.PLACEHOLDER,
          entries.getFirst().status(),
          name);
      assertEquals("", entries.getFirst().supportedScope(), name);
      int positions = 0;
      for (io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass pass :
          io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence.nativeOrder().passes()) {
        if (pass.nativeName().equals(name)) {
          positions++;
          assertEquals(
              io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass.Status.PLACEHOLDER,
              pass.status(),
              name);
          assertTrue(pass.apply(root, context) == root, name + " returns its input");
        }
      }
      assertEquals(1, positions, name);
    }
  }

  @Test
  void theSharedHelperRejectsImplementedContracts() {
    SupportEntry implemented =
        io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented(
            "common",
            "InternalId",
            "LBJ-common-internal-id",
            java.util.Set.of(),
            "v0.21.1 AoS bytes");
    assertThrows(IllegalStateException.class, () -> Placeholder.fail(implemented));
  }
}
