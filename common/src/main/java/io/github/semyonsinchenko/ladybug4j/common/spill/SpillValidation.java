package io.github.semyonsinchenko.ladybug4j.common.spill;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;

/**
 * The checks a read-back record batch passes before any of its bytes is used: a spill file is
 * hostile input after a crash or a disk error. Walking the schema in preorder, it checks that the
 * batch has exactly one field node per field and the buffer slots each field's type needs, that
 * every node's length is the one its parent implies, that every buffer is long enough, that offsets
 * start at or above zero, never decrease and end within their data or child, that dense-union type
 * IDs and offsets point into existing children, that validity tail bits are zero, and that each
 * null count matches its validity. A failure is a {@link SpillException} naming the field and the
 * check; nothing is read past a bound that was not checked first.
 *
 * <p>Supported field types are the physical forms spill files use: fixed-width integers, floats,
 * decimals, dates, timestamps, durations and fixed-size binaries, Booleans, UTF-8 and binary with
 * 32- or 64-bit offsets, lists and large lists, fixed-size lists, structs, maps and dense unions.
 */
final class SpillValidation {

  private static final ValueLayout.OfLong LE_LONG = NativeLayouts.LE_LONG;
  private static final ValueLayout.OfInt LE_INT = NativeLayouts.LE_INT;
  private static final ValueLayout.OfByte BYTE = ValueLayout.JAVA_BYTE;

  private final String file;
  private final List<SpillBatch.FieldNode> nodes;
  private final List<MemorySegment> buffers;
  private int nextNode;
  private int nextBuffer;

  private SpillValidation(
      String file, List<SpillBatch.FieldNode> nodes, List<MemorySegment> buffers) {
    this.file = file;
    this.nodes = nodes;
    this.buffers = buffers;
  }

  /** Checks a batch of {@code rows} rows against {@code schema}. */
  static void validate(
      String file,
      List<IpcField> schema,
      long rows,
      List<SpillBatch.FieldNode> nodes,
      List<MemorySegment> buffers) {
    SpillValidation validation = new SpillValidation(file, nodes, buffers);
    for (IpcField field : schema) {
      validation.field(field, rows);
    }
    if (validation.nextNode != nodes.size() || validation.nextBuffer != buffers.size()) {
      throw validation.failure(
          "batch",
          "has "
              + nodes.size()
              + " field nodes and "
              + buffers.size()
              + " buffers; the schema needs "
              + validation.nextNode
              + " and "
              + validation.nextBuffer);
    }
  }

  /** Checks one field whose node must have {@code length} entries; returns that length. */
  private long field(IpcField field, long length) {
    SpillBatch.FieldNode node = node(field);
    if (node.length() != length) {
      throw failure(field, "has length " + node.length() + ", expected " + length);
    }
    switch (field.type()) {
      case IpcType.Int integer -> fixedField(field, node, length, integer.bitWidth() >>> 3);
      case IpcType.FixedSizeBinary binary -> fixedField(field, node, length, binary.byteWidth());
      case IpcType.Bool ignored -> {
        validity(field, node);
        need(field, buffer(field), bitmapBytes(length), "values");
      }
      case IpcType.Utf8 ignored -> variable(field, node, length, 4);
      case IpcType.LargeUtf8 ignored -> variable(field, node, length, 8);
      case IpcType.ListType ignored -> {
        validity(field, node);
        field(single(field), offsets(field, buffer(field), length, 4));
      }
      case IpcType.LargeList ignored -> {
        validity(field, node);
        field(single(field), offsets(field, buffer(field), length, 8));
      }
      case IpcType.FixedSizeList list -> {
        validity(field, node);
        field(single(field), Math.multiplyExact(length, (long) list.listSize()));
      }
      case IpcType.Struct ignored -> {
        validity(field, node);
        for (IpcField child : field.children()) {
          field(child, length);
        }
      }
      case IpcType.DenseUnion union -> union(field, union, length);
    }
    return length;
  }

  private void fixedField(IpcField field, SpillBatch.FieldNode node, long length, int width) {
    validity(field, node);
    fixed(field, length, width);
  }

  /** A string or binary field with {@code width}-byte offsets. */
  private void variable(IpcField field, SpillBatch.FieldNode node, long length, int width) {
    validity(field, node);
    long end = offsets(field, buffer(field), length, width);
    need(field, buffer(field), end, "data");
  }

