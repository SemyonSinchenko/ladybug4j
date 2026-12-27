package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.SourceVersion;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;

/**
 * A read-only positioned source over one page-structured database file, mirroring native read-only
 * file access for storage files. The source owns one {@link ByteSource} for its whole life (for a
 * local file a {@link NativeFile} descriptor, which a thread interrupt never closes); page bytes
 * reach callers only through a {@link Lease} whose range was validated against the file bounds at
 * lease time, and every page read is a positioned bounded copy into caller memory.
 *
 * <p>Ownership follows the project lease contract: {@link #close()} is idempotent, rejects new
 * leases, and defers the physical byte-source close until every outstanding lease closes; lease
 * close is idempotent; and a close that defers over outstanding leases records a leak report. The
 * source's lease accounting (lease, lease close, source close, leak reports) is synchronized, so
 * several workers may lease and read pages concurrently, as shared read-only indexes do; positioned
 * {@code pread} calls need no shared position. A single lease belongs to one owner; its page reads
 * are safe from several threads while it is open, as the page cache's misses are.
 *
 * <p>Checkpoint detection: open records the {@link SourceVersion} of the location and the bytes of
 * the header page, read through the byte source. {@link #requireUnchanged} compares the current
 * fingerprint with that baseline; the first mismatch marks the file stale for good, and every later
 * check and snapshot acquisition fails with {@code LBJ-storage-database-changed}. Nothing is ever
 * written or created, and the file is locked only by query snapshots under exclusive reads.
 *
 * <p>Lifetime: the source owns the byte source ({@code DURABLE} file, {@code EXECUTION_GLOBAL}
 * handle). Parse leases live inside one parse ({@code BATCH_LOCAL}); the whole-file lease of the
 * database's {@link BufferManager} lives as long as that cache ({@code EXECUTION_GLOBAL}). Every
 * lease must close before the file is released.
 */
public final class PageFile implements AutoCloseable {

  private final ByteSourceProvider bytes;
  private final String location;
  private final PendingWalArtifacts.Siblings siblings;
  private boolean exclusiveReads;
  private int lockHolders;
  private long lockFallbacks;
  private final ByteSource file;
  private final long fileSizeBytes;
  private final long filePageCount;
  private final SourceVersion baseline;
  private final byte[] baselineHeader;
  private final List<String> leakReports = new ArrayList<>();
  private volatile DatabaseChangedException stale;
  private boolean closed;
  private int outstandingLeases;
  private long snapshotChecks;
  private long headerReads;

  private PageFile(
      ByteSourceProvider bytes,
      String location,
      ByteSource file,
      long fileSizeBytes,
      SourceVersion baseline,
      byte[] baselineHeader) {
    this.bytes = bytes;
    this.location = location;
    this.siblings = PendingWalArtifacts.siblings(bytes, location);
    this.file = file;
    this.fileSizeBytes = fileSizeBytes;
    this.filePageCount = fileSizeBytes / NativeFormat.PAGE_SIZE;
    this.baseline = baseline;
    this.baselineHeader = baselineHeader;
  }

  /**
   * Opens {@code location} read-only through {@code bytes} after the platform gate and the
   * pending-artifact guard, and records the checkpoint fingerprint baseline: the location's
   * version, taken once the file's last write is at least the racy window old (open waits for that,
   * at most one window), then the header page read through the new byte source. The file must be a
   * non-empty multiple of the pinned page size, exactly like a native checkpointed database file.
   *
   * @throws PendingWalArtifacts.PendingArtifactException when a WAL or shadow sibling exists; the
   *     byte source is never opened
   * @throws DatabaseChangedException when the file changes while open waits for the racy window
   * @throws FormatException when the file cannot be read or is not page-structured
   */
  public static PageFile open(ByteSourceProvider bytes, String location) {
    return open(bytes, location, () -> {});
  }

  /** {@link #open(ByteSourceProvider, String)} of the local file {@code path}. */
  public static PageFile open(Path path) {
    return open(LocalFiles.INSTANCE, path.toString(), () -> {});
  }

  /** Opens {@code path}; {@code racyWait} runs once before a racy-window wait, for tests. */
  static PageFile open(Path path, Runnable racyWait) {
    return open(LocalFiles.INSTANCE, path.toString(), racyWait);
  }

