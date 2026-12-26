package io.github.semyonsinchenko.ladybug4j.storage.wal;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.storage.LocalFiles;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/**
 * Read-only positioned input over one WAL artifact with a fixed snapshot of the file length,
 * mirroring native read-only WAL access. Every read is a bounds-checked positioned copy into caller
 * memory through the {@link ByteSource} of its location (for a local file a descriptor, which a
 * thread interrupt does not close); the artifact is never read into one array and never opened for
 * writing.
 *
 * <p>All offset arithmetic is checked against the snapshotted size before any read or allocation,
 * so a file that grows or shrinks after open cannot extend a scan beyond the snapshot.
 *
 * <p>Lifetime: the input owns the byte source for one inspection ({@code EXECUTION_GLOBAL}); {@code
 * close()} is idempotent and every read after it fails.
 */
public final class WalInput implements AutoCloseable {

  private final ByteSource file;
  private final long sizeBytes;
  private boolean closed;

  private WalInput(ByteSource file) {
    this.file = file;
    this.sizeBytes = file.sizeBytes();
  }

  /** Opens the local file {@code path} read-only and snapshots its length. */
  public static WalInput open(Path path) {
    return open(LocalFiles.INSTANCE, path.toString());
  }

  /** Opens {@code location} read-only through {@code bytes} and snapshots its length. */
  public static WalInput open(ByteSourceProvider bytes, String location) {
    ByteSource file;
    try {
      file = bytes.open(location);
    } catch (NoSuchFileException e) {
      throw new FormatException("WAL artifact does not exist: " + location, e);
    } catch (IOException e) {
      throw new FormatException("WAL artifact cannot be opened read-only: " + location, e);
    }
    return new WalInput(file);
  }

  /** The file length snapshotted at open; scans never read past it. */
  public long sizeBytes() {
    return sizeBytes;
  }

  /**
   * Reads exactly {@code length} bytes at {@code offset} into {@code dest} at {@code destOffset}.
   * The whole range must lie inside the snapshotted size; the check happens before any read.
   */
  public void read(long offset, byte[] dest, int destOffset, int length) {
    requireReadableRange(offset, length);
    if (destOffset < 0 || destOffset > dest.length - length) {
      throw new IllegalArgumentException(
          "destination [" + destOffset + ", " + (destOffset + length) + ") holds " + dest.length);
    }
    long read;
    try {
      read = file.read(dest, destOffset, length, offset);
    } catch (IOException e) {
      throw new FormatException("WAL read failed at offset " + offset, e);
    }
    if (read != length) {
      throw new FormatException(
          "WAL ended at offset " + (offset + read) + " inside a checked read");
    }
  }

  /** Reads exactly {@code length} bytes at {@code offset} into a fresh array. */
  public byte[] read(long offset, int length) {
    requireReadableRange(offset, length);
    byte[] dest = new byte[length];
    read(offset, dest, 0, length);
    return dest;
  }

  private void requireReadableRange(long offset, int length) {
    if (closed) {
      throw new FormatException("WAL input is closed");
    }
    if (length < 0) {
      throw new IllegalArgumentException("negative WAL read length " + length);
    }
    if (offset < 0 || offset > sizeBytes || length > sizeBytes - offset) {
      throw new FormatException(
          "read ["
              + offset
              + ", "
              + (offset < 0 ? "invalid" : offset + length)
              + ") leaves the snapshotted WAL size of "
              + sizeBytes);
    }
  }

  /** Idempotently closes the descriptor. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      file.close();
    } catch (IOException e) {
      System.err.println("ladybug4j: WAL input close failed: " + e.getMessage());
    }
  }
}
