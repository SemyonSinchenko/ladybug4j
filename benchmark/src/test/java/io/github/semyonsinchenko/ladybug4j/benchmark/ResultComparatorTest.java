package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.benchmark.ResultComparator.Expected;
import io.github.semyonsinchenko.ladybug4j.benchmark.ResultComparator.OrderKey;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.ResultHolder;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The comparison rules over hand-built rendered rows: the spec scenarios "Limit through a tie" and
 * "Any ten distinct rows", a wrong row, a wrong count, and an out-of-order row.
 */
class ResultComparatorTest {

  private static final List<OrderKey> COUNT_DESCENDING = List.of(new OrderKey(0, true));

  private static List<String> row(String... values) {
    return Arrays.asList(values);
  }

  private static Optional<String> compare(
      Expected expected, List<Expected> companions, List<List<String>> actual) {
    Map<String, Expected> entries = new java.util.HashMap<>();
    entries.put(expected.name(), expected);
    for (Expected companion : companions) {
      entries.put(companion.name(), companion);
    }
    return ResultComparator.difference(expected, entries, actual);
  }

  private static Expected unordered(String name, List<List<String>> rows) {
    return new Expected(name, rows, List.of(), null, null);
  }

  /** q11's {@code LIMIT 1} cuts through a run of organisations tied on the count. */
  private static final Expected Q11 =
      new Expected("q11", List.of(row("32", "Deccan_360")), COUNT_DESCENDING, null, "q11-full");

  private static final Expected Q11_FULL =
      new Expected(
          "q11-full",
          List.of(
              row("32", "Deccan_360"),
              row("32", "Air_Tanzania"),
              row("32", "Linxair"),
              row("30", "Nova_Air")),
          COUNT_DESCENDING,
          null,
          null);

  @Test
  void limitThroughATieAcceptsAnyRowOfTheRunInTheFullCompanion() {
    assertEquals(Optional.empty(), compare(Q11, List.of(Q11_FULL), List.of(row("32", "Linxair"))));
    assertEquals(
        Optional.empty(), compare(Q11, List.of(Q11_FULL), List.of(row("32", "Air_Tanzania"))));
  }

  @Test
  void limitThroughATieRejectsARowOutsideTheRun() {
    Optional<String> outside = compare(Q11, List.of(Q11_FULL), List.of(row("32", "Nova_Air")));
    assertTrue(
        outside.orElseThrow().contains("not a row of its tied run in q11-full"), outside.get());
    Optional<String> wrongKey = compare(Q11, List.of(Q11_FULL), List.of(row("30", "Nova_Air")));
    assertTrue(wrongKey.orElseThrow().contains("order key [30], native [32]"), wrongKey.get());
  }

  @Test
  void aMissingFullCompanionIsADifference() {
    assertEquals(
        Optional.of("its full companion q11-full is missing"),
        compare(Q11, List.of(), List.of(row("32", "Deccan_360"))));
  }

  @Test
  void anOutOfOrderRowFails() {
    Optional<String> difference =
        compare(
            Q11_FULL,
            List.of(),
            List.of(
                row("32", "Deccan_360"),
                row("30", "Nova_Air"),
                row("32", "Air_Tanzania"),
                row("32", "Linxair")));
    assertEquals(
        Optional.of("rows [30, Nova_Air] and [32, Air_Tanzania] are out of order"), difference);
  }

  @Test
  void aTiedRunInsideTheWindowMustHoldNativesRows() {
    Expected full = Q11_FULL;
    List<List<String>> reordered =
        List.of(
            row("32", "Linxair"),
            row("32", "Deccan_360"),
            row("32", "Air_Tanzania"),
            row("30", "Nova_Air"));
    assertEquals(Optional.empty(), compare(full, List.of(), reordered));
    List<List<String>> wrong =
        List.of(
            row("32", "Linxair"),
            row("32", "Deccan_360"),
            row("32", "Deccan_360"),
            row("30", "Nova_Air"));
    assertTrue(compare(full, List.of(), wrong).orElseThrow().startsWith("tied run of [32]"));
  }

  @Test
  void nullsAreGreaterThanEveryValue() {
    Expected ascending =
        new Expected(
            "nulls-last",
            List.of(row("1"), row("2"), row((String) null)),
            List.of(new OrderKey(0, false)),
            null,
            null);
    assertEquals(
        Optional.empty(),
        compare(ascending, List.of(), List.of(row("1"), row("2"), row((String) null))));
    assertTrue(
        compare(ascending, List.of(), List.of(row((String) null), row("1"), row("2")))
            .orElseThrow()
            .contains("out of order"));
  }

  private static List<List<String>> people(int from, int to) {
    List<List<String>> rows = new ArrayList<>();
    for (int i = from; i < to; i++) {
      rows.add(row("First" + i, "Choi"));
    }
    return rows;
  }

  private static final Expected Q05_UNCAPPED = unordered("q05-uncapped", people(0, 15));

  private static final Expected Q05 =
      new Expected("q05", people(0, 10), List.of(), "q05-uncapped", null);

