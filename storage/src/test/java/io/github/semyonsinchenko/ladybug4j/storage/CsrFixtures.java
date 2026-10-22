package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Opens a committed CSR fixture relationship group through the production read path. */
final class CsrFixtures {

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
    String databaseName = path.getFileName().toString();
    PendingWalArtifacts.requireClean(path);
    PageFile file = PageFile.open(path);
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
      RelGroup group = RelGroup.open(entry, storage, file, nodeRows, catalog.tableEntriesById());
      if (group.tables().isEmpty()) {
        throw new FormatException(relName + " has no inner relationship table");
      }
      return new Opened(path, file, group, group.tables().get(0));
    } catch (RuntimeException failure) {
      file.close();
      throw failure;
    }
  }

  record Opened(Path path, PageFile file, RelGroup group, RelTable table) implements AutoCloseable {
    @Override
    public void close() {
      file.close();
    }
  }
}
