package io.github.semyonsinchenko.ladybug4j.optimizer.estimate;

import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;

/**
 * The immutable statistics snapshot one optimization reads: node-table cardinalities,
 * distinct-value counts per property, primary-key index availability, and relationship degree facts
 * per stored direction, keyed by catalog table ID. The snapshot is tagged with the database
 * snapshot it was collected for; {@link Optimizer} treats a snapshot with another tag like absent
 * statistics.
 *
 * <p>{@code relationshipPropertyRanges}: per relationship table ID and catalog property ID, the
 * value range of a relationship property column, the union of its column chunks' compression
 * minimums and maximums, since native persists no relationship column statistics. Only the scan
 * stage order reads them; logical estimates stay native's.
 *
 * <p>{@code degreeMoments}: per node table ID, the degree moments of its nodes over the stored
 * relationship directions bound to it that the statement binds, collected only when a rule that
 * reads them is enabled; empty otherwise.
 *
 * <p>{@code cycleCounts}: per {@link CycleShape#key}, the number of matches of that cycle over
 * whole tables, estimated from a bounded sample of its start nodes, for the cycles of the
 * statement's query graphs, collected only when a rule that reads them is enabled; empty otherwise.
 *
 * <p>{@code seedDegrees}: per pattern node's internal-ID unique name, the exact degrees of the few
 * nodes that equality conjuncts with literal values pin it to ({@link SeedDegrees}), collected only
 * when a rule that reads them is enabled; empty otherwise.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}); safe to share between threads.
 */
