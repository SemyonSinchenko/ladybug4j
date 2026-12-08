package io.github.semyonsinchenko.ladybug4j.common.spill;

/**
 * The disk space that spill files draw from: the database's spill quota and the usable space of the
 * spill directory's file store. A writer reserves each message's bytes before it writes them, and a
 * deleted file returns its bytes.
 */
interface SpillSpace {

  /**
   * Reserves {@code bytes} of spill space.
   *
   * @throws SpillException naming the quota or the disk when the bytes do not fit; nothing changed
   */
  void reserve(long bytes);

  /** Returns {@code bytes} reserved earlier; non-blocking and callable from any thread. */
  void release(long bytes);
}
