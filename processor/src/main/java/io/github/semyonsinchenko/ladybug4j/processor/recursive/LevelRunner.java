package io.github.semyonsinchenko.ladybug4j.processor.recursive;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.graph.FrontierRuntime;
import io.github.semyonsinchenko.ladybug4j.graph.FrontierView;
import io.github.semyonsinchenko.ladybug4j.graph.IterationControl;
import io.github.semyonsinchenko.ladybug4j.graph.LevelExecutor;
import io.github.semyonsinchenko.ladybug4j.graph.LevelJob;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionTimeoutException;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorProfile;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.join.BoundedJobJoin;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/** Coordinator-only dispatch; jobs never wait for siblings or another scheduler job. */
public final class LevelRunner implements LevelExecutor, AutoCloseable {
  private static final int IDLE = 0, RUNNING = 1, DONE = 2, ABANDONED = 3;
  private final ExecutionContext execution;
  private final Pipeline pipeline;
  private final TaskScheduler scheduler;
  private final Slot[] slots;
  private final BoundedJobJoin join;
  private final IterationControl dispatchedControl;
  private boolean closed;
  private Runnable beforeAbandon;
  private Runnable afterJobDone;
  private static final java.lang.management.ThreadMXBean THREADS =
      java.lang.management.ManagementFactory.getThreadMXBean();
  private long cpuNanos;

  public LevelRunner(
      PhysicalPlan plan, Pipeline pipeline, ExecutionContext execution, TaskScheduler scheduler) {
    if (scheduler.isWorkerThread(Thread.currentThread()))
      throw new IllegalStateException(
          "iterative operator " + pipeline.sink().id() + " must be driven by a coordinator");
    this.execution = execution;
    this.pipeline = pipeline;
    this.scheduler = scheduler;
    this.join = new BoundedJobJoin(execution, pipeline);
    slots = new Slot[pipeline.workerCount(execution.options())];
    try {
      for (int i = 0; i < slots.length; i++) slots[i] = new Slot(plan.operatorCount(), i);
    } catch (RuntimeException | Error failure) {
      for (Slot slot : slots) if (slot != null) slot.close();
      throw failure;
    }
    dispatchedControl =
        new IterationControl() {
          @Override
          public boolean stopRequested() {
            return slots[0].control.stopRequested();
          }

          @Override
          public IterationControl forSlot(int slot) {
            return slots[slot].control;
          }
        };
  }

  @Override
  public int slots() {
    return slots.length;
  }

  public WorkerContext worker(int index) {
    return slots[index].worker;
  }

  /** Uses the executing job's slot; inline coordinator work belongs to slot zero. */
  public IterationControl control() {
    return dispatchedControl;
  }

  public IterationControl control(int index) {
    return slots[index].control;
  }

  public ExecutionContext execution() {
    return execution;
  }

  public long cpuNanos() {
    return cpuNanos;
  }

  public void own(int index, AutoCloseable resource) {
    slots[index].resources.add(resource);
  }

  public void beforeAbandon(Runnable seam) {
    beforeAbandon = seam;
  }

  public void afterJobDone(Runnable seam) {
    afterJobDone = seam;
  }

