package io.github.semyonsinchenko.ladybug4j.common.spill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowStreamReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Change 137, common/spill "Spill files are Arrow IPC streams in the execution layout" and "Spill
 * files are validated before use": every physical form round-trips buffer for buffer, the file is a
 * standard Arrow IPC stream, and a corrupt, truncated or inconsistent file fails with the spill
 * error and leaves no lease.
 */
@Timeout(120)
class SpillFilesTest {

  private static final int ROWS = 37;

  @TempDir Path temp;

  private MemoryMetrics metrics;
  private MemoryGovernor governor;
  private MemoryScope scope;
  private SpillManager manager;
  private SpillDirectory directory;

  @BeforeEach
  void open() {
    metrics = new MemoryMetrics();
    governor = new MemoryGovernor(1L << 30, metrics);
    scope = MemoryScope.create("spill test", ScopeRole.QUERY);
    manager = SpillManager.open(new SpillOptions(temp.resolve("spill"), 0));
    directory = manager.openExecution(1);
  }

  @AfterEach
  void close() {
    directory.close();
    manager.close();
    scope.close();
    assertEquals(0, governor.outstandingBytes(), "every read-back byte is released");
    governor.close();
  }

  /** One column of every physical form, with nulls, over {@code rows} rows. */
  private SpillColumns everyForm(int rows, int skew) {
    SpillColumns columns = new SpillColumns(governor, scope, skew);
    long[] longs = new long[rows];
    boolean[] nulls = new boolean[rows];
    boolean[] bools = new boolean[rows];
    String[] strings = new String[rows];
    long[] tables = new long[rows];
    int[][] lists = new int[rows][];
    int[] counts = new int[rows];
    for (int i = 0; i < rows; i++) {
      longs[i] = i * 0x0102030405L - 7;
      nulls[i] = i % 5 == 3;
      bools[i] = i % 3 == 0;
      strings[i] = i % 7 == 2 ? null : "value " + i + " ü";
      tables[i] = i % 4;
      lists[i] = i % 6 == 1 ? null : new int[] {i, -i, i * i}.clone();
      if (lists[i] != null) {
        lists[i] = java.util.Arrays.copyOf(lists[i], i % 4);
      }
      counts[i] = i % 3;
    }
    columns.fixed(SpillColumns.field("i8", new ArrowType.Int(8, true), "INT8"), 1, longs, nulls);
    columns.fixed(
        SpillColumns.field("u16", new ArrowType.Int(16, false), "UINT16"), 2, longs, nulls);
    columns.fixed(
        SpillColumns.field(
            "date", new ArrowType.Date(org.apache.arrow.vector.types.DateUnit.DAY), "DATE"),
        4,
        longs,
        nulls);
    columns.fixed(SpillColumns.field("i64", new ArrowType.Int(64, true), "INT64"), 8, longs, nulls);
    columns.fixed(
        SpillColumns.field("bool bytes", new ArrowType.Int(8, false), "BOOL"), 1, longs, nulls);
    columns.fixed(
        SpillColumns.field("decimal", new ArrowType.FixedSizeBinary(16), "DECIMAL(30,2)"),
        16,
        longs,
        nulls);
    columns.fixed(
        SpillColumns.field("interval", new ArrowType.FixedSizeBinary(16), "INTERVAL"),
        16,
        longs,
        nulls);
    columns.fixed(
        SpillColumns.field("uint128", new ArrowType.FixedSizeBinary(16), "UINT128"),
        16,
        longs,
        nulls);
    columns.fixed(
        SpillColumns.field(
            "ts",
            new ArrowType.Timestamp(org.apache.arrow.vector.types.TimeUnit.MICROSECOND, null),
            "TIMESTAMP"),
        8,
        longs,
        nulls);
    columns.bits("bool bits", bools, nulls);
    columns.largeUtf8("string", strings);
    columns.internalId("id", longs, tables, nulls);
    columns.list("list", lists);
    long[] flat = new long[rows * 2];
    for (int i = 0; i < flat.length; i++) {
      flat[i] = i;
    }
    columns.fixedList("array", 2, flat);
    columns.struct("struct", longs, nulls);
    columns.map("map", counts);
    columns.denseUnion("union", rows);
    return columns;
  }

