package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.ArrowForeignViews;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Agg;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Batch;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.ChunkSpec;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Source;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.sort.PartitionStrings;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.ViewVarCharVector;
import org.apache.arrow.vector.ipc.message.ArrowFieldNode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Steady-state aggregate allocation and the Arrow shape of its state: the sink and the result scan
 * stay within the documented shell budget per batch, and a built partition's key, hash, and state
 * columns, {@code Utf8View} string state included, wrap as Arrow vectors without a copy. The capped
 * distinct sink stays within the same budget.
 */
@Timeout(600)
class AggregateAllocationTest {

  private static final LogicalTypeId INT64 = LogicalTypeId.INT64;
  private static final LogicalTypeId STRING = LogicalTypeId.STRING;
  private static final DataPos KEY = new DataPos(0, 0);

  private final MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());

  /** Runs every pipeline of a plan topped by a counting sink; returns the profile. */
  private QueryProfile runAll(
      PhysicalPlan plan, ExecutionOptions options, TaskScheduler scheduler) {
    try (MemoryScope scope = MemoryScope.create("budget", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options);
      context.start(plan);
      try {
        for (Pipeline pipeline : plan.pipelines()) {
          new Task(plan, pipeline, context).run(scheduler);
        }
      } finally {
        for (OperatorSharedState state : context.sharedStates()) {
          if (state != null) {
            state.close();
          }
        }
      }
      return context.profile();
    }
  }

  /**
   * The worker heap bytes per extra batch of {@code operator} between a short and a long run of the
   * same shape, and the extra native owners of the long run.
   */
  private long[] perBatch(PhysicalPlan few, PhysicalPlan many, int operator, int minimum) {
    // Pins the default capacity: the counted scan batches are vectors of the native default.
    ExecutionOptions options =
        ExecutionOptions.withThreads(1)
            .withHashPartitionBits(0)
            .withVectorCapacity(Limits.DEFAULT_VECTOR_CAPACITY);
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      for (int i = 0; i < 5; i++) {
        runAll(few, options, scheduler);
        runAll(many, options, scheduler);
      }
      long owners = governor.metrics().snapshot().ownersAllocated();
      long before = scheduler.workerAllocatedBytes();
      long fewBatches = runAll(few, options, scheduler).get(QueryProfile.Metric.BATCHES, operator);
      long small = scheduler.workerAllocatedBytes() - before;
      long fewOwners = governor.metrics().snapshot().ownersAllocated() - owners;
      owners = governor.metrics().snapshot().ownersAllocated();
      before = scheduler.workerAllocatedBytes();
      long manyBatches =
          runAll(many, options, scheduler).get(QueryProfile.Metric.BATCHES, operator);
      long large = scheduler.workerAllocatedBytes() - before;
      long manyOwners = governor.metrics().snapshot().ownersAllocated() - owners;
      long batches = manyBatches - fewBatches;
      assertTrue(batches >= minimum, "batches " + batches);
      return new long[] {Math.max(0, (large - small) / batches), manyOwners - fewOwners};
    }
  }

  private static Source repeated(List<ChunkSpec> chunks, Batch batch, int total) {
    return new Source(0, chunks, List.of(batch), total);
  }

  private static PhysicalPlan counted(Source source, List<DataPos> keys, List<Agg> aggregates) {
    return AggregateTestPlans.plan(source, keys, aggregates, JoinTestPlans.counting());
  }

  /** One sink shape: the same batch repeated, so the long run adds no group and no value. */
  private void assertSinkBudget(
      String shape, List<ChunkSpec> chunks, Batch batch, List<DataPos> keys, List<Agg> aggregates) {
    assertSinkBudget(
        shape,
        counted(repeated(chunks, batch, 4), keys, aggregates),
        counted(repeated(chunks, batch, 204), keys, aggregates));
  }

  private void assertSinkBudget(String shape, PhysicalPlan few, PhysicalPlan many) {
    long[] measured = perBatch(few, many, 1, 200);
    long budget = 2 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    assertTrue(
        measured[0] <= budget, shape + ": " + measured[0] + " bytes per batch, budget " + budget);
    assertEquals(0, measured[1], shape + ": no native allocation without a new group");
  }

  private static Object[][] rows(java.util.function.IntFunction<Object[]> row) {
    Object[][] rows = new Object[2048][];
    for (int i = 0; i < rows.length; i++) {
      rows[i] = row.apply(i);
    }
    return rows;
  }

  @Test
  @Tag("allocation")
  void theSinkStaysWithinTheShellBudgetPerBatch() {
    assertSinkBudget(
        "unflat INT64 key",
        List.of(ChunkSpec.unflat(INT64, INT64)),
        Batch.of(rows(i -> row((long) (i % 100), (long) i))),
        List.of(KEY),
        List.of(
            Agg.countStar(),
            Agg.of(AggregateKind.SUM, 0, 1, INT64),
            Agg.of(AggregateKind.MIN, 0, 1, INT64)));
    assertSinkBudget(
        "flat key",
        List.of(ChunkSpec.flat(INT64), ChunkSpec.unflat(INT64)),
        Batch.of(rows(i -> row((long) (i % 3))), rows(i -> row((long) i))).flatAt(1, -1),
        List.of(KEY),
        List.of(Agg.countStar(), Agg.of(AggregateKind.SUM, 1, 0, INT64)));
    assertSinkBudget(
        "STRING key",
        List.of(ChunkSpec.unflat(STRING, INT64)),
        Batch.of(rows(i -> row("key-" + (i % 100), (long) i))),
        List.of(KEY),
        List.of(Agg.countStar(), Agg.of(AggregateKind.AVG, 0, 1, INT64)));
    assertSinkBudget(
        "internal-ID key",
        List.of(ChunkSpec.unflat(LogicalTypeId.INTERNAL_ID, INT64)),
        Batch.of(rows(i -> row(new long[] {i % 2, i % 50}, (long) i))),
        List.of(KEY),
        List.of(Agg.countStar(), Agg.of(AggregateKind.MAX, 0, 1, INT64)));
    assertSinkBudget(
        "DISTINCT",
        List.of(ChunkSpec.unflat(INT64, INT64)),
        Batch.of(rows(i -> row((long) (i % 100), (long) (i % 7)))),
        List.of(KEY),
        List.of(Agg.distinct(AggregateKind.COUNT, 0, 1, INT64)));
    assertSinkBudget(
        "STRING MIN",
        List.of(ChunkSpec.unflat(INT64, STRING)),
        Batch.of(rows(i -> row((long) (i % 100), "value-" + (i % 37) + "-with-a-long-tail"))),
        List.of(KEY),
        List.of(Agg.of(AggregateKind.MIN, 0, 1, STRING), Agg.of(AggregateKind.MAX, 0, 1, STRING)));
    assertSinkBudget(
        "INT8 and UINT64 arguments",
        List.of(ChunkSpec.unflat(INT64, LogicalTypeId.INT8, LogicalTypeId.UINT64)),
        Batch.of(rows(i -> row((long) (i % 100), (long) (i % 256 - 128), -1L - i))),
        List.of(KEY),
        List.of(
            Agg.of(AggregateKind.SUM, 0, 1, LogicalTypeId.INT8),
            Agg.of(AggregateKind.AVG, 0, 1, LogicalTypeId.INT8),
            Agg.of(AggregateKind.MIN, 0, 1, LogicalTypeId.INT8),
            Agg.of(AggregateKind.AVG, 0, 2, LogicalTypeId.UINT64),
            Agg.of(AggregateKind.MAX, 0, 2, LogicalTypeId.UINT64)));
    assertSinkBudget(
        "DOUBLE MIN and MAX over many state areas",
        List.of(ChunkSpec.unflat(INT64, LogicalTypeId.DOUBLE)),
        Batch.of(rows(i -> row((long) (i % 1000), (i % 13) / 4.0 - 1.0))),
        List.of(KEY),
        List.of(
            Agg.of(AggregateKind.MIN, 0, 1, LogicalTypeId.DOUBLE),
            Agg.of(AggregateKind.MAX, 0, 1, LogicalTypeId.DOUBLE)));
    // Equal spellings of one group key, and MIN and MAX with the canonical state.
    assertSinkBudget(
        "INTERVAL key, MIN and MAX",
        List.of(ChunkSpec.unflat(LogicalTypeId.INTERVAL, LogicalTypeId.INTERVAL)),
        Batch.of(
            rows(
                i ->
                    row(
                        new long[] {IntervalMath.word0(0, 30 * (i % 100)), 0},
                        new long[] {IntervalMath.word0(i % 3, i % 29), i % 7}))),
        List.of(KEY),
        List.of(
            Agg.of(AggregateKind.MIN, 0, 1, LogicalTypeId.INTERVAL),
            Agg.of(AggregateKind.MAX, 0, 1, LogicalTypeId.INTERVAL)));
    // A small-domain key reuses its worker's group handles instead of hashing.
    assertSinkBudget(
        "INT8 key with nulls",
        List.of(ChunkSpec.unflat(LogicalTypeId.INT8, INT64)),
        Batch.of(rows(i -> row(i % 31 == 0 ? null : (long) (i % 256 - 128), (long) i))),
        List.of(KEY),
        List.of(
            Agg.countStar(),
            Agg.of(AggregateKind.SUM, 0, 1, INT64),
            Agg.of(AggregateKind.MAX, 0, 1, INT64)));
    // An integer key within a window reuses its handles; one wider than a window gives them up.
    assertSinkBudget(
        "INT32 key within a window, with nulls",
        List.of(ChunkSpec.unflat(LogicalTypeId.INT32, INT64)),
        Batch.of(rows(i -> row(i % 29 == 0 ? null : (long) (i % 700 - 350), (long) i))),
        List.of(KEY),
        List.of(Agg.countStar(), Agg.of(AggregateKind.SUM, 0, 1, INT64)));
    assertSinkBudget(
        "INT64 key wider than a window",
        List.of(ChunkSpec.unflat(INT64, INT64)),
        Batch.of(rows(i -> row((long) (i % 100) * 1000, (long) i))),
        List.of(KEY),
        List.of(Agg.countStar(), Agg.of(AggregateKind.SUM, 0, 1, INT64)));
    assertSinkBudget(
        "BOOL key",
        List.of(ChunkSpec.unflat(LogicalTypeId.BOOL, INT64)),
        Batch.of(rows(i -> row(i % 3 == 0, (long) i))),
        List.of(KEY),
        List.of(Agg.countStar(), Agg.of(AggregateKind.SUM, 0, 1, INT64)));
    assertSinkBudget(
        "flat INT8 key",
        List.of(ChunkSpec.flat(LogicalTypeId.INT8), ChunkSpec.unflat(INT64)),
        Batch.of(rows(i -> row((long) (i % 3))), rows(i -> row((long) i))).flatAt(1, -1),
        List.of(KEY),
        List.of(Agg.countStar(), Agg.of(AggregateKind.SUM, 1, 0, INT64)));
    assertSinkBudget(
        "ungrouped",
        List.of(ChunkSpec.unflat(INT64, STRING)),
        Batch.of(rows(i -> row((long) i, "v" + (i % 9)))),
        List.of(),
        List.of(
            Agg.countStar(),
            Agg.of(AggregateKind.SUM, 0, 0, INT64),
            Agg.of(AggregateKind.MIN, 0, 1, STRING)));
  }

  /** A distinct capped above its distinct keys: the cap is checked after every batch. */
  private void assertDistinctBudget(String shape, List<ChunkSpec> chunks, Batch batch) {
    OptionalLong cap = OptionalLong.of(1000);
    assertSinkBudget(
        shape,
        AggregateTestPlans.plan(
            repeated(chunks, batch, 4),
            null,
            List.of(KEY),
            List.of(),
            JoinTestPlans.counting(),
            cap),
        AggregateTestPlans.plan(
            repeated(chunks, batch, 204),
            null,
            List.of(KEY),
            List.of(),
            JoinTestPlans.counting(),
            cap));
  }

  /**
   * The distinct's shapes: one flat key tuple per batch, as {@code FlattenAll} gives, and unflat.
   */
  @Test
  @Tag("allocation")
  void theCappedDistinctSinkStaysWithinTheShellBudgetPerBatch() {
    assertDistinctBudget(
        "flat STRING distinct key",
        List.of(ChunkSpec.flat(STRING)),
        Batch.of(rows(i -> row("key-" + (i % 100) + "-with-a-long-tail"))).flatAt(5));
    assertDistinctBudget(
        "flat internal-ID distinct key",
        List.of(ChunkSpec.flat(LogicalTypeId.INTERNAL_ID)),
        Batch.of(rows(i -> row(new long[] {i % 2, i % 50}))).flatAt(7));
    assertDistinctBudget(
        "unflat STRING distinct key",
        List.of(ChunkSpec.unflat(STRING)),
        Batch.of(rows(i -> row("key-" + (i % 100)))));
  }

  /** The scan's heap bytes per extra emitted batch: nothing per group. */
  @Test
  @Tag("allocation")
  void theScanStaysWithinTheShellBudgetPerBatch() {
    List<ChunkSpec> chunks = List.of(ChunkSpec.unflat(INT64, INT64));
    List<Agg> aggregates =
        List.of(
            Agg.countStar(),
            Agg.of(AggregateKind.SUM, 0, 1, INT64),
            Agg.of(AggregateKind.AVG, 0, 1, INT64));
    List<Batch> batches = new ArrayList<>();
    for (int b = 0; b < 104; b++) {
      int base = b * 2048;
      batches.add(Batch.of(rows(i -> row((long) (base + i), (long) i))));
    }
    Source few = new Source(0, chunks, batches.subList(0, 4));
    Source many = new Source(0, chunks, batches);
    long[] measured =
        perBatch(
            counted(few, List.of(KEY), aggregates),
            counted(many, List.of(KEY), aggregates),
            2,
            100);
    // Each extra output batch also stands for one extra input batch of the source and the sink.
    long budget = 3 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    assertTrue(
        measured[0] <= budget, "scan: " + measured[0] + " bytes per batch, budget " + budget);
  }

  // ---------------------------------------------------------------------------------------------
  // "State columns read as Arrow".

  @Test
  void stateColumnsReadAsArrowVectorsWithoutCopying() {
    AggregateFunction sum = new AggregateFunction(AggregateKind.SUM, PhysicalTypeId.INT64, 0);
    AggregateFunction min = new AggregateFunction(AggregateKind.MIN, PhysicalTypeId.STRING, 17);
    int stateBytes = sum.stateBytes() + min.stateBytes();
    // The input vectors draw on their own governor: the fixture checks its governor at close.
    MemoryGovernor inputs = new MemoryGovernor(1L << 30, new MemoryMetrics());
    MemoryScope vectors = MemoryScope.create("arrow-state", ScopeRole.WORKER);
    DataChunkState state = DataChunkState.create(TestPlans.capacity(), inputs, vectors);
    Map<Long, BigInteger> sums = new HashMap<>();
    Map<Long, String> mins = new HashMap<>();
    Object[][] keyRows = new Object[600][];
    Long[] values = new Long[keyRows.length];
    String[] strings = new String[keyRows.length];
    for (int i = 0; i < keyRows.length; i++) {
      long key = i % 50;
      keyRows[i] = new Object[] {key};
      values[i] = i % 9 == 0 ? null : (long) i * 1_000_000_007L;
      strings[i] = i % 7 == 0 ? null : (i % 2 == 0 ? "s" + i : "a long string value " + i);
      if (values[i] != null) {
        sums.merge(key, BigInteger.valueOf(values[i]), BigInteger::add);
      }
      if (strings[i] != null) {
        mins.merge(key, strings[i], (a, b) -> compareUtf8(a, b) <= 0 ? a : b);
      }
    }
    try (HashTableFixture fixture =
            new HashTableFixture(
                governor,
                ExecutionOptions.withThreads(1).withHashPartitionBits(0),
                List.of(PhysicalTypeId.INT64),
                KeyEquality.GROUPING,
                stateBytes,
                true,
                HashTable.NO_ROW_LIMIT,
                false);
        BufferAllocator allocator = new RootAllocator()) {
      ValueVector valueVector = TestVectors.int64(state, inputs, vectors, values);
      ValueVector stringVector = TestVectors.strings(state, inputs, vectors, strings);
      HashTable.WorkerPartitions worker =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      worker.openDirectory(1024);
      long[] handles = fixture.findOrAppend(worker, keyRows, 0);
      AggregateEntries entries = new AggregateEntries(keyRows.length);
      int[] positions = new int[keyRows.length];
      worker.locateAll(handles, keyRows.length, entries);
      for (int i = 0; i < keyRows.length; i++) {
        positions[i] = i;
      }
      sum.updateEach(entries, keyRows.length, valueVector.view(), positions, 1);
      min.updateEach(entries, keyRows.length, stringVector.view(), positions, 1);
      entries.clear();
      worker.closeDirectory();
      fixture.table.publish(0, worker);
      fixture.table.finalizeRuns();
      valueVector.close();
      stringVector.close();
      HashTable table = fixture.table;
      assertEquals(1, table.chunkCount(0), "50 groups fit the first chunk");
      long copied = governor.metrics().snapshot().totalCopiedBytes();
      AtomicInteger releases = new AtomicInteger();
      List<PublicationRetain> retains = new ArrayList<>();
      int count = (int) table.chunkRows(0, 0);
      long capacity = table.chunkCapacity(0, 0);
      long base = table.chunkStateBase(0, 0);
      long entry = 0;
      PartitionStrings partitionStrings = table.strings(entry);
      try (BigIntVector keys = new BigIntVector("key", allocator);
          BigIntVector hashes = new BigIntVector("hash", allocator);
          DecimalVector sumVector = new DecimalVector("sum", allocator, 38, 0);
          ViewVarCharVector minVector = new ViewVarCharVector("min", allocator)) {
        RowBuffer keyBuffer = table.chunkKeys(0, 0);
        RowBuffer.Published keyValidity =
            keyBuffer.retainForPublication(0, RowBuffer.Part.VALIDITY);
        RowBuffer.Published keyValues = keyBuffer.retainForPublication(0, RowBuffer.Part.VALUES);
        retains.add(keyValidity.retain());
        retains.add(keyValues.retain());
        load(
            keys,
            count,
            0,
            List.of(
                ArrowForeignViews.view(
                    keyValidity.retain(),
                    allocator,
                    keyValidity.offset(),
                    (count + 7) / 8,
                    releases::incrementAndGet),
                ArrowForeignViews.view(
                    keyValues.retain(),
                    allocator,
                    keyValues.offset(),
                    count * 8L,
                    releases::incrementAndGet)));
        PublicationRetain region = table.retainEntryRegion(0, 0);
        retains.add(region);
        ArrowBuf hashView =
            ArrowForeignViews.view(region, allocator, 0, count * 8L, releases::incrementAndGet);
        hashes.loadFieldBuffers(
            new ArrowFieldNode(count, 0), List.of(allocator.getEmpty(), hashView));
        hashView.close();
        // SUM: the int128 column with the seen bitmap as its validity.
        long sumValues = base + sum.columnStart(capacity, 0);
        long sumSeen = base + sum.columnStart(capacity, 1);
        load(
            sumVector,
            count,
            nulls(table, sum, count),
            List.of(
                ArrowForeignViews.view(
                    region, allocator, sumSeen, (count + 7) / 8, releases::incrementAndGet),
                ArrowForeignViews.view(
                    region, allocator, sumValues, count * 16L, releases::incrementAndGet)));
        // MIN over strings: the Utf8View view column, its seen bitmap, and the store's buffers.
        long views = base + min.columnStart(capacity, 0);
        long minSeen = base + min.columnStart(capacity, 1);
        List<ArrowBuf> minBuffers = new ArrayList<>();
        minBuffers.add(
            ArrowForeignViews.view(
                region, allocator, minSeen, (count + 7) / 8, releases::incrementAndGet));
        minBuffers.add(
            ArrowForeignViews.view(
                region, allocator, views, count * 16L, releases::incrementAndGet));
        for (int b = 0; b < partitionStrings.bufferCount(); b++) {
          PublicationRetain buffer = partitionStrings.retainForPublication(b);
          retains.add(buffer);
          minBuffers.add(
              ArrowForeignViews.view(
                  buffer,
                  allocator,
                  0,
                  partitionStrings.buffer(b).byteSize(),
                  releases::incrementAndGet));
        }
        load(minVector, count, nulls(table, min, count), minBuffers);
        assertTrue(partitionStrings.bufferCount() > 0, "some minimum is longer than 12 bytes");
        for (int local = 0; local < count; local++) {
          long key = keys.get(local);
          assertEquals(sums.get(key), sumVector.getObject(local).toBigIntegerExact(), "key " + key);
          assertEquals(mins.get(key), minVector.getObject(local).toString(), "key " + key);
        }
        assertEquals(50, count);
      } finally {
        for (PublicationRetain retain : retains) {
          retain.close();
        }
      }
      assertTrue(releases.get() > 0, "every view released through Arrow");
      assertEquals(copied, governor.metrics().snapshot().totalCopiedBytes(), "nothing copied");
    } finally {
      state.close();
      vectors.close();
    }
  }

  /** Native {@code string_t} order: unsigned bytes, then length. */
  private static int compareUtf8(String left, String right) {
    return java.util.Arrays.compareUnsigned(
        left.getBytes(java.nio.charset.StandardCharsets.UTF_8),
        right.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  /** The null count of an aggregate's results over the chunk's {@code count} entries. */
  private static int nulls(HashTable table, AggregateFunction function, int count) {
    AggregateEntries entries = new AggregateEntries(1);
    int nulls = 0;
    for (int local = 0; local < count; local++) {
      table.locate(local, entries, 0);
      nulls += function.isNull(entries, 0) ? 1 : 0;
    }
    return nulls;
  }

  private static void load(
      org.apache.arrow.vector.FieldVector vector, int count, int nulls, List<ArrowBuf> buffers) {
    vector.loadFieldBuffers(new ArrowFieldNode(count, nulls), buffers);
    for (ArrowBuf buffer : buffers) {
      buffer.close();
    }
  }
}
