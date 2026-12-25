package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code graph} contract catalog: exactly one support entry for every public contract type of
 * this module.
 */
public final class GraphContracts {

  /** Path semantics at enumeration. */
  public static final SupportEntry PATH_SEMANTIC =
      implemented(
          "graph",
          "PathSemantic",
          "LBJ-graph-path-semantic",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "used by variable-length patterns");

  /** Path enumeration over recorded parents. */
  public static final SupportEntry PATH_ENUMERATOR =
      implemented(
          "graph",
          "PathEnumerator",
          "LBJ-graph-path-enumerator",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "used by variable-length patterns, and by SHORTEST and ALL SHORTEST over first-visit"
              + " parent records, one path per destination for SHORTEST");

  /** WeightedShortestSearch: the search of WSHORTEST and ALL WSHORTEST patterns. */
  public static final SupportEntry WEIGHTED_SHORTEST_SEARCH =
      implemented(
          "graph",
          "WeightedShortestSearch",
          "LBJ-graph-weighted-shortest-search",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "the lowest total weight over every path of at most the upper bound's hops, one source"
              + " at a time, by per-level relaxation with dominated states dropped; integer and"
              + " floating weights read as DOUBLE, a negative or null weight failing with native's"
              + " runtime text; one path per destination, or every tied simple path");

  /**
   * BidirectionalShortestSearch: SHORTEST and ALL SHORTEST between one source and one bound
   * destination.
   */
  public static final SupportEntry BIDIRECTIONAL_SHORTEST_SEARCH =
      implemented(
          "graph",
          "BidirectionalShortestSearch",
          "LBJ-graph-bidirectional-shortest-search",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "a first-visit search from the source and from its one bound destination, expanding the"
              + " smaller frontier each level and ending at the first level the two sides meet; one"
              + " path for SHORTEST or every tied path for ALL SHORTEST");

  /** RecursiveGraph runtime contract. */
  public static final SupportEntry RECURSIVE_GRAPH =
      implemented(
          "graph",
          "RecursiveGraph",
          "LBJ-graph-recursive-graph",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "used by the variable-length patterns of MATCH");

  /** RecursiveRun runtime contract. */
  public static final SupportEntry RECURSIVE_RUN =
      implemented(
          "graph",
          "RecursiveRun",
          "LBJ-graph-recursive-run",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "used by the variable-length patterns of MATCH");

  /** Activation runtime contract. */
  public static final SupportEntry ACTIVATION =
      implemented(
          "graph",
          "Activation",
          "LBJ-graph-activation",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "used by the variable-length patterns of MATCH");

  /** SlotSource runtime contract. */
  public static final SupportEntry SLOT_SOURCE =
      implemented(
          "graph",
          "SlotSource",
          "LBJ-graph-slot-source",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "used by the variable-length patterns of MATCH");

  /** SlotCombine runtime contract. */
  public static final SupportEntry SLOT_COMBINE =
      implemented(
          "graph",
          "SlotCombine",
          "LBJ-graph-slot-combine",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "used by the variable-length patterns of MATCH");

  /** LevelExecutor runtime contract. */
  public static final SupportEntry LEVEL_EXECUTOR =
      implemented(
          "graph",
          "LevelExecutor",
          "LBJ-graph-level-executor",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "used by the variable-length patterns of MATCH");

  /** LevelJob runtime contract. */
  public static final SupportEntry LEVEL_JOB =
      implemented(
          "graph",
          "LevelJob",
          "LBJ-graph-level-job",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "used by the variable-length patterns of MATCH");

  /** IterationControl runtime contract. */
  public static final SupportEntry ITERATION_CONTROL =
      implemented(
          "graph",
          "IterationControl",
          "LBJ-graph-iteration-control",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "used by the variable-length patterns of MATCH");

  /** EdgeStep runtime contract. */
  public static final SupportEntry EDGE_STEP =
      implemented(
          "graph",
          "EdgeStep",
          "LBJ-graph-edge-step",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "used by the variable-length patterns of MATCH");

  /** Edge step factory contract. */
  public static final SupportEntry EDGE_STEP_FACTORY =
      implemented(
          "graph",
          "EdgeStepFactory",
          "LBJ-graph-edge-step-factory",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "used by variable-length patterns");

  /** LevelSink runtime contract. */
  public static final SupportEntry LEVEL_SINK =
      implemented(
          "graph",
          "LevelSink",
          "LBJ-graph-level-sink",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "used by the variable-length patterns of MATCH");

  /** FrontierView runtime contract. */
  public static final SupportEntry FRONTIER_VIEW =
      implemented(
          "graph",
          "FrontierView",
          "LBJ-graph-frontier-view",
          Set.of(StateOwnership.BATCH_LOCAL),
          "used by the variable-length patterns of MATCH");

  /** FrontierRuntime runtime contract. */
  public static final SupportEntry FRONTIER_RUNTIME =
      implemented(
          "graph",
          "FrontierRuntime",
          "LBJ-graph-frontier-runtime",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "used by the variable-length patterns of MATCH");

  /** TimeRespectingSearch runtime contract. */
  public static final SupportEntry TIME_RESPECTING_SEARCH =
      implemented(
          "graph",
          "TimeRespectingSearch",
          "LBJ-graph-time-respecting-search",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "used by the time-respecting variable-length patterns of MATCH: walks whose consecutive"
              + " relationship values keep an order, a gap or a window, searched over batches of"
              + " sources, once per distinct endpoint or source with dominated states dropped where"
              + " the consumers allow it, and, when the opt-in optimizer rule"
              + " TimeRespectingOrderedSteps marks the extend, through the temporal adjacency where"
              + " it narrows the steps");

  /** Checked walk-count diagnostic. */
  public static final SupportEntry MULTIPLICITY_OVERFLOW =
      implemented(
          "graph",
          "MultiplicityOverflow",
          "LBJ-graph-multiplicity-overflow",
          Set.of(),
          "checked signed 64-bit recursive multiplicity");

  private GraphContracts() {}

  /** Every {@code graph} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        PATH_SEMANTIC,
        PATH_ENUMERATOR,
        RECURSIVE_GRAPH,
        RECURSIVE_RUN,
        ACTIVATION,
        SLOT_SOURCE,
        SLOT_COMBINE,
        LEVEL_EXECUTOR,
        LEVEL_JOB,
        ITERATION_CONTROL,
        EDGE_STEP,
        EDGE_STEP_FACTORY,
        LEVEL_SINK,
        FRONTIER_VIEW,
        FRONTIER_RUNTIME,
        TIME_RESPECTING_SEARCH,
        WEIGHTED_SHORTEST_SEARCH,
        BIDIRECTIONAL_SHORTEST_SEARCH,
        MULTIPLICITY_OVERFLOW);
  }
}
