package io.github.semyonsinchenko.ladybug4j.common.vector;

import java.lang.foreign.MemorySegment;

/**
 * The sealed metadata roles of auxiliary vector storage: UTF-8 cursor/data views and named
 * internal-ID component views. Roles are read-only views over buffers owned elsewhere; general
 * nested children are not created.
 *
 * <p>Lifetime: views over batch-local buffers ({@code BATCH_LOCAL}).
 */
public sealed interface AuxiliaryBuffer {

  /** UTF-8 auxiliary storage: int32 offsets, byte data, and the current append cursor. */
  record Utf8Aux(MemorySegment offsets, MemorySegment data, long cursor)
      implements AuxiliaryBuffer {}

  /** Internal-ID auxiliary storage: the named table-ID and offset component views. */
  record IdAux(MemorySegment tableIds, MemorySegment idOffsets) implements AuxiliaryBuffer {}
}
