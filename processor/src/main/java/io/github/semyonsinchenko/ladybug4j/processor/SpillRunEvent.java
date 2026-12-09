package io.github.semyonsinchenko.ladybug4j.processor;

import jdk.jfr.Category;
import jdk.jfr.DataAmount;
import jdk.jfr.Description;
import jdk.jfr.Enabled;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * One run an operator's spillable state wrote to a spill file (change 138, design D8), from the
 * claim to the release of its memory. Disabled unless a recording enables it.
 */
@Name("ladybug4j.SpillRun")
@Label("Spill Run")
@Category({"Ladybug4j", "Processor"})
@Description("One sealed run of operator state written to a spill file")
@StackTrace(false)
@Enabled(false)
final class SpillRunEvent extends jdk.jfr.Event {

  @Label("Operator ID")
  int operatorId;

  @Label("Bytes")
  @Description("Memory bytes the run released")
  @DataAmount
  long bytes;

  @Label("Rows")
  long rows;

  @Label("Stolen")
  @Description("Whether a thread other than the run's owner wrote it, at a denied reservation")
  boolean stolen;
}
