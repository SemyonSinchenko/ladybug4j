package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Session tables written into export-owned Arrow buffers and read back with Arrow Java. */
class TableExportTest {

  private MemoryManager memory;

  @BeforeEach
  void openBudget() {
    memory = new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(5));
  }

  @AfterEach
  void everythingReturned() {
    assertEquals(0, memory.status().pool(MemoryPool.CLIENT_RESULTS).currentBytes());
    assertEquals(List.of(), memory.close());
  }

  private ClientTable roundTrip(ClientTable table) {
    return ArrowStreams.table(
        address -> {
          ResultStream reader = TableExport.stream(table, "test", memory);
          ArrowCData.exportStream(reader, ArrowCData.streamStruct(address));
          reader.export().commit();
          assertTrue(
              memory.status().pool(MemoryPool.CLIENT_RESULTS).currentBytes() > 0
                  || table.rowCount() == 0,
              "the table's bytes are held until release");
        });
  }

  @Test
  void int64BoolAndStringColumnsWithNullCellsRoundTrip() {
    int rows = 70;
    long[] longs = new long[rows];
    boolean[] bools = new boolean[rows];
    String[] strings = new String[rows];
    for (int i = 0; i < rows; i++) {
      longs[i] = i * 31L - 1_000;
      bools[i] = i % 3 == 1;
      strings[i] = i % 4 == 2 ? null : (i % 9 == 0 ? "" : "row " + i + " ✓");
    }
    ClientTable table =
        new ClientTable(
            List.of(
                ClientTable.Column.int64s("value", longs),
                ClientTable.Column.bools("flag", bools),
                ClientTable.Column.strings("text", strings)));
    assertEquals(table, roundTrip(table));
  }

  @Test
  void aTableWithoutRowsAllocatesNothingAndYieldsOnlyItsSchema() {
    ClientTable table =
        new ClientTable(
            List.of(
                ClientTable.Column.int64s("value", new long[0]),
                ClientTable.Column.strings("text", new String[0])));
    assertEquals(table, roundTrip(table));
    assertEquals(0, memory.status().pool(MemoryPool.CLIENT_RESULTS).highWaterBytes());
  }

  @Test
  void validityTailsAreZero() throws IOException {
    int rows = 13;
    String[] strings = new String[rows];
    strings[0] = "a";
    ClientTable table =
        new ClientTable(
            List.of(
                ClientTable.Column.int64s("value", new long[rows]),
                ClientTable.Column.bools("flag", new boolean[rows]),
                ClientTable.Column.strings("text", strings)));
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      ResultStream reader = TableExport.stream(table, "test", memory);
      ArrowCData.exportStream(reader, ArrowCData.streamStruct(stream.memoryAddress()));
      reader.export().commit();
      try (ArrowReader imported = Data.importArrayStream(consumer, stream)) {
        assertTrue(imported.loadNextBatch());
        for (FieldVector vector : imported.getVectorSchemaRoot().getFieldVectors()) {
          byte last = vector.getValidityBuffer().getByte(1);
          assertEquals(0, (last & 0xFF) >>> (rows - 8), vector.getName() + " tail bits");
        }
        assertEquals(12, imported.getVectorSchemaRoot().getVector("text").getNullCount());
        assertFalse(imported.loadNextBatch());
      }
    }
  }
}
