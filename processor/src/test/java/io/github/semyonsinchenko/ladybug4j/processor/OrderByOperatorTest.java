package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Batch;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.ChunkSpec;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Source;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByTestPlans.Key;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByTestPlans.Outcome;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderBySink;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeys;
import io.github.semyonsinchenko.ladybug4j.processor.testing.ScriptedCapacity;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The order-by over hand-checked and seeded rows: the run builder over every input shape, sorting,
 * the full-sort window and factorized emission, top-k, the profile, and the worker sweep.
 */
@Timeout(300)
class OrderByOperatorTest {

  static final LogicalTypeId INT64 = LogicalTypeId.INT64;
  static final LogicalTypeId STRING = LogicalTypeId.STRING;
  static final LogicalTypeId DATE = LogicalTypeId.DATE;
  static final LogicalTypeId BOOL = LogicalTypeId.BOOL;

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  private Outcome run(PhysicalPlan plan, int threads) {
    return OrderByTestPlans.run(plan, ExecutionOptions.withThreads(threads), governor);
  }

  private List<String> rows(PhysicalPlan plan, int threads) {
    return run(plan, threads).rows();
  }

  /** One unflat chunk of {@code types} holding {@code rows}, as one batch. */
  static Source single(List<LogicalTypeId> types, Object[]... rows) {
    return new Source(0, List.of(new ChunkSpec(false, types)), List.of(Batch.of(rows)));
  }

  /** One unflat chunk of {@code types}, the rows split into batches of {@code batchRows}. */
  static Source batched(List<LogicalTypeId> types, List<Object[]> rows, int batchRows) {
    List<Batch> batches = new ArrayList<>();
    for (int from = 0; from < rows.size(); from += batchRows) {
      List<Object[]> part = rows.subList(from, Math.min(rows.size(), from + batchRows));
      batches.add(Batch.of(new Object[][][] {part.toArray(Object[][]::new)}));
    }
    return new Source(0, List.of(new ChunkSpec(false, types)), batches);
  }

  // ---------------------------------------------------------------------------------------------
  // Reference ordering and the tie contract.

  /**
   * The reference value order of one test value: null after every value, strings as UTF-8 bytes,
   * floating values by {@link Double#compare} and {@link Float#compare}.
   */
  static int compareValues(Object a, Object b) {
    if (a == null || b == null) {
      return a == null ? (b == null ? 0 : 1) : -1;
    }
    return switch (a) {
      case Long l -> Long.compare(l, (Long) b);
      case Integer i -> Integer.compare(i, (Integer) b);
      case Boolean bool -> Boolean.compare(bool, (Boolean) b);
      // The total order: -0.0 before 0.0, every NaN after +inf, one value.
      case Double d -> Double.compare(d, (Double) b);
      case Float f -> Float.compare(f, (Float) b);
      case String s ->
          Arrays.compareUnsigned(
              s.getBytes(StandardCharsets.UTF_8), ((String) b).getBytes(StandardCharsets.UTF_8));
      default -> throw new AssertionError(a);
    };
  }

  /** The order of {@code keys} over rows of one chunk. */
  static Comparator<Object[]> order(Key... keys) {
    return (left, right) -> {
      for (Key key : keys) {
        int order = compareValues(left[key.slot()], right[key.slot()]);
        if (order != 0) {
          return key.descending() ? -order : order;
        }
      }
      return 0;
    };
  }

  static String render(Object[] row) {
    List<String> values = new ArrayList<>();
    for (Object value : row) {
      values.add(value == null ? "null" : value.toString());
    }
    return String.join("|", values);
  }

  /** The stable reference sort of {@code rows}, rendered. */
  static List<String> reference(List<Object[]> rows, Key... keys) {
    List<Object[]> sorted = new ArrayList<>(rows);
    sorted.sort(order(keys));
    List<String> rendered = new ArrayList<>();
    for (Object[] row : sorted) {
      rendered.add(render(row));
    }
    return rendered;
  }

  /** The rendered key columns of a rendered row. */
  static String keyOf(String row, int... columns) {
    String[] values = row.split("\\|", -1);
    StringBuilder key = new StringBuilder();
    for (int column : columns) {
      key.append(values[column]).append('|');
    }
    return key.toString();
  }