public record PlannerStatistics(
    long snapshotId,
    Map<Long, NodeTableStatistics> nodeTables,
    Map<Long, RelGroupStatistics> relGroups,
    Map<Long, Map<Integer, ValueRange>> relationshipPropertyRanges,
    Map<Long, DegreeMoments> degreeMoments,
    Map<String, Double> cycleCounts,
    Map<String, SeedDegrees> seedDegrees) {

  /** Whether a value came from native data or from a disclosed heuristic. */
  public enum StatisticsSource {
    NATIVE,
    HEURISTIC
  }

  /** Statistics without relationship property ranges. */
  public PlannerStatistics(
      long snapshotId,
      Map<Long, NodeTableStatistics> nodeTables,
      Map<Long, RelGroupStatistics> relGroups) {
    this(snapshotId, nodeTables, relGroups, Map.of(), Map.of(), Map.of());
  }

  /** Statistics without degree moments. */
  public PlannerStatistics(
      long snapshotId,
      Map<Long, NodeTableStatistics> nodeTables,
      Map<Long, RelGroupStatistics> relGroups,
      Map<Long, Map<Integer, ValueRange>> relationshipPropertyRanges) {
    this(snapshotId, nodeTables, relGroups, relationshipPropertyRanges, Map.of(), Map.of());
  }

  /** Statistics without sampled cycle counts. */
  public PlannerStatistics(
      long snapshotId,
      Map<Long, NodeTableStatistics> nodeTables,
      Map<Long, RelGroupStatistics> relGroups,
      Map<Long, Map<Integer, ValueRange>> relationshipPropertyRanges,
      Map<Long, DegreeMoments> degreeMoments) {
    this(snapshotId, nodeTables, relGroups, relationshipPropertyRanges, degreeMoments, Map.of());
  }

  /** Statistics without seed degrees. */
  public PlannerStatistics(
      long snapshotId,
      Map<Long, NodeTableStatistics> nodeTables,
      Map<Long, RelGroupStatistics> relGroups,
      Map<Long, Map<Integer, ValueRange>> relationshipPropertyRanges,
      Map<Long, DegreeMoments> degreeMoments,
      Map<String, Double> cycleCounts) {
    this(
        snapshotId,
        nodeTables,
        relGroups,
        relationshipPropertyRanges,
        degreeMoments,
        cycleCounts,
        Map.of());
  }

  /** These statistics with {@code moments} as their degree moments. */
  public PlannerStatistics withDegreeMoments(Map<Long, DegreeMoments> moments) {
    return new PlannerStatistics(
        snapshotId,
        nodeTables,
        relGroups,
        relationshipPropertyRanges,
        moments,
        cycleCounts,
        seedDegrees);
  }

  /** These statistics with {@code counts} as their sampled cycle counts. */
  public PlannerStatistics withCycleCounts(Map<String, Double> counts) {
    return new PlannerStatistics(
        snapshotId,
        nodeTables,
        relGroups,
        relationshipPropertyRanges,
        degreeMoments,
        counts,
        seedDegrees);
  }

  /** These statistics with {@code seeds} as their seed degrees. */
  public PlannerStatistics withSeedDegrees(Map<String, SeedDegrees> seeds) {
    return new PlannerStatistics(
        snapshotId,
        nodeTables,
        relGroups,
        relationshipPropertyRanges,
        degreeMoments,
        cycleCounts,
        seeds);
  }

  public PlannerStatistics {
    nodeTables = Collections.unmodifiableMap(new TreeMap<>(nodeTables));
    relGroups = Collections.unmodifiableMap(new TreeMap<>(relGroups));
    Map<Long, Map<Integer, ValueRange>> ranges = new TreeMap<>();
    for (Map.Entry<Long, Map<Integer, ValueRange>> entry : relationshipPropertyRanges.entrySet()) {
      ranges.put(entry.getKey(), Collections.unmodifiableMap(new TreeMap<>(entry.getValue())));
    }
    relationshipPropertyRanges = Collections.unmodifiableMap(ranges);
    degreeMoments = Collections.unmodifiableMap(new TreeMap<>(degreeMoments));
    cycleCounts = Collections.unmodifiableMap(new TreeMap<>(cycleCounts));
    seedDegrees = Collections.unmodifiableMap(new TreeMap<>(seedDegrees));
    for (Map.Entry<String, SeedDegrees> entry : seedDegrees.entrySet()) {
      if (!entry.getKey().equals(entry.getValue().nodeId())) {
        throw new IllegalArgumentException("seed degrees keyed by another node");
      }
    }
    for (double count : cycleCounts.values()) {
      if (!(count >= 0) || count == Double.POSITIVE_INFINITY) {
        throw new IllegalArgumentException("a cycle count is finite and not negative");
      }
    }
    for (Map.Entry<Long, DegreeMoments> entry : degreeMoments.entrySet()) {
      if (entry.getKey() != entry.getValue().nodeTableId()) {
        throw new IllegalArgumentException("degree moments keyed by another table ID");
      }
    }
    for (Map.Entry<Long, NodeTableStatistics> entry : nodeTables.entrySet()) {
      if (entry.getKey() != entry.getValue().tableId()) {
        throw new IllegalArgumentException("node statistics keyed by another table ID");
      }
    }
    for (Map.Entry<Long, RelGroupStatistics> entry : relGroups.entrySet()) {
      if (entry.getKey() != entry.getValue().groupId()) {
        throw new IllegalArgumentException("relationship statistics keyed by another group ID");
      }
    }
  }

  /**
   * Native {@code TableStats} of one node table.
   *
   * @param distinctValues per catalog property ID, the distinct-value count of that column
   * @param ranges per catalog property ID, the persisted native value range of that column; a
   *     property without an entry has none
   */
  public record NodeTableStatistics(
      long tableId,
      long cardinality,
      Map<Integer, DistinctValues> distinctValues,
      Map<Integer, ValueRange> ranges,
      PrimaryKeyIndex primaryKey,
      List<SecondaryIndex> secondaryIndexes,
      StatisticsSource source) {

    public NodeTableStatistics {
      if (cardinality < 0) {
        throw new IllegalArgumentException("negative cardinality of table " + tableId);
      }
      distinctValues = Collections.unmodifiableMap(new TreeMap<>(distinctValues));
      ranges = Collections.unmodifiableMap(new TreeMap<>(ranges));
      Objects.requireNonNull(primaryKey, "primaryKey");
      secondaryIndexes = List.copyOf(secondaryIndexes);
      Objects.requireNonNull(source, "source");
    }

    /** Statistics of a table without secondary indexes. */
    public NodeTableStatistics(
        long tableId,
        long cardinality,
        Map<Integer, DistinctValues> distinctValues,
        Map<Integer, ValueRange> ranges,
        PrimaryKeyIndex primaryKey,
        StatisticsSource source) {
      this(tableId, cardinality, distinctValues, ranges, primaryKey, List.of(), source);
    }
  }

  /**
   * A non-primary ART index of one property, in catalog order: {@code NATIVE} or {@code REBUILT},
   * or empty with the reason a lookup cannot use it.
   */
  public record SecondaryIndex(
      int propertyId, String name, Optional<IndexAccessMode> mode, String reason) {

    public SecondaryIndex {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(mode, "mode");
      reason = reason == null ? "" : reason;
    }
  }

  /**
   * A column's persisted native {@code [min, max]} as doubles in the physical domain: integers
   * widened, {@code DATE} as days, timestamps as their raw value.
   */
  public record ValueRange(double min, double max) {}

  /**
   * The distinct-value count of one column: a {@code NATIVE} HyperLogLog estimate, or, for a column
   * the native writer kept without HyperLogLog, an empty {@code HEURISTIC} entry, which native
   * counts as 0 distinct values.
   */
  public record DistinctValues(OptionalLong estimate, StatisticsSource source) {

    public DistinctValues {
      Objects.requireNonNull(estimate, "estimate");
      Objects.requireNonNull(source, "source");
      if (estimate.isPresent() != (source == StatisticsSource.NATIVE)) {
        throw new IllegalArgumentException(
            "a distinct-value estimate is native exactly when HyperLogLog registers exist");
      }
      if (estimate.isPresent() && estimate.getAsLong() < 0) {
        throw new IllegalArgumentException("negative distinct-value estimate");
      }
    }

    /** A native HyperLogLog estimate. */
    public static DistinctValues estimated(long estimate) {
      return new DistinctValues(OptionalLong.of(estimate), StatisticsSource.NATIVE);
    }

    /** A column without HyperLogLog registers. */
    public static DistinctValues withoutHyperLogLog() {
      return new DistinctValues(OptionalLong.empty(), StatisticsSource.HEURISTIC);
    }
  }

  /**
   * The primary-key index a lookup would use: {@code NATIVE} or {@code REBUILT}, or empty for a
   * table scan, with the reason for the scan. The planner's two-valued mode is what a chosen
   * primary-key scan records; {@code SCAN} is never recorded on a plan.
   */
  public record PrimaryKeyIndex(Optional<IndexAccessMode> mode, String reason) {

    public PrimaryKeyIndex {
      Objects.requireNonNull(mode, "mode");
      reason = reason == null ? "" : reason;
    }

    public static PrimaryKeyIndex of(IndexAccessMode mode) {
      return new PrimaryKeyIndex(Optional.of(mode), "");
    }

    public static PrimaryKeyIndex scan(String reason) {
      return new PrimaryKeyIndex(Optional.empty(), reason);
    }
  }

  /**
   * Native {@code PlannerRelDirectionStats} of one catalog relationship group, summed over its
   * inner tables per stored direction; an absent direction is not stored.
   */
  public record RelGroupStatistics(
      long groupId,
      Optional<DirectionStatistics> forward,
      Optional<DirectionStatistics> backward,
      StatisticsSource source) {

    public RelGroupStatistics {
      Objects.requireNonNull(forward, "forward");
      Objects.requireNonNull(backward, "backward");
      Objects.requireNonNull(source, "source");
    }
  }

  /**
   * Rows, bound nodes with a relationship, and the maximum degree of one direction. For a group
   * with several inner tables, {@code numActiveBoundNodes} is the sum over inner tables, an upper
   * bound when inner tables share a bound node table; native estimates do not read it.
   *
   * @param maxDegreeRatio the largest {@code maxDegree / max(avgDegree, 1)} of the inner tables, as
   *     native {@code getExtendFanoutUncertainty} reads it per inner table, or 0 when some inner
   *     table has no relationship in this direction (native {@code maxDegree == 0})
   */
  public record DirectionStatistics(
      long numRows, long numActiveBoundNodes, long maxDegree, double maxDegreeRatio) {

    public DirectionStatistics {
      if (numRows < 0
          || numActiveBoundNodes < 0
          || maxDegree < 0
          || !(maxDegreeRatio >= 0)
          || maxDegreeRatio == Double.POSITIVE_INFINITY) {
        throw new IllegalArgumentException("negative direction statistics");
      }
    }

    /** The statistics of a single inner table, whose ratio follows from its own degrees. */
    public DirectionStatistics(long numRows, long numActiveBoundNodes, long maxDegree) {
      this(
          numRows,
          numActiveBoundNodes,
          maxDegree,
          maxDegree == 0 ? 0 : maxDegree / Math.max(average(numRows, numActiveBoundNodes), 1.0));
    }

    private static double average(long numRows, long numActiveBoundNodes) {
      return numActiveBoundNodes == 0 ? 0 : (double) numRows / numActiveBoundNodes;
    }

    /** Native {@code boundKeysUnique}: every bound node has at most one relationship. */
    public boolean boundKeysUnique() {
      return maxDegree <= 1;
    }

    /**
     * Native {@code avgDegree}: the total visible degree over the active bound nodes, 0 without
     * any. {@code numRows} counts the visible relationships, which is native's total degree.
     */
    public double avgDegree() {
      return average(numRows, numActiveBoundNodes);
    }
  }

  /**
   * The nodes a pattern node's equality conjuncts with literal values match, when they are few: how
   * many, and their summed degree per degree slot of the node's table. Not native: native estimates
   * an extension from such a node at its table's average degree.
   *
   * @param nodeId the pattern node's internal-ID unique name
   * @param predicates the unique names of the conjuncts the nodes satisfy; an estimate reads the
   *     degrees only below a filter that applies all of them
   * @param nodes the matching visible nodes, at least one
   * @param degreeSums per slot, the summed degree of the matching nodes
   */
  public record SeedDegrees(
      String nodeId, List<String> predicates, long nodes, Map<DegreeSlot, Long> degreeSums) {
    public SeedDegrees {
      Objects.requireNonNull(nodeId, "nodeId");
      predicates = List.copyOf(predicates);
      degreeSums = Map.copyOf(degreeSums);
      if (predicates.isEmpty()) {
        throw new IllegalArgumentException("seed degrees name the conjuncts they hold under");
      }
      if (nodes < 1) {
        throw new IllegalArgumentException("seed degrees cover at least one node");
      }
      for (long sum : degreeSums.values()) {
        if (sum < 0) {
          throw new IllegalArgumentException("a seed degree sum is not negative");
        }
      }
    }
  }

  /**
   * One degree role of a node: its degree in one stored direction of one relationship group, the
   * direction in which the node is the bound node ({@code FWD}: the node is the source).
   */
  public record DegreeSlot(long groupId, ExtendDirection direction) {
    public DegreeSlot {
      Objects.requireNonNull(direction, "direction");
      if (direction == ExtendDirection.BOTH) {
        throw new IllegalArgumentException("a degree slot is one stored direction");
      }
    }
  }

  /**
   * Degree moments of one node table over the stored directions bound to it: the node count, per
   * slot the degree sum, and per slot pair the sum over nodes of the product of the two degrees,
   * read from CSR headers. A node reached by following a relationship is drawn in proportion to its
   * degree in the reverse direction, so its expected degree in slot {@code b} after arriving
   * through slot {@code a} is {@code product(a, b) / sum(a)}, not the average.
   */
  public static final class DegreeMoments {
    private final long nodeTableId;
    private final long nodes;
    private final List<DegreeSlot> slots;
    private final double[] sums;
    private final double[] products;

    /**
     * @param products per slot pair {@code (a, b)}, {@code a <= b}, in row-major order of the upper
     *     triangle
     */
    public DegreeMoments(
        long nodeTableId, long nodes, List<DegreeSlot> slots, double[] sums, double[] products) {
      this.slots = List.copyOf(slots);
      if (sums.length != this.slots.size()
          || products.length != this.slots.size() * (this.slots.size() + 1) / 2) {
        throw new IllegalArgumentException("one sum per slot and one product per slot pair");
      }
      if (nodes < 0) {
        throw new IllegalArgumentException("negative node count");
      }
      this.nodeTableId = nodeTableId;
      this.nodes = nodes;
      this.sums = sums.clone();
      this.products = products.clone();
    }

    public long nodeTableId() {
      return nodeTableId;
    }

    public long nodes() {
      return nodes;
    }

    public List<DegreeSlot> slots() {
      return slots;
    }

    /** The index of {@code slot}, or -1 when its direction was not collected. */
    public int indexOf(DegreeSlot slot) {
      return slots.indexOf(slot);
    }

    public double sum(int slot) {
      return sums[slot];
    }

    /** The sum over nodes of the product of the two slots' degrees, in either order. */
    public double product(int a, int b) {
      int low = Math.min(a, b);
      int high = Math.max(a, b);
      return products[low * sums.length - low * (low - 1) / 2 + (high - low)];
    }
  }
}