  private static PageFile open(ByteSourceProvider bytes, String location, Runnable racyWait) {
    PlatformSupport.requireSupported();
    PendingWalArtifacts.requireClean(bytes, location);
    SourceVersion baseline = CheckpointFingerprint.awaitStable(bytes, location, racyWait);
    ByteSource file;
    try {
      file = bytes.open(location);
    } catch (NoSuchFileException e) {
      throw new FormatException("database file does not exist", e);
    } catch (IOException e) {
      throw new FormatException("database file cannot be opened read-only", e);
    }
    try {
      long size = file.sizeBytes();
      if (size <= 0 || size % NativeFormat.PAGE_SIZE != 0) {
        throw new FormatException(
            "file is not a page-structured database file: size "
                + size
                + " is not a non-empty multiple of "
                + NativeFormat.PAGE_SIZE);
      }
      if (size != baseline.sizeBytes()) {
        throw new DatabaseChangedException(
            location, EnumSet.of(DatabaseChangedException.Component.SIZE));
      }
      byte[] header = new byte[NativeFormat.PAGE_SIZE];
      long read;
      try {
        read = file.read(header, 0, NativeFormat.PAGE_SIZE, 0);
      } catch (IOException e) {
        throw new FormatException("header page read failed", e);
      }
      if (read != NativeFormat.PAGE_SIZE) {
        throw new FormatException("short header page read: " + read + " bytes");
      }
      return new PageFile(bytes, location, file, size, baseline, header);
    } catch (RuntimeException | Error failure) {
      try {
        file.close();
      } catch (IOException e) {
        failure.addSuppressed(e);
      }
      throw failure;
    }
  }

  /** The location this source was opened from, as given. */
  public String location() {
    return location;
  }

  /** The file size in bytes; always a non-empty multiple of {@link NativeFormat#PAGE_SIZE}. */
  public long fileSizeBytes() {
    return fileSizeBytes;
  }

  /** The number of complete pages the file holds. */
  public long filePageCount() {
    return filePageCount;
  }

  /**
   * Acquires a read snapshot: rejects a stale database, validates the checkpoint fingerprint,
   * repeats the pending-artifact existence check, each exactly once, and returns the token that
   * every storage read entry point requires. Reads inside the snapshot perform no further
   * file-system checks; a change of the file is detected at the next validation point, and an
   * artifact that appears later no later than the next acquisition.
   *
   * @throws DatabaseChangedException when the database is stale or its file changed since open; the
   *     database is stale afterwards
   * @throws PendingWalArtifacts.PendingArtifactException with the same diagnostic as {@link #open}
   */
  public PageFileSnapshot acquireReadSnapshot() {
    return acquire(false);
  }

  /**
   * {@link #acquireReadSnapshot()} for one query: under {@link #useExclusiveReads exclusive reads}
   * the snapshot also joins the file's shared record lock, which the query releases through {@link
   * ReadSnapshot#release()} when it ends. Without the option, or when the lock cannot be taken, it
   * is a lock-free snapshot.
   */
  public PageFileSnapshot acquireQuerySnapshot() {
    return acquire(true);
  }

  private PageFileSnapshot acquire(boolean query) {
    synchronized (this) {
      if (closed) {
        throw new FormatException("page source is closed; no new read snapshots");
      }
    }
    boolean locked = query && acquireReadLock();
    try {
      requireUnchanged();
      PendingWalArtifacts.requireClean(siblings);
      synchronized (this) {
        snapshotChecks++;
        return new PageFileSnapshot(this, snapshotChecks, locked);
      }
    } catch (RuntimeException | Error failure) {
      if (locked) {
        releaseReadLock();
      }
      throw failure;
    }
  }

  /**
   * Turns on exclusive reads: while any read snapshot of this file is held, the file holds one
   * shared whole-file record lock, so no native writer can hold its exclusive lock and checkpoint
   * the file underneath the reads. Call once, before the first snapshot. Off by default: a native
   * writer that opens while the lock is held fails at once.
   */
  public synchronized void useExclusiveReads() {
    exclusiveReads = true;
  }

  /** Whether exclusive reads are on. */
  public synchronized boolean exclusiveReads() {
    return exclusiveReads;
  }

  /** Whether this file currently holds its shared record lock; for tests and diagnostics. */
  public synchronized boolean holdsReadLock() {
    return lockHolders > 0;
  }

