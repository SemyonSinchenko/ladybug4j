package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryEvictor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntConsumer;

/**
 * The one shared page cache of an open database file, named after the native {@code BufferManager}.
 * Every frame holds a clean copy of one file page, so eviction only discards bytes and never
 * writes.
 *
 * <p>Each file page has a {@link PageState} word changed by compare-and-set. A hit is one CAS that
 * adds a pin; it takes no lock, makes no budget call, and allocates nothing. A miss claims the word
 * ({@code EVICTED -> LOADING}), takes a frame under {@code frameLock}, reads the page outside the
 * lock through the caller's staging page, and publishes {@code RESIDENT} with a volatile store.
 * Readers that find a page {@code LOADING} poll its word until the load ends or {@link
 * MemoryManager#waitTimeoutNanos()} passes. A pinned frame is never evicted, reused, or released.
 *
 * <p>Frames come in blocks of {@value #BLOCK_FRAMES} ({@value #BLOCK_BYTES} bytes), each one
 * governed native allocation under the {@code page cache} holder in {@link MemoryPool#PAGE_CACHE}.
 * Every frame of a block has one precreated read-only one-page view. A miss takes a free frame,
 * then grows by a block, then runs a second-chance clock over unpinned resident frames. As the
 * pool's {@link MemoryEvictor}, the cache releases fully unpinned blocks to the budget without
 * waiting.
 *
 * <p>Lifetime: one open database ({@code EXECUTION_GLOBAL}); {@link #close()} releases every block
 * once no pin is outstanding and defers the release of pinned blocks until their last unpin. The
 * cache must close before its {@link PageFile}.
 */
public final class BufferManager implements MemoryEvictor, AutoCloseable {

  /** Frames per block. */
  static final int BLOCK_FRAMES = 64;

  /** Bytes per block: {@value #BLOCK_FRAMES} pages. */
  static final long BLOCK_BYTES = (long) BLOCK_FRAMES * NativeFormat.PAGE_SIZE;

  /** The holder name of the cache's budget reservations. */
  static final String HOLDER_NAME = "page cache";

  private static final VarHandle STATES = MethodHandles.arrayElementVarHandle(long[].class);
  private static final long ALL_FREE = -1L;
  private static final int SPINS_BEFORE_PARK = 128;
  private static final long LOAD_POLL_NANOS = TimeUnit.MICROSECONDS.toNanos(50);

  private final PageFile file;
  private final PageFile.Lease lease;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final long waitTimeoutNanos;
  private final long[] pageStates;
  private final long stateBytes;

  /** Blocks by index; a released block leaves {@code null}. Changed only under frameLock. */
  private final Block[] blocks;

  private final ReentrantLock frameLock = new ReentrantLock();
  private final AtomicLong loads = new AtomicLong();

  // Written only under frameLock; volatile so status() reads them without the lock.
  private volatile int blockCount;
  private volatile int framesInUse;
  private volatile int highWaterFrames;
  private volatile long missEvictions;
  private volatile long budgetEvictions;
  private volatile boolean closed;

  // Guarded by frameLock.
  private int blockHint;
  private int clockHand;
  private boolean growthBlocked;
  private int reusedSinceGrowthBlocked;
  private boolean released;

  /** Test seam: runs on every load right before the file read; {@code null} in production. */
  volatile IntConsumer loadHook;

