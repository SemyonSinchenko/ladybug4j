package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The native planner statistics of one node table, read on demand from decoded metadata: the
 * persisted table cardinality, a per-column distinct-value estimate from the persisted HyperLogLog
 * registers, the per-column persisted value range, and the primary-key index access mode. Nothing
 * here reads a data or index page, builds an index, or reserves memory. Relationship degree facts
 * come from {@link RelDirectionStatistics}.
 */
public final class PlannerTableStatistics {

  private PlannerTableStatistics() {}

  /**
   * Native {@code TableStats} of one node table.
   *
   * @param distinctValues per stored column ID, the native HyperLogLog estimate, or empty when the
   *     column has no persisted HyperLogLog
   * @param ranges per stored column ID, the persisted native {@code [min, max]}, or empty when the
   *     column has none
   */
  public record NodeStatistics(
      long tableId,
      String tableName,
      long cardinality,
      List<OptionalLong> distinctValues,
      List<Optional<StorageMetadata.ColumnRange>> ranges) {

    public NodeStatistics {
      Objects.requireNonNull(tableName, "tableName");
      distinctValues = List.copyOf(distinctValues);
      ranges = List.copyOf(ranges);
      if (ranges.size() != distinctValues.size()) {
        throw new IllegalArgumentException(tableName + ": one range per column is required");
      }
      if (cardinality < 0) {
        throw new IllegalArgumentException(tableName + ": negative cardinality " + cardinality);
      }
    }
  }

  /**
   * The primary-key index mode a lookup would use: the loaded mode once the index served a lookup,
   * otherwise the mode its first use is planned to take. {@code SCAN} carries the reason no index
   * can serve the table.
   */
  public record PrimaryKeyAvailability(IndexAccessMode mode, String reason) {

    public PrimaryKeyAvailability {
      Objects.requireNonNull(mode, "mode");
      reason = reason == null ? "" : reason;
    }
  }

  /**
   * The statistics of {@code table} from its storage section.
   *
   * @throws FormatException naming the table and the first unmatched column when the statistics
   *     declare a column count other than the table's, and naming the table and column for a
   *     register array of the wrong length or a register outside the native range
   */
  public static NodeStatistics node(NodeTable table, StorageMetadata.NodeTableStorage storage) {
    if (storage.tableId() != table.tableId()) {
      throw new FormatException(
          table.tableName() + ": statistics belong to another table's storage section");
    }
    StorageMetadata.TableStatsMetadata stats = storage.stats();
    if (stats.columnCount() != table.columnCount()) {
      throw new FormatException(
          stats.sourceLocation()
              + ": "
              + table.tableName()
              + ": statistics declare "
              + stats.columnCount()
              + " columns, the table stores "
              + table.columnCount()
              + (stats.columnCount() < table.columnCount()
                  ? "; column " + table.columnName(stats.columnCount()) + " has no statistics"
                  : "; statistics column " + table.columnCount() + " has no stored column"));
    }
    List<OptionalLong> distinctValues = new ArrayList<>(stats.columnCount());
    List<Optional<StorageMetadata.ColumnRange>> ranges = new ArrayList<>(stats.columnCount());
    for (int columnId = 0; columnId < stats.columnCount(); columnId++) {
      ranges.add(Optional.ofNullable(stats.ranges().get(columnId)));
      byte[] registers = stats.hyperLogLogs().get(columnId);
      distinctValues.add(
          registers == null
              ? OptionalLong.empty()
              : OptionalLong.of(
                  HyperLogLog.estimate(registers, table.tableName(), table.columnName(columnId))));
    }
    return new NodeStatistics(
        table.tableId(), table.tableName(), stats.cardinality(), distinctValues, ranges);
  }

  /** The primary-key availability of {@code table}, from its index descriptors only. */
  public static PrimaryKeyAvailability primaryKey(NodeTable table) {
    for (IndexDescriptor descriptor : table.indexDescriptors()) {
      if (descriptor.primary()) {
        return availability(descriptor);
      }
    }
    return new PrimaryKeyAvailability(
        IndexAccessMode.SCAN, table.tableName() + " has no primary-key index descriptor");
  }

  /**
   * A non-primary single-column ART index and the access mode a lookup through it would use (change
   * 129.3); {@code SCAN} carries the reason none applies.
   */
  public record SecondaryIndexAvailability(
      String name, int columnId, IndexAccessMode mode, String reason) {

    public SecondaryIndexAvailability {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(mode, "mode");
      reason = reason == null ? "" : reason;
    }
  }

  /**
   * The table's non-primary single-column ART indexes in catalog order, as native {@code
   * popSecondaryARTEqualityComparison} considers them.
   */
  public static List<SecondaryIndexAvailability> secondaryIndexes(NodeTable table) {
    List<SecondaryIndexAvailability> result = new ArrayList<>();
    for (IndexDescriptor descriptor : table.indexDescriptors()) {
      IndexInfo info = descriptor.info();
      if (descriptor.primary()
          || info.columnIds().size() != 1
          || !info.indexType().equalsIgnoreCase("ART")) {
        continue;
      }
      PrimaryKeyAvailability availability = availability(descriptor);
      result.add(
          new SecondaryIndexAvailability(
              info.name(),
              info.columnIds().getFirst(),
              availability.mode(),
              availability.reason()));
    }
    return result;
  }

  /** The access mode a lookup through {@code descriptor} would use, with its reason. */
  private static PrimaryKeyAvailability availability(IndexDescriptor descriptor) {
    if (descriptor.effectiveMode() != IndexAccessMode.SCAN) {
      return new PrimaryKeyAvailability(
          descriptor.effectiveMode(), descriptor.accessPath().reason());
    }
    if (descriptor.selectable() && descriptor.plannedMode() != IndexAccessMode.SCAN) {
      return new PrimaryKeyAvailability(descriptor.plannedMode(), descriptor.accessPath().reason());
    }
    String reason = descriptor.unavailableReason();
    return new PrimaryKeyAvailability(
        IndexAccessMode.SCAN, reason.isEmpty() ? descriptor.accessPath().reason() : reason);
  }
}