  /**
   * Joins the shared record lock under exclusive reads: the first holder takes it with a
   * non-blocking {@code fcntl}, later holders share it. Returns {@code false}, and the snapshot
   * keeps the lock-free checks, when the option is off or the lock cannot be taken.
   */
  private synchronized boolean acquireReadLock() {
    if (!exclusiveReads) {
      return false;
    }
    if (lockHolders == 0) {
      try {
        if (!file.tryLockShared()) {
          lockFallbacks++;
          return false;
        }
      } catch (IOException failure) {
        lockFallbacks++;
        return false;
      }
    }
    lockHolders++;
    return true;
  }

  /** Leaves the shared record lock; the last holder releases it. */
  synchronized void releaseReadLock() {
    if (lockHolders <= 0) {
      throw new IllegalStateException("no read lock to release");
    }
    lockHolders--;
    if (lockHolders == 0 && !closed) {
      try {
        file.unlock();
      } catch (IOException failure) {
        throw new FormatException("releasing the read lock of " + location + " failed: " + failure);
      }
    }
  }

  /** The snapshots that ran with the lock-free checks because the shared lock was unavailable. */
  public synchronized long lockFallbacks() {
    return lockFallbacks;
  }

  /** The number of pending-artifact checks run by {@link #acquireReadSnapshot()}. */
  public synchronized long snapshotChecks() {
    return snapshotChecks;
  }

  /**
   * Fails with the first detected change when the database is stale; one volatile read otherwise.
   *
   * @throws DatabaseChangedException when an earlier validation found the file changed
   */
  public void requireNotStale() {
    DatabaseChangedException first = stale;
    if (first != null) {
      throw first.repeated();
    }
  }

  /** Whether a validation found the file changed since open; never cleared. */
  public boolean isStale() {
    return stale != null;
  }

  /**
   * Header scratch pages lent to {@link #requireUnchanged()}: a check borrows one and returns it,
   * so a check allocates no page per call; at most {@value #HEADER_SCRATCH_POOL} are kept, and a
   * concurrent check beyond them allocates its own.
   */
  private static final int HEADER_SCRATCH_POOL = 16;

  private final java.util.concurrent.ConcurrentLinkedQueue<byte[]> headerScratch =
      new java.util.concurrent.ConcurrentLinkedQueue<>();

  /** {@link #requireUnchanged(byte[])} with a header page lent from this file's pool. */
  public void requireUnchanged() {
    byte[] scratch = headerScratch.poll();
    if (scratch == null) {
      scratch = new byte[NativeFormat.PAGE_SIZE];
    }
    try {
      requireUnchanged(scratch);
    } finally {
      if (headerScratch.size() < HEADER_SCRATCH_POOL) {
        headerScratch.offer(scratch);
      }
    }
  }

  /**
   * Validates the checkpoint fingerprint: the location's identity, size, and modification time, and
   * the header page read through this source's byte source into {@code headerScratch}, against the
   * open-time baseline. Allocates no native memory and, while the file is unchanged, only the
   * attribute read's few objects. The first mismatch marks the file stale.
   *
   * @param headerScratch caller-owned scratch of at least one page, reused across calls
   * @throws DatabaseChangedException naming every changed component, or the first change when the
   *     database is already stale
   * @throws FormatException when the source is closed or the attributes cannot be read
   */
  public void requireUnchanged(byte[] headerScratch) {
    requireNotStale();
    if (headerScratch.length < NativeFormat.PAGE_SIZE) {
      throw new IllegalArgumentException("header scratch holds less than one page");
    }
    SourceVersion current;
    try {
      current = bytes.version(location);
    } catch (NoSuchFileException e) {
      current = null;
    } catch (IOException e) {
      throw new FormatException("database file attributes cannot be read", e);
    }
    boolean headerMatches = headerMatches(headerScratch);
    if (current != null && headerMatches && baseline.equals(current)) {
      return;
    }
    EnumSet<DatabaseChangedException.Component> changed =
        current == null
            ? EnumSet.of(DatabaseChangedException.Component.IDENTITY)
            : CheckpointFingerprint.differences(baseline, current);
    if (!headerMatches) {
      changed.add(DatabaseChangedException.Component.HEADER);
    }
    throw markStale(new DatabaseChangedException(location, changed));
  }

