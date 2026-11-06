package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLeakException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Batch;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.ChunkSpec;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Outcome;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Source;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The distinct of change 44, a hash aggregate without aggregates, over hand-checked rows: key
 * equality with null as a value, every key type, multiplicity (task 2.1), the cap and its early
 * stop (task 3.1), cancellation beside a stopped worker (task 3.2), the worker and partition sweep
 * and the profile (task 4.1), and the memory-limit and cancellation cleanup (task 4.2).
 */
@Timeout(300)
class DistinctOperatorTest {

  private static final LogicalTypeId INT64 = LogicalTypeId.INT64;
  private static final LogicalTypeId STRING = LogicalTypeId.STRING;
  private static final LogicalTypeId DATE = LogicalTypeId.DATE;
  private static final LogicalTypeId BOOL = LogicalTypeId.BOOL;
  private static final LogicalTypeId ID = LogicalTypeId.INTERNAL_ID;

  /** Operator IDs of {@link AggregateTestPlans#distinct}: the sink and the scan. */
  private static final int SINK = 1;

  private static final int SCAN = 2;

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  private Outcome run(PhysicalPlan plan, int threads) {
    return AggregateTestPlans.run(plan, ExecutionOptions.withThreads(threads), governor);
  }

  private static DataPos at(int chunk, int slot) {
    return new DataPos(chunk, slot);
  }

  private static PhysicalPlan distinct(Source source, DataPos... keys) {
    return AggregateTestPlans.distinct(source, List.of(keys), OptionalLong.empty());
  }

  private static PhysicalPlan capped(Source source, long cap, DataPos... keys) {
    return AggregateTestPlans.distinct(source, List.of(keys), OptionalLong.of(cap));
  }

  // ---------------------------------------------------------------------------------------------
  // Task 2.1: key equality, null as a value, every key type, multiplicity.

