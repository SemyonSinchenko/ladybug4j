package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.io.RandomAccessFile;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PageFramesTest {

  private static final int PAGES = 8;

  /** A file whose page {@code p} holds the byte {@code p + 1} in every position. */
  private static Path numberedPages(Path dir) throws Exception {
    byte[] bytes = new byte[PAGES * NativeFormat.PAGE_SIZE];
    for (int page = 0; page < PAGES; page++) {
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

  private static final PageRange ALL = new PageRange(0, PAGES);

  @Test
  void hitsMissesAndClockEviction(@TempDir Path dir) throws Exception {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    ScanMetrics metrics = new ScanMetrics();
    try (MemoryScope scope = MemoryScope.create("frames", ScopeRole.WORKER);
        PageFile file = PageFile.open(numberedPages(dir));
        PageFrames frames = new PageFrames(file, 2, governor, scope, metrics)) {
      int first = frames.pin(0, ALL);
      assertEquals(1, frames.page(first).get(ValueLayout.JAVA_BYTE, 100));
      frames.unpin(first);
      int again = frames.pin(0, ALL);
      assertEquals(first, again);
      frames.unpin(again);
      assertEquals(1, metrics.pagesRead());
      assertEquals(1, metrics.pageHits());

      int second = frames.pin(1, ALL);
      frames.unpin(second);
      assertEquals(2, frames.residentFrames());
      int third = frames.pin(2, ALL);
      assertEquals(3, frames.page(third).get(ValueLayout.JAVA_BYTE, 4095));
      frames.unpin(third);
      assertEquals(1, frames.evictions());
      assertEquals(1, metrics.pageEvictions());
      assertEquals(2, frames.highWaterResidentFrames());
      assertEquals(3, metrics.pagesRead());
      assertEquals(4, metrics.pagePins());
      assertEquals(3L * NativeFormat.PAGE_SIZE, metrics.bytesRead());
    }
  }

  @Test
  void repeatedPagesAreReadOnceWhileTheWorkingSetFits(@TempDir Path dir) throws Exception {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    ScanMetrics metrics = new ScanMetrics();
    try (MemoryScope scope = MemoryScope.create("frames-reuse", ScopeRole.WORKER);
        PageFile file = PageFile.open(numberedPages(dir));
        PageFrames frames = new PageFrames(file, PAGES, governor, scope, metrics)) {
      for (int round = 0; round < 10; round++) {
        for (int page = 0; page < PAGES; page++) {
          int frame = frames.pin(page, ALL);
          assertEquals(page + 1, frames.page(frame).get(ValueLayout.JAVA_BYTE, 7));
          frames.unpin(frame);
        }
      }
      assertEquals(PAGES, metrics.pagesRead());
      assertEquals(0, metrics.pageEvictions());
    }
  }

  @Test
  void everyFramePinnedFailsWithTheBudgetDiagnostic(@TempDir Path dir) throws Exception {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    ScanMetrics metrics = new ScanMetrics();
    try (MemoryScope scope = MemoryScope.create("frames-pinned", ScopeRole.WORKER);
        PageFile file = PageFile.open(numberedPages(dir));
        PageFrames frames = new PageFrames(file, 2, governor, scope, metrics)) {
      int a = frames.pin(0, ALL);
      int b = frames.pin(1, ALL);
      long pinsBefore = metrics.pagePins();
      MemoryLimitExceededException denied =
          assertThrows(MemoryLimitExceededException.class, () -> frames.pin(2, ALL));
      assertTrue(denied.getMessage().contains("page-access budget of 2 frames"));
      assertEquals(pinsBefore, metrics.pagePins(), "a failed pin is not counted");
      frames.unpin(a);
      frames.unpin(b);
      frames.unpin(frames.pin(2, ALL));
    }
  }

  @Test
  void pagesOutsideTheRangeOrFileAndShortReadsAreRejected(@TempDir Path dir) throws Exception {
    Path path = numberedPages(dir);
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("frames-bounds", ScopeRole.WORKER);
        PageFile file = PageFile.open(path);
        PageFrames frames = new PageFrames(file, 4, governor, scope, new ScanMetrics())) {
      FormatException outside =
          assertThrows(FormatException.class, () -> frames.pin(3, new PageRange(0, 3)));
      assertTrue(outside.getMessage().contains("page 3 leaves the declared range"));
      assertTrue(outside.getMessage().contains(new PageRange(0, 3).toString()));
      assertThrows(FormatException.class, () -> frames.pin(-1, ALL));
      assertThrows(FormatException.class, () -> frames.pin(PAGES, new PageRange(0, PAGES + 1)));
      assertThrows(FormatException.class, () -> frames.pin(0, PageRange.absent()));
      try (RandomAccessFile truncate = new RandomAccessFile(path.toFile(), "rw")) {
        truncate.setLength((long) (PAGES - 1) * NativeFormat.PAGE_SIZE);
      }
      FormatException shortRead =
          assertThrows(FormatException.class, () -> frames.pin(PAGES - 1, ALL));
      assertTrue(shortRead.getMessage().contains("short page read"));
      assertEquals(0, frames.outstandingPins());
      assertEquals(0, frames.residentFrames());
    }
  }

  @Test
  void closeOverAPinReportsALeakAndDefersRelease(@TempDir Path dir) throws Exception {
    MemoryMetrics memoryMetrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(1L << 20, memoryMetrics);
    try (MemoryScope scope = MemoryScope.create("frames-close", ScopeRole.WORKER);
        PageFile file = PageFile.open(numberedPages(dir))) {
      PageFrames frames = new PageFrames(file, 4, governor, scope, new ScanMetrics());
      assertEquals(4L * NativeFormat.PAGE_SIZE, governor.outstandingBytes());
      assertTrue(memoryMetrics.snapshot().highWaterBytes() >= 4L * NativeFormat.PAGE_SIZE);
      assertEquals(1, file.outstandingLeases());
      int frame = frames.pin(5, ALL);
      frames.close();
      frames.close();
      java.util.List<String> leaks = file.drainLeakReports();
      assertEquals(1, leaks.size());
      assertTrue(leaks.get(0).contains("1 outstanding pin"), leaks.get(0));
      assertFalse(frames.isReleased());
      assertEquals(4L * NativeFormat.PAGE_SIZE, governor.outstandingBytes());
      assertEquals(6, frames.page(frame).get(ValueLayout.JAVA_BYTE, 0));
      assertThrows(IllegalStateException.class, () -> frames.pin(0, ALL));
      frames.unpin(frame);
      assertTrue(frames.isReleased());
      assertEquals(0, governor.outstandingBytes());
      assertTrue(memoryMetrics.snapshot().highWaterBytes() >= 4L * NativeFormat.PAGE_SIZE);
      assertEquals(0, file.outstandingLeases());
      assertEquals(0, scope.registeredOwners());
    }
  }

  @Test
  void pageSlicesAreReadOnly(@TempDir Path dir) throws Exception {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("frames-readonly", ScopeRole.WORKER);
        PageFile file = PageFile.open(numberedPages(dir));
        PageFrames frames = new PageFrames(file, 2, governor, scope, new ScanMetrics())) {
      int frame = frames.pin(0, ALL);
      assertTrue(frames.page(frame).isReadOnly());
      assertThrows(
          IllegalArgumentException.class,
          () -> frames.page(frame).set(ValueLayout.JAVA_BYTE, 0, (byte) 9));
      assertEquals(NativeFormat.PAGE_SIZE, frames.page(frame).byteSize());
      frames.unpin(frame);
    }
  }

  @Test
  void deniedFrameBudgetLeavesNoLeaseOrReservation(@TempDir Path dir) throws Exception {
    MemoryGovernor governor = new MemoryGovernor(NativeFormat.PAGE_SIZE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("frames-denied", ScopeRole.WORKER);
        PageFile file = PageFile.open(numberedPages(dir))) {
      assertThrows(
          MemoryLimitExceededException.class,
          () -> new PageFrames(file, 4, governor, scope, new ScanMetrics()));
      assertEquals(0, governor.outstandingBytes());
      assertEquals(0, file.outstandingLeases());
    }
  }

  @Test
  void aPinnedPageKeepsItsBytesWhileOtherPagesCycleThroughTheFrames(@TempDir Path dir)
      throws Exception {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("frames-pinned-stable", ScopeRole.WORKER);
        PageFile file = PageFile.open(numberedPages(dir));
        PageFrames frames = new PageFrames(file, 2, governor, scope, new ScanMetrics())) {
      int held = frames.pin(0, ALL);
      for (int page = 1; page < PAGES; page++) {
        int frame = frames.pin(page, ALL);
        assertTrue(frame != held, "page " + page + " reused the pinned frame");
        assertEquals(page + 1, frames.page(frame).get(ValueLayout.JAVA_BYTE, 9));
        frames.unpin(frame);
        assertEquals(1, frames.page(held).get(ValueLayout.JAVA_BYTE, 9));
      }
      assertEquals(PAGES - 2, frames.evictions());
      frames.unpin(held);
    }
  }
}
