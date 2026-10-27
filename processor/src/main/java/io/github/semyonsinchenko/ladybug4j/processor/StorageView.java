package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.storage.IndexStore;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.RelGroup;
import java.util.Map;

/**
 * The opened storage a physical plan reads: the catalog, the node tables and relationship groups by
 * table ID, and the index store.
 *
 * <p>Native counterpart: the storage manager and catalog the native mapper resolves tables through.
 *
 * <p>Lifetime: borrowed from the opened database; the view owns nothing ({@code IMMUTABLE_PLAN}).
 */
public record StorageView(
    Catalog catalog,
    Map<Long, NodeTable> nodeTables,
    Map<Long, RelGroup> relGroups,
    IndexStore indexes) {

  public StorageView {
    if (catalog == null || nodeTables == null || relGroups == null || indexes == null) {
      throw new IllegalArgumentException("catalog, tables, groups, and indexes are required");
    }
    nodeTables = Map.copyOf(nodeTables);
    relGroups = Map.copyOf(relGroups);
  }

  NodeTable nodeTable(long tableId) {
    NodeTable table = nodeTables.get(tableId);
    if (table == null) {
      throw new IllegalArgumentException("no opened node table with ID " + tableId);
    }
    return table;
  }
}
