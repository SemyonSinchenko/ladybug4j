package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DistinctValues;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.PrimaryKeyIndex;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.RelGroupStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.StatisticsSource;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.ValueRange;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/** Hand-written statistics over the benchmark catalog for formula and decision tests. */
final class StatisticsBuilder {

  private final Catalog catalog = PlanEquivalenceTest.catalog();
  private final Map<Long, NodeTableStatistics> nodes = new TreeMap<>();
  private final Map<Long, RelGroupStatistics> rels = new TreeMap<>();
  private long snapshot = TestStatistics.SNAPSHOT;

  long tableId(String name) {
    return catalog.tableByName(name).oid().value();
  }

  /**
   * A node table of {@code cardinality} rows; {@code distinct} holds property name and count pairs,
   * a {@code null} count standing for a column without HyperLogLog. Unlisted properties have no
   * distinct count at all.
   */
  StatisticsBuilder node(String table, long cardinality, Object... distinct) {
    return node(table, cardinality, PrimaryKeyIndex.of(IndexAccessMode.NATIVE), distinct);
  }

  StatisticsBuilder node(
      String table, long cardinality, PrimaryKeyIndex primaryKey, Object... distinct) {
    CatalogEntry entry = catalog.tableByName(table);
    CatalogEntry.NodeTablePayload payload = (CatalogEntry.NodeTablePayload) entry.payload();
    Map<Integer, DistinctValues> counts = new HashMap<>();
    for (int i = 0; i < distinct.length; i += 2) {
      String name = (String) distinct[i];
      int propertyId = -1;
      for (CatalogEntry.PropertyDefinition definition : payload.properties().definitions()) {
        if (definition.name().equals(name)) {
          propertyId = definition.propertyId();
        }
      }
      if (propertyId < 0) {
        throw new AssertionError(table + " has no property " + name);
      }
      Object count = distinct[i + 1];
      counts.put(
          propertyId,
          count == null
              ? DistinctValues.withoutHyperLogLog()
              : DistinctValues.estimated(((Number) count).longValue()));
    }
    nodes.put(
        entry.oid().value(),
        new NodeTableStatistics(
            entry.oid().value(),
            cardinality,
            counts,
            Map.of(),
            primaryKey,
            StatisticsSource.NATIVE));
    return this;
  }

  /** Adds the persisted native range {@code [min, max]} of {@code table.property}. */
  StatisticsBuilder range(String table, String property, double min, double max) {
    CatalogEntry entry = catalog.tableByName(table);
    CatalogEntry.NodeTablePayload payload = (CatalogEntry.NodeTablePayload) entry.payload();
    int propertyId = -1;
    for (CatalogEntry.PropertyDefinition definition : payload.properties().definitions()) {
      if (definition.name().equals(property)) {
        propertyId = definition.propertyId();
      }
    }
    if (propertyId < 0) {
      throw new AssertionError(table + " has no property " + property);
    }
    NodeTableStatistics current = nodes.get(entry.oid().value());
    if (current == null) {
      throw new AssertionError("declare node " + table + " before its ranges");
    }
    Map<Integer, ValueRange> ranges = new HashMap<>(current.ranges());
    ranges.put(propertyId, new ValueRange(min, max));
    nodes.put(
        current.tableId(),
        new NodeTableStatistics(
            current.tableId(),
            current.cardinality(),
            current.distinctValues(),
            ranges,
            current.primaryKey(),
            current.source()));
    return this;
  }

  /** A relationship group with both directions stored. */
  StatisticsBuilder rel(
      String group,
      long rows,
      long forwardActive,
      long forwardMax,
      long backwardActive,
      long backwardMax) {
    long id = tableId(group);
    rels.put(
        id,
        new RelGroupStatistics(
            id,
            Optional.of(new DirectionStatistics(rows, forwardActive, forwardMax)),
            Optional.of(new DirectionStatistics(rows, backwardActive, backwardMax)),
            StatisticsSource.NATIVE));
    return this;
  }

  StatisticsBuilder snapshot(long id) {
    this.snapshot = id;
    return this;
  }

  PlannerStatistics build() {
    return new PlannerStatistics(snapshot, nodes, rels);
  }
}
