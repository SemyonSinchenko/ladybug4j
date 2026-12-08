package io.github.semyonsinchenko.ladybug4j.common.spill;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;
import org.apache.arrow.flatbuf.Buffer;
import org.apache.arrow.flatbuf.FieldNode;
import org.apache.arrow.flatbuf.Message;
import org.apache.arrow.flatbuf.MessageHeader;
import org.apache.arrow.flatbuf.RecordBatch;
import org.apache.arrow.vector.ipc.message.MessageSerializer;

/**
 * Reads record batches of one {@link SpillFile} back into governed memory. Each read takes the
 * batch's position and lengths from the file's descriptor, checks them against the file, reads the
 * message's metadata into the heap and its body straight into one spillable owner, checks the
 * CRC32C, decodes the record batch's nodes and buffers within the body, and then checks the batch
 * against the schema ({@link SpillValidation}) before returning it. Any failed check, an I/O
 * failure, or malformed metadata is a {@link SpillException}; nothing stays leased after one.
 *
 * <p>Lifetime: one reader per file and thread; {@link #close()} closes the channel. Each returned
 * {@link Batch} owns its memory until it is closed, independently of the reader.
 */
public final class SpillReader implements AutoCloseable {

  /** The largest metadata a spill message may declare; real ones are a few hundred bytes. */
  private static final int MAX_METADATA_BYTES = 1 << 24;

  private static final long SLICE_BYTES = 1L << 30;

  private final SpillFile file;
  private final FileChannel channel;
  private final long fileSize;

  private SpillReader(SpillFile file, FileChannel channel, long fileSize) {
    this.file = file;
    this.channel = channel;
    this.fileSize = fileSize;
  }

  /**
   * Opens {@code file} for reading.
   *
   * @throws SpillException if the file is deleted, missing, or unreadable
   */
  public static SpillReader open(SpillFile file) {
    if (file.isDeleted()) {
      throw new SpillException("spill file " + file.path() + " was deleted");
    }
    FileChannel channel;
    try {
      channel = FileChannel.open(file.path(), StandardOpenOption.READ);
    } catch (IOException failure) {
      throw new SpillException("cannot open spill file " + file.path() + ": " + failure, failure);
    }
    try {
      return new SpillReader(file, channel, channel.size());
    } catch (IOException failure) {
      try {
        channel.close();
      } catch (IOException suppressed) {
        failure.addSuppressed(suppressed);
      }
      throw new SpillException("cannot open spill file " + file.path() + ": " + failure, failure);
    }
  }

  /**
   * Reads and checks batch {@code index}, its body leased from {@code governor} as spillable state
   * and registered in {@code scope}.
   *
   * @throws SpillException if the batch fails a check or cannot be read; nothing stays leased
   */
  public Batch read(int index, MemoryGovernor governor, MemoryScope scope) {
    SpillFile.Message message = file.messages().get(index);
    String name = file.path().toString();
    long metadataEnd = message.offset() + 8 + message.metadataLength();
    if (message.metadataLength() < 0
        || message.metadataLength() > MAX_METADATA_BYTES
        || message.bodyOffset() != metadataEnd
        || message.bodyLength() < 0
        || message.bodyOffset() + message.bodyLength() > fileSize) {
      throw new SpillException(
          "spill file "
              + name
              + ": batch "
              + index
              + " lies outside the file of "
              + fileSize
              + " bytes");
    }
    CRC32C crc = new CRC32C();
    ByteBuffer prefix = readHeap(message.offset(), 8, name);
    prefix.order(ByteOrder.LITTLE_ENDIAN);
    if (prefix.getInt(0) != MessageSerializer.IPC_CONTINUATION_TOKEN
        || prefix.getInt(4) != message.metadataLength()) {
      throw new SpillException(
          "spill file "
              + name
              + ": batch "
              + index
              + " has a message prefix that differs from"
              + " its descriptor");
    }
    ByteBuffer metadata = readHeap(message.offset() + 8, message.metadataLength(), name);
    crc.update(metadata.duplicate());
    ScratchBuffers.Allocation allocation =
        ScratchBuffers.allocateSpillable(message.bodyLength(), governor, scope);
    MemoryOwner owner = allocation.owner();
    BufferLease lease = allocation.lease();
    try {
      MemorySegment body = lease.segment().asSlice(0, message.bodyLength());
      readBody(body, message.bodyOffset(), name);
      for (long at = 0; at < body.byteSize(); at += SLICE_BYTES) {
        crc.update(body.asSlice(at, Math.min(SLICE_BYTES, body.byteSize() - at)).asByteBuffer());
      }
      if ((int) crc.getValue() != message.crc()) {
        throw new SpillException("spill file " + name + ": batch " + index + " fails its checksum");
      }
      Batch batch = decode(index, message, metadata, body, owner, lease, name);
      governor.metrics().recordCopy(CopyReason.SPILL, message.bodyLength());
      return batch;
    } catch (RuntimeException | Error failure) {
      try {
        lease.close();
      } finally {
        owner.close();
      }
      throw failure;
    }
  }

