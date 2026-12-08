package io.github.semyonsinchenko.ladybug4j.common.memory;

/**
 * Frees spillable memory of a query on the calling thread when one of its reservations is denied,
 * before the governor fails at its limit or waits for the budget (change 137). The hook writes
 * sealed, unpinned runs to spill files and releases their bytes; it never reserves memory, never
 * waits for another thread to spill, and is called again on every poll of a budget wait.
 */
public interface SpillHook {

  /**
   * Spills runs until about {@code bytes} were released or nothing spillable is left.
   *
   * @return the bytes released; 0 when nothing could be spilled
   */
  long free(long bytes);
}
