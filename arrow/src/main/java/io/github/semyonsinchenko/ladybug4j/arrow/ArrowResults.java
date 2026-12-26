package io.github.semyonsinchenko.ladybug4j.arrow;

import io.github.semyonsinchenko.ladybug4j.api.QueryResult;
import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.ipc.ArrowReader;

/**
 * Query results as Arrow Java readers. The result's batches cross through the engine's Arrow C
 * stream export and Arrow Java's C importer: each vector wraps the engine's buffers without a copy,
 * and Arrow Java releases them through the stream's callbacks, never by owning them.
 */
public final class ArrowResults {

  private ArrowResults() {}

  /**
   * Hands {@code result}'s rows to an Arrow reader allocated from {@code allocator}. The reader
   * then owns the rows: closing it releases the stream and ends the query. Call it at most once per
   * result.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.api.ClientException as {@link
   *     QueryResult#exportArrowStream} does; a failed call closes the result
   */
  public static ArrowReader reader(QueryResult result, BufferAllocator allocator) {
    if (allocator == null) {
      throw new IllegalArgumentException("allocator is null");
    }
    try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(allocator)) {
      result.exportArrowStream(ArrowCData.streamStruct(stream.memoryAddress()));
      try {
        // The import moves the stream into a struct the reader owns.
        return Data.importArrayStream(allocator, stream);
      } catch (RuntimeException | Error importFailure) {
        stream.release();
        throw importFailure;
      }
    }
  }
}
