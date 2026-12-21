package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.Multiplicity;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerTrace;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassContext;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The default step {@code UniqueKeysByMultiplicity} (optimizer rules spec "Unique keys by
 * multiplicity rule"): a hash join whose build extends a filtered person to the comments it created
 * over a {@code MANY_ONE} relationship is marked, keeps the join order and rows of the sequence
 * without the step at one and several workers, and fails with the duplicate-key error when the data
 * breaks the declaration, where the sequence without the step still answers.
 */
@Timeout(300)
class UniqueKeysByMultiplicityTest {

  private static final int PERSONS = 200;
  private static final int COMMENTS = 4_000;

  private static final PassSequence RULE = PassSequence.nativeOrder();

  /** The default sequence with the step replaced by one that returns its input. */
  private static final PassSequence WITHOUT =
      PassSequence.nativeOrder()
          .replace(
              "UniqueKeysByMultiplicity",
              new OptimizerPass() {
                @Override
                public String nativeName() {
                  return "UniqueKeysByMultiplicity";
                }

                @Override
                public boolean isNative() {
                  return false;
                }

                @Override
                public Status status() {
                  return Status.PLACEHOLDER;
                }

                @Override
                public LogicalOperator apply(LogicalOperator root, PassContext context) {
                  return root;
                }
              });

  /** The selective person filter puts the persons on the build side, keyed by the comment. */
  static final String CREATED =
      "MATCH (p:Person)<-[:hasCreator]-(c:Comment)"
          + " WHERE p.name = 'name3' AND c.content CONTAINS 'z' RETURN p.id, c.id";

  /** Comment {@code c} was created by person {@code c % 100}; persons share names modulo 50. */
  static InMemoryStorage storage(boolean breakDeclaration) {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .node(
                "Comment",
                "id",
                property("id", LogicalTypeId.INT64),
                property("content", LogicalTypeId.STRING))
            .rel(
                "hasCreator",
                "Comment",
                "Person",
                TestCatalog.StoredDirections.BOTH,
                Multiplicity.MANY,
                Multiplicity.ONE);
    Object[] personIds = new Object[PERSONS];
    Object[] names = new Object[PERSONS];
    for (int p = 0; p < PERSONS; p++) {
      personIds[p] = (long) p;
      names[p] = "name" + p % 50;
    }
    Object[] commentIds = new Object[COMMENTS];
    Object[] contents = new Object[COMMENTS];
    for (int c = 0; c < COMMENTS; c++) {
      commentIds[c] = 1_000_000L + c;
      contents[c] = c % 3 == 0 ? "xyz" + c : "abc" + c;
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", personIds)
            .column("Person", "name", names)
            .column("Comment", "id", commentIds)
            .column("Comment", "content", contents);
    for (int c = 0; c < COMMENTS; c++) {
      tables.edge("hasCreator", c, c % 100);
    }
    if (breakDeclaration) {
      // Comment 3 (content "xyz3", created by person 3 named name3) gets a second creator of
      // that name, so the build sees comment 3 twice.
      tables.edge("hasCreator", 3, 53);
    }
    return InMemoryStorage.of(tables.build());
  }

  private static OptimizedPlan optimize(InMemoryStorage storage, PassSequence sequence) {
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    BoundStatement bound =
        Binder.bind(
            Parser.parseQuery(CREATED).getFirst(),
            storage.catalog(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator(),
            ParameterValues.empty(),
            "UTC");
    return Optimizer.optimize(
        bound, Planner.plan(bound), Optional.of(statistics), statistics.snapshotId(), sequence);
  }

  private static List<List<Object>> run(
      InMemoryStorage storage, PassSequence sequence, int threads) {
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                    storage,
                    InMemoryStatistics.of(storage),
                    CREATED,
                    ExecutionOptions.withThreads(threads),
                    CodegenOptions.defaults(),
                    sequence)
                .rows());
    rows.sort(Comparator.comparing(Object::toString));
    return rows;
  }

  /** Every hash join's keys and side leaves, in pre-order: the join order of the plan. */
  private static List<String> joins(LogicalOperator operator, List<String> out) {
    if (operator instanceof LogicalOperator.HashJoin join) {
      out.add(
          join.joinNodeIds() + " probe " + leaves(join.probe()) + " build " + leaves(join.build()));
    }
    for (LogicalOperator child : operator.children()) {
      joins(child, out);
    }
    return out;
  }

  private static String leaves(LogicalOperator operator) {
    if (operator instanceof LogicalOperator.ScanNodeTable scan) {
      return scan.node().uniqueName();
    }
    StringBuilder out = new StringBuilder();
    for (LogicalOperator child : operator.children()) {
      out.append(leaves(child));
    }
    return out.toString();
  }

  private static List<String> ruleReasons(OptimizedPlan plan) {
    for (OptimizerTrace.Entry entry : plan.trace().entries()) {
      if (entry.name().equals("UniqueKeysByMultiplicity")) {
        return entry.reasons();
      }
    }
    throw new AssertionError("the rule is not in the trace:\n" + plan.trace().render());
  }

  @Test
  void aBuildKeyUniqueByMultiplicityKeepsTheJoinOrderAndTheRows() {
    InMemoryStorage storage = storage(false);
    OptimizedPlan nativePlan = optimize(storage, WITHOUT);
    OptimizedPlan rulePlan = optimize(storage, RULE);
    assertEquals(
        List.of("HASH_JOIN[c._ID]: build key unique by multiplicity"),
        ruleReasons(rulePlan),
        rulePlan.trace().render());
    List<String> order = joins(nativePlan.plan().root(), new ArrayList<>());
    assertFalse(order.isEmpty(), nativePlan.trace().render());
    assertEquals(order, joins(rulePlan.plan().root(), new ArrayList<>()));
    List<List<Object>> expected = run(storage, WITHOUT, 1);
    // Persons 3 and 53 are named name3 and created 14 and 13 comments containing 'z'.
    assertEquals(27, expected.size());
    for (int threads : new int[] {1, 4}) {
      assertEquals(expected, run(storage, RULE, threads), threads + " workers");
    }
  }

  @Test
  void dataThatBreaksTheDeclarationFailsWithTheDuplicateKeyError() {
    InMemoryStorage storage = storage(true);
    assertEquals(1, ruleReasons(optimize(storage, RULE)).size());
    List<List<Object>> rows = run(storage, WITHOUT, 1);
    assertTrue(rows.contains(List.of(53L, 1_000_003L)), rows.toString());
    for (int threads : new int[] {1, 4}) {
      RuntimeException failure =
          assertThrows(RuntimeException.class, () -> run(storage, RULE, threads));
      assertEquals(
          QueryExecutionException.JOIN_DUPLICATE_KEY, diagnosticId(failure), failure.toString());
    }
  }

  private static String diagnosticId(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof QueryExecutionException execution) {
        return execution.diagnosticId();
      }
    }
    return null;
  }
}
