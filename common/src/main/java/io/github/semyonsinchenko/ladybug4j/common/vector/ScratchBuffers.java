package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import java.lang.foreign.MemorySegment;

/**
 * Governed native scratch for layers that hold reusable off-heap state outside vectors, such as
 * storage page frames and decode scratch. Allocation goes through the shared vector allocator and
 * the governor's hard limit like every vector buffer; the returned owner and lease are registered
 * in {@code scope}, and the caller closes the lease, then the owner.
 *
 * <p>Lifetime: stateless factory; each owner lives as long as the state that allocated it.
 */
public final class ScratchBuffers {

  private ScratchBuffers() {}

  /**
   * A zeroed scratch allocation: its owner and the lease the bytes were zeroed through, registered
   * in the owner's scope. The caller holds both and closes the lease, then the owner; a caller that
   * needs only the owner closes the lease at once.
   */
  public record Allocation(MemoryOwner owner, BufferLease lease) {

    /** The lease's bounded segment over the whole allocation. */
    public MemorySegment segment() {
      return lease.segment();
    }
  }

  /**
   * Allocates {@code bytes} of zeroed {@link MemoryPurpose#SCRATCH} memory and returns its owner
   * with the lease it was zeroed through. On failure nothing stays allocated or reserved.
   */
  public static Allocation allocate(long bytes, MemoryGovernor governor, MemoryScope scope) {
    return zeroed(
        MemoryOwner.allocate(
            VectorAllocators.allocator(), bytes, MemoryPurpose.SCRATCH, governor, scope));
  }

  /**
   * Allocates {@code bytes} of zeroed memory for {@code purpose} under {@code governor}, registered
   * in {@code scope}, and returns only its owner: the memory lent to storage providers. On failure
   * nothing stays allocated or reserved.
   */
  public static MemoryOwner allocateOwner(
      long bytes, MemoryPurpose purpose, MemoryGovernor governor, MemoryScope scope) {
    MemoryOwner owner =
        MemoryOwner.allocate(VectorAllocators.allocator(), bytes, purpose, governor, scope);
    // A region member was zeroed when the region handed it out.
    if (!owner.isRegionMember()) {
      try (BufferLease lease = owner.lease()) {
        VectorAllocators.zero(lease.segment());
      } catch (RuntimeException | Error failure) {
        owner.close();
        throw failure;
      }
    }
    return owner;
  }

  /**
   * Allocates {@code bytes} of {@link MemoryPurpose#SCRATCH} memory like {@link #allocate} without
   * zeroing it (a region member still arrives zeroed): the caller zeroes every byte it reads before
   * writing, such as a hash-table chunk whose value columns each append overwrites. With assertions
   * on (every test run) the bytes are filled with a nonzero pattern, so a caller that reads a byte
   * it did not zero or write sees garbage. On failure nothing stays allocated or reserved.
   */
  public static Allocation allocateUnzeroed(
      long bytes, MemoryGovernor governor, MemoryScope scope) {
    MemoryOwner owner =
        MemoryOwner.allocate(
            VectorAllocators.allocator(), bytes, MemoryPurpose.SCRATCH, governor, scope);
    try {
      BufferLease lease = owner.lease();
      assert poisoned(lease.segment());
      return new Allocation(owner, lease);
    } catch (RuntimeException | Error failure) {
      owner.close();
      throw failure;
    }
  }

  private static boolean poisoned(MemorySegment segment) {
    segment.fill((byte) 0xA5);
    return true;
  }

  /**
   * Allocates like {@link #allocate} the replacement of scratch that grew; see {@link
   * MemoryOwner#allocateGrown}.
   */
  public static Allocation allocateGrown(long bytes, MemoryGovernor governor, MemoryScope scope) {
    return zeroed(
        MemoryOwner.allocateGrown(
            VectorAllocators.allocator(), bytes, MemoryPurpose.SCRATCH, governor, scope));
  }

  /**
   * Allocates {@code bytes} of spillable {@link MemoryPurpose#DATA} memory outside any execution
   * region ({@link MemoryOwner#allocateSpillable}) and returns its owner with a lease, without
   * zeroing: the caller, such as a spill reader, overwrites every byte before any is read. On
   * failure nothing stays allocated or reserved.
   */
  public static Allocation allocateSpillable(
      long bytes, MemoryGovernor governor, MemoryScope scope) {
    MemoryOwner owner =
        MemoryOwner.allocateSpillable(
            VectorAllocators.allocator(), bytes, MemoryPurpose.DATA, governor, scope);
    try {
      return new Allocation(owner, owner.lease());
    } catch (RuntimeException | Error failure) {
      owner.close();
      throw failure;
    }
  }

  private static Allocation zeroed(MemoryOwner owner) {
    BufferLease lease = null;
    try {
      lease = owner.lease();
      // A region member was zeroed when the region handed it out.
      if (!owner.isRegionMember()) {
        VectorAllocators.zero(lease.segment());
      }
      return new Allocation(owner, lease);
    } catch (RuntimeException | Error failure) {
      try {
        if (lease != null) {
          lease.close();
        }
      } catch (RuntimeException | Error cleanup) {
        failure.addSuppressed(cleanup);
      } finally {
        owner.close();
      }
      throw failure;
    }
  }
}
