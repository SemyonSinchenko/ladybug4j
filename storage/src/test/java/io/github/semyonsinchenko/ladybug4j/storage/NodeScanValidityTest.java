package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Null side-chunks decode straight into Arrow validity: validity equals the negated native markers,
 * null-free morsels report no nulls, tails past the row count are zero, and storage decode builds
 * no per-row internal-ID objects.
 */
class NodeScanValidityTest {

  @Test
  void validityMatchesTheOracleAndNullFreeMorselsReportNoNulls() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person");
        MemoryScope scope = MemoryScope.create("validity", ScopeRole.QUERY)) {
      NodeTable table = opened.table();
      NodeScanFixtures.Capture capture =
          NodeScanFixtures.capture("scan-db/full-projection-person.txt");
      List<Integer> projection = List.of(0, 1, 2, 3, 4, 5, 6);
      MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
      int row = 0;
      int nullFreeMorselColumns = 0;
      int nullBearingMorselColumns = 0;
      try (NodeTableScanState scan =
              table.scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
          DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        for (int slot = 0; slot < projection.size(); slot++) {
          chunk.setVector(
              slot,
              ValueVector.allocate(
                  scan.vectorLayouts().get(slot),
                  chunk.capacity(),
                  chunk.state(),
                  governor,
                  scope));
        }
        while (scan.next(chunk)) {
          int rows = chunk.rowCount();
          for (int slot = 0; slot < projection.size(); slot++) {
            ValueVector vector = chunk.vector(slot);
            VectorView view = vector.view();
            boolean morselHasNull = false;
            for (int i = 0; i < rows; i++) {
              boolean expectedNull = capture.rows().get(row + i)[slot + 1] == null;
              morselHasNull |= expectedNull;
              assertEquals(!expectedNull, view.isValid(i), "slot " + slot + " row " + (row + i));
            }
            if (morselHasNull) {
              assertTrue(vector.mayHaveNulls());
              nullBearingMorselColumns++;
            } else {
              assertFalse(vector.mayHaveNulls(), "null-free morsel of slot " + slot);
              nullFreeMorselColumns++;
            }
            long capacityBits = vector.validityData().byteSize() << 3;
            for (long bit = rows; bit < Math.min(capacityBits, rows + 192L); bit++) {
              assertFalse(Validity.isValid(vector.validityData(), bit), "tail bit " + bit);
            }
          }
          row += rows;
        }
      }
      assertEquals(10000, row);
      assertTrue(nullFreeMorselColumns > 0 && nullBearingMorselColumns > 0);
    }
  }

  @Test
  void storageDecodeConstructsNoInternalIdObjects() throws Exception {
    Path sources = Path.of("src/main/java/io/github/semyonsinchenko/ladybug4j/storage");
    try (Stream<Path> files = Files.walk(sources)) {
      List<Path> offenders =
          files
              .filter(path -> path.toString().endsWith(".java"))
              .filter(path -> read(path).contains("new InternalId("))
              .toList();
      assertEquals(List.of(), offenders);
    }
  }

  private static String read(Path path) {
    try {
      return Files.readString(path);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }
}
