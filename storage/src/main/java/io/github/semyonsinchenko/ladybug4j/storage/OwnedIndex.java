package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * A {@link StorageIndex} together with its release authority. Only the owning {@link IndexSlot} (or
 * a rebuild that never published) holds this type; callers outside the package see only the
 * borrowed {@link StorageIndex} and cannot release storage the slot still publishes.
 */
interface OwnedIndex extends StorageIndex {

  /**
   * Idempotently releases process-local storage, at once or, for a pinned rebuilt index, on its
   * last unpin; native indexes own none.
   */
  void release();

  /**
   * The residency word of a rebuilt index; {@code null} for a native index, which owns no memory.
   */
  RebuiltIndexResidency residency();
}