  /**
   * Opens the cache of {@code file} under {@code memory}: creates the {@code page cache} holder in
   * {@link MemoryPool#PAGE_CACHE}, reserves the per-page state array through it, and leases the
   * whole file for misses. The caller registers the cache as the pool's evictor.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.memory.MemoryBudgetExceededException if the
   *     pool share cannot hold the state array; nothing stays reserved
   */
  public BufferManager(PageFile file, MemoryManager memory) {
    if (file.filePageCount() > Integer.MAX_VALUE) {
      throw new FormatException(
          "file of " + file.filePageCount() + " pages exceeds the page index range");
    }
    int pages = (int) file.filePageCount();
    this.file = file;
    this.waitTimeoutNanos = memory.waitTimeoutNanos();
    this.stateBytes = (long) pages * Long.BYTES;
    long maxBlocks =
        Math.min(
            memory.shareBytes(MemoryPool.PAGE_CACHE) / BLOCK_BYTES,
            (pages + BLOCK_FRAMES - 1L) / BLOCK_FRAMES);
    // The manager, not the governor limit, caps the pool at its share.
    MemoryGovernor cacheGovernor =
        MemoryGovernor.child(
            memory,
            MemoryPool.PAGE_CACHE,
            HOLDER_NAME,
            memory.budgetBytes(),
            0,
            new MemoryMetrics());
    PageFile.Lease fileLease = null;
    boolean reserved = false;
    try {
      cacheGovernor.reserve(stateBytes);
      cacheGovernor.commitReservation(stateBytes);
      reserved = true;
      this.pageStates = new long[pages];
      this.blocks = new Block[(int) maxBlocks];
      fileLease = file.leaseWholeFile();
    } catch (RuntimeException | Error failure) {
      if (reserved) {
        cacheGovernor.releaseAllocation(stateBytes);
      }
      cacheGovernor.close();
      throw failure;
    }
    this.lease = fileLease;
    this.governor = cacheGovernor;
    this.scope = MemoryScope.create(HOLDER_NAME, ScopeRole.POOL);
  }

  /** The cached file, for read-snapshot checks and page bounds. */
  public PageFile file() {
    return file;
  }

  /** The governor of the cache's {@code page cache} holder. */
  MemoryGovernor governor() {
    return governor;
  }

  /**
   * Opens pins whose staging page is reserved under the cache's own holder, for open-time
   * validation reads that run outside any query.
   */
  PagePins openPins(int capacity, ScanMetrics metrics) {
    return new PagePins(this, capacity, governor, scope, metrics);
  }

  /**
   * Pins page {@code pageIdx}, reading it on a miss through {@code staging}, and returns its frame.
   * The caller validated the page against its range and the file. Records a hit or a read in {@code
   * metrics}; waiting for another reader's load counts as a hit.
   *
   * @throws FormatException if the read is short or a load by another reader does not end in time
   * @throws MemoryLimitExceededException if every frame is pinned and the pool admits no block
   * @throws IllegalStateException if the cache is closed
   */
  int pin(int pageIdx, Staging staging, ScanMetrics metrics) {
    int spins = 0;
    long deadline = 0;
    while (true) {
      if (closed) {
        throw new IllegalStateException("page cache is closed; no new pins");
      }
      long word = (long) STATES.getVolatile(pageStates, pageIdx);
      switch (PageState.state(word)) {
        case PageState.RESIDENT -> {
          if (STATES.compareAndSet(pageStates, pageIdx, word, PageState.pinned(word, pageIdx))) {
            metrics.recordPageHit();
            return PageState.frame(word);
          }
        }
        case PageState.EVICTED -> {
          if (STATES.compareAndSet(pageStates, pageIdx, word, PageState.loadingClaim())) {
            return load(pageIdx, staging, metrics);
          }
        }
        case PageState.LOADING -> {
          if (spins < SPINS_BEFORE_PARK) {
            spins++;
            Thread.onSpinWait();
            continue;
          }
          long now = System.nanoTime();
          if (deadline == 0) {
            deadline = now + waitTimeoutNanos;
          } else if (now - deadline > 0) {
            throw new FormatException(
                "page "
                    + pageIdx
                    + " was not loaded by another reader within "
                    + TimeUnit.NANOSECONDS.toMillis(waitTimeoutNanos)
                    + " ms");
          }
          if (Thread.currentThread().isInterrupted()) {
            // A cancellation, not a format error; the flag stays set and the loader still
            // publishes the page for later readers.
            throw new CancellationException(
                "interrupted while waiting for another reader to load page " + pageIdx);
          }
          LockSupport.parkNanos(LOAD_POLL_NANOS);
        }
        default -> throw new IllegalStateException("page " + pageIdx + " has a corrupt state word");
      }
    }
  }

