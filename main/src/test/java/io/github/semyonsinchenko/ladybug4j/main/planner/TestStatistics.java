package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryGraph.Edge;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DistinctValues;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.PrimaryKeyIndex;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.RelGroupStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.StatisticsSource;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * The statistics snapshot of an {@link InMemoryGraph}: the native statistics the graph would have,
 * computed exactly from its rows and edges. Distinct counts are exact counts of non-null values
 * standing in for HyperLogLog estimates; every primary-key index is reported in one given mode.
 */
final class TestStatistics {

  /** The snapshot tag test statistics carry. */
  static final long SNAPSHOT = 17;

  private TestStatistics() {}

  static PlannerStatistics of(InMemoryGraph graph) {
    return of(graph, PrimaryKeyIndex.of(IndexAccessMode.NATIVE));
  }

  static PlannerStatistics of(InMemoryGraph graph, PrimaryKeyIndex primaryKey) {
    Map<Long, NodeTableStatistics> nodes = new TreeMap<>();
    for (CatalogEntry table : graph.catalog.nodeTables()) {
      CatalogEntry.NodeTablePayload payload = (CatalogEntry.NodeTablePayload) table.payload();
      List<Map<String, Object>> rows = graph.rows(table.oid().value());
      Map<Integer, DistinctValues> distinct = new TreeMap<>();
      for (CatalogEntry.PropertyDefinition definition : payload.properties().definitions()) {
        Set<Object> values = new HashSet<>();
        for (Map<String, Object> row : rows) {
          Object value = row.get(definition.name());
          if (value != null) {
            values.add(value);
          }
        }
        distinct.put(definition.propertyId(), DistinctValues.estimated(values.size()));
      }
      nodes.put(
          table.oid().value(),
          new NodeTableStatistics(
              table.oid().value(),
              rows.size(),
              distinct,
              Map.of(),
              primaryKey,
              StatisticsSource.NATIVE));
    }
    Map<Long, RelGroupStatistics> groups = new TreeMap<>();
    for (CatalogEntry group : graph.catalog.relGroups()) {
      List<Edge> edges = graph.edges(group.oid().value());
      groups.put(
          group.oid().value(),
          new RelGroupStatistics(
              group.oid().value(),
              Optional.of(direction(edges, true)),
              Optional.of(direction(edges, false)),
              StatisticsSource.NATIVE));
    }
    return new PlannerStatistics(SNAPSHOT, nodes, groups);
  }

  private static DirectionStatistics direction(List<Edge> edges, boolean forward) {
    Map<InternalId, Integer> degrees = new HashMap<>();
    for (Edge edge : edges) {
      degrees.merge(forward ? edge.src() : edge.dst(), 1, Integer::sum);
    }
    int max = 0;
    for (int degree : degrees.values()) {
      max = Math.max(max, degree);
    }
    return new DirectionStatistics(edges.size(), degrees.size(), max);
  }
}
