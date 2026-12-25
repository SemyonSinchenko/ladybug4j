package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedTableScan;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The worker part of the perf-harness scenario "Worker and query timings bracket the execution":
 * the queue wait and setup time of every task-worker event of a two-pipeline plan with several
 * workers, a blocking dependency pipeline and a streamed root, and the timing gates while no
 * recording enables the event.
 */
@Timeout(60)
class WorkerTimingEventsTest {

  private static final int THREADS = 4;

  @TempDir Path scratch;

  /** A source pipeline accumulating 3000 rows, and a root pipeline scanning them back. */
  private static PhysicalPlan twoPipelines() {
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 30, 100, SelectionForm.ALL);
    ResultSetDescriptor childDescriptor = TestPlans.descriptor(1);
    ResultCollector accumulate =
        new ResultCollector(
            1,
            source,
            false,
            List.of("v"),
            List.of(LogicalTypeId.INT64),
            List.of(new DataPos(0, 0)),
            new int[] {0},
            childDescriptor);
    FactorizedTableScan scan = new FactorizedTableScan(2, accumulate, 0, new int[] {0});
    ResultSetDescriptor rootDescriptor = TestPlans.descriptor(1);
    ResultCollector root =
        new ResultCollector(
            3,
            scan,
            true,
            List.of("v"),
            List.of(LogicalTypeId.INT64),
            List.of(new DataPos(0, 0)),
            new int[] {0},
            rootDescriptor);
    Pipeline child =
        new Pipeline(0, List.of(source, accumulate), List.of(), childDescriptor, List.of());
    Pipeline parent =
        new Pipeline(1, List.of(scan, root), List.of(child), rootDescriptor, List.of());
    return new PhysicalPlan(
        root, List.of(child, parent), List.of(source, accumulate, scan, root), List.of("v"));
  }

  private long execute(PhysicalPlan plan) {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    // One morsel per worker, so the root scan runs a scheduler job per row range.
    ExecutionOptions options = ExecutionOptions.withThreads(THREADS).withRowsPerWorker(1);
    try (TaskScheduler scheduler = TaskScheduler.create(THREADS)) {
      MemoryScope scope = MemoryScope.create("test-query", ScopeRole.QUERY);
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, TestPlans.context(governor, scope, options));
      } finally {
        scope.close();
      }
      try (table) {
        return table.rowCount();
      }
    }
  }

  @Test
  void workerTimingsBracketTheirPipelineTasks() throws IOException {
    Path dump = Files.createTempFile(scratch, "workers", ".jfr");
    long rows;
    try (Recording recording = new Recording()) {
      recording.enable("ladybug4j.TaskWorker");
      recording.enable("ladybug4j.PipelineTask");
      recording.start();
      rows = execute(twoPipelines());
      recording.stop();
      recording.dump(dump);
    }
    assertEquals(3000, rows);
    Map<Integer, Instant> taskStarts = new HashMap<>();
    List<RecordedEvent> workers = new ArrayList<>();
    for (RecordedEvent event : RecordingFile.readAllEvents(dump)) {
      switch (event.getEventType().getName()) {
        case "ladybug4j.PipelineTask" ->
            taskStarts.put(event.getInt("pipelineId"), event.getStartTime());
        case "ladybug4j.TaskWorker" -> workers.add(event);
        default -> {}
      }
    }
    assertEquals(2, taskStarts.size(), "one task event per pipeline");
    Map<Integer, Integer> perPipeline = new HashMap<>();
    for (RecordedEvent worker : workers) {
      perPipeline.merge(worker.getInt("pipelineId"), 1, Integer::sum);
    }
    assertEquals(THREADS, perPipeline.get(0), "the count-less source runs every thread");
    // The root scan's morsels are the child workers' row buffers, so a child worker that claimed
    // no batch leaves one range, and one worker, fewer.
    int root = perPipeline.getOrDefault(1, 0);
    assertTrue(root >= 1 && root <= THREADS, "root workers " + root);
    boolean anyQueued = false;
    for (RecordedEvent worker : workers) {
      int pipeline = worker.getInt("pipelineId");
      String label = "pipeline " + pipeline + " worker " + worker.getInt("workerIndex");
      long queued = worker.getLong("queuedNanos");
      long setup = worker.getLong("setupNanos");
      assertTrue(queued >= 0, label + " queue wait " + queued);
      assertTrue(setup >= 0, label + " setup " + setup);
      anyQueued |= queued > 0;
      Instant submitted = worker.getStartTime().minusNanos(queued);
      assertFalse(
          submitted.isBefore(taskStarts.get(pipeline)),
          label + " was submitted at " + submitted + ", before its task started");
    }
    assertTrue(anyQueued, "a submitted job never starts in the same nanosecond");
  }

  @Test
  void theTimingGatesAreOffWithoutARecording() {
    assertFalse(new TaskWorkerEvent().isEnabled(), "no recording enables the event here");
    assertEquals(TaskWorkerEvent.UNTIMED, TaskWorkerEvent.submissionTime(false));
    assertEquals(0, TaskWorkerEvent.queuedSince(TaskWorkerEvent.UNTIMED, 123));
    MorselTracker untimed =
        new MorselTracker(false, false, 7, 0, 0, List.of(), new OperatorProfile(1));
    untimed.morselClaimed(0, 0, 1, null);
    assertEquals(-1, untimed.firstClaimNanos(-1), "an untimed tracker reads no clock");
    MorselTracker timed =
        new MorselTracker(false, true, 7, 0, 0, List.of(), new OperatorProfile(1));
    assertEquals(-1, timed.firstClaimNanos(-1), "no claim yet");
    timed.morselClaimed(0, 0, 1, null);
    long first = timed.firstClaimNanos(-1);
    timed.morselClaimed(0, 1, 2, null);
    assertEquals(first, timed.firstClaimNanos(-1), "only the first claim ends the setup");
  }
}
