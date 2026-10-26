package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;

/**
 * The proof that the pending-artifact check ran for one read of an open database file. Obtained
 * only through {@link PageFile#acquireReadSnapshot()}; table scans, degree and count helpers, and
 * index-store open require it, so no storage read can start without a fresh check at acquisition
 * and no read repeats the check per call.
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

  /** Rejects a snapshot acquired on another file; an identity check with no file-system call. */
  void requireFile(PageFile expected, String reader) {
    if (file != expected) {
      throw new FormatException(
          reader + ": read snapshot belongs to " + file.path() + ", not " + expected.path());
    }
  }
}
