package io.github.semyonsinchenko.ladybug4j.main;

import jdk.jfr.Category;
import jdk.jfr.DataAmount;
import jdk.jfr.Description;
import jdk.jfr.Enabled;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;

/**
 * One execution of a prepared statement, failed ones included, from {@link Connection#execute} to
 * the end of production. Copied bytes come from the execution's {@code MemoryMetrics} snapshot,
 * read once at the end. Disabled unless a recording enables it; the calling thread's CPU clock and
 * the result-wait clock are read only while it is enabled.
 */
@Name("ladybug4j.Query")
@Label("Query")
@Category({"Ladybug4j", "Main"})
@Description("One execution of a prepared statement")
@StackTrace(false)
@Enabled(false)
final class QueryEvent extends jdk.jfr.Event {

  @Label("Execution ID")
  long executionId;

  @Label("Statement ID")
  long statementId;

  @Label("Workers")
  @Description("The largest worker count of any pipeline")
  int workers;

  @Label("Pipelines")
  int pipelines;

  @Label("Rows")
  long rows;

  @Label("Memory High Water")
  @DataAmount
  long memoryHighWaterBytes;

  @Label("Arenas Created")
  @Description("Segment scopes the execution's memory owners and leases opened")
  long arenasCreated;

  @Label("Copied DECODE")
  @DataAmount
  long copiedDecodeBytes;

  @Label("Copied COMPACT")
  @DataAmount
  long copiedCompactBytes;

  @Label("Copied INTEROP")
  @DataAmount
  long copiedInteropBytes;

  @Label("Copied SPILL")
  @DataAmount
  long copiedSpillBytes;

  @Label("Copied GROW")
  @DataAmount
  long copiedGrowBytes;

  @Label("Copied RESULT")
  @DataAmount
  long copiedResultBytes;

  @Label("Caller CPU")
  @Description("CPU time of the thread that called execute, up to the end of production")
  @Timespan
  long callerCpuNanos;

  @Label("Result Wait")
  @Description("Time the consuming thread waited for result batches, up to the end of production")
  @Timespan
  long resultWaitNanos;

  @Label("Failed")
  boolean failed;
}
