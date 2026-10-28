package io.github.semyonsinchenko.ladybug4j.processor;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Enabled;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;

/** One {@link Task#run}: one pipeline of one execution. Disabled unless a recording enables it. */
@Name("ladybug4j.PipelineTask")
@Label("Pipeline Task")
@Category({"Ladybug4j", "Processor"})
@Description("One pipeline task: its workers and their summed CPU time")
@StackTrace(false)
@Enabled(false)
final class PipelineTaskEvent extends jdk.jfr.Event {

  @Label("Execution ID")
  long executionId;

  @Label("Pipeline ID")
  int pipelineId;

  @Label("Workers")
  int workers;

  @Label("CPU Time")
  @Description("CPU time summed over the task's workers")
  @Timespan(Timespan.NANOSECONDS)
  long cpuNanos;
}
