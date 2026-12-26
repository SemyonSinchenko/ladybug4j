package io.github.semyonsinchenko.ladybug4j.common.spill;

import com.google.flatbuffers.FlatBufferBuilder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The Arrow IPC messages of a spill file, encoded and decoded without Arrow Java: the {@code
 * Message} table of {@code Message.fbs} with a {@code Schema} or {@code RecordBatch} header, in
 * metadata version V5. Encoding uses the FlatBuffers builder; decoding reads exactly the tables a
 * spill reader needs (a record batch's length, field nodes and buffers) and checks every offset
 * against the metadata it reads.
 */
final class IpcMessages {

  /** The marker before each message's metadata length. */
  static final int CONTINUATION = 0xFFFFFFFF;

  private static final short METADATA_V5 = 4;
  private static final byte HEADER_SCHEMA = 1;
  private static final byte HEADER_RECORD_BATCH = 3;
  private static final short UNION_DENSE = 1;

  private IpcMessages() {}

  /** One field node of a record batch. */
  record Node(long length, long nullCount) {}

  /** One body buffer of a record batch: its offset in the body and its length. */
  record Body(long offset, long length) {}

  /** The decoded header of a record-batch message. */
  record RecordBatch(
      long bodyLength, long length, boolean compressed, List<Node> nodes, List<Body> buffers) {}

  /** The metadata of the schema message of {@code fields}. */
  static ByteBuffer schema(List<IpcField> fields) {
    FlatBufferBuilder builder = new FlatBufferBuilder(1024);
    int[] encoded = new int[fields.size()];
    for (int f = 0; f < encoded.length; f++) {
      encoded[f] = field(builder, fields.get(f));
    }
    int fieldVector = offsetVector(builder, encoded);
    builder.startTable(4);
    builder.addOffset(1, fieldVector, 0);
    int schema = builder.endTable();
    return message(builder, HEADER_SCHEMA, schema, 0);
  }

  /** The metadata of a record-batch message. */
  static ByteBuffer recordBatch(
      long length, List<Node> nodes, List<Body> buffers, long bodyLength) {
    FlatBufferBuilder builder = new FlatBufferBuilder(256 + 32 * (nodes.size() + buffers.size()));
    builder.startVector(16, buffers.size(), 8);
    for (int b = buffers.size() - 1; b >= 0; b--) {
      builder.prep(8, 16);
      builder.putLong(buffers.get(b).length());
      builder.putLong(buffers.get(b).offset());
    }
    int bufferVector = builder.endVector();
    builder.startVector(16, nodes.size(), 8);
    for (int n = nodes.size() - 1; n >= 0; n--) {
      builder.prep(8, 16);
      builder.putLong(nodes.get(n).nullCount());
      builder.putLong(nodes.get(n).length());
    }
    int nodeVector = builder.endVector();
    builder.startTable(5);
    builder.addLong(0, length, 0L);
    builder.addOffset(1, nodeVector, 0);
    builder.addOffset(2, bufferVector, 0);
    int batch = builder.endTable();
    return message(builder, HEADER_RECORD_BATCH, batch, bodyLength);
  }

  private static ByteBuffer message(
      FlatBufferBuilder builder, byte headerType, int header, long bodyLength) {
    builder.startTable(5);
    builder.addLong(3, bodyLength, 0L);
    builder.addOffset(2, header, 0);
    builder.addShort(0, METADATA_V5, (short) 0);
    builder.addByte(1, headerType, (byte) 0);
    builder.finish(builder.endTable());
    return builder.dataBuffer();
  }

  private static int field(FlatBufferBuilder builder, IpcField field) {
    int name = builder.createString(field.name());
    int[] children = new int[field.children().size()];
    for (int c = 0; c < children.length; c++) {
      children[c] = field(builder, field.children().get(c));
    }
    int childVector = offsetVector(builder, children);
    int metadata = 0;
    if (!field.metadata().isEmpty()) {
      Map<String, String> sorted = new TreeMap<>(field.metadata());
      int[] pairs = new int[sorted.size()];
      int p = 0;
      for (Map.Entry<String, String> entry : sorted.entrySet()) {
        int key = builder.createString(entry.getKey());
        int value = builder.createString(entry.getValue());
        builder.startTable(2);
        builder.addOffset(0, key, 0);
        builder.addOffset(1, value, 0);
        pairs[p++] = builder.endTable();
      }
      metadata = offsetVector(builder, pairs);
    }
    int type = type(builder, field.type());
    builder.startTable(7);
    builder.addOffset(0, name, 0);
    builder.addBoolean(1, field.nullable(), false);
    builder.addByte(2, field.type().tag(), (byte) 0);
    builder.addOffset(3, type, 0);
    builder.addOffset(5, childVector, 0);
    if (metadata != 0) {
      builder.addOffset(6, metadata, 0);
    }
    return builder.endTable();
  }

  private static int type(FlatBufferBuilder builder, IpcType type) {
    return switch (type) {
      case IpcType.Int integer -> {
        builder.startTable(2);
        builder.addInt(0, integer.bitWidth(), 0);
        builder.addBoolean(1, integer.signed(), false);
        yield builder.endTable();
      }
      case IpcType.FixedSizeBinary binary -> {
        builder.startTable(1);
        builder.addInt(0, binary.byteWidth(), 0);
        yield builder.endTable();
      }
      case IpcType.FixedSizeList list -> {
        builder.startTable(1);
        builder.addInt(0, list.listSize(), 0);
        yield builder.endTable();
      }
      case IpcType.DenseUnion union -> {
        int[] ids = union.typeIds();
        builder.startVector(4, ids.length, 4);
        for (int i = ids.length - 1; i >= 0; i--) {
          builder.addInt(ids[i]);
        }
        int idVector = builder.endVector();
        builder.startTable(2);
        builder.addShort(0, UNION_DENSE, (short) 0);
        builder.addOffset(1, idVector, 0);
        yield builder.endTable();
      }
      case IpcType.Bool ignored -> emptyTable(builder);
      case IpcType.Utf8 ignored -> emptyTable(builder);
      case IpcType.LargeUtf8 ignored -> emptyTable(builder);
      case IpcType.ListType ignored -> emptyTable(builder);
      case IpcType.LargeList ignored -> emptyTable(builder);
      case IpcType.Struct ignored -> emptyTable(builder);
    };
  }

  private static int emptyTable(FlatBufferBuilder builder) {
    builder.startTable(0);
    return builder.endTable();
  }

  private static int offsetVector(FlatBufferBuilder builder, int[] offsets) {
    builder.startVector(4, offsets.length, 4);
    for (int i = offsets.length - 1; i >= 0; i--) {
      builder.addOffset(offsets[i]);
    }
    return builder.endVector();
  }

  /**
   * Decodes a record-batch message's metadata.
   *
   * @throws IllegalArgumentException if the metadata is not a well-formed V5 record-batch message
   */
  static RecordBatch decodeRecordBatch(ByteBuffer metadata) {
    Reader reader = new Reader(metadata);
    int message = reader.root();
    if (reader.shortField(message, 0, (short) 0) != METADATA_V5) {
      throw new IllegalArgumentException("not a V5 message");
    }
    if (reader.byteField(message, 1) != HEADER_RECORD_BATCH) {
      throw new IllegalArgumentException("not a record-batch message");
    }
    int batch = reader.tableField(message, 2);
    if (batch < 0) {
      throw new IllegalArgumentException("record-batch message without a header");
    }
    long bodyLength = reader.longField(message, 3);
    long length = reader.longField(batch, 0);
    List<Node> nodes = new ArrayList<>();
    int nodeVector = reader.vectorField(batch, 1);
    if (nodeVector >= 0) {
      int count = reader.vectorLength(nodeVector);
      reader.require(nodeVector + 4, (long) count * 16);
      for (int n = 0; n < count; n++) {
        int at = nodeVector + 4 + n * 16;
        nodes.add(new Node(reader.bytes.getLong(at), reader.bytes.getLong(at + 8)));
      }
    }
    List<Body> buffers = new ArrayList<>();
    int bufferVector = reader.vectorField(batch, 2);
    if (bufferVector >= 0) {
      int count = reader.vectorLength(bufferVector);
      reader.require(bufferVector + 4, (long) count * 16);
      for (int b = 0; b < count; b++) {
        int at = bufferVector + 4 + b * 16;
        buffers.add(new Body(reader.bytes.getLong(at), reader.bytes.getLong(at + 8)));
      }
    }
    boolean compressed = reader.tableField(batch, 3) >= 0;
    return new RecordBatch(bodyLength, length, compressed, nodes, buffers);
  }

  /** Bounds-checked FlatBuffers table access over one message's metadata. */
  private static final class Reader {

    private final ByteBuffer bytes;

    Reader(ByteBuffer metadata) {
      this.bytes = metadata.slice().order(ByteOrder.LITTLE_ENDIAN);
    }

    int root() {
      require(0, 4);
      return target(0);
    }

    /** The position {@code at} plus the unsigned offset stored there. */
    private int target(int at) {
      long target = at + (bytes.getInt(at) & 0xFFFFFFFFL);
      require(target, 4);
      return (int) target;
    }

    /** The position of {@code slot}'s value in {@code table}, or -1 when it is absent. */
    private int slot(int table, int slot) {
      require(table, 4);
      long vtable = table - (long) bytes.getInt(table);
      require(vtable, 4);
      int vtableBytes = bytes.getShort((int) vtable) & 0xFFFF;
      int entry = 4 + 2 * slot;
      if (entry + 2 > vtableBytes) {
        return -1;
      }
      require(vtable + entry, 2);
      int offset = bytes.getShort((int) vtable + entry) & 0xFFFF;
      return offset == 0 ? -1 : table + offset;
    }

    short shortField(int table, int slot, short absent) {
      int at = slot(table, slot);
      if (at < 0) {
        return absent;
      }
      require(at, 2);
      return bytes.getShort(at);
    }

    byte byteField(int table, int slot) {
      int at = slot(table, slot);
      if (at < 0) {
        return 0;
      }
      require(at, 1);
      return bytes.get(at);
    }

    long longField(int table, int slot) {
      int at = slot(table, slot);
      if (at < 0) {
        return 0;
      }
      require(at, 8);
      return bytes.getLong(at);
    }

    int tableField(int table, int slot) {
      int at = slot(table, slot);
      if (at < 0) {
        return -1;
      }
      require(at, 4);
      return target(at);
    }

    int vectorField(int table, int slot) {
      return tableField(table, slot);
    }

    int vectorLength(int vector) {
      int count = bytes.getInt(vector);
      if (count < 0) {
        throw new IllegalArgumentException("negative vector length " + count);
      }
      return count;
    }

    void require(long at, long length) {
      if (at < 0 || length < 0 || at > bytes.limit() - length) {
        throw new IllegalArgumentException(
            "metadata offset " + at + " of " + length + " bytes outside " + bytes.limit());
      }
    }
  }
}
