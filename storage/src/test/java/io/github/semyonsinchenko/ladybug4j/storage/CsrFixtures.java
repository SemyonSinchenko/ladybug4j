package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Opens a committed CSR fixture relationship group through the production read path. */
final class CsrFixtures {

  private record VerifiedFile(long size, long modifiedMillis, String expectedSha256) {}

  private static final Map<Path, VerifiedFile> VERIFIED = new ConcurrentHashMap<>();

  private CsrFixtures() {}

  static Path root() {
    return Fixtures.ROOT.resolve("csr-scan");
  }

  static Path db(String name) {
    return root().resolve(name).resolve(name);
  }

  static String sha256(Path path) {
    try {
      byte[] digest =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(java.nio.file.Files.readAllBytes(path));
      StringBuilder out = new StringBuilder();
      for (byte value : digest) {
        out.append(Character.forDigit((value >> 4) & 0xF, 16))
            .append(Character.forDigit(value & 0xF, 16));
      }
      return out.toString();
    } catch (java.io.IOException | java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static Object manifest() {
    return NodeScanFixtures.MiniJson.parse(root().resolve("csr-scan-manifest.json"));
  }

  static Opened open(String databaseName, String relName) {
    return openPath(db(databaseName), relName);
  }

  static Opened openPath(Path path, String relName) {
    verifyPath(path);
    return openVerified(path, relName);
  }

  /** Test seam: verifies an explicit manifest entry before opening a copied fixture. */
  static Opened openPath(Path path, String relName, String manifestKey) {
    verifyManifestEntry(manifestKey, path);
    return openVerified(path, relName);
  }

  /**
   * Opens relationship table {@code relName} of a node-scan fixture database, after checking the
   * file against the node-scan manifest's hash.
   */
  @SuppressWarnings("unchecked")
  static Opened openNodeScanFixture(String databaseName, String relName) {
    Path path = NodeScanFixtures.db(databaseName);
    Map<String, Object> files =
        (Map<String, Object>) ((Map<String, Object>) NodeScanFixtures.manifest()).get("files");
    Map<String, Object> expected =
        (Map<String, Object>) files.get(databaseName + "/" + databaseName);
    String actual = sha256(path);
    if (expected == null || !actual.equals(expected.get("sha256"))) {
      throw new AssertionError(
          "node-scan fixture " + databaseName + " hash " + actual + " differs from " + expected);
    }
    return openVerified(path, relName);
  }

  private static Opened openVerified(Path path, String relName) {
    String databaseName = path.getFileName().toString();
    PageFile file = PageFile.open(path);
    BufferManager cache = null;
    try {
      byte[] pageZero;
      try (PageFile.Lease lease = file.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      Catalog catalog = CatalogReader.read(file, header);
      StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
      CatalogEntry entry = catalog.tableByName(relName);
      if (entry == null) {
        throw new FormatException(databaseName + " has no table " + relName);
      }
      StorageMetadata.RelGroupStorage storage = null;
      for (StorageMetadata.RelGroupStorage candidate : metadata.relGroups()) {
        if (candidate.groupId() == entry.oid().value()) {
          storage = candidate;
          break;
        }
      }
      if (storage == null) {
        throw new FormatException(databaseName + " has no rel storage for " + relName);
      }
      Map<Long, Long> nodeRows = new LinkedHashMap<>();
      for (StorageMetadata.NodeTableStorage nodeTable : metadata.nodeTables()) {
        nodeRows.put(nodeTable.tableId(), nodeTable.declaredCardinality());
      }
      cache = TestPageCaches.open(file);
      RelGroup group = RelGroup.open(entry, storage, cache, nodeRows, catalog.tableEntriesById());
      if (group.tables().isEmpty()) {
        throw new FormatException(relName + " has no inner relationship table");
      }
      return new Opened(path, file, cache, group, group.tables().get(0));
    } catch (RuntimeException failure) {
      if (cache != null) {
        cache.close();
      }
      file.close();
      throw failure;
    }
  }

  /** Verifies a corpus file against its manifest entry before any reader opens it. */
  static void verifyPath(Path path) {
    Path absolute = path.toAbsolutePath().normalize();
    Path root = root().toAbsolutePath().normalize();
    if (!absolute.startsWith(root)) {
      throw new AssertionError("fixture " + path + " is outside the CSR fixture corpus " + root);
    }
    String manifestKey =
        root.relativize(absolute).toString().replace(java.io.File.separatorChar, '/');
    verifyManifestEntry(manifestKey, absolute);
  }

  /** Verifies one explicitly named manifest entry, including negative fixtures. */
  @SuppressWarnings("unchecked")
  static void verifyManifestEntry(String manifestKey, Path path) {
    Map<String, Object> manifest = (Map<String, Object>) manifest();
    Map<String, Object> expected = null;
    Map<String, Object> files = (Map<String, Object>) manifest.get("files");
    if (files != null) {
      expected = (Map<String, Object>) files.get(manifestKey);
    }
    if (expected == null) {
      List<Map<String, Object>> negatives = (List<Map<String, Object>>) manifest.get("negatives");
      for (Map<String, Object> negative : negatives) {
        if (manifestKey.equals(negative.get("file"))) {
          expected = negative;
          break;
        }
      }
    }
    if (expected == null) {
      throw new AssertionError("fixture " + manifestKey + " has no manifest entry");
    }
    if (!Files.isRegularFile(path)) {
      throw new AssertionError("missing fixture " + manifestKey);
    }
    String expectedSha = (String) expected.get("sha256");
    if (expectedSha == null) {
      throw new AssertionError("fixture " + manifestKey + " has no manifest hash");
    }
    long size;
    long modified;
    try {
      size = Files.size(path);
      FileTime lastModified = Files.getLastModifiedTime(path);
      modified = lastModified.toMillis();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    VerifiedFile cached = VERIFIED.get(path);
    if (cached != null
        && cached.size() == size
        && cached.modifiedMillis() == modified
        && cached.expectedSha256().equals(expectedSha)) {
      return;
    }
    Object expectedSize = expected.get("size");
    if (expectedSize != null && ((Number) expectedSize).longValue() != size) {
      throw new AssertionError("size mismatch for " + manifestKey);
    }
    String actual = sha256(path);
    if (!expectedSha.equals(actual)) {
      throw new AssertionError("hash mismatch for " + manifestKey);
    }
    VERIFIED.put(path.toAbsolutePath().normalize(), new VerifiedFile(size, modified, expectedSha));
  }

  record Opened(Path path, PageFile file, BufferManager cache, RelGroup group, RelTable table)
      implements AutoCloseable {
    @Override
    public void close() {
      try {
        cache.close();
      } finally {
        file.close();
      }
    }
  }
}