  @Override
  public void run(int jobs, LevelJob job) {
    if (closed) throw new IllegalStateException("level runner closed");
    if (scheduler.isWorkerThread(Thread.currentThread()))
      throw new IllegalStateException("level driver is a scheduler worker");
    if (jobs < 1 || jobs > slots.length) throw new IllegalArgumentException("jobs");
    for (int i = 0; i < jobs; i++) {
      Slot slot = slots[i];
      slot.state.set(RUNNING);
      slot.job = job;
      try {
        slot.future = scheduler.submit(slot::execute);
      } catch (RejectedExecutionException rejected) {
        slot.state.set(IDLE);
        execution.recordFailure(
            QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, pipeline.id()));
        jobs = i;
        break;
      }
    }
    ExecutionTimeoutException timeout = null;
    for (int i = 0; i < jobs; i++) {
      Slot slot = slots[i];
      try {
        join.await(slot.future);
        // A cancelled queued future may never have run: no worker owns its scope.
        if (slot.state.get() == DONE || slot.future.isCancelled()) {
          slot.state.set(IDLE);
          merge(slot);
        }
      } catch (ExecutionTimeoutException stuck) {
        timeout = stuck;
        if (beforeAbandon != null) beforeAbandon.run();
        for (int j = i; j < jobs; j++) {
          Slot abandoned = slots[j];
          abandoned.future.cancel(false);
          if (!abandoned.state.compareAndSet(RUNNING, ABANDONED)) {
            // DONE won the race: its writes happen-before this CAS read.
            abandoned.close();
          }
        }
        break;
      }
    }
    if (timeout != null) {
      throw timeout;
    }
    if (execution.firstError() != null) throw execution.firstError();
  }

  private void merge(Slot slot) {
    long[] counts = slot.worker.profile().counters();
    execution.profile().merge(slot.worker.profile());
    java.util.Arrays.fill(counts, 0);
    cpuNanos += slot.cpu;
    slot.cpu = 0;
  }

  /** Copies cumulative runtime counters once, after the sink has finished its source runs. */
  public void record(FrontierRuntime runtime) {
    int id = pipeline.sink().id();
    QueryProfile p = execution.profile();
    p.add(QueryProfile.Metric.RECURSIVE_SOURCE_RUNS, id, runtime.sourceRuns());
    p.add(QueryProfile.Metric.RECURSIVE_LEVELS, id, runtime.levels());
    p.add(QueryProfile.Metric.FRONTIER_ENTRIES, id, runtime.frontierEntries());
    p.add(QueryProfile.Metric.RECURSIVE_EDGES_SCANNED, id, runtime.edgesScanned());
    p.add(QueryProfile.Metric.EDGE_STEP_ROWS_IN, id, runtime.edgeStepRowsIn());
    p.add(QueryProfile.Metric.EDGE_STEP_ROWS_OUT, id, runtime.edgeStepRowsOut());
    p.add(QueryProfile.Metric.EDGE_STEP_CALLS, id, runtime.edgeStepCalls());
    p.add(QueryProfile.Metric.FRONTIER_DENSE_SWITCHES, id, runtime.denseSwitches());
    p.add(QueryProfile.Metric.LEVELS_INLINE, id, runtime.inlineLevels());
    p.add(QueryProfile.Metric.LEVELS_DISPATCHED, id, runtime.dispatchedLevels());
    p.add(QueryProfile.Metric.RECURSIVE_PARENT_RECORDS, id, runtime.parentRecords());
  }

  /** Copies a bidirectional shortest search's counters once, after its last source run. */
  public void record(io.github.semyonsinchenko.ladybug4j.graph.BidirectionalShortestSearch search) {
    int id = pipeline.sink().id();
    QueryProfile p = execution.profile();
    p.add(QueryProfile.Metric.RECURSIVE_SOURCE_RUNS, id, search.sourceRuns());
    p.add(QueryProfile.Metric.RECURSIVE_LEVELS, id, search.levels());
    p.add(QueryProfile.Metric.FRONTIER_ENTRIES, id, search.frontierEntries());
    p.add(QueryProfile.Metric.RECURSIVE_EDGES_SCANNED, id, search.edgesScanned());
    p.add(QueryProfile.Metric.EDGE_STEP_ROWS_IN, id, search.edgeStepRowsIn());
    p.add(QueryProfile.Metric.EDGE_STEP_ROWS_OUT, id, search.edgeStepRowsOut());
    p.add(QueryProfile.Metric.EDGE_STEP_CALLS, id, search.edgeStepCalls());
    p.add(QueryProfile.Metric.LEVELS_INLINE, id, search.levels());
    p.add(QueryProfile.Metric.RECURSIVE_PARENT_RECORDS, id, search.parentRecords());
  }

  /** Copies the sink's path counters once, after its source runs and enumerations ended. */
  void recordPaths(long enumerated, long emitted) {
    int id = pipeline.sink().id();
    QueryProfile p = execution.profile();
    p.add(QueryProfile.Metric.RECURSIVE_PATHS_ENUMERATED, id, enumerated);
    p.add(QueryProfile.Metric.RECURSIVE_PATHS_EMITTED, id, emitted);
  }

  public void level(int level, FrontierView view) {
    level(level, view.size());
  }

  /** Emits the level event of one complete level with {@code entries} frontier entries. */
  public void level(int level, long entries) {
    if (!PlatformSupport.JFR) {
      return;
    }
    RecursiveLevelEvent event = new RecursiveLevelEvent();
    if (event.isEnabled()) {
      event.executionId = execution.executionId();
      event.pipelineId = pipeline.id();
      event.operatorId = pipeline.sink().id();
      event.level = level;
      event.entries = entries;
      event.commit();
    }
  }

  /** Copies a time-respecting search's counters once, after its last source run. */
  public void record(io.github.semyonsinchenko.ladybug4j.graph.TimeRespectingSearch search) {
    int id = pipeline.sink().id();
    QueryProfile p = execution.profile();
    p.add(QueryProfile.Metric.RECURSIVE_SOURCE_RUNS, id, search.sourceRuns());
    p.add(QueryProfile.Metric.RECURSIVE_LEVELS, id, search.levels());
    p.add(QueryProfile.Metric.FRONTIER_ENTRIES, id, search.frontierEntries());
    p.add(QueryProfile.Metric.RECURSIVE_EDGES_SCANNED, id, search.edgesScanned());
    p.add(QueryProfile.Metric.EDGE_STEP_ROWS_IN, id, search.edgeStepRowsIn());
    p.add(QueryProfile.Metric.EDGE_STEP_ROWS_OUT, id, search.edgeStepRowsOut());
    p.add(QueryProfile.Metric.EDGE_STEP_CALLS, id, search.edgeStepCalls());
    p.add(QueryProfile.Metric.LEVELS_INLINE, id, search.levels());
    p.add(QueryProfile.Metric.TIME_RESPECTING_MERGED_ENTRIES, id, search.mergedEntries());
    p.add(QueryProfile.Metric.TIME_RESPECTING_REJECTED_STEPS, id, search.rejectedSteps());
    p.add(QueryProfile.Metric.TIME_RESPECTING_SOURCE_BATCHES, id, search.sourceBatches());
    p.add(QueryProfile.Metric.TIME_RESPECTING_BATCH_SPLITS, id, search.batchSplits());
    p.add(
        QueryProfile.Metric.TIME_RESPECTING_SOURCES_COMPLETED_EARLY,
        id,
        search.sourcesCompletedEarly());
    p.add(QueryProfile.Metric.TIME_RESPECTING_DOMINATED_ENTRIES, id, search.dominatedEntries());
  }

  @Override
  public void close() {
    if (closed) return;
    closed = true;
    for (Slot slot : slots) {
      int state = slot.state.get();
      if (state == IDLE || state == DONE) {
        merge(slot);
        slot.close();
      }
    }
    join.close();
  }

  private final class Slot {
    final AtomicInteger state = new AtomicInteger(IDLE);
    final java.util.ArrayList<AutoCloseable> resources = new java.util.ArrayList<>();
    final WorkerContext worker;
    final IterationControl control;
    Future<?> future;
    LevelJob job;
    long cpu;
    boolean released;

    Slot(int operators, int index) {
      MemoryScope scope =
          execution.queryScope().createChild("level-slot-" + index, ScopeRole.WORKER);
      worker =
          new WorkerContext(
              execution, pipeline, index, scope, null, List.of(), new OperatorProfile(operators));
      control =
          () -> {
            if (!execution.isCancelled() && execution.remainingNanos() <= 0) {
              execution.recordFailure(
                  new ExecutionTimeoutException(
                      "the query deadline", execution.options().queryTimeout(), pipeline.id()));
            }
            worker.checkCancelled(pipeline.sink().id());
            return worker.completedAt(0);
          };
    }

    Void execute() {
      long start = THREADS.getCurrentThreadCpuTime();
      try {
        if (!control.stopRequested()) job.run(worker.workerIndex());
      } catch (QueryExecutionException failure) {
        execution.recordFailure(failure);
      } catch (RuntimeException | Error failure) {
        execution.recordFailure(
            QueryExecutionException.failed(failure, pipeline.sink().id(), pipeline.id()));
      } finally {
        cpu += THREADS.getCurrentThreadCpuTime() - start;
        if (!state.compareAndSet(RUNNING, DONE)) close();
        if (afterJobDone != null) afterJobDone.run();
      }
      return null;
    }

    void close() {
      if (released) return;
      released = true;
      RuntimeException failure = null;
      for (int i = resources.size() - 1; i >= 0; i--)
        failure = Cleanup.close(resources.get(i), failure);
      worker.scope().close();
      if (failure != null) throw failure;
    }
  }
}
