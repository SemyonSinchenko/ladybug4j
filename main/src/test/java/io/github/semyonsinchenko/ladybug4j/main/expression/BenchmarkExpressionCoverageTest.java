package io.github.semyonsinchenko.ladybug4j.main.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RandomBatch;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

/**
 * Every filter, projection, and aggregate-input expression of the 30 bound benchmark queries maps
 * to evaluators without an unsupported-feature error and evaluates, over seeded batches of the
 * benchmark schema types, to the row oracle's results. The properties, nodes, and rels each
 * expression reads are its input columns in one unflat row domain.
 */
@Timeout(600)
class BenchmarkExpressionCoverageTest {

  private static final int QUERIES = 30;

  @TestFactory
  Stream<DynamicTest> everyBenchmarkExpressionEvaluatesLikeTheRowOracle() {
    return IntStream.rangeClosed(1, QUERIES)
        .mapToObj(
            number ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(number),
                    () -> {
                      List<BoundExpression> expressions = expressions(number);
                      assertFalse(
                          expressions.isEmpty(), "q%02d has no expression".formatted(number));
                      for (BoundExpression expression : expressions) {
                        List<RandomBatch.Column> columns = new ArrayList<>();
                        for (BoundExpression leaf : BoundQueries.leaves(expression).values()) {
                          columns.add(
                              new RandomBatch.Column(leaf.uniqueName(), generatedType(leaf)));
                        }
                        Differential.Stats stats =
                            Differential.check(
                                expression,
                                columns,
                                List.of(),
                                false,
                                Differential.SEEDS,
                                UnaryOperator.identity());
                        assertTrue(stats.rows() > 0, expression.render());
                        assertEquals(0, stats.failedSeeds(), expression.render());
                      }
                    }));
  }

  @Test
  void theBenchmarkHasFiltersProjectionsAndAggregateInputs() throws Exception {
    int filters = 0;
    int projections = 0;
    int aggregateInputs = 0;
    for (int number = 1; number <= QUERIES; number++) {
      BoundQueries.Expressions expressions =
          BoundQueries.expressions(BoundQueries.bind(query(number)));
      filters += expressions.filters().size();
      projections += expressions.projections().size();
      aggregateInputs += expressions.aggregateInputs().size();
    }
    assertTrue(filters > 0 && projections > 0 && aggregateInputs > 0);
  }

  private static List<BoundExpression> expressions(int number) throws Exception {
    return BoundQueries.expressions(BoundQueries.bind(query(number))).all();
  }

  private static String query(int number) throws Exception {
    return Files.readString(
        BinderFixtures.repositoryRoot()
            .resolve("benchmark/harness/workload/queries/q%02d.cypher".formatted(number)));
  }

  /** Node and rel leaves are read as their internal IDs. */
  private static LogicalTypeId generatedType(BoundExpression leaf) {
    LogicalTypeId type = leaf.type().id();
    return type == LogicalTypeId.NODE || type == LogicalTypeId.REL
        ? LogicalTypeId.INTERNAL_ID
        : type;
  }
}
