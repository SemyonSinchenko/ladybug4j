package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/** Opens the committed index fixtures through the production read path. */
final class IndexFixtures {

  static final Path ROOT = Fixtures.ROOT.resolve("indexes");
  static final String DATABASE = "index-db";
  private static boolean manifestVerified;

  private IndexFixtures() {}

  static Path database() {
    return ROOT.resolve(DATABASE);
  }

  static Path negative(String name) {
    return ROOT.resolve("negatives").resolve(name);
  }

  static Path root() {
    return ROOT;
  }

  static Map<String, Object> manifest() {
    verifyManifest();
    return asMap(NodeScanFixtures.MiniJson.parse(ROOT.resolve("index-manifest.json")));
  }

  /** The coverage checklist every index fixture corpus must declare and satisfy. */
  static final List<String> REQUIRED_CASES =
      List.of(
          "hashEmpty",
          "hashSingle",
          "hashMultiSlot",
          "hashChained",
          "artSingleNode",
          "artSingleKey",
          "artMultiNode",
          "duplicateKeys",
          "fixedWidthKey",
          "dateKey",
          "stringKey",
          "escapedStringKey",
          "negativeArtKey",
          "minKey",
          "maxKey",
          "corruptNegatives");

  static synchronized void verifyManifest() {
    if (manifestVerified) {
      return;
    }
    verifyManifestFile(ROOT.resolve("index-manifest.json"), ROOT);
    manifestVerified = true;
  }

  /**
   * Verifies one manifest against the fixture files under {@code root}: schema, target platform,
   * the complete required-case checklist, the database size budget, and every recorded hash.
   */
  static void verifyManifestFile(Path manifestPath, Path root) {
    Map<String, Object> manifest = asMap(NodeScanFixtures.MiniJson.parse(manifestPath));
    if (!"ladybug4j.index-fixture-manifest/1".equals(manifest.get("schema"))) {
      throw new AssertionError("unexpected index manifest schema");
    }
    Map<String, Object> target = asMap(manifest.get("target"));
    if (!"linux x86_64".equals(target.get("platform"))) {
      throw new AssertionError("index fixture target platform is missing or unsupported");
    }
    Map<String, Object> required = asMap(manifest.get("requiredCases"));
    for (String name : REQUIRED_CASES) {
      if (!Boolean.TRUE.equals(required.get(name))) {
        throw new AssertionError("required index fixture case is missing: " + name);
      }
    }
    Map<String, Object> databases = asMap(manifest.get("databases"));
    Map<String, Object> database = asMap(databases.get(DATABASE));
    Map<String, Object> dbFile = asMap(database.get("dbFile"));
    long budget = ((Number) database.get("sizeBudgetBytes")).longValue();
    Path db = root.resolve(String.valueOf(dbFile.get("path")));
    if (db.toFile().length() > budget) {
      throw new AssertionError("index database exceeds its recorded size budget");
    }
    if (!sha256(db).equals(dbFile.get("sha256"))) {
      throw new AssertionError("index database hash differs from the manifest");
    }
    Map<String, Object> files = asMap(manifest.get("files"));
    for (Map.Entry<String, Object> entry : files.entrySet()) {
      Path path = root.resolve(entry.getKey());
      Map<String, Object> record = asMap(entry.getValue());
      if (!path.toFile().isFile()) {
        throw new AssertionError("index fixture file is missing: " + path);
      }
      if (!sha256(path).equals(record.get("sha256"))) {
        throw new AssertionError("index fixture hash mismatch: " + path);
      }
    }
  }

  /** The manifest SHA-256 of the main index database. */
  static String databaseSha256() {
    Map<String, Object> databases = asMap(manifest().get("databases"));
    return String.valueOf(asMap(asMap(databases.get(DATABASE)).get("dbFile")).get("sha256"));
  }

  static Opened open(
      String databaseName,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities) {
    verifyManifest();
    return openAt(ROOT.resolve(databaseName), governor, scope, capabilities);
  }

  static Opened open(
      String databaseName,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities,
      Duration loadWait) {
    verifyManifest();
    return openAt(ROOT.resolve(databaseName), governor, scope, capabilities, loadWait);
  }

