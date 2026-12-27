package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyHashing;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Agg;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Batch;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.ChunkSpec;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Source;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByTestPlans.Key;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeys;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code INTERVAL} keys: one hash and equality by the normalized key on every path, the canonical
 * spelling of group keys at the top level and in nested leaves, raw spelling in join tables, {@code
 * MIN}/{@code MAX} with canonical state, and the normalized order key.
 */
@Timeout(300)
class IntervalKeysTest {

  private static final LogicalTypeId INTERVAL = LogicalTypeId.INTERVAL;
  private static final LogicalType INTERVAL_TYPE = LogicalType.of(INTERVAL);
  private static final long HOUR = 3_600_000_000L;
  private static final long DAY = 24 * HOUR;
  private static final long[] MONTH = words(1, 0, 0);
  private static final long[] THIRTY_DAYS = words(0, 30, 0);
  private static final long[] HOURS_720 = words(0, 0, 720 * HOUR);
  private static final long[] ONE_DAY = words(0, 1, 0);
  private static final long[] CARRY = words(0, 29, DAY);
  private static final long[] THIRTY_ONE = words(0, 31, 0);

  private final MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());

  private static long[] words(int months, int days, long micros) {
    return new long[] {IntervalMath.word0(months, days), micros};
  }

  private static Int128 int128(long[] value) {
    return new Int128(value[0], value[1]);
  }

  private static List<List<long[]>> orders(long[]... values) {
    List<List<long[]>> out = new ArrayList<>();
    permute(new ArrayList<>(List.of(values)), 0, out);
    return out;
  }

  private static void permute(List<long[]> values, int from, List<List<long[]>> out) {
    if (from == values.size()) {
      out.add(List.copyOf(values));
      return;
    }
    for (int i = from; i < values.size(); i++) {
      java.util.Collections.swap(values, from, i);
      permute(values, from + 1, out);
      java.util.Collections.swap(values, from, i);
    }
  }

  private static Source source(List<long[]> values) {
    Object[][] rows = new Object[values.size()][];
    for (int i = 0; i < rows.length; i++) {
      rows[i] = row((Object) values.get(i));
    }
    return new Source(0, List.of(ChunkSpec.unflat(INTERVAL)), List.of(Batch.of(rows)));
  }

  private List<String> run(PhysicalPlan plan, int threads) {
    return AggregateTestPlans.run(plan, ExecutionOptions.withThreads(threads), governor).rows();
  }

  @Test
  void everyHashPathReturnsTheNormalizedHash() {
    long expected = StringKernels.murmurHash64(30) ^ StringKernels.murmurHash64(0);
    try (MemoryScope scope = MemoryScope.create("interval-hash", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(8, governor, scope);
      try (ValueVector keys =
              ValueVector.allocate(VectorLayout.fixedWidth(16, true), 8, state, governor, scope);
          ValueVector hashes =
              ValueVector.allocate(VectorLayout.fixedWidth(8, false), 8, state, governor, scope)) {
        long[][] values = {MONTH, THIRTY_DAYS, HOURS_720, CARRY};
        for (int i = 0; i < values.length; i++) {
          keys.setInt128(i, values[i][0], values[i][1]);
        }
        keys.setNull(4);
        keys.setBaseAndCount(0, 5);
        hashes.setBaseAndCount(0, 5);
        VectorHashFunctions.computeHash(
            KeyType.INTERVAL, keys, SelectionVector.all(0, 5), hashes.openWriteView(0, 5));
        long[] into = new long[5];
        KeyHashing.hashInto(KeyType.INTERVAL, keys.view(), new int[] {0, 1, 2, 3, 4}, 5, into);
        for (int i = 0; i < 4; i++) {
          assertEquals(expected, KeyHashing.hashAt(KeyType.INTERVAL, keys.view(), i));
          assertEquals(expected, into[i]);
          assertEquals(expected, hashes.view().getLong(i));
        }
        assertEquals(NativeFormat.HASH_NULL, into[4]);
        assertEquals(NativeFormat.HASH_NULL, hashes.view().getLong(4));
      }
      state.close();
    }
  }

  @Test
  void nestedLeavesCompareAndHashByTheNormalizedRule() {
    for (LogicalType type :
        List.of(
            LogicalType.list(INTERVAL_TYPE),
            LogicalType.struct(List.of(new LogicalType.StructField("a", INTERVAL_TYPE))))) {
      boolean list = type.id() == LogicalTypeId.LIST;
      KeyShape shape = KeyShape.of(type);
      try (MemoryScope scope = MemoryScope.create("interval-nested", ScopeRole.WORKER);
          NestedValues nested = new NestedValues(shape, governor)) {
        DataChunkState state = DataChunkState.create(3, governor, scope);
        try (ValueVector vector =
            NestedTestValues.vector(
                type,
                List.of(
                    nestedValue(list, MONTH),
                    nestedValue(list, THIRTY_DAYS),
                    nestedValue(list, words(0, 31, 0))),
                state,
                governor,
                scope)) {
          vector.setBaseAndCount(0, 3);
          var view = vector.view();
          assertTrue(nested.equalAt(shape, view, 0, shape, view, 1), type.toString());
          assertTrue(!nested.equalAt(shape, view, 0, shape, view, 2), type.toString());
          assertEquals(nested.hashAt(shape, view, 0), nested.hashAt(shape, view, 1));
          assertEquals(0, nested.compareAt(shape, view, 0, shape, view, 1));
          assertTrue(nested.compareAt(shape, view, 0, shape, view, 2) < 0);
        }
        state.close();
      }
    }
  }

  private static Object nestedValue(boolean list, long[] value) {
    return list ? List.of(int128(value)) : NestedTestValues.struct(int128(value));
  }

  @Test
  void groupKeysTakeOneSpellingInEveryOrder() {
    for (List<long[]> order : orders(MONTH, THIRTY_DAYS, HOURS_720, CARRY)) {
      for (int threads : new int[] {1, 4}) {
        assertEquals(
            List.of("1,0,0|4"),
            run(
                AggregateTestPlans.plan(
                    source(order), List.of(new DataPos(0, 0)), List.of(Agg.countStar())),
                threads));
        assertEquals(
            List.of("1,0,0"),
            run(
                AggregateTestPlans.distinct(
                    source(order), List.of(new DataPos(0, 0)), OptionalLong.empty()),
                threads));
        assertEquals(
            List.of("1"),
            run(
                AggregateTestPlans.plan(
                    source(order),
                    List.of(),
                    List.of(Agg.distinct(AggregateKind.COUNT, 0, 0, INTERVAL))),
                threads));
      }
    }
  }

  @Test
  void aSubDayNegativeKeepsItsSignAndExtremesStayRepresentable() {
    assertEquals(
        List.of("0,0,-1|1"),
        run(
            AggregateTestPlans.plan(
                source(List.of(words(0, 0, -1))),
                List.of(new DataPos(0, 0)),
                List.of(Agg.countStar())),
            1));
    int[] ints = {Integer.MIN_VALUE, -1, 0, 1, Integer.MAX_VALUE};
    long[] longs = {Long.MIN_VALUE, -1, 0, 1, Long.MAX_VALUE};
    for (int months : ints) {
      for (int days : ints) {
        for (long micros : longs) {
          long word0 = IntervalMath.word0(months, days);
          long canonicalWord0 = IntervalMath.canonicalWord0(word0, micros);
          long canonicalMicros = IntervalMath.canonicalMicros(word0, micros);
          assertTrue(IntervalMath.equal(word0, micros, canonicalWord0, canonicalMicros));
          assertEquals(
              canonicalWord0, IntervalMath.canonicalWord0(canonicalWord0, canonicalMicros));
          assertEquals(
              canonicalMicros, IntervalMath.canonicalMicros(canonicalWord0, canonicalMicros));
        }
      }
    }
  }

  @Test
  void nestedGroupLeavesTakeTheCanonicalSpelling() {
    LogicalType list = LogicalType.list(INTERVAL_TYPE);
    LogicalType array = LogicalType.array(INTERVAL_TYPE, 2);
    LogicalType struct =
        LogicalType.struct(List.of(new LogicalType.StructField("a", INTERVAL_TYPE)));
    LogicalType map = LogicalType.map(INTERVAL_TYPE, LogicalType.INT64);
    LogicalType union =
        LogicalType.union(
            List.of(
                new LogicalType.StructField("i", LogicalType.INT64),
                new LogicalType.StructField("v", INTERVAL_TYPE)));
    Int128 canonical = int128(MONTH);
    for (long[] spelling : List.of(MONTH, THIRTY_DAYS, HOURS_720)) {
      Int128 raw = int128(spelling);
      assertStored(list, List.of(raw), List.of(canonical));
      assertStored(array, List.of(raw, raw), List.of(canonical, canonical));
      assertStored(struct, NestedTestValues.struct(raw), NestedTestValues.struct(canonical));
      assertStored(
          map,
          List.of(NestedTestValues.struct(raw, 7L)),
          List.of(NestedTestValues.struct(canonical, 7L)));
      assertStored(union, NestedTestValues.union(1, raw), NestedTestValues.union(1, canonical));
    }
  }

  /** Spec scenario "Nested leaves": each input order, on one worker and across four. */
  @Test
  void nestedLeavesAreCanonicalInEveryOrderAndAcrossWorkers() {
    LogicalType list = LogicalType.list(INTERVAL_TYPE);
    LogicalType struct =
        LogicalType.struct(List.of(new LogicalType.StructField("a", INTERVAL_TYPE)));
    for (LogicalType type : List.of(list, struct)) {
      boolean isList = type.id() == LogicalTypeId.LIST;
      Object canonical = nestedValue(isList, MONTH);
      for (List<long[]> order : orders(THIRTY_DAYS, MONTH, HOURS_720)) {
        Object[][] rows = new Object[order.size()][];
        for (int i = 0; i < rows.length; i++) {
          rows[i] = new Object[] {nestedValue(isList, order.get(i))};
        }
        try (HashTableFixture fixture =
            HashTableFixture.nested(
                governor,
                ExecutionOptions.withThreads(1),
                List.of(type),
                KeyEquality.GROUPING,
                false)) {
          HashTable.WorkerPartitions partitions =
              fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
          partitions.openDirectory(64);
          long[] handles = fixture.findOrAppend(partitions, rows, 0);
          assertEquals(handles[0], handles[1], "one group");
          assertEquals(handles[0], handles[2], "one group");
          assertEquals(
              canonical,
              NestedTestValues.readAll(partitions.keys(handles[0]).nestedStore(0).storeView())
                  .getFirst());
          fixture.table.publish(0, partitions);
          fixture.table.finalizeState();
        }
        try (HashTableFixture fixture =
            HashTableFixture.nested(
                governor,
                ExecutionOptions.withThreads(4),
                List.of(type),
                KeyEquality.GROUPING,
                false)) {
          for (int worker = 0; worker < 4; worker++) {
            HashTable.WorkerPartitions partitions =
                fixture.table.openPartitions(governor, worker, 0, TestPlans.capacity());
            partitions.openDirectory(64);
            Object[][] one = {rows[worker % rows.length]};
            long[] handles = fixture.findOrAppend(partitions, one, worker);
            assertEquals(
                canonical,
                NestedTestValues.readAll(partitions.keys(handles[0]).nestedStore(0).storeView())
                    .getFirst(),
                "worker " + worker);
            fixture.table.publish(worker, partitions);
          }
          fixture.table.finalizeState();
        }
      }
    }
  }

  private void assertStored(LogicalType type, Object input, Object expected) {
    try (HashTableFixture fixture =
        HashTableFixture.nested(
            governor,
            ExecutionOptions.withThreads(1),
            List.of(type),
            KeyEquality.GROUPING,
            false)) {
      HashTable.WorkerPartitions partitions =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      partitions.openDirectory(64);
      long[] handles = fixture.findOrAppend(partitions, new Object[][] {{input}}, 0);
      RowBuffer keys = partitions.keys(handles[0]);
      assertEquals(
          expected,
          NestedTestValues.readAll(keys.nestedStore(0).storeView()).getFirst(),
          type.toString());
      fixture.table.publish(0, partitions);
      fixture.table.finalizeState();
    }
  }

  @Test
  void aJoinTableKeepsEachSpelling() {
    try (HashTableFixture fixture =
        HashTableFixture.nested(
            governor,
            ExecutionOptions.withThreads(1),
            List.of(INTERVAL_TYPE),
            KeyEquality.JOIN,
            false)) {
      HashTable.WorkerPartitions partitions =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      partitions.openDirectory(64);
      Object[][] rows = {{THIRTY_DAYS}};
      long[] handles = fixture.findOrAppend(partitions, rows, 0);
      RowBuffer keys = partitions.keys(handles[0]);
      assertEquals(
          THIRTY_DAYS[0],
          keys.values(0)
              .get(io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_LONG, 0));
      fixture.table.publish(0, partitions);
      fixture.table.finalizeState();
      var probe = fixture.load(new Object[][] {{MONTH}}, 0, 1);
      assertTrue(
          fixture.table.keyEquals(
              0, handles[0], fixture.table.keyShape(0), probe[0], 0, fixture.nested));
    }
  }

  @Test
  void minAndMaxOrderByTheNormalizedRuleWithCanonicalState() {
    for (List<long[]> order : orders(THIRTY_DAYS, MONTH, HOURS_720, ONE_DAY)) {
      for (int threads : new int[] {1, 4}) {
        for (boolean distinct : new boolean[] {false, true}) {
          List<Agg> aggregates =
              distinct
                  ? List.of(
                      Agg.distinct(AggregateKind.MIN, 0, 0, INTERVAL),
                      Agg.distinct(AggregateKind.MAX, 0, 0, INTERVAL))
                  : List.of(
                      Agg.of(AggregateKind.MIN, 0, 0, INTERVAL),
                      Agg.of(AggregateKind.MAX, 0, 0, INTERVAL));
          assertEquals(
              List.of("0,1,0|1,0,0"),
              run(AggregateTestPlans.plan(source(order), List.of(), aggregates), threads),
              threads + " workers, distinct=" + distinct);
        }
      }
    }
  }

  @Test
  void minAndMaxAgreeWithTheScalarComparisonOverSeededValues() {
    Random random = new Random(144);
    List<long[]> values = new ArrayList<>();
    for (int i = 0; i < 2000; i++) {
      values.add(
          words(
              random.nextInt(7) - 3,
              random.nextInt(61) - 30,
              (random.nextInt(9) - 4) * HOUR + random.nextInt(3) - 1));
    }
    long[] min = values.getFirst();
    long[] max = values.getFirst();
    for (long[] value : values) {
      if (IntervalMath.compare(value[0], value[1], min[0], min[1]) < 0) {
        min = value;
      }
      if (IntervalMath.compare(value[0], value[1], max[0], max[1]) > 0) {
        max = value;
      }
    }
    String expected = text(min) + "|" + text(max);
    for (int threads : new int[] {1, 4}) {
      assertEquals(
          List.of(expected),
          run(
              AggregateTestPlans.plan(
                  source(values),
                  List.of(),
                  List.of(
                      Agg.of(AggregateKind.MIN, 0, 0, INTERVAL),
                      Agg.of(AggregateKind.MAX, 0, 0, INTERVAL))),
              threads));
    }
  }

  private static String text(long[] value) {
    long word0 = IntervalMath.canonicalWord0(value[0], value[1]);
    return IntervalMath.months(word0)
        + ","
        + IntervalMath.days(word0)
        + ","
        + IntervalMath.canonicalMicros(value[0], value[1]);
  }

  private List<String> ordered(PhysicalPlan plan) {
    return OrderByTestPlans.run(plan, ExecutionOptions.withThreads(1), governor).rows();
  }

  @Test
  void orderKeysAreNormalizedAndTheOutputKeepsItsSpelling() {
    List<long[]> values = List.of(THIRTY_ONE, MONTH, ONE_DAY, CARRY, THIRTY_DAYS);
    List<String> ascending = ordered(OrderByTestPlans.sort(source(values), Key.asc(0, 0)));
    assertEquals("0,1,0", ascending.getFirst());
    assertEquals("0,31,0", ascending.getLast());
    assertEquals(
        List.of("0,29,86400000000", "0,30,0", "1,0,0"),
        ascending.subList(1, 4).stream().sorted().toList());
    List<String> descending = ordered(OrderByTestPlans.sort(source(values), Key.desc(0, 0)));
    assertEquals("0,31,0", descending.getFirst());
    assertEquals("0,1,0", descending.getLast());
    assertEquals(
        List.of("0,29,86400000000", "0,30,0", "1,0,0"),
        descending.subList(1, 4).stream().sorted().toList());
  }

  @Test
  void topKAgreesWithTheFullSort() {
    Random random = new Random(1440);
    List<long[]> values = new ArrayList<>();
    for (int i = 0; i < 500; i++) {
      values.add(words(random.nextInt(5) - 2, random.nextInt(61) - 30, random.nextInt(5) * DAY));
    }
    List<String> sorted = ordered(OrderByTestPlans.sort(source(values), Key.asc(0, 0)));
    List<String> top = ordered(OrderByTestPlans.topK(source(values), 0, 40, Key.asc(0, 0)));
    assertEquals(40, top.size());
    for (int i = 0; i < 40; i++) {
      assertTrue(
          sameKey(sorted.get(i), top.get(i)), i + ": " + sorted.get(i) + " vs " + top.get(i));
    }
  }

  private static boolean sameKey(String left, String right) {
    long[] l = parse(left);
    long[] r = parse(right);
    return IntervalMath.equal(l[0], l[1], r[0], r[1]);
  }

  private static long[] parse(String text) {
    String[] fields = text.split(",");
    return words(
        Integer.parseInt(fields[0]), Integer.parseInt(fields[1]), Long.parseLong(fields[2]));
  }

  @Test
  void encodedKeysOfEqualSpellingsAreIdentical() {
    OrderKeys keys =
        new OrderKeys(
            List.of(OrderKeys.formOf(INTERVAL)),
            List.of(false),
            List.of(false),
            List.of(false),
            List.of(true),
            new int[] {0});
    try (MemoryScope scope = MemoryScope.create("interval-order", ScopeRole.WORKER);
        java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofConfined()) {
      DataChunkState state = DataChunkState.create(4, governor, scope);
      try (ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(16, true), 4, state, governor, scope)) {
        vector.setInt128(0, MONTH[0], MONTH[1]);
        vector.setInt128(1, THIRTY_DAYS[0], THIRTY_DAYS[1]);
        vector.setInt128(2, THIRTY_ONE[0], THIRTY_ONE[1]);
        vector.setBaseAndCount(0, 3);
        int stride = keys.recordBytes();
        var records = arena.allocate(3L * stride);
        keys.encode(0, vector.view(), new int[] {0, 1, 2}, 3, records, 0);
        byte[] bytes = records.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
        byte[] first = Arrays.copyOfRange(bytes, 0, 17);
        assertEquals(
            "00800000000000001e0000000000000000", java.util.HexFormat.of().formatHex(first));
        assertEquals(
            java.util.HexFormat.of().formatHex(first),
            java.util.HexFormat.of().formatHex(Arrays.copyOfRange(bytes, stride, stride + 17)));
        assertNotEquals(
            java.util.HexFormat.of().formatHex(first),
            java.util.HexFormat.of()
                .formatHex(Arrays.copyOfRange(bytes, 2 * stride, 2 * stride + 17)));
      }
      state.close();
    }
  }
}
