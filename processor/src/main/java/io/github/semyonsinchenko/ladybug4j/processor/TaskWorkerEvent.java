package io.github.semyonsinchenko.ladybug4j.processor;

import jdk.jfr.Category;
import jdk.jfr.DataAmount;
import jdk.jfr.Description;
import jdk.jfr.Enabled;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/** One worker's share of a pipeline task. Disabled unless a recording enables it. */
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
}
