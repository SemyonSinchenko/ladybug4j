package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.transaction.ReadOnlyTransaction;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Checkpoint fingerprint validation of the streamed root pipeline: before every published result
 * batch and before end-of-stream, counted in the profile, and a change of the file mid-stream or
 * before a zero-row end fails the stream with {@code LBJ-storage-database-changed}. Each test runs
 * over its own quiescent temp file, which the test rewrites in place.
 */
@Timeout(60)
class ResultValidationTest {

  /**
   * The heap bytes one fingerprint validation may allocate: the attribute read's objects ({@code
   * BasicFileAttributes}, its {@code FileTime} and file key, and the fingerprint record); 424 bytes
   * measured on JDK 25, x86-64 Linux. The header read and compare allocate nothing.
   */
  static final long VALIDATION_BYTES = 512;

  @TempDir Path tempDir;

  private final MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());

  private Path quietFile() throws IOException {
    Path path = tempDir.resolve("db");
    Files.write(path, new byte[2 * NativeFormat.PAGE_SIZE]);
    Files.setLastModifiedTime(
        path, FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1) - 7));
    return path;
  }

  /** Rewrites page 1 in place with its own bytes: the modification time changes. */
  private static void rewrite(Path path) throws IOException {
    try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
      channel.write(ByteBuffer.allocate(NativeFormat.PAGE_SIZE), NativeFormat.PAGE_SIZE);
    }
  }

  private ExecutionContext context(PageFile file, MemoryScope scope, int threads) {
    return ExecutionContext.create(
        ReadOnlyTransaction.open(file),
        governor,
        scope,
        new ExecutionOptions(threads, Duration.ofMinutes(1), Duration.ofSeconds(10)));
  }

  private static PhysicalPlan numbers(int batches, int rows) {
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, batches, rows, SelectionForm.ALL);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    ResultCollector sink =
        new ResultCollector(
            1,
            source,
            true,
            List.of("c0"),
            List.of(LogicalTypeId.INT64),
            List.of(new DataPos(0, 0)),
            new int[] {0},
            descriptor);
    return TestPlans.plan(descriptor, source, sink);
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

  private void assertBalanced() {
    assertEquals(0, governor.outstandingBytes(), "native bytes back at the baseline");
    MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
    assertEquals(0, snapshot.ownersOutstanding(), "owners released");
    assertEquals(0, snapshot.leasesOutstanding(), "leases released");
  }

  private void assertCountsMatchPublications(int threads, boolean parkFirst) throws Exception {
    try (PageFile file = PageFile.open(quietFile());
        TaskScheduler scheduler = TaskScheduler.create(threads);
        MemoryScope scope = MemoryScope.create("counts", ScopeRole.QUERY)) {
      PhysicalPlan plan = numbers(200, 2048);
      ExecutionContext context = context(file, scope, threads);
      long published = 0;
      try (ResultBatches.Stream started = ResultBatches.start(scheduler, plan, context)) {
        ResultStream stream = started.stream();
        if (parkFirst) {
          await(() -> stream.parkedWorkers() == threads, "every worker parked");
        }
        for (ResultBatch batch = stream.next(); batch != null; batch = stream.next()) {
          published++;
          batch.close();
        }
        await(stream::productionEnded, "production ended");
        QueryProfile profile = stream.profile();
        int root = plan.root().id();
        assertEquals(
            published + 2,
            profile.get(QueryProfile.Metric.FINGERPRINT_VALIDATIONS, root),
            "acquisition, each published batch, and end-of-stream with " + threads + " workers");
        assertEquals(0, profile.get(QueryProfile.Metric.FINGERPRINT_MISMATCHES, root));
      }
      assertFalse(file.isStale());
    }
    assertBalanced();
  }

  @Test
  void anUnchangedQueryValidatesEachPublicationOnce() throws Exception {
    assertCountsMatchPublications(1, false);
    assertCountsMatchPublications(4, false);
  }

  @Test
  void aReofferedHeldBatchIsNotValidatedAgain() throws Exception {
    assertCountsMatchPublications(1, true);
    assertCountsMatchPublications(2, true);
  }

  @Test
  void aRewriteMidStreamFailsTheNextRequestAndKeepsTheTakenBatch() throws Exception {
    assertMidStreamFailure(1);
  }

  @Test
  void aRewriteMidStreamCountsOneMismatchWithSeveralWorkers() throws Exception {
    assertMidStreamFailure(4);
  }

  private void assertMidStreamFailure(int threads) throws Exception {
    Path path = quietFile();
    try (PageFile file = PageFile.open(path);
        TaskScheduler scheduler = TaskScheduler.create(threads)) {
      MemoryScope scope = MemoryScope.create("mid-stream", ScopeRole.QUERY);
      PhysicalPlan plan = numbers(400, 2048);
      ExecutionContext context = context(file, scope, threads);
      try (ResultBatches.Stream started = ResultBatches.start(scheduler, plan, context)) {
        ResultStream stream = started.stream();
        await(() -> stream.parkedWorkers() == threads, "every worker parked");
        rewrite(path);
        // Validated before the rewrite: a consistent batch of the opened state.
        ResultBatch first = stream.next();
        long firstBytes = first.retainedBytes();
        await(stream::productionEnded, "production ended");
        QueryExecutionException failure = assertThrows(QueryExecutionException.class, stream::next);
        assertEquals(DatabaseChangedException.DIAGNOSTIC, failure.diagnosticId());
        assertEquals(plan.root().id(), failure.operatorId());
        QueryExecutionException again = assertThrows(QueryExecutionException.class, stream::next);
        assertEquals(DatabaseChangedException.DIAGNOSTIC, again.diagnosticId());
        assertEquals(
            firstBytes,
            started.holder().governor().outstandingBytes(),
            "untaken batches were released; only the taken batch holds bytes");
        assertTrue(first.getLong(0, 0) >= 0, "the taken batch stays readable");
        assertTrue(file.isStale());
        QueryProfile profile = stream.profile();
        assertEquals(1, profile.get(QueryProfile.Metric.FINGERPRINT_MISMATCHES, plan.root().id()));
        first.close();
      }
      scope.close();
      assertEquals(0, file.outstandingLeases());
    }
    assertBalanced();
  }

  @Test
  void aZeroRowQueryWhoseFileChangedFailsInsteadOfEnding() throws Exception {
    Path path = quietFile();
    try (PageFile file = PageFile.open(path);
        TaskScheduler scheduler = TaskScheduler.create(2)) {
      MemoryScope scope = MemoryScope.create("zero-rows", ScopeRole.QUERY);
      PhysicalPlan plan = numbers(0, 2048);
      ExecutionContext context = context(file, scope, 2);
      rewrite(path);
      try (ResultBatches.Stream started = ResultBatches.start(scheduler, plan, context)) {
        ResultStream stream = started.stream();
        QueryExecutionException failure = assertThrows(QueryExecutionException.class, stream::next);
        assertEquals(DatabaseChangedException.DIAGNOSTIC, failure.diagnosticId());
        await(stream::productionEnded, "production ended");
        assertFalse(stream.productionSucceeded());
        QueryProfile profile = stream.profile();
        assertEquals(2, profile.get(QueryProfile.Metric.FINGERPRINT_VALIDATIONS, plan.root().id()));
        assertEquals(1, profile.get(QueryProfile.Metric.FINGERPRINT_MISMATCHES, plan.root().id()));
      }
      scope.close();
      assertTrue(file.isStale());
    }
    assertBalanced();
  }

  @Test
  void anUnchangedZeroRowQueryEnds() throws Exception {
    try (PageFile file = PageFile.open(quietFile());
        TaskScheduler scheduler = TaskScheduler.create(2);
        MemoryScope scope = MemoryScope.create("zero-rows", ScopeRole.QUERY)) {
      ExecutionContext context = context(file, scope, 2);
      try (ResultBatches.Stream started =
          ResultBatches.start(scheduler, numbers(0, 2048), context)) {
        assertNull(started.stream().next());
      }
    }
    assertBalanced();
  }

  @Test
  void oneValidationAllocatesAtMostTheDocumentedConstant() throws Exception {
    try (PageFile file = PageFile.open(quietFile())) {
      ReadSnapshot snapshot = file.acquireReadSnapshot();
      byte[] scratch = new byte[NativeFormat.PAGE_SIZE];
      AllocationBudget.assertAtMost(
          "one fingerprint validation", VALIDATION_BYTES, () -> snapshot.requireUnchanged(scratch));
      assertFalse(file.isStale());
    }
  }
}
