package io.github.semyonsinchenko.ladybug4j.processor.recursive;

import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;

@Name("ladybug4j.RecursiveLevel")
@Label("Recursive level")
final class RecursiveLevelEvent extends Event {
  public long executionId;
  public int pipelineId;
  public int operatorId;
  public int level;
  public long entries;
}
