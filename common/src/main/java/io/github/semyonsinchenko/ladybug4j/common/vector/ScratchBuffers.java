package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;

/**
 * Governed native scratch for layers that hold reusable off-heap state outside vectors, such as
 * storage page frames and decode scratch. Allocation goes through the shared vector allocator and
 * the governor's hard limit like every vector buffer; the returned owner is registered in {@code
 * scope} and released by its {@link MemoryOwner#close()}.
 *
 * <p>Lifetime: stateless factory; each owner lives as long as the state that allocated it.
 */
public final class ScratchBuffers {

  private ScratchBuffers() {}

  /** Allocates {@code bytes} of zeroed {@link MemoryPurpose#SCRATCH} memory. */
  public static MemoryOwner allocate(long bytes, MemoryGovernor governor, MemoryScope scope) {
    MemoryOwner owner =
        MemoryOwner.allocate(
            VectorAllocators.allocator(), bytes, MemoryPurpose.SCRATCH, governor, scope);
    try (var lease = owner.lease()) {
      VectorAllocators.zero(lease.segment());
    } catch (RuntimeException | Error failure) {
      owner.close();
      throw failure;
    }
    return owner;
  }
}
