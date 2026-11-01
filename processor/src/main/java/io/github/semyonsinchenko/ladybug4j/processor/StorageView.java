package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.RelGroup;
import io.github.semyonsinchenko.ladybug4j.storage.RelTableSource;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The opened storage a physical plan reads: the catalog, the node tables by table ID, and the inner
 * relationship tables of each relationship group by group ID, in catalog order.
 *
 * <p>Native counterpart: the storage manager and catalog the native mapper resolves tables through.
 *
 * <p>Lifetime: borrowed from the opened database or test fixture; the view owns nothing ({@code
 * IMMUTABLE_PLAN}).
 */
public record StorageView(
    Catalog catalog,
    Map<Long, NodeTableSource> nodeTables,
    Map<Long, List<RelTableSource>> relTables) {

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

  /** The view over opened native tables: each group's inner tables in catalog order. */
  public static StorageView of(
      Catalog catalog, Map<Long, NodeTable> nodeTables, Map<Long, RelGroup> relGroups) {
    Map<Long, List<RelTableSource>> relTables = new HashMap<>();
    for (Map.Entry<Long, RelGroup> group : relGroups.entrySet()) {
      relTables.put(group.getKey(), List.copyOf(group.getValue().tables()));
    }
    return new StorageView(catalog, Map.copyOf(nodeTables), relTables);
  }

  NodeTableSource nodeTable(long tableId) {
    NodeTableSource table = nodeTables.get(tableId);
    if (table == null) {
      throw new IllegalArgumentException("no opened node table with ID " + tableId);
    }
    return table;
  }
}