  /**
   * Asserts the tie contract: {@code actual} is the window {@code [skip, skip + limit)} of the
   * valid order {@code full} up to tied rows. The key sequences are equal; every tied run inside
   * the window holds the same rows; a run the window cuts holds a subset of the full run's rows.
   */
  static void assertTieEquivalent(
      List<String> full, long skip, long limit, List<String> actual, int... keyColumns) {
    int from = (int) Math.min(skip, full.size());
    int to = (int) Math.min(full.size(), from + Math.min(limit, Integer.MAX_VALUE));
    List<String> window = full.subList(from, to);
    assertEquals(window.size(), actual.size(), "row count");
    for (int i = 0; i < window.size(); i++) {
      assertEquals(keyOf(window.get(i), keyColumns), keyOf(actual.get(i), keyColumns), "key " + i);
    }
    int start = 0;
    while (start < window.size()) {
      String key = keyOf(window.get(start), keyColumns);
      int stop = start;
      while (stop < window.size() && keyOf(window.get(stop), keyColumns).equals(key)) {
        stop++;
      }
      List<String> expectedRun = new ArrayList<>(window.subList(start, stop));
      List<String> actualRun = new ArrayList<>(actual.subList(start, stop));
      boolean cut =
          (start == 0 && from > 0 && keyOf(full.get(from - 1), keyColumns).equals(key))
              || (stop == window.size()
                  && to < full.size()
                  && keyOf(full.get(to), keyColumns).equals(key));
      if (cut) {
        List<String> fullRun = new ArrayList<>();
        for (String row : full) {
          if (keyOf(row, keyColumns).equals(key)) {
            fullRun.add(row);
          }
        }
        for (String row : actualRun) {
          assertTrue(fullRun.remove(row), row + " is not a member of its tied run");
        }
      } else {
        expectedRun.sort(null);
        actualRun.sort(null);
        assertEquals(expectedRun, actualRun, "tied run at " + (from + start));
      }
      start = stop;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Task 2.1: the run builder over every input shape.

  @Test
  void oneUnflatGroupSortsEverySelectedTuple() {
    Source source =
        single(List.of(INT64, STRING), row(3L, "c"), row(1L, "a"), row(null, "n"), row(2L, "b"));
    assertEquals(List.of("1|a", "2|b", "3|c", "null|n"), rows(sort(source, Key.asc(0, 0)), 1));
  }

  @Test
  void oneFlatGroupStoresOneRowPerBatch() {
    Object[][] rows = {row(5L, "e"), row(2L, "b"), row(9L, "i")};
    List<Batch> batches = new ArrayList<>();
    for (int p = 0; p < rows.length; p++) {
      batches.add(Batch.of(new Object[][][] {rows}).flatAt(p));
    }
    Source source = new Source(0, List.of(ChunkSpec.flat(INT64, STRING)), batches);
    assertEquals(List.of("9|i", "5|e", "2|b"), rows(sort(source, Key.desc(0, 0)), 1));
  }

  @Test
  void severalGroupsKeepTheUnflatPayloadGroupFactorizedAndWeighMultiplicity() {
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.flat(INT64), ChunkSpec.unflat(STRING)),
            List.of(
                Batch.of(new Object[][] {row(2L)}, new Object[][] {row("x"), row("y")}).times(3),
                Batch.of(new Object[][] {row(1L)}, new Object[][] {}),
                Batch.of(new Object[][] {row(0L)}, new Object[][] {row("z")})));
    Outcome outcome = run(sort(source, Key.asc(0, 0)), 1);
    assertEquals(List.of("0|z", "2|x", "2|y", "2|x", "2|y", "2|x", "2|y"), outcome.rows());
    // The empty unflat selection stores nothing; the weighted row is stored once.
    assertEquals(2, outcome.profile().get(QueryProfile.Metric.ORDER_BY_ROWS_STORED, 1));
    assertEquals(7, outcome.profile().get(QueryProfile.Metric.ORDER_BY_INPUT_ROWS, 1));
    assertEquals(0, outcome.profile().get(QueryProfile.Metric.FLATTENED_ROWS, 1));
    assertEquals(0, outcome.profile().get(QueryProfile.Metric.FLATTENED_ROWS, 2));
  }