  private SpillFile write(SpillColumns columns, long rows, int batches) {
    try (SpillWriter writer = directory.newArrowFile("test", columns.schema(), metrics)) {
      for (int b = 0; b < batches; b++) {
        writer.write(columns.batch(rows));
      }
      return writer.finish();
    }
  }

  @Test
  void everyPhysicalFormRoundTripsBufferForBuffer() {
    for (int skew : new int[] {0, 3}) {
      SpillColumns columns = everyForm(ROWS, skew);
      long copiedBefore = metrics.snapshot().spillCopyBytes();
      SpillFile file = write(columns, ROWS, 2);
      assertEquals(2, file.batchCount());
      assertEquals(2L * ROWS, file.rows());
      assertTrue(metrics.snapshot().spillCopyBytes() > copiedBefore);
      try (SpillReader reader = SpillReader.open(file)) {
        for (int b = 0; b < 2; b++) {
          try (SpillReader.Batch batch = reader.read(b, governor, scope)) {
            assertEquals(ROWS, batch.rows());
            assertEquals(columns.nodes, batch.nodes());
            assertEquals(columns.buffers.size(), batch.buffers().size());
            for (int i = 0; i < columns.buffers.size(); i++) {
              MemorySegment written = columns.buffers.get(i);
              MemorySegment read = batch.buffers().get(i);
              assertEquals(written.byteSize(), read.byteSize(), "buffer " + i);
              assertEquals(-1, written.mismatch(read), "buffer " + i);
              assertEquals(0, read.address() % 8, "buffer " + i + " is 8-byte aligned in its body");
            }
          }
        }
      }
      file.delete();
      columns.close();
    }
    assertEquals(0, manager.usedBytes());
  }

  @Test
  void anEmptyBatchRoundTrips() {
    SpillColumns columns = everyForm(0, 0);
    SpillFile file = write(columns, 0, 1);
    try (SpillReader reader = SpillReader.open(file);
        SpillReader.Batch batch = reader.read(0, governor, scope)) {
      assertEquals(0, batch.rows());
      assertEquals(columns.nodes, batch.nodes());
    }
    columns.close();
  }

