package io.github.semyonsinchenko.ladybug4j.storage.spi;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;

/**
 * What the engine lends a provider while it opens and for the life of its handle: the database's
 * memory manager, governors for derived structures, the database's memory scope, and the byte
 * sources registered for the database.
 *
 * <p>Lifetime: the database's; the engine closes the governors and the scope after the handle
 * closed.
 */
public interface StorageContext {

  /** The database's memory manager, for page caches and their evictors. */
  MemoryManager memory();

  /**
   * A {@code DERIVED} governor named {@code holderName}, limited to the per-query limit, for state
   * the provider derives from its storage, such as rebuilt indexes.
   */
  MemoryGovernor derivedGovernor(String holderName);

  /** The database's memory scope, under which derived structures register their owners. */
  MemoryScope scope();

  /**
   * The registered byte source serving {@code location}: the provider of its scheme, or of scheme
   * {@code file} for a plain path.
   *
   * @throws IllegalArgumentException when no byte source serves the location's scheme
   */
  ByteSourceProvider byteSource(String location);
}
