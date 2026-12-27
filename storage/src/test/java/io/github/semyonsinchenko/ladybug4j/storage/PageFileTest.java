package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PageFileTest {

  @Test
  void opensPageStructuredFilesAndReportsGeometry(@TempDir Path tempDir) {
    Path db = Fixtures.copy("databases/fixture-db", tempDir);
    try (PageFile file = PageFile.open(db)) {
      assertEquals(81920, file.fileSizeBytes());
      assertEquals(20, file.filePageCount());
    }
  }

  @Test
  void refusesNonPageStructuredOrMissingFiles(@TempDir Path tempDir) throws Exception {
    Path notPaged = tempDir.resolve("not-paged.bin");
    java.nio.file.Files.write(notPaged, new byte[100]);
    FormatException failure = assertThrows(FormatException.class, () -> PageFile.open(notPaged));
    assertTrue(failure.getMessage().contains("page-structured"));
    assertTrue(java.nio.file.Files.write(tempDir.resolve("empty.bin"), new byte[0]) != null);
    assertThrows(FormatException.class, () -> PageFile.open(tempDir.resolve("empty.bin")));
    Path absent = tempDir.resolve("absent.bin");
    failure = assertThrows(FormatException.class, () -> PageFile.open(absent));
    assertEquals("database file does not exist", failure.getMessage());
    assertFalse(failure.getMessage().contains(absent.toString()));
  }

  @Test
  void leasesValidateRangesAgainstFileBounds(@TempDir Path tempDir) {
    Path db = Fixtures.copy("databases/fixture-db", tempDir);
    try (PageFile file = PageFile.open(db)) {
      file.lease(new PageRange(0, 20)).close();
      file.lease(new PageRange(19, 1)).close();
      FormatException beyond =
          assertThrows(FormatException.class, () -> file.lease(new PageRange(15, 6)));
      assertTrue(beyond.getMessage().contains("leaves the file"));
      assertThrows(FormatException.class, () -> file.lease(PageRange.absent()));
    }
  }

  @Test
  void readsWholePagesBoundedCopies(@TempDir Path tempDir) {
    Path db = Fixtures.copy("databases/fixture-db", tempDir);
    byte[] goldenPageZero = Fixtures.bytes("header/valid-page-zero.bin");
    try (PageFile file = PageFile.open(db);
        PageFile.Lease lease = file.leasePage(0)) {
      assertArrayEquals(goldenPageZero, lease.readPage(0));
      assertEquals(PageRange.exact(0), lease.range());
      FormatException outside = assertThrows(FormatException.class, () -> lease.readPage(1));
      assertTrue(outside.getMessage().contains("leaves the leased range"));
      byte[] reusable = new byte[NativeFormat.PAGE_SIZE + 8];
      lease.readPage(0, reusable, 8);
      byte[] shifted = new byte[NativeFormat.PAGE_SIZE];
      System.arraycopy(reusable, 8, shifted, 0, NativeFormat.PAGE_SIZE);
      assertArrayEquals(goldenPageZero, shifted);
      FormatException noRoom =
          assertThrows(
              FormatException.class,
              () -> lease.readPage(0, new byte[NativeFormat.PAGE_SIZE - 1], 0));
      assertTrue(noRoom.getMessage().contains("destination"));
    }
  }

  @Test
  void closeRejectsNewLeasesAndDefersPhysicalReleaseUntilLeasesClose(@TempDir Path tempDir) {
    Path db = Fixtures.copy("databases/fixture-db", tempDir);
    PageFile file = PageFile.open(db);
    PageFile.Lease lease = file.leasePage(0);
    file.close();
    assertFalse(file.drainLeakReports().isEmpty(), "closing over an open lease reports a leak");
    assertEquals(1, file.outstandingLeases());
    assertThrows(FormatException.class, () -> file.leasePage(1));
    // The deferred channel still serves outstanding leases.
    assertNotNull(lease.readPage(0));
    lease.close();
    assertEquals(0, file.outstandingLeases());
    file.close();
    FormatException closed = assertThrows(FormatException.class, () -> file.leasePage(0));
    assertTrue(closed.getMessage().contains("closed"));
    // Lease reads fail after the deferred close completed.
    assertThrows(FormatException.class, () -> lease.readPage(0));
  }

  @Test
  void closeAndLeaseCloseAreIdempotent(@TempDir Path tempDir) {
    Path db = Fixtures.copy("databases/fixture-db", tempDir);
    PageFile file = PageFile.open(db);
    PageFile.Lease lease = file.leasePage(0);
    file.close();
    file.close();
    lease.close();
    lease.close();
    assertEquals(0, file.outstandingLeases());
    assertTrue(file.drainLeakReports().size() == 1);
    assertTrue(file.drainLeakReports().isEmpty());
  }

  @Test
  void parserExceptionsStillReleaseTheirLeases(@TempDir Path tempDir) {
    Path db = Fixtures.copy("databases/fixture-db", tempDir);
    PageFile file = PageFile.open(db);
    try {
      assertThrows(
          FormatException.class,
          () -> {
            try (PageFile.Lease lease = file.lease(new PageRange(0, 2))) {
              lease.readPage(5);
            }
          });
      assertEquals(0, file.outstandingLeases());
      assertTrue(file.drainLeakReports().isEmpty());
    } finally {
      file.close();
    }
    assertTrue(file.drainLeakReports().isEmpty());
  }

  @Test
  void readsReflectTheCommittedFixtureBytes(@TempDir Path tempDir) {
    Path multi = Fixtures.copy("databases/fixture-db-multi", tempDir);
    try (PageFile file = PageFile.open(multi);
        PageFile.Lease lease = file.leasePage(0)) {
      assertEquals(44, file.filePageCount());
      assertEquals('L', lease.readPage(0)[0]);
      assertEquals('B', lease.readPage(0)[1]);
    }
  }

  @Test
  void repeatedInterruptsDuringWholeFileReadsLeaveTheHandleUsable(@TempDir Path tempDir)
      throws Exception {
    Path multi = Fixtures.copy("databases/fixture-db-multi", tempDir);
    byte[] expected = java.nio.file.Files.readAllBytes(multi);
    try (PageFile file = PageFile.open(multi);
        PageFile.Lease lease = file.leaseWholeFile()) {
      int pages = lease.range().numPages();
      AtomicBoolean stop = new AtomicBoolean();
      AtomicReference<Throwable> failure = new AtomicReference<>();
      CountDownLatch started = new CountDownLatch(1);
      Thread reader =
          new Thread(
              () -> {
                byte[] page = new byte[NativeFormat.PAGE_SIZE];
                started.countDown();
                try {
                  for (int round = 0; round < 200 && !stop.get(); round++) {
                    for (int p = 0; p < pages; p++) {
                      lease.readPage(p, page, 0);
                    }
                  }
                } catch (Throwable t) {
                  failure.set(t);
                }
              });
      reader.start();
      started.await();
      while (reader.isAlive()) {
        reader.interrupt();
        Thread.onSpinWait();
      }
      reader.join(30_000);
      stop.set(true);
      assertEquals(null, failure.get());
      byte[] page = new byte[NativeFormat.PAGE_SIZE];
      for (int p = 0; p < pages; p++) {
        lease.readPage(p, page, 0);
        byte[] slice = new byte[NativeFormat.PAGE_SIZE];
        System.arraycopy(expected, p * NativeFormat.PAGE_SIZE, slice, 0, NativeFormat.PAGE_SIZE);
        assertArrayEquals(slice, page, "page " + p);
      }
    }
  }
}
