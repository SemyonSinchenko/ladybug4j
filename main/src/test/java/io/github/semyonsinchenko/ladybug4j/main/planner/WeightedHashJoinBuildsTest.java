package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Weighted hash-join builds (optimizer rules spec "Weighted recursive walks rule", id-hash-join
 * spec "Weighted join builds"): a hash join on a multiplicity-honouring path whose build carries
 * walk counts stores each build tuple once with its count as a weight, and its probe emits a
 * match's weight as the multiplicity of the match's batch. Each query returns the rows of the
 * native plan, which stores one entry per walk, in interpreted and generated mode at one and
 * several workers. A recursive pattern cannot appear in an optional match or an existence subquery,
 * and no planned join batches the flat matches of a weighted build, so left, mark, count and
 * batched probes over weighted builds are covered by the processor's {@code WeightedJoinBuildTest}.
 */
@Timeout(300)
class WeightedHashJoinBuildsTest {

  private static final InMemoryStorage STORAGE = WeightedRecursiveWalksTest.STORAGE;
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);
  private static final PassSequence RULE =
      OptimizerRules.only(List.of("WeightedRecursiveWalks")).sequence();

  private static InMemoryQueries.Outcome run(
      String query, PassSequence sequence, int threads, CodegenOptions codegen) {
    return InMemoryQueries.execute(
        STORAGE, STATISTICS, query, ExecutionOptions.withThreads(threads), codegen, sequence);
  }

  private static List<List<Object>> sorted(List<List<Object>> rows) {
    List<List<Object>> copy = new ArrayList<>(rows);
    copy.sort(Comparator.comparing(Object::toString));
    return copy;
  }

  /**
   * Runs {@code query} natively and with the rule at 1 and 4 workers, interpreted and generated,
   * and compares the rows, in order when {@code ordered}; {@code weighted} is whether a build is
   * weighted.
   */
  private static void assertSameRows(String query, boolean weighted, boolean ordered) {
    InMemoryQueries.Outcome nativePlan =
        run(query, PassSequence.nativeOrder(), 1, CodegenOptions.defaults());
    String nativeExplain = nativePlan.plan().explain();
    assertFalse(nativeExplain.contains(" weighted"), nativeExplain);
    List<List<Object>> expected = ordered ? nativePlan.rows() : sorted(nativePlan.rows());
    for (CodegenOptions.Mode mode :
        new CodegenOptions.Mode[] {CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER}) {
      for (int threads : new int[] {1, 4}) {
        InMemoryQueries.Outcome ruled =
            run(query, RULE, threads, CodegenOptions.defaults().withMode(mode));
        String explain = ruled.plan().explain();
        assertEquals(weighted, explain.contains(" weighted"), explain);
        List<List<Object>> rows = ordered ? ruled.rows() : sorted(ruled.rows());
        assertEquals(
            expected, rows, query + " " + mode + " at " + threads + " workers\n" + explain);
      }
    }
  }

  @Test
  void aTopKOverAWeightedBuildKeepsEveryWalksRow() {
    assertSameRows(WeightedRecursiveWalksTest.RECENT_COMMENTS, true, true);
  }

  @Test
  void aTopKWithTiesSeesEveryCopy() {
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
            + " WHERE f.id <> 7 RETURN c.day ORDER BY c.day DESC LIMIT 37",
        true,
        true);
  }

  @Test
  void countsAndSumsWeighEachMatch() {
    assertSameRows(WeightedRecursiveWalksTest.COMMENTS_PER_FRIEND, true, true);
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
            + " RETURN count(*), sum(c.id), sum(f.id), min(c.day), avg(c.day)",
        true,
        false);
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
            + " RETURN c.day, count(*), sum(f.id)",
        true,
        false);
  }

  @Test
  void plainRowsRepeatEachMatchByItsWeight() {
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
            + " WHERE c.day = 3 RETURN f.id, c.id",
        true,
        false);
  }

  @Test
  void aLimitAboveTheJoinKeepsCopies() {
    // The limit exceeds every row, so the rows are deterministic.
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
            + " WITH f, c LIMIT 100000 RETURN count(*)",
        false,
        false);
  }
}
