package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ProviderMemory;

/**
 * The engine's {@link ProviderMemory}: a governor and the scope its buffers register in. The
 * built-in sources unwrap it once per scan open to reach the governor and scope directly.
 *
 * <p>Lifetime: borrows both; the lender closes them.
 */
public record GovernedMemory(MemoryGovernor governor, MemoryScope scope) implements ProviderMemory {

  public GovernedMemory {
    if (governor == null || scope == null) {
      throw new IllegalArgumentException("governor and scope are required");
    }
  }

  @Override
  public MemoryOwner allocate(long bytes, MemoryPurpose purpose) {
    if (bytes < 0) {
      throw new IllegalArgumentException("negative allocation size " + bytes);
    }
    return ScratchBuffers.allocateOwner(bytes, purpose, governor, scope);
  }

  /**
   * The engine memory behind {@code memory}.
   *
   * @throws IllegalArgumentException for {@code null} or memory the engine did not lend
   */
  public static GovernedMemory of(ProviderMemory memory) {
    if (memory instanceof GovernedMemory governed) {
      return governed;
    }
    throw new IllegalArgumentException(
        memory == null
            ? "provider memory is required"
            : "provider memory not lent by this engine: " + memory.getClass().getName());
  }
}