  /** The read-only one-page view of a pinned frame; valid only until the matching unpin. */
  MemorySegment view(int frame) {
    return blocks[frame / BLOCK_FRAMES].views[frame % BLOCK_FRAMES];
  }

  /**
   * Releases one pin of page {@code pageIdx}. Never waits, except that the last unpin after {@link
   * #close()} releases the deferred block.
   */
  void unpin(int pageIdx) {
    while (true) {
      long word = (long) STATES.getVolatile(pageStates, pageIdx);
      int pins = PageState.pinCount(word);
      if (pins == 0 || PageState.state(word) != PageState.RESIDENT) {
        throw new IllegalStateException("page " + pageIdx + " is not pinned");
      }
      if (STATES.compareAndSet(pageStates, pageIdx, word, PageState.unpinned(word))) {
        if (pins == 1 && closed) {
          releaseAfterClose(pageIdx);
        }
        return;
      }
    }
  }

  /**
   * Releases unpinned frame memory of {@link MemoryPool#PAGE_CACHE}: evicts every unpinned resident
   * page of the highest blocks first and releases each block whose frames are all free, until
   * {@code bytes} were released. Returns 0 at once when another thread holds the frame lock.
   *
   * @return exactly the bytes returned to the budget
   */
  @Override
  public long evict(MemoryPool pool, long bytes) {
    if (pool != MemoryPool.PAGE_CACHE
        || frameLock.isHeldByCurrentThread()
        || !frameLock.tryLock()) {
      return 0;
    }
    try {
      if (closed) {
        return 0;
      }
      long releasedBytes = 0;
      for (int index = blocks.length - 1; index >= 0 && releasedBytes < bytes; index--) {
        Block block = blocks[index];
        if (block == null) {
          continue;
        }
        budgetEvictions += evictUnpinned(index, block);
        if (block.freeMask == ALL_FREE) {
          releaseBlock(index);
          releasedBytes += BLOCK_BYTES;
        }
      }
      return releasedBytes;
    } finally {
      frameLock.unlock();
    }
  }

  /**
   * A snapshot of the cache: blocks, frames, resident and pinned frames, outstanding pins,
   * high-water frames, loads, and evictions. Reads volatile counters and state words; never takes a
   * lock, so it never blocks a pin. Diagnostic, O(file pages).
   */
  public PageCacheStatus status() {
    long resident = 0;
    long pinnedFrames = 0;
    long pins = 0;
    for (int page = 0; page < pageStates.length; page++) {
      long word = (long) STATES.getVolatile(pageStates, page);
      int state = PageState.state(word);
      if (state == PageState.RESIDENT) {
        resident++;
      }
      int count = PageState.pinCount(word);
      pins += count;
      if (count > 0 && PageState.frame(word) != PageState.NO_FRAME) {
        pinnedFrames++;
      }
    }
    int currentBlocks = blockCount;
    return new PageCacheStatus(
        currentBlocks,
        (long) currentBlocks * BLOCK_FRAMES,
        resident,
        pinnedFrames,
        pins,
        highWaterFrames,
        loads.get(),
        missEvictions,
        budgetEvictions);
  }

  /** The frame lock, for tests that hold it to show that eviction never waits. */
  ReentrantLock frameLock() {
    return frameLock;
  }

  /** Whether {@link #close()} ran and every block, the state array, and the lease are released. */
  boolean isReleased() {
    lockFrames(-1);
    try {
      return released;
    } finally {
      frameLock.unlock();
    }
  }

