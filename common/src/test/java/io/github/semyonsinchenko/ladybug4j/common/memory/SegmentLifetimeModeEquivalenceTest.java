package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.RecordComponent;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

/**
 * Modes agree on correct code: one query-shaped workload runs under every {@link
 * SegmentLifetimeMode} with a fresh execution governor, produces the same values and the same
 * metrics apart from arena counts (and, in the execution-region mode, the chunk-granular high-water
 * mark), and its instrumented lifecycle returns to baseline with every created arena closed. As in
 * production, the result lives under its own owner-mode governor, so it outlives the execution in
 * every mode.
 */
class SegmentLifetimeModeEquivalenceTest {

  private static final int BATCHES = 12;
  private static final int ROWS_PER_BATCH = 37;

  private record Outcome(long checksum, MemoryMetrics.Snapshot snapshot) {}

  @Test
  void modesAgreeOnValuesAndMetricsAndReturnToBaseline() {
    Outcome owner = run(SegmentLifetimeMode.OWNER);
    Outcome checked = run(SegmentLifetimeMode.CHECKED_LEASE);
    Outcome region = run(SegmentLifetimeMode.EXECUTION_REGION);

    assertTrue(owner.snapshot().resizes() > 0, "the workload must grow its output buffer");
    assertEquals(owner.checksum(), checked.checksum(), "modes must produce the same values");
    assertEquals(owner.checksum(), region.checksum(), "modes must produce the same values");
    assertEquals(withoutArenaCounts(owner.snapshot()), withoutArenaCounts(checked.snapshot()));
    Map<String, Object> ownerCounters = withoutArenaCounts(owner.snapshot());
    Map<String, Object> regionCounters = withoutArenaCounts(region.snapshot());
    ownerCounters.remove("highWaterBytes");
    regionCounters.remove("highWaterBytes");
    assertEquals(ownerCounters, regionCounters);
    assertTrue(
        region.snapshot().arenasCreated() < owner.snapshot().arenasCreated(),
        "the region shares one arena among its members");
    for (Outcome outcome : List.of(owner, checked, region)) {
      MemoryMetrics.Snapshot snapshot = outcome.snapshot();
      assertEquals(snapshot.arenasCreated(), snapshot.arenasClosed());
      assertEquals(0, snapshot.arenasOutstanding());
      assertEquals(snapshot.ownersAllocated(), snapshot.ownersReleased());
      assertEquals(snapshot.leasesRetained(), snapshot.leasesReleased());
      assertEquals(0, snapshot.currentBytes());
      assertEquals(0, snapshot.reservedBytes());
      assertEquals(0, snapshot.creditBytes());
    }
  }

