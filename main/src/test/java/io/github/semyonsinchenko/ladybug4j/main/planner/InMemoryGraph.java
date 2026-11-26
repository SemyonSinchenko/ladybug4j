package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * A tiny deterministic graph over the benchmark catalog for the test row interpreter (design D9):
 * node rows per node table and edges per relationship group, with values as {@link RowValues} Java
 * objects. Built by hand for hand-checked cases or from a seed with planted constants.
 */
public final class InMemoryGraph {

  /** A node or relationship identity: native {@code internalID_t}. */
  record Edge(InternalId src, InternalId dst, InternalId id, Map<String, Object> properties) {}

  final Catalog catalog;
  final Map<Long, List<Map<String, Object>>> nodes = new HashMap<>();
  final Map<Long, List<Edge>> edges = new HashMap<>();

  InMemoryGraph(Catalog catalog) {
    this.catalog = catalog;
  }

  long tableId(String name) {
    return catalog.tableByName(name).oid().value();
  }

  List<Map<String, Object>> rows(long tableId) {
    return nodes.getOrDefault(tableId, List.of());
  }

  List<Edge> edges(long relGroupId) {
    return edges.getOrDefault(relGroupId, List.of());
  }

  /**
   * Adds a node with {@code properties} given as name/value pairs (strings become byte strings).
   */
  InternalId node(String table, Object... properties) {
    long tableId = tableId(table);
    Map<String, Object> row = new LinkedHashMap<>();
    for (int i = 0; i < properties.length; i += 2) {
      row.put((String) properties[i], RowValues.of(properties[i + 1]));
    }
    List<Map<String, Object>> rows = nodes.computeIfAbsent(tableId, ignored -> new ArrayList<>());
    rows.add(row);
    return new InternalId(tableId, rows.size() - 1);
  }

  void edge(String relGroup, InternalId src, InternalId dst) {
    long groupId = tableId(relGroup);
    List<Edge> list = edges.computeIfAbsent(groupId, ignored -> new ArrayList<>());
    list.add(new Edge(src, dst, new InternalId(groupId, list.size()), Map.of()));
  }

  /** A constant a query compares a property with, and how it compares. */
  record Planted(Object value, Kind kind) {
    enum Kind {
      EQUAL,
      CONTAIN,
      NEAR
    }
  }

  /**
   * A seeded random graph: two to seven rows per node table (one table in eight is empty), each
   * property null with probability 0.15 unless it is the primary key, values taken from {@code
   * planted} constants (per lower-cased property name) with probability 0.6, and each possible edge
   * present with probability 0.5 (never a self-loop). An equality constant is used verbatim, a
   * {@code CONTAINS} needle is embedded in a longer string, and a range constant becomes a value
   * just below or above it, so every predicate can go either way.
   */
  static InMemoryGraph random(Catalog catalog, long seed, Map<String, List<Planted>> planted) {
    Random random = new Random(seed);
    InMemoryGraph graph = new InMemoryGraph(catalog);
    for (CatalogEntry table : catalog.nodeTables()) {
      CatalogEntry.NodeTablePayload payload = (CatalogEntry.NodeTablePayload) table.payload();
      int count = random.nextInt(8) == 0 ? 0 : 2 + random.nextInt(6);
      List<Map<String, Object>> rows = new ArrayList<>();
      for (int i = 0; i < count; i++) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (CatalogEntry.PropertyDefinition definition : payload.properties().definitions()) {
          boolean primaryKey = definition.name().equalsIgnoreCase(payload.primaryKeyName());
          LogicalTypeId type = LogicalType.fromSerialized(definition.type().identity()).id();
          List<Planted> candidates =
              planted.getOrDefault(definition.name().toLowerCase(java.util.Locale.ROOT), List.of());
          Object value;
          if (primaryKey) {
            // Primary keys stay unique: a planted key goes to the first row only.
            value =
                i == 0 && !candidates.isEmpty() && random.nextInt(4) != 0
                    ? candidates.get(random.nextInt(candidates.size())).value()
                    : 100L + i;
          } else if (random.nextDouble() < 0.15) {
            value = null;
          } else if (!candidates.isEmpty() && random.nextDouble() < 0.6) {
            value = plant(candidates.get(random.nextInt(candidates.size())), random);
          } else {
            value = randomValue(type, random);
          }
          row.put(definition.name(), RowValues.of(value));
        }
        rows.add(row);
      }
      graph.nodes.put(table.oid().value(), rows);
    }
    for (CatalogEntry group : catalog.relGroups()) {
      CatalogEntry.RelGroupPayload payload = (CatalogEntry.RelGroupPayload) group.payload();
      List<Edge> list = new ArrayList<>();
      for (CatalogEntry.RelTableInfo info : payload.relTableInfos()) {
        List<Map<String, Object>> srcRows = graph.rows(info.srcTableId());
        List<Map<String, Object>> dstRows = graph.rows(info.dstTableId());
        for (int s = 0; s < srcRows.size(); s++) {
          for (int d = 0; d < dstRows.size(); d++) {
            boolean selfLoop = info.srcTableId() == info.dstTableId() && s == d;
            if (!selfLoop && random.nextDouble() < 0.5) {
              list.add(
                  new Edge(
                      new InternalId(info.srcTableId(), s),
                      new InternalId(info.dstTableId(), d),
                      new InternalId(group.oid().value(), list.size()),
                      Map.of()));
            }
          }
        }
      }
      graph.edges.put(group.oid().value(), list);
    }
    return graph;
  }

  private static Object plant(Planted planted, Random random) {
    return switch (planted.kind()) {
      case EQUAL -> planted.value();
      case CONTAIN -> "x" + planted.value() + "y";
      case NEAR ->
          switch (planted.value()) {
            case Long l -> l + (random.nextBoolean() ? 1 : -1) * (1 + random.nextInt(5));
            case RowReferenceEvaluator.Date d ->
                new RowReferenceEvaluator.Date(
                    d.days() + (random.nextBoolean() ? 1 : -1) * (1 + random.nextInt(30)));
            default -> planted.value();
          };
    };
  }

  private static Object randomValue(LogicalTypeId type, Random random) {
    return switch (type) {
      case INT64 -> (long) random.nextInt(2000);
      case DATE -> new RowReferenceEvaluator.Date(5000 + random.nextInt(6000));
      case BOOL -> random.nextBoolean();
      case STRING ->
          new RowReferenceEvaluator.Str(("w" + random.nextInt(5)).getBytes(StandardCharsets.UTF_8));
      default -> null;
    };
  }
}
