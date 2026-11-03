package io.github.semyonsinchenko.ladybug4j.main;

import jdk.jfr.Category;
import jdk.jfr.DataAmount;
import jdk.jfr.Description;
import jdk.jfr.Enabled;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * One execution of a prepared statement, failed ones included. Copied bytes come from the
 * execution's {@code MemoryMetrics} snapshot, read once at the end. Disabled unless a recording
 * enables it.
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

  @Label("Failed")
  boolean failed;
}