  /**
   * Idempotently closes the cache and rejects new pins. Every unpinned frame is dropped and every
   * fully free block is released. With no pin outstanding, the state array and the file lease are
   * released too; otherwise a leak report with the outstanding pin count is recorded on the {@link
   * PageFile}, and the pinned blocks stay on the {@code page cache} holder until their last unpin.
   */
  @Override
  public void close() {
    lockFrames(-1);
    try {
      if (closed) {
        return;
      }
      closed = true;
      int deferred = 0;
      for (int index = 0; index < blocks.length; index++) {
        Block block = blocks[index];
        if (block == null) {
          continue;
        }
        evictUnpinned(index, block);
        if (block.freeMask == ALL_FREE) {
          releaseBlock(index);
        } else {
          deferred++;
        }
      }
      governor.close();
      if (deferred == 0) {
        releaseRest();
      } else {
        file.recordLeak(
            "page cache closed with "
                + status().outstandingPins()
                + " outstanding pin(s); release of "
                + deferred
                + " frame block(s) deferred until the last unpin");
      }
    } finally {
      frameLock.unlock();
    }
  }

  private int load(int pageIdx, Staging staging, ScanMetrics metrics) {
    int frame;
    try {
      frame = acquireFrame(pageIdx);
    } catch (RuntimeException | Error failure) {
      STATES.setVolatile(pageStates, pageIdx, PageState.EVICTED_WORD);
      throw failure;
    }
    try {
      IntConsumer hook = loadHook;
      if (hook != null) {
        hook.accept(pageIdx);
      }
      ByteBuffer buffer = staging.buffer();
      buffer.clear();
      lease.readPage(pageIdx, buffer);
      Block block = blocks[frame / BLOCK_FRAMES];
      MemorySegment.copy(
          staging.segment(),
          0,
          block.writable,
          (long) (frame % BLOCK_FRAMES) * NativeFormat.PAGE_SIZE,
          NativeFormat.PAGE_SIZE);
    } catch (RuntimeException | Error failure) {
      try {
        returnFrame(frame);
      } catch (RuntimeException lockFailure) {
        // The frame stays marked in use; the clock and eviction reclaim it as an orphan.
        failure.addSuppressed(lockFailure);
      } finally {
        STATES.setVolatile(pageStates, pageIdx, PageState.EVICTED_WORD);
      }
      throw failure;
    }
    loads.incrementAndGet();
    // The volatile store publishes the frame bytes to every reader that sees RESIDENT.
    STATES.setVolatile(pageStates, pageIdx, PageState.loaded(frame));
    metrics.recordPageRead();
    metrics.recordBytesRead(NativeFormat.PAGE_SIZE);
    return frame;
  }

  /** A free frame, else a new block's frame, else the clock's victim; assigned to {@code page}. */
  private int acquireFrame(int pageIdx) {
    lockFrames(pageIdx);
    try {
      if (closed) {
        throw new IllegalStateException("page cache is closed; no new pins");
      }
      int frame = takeFreeFrame();
      if (frame < 0 && !growthBlocked) {
        frame = grow();
      }
      if (frame < 0) {
        frame = clockVictim(pageIdx);
      } else {
        framesInUse++;
        if (framesInUse > highWaterFrames) {
          highWaterFrames = framesInUse;
        }
      }
      blocks[frame / BLOCK_FRAMES].pageOfFrame[frame % BLOCK_FRAMES] = pageIdx;
      STATES.setVolatile(pageStates, pageIdx, PageState.loadingInto(frame));
      return frame;
    } finally {
      frameLock.unlock();
    }
  }

  private int takeFreeFrame() {
    for (int step = 0; step < blocks.length; step++) {
      int index =
          blockHint + step < blocks.length ? blockHint + step : blockHint + step - blocks.length;
      Block block = blocks[index];
      if (block != null && block.freeMask != 0) {
        int slot = Long.numberOfTrailingZeros(block.freeMask);
        block.freeMask &= ~(1L << slot);
        blockHint = index;
        return index * BLOCK_FRAMES + slot;
      }
    }
    return -1;
  }