  @Test
  void anyTenDistinctRowsOfTheUncappedCompanionPass() {
    assertEquals(Optional.empty(), compare(Q05, List.of(Q05_UNCAPPED), people(5, 15)));
  }

  @Test
  void aCappedDistinctRejectsRepeatsOutsidersAndWrongCounts() {
    List<List<String>> repeated = new ArrayList<>(people(0, 9));
    repeated.add(row("First0", "Choi"));
    assertEquals(
        Optional.of("row [First0, Choi] repeats in a distinct result"),
        compare(Q05, List.of(Q05_UNCAPPED), repeated));
    List<List<String>> outsider = new ArrayList<>(people(0, 9));
    outsider.add(row("Nobody", "Choi"));
    assertEquals(
        Optional.of("row [Nobody, Choi] is not a row of q05-uncapped"),
        compare(Q05, List.of(Q05_UNCAPPED), outsider));
    assertEquals(
        Optional.of("native returned 10 rows, ladybug4j 9"),
        compare(Q05, List.of(Q05_UNCAPPED), people(0, 9)));
  }

  @Test
  void anUnorderedResultIsAMultiset() {
    Expected expected = unordered("q01", List.of(row("a", "1"), row("b", null), row("a", "1")));
    assertEquals(
        Optional.empty(),
        compare(expected, List.of(), List.of(row("b", null), row("a", "1"), row("a", "1"))));
  }

  @Test
  void aWrongRowNamesTheFirstDifference() {
    Expected expected = unordered("q01", List.of(row("Alice", "1"), row("Bob", "2")));
    assertEquals(
        Optional.of("first differing row in sorted order: native [Bob, 2], ladybug4j [Bob, 3]"),
        compare(expected, List.of(), List.of(row("Bob", "3"), row("Alice", "1"))));
  }

  @Test
  void aWrongCountNamesBothCounts() {
    Expected expected = unordered("count-Person", List.of(row("1528")));
    assertEquals(
        Optional.of("native returned 1 rows, ladybug4j 0"),
        compare(expected, List.of(), List.of()));
  }

  @Test
  void doublesRenderAsNativePrintsThem() {
    assertEquals("1000124.500000", ResultComparator.renderDouble(1000124.5));
    assertEquals("0.100000", ResultComparator.renderDouble(0.1));
    assertEquals("-0.000000", ResultComparator.renderDouble(-0.0));
  }

  /** Change 124: timestamps render as native's value text, wrapped where native wraps. */
  @Test
  void timestampsRenderAsNativePrintsThem() {
    ResultHolder holder = ResultBatches.holder(1L << 20);
    List<LogicalTypeId> types =
        List.of(
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP_SEC,
            LogicalTypeId.TIMESTAMP_MS,
            LogicalTypeId.TIMESTAMP_NS,
            LogicalTypeId.TIMESTAMP_TZ);
    List<Object[]> columns =
        List.of(
            new Long[] {-1L, null},
            new Long[] {Long.MAX_VALUE, null},
            new Long[] {1577836800123L, null},
            new Long[] {1500L, null},
            new Long[] {0L, null});
    List<ResultBatch> batches =
        ResultBatches.of(List.of("ts", "sec", "ms", "ns", "tz"), types, List.of(columns), holder);
    try (ResultBatch batch = batches.getFirst()) {
      List<String> rendered = new ArrayList<>();
      for (int c = 0; c < types.size(); c++) {
        rendered.add(ResultComparator.render(batch, 0, c));
        assertEquals(null, ResultComparator.render(batch, 1, c));
      }
      assertEquals(
          List.of(
              "1969-12-31 23:59:59.999999",
              "1969-12-31 23:59:59",
              "2020-01-01 00:00:00.123",
              "1970-01-01 00:00:00.000001",
              "1970-01-01 00:00:00+00"),
          rendered);
    } finally {
      holder.release();
    }
  }

  /** The two words of an interval as the test batches take a 16-byte value. */
  private static BigInteger intervalCell(int months, int days, long micros) {
    return BigInteger.valueOf(micros)
        .shiftLeft(64)
        .or(new BigInteger(Long.toUnsignedString(IntervalMath.word0(months, days))));
  }

  /** Change 144: intervals render as native's value text, safe at the micros minimum. */
  @Test
  void intervalsRenderAsNativePrintsThem() {
    ResultHolder holder = ResultBatches.holder(1L << 20);
    List<Object[]> columns =
        List.<Object[]>of(
            new Object[] {intervalCell(14, 3, 14_706_500_000L), intervalCell(1, -2, 3), null});
    List<ResultBatch> batches =
        ResultBatches.of(List.of("i"), List.of(LogicalTypeId.INTERVAL), List.of(columns), holder);
    try (ResultBatch batch = batches.getFirst()) {
      assertEquals("1 year 2 months 3 days 04:05:06.5", ResultComparator.render(batch, 0, 0));
      assertEquals("1 month -2 days 00:00:00.000003", ResultComparator.render(batch, 1, 0));
      assertEquals(null, ResultComparator.render(batch, 2, 0));
    } finally {
      holder.release();
    }
  }
}