  static Opened openAt(
      Path path, MemoryGovernor governor, MemoryScope scope, IndexCapabilities capabilities) {
    return openAt(path, governor, scope, capabilities, IndexStore.DEFAULT_LOAD_WAIT);
  }

  static Opened openAt(
      Path path,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities,
      Duration loadWait) {
    return openAt(path, governor, scope, capabilities, loadWait, () -> {});
  }

  /** {@link #openAt} whose lazy loads run {@code afterLoadReads} after their last read. */
  static Opened openAt(
      Path path,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities,
      Duration loadWait,
      Runnable afterLoadReads) {
    return openAt(
        path,
        governor,
        scope,
        capabilities,
        loadWait,
        afterLoadReads,
        IndexStore.DEFAULT_REBUILD_RETRY_BACKOFF,
        System::nanoTime);
  }

  /**
   * The fixture database whose denied rebuilds back off by {@code retryBackoff} on {@code clock}.
   */
  static Opened open(
      String databaseName,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities,
      Duration retryBackoff,
      LongSupplier clock) {
    verifyManifest();
    return openAt(
        ROOT.resolve(databaseName),
        governor,
        scope,
        capabilities,
        IndexStore.DEFAULT_LOAD_WAIT,
        () -> {},
        retryBackoff,
        clock);
  }

  /** {@link #openAt} with an explicit denied-rebuild back-off and clock. */
  static Opened openAt(
      Path path,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexCapabilities capabilities,
      Duration loadWait,
      Runnable afterLoadReads,
      Duration retryBackoff,
      LongSupplier clock) {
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
      Map<Long, NodeTable> tables = new LinkedHashMap<>();
      for (CatalogEntry entry : catalog.nodeTables()) {
        StorageMetadata.NodeTableStorage storage = null;
        for (StorageMetadata.NodeTableStorage candidate : metadata.nodeTables()) {
          if (candidate.tableId() == entry.oid().value()) {
            storage = candidate;
            break;
          }
        }
        if (storage == null) {
          continue;
        }
        tables.put(entry.oid().value(), NodeTable.open(entry, storage, cache));
      }
      IndexStore store =
          IndexStore.open(
              file.acquireReadSnapshot(),
              catalog,
              metadata,
              tables,
              governor,
              scope,
              capabilities,
              loadWait,
              afterLoadReads,
              retryBackoff,
              clock);
      return new Opened(path, file, cache, catalog, metadata, tables, store);
    } catch (RuntimeException failure) {
      if (cache != null) {
        cache.close();
      }
      file.close();
      throw failure;
    }
  }

  static Opened open(String databaseName, MemoryGovernor governor, MemoryScope scope) {
    return open(databaseName, governor, scope, IndexCapabilities.OPEN);
  }

  static Opened openNegative(String name, MemoryGovernor governor, MemoryScope scope) {
    return open("negatives/" + name, governor, scope, IndexCapabilities.OPEN);
  }

  static List<Object> asList(Object value) {
    return (List<Object>) value;
  }

  static String sha256(Path path) {
    try {
      byte[] digest =
          java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path));
      StringBuilder out = new StringBuilder();
      for (byte value : digest) {
        out.append(Character.forDigit((value >> 4) & 0xF, 16))
            .append(Character.forDigit(value & 0xF, 16));
      }
      return out.toString();
    } catch (IOException | java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> asMap(Object value) {
    return (Map<String, Object>) value;
  }

  static byte[] readBytes(Path path) {
    try {
      return Files.readAllBytes(path);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  record Opened(
      Path path,
      PageFile file,
      BufferManager cache,
      Catalog catalog,
      StorageMetadata metadata,
      Map<Long, NodeTable> tables,
      IndexStore store)
      implements AutoCloseable {
    NodeTable table(String name) {
      for (NodeTable table : tables.values()) {
        if (table.tableName().equals(name)) {
          return table;
        }
      }
      throw new AssertionError("fixture has no table " + name);
    }

    @Override
    public void close() {
      try {
        store.close();
        cache.close();
      } finally {
        file.close();
      }
    }
  }
}
