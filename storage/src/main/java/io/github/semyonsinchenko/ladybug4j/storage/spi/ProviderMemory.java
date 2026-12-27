package io.github.semyonsinchenko.ladybug4j.storage.spi;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;

/**
 * Governed native memory the engine lends a storage provider: for one scan, degree or count helper,
 * or index probe context, or, from {@link StorageContext#derivedMemory}, for state the provider
 * derives while it opens.
 *
 * <p>Lifetime: the engine's. Buffers allocated here count against the lender's limit; the caller
 * closes each returned owner, and whatever is still open when the lender's scope closes is reported
 * as a leak. A provider must not retain the handle beyond the call or object it was given for.
 */
public interface ProviderMemory {

  /**
   * Allocates {@code bytes} of zeroed native memory for {@code purpose}, reserving it from the
   * lender's limit first.
   *
   * @throws IllegalArgumentException for a negative size
   * @throws MemoryLimitExceededException when the limit cannot admit the bytes, also when the
   *     database budget wait times out
   */
  MemoryOwner allocate(long bytes, MemoryPurpose purpose) throws MemoryLimitExceededException;
}
