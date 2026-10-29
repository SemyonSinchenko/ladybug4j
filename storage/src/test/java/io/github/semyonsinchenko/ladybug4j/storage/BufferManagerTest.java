package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryBudgetExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import java.io.RandomAccessFile;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BufferManagerTest {

  private static final long TIMEOUT_SECONDS = 30;

  /** A file whose page {@code p} holds the int {@code p} in every 4-byte slot. */
  private static Path numberedPages(Path dir, int pages) throws Exception {
    byte[] bytes = new byte[pages * NativeFormat.PAGE_SIZE];
    MemorySegment image = MemorySegment.ofArray(bytes);
    for (int page = 0; page < pages; page++) {
      for (int slot = 0; slot < NativeFormat.PAGE_SIZE / 4; slot++) {
        image.set(
            ValueLayout.JAVA_INT_UNALIGNED, (long) page * NativeFormat.PAGE_SIZE + slot * 4L, page);
      }
    }
    Path path = dir.resolve("pages.bin");
    Files.write(path, bytes);
    return path;
  }

  /** A manager whose PAGE_CACHE share is exactly {@code shareBytes}. */
  private static MemoryManager managerWithShare(long shareBytes, Duration waitTimeout) {
    long budget = shareBytes * 100 / Limits.PAGE_CACHE_SHARE_PERCENT;
    while (shareOf(budget) < shareBytes) {
      budget++;
    }
    MemoryManager memory = new MemoryManager(budget, budget, waitTimeout);
    assertEquals(shareBytes, memory.shareBytes(MemoryPool.PAGE_CACHE));
    return memory;
  }

  /** The manager's share rule: {@code budget * percent / 100}, rounded down. */
  private static long shareOf(long budget) {
    int percent = Limits.PAGE_CACHE_SHARE_PERCENT;
    return budget / 100 * percent + budget % 100 * percent / 100;
  }

  private static MemoryManager managerWithShare(long shareBytes) {
    return managerWithShare(shareBytes, Duration.ofSeconds(TIMEOUT_SECONDS));
  }

  private static long pageCacheBytes(MemoryManager memory) {
    return memory.status().pool(MemoryPool.PAGE_CACHE).currentBytes();
  }

  private static BufferManager.Staging staging(Arena arena) {
    MemorySegment segment = arena.allocate(NativeFormat.PAGE_SIZE);
    return new BufferManager.Staging(segment.asByteBuffer(), segment);
  }

  private static int pinAndCheck(
      BufferManager cache, int page, BufferManager.Staging staging, ScanMetrics metrics) {
    int frame = cache.pin(page, staging, metrics);
    MemorySegment view = cache.view(frame);
    assertEquals(page, view.get(ValueLayout.JAVA_INT_UNALIGNED, 0));
    assertEquals(page, view.get(ValueLayout.JAVA_INT_UNALIGNED, NativeFormat.PAGE_SIZE - 4));
    return frame;
  }

  private static void touch(BufferManager cache, int page, BufferManager.Staging staging) {
    pinAndCheck(cache, page, staging, new ScanMetrics());
    cache.unpin(page);
  }

  @Test
  void openReservesTheStateArrayInThePageCachePool(@TempDir Path dir) throws Exception {
    int pages = 10;
    MemoryManager memory = managerWithShare(4 * BufferManager.BLOCK_BYTES);
    try (PageFile file = PageFile.open(numberedPages(dir, pages));
        BufferManager cache = TestPageCaches.open(file, memory)) {
      assertEquals((long) pages * Long.BYTES, pageCacheBytes(memory));
      MemoryStatus.HolderStatus holder = memory.status().holders().getFirst();
      assertEquals(BufferManager.HOLDER_NAME, holder.name());
      assertEquals(MemoryPool.PAGE_CACHE, holder.pool());
      assertEquals(1, file.outstandingLeases());
      assertEquals(0, cache.status().blocks());
    }
    assertEquals(0, pageCacheBytes(memory));
  }

  @Test
  void aShareTooSmallForTheStateArrayFailsTheOpenWithNothingReserved(@TempDir Path dir)
      throws Exception {
    int pages = 10;
    MemoryManager memory = managerWithShare((long) pages * Long.BYTES - 1);
    try (PageFile file = PageFile.open(numberedPages(dir, pages))) {
      MemoryBudgetExceededException denied =
          assertThrows(MemoryBudgetExceededException.class, () -> new BufferManager(file, memory));
      assertEquals(MemoryPool.PAGE_CACHE, denied.pool());
      assertEquals(0, pageCacheBytes(memory));
      assertEquals(0, memory.totalBytes());
      assertEquals(0, file.outstandingLeases());
      assertTrue(memory.close().isEmpty());
    }
  }

  @Test
  void aMissThenAHitReadsThePageOnce(@TempDir Path dir) throws Exception {
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(numberedPages(dir, 8));
        BufferManager cache = TestPageCaches.open(file)) {
      BufferManager.Staging staging = staging(arena);
      ScanMetrics metrics = new ScanMetrics();
      int first = pinAndCheck(cache, 3, staging, metrics);
      cache.unpin(3);
      int second = pinAndCheck(cache, 3, staging, metrics);
      cache.unpin(3);
      assertEquals(first, second);
      assertEquals(1, metrics.pagesRead());
      assertEquals(1, metrics.pageHits());
      assertEquals(1, cache.status().loads());
      assertEquals(1, cache.status().residentFrames());
      assertEquals(0, cache.status().outstandingPins());
    }
  }

  @Test
  void viewsAreReadOnlyAndBoundedToOnePage(@TempDir Path dir) throws Exception {
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(numberedPages(dir, 8));
        BufferManager cache = TestPageCaches.open(file)) {
      int frame = pinAndCheck(cache, 1, staging(arena), new ScanMetrics());
      MemorySegment view = cache.view(frame);
      assertTrue(view.isReadOnly());
      assertEquals(NativeFormat.PAGE_SIZE, view.byteSize());
      assertThrows(
          IllegalArgumentException.class, () -> view.set(ValueLayout.JAVA_BYTE, 0, (byte) 9));
      assertThrows(
          IndexOutOfBoundsException.class,
          () -> view.get(ValueLayout.JAVA_BYTE, NativeFormat.PAGE_SIZE));
      cache.unpin(1);
    }
  }

  @Test
  void growthStopsAtTheShareAndADenialBuildsNoMessageOnLaterMisses(@TempDir Path dir)
      throws Exception {
    int pages = 300;
    long stateBytes = (long) pages * Long.BYTES;
    // Room for the state array and one block: the second block is denied by the share.
    MemoryManager memory = managerWithShare(stateBytes + 2 * BufferManager.BLOCK_BYTES - 1);
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(numberedPages(dir, pages));
        BufferManager cache = TestPageCaches.open(file, memory)) {
      BufferManager.Staging staging = staging(arena);
      for (int page = 0; page < BufferManager.BLOCK_FRAMES + 1; page++) {
        touch(cache, page, staging);
        assertTrue(pageCacheBytes(memory) <= memory.shareBytes(MemoryPool.PAGE_CACHE));
      }
      assertEquals(1, cache.status().blocks());
      assertEquals(1, memory.status().pool(MemoryPool.PAGE_CACHE).denialCount());
      for (int page = BufferManager.BLOCK_FRAMES + 1; page < 100; page++) {
        touch(cache, page, staging);
      }
      assertEquals(
          1,
          memory.status().pool(MemoryPool.PAGE_CACHE).denialCount(),
          "a blocked cache does not retry growth on every miss");
      assertEquals(1, cache.status().blocks());
      assertTrue(cache.status().missEvictions() > 0);
      assertEquals(stateBytes + BufferManager.BLOCK_BYTES, pageCacheBytes(memory));
    }
  }

  @Test
  void aReleasedBlockClearsTheGrowthBlock(@TempDir Path dir) throws Exception {
    int pages = 300;
    long stateBytes = (long) pages * Long.BYTES;
    MemoryManager memory = managerWithShare(stateBytes + 2 * BufferManager.BLOCK_BYTES - 1);
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(numberedPages(dir, pages));
        BufferManager cache = TestPageCaches.open(file, memory)) {
      BufferManager.Staging staging = staging(arena);
      for (int page = 0; page <= BufferManager.BLOCK_FRAMES; page++) {
        touch(cache, page, staging);
      }
      assertEquals(1, memory.status().pool(MemoryPool.PAGE_CACHE).denialCount());
      assertEquals(BufferManager.BLOCK_BYTES, cache.evict(MemoryPool.PAGE_CACHE, 1));
      assertEquals(0, cache.status().blocks());
      touch(cache, 200, staging);
      assertEquals(1, cache.status().blocks(), "growth resumed after the release");
      assertEquals(0, cache.status().residentFrames() - 1);
    }
  }

  @Test
  void executionHoldingTheBudgetMakesTheCacheReuseItsFramesWithoutWaiting(@TempDir Path dir)
      throws Exception {
    int pages = 300;
    long stateBytes = (long) pages * Long.BYTES;
    MemoryManager memory = managerWithShare(stateBytes + 4 * BufferManager.BLOCK_BYTES);
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(numberedPages(dir, pages));
        BufferManager cache = TestPageCaches.open(file, memory)) {
      MemoryManager.Holder execution = memory.createHolder("query", MemoryPool.EXECUTION);
      long executionBytes = memory.budgetBytes() - stateBytes - BufferManager.BLOCK_BYTES;
      memory.reserve(execution, executionBytes);
      BufferManager.Staging staging = staging(arena);
      long start = System.nanoTime();
      for (int page = 0; page < 3 * BufferManager.BLOCK_FRAMES; page++) {
        touch(cache, page, staging);
      }
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS) / 2);
      assertEquals(1, cache.status().blocks());
      assertEquals(executionBytes, execution.bytes());
      assertEquals(0, memory.status().pool(MemoryPool.PAGE_CACHE).waitCount());
      memory.release(execution, executionBytes);
    }
  }

  @Test
  void theClockEvictsAPageNotRecentlyPinnedFirst(@TempDir Path dir) throws Exception {
    int pages = 200;
    MemoryManager memory = managerWithShare((long) pages * Long.BYTES + BufferManager.BLOCK_BYTES);
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(numberedPages(dir, pages));
        BufferManager cache = TestPageCaches.open(file, memory)) {
      BufferManager.Staging staging = staging(arena);
      for (int page = 0; page < BufferManager.BLOCK_FRAMES; page++) {
        touch(cache, page, staging);
      }
      // The first turn clears every bit, the second evicts frame 0's page.
      touch(cache, 100, staging);
      assertEquals(1, cache.status().missEvictions());
      ScanMetrics metrics = new ScanMetrics();
      pinAndCheck(cache, 1, staging, metrics);
      cache.unpin(1);
      assertEquals(1, metrics.pageHits(), "page 1 was not evicted");
      touch(cache, 101, staging);
      metrics = new ScanMetrics();
      pinAndCheck(cache, 1, staging, metrics);
      cache.unpin(1);
      assertEquals(1, metrics.pageHits(), "the referenced page 1 got its second chance");
      pinAndCheck(cache, 2, staging, metrics);
      cache.unpin(2);
      assertEquals(1, metrics.pagesRead(), "the unreferenced page 2 was evicted instead");
    }
  }

  @Test
  void pinnedAndLoadingFramesAreNeverChosen(@TempDir Path dir) throws Exception {
    int pages = 300;
    MemoryManager memory = managerWithShare((long) pages * Long.BYTES + BufferManager.BLOCK_BYTES);
    ExecutorService loader = Executors.newSingleThreadExecutor();
    try (Arena arena = Arena.ofShared();
        PageFile file = PageFile.open(numberedPages(dir, pages));
        BufferManager cache = TestPageCaches.open(file, memory)) {
      BufferManager.Staging staging = staging(arena);
      List<Integer> pinnedFrames = new ArrayList<>();
      for (int page = 0; page < BufferManager.BLOCK_FRAMES - 3; page++) {
        pinnedFrames.add(pinAndCheck(cache, page, staging, new ScanMetrics()));
      }
      CountDownLatch loading = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      cache.loadHook =
          page -> {
            if (page == 250) {
              loading.countDown();
              await(release);
            }
          };
      Future<Integer> slowLoad =
          loader.submit(() -> pinAndCheck(cache, 250, staging(arena), new ScanMetrics()));
      assertTrue(loading.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      List<Integer> cycledFrames = new ArrayList<>();
      // Two free frames remain beside the loading one; the clock cycles them for many pages.
      for (int page = 100; page < 200; page++) {
        int frame = pinAndCheck(cache, page, staging, new ScanMetrics());
        assertFalse(pinnedFrames.contains(frame), "page " + page + " took a pinned frame");
        cache.unpin(page);
        cycledFrames.add(frame);
      }
      release.countDown();
      int frame250 = slowLoad.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      assertFalse(pinnedFrames.contains(frame250));
      assertFalse(cycledFrames.contains(frame250), "the loading frame was never chosen");
      assertTrue(cache.status().missEvictions() > 90);
      for (int page = 0; page < BufferManager.BLOCK_FRAMES - 3; page++) {
        assertEquals(page, cache.view(pinnedFrames.get(page)).get(ValueLayout.JAVA_INT, 64));
        cache.unpin(page);
      }
      cache.unpin(250);
      assertEquals(0, cache.status().outstandingPins());
      cache.loadHook = null;
    } finally {
      loader.shutdownNow();
    }
  }

  @Test
  void everyFramePinnedWithGrowthDeniedNamesTheCache(@TempDir Path dir) throws Exception {
    int pages = 100;
    MemoryManager memory = managerWithShare((long) pages * Long.BYTES + BufferManager.BLOCK_BYTES);
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(numberedPages(dir, pages));
        BufferManager cache = TestPageCaches.open(file, memory)) {
      BufferManager.Staging staging = staging(arena);
      for (int page = 0; page < BufferManager.BLOCK_FRAMES; page++) {
        pinAndCheck(cache, page, staging, new ScanMetrics());
      }
      MemoryLimitExceededException exhausted =
          assertThrows(
              MemoryLimitExceededException.class, () -> cache.pin(80, staging, new ScanMetrics()));
      String message = exhausted.getMessage();
      assertTrue(message.contains("page cache of 64 frames"), message);
      assertTrue(message.contains("64 pinned frame(s)"), message);
      assertTrue(message.contains("page 80"), message);
      assertEquals(BufferManager.BLOCK_FRAMES, cache.status().outstandingPins());
      for (int page = 0; page < BufferManager.BLOCK_FRAMES; page++) {
        cache.unpin(page);
      }
      touch(cache, 80, staging);
    }
  }

  @Test
  void aShortReadPublishesNothingAndFreesTheFrame(@TempDir Path dir) throws Exception {
    int pages = 100;
    Path path = numberedPages(dir, pages);
    MemoryManager memory = managerWithShare((long) pages * Long.BYTES + BufferManager.BLOCK_BYTES);
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(path);
        BufferManager cache = TestPageCaches.open(file, memory)) {
      try (RandomAccessFile truncate = new RandomAccessFile(path.toFile(), "rw")) {
        truncate.setLength((long) (pages - 1) * NativeFormat.PAGE_SIZE);
      }
      BufferManager.Staging staging = staging(arena);
      FormatException shortRead =
          assertThrows(
              FormatException.class, () -> cache.pin(pages - 1, staging, new ScanMetrics()));
      assertTrue(shortRead.getMessage().contains("short page read"));
      assertEquals(0, cache.status().residentFrames());
      assertEquals(0, cache.status().outstandingPins());
      assertEquals(0, cache.status().loads());
      // Every frame of the one block is free again: 64 pages fit without an eviction.
      for (int page = 0; page < BufferManager.BLOCK_FRAMES; page++) {
        touch(cache, page, staging);
      }
      assertEquals(0, cache.status().missEvictions());
    }
  }

  @Test
  void aWaiterOnAFailedLoadFailsDeterministically(@TempDir Path dir) throws Exception {
    int pages = 20;
    Path path = numberedPages(dir, pages);
    ExecutorService threads = Executors.newFixedThreadPool(2);
    try (Arena arena = Arena.ofShared();
        PageFile file = PageFile.open(path);
        BufferManager cache = TestPageCaches.open(file)) {
      try (RandomAccessFile truncate = new RandomAccessFile(path.toFile(), "rw")) {
        truncate.setLength((long) (pages - 1) * NativeFormat.PAGE_SIZE);
      }
      CountDownLatch loading = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      AtomicBoolean first = new AtomicBoolean(true);
      cache.loadHook =
          page -> {
            if (first.getAndSet(false)) {
              loading.countDown();
              await(release);
            }
          };
      Future<?> loader =
          threads.submit(() -> cache.pin(pages - 1, staging(arena), new ScanMetrics()));
      assertTrue(loading.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      Future<?> waiter =
          threads.submit(() -> cache.pin(pages - 1, staging(arena), new ScanMetrics()));
      Thread.sleep(50);
      release.countDown();
      assertFailsWith(FormatException.class, loader, "short page read");
      assertFailsWith(FormatException.class, waiter, "short page read");
      assertEquals(0, cache.status().residentFrames());
      assertEquals(0, cache.status().outstandingPins());
    } finally {
      threads.shutdownNow();
    }
  }

  @Test
  void anInterruptedPageWaitIsACancellationAndTheLoaderStillPublishes(@TempDir Path dir)
      throws Exception {
    int pages = 20;
    Path path = numberedPages(dir, pages);
    ExecutorService threads = Executors.newFixedThreadPool(1);
    try (Arena arena = Arena.ofShared();
        PageFile file = PageFile.open(path);
        BufferManager cache = TestPageCaches.open(file)) {
      CountDownLatch loading = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      cache.loadHook =
          page -> {
            loading.countDown();
            await(release);
          };
      Future<Integer> loader =
          threads.submit(() -> cache.pin(3, staging(arena), new ScanMetrics()));
      assertTrue(loading.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      AtomicReference<Throwable> waitFailure = new AtomicReference<>();
      AtomicBoolean flagKept = new AtomicBoolean();
      Thread waiter =
          new Thread(
              () -> {
                try {
                  cache.pin(3, staging(arena), new ScanMetrics());
                } catch (Throwable t) {
                  waitFailure.set(t);
                }
                flagKept.set(Thread.currentThread().isInterrupted());
              });
      waiter.start();
      Thread.sleep(50);
      waiter.interrupt();
      waiter.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
      CancellationException cancelled =
          assertInstanceOf(CancellationException.class, waitFailure.get());
      assertTrue(cancelled.getMessage().contains("page 3"), cancelled.getMessage());
      assertTrue(flagKept.get(), "the waiter's interrupt status is restored");
      release.countDown();
      int frame = loader.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      cache.loadHook = null;
      cache.unpin(3);
      long loads = cache.status().loads();
      assertEquals(frame, cache.pin(3, staging(arena), new ScanMetrics()), "the page is published");
      assertEquals(loads, cache.status().loads(), "a later reader hits the published page");
      cache.unpin(3);
      assertEquals(0, cache.status().outstandingPins());
    } finally {
      threads.shutdownNow();
    }
  }

  @Test
  void anInterruptedFrameLockWaitIsACancellation(@TempDir Path dir) throws Exception {
    Path path = numberedPages(dir, 20);
    ExecutorService threads = Executors.newFixedThreadPool(1);
    try (Arena arena = Arena.ofShared();
        PageFile file = PageFile.open(path);
        BufferManager cache = TestPageCaches.open(file)) {
      CountDownLatch held = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      Future<?> holder =
          threads.submit(
              () -> {
                cache.frameLock().lock();
                try {
                  held.countDown();
                  await(release);
                } finally {
                  cache.frameLock().unlock();
                }
              });
      assertTrue(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      Thread.currentThread().interrupt();
      try {
        CancellationException cancelled =
            assertThrows(
                CancellationException.class, () -> cache.pin(5, staging(arena), new ScanMetrics()));
        assertTrue(cancelled.getMessage().contains("frame lock"), cancelled.getMessage());
        assertTrue(Thread.currentThread().isInterrupted(), "the interrupt status is restored");
      } finally {
        Thread.interrupted();
        release.countDown();
      }
      holder.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      cache.pin(5, staging(arena), new ScanMetrics());
      cache.unpin(5);
      assertEquals(0, cache.status().outstandingPins());
    } finally {
      threads.shutdownNow();
    }
  }

  @Test
  void aFrameAFailedLoadCouldNotReturnIsReclaimed(@TempDir Path dir) throws Exception {
    int pages = 20;
    Path path = numberedPages(dir, pages);
    MemoryManager memory = managerWithShare(4 * BufferManager.BLOCK_BYTES, Duration.ofMillis(200));
    ExecutorService threads = Executors.newFixedThreadPool(1);
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(path)) {
      BufferManager cache = TestPageCaches.open(file, memory);
      try (RandomAccessFile truncate = new RandomAccessFile(path.toFile(), "rw")) {
        truncate.setLength((long) (pages - 1) * NativeFormat.PAGE_SIZE);
      }
      CountDownLatch held = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      AtomicReference<Future<?>> holder = new AtomicReference<>();
      // The frame was acquired before the hook runs; the lock is held only for the frame's return.
      cache.loadHook =
          page -> {
            holder.set(
                threads.submit(
                    () -> {
                      cache.frameLock().lock();
                      try {
                        held.countDown();
                        await(release);
                      } finally {
                        cache.frameLock().unlock();
                      }
                    }));
            await(held);
          };
      FormatException failure =
          assertThrows(
              FormatException.class, () -> cache.pin(pages - 1, staging(arena), new ScanMetrics()));
      assertTrue(failure.getMessage().contains("short page read"), failure.getMessage());
      assertEquals(1, failure.getSuppressed().length, "the lock timeout is suppressed");
      release.countDown();
      holder.get().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      cache.loadHook = null;
      assertEquals(0, cache.status().outstandingPins());
      assertEquals(
          BufferManager.BLOCK_BYTES,
          cache.evict(MemoryPool.PAGE_CACHE, BufferManager.BLOCK_BYTES),
          "eviction reclaims the orphaned frame and releases its block");
      cache.close();
      assertTrue(cache.isReleased());
      assertTrue(file.drainLeakReports().isEmpty());
      assertEquals(0, pageCacheBytes(memory));
      assertTrue(memory.close().isEmpty());
    } finally {
      threads.shutdownNow();
    }
  }

  @Test
  void aWaiterPastTheWaitTimeoutNamesThePage(@TempDir Path dir) throws Exception {
    int pages = 20;
    MemoryManager memory = managerWithShare(4 * BufferManager.BLOCK_BYTES, Duration.ofMillis(200));
    ExecutorService threads = Executors.newFixedThreadPool(1);
    try (Arena arena = Arena.ofShared();
        PageFile file = PageFile.open(numberedPages(dir, pages));
        BufferManager cache = TestPageCaches.open(file, memory)) {
      CountDownLatch loading = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      cache.loadHook =
          page -> {
            loading.countDown();
            await(release);
          };
      Future<Integer> loader =
          threads.submit(() -> cache.pin(7, staging(arena), new ScanMetrics()));
      assertTrue(loading.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      FormatException timeout =
          assertThrows(
              FormatException.class, () -> cache.pin(7, staging(arena), new ScanMetrics()));
      assertTrue(timeout.getMessage().contains("page 7 was not loaded"), timeout.getMessage());
      release.countDown();
      loader.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      cache.unpin(7);
      cache.loadHook = null;
      assertEquals(0, cache.status().outstandingPins());
    } finally {
      threads.shutdownNow();
    }
  }

  @Test
  void concurrentPinsAndEvictionKeepBytesAndBalance(@TempDir Path dir) throws Exception {
    int pages = 400;
    int workers = 4;
    long stateBytes = (long) pages * Long.BYTES;
    MemoryManager memory = managerWithShare(stateBytes + 2 * BufferManager.BLOCK_BYTES);
    ExecutorService threads = Executors.newFixedThreadPool(workers + 2);
    AtomicBoolean running = new AtomicBoolean(true);
    try (Arena arena = Arena.ofShared();
        PageFile file = PageFile.open(numberedPages(dir, pages));
        BufferManager cache = TestPageCaches.open(file, memory)) {
      List<Future<?>> work = new ArrayList<>();
      for (int worker = 0; worker < workers; worker++) {
        long seed = worker;
        work.add(
            threads.submit(
                () -> {
                  BufferManager.Staging staging = staging(arena);
                  SplittableRandom random = new SplittableRandom(seed);
                  int[] held = new int[3];
                  int[] heldFrames = new int[3];
                  for (int round = 0; round < 4000; round++) {
                    int count = 1 + random.nextInt(3);
                    for (int i = 0; i < count; i++) {
                      held[i] = random.nextInt(pages);
                      heldFrames[i] = cache.pin(held[i], staging, new ScanMetrics());
                    }
                    for (int i = 0; i < count; i++) {
                      MemorySegment view = cache.view(heldFrames[i]);
                      for (long offset = 0; offset < NativeFormat.PAGE_SIZE; offset += 1020) {
                        assertEquals(held[i], view.get(ValueLayout.JAVA_INT_UNALIGNED, offset));
                      }
                    }
                    for (int i = 0; i < count; i++) {
                      cache.unpin(held[i]);
                    }
                  }
                  return null;
                }));
      }
      AtomicInteger snapshots = new AtomicInteger();
      Future<?> evictor =
          threads.submit(
              () -> {
                while (running.get()) {
                  cache.evict(MemoryPool.PAGE_CACHE, BufferManager.BLOCK_BYTES);
                  java.util.concurrent.locks.LockSupport.parkNanos(200_000);
                }
              });
      Future<?> observer =
          threads.submit(
              () -> {
                while (running.get()) {
                  cache.status();
                  snapshots.incrementAndGet();
                }
              });
      for (Future<?> future : work) {
        future.get(2 * TIMEOUT_SECONDS, TimeUnit.SECONDS);
      }
      running.set(false);
      evictor.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      observer.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      assertTrue(snapshots.get() > 0);
      PageCacheStatus status = cache.status();
      assertEquals(0, status.outstandingPins());
      assertEquals(0, status.pinnedFrames());
      assertEquals(
          status.blocks() * BufferManager.BLOCK_BYTES + stateBytes, pageCacheBytes(memory));
      assertEquals(
          status.loads(),
          status.missEvictions() + status.budgetEvictions() + status.residentFrames(),
          "every load starts a residency that ends in exactly one eviction or is still resident");
      assertTrue(pageCacheBytes(memory) <= memory.shareBytes(MemoryPool.PAGE_CACHE));
    } finally {
      running.set(false);
      threads.shutdownNow();
    }
  }

  @Test
  void evictReleasesOnlyFullyFreeBlocksAndReportsExactBytes(@TempDir Path dir) throws Exception {
    int pages = 300;
    long stateBytes = (long) pages * Long.BYTES;
    MemoryManager memory = managerWithShare(stateBytes + 3 * BufferManager.BLOCK_BYTES);
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(numberedPages(dir, pages));
        BufferManager cache = TestPageCaches.open(file, memory)) {
      BufferManager.Staging staging = staging(arena);
      for (int page = 0; page < 2 * BufferManager.BLOCK_FRAMES; page++) {
        touch(cache, page, staging);
      }
      assertEquals(2, cache.status().blocks());
      // Page 0 lives in block 0; keep it pinned.
      int pinned = pinAndCheck(cache, 0, staging, new ScanMetrics());
      long before = pageCacheBytes(memory);
      long released = cache.evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
      assertEquals(before - pageCacheBytes(memory), released);
      assertEquals(BufferManager.BLOCK_BYTES, released, "only the fully free block is released");
      PageCacheStatus status = cache.status();
      assertEquals(1, status.blocks());
      assertEquals(1, status.residentFrames(), "the block's other pages became free");
      assertEquals(2L * BufferManager.BLOCK_FRAMES - 1, status.budgetEvictions());
      assertEquals(0, cache.view(pinned).get(ValueLayout.JAVA_INT, 128));
      cache.unpin(0);
      assertEquals(0, cache.evict(MemoryPool.DERIVED, Long.MAX_VALUE));
    }
  }

  @Test
  void evictReturnsZeroAtOnceWhileTheFrameLockIsBusy(@TempDir Path dir) throws Exception {
    ExecutorService holder = Executors.newSingleThreadExecutor();
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(numberedPages(dir, 8));
        BufferManager cache = TestPageCaches.open(file)) {
      touch(cache, 1, staging(arena));
      CountDownLatch locked = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      Future<?> busy =
          holder.submit(
              () -> {
                cache.frameLock().lock();
                try {
                  locked.countDown();
                  await(release);
                } finally {
                  cache.frameLock().unlock();
                }
              });
      assertTrue(locked.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      long start = System.nanoTime();
      assertEquals(0, cache.evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE));
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1));
      release.countDown();
      busy.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      assertEquals(BufferManager.BLOCK_BYTES, cache.evict(MemoryPool.PAGE_CACHE, 1));
    } finally {
      holder.shutdownNow();
    }
  }

  @Test
  void statusSumsThePinsOfTwoThreads(@TempDir Path dir) throws Exception {
    ExecutorService threads = Executors.newFixedThreadPool(2);
    try (Arena arena = Arena.ofShared();
        PageFile file = PageFile.open(numberedPages(dir, 8));
        BufferManager cache = TestPageCaches.open(file)) {
      CountDownLatch pinned = new CountDownLatch(2);
      CountDownLatch release = new CountDownLatch(1);
      Future<?> a =
          threads.submit(
              () -> {
                BufferManager.Staging staging = staging(arena);
                cache.pin(0, staging, new ScanMetrics());
                cache.pin(1, staging, new ScanMetrics());
                pinned.countDown();
                await(release);
                cache.unpin(0);
                cache.unpin(1);
                return null;
              });
      Future<?> b =
          threads.submit(
              () -> {
                BufferManager.Staging staging = staging(arena);
                cache.pin(1, staging, new ScanMetrics());
                cache.pin(2, staging, new ScanMetrics());
                cache.pin(2, staging, new ScanMetrics());
                pinned.countDown();
                await(release);
                cache.unpin(1);
                cache.unpin(2);
                cache.unpin(2);
                return null;
              });
      assertTrue(pinned.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      PageCacheStatus status = cache.status();
      assertEquals(3, status.pinnedFrames());
      assertEquals(5, status.outstandingPins());
      release.countDown();
      a.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      b.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      assertEquals(0, cache.status().outstandingPins());
    } finally {
      threads.shutdownNow();
    }
  }

  @Test
  void aCleanCloseReleasesEverything(@TempDir Path dir) throws Exception {
    MemoryManager memory = managerWithShare(4 * BufferManager.BLOCK_BYTES);
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(numberedPages(dir, 8))) {
      BufferManager cache = TestPageCaches.open(file, memory);
      touch(cache, 3, staging(arena));
      assertTrue(pageCacheBytes(memory) > 0);
      cache.close();
      cache.close();
      assertTrue(cache.isReleased());
      assertEquals(0, pageCacheBytes(memory));
      assertEquals(0, file.outstandingLeases());
      assertTrue(file.drainLeakReports().isEmpty());
      assertThrows(
          IllegalStateException.class, () -> cache.pin(3, staging(arena), new ScanMetrics()));
      assertTrue(memory.close().isEmpty());
    }
  }

  @Test
  void closeOverAPinDefersTheBlockAndReportsALeak(@TempDir Path dir) throws Exception {
    int pages = 8;
    long stateBytes = (long) pages * Long.BYTES;
    MemoryManager memory = managerWithShare(4 * BufferManager.BLOCK_BYTES);
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(numberedPages(dir, pages))) {
      BufferManager cache = TestPageCaches.open(file, memory);
      BufferManager.Staging staging = staging(arena);
      touch(cache, 2, staging);
      int frame = pinAndCheck(cache, 5, staging, new ScanMetrics());
      cache.close();
      List<String> leaks = file.drainLeakReports();
      assertEquals(1, leaks.size());
      assertTrue(leaks.get(0).contains("1 outstanding pin"), leaks.get(0));
      assertFalse(cache.isReleased());
      assertEquals(stateBytes + BufferManager.BLOCK_BYTES, pageCacheBytes(memory));
      List<MemoryStatus.HolderStatus> leaked = memory.status().holders();
      assertEquals(BufferManager.HOLDER_NAME, leaked.getFirst().name());
      assertEquals(5, cache.view(frame).get(ValueLayout.JAVA_INT, 0), "pinned bytes stay intact");
      assertThrows(IllegalStateException.class, () -> cache.pin(2, staging, new ScanMetrics()));
      cache.unpin(5);
      assertTrue(cache.isReleased());
      assertEquals(0, pageCacheBytes(memory));
      assertEquals(0, file.outstandingLeases());
      assertTrue(memory.close().isEmpty());
    }
  }

  @Test
  void concurrentMissesOfOnePageReadItOnce(@TempDir Path dir) throws Exception {
    int readers = 4;
    ExecutorService threads = Executors.newFixedThreadPool(readers);
    try (Arena arena = Arena.ofShared();
        PageFile file = PageFile.open(numberedPages(dir, 8));
        BufferManager cache = TestPageCaches.open(file)) {
      CountDownLatch loading = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      cache.loadHook =
          page -> {
            loading.countDown();
            await(release);
          };
      List<Future<Integer>> frames = new ArrayList<>();
      frames.add(threads.submit(() -> pinAndCheck(cache, 4, staging(arena), new ScanMetrics())));
      assertTrue(loading.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      for (int reader = 1; reader < readers; reader++) {
        frames.add(threads.submit(() -> pinAndCheck(cache, 4, staging(arena), new ScanMetrics())));
      }
      Thread.sleep(50);
      release.countDown();
      int frame = frames.getFirst().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      for (Future<Integer> other : frames) {
        assertEquals(frame, other.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      }
      assertEquals(1, cache.status().loads());
      assertEquals(readers, cache.status().outstandingPins());
      for (int reader = 0; reader < readers; reader++) {
        cache.unpin(4);
      }
      cache.loadHook = null;
    } finally {
      threads.shutdownNow();
    }
  }

  private static void assertFailsWith(
      Class<? extends Throwable> type, Future<?> future, String fragment) throws Exception {
    try {
      future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (java.util.concurrent.ExecutionException failure) {
      assertEquals(type, failure.getCause().getClass(), String.valueOf(failure.getCause()));
      assertTrue(
          failure.getCause().getMessage().contains(fragment), failure.getCause().getMessage());
      return;
    }
    throw new AssertionError("expected " + type.getSimpleName());
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  @Test
  void framesNeverExceedTheFilePages(@TempDir Path dir) throws Exception {
    try (Arena arena = Arena.ofConfined();
        PageFile file = PageFile.open(numberedPages(dir, 3));
        BufferManager cache = TestPageCaches.open(file)) {
      for (int page = 0; page < 3; page++) {
        touch(cache, page, staging(arena));
      }
      assertEquals(1, cache.status().blocks());
      assertNotEquals(0, cache.status().highWaterFrames());
    }
  }
}