  @Test
  void filesAreReadableByArrow() throws IOException {
    SpillColumns columns = everyForm(ROWS, 1);
    SpillFile file = write(columns, ROWS, 3);
    try (RootAllocator allocator = new RootAllocator();
        InputStream in = Files.newInputStream(file.path());
        ArrowStreamReader reader = new ArrowStreamReader(in, allocator)) {
      Schema schema = reader.getVectorSchemaRoot().getSchema();
      assertEquals(columns.schema(), schema);
      int batches = 0;
      while (reader.loadNextBatch()) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        assertEquals(ROWS, root.getRowCount());
        assertEquals("value 1 ü", root.getVector("string").getObject(1).toString());
        batches++;
      }
      assertEquals(3, batches);
    }
    columns.close();
  }

  @Test
  void aFlippedBodyByteFailsTheChecksum() throws IOException {
    SpillColumns columns = everyForm(ROWS, 0);
    SpillFile file = write(columns, ROWS, 1);
    columns.close();
    SpillFile.Message message = file.messages().get(0);
    try (FileChannel channel =
        FileChannel.open(file.path(), StandardOpenOption.WRITE, StandardOpenOption.READ)) {
      java.nio.ByteBuffer one = java.nio.ByteBuffer.allocate(1);
      long at = message.bodyOffset() + message.bodyLength() / 2;
      channel.read(one, at);
      one.flip();
      byte flipped = (byte) (one.get(0) ^ 0x10);
      channel.write(java.nio.ByteBuffer.wrap(new byte[] {flipped}), at);
    }
    assertFailsLeavingNoLease(file, "checksum");
  }

  @Test
  void aTruncatedFileFails() throws IOException {
    SpillColumns columns = everyForm(ROWS, 0);
    SpillFile file = write(columns, ROWS, 1);
    columns.close();
    SpillFile.Message message = file.messages().get(0);
    try (FileChannel channel = FileChannel.open(file.path(), StandardOpenOption.WRITE)) {
      channel.truncate(message.bodyOffset() + message.bodyLength() / 2);
    }
    assertFailsLeavingNoLease(file, "outside the file");
  }

  @Test
  void aBufferShorterThanItsFieldNeedsFails() {
    // Well-formed IPC with a valid checksum, but the node claims more rows than the buffer holds.
    SpillColumns columns = new SpillColumns(governor, scope, 0);
    columns.fixed(
        SpillColumns.field("i64", new ArrowType.Int(64, true), "INT64"),
        8,
        new long[] {1, 2, 3},
        new boolean[3]);
    SpillBatch lying =
        new SpillBatch(100, List.of(new SpillBatch.FieldNode(100, 0)), columns.buffers);
    SpillFile file;
    try (SpillWriter writer = directory.newArrowFile("lying", columns.schema(), metrics)) {
      writer.write(lying);
      file = writer.finish();
    }
    columns.close();
    assertFailsLeavingNoLease(file, "values buffer of 24 bytes, needs 800");
  }

  @Test
  void decreasingOffsetsFail() {
    SpillColumns columns = new SpillColumns(governor, scope, 0);
    columns.largeUtf8("s", new String[] {"ab", "cd", "ef"});
    MemorySegment offsets = columns.buffers.get(1);
    offsets.set(java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED, 16, 5L);
    offsets.set(java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED, 8, 6L);
    SpillFile file = write(columns, 3, 1);
    columns.close();
    assertFailsLeavingNoLease(file, "offsets decreasing");
  }

  @Test
  void validityBitsPastTheRowsFail() {
    SpillColumns columns = new SpillColumns(governor, scope, 0);
    boolean[] nulls = {false, true, false};
    columns.fixed(
        SpillColumns.field("i64", new ArrowType.Int(64, true), "INT64"), 8, new long[3], nulls);
    MemorySegment validity = columns.buffers.get(0);
    validity.set(java.lang.foreign.ValueLayout.JAVA_BYTE, 0, (byte) 0b1000_0101);
    SpillFile file = write(columns, 3, 1);
    columns.close();
    assertFailsLeavingNoLease(file, "validity bits set past");
  }

  private void assertFailsLeavingNoLease(SpillFile file, String expected) {
    long before = governor.outstandingBytes();
    try (SpillReader reader = SpillReader.open(file)) {
      SpillException failure =
          assertThrows(SpillException.class, () -> reader.read(0, governor, scope));
      assertTrue(failure.getMessage().contains(expected), failure.getMessage());
    }
    assertEquals(before, governor.outstandingBytes());
  }

  @Test
  void aFailedWriterLeavesNoFile() {
    SpillColumns columns = everyForm(ROWS, 0);
    Path path;
    try (SpillWriter writer = directory.newArrowFile("partial", columns.schema(), metrics)) {
      writer.write(columns.batch(ROWS));
      path = writer.path();
      assertTrue(Files.exists(path));
    }
    assertFalse(Files.exists(path));
    assertEquals(0, manager.usedBytes());
    columns.close();
  }

  @Test
  void spillCopiesAreCountedUnderTheirReason() {
    SpillColumns columns = everyForm(ROWS, 0);
    long before = metrics.snapshot().spillCopyBytes();
    SpillFile file = write(columns, ROWS, 1);
    long written = metrics.snapshot().spillCopyBytes() - before;
    assertEquals(file.messages().get(0).bodyLength(), written);
    try (SpillReader reader = SpillReader.open(file);
        SpillReader.Batch batch = reader.read(0, governor, scope)) {
      assertEquals(2 * written, metrics.snapshot().spillCopyBytes() - before);
      assertEquals(CopyReason.SPILL, CopyReason.valueOf("SPILL"));
    }
    columns.close();
  }
}
