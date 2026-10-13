package io.github.semyonsinchenko.ladybug4j.storage.wal;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Read-only positioned input over one WAL artifact with a fixed snapshot of the file length,
 * mirroring native read-only WAL access. Every read is a bounds-checked positioned copy into caller
 * memory; the artifact is never read into one array and never opened for writing.
 *
 * <p>All offset arithmetic is checked against the snapshotted size before any read or allocation,
 * so a file that grows or shrinks after open cannot extend a scan beyond the snapshot.
 *
 * <p>Lifetime: the input owns the channel for one inspection ({@code EXECUTION_GLOBAL}); {@code
 * close()} is idempotent and every read after it fails.
 */
public final class WalInput implements AutoCloseable {

  private final FileChannel channel;
  private final long sizeBytes;
  private boolean closed;

  private WalInput(FileChannel channel, long sizeBytes) {
    this.channel = channel;
    this.sizeBytes = sizeBytes;
  }

  /** Opens {@code path} read-only after the platform gate and snapshots its length. */
  public static WalInput open(Path path) {
    PlatformSupport.requireSupported();
    FileChannel channel;
    long size;
    try {
      channel = FileChannel.open(path, StandardOpenOption.READ);
      size = channel.size();
    } catch (NoSuchFileException e) {
      throw new FormatException("WAL artifact does not exist: " + path, e);
    } catch (IOException e) {
      throw new FormatException("WAL artifact cannot be opened read-only: " + path, e);
    }
    return new WalInput(channel, size);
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
    ByteBuffer buffer = ByteBuffer.wrap(dest, destOffset, length);
    long position = offset;
    try {
      while (buffer.hasRemaining()) {
        int read = channel.read(buffer, position);
        if (read < 0) {
          throw new FormatException("WAL ended at offset " + position + " inside a checked read");
        }
        if (read == 0) {
          throw new FormatException("WAL read made no progress at offset " + position);
        }
        position += read;
      }
    } catch (IOException e) {
      throw new FormatException("WAL read failed at offset " + position, e);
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

  /** Idempotently closes the channel. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      channel.close();
    } catch (IOException e) {
      System.err.println("ladybug4j: WAL input close failed: " + e.getClass().getSimpleName());
    }
  }
}
