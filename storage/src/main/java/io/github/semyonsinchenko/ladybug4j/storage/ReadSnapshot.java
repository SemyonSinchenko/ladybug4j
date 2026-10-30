package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;

/**
 * The proof that the stale check, the checkpoint fingerprint validation, and the pending-artifact
 * check ran for one read of an open database file. Obtained only through {@link
 * PageFile#acquireReadSnapshot()}; table scans, degree and count helpers, and index-store open
 * require it, so no storage read can start without fresh checks at acquisition and no read repeats
 * them per call. Readers that publish results built inside the snapshot validate the fingerprint
 * again through {@link #requireUnchanged} after their last read.
 *
 * <p>This is a storage-local token, not an MVCC snapshot: the file is read-only and checkpointed,
 * so the token carries only its file identity and acquisition sequence.
 *
 * <p>Lifetime: one read ({@code EXECUTION_GLOBAL}); holds no lease, buffer, or handle.
 */
public final class ReadSnapshot {

  private final PageFile file;
  private final long sequence;

  ReadSnapshot(PageFile file, long sequence) {
    this.file = file;
    this.sequence = sequence;
  }

  /** The page file this snapshot was acquired on. */
  public PageFile file() {
    return file;
  }

  /** The acquisition sequence number on its file, starting at one. */
  public long sequence() {
    return sequence;
  }

  /**
   * Validates the checkpoint fingerprint of this snapshot's file; see {@link
   * PageFile#requireUnchanged}.
   *
   * @throws CheckpointFingerprint.DatabaseChangedException when the file changed since open or the
   *     database is stale
   */
  public void requireUnchanged(byte[] headerScratch) {
    file.requireUnchanged(headerScratch);
  }

  /** Rejects a snapshot acquired on another file; an identity check with no file-system call. */
  void requireFile(PageFile expected, String reader) {
    if (file != expected) {
      throw new FormatException(
          reader + ": read snapshot belongs to " + file.path() + ", not " + expected.path());
    }
  }
}
