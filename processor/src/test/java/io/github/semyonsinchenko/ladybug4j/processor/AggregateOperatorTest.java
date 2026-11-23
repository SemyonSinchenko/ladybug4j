package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Agg;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Batch;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.ChunkSpec;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Outcome;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Source;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The aggregate operators of change 43 over hand-checked rows: the sink's factorization shapes
 * (task 4.1), the hash-aggregate scan's merge and emission (task 4.2), the simple aggregate (task
 * 4.3), the profile (task 4.5), and the worker, partition, and reset sweep (task 5.1).
 */
@Timeout(300)
class AggregateOperatorTest {

  private static final LogicalTypeId INT64 = LogicalTypeId.INT64;
  private static final LogicalTypeId STRING = LogicalTypeId.STRING;
  private static final LogicalTypeId DATE = LogicalTypeId.DATE;
  private static final LogicalTypeId BOOL = LogicalTypeId.BOOL;
  private static final LogicalTypeId ID = LogicalTypeId.INTERNAL_ID;
  private static final LogicalTypeId INT8 = LogicalTypeId.INT8;
  private static final LogicalTypeId UINT8 = LogicalTypeId.UINT8;
  private static final LogicalTypeId UINT64 = LogicalTypeId.UINT64;

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  private static ExecutionOptions options(int threads) {
    return ExecutionOptions.withThreads(threads);
  }

  private Outcome run(PhysicalPlan plan, int threads) {
    return AggregateTestPlans.run(plan, options(threads), governor);
  }

  private static DataPos at(int chunk, int slot) {
    return new DataPos(chunk, slot);
  }

  // ---------------------------------------------------------------------------------------------
  // Task 4.2: grouping, every function, DISTINCT, nulls.

