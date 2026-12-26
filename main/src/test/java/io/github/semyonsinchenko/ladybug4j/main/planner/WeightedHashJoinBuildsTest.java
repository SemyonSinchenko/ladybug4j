package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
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
 * A weighted build may carry list payload groups; {@link #TAGGED} plans one, and its probe emits
 * each list once per match under the match's multiplicity.
 */
@Timeout(300)
class WeightedHashJoinBuildsTest {

  private static final InMemoryStorage STORAGE = WeightedRecursiveWalksTest.STORAGE;
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);
  private static final PassSequence RULE =
      OptimizerRules.only(List.of("WeightedRecursiveWalks")).sequence();

  /**
   * The storage of {@link WeightedRecursiveWalksTest} with many comments and a comment-tag
   * relationship, so the join order puts the walk side on a weighted build: person {@code p} knows
   * {@code p + 1}, {@code p + 2} and {@code p + 3}; comment {@code c} has creator {@code c % 40},
   * day {@code c * 7 % 13} and tags {@code c % 50} and {@code (3c + 1) % 50}; forum {@code f} has
   * every person {@code p} with {@code p % 6 == f} as a member.
   */
  private static final InMemoryStorage TAGGED = taggedStorage();

  private static final PlannerStatistics TAGGED_STATISTICS = InMemoryStatistics.of(TAGGED);

  /** A weighted build line whose build stores at least one list payload group. */
  private static final Pattern WEIGHTED_BUILD_WITH_LISTS =
      Pattern.compile("HASH_JOIN_BUILD [^\\n]* lists=\\[\\[[^\\n]* weighted ");

  private static InMemoryStorage taggedStorage() {
    int persons = 40;
    int comments = 4000;
    int forums = 6;
    int tags = 50;
    TestCatalog schema =
        new TestCatalog()
            .node("Person", "id", property("id", LogicalTypeId.INT64))
            .node(
                "Comment",
                "id",
                property("id", LogicalTypeId.INT64),
                property("day", LogicalTypeId.INT64))
            .node("Forum", "id", property("id", LogicalTypeId.INT64))
            .node("Tag", "id", property("id", LogicalTypeId.INT64))
            .rel("knows", "Person", "Person")
            .rel("hasCreator", "Comment", "Person")
            .rel("hasMember", "Forum", "Person")
            .rel("hasTag", "Comment", "Tag");
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", sequence(persons, 0))
            .column("Comment", "id", sequence(comments, 1000))
            .column("Comment", "day", days(comments))
            .column("Forum", "id", sequence(forums, 100))
            .column("Tag", "id", sequence(tags, 500));
    for (int p = 0; p < persons; p++) {
      for (int k = 1; k <= 3; k++) {
        if (p + k < persons) {
          tables.edge("knows", p, p + k);
        }
      }
      tables.edge("hasMember", p % forums, p);
    }
    for (int c = 0; c < comments; c++) {
      tables.edge("hasCreator", c, c % persons);
      tables.edge("hasTag", c, c % tags);
      tables.edge("hasTag", c, (c * 3 + 1) % tags);
    }
    return InMemoryStorage.of(tables.build());
  }

  private static Object[] sequence(int count, long first) {
    Object[] values = new Object[count];
    for (int i = 0; i < count; i++) {
      values[i] = first + i;
    }
    return values;
  }

  private static Object[] days(int count) {
    Object[] values = new Object[count];
    for (int i = 0; i < count; i++) {
      values[i] = (long) (i * 7 % 13);
    }
    return values;
  }

  private static InMemoryQueries.Outcome run(
      String query, PassSequence sequence, int threads, CodegenOptions codegen) {
    return run(STORAGE, STATISTICS, query, sequence, threads, codegen);
  }

  private static InMemoryQueries.Outcome run(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String query,
      PassSequence sequence,
      int threads,
      CodegenOptions codegen) {
    return InMemoryQueries.execute(
        storage, statistics, query, ExecutionOptions.withThreads(threads), codegen, sequence);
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

  /**
   * The walk side builds on the walk's end node and stores the end node's forums as a list payload
   * group; each probe match emits that list once under the match's weight, which equals the native
   * plan's one list per stored copy.
   */
  @Test
  void aWeightedBuildEmitsItsListPayloadsOncePerMatch() {
    for (String query :
        List.of(
            "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
                + "-[:hasTag]->(t:Tag), (f)<-[:hasMember]-(fo:Forum)"
                + " WHERE c.day < 9 RETURN fo.id, t.id",
            "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
                + "-[:hasTag]->(t:Tag), (f)<-[:hasMember]-(fo:Forum)"
                + " WHERE c.day < 9 RETURN fo.id, t.id, count(*), sum(c.id)")) {
      InMemoryQueries.Outcome nativePlan =
          run(
              TAGGED,
              TAGGED_STATISTICS,
              query,
              PassSequence.nativeOrder(),
              1,
              CodegenOptions.defaults());
      List<List<Object>> expected = sorted(nativePlan.rows());
      assertTrue(expected.size() > 100, query + ": " + expected.size());
      for (CodegenOptions.Mode mode :
          new CodegenOptions.Mode[] {CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER}) {
        for (int threads : new int[] {1, 4}) {
          InMemoryQueries.Outcome ruled =
              run(
                  TAGGED,
                  TAGGED_STATISTICS,
                  query,
                  RULE,
                  threads,
                  CodegenOptions.defaults().withMode(mode));
          String explain = ruled.plan().explain();
          assertTrue(WEIGHTED_BUILD_WITH_LISTS.matcher(explain).find(), explain);
          assertEquals(
              expected,
              sorted(ruled.rows()),
              query + " " + mode + " at " + threads + " workers\n" + explain);
        }
      }
    }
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
