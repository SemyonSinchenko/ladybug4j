package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.PlannerStatisticsCollector;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.BufferManager;
import io.github.semyonsinchenko.ladybug4j.storage.CatalogReader;
import io.github.semyonsinchenko.ladybug4j.storage.DatabaseHeader;
import io.github.semyonsinchenko.ladybug4j.storage.IndexStore;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.RelGroup;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadataReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The stage-17 optimizer fixture database ({@code tools/generate-optimizer-fixtures.py}) opened
 * through the production read path after a manifest hash check, with every node table, relationship
 * group, an index store, and a {@link PlannerStatisticsCollector}; statements bind against its own
 * catalog so table IDs agree with its statistics.
 */
public final class OptimizerFixtureDatabase implements AutoCloseable {

  public final PageFile file;
  public final BufferManager pageCache;
  public final CatalogSnapshot snapshot;
  public final StorageMetadata metadata;
  public final Map<Long, NodeTable> nodeTables;
  public final Map<Long, RelGroup> relGroups;
  public final IndexStore indexes;
  public final PlannerStatisticsCollector collector;

  private OptimizerFixtureDatabase(
      PageFile file,
      BufferManager pageCache,
      CatalogSnapshot snapshot,
      StorageMetadata metadata,
      Map<Long, NodeTable> nodeTables,
      Map<Long, RelGroup> relGroups,
      IndexStore indexes,
      PlannerStatisticsCollector collector) {
    this.file = file;
    this.pageCache = pageCache;
    this.snapshot = snapshot;
    this.metadata = metadata;
    this.nodeTables = nodeTables;
    this.relGroups = relGroups;
    this.indexes = indexes;
    this.collector = collector;
  }

  public static Path root() {
    return BinderFixtures.repositoryRoot().resolve("fixtures/native-v49/optimizer");
  }

  @SuppressWarnings("unchecked")
  public static Map<String, Object> manifest() {
    return (Map<String, Object>)
        BinderFixtures.MiniJson.parse(root().resolve("optimizer-fixture-manifest.json"));
  }

  @SuppressWarnings("unchecked")
  public static Map<String, Object> object(Map<String, Object> parent, String... path) {
    Map<String, Object> node = parent;
    for (String key : path) {
      node = (Map<String, Object>) node.get(key);
      if (node == null) {
        throw new AssertionError("optimizer manifest lacks " + String.join(".", path));
      }
    }
    return node;
  }

  /** Verifies the database against its manifest hash, then opens it read-only. */
  public static OptimizerFixtureDatabase open(MemoryGovernor governor, MemoryScope scope) {
    Map<String, Object> dbFile = object(manifest(), "dbFile");
    Path path = root().resolve((String) dbFile.get("path"));
    if (!sha256(path).equals(dbFile.get("sha256"))) {
      throw new AssertionError("optimizer fixture hash differs from the manifest");
    }
    return openAt(path, governor, scope);
  }

  /** The committed optimizer fixture database file, for tests that open a copy of it. */
  public static Path databaseFile() {
    return root().resolve((String) object(manifest(), "dbFile").get("path"));
  }

  /** Opens the database file at {@code path}, such as a temp copy of the fixture, read-only. */
  public static OptimizerFixtureDatabase openAt(
      Path path, MemoryGovernor governor, MemoryScope scope) {
    PageFile file = PageFile.open(path);
    BufferManager cache = null;
    try {
      cache =
          new BufferManager(file, new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(30)));
      byte[] pageZero;
      try (PageFile.Lease lease = file.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      CatalogSnapshot snapshot = CatalogReader.readSnapshot(file, header);
      Catalog catalog = snapshot.catalog();
      StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
      Map<Long, Long> nodeRows = new LinkedHashMap<>();
      Map<Long, NodeTable> nodeTables = new LinkedHashMap<>();
      for (StorageMetadata.NodeTableStorage storage : metadata.nodeTables()) {
        CatalogEntry entry = catalog.tableEntriesById().get(storage.tableId());
        nodeTables.put(storage.tableId(), NodeTable.open(entry, storage, cache));
        nodeRows.put(storage.tableId(), storage.declaredCardinality());
      }
      Map<Long, RelGroup> relGroups = new LinkedHashMap<>();
      for (StorageMetadata.RelGroupStorage storage : metadata.relGroups()) {
        CatalogEntry entry = catalog.tableEntriesById().get(storage.groupId());
        relGroups.put(
            storage.groupId(),
            RelGroup.open(entry, storage, cache, nodeRows, catalog.tableEntriesById()));
      }
      IndexStore indexes =
          IndexStore.open(
              file.acquireReadSnapshot(), catalog, metadata, nodeTables, governor, scope);
      PlannerStatisticsCollector collector =
          new PlannerStatisticsCollector(
              file,
              catalog,
              metadata,
              nodeTables,
              relGroups,
              PlannerStatisticsCollector.snapshotIdOf(header),
              governor,
              scope);
      return new OptimizerFixtureDatabase(
          file, cache, snapshot, metadata, nodeTables, relGroups, indexes, collector);
    } catch (RuntimeException failure) {
      if (cache != null) {
        cache.close();
      }
      file.close();
      throw failure;
    }
  }

  /** {@code query} bound against this database's catalog. */
  public BoundStatement bind(String query) {
    return Binder.bind(
        BinderFixtures.parse(query),
        snapshot,
        FunctionRegistry.builtIn(),
        TestConstants.evaluator());
  }

  @Override
  public void close() {
    indexes.close();
    pageCache.close();
    file.close();
  }

  private static String sha256(Path path) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