  @Test
  void duplicatesCollapseAndNullIsOneValue() {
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
      Outcome outcome = run(distinct(source, at(0, 0)), threads);
      assertEquals(List.of("a", "b", "null"), outcome.rows());
      assertEquals(0, outcome.profile().get(QueryProfile.Metric.AGGREGATE_LIMIT_STOPS, SINK));
    }
  }

  @Test
  void theDistinctScanCountsTheRealWidthOfEveryKeyFormItCopiesOut() {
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
    Outcome outcome = run(distinct(source, at(0, 0), at(0, 1), at(0, 2), at(0, 3), at(0, 4)), 1);
    assertEquals(3, outcome.rows().size(), "two values and one null group");
    // The DISTINCT scan copies the same key forms as a grouped aggregate: BOOL 1 byte, INT64 8,
    // DATE 4, STRING bytes plus 4 per row, and 16 bytes per internal ID.
    long expected = 3L * 1 + 3L * 8 + 3L * 4 + (2 + 4L * 3) + 3L * 16;
    assertEquals(expected, outcome.profile().get(QueryProfile.Metric.BYTES_COPIED, SCAN));
  }

  @Test
  void multiColumnKeysOfEveryKeyTypeCompareEveryColumnAndItsNullness() {
    long[] a = {0, 1};
    long[] b = {1, 1};
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.unflat(BOOL, INT64, DATE, STRING, ID)),
            List.of(
                Batch.of(
                    new Object[][] {
                      row(true, 1L, 10, "x", a),
                      row(true, 1L, 10, "x", a),
                      row(false, 1L, 10, "x", a),
                      row(true, 2L, 10, "x", a),
                      row(true, 1L, 11, "x", a),
                      row(true, 1L, 10, "y", a),
                      row(true, 1L, 10, "x", b),
                      row(null, 1L, 10, "x", a),
                      row(true, null, 10, "x", a),
                      row(true, 1L, null, "x", a),
                      row(true, 1L, 10, null, a),
                      row(null, null, null, null, a),
                      row(null, null, null, null, a)
                    }),
                Batch.of(
                    new Object[][] {
                      row(true, 1L, 10, "x", a),
                      row(true, 1L, 10, null, a),
                      row(false, 1L, 10, "x", a)
                    })));
    List<String> expected =
        List.of(
            "false|1|10|x|0:1",
            "null|1|10|x|0:1",
            "null|null|null|null|0:1",
            "true|1|10|null|0:1",
            "true|1|10|x|0:1",
            "true|1|10|x|1:1",
            "true|1|10|y|0:1",
            "true|1|11|x|0:1",
            "true|1|null|x|0:1",
            "true|2|10|x|0:1",
            "true|null|10|x|0:1");
    for (int threads : new int[] {1, 2}) {
      assertEquals(
          expected,
          run(distinct(source, at(0, 0), at(0, 1), at(0, 2), at(0, 3), at(0, 4)), threads).rows());
    }
  }

  @Test
  void multiplicityAndAnotherUnflatGroupAreIgnoredWithoutCopies() {
    // A flat key chunk beside an unflat group of three selected rows, at multiplicity 4.
    Object[][] keys = {row("k"), row("m")};
    Object[][] other = {row(1L), row(2L), row(3L)};
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.flat(STRING), ChunkSpec.unflat(INT64)),
            List.of(
                Batch.of(keys, other).flatAt(0, -1).times(4),
                Batch.of(keys, other).flatAt(1, -1).times(4),
                Batch.of(keys, other).flatAt(0, -1).times(4)));
    Outcome outcome = run(distinct(source, at(0, 0)), 2);
    assertEquals(List.of("k", "m"), outcome.rows());
    // Input rows count factorized tuples times multiplicity: 3 batches of 1 x 3 tuples x 4.
    assertEquals(36, outcome.profile().get(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, SINK));
    // The sink neither flattens nor copies its input; the scan's key copy is its output write.
    assertEquals(0, outcome.profile().get(QueryProfile.Metric.FLATTENED_ROWS, SINK));
    assertEquals(0, outcome.profile().get(QueryProfile.Metric.BYTES_COPIED, SINK));
    assertEquals(0, outcome.profile().get(QueryProfile.Metric.FLATTENED_ROWS, SCAN));
  }

  /** {@code RETURN DISTINCT p.ID AS a, p.ID AS b}: one key hashed and compared twice. */
  @Test
  void aRepeatedKeyGivesOneRowPerValue() {
    Source source =
        new Source(
            0,
            List.of(ChunkSpec.unflat(INT64)),
            List.of(Batch.of(new Object[][] {row(7L), row(7L), row((Object) null), row(8L)})));
    assertEquals(
        List.of("7|7", "8|8", "null|null"), run(distinct(source, at(0, 0), at(0, 0)), 2).rows());
  }

  @Test
  void emptyInputEmitsNoRow() {
    Source source = new Source(0, List.of(ChunkSpec.unflat(STRING)), List.of());
    assertEquals(List.of(), run(distinct(source, at(0, 0)), 2).rows());
  }

  // ---------------------------------------------------------------------------------------------
  // Task 3.1: the cap and the early stop.

  /**
   * {@code batches} batches of {@code rows} rows; row {@code n} holds the string {@code "v" + n %
   * values}.
   */
  private static Source strings(int batches, int rows, int values) {
    List<Batch> list = new ArrayList<>();
    for (int b = 0; b < batches; b++) {
      Object[][] data = new Object[rows][];
      for (int i = 0; i < rows; i++) {
        data[i] = row("v" + ((b * rows + i) % values));
      }
      list.add(Batch.of(data));
    }
    return new Source(0, List.of(ChunkSpec.unflat(STRING)), list);
  }

  /** A skip and a limit above the scan, as the mapper keeps them above a capped distinct. */
  private static JoinTestPlans.TopFactory skipLimit(long skip, long limit) {
    return (child, id, types, outputs, descriptor) -> {
      int[] scope = {0};
      PhysicalOperator skipped = new Skip(id, child, skip, scope, 0);
      PhysicalOperator limited = new Limit(id + 1, skipped, limit, scope, 0);
      return JoinTestPlans.collector().create(limited, id + 2, types, outputs, descriptor);
    };
  }

  @Test
  void aCappedResultIsAValidLimit() {
    Source source = strings(40, 50, 97);
    PhysicalPlan uncapped = distinct(source, at(0, 0));
    HashSet<String> all = new HashSet<>(run(uncapped, 1).rows());
    assertEquals(97, all.size());
    PhysicalPlan plan =
        AggregateTestPlans.plan(
            source, null, List.of(at(0, 0)), List.of(), skipLimit(2, 3), OptionalLong.of(5));
    for (int threads : new int[] {1, 4}) {
      List<String> rows = run(plan, threads).rows();
      assertEquals(3, rows.size(), threads + " workers: " + rows);
      assertEquals(3, new HashSet<>(rows).size(), "pairwise distinct: " + rows);
      assertTrue(all.containsAll(rows), rows.toString());
    }
  }

  @Test
  void anEarlyStopReadsLessInput() {
    Source source = strings(200, 10, 1000);
    Outcome outcome = run(capped(source, 1, at(0, 0)), 1);
    QueryProfile profile = outcome.profile();
    assertEquals(1, profile.get(QueryProfile.Metric.AGGREGATE_LIMIT_STOPS, SINK));
    assertEquals(10, profile.get(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, SINK), "one batch");
    assertEquals(1, profile.get(QueryProfile.Metric.BATCHES, SINK));
    assertEquals(10, outcome.rows().size(), "the batch's distinct values");
  }

  @Test
  void aCapStopsEveryWorker() {
    Source source = strings(4_000, 10, 1000);
    for (int round = 0; round < 3; round++) {
      PhysicalPlan plan =
          AggregateTestPlans.plan(
              source, null, List.of(at(0, 0)), List.of(), skipLimit(0, 1), OptionalLong.of(1));
      Outcome outcome = run(plan, 4);
      QueryProfile profile = outcome.profile();
      long stops = profile.get(QueryProfile.Metric.AGGREGATE_LIMIT_STOPS, SINK);
      assertTrue(stops >= 1 && stops <= 4, "cap stops: " + stops);
      assertEquals(1, profile.get(QueryProfile.Metric.EARLY_COMPLETIONS, SINK));
      long batches = profile.get(QueryProfile.Metric.BATCHES, 0);
      assertTrue(batches < 4_000, "the source produced " + batches + " of 4000 batches");
      assertTrue(
          profile.get(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, SINK) < 40_000, "less input read");
      assertEquals(1, outcome.rows().size(), outcome.rows().toString());
    }
  }

  @Test
  void fewerDistinctValuesThanTheCapStopNoWorker() {
    Source source = strings(20, 50, 7);
    for (int threads : new int[] {1, 4}) {
      Outcome outcome = run(capped(source, 8, at(0, 0)), threads);
      assertEquals(
          List.of("v0", "v1", "v2", "v3", "v4", "v5", "v6"), outcome.rows(), threads + " workers");
      assertEquals(0, outcome.profile().get(QueryProfile.Metric.AGGREGATE_LIMIT_STOPS, SINK));
      assertEquals(1000, outcome.profile().get(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, SINK));
    }
  }

  @Test
  void aResetBeforeTheCapPreventsTheStop() {
    // 16 slots reset after 8 entries, so the count of entries since the reset never reaches 12.
    Source source = strings(30, 5, 40);
    ExecutionOptions options = ExecutionOptions.withThreads(1).withAggregateDirectorySlots(16);
    Outcome outcome = AggregateTestPlans.run(capped(source, 12, at(0, 0)), options, governor);
    assertEquals(0, outcome.profile().get(QueryProfile.Metric.AGGREGATE_LIMIT_STOPS, SINK));
    assertTrue(outcome.profile().get(QueryProfile.Metric.AGGREGATE_RESETS, SINK) > 0);
    assertEquals(150, outcome.profile().get(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, SINK));
    assertEquals(40, outcome.rows().size());
    assertEquals(40, new HashSet<>(outcome.rows()).size());
  }

  // ---------------------------------------------------------------------------------------------
  // Task 4.1: workers, partitions, and resets; the profile.

  private static Source sweepSource() {
    List<Batch> batches = new ArrayList<>();
    for (int b = 0; b < 10; b++) {
      Object[][] rows = new Object[300][];
      for (int i = 0; i < rows.length; i++) {
        int n = b * 300 + i;
        rows[i] =
            row(
                n % 13 == 0 ? null : "s" + (n % 23) + (n % 2 == 0 ? "-with-a-long-tail" : ""),
                new long[] {n % 3, n % 5});
      }
      batches.add(Batch.of(rows));
    }
    return new Source(0, List.of(ChunkSpec.unflat(STRING, ID)), batches);
  }

  @Test
  void resultsAreEqualAcrossWorkersPartitionsAndDirectoryResets() {
    PhysicalPlan plan = distinct(sweepSource(), at(0, 0), at(0, 1));
    List<String> expected = null;
    for (int threads : new int[] {1, 4}) {
      for (int bits : new int[] {0, 4}) {
        for (int slots : new int[] {ExecutionOptions.DEFAULT_AGGREGATE_DIRECTORY_SLOTS, 16}) {
          ExecutionOptions options =
              ExecutionOptions.withThreads(threads)
                  .withHashPartitionBits(bits)
                  .withAggregateDirectorySlots(slots);
          Outcome outcome = AggregateTestPlans.run(plan, options, governor);
          String label = threads + " workers, " + (1 << bits) + " partitions, " + slots + " slots";
          assertEquals(
              outcome.rows().size(), new HashSet<>(outcome.rows()).size(), label + ": once each");
          if (expected == null) {
            expected = outcome.rows();
          }
          assertEquals(expected, outcome.rows(), label);
          long resets = outcome.profile().get(QueryProfile.Metric.AGGREGATE_RESETS, SINK);
          assertEquals(slots == 16, resets > 0, label + ": " + resets + " resets");
        }
      }
    }
    // Every (string, ID) combination of the input, null strings included.
    HashSet<String> combinations = new HashSet<>();
    for (int n = 0; n < 3000; n++) {
      String text = n % 13 == 0 ? "null" : "s" + (n % 23) + (n % 2 == 0 ? "-with-a-long-tail" : "");
      String id = (n % 3) + ":" + (n % 5);
      combinations.add(text + "|" + id);
    }
    assertEquals(combinations, new HashSet<>(expected));
  }

  @Test
  void countersMatchWork() {
    List<Batch> batches = new ArrayList<>();
    for (int b = 0; b < 4; b++) {
      Object[][] data = new Object[250][];
      for (int i = 0; i < data.length; i++) {
        data[i] = row((long) ((b * 250 + i) % 10));
      }
      batches.add(Batch.of(data));
    }
    Source source = new Source(0, List.of(ChunkSpec.unflat(INT64)), batches);
    Outcome outcome = run(distinct(source, at(0, 0)), 1);
    QueryProfile profile = outcome.profile();
    assertEquals(10, outcome.rows().size());
    assertEquals(1000, profile.get(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, SINK));
    assertEquals(10, profile.get(QueryProfile.Metric.AGGREGATE_ENTRIES, SINK));
    assertEquals(10, profile.get(QueryProfile.Metric.AGGREGATE_GROUPS, SCAN));
    assertEquals(0, profile.get(QueryProfile.Metric.AGGREGATE_RESETS, SINK));
    assertEquals(0, profile.get(QueryProfile.Metric.AGGREGATE_LIMIT_STOPS, SINK));
    assertEquals(0, profile.get(QueryProfile.Metric.AGGREGATE_MERGED, SCAN));
    assertTrue(profile.get(QueryProfile.Metric.AGGREGATE_STATE_BYTES, SINK) > 0);
  }

  // ---------------------------------------------------------------------------------------------
  // Tasks 3.2 and 4.2: memory limit and cancellation leave nothing behind.

  /**
   * Runs a plan that must fail and returns its failure: no leak report, every child scope of the
   * query closed, and native bytes, owners, and leases back at the governor's baseline.
   */
  private static QueryExecutionException failWithoutLeak(
      PhysicalPlan plan, ExecutionOptions options, MemoryGovernor governor) {
    long bytes = governor.outstandingBytes();
    MemoryScope scope = MemoryScope.create("failing-distinct", ScopeRole.QUERY);
    ExecutionContext context = TestPlans.context(governor, scope, options);
    QueryExecutionException failure;
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads())) {
      failure =
          assertThrows(
              QueryExecutionException.class,
              () -> ResultBatches.execute(scheduler, plan, context).close());
      assertNoLeakReport(failure);
      JoinTestPlans.assertScopesReleased(scope);
    } finally {
      scope.close();
    }
    assertEquals(bytes, governor.outstandingBytes(), "native bytes at the baseline");
    MemoryMetrics.Snapshot metrics = governor.metrics().snapshot();
    assertEquals(metrics.ownersAllocated(), metrics.ownersReleased(), "owners at the baseline");
    assertEquals(metrics.leasesRetained(), metrics.leasesReleased(), "leases at the baseline");
    return failure;
  }

  private static void assertNoLeakReport(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      assertFalse(cause instanceof MemoryLeakException, failure.toString());
      for (Throwable suppressed : cause.getSuppressed()) {
        assertNoLeakReport(suppressed);
      }
    }
  }

  private static boolean causedBy(Throwable failure, Class<? extends Throwable> type) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (type.isInstance(cause)) {
        return true;
      }
    }
    return false;
  }

  private static Source numbers(int batches, int rows) {
    List<Batch> list = new ArrayList<>();
    for (int b = 0; b < batches; b++) {
      Object[][] data = new Object[rows][];
      for (int i = 0; i < rows; i++) {
        data[i] = row((long) b * rows + i);
      }
      list.add(Batch.of(data));
    }
    return new Source(0, List.of(ChunkSpec.unflat(INT64)), list);
  }

  @Test
  void aGovernorLimitBelowThePartitionsFailsWithTheMemoryLimitDiagnostic() {
    MemoryGovernor limited = new MemoryGovernor(2L << 20, new MemoryMetrics());
    QueryExecutionException failure =
        failWithoutLeak(
            distinct(numbers(100, 2000), at(0, 0)), ExecutionOptions.withThreads(2), limited);
    assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId());
    assertTrue(causedBy(failure, MemoryLimitExceededException.class), failure.toString());
    assertEquals(0, limited.outstandingBytes());
  }

  // ---------------------------------------------------------------------------------------------
  // Change 113: payloads stored with their key.

  /** Two unflat chunks: an internal-ID key and an INT64 beside it, and one INT64 in chunk 1. */
  private static Source keyedPayloads() {
    Object[][] keys = new Object[6][];
    Object[][] others = new Object[6][];
    for (int i = 0; i < keys.length; i++) {
      keys[i] = row(new long[] {0, i % 3}, 10L * (i % 3));
      others[i] = row((long) i);
    }
    return new Source(
        0,
        List.of(ChunkSpec.unflat(ID, INT64), ChunkSpec.unflat(INT64)),
        List.of(Batch.of(keys, others)));
  }

  @Test
  void aPayloadInTheKeyChunkIsStoredOncePerKey() {
    for (int threads : new int[] {1, 2}) {
      Outcome outcome =
          run(
              AggregateTestPlans.distinctWithPayloads(
                  keyedPayloads(), List.of(at(0, 0)), List.of(at(0, 1))),
              threads);
      assertEquals(List.of("0:0|0", "0:1|10", "0:2|20"), outcome.rows(), threads + " workers");
    }
  }

  /**
   * A payload must be flat or in the key's unflat chunk: one from another unflat chunk has no row
   * per tuple to store. The mapper never builds one; built directly, the sink fails before its
   * first batch and releases what it opened.
   */
  @Test
  void aPayloadUnflatOutsideTheKeyChunkFailsWithoutLeak() {
    QueryExecutionException failure =
        failWithoutLeak(
            AggregateTestPlans.distinctWithPayloads(
                keyedPayloads(), List.of(at(0, 0)), List.of(at(1, 0))),
            ExecutionOptions.withThreads(1),
            governor);
    assertTrue(causedBy(failure, IllegalStateException.class), failure.toString());
    assertTrue(
        failure.toString().contains("payload 0 is unflat outside the key group")
            || causeMessages(failure).contains("payload 0 is unflat outside the key group"),
        causeMessages(failure));
  }

  private static String causeMessages(Throwable failure) {
    StringBuilder out = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      out.append(cause).append('\n');
    }
    return out.toString();
  }

  /** A pass-through operator that cancels the execution after {@code after} batches. */
  private static PhysicalOperator cancelling(int id, PhysicalOperator child, int after) {
    return new PassThrough(
        id,
        child,
        () ->
            new Hook() {
              private int batches;

              @Override
              public void passed(WorkerContext worker) {
                if (++batches == after) {
                  worker.execution().cancel();
                }
              }
            });
  }

  @Test
  void cancellationInTheSinkAndInTheScanReleasesEveryPartialBuffer() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    PhysicalPlan inSink =
        AggregateTestPlans.plan(
            numbers(30, 2000),
            child -> cancelling(1, child, 3),
            List.of(at(0, 0)),
            List.of(),
            null);
    QueryExecutionException sink =
        failWithoutLeak(inSink, ExecutionOptions.withThreads(4), governor);
    assertEquals(QueryExecutionException.CANCELLED, sink.diagnosticId());
    assertEquals(0, sink.pipelineId());
    PhysicalPlan inScan =
        AggregateTestPlans.plan(
            numbers(30, 2000),
            List.of(at(0, 0)),
            List.of(),
            (child, id, types, outputs, descriptor) ->
                JoinTestPlans.collector()
                    .create(cancelling(id, child, 2), id + 1, types, outputs, descriptor));
    QueryExecutionException scan =
        failWithoutLeak(inScan, ExecutionOptions.withThreads(4), governor);
    assertEquals(QueryExecutionException.CANCELLED, scan.diagnosticId());
    assertEquals(1, scan.pipelineId());
  }

  /**
   * The first batch holds 64 distinct keys and every later one a single key, so under cap 32 only
   * the worker that takes the first batch stops. Each other worker, after its first batch, waits
   * until the stopped worker has closed its pipeline state and then cancels the execution while
   * still pulling.
   */
  @Test
  void cancellationWhileOneWorkerStoppedAndAnotherPullsReleasesEverything() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    List<Batch> batches = new ArrayList<>();
    Object[][] wide = new Object[64][];
    for (int i = 0; i < wide.length; i++) {
      wide[i] = row((long) i);
    }
    batches.add(Batch.of(wide));
    for (int b = 1; b < 400; b++) {
      batches.add(Batch.of(new Object[][] {row(0L)}));
    }
    Source source = new Source(0, List.of(ChunkSpec.unflat(INT64)), batches);
    CountDownLatch stopped = new CountDownLatch(1);
    QueryExecutionException failure =
        failWithoutLeak(
            AggregateTestPlans.plan(
                source,
                child -> stopThenCancel(1, child, stopped),
                List.of(at(0, 0)),
                List.of(),
                null,
                OptionalLong.of(32)),
            ExecutionOptions.withThreads(4),
            governor);
    assertEquals(0, stopped.getCount(), "a worker stopped at the cap first");
    assertEquals(QueryExecutionException.CANCELLED, failure.diagnosticId());
    assertEquals(0, failure.pipelineId());
  }

  private static PhysicalOperator stopThenCancel(
      int id, PhysicalOperator child, CountDownLatch stopped) {
    CountDownLatch pulling = new CountDownLatch(1);
    return new PassThrough(
        id,
        child,
        () ->
            new Hook() {
              private boolean stopper;
              private boolean waited;

              @Override
              public void passed(WorkerContext worker) {
                if (worker.chunk(0).rowCount() > 1) {
                  stopper = true;
                  // The cap completes the pipeline for every worker, so the stopper reaches it
                  // only once another worker holds a batch and keeps pulling.
                  await(pulling, "no other worker pulled input");
                  return;
                }
                if (!stopper && !waited) {
                  waited = true;
                  pulling.countDown();
                  try {
                    assertTrue(stopped.await(30, TimeUnit.SECONDS), "no worker stopped at the cap");
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                  }
                  worker.execution().cancel();
                }
              }

              @Override
              public void closed() {
                if (stopper) {
                  stopped.countDown();
                }
              }
            });
  }

  private static void await(CountDownLatch latch, String message) {
    try {
      assertTrue(latch.await(30, TimeUnit.SECONDS), message);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  /** A worker's hooks of a {@link PassThrough}: after each batch it passes, and at close. */
  private interface Hook {
    void passed(WorkerContext worker);

    default void closed() {}
  }

  /** A pass-through test operator with a fresh {@link Hook} per worker. */
  private static final class PassThrough implements PhysicalOperator {
    private final int id;
    private final PhysicalOperator child;
    private final Supplier<Hook> hooks;

    PassThrough(int id, PhysicalOperator child, Supplier<Hook> hooks) {
      this.id = id;
      this.child = child;
      this.hooks = hooks;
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
      Hook hook = hooks.get();
      return new StreamingState(id, worker) {
        @Override
        boolean next() {
          if (!input.getNextTuple()) {
            return false;
          }
          hook.passed(worker);
          return true;
        }

        @Override
        public void close() {
          hook.closed();
        }
      };
    }

    @Override
    public String describe() {
      return "pass-through";
    }
  }
}
