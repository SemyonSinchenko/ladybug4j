package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.struct;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.union;
import static io.github.semyonsinchenko.ladybug4j.processor.OrderByNestedPlans.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByNestedPlans.Batch;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByNestedPlans.ChunkSpec;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByNestedPlans.Key;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByNestedPlans.OutBatch;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByNestedPlans.Outcome;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByNestedPlans.Source;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Nested sort payloads (change 108 task 5.1; order-by scenarios "Full sort and top-k carry
 * children" and "Factorized nested payload"): full sort, windowed full sort, and top-k over scalar
 * keys carry LIST, ARRAY, STRUCT, structural MAP and UNION payloads with null parents, null and
 * empty children and null union members for every retained row, through the boundary filter,
 * reductions, and the combine compaction; factorized nested groups reach the scan's consumer as one
 * batch per row with their selected tuples and multiplicity intact.
 */
@Timeout(300)
class OrderByNestedPayloadTest {

  static final LogicalType INT64 = LogicalType.INT64;
  static final LogicalType STRING = LogicalType.STRING;
  static final LogicalType LIST_INT64 = LogicalType.list(INT64);
  static final LogicalType ARRAY_STRING = LogicalType.array(STRING, 2);
  static final LogicalType STRUCT_A_B =
      LogicalType.struct(
          List.of(new StructField("a", INT64), new StructField("b", LogicalType.list(STRING))));
  static final LogicalType MAP_STRING_INT64 = LogicalType.map(STRING, INT64);
  static final LogicalType UNION_I_S =
      LogicalType.union(List.of(new StructField("i", INT64), new StructField("s", STRING)));

  /** Every nested payload type, in column order after the key. */
  static final LogicalType[] PAYLOADS = {
    LIST_INT64, ARRAY_STRING, STRUCT_A_B, MAP_STRING_INT64, UNION_I_S
  };

  private final MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());

  /**
   * The nested payload values of row {@code n}: every column cycles through a null parent, empty or
   * null children, null fields, and both union members (one with a null value).
   */
  static Object[] payloads(long n) {
    int m = (int) (n % 6);
    Object listValue =
        switch (m) {
          case 0 -> null;
          case 1 -> list();
          case 2 -> list(n, null, -n);
          default -> list(n, n + 1);
        };
    Object arrayValue = m == 3 ? null : list(m == 4 ? null : "a" + n, "long-array-string-" + n);
    Object structValue =
        switch (m) {
          case 1 -> null;
          case 2 -> struct(null, list());
          case 5 -> struct(n, null);
          default -> struct(n * 10, list("s" + n, null));
        };
    Object mapValue =
        switch (m) {
          case 4 -> null;
          case 0 -> list();
          default -> list(struct("k" + n, n), struct("j" + n, null));
        };
    Object unionValue =
        switch (m) {
          case 2 -> union(1, "u" + n);
          case 3 -> null;
          case 5 -> union(1, "a-union-string-longer-than-twelve-" + n);
          default -> union(0, n);
        };
    return new Object[] {listValue, arrayValue, structValue, mapValue, unionValue};
  }

  /** A row of {@code key} then the payloads of {@code n}. */
  static Object[] keyed(Object key, long n) {
    Object[] payloads = payloads(n);
    Object[] row = new Object[payloads.length + 1];
    row[0] = key;
    System.arraycopy(payloads, 0, row, 1, payloads.length);
    return row;
  }

  static LogicalType[] keyAndPayloads(LogicalType key) {
    LogicalType[] types = new LogicalType[PAYLOADS.length + 1];
    types[0] = key;
    System.arraycopy(PAYLOADS, 0, types, 1, PAYLOADS.length);
    return types;
  }

  /** {@code batches} batches of {@code rows} rows keyed by {@code key(n)}. */
  static List<Batch> batches(int batches, int rows, java.util.function.LongFunction<Object> key) {
    List<Batch> list = new ArrayList<>();
    for (int b = 0; b < batches; b++) {
      Object[][] data = new Object[rows][];
      for (int i = 0; i < rows; i++) {
        long n = (long) b * rows + i;
        data[i] = keyed(key.apply(n), n);
      }
      list.add(Batch.of(data));
    }
    return list;
  }

  /** Every input tuple of {@code batches}: one per selected row, repeated by multiplicity. */
  static List<List<Object>> inputTuples(List<Batch> batches) {
    List<List<Object>> tuples = new ArrayList<>();
    for (Batch batch : batches) {
      for (long m = 0; m < batch.multiplicity(); m++) {
        for (Object[] values : batch.chunks()[0]) {
          tuples.add(java.util.Arrays.asList(values));
        }
      }
    }
    return tuples;
  }

  /** Long keys at column 0, nulls last ascending and first descending. */
  static Comparator<List<Object>> byLongKey(boolean descending) {
    Comparator<Long> values = descending ? Comparator.reverseOrder() : Comparator.naturalOrder();
    Comparator<Long> nullsLast = Comparator.nullsLast(values);
    Comparator<Long> order = descending ? Comparator.nullsFirst(values) : nullsLast;
    return Comparator.comparing(tuple -> (Long) tuple.getFirst(), order);
  }

  /**
   * Asserts that {@code actual} is a valid window {@code [skip, skip + limit)} of {@code input}
   * ordered by {@code order} under the tie contract: the same key at every position, exactly the
   * window's tuples for every key whose tied run lies wholly inside the window, and, for a run the
   * window cuts, members of that run.
   */
  static void assertWindow(
      List<List<Object>> input,
      Comparator<List<Object>> order,
      long skip,
      long limit,
      List<List<Object>> actual) {
    List<List<Object>> sorted = new ArrayList<>(input);
    sorted.sort(order);
    int from = (int) Math.min(skip, sorted.size());
    int to = (int) Math.min(sorted.size(), from + Math.min(limit, Integer.MAX_VALUE));
    List<List<Object>> window = sorted.subList(from, to);
    assertEquals(window.size(), actual.size(), "window size");
    for (int i = 0; i < window.size(); i++) {
      assertEquals(0, order.compare(window.get(i), actual.get(i)), "key at window position " + i);
    }
    Map<List<Object>, Integer> all = counts(sorted);
    Map<List<Object>, Integer> expected = counts(window);
    Map<List<Object>, Integer> got = counts(actual);
    for (Map.Entry<List<Object>, Integer> entry : got.entrySet()) {
      List<Object> tuple = entry.getKey();
      int inWindow = 0;
      int inRun = 0;
      for (List<Object> other : window) {
        inWindow += order.compare(other, tuple) == 0 ? 1 : 0;
      }
      for (List<Object> other : sorted) {
        inRun += order.compare(other, tuple) == 0 ? 1 : 0;
      }
      int bound = inWindow == inRun ? expected.getOrDefault(tuple, 0) : all.getOrDefault(tuple, 0);
      assertTrue(
          entry.getValue() <= bound,
          "tuple " + tuple + " emitted " + entry.getValue() + " times, at most " + bound);
      if (inWindow == inRun) {
        assertEquals(expected.getOrDefault(tuple, 0), entry.getValue(), "tuple " + tuple);
      }
    }
  }

  private static Map<List<Object>, Integer> counts(List<List<Object>> tuples) {
    Map<List<Object>, Integer> counts = new HashMap<>();
    for (List<Object> tuple : tuples) {
      counts.merge(tuple, 1, Integer::sum);
    }
    return counts;
  }

  private Outcome run(PhysicalPlan plan, int threads) {
    return OrderByNestedPlans.run(plan, ExecutionOptions.withThreads(threads), governor);
  }

  @Test
  void aFullSortCarriesEveryNestedPayloadForEveryRow() {
    List<Batch> batches =
        batches(6, 300, n -> n % 37 == 0 ? null : (n * 2_654_435_761L) % 1_000_003);
    List<ChunkSpec> chunks = List.of(ChunkSpec.unflat(keyAndPayloads(INT64)));
    List<List<Object>> input = inputTuples(batches);
    for (boolean descending : new boolean[] {false, true}) {
      Key key = descending ? Key.desc(0, 0) : Key.asc(0, 0);
      for (int threads : new int[] {1, 3}) {
        Outcome outcome = run(OrderByNestedPlans.sort(new Source(chunks, batches), key), threads);
        assertWindow(input, byLongKey(descending), 0, Long.MAX_VALUE, outcome.tuples());
        for (OutBatch batch : outcome.batches()) {
          assertEquals(1, batch.multiplicity());
        }
      }
    }
  }

  @Test
  void aFullSortCarriesNestedPayloadsOfAStringKeyWithLongPrefixes() {
    List<Batch> batches =
        batches(3, 200, n -> n % 11 == 0 ? null : "shared-prefix-" + ((n * 7919) % 401));
    List<ChunkSpec> chunks = List.of(ChunkSpec.unflat(keyAndPayloads(STRING)));
    Comparator<List<Object>> order =
        Comparator.comparing(
            tuple -> (String) tuple.getFirst(),
            Comparator.nullsLast(
                Comparator.comparing(
                    (String s) -> s.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    java.util.Arrays::compareUnsigned)));
    Outcome outcome = run(OrderByNestedPlans.sort(new Source(chunks, batches), Key.asc(0, 0)), 2);
    assertWindow(inputTuples(batches), order, 0, Long.MAX_VALUE, outcome.tuples());
  }

  @Test
  void topKAndWindowedSortsRetainTheMatchingNestedPayloadsThroughTiesAndReductions() {
    // 8 x 2 048 rows pass the 10 240-row reduction threshold; key n % 97 ties every run.
    List<Batch> batches = batches(8, 2048, n -> n % 13 == 0 ? null : (n * 31) % 97);
    List<ChunkSpec> chunks = List.of(ChunkSpec.unflat(keyAndPayloads(INT64)));
    List<List<Object>> input = inputTuples(batches);
    long[][] windows = {{0, 5}, {3, 40}, {100, 1}, {16_000, 1000}, {0, 0}};
    for (long[] window : windows) {
      for (boolean descending : new boolean[] {false, true}) {
        Key key = descending ? Key.desc(0, 0) : Key.asc(0, 0);
        Outcome topK =
            run(OrderByNestedPlans.topK(new Source(chunks, batches), window[0], window[1], key), 1);
        assertWindow(input, byLongKey(descending), window[0], window[1], topK.tuples());
        if (window[1] > 0 && window[0] + window[1] < 5000) {
          assertTrue(
              topK.profile().get(QueryProfile.Metric.TOP_K_REDUCTIONS, OrderByNestedPlans.SINK) > 0,
              "the top-k reduced its run");
        }
        Outcome windowed =
            run(
                OrderByNestedPlans.windowed(new Source(chunks, batches), window[0], window[1], key),
                2);
        assertWindow(input, byLongKey(descending), window[0], window[1], windowed.tuples());
      }
    }
  }

  /** Flat chunk 0: key and a struct; unflat chunk 1: a list and a union, a selected subset. */
  private static List<Batch> factorizedBatches(int count) {
    List<Batch> batches = new ArrayList<>();
    for (int b = 0; b < count; b++) {
      long key = (b * 7L) % count;
      Object[][] flat = new Object[3][];
      for (int i = 0; i < flat.length; i++) {
        flat[i] = row(key + i * 1000L, payloads(b + i)[2]);
      }
      Object[][] tuples = new Object[5][];
      for (int i = 0; i < tuples.length; i++) {
        Object[] values = payloads(b * 5L + i);
        tuples[i] = row(values[0], values[4]);
      }
      Batch batch = Batch.of(flat, tuples).flatAt(b % 3, 0).times(1 + b % 3);
      batches.add(b % 2 == 0 ? batch.selected(1, 0, 2, 3) : batch.selected(1, b % 5));
    }
    return batches;
  }

  /** The factorized form of {@code batch}: the flat row, the selected tuples, the multiplicity. */
  private static OutBatch factorized(Batch batch) {
    Object[] flat = batch.chunks()[0][batch.flatPositions()[0]];
    List<List<Object>> tuples = new ArrayList<>();
    int[] selection = batch.selections()[1];
    for (int position : selection) {
      tuples.add(java.util.Arrays.asList(batch.chunks()[1][position]));
    }
    return new OutBatch(
        batch.multiplicity(), List.of(List.of(java.util.Arrays.asList(flat)), tuples));
  }

  private static final List<ChunkSpec> FACTORIZED_CHUNKS =
      List.of(ChunkSpec.flat(INT64, STRUCT_A_B), ChunkSpec.unflat(LIST_INT64, UNION_I_S));

  @Test
  void aFactorizedNestedGroupStaysFactorizedWithItsMultiplicity() {
    List<Batch> batches = factorizedBatches(20);
    List<OutBatch> expected = new ArrayList<>();
    for (Batch batch : batches) {
      expected.add(factorized(batch));
    }
    expected.sort(Comparator.comparing(batch -> (Long) batch.chunks().get(0).get(0).get(0)));
    for (int threads : new int[] {1, 3}) {
      Outcome outcome =
          run(
              OrderByNestedPlans.sort(new Source(FACTORIZED_CHUNKS, batches), Key.asc(0, 0)),
              threads);
      assertEquals(expected, outcome.batches(), threads + " threads");
    }
    // A top-k compacts at combine and keeps every retained group whole.
    Outcome topK =
        run(
            OrderByNestedPlans.topK(new Source(FACTORIZED_CHUNKS, batches), 0, 3, Key.asc(0, 0)),
            1);
    List<List<Object>> expectedTuples = new ArrayList<>();
    for (OutBatch batch : expected) {
      expectedTuples.addAll(batch.expand());
    }
    assertEquals(
        expectedTuples.subList(0, 3), topK.tuples(), "the top-k window of the expanded groups");
  }

  @Test
  void aCutFactorizedNestedRowEmitsExactlyTheTuplesInsideTheWindow() {
    List<Batch> batches = factorizedBatches(12);
    List<OutBatch> expected = new ArrayList<>();
    for (Batch batch : batches) {
      expected.add(factorized(batch));
    }
    expected.sort(Comparator.comparing(batch -> (Long) batch.chunks().get(0).get(0).get(0)));
    List<List<Object>> expanded = new ArrayList<>();
    for (OutBatch batch : expected) {
      expanded.addAll(batch.expand());
    }
    long[][] windows = {{1, 4}, {2, 7}, {5, 100}, {0, 1}};
    for (long[] window : windows) {
      int to = (int) Math.min(expanded.size(), window[0] + window[1]);
      List<List<Object>> want = expanded.subList((int) window[0], to);
      Outcome windowed =
          run(
              OrderByNestedPlans.windowed(
                  new Source(FACTORIZED_CHUNKS, batches), window[0], window[1], Key.asc(0, 0)),
              1);
      assertEquals(want, windowed.tuples(), "windowed " + window[0] + ", " + window[1]);
      Outcome topK =
          run(
              OrderByNestedPlans.topK(
                  new Source(FACTORIZED_CHUNKS, batches), window[0], window[1], Key.asc(0, 0)),
              2);
      assertEquals(want, topK.tuples(), "top-k " + window[0] + ", " + window[1]);
    }
  }

  @Test
  void twoNestedUnflatGroupsAreEmittedInOdometerOrderWhenCut() {
    List<ChunkSpec> chunks =
        List.of(
            ChunkSpec.flat(INT64),
            ChunkSpec.unflat(MAP_STRING_INT64),
            ChunkSpec.unflat(ARRAY_STRING));
    List<Batch> batches = new ArrayList<>();
    for (int b = 0; b < 4; b++) {
      Object[][] maps = new Object[3][];
      Object[][] arrays = new Object[2][];
      for (int i = 0; i < maps.length; i++) {
        maps[i] = row(payloads(b * 3L + i)[3]);
      }
      for (int i = 0; i < arrays.length; i++) {
        arrays[i] = row(payloads(b * 2L + i + 1)[1]);
      }
      batches.add(Batch.of(new Object[][] {row((long) (3 - b))}, maps, arrays).times(2));
    }
    List<List<Object>> expanded = new ArrayList<>();
    for (int b = 3; b >= 0; b--) {
      Batch batch = batches.get(b);
      for (int copy = 0; copy < 2; copy++) {
        for (Object[] map : batch.chunks()[1]) {
          for (Object[] array : batch.chunks()[2]) {
            expanded.add(List.of(batch.chunks()[0][0][0], wrap(map[0]), wrap(array[0])));
          }
        }
      }
    }
    Outcome outcome =
        run(OrderByNestedPlans.windowed(new Source(chunks, batches), 3, 20, Key.asc(0, 0)), 1);
    List<List<Object>> actual = new ArrayList<>();
    for (List<Object> tuple : outcome.tuples()) {
      actual.add(List.of(tuple.get(0), wrap(tuple.get(1)), wrap(tuple.get(2))));
    }
    assertEquals(expanded.subList(3, 23), actual);
  }

  /** Lets null tuple members pass {@link List#of}. */
  private static Object wrap(Object value) {
    return value == null ? "<null>" : value;
  }
}
