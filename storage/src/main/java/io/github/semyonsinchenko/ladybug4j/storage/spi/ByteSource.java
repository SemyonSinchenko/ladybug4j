package io.github.semyonsinchenko.ladybug4j.storage.spi;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * The bytes of one storage object, opened read-only by a {@link ByteSourceProvider}: positioned
 * reads into caller memory, the size seen at open, and an optional shared lock.
 *
 * <p>Ownership: the opener closes the source once; reads never overlap or follow {@link #close()},
 * which the opener guarantees, as the page file does with its lease accounting. The source never
 * owns or retains the caller's buffers.
 *
 * <p>Threading: positioned reads share no position and may run on several threads at once; lock
 * calls are serialized by the caller.
 */
public interface ByteSource extends AutoCloseable {

  /** The object's size in bytes, read once at open. */
  long sizeBytes();

  /**
   * Reads up to {@code dest.remaining()} bytes at {@code offset} into the direct buffer {@code
   * dest}, looping until it is full or the object ends; the buffer's position and limit are not
   * changed. The buffer may be reused native frame memory the caller governs.
   *
   * @return the bytes read; less than requested only at the end of the object
   * @throws IOException when the read fails or the source is closed
   */
  long read(ByteBuffer dest, long offset) throws IOException;

  /** Reads up to {@code length} bytes at {@code offset} into {@code dest} at {@code destOffset}. */
  long read(byte[] dest, int destOffset, int length, long offset) throws IOException;

  /**
   * Tries to take a shared whole-object lock without waiting, so no writer that honours the lock
   * changes the object while it is held. Returns whether it is held; {@code false} by default, for
   * sources without locks.
   *
   * @throws IOException when the source is closed
   */
  default boolean tryLockShared() throws IOException {
    return false;
  }

  /** Releases the shared lock; a no-op when none is held. */
  default void unlock() throws IOException {}

  /** Idempotently closes the source. */
  @Override
  void close() throws IOException;
}
