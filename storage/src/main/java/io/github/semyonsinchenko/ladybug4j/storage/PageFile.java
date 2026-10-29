package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * A read-only positioned source over one page-structured database file, mirroring native read-only
 * file access for storage files. The source owns one {@link NativeFile} descriptor for its whole
 * life, so a thread interrupt never closes it; page bytes reach callers only through a {@link
 * Lease} whose range was validated against the file bounds at lease time, and every page read is a
 * positioned bounded copy into caller memory.
 *
 * <p>Ownership follows the project lease contract: {@link #close()} is idempotent, rejects new
 * leases, and defers the physical descriptor close until every outstanding lease closes; lease
 * close is idempotent; and a close that defers over outstanding leases records a leak report. The
 * source's lease accounting (lease, lease close, source close, leak reports) is synchronized, so
 * several workers may lease and read pages concurrently, as shared read-only indexes do; positioned
 * {@code pread} calls need no shared position. A single lease belongs to one owner; its page reads
 * are safe from several threads while it is open, as the page cache's misses are.
 *
 * <p>Lifetime: the source owns the descriptor ({@code DURABLE} file, {@code EXECUTION_GLOBAL}
 * handle). Parse leases live inside one parse ({@code BATCH_LOCAL}); the whole-file lease of the
 * database's {@link BufferManager} lives as long as that cache ({@code EXECUTION_GLOBAL}). Every
 * lease must close before the file is released.
 */
public final class PageFile implements AutoCloseable {

  private final Path path;
  private final NativeFile file;
  private final long fileSizeBytes;
  private final long filePageCount;
  private final List<String> leakReports = new ArrayList<>();
  private boolean closed;
  private int outstandingLeases;
  private long snapshotChecks;

  private PageFile(Path path, NativeFile file, long fileSizeBytes) {
    this.path = path;
    this.file = file;
    this.fileSizeBytes = fileSizeBytes;
    this.filePageCount = fileSizeBytes / NativeFormat.PAGE_SIZE;
  }

  /**
   * Opens {@code path} read-only after the platform gate and the pending-artifact guard. The file
   * must be a non-empty multiple of the pinned page size, exactly like a native checkpointed
   * database file.
   *
   * @throws PendingWalArtifacts.PendingArtifactException when a WAL or shadow sibling exists; the
   *     descriptor is never opened
   * @throws FormatException when the file cannot be read or is not page-structured
   */
  public static PageFile open(Path path) {
    PlatformSupport.requireSupported();
    PendingWalArtifacts.requireClean(path);
    NativeFile file;
    try {
      file = NativeFile.open(path);
    } catch (NoSuchFileException e) {
      throw new FormatException("database file does not exist", e);
    } catch (IOException e) {
      throw new FormatException("database file cannot be opened read-only", e);
    }
    long size = file.sizeBytes();
    if (size <= 0 || size % NativeFormat.PAGE_SIZE != 0) {
      try {
        file.close();
      } catch (IOException e) {
        System.err.println(
            "ladybug4j: page source open failed and descriptor close failed: " + e.getMessage());
      }
      throw new FormatException(
          "file is not a page-structured database file: size "
              + size
              + " is not a non-empty multiple of "
              + NativeFormat.PAGE_SIZE);
    }
    return new PageFile(path, file, size);
  }

  /** The path this source was opened from, for open-boundary guards such as pending artifacts. */
  public Path path() {
    return path;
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
   * Acquires a read snapshot: repeats the pending-artifact existence check exactly once and returns
   * the token that every storage read entry point requires. Reads inside the snapshot perform no
   * further file-system checks, so an artifact that appears later is detected no later than the
   * next acquisition.
   *
   * @throws PendingWalArtifacts.PendingArtifactException with the same diagnostic as {@link #open}
   */
  public ReadSnapshot acquireReadSnapshot() {
    synchronized (this) {
      if (closed) {
        throw new FormatException("page source is closed; no new read snapshots");
      }
    }
    PendingWalArtifacts.requireClean(path);
    synchronized (this) {
      snapshotChecks++;
      return new ReadSnapshot(this, snapshotChecks);
    }
  }

  /** The number of pending-artifact checks run by {@link #acquireReadSnapshot()}. */
  public synchronized long snapshotChecks() {
    return snapshotChecks;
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
      leakReports.add("descriptor close failed: " + e.getMessage());
    }
  }

  /**
   * The authority for one validated bounded page range. Page reads are positioned bounded copies; a
   * lease never exposes the descriptor or the file system.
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