  /** Allocates a new block and takes its first frame; -1 when the pool admits no block. */
  private int grow() {
    int index = -1;
    for (int candidate = 0; candidate < blocks.length; candidate++) {
      if (blocks[candidate] == null) {
        index = candidate;
        break;
      }
    }
    if (index < 0) {
      growthBlocked = true;
      return -1;
    }
    ScratchBuffers.Allocation scratch;
    try {
      scratch = ScratchBuffers.allocate(BLOCK_BYTES, governor, scope);
    } catch (MemoryLimitExceededException denied) {
      // Denials are expected under pressure; the flag keeps later misses from building messages.
      growthBlocked = true;
      reusedSinceGrowthBlocked = 0;
      return -1;
    }
    Block block;
    try {
      block = new Block(scratch);
    } catch (RuntimeException | Error failure) {
      try {
        scratch.lease().close();
      } finally {
        scratch.owner().close();
      }
      throw failure;
    }
    block.freeMask = ALL_FREE << 1;
    blocks[index] = block;
    blockCount++;
    blockHint = index;
    return index * BLOCK_FRAMES;
  }

  /**
   * The second-chance clock over resident frames: a referenced unpinned page loses its bit, an
   * unreferenced unpinned page is evicted by CAS. Pinned and loading frames are skipped. A CAS lost
   * to a concurrent hit moves the hand on.
   */
  private int clockVictim(int pageIdx) {
    int totalFrames = blocks.length * BLOCK_FRAMES;
    for (int step = 0; step < 2 * totalFrames; step++) {
      int frame = clockHand;
      clockHand = frame + 1 == totalFrames ? 0 : frame + 1;
      Block block = blocks[frame / BLOCK_FRAMES];
      int slot = frame % BLOCK_FRAMES;
      if (block == null || (block.freeMask & (1L << slot)) != 0) {
        continue;
      }
      int page = block.pageOfFrame[slot];
      long word = (long) STATES.getVolatile(pageStates, page);
      if (!holdsFrame(word, frame)) {
        return frame;
      }
      if (PageState.state(word) != PageState.RESIDENT || PageState.pinCount(word) != 0) {
        continue;
      }
      if (PageState.referenced(word)) {
        STATES.compareAndSet(pageStates, page, word, PageState.unreferenced(word));
        continue;
      }
      if (STATES.compareAndSet(pageStates, page, word, PageState.EVICTED_WORD)) {
        missEvictions++;
        if (growthBlocked && ++reusedSinceGrowthBlocked >= BLOCK_FRAMES) {
          growthBlocked = false;
        }
        return frame;
      }
    }
    throw allPinned(pageIdx);
  }

  /** The deterministic all-pinned diagnostic; built only on the failure path. */
  private MemoryLimitExceededException allPinned(int pageIdx) {
    long frames = (long) blockCount * BLOCK_FRAMES;
    return new MemoryLimitExceededException(
        "page cache of "
            + frames
            + " frames ("
            + frames * NativeFormat.PAGE_SIZE
            + " bytes) is exhausted: "
            + status().pinnedFrames()
            + " pinned frame(s) and no further block admitted by "
            + MemoryPool.PAGE_CACHE
            + " while page "
            + pageIdx
            + " is requested");
  }

  /** Evicts every unpinned resident page of {@code block}; returns the evicted page count. */
  private long evictUnpinned(int index, Block block) {
    long evicted = 0;
    for (int slot = 0; slot < BLOCK_FRAMES; slot++) {
      if ((block.freeMask & (1L << slot)) != 0) {
        continue;
      }
      int frame = index * BLOCK_FRAMES + slot;
      int page = block.pageOfFrame[slot];
      long word = (long) STATES.getVolatile(pageStates, page);
      if (!holdsFrame(word, frame)) {
        freeFrame(block, slot);
      } else if (PageState.state(word) == PageState.RESIDENT
          && PageState.frame(word) == frame
          && PageState.pinCount(word) == 0
          && STATES.compareAndSet(pageStates, page, word, PageState.EVICTED_WORD)) {
        freeFrame(block, slot);
        evicted++;
      }
    }
    return evicted;
  }

  /**
   * Whether {@code word} still references {@code frame}. Under frameLock, a used frame whose page
   * word does not reference it is an orphan: a failed load could not take the lock to return it.
   */
  private static boolean holdsFrame(long word, int frame) {
    return PageState.state(word) != PageState.EVICTED && PageState.frame(word) == frame;
  }