  /** Keeps the first change; a later mismatch reports that one again. */
  private synchronized DatabaseChangedException markStale(DatabaseChangedException detected) {
    if (stale == null) {
      stale = detected;
      return detected;
    }
    return stale.repeated();
  }

  /**
   * Reads the header page through the byte source and compares it with the baseline. The read holds
   * a lease count, so a concurrent close defers the byte source's close past it.
   */
  private boolean headerMatches(byte[] scratch) {
    synchronized (this) {
      if (closed) {
        throw new FormatException("page source is closed; the fingerprint cannot be validated");
      }
      outstandingLeases++;
      headerReads++;
    }
    try {
      long read = file.read(scratch, 0, NativeFormat.PAGE_SIZE, 0);
      return read == NativeFormat.PAGE_SIZE
          && Arrays.equals(
              scratch, 0, NativeFormat.PAGE_SIZE, baselineHeader, 0, NativeFormat.PAGE_SIZE);
    } catch (IOException e) {
      throw new FormatException("header page read failed during fingerprint validation", e);
    } finally {
      releaseLease();
    }
  }

  /**
   * The number of header-page reads made by fingerprint validations, all through one byte source.
   */
  public synchronized long fingerprintHeaderReads() {
    return headerReads;
  }

  /** The open-time attribute baseline. */
  SourceVersion baseline() {
    return baseline;
  }

  /** A copy of the open-time header page. */
  byte[] baselineHeader() {
    return baselineHeader.clone();
  }

  /** Leases a validated bounded range of pages. */
  public synchronized Lease lease(PageRange range) {
    if (closed) {
      throw new FormatException("page source is closed; no new leases");
    }
    if (range.isAbsent()) {
      throw new FormatException("cannot lease the absent page range");
    }
    if (range.endPageExclusive() > filePageCount) {
      throw new FormatException(
          "page range " + range + " leaves the file's " + filePageCount + " pages");
    }
    outstandingLeases++;
    return new Lease(range);
  }

  /** Leases exactly one page. */
  public Lease leasePage(int pageIdx) {
    return lease(PageRange.exact(pageIdx));
  }

  /** Leases every page of the file, for the long-lived misses of a {@link BufferManager}. */
  public Lease leaseWholeFile() {
    if (filePageCount > Integer.MAX_VALUE) {
      throw new FormatException("file of " + filePageCount + " pages exceeds the page index range");
    }
    return lease(new PageRange(0, (int) filePageCount));
  }

  /** Leases the page range holding the page-zero header. */
  public Lease leaseHeaderPage() {
    return leasePage(0);
  }