  @Test
  void multiplicityThreeOfAFlatRowIsWrittenThreeTimes() {
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.unflat(INT64)),
            List.of(
                Batch.of(new Object[][] {row(2L), row(1L)}).times(3),
                Batch.of(new Object[][] {row(0L)})));
    assertEquals(List.of("0", "1", "1", "1", "2", "2", "2"), rows(sort(source, Key.asc(0, 0)), 1));
  }

  // ---------------------------------------------------------------------------------------------
  // Task 3.1: sorting.

  @Test
  void stringByteOrder() {
    String longA = "abcdefghijklmno" + "AAAAA";
    String longB = "abcdefghijklmno" + "AAAAB";
    Source source =
        single(
            List.of(STRING),
            row("b"),
            row(longB),
            row("ab"),
            row("a"),
            row("é"),
            row(""),
            row(longA));
    List<String> expected = List.of("", "a", "ab", longA, longB, "b", "é");
    assertEquals(expected, rows(sort(source, Key.asc(0, 0)), 1));
    List<String> reversed = new ArrayList<>(expected);
    java.util.Collections.reverse(reversed);
    assertEquals(reversed, rows(sort(source, Key.desc(0, 0)), 1));
  }

  @Test
  void manyLongStringsSharingOnePrefixSortFully() {
    List<Object[]> rows = new ArrayList<>();
    Random random = new Random(45);
    for (int i = 0; i < 3_000; i++) {
      rows.add(row("http://tag/" + random.nextInt(500) + "/" + random.nextInt(10), (long) i));
    }
    Source source = batched(List.of(STRING, INT64), rows, 1000);
    assertEquals(
        reference(rows, Key.asc(0, 0), Key.desc(0, 1)),
        rows(sort(source, Key.asc(0, 0), Key.desc(0, 1)), 1));
    assertEquals(reference(rows, Key.desc(0, 0)), rows(sort(source, Key.desc(0, 0)), 1));
  }

  @Test
  void tiedRowsWithOneWorkerAreAValidOrder() {
    List<Object[]> rows = new ArrayList<>();
    for (int i = 0; i < 500; i++) {
      rows.add(row((long) (i % 7), (long) i));
    }
    Source source = batched(List.of(INT64, INT64), rows, 64);
    assertTieEquivalent(
        reference(rows, Key.asc(0, 0)), 0, Long.MAX_VALUE, rows(sort(source, Key.asc(0, 0)), 1), 0);
    Source small = batched(List.of(INT64, INT64), rows.subList(0, 40), 10);
    assertTieEquivalent(
        reference(rows.subList(0, 40), Key.desc(0, 0)),
        0,
        Long.MAX_VALUE,
        rows(sort(small, Key.desc(0, 0)), 1),
        0);
  }

  /** Seeded rows of every key type with nulls, ties, and long strings sharing prefixes. */
  static List<Object[]> mixedRows(long seed, int count) {
    Random random = new Random(seed);
    String[] prefixes = {"", "a", "ab", "same-prefix-1", "same-prefix-12-bytes!", "é", "\0"};
    List<Object[]> rows = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      rows.add(
          row(
              random.nextInt(10) == 0 ? null : random.nextBoolean(),
              random.nextInt(10) == 0 ? null : (long) (random.nextInt(9) - 4) * Long.MAX_VALUE / 4,
              random.nextInt(10) == 0 ? null : random.nextInt(5) - 2,
              random.nextInt(10) == 0
                  ? null
                  : prefixes[random.nextInt(prefixes.length)] + random.nextInt(3),
              (long) i));
    }
    return rows;
  }

  @Test
  void seededMixedKeysMatchTheReferenceComparator() {
    List<Object[]> rows = mixedRows(7, 10_000);
    Source source = batched(List.of(BOOL, INT64, DATE, STRING, INT64), rows, 1500);
    Key[][] orders = {
      {Key.asc(0, 3), Key.desc(0, 1), Key.asc(0, 0), Key.desc(0, 2)},
      {Key.desc(0, 0), Key.asc(0, 2), Key.desc(0, 3)},
      {Key.asc(0, 1), Key.asc(0, 3)},
    };
    for (Key[] keys : orders) {
      assertEquals(reference(rows, keys), rows(sort(source, keys), 1), Arrays.toString(keys));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Task 3.2: the full sort's window and emission.

  private static Source tenRows() {
    List<Object[]> rows = new ArrayList<>();
    for (long i = 9; i >= 0; i--) {
      rows.add(row(i));
    }
    return batched(List.of(INT64), rows, 4);
  }

  @Test
  void skipAndLimitCombinations() {
    long[][] windows = {{0, 3}, {2, 3}, {8, 5}, {12, 1}, {4, -1}, {0, 0}};
    List<List<String>> expected =
        List.of(
            List.of("0", "1", "2"),
            List.of("2", "3", "4"),
            List.of("8", "9"),
            List.of(),
            List.of("4", "5", "6", "7", "8", "9"),
            List.of());
    for (int w = 0; w < windows.length; w++) {
      long skip = windows[w][0];
      long limit = windows[w][1];
      for (int threads : new int[] {1, 4}) {
        assertEquals(
            expected.get(w),
            rows(OrderByTestPlans.windowed(tenRows(), skip, limit, Key.asc(0, 0)), threads),
            "full sort skip " + skip + " limit " + limit);
        if (limit >= 0) {
          assertEquals(
              expected.get(w),
              rows(OrderByTestPlans.topK(tenRows(), skip, limit, Key.asc(0, 0)), threads),
              "top-k skip " + skip + " limit " + limit);
        }
      }
    }
  }

  /** A flat key chunk and one unflat payload chunk: key {@code k} with tuples {@code tuples}. */
  private static Batch keyed(long key, String... tuples) {
    Object[][] unflat = new Object[tuples.length][];
    for (int t = 0; t < tuples.length; t++) {
      unflat[t] = row(tuples[t]);
    }
    return Batch.of(new Object[][] {row(key)}, unflat);
  }

  @Test
  void windowInsideAnUnflatGroup() {
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.flat(INT64), ChunkSpec.unflat(STRING)),
            List.of(keyed(2L, "x"), keyed(1L, "a", "b", "c", "d", "e"), keyed(3L, "y", "z")));
    for (int threads : new int[] {1, 4}) {
      assertEquals(
          List.of("1|b", "1|c", "1|d"),
          rows(OrderByTestPlans.windowed(source, 1, 3, Key.asc(0, 0)), threads));
      assertEquals(
          List.of("1|b", "1|c", "1|d"),
          rows(OrderByTestPlans.topK(source, 1, 3, Key.asc(0, 0)), threads));
      // A cut through two rows: the last tuple of key 1, all of key 2, and the first of key 3.
      assertEquals(
          List.of("1|e", "2|x", "3|y"),
          rows(OrderByTestPlans.windowed(source, 4, 3, Key.asc(0, 0)), threads));
    }
  }

  @Test
  void windowCutsThroughTwoUnflatGroupsInOdometerOrder() {
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.flat(INT64), ChunkSpec.unflat(STRING), ChunkSpec.unflat(INT64)),
            List.of(
                Batch.of(
                        new Object[][] {row(1L)},
                        new Object[][] {row("a"), row("b")},
                        new Object[][] {row(10L), row(20L), row(30L)})
                    .times(2)));
    List<String> all = new ArrayList<>();
    for (int copy = 0; copy < 2; copy++) {
      for (String a : new String[] {"a", "b"}) {
        for (long b : new long[] {10, 20, 30}) {
          all.add("1|" + a + "|" + b);
        }
      }
    }
    assertEquals(all, rows(sort(source, Key.asc(0, 0)), 1));
    for (int skip = 0; skip <= 12; skip++) {
      for (int limit = 0; limit <= 13 - skip; limit++) {
        assertEquals(
            all.subList(skip, Math.min(12, skip + limit)),
            rows(OrderByTestPlans.windowed(source, skip, limit, Key.asc(0, 0)), 1),
            "skip " + skip + " limit " + limit);
      }
    }
  }

  @Test
  void multiplicityInTheWindow() {
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.unflat(INT64, STRING)),
            List.of(
                Batch.of(new Object[][] {row(1L, "first")}).times(3),
                Batch.of(new Object[][] {row(2L, "second")})));
    for (int threads : new int[] {1, 4}) {
      assertEquals(
          List.of("1|first", "1|first"),
          rows(OrderByTestPlans.topK(source, 0, 2, Key.asc(0, 0)), threads));
      assertEquals(
          List.of("1|first", "2|second"),
          rows(OrderByTestPlans.windowed(source, 2, 5, Key.asc(0, 0)), threads));
    }
  }

  @Test
  void repeatedOneWorkerRunsAreValidOrdersUpToTies() {
    List<Object[]> rows = mixedRows(11, 5_000);
    Source source = batched(List.of(BOOL, INT64, DATE, STRING, INT64), rows, 700);
    PhysicalPlan plan = sort(source, Key.asc(0, 0));
    List<String> full = reference(rows, Key.asc(0, 0));
    PhysicalPlan top = OrderByTestPlans.topK(source, 3, 20, Key.desc(0, 2));
    List<String> fullDescending = reference(rows, Key.desc(0, 2));
    for (int run = 0; run < 2; run++) {
      assertTieEquivalent(full, 0, Long.MAX_VALUE, rows(plan, 1), 0);
      assertTieEquivalent(fullDescending, 3, 20, rows(top, 1), 2);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Task 4.1: top-k.

  @Test
  void limitCutsThroughATie() {
    Source source =
        single(
            List.of(INT64, STRING),
            row(2L, "p"),
            row(3L, "q"),
            row(1L, "r"),
            row(2L, "s"),
            row(2L, "t"));
    for (int threads : new int[] {1, 4}) {
      List<String> result = rows(OrderByTestPlans.topK(source, 0, 2, Key.asc(0, 0)), threads);
      assertEquals(2, result.size());
      assertEquals("1|r", result.get(0));
      assertTrue(List.of("2|p", "2|s", "2|t").contains(result.get(1)), result.toString());
    }
  }

  @Test
  void topKEqualsSortPlusWindow() {
    for (long seed = 1; seed <= 4; seed++) {
      // 40 000 rows pass the reduction threshold, so the boundary filter runs.
      List<Object[]> rows = mixedRows(seed, 40_000);
      Source source = batched(List.of(BOOL, INT64, DATE, STRING, INT64), rows, 2000);
      Key[] keys = {Key.desc(0, 2), Key.asc(0, 0)};
      List<String> full = reference(rows, keys);
      long[][] windows = {{0, 5}, {100, 37}, {3_000, 900}, {39_990, 50}};
      for (long[] window : windows) {
        for (int threads : new int[] {1, 4}) {
          assertTieEquivalent(
              full,
              window[0],
              window[1],
              rows(OrderByTestPlans.topK(source, window[0], window[1], keys), threads),
              2,
              0);
        }
      }
    }
  }

  @Test
  void topKKeepsANullBoundaryKeyAboveTheThreshold() {
    // Nulls sort last ascending: the window's last rows are null keys, and the boundary after the
    // first reduction is a null, which native's boundary comparison would never select.
    List<Object[]> rows = new ArrayList<>();
    Random random = new Random(3);
    for (int i = 0; i < 100_000; i++) {
      rows.add(row(random.nextInt(100) == 0 ? (Long) (long) random.nextInt(100) : null, (long) i));
    }
    Source source = batched(List.of(INT64, INT64), rows, 2048);
    List<String> full = reference(rows, Key.asc(0, 0));
    long nonNull = rows.stream().filter(r -> r[0] != null).count();
    for (int threads : new int[] {1, 4}) {
      Outcome outcome = run(OrderByTestPlans.topK(source, nonNull - 3, 10, Key.asc(0, 0)), threads);
      assertTieEquivalent(full, nonNull - 3, 10, outcome.rows(), 0);
      assertEquals("null", keyOf(outcome.rows().getLast(), 0).replace("|", ""));
      assertTrue(outcome.profile().get(QueryProfile.Metric.TOP_K_REDUCTIONS, 1) > 0);
    }
  }

  @Test
  void aTopKSpillsOnceTwiceItsBoundPassesTheSmallestReductionThreshold() {
    for (int capacity : new int[] {1, 2048}) {
      long floor = OrderBySink.minReduceRows(capacity) / 2;
      assertFalse(OrderBySink.topKSpills(0, capacity));
      assertFalse(OrderBySink.topKSpills(floor, capacity), "k = " + floor);
      assertTrue(OrderBySink.topKSpills(floor + 1, capacity), "k = " + (floor + 1));
      assertTrue(OrderBySink.topKSpills(Long.MAX_VALUE, capacity));
    }
  }

  @Test
  void topKKeepsANegativeZeroBelowAZeroBoundary() {
    // The total order puts -0.0 before 0.0, which IEEE comparison calls equal. Five zeros arrive
    // first, so the first reduction sets a 0.0 boundary; a -0.0 in the last batch must still be
    // kept by the boundary pre-filter and lead the window.
    int positives = (int) OrderBySink.minReduceRows(ScriptedCapacity.rows()) + 4096;
    for (LogicalTypeId type : new LogicalTypeId[] {LogicalTypeId.FLOAT, LogicalTypeId.DOUBLE}) {
      boolean isFloat = type == LogicalTypeId.FLOAT;
      List<Object[]> rows = new ArrayList<>();
      for (int i = 0; i < positives; i++) {
        double value = 1.0 + i / 8.0;
        rows.add(row(isFloat ? (Object) (float) value : value, (long) i));
      }
      Collections.shuffle(rows, new Random(11));
      for (int i = 0; i < 5; i++) {
        rows.add(i, row(isFloat ? (Object) 0.0f : 0.0, (long) (positives + 1 + i)));
      }
      rows.add(row(isFloat ? (Object) (-0.0f) : -0.0, (long) positives));
      Source source = batched(List.of(type, INT64), rows, 2048);
      Outcome top = run(OrderByTestPlans.topK(source, 0, 5, Key.asc(0, 0)), 1);
      assertEquals("-0.0|" + positives, top.rows().getFirst(), type.name());
      assertTieEquivalent(reference(rows, Key.asc(0, 0)), 0, 5, top.rows(), 0);
      assertTrue(top.profile().get(QueryProfile.Metric.TOP_K_REDUCTIONS, 1) > 0, type.name());
      assertTrue(
          top.profile().get(QueryProfile.Metric.TOP_K_BOUNDARY_REJECTED, 1) > 0, type.name());
    }
  }

  /**
   * A total order ({@code beyond-native}): full sort and top-k over {@code FLOAT} and {@code
   * DOUBLE} keys holding NaNs of both signs and several payloads, signed zeros, infinities,
   * subnormals, extremes and nulls follow {@link Double#compare} and {@link Float#compare}, nulls
   * last ascending and first descending, with 1 and 4 workers, for windows before, inside, across
   * and beyond the NaN run. Every NaN renders as {@code NaN}, so the NaNs form one tied run.
   */
  @Test
  void floatingKeysSortAndTopKInTheTotalOrder() {
    double[] doubles = {
      Double.NEGATIVE_INFINITY,
      -Double.MAX_VALUE,
      -1.5,
      -Double.MIN_VALUE,
      -0.0,
      0.0,
      Double.MIN_VALUE,
      1.5,
      Double.MAX_VALUE,
      Double.POSITIVE_INFINITY,
      Double.NaN,
      Double.longBitsToDouble(0xfff8000000000000L),
      Double.longBitsToDouble(0x7ff0000000000001L),
      Double.longBitsToDouble(0xffffffffffffffffL)
    };
    for (LogicalTypeId type : new LogicalTypeId[] {LogicalTypeId.DOUBLE, LogicalTypeId.FLOAT}) {
      boolean isFloat = type == LogicalTypeId.FLOAT;
      Random random = new Random(135_17_3);
      List<Object[]> rows = new ArrayList<>();
      int nulls = 0;
      int nans = 0;
      for (int i = 0; i < 30_000; i++) {
        Object value;
        int pick = random.nextInt(40);
        if (pick == 0) {
          value = null;
          nulls++;
        } else if (pick <= doubles.length) {
          double d = doubles[pick - 1];
          value = isFloat ? (Object) floatOf(d) : d;
        } else {
          double d = random.nextGaussian() * 100;
          value = isFloat ? (Object) (float) d : d;
        }
        if (value != null
            && (isFloat ? Float.isNaN((Float) value) : Double.isNaN((Double) value))) {
          nans++;
        }
        rows.add(row(value, (long) i));
      }
      assertTrue(nans > 1000 && nulls > 100, nans + " NaNs, " + nulls + " nulls");
      Source source = batched(List.of(type, INT64), rows, 2048);
      int values = rows.size() - nulls - nans;
      for (boolean descending : new boolean[] {false, true}) {
        Key key = descending ? Key.desc(0, 0) : Key.asc(0, 0);
        // The output widens a FLOAT to DOUBLE; so does the reference's rendering.
        List<Object[]> sorted = new ArrayList<>(rows);
        sorted.sort(order(key));
        List<String> full = new ArrayList<>();
        for (Object[] row : sorted) {
          Object value = row[0] instanceof Float single ? (Object) (double) single : row[0];
          full.add(render(new Object[] {value, row[1]}));
        }
        // Where the NaN run starts: after the other values ascending, after the nulls descending.
        int nanStart = descending ? nulls : values;
        long[][] windows = {
          {0, 10},
          {nanStart - 5, 10},
          {nanStart + nans / 2, 7},
          {nanStart + nans - 3, 10},
          {0, nanStart + nans + 5},
          {nanStart + nans + 100, 50}
        };
        for (int threads : new int[] {1, 4}) {
          assertTieEquivalent(
              full, 0, Long.MAX_VALUE, withoutNaNPayloads(rows(sort(source, key), threads)), 0);
          for (long[] window : windows) {
            assertTieEquivalent(
                full,
                window[0],
                window[1],
                withoutNaNPayloads(
                    rows(OrderByTestPlans.topK(source, window[0], window[1], key), threads)),
                0);
          }
        }
      }
    }
  }

  /**
   * Rendered rows with every NaN as {@code NaN}: the output renders a non-canonical NaN with its
   * bits, the reference by {@code toString}, and all NaNs are one tied key.
   */
  private static List<String> withoutNaNPayloads(List<String> rows) {
    List<String> out = new ArrayList<>();
    for (String row : rows) {
      out.add(row.replaceAll("NaN\\([0-9a-f]+\\)", "NaN"));
    }
    return out;
  }

  /** The {@code FLOAT} of a pool value, keeping a NaN's sign and payload class. */
  private static float floatOf(double value) {
    if (!Double.isNaN(value)) {
      return (float) value;
    }
    long bits = Double.doubleToRawLongBits(value);
    int sign = bits < 0 ? Integer.MIN_VALUE : 0;
    int payload = (bits & 0x0008000000000000L) != 0 ? 0x00400000 : 0x00000001;
    return Float.intBitsToFloat(sign | 0x7f800000 | payload | (int) (bits & 1));
  }

  @Test
  void limitZeroKeepsNothing() {
    for (int threads : new int[] {1, 4}) {
      Outcome outcome = run(OrderByTestPlans.topK(tenRows(), 0, 0, Key.asc(0, 0)), threads);
      assertEquals(List.of(), outcome.rows());
      assertEquals(0, outcome.profile().get(QueryProfile.Metric.ORDER_BY_ROWS_STORED, 1));
      assertEquals(0, outcome.profile().get(QueryProfile.Metric.ORDER_BY_RUNS, 1));
    }
  }

  private static Source counted(int rows, long seed) {
    Random random = new Random(seed);
    List<Object[]> values = new ArrayList<>();
    for (int i = 0; i < rows; i++) {
      values.add(row((long) random.nextInt(1_000_000), (long) i));
    }
    return batched(List.of(INT64, INT64), values, 2048);
  }

  @Test
  void largeInputSmallK() {
    Source source = counted(200_000, 5);
    Outcome top = run(OrderByTestPlans.topK(source, 0, 10, Key.asc(0, 0)), 1);
    Outcome full = run(sort(source, Key.asc(0, 0)), 1);
    assertEquals(full.rows().subList(0, 10), top.rows());
    long stored = top.profile().get(QueryProfile.Metric.ORDER_BY_ROWS_STORED, 1);
    long rejected = top.profile().get(QueryProfile.Metric.TOP_K_BOUNDARY_REJECTED, 1);
    assertEquals(200_000, stored + rejected);
    long topBytes = top.profile().get(QueryProfile.Metric.ORDER_BY_STATE_BYTES, 1);
    long fullBytes = full.profile().get(QueryProfile.Metric.ORDER_BY_STATE_BYTES, 1);
    assertTrue(topBytes < fullBytes, topBytes + " >= " + fullBytes);
    // Peak state: at most five vectors of rows plus one batch, in columns that double.
    OrderKeys keys = new OrderKeys(List.of(ValueForm.FIXED_8), List.of(false), new int[] {0});
    long perRow = keys.recordBytes() + 8 + 8 + 8 + 2;
    assertTrue(
        topBytes
            <= 2
                * (OrderBySink.minReduceRows(ScriptedCapacity.rows()) + ScriptedCapacity.rows())
                * perRow
                * 2,
        "top-k state bytes " + topBytes);
  }

  // ---------------------------------------------------------------------------------------------
  // Task 5.2: the profile.

  @Test
  void countersMatchWork() {
    Outcome outcome = run(sort(counted(1_000, 9), Key.asc(0, 0)), 1);
    QueryProfile profile = outcome.profile();
    assertEquals(1_000, profile.get(QueryProfile.Metric.ORDER_BY_INPUT_ROWS, 1));
    assertEquals(1_000, profile.get(QueryProfile.Metric.ORDER_BY_ROWS_STORED, 1));
    assertEquals(1, profile.get(QueryProfile.Metric.ORDER_BY_RUNS, 1));
    assertEquals(1_000, profile.get(QueryProfile.Metric.OUTPUT_ROWS, 2));
    assertTrue(profile.get(QueryProfile.Metric.ORDER_BY_STATE_BYTES, 1) > 0);
    assertEquals(0, profile.get(QueryProfile.Metric.TOP_K_REDUCTIONS, 1));
  }

  @Test
  void topKCounters() {
    // Past three reduction thresholds of the execution's capacity, so the sink reduces.
    int rows = (int) Math.max(50_000, 3 * OrderBySink.minReduceRows(ScriptedCapacity.rows()));
    Outcome outcome = run(OrderByTestPlans.topK(counted(rows, 13), 0, 5, Key.asc(0, 0)), 1);
    QueryProfile profile = outcome.profile();
    assertEquals(rows, profile.get(QueryProfile.Metric.ORDER_BY_INPUT_ROWS, 1));
    assertTrue(profile.get(QueryProfile.Metric.TOP_K_REDUCTIONS, 1) >= 1);
    assertTrue(profile.get(QueryProfile.Metric.TOP_K_BOUNDARY_REJECTED, 1) > 0);
    assertEquals(5, profile.get(QueryProfile.Metric.OUTPUT_ROWS, 2));
    assertEquals(5, outcome.rows().size());
  }

  // ---------------------------------------------------------------------------------------------
  // Task 5.4: the worker sweep.

  @Test
  void workerSweep() {
    List<Object[]> rows = mixedRows(21, 12_000);
    Source source = batched(List.of(BOOL, INT64, DATE, STRING, INT64), rows, 1000);
    Key[][] orders = {{Key.asc(0, 3)}, {Key.desc(0, 1), Key.asc(0, 2)}};
    int[][] keyColumns = {{3}, {1, 2}};
    for (int o = 0; o < orders.length; o++) {
      List<String> full = reference(rows, orders[o]);
      for (int threads : new int[] {1, 4}) {
        assertTieEquivalent(
            full, 0, Long.MAX_VALUE, rows(sort(source, orders[o]), threads), keyColumns[o]);
        assertTieEquivalent(
            full,
            17,
            250,
            rows(OrderByTestPlans.topK(source, 17, 250, orders[o]), threads),
            keyColumns[o]);
      }
    }
  }

  private static PhysicalPlan sort(Source source, Key... keys) {
    return OrderByTestPlans.sort(source, keys);
  }
}
