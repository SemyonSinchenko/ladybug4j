package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Optimizer rules through {@link Database} over the native {@code csr-scan-db} file, whose {@code
 * knows} relationship has the {@code TIMESTAMP} property {@code ts}: rules configured per database,
 * their validation at open, the opt-in rule's plans against the default sequence's over the same
 * file, and a throwing user rule.
 */
@Timeout(300)
class OptimizerRulesDatabaseTest {

  private static final String INCREASING =
      "MATCH p = (a:person)-[:knows*2..2]->(b:person) WHERE all(i IN range(1, length(p) - 1)"
          + " WHERE properties(rels(p), 'ts')[i + 1] > properties(rels(p), 'ts')[i])";

  private static final String COUNT = INCREASING + " RETURN count(*)";

  private static final String PAIRS = INCREASING + " RETURN a.id, b.id ORDER BY a.id, b.id";

  /** A user rule that throws for a plan with a recursive extend and leaves every other plan. */
  private record NoRecursion(String name, OptimizerRule.Placement at) implements OptimizerRule {

    @Override
    public Optional<OptimizerRule.Placement> placement() {
      return Optional.of(at);
    }

    @Override
    public LogicalOperator apply(LogicalOperator root, RuleContext context) {
      if (recursive(root)) {
        throw new IllegalStateException("no recursive extends, please");
      }
      return root;
    }

    private static boolean recursive(LogicalOperator operator) {
      if (operator instanceof LogicalOperator.RecursiveExtend) {
        return true;
      }
      for (LogicalOperator child : operator.children()) {
        if (recursive(child)) {
          return true;
        }
      }
      return false;
    }
  }

  private static DatabaseOptions options(OptimizerRules rules) {
    return DatabaseOptions.defaults()
        .withExecution(ExecutionOptions.withThreads(1))
        .withOptimizerRules(rules);
  }

  private static List<String> rows(Connection connection, String query) {
    try (QueryResults.Rows result = QueryResults.materialize(connection.query(query))) {
      List<String> rows = new ArrayList<>();
      for (Object[] row : result.rows()) {
        rows.add(Arrays.toString(row));
      }
      return rows;
    }
  }

  private static String failureOfOpen(OptimizerRules rules) {
    return assertThrows(
            IllegalArgumentException.class,
            () -> Database.open(NativeFixtures.bulkDatabase(), options(rules)).close())
        .getMessage();
  }

  @Test
  void anUnknownAnchorFailsTheOpenNamingTheRuleAndTheAnchor() {
    String message =
        failureOfOpen(
            OptimizerRules.none()
                .withUserRule(
                    new NoRecursion("mine", OptimizerRule.Placement.before("NoSuchPass"))));
    assertTrue(message.contains("'mine'") && message.contains("NoSuchPass"), message);
  }

  @Test
  void aClashingOrUnknownRuleNameFailsTheOpen() {
    OptimizerRule.Placement placement = OptimizerRule.Placement.after("TopKOptimizer");
    String clash =
        failureOfOpen(
            OptimizerRules.none()
                .withUserRule(new NoRecursion("FilterPushDownOptimizer", placement)));
    assertTrue(clash.contains("'FilterPushDownOptimizer'"), clash);
    String twice =
        failureOfOpen(
            OptimizerRules.none()
                .withUserRule(new NoRecursion("mine", placement))
                .withUserRule(new NoRecursion("mine", placement)));
    assertTrue(twice.contains("'mine'"), twice);
    String unknown = failureOfOpen(OptimizerRules.of(List.of("NoSuchRule"), List.of()));
    assertTrue(
        unknown.contains("'NoSuchRule'") && unknown.contains("TimeRespectingOrderedSteps"),
        unknown);
  }

  @Test
  void theOptInRuleChangesOnlyItsOwnDatabasesPlansAndKeepsTheRows() {
    OptimizerRules ordered = OptimizerRules.of(List.of("TimeRespectingOrderedSteps"), List.of());
    try (Database plain =
            Database.open(NativeFixtures.bulkDatabase(), options(OptimizerRules.none()));
        Database marked = Database.open(NativeFixtures.bulkDatabase(), options(ordered));
        Connection plainConnection = plain.connect();
        Connection markedConnection = marked.connect()) {
      assertNotEquals(plain.optimizerSequence().steps(), marked.optimizerSequence().steps());
      for (String query : List.of(COUNT, PAIRS)) {
        String withRule = markedConnection.prepare(query).explain();
        String withoutRule = plainConnection.prepare(query).explain();
        assertTrue(withRule.contains(" orderedSteps"), withRule);
        assertFalse(withoutRule.contains("orderedSteps"), withoutRule);
        // Each database keeps planning with its own rules, whichever prepared the query first.
        assertFalse(plainConnection.prepare(query).explain().contains("orderedSteps"));
        assertTrue(markedConnection.prepare(query).explain().contains(" orderedSteps"));
        assertEquals(rows(plainConnection, query), rows(markedConnection, query), query);
      }
    }
  }

  @Test
  void aThrowingUserRuleFailsItsQueryAndTheNextQuerySucceeds() {
    OptimizerRules rules =
        OptimizerRules.none()
            .withUserRule(
                new NoRecursion("picky", OptimizerRule.Placement.after("FilterPushDownOptimizer")));
    try (Database database = Database.open(NativeFixtures.bulkDatabase(), options(rules));
        Connection connection = database.connect()) {
      RuntimeException failure =
          assertThrows(RuntimeException.class, () -> rows(connection, COUNT));
      assertTrue(
          failure.getMessage().contains("optimizer rule picky (user rule) failed"),
          failure.getMessage());
      // A query the rule leaves unchanged runs as without the rule.
      try (Database plain =
              Database.open(NativeFixtures.bulkDatabase(), options(OptimizerRules.none()));
          Connection plainConnection = plain.connect()) {
        String query =
            "MATCH (a:person)-[:knows]->(b:person) RETURN a.id, b.id ORDER BY a.id, b.id";
        assertEquals(rows(plainConnection, query), rows(connection, query));
      }
    }
  }
}
