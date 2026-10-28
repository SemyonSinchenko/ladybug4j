package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Regression coverage for native 64-bit values whose bit width spans several 32-bit fields. */
class NodeScanWideBitpackingTest {

  @Test
  void bitpackedInt64MaxDecodesWithoutTruncation() {
    try (MemoryScope scope = MemoryScope.create("wide-bitpacking", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(256L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.openAt(
              IndexFixtures.database(), governor, scope, IndexCapabilities.CLOSED)) {
        NodeTable comment = opened.table("Comment");
        try (NodeTableScanState scan = TestReads.scan(comment, List.of(1))) {
          DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          chunk.setVector(
              0,
              ValueVector.allocate(
                  scan.vectorLayouts().get(0), chunk.capacity(), chunk.state(), governor, scope));
          List<Long> values = new ArrayList<>();
          try {
            while (scan.next(chunk)) {
              for (int row = 0; row < chunk.rowCount(); row++) {
                values.add(chunk.vector(0).getLong(row));
              }
            }
          } finally {
            chunk.close();
          }
          assertEquals(
              List.of(0L, 1L, 17L, 17L, 1000L, Long.MAX_VALUE, -5L, Long.MIN_VALUE), values);
        }
      }
    }
  }
}
