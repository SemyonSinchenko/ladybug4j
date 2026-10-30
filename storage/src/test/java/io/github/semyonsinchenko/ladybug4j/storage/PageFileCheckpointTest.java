package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException.Component;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The checkpoint fingerprint of a page file: the open sequence with its racy-window wait, every
 * changed component, the stale state, and the absence of locks and sidecar access. Every change is
 * written to a temp copy of a fixture, never to a committed fixture.
 */
@Timeout(60)
class PageFileCheckpointTest {

  private static final int PAGE = NativeFormat.PAGE_SIZE;
  private static final long WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

  @TempDir Path tempDir;

  /** A temp copy whose modification time lies an hour back, so open does not wait. */
  private Path oldCopy() throws IOException {
    Path db = Fixtures.copy("databases/fixture-db", tempDir);
    setModifiedNanos(db, CheckpointFingerprint.wallClockNanos() - TimeUnit.HOURS.toNanos(1) + 7);
    return db;
  }

  private static void setModifiedNanos(Path path, long nanos) throws IOException {
    Files.setLastModifiedTime(path, FileTime.from(nanos, TimeUnit.NANOSECONDS));
  }

  private static long modifiedNanos(Path path) throws IOException {
    return Files.getLastModifiedTime(path).to(TimeUnit.NANOSECONDS);
  }

