package io.github.semyonsinchenko.ladybug4j.processor.accumulate;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.spill.QueryMemoryPlan;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillableConsumer;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillableRun;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTableRun;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The spill state of one operator in one execution: its memory plan, the consumers its workers
 * registered, a label for its spill files, and the counters of its profile. Created with the
 * operator's shared state when the execution spills; {@link #dropAll} drops every run of every
 * consumer before the state that holds their chunks closes.
 *
 * <p>Threading: consumers register from worker threads; runs are spilled by any thread; the
 * counters are atomic.
 */
public final class OperatorSpill {

  private final QueryMemoryPlan plan;
  private final int operatorId;
  private final String label;
  private final MemoryMetrics metrics;
  private final List<SpillableConsumer> consumers = new CopyOnWriteArrayList<>();
  // The consumers whose runs moved to the archive, kept for the profile's counters.
  private final List<SpillableConsumer> retired = new CopyOnWriteArrayList<>();
  private ArchiveConsumer archive;
  // Runs no consumer holds, such as merge-pass outputs; dropped with the rest.
  private final List<SpillableRun> passRuns = new CopyOnWriteArrayList<>();
  private final AtomicLong readBackBytes = new AtomicLong();
  private final AtomicLong mergePasses = new AtomicLong();
  private boolean profiled;

  public OperatorSpill(QueryMemoryPlan plan, int operatorId, String label, MemoryMetrics metrics) {
    this.plan = plan;
    this.operatorId = operatorId;
    this.label = label;
    this.metrics = metrics;
  }

  /** The spill state of {@code operatorId}, or {@code null} when {@code context} spills nothing. */
  public static OperatorSpill of(ExecutionContext context, int operatorId, String label) {
    QueryMemoryPlan plan = context.memoryPlan();
    return plan != null && plan.spilling()
        ? new OperatorSpill(plan, operatorId, label, context.governor().metrics())
        : null;
  }

  public QueryMemoryPlan plan() {
    return plan;
  }

  public int operatorId() {
    return operatorId;
  }

  public MemoryMetrics metrics() {
    return metrics;
  }

  /** A file label for worker {@code worker} and table {@code table} of this operator. */
  public String label(int worker, int table) {
    return label + operatorId + "-w" + worker + "-t" + table;
  }

  /** Registers {@code consumer}, owned by the calling worker, with the plan. */
  public void register(SpillableConsumer consumer) {
    plan.register(consumer);
    consumers.add(consumer);
  }

  /** The registered consumers; a snapshot. */
  public List<SpillableConsumer> consumers() {
    return List.copyOf(consumers);
  }

  /** The sum of the consumers' grants, or {@link Long#MAX_VALUE} when one is unlimited. */
  public long grants() {
    long total = 0;
    for (SpillableConsumer consumer : consumers) {
      long grant = consumer.grant();
      if (grant == Long.MAX_VALUE || total + grant < total) {
        return Long.MAX_VALUE;
      }
      total += grant;
    }
    return total;
  }

  /**
   * Moves the runs of every consumer to the operator's archive consumer and finishes them with the
   * plan, after every worker of a pass finished its sink; their counters stay in the profile.
   */
  public synchronized void archiveFinished() {
    if (archive == null) {
      ArchiveConsumer created = new ArchiveConsumer(label + " #" + operatorId + " archive");
      plan.register(created);
      created.ownedBy(null);
      consumers.add(created);
      archive = created;
    }
    for (SpillableConsumer consumer : consumers) {
      if (consumer == archive) {
        continue;
      }
      for (SpillableRun run : consumer.runs()) {
        consumer.removeRun(run);
        archive.addRun(run);
      }
      archive.adopt(consumer);
      plan.finish(consumer);
      consumers.remove(consumer);
      retired.add(consumer);
    }
  }

  /**
   * Finishes every consumer with the plan, keeping its runs and counters: a reader that holds the
   * runs now leaves the planner's room to the next pipeline's consumers.
   */
  public void retire() {
    for (SpillableConsumer consumer : consumers) {
      plan.finish(consumer);
    }
  }

  /** Keeps {@code run}, written by a merge pass, until it is dropped here or by its reader. */
  public void addPassRun(SpillableRun run) {
    passRuns.add(run);
  }

  /** Drops a merge-pass run its reader finished. */
  public void dropPassRun(SpillableRun run) {
    run.drop();
    passRuns.remove(run);
  }

  public void addReadBack(long bytes) {
    readBackBytes.addAndGet(bytes);
  }

  public void addMergePass() {
    mergePasses.incrementAndGet();
  }

  /**
   * Commits {@code event}, begun when the run's spill started, or null without {@code jdk.jfr}; the
   * consumers count the run.
   */
  public void recordSpill(SpillRunEvent event, long bytes, long rows, boolean stolen) {
    if (event != null && event.shouldCommit()) {
      event.operatorId = operatorId;
      event.bytes = bytes;
      event.rows = rows;
      event.stolen = stolen;
      event.commit();
    }
  }

  /**
   * Drops every run of {@code consumer}, waiting for a spill in progress, and finishes it with the
   * plan; returns a failure, attached to {@code failure}.
   */
  public RuntimeException drop(SpillableConsumer consumer, RuntimeException failure) {
    for (SpillableRun run : consumer.runs()) {
      try {
        if (run instanceof HashTableRun tableRun) {
          tableRun.releaseRestored();
        } else if (run instanceof AccumulateRun accumulateRun) {
          RuntimeException copyFailure = accumulateRun.releaseCopy(null);
          if (copyFailure != null) {
            failure = Cleanup.attach(failure, copyFailure);
          }
        }
        run.drop();
        consumer.removeRun(run);
      } catch (RuntimeException e) {
        failure = Cleanup.attach(failure, e);
      }
    }
    plan.finish(consumer);
    return failure;
  }

  /**
   * Drops every run of every consumer and finishes them, then adds the spill counters to {@code
   * profile} once; idempotent.
   */
  public RuntimeException dropAll(QueryProfile profile, RuntimeException failure) {
    for (SpillableConsumer consumer : consumers) {
      failure = drop(consumer, failure);
    }
    for (SpillableRun run : passRuns) {
      try {
        run.drop();
      } catch (RuntimeException e) {
        failure = Cleanup.attach(failure, e);
      }
    }
    passRuns.clear();
    synchronized (this) {
      if (!profiled) {
        profiled = true;
        long spilledBytes = 0;
        long spilledRuns = 0;
        long stolenRuns = 0;
        for (SpillableConsumer consumer : consumers) {
          spilledBytes += consumer.spilledBytes();
          spilledRuns += consumer.spilledRuns();
          stolenRuns += consumer.stolenRuns();
        }
        for (SpillableConsumer consumer : retired) {
          spilledBytes += consumer.spilledBytes();
          spilledRuns += consumer.spilledRuns();
          stolenRuns += consumer.stolenRuns();
        }
        profile.add(QueryProfile.Metric.SPILLED_BYTES, operatorId, spilledBytes);
        profile.add(QueryProfile.Metric.SPILLED_RUNS, operatorId, spilledRuns);
        profile.add(QueryProfile.Metric.STOLEN_RUNS, operatorId, stolenRuns);
        profile.add(QueryProfile.Metric.SPILL_READ_BACK_BYTES, operatorId, readBackBytes.get());
        profile.add(QueryProfile.Metric.SPILL_MERGE_PASSES, operatorId, mergePasses.get());
      }
    }
    return failure;
  }
}
