package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.io.RandomAccessFile;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PagePinsTest {

  static final int PAGES = 8;

  private static final PageRange ALL = new PageRange(0, PAGES);

  /** A file whose page {@code p} holds the byte {@code p + 1} in every position. */
  static Path numberedPages(Path dir, int pages) throws Exception {
    byte[] bytes = new byte[pages * NativeFormat.PAGE_SIZE];
    for (int page = 0; page < pages; page++) {
      java.util.Arrays.fill(
          bytes,
          page * NativeFormat.PAGE_SIZE,
          (page + 1) * NativeFormat.PAGE_SIZE,
          (byte) (page + 1));
    }
    Path path = dir.resolve("pages.bin");
    Files.write(path, bytes);
    return path;
  }

  @Test
  void aLocalRepinTakesNoSecondSharedPin(@TempDir Path dir) throws Exception {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    ScanMetrics metrics = new ScanMetrics();
    try (MemoryScope scope = MemoryScope.create("pins", ScopeRole.WORKER);
        PageFile file = PageFile.open(numberedPages(dir, PAGES));
        BufferManager cache = TestPageCaches.open(file);
        PagePins pins = new PagePins(cache, 4, metrics)) {
      int first = pins.pin(0, ALL);
      assertEquals(1, pins.page(first).get(ValueLayout.JAVA_BYTE, 100));
      int again = pins.pin(0, ALL);
      assertEquals(first, again);
      assertEquals(1, cache.status().outstandingPins(), "one shared pin per page per window");
      assertEquals(2, pins.outstandingPins());
      pins.unpin(again);
      pins.unpin(first);
      assertEquals(1, cache.status().outstandingPins(), "kept until the window ends");
      assertEquals(1, metrics.pagesRead());
      assertEquals(1, metrics.pageHits());
      assertEquals(2, metrics.pagePins());
      assertEquals(NativeFormat.PAGE_SIZE, metrics.bytesRead());
    }
  }

  @Test
  void endWindowReturnsEverySharedPin(@TempDir Path dir) throws Exception {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    ScanMetrics metrics = new ScanMetrics();
    try (MemoryScope scope = MemoryScope.create("pins-window", ScopeRole.WORKER);
        PageFile file = PageFile.open(numberedPages(dir, PAGES));
        BufferManager cache = TestPageCaches.open(file);
        PagePins pins = new PagePins(cache, PAGES, metrics)) {
      for (int round = 0; round < 3; round++) {
        for (int page = 0; page < PAGES; page++) {
          int entry = pins.pin(page, ALL);
          assertEquals(page + 1, pins.page(entry).get(ValueLayout.JAVA_BYTE, 7));
          pins.unpin(entry);
        }
        assertEquals(PAGES, cache.status().outstandingPins());
        pins.endWindow();
        assertEquals(0, cache.status().outstandingPins());
        assertEquals(0, pins.heldPages());
      }
      assertEquals(PAGES, metrics.pagesRead(), "later windows hit the shared cache");
      assertEquals(2L * PAGES, metrics.pageHits());
    }
  }

  @Test
  void aFullTableGivesUpLocallyUnpinnedPagesFirst(@TempDir Path dir) throws Exception {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("pins-full", ScopeRole.WORKER);
        PageFile file = PageFile.open(numberedPages(dir, PAGES));
        BufferManager cache = TestPageCaches.open(file);
        PagePins pins = new PagePins(cache, 2, new ScanMetrics())) {
      int held = pins.pin(0, ALL);
      for (int page = 1; page < PAGES; page++) {
        int entry = pins.pin(page, ALL);
        assertTrue(entry != held, "page " + page + " took the locally pinned entry");
        assertEquals(page + 1, pins.page(entry).get(ValueLayout.JAVA_BYTE, 9));
        pins.unpin(entry);
        assertEquals(1, pins.page(held).get(ValueLayout.JAVA_BYTE, 9));
        assertTrue(cache.status().outstandingPins() <= pins.capacity());
      }
      assertEquals(2, cache.status().outstandingPins());
      pins.unpin(held);
      pins.endWindow();
      assertEquals(0, cache.status().outstandingPins());
    }
  }

  @Test
  void everyEntryLocallyPinnedFailsDeterministically(@TempDir Path dir) throws Exception {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    ScanMetrics metrics = new ScanMetrics();
    try (MemoryScope scope = MemoryScope.create("pins-pinned", ScopeRole.WORKER);
        PageFile file = PageFile.open(numberedPages(dir, PAGES));
        BufferManager cache = TestPageCaches.open(file);
        PagePins pins = new PagePins(cache, 2, metrics)) {
      int a = pins.pin(0, ALL);
      int b = pins.pin(1, ALL);
      long pinsBefore = metrics.pagePins();
      MemoryLimitExceededException denied =
          assertThrows(MemoryLimitExceededException.class, () -> pins.pin(2, ALL));
      assertTrue(denied.getMessage().contains("page pin capacity of 2 pages"));
      assertEquals(pinsBefore, metrics.pagePins(), "a failed pin is not counted");
      assertEquals(2, cache.status().outstandingPins());
      pins.unpin(a);
      pins.unpin(b);
      pins.unpin(pins.pin(2, ALL));
      pins.endWindow();
      assertEquals(0, cache.status().outstandingPins());
    }
  }

  @Test
  void pagesOutsideTheRangeOrFileAndShortReadsAreRejected(@TempDir Path dir) throws Exception {
    Path path = numberedPages(dir, PAGES);
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("pins-bounds", ScopeRole.WORKER);
        PageFile file = PageFile.open(path);
        BufferManager cache = TestPageCaches.open(file);
        PagePins pins = new PagePins(cache, 4, new ScanMetrics())) {
      FormatException outside =
          assertThrows(FormatException.class, () -> pins.pin(3, new PageRange(0, 3)));
      assertTrue(outside.getMessage().contains("page 3 leaves the declared range"));
      assertTrue(outside.getMessage().contains(new PageRange(0, 3).toString()));
      assertThrows(FormatException.class, () -> pins.pin(-1, ALL));
      assertThrows(FormatException.class, () -> pins.pin(PAGES, new PageRange(0, PAGES + 1)));
      assertThrows(FormatException.class, () -> pins.pin(0, PageRange.absent()));
      try (RandomAccessFile truncate = new RandomAccessFile(path.toFile(), "rw")) {
        truncate.setLength((long) (PAGES - 1) * NativeFormat.PAGE_SIZE);
      }
      FormatException shortRead =
          assertThrows(FormatException.class, () -> pins.pin(PAGES - 1, ALL));
      assertTrue(shortRead.getMessage().contains("short page read"));
      assertEquals(0, pins.heldPages());
      assertEquals(0, cache.status().outstandingPins());
      assertEquals(0, cache.status().residentFrames());
    }
  }

  @Test
  void closeReturnsSharedPins(@TempDir Path dir) throws Exception {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("pins-close", ScopeRole.WORKER);
        PageFile file = PageFile.open(numberedPages(dir, PAGES));
        BufferManager cache = TestPageCaches.open(file)) {
      PagePins pins = new PagePins(cache, 4, new ScanMetrics());
      assertEquals(0, governor.outstandingBytes(), "pins hold no staging page");
      pins.unpin(pins.pin(5, ALL));
      pins.pin(6, ALL);
      pins.close();
      pins.close();
      assertEquals(0, cache.status().outstandingPins());
      assertEquals(0, governor.outstandingBytes());
      assertEquals(0, scope.registeredOwners());
      java.util.List<String> leaks = file.drainLeakReports();
      assertEquals(1, leaks.size());
      assertTrue(leaks.get(0).contains("1 outstanding local pin"), leaks.get(0));
      assertThrows(IllegalStateException.class, () -> pins.pin(0, ALL));
    }
  }

  @Test
  void openingPinsAllocatesNoNativeOwner(@TempDir Path dir) throws Exception {
    try (PageFile file = PageFile.open(numberedPages(dir, PAGES));
        BufferManager cache = TestPageCaches.open(file)) {
      long owners = cache.governor().metrics().snapshot().ownersAllocated();
      try (PagePins pins = new PagePins(cache, 4, new ScanMetrics())) {
        pins.unpin(pins.pin(3, ALL));
      }
      // The miss grew the cache by one block; the pins themselves allocated nothing.
      assertEquals(owners + 1, cache.governor().metrics().snapshot().ownersAllocated());
      try (PagePins pins = new PagePins(cache, 4, new ScanMetrics())) {
        pins.unpin(pins.pin(3, ALL));
        pins.unpin(pins.pin(4, ALL));
      }
      assertEquals(owners + 1, cache.governor().metrics().snapshot().ownersAllocated());
    }
  }
}
