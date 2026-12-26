package io.github.semyonsinchenko.ladybug4j.processor;

import jdk.jfr.Category;
import jdk.jfr.DataAmount;
import jdk.jfr.Description;
import jdk.jfr.Enabled;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;

/**
 * One worker's share of a pipeline task, or one run segment of a streamed root worker. Disabled
 * unless a recording enables it; the submission time behind {@link #queuedNanos} is taken only
 * while it is enabled.
 */
@Name("ladybug4j.TaskWorker")
@Label("Task Worker")
@Category({"Ladybug4j", "Processor"})
@Description("One worker run of a pipeline task")
@StackTrace(false)
@Enabled(false)
final class TaskWorkerEvent extends jdk.jfr.Event {

  @Label("Execution ID")
  long executionId;

  @Label("Pipeline ID")
  int pipelineId;

  @Label("Worker Index")
  int workerIndex;

  @Label("Morsels")
  long morsels;

  @Label("Allocated")
  @Description("Heap bytes the worker thread allocated during the run")
  @DataAmount
  long allocatedBytes;

  @Label("Queued")
  @Description("Time the job waited between its submission to the scheduler and its start")
  @Timespan
  long queuedNanos;

  @Label("Setup")
  @Description(
      "Time from the start to the first morsel claim, or to the end when none was claimed; zero"
          + " for a resumed segment of a streamed worker")
  @Timespan
  long setupNanos;
}
