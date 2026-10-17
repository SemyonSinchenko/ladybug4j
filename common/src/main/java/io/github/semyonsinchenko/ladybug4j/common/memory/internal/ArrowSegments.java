package io.github.semyonsinchenko.ladybug4j.common.memory.internal;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import org.apache.arrow.memory.ArrowBuf;

/**
 * The audited Arrow-address boundary, relocated from the stage-01 spike by stage 05 and reduced to
 * the smallest possible surface: this class contains the repository's only {@code ArrowBuf
 * .memoryAddress()} call and only raw-address {@code MemorySegment} construction. Source and
 * bytecode checks reject use or reference from anywhere else, and generated code must not reference
 * this package at all. Everything above the memory layer receives only bounded segments and lease
 * handles.
 */
public final class ArrowSegments {

  private ArrowSegments() {}

  /** Takes one additional Arrow reference on {@code buffer}. */
  public static ArrowBuf retain(ArrowBuf buffer) {
    return buffer.getReferenceManager().retain(buffer, buffer.getReferenceManager().getAllocator());
  }

  /**
   * Forms one bounded native segment over {@code buffer}'s live allocation for {@code arena}. The
   * extracted address is never persisted. A zero-length allocation produces an explicit empty
   * segment and never touches an address.
   */
  public static MemorySegment boundedSegment(ArrowBuf buffer, Arena arena) {
    if (buffer.capacity() == 0) {
      return MemorySegment.ofArray(new byte[0]);
    }
    return MemorySegment.ofAddress(buffer.memoryAddress())
        .reinterpret(buffer.capacity(), arena, null);
  }

  /**
   * Extracts one raw buffer address for boundary diagnostics: the Arrow publication wrapper and the
   * round-trip acceptance tests compare it against lease segment addresses to pin buffer identity.
   * The address is extracted only here and never persisted; every other boundary stays on leases
   * and bounded segments.
   */
  public static long addressForDiagnostics(ArrowBuf buffer) {
    return buffer.memoryAddress();
  }
}
