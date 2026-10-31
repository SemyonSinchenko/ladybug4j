package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import java.lang.foreign.MemorySegment;

/**
 * The append-only byte storage of out-of-line {@code MIN} and {@code MAX} string state: the data
 * buffers an Arrow {@code Utf8View} view references by {@code (buffer index, offset)}. Native
 * counterpart: the aggregate hash table's {@code InMemOverflowBuffer}. Appending never moves stored
 * bytes, so a view stays valid until the store is released; a replaced value's bytes stay as
 * garbage until then.
 *
 * <p>Implementations lease their buffers from the query governor and belong to one hash-table
 * partition of one worker; only one thread uses a store at a time.
 */
public interface ByteStore {

  /** The buffer at {@code index}, as returned by {@link #append}. */
  MemorySegment buffer(int index);

  /**
   * Copies {@code length} bytes from {@code source} at {@code offset} and returns where they now
   * live: the buffer index in the high 32 bits and the byte offset in the low 32 bits.
   */
  long append(MemorySegment source, long offset, int length);

  /** Counts {@code bytes} stored bytes that a replaced value left unreachable. */
  void addGarbage(long bytes);
}
