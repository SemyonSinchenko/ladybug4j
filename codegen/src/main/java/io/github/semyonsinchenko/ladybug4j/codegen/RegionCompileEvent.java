package io.github.semyonsinchenko.ladybug4j.codegen;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Enabled;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;

/**
 * One region compilation request of a prepared statement: a stage cache lookup and, on a miss, the
 * render and compile work. Disabled unless a recording enables it.
 */
@Name("ladybug4j.RegionCompile")
@Label("Region Compile")
@Category({"Ladybug4j", "Codegen"})
@Description("One region compilation request: cache outcome and render and compile times")
@StackTrace(false)
@Enabled(false)
final class RegionCompileEvent extends jdk.jfr.Event {

  @Label("Pipeline ID")
  int pipelineId;

  @Label("First Operator ID")
  @Description("The region's first operator; identifies the region within its statement")
  int firstOperatorId;

  @Label("Cache Status")
  @Description("HIT, MISS, or TIMEOUT")
  String cacheStatus;

  @Label("Generated")
  @Description("Whether the region runs generated; otherwise it runs its scalar evaluators")
  boolean generated;

  @Label("Fallback Reason")
  String fallbackReason;

  @Label("Render Time")
  @Description("Bytecode emission of the stage class; zero on a cache hit")
  @Timespan(Timespan.NANOSECONDS)
  long renderNanos;

  @Label("Compile Time")
  @Description("Constant-pool check, hidden-class definition and audit; zero on a cache hit")
  @Timespan(Timespan.NANOSECONDS)
  long compileNanos;

  @Label("Class Size")
  @Description("The size of the generated class file in bytes; zero when none was emitted")
  int classBytes;

  @Label("Queue Wait")
  @Description("Time from the background request to the compile starting; zero when synchronous")
  @Timespan(Timespan.NANOSECONDS)
  long queueWaitNanos;
}
