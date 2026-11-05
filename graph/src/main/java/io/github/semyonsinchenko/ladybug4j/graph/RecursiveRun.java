package io.github.semyonsinchenko.ladybug4j.graph;

import java.util.List;
import java.util.Objects;

/**
 * Immutable per-execution policy ({@code IMMUTABLE_PLAN}); owns no buffers. State slots are fixed
 * for a runtime's lifetime.
 */
public record RecursiveRun(
    Activation activation,
    boolean trackMultiplicity,
    List<StateSlot> stateSlots,
    int maxLevel,
    int sparseThreshold) {
  public RecursiveRun {
    Objects.requireNonNull(activation, "activation");
    stateSlots = List.copyOf(stateSlots);
    if (stateSlots.size() > 4) throw new IllegalArgumentException("stateSlots: at most 4");
    if (maxLevel < 0 || maxLevel == Integer.MAX_VALUE)
      throw new IllegalArgumentException("maxLevel");
    if (sparseThreshold < 0) throw new IllegalArgumentException("sparseThreshold");
  }

  /** Uses the native sparse-frontier threshold. */
  public RecursiveRun(
      Activation activation, boolean trackMultiplicity, List<StateSlot> stateSlots, int maxLevel) {
    this(
        activation,
        trackMultiplicity,
        stateSlots,
        maxLevel,
        FrontierRuntime.DEFAULT_SPARSE_THRESHOLD);
  }

  /**
   * A carried value, or a projected neighbour column index containing a nullable INT64 edge value.
   */
  public record StateSlot(SlotSource source, SlotCombine combine, int edgeColumn) {
    public StateSlot {
      Objects.requireNonNull(source, "source");
      Objects.requireNonNull(combine, "combine");
      if (source == SlotSource.EDGE_COLUMN && edgeColumn < 1)
        throw new IllegalArgumentException("edgeColumn");
    }
  }
}
