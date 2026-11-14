package io.github.semyonsinchenko.ladybug4j.benchmark;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.client.ArrowExport;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;

/**
 * Drains one execution's result through the Arrow C Data stream, the boundary a Python client sees
 * (design D5 of change 102): exports the result into a stream this drain allocates, imports it in
 * the same JVM, reads every batch to the end with the checksum, and releases every batch and the
 * stream. Creates no object per row or value.
 *
 * <p>Lifetime: one per worker; owns its consumer allocator until {@link #close()}. Not thread-safe.
 */
final class ResultDrain implements AutoCloseable {

  private final BufferAllocator allocator = new RootAllocator();
  private final ResultChecksum checksum = new ResultChecksum();
  private long firstBatchNanoTime;

  /**
   * Exports {@code result}, which {@code database} produced, and reads it to the end. The drain
   * owns {@code result} from the call on and leaves nothing of it live.
   *
   * @throws UncheckedIOException when the stream reports a failure of the execution
   */
  void drain(QueryResult result, Database database) {
    boolean[] decimals = new boolean[result.columnCount()];
    for (int c = 0; c < decimals.length; c++) {
      decimals[c] = result.columnLogicalType(c).id() == LogicalTypeId.DECIMAL;
    }
    try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(allocator)) {
      try {
        ArrowExport.exportStream(result, database, stream.memoryAddress());
      } catch (RuntimeException | Error failure) {
        try {
          result.close();
        } catch (RuntimeException closeFailure) {
          failure.addSuppressed(closeFailure);
        }
        throw failure;
      }
      drain(stream, decimals);
    }
  }

  /**
   * Imports the exported {@code stream}, which has no decimal columns, and reads it to the end;
   * releases it either way.
   */
  void drain(ArrowArrayStream stream) {
    drain(stream, new boolean[0]);
  }

  private void drain(ArrowArrayStream stream, boolean[] decimals) {
    checksum.reset(decimals);
    try (ArrowReader reader = Data.importArrayStream(allocator, stream)) {
      VectorSchemaRoot root = reader.getVectorSchemaRoot();
      boolean more = reader.loadNextBatch();
      firstBatchNanoTime = System.nanoTime();
      while (more) {
        checksum.add(root);
        more = reader.loadNextBatch();
      }
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  /**
   * The {@link System#nanoTime} at which the last drained result's first batch arrived, or its
   * stream ended without a batch.
   */
  long firstBatchNanoTime() {
    return firstBatchNanoTime;
  }

  /** The rows of the last drained result. */
  long rows() {
    return checksum.rows();
  }

  /** The order-sensitive checksum of the last drained result. */
  long ordered() {
    return checksum.ordered();
  }

  /** The order-insensitive checksum of the last drained result. */
  long unordered() {
    return checksum.unordered();
  }

  /** The consumer bytes still allocated; zero between executions. */
  long allocatedBytes() {
    return allocator.getAllocatedMemory();
  }

  @Override
  public void close() {
    allocator.close();
  }
}
