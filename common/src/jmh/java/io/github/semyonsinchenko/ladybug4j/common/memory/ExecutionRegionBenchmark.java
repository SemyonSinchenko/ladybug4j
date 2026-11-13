package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.memory.internal.ArrowSegments;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.apache.arrow.memory.ArrowBuf;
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

/**
 * Phase-1 cases of change 124.8: the cost of today's arena per owner against one shared arena per
 * execution whose buffers are bump-allocated slices of region chunks. The region side is modelled
 * here with the same primitives the prototype uses (one Arrow chunk reserved through the governor,
 * one {@code Arena.ofShared()}, bounded zeroed slices at 64-byte offsets), so the numbers choose
 * the chunk size before {@code ExecutionRegion} exists.
 *
 * <ul>
 *   <li>{@link ArenaClose}: one shared-arena open and close while {@code threads - 1} other JVM
 *       threads are running or parked; the close is a handshake with every thread.
 *   <li>{@link Execution}: {@code buffers} buffers allocated, written, and closed as {@code OWNER}
 *       owners against the same buffers as region slices plus one arena close.
 *   <li>{@link PerBuffer}: allocation bookkeeping of one buffer without any arena: an owner in
 *       {@code CHECKED_LEASE} mode (Arrow buffer, ledger, owner, scope slot) against a slice.
 *   <li>{@link SumLoop}: a sum over 2,048 little-endian longs through an owner segment and through
 *       a region slice segment.
 * </ul>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class ExecutionRegionBenchmark {

  private static final long SLICE_ALIGNMENT = 64;

  private static final ValueLayout.OfLong LE_LONG =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  /** A shared-arena open and close beside other running or parked JVM threads. */
  @State(Scope.Thread)
  public static class ArenaClose {

    @Param({"1", "5", "17"})
    public int threads;

    @Param({"PARKED", "RUNNING"})
    public String others;

    private Thread[] helpers;
    private volatile boolean stop;

    @Setup(Level.Trial)
    public void setUp() {
      stop = false;
      helpers = new Thread[threads - 1];
      boolean running = others.equals("RUNNING");
      for (int i = 0; i < helpers.length; i++) {
        helpers[i] =
            Thread.ofPlatform()
                .daemon()
                .start(
                    () -> {
                      long spin = 0;
                      while (!stop) {
                        if (running) {
                          spin++;
                          Thread.onSpinWait();
                        } else {
                          LockSupport.parkNanos(1_000_000L);
                        }
                      }
                      if (spin < 0) {
                        throw new AssertionError();
                      }
                    });
      }
    }

    @TearDown(Level.Trial)
    public void tearDown() throws InterruptedException {
      stop = true;
      for (Thread helper : helpers) {
        helper.join(10_000);
      }
    }
  }

  @Benchmark
  public void arenaOpenClose(ArenaClose state) {
    Arena.ofShared().close();
  }

  /** One execution-shaped batch of buffers allocated under either model. */
  @State(Scope.Thread)
  public static class Execution {

    @Param({"20", "80"})
    public int buffers;

    @Param({"4096"})
    public long bufferBytes;

    @Param({"65536", "262144", "1048576"})
    public long chunkBytes;

    RootAllocator allocator;
    MemoryGovernor ownerGovernor;
    MemoryGovernor regionGovernor;
    MemoryScope scope;
    MemoryOwner[] owners;
    ArrowBuf[] chunks;

    @Setup(Level.Trial)
    public void setUp() {
      allocator = new RootAllocator(Long.MAX_VALUE);
      ownerGovernor =
          new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SegmentLifetimeMode.OWNER);
      regionGovernor =
          new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SegmentLifetimeMode.OWNER);
      scope = MemoryScope.create("bench", ScopeRole.WORKER);
      owners = new MemoryOwner[buffers];
      chunks = new ArrowBuf[(int) (buffers * bufferBytes / chunkBytes) + 2];
    }

    @TearDown(Level.Trial)
    public void tearDown() {
      scope.close();
      allocator.close();
    }
  }

  @Benchmark
  public long ownerPerBuffer(Execution state) {
    long sum = 0;
    for (int i = 0; i < state.buffers; i++) {
      MemoryOwner owner =
          MemoryOwner.allocate(
              state.allocator,
              state.bufferBytes,
              MemoryPurpose.DATA,
              state.ownerGovernor,
              state.scope);
      state.owners[i] = owner;
      try (BufferLease lease = owner.lease()) {
        MemorySegment segment = lease.segment();
        segment.fill((byte) 0);
        segment.set(LE_LONG, 0, i);
        sum += segment.get(LE_LONG, 0);
      }
    }
    for (int i = 0; i < state.buffers; i++) {
      state.owners[i].close();
    }
    return sum;
  }

  @Benchmark
  public long regionSlices(Execution state) {
    MemoryGovernor governor = state.regionGovernor;
    Arena arena = Arena.ofShared();
    int chunkCount = 0;
    MemorySegment chunk = null;
    long bump = 0;
    long sum = 0;
    try {
      for (int i = 0; i < state.buffers; i++) {
        if (chunk == null || bump + state.bufferBytes > chunk.byteSize()) {
          governor.reserve(state.chunkBytes);
          ArrowBuf buffer = state.allocator.buffer(state.chunkBytes);
          governor.commitReservation(state.chunkBytes);
          state.chunks[chunkCount++] = buffer;
          chunk = ArrowSegments.boundedSegment(buffer, arena);
          bump = 0;
        }
        MemorySegment slice = chunk.asSlice(bump, state.bufferBytes);
        bump = (bump + state.bufferBytes + SLICE_ALIGNMENT - 1) & -SLICE_ALIGNMENT;
        slice.fill((byte) 0);
        slice.set(LE_LONG, 0, i);
        sum += slice.get(LE_LONG, 0);
      }
    } finally {
      arena.close();
      for (int i = 0; i < chunkCount; i++) {
        state.chunks[i].close();
        state.chunks[i] = null;
        governor.releaseAllocation(state.chunkBytes);
      }
    }
    return sum;
  }

  /** Allocation bookkeeping of one buffer with no arena on either side. */
  @State(Scope.Thread)
  public static class PerBuffer {

    @Param({"4096"})
    public long bufferBytes;

    RootAllocator allocator;
    MemoryGovernor checkedGovernor;
    MemoryScope scope;
    Arena arena;
    ArrowBuf chunk;
    MemorySegment chunkSegment;
    long bump;

    @Setup(Level.Trial)
    public void setUp() {
      allocator = new RootAllocator(Long.MAX_VALUE);
      checkedGovernor =
          new MemoryGovernor(
              Long.MAX_VALUE, new MemoryMetrics(), SegmentLifetimeMode.CHECKED_LEASE);
      scope = MemoryScope.create("bench", ScopeRole.WORKER);
      arena = Arena.ofShared();
      chunk = allocator.buffer(1 << 20);
      chunkSegment = ArrowSegments.boundedSegment(chunk, arena);
    }

    @TearDown(Level.Trial)
    public void tearDown() {
      scope.close();
      arena.close();
      chunk.close();
      allocator.close();
    }
  }

  @Benchmark
  public long ownerBookkeeping(PerBuffer state) {
    MemoryOwner owner =
        MemoryOwner.allocate(
            state.allocator,
            state.bufferBytes,
            MemoryPurpose.DATA,
            state.checkedGovernor,
            state.scope);
    long id = owner.allocationId();
    owner.close();
    return id;
  }

  @Benchmark
  public MemorySegment regionSlice(PerBuffer state) {
    if (state.bump + state.bufferBytes > state.chunkSegment.byteSize()) {
      state.bump = 0;
    }
    MemorySegment slice = state.chunkSegment.asSlice(state.bump, state.bufferBytes);
    state.bump = (state.bump + state.bufferBytes + SLICE_ALIGNMENT - 1) & -SLICE_ALIGNMENT;
    return slice;
  }

  /** A sum loop through segments of the same shape under both models. */
  @State(Scope.Thread)
  public static class SumLoop {

    private static final int LONGS = 2048;

    RootAllocator allocator;
    MemoryScope scope;
    MemoryOwner owner;
    BufferLease lease;
    MemorySegment ownerSegment;
    Arena arena;
    ArrowBuf chunk;
    MemorySegment sliceSegment;

    @Setup(Level.Trial)
    public void setUp() {
      allocator = new RootAllocator(Long.MAX_VALUE);
      scope = MemoryScope.create("bench", ScopeRole.WORKER);
      MemoryGovernor governor =
          new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), SegmentLifetimeMode.OWNER);
      owner = MemoryOwner.allocate(allocator, LONGS * 8L, MemoryPurpose.DATA, governor, scope);
      lease = owner.lease();
      ownerSegment = lease.segment();
      arena = Arena.ofShared();
      chunk = allocator.buffer(1 << 18);
      sliceSegment = ArrowSegments.boundedSegment(chunk, arena).asSlice(4096, LONGS * 8L);
      for (int i = 0; i < LONGS; i++) {
        ownerSegment.setAtIndex(LE_LONG, i, i);
        sliceSegment.setAtIndex(LE_LONG, i, i);
      }
    }

    @TearDown(Level.Trial)
    public void tearDown() {
      lease.close();
      owner.close();
      scope.close();
      arena.close();
      chunk.close();
      allocator.close();
    }
  }

  @Benchmark
  public long sumOwnerSegment(SumLoop state) {
    return sum(state.ownerSegment);
  }

  @Benchmark
  public long sumRegionSlice(SumLoop state) {
    return sum(state.sliceSegment);
  }

  private static long sum(MemorySegment segment) {
    long sum = 0;
    int longs = (int) (segment.byteSize() >>> 3);
    for (int i = 0; i < longs; i++) {
      sum += segment.getAtIndex(LE_LONG, i);
    }
    return sum;
  }
}
