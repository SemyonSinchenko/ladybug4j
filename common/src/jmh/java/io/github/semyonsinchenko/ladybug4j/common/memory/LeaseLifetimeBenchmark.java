package io.github.semyonsinchenko.ladybug4j.common.memory;

import java.util.concurrent.TimeUnit;
import org.apache.arrow.memory.RootAllocator;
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
import org.openjdk.jmh.annotations.Threads;

/**
 * Lease create, read, and close on a per-thread owner in the {@code OWNER} and {@code
 * CHECKED_LEASE} segment lifetime modes, single-threaded and with four threads (shared-arena close
 * is a cross-thread handshake, so its cost depends on the number of running threads).
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class LeaseLifetimeBenchmark {

  @Param({"OWNER", "CHECKED_LEASE"})
  public SegmentLifetimeMode mode;

  private RootAllocator allocator;
  private MemoryScope scope;
  private MemoryOwner owner;

  @Setup(Level.Trial)
  public void setUp() {
    allocator = new RootAllocator(Long.MAX_VALUE);
    scope = MemoryScope.create("bench", ScopeRole.WORKER);
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
    owner = MemoryOwner.allocate(allocator, 4096, MemoryPurpose.DATA, governor, scope);
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    owner.close();
    scope.close();
    allocator.close();
  }

  @Benchmark
  public long leaseReadClose() {
    try (BufferLease lease = owner.lease()) {
      return lease.segment().get(java.lang.foreign.ValueLayout.JAVA_LONG, 0);
    }
  }

  @Benchmark
  @Threads(4)
  public long leaseReadCloseFourThreads() {
    return leaseReadClose();
  }
}