  /**
   * Input owned by the query, a worker with credit that allocates per-batch scratch and grows one
   * output buffer geometrically, a publication retain, a lease-to-lease retain, and a result
   * transfer that outlives the query scope.
   */
  private static Outcome run(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
      MemoryGovernor results =
          new MemoryGovernor(Long.MAX_VALUE, metrics, SegmentLifetimeMode.OWNER);
      MemoryScope queryScope = MemoryScope.create("query", ScopeRole.QUERY);
      MemoryScope resultScope = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryScope workerScope = queryScope.createChild("worker", ScopeRole.WORKER);
      WorkerMemoryCredit credit = workerScope.createWorkerCredit(governor);

      long inputRows = (long) BATCHES * ROWS_PER_BATCH;
      MemoryOwner input =
          MemoryOwner.allocate(
              allocator, inputRows * Long.BYTES, MemoryPurpose.DATA, governor, queryScope);
      try (BufferLease inputLease = input.lease()) {
        MemorySegment segment = inputLease.segment();
        for (long row = 0; row < inputRows; row++) {
          segment.setAtIndex(ValueLayout.JAVA_LONG, row, row * 3 + 1);
        }
      }

      MemoryOwner output =
          MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, credit, queryScope);
      BufferLease outputLease = output.lease();
      long outputRows = 0;
      try (BufferLease inputLease = input.lease()) {
        MemorySegment in = inputLease.segment();
        for (int batch = 0; batch < BATCHES; batch++) {
          MemoryOwner scratch =
              MemoryOwner.allocate(
                  allocator,
                  (long) ROWS_PER_BATCH * Long.BYTES,
                  MemoryPurpose.DATA,
                  governor,
                  credit,
                  workerScope);
          try (BufferLease scratchLease = scratch.lease()) {
            MemorySegment scratchSegment = scratchLease.segment();
            for (int row = 0; row < ROWS_PER_BATCH; row++) {
              long value =
                  in.getAtIndex(ValueLayout.JAVA_LONG, (long) batch * ROWS_PER_BATCH + row);
              scratchSegment.setAtIndex(ValueLayout.JAVA_LONG, row, value * 2);
            }
            long needed = (outputRows + ROWS_PER_BATCH) * Long.BYTES;
            if (needed > output.size()) {
              long grownSize = Math.max(needed, output.size() * 2);
              MemoryOwner grown =
                  MemoryOwner.allocateGrown(
                      allocator, grownSize, MemoryPurpose.DATA, governor, queryScope);
              BufferLease grownLease = grown.lease();
              long copied = outputRows * Long.BYTES;
              MemorySegment.copy(outputLease.segment(), 0, grownLease.segment(), 0, copied);
              metrics.recordCopy(CopyReason.GROW, copied);
              metrics.recordResize();
              outputLease.close();
              output.close();
              output = grown;
              outputLease = grownLease;
            }
            MemorySegment.copy(
                scratchSegment,
                0,
                outputLease.segment(),
                outputRows * Long.BYTES,
                (long) ROWS_PER_BATCH * Long.BYTES);
            outputRows += ROWS_PER_BATCH;
          } finally {
            scratch.close();
          }
        }
      }

      // The result outlives the execution: it is copied out of the execution's memory into an
      // owner of the results governor, which is published and transferred.
      MemoryScope sink = MemoryScope.create("sink", ScopeRole.SINK);
      long resultBytes = outputRows * Long.BYTES;
      MemoryOwner resultOwner =
          MemoryOwner.allocate(allocator, resultBytes, MemoryPurpose.DATA, results, sink);
      try (BufferLease resultLease = resultOwner.lease()) {
        MemorySegment.copy(outputLease.segment(), 0, resultLease.segment(), 0, resultBytes);
        metrics.recordCopy(CopyReason.RESULT, resultBytes);
      }
      PublicationRetain publication = resultOwner.retainForPublication();
      BufferLease retained = outputLease.retain();
      outputLease.close();
      publication.close();

      // The worker has finished on this thread, so its scope and credit may close.
      workerScope.close();
      List<BufferLease> resultRetains = sink.transferToResult(resultScope);
      retained.close();
      queryScope.close();
      sink.close();
      governor.close();

      long checksum = 0;
      for (BufferLease result : resultRetains) {
        if (result.allocationId() == resultOwner.allocationId()) {
          MemorySegment segment = result.segment();
          for (long row = 0; row < outputRows; row++) {
            checksum = checksum * 31 + segment.getAtIndex(ValueLayout.JAVA_LONG, row);
          }
        }
        result.close();
      }
      resultScope.close();
      results.close();
      assertEquals(0, allocator.getAllocatedMemory(), "native bytes must return to baseline");
      return new Outcome(checksum, metrics.snapshot());
    }
  }

  /** Every snapshot component except the arena counters, which legitimately differ by mode. */
  private static Map<String, Object> withoutArenaCounts(MemoryMetrics.Snapshot snapshot) {
    Map<String, Object> components = new LinkedHashMap<>();
    for (RecordComponent component : MemoryMetrics.Snapshot.class.getRecordComponents()) {
      if (component.getName().startsWith("arenas")) {
        continue;
      }
      try {
        components.put(component.getName(), component.getAccessor().invoke(snapshot));
      } catch (ReflectiveOperationException failure) {
        throw new AssertionError("cannot read snapshot component " + component.getName(), failure);
      }
    }
    return components;
  }
}