  private void freeFrame(Block block, int slot) {
    block.freeMask |= 1L << slot;
    block.pageOfFrame[slot] = -1;
    framesInUse--;
  }

  /** Returns the frame of a failed load to its block's free mask. */
  private void returnFrame(int frame) {
    lockFrames(-1);
    try {
      int index = frame / BLOCK_FRAMES;
      Block block = blocks[index];
      freeFrame(block, frame % BLOCK_FRAMES);
      if (closed && block.freeMask == ALL_FREE) {
        releaseBlock(index);
        if (blockCount == 0) {
          releaseRest();
        }
      }
    } finally {
      frameLock.unlock();
    }
  }

  /** Closes a fully free block; its owner returns the bytes to the budget. */
  private void releaseBlock(int index) {
    Block block = blocks[index];
    blocks[index] = null;
    blockCount--;
    growthBlocked = false;
    try {
      block.lease.close();
    } finally {
      block.owner.close();
    }
  }

  /** The last unpin after close: drops the page and releases its block once fully free. */
  private void releaseAfterClose(int pageIdx) {
    lockFrames(pageIdx);
    try {
      if (released) {
        return;
      }
      long word = (long) STATES.getVolatile(pageStates, pageIdx);
      if (PageState.state(word) != PageState.RESIDENT
          || PageState.pinCount(word) != 0
          || !STATES.compareAndSet(pageStates, pageIdx, word, PageState.EVICTED_WORD)) {
        return;
      }
      int frame = PageState.frame(word);
      int index = frame / BLOCK_FRAMES;
      Block block = blocks[index];
      freeFrame(block, frame % BLOCK_FRAMES);
      if (block.freeMask == ALL_FREE) {
        releaseBlock(index);
      }
      if (blockCount == 0) {
        releaseRest();
      }
    } finally {
      frameLock.unlock();
    }
  }

  /** Releases the state-array reservation, the file lease, and the scope; under frameLock. */
  private void releaseRest() {
    if (released) {
      return;
    }
    released = true;
    try {
      governor.releaseAllocation(stateBytes);
      lease.close();
    } finally {
      scope.close();
    }
  }

  /** Takes frameLock within the wait timeout; {@code pageIdx} names the page, or -1. */
  private void lockFrames(int pageIdx) {
    boolean locked;
    try {
      locked = frameLock.tryLock(waitTimeoutNanos, TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      CancellationException cancelled =
          new CancellationException(
              "interrupted while waiting for the page cache frame lock"
                  + (pageIdx >= 0 ? " for page " + pageIdx : ""));
      cancelled.initCause(interrupted);
      throw cancelled;
    }
    if (!locked) {
      throw new IllegalStateException(
          "page cache frame lock not acquired within "
              + TimeUnit.NANOSECONDS.toMillis(waitTimeoutNanos)
              + " ms"
              + (pageIdx >= 0 ? " for page " + pageIdx : ""));
    }
  }

  /**
   * One reader's staging page: a {@value NativeFormat#PAGE_SIZE}-byte native buffer and its segment
   * over the same bytes, owned by the reader. Misses read into it outside the frame lock.
   */
  record Staging(ByteBuffer buffer, MemorySegment segment) {}

  /** One block of frames: its governed memory, the per-frame views, and the free mask. */
  private static final class Block {
    private final MemoryOwner owner;
    private final BufferLease lease;
    private final MemorySegment writable;
    private final MemorySegment[] views = new MemorySegment[BLOCK_FRAMES];
    private final int[] pageOfFrame = new int[BLOCK_FRAMES];

    /** Set bits are free frames; guarded by frameLock. */
    private long freeMask;

    private Block(ScratchBuffers.Allocation scratch) {
      this.owner = scratch.owner();
      this.lease = scratch.lease();
      this.writable = lease.segment();
      for (int slot = 0; slot < BLOCK_FRAMES; slot++) {
        views[slot] =
            writable
                .asSlice((long) slot * NativeFormat.PAGE_SIZE, NativeFormat.PAGE_SIZE)
                .asReadOnly();
        pageOfFrame[slot] = -1;
      }
    }
  }
}
