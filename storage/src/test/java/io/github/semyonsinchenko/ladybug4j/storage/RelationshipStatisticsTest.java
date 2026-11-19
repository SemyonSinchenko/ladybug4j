package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import org.junit.jupiter.api.Test;

/**
 * Native format fact pinned by change 135.8 (design D1): after a native {@code COPY} and checkpoint
 * at v0.22.1, a relationship direction's persisted table statistics carry cardinality 0, one empty
 * HyperLogLog sketch per property column and no value range, while node tables carry all three. So
 * pass estimates for relationship properties cannot come from the persisted statistics; they come
 * from the column chunks' compression metadata. The same holds for the temporal and LDBC benchmark
 * databases (checked when this test was written).
 */
class RelationshipStatisticsTest {

  @Test
  void relationshipDirectionsPersistEmptyStatistics() {
    try (PageFile file = PageFile.open(CsrFixtures.db("csr-scan-db"))) {
      byte[] pageZero;
      try (PageFile.Lease lease = file.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      Catalog catalog = CatalogReader.read(file, header);
      StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
      assertFalse(metadata.relGroups().isEmpty());
      int directions = 0;
      for (StorageMetadata.RelGroupStorage group : metadata.relGroups()) {
        for (StorageMetadata.InnerRelStorage inner : group.inners()) {
          for (StorageMetadata.RelDirectionStorage direction : inner.directions()) {
            StorageMetadata.TableStatsMetadata stats = direction.stats();
            assertEquals(0, stats.cardinality(), direction.sourceLocation());
            for (int column = 0; column < stats.columnCount(); column++) {
              assertNull(stats.ranges().get(column), direction.sourceLocation());
              byte[] sketch = stats.hyperLogLogs().get(column);
              if (sketch != null) {
                for (byte register : sketch) {
                  assertEquals(0, register, direction.sourceLocation());
                }
              }
            }
            directions++;
          }
        }
      }
      assertEquals(8, directions, "four relationship tables, two directions each");
      boolean nodeRange = false;
      for (StorageMetadata.NodeTableStorage node : metadata.nodeTables()) {
        for (StorageMetadata.ColumnRange range : node.stats().ranges()) {
          nodeRange |= range != null;
        }
      }
      assertTrue(nodeRange, "node tables do carry persisted ranges");
    }
  }
}
