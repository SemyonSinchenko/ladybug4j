package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DistinctValues;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.PrimaryKeyIndex;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.RelGroupStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.StatisticsSource;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.ValueRange;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.GovernedMemory;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ProviderMemory;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Exact planner statistics of {@link InMemoryStorage} tables, computed from their stored rows: the
 * visible row count, the exact distinct count and value range of every property over visible rows,
 * the visible relationship rows, active bound nodes, and maximum degree per stored direction, and
 * the primary-key index mode the table discloses. Every statistic is tagged {@link
 * StatisticsSource#NATIVE}, the measured tag, so the optimizer never sees a heuristic default.
 */
public final class InMemoryStatistics {

  /** The snapshot tag in-memory statistics carry. */
  public static final long SNAPSHOT = 101;

  private InMemoryStatistics() {}

  public static PlannerStatistics of(InMemoryStorage storage) {
    InMemoryTables tables = storage.tables();
    Map<Long, NodeTableStatistics> nodes = new TreeMap<>();
    for (CatalogEntry entry : storage.catalog().catalog().nodeTables()) {
      nodes.put(entry.oid().value(), node(tables, entry));
    }
    Map<Long, RelGroupStatistics> groups = new TreeMap<>();
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    try (Transaction transaction = storage.transaction();
        MemoryScope scope = MemoryScope.create("in-memory statistics", ScopeRole.QUERY)) {
      ReadSnapshot snapshot = transaction.snapshot().storage();
      ProviderMemory memory = new GovernedMemory(governor, scope);
      for (CatalogEntry entry : storage.catalog().catalog().relGroups()) {
        RelTableSource table = tables.relTable(entry.name());
        groups.put(
            entry.oid().value(),
            new RelGroupStatistics(
                entry.oid().value(),
                direction(tables, table, RelDirection.FWD, snapshot, memory),
                direction(tables, table, RelDirection.BWD, snapshot, memory),
                StatisticsSource.NATIVE));
      }
    }
    return new PlannerStatistics(SNAPSHOT, nodes, groups);
  }

  private static NodeTableStatistics node(InMemoryTables tables, CatalogEntry entry) {
    NodeTableSource table = tables.nodeTable(entry.name());
    long visible = 0;
    for (long offset = 0; offset < table.cardinality(); offset++) {
      if (table.isVisible(offset)) {
        visible++;
      }
    }
    Map<Integer, DistinctValues> distinct = new TreeMap<>();
    Map<Integer, ValueRange> ranges = new TreeMap<>();
    for (CatalogEntry.PropertyDefinition definition : entry.payload().properties().definitions()) {
      Set<Object> values = new HashSet<>();
      double min = Double.POSITIVE_INFINITY;
      double max = Double.NEGATIVE_INFINITY;
      boolean numeric = false;
      for (long offset = 0; offset < table.cardinality(); offset++) {
        if (!table.isVisible(offset)) {
          continue;
        }
        Object value = tables.value(entry.name(), definition.name(), offset);
        if (value == null) {
          continue;
        }
        values.add(value);
        double number;
        if (value instanceof Number n) {
          number = n.doubleValue();
        } else if (value instanceof LocalDate date) {
          number = date.toEpochDay();
        } else {
          continue;
        }
        numeric = true;
        min = Math.min(min, number);
        max = Math.max(max, number);
      }
      distinct.put(definition.propertyId(), DistinctValues.estimated(values.size()));
      if (numeric) {
        ranges.put(definition.propertyId(), new ValueRange(min, max));
      }
    }
    IndexDescriptor descriptor = table.indexDescriptor("_PK");
    PrimaryKeyIndex primaryKey =
        switch (descriptor.effectiveMode()) {
          case NATIVE ->
              PrimaryKeyIndex.of(
                  io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode.NATIVE);
          case REBUILT ->
              PrimaryKeyIndex.of(
                  io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode.REBUILT);
          case SCAN -> PrimaryKeyIndex.scan(descriptor.unavailableReason());
        };
    return new NodeTableStatistics(
        entry.oid().value(), visible, distinct, ranges, primaryKey, StatisticsSource.NATIVE);
  }

  private static Optional<DirectionStatistics> direction(
      InMemoryTables tables,
      RelTableSource table,
      RelDirection direction,
      ReadSnapshot snapshot,
      ProviderMemory memory) {
    if (!table.stores(direction)) {
      return Optional.empty();
    }
    long boundTable = direction.boundTableId(table.srcTableId(), table.dstTableId());
    long boundRows = tables.nodeTables().get(boundTable).cardinality();
    long rows = 0;
    long active = 0;
    long maxDegree = 0;
    for (long node = 0; node < boundRows; node++) {
      long degree = table.degree(snapshot, memory, direction, node);
      rows += degree;
      if (degree > 0) {
        active++;
        maxDegree = Math.max(maxDegree, degree);
      }
    }
    return Optional.of(new DirectionStatistics(rows, active, maxDegree));
  }
}
