package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.main.client.ClientSession;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.CDataDictionaryProvider;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Requirement "Measured string decode strategy" (storage/native-ladybug), scenario "Batch outlives
 * the pages": string batches own their bytes, so evicting the pages they were decoded from and
 * reusing the freed frames for other pages changes none of their values, neither in a held batch
 * nor in an exported Arrow array that the client has not imported yet.
 */
class StringBatchAfterEvictionTest {

  private static final String STRINGS = "MATCH (p:Person) RETURN p.ID, p.firstName, p.lastName";
  private static final List<String> OTHER_PAGES =
      List.of("MATCH (o:Organisation) RETURN o.name", "MATCH (t:Tag) RETURN t.name");

  @Test
  @Timeout(120)
  void stringBatchesReadTheirValuesAfterTheirPagesAreEvicted() {
    DatabaseOptions options = TestDatabases.options(1, 1L << 30, Duration.ofSeconds(20));
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase(), options);
        Connection connection = database.connect()) {
      List<String> expected = new ArrayList<>();
      try (QueryResult result = connection.query(STRINGS)) {
        for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
          for (int row = 0; row < batch.rowCount(); row++) {
            expected.add(render(batch, row));
          }
          batch.close();
        }
      }
      assertTrue(expected.size() > 1, "the table has rows");

      database.pageCache().evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
      long loadsBefore = database.pageCacheStatus().loads();
      List<ResultBatch> held = new ArrayList<>();
      try {
        try (QueryResult result = connection.query(STRINGS)) {
          for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
            held.add(batch);
          }
          assertTrue(result.awaitProductionEnded(Duration.ofSeconds(30).toNanos()));
        }
        assertTrue(
            database.pageCacheStatus().loads() > loadsBefore,
            "the held batches were decoded from pages read through the cache");
        assertEquals(0, database.pageCacheStatus().outstandingPins());
        database.pageCache().evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
        assertEquals(0, database.pageCacheStatus().residentFrames(), "every page was evicted");

        refillWithOtherPages(database);

        int row = 0;
        for (ResultBatch batch : held) {
          for (int i = 0; i < batch.rowCount(); i++) {
            assertEquals(expected.get(row), render(batch, i), "row " + row);
            row++;
          }
        }
        assertEquals(expected.size(), row);
      } finally {
        for (ResultBatch batch : held) {
          batch.close();
        }
      }
    }
  }

  @Test
  @Timeout(120)
  void exportedStringArraysReadTheirValuesAfterTheirPagesAreEvicted() throws IOException {
    DatabaseOptions options = TestDatabases.options(1, 1L << 30, Duration.ofSeconds(20));
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase(), options);
        BufferAllocator consumer = new RootAllocator()) {
      List<String> expected = new ArrayList<>();
      try (Connection connection = database.connect();
          QueryResult result = connection.query(STRINGS)) {
        for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
          for (int row = 0; row < batch.rowCount(); row++) {
            expected.add(render(batch, row));
          }
          batch.close();
        }
      }
      assertTrue(expected.size() > 1, "the table has rows");

      database.pageCache().evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
      long loadsBefore = database.pageCacheStatus().loads();
      List<ArrowArray> arrays = new ArrayList<>();
      try (ClientSession session = ClientSession.over(database);
          ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
          ArrowSchema schema = ArrowSchema.allocateNew(consumer);
          CDataDictionaryProvider provider = new CDataDictionaryProvider()) {
        long handle = session.prepare(STRINGS, 0);
        session.run(handle);
        session.exportStream(handle, stream.memoryAddress());
        stream.getSchema(schema);
        Schema imported = Data.importSchema(consumer, schema, provider);
        while (true) {
          ArrowArray array = ArrowArray.allocateNew(consumer);
          stream.getNext(array);
          if (array.snapshot().release == 0) {
            array.close();
            break;
          }
          arrays.add(array);
        }
        stream.release();
        assertTrue(
            database.pageCacheStatus().loads() > loadsBefore,
            "the exported arrays were decoded from pages read through the cache");
        assertEquals(0, database.pageCacheStatus().outstandingPins());
        database.pageCache().evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
        assertEquals(0, database.pageCacheStatus().residentFrames(), "every page was evicted");
        refillWithOtherPages(database);

        int row = 0;
        try (VectorSchemaRoot root = VectorSchemaRoot.create(imported, consumer)) {
          while (!arrays.isEmpty()) {
            try (ArrowArray array = arrays.removeFirst()) {
              Data.importIntoVectorSchemaRoot(consumer, array, root, provider);
            }
            for (int i = 0; i < root.getRowCount(); i++) {
              assertEquals(expected.get(row), render(root, i), "row " + row);
              row++;
            }
          }
        }
        assertEquals(expected.size(), row);
      } finally {
        for (ArrowArray array : arrays) {
          array.release();
          array.close();
        }
      }
    }
  }

  /** Loads other tables' pages, so the frames the evicted pages freed hold different bytes. */
  private static void refillWithOtherPages(Database database) {
    try (Connection connection = database.connect()) {
      for (String query : OTHER_PAGES) {
        try (QueryResult other = connection.query(query)) {
          for (ResultBatch batch = other.next(); batch != null; batch = other.next()) {
            batch.close();
          }
        }
      }
    }
    assertTrue(database.pageCacheStatus().residentFrames() > 0, "other pages were loaded");
  }

  private static String render(VectorSchemaRoot root, int row) {
    StringBuilder text = new StringBuilder().append(((BigIntVector) root.getVector(0)).get(row));
    for (int column = 1; column < root.getFieldVectors().size(); column++) {
      LargeVarCharVector strings = (LargeVarCharVector) root.getVector(column);
      text.append('|').append(strings.isNull(row) ? "null" : strings.getObject(row).toString());
    }
    return text.toString();
  }

  private static String render(ResultBatch batch, int row) {
    StringBuilder text = new StringBuilder().append(batch.getLong(row, 0));
    for (int column = 1; column < batch.columnCount(); column++) {
      text.append('|').append(batch.isNull(row, column) ? "null" : batch.getString(row, column));
    }
    return text.toString();
  }
}
