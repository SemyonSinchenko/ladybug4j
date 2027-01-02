package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The two upstream LadybugDB cases behind nested relationship properties, over the native {@code
 * nested-rel-db}, against hand-derived values. Issue 1841's triangle reads STRUCT relationship
 * properties through INTERSECT build lists; native {@code v0.22.1} returns wrong INT64 fields and
 * crashes on the STRING field (fixtures/native-v49/provenance/upstream-defects.md). Issue 1637's
 * fixed-size {@code DOUBLE[300]} relationship property exports through the Arrow C stream; the
 * issue's crash is in the Python wheel's row-wise export, and the {@code v0.22.1} C API's chunk
 * export of the same fixture is correct.
 */
@Timeout(300)
class NestedRelUpstreamCasesTest {

  private static final Path DB = NativeFixtures.path("csr-scan/nested-rel-db/nested-rel-db");

  private static final String TRIANGLE =
      "MATCH (a:P)-[e1:K]->(b:P)-[e2:K]->(c:P), (a)-[e3:K]->(c) "
          + "RETURN c.id, e2.st, e3.st, e2.sx, e3.sx ORDER BY c.id";

  @Test
  void triangleStructPropertiesThroughIntersectAreTheStoredValues() {
    // a = 1, b = 2: e2 is 2 -> c with {10c, 1000c}, e3 is 1 -> c with {c, 100c}.
    List<List<String>> expected = new ArrayList<>();
    for (int c = 3; c <= 5; c++) {
      expected.add(
          List.of(
              String.valueOf(c),
              "{a: " + 10 * c + ", b: " + 1000 * c + "}",
              "{a: " + c + ", b: " + 100 * c + "}",
              "{a: " + 10 * c + ", b: b long string value number " + c + "}",
              "{a: " + c + ", b: a long string value number " + c + "}"));
    }
    for (int threads : new int[] {1, 4}) {
      DatabaseOptions options = TestDatabases.options(threads, 1L << 30, Duration.ofSeconds(60));
      // Under degree moments and closure samples this small triangle closes with a hash join; the
      // case reads the struct properties through an intersect, so it plans on native estimates.
      options =
          options.withOptimizerRules(
              options
                  .optimizerRules()
                  .withOptOut("DegreeMomentEstimates")
                  .withOptOut("ClosureSampleEstimates"));
      try (Database database = Database.open(DB, options);
          Connection connection = database.connect();
          QueryResult result = connection.query(TRIANGLE)) {
        assertTrue(result.plan().explain().contains(" INTERSECT "), "the triangle intersects");
        List<List<String>> rows = new ArrayList<>();
        for (ResultBatch next = result.next(); next != null; next = result.next()) {
          try (ResultBatch batch = next) {
            for (int row = 0; row < batch.rowCount(); row++) {
              List<String> values = new ArrayList<>();
              values.add(String.valueOf(batch.getLong(row, 0)));
              for (int c = 1; c < batch.columnCount(); c++) {
                values.add(
                    NativeValueText.render(batch.nestedView(c), row, batch.columnLogicalType(c)));
              }
              rows.add(values);
            }
          }
        }
        assertEquals(expected, rows, threads + " workers");
      }
    }
  }

  @Test
  void threeHundredDoubleArraysExportThroughTheArrowStream() throws Exception {
    long exportBaseline = ArrowCData.liveBlockBytes();
    try (BufferAllocator consumer = new RootAllocator();
        Database database =
            Database.open(DB, TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20)))) {
      int rows = 0;
      try (Connection connection = database.connect();
          ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
        QueryResult result =
            connection.query("MATCH (a:N)-[e:BIG]->(b:N) RETURN e.k, e.v ORDER BY e.k");
        ArrowExport.exportStream(result, database, stream.memoryAddress());
        try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
          VectorSchemaRoot root = reader.getVectorSchemaRoot();
          while (reader.loadNextBatch()) {
            BigIntVector ks = (BigIntVector) root.getVector(0);
            FixedSizeListVector arrays = (FixedSizeListVector) root.getVector(1);
            assertEquals(300, arrays.getListSize());
            Float8Vector values = (Float8Vector) arrays.getDataVector();
            for (int row = 0; row < root.getRowCount(); row++, rows++) {
              long k = ks.get(row);
              assertEquals(rows, k);
              // The recipe: v[j] = k + j / 8, the row k = 5 null and element 7 of k = 3 null.
              assertEquals(k == 5, arrays.isNull(row), "null array k " + k);
              if (k == 5) {
                continue;
              }
              for (int j = 0; j < 300; j++) {
                int at = row * 300 + j;
                if (k == 3 && j == 7) {
                  assertTrue(values.isNull(at), "null element");
                } else {
                  assertEquals(k + j / 8.0, values.get(at), "k " + k + " element " + j);
                }
              }
            }
          }
        }
      }
      assertEquals(12, rows);
      assertEquals(0, ArrowExport.liveExportCount());
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes() != 0
          && System.nanoTime() < deadline) {
        Thread.sleep(1);
      }
      assertEquals(0, database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes());
    }
    assertEquals(exportBaseline, ArrowCData.liveBlockBytes());
  }
}
