package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import java.lang.foreign.MemorySegment;

/**
 * The append-only byte storage of out-of-line aggregate state: the data buffers an Arrow {@code
 * Utf8View} view of a {@code MIN} or {@code MAX} string references by {@code (buffer index,
 * offset)}, and the element nodes of {@code COLLECT} lists. Native counterpart: the aggregate hash
 * table's {@code InMemOverflowBuffer}. Appending never moves stored bytes, so a view stays valid
 * until the store is released; a replaced value's bytes stay as garbage until then.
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

  /**
   * Reserves {@code length} contiguous bytes, whose content is unspecified until the caller writes
   * them, and returns where they live, as {@link #append} does.
   */
  long allocate(int length);

  /** Counts {@code bytes} stored bytes that a replaced value left unreachable. */
  void addGarbage(long bytes);
}