  @Test
  void theScanCountsTheRealWidthOfEveryKeyFormItCopiesOut() {
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.unflat(BOOL, INT64, DATE, STRING, ID)),
            List.of(
                Batch.of(
                    new Object[][] {
                      row(true, 1L, 5, "ab", new long[] {0, 3}),
                      row(false, 2L, 6, "", new long[] {1, 4}),
                      row((Object) null, (Object) null, (Object) null, (Object) null, (Object) null)
                    })));
    Outcome outcome =
        run(
            AggregateTestPlans.plan(
                source,
                List.of(at(0, 0), at(0, 1), at(0, 2), at(0, 3), at(0, 4)),
                List.of(Agg.countStar())),
            1);
    assertEquals(3, outcome.rows().size(), "two values and one null group");
    // Three emitted groups including the null one: BOOL 1 byte, INT64 8, DATE 4, STRING bytes + 4
    // per row, internal ID 16.
    long expected = 3L * 1 + 3L * 8 + 3L * 4 + (2 + 4L * 3) + 3L * 16;
    assertEquals(expected, outcome.profile().get(QueryProfile.Metric.BYTES_COPIED, 2));
  }

  @Test
  void nullFormsOneGroup() {
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.unflat(STRING)),
            List.of(
                Batch.of(
                    new Object[][] {
                      row("a"), row((Object) null), row("a"), row((Object) null), row("b")
                    })));
    for (int threads : new int[] {1, 4}) {
      assertEquals(
          List.of("a|2", "b|1", "null|2"),
          run(AggregateTestPlans.plan(source, List.of(at(0, 0)), List.of(Agg.countStar())), threads)
              .rows());
    }
  }

  @Test
  void multiColumnInternalIdAndStringKeysCompareEveryColumn() {
    long[] a = {0, 1};
    long[] b = {1, 1};
    long[] c = {0, 2};
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.unflat(ID, STRING)),
            List.of(
                Batch.of(
                    new Object[][] {
                      row(a, "x"),
                      row(a, "x"),
                      row(b, "x"),
                      row(a, "y"),
                      row(c, "x"),
                      row(a, null),
                      row(a, null)
                    })));
    assertEquals(
        List.of("0:1|null|2", "0:1|x|2", "0:1|y|1", "0:2|x|1", "1:1|x|1"),
        run(
                AggregateTestPlans.plan(
                    source, List.of(at(0, 0), at(0, 1)), List.of(Agg.countStar())),
                2)
            .rows());
  }

  /** Every function over BOOL, INT64, DATE, and STRING, grouped by a string and ungrouped. */
  private static Source everyFunctionSource() {
    return new Source(
        0,
        List.of(ChunkSpec.unflat(STRING, INT64, DATE, BOOL, STRING)),
        List.of(
            Batch.of(
                new Object[][] {
                  row("a", 5L, 100, true, "m"),
                  row("a", 5L, 50, false, "zz"),
                  row("a", null, null, null, null),
                  row("b", -3L, 10, true, "é"),
                  row("b", 7L, 10, true, "")
                })));
  }

  private static List<Agg> everyFunction() {
    return List.of(
        Agg.countStar(),
        Agg.of(AggregateKind.COUNT, 0, 1, INT64),
        Agg.of(AggregateKind.SUM, 0, 1, INT64),
        Agg.of(AggregateKind.AVG, 0, 1, INT64),
        Agg.of(AggregateKind.MIN, 0, 1, INT64),
        Agg.of(AggregateKind.MAX, 0, 1, INT64),
        Agg.of(AggregateKind.MIN, 0, 2, DATE),
        Agg.of(AggregateKind.MAX, 0, 2, DATE),
        Agg.of(AggregateKind.MIN, 0, 3, BOOL),
        Agg.of(AggregateKind.MAX, 0, 3, BOOL),
        Agg.of(AggregateKind.MIN, 0, 4, STRING),
        Agg.of(AggregateKind.MAX, 0, 4, STRING));
  }

  @Test
  void everyFunctionGroupedAndUngroupedMatchesHandCheckedResults() {
    for (int threads : new int[] {1, 3}) {
      assertEquals(
          List.of("a|3|2|10|5.0|5|5|50|100|false|true|m|zz", "b|2|2|4|2.0|-3|7|10|10|true|true||é"),
          run(
                  AggregateTestPlans.plan(
                      everyFunctionSource(), List.of(at(0, 0)), everyFunction()),
                  threads)
              .rows());
      assertEquals(
          List.of("5|4|14|3.5|-3|7|10|100|false|true||é"),
          run(AggregateTestPlans.plan(everyFunctionSource(), List.of(), everyFunction()), threads)
              .rows());
    }
  }

  @Test
  void distinctFormsEqualTheFunctionOverTheDistinctValues() {
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.unflat(STRING, INT64, STRING)),
            List.of(
                Batch.of(
                    new Object[][] {
                      row("a", 1L, "q"),
                      row("a", 1L, "q"),
                      row("a", 2L, "p"),
                      row("a", null, null),
                      row("a", 2L, "a-much-longer-string-than-twelve"),
                      row("a", 3L, "p"),
                      row("b", 4L, "x"),
                      row("b", 4L, "x")
                    })));
    List<Agg> distinct =
        List.of(
            Agg.distinct(AggregateKind.COUNT, 0, 1, INT64),
            Agg.distinct(AggregateKind.SUM, 0, 1, INT64),
            Agg.distinct(AggregateKind.AVG, 0, 1, INT64),
            Agg.distinct(AggregateKind.MIN, 0, 1, INT64),
            Agg.distinct(AggregateKind.MAX, 0, 1, INT64),
            Agg.distinct(AggregateKind.COUNT, 0, 2, STRING),
            Agg.distinct(AggregateKind.MIN, 0, 2, STRING),
            Agg.distinct(AggregateKind.MAX, 0, 2, STRING));
    for (int threads : new int[] {1, 4}) {
      assertEquals(
          List.of("a|3|6|2.0|1|3|3|a-much-longer-string-than-twelve|q", "b|1|4|4.0|4|4|1|x|x"),
          run(AggregateTestPlans.plan(source, List.of(at(0, 0)), distinct), threads).rows());
      assertEquals(
          List.of("4|10|2.5|1|4|4|a-much-longer-string-than-twelve|x"),
          run(AggregateTestPlans.plan(source, List.of(), distinct), threads).rows());
    }
  }

  /**
   * INT8, UINT8 and UINT64 arguments grouped by a string: row values share byte patterns across
   * signedness (-1 and 255, 2^63 and INT64_MIN), and the UINT64 sums pass 2^64.
   */
  private static Source integerWidthSource() {
    return new Source(
        0,
        List.of(ChunkSpec.unflat(STRING, INT8, UINT8, UINT64)),
        List.of(
            Batch.of(
                new Object[][] {
                  row("a", -128L, 255L, -1L),
                  row("a", 127L, 1L, -3L),
                  row("a", null, null, null),
                  row("a", 127L, 255L, -1L),
                  row("b", -1L, 128L, Long.MIN_VALUE),
                  row("b", 5L, 0L, 1L)
                })));
  }

  private static List<Agg> integerWidthFunctions(boolean distinct) {
    List<Agg> aggregates = new ArrayList<>();
    for (AggregateKind kind :
        List.of(AggregateKind.SUM, AggregateKind.AVG, AggregateKind.MIN, AggregateKind.MAX)) {
      aggregates.add(distinct ? Agg.distinct(kind, 0, 1, INT8) : Agg.of(kind, 0, 1, INT8));
    }
    for (LogicalTypeId type : List.of(UINT8, UINT64)) {
      for (AggregateKind kind : List.of(AggregateKind.AVG, AggregateKind.MIN, AggregateKind.MAX)) {
        aggregates.add(
            distinct
                ? Agg.distinct(kind, 0, type == UINT8 ? 2 : 3, type)
                : Agg.of(kind, 0, type == UINT8 ? 2 : 3, type));
      }
    }
    return aggregates;
  }

  /**
   * The UINT64 averages are native's: the uint128 sum goes through {@code high * UINT64_MAX + low}
   * in 64-bit long double arithmetic, then the quotient by the count is rounded to double.
   */
  @Test
  void integerWidthArgumentsGroupedUngroupedAndDistinctMatchHandCheckedResults() {
    String maxUInt64 = "18446744073709551615";
    String twoPow63 = "9223372036854775808";
    for (int threads : new int[] {1, 3}) {
      assertEquals(
          List.of(
              "a|126|42.0|-128|127|170.33333333333334|1|255|1.8446744073709552E19|"
                  + "18446744073709551613|"
                  + maxUInt64,
              "b|4|2.0|-1|5|64.0|0|128|4.611686018427388E18|1|" + twoPow63),
          run(
                  AggregateTestPlans.plan(
                      integerWidthSource(), List.of(at(0, 0)), integerWidthFunctions(false)),
                  threads)
              .rows());
      assertEquals(
          List.of("130|26.0|-128|127|127.8|0|255|1.2912720851596685E19|1|" + maxUInt64),
          run(
                  AggregateTestPlans.plan(
                      integerWidthSource(), List.of(), integerWidthFunctions(false)),
                  threads)
              .rows());
      assertEquals(
          List.of(
              "a|-1|-0.5|-128|127|128.0|1|255|1.8446744073709552E19|18446744073709551613|"
                  + maxUInt64,
              "b|4|2.0|-1|5|64.0|0|128|4.611686018427388E18|1|" + twoPow63),
          run(
                  AggregateTestPlans.plan(
                      integerWidthSource(), List.of(at(0, 0)), integerWidthFunctions(true)),
                  threads)
              .rows());
      assertEquals(
          List.of("3|0.75|-128|127|96.0|0|255|1.152921504606847E19|1|" + maxUInt64),
          run(
                  AggregateTestPlans.plan(
                      integerWidthSource(), List.of(), integerWidthFunctions(true)),
                  threads)
              .rows());
    }
  }

  @Test
  void anAllNullGroupCountsZeroAndReturnsNullElsewhere() {
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.unflat(STRING, INT64)),
            List.of(Batch.of(new Object[][] {row("n", null), row("n", null), row("v", 1L)})));
    List<Agg> aggregates =
        List.of(
            Agg.of(AggregateKind.COUNT, 0, 1, INT64),
            Agg.countStar(),
            Agg.of(AggregateKind.SUM, 0, 1, INT64),
            Agg.of(AggregateKind.AVG, 0, 1, INT64),
            Agg.of(AggregateKind.MIN, 0, 1, INT64),
            Agg.of(AggregateKind.MAX, 0, 1, INT64));
    assertEquals(
        List.of("n|0|2|null|null|null|null", "v|1|1|1|1.0|1|1"),
        run(AggregateTestPlans.plan(source, List.of(at(0, 0)), aggregates), 2).rows());
  }

  // ---------------------------------------------------------------------------------------------
  // Task 4.3: the simple aggregate.

  @Test
  void anUngroupedAggregateOverEmptyInputReturnsOneRow() {
    Source empty = new Source(0, List.of(ChunkSpec.unflat(INT64, STRING)), List.of(), 0);
    List<Agg> aggregates =
        List.of(
            Agg.countStar(),
            Agg.distinct(AggregateKind.COUNT, 0, 0, INT64),
            Agg.of(AggregateKind.SUM, 0, 0, INT64),
            Agg.of(AggregateKind.MIN, 0, 1, STRING));
    for (int threads : new int[] {1, 4}) {
      assertEquals(
          List.of("0|0|null|null"),
          run(AggregateTestPlans.plan(empty, List.of(), aggregates), threads).rows());
      assertEquals(
          List.of(),
          run(AggregateTestPlans.plan(empty, List.of(at(0, 0)), aggregates), threads).rows());
    }
  }

  @Test
  void anUngroupedCountDistinctCountsEachValueOnceAcrossWorkers() {
    List<Batch> batches = new ArrayList<>();
    for (int b = 0; b < 8; b++) {
      Object[][] rows = new Object[500][];
      for (int i = 0; i < rows.length; i++) {
        rows[i] = row(i % 7 == 0 ? null : (long) ((b * 500 + i) % 1234));
      }
      batches.add(Batch.of(rows));
    }
    Source source = new Source(0, List.of(ChunkSpec.unflat(INT64)), batches);
    for (int threads : new int[] {1, 4}) {
      assertEquals(
          List.of("1234|4000"),
          run(
                  AggregateTestPlans.plan(
                      source,
                      List.of(),
                      List.of(Agg.distinct(AggregateKind.COUNT, 0, 0, INT64), Agg.countStar())),
                  threads)
              .rows());
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Task 4.1: factorization shapes against the explicitly flattened input.

  /**
   * The rows a factorized batch stands for: the cross product of every chunk's selected rows (one
   * row for a flat chunk), repeated by the multiplicity, as one unflat chunk.
   */
  private static Batch flattened(Source source, Batch batch) {
    List<Object[]> rows = new ArrayList<>();
    rows.add(new Object[0]);
    for (int c = 0; c < source.chunks.size(); c++) {
      Object[][] chunk = batch.chunks()[c];
      List<Object[]> next = new ArrayList<>();
      for (Object[] prefix : rows) {
        int first = source.chunks.get(c).flat() ? batch.flatPositions()[c] : 0;
        int last = source.chunks.get(c).flat() ? first + 1 : chunk.length;
        for (int r = first; r < last; r++) {
          Object[] combined = new Object[prefix.length + chunk[r].length];
          System.arraycopy(prefix, 0, combined, 0, prefix.length);
          System.arraycopy(chunk[r], 0, combined, prefix.length, chunk[r].length);
          next.add(combined);
        }
      }
      rows = next;
    }
    List<Object[]> repeated = new ArrayList<>();
    for (long m = 0; m < batch.multiplicity(); m++) {
      repeated.addAll(rows);
    }
    return Batch.of(repeated.toArray(Object[][]::new));
  }

  private static Source flattened(Source source) {
    List<LogicalTypeId> types = new ArrayList<>();
    for (ChunkSpec chunk : source.chunks) {
      types.addAll(chunk.types());
    }
    List<Batch> batches = new ArrayList<>();
    for (Batch batch : source.batches) {
      batches.add(flattened(source, batch));
    }
    return new Source(0, List.of(new ChunkSpec(false, types)), batches);
  }

  /** The flattened input's position of {@code position}: chunks laid side by side. */
  private static DataPos flat(Source source, DataPos position) {
    int slot = position.vectorPosition();
    for (int c = 0; c < position.chunkPosition(); c++) {
      slot += source.chunks.get(c).types().size();
    }
    return at(0, slot);
  }

  private void assertMatchesFlattened(Source source, List<DataPos> keys, List<Agg> aggregates) {
    Source plain = flattened(source);
    List<DataPos> plainKeys = new ArrayList<>();
    for (DataPos key : keys) {
      plainKeys.add(flat(source, key));
    }
    List<Agg> plainAggregates = new ArrayList<>();
    for (Agg aggregate : aggregates) {
      plainAggregates.add(
          aggregate.argument() == null
              ? aggregate
              : new Agg(
                  aggregate.kind(),
                  aggregate.distinct(),
                  flat(source, aggregate.argument()),
                  aggregate.type()));
    }
    for (int threads : new int[] {1, 4}) {
      Outcome factorized = run(AggregateTestPlans.plan(source, keys, aggregates), threads);
      Outcome expected = run(AggregateTestPlans.plan(plain, plainKeys, plainAggregates), threads);
      assertEquals(expected.rows(), factorized.rows(), "with " + threads + " workers");
      assertTrue(!factorized.rows().isEmpty());
      // The aggregate (sink 1, scan 2) neither flattens nor copies its input; the root collector
      // materializes the result rows, as every result does.
      for (int operator : new int[] {1, 2}) {
        assertEquals(0, factorized.profile().get(QueryProfile.Metric.FLATTENED_ROWS, operator));
      }
      assertEquals(0, factorized.profile().get(QueryProfile.Metric.BYTES_COPIED, 1));
    }
  }

  private static final List<Agg> COUNT_SUM =
      List.of(
          Agg.countStar(),
          Agg.of(AggregateKind.COUNT, 0, 1, INT64),
          Agg.of(AggregateKind.SUM, 0, 1, INT64),
          Agg.of(AggregateKind.AVG, 0, 1, INT64),
          Agg.of(AggregateKind.MIN, 0, 1, INT64));

  @Test
  void flatKeysWithAFlatArgumentWeighEachTupleByTheOtherGroups() {
    Object[][] keys = {row("a", 1L), row("b", 2L), row("a", null)};
    Object[][] other = {row(10L), row(11L), row(12L)};
    List<Batch> batches = new ArrayList<>();
    for (int position = 0; position < 3; position++) {
      batches.add(Batch.of(keys, other).flatAt(position, -1).times(position + 1));
    }
    Source source =
        new Source(0, List.of(ChunkSpec.flat(STRING, INT64), ChunkSpec.unflat(INT64)), batches);
    assertMatchesFlattened(source, List.of(at(0, 0)), COUNT_SUM);
    assertMatchesFlattened(source, List.of(), COUNT_SUM);
  }

  @Test
  void unflatKeysWithTheArgumentInTheKeyGroupUpdateEachTuple() {
    Object[][] keys = {row("a", 1L), row("b", null), row("a", 3L), row("c", 4L)};
    Object[][] other = {row(10L), row(11L)};
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.unflat(STRING, INT64), ChunkSpec.unflat(INT64)),
            List.of(Batch.of(keys, other), Batch.of(keys, other).times(3)));
    assertMatchesFlattened(source, List.of(at(0, 0)), COUNT_SUM);
  }

  @Test
  void flatKeysWithAnUnflatArgumentUpdateAllOverTheArgumentSelection() {
    Object[][] keys = {row("a"), row("b")};
    Object[][] arguments = {row(5L), row((Object) null), row(7L), row(-2L)};
    Object[][] other = {row(1L), row(2L), row(3L)};
    List<Agg> aggregates =
        List.of(
            Agg.countStar(),
            Agg.of(AggregateKind.COUNT, 1, 0, INT64),
            Agg.of(AggregateKind.SUM, 1, 0, INT64),
            Agg.of(AggregateKind.MAX, 1, 0, INT64));
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.flat(STRING), ChunkSpec.unflat(INT64), ChunkSpec.unflat(INT64)),
            List.of(
                Batch.of(keys, arguments, other).flatAt(0, -1, -1),
                Batch.of(keys, arguments, other).flatAt(1, -1, -1).times(2)));
    assertMatchesFlattened(source, List.of(at(0, 0)), aggregates);
  }

  /** Change 43 "Factorized count and sum": a flat key, an unflat neighbour, another group of 3. */
  @Test
  void unflatKeysWithAnUnflatArgumentElsewhereUpdateAllForEachKey() {
    Object[][] keys = {row("a"), row("b"), row("a")};
    Object[][] arguments = {row(5L), row((Object) null), row(7L)};
    Object[][] other = {row(1L), row(2L), row(3L)};
    List<Agg> aggregates =
        List.of(
            Agg.countStar(),
            Agg.of(AggregateKind.COUNT, 1, 0, INT64),
            Agg.of(AggregateKind.SUM, 1, 0, INT64));
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.unflat(STRING), ChunkSpec.unflat(INT64), ChunkSpec.unflat(INT64)),
            List.of(Batch.of(keys, arguments, other), Batch.of(keys, arguments, other).times(2)));
    assertMatchesFlattened(source, List.of(at(0, 0)), aggregates);
    Source flatKey =
        new Source(
            0,
            List.of(ChunkSpec.flat(STRING), ChunkSpec.unflat(INT64), ChunkSpec.unflat(INT64)),
            List.of(Batch.of(keys, arguments, other).flatAt(2, -1, -1)));
    assertMatchesFlattened(flatKey, List.of(at(0, 0)), aggregates);
  }

  @Test
  void distinctAggregatesIgnoreMultiplicity() {
    Object[][] rows = {row("g", 1L), row("g", 1L), row("g", 2L), row("g", null)};
    Source source =
        new Source(0, List.of(ChunkSpec.unflat(STRING, INT64)), List.of(Batch.of(rows).times(4)));
    assertEquals(
        List.of("g|2|12"),
        run(
                AggregateTestPlans.plan(
                    source,
                    List.of(at(0, 0)),
                    List.of(
                        Agg.distinct(AggregateKind.COUNT, 0, 1, INT64),
                        Agg.of(AggregateKind.COUNT, 0, 1, INT64))),
                2)
            .rows());
  }

  // ---------------------------------------------------------------------------------------------
  // Task 4.5: the profile.

  private static Source numbered(int batches, int rows, int groups) {
    List<Batch> list = new ArrayList<>();
    for (int b = 0; b < batches; b++) {
      Object[][] data = new Object[rows][];
      for (int i = 0; i < rows; i++) {
        data[i] = row((long) ((b * rows + i) % groups));
      }
      list.add(Batch.of(data));
    }
    return new Source(0, List.of(ChunkSpec.unflat(INT64)), list);
  }

  @Test
  void countersMatchWork() {
    PhysicalPlan plan =
        AggregateTestPlans.plan(numbered(4, 250, 10), List.of(at(0, 0)), List.of(Agg.countStar()));
    Outcome one = run(plan, 1);
    assertEquals(10, one.rows().size());
    assertEquals(1000, one.profile().get(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, 1));
    assertEquals(10, one.profile().get(QueryProfile.Metric.AGGREGATE_GROUPS, 2));
    assertEquals(10, one.profile().get(QueryProfile.Metric.AGGREGATE_ENTRIES, 1));
    assertEquals(0, one.profile().get(QueryProfile.Metric.AGGREGATE_RESETS, 1));
    assertEquals(0, one.profile().get(QueryProfile.Metric.AGGREGATE_MERGED, 2));
    assertTrue(one.profile().get(QueryProfile.Metric.AGGREGATE_STATE_BYTES, 1) > 0);
    Outcome four = run(plan, 4);
    assertEquals(one.rows(), four.rows());
    for (QueryProfile.Metric metric :
        List.of(
            QueryProfile.Metric.AGGREGATE_INPUT_ROWS,
            QueryProfile.Metric.AGGREGATE_GROUPS,
            QueryProfile.Metric.AGGREGATE_RESETS)) {
      assertEquals(one.profile().total(metric), four.profile().total(metric), metric.name());
    }
    // Entries a second worker stored for the same groups are merged at the source.
    assertEquals(
        four.profile().get(QueryProfile.Metric.AGGREGATE_ENTRIES, 1) - 10,
        four.profile().get(QueryProfile.Metric.AGGREGATE_MERGED, 2));
  }

  // ---------------------------------------------------------------------------------------------
  // Task 4.2: partitions are released one at a time.

  /**
   * A pass-through operator (ID 3) that records the governor's bytes after each batch, under the
   * root collector (ID 4).
   */
  private static JoinTestPlans.TopFactory recording(List<Long> bytes) {
    return (child, id, types, outputs, descriptor) -> {
      PhysicalOperator recorder =
          new PhysicalOperator() {
            @Override
            public int id() {
              return id;
            }

            @Override
            public PhysicalOperatorType type() {
              return PhysicalOperatorType.FILTER;
            }

            @Override
            public List<PhysicalOperator> children() {
              return List.of(child);
            }

            @Override
            public OperatorLocalState createLocalState(
                WorkerContext worker, OperatorLocalState input) {
              return new StreamingState(id, worker) {
                @Override
                boolean next() {
                  if (!input.getNextTuple()) {
                    return false;
                  }
                  bytes.add(worker.governor().outstandingBytes());
                  return true;
                }
              };
            }

            @Override
            public String describe() {
              return "recording";
            }
          };
      return JoinTestPlans.collector().create(recorder, id + 1, types, outputs, descriptor);
    };
  }

  @Test
  void eachPartitionIsReleasedAfterItsGroupsAreEmitted() {
    List<Long> bytes = new CopyOnWriteArrayList<>();
    PhysicalPlan plan =
        AggregateTestPlans.plan(
            numbered(4, 2000, 4000),
            List.of(at(0, 0)),
            List.of(Agg.countStar(), Agg.of(AggregateKind.SUM, 0, 0, INT64)),
            recording(bytes));
    Outcome outcome = AggregateTestPlans.run(plan, options(1), governor);
    long stateBytes = outcome.profile().get(QueryProfile.Metric.AGGREGATE_STATE_BYTES, 1);
    assertEquals(4000, outcome.profile().get(QueryProfile.Metric.AGGREGATE_GROUPS, 2));
    assertEquals(16, bytes.size(), "one batch per partition of 250 groups");
    for (int i = 1; i < bytes.size(); i++) {
      assertTrue(bytes.get(i) < bytes.get(i - 1), "partition " + i + " released: " + bytes);
    }
    // The last batch holds only the scan's own buffers; at its peak the scan held them, every
    // partition, and the merge structures of one partition, smaller than two partitions here.
    long highWater = outcome.profile().pipelineMemoryHighWater(1);
    long ownBuffers = bytes.getLast();
    assertTrue(
        highWater - ownBuffers <= stateBytes + 2 * (stateBytes / 16),
        "high-water "
            + highWater
            + " over "
            + ownBuffers
            + " own bytes and "
            + stateBytes
            + " partition bytes");
  }

  // ---------------------------------------------------------------------------------------------
  // Task 5.1: workers, partitions, and directory resets do not change results.

  private static Source sweepSource() {
    List<Batch> batches = new ArrayList<>();
    for (int b = 0; b < 10; b++) {
      Object[][] rows = new Object[300][];
      for (int i = 0; i < rows.length; i++) {
        int n = b * 300 + i;
        rows[i] =
            row(
                (long) (n % 97),
                n % 11 == 0 ? null : (long) (n % 13),
                "s" + (n * 7 % 31) + (n % 2 == 0 ? "-with-a-long-tail" : ""));
      }
      batches.add(Batch.of(rows));
    }
    return new Source(0, List.of(ChunkSpec.unflat(INT64, INT64, STRING)), batches);
  }

  @Test
  void resultsAreEqualAcrossWorkersPartitionsAndDirectoryResets() {
    PhysicalPlan plan =
        AggregateTestPlans.plan(
            sweepSource(),
            List.of(at(0, 0)),
            List.of(
                Agg.distinct(AggregateKind.COUNT, 0, 1, INT64),
                Agg.of(AggregateKind.MIN, 0, 2, STRING),
                Agg.of(AggregateKind.SUM, 0, 1, INT64),
                Agg.countStar()));
    List<String> expected = null;
    for (int threads : new int[] {1, 4}) {
      for (int bits : new int[] {0, 4}) {
        for (int slots : new int[] {ExecutionOptions.DEFAULT_AGGREGATE_DIRECTORY_SLOTS, 16}) {
          ExecutionOptions options =
              options(threads).withHashPartitionBits(bits).withAggregateDirectorySlots(slots);
          Outcome outcome = AggregateTestPlans.run(plan, options, governor);
          String label = threads + " workers, " + (1 << bits) + " partitions, " + slots + " slots";
          assertEquals(97, outcome.rows().size(), label);
          if (expected == null) {
            expected = outcome.rows();
          }
          assertEquals(expected, outcome.rows(), label);
          long resets = outcome.profile().get(QueryProfile.Metric.AGGREGATE_RESETS, 1);
          assertEquals(slots == 16, resets > 0, label + ": " + resets + " resets");
        }
      }
    }
  }

  /**
   * Change 135.15, N2: grouped floating {@code MIN}/{@code MAX} over NaNs of both signs, signed
   * zeros and infinities are the {@link Double#compare} and {@link Float#compare} extremes with 1
   * and 4 workers, 1 and 16 partitions, and with directory resets.
   */
  @Test
  void floatingMinAndMaxWithNanAreIndependentOfWorkersAndPartitions() {
    double[] specials = {
      Double.NaN,
      Double.longBitsToDouble(0xfff8000000000001L),
      0.0,
      -0.0,
      Double.POSITIVE_INFINITY,
      Double.NEGATIVE_INFINITY
    };
    int groups = 23;
    double[] minimum = new double[groups];
    double[] maximum = new double[groups];
    float[] floatMinimum = new float[groups];
    float[] floatMaximum = new float[groups];
    java.util.Arrays.fill(minimum, Double.NaN);
    java.util.Arrays.fill(maximum, Double.NEGATIVE_INFINITY);
    java.util.Arrays.fill(floatMinimum, Float.NaN);
    java.util.Arrays.fill(floatMaximum, Float.NEGATIVE_INFINITY);
    List<Batch> batches = new ArrayList<>();
    java.util.SplittableRandom random = new java.util.SplittableRandom(13515);
    for (int b = 0; b < 10; b++) {
      Object[][] rows = new Object[300][];
      for (int i = 0; i < rows.length; i++) {
        int n = b * 300 + i;
        int group = n % groups;
        double value =
            random.nextInt(4) == 0
                ? specials[random.nextInt(specials.length)]
                : random.nextInt(-50, 50) / 4.0;
        float single = (float) value;
        rows[i] = row((long) group, value, single);
        if (Double.compare(value, minimum[group]) < 0) {
          minimum[group] = value;
        }
        if (Double.compare(value, maximum[group]) > 0) {
          maximum[group] = value;
        }
        if (Float.compare(single, floatMinimum[group]) < 0) {
          floatMinimum[group] = single;
        }
        if (Float.compare(single, floatMaximum[group]) > 0) {
          floatMaximum[group] = single;
        }
      }
      batches.add(Batch.of(rows));
    }
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.unflat(INT64, LogicalTypeId.DOUBLE, LogicalTypeId.FLOAT)),
            batches);
    PhysicalPlan plan =
        AggregateTestPlans.plan(
            source,
            List.of(at(0, 0)),
            List.of(
                Agg.of(AggregateKind.MIN, 0, 1, LogicalTypeId.DOUBLE),
                Agg.of(AggregateKind.MAX, 0, 1, LogicalTypeId.DOUBLE),
                Agg.of(AggregateKind.MIN, 0, 2, LogicalTypeId.FLOAT),
                Agg.of(AggregateKind.MAX, 0, 2, LogicalTypeId.FLOAT)));
    List<String> expected = null;
    for (int threads : new int[] {1, 4}) {
      for (int bits : new int[] {0, 4}) {
        for (int slots : new int[] {ExecutionOptions.DEFAULT_AGGREGATE_DIRECTORY_SLOTS, 16}) {
          ExecutionOptions options =
              options(threads).withHashPartitionBits(bits).withAggregateDirectorySlots(slots);
          Outcome outcome = AggregateTestPlans.run(plan, options, governor);
          String label = threads + " workers, " + (1 << bits) + " partitions, " + slots + " slots";
          assertEquals(groups, outcome.rows().size(), label);
          if (expected == null) {
            expected = outcome.rows();
            for (int group = 0; group < groups; group++) {
              String wanted =
                  group
                      + "|"
                      + minimum[group]
                      + "|"
                      + maximum[group]
                      + "|"
                      + (double) floatMinimum[group]
                      + "|"
                      + (double) floatMaximum[group];
              assertTrue(expected.contains(wanted), wanted + " in " + expected);
            }
          }
          assertEquals(expected, outcome.rows(), label);
        }
      }
    }
  }

  /**
   * Change 135.17, D2: under grouping equality every NaN, of any sign and payload, is one {@code
   * DOUBLE} or {@code FLOAT} group key, distinct value and {@code COUNT(DISTINCT)} value, emitted
   * as the canonical NaN, and signed zeros are one value, with 1 and 4 workers, 1 and 16
   * partitions, and with directory resets. Keys hold no -0.0, whose emitted sign depends on the
   * arrival order.
   */
  @Test
  void everyNaNIsOneGroupKeyAndDistinctValueAcrossWorkersAndPartitions() {
    double[] nans = {
      Double.NaN,
      Double.longBitsToDouble(0xfff8_0000_0000_0000L),
      Double.longBitsToDouble(0x7ff0_0000_dead_beefL),
      Double.longBitsToDouble(0xffff_ffff_ffff_ffffL)
    };
    double[] keyValues = {0.0, 1.5, -1.5, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    double[] argumentValues = {0.0, -0.0, 2.5};
    List<Batch> batches = new ArrayList<>();
    java.util.SplittableRandom random = new java.util.SplittableRandom(13517);
    java.util.Map<String, java.util.Set<Long>> doubleGroups = new java.util.TreeMap<>();
    java.util.Map<String, Long> doubleCounts = new java.util.TreeMap<>();
    java.util.Set<Long> distinctArguments = new java.util.HashSet<>();
    for (int b = 0; b < 10; b++) {
      Object[][] rows = new Object[300][];
      for (int i = 0; i < rows.length; i++) {
        int pick = random.nextInt(10);
        Double key =
            pick == 0
                ? null
                : pick < 5 ? nans[random.nextInt(nans.length)] : keyValues[random.nextInt(5)];
        double argument =
            random.nextBoolean()
                ? nans[random.nextInt(nans.length)]
                : argumentValues[random.nextInt(argumentValues.length)];
        Float floatKey = key == null ? null : Float.valueOf((float) (double) key);
        rows[i] = row(key, floatKey, argument);
        String rendered = key == null ? "null" : Double.toString(key);
        long canonical = argument == 0 ? 0 : Double.doubleToLongBits(argument);
        doubleGroups.computeIfAbsent(rendered, k -> new java.util.HashSet<>()).add(canonical);
        doubleCounts.merge(rendered, 1L, Long::sum);
        distinctArguments.add(canonical);
      }
      batches.add(Batch.of(rows));
    }
    List<String> grouped = new ArrayList<>();
    for (String key : doubleGroups.keySet()) {
      grouped.add(key + "|" + doubleCounts.get(key) + "|" + doubleGroups.get(key).size());
    }
    grouped.sort(null);
    List<String> keys = new ArrayList<>(doubleGroups.keySet());
    keys.sort(null);
    Source source =
        new Source(
            0,
            List.of(
                ChunkSpec.unflat(LogicalTypeId.DOUBLE, LogicalTypeId.FLOAT, LogicalTypeId.DOUBLE)),
            batches);
    List<Agg> aggregates =
        List.of(Agg.countStar(), Agg.distinct(AggregateKind.COUNT, 0, 2, LogicalTypeId.DOUBLE));
    for (int threads : new int[] {1, 4}) {
      for (int bits : new int[] {0, 4}) {
        for (int slots : new int[] {ExecutionOptions.DEFAULT_AGGREGATE_DIRECTORY_SLOTS, 16}) {
          ExecutionOptions options =
              options(threads).withHashPartitionBits(bits).withAggregateDirectorySlots(slots);
          String label = threads + " workers, " + (1 << bits) + " partitions, " + slots + " slots";
          for (int key = 0; key < 2; key++) {
            // The FLOAT key widens exactly, so it renders like the DOUBLE key it came from.
            Outcome outcome =
                AggregateTestPlans.run(
                    AggregateTestPlans.plan(source, List.of(at(0, key)), aggregates),
                    options,
                    governor);
            assertEquals(grouped, outcome.rows(), label + ", key " + key);
            Outcome distinct =
                AggregateTestPlans.run(
                    AggregateTestPlans.distinct(source, List.of(at(0, key)), OptionalLong.empty()),
                    options,
                    governor);
            assertEquals(keys, distinct.rows(), label + ", DISTINCT key " + key);
          }
          Outcome ungrouped =
              AggregateTestPlans.run(
                  AggregateTestPlans.plan(
                      source,
                      List.of(),
                      List.of(
                          Agg.distinct(AggregateKind.COUNT, 0, 0, LogicalTypeId.DOUBLE),
                          Agg.distinct(AggregateKind.COUNT, 0, 1, LogicalTypeId.FLOAT),
                          Agg.distinct(AggregateKind.COUNT, 0, 2, LogicalTypeId.DOUBLE))),
                  options,
                  governor);
          long keyCount = keys.size() - 1;
          assertEquals(
              List.of(keyCount + "|" + keyCount + "|" + distinctArguments.size()),
              ungrouped.rows(),
              label + ", ungrouped COUNT(DISTINCT)");
          assertTrue(keys.contains("NaN") && distinctArguments.size() == 3, label);
        }
      }
    }
  }
}
