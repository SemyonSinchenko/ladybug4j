package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * A {@link StorageIndex} together with its release authority. Only the owning {@link IndexSlot} (or
 * a rebuild that never published) holds this type; callers outside the package see only the
 * borrowed {@link StorageIndex} and cannot release storage the slot still publishes.
 */
interface OwnedIndex extends StorageIndex {

  /** Idempotently releases process-local storage; native indexes own none. */
  void release();
}
