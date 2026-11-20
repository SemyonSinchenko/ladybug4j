package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.client.ClientSession;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The drain of design D5 of change 102: a multi-batch engine result read to the end and released,
 * and the per-batch allocation of the drain over a long stream.
 */
@Timeout(120)
class ResultDrainTest {

  private static final long BULK_ROWS = 131_080;

  private static Path bulkDatabase() {
    return Path.of(System.getProperty("ladybug4j.rootDir"))
        .resolve("fixtures/native-v49/csr-scan/csr-scan-db/csr-scan-db");
  }

  private static long clientHolders(Database database) {
    long holders = 0;
    for (MemoryStatus.HolderStatus holder : database.memoryStatus().holders()) {
      if (holder.pool() == MemoryPool.CLIENT_RESULTS) {
        holders++;
      }
    }
    return holders;
  }

  @Test
  void aMultiBatchResultIsReadToTheEndAndReleased() {
    DatabaseOptions options =
        DatabaseOptions.defaults().withExecution(ExecutionOptions.withThreads(2));
    long liveBefore = ClientSession.liveExportCount();
    try (Database database = Database.open(bulkDatabase(), options);
        Connection connection = database.connect();
        ResultDrain drain = new ResultDrain()) {
      PreparedStatement statement = connection.prepare("MATCH (b:bulk) RETURN b.id");
      long firstUnordered = 0;
      for (int run = 0; run < 2; run++) {
        QueryResult result = connection.execute(statement);
        drain.drain(result, database);
        assertEquals(BULK_ROWS, drain.rows());
        if (run == 0) {
          firstUnordered = drain.unordered();
        }
        assertEquals(firstUnordered, drain.unordered());
        assertEquals(0, drain.allocatedBytes(), "every imported batch and the stream released");
        assertEquals(liveBefore, ClientSession.liveExportCount(), "no export stays live");
        assertEquals(0, database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes());
        assertEquals(0, clientHolders(database));
      }
    }
  }

  /**
   * A stream of {@code batches} batches of one {@code INT64} and one {@code STRING} column with
   * {@code rows} rows each; the vectors are filled once and re-exported for every batch, so the
   * source allocates nothing per batch.
   */
  private static final class RepeatingReader extends ArrowReader {

    private final int batches;
    private final int rows;
    private int loaded;

    RepeatingReader(BufferAllocator allocator, int batches, int rows) {
      super(allocator);
      this.batches = batches;
      this.rows = rows;
    }

    @Override
    public boolean loadNextBatch() throws IOException {
      if (loaded == 0) {
        VectorSchemaRoot root = getVectorSchemaRoot();
        BigIntVector ids = (BigIntVector) root.getVector(0);
        LargeVarCharVector names = (LargeVarCharVector) root.getVector(1);
        byte[] name = "person name".getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < rows; i++) {
          ids.setSafe(i, i);
          names.setSafe(i, name);
        }
        root.setRowCount(rows);
      }
      return loaded++ < batches;
    }

    @Override
    public long bytesRead() {
      return 0;
    }

    @Override
    protected void closeReadSource() {}

    @Override
    protected Schema readSchema() {
      return new Schema(
          List.of(
              Field.nullable("id", new ArrowType.Int(64, true)),
              Field.nullable("name", ArrowType.LargeUtf8.INSTANCE)));
    }
  }

  /** Heap bytes this thread allocates while {@code drain} reads {@code batches} batches. */
  private static long drainAllocation(ResultDrain drain, int batches, int rows) {
    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long thread = Thread.currentThread().threadId();
    try (BufferAllocator producer = new RootAllocator();
        RepeatingReader reader = new RepeatingReader(producer, batches, rows);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(producer)) {
      Data.exportArrayStream(producer, reader, stream);
      long before = threads.getThreadAllocatedBytes(thread);
      drain.drain(stream);
      long allocated = threads.getThreadAllocatedBytes(thread) - before;
      assertEquals((long) batches * rows, drain.rows());
      return allocated;
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  @Tag("allocation")
  @Test
  void theDrainAllocatesABoundedConstantPerBatch() {
    try (ResultDrain drain = new ResultDrain()) {
      // Warm the import path and the checksum scratch, then measure the slope per batch.
      for (int i = 0; i < 20; i++) {
        drainAllocation(drain, 450, 2048);
      }
      long smallSlope = slope(drain, 64);
      long largeSlope = slope(drain, 2048);
      // The importer builds a few Arrow Java shells per batch; nothing scales with rows.
      long perBatchBound = 16 * 1024;
      assertTrue(smallSlope <= perBatchBound, "per batch of 64 rows: " + smallSlope + " bytes");
      assertTrue(largeSlope <= perBatchBound, "per batch of 2048 rows: " + largeSlope + " bytes");
      assertTrue(
          Math.abs(largeSlope - smallSlope) <= 2 * 1024,
          "per-batch bytes depend on rows: " + smallSlope + " vs " + largeSlope);
      assertEquals(0, drain.allocatedBytes());
    }
  }

  /** The minimum, over a few repetitions, of the extra bytes per batch from 50 to 450 batches. */
  private static long slope(ResultDrain drain, int rows) {
    long best = Long.MAX_VALUE;
    for (int attempt = 0; attempt < 5; attempt++) {
      long few = drainAllocation(drain, 50, rows);
      long many = drainAllocation(drain, 450, rows);
      best = Math.min(best, (many - few) / 400);
    }
    return best;
  }
}
