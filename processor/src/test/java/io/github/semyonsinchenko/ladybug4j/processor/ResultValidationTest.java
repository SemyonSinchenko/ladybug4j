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
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultStream;
import io.github.semyonsinchenko.ladybug4j.processor.testing.ScriptedCapacity;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.PageFileSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.ReadOnlyTransaction;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Checkpoint fingerprint validation of an execution: once, at snapshot acquisition, counted in the
 * profile; a published batch and end-of-stream validate nothing, so a change of the file while a
 * query streams does not fail it, and the next acquisition refuses the changed file with {@code
 * LBJ-storage-database-changed}. Each test runs over its own quiescent temp file, which the test
 * rewrites in place.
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
        ReadOnlyTransaction.open(file.acquireQuerySnapshot()),
        governor,
        scope,
        ScriptedCapacity.fit(
            new ExecutionOptions(threads, Duration.ofMinutes(1), Duration.ofSeconds(10))));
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

  private void assertOneValidation(int threads, boolean parkFirst) throws Exception {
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
          published += batch.rowCount();
          batch.close();
        }
        await(stream::productionEnded, "production ended");
        assertEquals(200 * 2048, published);
        assertEquals(
            1,
            stream.profile().get(QueryProfile.Metric.FINGERPRINT_VALIDATIONS, plan.root().id()),
            "acquisition only, with " + threads + " workers");
      }
      assertFalse(file.isStale());
    }
    assertBalanced();
  }

  @Test
  void anExecutionValidatesOnceWhateverItPublishes() throws Exception {
    assertOneValidation(1, false);
    assertOneValidation(4, false);
    assertOneValidation(2, true);
  }

  @Test
  void aRewriteMidStreamLetsTheStreamEndAndFailsTheNextAcquisition() throws Exception {
    Path path = quietFile();
    try (PageFile file = PageFile.open(path);
        TaskScheduler scheduler = TaskScheduler.create(2)) {
      MemoryScope scope = MemoryScope.create("mid-stream", ScopeRole.QUERY);
      PhysicalPlan plan = numbers(400, 2048);
      ExecutionContext context = context(file, scope, 2);
      try (ResultBatches.Stream started = ResultBatches.start(scheduler, plan, context)) {
        ResultStream stream = started.stream();
        await(() -> stream.parkedWorkers() == 2, "every worker parked");
        rewrite(path);
        long published = 0;
        for (ResultBatch batch = stream.next(); batch != null; batch = stream.next()) {
          published += batch.rowCount();
          batch.close();
        }
        await(stream::productionEnded, "production ended");
        assertTrue(stream.productionSucceeded());
        assertEquals(400 * 2048, published);
      }
      scope.close();
      assertFalse(file.isStale(), "nothing validated while the query streamed");
      DatabaseChangedException changed =
          assertThrows(DatabaseChangedException.class, file::acquireReadSnapshot);
      assertEquals(DatabaseChangedException.DIAGNOSTIC, changed.diagnosticId());
      assertTrue(file.isStale());
      assertEquals(0, file.outstandingLeases());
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

  @Tag("allocation")
  @Test
  void oneValidationAllocatesAtMostTheDocumentedConstant() throws Exception {
    try (PageFile file = PageFile.open(quietFile())) {
      PageFileSnapshot snapshot = file.acquireReadSnapshot();
      byte[] scratch = new byte[NativeFormat.PAGE_SIZE];
      AllocationBudget.assertAtMost(
          "one fingerprint validation", VALIDATION_BYTES, () -> snapshot.requireUnchanged(scratch));
      assertFalse(file.isStale());
    }
  }
}
