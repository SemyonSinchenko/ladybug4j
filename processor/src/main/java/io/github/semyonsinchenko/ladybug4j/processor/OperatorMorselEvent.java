package io.github.semyonsinchenko.ladybug4j.processor;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Enabled;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;

/**
 * One operator's counters over one morsel; one event per morsel and pipeline operator, because JFR
 * events have scalar fields only. Disabled unless a recording enables it.
 */
@Name("ladybug4j.OperatorMorsel")
@Label("Operator Morsel")
@Category({"Ladybug4j", "Processor"})
@Description("One operator's rows and time over one morsel")
@StackTrace(false)
@Enabled(false)
final class OperatorMorselEvent extends jdk.jfr.Event {

  @Label("Execution ID")
  long executionId;

  @Label("Pipeline ID")
  int pipelineId;

  @Label("Worker Index")
  int workerIndex;

  @Label("Operator ID")
  int operatorId;

  @Label("Operator Type")
  String operatorType;

  @Label("Rows In")
  @Description("Output rows of the operator's pipeline input; zero for the source")
  long rowsIn;

  @Label("Rows Out")
  long rowsOut;

  @Label("Time")
  @Description("Wall time inside the operator's getNextTuple, its inputs included")
  @Timespan(Timespan.NANOSECONDS)
  long timeNanos;
}
