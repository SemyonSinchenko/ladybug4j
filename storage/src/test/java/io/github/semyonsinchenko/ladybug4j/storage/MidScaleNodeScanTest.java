package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Full scans of every mid-scale node table equal the oracle facts recorded in the manifest. */
class MidScaleNodeScanTest {

  @Test
  void everyNodeTableMatchesTheRecordedFacts() {
    Map<String, Object> tables = MidScaleFixtures.object(MidScaleFixtures.manifest(), "nodeTables");
    String before = CsrFixtures.sha256(MidScaleFixtures.root().resolve("mid-scale-db"));
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open();
        MemoryScope scope = MemoryScope.create("mid-scale-node-scan", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
      for (String tableName : tables.keySet()) {
        Map<String, Object> facts = MidScaleFixtures.object(tables, tableName);
        Map<String, Object> columns = MidScaleFixtures.object(facts, "columns");
        NodeTable table = opened.nodeTable(tableName);
        assertEquals(MidScaleFixtures.longValue(facts, "rows"), table.cardinality());
        assertEquals(
            MidScaleFixtures.longValue(facts, "nodeGroups"), table.nodeGroups().numGroups());
        assertTrue(table.nodeGroups().numGroups() >= 3, tableName + " spans several node groups");

        List<String> names = new ArrayList<>(columns.keySet());
        List<Integer> projection = new ArrayList<>();
        projection.add(NodeTable.INTERNAL_ID_COLUMN_ID);
        for (String name : names) {
          projection.add(columnId(table, name));
        }
        long[] nulls = new long[names.size()];
        long[] checksums = new long[names.size()];
        long rows = 0;
        try (NodeTableScanState scan =
                table.scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
            DataChunk chunk =
                DataChunk.create(SystemConfig.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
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
            VectorView ids = chunk.vector(0).view();
            for (int c = 0; c < names.size(); c++) {
              String physical =
                  (String) MidScaleFixtures.object(columns, names.get(c)).get("physical");
              VectorView view = chunk.vector(c + 1).view();
              for (int row = 0; row < view.count(); row++) {
                if (!view.isValid(row)) {
                  nulls[c]++;
                  continue;
                }
                long hash =
                    switch (physical) {
                      case "STRING" ->
                          MidScaleFixtures.fnv1a(
                              view.data(),
                              view.utf8Start(row),
                              view.utf8End(row) - view.utf8Start(row));
                      case "INT64" -> view.getLong(row);
                      default -> view.getInt(row);
                    };
                checksums[c] += MidScaleFixtures.mix(hash, ids.offsetAt(row));
              }
            }
            rows += chunk.rowCount();
          }
          assertTrue(scan.metrics().pageHits() > 0);
        }
        assertEquals(MidScaleFixtures.longValue(facts, "rows"), rows, tableName);
        for (int c = 0; c < names.size(); c++) {
          Map<String, Object> column = MidScaleFixtures.object(columns, names.get(c));
          String where = tableName + "." + names.get(c);
          assertEquals(MidScaleFixtures.longValue(column, "nulls"), nulls[c], where + " nulls");
          assertEquals(
              MidScaleFixtures.checksum(column, "checksum"), checksums[c], where + " checksum");
        }
      }
      Map<String, Object> person = MidScaleFixtures.object(tables, "Person", "columns");
      assertTrue(
          MidScaleFixtures.longValue(MidScaleFixtures.object(person, "city"), "distinctValues")
              <= 64,
          "dictionary-heavy string column");
      assertTrue(
          MidScaleFixtures.longValue(MidScaleFixtures.object(person, "birthday"), "nulls") > 0);
    }
    assertEquals(before, CsrFixtures.sha256(MidScaleFixtures.root().resolve("mid-scale-db")));
  }

  private static int columnId(NodeTable table, String name) {
    for (int id = 0; id < table.columnCount(); id++) {
      if (table.columnName(id).equals(name)) {
        return id;
      }
    }
    throw new AssertionError(table.tableName() + " has no column " + name);
  }
}
