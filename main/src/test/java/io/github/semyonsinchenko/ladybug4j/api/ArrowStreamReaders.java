package io.github.semyonsinchenko.ladybug4j.api;

import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.ipc.ArrowReader;

/** Reads a result as an Arrow Java consumer would: allocate the stream struct, export, import. */
final class ArrowStreamReaders {

  private ArrowStreamReaders() {}

  static ArrowReader reader(QueryResult result, BufferAllocator allocator) {
    try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(allocator)) {
      result.exportArrowStream(ArrowCData.streamStruct(stream.memoryAddress()));
      return Data.importArrayStream(allocator, stream);
    }
  }
}