  /**
   * Idempotently closes the source. New leases are rejected immediately; when leases are still
   * outstanding a leak is reported and the physical close is deferred until their last close.
   */
  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    if (outstandingLeases == 0) {
      closeFile();
    } else {
      leakReports.add(
          "closed with "
              + outstandingLeases
              + " outstanding page lease(s); "
              + "physical close deferred");
    }
  }

  /** Outstanding lease count; a healthy parse reaches zero before close. */
  public synchronized int outstandingLeases() {
    return outstandingLeases;
  }

  /**
   * Records a leak observed by a borrower of this file, such as a page cache closed over pins, so
   * every leak of one file drains from one place.
   */
  synchronized void recordLeak(String report) {
    leakReports.add(report);
  }

  /** Returns and clears the recorded leak reports. */
  public synchronized List<String> drainLeakReports() {
    List<String> drained = List.copyOf(leakReports);
    leakReports.clear();
    return drained;
  }

  private synchronized void releaseLease() {
    outstandingLeases--;
    if (closed && outstandingLeases == 0) {
      closeFile();
    }
  }

  private void closeFile() {
    try {
      file.close();
    } catch (IOException e) {
      leakReports.add("byte source close failed: " + e.getMessage());
    }
  }

  /**
   * The authority for one validated bounded page range. Page reads are positioned bounded copies; a
   * lease never exposes the byte source.
   */
  public final class Lease implements AutoCloseable {

    private final PageRange range;
    private boolean leaseClosed;

    private Lease(PageRange range) {
      this.range = range;
    }

    /** The validated range this lease grants. */
    public PageRange range() {
      return range;
    }

    /**
     * Reads the page at {@code indexWithinLease} into a fresh {@value NativeFormat#PAGE_SIZE}-byte
     * array. The index must fall inside the leased range and the source must still be open; a
     * failed read never corrupts the lease.
     */
    public byte[] readPage(int indexWithinLease) {
      byte[] page = new byte[NativeFormat.PAGE_SIZE];
      readPage(indexWithinLease, page, 0);
      return page;
    }

    /** Reads one leased page into {@code dest} at {@code destOffset}. */
    public void readPage(int indexWithinLease, byte[] dest, int destOffset) {
      if (destOffset < 0 || destOffset > dest.length - NativeFormat.PAGE_SIZE) {
        throw new FormatException("destination holds no room for one page at offset " + destOffset);
      }
      long fileOffset = pageFileOffset(indexWithinLease);
      long read;
      try {
        read = file.read(dest, destOffset, NativeFormat.PAGE_SIZE, fileOffset);
      } catch (IOException e) {
        throw new FormatException("page read failed at file offset " + fileOffset, e);
      }
      requireWholePage(read, fileOffset);
    }

    /**
     * Reads the {@code count} consecutive leased pages from {@code firstIndexWithinLease} into
     * {@code dest} at {@code destOffset} with one byte-source request, so a remote source pays one
     * round trip for a contiguous range instead of one per page. Same bounds and short-read rules
     * as {@link #readPage(int, byte[], int)}.
     */
    public void readPages(int firstIndexWithinLease, int count, byte[] dest, int destOffset) {
      if (count < 1 || count > range.numPages()) {
        throw new FormatException("page count " + count + " leaves the leased range " + range);
      }
      long length = (long) count * NativeFormat.PAGE_SIZE;
      if (destOffset < 0 || destOffset > dest.length - length) {
        throw new FormatException(
            "destination holds no room for " + count + " pages at offset " + destOffset);
      }
      long fileOffset = pageFileOffset(firstIndexWithinLease);
      pageFileOffset(firstIndexWithinLease + count - 1);
      long read;
      try {
        read = file.read(dest, destOffset, (int) length, fileOffset);
      } catch (IOException e) {
        throw new FormatException("page read failed at file offset " + fileOffset, e);
      }
      if (read != length) {
        throw new FormatException(
            "short page read: " + read + " of " + length + " bytes at offset " + fileOffset);
      }
    }

    /**
     * Reads one leased page into the {@value NativeFormat#PAGE_SIZE} bytes remaining in the direct
     * buffer {@code dest}, which may be a reused buffer over governed native frame memory. Takes no
     * monitor: positioned reads share no position, and the lease range was validated when the lease
     * was granted.
     */
    public void readPage(int indexWithinLease, ByteBuffer dest) {
      if (dest.remaining() != NativeFormat.PAGE_SIZE) {
        throw new FormatException("destination holds " + dest.remaining() + " bytes, not one page");
      }
      long fileOffset = pageFileOffset(indexWithinLease);
      long read;
      try {
        read = file.read(dest, fileOffset);
      } catch (IOException e) {
        throw new FormatException("page read failed at file offset " + fileOffset, e);
      }
      requireWholePage(read, fileOffset);
    }

    private long pageFileOffset(int indexWithinLease) {
      if (leaseClosed) {
        throw new FormatException("page lease is closed");
      }
      if (indexWithinLease < 0 || indexWithinLease >= range.numPages()) {
        throw new FormatException(
            "page index " + indexWithinLease + " leaves the leased range " + range);
      }
      long fileOffset =
          (long) range.startPageIdx() * NativeFormat.PAGE_SIZE
              + (long) indexWithinLease * NativeFormat.PAGE_SIZE;
      long expectedEnd = fileOffset + NativeFormat.PAGE_SIZE;
      if (expectedEnd > fileSizeBytes) {
        throw new FormatException(
            "page read [" + fileOffset + ", " + expectedEnd + ") leaves the file");
      }
      return fileOffset;
    }

    private static void requireWholePage(long read, long fileOffset) {
      if (read != NativeFormat.PAGE_SIZE) {
        throw new FormatException(
            "short page read: "
                + read
                + " of "
                + NativeFormat.PAGE_SIZE
                + " bytes at offset "
                + fileOffset);
      }
    }

    /** Idempotently releases the lease; the last lease close completes a deferred source close. */
    @Override
    public void close() {
      if (leaseClosed) {
        return;
      }
      leaseClosed = true;
      releaseLease();
    }
  }
}