  /** A dense union: type IDs and offsets, then children whose lengths bound the offsets. */
  private void union(IpcField field, IpcType.DenseUnion type, long length) {
    MemorySegment typeIds = buffer(field);
    MemorySegment offsets = buffer(field);
    need(field, typeIds, length, "type IDs");
    need(field, offsets, length * 4, "offsets");
    List<IpcField> children = field.children();
    int[] ids = type.typeIds();
    long[] childLengths = new long[children.size()];
    for (int c = 0; c < children.size(); c++) {
      SpillBatch.FieldNode child = peekNode(field);
      childLengths[c] = child.length();
      field(children.get(c), child.length());
    }
    for (long i = 0; i < length; i++) {
      byte id = typeIds.get(BYTE, i);
      int child = childIndex(ids, id);
      if (child < 0) {
        throw failure(field, "has type ID " + id + " at " + i + ", not one of its children");
      }
      int offset = offsets.get(LE_INT, i * 4);
      if (offset < 0 || offset >= childLengths[child]) {
        throw failure(
            field,
            "has offset "
                + offset
                + " at "
                + i
                + " outside child "
                + child
                + " of length "
                + childLengths[child]);
      }
    }
  }

  private static int childIndex(int[] ids, byte id) {
    if (ids == null) {
      return id;
    }
    for (int c = 0; c < ids.length; c++) {
      if (ids[c] == id) {
        return c;
      }
    }
    return -1;
  }

  /**
   * The validity slot: empty only without nulls; otherwise long enough, its tail bits zero and its
   * set bits equal to the non-null count.
   */
  private void validity(IpcField field, SpillBatch.FieldNode node) {
    MemorySegment validity = buffer(field);
    long length = node.length();
    if (validity.byteSize() == 0) {
      if (node.nullCount() != 0) {
        throw failure(field, "has " + node.nullCount() + " nulls and no validity buffer");
      }
      return;
    }
    long bytes = bitmapBytes(length);
    need(field, validity, bytes, "validity");
    long set = 0;
    long words = bytes >>> 3;
    for (long w = 0; w < words; w++) {
      set += Long.bitCount(validity.get(LE_LONG, w << 3));
    }
    for (long b = words << 3; b < bytes; b++) {
      set += Integer.bitCount(validity.get(BYTE, b) & 0xFF);
    }
    int tailBits = (int) (length & 7);
    if (tailBits != 0) {
      int last = validity.get(BYTE, bytes - 1) & 0xFF;
      if ((last >>> tailBits) != 0) {
        throw failure(field, "has validity bits set past its " + length + " entries");
      }
    }
    if (set != length - node.nullCount()) {
      throw failure(
          field,
          "has "
              + (length - set)
              + " nulls in its validity and a null count of "
              + node.nullCount());
    }
  }

  private void fixed(IpcField field, long length, int width) {
    need(field, buffer(field), Math.multiplyExact(length, (long) width), "values");
  }

  /**
   * Checks {@code length + 1} offsets of {@code width} bytes: an empty buffer only for zero
   * entries, a first offset at or above zero, and no decrease; returns the last offset.
   */
  private long offsets(IpcField field, MemorySegment offsets, long length, int width) {
    if (length == 0 && offsets.byteSize() == 0) {
      return 0;
    }
    need(field, offsets, Math.multiplyExact(length + 1, (long) width), "offsets");
    long previous = read(offsets, 0, width);
    if (previous < 0) {
      throw failure(field, "has a negative first offset " + previous);
    }
    for (long i = 1; i <= length; i++) {
      long next = read(offsets, i, width);
      if (next < previous) {
        throw failure(field, "has offsets decreasing at " + i + ": " + previous + " > " + next);
      }
      previous = next;
    }
    return previous;
  }

  private static long read(MemorySegment offsets, long index, int width) {
    return width == 8 ? offsets.get(LE_LONG, index << 3) : offsets.get(LE_INT, index << 2);
  }

  private void need(IpcField field, MemorySegment buffer, long bytes, String what) {
    if (buffer.byteSize() < bytes) {
      throw failure(
          field, "has a " + what + " buffer of " + buffer.byteSize() + " bytes, needs " + bytes);
    }
  }

  private IpcField single(IpcField field) {
    if (field.children().size() != 1) {
      throw failure(field, "has " + field.children().size() + " children, expected 1");
    }
    return field.children().get(0);
  }

  private SpillBatch.FieldNode node(IpcField field) {
    if (nextNode >= nodes.size()) {
      throw failure(field, "has no field node; the batch has " + nodes.size());
    }
    return nodes.get(nextNode++);
  }

  private SpillBatch.FieldNode peekNode(IpcField field) {
    if (nextNode >= nodes.size()) {
      throw failure(field, "has no child field node; the batch has " + nodes.size());
    }
    return nodes.get(nextNode);
  }

  private MemorySegment buffer(IpcField field) {
    if (nextBuffer >= buffers.size()) {
      throw failure(field, "has no buffer; the batch has " + buffers.size());
    }
    return buffers.get(nextBuffer++);
  }

  private static long bitmapBytes(long length) {
    return (length + 7) >>> 3;
  }

  private SpillException failure(IpcField field, String problem) {
    return failure("field '" + field.name() + "'", problem);
  }

  private SpillException failure(String where, String problem) {
    return new SpillException("spill file " + file + ": " + where + " " + problem);
  }
}
