package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Opens the stage-17 optimizer fixture database ({@code tools/generate-optimizer-fixtures.py})
 * through the production read path after verifying it against its manifest.
 */
final class OptimizerFixtures {

  private OptimizerFixtures() {}

  static Path root() {
    return Fixtures.ROOT.resolve("optimizer");
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> manifest() {
    return (Map<String, Object>)
        NodeScanFixtures.MiniJson.parse(root().resolve("optimizer-fixture-manifest.json"));
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> object(Map<String, Object> parent, String... path) {
    Map<String, Object> node = parent;
    for (String key : path) {
      node = (Map<String, Object>) node.get(key);
      if (node == null) {
        throw new AssertionError("optimizer manifest lacks " + String.join(".", path));
      }
    }
    return node;
  }

  static long longValue(Map<String, Object> parent, String key) {
    return ((Number) parent.get(key)).longValue();
  }

  /** The opened fixture with every node table, relationship table, and an index store. */
  record Opened(
      PageFile file,
      BufferManager cache,
      Catalog catalog,
      StorageMetadata metadata,
      Map<String, NodeTable> nodeTables,
      Map<String, StorageMetadata.NodeTableStorage> nodeStorage,
      Map<String, RelTable> relTables,
      IndexStore indexes)
      implements AutoCloseable {

    @Override
    public void close() {
      try {
        indexes.close();
        cache.close();
      } finally {
        file.close();
      }
    }
  }

  /** Verifies the database hash against the manifest, then opens it read-only. */
  static Opened open(MemoryGovernor governor, MemoryScope scope, IndexCapabilities capabilities) {
    Map<String, Object> dbFile = object(manifest(), "dbFile");
    Path path = root().resolve((String) dbFile.get("path"));
    String actual = CsrFixtures.sha256(path);
    if (!actual.equals(dbFile.get("sha256"))) {
      throw new AssertionError("optimizer fixture hash " + actual + " differs from the manifest");
    }
    PageFile file = PageFile.open(path);
    BufferManager cache = null;
    try {
      cache = TestPageCaches.open(file);
      byte[] pageZero;
      try (PageFile.Lease lease = file.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      Catalog catalog = CatalogReader.read(file, header);
      StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
      Map<Long, Long> nodeRows = new LinkedHashMap<>();
      Map<Long, NodeTable> byId = new LinkedHashMap<>();
      Map<String, NodeTable> nodeTables = new LinkedHashMap<>();
      Map<String, StorageMetadata.NodeTableStorage> nodeStorage = new LinkedHashMap<>();
      for (StorageMetadata.NodeTableStorage storage : metadata.nodeTables()) {
        CatalogEntry entry = catalog.tableEntriesById().get(storage.tableId());
        NodeTable table = NodeTable.open(entry, storage, cache);
        nodeRows.put(storage.tableId(), storage.declaredCardinality());
        byId.put(storage.tableId(), table);
        nodeTables.put(entry.name(), table);
        nodeStorage.put(entry.name(), storage);
      }
      Map<String, RelTable> relTables = new LinkedHashMap<>();
      for (StorageMetadata.RelGroupStorage storage : metadata.relGroups()) {
        CatalogEntry entry = catalog.tableEntriesById().get(storage.groupId());
        RelGroup group = RelGroup.open(entry, storage, cache, nodeRows, catalog.tableEntriesById());
        relTables.put(entry.name(), group.tables().get(0));
      }
      IndexStore indexes =
          IndexStore.open(
              file.acquireReadSnapshot(), catalog, metadata, byId, governor, scope, capabilities);
      return new Opened(
          file, cache, catalog, metadata, nodeTables, nodeStorage, relTables, indexes);
    } catch (RuntimeException failure) {
      if (cache != null) {
        cache.close();
      }
      file.close();
      throw failure;
    }
  }
}
