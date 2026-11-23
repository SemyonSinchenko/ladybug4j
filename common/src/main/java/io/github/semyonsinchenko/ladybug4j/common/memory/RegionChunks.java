package io.github.semyonsinchenko.ladybug4j.common.memory;

import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;

/** Reserving and allocating one region chunk; shared by the execution and result-stream regions. */
final class RegionChunks {

  private RegionChunks() {}

  /**
   * Reserves the allocator's rounded size for {@code bytes} through {@code credit} when it is not
   * {@code null}, else through {@code governor}, allocates the chunk, and commits the reservation.
   * The caller owns the returned chunk and its committed bytes ({@code capacity()}).
   *
   * @throws RegionChunkDenied if the limit or the budget denies the chunk; nothing changed
   */
  static ArrowBuf draw(
      MemoryGovernor governor, BufferAllocator allocator, long bytes, WorkerMemoryCredit credit) {
    long target = allocator.getRoundingPolicy().getRoundedSize(bytes);
    try {
      if (credit != null) {
        credit.reserve(target);
      } else {
        governor.reserve(target);
      }
    } catch (MemoryLimitExceededException denied) {
      // A request smaller than a chunk may still fit the limit as an owner allocation of its own;
      // the caller falls back, and an owner allocation that does not fit is denied as before.
      throw new RegionChunkDenied(denied);
    }
    ArrowBuf chunk;
    try {
      chunk = allocator.buffer(target);
    } catch (RuntimeException | Error failure) {
      governor.abandonReservation(target);
      throw failure;
    }
    if (chunk.capacity() != target) {
      chunk.close();
      governor.abandonReservation(target);
      throw new IllegalStateException(
          "allocator handed out "
              + chunk.capacity()
              + " bytes for a region chunk of "
              + target
              + " bytes");
    }
    governor.commitReservation(target);
    return chunk;
  }

  /**
   * Drops every chunk's Arrow reference; the first failure is returned with later ones suppressed.
   */
  static RuntimeException closeAll(Iterable<ArrowBuf> chunks) {
    RuntimeException failure = null;
    for (ArrowBuf chunk : chunks) {
      try {
        chunk.close();
      } catch (RuntimeException closeFailure) {
        if (failure == null) {
          failure = closeFailure;
        } else {
          failure.addSuppressed(closeFailure);
        }
      }
    }
    return failure;
  }
}
