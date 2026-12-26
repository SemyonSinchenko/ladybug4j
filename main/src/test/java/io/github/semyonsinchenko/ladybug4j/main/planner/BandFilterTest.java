package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The band pre-filter (processor pipeline-runtime spec "Band pre-filter under a filter chain"):
 * error-free conjuncts that bound a value of an unflat group from both sides by flat values plan a
 * band under the filter chain, which returns the rows of the same query written so no band can be
 * derived, at one and several workers and in every compilation mode, over nulls, ties, mirrored
 * operands and windows whose bound leaves the {@code long} range; the filters above it then
 * evaluate fewer rows. A chain with a conjunct that may raise, or a value bounded from one side
 * only, plans no band.
 */
@Timeout(300)
class BandFilterTest {

  private static final int ACCOUNTS = 500;
  private static final long EPOCH_2024 = 1_704_067_200_000_000L;
  private static final long HOUR = 3_600_000_000L;

  private static final InMemoryStorage STORAGE = storage(ACCOUNTS);
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  /** The b01 relay pair: a later transfer out of the receiver within six hours. */
  static final String RELAY =
      "MATCH (a:Account)-[t1:Transfer]->(b:Account)-[t2:Transfer]->(c:Account)"
          + " WHERE t2.ts > t1.ts AND t2.ts - t1.ts < INTERVAL('6 hours')"
          + " AND t2.amount < t1.amount RETURN count(*)";

  /** {@link #RELAY} with the window as a negation, which bounds nothing. */
  static final String RELAY_REFERENCE =
      "MATCH (a:Account)-[t1:Transfer]->(b:Account)-[t2:Transfer]->(c:Account)"
          + " WHERE t2.ts > t1.ts AND NOT (t2.ts - t1.ts >= INTERVAL('6 hours'))"
          + " AND t2.amount < t1.amount RETURN count(*)";

  /** The b02 fan-in: both transfers into one account, the bounded side on the right. */
  static final String FAN_IN =
      "MATCH (s:Account)-[t1:Transfer]->(m:Account)<-[t2:Transfer]-(o:Account)"
          + " WHERE t2.ts >= t1.ts AND t2.ts - t1.ts < INTERVAL('1 hour')"
          + " RETURN m.id, count(*)";

  static final String FAN_IN_REFERENCE =
      "MATCH (s:Account)-[t1:Transfer]->(m:Account)<-[t2:Transfer]-(o:Account)"
          + " WHERE NOT (t2.ts < t1.ts) AND NOT (t2.ts - t1.ts >= INTERVAL('1 hour'))"
          + " RETURN m.id, count(*)";

  /** Days between dates, mirrored operands and a literal on the left. */
  static final String DAYS =
      "MATCH (a:Account)-[t1:Transfer]->(b:Account)-[t2:Transfer]->(c:Account)"
          + " WHERE t1.d <= t2.d AND 2 >= t2.d - t1.d RETURN count(*)";

  static final String DAYS_REFERENCE =
      "MATCH (a:Account)-[t1:Transfer]->(b:Account)-[t2:Transfer]->(c:Account)"
          + " WHERE NOT (t1.d > t2.d) AND NOT (2 < t2.d - t1.d) RETURN count(*)";

  /** A window so wide that its upper bound leaves the long range for every row. */
  static final String WIDE =
      "MATCH (a:Account)-[t1:Transfer]->(b:Account)-[t2:Transfer]->(c:Account)"
          + " WHERE t2.ts > t1.ts AND t2.ts - t1.ts < INTERVAL('100000000 days')"
          + " RETURN count(*)";

  static final String WIDE_REFERENCE =
      "MATCH (a:Account)-[t1:Transfer]->(b:Account)-[t2:Transfer]->(c:Account)"
          + " WHERE t2.ts > t1.ts RETURN count(*)";

  /**
   * {@code accounts} accounts with 3 to 22 transfers each at hourly-spread timestamps (one in
   * eleven null), amounts with ties, and dates.
   */
  static InMemoryStorage storage(int accounts) {
    TestCatalog schema =
        new TestCatalog()
            .node("Account", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "Transfer",
                "Account",
                "Account",
                property("ts", LogicalTypeId.TIMESTAMP),
                property("amount", LogicalTypeId.INT64),
                property("d", LogicalTypeId.DATE));
    Object[] ids = new Object[accounts];
    for (int account = 0; account < accounts; account++) {
      ids[account] = (long) account;
    }
    InMemoryTables.Builder tables = InMemoryTables.builder(schema).column("Account", "id", ids);
    long edge = 0;
    for (int account = 0; account < accounts; account++) {
      for (int out = 0; out < 3 + account % 20; out++) {
        long target = (account * 37L + out * 101L) % accounts;
        long hours = (edge * 7_919L) % 400;
        tables.edge(
            "Transfer",
            account,
            target,
            edge % 11 == 5 ? null : EPOCH_2024 + hours * HOUR + (edge % 3) * 60_000_000L,
            (edge * 104_729L) % 50,
            edge % 13 == 4 ? null : LocalDate.of(2024, 1, 1).plusDays(hours / 24));
        edge++;
      }
    }
    return InMemoryStorage.of(tables.build());
  }

