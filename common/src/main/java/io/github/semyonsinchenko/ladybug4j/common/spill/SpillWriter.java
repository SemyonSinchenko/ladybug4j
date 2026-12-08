package io.github.semyonsinchenko.ladybug4j.common.spill;

import com.google.flatbuffers.FlatBufferBuilder;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;
import org.apache.arrow.flatbuf.Buffer;
import org.apache.arrow.flatbuf.FieldNode;
import org.apache.arrow.flatbuf.MessageHeader;
import org.apache.arrow.flatbuf.RecordBatch;
import org.apache.arrow.vector.ipc.WriteChannel;
import org.apache.arrow.vector.ipc.message.IpcOption;
import org.apache.arrow.vector.ipc.message.MessageSerializer;
import org.apache.arrow.vector.types.pojo.Schema;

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
  private final Schema schema;
  private final SpillSpace space;
  private final MemoryMetrics metrics;
  private final FileChannel file;
  private final WriteChannel channel;
  private final List<SpillFile.Message> messages = new ArrayList<>();
  private final CRC32C crc = new CRC32C();

  /** Spill space reserved for the bytes written so far, the end-of-stream marker included. */
  private long reserved;

  private boolean finished;
  private boolean closed;

  /** The file {@link #finish()} handed over; {@code null} before. */
  private SpillFile finishedFile;

  private SpillWriter(
      Path path, Schema schema, SpillSpace space, MemoryMetrics metrics, FileChannel file) {
    this.path = path;
    this.schema = schema;
    this.space = space;
    this.metrics = metrics;
    this.file = file;
    this.channel = new WriteChannel(file);
  }

  /**
   * Creates {@code path}, which must not exist, and writes the schema message.
   *
   * @throws SpillException if the file cannot be created or the space is exhausted; nothing stays
   */
  static SpillWriter create(Path path, Schema schema, SpillSpace space, MemoryMetrics metrics) {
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
      ByteBuffer metadata = MessageSerializer.serializeMetadata(schema, IpcOption.DEFAULT);
      writer.reserve(prefixedLength(metadata.remaining()) + END_OF_STREAM_BYTES);
      MessageSerializer.writeMessageBuffer(
          writer.channel, metadata.remaining(), metadata, IpcOption.DEFAULT);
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
      long start = channel.getCurrentPosition();
      crc.reset();
      ByteBuffer checked = metadata.duplicate();
      int metadataBytes = metadata.remaining();
      int written =
          MessageSerializer.writeMessageBuffer(
              channel, metadata.remaining(), metadata, IpcOption.DEFAULT);
      if (written != prefixed) {
        throw new SpillException(
            "spill file " + path + ": wrote " + written + " metadata bytes, expected " + prefixed);
      }
      // The checksum covers the metadata as stored, its zero padding included.
      crc.update(checked);
      crc.update(new byte[(int) (prefixed - 8 - metadataBytes)]);
      long bodyStart = channel.getCurrentPosition();
      for (int b = 0; b < offsets.length; b++) {
        long pad = offsets[b] - (channel.getCurrentPosition() - bodyStart);
        if (pad > 0) {
          writeZeros(pad);
        }
        writeSegment(buffers.get(b));
      }
      long tail = body - (channel.getCurrentPosition() - bodyStart);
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
      channel.writeIntLittleEndian(MessageSerializer.IPC_CONTINUATION_TOKEN);
      channel.writeIntLittleEndian(0);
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
      channel.write(slice);
    }
  }

  private void writeZeros(long bytes) throws IOException {
    byte[] zeros = new byte[(int) bytes];
    crc.update(zeros);
    channel.write(zeros);
  }

  private static ByteBuffer metadata(SpillBatch batch, long[] offsets, long bodyLength) {
    FlatBufferBuilder builder = new FlatBufferBuilder();
    List<SpillBatch.FieldNode> nodes = batch.nodes();
    List<MemorySegment> buffers = batch.buffers();
    RecordBatch.startBuffersVector(builder, buffers.size());
    for (int b = buffers.size() - 1; b >= 0; b--) {
      Buffer.createBuffer(builder, offsets[b], buffers.get(b).byteSize());
    }
    int buffersOffset = builder.endVector();
    RecordBatch.startNodesVector(builder, nodes.size());
    for (int n = nodes.size() - 1; n >= 0; n--) {
      FieldNode.createFieldNode(builder, nodes.get(n).length(), nodes.get(n).nullCount());
    }
    int nodesOffset = builder.endVector();
    RecordBatch.startRecordBatch(builder);
    RecordBatch.addLength(builder, batch.rows());
    RecordBatch.addNodes(builder, nodesOffset);
    RecordBatch.addBuffers(builder, buffersOffset);
    int recordBatch = RecordBatch.endRecordBatch(builder);
    return MessageSerializer.serializeMessage(
        builder, MessageHeader.RecordBatch, recordBatch, bodyLength, IpcOption.DEFAULT);
  }

  /** The bytes a message's metadata takes in the file: the 8-byte prefix, padded to 8. */
  private static long prefixedLength(int metadataBytes) {
    return align8(8L + metadataBytes);
  }

  private static long align8(long bytes) {
    return (bytes + 7) & ~7L;
  }
}