  private Batch decode(
      int index,
      SpillFile.Message message,
      ByteBuffer metadata,
      MemorySegment body,
      MemoryOwner owner,
      BufferLease lease,
      String name) {
    List<SpillBatch.FieldNode> nodes = new ArrayList<>();
    List<MemorySegment> buffers = new ArrayList<>();
    try {
      metadata.order(ByteOrder.LITTLE_ENDIAN);
      Message header = Message.getRootAsMessage(metadata);
      if (header.headerType() != MessageHeader.RecordBatch
          || header.bodyLength() != message.bodyLength()) {
        throw new SpillException(
            "spill file "
                + name
                + ": batch "
                + index
                + " is not the record batch its descriptor"
                + " names");
      }
      RecordBatch batch = (RecordBatch) header.header(new RecordBatch());
      if (batch == null || batch.length() != message.rows() || batch.compression() != null) {
        throw new SpillException(
            "spill file " + name + ": batch " + index + " declares other rows or a compression");
      }
      FieldNode node = new FieldNode();
      for (int n = 0; n < batch.nodesLength(); n++) {
        batch.nodes(node, n);
        if (node.length() < 0 || node.nullCount() < 0 || node.nullCount() > node.length()) {
          throw new SpillException(
              "spill file " + name + ": batch " + index + " has an invalid field node " + n);
        }
        nodes.add(new SpillBatch.FieldNode(node.length(), node.nullCount()));
      }
      Buffer buffer = new Buffer();
      for (int b = 0; b < batch.buffersLength(); b++) {
        batch.buffers(buffer, b);
        long offset = buffer.offset();
        long length = buffer.length();
        if (offset < 0 || length < 0 || (offset & 7) != 0 || offset > body.byteSize() - length) {
          throw new SpillException(
              "spill file "
                  + name
                  + ": batch "
                  + index
                  + " has buffer "
                  + b
                  + " at "
                  + offset
                  + " of "
                  + length
                  + " bytes outside its body of "
                  + body.byteSize());
        }
        buffers.add(body.asSlice(offset, length));
      }
      SpillValidation.validate(name, file.schema(), message.rows(), nodes, buffers);
    } catch (SpillException failure) {
      throw failure;
    } catch (RuntimeException malformed) {
      // Flatbuffer accessors and checked arithmetic fail on malformed input without bounds checks
      // of their own; every such failure is a corrupt file.
      throw new SpillException(
          "spill file " + name + ": batch " + index + " has malformed metadata: " + malformed,
          malformed);
    }
    return new Batch(message.rows(), nodes, buffers, owner, lease);
  }

  private ByteBuffer readHeap(long position, int length, String name) {
    ByteBuffer buffer = ByteBuffer.allocate(length);
    readFully(buffer, position, name);
    buffer.flip();
    return buffer;
  }

  private void readBody(MemorySegment body, long position, String name) {
    for (long at = 0; at < body.byteSize(); at += SLICE_BYTES) {
      long size = Math.min(SLICE_BYTES, body.byteSize() - at);
      readFully(body.asSlice(at, size).asByteBuffer(), position + at, name);
    }
  }

  private void readFully(ByteBuffer buffer, long position, String name) {
    try {
      long at = position;
      while (buffer.hasRemaining()) {
        int read = channel.read(buffer, at);
        if (read < 0) {
          throw new SpillException("spill file " + name + " is truncated at " + at);
        }
        at += read;
      }
    } catch (IOException failure) {
      throw new SpillException("cannot read spill file " + name + ": " + failure, failure);
    }
  }

  @Override
  public void close() {
    try {
      channel.close();
    } catch (IOException failure) {
      throw new SpillException("cannot close spill file " + file.path() + ": " + failure, failure);
    }
  }

  /**
   * One checked record batch read back: its rows, its field nodes in schema preorder, and its
   * buffers as bounded slices of one owner's body, valid until {@link #close()}.
   */
  public static final class Batch implements AutoCloseable {

    private final long rows;
    private final List<SpillBatch.FieldNode> nodes;
    private final List<MemorySegment> buffers;
    private final MemoryOwner owner;
    private BufferLease lease;

    private Batch(
        long rows,
        List<SpillBatch.FieldNode> nodes,
        List<MemorySegment> buffers,
        MemoryOwner owner,
        BufferLease lease) {
      this.rows = rows;
      this.nodes = List.copyOf(nodes);
      this.buffers = List.copyOf(buffers);
      this.owner = owner;
      this.lease = lease;
    }

    public long rows() {
      return rows;
    }

    public List<SpillBatch.FieldNode> nodes() {
      return nodes;
    }

    public List<MemorySegment> buffers() {
      return buffers;
    }

    /** The owner of the batch's bytes, so a consumer can keep them as its state. */
    public MemoryOwner owner() {
      return owner;
    }

    /** Releases the batch's memory; idempotent. */
    @Override
    public void close() {
      if (lease == null) {
        return;
      }
      try {
        lease.close();
      } finally {
        lease = null;
        owner.close();
      }
    }
  }
}
