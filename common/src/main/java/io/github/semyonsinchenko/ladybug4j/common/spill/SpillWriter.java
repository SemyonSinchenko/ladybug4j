package io.github.semyonsinchenko.ladybug4j.common.spill;

import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * Writes one spill file as an uncompressed Arrow IPC stream. The record-batch metadata is built
 * from the batch's field nodes and buffer sizes, and each body buffer is written straight from the
 * run's own segment to the file channel, eight-byte aligned, without an intermediate copy. Every
 * message's bytes are reserved from the spill space before they are written, and their CRC32C is
 * kept in the file's descriptor.
 *
 * <p>Lifetime: one writer per file, used by one thread. {@link #finish()} writes the end-of-stream
 * marker and hands the file over as a {@link SpillFile}; {@link #close()} without {@code finish}
 * deletes the partial file and returns its space, so a failed or cancelled spill leaves nothing.
 */
public final class SpillWriter implements AutoCloseable {

  /** The largest slice written or checksummed per call; {@code asByteBuffer} needs an int size. */
  private static final long SLICE_BYTES = 1L << 30;

  /** The end-of-stream marker: the continuation token and a zero metadata length. */
  private static final long END_OF_STREAM_BYTES = 8;

  private final Path path;
  private final List<IpcField> schema;
  private final SpillSpace space;
  private final MemoryMetrics metrics;
  private final FileChannel file;
  private final List<SpillFile.Message> messages = new ArrayList<>();
  private final CRC32C crc = new CRC32C();

  /** Spill space reserved for the bytes written so far, the end-of-stream marker included. */
  private long reserved;

  private boolean finished;
  private boolean closed;

  /** The file {@link #finish()} handed over; {@code null} before. */
  private SpillFile finishedFile;

  private SpillWriter(
      Path path, List<IpcField> schema, SpillSpace space, MemoryMetrics metrics, FileChannel file) {
    this.path = path;
    this.schema = schema;
    this.space = space;
    this.metrics = metrics;
    this.file = file;
  }

  /**
   * Creates {@code path}, which must not exist, and writes the schema message.
   *
   * @throws SpillException if the file cannot be created or the space is exhausted; nothing stays
   */
  static SpillWriter create(
      Path path, List<IpcField> schema, SpillSpace space, MemoryMetrics metrics) {
    FileChannel file;
    try {
      file =
          FileChannel.open(
              path,
              StandardOpenOption.CREATE_NEW,
              StandardOpenOption.WRITE,
              StandardOpenOption.READ);
    } catch (IOException failure) {
      throw new SpillException("cannot create spill file " + path + ": " + failure, failure);
    }
    SpillWriter writer = new SpillWriter(path, schema, space, metrics, file);
    try {
      ByteBuffer metadata = IpcMessages.schema(schema);
      writer.reserve(prefixedLength(metadata.remaining()) + END_OF_STREAM_BYTES);
      writer.writeMetadata(metadata);
      return writer;
    } catch (IOException failure) {
      writer.close();
      throw new SpillException("cannot write spill file " + path + ": " + failure, failure);
    } catch (RuntimeException | Error failure) {
      writer.close();
      throw failure;
    }
  }

  /** The file being written. */
  public Path path() {
    return path;
  }

  /**
   * Writes {@code batch} as one record-batch message.
   *
   * @throws SpillException if the space is exhausted or the file system fails; the writer is then
   *     unusable and {@link #close()} removes the partial file
   */
  public void write(SpillBatch batch) {
    if (finished || closed) {
      throw new IllegalStateException("spill writer of " + path + " is finished");
    }
    List<MemorySegment> buffers = batch.buffers();
    long[] offsets = new long[buffers.size()];
    long body = 0;
    for (int b = 0; b < offsets.length; b++) {
      offsets[b] = body;
      body = align8(body + buffers.get(b).byteSize());
    }
    ByteBuffer metadata = metadata(batch, offsets, body);
    long prefixed = prefixedLength(metadata.remaining());
    reserve(prefixed + body);
    try {
      long start = file.position();
      crc.reset();
      ByteBuffer checked = metadata.duplicate();
      int metadataBytes = metadata.remaining();
      writeMetadata(metadata);
      // The checksum covers the metadata as stored, its zero padding included.
      crc.update(checked);
      crc.update(new byte[(int) (prefixed - 8 - metadataBytes)]);
      long bodyStart = file.position();
      for (int b = 0; b < offsets.length; b++) {
        long pad = offsets[b] - (file.position() - bodyStart);
        if (pad > 0) {
          writeZeros(pad);
        }
        writeSegment(buffers.get(b));
      }
      long tail = body - (file.position() - bodyStart);
      if (tail > 0) {
        writeZeros(tail);
      }
      // The metadata length excludes the 8-byte prefix; padding is part of the metadata.
      messages.add(
          new SpillFile.Message(
              start, (int) (prefixed - 8), bodyStart, body, batch.rows(), (int) crc.getValue()));
      metrics.recordCopy(CopyReason.SPILL, body);
    } catch (IOException failure) {
      throw new SpillException("cannot write spill file " + path + ": " + failure, failure);
    }
  }

  /**
   * Writes the end-of-stream marker, forces nothing to disk (a spill file never outlives its
   * process), and returns the finished file.
   */
  public SpillFile finish() {
    if (finished || closed) {
      throw new IllegalStateException("spill writer of " + path + " is finished");
    }
    try {
      writeFully(prefix(0));
      file.close();
    } catch (IOException failure) {
      throw new SpillException("cannot write spill file " + path + ": " + failure, failure);
    }
    finished = true;
    finishedFile = new SpillFile(path, schema, messages, reserved, space);
    return finishedFile;
  }

  /**
   * Removes this writer's file, finished or not, and returns its space; idempotent. The execution's
   * spill directory calls it when the execution ends.
   */
  void discard() {
    if (finishedFile != null) {
      finishedFile.delete();
    } else {
      close();
    }
  }

  /** Removes an unfinished file and returns its space; after {@link #finish()} it does nothing. */
  @Override
  public void close() {
    if (closed || finished) {
      closed = true;
      return;
    }
    closed = true;
    try {
      file.close();
    } catch (IOException ignored) {
      // The file is deleted next; a close failure leaves nothing to keep.
    }
    try {
      Files.deleteIfExists(path);
    } catch (IOException failure) {
      throw new SpillException("cannot delete spill file " + path + ": " + failure, failure);
    } finally {
      space.release(reserved);
      reserved = 0;
    }
  }

  private void reserve(long bytes) {
    space.reserve(bytes);
    reserved += bytes;
  }

  private void writeSegment(MemorySegment segment) throws IOException {
    long size = segment.byteSize();
    for (long at = 0; at < size; at += SLICE_BYTES) {
      ByteBuffer slice = segment.asSlice(at, Math.min(SLICE_BYTES, size - at)).asByteBuffer();
      crc.update(slice.duplicate());
      writeFully(slice);
    }
  }

  private void writeZeros(long bytes) throws IOException {
    byte[] zeros = new byte[(int) bytes];
    crc.update(zeros);
    writeFully(ByteBuffer.wrap(zeros));
  }

  /**
   * Writes one message's encapsulation: the continuation marker, the padded metadata length, the
   * metadata, and the zero padding that ends it on an eight-byte boundary.
   */
  private void writeMetadata(ByteBuffer metadata) throws IOException {
    int metadataBytes = metadata.remaining();
    long padded = prefixedLength(metadataBytes) - 8;
    writeFully(prefix((int) padded));
    writeFully(metadata);
    writeFully(ByteBuffer.allocate((int) (padded - metadataBytes)));
  }

  private static ByteBuffer prefix(int metadataLength) {
    ByteBuffer prefix = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
    prefix.putInt(0, IpcMessages.CONTINUATION).putInt(4, metadataLength);
    return prefix;
  }

  private void writeFully(ByteBuffer bytes) throws IOException {
    while (bytes.hasRemaining()) {
      file.write(bytes);
    }
  }

  private static ByteBuffer metadata(SpillBatch batch, long[] offsets, long bodyLength) {
    List<SpillBatch.FieldNode> batchNodes = batch.nodes();
    List<IpcMessages.Node> nodes = new ArrayList<>(batchNodes.size());
    for (SpillBatch.FieldNode node : batchNodes) {
      nodes.add(new IpcMessages.Node(node.length(), node.nullCount()));
    }
    List<MemorySegment> segments = batch.buffers();
    List<IpcMessages.Body> buffers = new ArrayList<>(segments.size());
    for (int b = 0; b < segments.size(); b++) {
      buffers.add(new IpcMessages.Body(offsets[b], segments.get(b).byteSize()));
    }
    return IpcMessages.recordBatch(batch.rows(), nodes, buffers, bodyLength);
  }

  /** The bytes a message's metadata takes in the file: the 8-byte prefix, padded to 8. */
  private static long prefixedLength(int metadataBytes) {
    return align8(8L + metadataBytes);
  }

  private static long align8(long bytes) {
    return (bytes + 7) & ~7L;
  }
}
