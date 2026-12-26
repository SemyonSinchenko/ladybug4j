package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.NativeBuffer;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * Splits the cost of one {@link ScratchBuffers#allocate} plus close into Arrow allocate and free
 * alone, the shared arena an {@code OWNER}-mode owner opens and closes, owner allocate and free,
 * first-touch page faults (one store per 4 KiB page), the full zero fill of a fresh buffer, and the
 * zero fill of an already touched buffer. The 1 MiB size is the rounded default aggregate
 * directory; 16 KiB is a small directory.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class ScratchAllocationBenchmark {

  private static final long PAGE_BYTES = 4096;

  @Param({"16384", "1048576"})
  public long bytes;

  private MemoryGovernor governor;
  private MemoryScope scope;
  private MemoryOwner touched;
  private BufferLease touchedLease;
  private MemorySegment touchedSegment;

  @Setup(Level.Trial)
  public void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("bench", ScopeRole.WORKER);
    ScratchBuffers.Allocation scratch = ScratchBuffers.allocate(bytes, governor, scope);
    touched = scratch.owner();
    touchedLease = scratch.lease();
    touchedSegment = touchedLease.segment();
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    touchedLease.close();
    touched.close();
    scope.close();
  }

  /** Arrow bookkeeping plus {@code malloc} and {@code free}, without an owner. */
  @Benchmark
  public long arrowAllocateFree() {
    NativeBuffer buffer = VectorAllocators.allocator().buffer(bytes);
    long capacity = buffer.capacity();
    buffer.close();
    return capacity;
  }

  /** One shared arena open and close: the per-owner segment scope of {@code OWNER} mode. */
  @Benchmark
  public boolean sharedArenaOpenClose() {
    Arena arena = Arena.ofShared();
    boolean alive = arena.scope().isAlive();
    arena.close();
    return alive;
  }

  /** Owner allocate and close: governor, arena, scope registration, Arrow, and the C allocator. */
  @Benchmark
  public long ownerAllocateFree() {
    MemoryOwner owner =
        MemoryOwner.allocate(
            VectorAllocators.allocator(), bytes, MemoryPurpose.SCRATCH, governor, scope);
    long size = owner.size();
    owner.close();
    return size;
  }

  /** Owner allocate and close plus one store per page: adds first-touch page faults only. */
  @Benchmark
  public long ownerAllocateTouchFree() {
    MemoryOwner owner =
        MemoryOwner.allocate(
            VectorAllocators.allocator(), bytes, MemoryPurpose.SCRATCH, governor, scope);
    try (BufferLease lease = owner.lease()) {
      MemorySegment segment = lease.segment();
      for (long offset = 0; offset < bytes; offset += PAGE_BYTES) {
        segment.set(ValueLayout.JAVA_BYTE, offset, (byte) 0);
      }
    }
    long size = owner.size();
    owner.close();
    return size;
  }

  /** The production path: owner allocate, lease, full zero fill, lease close, and owner close. */
  @Benchmark
  public long scratchAllocateZeroFree() {
    ScratchBuffers.Allocation scratch = ScratchBuffers.allocate(bytes, governor, scope);
    long size = scratch.owner().size();
    scratch.lease().close();
    scratch.owner().close();
    return size;
  }

  /** The zero fill alone, over a buffer whose pages are already resident. */
  @Benchmark
  public long zeroTouched() {
    VectorAllocators.zero(touchedSegment);
    return touchedSegment.get(ValueLayout.JAVA_BYTE, bytes - 1);
  }
}