  private static void write(Path path, long offset, byte[] bytes) throws IOException {
    try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
      channel.write(ByteBuffer.wrap(bytes), offset);
    }
  }

  private static byte[] read(Path path, long offset) throws IOException {
    try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
      ByteBuffer page = ByteBuffer.allocate(PAGE);
      channel.read(page, offset);
      return page.array();
    }
  }

  private static DatabaseChangedException assertChanged(PageFile file, Component only) {
    DatabaseChangedException changed =
        assertThrows(DatabaseChangedException.class, () -> file.requireUnchanged(new byte[PAGE]));
    assertEquals(EnumSet.of(only), changed.components(), changed.getMessage());
    assertTrue(changed.firstDetection());
    assertTrue(changed.getMessage().startsWith(DatabaseChangedException.DIAGNOSTIC));
    assertTrue(file.isStale());
    return changed;
  }

  @Test
  void openRecordsTheFixturesAttributesAndPageZero() throws Exception {
    Path db = oldCopy();
    CheckpointFingerprint expected = CheckpointFingerprint.read(db);
    try (PageFile file = PageFile.open(db)) {
      assertEquals(expected, file.baseline());
      assertEquals(Files.size(db), file.baseline().sizeBytes());
      assertEquals(Files.getAttribute(db, "basic:fileKey"), file.baseline().fileKey());
      assertArrayEquals(Fixtures.bytes("header/valid-page-zero.bin"), file.baselineHeader());
    }
  }

  @Test
  void anUnchangedFileValidatesManyTimes() throws Exception {
    Path db = oldCopy();
    try (PageFile file = PageFile.open(db)) {
      byte[] scratch = new byte[PAGE];
      for (int i = 0; i < 200; i++) {
        file.requireUnchanged(scratch);
        file.requireNotStale();
      }
      assertFalse(file.isStale());
      assertEquals(200, file.fingerprintHeaderReads());
      assertEquals(0, file.outstandingLeases());
    }
  }

  @Test
  void anOldFileOpensWithoutWaiting() throws Exception {
    Path db = oldCopy();
    AtomicBoolean waited = new AtomicBoolean();
    try (PageFile file = PageFile.open(db, () -> waited.set(true))) {
      assertFalse(waited.get(), "an old file does not wait for the racy window");
      assertEquals(modifiedNanos(db), file.baseline().modifiedNanos());
    }
  }

  @Test
  void aFreshlyWrittenFileOpensAfterAtMostTheRacyWindow() throws Exception {
    Path db = Fixtures.copy("databases/fixture-db", tempDir);
    long now = CheckpointFingerprint.wallClockNanos();
    setModifiedNanos(db, now % 1_000_000_000L == 0 ? now + 1 : now);
    AtomicBoolean waited = new AtomicBoolean();
    long start = System.nanoTime();
    try (PageFile file = PageFile.open(db, () -> waited.set(true))) {
      long elapsed = System.nanoTime() - start;
      long captured = CheckpointFingerprint.wallClockNanos();
      assertTrue(waited.get(), "a fresh file waits for the racy window");
      assertTrue(elapsed < WINDOW_NANOS + TimeUnit.SECONDS.toNanos(1), "bounded wait: " + elapsed);
      assertTrue(
          captured - file.baseline().modifiedNanos() >= WINDOW_NANOS,
          "baseline modification time lies at least the window before the capture");
      file.requireUnchanged(new byte[PAGE]);
    }
  }

  @Test
  void aWriteDuringTheRacyWaitRefusesOpen() throws Exception {
    Path db = Fixtures.copy("databases/fixture-db", tempDir);
    setModifiedNanos(db, CheckpointFingerprint.wallClockNanos() + 1);
    Runnable writer =
        () -> {
          Thread thread =
              new Thread(
                  () -> {
                    try {
                      write(db, Files.size(db), new byte[PAGE]);
                    } catch (IOException e) {
                      throw new IllegalStateException(e);
                    }
                  });
          thread.start();
          try {
            thread.join(TimeUnit.SECONDS.toMillis(10));
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        };
    DatabaseChangedException changed =
        assertThrows(DatabaseChangedException.class, () -> PageFile.open(db, writer));
    assertTrue(changed.components().contains(Component.SIZE), changed.getMessage());
    assertTrue(changed.components().contains(Component.MODIFIED_TIME), changed.getMessage());
  }

  @Test
  void anInterruptDuringTheRacyWaitIsKeptAndTheWaitStaysBounded() throws Exception {
    Path db = Fixtures.copy("databases/fixture-db", tempDir);
    setModifiedNanos(db, CheckpointFingerprint.wallClockNanos() + 1);
    Thread caller = Thread.currentThread();
    long start = System.nanoTime();
    boolean interruptedAfter;
    try (PageFile file = PageFile.open(db, caller::interrupt)) {
      long elapsed = System.nanoTime() - start;
      interruptedAfter = Thread.interrupted();
      assertTrue(elapsed < WINDOW_NANOS + TimeUnit.SECONDS.toNanos(1), "bounded wait: " + elapsed);
      assertTrue(
          CheckpointFingerprint.wallClockNanos() - file.baseline().modifiedNanos() >= WINDOW_NANOS,
          "an interrupt does not cut the wait short");
    } finally {
      Thread.interrupted();
    }
    assertTrue(interruptedAfter, "the interrupt status is kept");
  }

  @Test
  void anInPlacePageRewriteChangesTheModificationTime() throws Exception {
    Path db = oldCopy();
    try (PageFile file = PageFile.open(db)) {
      write(db, 5L * PAGE, read(db, 5L * PAGE));
      assertChanged(file, Component.MODIFIED_TIME);
    }
  }

  @Test
  void aFileRenamedOverThePathChangesTheIdentity() throws Exception {
    Path db = oldCopy();
    Path replacement = tempDir.resolve("replacement");
    Files.copy(db, replacement, StandardCopyOption.COPY_ATTRIBUTES);
    try (PageFile file = PageFile.open(db)) {
      Files.move(
          replacement, db, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      DatabaseChangedException changed =
          assertThrows(DatabaseChangedException.class, () -> file.requireUnchanged(new byte[PAGE]));
      assertTrue(changed.components().contains(Component.IDENTITY), changed.getMessage());
      assertFalse(changed.components().contains(Component.HEADER), changed.getMessage());
      assertFalse(changed.components().contains(Component.SIZE), changed.getMessage());
    }
  }

  @Test
  void truncationAndExtensionChangeTheSize() throws Exception {
    Path db = oldCopy();
    long size = Files.size(db);
    try (PageFile file = PageFile.open(db)) {
      try (FileChannel channel = FileChannel.open(db, StandardOpenOption.WRITE)) {
        channel.truncate(size - PAGE);
      }
      DatabaseChangedException changed =
          assertThrows(DatabaseChangedException.class, () -> file.requireUnchanged(new byte[PAGE]));
      assertTrue(changed.components().contains(Component.SIZE), changed.getMessage());
    }
    Path extended = tempDir.resolve("extended");
    Files.copy(Fixtures.path("databases/fixture-db"), extended);
    setModifiedNanos(extended, modifiedNanos(db) - TimeUnit.HOURS.toNanos(1));
    try (PageFile file = PageFile.open(extended)) {
      write(extended, size, new byte[2 * PAGE]);
      DatabaseChangedException changed =
          assertThrows(DatabaseChangedException.class, () -> file.requireUnchanged(new byte[PAGE]));
      assertTrue(changed.components().contains(Component.SIZE), changed.getMessage());
    }
  }

  @Test
  void aHeaderOnlyChangeWithTheModificationTimeRestoredNamesTheHeaderOnly() throws Exception {
    Path db = oldCopy();
    try (PageFile file = PageFile.open(db)) {
      long baselineModified = file.baseline().modifiedNanos();
      byte[] header = read(db, 0);
      header[100] ^= 1;
      write(db, 0, header);
      setModifiedNanos(db, baselineModified);
      assertEquals(baselineModified, modifiedNanos(db));
      assertChanged(file, Component.HEADER);
    }
  }

  @Test
  void aStaleFileStaysStaleAfterItsBytesAndTimeAreRestored() throws Exception {
    Path db = oldCopy();
    try (PageFile file = PageFile.open(db)) {
      long baselineModified = file.baseline().modifiedNanos();
      byte[] original = read(db, 5L * PAGE);
      byte[] changed = original.clone();
      changed[0] ^= 1;
      write(db, 5L * PAGE, changed);
      assertChanged(file, Component.MODIFIED_TIME);
      write(db, 5L * PAGE, original);
      setModifiedNanos(db, baselineModified);
      DatabaseChangedException again =
          assertThrows(DatabaseChangedException.class, file::acquireReadSnapshot);
      assertFalse(again.firstDetection());
      assertEquals(EnumSet.of(Component.MODIFIED_TIME), again.components());
      assertThrows(DatabaseChangedException.class, file::requireNotStale);
      assertThrows(DatabaseChangedException.class, () -> file.requireUnchanged(new byte[PAGE]));
      assertTrue(file.isStale());
      assertEquals(0, file.outstandingLeases());
    }
  }

  @Test
  void aChangedFileWithAPendingWalReportsTheChange() throws Exception {
    Path db = oldCopy();
    try (PageFile file = PageFile.open(db)) {
      file.acquireReadSnapshot();
      write(db, 5L * PAGE, read(db, 5L * PAGE));
      Path wal = Path.of(db + ".wal");
      Files.writeString(wal, "pending");
      DatabaseChangedException changed =
          assertThrows(DatabaseChangedException.class, file::acquireReadSnapshot);
      assertTrue(changed.firstDetection());
      assertTrue(file.isStale());
      assertEquals(1, file.snapshotChecks());
      assertEquals("pending", Files.readString(wal));
    }
  }

  @Test
  void aSnapshotAcquisitionValidatesTheFingerprint() throws Exception {
    Path db = oldCopy();
    try (PageFile file = PageFile.open(db)) {
      assertEquals(1, file.acquireReadSnapshot().sequence());
      assertEquals(1, file.fingerprintHeaderReads());
      write(db, 5L * PAGE, read(db, 5L * PAGE));
      assertThrows(DatabaseChangedException.class, file::acquireReadSnapshot);
      assertEquals(1, file.snapshotChecks());
    }
  }

  @Test
  void openAndReadsTakeNoLockOnTheDataFile() throws Exception {
    Path db = oldCopy();
    Object inode = Files.getAttribute(db, "unix:ino");
    long pid = ProcessHandle.current().pid();
    try (PageFile file = PageFile.open(db);
        PageFile.Lease lease = file.leaseWholeFile()) {
      for (int i = 0; i < 5; i++) {
        file.acquireReadSnapshot();
        lease.readPage(i);
      }
      for (String line : Files.readAllLines(Path.of("/proc/locks"))) {
        String[] fields = line.trim().split("\\s+");
        // "<n>: POSIX ADVISORY WRITE <pid> <maj>:<min>:<inode> <start> <end>"; a blocked waiter
        // line carries an extra "->" field first.
        int shift = fields.length > 1 && fields[1].equals("->") ? 1 : 0;
        if (fields.length < 6 + shift) {
          continue;
        }
        boolean ours = fields[4 + shift].equals(Long.toString(pid));
        boolean thisFile = fields[5 + shift].endsWith(":" + inode);
        assertFalse(ours && thisFile, "lock on the data file: " + line);
      }
    }
  }

  @Test
  void aLeftoverCheckpointSidecarNeitherBlocksNorChanges() throws Exception {
    Path db = oldCopy();
    Path intent = Path.of(db + ".checkpoint.intent.lock");
    Path apply = Path.of(db + ".checkpoint.apply.lock");
    for (Path sidecar : List.of(intent, apply)) {
      Files.writeString(sidecar, "left by a crash");
      setModifiedNanos(sidecar, modifiedNanos(db) + 11);
    }
    long intentModified = modifiedNanos(intent);
    long applyModified = modifiedNanos(apply);
    try (PageFile file = PageFile.open(db);
        PageFile.Lease lease = file.leasePage(1)) {
      file.acquireReadSnapshot();
      assertArrayEquals(read(db, PAGE), lease.readPage(0));
      file.requireUnchanged(new byte[PAGE]);
      assertFalse(file.isStale());
    }
    assertEquals("left by a crash", Files.readString(intent));
    assertEquals("left by a crash", Files.readString(apply));
    assertEquals(intentModified, modifiedNanos(intent));
    assertEquals(applyModified, modifiedNanos(apply));
  }

  @Test
  void validationOfAClosedFileFailsWithoutMarkingItStale() throws Exception {
    Path db = oldCopy();
    PageFile file = PageFile.open(db);
    file.close();
    assertThrows(
        io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException.class,
        () -> file.requireUnchanged(new byte[PAGE]));
    assertFalse(file.isStale());
  }
}
