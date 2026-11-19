package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.IndexAccessMode;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;

/**
 * The immutable statistics snapshot one optimization reads (design D1, D2): node-table
 * cardinalities, distinct-value counts per property, primary-key index availability, and
 * relationship degree facts per stored direction, keyed by catalog table ID. The snapshot is tagged
 * with the database snapshot it was collected for; {@link Optimizer} treats a snapshot with another
 * tag like absent statistics.
 *
 * <p>{@code relationshipPropertyRanges} (change 135.8, design D1): per relationship table ID and
 * catalog property ID, the value range of a relationship property column, the union of its column
 * chunks' compression minimums and maximums, since native persists no relationship column
 * statistics. Only the scan stage order reads them; logical estimates stay native's (design D3).
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}); safe to share between threads.
 */
public record PlannerStatistics(
    long snapshotId,
    Map<Long, NodeTableStatistics> nodeTables,
    Map<Long, RelGroupStatistics> relGroups,
    Map<Long, Map<Integer, ValueRange>> relationshipPropertyRanges) {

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
    this(snapshotId, nodeTables, relGroups, Map.of());
  }

  public PlannerStatistics {
    nodeTables = Collections.unmodifiableMap(new TreeMap<>(nodeTables));
    relGroups = Collections.unmodifiableMap(new TreeMap<>(relGroups));
    Map<Long, Map<Integer, ValueRange>> ranges = new TreeMap<>();
    for (Map.Entry<Long, Map<Integer, ValueRange>> entry : relationshipPropertyRanges.entrySet()) {
      ranges.put(entry.getKey(), Collections.unmodifiableMap(new TreeMap<>(entry.getValue())));
    }
    relationshipPropertyRanges = Collections.unmodifiableMap(ranges);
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
   * A non-primary ART index of one property, in catalog order (change 129.3): {@code NATIVE} or
   * {@code REBUILT}, or empty with the reason a lookup cannot use it.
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
   * counts as 0 distinct values (design D2).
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
}
