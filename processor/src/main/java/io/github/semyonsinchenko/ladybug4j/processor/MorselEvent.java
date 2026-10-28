package io.github.semyonsinchenko.ladybug4j.processor;

import jdk.jfr.Category;
import jdk.jfr.DataAmount;
import jdk.jfr.Description;
import jdk.jfr.Enabled;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * One morsel a source claimed, from the claim to the next claim or the source's exhaustion, with
 * the worker-local counter deltas of that span. Disabled unless a recording enables it.
 */
@Name("ladybug4j.Morsel")
@Label("Morsel")
@Category({"Ladybug4j", "Processor"})
@Description("One claimed morsel and the work its batches caused in the pipeline")
@StackTrace(false)
@Enabled(false)
final class MorselEvent extends jdk.jfr.Event {

  @Label("Execution ID")
  long executionId;

  @Label("Pipeline ID")
  int pipelineId;

  @Label("Worker Index")
  int workerIndex;

  @Label("Source Operator ID")
  int sourceOperatorId;

  @Label("Source Operator Type")
  String sourceOperatorType;

  @Label("Range Start")
  long rangeStart;

  @Label("Range End")
  long rangeEnd;

  @Label("Source Rows")
  long sourceRows;

  @Label("Sink Rows")
  @Description("Rows reaching the sink: the output rows of the operator feeding it")
  long sinkRows;

  @Label("Bytes Decoded")
  @Description("Page bytes the source's storage scan read and decoded")
  @DataAmount
  long bytesDecoded;

  @Label("Bytes Decompressed")
  @DataAmount
  long bytesDecompressed;

  @Label("Pages Pinned")
  long pagesPinned;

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
}