  private static InMemoryQueries.Outcome run(String query, int threads, CodegenOptions codegen) {
    return InMemoryQueries.execute(
        STORAGE, STATISTICS, query, ExecutionOptions.withThreads(threads), codegen);
  }

  private static List<PhysicalOperator> bands(InMemoryQueries.Outcome outcome) {
    return outcome.plan().pipelines().stream()
        .flatMap(pipeline -> pipeline.operators().stream())
        .filter(operator -> operator.describe().startsWith("band "))
        .toList();
  }

  /** The conjunct rows evaluated by the filters other than bands. */
  private static long filterRows(InMemoryQueries.Outcome outcome) {
    long rows = 0;
    for (var pipeline : outcome.plan().pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        if (operator.type() == PhysicalOperatorType.FILTER
            && !operator.describe().startsWith("band ")) {
          rows += outcome.profile().get(QueryProfile.Metric.SCALAR_ROWS, operator.id());
        }
      }
    }
    return rows;
  }

  private static void assertSameRows(String query, String reference) {
    InMemoryQueries.Outcome banded = run(query, 1, CodegenOptions.defaults());
    assertFalse(bands(banded).isEmpty(), banded.plan().explain());
    InMemoryQueries.Outcome plain = run(reference, 1, CodegenOptions.defaults());
    assertTrue(bands(plain).isEmpty(), plain.plan().explain());
    List<List<Object>> expected = sorted(plain.rows());
    assertFalse(expected.isEmpty());
    for (int threads : new int[] {1, 4}) {
      for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
        assertEquals(
            expected,
            sorted(run(query, threads, CodegenOptions.defaults().withMode(mode)).rows()),
            query + " at " + threads + " workers in " + mode);
      }
    }
  }

  private static List<List<Object>> sorted(List<List<Object>> rows) {
    return rows.stream().sorted(java.util.Comparator.comparing(Object::toString)).toList();
  }

  @Test
  void aTimestampWindowPlansABandWithTheSameRows() {
    assertSameRows(RELAY, RELAY_REFERENCE);
    InMemoryQueries.Outcome banded = run(RELAY, 1, CodegenOptions.defaults());
    String band = bands(banded).getFirst().describe();
    assertTrue(band.contains("t2.ts") && band.contains("t1.ts"), band);
    long plain = filterRows(run(RELAY_REFERENCE, 1, CodegenOptions.defaults()));
    long narrowed = filterRows(banded);
    assertTrue(narrowed * 4 < plain, "band " + narrowed + " against plain " + plain);
  }

  @Test
  void aMirroredWindowBoundsTheOtherRelationship() {
    assertSameRows(FAN_IN, FAN_IN_REFERENCE);
  }

  @Test
  void aDateDifferenceWithMirroredOperandsPlansABand() {
    assertSameRows(DAYS, DAYS_REFERENCE);
  }

  @Test
  void aWindowBoundBeyondTheLongRangeOpensItsSide() {
    assertSameRows(WIDE, WIDE_REFERENCE);
  }

  @Test
  void aConjunctThatMayRaiseOrAOneSidedBoundPlansNoBand() {
    String raising =
        "MATCH (a:Account)-[t1:Transfer]->(b:Account)-[t2:Transfer]->(c:Account)"
            + " WHERE t2.ts > t1.ts AND t2.ts - t1.ts < INTERVAL('6 hours')"
            + " AND t2.amount * 1000 > t1.amount RETURN count(*)";
    assertTrue(bands(run(raising, 1, CodegenOptions.defaults())).isEmpty());
    String oneSided =
        "MATCH (a:Account)-[t1:Transfer]->(b:Account)-[t2:Transfer]->(c:Account)"
            + " WHERE t2.ts > t1.ts AND t2.amount < t1.amount RETURN count(*)";
    assertTrue(bands(run(oneSided, 1, CodegenOptions.defaults())).isEmpty());
  }
}
