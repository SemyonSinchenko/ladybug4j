package io.github.semyonsinchenko.ladybug4j.processor;

import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;

/**
 * The decoded windows one worker's scan handed to one scan predicate stage during one execution
 * (change 135.16): how many calls, how many input and kept rows, and the calls by window size in
 * power-of-two buckets. Committed once per worker, scan and stage when the scan closes, and only
 * while the event is enabled; a disabled event costs one null check per call.
 *
 * <p>{@code histogram} lists {@code <low>:<calls>} for every non-empty bucket, where bucket {@code
 * <low>} counts windows of {@code [low, 2 * low)} rows ({@code 0:} counts empty windows).
 */
@Name("ladybug4j.ScanPredicateWindows")
@Label("Scan predicate windows")
final class ScanPredicateWindowsEvent extends Event {
  public long executionId;
  public int pipelineId;
  public int operatorId;
  public int stage;
  public boolean owned;
  public boolean generated;
  public long calls;
  public long rowsIn;
  public long rowsKept;
  public int minWindow;
  public int maxWindow;
  public String histogram;
}
