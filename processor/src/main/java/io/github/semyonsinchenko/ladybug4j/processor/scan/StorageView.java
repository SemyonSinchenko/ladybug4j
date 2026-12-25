package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.RelGroup;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The opened storage a physical plan reads: the catalog, the node tables by table ID, the inner
 * relationship tables of each relationship group by group ID, in catalog order, and the database's
 * temporal adjacencies, or {@code null} when the storage has none. The physical mapper plans a
 * temporal adjacency only when the store exists and is enabled (temporal adjacency {@code AUTO} or
 * {@code EAGER}).
 *
 * <p>Native counterpart: the storage manager and catalog the native mapper resolves tables through.
 *
 * <p>Lifetime: borrowed from the opened database or test fixture; the view owns nothing, not even
 * the store ({@code IMMUTABLE_PLAN}).
 */
public record StorageView(
    Catalog catalog,
    Map<Long, NodeTableSource> nodeTables,
    Map<Long, List<RelTableSource>> relTables,
    TemporalAdjacencyStore temporalAdjacency) {

  public StorageView {
    if (catalog == null || nodeTables == null || relTables == null) {
      throw new IllegalArgumentException(
          "catalog, node tables, and relationship tables are required");
    }
    nodeTables = Map.copyOf(nodeTables);
    Map<Long, List<RelTableSource>> copied = new HashMap<>();
    for (Map.Entry<Long, List<RelTableSource>> group : relTables.entrySet()) {
      copied.put(group.getKey(), List.copyOf(group.getValue()));
    }
    relTables = Map.copyOf(copied);
  }

  /** A view without temporal adjacencies. */
  public StorageView(
      Catalog catalog,
      Map<Long, NodeTableSource> nodeTables,
      Map<Long, List<RelTableSource>> relTables) {
    this(catalog, nodeTables, relTables, null);
  }

  /** The view over opened native tables: each group's inner tables in catalog order. */
  public static StorageView of(
      Catalog catalog, Map<Long, NodeTable> nodeTables, Map<Long, RelGroup> relGroups) {
    return of(catalog, nodeTables, relGroups, null);
  }

  /** {@link #of(Catalog, Map, Map)} with the database's temporal adjacencies {@code store}. */
  public static StorageView of(
      Catalog catalog,
      Map<Long, NodeTable> nodeTables,
      Map<Long, RelGroup> relGroups,
      TemporalAdjacencyStore store) {
    Map<Long, List<RelTableSource>> relTables = new HashMap<>();
    for (Map.Entry<Long, RelGroup> group : relGroups.entrySet()) {
      relTables.put(group.getKey(), List.copyOf(group.getValue().tables()));
    }
    return new StorageView(catalog, Map.copyOf(nodeTables), relTables, store);
  }

  /** This view with the temporal adjacencies {@code store}, or none for {@code null}. */
  public StorageView withTemporalAdjacency(TemporalAdjacencyStore store) {
    return new StorageView(catalog, nodeTables, relTables, store);
  }

  /** Whether the mapper may plan temporal adjacencies: a store exists and is enabled. */
  public boolean plansTemporalAdjacency() {
    return temporalAdjacency != null && temporalAdjacency.enabled();
  }

  public NodeTableSource nodeTable(long tableId) {
    NodeTableSource table = nodeTables.get(tableId);
    if (table == null) {
      throw new IllegalArgumentException("no opened node table with ID " + tableId);
    }
    return table;
  }
}
