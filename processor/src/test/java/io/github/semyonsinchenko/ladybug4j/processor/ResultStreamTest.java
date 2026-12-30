package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.ResultStreamRegion;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultStream;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The streamed root pipeline: result-batch cuts, backpressure with parked workers, resumption,
 * bounded waits, early close, cancellation, failures after the first batch, and the steady-state
 * allocation of the root sink.
 */
class ResultStreamTest {

  private static final long INT64_BATCH_BYTES =
      (long) ResultCollector.RESULT_BATCH_ROWS * Long.BYTES
          + (long) ResultCollector.RESULT_BATCH_ROWS / 8;

  private final MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());

  /**
   * A small result-stream retention cap, so the bounds on the result's bytes are tight: released
   * and discarded batches' bytes return when their region epoch closes.
   */
  private static final long CHUNK = ResultStreamRegion.Settings.DEFAULT_CHUNK_BYTES;

  private static final long CAP = 4 * CHUNK;
  private static final ResultStreamRegion.Settings CAPPED =
      new ResultStreamRegion.Settings(CHUNK, CAP);

  private static ResultBatches.Stream startCapped(
      TaskScheduler scheduler, PhysicalPlan plan, ExecutionContext context) {
    return ResultBatches.start(scheduler, plan, context, 1L << 40, CAPPED);
  }

  /**
   * The result region's bound. Member bytes, the live batches plus the bytes of released or
   * discarded batches not returned yet, stay within {@code liveBatches} batches plus, per open
   * region epoch, the retention cap and one batch (an epoch retires at the next allocation after
   * its released bytes reach the cap). The holder reserves whole chunks: at most twice the member
   * bytes plus one chunk per open epoch, because a bump chunk is replaced only by a request that
   * does not fit its tail.
   */
  private static void assertRegionBound(ResultHolder holder, long liveBatches) {
    ResultStreamRegion region = holder.governor().resultRegion();
    long open = region.openMemberBytes();
    long members = open + holder.governor().metrics().regionSnapshot().closedUnreleasedBytes();
    int epochs = region.openEpochs();
    String facts = "open " + open + ", members " + members + ", epochs " + epochs;
    assertTrue(open <= liveBatches * INT64_BATCH_BYTES, facts);
    long memberBound = liveBatches * INT64_BATCH_BYTES + epochs * (CAP + INT64_BATCH_BYTES);
    assertTrue(members <= memberBound, facts + ", bound " + memberBound);
    long held = holder.governor().outstandingBytes();
    assertTrue(held <= 2 * members + epochs * CHUNK, held + " bytes held; " + facts);
  }

  /**
   * Untaken batches were released at once on failure, timeout or close: only the taken batch's
   * slices stay open, and the region holds at most the batches that were live when they were
   * discarded (the hand-off, a full and a filling batch per worker, the taken one).
   */
  private static void assertUntakenReleased(
      ResultHolder holder, ResultStream stream, long takenBytes, int workers) {
    assertEquals(
        takenBytes,
        holder.governor().resultRegion().openMemberBytes(),
        "every untaken batch was released");
    assertRegionBound(holder, stream.handOffCapacity() + 2L * workers + 1);
  }

  /** The result's bytes return in full once the stream and its last batch closed. */
  private static void assertResultReturned(ResultHolder holder) {
    assertTrue(holder.isClosed(), "the stream and every batch closed");
    assertEquals(0, holder.governor().outstandingBytes(), "every result byte returned");
    assertEquals(0, holder.governor().resultRegion().openEpochs(), "every epoch closed");
  }

  private static ResultCollector collector(
      int id, PhysicalOperator child, List<DataPos> payloads, int[] expand, ResultSetDescriptor d) {
    List<String> names = new ArrayList<>();
    List<LogicalTypeId> types = new ArrayList<>();
    for (int i = 0; i < payloads.size(); i++) {
      names.add("c" + i);
      types.add(LogicalTypeId.INT64);
    }
    return new ResultCollector(id, child, true, names, types, payloads, expand, d);
  }

  /** A one-column plan over {@code batches} source batches of {@code rows} values. */
  private static PhysicalPlan numbers(int batches, int rows, PhysicalOperator... middle) {
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, batches, rows, SelectionForm.ALL);
    return numbers(source, middle);
  }

  private static PhysicalPlan numbers(TestPlans.NumberSource source, PhysicalOperator... middle) {
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    PhysicalOperator child = middle.length == 0 ? source : middle[middle.length - 1];
    ResultCollector sink =
        collector(middle.length + 1, child, List.of(new DataPos(0, 0)), new int[] {0}, descriptor);
    PhysicalOperator[] chain = new PhysicalOperator[middle.length + 2];
    chain[0] = source;
    System.arraycopy(middle, 0, chain, 1, middle.length);
    chain[chain.length - 1] = sink;
    return TestPlans.plan(descriptor, chain);
  }

  private static ExecutionOptions options(int threads) {
    return new ExecutionOptions(threads, Duration.ofMinutes(1), Duration.ofSeconds(10));
  }

  private static void await(BooleanSupplier condition, String what) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting until " + what);
      }
      Thread.sleep(2);
    }
  }

  private static void assertBalanced(MemoryGovernor governor) {
    assertEquals(0, governor.outstandingBytes(), "native bytes back at the baseline");
    MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
    assertEquals(0, snapshot.ownersOutstanding(), "owners released");
    assertEquals(0, snapshot.leasesOutstanding(), "leases released");
  }

  // ---------------------------------------------------------------------------------------------
  // Result batches.

  @Test
  @Timeout(60)
  void batchesAreCutAtTheRowBoundAndConcatenateToTheRowsInOrder() {
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        MemoryScope scope = MemoryScope.create("rows", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(1));
      try (ResultBatches.Drained drained =
          ResultBatches.execute(scheduler, numbers(20, 2048), context)) {
        List<Integer> sizes = new ArrayList<>();
        for (ResultBatch batch : drained.batches()) {
          sizes.add(batch.rowCount());
        }
        assertEquals(List.of(16_384, 16_384, 8_192), sizes);
        for (long row = 0; row < drained.rowCount(); row++) {
          assertEquals(row, drained.getLong(row, 0));
        }
      }
    }
  }

  @Test
  @Timeout(60)
  void onlyTheFirstBatchGrowsItsFixedWidthColumns() {
    long few = growCopies(numbers(16, 2048));
    long many = growCopies(numbers(80, 2048));
    assertTrue(few > 0, "the first batch grows from the initial capacity");
    assertEquals(few, many, "two batches and ten batches grow the same, once");
  }

  private long growCopies(PhysicalPlan plan) {
    MemoryGovernor local = new MemoryGovernor(1L << 32, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        MemoryScope scope = MemoryScope.create("grow", ScopeRole.QUERY)) {
      // Pins the default capacity: the first result batch starts at one vector and grows.
      ExecutionContext context =
          TestPlans.context(
              local, scope, options(1).withVectorCapacity(Limits.DEFAULT_VECTOR_CAPACITY));
      ResultBatches.execute(scheduler, plan, context).close();
    }
    return local.metrics().snapshot().growCopyBytes();
  }

  @Test
  @Timeout(60)
  void stringBatchesAreCutAtTheByteBoundWithTheirOwnOffsetsAndBytes() {
    int length = 1_000;
    StringSource source = new StringSource(0, 6, 2048, length);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    ResultCollector sink =
        new ResultCollector(
            1,
            source,
            true,
            List.of("s"),
            List.of(LogicalTypeId.STRING),
            List.of(new DataPos(0, 0)),
            new int[] {0},
            descriptor);
    PhysicalPlan plan = TestPlans.plan(descriptor, source, sink);
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        MemoryScope scope = MemoryScope.create("strings", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(1));
      try (ResultBatches.Drained drained = ResultBatches.execute(scheduler, plan, context)) {
        List<Integer> sizes = new ArrayList<>();
        for (ResultBatch batch : drained.batches()) {
          sizes.add(batch.rowCount());
          ResultBatch.Published published = batch.publish();
          ResultBatch.PublishedColumn strings = published.columns().getFirst();
          assertEquals(0L, strings.offsets().segment().get(NativeLayouts.LE_LONG, 0));
          assertEquals((long) length * batch.rowCount(), strings.stringBytes());
          for (PublicationRetain retain : published.retains()) {
            retain.close();
          }
        }
        // Five blocks of 2,048 strings are the first to pass 8 MiB.
        assertEquals(List.of(10_240, 2_048), sizes);
        assertEquals(StringSource.value(10_240, length), drained.getString(10_240, 0));
      }
    }
  }

  @Test
  @Timeout(60)
  void int128ColumnsWithNullsReadBackExactlyAcrossBatches() {
    Int128Source source = new Int128Source(0, 20, 2048);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    ResultCollector sink =
        new ResultCollector(
            1,
            source,
            true,
            List.of("big"),
            List.of(LogicalTypeId.INT128),
            List.of(new DataPos(0, 0)),
            new int[] {0},
            descriptor);
    PhysicalPlan plan = TestPlans.plan(descriptor, source, sink);
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        MemoryScope scope = MemoryScope.create("int128", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(1));
      try (ResultBatches.Drained drained = ResultBatches.execute(scheduler, plan, context)) {
        assertTrue(drained.batches().size() > 1, "several result batches");
        long row = 0;
        for (ResultBatch batch : drained.batches()) {
          assertEquals(LogicalTypeId.INT128, batch.columnType(0));
          for (int i = 0; i < batch.rowCount(); i++, row++) {
            if (Int128Source.isNull(row)) {
              assertTrue(batch.isNull(i, 0), "null at " + row);
              continue;
            }
            assertFalse(batch.isNull(i, 0), "valid at " + row);
            assertEquals(Int128Source.low(row), batch.getInt128Low(i, 0), "low at " + row);
            assertEquals(Int128Source.high(row), batch.getInt128High(i, 0), "high at " + row);
          }
        }
        assertEquals(20L * 2048, row);
        ResultBatch first = drained.batches().getFirst();
        // Row 1: low -1, high Long.MIN_VALUE, which is -2^127 + 2^64 - 1.
        assertEquals(
            BigInteger.ONE
                .shiftLeft(127)
                .negate()
                .add(BigInteger.ONE.shiftLeft(64))
                .subtract(BigInteger.ONE),
            first.getBigInteger(1, 0));
        // Row 2: low 2, high Long.MAX_VALUE.
        assertEquals(
            BigInteger.valueOf(Long.MAX_VALUE).shiftLeft(64).add(BigInteger.TWO),
            first.getBigInteger(2, 0));
        assertThrows(IllegalStateException.class, () -> first.getLong(1, 0));
      }
    }
  }

  @Test
  @Timeout(60)
  void theFirstBatchIsReadyBeforeTheLastMorsel() {
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 400, 2048, SelectionForm.ALL);
    PhysicalPlan plan = numbers(source);
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        MemoryScope scope = MemoryScope.create("first", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(1));
      try (ResultBatches.Stream stream = ResultBatches.start(scheduler, plan, context)) {
        ResultBatch first = stream.stream().next();
        assertNotNull(first);
        int morsels = ((TestPlans.NumberSource.Counter) context.sharedState(0)).next.get();
        assertTrue(morsels < 400, "the scan had " + morsels + " of 400 morsels out");
        first.close();
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Backpressure and resumption.

  @Test
  @Timeout(60)
  void aSlowConsumerBoundsTheResultBytesAndParksTheWorkers() throws Exception {
    int workers = 2;
    try (TaskScheduler scheduler = TaskScheduler.create(workers);
        MemoryScope scope = MemoryScope.create("slow", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(workers));
      ResultHolder holder;
      try (ResultBatches.Stream started = startCapped(scheduler, numbers(2_000, 2048), context)) {
        holder = started.holder();
        ResultStream stream = started.stream();
        ResultBatch first = stream.next();
        int firstRows = first.rowCount();
        await(() -> stream.parkedWorkers() == workers, "both workers parked");
        // The batch window (the hand-off, one batch per worker, the taken one) plus the stream
        // region's retention cap of released bytes (each worker's first batch grows).
        assertRegionBound(holder, stream.handOffCapacity() + workers + 1L);
        long held = started.holder().governor().outstandingBytes();
        Thread.sleep(100);
        assertEquals(held, started.holder().governor().outstandingBytes(), "nothing more");
        assertEquals(stream.handOffCapacity(), stream.queuedBatches());
        first.close();
        long rows = 0;
        for (ResultBatch batch = stream.next(); batch != null; batch = stream.next()) {
          rows += batch.rowCount();
          batch.close();
        }
        assertEquals(2_000L * 2048 - firstRows, rows);
      }
      assertResultReturned(holder);
    }
  }

  /**
   * The pipeline-runtime scenario “Parked worker keeps its morsel”: a source that claims one morsel
   * for the whole run hands 500 batches to a worker that parks for back-pressure and resumes
   * several times; the worker-local count stays at that morsel until a source claims a new one.
   */
  @Test
  @Timeout(60)
  void aParkedWorkerKeepsItsMorsel() throws Exception {
    List<Long> counts = java.util.Collections.synchronizedList(new ArrayList<>());
    MorselSource source = new MorselSource(0, 500, 2048, 1_000);
    MorselRecorder recorder = new MorselRecorder(1, source, counts);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    ResultCollector sink =
        collector(2, recorder, List.of(new DataPos(0, 0)), new int[] {0}, descriptor);
    PhysicalPlan plan = TestPlans.plan(descriptor, source, recorder, sink);
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        MemoryScope scope = MemoryScope.create("parked-morsel", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(1));
      try (ResultBatches.Stream started = ResultBatches.start(scheduler, plan, context)) {
        ResultStream stream = started.stream();
        ResultBatch first = stream.next();
        assertNotNull(first);
        await(() -> stream.parkedWorkers() == 1 || stream.productionEnded(), "the worker parks");
        assertTrue(!stream.productionEnded(), "the worker parked before the scan ended");
        int parked = counts.size();
        assertTrue(parked > 0, "the worker pulled before it parked");
        long morsel = counts.get(parked - 1);
        Thread.sleep(50);
        assertEquals(parked, counts.size(), "a parked worker does not pull");
        assertEquals(morsel, counts.get(counts.size() - 1), "the count is unchanged while parked");
        first.close();
        for (ResultBatch batch = stream.next(); batch != null; batch = stream.next()) {
          batch.close();
        }
        assertTrue(counts.size() > parked, "the worker resumed and pulled again");
        for (int i = parked; i < counts.size(); i++) {
          assertEquals(morsel, counts.get(i), "the resumed worker keeps its morsel");
        }
      }
    }
  }

  /** Emits {@code rows}-row batches and claims a morsel every {@code batchesPerMorsel} batches. */
  private static final class MorselSource implements PhysicalOperator {
    private final int id;
    private final int batches;
    private final int rows;
    private final int batchesPerMorsel;

    MorselSource(int id, int batches, int rows, int batchesPerMorsel) {
      this.id = id;
      this.batches = batches;
      this.rows = rows;
      this.batchesPerMorsel = batchesPerMorsel;
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.TABLE_FUNCTION_CALL;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of();
    }

    @Override
    public boolean isSource() {
      return true;
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      DataChunk chunk = worker.chunk(0);
      ValueVector values =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, true),
              chunk.capacity(),
              chunk.state(),
              worker.governor(),
              worker.scope());
      chunk.setVector(0, values);
      return new StreamingState(id, worker) {
        private int batch;

        @Override
        public boolean next() {
          if (batch == batches) {
            return false;
          }
          if (batch % batchesPerMorsel == 0) {
            worker.morsels().morselClaimed(id, batch, batch + batchesPerMorsel, null);
          }
          chunk.reset(rows);
          var view = values.openWriteView(0, rows);
          for (int row = 0; row < rows; row++) {
            view.setLong(row, (long) batch * rows + row);
          }
          chunk.selectAll(rows);
          batch++;
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "morsel source";
    }
  }

  /** Records the worker's morsel count after every successful pull. */
  private static final class MorselRecorder implements PhysicalOperator {
    private final int id;
    private final PhysicalOperator child;
    private final List<Long> counts;

    MorselRecorder(int id, PhysicalOperator child, List<Long> counts) {
      this.id = id;
      this.child = child;
      this.counts = counts;
    }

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
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          if (!input.getNextTuple()) {
            return false;
          }
          counts.add(worker.morselCount());
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "morsel recorder";
    }
  }

  @Test
  @Timeout(120)
  void aHighDegreeExpansionParksMidTupleAndResumesExactlyOnceInOrder() {
    // One source batch of 64 values times 2,048 neighbors: 131,072 rows, eight result batches.
    PhysicalPlan plan = expansion(4, 64, 2048);
    Run plain = runExpansion(plan, false);
    Run paused = runExpansion(plan, true);
    assertEquals(4L * 64 * 2048, plain.values.length / 2);
    assertTrue(Arrays.equals(plain.values, paused.values), "same rows in the same order");
    for (int r = 0; r < plain.values.length / 2; r++) {
      long tuple = r / 2048;
      if (plain.values[2 * r] != tuple || plain.values[2 * r + 1] != r % 2048) {
        throw new AssertionError("row " + r + " out of order");
      }
    }
    for (QueryProfile.Metric metric :
        new QueryProfile.Metric[] {
          QueryProfile.Metric.OUTPUT_ROWS,
          QueryProfile.Metric.FLATTENED_ROWS,
          QueryProfile.Metric.BATCHES,
          QueryProfile.Metric.MORSELS
        }) {
      for (int operator = 0; operator < 2; operator++) {
        assertEquals(
            plain.profile.get(metric, operator),
            paused.profile.get(metric, operator),
            metric + " of #" + operator);
      }
    }
    assertTrue(paused.threads.size() > 1, "resumed on another thread: " + paused.threads);
    assertTrue(paused.profile.pipelineCpuNanos(0) > 0, "every run segment's CPU time is summed");
  }

  private static PhysicalPlan expansion(int batches, int rows, int neighbors) {
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, batches, rows, SelectionForm.ALL, neighbors, 1, 0, null);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1, 1);
    ResultCollector sink =
        collector(
            1, source, List.of(new DataPos(0, 0), new DataPos(1, 0)), new int[] {0, 1}, descriptor);
    return TestPlans.plan(descriptor, source, sink);
  }

  /** The rows of one run, two values per row, its profile, and the threads its workers ran on. */
  private record Run(long[] values, QueryProfile profile, Set<String> threads) {}

  private Run runExpansion(PhysicalPlan plan, boolean pause) {
    Set<String> threads = ConcurrentHashMap.newKeySet();
    List<Long> values = new ArrayList<>();
    QueryProfile profile;
    try (TaskScheduler scheduler = TaskScheduler.create(4);
        MemoryScope scope = MemoryScope.create("expansion", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(1));
      try (ResultBatches.Stream started = ResultBatches.start(scheduler, plan, context)) {
        ResultStream stream = started.stream();
        for (ResultBatch batch = stream.next(); batch != null; batch = stream.next()) {
          if (pause) {
            await(() -> stream.parkedWorkers() == 1 || stream.productionEnded(), "a park");
          }
          for (int row = 0; row < batch.rowCount(); row++) {
            values.add(batch.getLong(row, 0));
            values.add(batch.getLong(row, 1));
          }
          batch.close();
        }
        profile = stream.profile();
      } catch (InterruptedException interrupted) {
        throw new AssertionError(interrupted);
      }
      for (Thread worker : scheduler.workerThreads()) {
        // A thread that ran several run segments allocated their shells and batch headers.
        if (THREADS.getThreadAllocatedBytes(worker.threadId()) > 4096) {
          threads.add(worker.getName());
        }
      }
    }
    long[] flat = new long[values.size()];
    for (int i = 0; i < flat.length; i++) {
      flat[i] = values.get(i);
    }
    return new Run(flat, profile, threads);
  }

  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();

  @Test
  @Timeout(120)
  void aHashJoinProbeParksAndResumesWithTheSameRowsAndCounters() throws Exception {
    long[][] build = new long[2000][];
    for (int i = 0; i < build.length; i++) {
      build[i] = JoinTestPlans.id(7, 5);
    }
    long[][] probe = new long[64][];
    for (int i = 0; i < probe.length; i++) {
      probe[i] = JoinTestPlans.id(7, 5);
    }
    PhysicalPlan plan =
        JoinTestPlans.singleKey(
            List.of(JoinTestPlans.IdSource.of(0, SelectionForm.ALL, true, new long[][][] {build})),
            JoinTestPlans.IdSource.of(2, SelectionForm.ALL, false, new long[][][] {probe}),
            true,
            true,
            HashTable.NO_ROW_LIMIT,
            JoinTestPlans.collector());
    List<String> plain = new ArrayList<>();
    QueryProfile plainProfile = joinRun(plan, plain, false);
    List<String> paused = new ArrayList<>();
    QueryProfile pausedProfile = joinRun(plan, paused, true);
    assertEquals(128_000, plain.size());
    assertEquals(plain, paused, "every match exactly once, in the same order");
    for (QueryProfile.Metric metric :
        new QueryProfile.Metric[] {
          QueryProfile.Metric.MATCHES,
          QueryProfile.Metric.OUTPUT_ROWS,
          QueryProfile.Metric.PROBE_ROWS,
          QueryProfile.Metric.BATCHES
        }) {
      for (int operator = 0; operator < plan.operatorCount(); operator++) {
        assertEquals(
            plainProfile.get(metric, operator),
            pausedProfile.get(metric, operator),
            metric + " of #" + operator);
      }
    }
  }

  private QueryProfile joinRun(PhysicalPlan plan, List<String> rows, boolean pause)
      throws InterruptedException {
    try (TaskScheduler scheduler = TaskScheduler.create(4);
        MemoryScope scope = MemoryScope.create("join", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(1));
      try (ResultBatches.Stream started = ResultBatches.start(scheduler, plan, context)) {
        ResultStream stream = started.stream();
        stream.awaitFirst();
        assertTrue(context.profile().pipelineWallNanos(0) > 0, "the build finished first");
        for (ResultBatch batch = stream.next(); batch != null; batch = stream.next()) {
          if (pause) {
            await(() -> stream.parkedWorkers() == 1 || stream.productionEnded(), "a park");
          }
          for (int row = 0; row < batch.rowCount(); row++) {
            StringBuilder line = new StringBuilder();
            for (int c = 0; c < batch.columnCount(); c++) {
              line.append(batch.isNull(row, c) ? "null" : render(batch, row, c)).append('|');
            }
            rows.add(line.toString());
          }
          batch.close();
        }
        return stream.profile();
      }
    }
  }

  private static String render(ResultBatch batch, int row, int column) {
    return switch (batch.columnType(column)) {
      case INTERNAL_ID -> batch.getInternalId(row, column).toString();
      case STRING -> batch.getString(row, column);
      default -> Long.toString(batch.getLong(row, column));
    };
  }

  @Test
  @Timeout(60)
  void parkedWorkersFreeTheSchedulerForAnotherQuery() throws Exception {
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        MemoryScope first = MemoryScope.create("parked", ScopeRole.QUERY);
        MemoryScope second = MemoryScope.create("second", ScopeRole.QUERY)) {
      ExecutionContext parked = TestPlans.context(governor, first, options(1));
      try (ResultBatches.Stream started =
          ResultBatches.start(scheduler, numbers(1_000, 2048), parked)) {
        await(() -> started.stream().parkedWorkers() == 1, "the only worker parked");
        ExecutionContext other = TestPlans.context(governor, second, options(1));
        try (ResultBatches.Drained drained =
            ResultBatches.execute(scheduler, numbers(40, 2048), other)) {
          assertEquals(40L * 2048, drained.rowCount());
        }
      }
    }
  }

  @Test
  @Timeout(60)
  void finalizeRunsOnceAfterEveryWorkerWithSeveralWorkers() {
    TestPlans.Events events = new TestPlans.Events();
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, 64, 2048, SelectionForm.ALL, 0, 1, 0, events);
    try (TaskScheduler scheduler = TaskScheduler.create(4);
        MemoryScope scope = MemoryScope.create("finalize", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(4));
      try (ResultBatches.Drained drained =
          ResultBatches.execute(scheduler, numbers(source), context)) {
        List<Long> values = new ArrayList<>();
        for (long row = 0; row < drained.rowCount(); row++) {
          values.add(drained.getLong(row, 0));
        }
        values.sort(null);
        for (int i = 0; i < values.size(); i++) {
          assertEquals((long) i, values.get(i), "the multiset of rows");
        }
        assertEquals(64L * 2048, values.size());
      }
    }
    List<String> log = List.copyOf(events.log);
    assertEquals(1, log.stream().filter("finalize:0"::equals).count(), log.toString());
    assertEquals("finalize:0", log.getLast(), "after every worker started");
    assertEquals(4, log.stream().filter("start:0"::equals).count());
  }

  // ---------------------------------------------------------------------------------------------
  // Failures, deadlines, close, and cancellation.

  @Test
  @Timeout(60)
  void aFailureAfterTheFirstBatchDiscardsTheUntakenBatches() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 32, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 400, 2048, SelectionForm.ALL);
    // The failure waits for the consumer's first batch, so it always lands after it (spec
    // processor/pipeline-runtime "Evaluation error mid-stream"); a failure published before the
    // first take would be returned before any queued batch.
    CountDownLatch firstTaken = new CountDownLatch(1);
    TestPlans.FailingOperator failing = new TestPlans.FailingOperator(1, source, 60, firstTaken);
    ResultHolder holder;
    try (TaskScheduler scheduler = TaskScheduler.create(4)) {
      MemoryScope scope = MemoryScope.create("failing", ScopeRole.QUERY);
      ExecutionContext context = TestPlans.context(local, scope, options(4));
      try (ResultBatches.Stream started =
          startCapped(scheduler, numbers(source, failing), context)) {
        holder = started.holder();
        ResultStream stream = started.stream();
        ResultBatch first;
        try {
          first = stream.next();
        } finally {
          firstTaken.countDown();
        }
        long firstBytes = first.retainedBytes();
        await(stream::productionEnded, "production ended");
        QueryExecutionException failure = assertThrows(QueryExecutionException.class, stream::next);
        assertEquals(QueryExecutionException.FAILED, failure.diagnosticId());
        assertEquals(1, failure.operatorId());
        assertThrows(QueryExecutionException.class, stream::next, "every later request fails");
        assertUntakenReleased(holder, stream, firstBytes, 4);
        assertEquals(0L, first.getLong(0, 0) % 2048, "the taken batch stays readable");
        first.close();
      }
      scope.close();
    }
    assertBalanced(local);
    assertResultReturned(holder);
  }

  @Test
  @Timeout(60)
  void closingAStreamReadToItsEndBeforeProductionIsDoneCancelsNothing() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 32, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(2)) {
      MemoryScope scope = MemoryScope.create("ended", ScopeRole.QUERY);
      ExecutionContext context = TestPlans.context(local, scope, options(2));
      AtomicInteger cancellations = new AtomicInteger();
      context.onCancellation(executionId -> cancellations.incrementAndGet());
      // More batches than the hand-off holds: production cannot end before the hook is installed.
      try (ResultBatches.Stream started =
          ResultBatches.start(scheduler, numbers(400, 64), context)) {
        ResultStream stream = started.stream();
        assertTrue(400 > stream.handOffCapacity() + 2);
        CountDownLatch inWindow = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        stream.beforeProductionDone(
            () -> {
              inWindow.countDown();
              TestPlans.awaitIgnoringInterrupts(closed);
            });
        long rows = 0;
        try {
          for (ResultBatch batch = stream.next(); batch != null; batch = stream.next()) {
            rows += batch.rowCount();
            batch.close();
          }
          // The end of the stream is visible, and production is held before it is done.
          assertTrue(inWindow.await(10, TimeUnit.SECONDS));
          assertFalse(stream.productionEnded());
          stream.detach();
        } finally {
          closed.countDown();
        }
        assertEquals(400L * 64, rows);
        await(stream::productionEnded, "production ended");
        assertTrue(stream.productionSucceeded());
        assertFalse(context.isCancelled(), "closing a finished stream cancels nothing");
        assertEquals(0, cancellations.get(), "no cancellation listener ran");
      }
      scope.close();
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void aStreamReadToItsEndIsExhaustedBeforeProductionIsDone() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 32, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(2)) {
      MemoryScope scope = MemoryScope.create("exhausted", ScopeRole.QUERY);
      ExecutionContext context = TestPlans.context(local, scope, options(2));
      // More batches than the hand-off holds: production cannot end before the hook is installed.
      try (ResultBatches.Stream started =
          ResultBatches.start(scheduler, numbers(400, 64), context)) {
        ResultStream stream = started.stream();
        assertTrue(400 > stream.handOffCapacity() + 2);
        CountDownLatch inWindow = new CountDownLatch(1);
        CountDownLatch checked = new CountDownLatch(1);
        stream.beforeProductionDone(
            () -> {
              inWindow.countDown();
              TestPlans.awaitIgnoringInterrupts(checked);
            });
        long rows = 0;
        try {
          assertFalse(stream.exhausted());
          for (ResultBatch batch = stream.next(); batch != null; batch = stream.next()) {
            rows += batch.rowCount();
            batch.close();
          }
          // The end was taken, and production is held before it is done.
          assertTrue(inWindow.await(10, TimeUnit.SECONDS));
          assertFalse(stream.productionEnded());
          assertTrue(stream.exhausted(), "the end was handed out");
        } finally {
          checked.countDown();
        }
        assertEquals(400L * 64, rows);
        await(stream::productionEnded, "production ended");
        assertTrue(stream.exhausted());
      }
      scope.close();
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void theLastConsumerReleaseAfterTheEndReturnsEveryByteBeforeProductionIsDone() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 32, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(2)) {
      MemoryScope scope = MemoryScope.create("released", ScopeRole.QUERY);
      ExecutionContext context = TestPlans.context(local, scope, options(2));
      // More batches than the hand-off holds: production cannot end before the hook is installed.
      ResultBatches.Stream started = ResultBatches.start(scheduler, numbers(400, 64), context);
      ResultStream stream = started.stream();
      ResultHolder holder = started.holder();
      assertTrue(400 > stream.handOffCapacity() + 2);
      CountDownLatch inWindow = new CountDownLatch(1);
      CountDownLatch checked = new CountDownLatch(1);
      stream.beforeProductionDone(
          () -> {
            inWindow.countDown();
            TestPlans.awaitIgnoringInterrupts(checked);
          });
      try {
        for (ResultBatch batch = stream.next(); batch != null; batch = stream.next()) {
          batch.close();
        }
        assertTrue(inWindow.await(10, TimeUnit.SECONDS));
        assertFalse(stream.productionEnded());
        stream.detach();
        holder.release();
        // Production is still held before it is done, and owns none of the result's memory.
        assertResultReturned(holder);
      } finally {
        checked.countDown();
      }
      await(stream::productionEnded, "production ended");
      assertTrue(stream.productionSucceeded());
      scope.close();
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void aConsumerPausePastTheDeadlineFailsTheNextRequest() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 32, new MemoryMetrics());
    ExecutionOptions options =
        new ExecutionOptions(1, Duration.ofMillis(400), Duration.ofSeconds(10));
    ResultHolder holder;
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      MemoryScope scope = MemoryScope.create("deadline", ScopeRole.QUERY);
      ExecutionContext context = TestPlans.context(local, scope, options);
      try (ResultBatches.Stream started = startCapped(scheduler, numbers(4_000, 2048), context)) {
        holder = started.holder();
        ResultStream stream = started.stream();
        ResultBatch first = stream.next();
        Thread.sleep(600);
        ExecutionTimeoutException timeout =
            assertThrows(ExecutionTimeoutException.class, stream::next);
        assertEquals(ExecutionTimeoutException.TIMED_OUT, timeout.diagnosticId());
        await(stream::productionEnded, "production ended");
        assertUntakenReleased(holder, stream, first.retainedBytes(), 1);
        first.close();
      }
      scope.close();
    }
    assertBalanced(local);
    assertResultReturned(holder);
  }

  @Test
  @Timeout(60)
  void finishedProductionHasNoDeadline() throws Exception {
    ExecutionOptions options =
        new ExecutionOptions(1, Duration.ofMillis(300), Duration.ofSeconds(10));
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        MemoryScope scope = MemoryScope.create("done", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options);
      try (ResultBatches.Stream started =
          ResultBatches.start(scheduler, numbers(16, 2048), context)) {
        ResultStream stream = started.stream();
        await(stream::productionEnded, "production ended");
        Thread.sleep(500);
        ResultBatch one = stream.next();
        ResultBatch two = stream.next();
        assertNotNull(one);
        assertNotNull(two);
        assertNull(stream.next());
        one.close();
        two.close();
      }
    }
  }

  @Test
  @Timeout(60)
  void closingAfterOneBatchStopsTheWorkersAndKeepsTheTakenBatch() {
    MemoryGovernor local = new MemoryGovernor(1L << 32, new MemoryMetrics());
    ResultBatch taken;
    ResultHolder holder;
    ResultStream stream;
    try (TaskScheduler scheduler = TaskScheduler.create(4)) {
      MemoryScope scope = MemoryScope.create("close", ScopeRole.QUERY);
      ExecutionContext context = TestPlans.context(local, scope, options(4));
      ResultBatches.Stream started = startCapped(scheduler, numbers(4_000, 2048), context);
      holder = started.holder();
      stream = started.stream();
      taken = started.stream().next();
      started.close();
      assertTrue(started.stream().productionEnded(), "close returned after every worker stopped");
      scope.close();
    }
    assertBalanced(local);
    assertUntakenReleased(holder, stream, taken.retainedBytes(), 4);
    assertTrue(taken.getLong(0, 0) >= 0, "the taken batch stays readable");
    taken.close();
    assertResultReturned(holder);
  }

  @Test
  @Timeout(60)
  void closingWithParkedWorkersDoesNotWaitForTheDeadline() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 32, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(4)) {
      MemoryScope scope = MemoryScope.create("parked-close", ScopeRole.QUERY);
      ExecutionContext context = TestPlans.context(local, scope, options(4));
      ResultBatches.Stream started = ResultBatches.start(scheduler, numbers(4_000, 2048), context);
      await(() -> started.stream().parkedWorkers() == 4, "every worker parked");
      long start = System.nanoTime();
      started.close();
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2), "not waited for");
      assertTrue(started.holder().isClosed());
      scope.close();
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void aCancellationEndsAWaitingRequest() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 32, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 100, 64, SelectionForm.ALL);
    TestPlans.BlockingOperator blocking = new TestPlans.BlockingOperator(1, source, 2_000);
    ExecutionOptions options =
        new ExecutionOptions(1, Duration.ofMinutes(1), Duration.ofSeconds(5));
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      MemoryScope scope = MemoryScope.create("cancel", ScopeRole.QUERY);
      ExecutionContext context = TestPlans.context(local, scope, options);
      try (ResultBatches.Stream started =
          ResultBatches.start(scheduler, numbers(source, blocking), context)) {
        CompletableFuture<Throwable> waiting =
            CompletableFuture.supplyAsync(
                () -> {
                  try {
                    started.stream().next();
                    return null;
                  } catch (RuntimeException failure) {
                    return failure;
                  }
                });
        assertTrue(blocking.blocked.await(10, TimeUnit.SECONDS));
        long cancelledAt = System.nanoTime();
        context.cancel();
        Throwable failure = waiting.get(10, TimeUnit.SECONDS);
        assertTrue(System.nanoTime() - cancelledAt < options.joinTimeout().toNanos());
        QueryExecutionException cancelled =
            assertInstanceOf(QueryExecutionException.class, failure);
        assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      }
      scope.close();
    }
    assertBalanced(local);
  }

  // ---------------------------------------------------------------------------------------------
  // Allocation.

  @Test
  @Timeout(120)
  @Tag("allocation")
  void steadyStateStreamingAllocatesOneBufferSetPerResultBatch() {
    int operators = 2;
    long budget = operators * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      for (int i = 0; i < 3; i++) {
        streamCounting(scheduler, 64);
        streamCounting(scheduler, 640);
      }
      long[] few = streamCounting(scheduler, 64);
      long[] many = streamCounting(scheduler, 640);
      long pipelineBatches = 640 - 64;
      long perBatch = (many[0] - few[0]) / pipelineBatches;
      assertTrue(perBatch <= budget, perBatch + " heap bytes per pipeline batch, budget " + budget);
      // Each published result batch also validates the checkpoint fingerprint once.
      long resultBatches = many[2] - few[2];
      long perResultBatch = (many[0] - few[0]) / resultBatches;
      long resultBudget =
          pipelineBatches / resultBatches * budget + ResultValidationTest.VALIDATION_BYTES;
      assertTrue(
          perResultBatch <= resultBudget,
          perResultBatch + " heap bytes per published result batch, budget " + resultBudget);
      // One INT64 column: a validity bitmap and a value buffer per result batch after the first,
      // which grows from the initial capacity.
      assertEquals(
          2 * (many[2] - few[2]), many[1] - few[1], "native allocations per extra result batch");
    }
  }

  /**
   * Streams {@code batches} source batches with one worker; returns the worker heap bytes, the
   * result holder's native allocations, and the number of result batches.
   */
  private long[] streamCounting(TaskScheduler scheduler, int batches) {
    try (MemoryScope scope = MemoryScope.create("budget", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options(1));
      long before = scheduler.workerAllocatedBytes();
      ResultBatches.Stream started =
          ResultBatches.start(scheduler, numbers(batches, 2048), context);
      MemoryMetrics metrics = started.holder().governor().metrics();
      long resultBatches = 0;
      for (ResultBatch batch = started.stream().next();
          batch != null;
          batch = started.stream().next()) {
        resultBatches++;
        batch.close();
      }
      long allocated = scheduler.workerAllocatedBytes() - before;
      long owners = metrics.snapshot().ownersAllocated();
      started.close();
      return new long[] {allocated, owners, resultBatches};
    }
  }

  /**
   * Emits {@code batches} batches of {@code rows} strings of {@code length} ASCII bytes each; row
   * {@code r} overall starts with its decimal number.
   */
  static final class StringSource implements PhysicalOperator {
    final int id;
    final int batches;
    final int rows;
    final int length;

    StringSource(int id, int batches, int rows, int length) {
      this.id = id;
      this.batches = batches;
      this.rows = rows;
      this.length = length;
    }

    static String value(long row, int length) {
      StringBuilder text = new StringBuilder(Long.toString(row));
      while (text.length() < length) {
        text.append('x');
      }
      return text.toString();
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.TABLE_FUNCTION_CALL;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of();
    }

    @Override
    public boolean isSource() {
      return true;
    }

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      return new TestPlans.NumberSource.Counter();
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      AtomicInteger next =
          ((TestPlans.NumberSource.Counter) worker.execution().sharedState(id)).next;
      DataChunk chunk = worker.chunk(0);
      ValueVector values =
          ValueVector.allocate(
              VectorLayout.utf8(true),
              chunk.capacity(),
              chunk.state(),
              worker.governor(),
              worker.scope());
      chunk.setVector(0, values);
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          int batch = next.getAndIncrement();
          if (batch >= batches) {
            return false;
          }
          chunk.reset(rows);
          values.setBaseAndCount(0, rows);
          for (int i = 0; i < rows; i++) {
            values.appendUtf8(
                i,
                value((long) batch * rows + i, length)
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
          }
          chunk.selectAll(rows);
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "strings";
    }
  }

  /** One {@code INT128} column: every fifth row null, the rest boundary-mixing words. */
  static final class Int128Source implements PhysicalOperator {
    final int id;
    final int batches;
    final int rows;

    Int128Source(int id, int batches, int rows) {
      this.id = id;
      this.batches = batches;
      this.rows = rows;
    }

    static boolean isNull(long row) {
      return row % 5 == 0;
    }

    static long low(long row) {
      return row % 2 == 1 ? -row : row;
    }

    static long high(long row) {
      return row % 2 == 1 ? Long.MIN_VALUE + row - 1 : Long.MAX_VALUE - row + 2;
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.TABLE_FUNCTION_CALL;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of();
    }

    @Override
    public boolean isSource() {
      return true;
    }

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      return new TestPlans.NumberSource.Counter();
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      AtomicInteger next =
          ((TestPlans.NumberSource.Counter) worker.execution().sharedState(id)).next;
      DataChunk chunk = worker.chunk(0);
      ValueVector values =
          ValueVector.allocate(
              VectorLayout.forPhysicalType(PhysicalTypeId.INT128),
              chunk.capacity(),
              chunk.state(),
              worker.governor(),
              worker.scope());
      chunk.setVector(0, values);
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          int batch = next.getAndIncrement();
          if (batch >= batches) {
            return false;
          }
          chunk.reset(rows);
          values.setBaseAndCount(0, rows);
          for (int i = 0; i < rows; i++) {
            long row = (long) batch * rows + i;
            if (isNull(row)) {
              values.setNull(i);
            } else {
              values.setNonNull(i);
              values.setInt128(i, low(row), high(row));
            }
          }
          chunk.selectAll(rows);
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "int128";
    }
  }
}
