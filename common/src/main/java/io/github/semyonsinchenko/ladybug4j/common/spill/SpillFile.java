package io.github.semyonsinchenko.ladybug4j.common.spill;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A finished spill file: an uncompressed Arrow IPC stream of one schema message, record-batch
 * messages and the end-of-stream marker, with the descriptor of every record batch as it was
 * written. The descriptor, never the file, is the authority for where a message starts, how long
 * its metadata and body are, how many rows it holds and what its checksum is, so a reader checks
 * the file against it before it trusts any length the file declares.
 *
 * <p>Lifetime: owned by the run that was spilled; {@link #delete()} removes the file and returns
 * its spill space exactly once, and the execution's spill directory deletes what is left when the
 * execution ends. The object is plan-sized: one per spilled run, one descriptor per batch.
 */
public final class SpillFile {

  /**
   * One record-batch message: the file offset of its continuation token, its metadata length after
   * the 8-byte prefix (padding included), its body's offset and length, its row count, and the
   * CRC32C of its metadata followed by its body.
   */
  public record Message(
      long offset, int metadataLength, long bodyOffset, long bodyLength, long rows, int crc) {}

  private final Path path;
  private final List<IpcField> schema;
  private final List<Message> messages;
  private final long fileBytes;
  private final SpillSpace space;
  private final AtomicBoolean deleted = new AtomicBoolean();

  SpillFile(
      Path path, List<IpcField> schema, List<Message> messages, long fileBytes, SpillSpace space) {
    this.path = path;
    this.schema = List.copyOf(schema);
    this.messages = List.copyOf(messages);
    this.fileBytes = fileBytes;
    this.space = space;
  }

  /** The file's path, inside its execution's spill directory. */
  public Path path() {
    return path;
  }

  /** The physical schema every batch of the file follows, as its top-level IPC fields. */
  public List<IpcField> schema() {
    return schema;
  }

  /** The record batches in write order. */
  public List<Message> messages() {
    return messages;
  }

  /** The number of record batches. */
  public int batchCount() {
    return messages.size();
  }

  /** The rows of all batches. */
  public long rows() {
    long rows = 0;
    for (Message message : messages) {
      rows += message.rows();
    }
    return rows;
  }

  /** The file's size in bytes, end-of-stream marker included; what it holds of the spill space. */
  public long bytes() {
    return fileBytes;
  }

  /** Whether {@link #delete()} ran. */
  public boolean isDeleted() {
    return deleted.get();
  }

  /**
   * Deletes the file and returns its bytes to the spill space; idempotent and callable from any
   * thread. A file that is already gone, such as one whose execution directory was removed first,
   * is not an error.
   *
   * @throws SpillException if the file system refuses the deletion; the space is still returned
   */
  public void delete() {
    if (!deleted.compareAndSet(false, true)) {
      return;
    }
    try {
      Files.deleteIfExists(path);
    } catch (IOException failure) {
      throw new SpillException("cannot delete spill file " + path + ": " + failure, failure);
    } finally {
      space.release(fileBytes);
    }
  }
}
